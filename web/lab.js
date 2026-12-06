/* lab.js - the crash-test harness in JavaScript (same scenarios as CrashTestHarness.java).
 * A "process" that is killed = an exception at a named crash point; the disk bytes stay. Works in the browser and in node. */
(function (root) {
  'use strict';
  const M = root.MiniDB;
  const { Fault, CrashError, StorageEngine, PlainFileStore, SimDisk, configFor, PAGE_SIZE } = M;
  const PAGES = 4;
  const MODES = ['PLAIN', 'CRC_ONLY', 'COW_ONLY', 'WAL_ONLY', 'FULL'];

  const POINTS = [
    { label: 'WAL_BEFORE_APPEND', name: 'WAL_BEFORE_APPEND', after: 1, expect: 'OLD', deleteWal: false, what: 'dies before anything of the transaction is logged' },
    { label: 'WAL_TORN_RECORD', name: 'WAL_TORN_RECORD', after: 2, expect: 'OLD', deleteWal: false, what: 'a WAL record is only half written (torn log write)' },
    { label: 'WAL_BEFORE_COMMIT_RECORD', name: 'WAL_BEFORE_COMMIT_RECORD', after: 1, expect: 'OLD', deleteWal: false, what: 'all page records logged, COMMIT record missing' },
    { label: 'WAL_AFTER_COMMIT_BEFORE_SYNC', name: 'WAL_AFTER_COMMIT_BEFORE_SYNC', after: 1, expect: 'EITHER', deleteWal: false, what: "COMMIT record written, not yet fsync'ed" },
    { label: 'WAL_AFTER_SYNC', name: 'WAL_AFTER_SYNC', after: 1, expect: 'NEW', deleteWal: false, what: 'commit durable in the WAL, data file untouched' },
    { label: 'DATA_TORN_PAGE_WRITE', name: 'DATA_TORN_PAGE_WRITE', after: 2, expect: 'NEW', deleteWal: false, what: '2nd page only half written in the data file (torn page)' },
    { label: 'DATA_TORN_PAGE_WRITE + WAL lost', name: 'DATA_TORN_PAGE_WRITE', after: 2, expect: 'PAGE_ATOMIC', deleteWal: true, what: 'same torn page, and the WAL file is destroyed afterwards' },
    { label: 'APPLY_AFTER_PAGE_WRITE', name: 'APPLY_AFTER_PAGE_WRITE', after: 2, expect: 'NEW', deleteWal: false, what: '2 of 4 pages already updated, 2 still old' },
    { label: 'APPLY_BEFORE_SYNC', name: 'APPLY_BEFORE_SYNC', after: 1, expect: 'NEW', deleteWal: false, what: "all 4 pages written, data file not yet fsync'ed" },
    { label: 'APPLY_DONE_BEFORE_CHECKPOINT', name: 'APPLY_DONE_BEFORE_CHECKPOINT', after: 1, expect: 'NEW', deleteWal: false, what: 'everything applied, WAL not yet emptied' },
    { label: 'CHECKPOINT_AFTER_TRUNCATE', name: 'CHECKPOINT_AFTER_TRUNCATE', after: 1, expect: 'NEW', deleteWal: false, what: 'dies in the middle of emptying the WAL' },
    { label: '(control: no crash)', name: null, after: 1, expect: 'NEW', deleteWal: false, what: 'update runs to completion - sanity check of the harness' },
  ];

  const RECOVERY_POINTS = [
    { label: 'RECOVERY: crash after 2 of 4 pages replayed', phase1: ['WAL_AFTER_SYNC', 1], crashes: [['APPLY_AFTER_PAGE_WRITE', 2]], expect: 'NEW',
      what: 'commit durable in the WAL, then recovery itself is killed half-way through the replay' },
    { label: 'RECOVERY: torn page write during replay', phase1: ['WAL_AFTER_SYNC', 1], crashes: [['DATA_TORN_PAGE_WRITE', 2]], expect: 'NEW',
      what: 'recovery is killed while re-writing the 2nd page, leaving it half written' },
    { label: "RECOVERY: crash before the replayed pages are fsync'ed", phase1: ['WAL_AFTER_SYNC', 1], crashes: [['APPLY_BEFORE_SYNC', 1]], expect: 'NEW',
      what: 'all pages replayed, recovery killed before fsync' },
    { label: 'RECOVERY: crash before the WAL is emptied', phase1: ['WAL_AFTER_SYNC', 1], crashes: [['RECOVERY_BEFORE_CHECKPOINT', 1]], expect: 'NEW',
      what: 'replay finished, recovery killed before it emptied the log' },
    { label: 'RECOVERY: crash while emptying the WAL', phase1: ['WAL_AFTER_SYNC', 1], crashes: [['CHECKPOINT_AFTER_TRUNCATE', 1]], expect: 'NEW',
      what: 'recovery killed in the middle of truncating the log' },
    { label: 'RECOVERY: crash right after dropping a torn log tail', phase1: ['WAL_TORN_RECORD', 2], crashes: [['RECOVERY_AFTER_TAIL_TRUNCATE', 1]], expect: 'OLD',
      what: 'a half-written log record was cut off, then recovery is killed; the update must still vanish' },
    { label: 'RECOVERY: three crashes in a row', phase1: ['WAL_AFTER_SYNC', 1], crashes: [['APPLY_AFTER_PAGE_WRITE', 1], ['APPLY_AFTER_PAGE_WRITE', 1]], expect: 'NEW',
      what: 'the first two recovery attempts are both killed after one page; the third one finishes the job' },
  ];

  // ------------------------------------------------------------------ workload: 4 pages, generation g = all pages hold the number g
  function pageContent(gen) {
    const b = new Uint8Array(PAGE_SIZE), dv = new DataView(b.buffer);
    for (let i = 0; i < PAGE_SIZE / 8; i++) { dv.setUint32(i * 8, Math.floor(gen / 4294967296)); dv.setUint32(i * 8 + 4, gen >>> 0); }
    return b;
  }
  function decode(page) {           // generation stored in a page, or -1 if the page is torn
    const dv = new DataView(page.buffer, page.byteOffset, page.length);
    const hi = dv.getUint32(0), lo = dv.getUint32(4);
    for (let i = 1; i < PAGE_SIZE / 8; i++) if (dv.getUint32(i * 8) !== hi || dv.getUint32(i * 8 + 4) !== lo) return -1;
    return hi * 4294967296 + lo;
  }

  function openStore(mode, disk, cp) {
    if (mode === 'PLAIN') {
      const s = new PlainFileStore(disk.files.plain, true);
      return { commit(g) { const m = new Map(); for (let i = 0; i < PAGES; i++) m.set(i, pageContent(g)); s.writePages(m); }, close() {} };
    }
    const e = StorageEngine.open(disk, configFor(mode, cp));
    return { engine: e, commit(g) { const tx = e.begin(); for (let i = 0; i < PAGES; i++) tx.write(i, pageContent(g)); tx.commit(); }, close() { e.close(); } };
  }
  function commitGeneration(mode, disk, g, cp) { const s = openStore(mode, disk, cp); s.commit(g); s.close(); }

  /** Re-opens the store (= restart, runs recovery) and classifies what it finds. */
  function verify(mode, disk) {
    Fault.disarm();
    const gens = [];
    let recovery = '';
    try {
      if (mode === 'PLAIN') {
        const s = new PlainFileStore(disk.files.plain, false);
        for (let i = 0; i < PAGES; i++) gens.push(decode(s.readPage(i)));
      } else {
        const e = StorageEngine.open(disk, configFor(mode, 1));
        recovery = e.recovery.summary;
        for (let i = 0; i < PAGES; i++) {
          try { gens.push(decode(e.readPage(i).data)); }
          catch (ex) { if (ex.kind) return { kind: 'DETECTED', generation: -1, generations: gens, detail: 'page ' + i + ': ' + ex.message, recovery }; throw ex; }
        }
      }
    } catch (ex) {
      return { kind: 'OPEN_FAILED', generation: -1, generations: gens, detail: String(ex.message || ex), recovery };
    }
    if (gens.some((g) => g < 0)) return { kind: 'TORN_SILENT', generation: -1, generations: gens, detail: 'a page contains two different generations', recovery };
    const same = gens.every((g) => g === gens[0]);
    return { kind: same ? 'CONSISTENT' : 'MIXED', generation: same ? gens[0] : -1, generations: gens, detail: '', recovery };
  }

  function classify(v, expect) {
    const g = v.generation;
    switch (v.kind) {
      case 'CONSISTENT': {
        const which = g === 1 ? 'old' : g === 2 ? 'new' : 'gen' + g;
        const ok = expect === 'OLD' ? g === 1 : expect === 'NEW' ? g === 2 : (g === 1 || g === 2);
        return { text: ok ? 'OK(' + which + ')' : 'WRONG(' + which + ')', ok, reached: true, verdict: v };
      }
      case 'MIXED': { const ok = expect === 'PAGE_ATOMIC'; return { text: ok ? 'MIXED(pages intact)' : 'MIXED', ok, reached: true, verdict: v }; }
      case 'TORN_SILENT': return { text: 'TORN(silent)', ok: false, reached: true, verdict: v };
      case 'DETECTED': return { text: 'DETECTED(lost)', ok: false, reached: true, verdict: v };
      default: return { text: 'OPEN FAILED', ok: false, reached: true, verdict: v };
    }
  }

  /** Runs `body` with a crash armed; returns true if the "process" died (CrashError), false if it finished. */
  function killed(name, after, body) {
    Fault.arm(name, after);
    try { body(); return false; }
    catch (e) { if (e instanceof CrashError) return true; throw e; }
    finally { Fault.disarm(); }
  }

  function runCell(mode, p, kind, rnd) {
    const disk = new SimDisk();
    commitGeneration(mode, disk, 1, 1);
    let crashed = false;
    if (p.name === null) commitGeneration(mode, disk, 2, 1);
    else {
      crashed = killed(p.name, p.after, () => commitGeneration(mode, disk, 2, 1));
      if (!crashed) return { text: 'n/a', ok: true, reached: false, verdict: null };
      disk.crash(kind, rnd);
    }
    if (p.deleteWal) disk.deleteWal();
    return classify(verify(mode, disk), p.expect);
  }

  function runRecoveryCell(mode, rp, kind, rnd) {
    const disk = new SimDisk();
    commitGeneration(mode, disk, 1, 1);
    if (!killed(rp.phase1[0], rp.phase1[1], () => commitGeneration(mode, disk, 2, 1))) return { text: 'n/a', ok: true, reached: false, verdict: null };
    disk.crash(kind, rnd);
    for (const [name, after] of rp.crashes) {
      if (!killed(name, after, () => openStore(mode, disk, 1).close())) return { text: 'RECOVERY NOT INTERRUPTED', ok: false, reached: true, verdict: null };
      disk.crash(kind, rnd);
    }
    return classify(verify(mode, disk), rp.expect);
  }

  /** One scenario, shaped like the answer of the Java backend's /api/lab/run. */
  function runLab(mode, label, kind, rnd) {
    let cell, what, expect;
    const p = POINTS.find((x) => x.label === label);
    if (p) { cell = runCell(mode, p, kind || 'process', rnd); what = p.what; expect = p.expect; }
    else {
      const rp = RECOVERY_POINTS.find((x) => x.label === label);
      if (!rp) throw new Error('unknown scenario: ' + label);
      cell = runRecoveryCell(mode, rp, kind || 'process', rnd); what = rp.what; expect = rp.expect;
    }
    const v = cell.verdict;
    return { ok: true, mode, label, what, expect: expect.toLowerCase(), reached: cell.reached, outcome: cell.text, passed: cell.ok,
      generations: v ? v.generations : [], detail: v ? v.detail : '', recovery: v ? v.recovery : '' };
  }

  // ------------------------------------------------------------------ random crash stress
  function mulberry32(a) { return function () { a |= 0; a = (a + 0x6D2B79F5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; }; }

  /** Commits generation after generation and crashes at a RANDOM crash point (torn writes included); then restarts and checks
   *  (a) all pages consistent and (b) every commit that had returned is still there. kind: 'process' | 'power' | 'mixed'. */
  function runStress(mode, trials, kind, seed) {
    const rnd = mulberry32(seed || 20260921);
    const res = { mode, trials, consistent: 0, mixed: 0, torn: 0, detected: 0, openFailed: 0, lost: 0 };
    for (let t = 0; t < trials; t++) {
      const disk = new SimDisk();
      commitGeneration(mode, disk, 1, 4);
      const store = openStore(mode, disk, 4);
      let lastAck = 1, died = false;
      Fault.armRandom(1 + Math.floor(rnd() * 150));
      try { for (let g = 2; g < 5000; g++) { store.commit(g); lastAck = g; } }
      catch (e) { if (!(e instanceof CrashError)) { Fault.disarm(); throw e; } died = true; }
      Fault.disarm();
      const k = kind === 'mixed' ? (rnd() < 0.5 ? 'power' : 'process') : kind;
      if (died) disk.crash(k, rnd);
      const v = verify(mode, disk);
      if (v.kind === 'CONSISTENT') { res.consistent++; if (v.generation < lastAck) res.lost++; }
      else if (v.kind === 'MIXED') res.mixed++;
      else if (v.kind === 'TORN_SILENT') res.torn++;
      else if (v.kind === 'DETECTED') res.detected++;
      else res.openFailed++;
    }
    return res;
  }

  root.MiniLab = { MODES, POINTS, RECOVERY_POINTS, runLab, runCell, runRecoveryCell, runStress, verify, commitGeneration, openStore, pageContent, decode, mulberry32 };
})(typeof window !== 'undefined' ? window : globalThis);
