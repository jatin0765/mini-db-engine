/* browser-api.js - the same "API" the Java backend offers (see java-engine/.../web/ApiServer.java), but answered by the
 * JavaScript engine in this page. The UI code does not care which one it talks to.
 * The simulated disk is saved in localStorage, so the database survives a page reload. */
(function (root) {
  'use strict';
  const M = root.MiniDB, L = root.MiniLab;
  const KEY = 'minidb-browser-disk-v1';
  const MAX_PAGE_ID = 63;               // the simulated disk lives in localStorage, so keep it small
  const state = { disk: null, engine: null };

  class BadRequest extends Error {}

  const engineCfg = () => M.configFor('FULL', 16);

  function load() {
    try { const raw = localStorage.getItem(KEY); if (raw) return M.SimDisk.fromJSON(JSON.parse(raw)); } catch (e) { /* start fresh */ }
    return new M.SimDisk();
  }
  function save() { try { localStorage.setItem(KEY, JSON.stringify(state.disk.toJSON())); } catch (e) { /* storage full or blocked: keep working in memory */ } }
  function ensureOpen() {
    if (!state.engine) {
      if (!state.disk) state.disk = load();
      state.engine = M.StorageEngine.open(state.disk, engineCfg());       // runs crash recovery, like the Java engine does
      save();
    }
    return state.engine;
  }

  // ---------------------------------------------------------------- helpers
  function trimLen(b) { let e = b.length; while (e > 0 && b[e - 1] === 0) e--; return e; }
  function preview(bytes) {                                   // text of a page, or null if empty/binary
    const end = trimLen(bytes);
    if (end === 0) return '';
    let t;
    try { t = new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(0, end)); } catch (e) { return null; }
    for (let i = 0; i < t.length; i++) { const c = t.charCodeAt(i); if (c < 32 && c !== 10 && c !== 9 && c !== 13) return null; }
    return t;
  }
  function textBytes(o) {
    const data = M.enc.encode(typeof o.text === 'string' ? o.text : '');
    if (data.length > M.PAGE_SIZE) throw new BadRequest('a page holds at most ' + M.PAGE_SIZE + ' bytes (this text is ' + data.length + ')');
    return data;
  }
  function intField(o, name) {
    const v = typeof o[name] === 'string' ? Number(o[name]) : o[name];
    if (!Number.isInteger(v) || v < 0) throw new BadRequest(name + ' must be a whole number >= 0');
    if (v > MAX_PAGE_ID) throw new BadRequest('the browser engine supports page ids 0-' + MAX_PAGE_ID + ' (the Java engine has no such limit)');
    return v;
  }

  function best(pid) {
    const pm = ensureOpen().pages;
    let b = null;
    for (let s = 0; s < 2; s++) {
      const r = pm.readSlot(pid, s);
      if (r.state === 'valid' && (!b || r.version > b.version)) b = { slot: s, version: r.version, data: r.data };
    }
    return b;
  }

  function pageInfo(pid) {
    const pm = ensureOpen().pages, b = best(pid);
    const slots = [0, 1].map((s) => {
      const r = pm.readSlot(pid, s);
      return { slot: s, state: r.state, version: r.state === 'valid' ? r.version : null, current: !!b && b.slot === s, detail: r.detail || null };
    });
    let text = null, binary = false, size = 0;
    if (b) {
      size = trimLen(b.data); text = preview(b.data); binary = text === null && size > 0;
      if (text !== null && text.length > 160) text = text.slice(0, 160) + '...';
    }
    return { pageId: pid, status: b ? 'valid' : 'corrupt', version: b ? b.version : null, slot: b ? b.slot : null, text, binary, size, slots };
  }
  const allPageInfos = () => ensureOpen().pageIds().map(pageInfo);

  const recoveryJson = (r) => ({ walRecordsScanned: r.walRecordsScanned, committedTransactions: r.committedTransactions,
    incompleteTransactions: r.incompleteTransactions, pagesRedone: r.pagesRedone, recordsSkipped: r.recordsSkipped,
    tornTailBytesDiscarded: r.tornTailBytesDiscarded, corruptSlotsAtOpen: r.corruptSlotsAtOpen, unrecoverablePages: r.unrecoverablePages,
    millis: r.millis, nothingToDo: r.nothingToDo, summary: r.summary });

  /** Turns the recovery trace (raw bytes) into plain JSON for the "Recovery story" page. */
  function storyJson(t) {
    if (!t) return null;
    const txt = (bytes) => {
      if (!bytes) return { text: null, binary: false };
      let p = preview(bytes);
      if (p !== null && p.length > 60) p = p.slice(0, 60) + '...';
      return { text: p, binary: p === null && trimLen(bytes) > 0 };
    };
    return {
      diskBefore: t.diskBefore.map((pg) => ({ pageId: pg.pageId, current: pg.current,
        slots: pg.slots.map((sl) => Object.assign({ slot: sl.slot, state: sl.state, version: sl.version, detail: sl.detail }, txt(sl.data))) })),
      wal: { generation: t.wal.generation, fileSize: t.wal.fileSize, tornBytes: t.wal.tornBytes,
        records: t.wal.records.map((r) => Object.assign({ lsn: r.lsn, type: r.type, txId: r.txId, pageId: r.type === 'PAGE_WRITE' ? r.pageId : null },
          r.type === 'PAGE_WRITE' ? txt(r.data) : { text: null, binary: false })) },
      txs: t.txs,
      decisions: t.decisions.map((d) => Object.assign({ pageId: d.pageId, logVersion: d.logVersion, diskVersion: d.diskVersion, action: d.action }, txt(d.data))),
      superseded: t.superseded, walCleared: t.walCleared,
    };
  }

  // ---------------------------------------------------------------- endpoints
  const routes = {
    'GET /api/health': () => ({ ok: true }),

    'GET /api/status': () => {
      const s = ensureOpen().stats();
      return { ok: true, dir: 'this browser (simulated disk, saved in localStorage)', mode: s.mode, pageCount: s.pageCount,
        stats: { commits: s.commits, pagesWritten: s.pagesWritten, pageReads: s.pageReads, checkpoints: s.checkpoints, crcFailures: s.crcFailures,
          fallbackReads: s.fallbackReads, walBytes: s.walBytes, dataFileBytes: s.dataFileBytes },
        lastRecovery: recoveryJson(s.lastRecovery) };
    },

    'GET /api/pages': () => ({ ok: true, pages: allPageInfos() }),

    'POST /api/write': (b) => {
      const pageId = intField(b, 'pageId'), data = textBytes(b), e = ensureOpen();
      const t0 = performance.now();
      e.writePage(pageId, data);
      const micros = Math.round((performance.now() - t0) * 1000);
      save();
      return { ok: true, pageId, micros, version: e.pages.currentVersion(pageId) };
    },

    'POST /api/tx': (b) => {
      if (!Array.isArray(b.writes) || !b.writes.length) throw new BadRequest('a transaction needs at least one page write');
      const ids = b.writes.map((w) => intField(w, 'pageId')), datas = b.writes.map(textBytes);
      const label = typeof b.crashPoint === 'string' && b.crashPoint ? b.crashPoint : null;
      if (!label) {
        const e = ensureOpen(), tx = e.begin();
        ids.forEach((id, i) => tx.write(id, datas[i]));
        const t0 = performance.now();
        tx.commit();
        const micros = Math.round((performance.now() - t0) * 1000);
        save();
        return { ok: true, crashed: false, committed: ids.length, micros };
      }
      return txWithCrash(ids, datas, label, b.crashKind === 'power' ? 'power' : 'process');
    },

    'POST /api/corrupt': (b) => {
      const pid = intField(b, 'pageId'), kind = b.kind === 'torn' ? 'torn' : 'bitflip';
      const bst = best(pid);
      if (!bst) throw new BadRequest('page ' + pid + ' has no intact copy to damage');
      const file = ensureOpen().pages.file;
      let message, slot;
      if (kind === 'torn') {
        slot = 1 - bst.slot;
        file.writeAt(M.PageManager.slotOffset(pid, slot), new Uint8Array(2000).fill(0x7F));
        message = 'Wrote 2000 bytes of garbage into the SPARE slot (slot ' + slot + ') - like a crash half-way through a copy-on-write update. The current copy is untouched.';
      } else {
        slot = bst.slot;
        const off = M.PageManager.slotOffset(pid, slot) + M.HEADER + 3;
        file.writeAt(off, new Uint8Array([file.readAt(off, 1)[0] ^ 0xFF]));
        message = 'Flipped one byte of page ' + pid + ' (slot ' + slot + ') directly on disk.';
      }
      file.sync(); save();
      return { ok: true, kind, slot, message };
    },

    'POST /api/verify': () => { const r = ensureOpen().verifyAll(); return Object.assign({ ok: true }, r); },
    'POST /api/checkpoint': () => { const e = ensureOpen(); e.checkpoint(); save(); return { ok: true, walBytes: e.stats().walBytes }; },

    'GET /api/wal': () => {
      const snap = ensureOpen().walSnapshot(), recs = snap.records, out = [];
      for (let i = Math.max(0, recs.length - 300); i < recs.length; i++) {
        const r = recs[i];
        let p = r.type === 'PAGE_WRITE' ? preview(r.data) : null;
        if (p !== null && p.length > 60) p = p.slice(0, 60) + '...';
        out.push({ lsn: r.lsn, type: r.type, txId: r.txId, pageId: r.type === 'PAGE_WRITE' ? r.pageId : null, bytes: r.data.length, preview: p });
      }
      return { ok: true, enabled: snap.enabled, generation: snap.generation, sizeBytes: snap.sizeBytes, tornBytes: snap.tornBytes, recordCount: recs.length, records: out };
    },

    'POST /api/reset': () => { state.engine = null; state.disk = new M.SimDisk(); ensureOpen(); return { ok: true }; },

    'GET /api/lab/points': () => {
      const points = [], live = [];
      for (const p of L.POINTS) {
        points.push({ label: p.label, what: p.what, expect: p.expect.toLowerCase(), group: 'write path' });
        if (p.name && !p.deleteWal) live.push({ label: p.label, what: p.what, expect: p.expect.toLowerCase() });
      }
      for (const rp of L.RECOVERY_POINTS) points.push({ label: rp.label, what: rp.what, expect: rp.expect.toLowerCase(), group: 'crash during recovery' });
      return { ok: true, modes: L.MODES, points, liveCrashPoints: live };
    },

    'POST /api/lab/run': (b) => L.runLab(typeof b.mode === 'string' ? b.mode : 'FULL', typeof b.label === 'string' ? b.label : '',
      b.crashKind === 'power' ? 'power' : 'process'),

    'POST /api/lab/stress': async (b) => {
      const trials = Math.max(1, Math.min(2000, Number(b.trials) || 100)), kind = ['process', 'power', 'mixed'].includes(b.crashKind) ? b.crashKind : 'process';
      const rows = [];
      for (const mode of L.MODES) {
        await new Promise((r) => setTimeout(r, 0));                 // let the page repaint between stores
        rows.push(L.runStress(mode, trials, kind, 20260921));
      }
      return { ok: true, trials, kind, rows };
    },

    'GET /api/results': () => {
      const r = root.MINIDB_RESULTS || {};
      return { ok: true, crash: r.crash || '', benchmark: r.benchmark || '', selftests: r.selftests || '' };
    },
  };

  /** The live crash: the writer dies at a named point of the commit, memory is lost, the disk stays, the engine restarts (recovery). */
  function txWithCrash(ids, datas, label, kind) {
    const p = L.POINTS.find((x) => x.label === label && x.name && !x.deleteWal);
    if (!p) throw new BadRequest('unknown crash point: ' + label);
    const eng = ensureOpen();
    const before = allPageInfos();
    eng.checkpoint();                                                   // start from an empty log, like a freshly restarted writer
    const savedCfg = eng.cfg;
    eng.cfg = Object.assign({}, savedCfg, { checkpointEvery: 1 });     // so that every crash point of the commit path is reachable

    let crashed = false;
    M.Fault.arm(p.name, p.after);
    try { const tx = eng.begin(); ids.forEach((id, i) => tx.write(id, datas[i])); tx.commit(); }
    catch (e) { if (e instanceof M.CrashError) crashed = true; else { M.Fault.disarm(); eng.cfg = savedCfg; throw e; } }
    M.Fault.disarm();

    if (crashed) { state.engine = null; state.disk.crash(kind); }       // the process is dead; on power loss unsynced writes are lost too
    else eng.cfg = savedCfg;
    let e2;
    M.Trace.on = true;                                                  // record what recovery sees and decides (for the Recovery story page)
    try { e2 = ensureOpen(); } finally { M.Trace.on = false; }          // restart -> crash recovery runs here
    const after = allPageInfos();

    let applied = 0, unchanged = 0;
    ids.forEach((id) => {
      const b = best(id), afterV = b ? b.version : -1, bi = before.find((x) => x.pageId === id), beforeV = bi && bi.version !== null ? bi.version : -1;
      if (afterV > beforeV) applied++;
      if (afterV === beforeV) unchanged++;
    });
    const outcome = !crashed ? 'not_crashed' : applied === ids.length ? 'applied' : unchanged === ids.length ? 'rolled_back' : 'partial';
    const expectationMet = p.expect === 'NEW' ? outcome === 'applied' : p.expect === 'OLD' ? outcome === 'rolled_back' : (outcome === 'applied' || outcome === 'rolled_back');
    save();
    return { ok: true, crashed, label: p.label, what: p.what, expect: p.expect.toLowerCase(), outcome, consistent: outcome !== 'partial', expectationMet,
      childOutput: crashed ? 'CRASHPOINT ' + p.name + '   (simulated ' + (kind === 'power' ? 'power loss' : 'kill -9') + ')' : 'DONE',
      recovery: recoveryJson(e2.recovery), story: crashed ? storyJson(e2.recovery.trace) : null, before, after, kind, simulated: true };
  }

  root.BrowserApi = {
    async call(method, path, body) {
      const key = method + ' ' + path;
      let fn = routes[key];
      let arg = body || {};
      if (!fn && method === 'GET' && path.startsWith('/api/page/')) {
        const id = Number(path.slice('/api/page/'.length));
        fn = () => readPage(id);
      }
      if (!fn) return { ok: false, error: 'unknown endpoint: ' + key };
      try { return await fn(arg); }
      catch (e) {
        if (e instanceof BadRequest) return { ok: false, error: e.message };
        if (e && e.kind) return { ok: false, kind: e.kind, error: e.message };
        console.error(e);
        return { ok: false, error: String(e && e.message ? e.message : e) };
      }
    },
  };

  function readPage(pid) {
    const e = ensureOpen(), before = e.stats().fallbackReads;
    try {
      const r = e.readPage(pid), t = preview(r.data);
      return { ok: true, pageId: pid, text: t, binary: t === null && trimLen(r.data) > 0, size: trimLen(r.data), version: r.version,
        slot: e.pages.currentSlot(pid), fallback: e.stats().fallbackReads > before };
    } catch (ex) {
      if (ex.kind === 'corrupt') return { ok: false, kind: 'corrupt', error: ex.message, expectedChecksum: ex.expected, actualChecksum: ex.actual };
      if (ex.kind === 'missing') return { ok: false, kind: 'missing', error: ex.message };
      throw ex;
    }
  }
})(window);
