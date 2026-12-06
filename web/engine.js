/* engine.js - the Mini DB engine, ported to JavaScript so it runs inside the browser (no Java, no server).
 *
 * Same design and same on-disk format as the Java engine in ../java-engine:
 *   - fixed 4096-byte pages, two physical slots per page: [CRC32 | pageId | version | data]
 *   - CRC32 over pageId + version + data, verified on every read
 *   - write-ahead log (header with generation + CRC, records with CRC) and redo-only recovery
 *   - copy-on-write page replacement into the spare slot (prepare -> fsync -> verify -> switch)
 *
 * The "disk" is simulated (SimDisk). A crash is an exception thrown at a named crash point: everything in
 * memory is lost, the disk bytes stay - exactly the aftermath of a kill -9. In "power loss" mode the disk
 * additionally forgets every write that was not fsync'ed. Runs in the browser and in node (no dependencies). */
(function (root) {
  'use strict';

  const PAGE_SIZE = 4096, HEADER = 16, SLOT = HEADER + PAGE_SIZE;   // 4112 bytes per physical slot
  const enc = new TextEncoder();
  const dec = new TextDecoder('utf-8');

  // ------------------------------------------------------------------ CRC32 (IEEE, same as java.util.zip.CRC32)
  const CRC_TABLE = (() => {
    const t = new Uint32Array(256);
    for (let n = 0; n < 256; n++) {
      let c = n;
      for (let k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
      t[n] = c >>> 0;
    }
    return t;
  })();

  function crc32(bytes) {
    let c = 0xFFFFFFFF;
    for (let i = 0; i < bytes.length; i++) c = CRC_TABLE[(c ^ bytes[i]) & 0xFF] ^ (c >>> 8);
    return (c ^ 0xFFFFFFFF) >>> 0;
  }

  function setU64(dv, off, v) { dv.setUint32(off, Math.floor(v / 4294967296)); dv.setUint32(off + 4, v >>> 0); }
  function getU64(dv, off) { return dv.getUint32(off) * 4294967296 + dv.getUint32(off + 4); }
  function allZero(b) { for (let i = 0; i < b.length; i++) if (b[i] !== 0) return false; return true; }

  // ------------------------------------------------------------------ errors and fault injection
  class CrashError extends Error {
    constructor(point) { super('crash at ' + point); this.point = point; this.name = 'CrashError'; }
  }
  class PageNotFoundError extends Error {
    constructor(id) { super('No page found at pageId=' + id); this.kind = 'missing'; this.pageId = id; }
  }
  class CorruptedPageError extends Error {
    constructor(id, expected, actual, detail) {
      super('Corruption detected on page ' + id + ' (' + detail + '): expected checksum=' + expected + ', actual checksum=' + actual);
      this.kind = 'corrupt'; this.pageId = id; this.expected = expected; this.actual = actual;
    }
  }

  /** Named crash points, like FaultInjector.java. arm('WAL_AFTER_SYNC', 1) = "die the 1st time this point is reached". */
  const Fault = {
    point: null, after: 1, hits: 0,
    arm(point, after) { this.point = point; this.after = after || 1; this.hits = 0; },
    /** '*' = die at the n-th crash point of ANY kind (used for random crash tests). */
    armRandom(n) { this.point = '*'; this.after = n; this.hits = 0; },
    disarm() { this.point = null; },
    fire(name) {
      if (this.point === null) return false;
      if (this.point !== '*' && this.point !== name) return false;
      return ++this.hits === this.after;
    },
    checkpoint(name) { if (this.fire(name)) throw new CrashError(name); },
  };

  /** Recovery tracing (used by the "Recovery story" page). Off by default so tests and stress runs pay nothing.
   *  When on, recover() records what the disk looked like before it touched anything and every decision it made. */
  const Trace = { on: false };

  /** Writes bytes; if the torn-write point fires, only the first half reaches the disk (and is fsync'ed), then the crash. */
  function writeFully(file, pos, bytes, tornPoint) {
    if (tornPoint && Fault.fire(tornPoint)) {
      file.writeAt(pos, bytes.subarray(0, bytes.length >> 1));
      file.sync();
      throw new CrashError(tornPoint);
    }
    file.writeAt(pos, bytes);
  }

  // ------------------------------------------------------------------ simulated disk
  class SimFile {
    constructor(bytes) {
      this.len = bytes ? bytes.length : 0;
      this.data = new Uint8Array(Math.max(1024, this.len));
      if (bytes) this.data.set(bytes);
      this.stable = this.data.slice(0, this.len);     // what is certainly on the platter (last fsync)
      this.pending = [];                              // writes/truncates since the last fsync: they may or may not survive a power cut
    }
    get size() { return this.len; }
    _grow(n) {
      if (n > this.data.length) {
        const nd = new Uint8Array(Math.max(n, this.data.length * 2));
        nd.set(this.data.subarray(0, this.len));
        this.data = nd;
      }
    }
    readAt(pos, n) { return pos >= this.len ? new Uint8Array(0) : this.data.slice(pos, Math.min(this.len, pos + n)); }
    _write(pos, bytes) {
      const end = pos + bytes.length;
      this._grow(end);
      if (pos > this.len) this.data.fill(0, this.len, pos);
      this.data.set(bytes, pos);
      if (end > this.len) this.len = end;
    }
    _truncate(n) {
      if (n < this.len) { this.data.fill(0, n, this.len); this.len = n; }
      else if (n > this.len) { this._grow(n); this.data.fill(0, this.len, n); this.len = n; }
    }
    writeAt(pos, bytes) { this._write(pos, bytes); this.pending.push({ t: 'w', pos, bytes: bytes.slice() }); }
    truncate(n) { this._truncate(n); this.pending.push({ t: 't', n }); }
    sync() { this.stable = this.data.slice(0, this.len); this.pending = []; }
    /** Power cut: start from what was fsync'ed; every unsynced operation independently may be lost (=> writes get REORDERED),
     *  and a surviving write may only be partly there (512-byte sectors persist independently => TORN writes). */
    powerLoss(rnd) {
      const f = new SimFile(this.stable);
      for (const op of this.pending) {
        if (rnd() < 0.5) continue;
        if (op.t === 't') { f._truncate(op.n); continue; }
        for (let off = 0; off < op.bytes.length;) {
          const abs = op.pos + off;
          const end = Math.min(op.bytes.length, off + (512 - (abs % 512)));
          if (rnd() < 0.75) f._write(abs, op.bytes.subarray(off, end));
          off = end;
        }
      }
      this.data = f.data; this.len = f.len; this.stable = f.data.slice(0, f.len); this.pending = [];
    }
    snapshot() { return this.data.slice(0, this.len); }
  }

  class SimDisk {
    constructor() { this.files = { data: new SimFile(), wal: new SimFile(), plain: new SimFile() }; }
    /** kind 'process': the process died, the OS page cache (every written byte) survives.
     *  kind 'power'  : the machine lost power - unsynced writes are lost, reordered or torn. */
    crash(kind, rnd) { if (kind === 'power') for (const f of Object.values(this.files)) f.powerLoss(rnd || Math.random); }
    deleteWal() { this.files.wal = new SimFile(); }
    toJSON() { const o = {}; for (const [k, f] of Object.entries(this.files)) o[k] = b64(f.snapshot()); return o; }
    static fromJSON(o) {
      const d = new SimDisk();
      for (const k of Object.keys(d.files)) if (o[k]) d.files[k] = new SimFile(unb64(o[k]));
      return d;
    }
  }

  function b64(bytes) {
    let s = '';
    for (let i = 0; i < bytes.length; i += 8192) s += String.fromCharCode.apply(null, bytes.subarray(i, i + 8192));
    return btoa(s);
  }
  function unb64(str) { const s = atob(str); const b = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) b[i] = s.charCodeAt(i); return b; }

  // ------------------------------------------------------------------ Page manager (Milestones 1, 2, 5: slots + CRC32)
  function pageImage(pid, version, data) {
    const buf = new Uint8Array(SLOT);
    const dv = new DataView(buf.buffer);
    dv.setInt32(4, pid);
    setU64(dv, 8, version);
    buf.set(data.subarray(0, PAGE_SIZE), HEADER);
    dv.setUint32(0, crc32(buf.subarray(4)));          // CRC covers pageId + version + data
    return buf;
  }

  class PageManager {
    constructor(file) {
      this.file = file; this.table = new Map(); this.crcFailures = 0; this.fallbackReads = 0;
      this.scan();
    }
    static slotOffset(pid, slot) { return (pid * 2 + slot) * SLOT; }

    readSlot(pid, slot) {
      const raw = this.file.readAt(PageManager.slotOffset(pid, slot), SLOT);
      if (allZero(raw)) return { state: 'empty' };
      if (raw.length < SLOT) {
        return { state: 'corrupt', stored: 0, actual: 0,
          detail: 'short page: only ' + raw.length + ' of ' + SLOT + ' bytes present (torn/incomplete write)' };
      }
      const dv = new DataView(raw.buffer, raw.byteOffset, raw.length);
      const stored = dv.getUint32(0), storedId = dv.getInt32(4), version = getU64(dv, 8);
      const actual = crc32(raw.subarray(4));
      if (stored !== actual) return { state: 'corrupt', stored, actual, detail: 'checksum mismatch' };
      if (storedId !== pid) return { state: 'corrupt', stored, actual, detail: 'misdirected write: slot holds page ' + storedId };
      return { state: 'valid', version, data: raw.slice(HEADER), stored, actual };
    }

    writeSlot(pid, slot, version, data) {
      writeFully(this.file, PageManager.slotOffset(pid, slot), pageImage(pid, version, data), 'DATA_TORN_PAGE_WRITE');
    }
    sync() { this.file.sync(); }

    inactiveSlot(pid) { const st = this.table.get(pid); return (!st || st.currentSlot < 0) ? 0 : 1 - st.currentSlot; }
    switchTo(pid, slot, version) {
      let st = this.table.get(pid);
      if (!st) { st = { currentSlot: -1, version: -1, slotCorrupt: [false, false], stored: 0, actual: 0, detail: 'no intact copy' }; this.table.set(pid, st); }
      st.currentSlot = slot; st.version = version; st.slotCorrupt[slot] = false;
    }
    currentVersion(pid) { const st = this.table.get(pid); return (!st || st.currentSlot < 0) ? -1 : st.version; }
    currentSlot(pid) { const st = this.table.get(pid); return st ? st.currentSlot : -1; }

    /** Reads the current copy and re-verifies its CRC32 from the disk bytes. */
    readPage(pid) {
      const st = this.table.get(pid);
      if (!st) throw new PageNotFoundError(pid);
      if (st.currentSlot < 0) throw new CorruptedPageError(pid, st.stored, st.actual, st.detail);
      const r = this.readSlot(pid, st.currentSlot);
      if (r.state === 'valid') return { version: r.version, data: r.data };
      this.crcFailures++;
      const failed = st.currentSlot;
      st.slotCorrupt[failed] = true;
      const other = this.readSlot(pid, 1 - failed);
      if (other.state === 'valid') {           // an OLDER intact copy is served (counted in stats)
        this.fallbackReads++;
        st.currentSlot = 1 - failed; st.version = other.version;
        return { version: other.version, data: other.data };
      }
      st.currentSlot = -1; st.stored = r.stored; st.actual = r.actual; st.detail = r.detail;
      throw new CorruptedPageError(pid, r.stored, r.actual, r.detail);
    }

    /** Milestone 1/2 behaviour: in place (slot 0), no crash protection. */
    writePageUnsynced(pid, version, data) { this.writeSlot(pid, 0, version, data); this.switchTo(pid, 0, version); }

    scan() {
      this.table.clear();
      const pairSize = 2 * SLOT;
      const pages = Math.ceil(this.file.size / pairSize);
      let withData = 0, valid = 0, unrecoverable = 0, corruptSlots = 0, maxVersion = 0;
      const unrecoverableIds = [];
      for (let pid = 0; pid < pages; pid++) {
        const r = [this.readSlot(pid, 0), this.readSlot(pid, 1)];
        if (r[0].state === 'empty' && r[1].state === 'empty') continue;
        withData++;
        const st = { currentSlot: -1, version: -1, slotCorrupt: [r[0].state === 'corrupt', r[1].state === 'corrupt'], stored: 0, actual: 0, detail: 'no intact copy' };
        corruptSlots += (st.slotCorrupt[0] ? 1 : 0) + (st.slotCorrupt[1] ? 1 : 0);
        let best = -1;
        for (let s = 0; s < 2; s++) if (r[s].state === 'valid' && (best < 0 || r[s].version > r[best].version)) best = s;
        if (best < 0) {
          const bad = r[0].state === 'corrupt' ? r[0] : r[1];
          st.stored = bad.stored; st.actual = bad.actual; st.detail = bad.detail;
          unrecoverable++; unrecoverableIds.push(pid);
        } else {
          st.currentSlot = best; st.version = r[best].version; maxVersion = Math.max(maxVersion, st.version); valid++;
        }
        this.table.set(pid, st);
      }
      return { pagesWithData: withData, validPages: valid, unrecoverablePages: unrecoverable, corruptSlots, maxVersion, unrecoverablePageIds: unrecoverableIds };
    }

    maxVersion() { let m = 0; for (const st of this.table.values()) if (st.currentSlot >= 0) m = Math.max(m, st.version); return m; }
    corruptSlotCount() { let n = 0; for (const st of this.table.values()) n += (st.slotCorrupt[0] ? 1 : 0) + (st.slotCorrupt[1] ? 1 : 0); return n; }
    unrecoverablePageCount() { let n = 0; for (const st of this.table.values()) if (st.currentSlot < 0) n++; return n; }
    pageIds() { return [...this.table.keys()].sort((a, b) => a - b); }
  }

  // ------------------------------------------------------------------ Write-ahead log (Milestone 3)
  const WAL_MAGIC = 0x4D57414C, WAL_FORMAT = 2, WAL_HEADER = 20, WAL_FIXED = 33;
  const T = { BEGIN: 1, PAGE_WRITE: 2, COMMIT: 3 };
  const T_NAME = { 1: 'BEGIN', 2: 'PAGE_WRITE', 3: 'COMMIT' };

  class WriteAheadLog {
    constructor(file) {
      this.file = file; this.nextLsn = 1; this.generation = 1;
      if (file.size < WAL_HEADER) {                         // new file, or a crash while the header was written: log is empty
        file.truncate(0); this.generation = 1; this._writeHeader();
      } else {
        const h = file.readAt(0, WAL_HEADER), dv = new DataView(h.buffer);
        if (dv.getUint32(0) !== WAL_MAGIC) throw new Error('Not a MiniDB write-ahead log');
        if (dv.getUint32(4) !== WAL_FORMAT || dv.getUint32(16) !== crc32(h.subarray(0, 16))) {
          throw new Error('Write-ahead log header is damaged or has an unknown format');
        }
        this.generation = getU64(dv, 8);
      }
      this.writePos = file.size;
    }
    _writeHeader() {
      const h = new Uint8Array(WAL_HEADER), dv = new DataView(h.buffer);
      dv.setUint32(0, WAL_MAGIC); dv.setUint32(4, WAL_FORMAT); setU64(dv, 8, this.generation);
      dv.setUint32(16, crc32(h.subarray(0, 16)));
      writeFully(this.file, 0, h, null);
      this.file.sync();
    }
    append(type, txId, pageId, data) {
      data = data || new Uint8Array(0);
      const lsn = this.nextLsn++;
      const payloadLen = WAL_FIXED + data.length;
      const b = new Uint8Array(8 + payloadLen), dv = new DataView(b.buffer);
      dv.setUint32(0, payloadLen);
      setU64(dv, 8, this.generation); setU64(dv, 16, lsn); dv.setUint8(24, type); setU64(dv, 25, txId);
      dv.setInt32(33, pageId); dv.setUint32(37, data.length);
      b.set(data, 41);
      dv.setUint32(4, crc32(b.subarray(8)));
      writeFully(this.file, this.writePos, b, 'WAL_TORN_RECORD');
      this.writePos += b.length;
      return lsn;
    }
    sync() { this.file.sync(); }

    readAll() {
      const size = this.file.size, records = [];
      let pos = WAL_HEADER;
      while (pos + 8 <= size) {
        const head = this.file.readAt(pos, 8), hd = new DataView(head.buffer);
        const payloadLen = hd.getUint32(0), storedCrc = hd.getUint32(4);
        if (payloadLen < WAL_FIXED || payloadLen > WAL_FIXED + PAGE_SIZE) break;
        if (pos + 8 + payloadLen > size) break;                    // record cut off by the crash
        const payload = this.file.readAt(pos + 8, payloadLen);
        if (crc32(payload) !== storedCrc) break;                   // torn / corrupted record
        const dv = new DataView(payload.buffer);
        const dataLen = dv.getUint32(29);
        if (!T_NAME[dv.getUint8(16)] || dataLen !== payloadLen - WAL_FIXED) break;
        const rec = { generation: getU64(dv, 0), lsn: getU64(dv, 8), type: T_NAME[dv.getUint8(16)], txId: getU64(dv, 17),
          pageId: dv.getInt32(25), data: payload.slice(WAL_FIXED) };
        if (rec.generation !== this.generation) break;            // left over from an older life of the file
        records.push(rec);
        pos += 8 + payloadLen;
      }
      return { records, validEnd: pos, fileSize: size, tornBytes: size - pos };
    }
    truncate(n) { this.file.truncate(n); this.file.sync(); this.writePos = n; }
    /** Checkpoint: start a new life of the log (new generation, empty file). LSNs keep increasing. */
    reset() {
      this.generation++;
      this.file.truncate(0); this.file.sync();
      Fault.checkpoint('CHECKPOINT_AFTER_TRUNCATE');
      this._writeHeader();
      this.writePos = WAL_HEADER;
    }
    setNextLsn(n) { this.nextLsn = Math.max(this.nextLsn, n); }
    get size() { return this.writePos; }
  }

  // ------------------------------------------------------------------ Copy-on-write (Milestone 5)
  function cowApplyAll(pages, writes) {
    const prepared = [];
    for (const w of writes) {                                        // 1. prepare every new copy next to its old copy
      const slot = pages.inactiveSlot(w.pageId);
      pages.writeSlot(w.pageId, slot, w.version, w.data);
      prepared.push({ pageId: w.pageId, slot, version: w.version });
      Fault.checkpoint('APPLY_AFTER_PAGE_WRITE');
    }
    Fault.checkpoint('APPLY_BEFORE_SYNC');
    pages.sync();                                                     // 2. make them durable
    for (const p of prepared) {                                       // 3. verify what is on disk
      const c = pages.readSlot(p.pageId, p.slot);
      if (c.state !== 'valid' || c.version !== p.version) throw new Error('Copy-on-write verification failed for page ' + p.pageId);
    }
    for (const p of prepared) pages.switchTo(p.pageId, p.slot, p.version);   // 4. switch
  }

  function applyInPlace(pages, writes) {                              // Milestones 1-4 behaviour: overwrite slot 0
    for (const w of writes) {
      pages.writePageUnsynced(w.pageId, w.version, w.data);
      Fault.checkpoint('APPLY_AFTER_PAGE_WRITE');
    }
    Fault.checkpoint('APPLY_BEFORE_SYNC');
    pages.sync();
  }

  // ------------------------------------------------------------------ Recovery (Milestone 4)
  function makeReport(o) {
    const r = Object.assign({ walRecordsScanned: 0, committedTransactions: 0, incompleteTransactions: 0, pagesRedone: 0,
      recordsSkipped: 0, tornTailBytesDiscarded: 0, corruptSlotsAtOpen: 0, unrecoverablePages: 0, millis: 0 }, o);
    r.nothingToDo = r.walRecordsScanned === 0 && r.tornTailBytesDiscarded === 0 && r.corruptSlotsAtOpen === 0;
    r.summary = 'wal_records=' + r.walRecordsScanned + ' committed_tx=' + r.committedTransactions + ' incomplete_tx=' + r.incompleteTransactions
      + ' pages_redone=' + r.pagesRedone + ' skipped=' + r.recordsSkipped + ' torn_tail_bytes=' + r.tornTailBytesDiscarded
      + ' corrupt_slots_at_open=' + r.corruptSlotsAtOpen + ' unrecoverable=' + r.unrecoverablePages + ' time=' + r.millis.toFixed(2) + 'ms';
    return r;
  }

  function snapshotDisk(pages) {                                       // what the data file holds right now (read-only)
    return pages.pageIds().map((pid) => ({
      pageId: pid, current: pages.currentSlot(pid),
      slots: [0, 1].map((s) => { const r = pages.readSlot(pid, s); return { slot: s, state: r.state, version: r.state === 'valid' ? r.version : null, detail: r.detail || null, data: r.state === 'valid' ? r.data : null }; }),
    }));
  }

  function recover(pages, wal, applier) {
    const t0 = performance.now();
    const corruptSlotsAtOpen = pages.corruptSlotCount();
    const scan = wal.readAll();                                         // 1. scan, drop the torn tail
    const trace = Trace.on ? { diskBefore: snapshotDisk(pages),
      wal: { generation: wal.generation, fileSize: scan.fileSize, tornBytes: scan.tornBytes, records: scan.records.map((r) => ({ lsn: r.lsn, type: r.type, txId: r.txId, pageId: r.pageId, data: r.data })) },
      txs: [], decisions: [], superseded: 0, walCleared: false } : null;
    if (scan.tornBytes > 0) { wal.truncate(scan.validEnd); Fault.checkpoint('RECOVERY_AFTER_TAIL_TRUNCATE'); }

    const seen = new Set(), committed = new Set();                      // 2. analyse
    let maxLsn = 0;
    for (const r of scan.records) {
      maxLsn = Math.max(maxLsn, r.lsn);
      if (r.type === 'COMMIT') committed.add(r.txId); else seen.add(r.txId);
    }
    let incomplete = 0;
    for (const tx of seen) if (!committed.has(tx)) incomplete++;
    if (trace) {
      const order = [], pagesOf = new Map();
      for (const r of scan.records) {
        if (!pagesOf.has(r.txId)) { pagesOf.set(r.txId, []); order.push(r.txId); }
        if (r.type === 'PAGE_WRITE') pagesOf.get(r.txId).push(r.pageId);
      }
      trace.txs = order.map((id) => ({ txId: id, committed: committed.has(id), pageIds: pagesOf.get(id) }));
    }

    const latest = new Map();                                           // 3. redo the newest committed image per page
    let committedPageRecords = 0;
    for (const r of scan.records) {
      if (r.type === 'PAGE_WRITE' && committed.has(r.txId)) {
        committedPageRecords++;
        latest.set(r.pageId, { pageId: r.pageId, version: r.lsn, data: r.data });
      }
    }
    const toApply = [];
    for (const w of latest.values()) {
      const diskVersion = pages.currentVersion(w.pageId), redo = diskVersion < w.version;
      if (redo) toApply.push(w);
      if (trace) trace.decisions.push({ pageId: w.pageId, logVersion: w.version, diskVersion, action: redo ? 'redo' : 'skip', data: w.data });
    }
    if (trace) trace.superseded = committedPageRecords - latest.size;
    if (toApply.length) { applier(toApply); pages.sync(); }

    wal.setNextLsn(Math.max(maxLsn, pages.maxVersion()) + 1);           // 4. checkpoint
    Fault.checkpoint('RECOVERY_BEFORE_CHECKPOINT');
    if (scan.validEnd > WAL_HEADER) { wal.reset(); if (trace) trace.walCleared = true; }

    return makeReport({ trace, walRecordsScanned: scan.records.length, committedTransactions: committed.size, incompleteTransactions: incomplete,
      pagesRedone: toApply.length, recordsSkipped: committedPageRecords - toApply.length, tornTailBytesDiscarded: scan.tornBytes,
      corruptSlotsAtOpen, unrecoverablePages: pages.unrecoverablePageCount(), millis: performance.now() - t0 });
  }

  // ------------------------------------------------------------------ Storage engine (the public API)
  const CONFIGS = {
    FULL: { useWal: true, useCow: true, checkpointEvery: 32 },
    CRC_ONLY: { useWal: false, useCow: false, checkpointEvery: 1 },
    WAL_ONLY: { useWal: true, useCow: false, checkpointEvery: 32 },
    COW_ONLY: { useWal: false, useCow: true, checkpointEvery: 1 },
  };
  function configFor(mode, checkpointEvery) { return Object.assign({ mode }, CONFIGS[mode], checkpointEvery ? { checkpointEvery } : {}); }

  class Transaction {
    constructor(engine) { this.engine = engine; this.writes = new Map(); this.finished = false; }
    write(pageId, data) {
      if (this.finished) throw new Error('transaction already finished');
      if (!Number.isInteger(pageId) || pageId < 0) throw new Error('pageId must be >= 0');
      if (data.length > PAGE_SIZE) throw new Error('data exceeds page size (' + PAGE_SIZE + ' bytes)');
      this.writes.set(pageId, data.slice());
      return this;
    }
    commit() { if (this.finished) throw new Error('transaction already finished'); this.finished = true; this.engine._commit(this); }
    abort() { this.finished = true; this.writes.clear(); }
  }

  class StorageEngine {
    /** Opens the database on a SimDisk and runs crash recovery. */
    static open(disk, cfg) {
      const e = new StorageEngine(disk, cfg);
      return e;
    }
    constructor(disk, cfg) {
      this.disk = disk; this.cfg = cfg;
      this.pages = new PageManager(disk.files.data);
      this.applier = cfg.useCow ? (w) => cowApplyAll(this.pages, w) : (w) => applyInPlace(this.pages, w);
      this.wal = null; this.recovery = makeReport({});
      if (cfg.useWal) {
        this.wal = new WriteAheadLog(disk.files.wal);
        this.recovery = recover(this.pages, this.wal, this.applier);
        this.wal.setNextLsn(this.pages.maxVersion() + 1);
      }
      this.nextTxId = 1; this.nextVersion = this.pages.maxVersion() + 1; this.sinceCheckpoint = 0;
      this.commits = 0; this.pagesWritten = 0; this.pageReads = 0; this.checkpoints = 0; this.closed = false; this.failed = false;
    }
    _usable() {
      if (this.closed) throw new Error('engine is closed');
      if (this.failed) throw new Error('a previous commit failed part-way; reopen the engine to run recovery');
    }
    begin() { this._usable(); return new Transaction(this); }
    writePage(pageId, data) { this.begin().write(pageId, data).commit(); }
    readPage(pageId) { this._usable(); this.pageReads++; return this.pages.readPage(pageId); }
    pageIds() { return this.pages.pageIds(); }
    verifyAll() { this._usable(); return this.pages.scan(); }
    checkpoint() { this._usable(); this._checkpoint(); }

    _commit(tx) {
      this._usable();
      if (tx.writes.size === 0) return;
      const txId = this.nextTxId++;
      try {
        const toApply = [];
        if (this.cfg.useWal) {
          Fault.checkpoint('WAL_BEFORE_APPEND');
          this.wal.append(T.BEGIN, txId, -1, null);
          for (const [pageId, data] of tx.writes) toApply.push({ pageId, version: this.wal.append(T.PAGE_WRITE, txId, pageId, data), data });
          Fault.checkpoint('WAL_BEFORE_COMMIT_RECORD');
          this.wal.append(T.COMMIT, txId, -1, null);
          Fault.checkpoint('WAL_AFTER_COMMIT_BEFORE_SYNC');
          this.wal.sync();                                            // <- durability point
          Fault.checkpoint('WAL_AFTER_SYNC');
        } else {
          for (const [pageId, data] of tx.writes) toApply.push({ pageId, version: this.nextVersion++, data });
        }
        this.applier(toApply);
        Fault.checkpoint('APPLY_DONE_BEFORE_CHECKPOINT');
        this.commits++; this.pagesWritten += toApply.length;
        if (this.cfg.useWal && ++this.sinceCheckpoint >= this.cfg.checkpointEvery) this._checkpoint();
      } catch (e) {
        if (!(e instanceof CrashError)) this.failed = true;     // (a crash kills the whole "process" - nothing to mark)
        throw e;
      }
    }

    _checkpoint() {
      if (!this.cfg.useWal) return;
      this.pages.sync();
      if (this.wal.size > WAL_HEADER) { this.wal.reset(); this.checkpoints++; }
      this.sinceCheckpoint = 0;
    }

    close() { if (this.closed) return; if (!this.failed) this._checkpoint(); this.pages.sync(); this.closed = true; }

    walSnapshot() {
      if (!this.wal) return { enabled: false, generation: 0, sizeBytes: 0, tornBytes: 0, records: [] };
      const s = this.wal.readAll();
      return { enabled: true, generation: this.wal.generation, sizeBytes: this.wal.size, tornBytes: s.tornBytes, records: s.records };
    }

    stats() {
      return { mode: this.cfg.mode, commits: this.commits, pagesWritten: this.pagesWritten, pageReads: this.pageReads, checkpoints: this.checkpoints,
        crcFailures: this.pages.crcFailures, fallbackReads: this.pages.fallbackReads, walBytes: this.wal ? this.wal.size : 0,
        dataFileBytes: this.pages.file.size, pageCount: this.pages.pageIds().length, lastRecovery: this.recovery };
    }
  }

  // ------------------------------------------------------------------ baseline: a plain file, no protection
  class PlainFileStore {
    constructor(file, fsync) { this.file = file; this.fsync = fsync; }
    writePages(map) {
      for (const [pid, data] of map) {
        const buf = new Uint8Array(PAGE_SIZE); buf.set(data.subarray(0, PAGE_SIZE));
        writeFully(this.file, pid * PAGE_SIZE, buf, 'DATA_TORN_PAGE_WRITE');
        Fault.checkpoint('APPLY_AFTER_PAGE_WRITE');
      }
      Fault.checkpoint('APPLY_BEFORE_SYNC');
      if (this.fsync) this.file.sync();
    }
    readPage(pid) {
      const raw = this.file.readAt(pid * PAGE_SIZE, PAGE_SIZE);
      const out = new Uint8Array(PAGE_SIZE); out.set(raw);
      return out;
    }
  }

  root.MiniDB = { Trace, PAGE_SIZE, HEADER, SLOT, crc32, enc, dec, Fault, CrashError, PageNotFoundError, CorruptedPageError,
    SimFile, SimDisk, PageManager, WriteAheadLog, StorageEngine, PlainFileStore, configFor, makeReport, WAL_HEADER, b64, unb64 };
})(typeof window !== 'undefined' ? window : globalThis);
