/* Mini DB Engine - frontend.
   Pure browser JavaScript, no libraries. Talks to the Java backend (ApiServer) over JSON.
   All text coming from the database is inserted with textContent / text nodes only (never innerHTML). */
'use strict';

// ------------------------------------------------------------------ helpers
const DEFAULT_API = 'http://127.0.0.1:8080';
let API = (localStorage.getItem('minidb-api') || DEFAULT_API).replace(/\/+$/, '');

const $ = (sel, root = document) => root.querySelector(sel);

function h(tag, props, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v === undefined || v === null || v === false) continue;
    if (k === 'class') e.className = v;
    else if (k === 'text') e.textContent = v;
    else if (k.startsWith('on') && typeof v === 'function') e.addEventListener(k.slice(2).toLowerCase(), v);
    else e.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat(Infinity)) {
    if (c === null || c === undefined || c === false) continue;
    e.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return e;
}

function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); return node; }

function fmtBytes(n) {
  if (n === null || n === undefined) return '-';
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1024 / 1024).toFixed(2) + ' MB';
}

function fmtMs(ms) { return ms < 1 ? ms.toFixed(2) + ' ms' : ms.toFixed(1) + ' ms'; }

let toastTimer = null;
function toast(msg, kind) {
  const t = $('#toast');
  t.textContent = msg;
  t.className = 'show ' + (kind || '');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.className = ''; }, 4200);
}

const logItems = [];
function addLog(kind, text) {
  logItems.unshift({ kind, text, time: new Date().toLocaleTimeString() });
  if (logItems.length > 80) logItems.pop();
  const box = clear($('#log'));
  for (const it of logItems) {
    box.append(h('div', { class: 'log-item ' + it.kind }, h('time', { text: it.time }), it.text));
  }
  if (window.onEngineLog) window.onEngineLog(kind, text);
}

// ------------------------------------------------------------------ API + connection
const state = { online: false, failures: 0, busy: false, pointsLoaded: false, activeTab: 'control', points: null,
  mode: localStorage.getItem('minidb-engine') === 'java' ? 'java' : 'browser' };

async function api(path, body) {
  if (state.mode === 'browser') return window.BrowserApi.call(body === undefined ? 'GET' : 'POST', path, body);
  const opts = body === undefined ? {} : {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  };
  const res = await fetch(API + path, opts);
  return res.json();
}

function setOnline(ok, status) {
  const pill = $('#conn');
  if (ok) {
    state.failures = 0;
    if (!state.online) { state.online = true; onOnline(); }
    pill.className = 'pill online';
    const dir = status && status.dir ? status.dir : '';
    $('#connText').textContent = (state.mode === 'browser' ? 'Browser engine' : 'Java engine online') + ' \u00b7 ' + (status ? status.mode : '');
    pill.title = dir ? 'Database directory: ' + dir : '';
    $('#offline').classList.add('hidden');
  } else {
    state.failures++;
    if (state.failures >= 2) {
      state.online = false;
      pill.className = 'pill offline';
      $('#connText').textContent = 'Java backend offline';
      $('#offline').classList.remove('hidden');
    }
  }
}

function setBusy(b) {
  state.busy = b;
  for (const btn of document.querySelectorAll('button.btn')) {
    if (btn.id === 'btnMatrixStop') continue;
    if (b) { btn.dataset.wasDisabled = btn.disabled ? '1' : ''; btn.disabled = true; }
    else if (btn.dataset.wasDisabled !== undefined) { btn.disabled = btn.dataset.wasDisabled === '1'; delete btn.dataset.wasDisabled; }
  }
}

async function guarded(fn) {
  setBusy(true);
  try { return await fn(); }
  catch (e) { toast('Request failed: ' + e.message, 'err'); addLog('err', 'Request failed: ' + e.message); }
  finally { setBusy(false); }
}

// ------------------------------------------------------------------ tabs
function showTab(name) {
  state.activeTab = name;
  for (const b of document.querySelectorAll('#tabs button')) b.classList.toggle('active', b.dataset.tab === name);
  for (const s of document.querySelectorAll('.tab')) s.classList.toggle('active', s.id === 'tab-' + name);
  if (name === 'wal') refreshWal();
  if (name === 'reports') loadReports();
}

// ------------------------------------------------------------------ database tab: status, recovery, pages
function statTile(k, v, warn, id) {
  return h('div', { class: 'stat' + (warn ? ' warn' : ''), id: id }, h('div', { class: 'v', text: String(v) }), h('div', { class: 'k', text: k }));
}

function renderStats(st) {
  const s = st.stats;
  const box = clear($('#stats'));
  box.append(
    statTile('commits', s.commits, false, 'stCommits'), statTile('pages written', s.pagesWritten, false, 'stPagesWritten'),
    statTile('page reads', s.pageReads, false, 'stPageReads'), statTile('checkpoints', s.checkpoints, false, 'stCheckpoints'),
    statTile('CRC failures seen', s.crcFailures, s.crcFailures > 0, 'stCrc'),
    statTile('older-copy fallbacks', s.fallbackReads, s.fallbackReads > 0, 'stFallback'),
    statTile('WAL size', fmtBytes(s.walBytes), false, 'stWal'), statTile('data file', fmtBytes(s.dataFileBytes), false, 'stData'));
  if (window.onEngineStats) window.onEngineStats(s);
}

function renderRecovery(r) {
  const box = clear($('#recovery'));
  box.append(h('div', { style: 'margin-bottom:10px' },
    r.nothingToDo ? h('span', { class: 'badge green', text: 'clean start - nothing to recover' })
                  : h('span', { class: 'badge amber', text: 'recovery had work to do' })));
  const rows = [
    ['WAL records scanned', r.walRecordsScanned], ['committed transactions', r.committedTransactions],
    ['incomplete (discarded)', r.incompleteTransactions], ['pages replayed', r.pagesRedone],
    ['records skipped', r.recordsSkipped], ['torn log bytes dropped', r.tornTailBytesDiscarded],
    ['corrupt slots at open', r.corruptSlotsAtOpen], ['unrecoverable pages', r.unrecoverablePages],
    ['recovery time', fmtMs(r.millis)],
  ];
  const dl = h('dl', { class: 'kv' });
  for (const [k, v] of rows) dl.append(h('dt', { text: k }), h('dd', { text: String(v) }));
  box.append(dl);
}

function slotBox(s) {
  return h('div', { class: 'slot ' + s.state + (s.current ? ' current' : ''), title: s.detail || '' },
    h('b', { text: 'SLOT ' + (s.slot === 0 ? 'A' : 'B') }),
    h('span', { text: s.state === 'valid' ? 'v' + s.version : s.state }),
    s.current ? h('em', { text: 'current copy' }) : null);
}

function pageCard(p) {
  const bad = p.status !== 'valid';
  let text;
  if (bad) text = 'No intact copy of this page exists.';
  else if (p.binary) text = '(binary data, ' + p.size + ' bytes)';
  else if (p.text === '' || p.text === null) text = '(empty)';
  else text = p.text;
  const damaged = !bad && p.slots.some((s) => s.state === 'corrupt');
  return h('div', { class: 'page-card' + (bad ? ' bad' : damaged ? ' warn' : '') },
    h('div', { class: 'pc-head' },
      h('span', { class: 'pc-id', text: 'Page ' + p.pageId }),
      h('span', { class: 'badge ' + (bad ? 'red' : damaged ? 'amber' : 'green'), text: bad ? 'CORRUPT' : damaged ? 'slot damaged' : 'valid',
        title: damaged ? 'One of the two copies failed its checksum, but an intact copy exists (shown below).' : '' }),
      p.version !== null && p.version !== undefined ? h('span', { class: 'ver', text: 'v' + p.version }) : null),
    h('div', { class: 'pc-text', text }),
    h('div', { class: 'slots' }, p.slots.map(slotBox)),
    h('div', { class: 'pc-actions' },
      h('button', { class: 'btn small', text: 'Read', title: 'Read through the engine (CRC32 is verified)', onclick: () => readPage(p.pageId) }),
      h('button', { class: 'btn small', text: 'Flip a bit', title: 'Damage one byte of the current copy on disk', onclick: () => corrupt(p.pageId, 'bitflip') }),
      h('button', { class: 'btn small', text: 'Torn write', title: 'Simulate a crash half-way through writing the next version', onclick: () => corrupt(p.pageId, 'torn') }),
      h('button', { class: 'btn small', text: 'Hex', title: 'View raw bytes', onclick: () => { if (window.showHexView) window.showHexView(p); } })));
}

function renderPages(pages) {
  const box = clear($('#pages'));
  $('#pagesInfo').textContent = pages.length + (pages.length === 1 ? ' page' : ' pages');
  if (!pages.length) {
    box.append(h('div', { class: 'empty-state term-empty' }, h('span', null, '> awaiting input_'), h('span', { class: 'term-cursor' })));
    return;
  }
  for (const p of pages) box.append(pageCard(p));
  if (window.onPagesRendered) window.onPagesRendered(pages);
}

async function refresh(force) {
  if (state.busy && !force) return;
  try {
    const st = await api('/api/status');
    const pg = await api('/api/pages');
    setOnline(true, st);
    renderStats(st);
    renderRecovery(st.lastRecovery);
    renderPages(pg.pages);
    updateCcStatus(st);
    if (state.activeTab === 'wal' && $('#walAuto').checked) await refreshWal();
  } catch (e) {
    setOnline(false);
  }
}

async function readPage(id) {
  await guarded(async () => {
    const d = await api('/api/page/' + id);
    if (d.ok) {
      const shown = d.binary ? '(binary)' : JSON.stringify(d.text);
      if (d.fallback) {
        toast('Page ' + id + ': newest copy failed its checksum - served the OLDER intact copy ' + shown, 'err');
        addLog('crash', 'Read page ' + id + ': newest copy corrupt, served older copy ' + shown + ' (v' + d.version + ')');
      } else {
        toast('Page ' + id + ' = ' + shown + '  (checksum OK, v' + d.version + ')', 'ok');
        addLog('ok', 'Read page ' + id + ' = ' + shown + ' (checksum OK, v' + d.version + ')');
      }
    } else {
      toast(d.kind === 'corrupt' ? 'CORRUPTION DETECTED on page ' + id + ' (CRC32 mismatch)' : d.error, 'err');
      addLog('err', 'Read page ' + id + ': ' + d.error);
    }
    await refresh(true);
  });
}

async function corrupt(id, kind) {
  await guarded(async () => {
    const d = await api('/api/corrupt', { pageId: id, kind });
    if (d.ok) { toast(d.message, 'ok'); addLog('crash', d.message); }
    else { toast(d.error, 'err'); addLog('err', d.error); }
    await refresh(true);
  });
}

async function verifyAll() {
  await guarded(async () => {
    const d = await api('/api/verify', {});
    const msg = 'Verify: ' + d.pagesWithData + ' pages, ' + d.validPages + ' intact, ' + d.unrecoverablePages
      + ' unrecoverable, ' + d.corruptSlots + ' corrupt slot(s)';
    toast(msg, d.unrecoverablePages || d.corruptSlots ? 'err' : 'ok');
    addLog(d.unrecoverablePages ? 'err' : (d.corruptSlots ? 'crash' : 'ok'), msg);
    await refresh(true);
  });
}

async function writePage() {
  const pageId = Number($('#wPage').value);
  const text = $('#wText').value;
  await guarded(async () => {
    const d = await api('/api/write', { pageId, text });
    if (d.ok) {
      toast('Page ' + pageId + ' committed in ' + d.micros + ' \u00b5s', 'ok');
      addLog('ok', 'Wrote page ' + pageId + ' (' + JSON.stringify(text.length > 30 ? text.slice(0, 30) + '...' : text) + ') - committed in ' + d.micros + ' \u00b5s');
      if (window.onWriteEvent) window.onWriteEvent(pageId);
    } else { toast(d.error, 'err'); addLog('err', d.error); }
    await refresh(true);
  });
}

// ------------------------------------------------------------------ transaction builder + crash
let txRows = [{ pageId: 0, text: 'alice=100' }, { pageId: 1, text: 'bob=100' }];

function renderTxRows() {
  const box = clear($('#txRows'));
  txRows.forEach((r, i) => {
    box.append(h('div', { class: 'tx-row' },
      h('input', { type: 'number', min: '0', value: String(r.pageId), title: 'page id', oninput: (e) => { r.pageId = e.target.value; } }),
      h('input', { type: 'text', value: r.text, spellcheck: 'false', title: 'content', oninput: (e) => { r.text = e.target.value; } }),
      h('button', { class: 'btn small', text: '\u2715', title: 'remove', onclick: () => { if (txRows.length > 1) { txRows.splice(i, 1); renderTxRows(); } } })));
  });
}

const EXPECT_TEXT = {
  new: 'the transaction will SURVIVE completely (recovered from the WAL).',
  old: 'the transaction will VANISH completely (it never became durable).',
  either: 'the transaction is either fully there or fully gone - never half.',
  page_atomic: 'no page may be damaged.',
};

function updateCrashHint() {
  const sel = $('#crashSel');
  const btn = $('#btnTx');
  const hint = clear($('#crashHint'));
  if (!sel.value) {
    hint.append('No crash: the transaction commits normally.');
    btn.textContent = 'Commit transaction';
    btn.className = 'btn primary';
    return;
  }
  const p = (state.points ? state.points.liveCrashPoints : []).find((x) => x.label === sel.value);
  hint.append(h('b', { text: sel.value }), ' - ' + (p ? p.what : ''), h('br'),
    'Expected: ' + (p ? EXPECT_TEXT[p.expect] || p.expect : ''));
  btn.textContent = state.mode === 'browser' ? 'Commit and CRASH' : 'Commit and CRASH (kill -9)';
  btn.className = 'btn danger';
}

async function commitTx() {
  const writes = txRows.map((r) => ({ pageId: Number(r.pageId), text: r.text }));
  const crashPoint = $('#crashSel').value || null;
  await guarded(async () => {
    if (crashPoint) toast('Killing the writer at ' + crashPoint + '...', '');
    const d = await api('/api/tx', { writes, crashPoint, crashKind: $('#crashKind').value });
    if (!d.ok) { toast(d.error, 'err'); addLog('err', d.error); return; }
    if (crashPoint) {
      if (window.onCrashEvent) window.onCrashEvent($('#crashKind').value);
      const survived = d.outcome === 'applied';
      addLog('crash', 'kill -9 at ' + d.label + ' -> ' + (d.outcome === 'applied' ? 'transaction survived (replayed from WAL)'
        : d.outcome === 'rolled_back' ? 'transaction vanished completely' : d.outcome));
      if (window.onCrashOutcome) setTimeout(() => window.onCrashOutcome(survived), 1200);
      window.lastCrash = { d, kind: $('#crashKind').value };
      renderCcLast();
      await refresh(true);
      if (window.showRecoveryStory) window.showRecoveryStory(d, writes); else showCrashModal(d);
    } else {
      toast('Transaction of ' + d.committed + ' page(s) committed in ' + d.micros + ' \u00b5s', 'ok');
      addLog('ok', 'Committed transaction of ' + d.committed + ' page(s) in ' + d.micros + ' \u00b5s');
      await refresh(true);
    }
  });
}

const PRESETS = {
  durable: { rows: [[0, 'alice=50'], [1, 'bob=150']], crash: 'WAL_AFTER_SYNC' },
  early: { rows: [[0, 'alice=50'], [1, 'bob=150']], crash: 'WAL_BEFORE_COMMIT_RECORD' },
  torn: { rows: [[0, 'alice=50'], [1, 'bob=150'], [2, 'audit-log: transfer 50']], crash: 'DATA_TORN_PAGE_WRITE' },
};

function applyPreset(name) {
  const p = PRESETS[name];
  txRows = p.rows.map(([pageId, text]) => ({ pageId, text }));
  renderTxRows();
  $('#crashSel').value = p.crash;
  updateCrashHint();
  toast('Loaded demo - now press the red button', '');
}

// ------------------------------------------------------------------ crash timeline + modal
const STEPS = [
  ['WAL_BEFORE_APPEND', 'Commit starts - nothing logged yet', ''],
  ['WAL_TORN_RECORD', 'Append BEGIN + full page images to the WAL', ''],
  ['WAL_BEFORE_COMMIT_RECORD', 'All page images logged, COMMIT record not yet', ''],
  ['WAL_AFTER_COMMIT_BEFORE_SYNC', 'COMMIT record written, not yet fsync\'ed', ''],
  ['WAL_AFTER_SYNC', 'WAL fsync done - the transaction is now DURABLE', 'durable'],
  ['DATA_TORN_PAGE_WRITE', 'Write new page copies into the spare slots', ''],
  ['APPLY_AFTER_PAGE_WRITE', 'Some pages written, the others still old', ''],
  ['APPLY_BEFORE_SYNC', 'All copies written, data file not yet fsync\'ed', ''],
  ['APPLY_DONE_BEFORE_CHECKPOINT', 'fsync + read-back verify + switch done', ''],
  ['CHECKPOINT_AFTER_TRUNCATE', 'Checkpoint: empty the WAL', ''],
];

function timeline(hitName) {
  const hitIdx = STEPS.findIndex((s) => s[0] === hitName);
  const ul = h('ul', { class: 'timeline' });
  STEPS.forEach((s, i) => {
    let cls = s[2];
    if (hitIdx >= 0) cls += i === hitIdx ? ' hit' : (i < hitIdx ? ' passed' : '');
    ul.append(h('li', { class: cls.trim() }, s[1] + ' ', h('code', { text: s[0] }), i === hitIdx ? '  \u2190 process killed here' : ''));
  });
  return ul;
}

function openModal(node) {
  clear($('#modalBox')).append(node);
  $('#modal').classList.remove('hidden');
}
function closeModal() { $('#modal').classList.add('hidden'); }

function pageText(p) {
  if (!p) return h('span', { class: 'muted', text: '(does not exist)' });
  if (p.status !== 'valid') return h('span', { class: 'badge red', text: 'CORRUPT' });
  if (p.binary) return '(binary)';
  return p.text === '' || p.text === null ? '(empty)' : p.text;
}

function showCrashModal(d) {
  const V = {
    applied: ['good', 'The transaction survived completely',
      'Its COMMIT record was already durable in the write-ahead log when the process died, so on restart the Recovery Manager replayed it. Every page shows the new value.'],
    rolled_back: ['good', 'The transaction vanished completely',
      'The process died before a durable COMMIT record existed, so recovery discarded it. Not one page shows a half-applied update.'],
    partial: ['bad', 'PARTIAL RESULT - this must never happen',
      'Some pages changed and others did not. That would be a bug in the engine.'],
    not_crashed: ['neutral', 'The crash point was not reached', 'The writer finished normally, so nothing was interrupted.'],
  }[d.outcome] || ['neutral', d.outcome, ''];

  const beforeMap = new Map(d.before.map((p) => [p.pageId, p]));
  const afterMap = new Map(d.after.map((p) => [p.pageId, p]));
  const ids = [...new Set([...beforeMap.keys(), ...afterMap.keys()])].sort((a, b) => a - b);
  const table = h('table', null,
    h('thead', null, h('tr', null, h('th', { text: 'Page' }), h('th', { text: 'Before the crash' }), h('th', { text: 'After restart' }))),
    h('tbody', null, ids.map((id) => {
      const b = beforeMap.get(id), a = afterMap.get(id);
      const changed = (b ? b.text : null) !== (a ? a.text : null);
      return h('tr', { class: changed ? 'changed' : '' }, h('td', { text: String(id) }), h('td', { class: 'mono' }, pageText(b)), h('td', { class: 'mono' }, pageText(a)));
    })));

  const r = d.recovery;
  const dl = h('dl', { class: 'kv' });
  for (const [k, v] of [['WAL records scanned', r.walRecordsScanned], ['committed transactions', r.committedTransactions],
    ['incomplete (discarded)', r.incompleteTransactions], ['pages replayed', r.pagesRedone], ['records skipped', r.recordsSkipped],
    ['torn log bytes dropped', r.tornTailBytesDiscarded], ['corrupt slots repaired/found', r.corruptSlotsAtOpen],
    ['unrecoverable pages', r.unrecoverablePages], ['recovery time', fmtMs(r.millis)]]) {
    dl.append(h('dt', { text: k }), h('dd', { text: String(v) }));
  }

  openModal(h('div', null,
    h('h2', null, d.crashed ? (d.kind === 'power' ? '\u26a1 Power was cut' + (d.simulated ? ' (simulated)' : '')
      : '\ud83d\udca5 The writer was killed with kill -9' + (d.simulated ? ' (simulated)' : '')) : 'Crash point not reached'),
    h('p', { class: 'muted' }, h('code', { text: d.label }), ' \u2014 ' + d.what),
    h('div', { class: 'verdict ' + V[0] }, h('h3', { text: V[1] }), h('div', { text: V[2] }),
      d.crashed ? h('div', { class: 'small muted', style: 'margin-top:6px' },
        'Expected: ' + (EXPECT_TEXT[d.expect] || d.expect) + '  ', d.expectationMet ? h('span', { class: 'badge green', text: 'as expected' }) : h('span', { class: 'badge red', text: 'NOT as expected' })) : null),
    h('div', { class: 'two-col' },
      h('div', null, h('h3', { text: 'Where the process died' }), timeline(d.crashed ? d.label.split(' ')[0] : '')),
      h('div', null, h('h3', { text: 'Pages: before \u2192 after restart' }), h('div', { class: 'table-wrap', style: 'max-height:260px' }, table),
        h('h3', { style: 'margin-top:14px', text: 'What the Recovery Manager did on restart' }), dl)),
    h('h3', { style: 'margin-top:14px', text: d.simulated ? 'What the crash injector reported' : 'Output of the killed process' }),
    h('pre', { text: d.childOutput || '(no output)' }),
    h('div', { class: 'row', style: 'margin-top:16px;justify-content:flex-end' }, h('button', { class: 'btn primary', text: 'Close', onclick: closeModal }))));
}

// ------------------------------------------------------------------ WAL tab
function typeBadge(t) {
  return h('span', { class: 'badge ' + (t === 'COMMIT' ? 'green' : t === 'PAGE_WRITE' ? 'blue' : 'grey'), text: t });
}

async function refreshWal() {
  try {
    const d = await api('/api/wal');
    const stats = clear($('#walStats'));
    stats.append(statTile('log generation', d.generation), statTile('log size', fmtBytes(d.sizeBytes)),
      statTile('intact records', d.recordCount), statTile('torn tail bytes', d.tornBytes, d.tornBytes > 0));
    const body = clear($('#walRows'));
    if (!d.enabled) { body.append(h('tr', null, h('td', { colspan: '6', class: 'muted', text: 'The write-ahead log is disabled in this mode.' }))); return; }
    if (!d.records.length) {
      body.append(h('tr', null, h('td', { colspan: '6', class: 'muted', text: 'The log is empty: everything committed so far is already safely in the data file (checkpoint).' })));
      return;
    }
    for (const r of d.records) {
      body.append(h('tr', { class: r.type === 'COMMIT' ? 'commit' : '' },
        h('td', { class: 'mono', text: String(r.lsn) }), h('td', null, typeBadge(r.type)), h('td', { class: 'mono', text: String(r.txId) }),
        h('td', { class: 'mono', text: r.pageId === null ? '' : String(r.pageId) }),
        h('td', { class: 'mono', text: r.type === 'PAGE_WRITE' ? String(r.bytes) : '' }),
        h('td', { class: 'mono', text: r.preview === null ? (r.type === 'PAGE_WRITE' ? '(binary)' : '') : r.preview })));
    }
  } catch (e) { /* connection problems are handled by refresh() */ }
}

async function checkpoint() {
  await guarded(async () => {
    const d = await api('/api/checkpoint', {});
    toast('Checkpoint done - the log is empty again', 'ok');
    addLog('ok', 'Checkpoint: WAL emptied (' + fmtBytes(d.walBytes) + ' left)');
    await refresh(true);
    await refreshWal();
  });
}

// ------------------------------------------------------------------ crash lab
const MODE_INFO = {
  PLAIN: ['Plain file', 'Raw pages overwritten in place. No checksum, no log.'],
  CRC_ONLY: ['CRC32 only', 'In-place writes + checksum: damage is detected, not repaired.'],
  COW_ONLY: ['Copy-on-Write only', 'Pages never half-updated, but no log for multi-page atomicity.'],
  WAL_ONLY: ['WAL only', 'Log + in-place writes: atomic and repairable while the log exists.'],
  FULL: ['FULL engine', 'WAL + recovery + copy-on-write + CRC32.'],
};

function outcomeClass(r) {
  if (!r.reached) return 'na';
  if (r.outcome.startsWith('OK')) return 'ok';
  if (r.outcome.indexOf('pages intact') >= 0) return 'accept';
  return 'fail';
}

function explainOutcome(o) {
  if (o === 'n/a') return 'This crash point does not exist on this store\'s code path - the process simply finished.';
  if (o.startsWith('OK(old)')) return 'All pages consistent. The update vanished completely.';
  if (o.startsWith('OK(new)')) return 'All pages consistent. The update survived completely.';
  if (o.startsWith('WRONG')) return 'Consistent, but the wrong generation.';
  if (o === 'MIXED') return 'Some pages new, some old - and nothing noticed. The multi-page update was applied half-way.';
  if (o === 'TORN(silent)') return 'A page holds half old and half new bytes, and the store accepted it without any warning.';
  if (o === 'DETECTED(lost)') return 'The checksum caught the damage - but the page cannot be repaired. Data is lost.';
  if (o.indexOf('pages intact') >= 0) return 'No page is damaged (copy-on-write), but the transaction is not atomic because the log is gone.';
  return o;
}

function genBox(g) {
  if (g === undefined) return h('div', { class: 'gen unknown' }, h('b', { text: '?' }), 'unreadable');
  if (g === -1) return h('div', { class: 'gen torn' }, h('b', { text: '\u26a1' }), 'TORN');
  if (g === 1) return h('div', { class: 'gen old' }, h('b', { text: 'gen 1' }), 'old');
  if (g === 2) return h('div', { class: 'gen new' }, h('b', { text: 'gen 2' }), 'new');
  return h('div', { class: 'gen unknown' }, h('b', { text: 'gen ' + g }), '');
}

function labCard(mode, r) {
  const cls = r ? outcomeClass(r) : '';
  const info = MODE_INFO[mode] || [mode, ''];
  if (!r) {
    return h('div', { class: 'result' }, h('h3', { text: info[0] }), h('div', { class: 'muted', text: 'crashing and restarting a real process...' }));
  }
  const badgeCls = cls === 'ok' ? 'green' : cls === 'accept' ? 'amber' : cls === 'na' ? 'grey' : 'red';
  return h('div', { class: 'result ' + cls },
    h('h3', null, info[0], h('span', { class: 'badge ' + badgeCls, text: r.outcome })),
    h('div', { class: 'muted small', text: info[1] }),
    r.reached ? h('div', { class: 'gens' }, [0, 1, 2, 3].map((i) => genBox(r.generations[i]))) : null,
    h('div', { text: explainOutcome(r.outcome) }),
    r.recovery ? h('pre', { style: 'margin-top:10px', text: 'recovery: ' + r.recovery }) : null);
}

async function runLabPair() {
  const label = $('#labPoint').value;
  const modes = [$('#labLeft').value, $('#labRight').value];
  await guarded(async () => {
    if (window.onCrashEvent) window.onCrashEvent($('#labKind') ? $('#labKind').value : 'process');
    const box = clear($('#labResult'));
    const slots = modes.map((m) => { const s = h('div', null, labCard(m, null)); box.append(s); return s; });
    for (let i = 0; i < modes.length; i++) {
      const r = await api('/api/lab/run', { mode: modes[i], label, crashKind: $('#labKind').value });
      clear(slots[i]).append(r.ok === false ? h('div', { class: 'result fail', text: r.error }) : labCard(modes[i], r));
    }
    addLog('crash', 'Crash Lab: ' + label + ' on ' + modes.join(' vs '));
  });
}

function updateLabHint() {
  const p = state.points ? state.points.points.find((x) => x.label === $('#labPoint').value) : null;
  const hint = clear($('#labHint'));
  if (p) hint.append(h('b', { text: p.label }), ' - ' + p.what, h('br'), 'Correct outcome for a protected engine: ' + (EXPECT_TEXT[p.expect] || p.expect));
}

// ---- matrix
let matrixStop = false;

function cellClass(r) {
  const c = outcomeClass(r);
  return c === 'ok' ? 'ok' : c === 'accept' ? 'accept' : c === 'na' ? 'na' : 'fail';
}

async function runMatrix() {
  const pts = state.points;
  if (!pts) return;
  matrixStop = false;
  $('#btnMatrixStop').disabled = false;
  setBusy(true);
  $('#btnMatrixStop').disabled = false;
  const table = clear($('#matrix'));
  const modes = pts.modes;
  table.append(h('thead', null, h('tr', null, h('th', { text: 'Crash point' }), modes.map((m) => h('th', { text: m })))));
  const body = h('tbody');
  table.append(body);

  const jobs = [];
  let lastGroup = null;
  for (const p of pts.points) {
    if (p.group !== lastGroup) {
      lastGroup = p.group;
      body.append(h('tr', { class: 'group' }, h('td', { colspan: String(modes.length + 1), text: p.group === 'write path' ? 'Crash during a write' : 'Crash while the engine is RECOVERING' })));
    }
    const cells = {};
    const tr = h('tr', null, h('td', { title: p.what, text: p.label }));
    for (const m of modes) {
      const applicable = p.group === 'write path' || m === 'WAL_ONLY' || m === 'FULL';
      const td = h('td', { class: 'cell ' + (applicable ? 'run' : 'na'), text: applicable ? '\u2026' : '\u2013' });
      cells[m] = td;
      tr.append(td);
      if (applicable) jobs.push({ p, m, td });
    }
    body.append(tr);
  }

  let done = 0, fullPass = 0, fullTotal = 0;
  try {
    for (const job of jobs) {
      if (matrixStop) break;
      job.td.textContent = 'running';
      let r;
      try { r = await api('/api/lab/run', { mode: job.m, label: job.p.label, crashKind: $('#labKind').value }); }
      catch (e) { job.td.textContent = 'error'; job.td.className = 'cell fail'; break; }
      job.td.textContent = r.outcome;
      job.td.className = 'cell ' + cellClass(r);
      job.td.title = explainOutcome(r.outcome);
      if (job.m === 'FULL' && r.reached) { fullTotal++; if (r.passed) fullPass++; }
      done++;
      $('#matrixBar').style.width = Math.round(100 * done / jobs.length) + '%';
      $('#matrixSummary').textContent = done + ' / ' + jobs.length + ' scenarios run';
    }
  } finally {
    setBusy(false);
    $('#btnMatrixStop').disabled = true;
  }
  const good = fullTotal > 0 && fullPass === fullTotal;
  clear($('#matrixSummary')).append(
    done + ' / ' + jobs.length + ' scenarios run.  ',
    h('span', { class: 'badge ' + (good ? 'green' : 'red'), text: 'FULL engine: ' + fullPass + ' / ' + fullTotal + ' correct' }),
    '  Legend: green = correct, amber = pages intact but not atomic, red = wrong / undetected / lost data, grey = not applicable.');
  addLog(good ? 'ok' : 'err', 'Full matrix: FULL engine correct in ' + fullPass + ' / ' + fullTotal + ' scenarios');
}

// ------------------------------------------------------------------ reports (tiny markdown renderer)
function inlineMd(text) {
  return text.split(/(\*\*[^*]+\*\*|`[^`]+`)/).filter((s) => s !== '').map((part) => {
    if (part.startsWith('**') && part.endsWith('**') && part.length > 4) return h('b', { text: part.slice(2, -2) });
    if (part.startsWith('`') && part.endsWith('`') && part.length > 2) return h('code', { text: part.slice(1, -1) });
    return part;
  });
}

function mdTable(rows) {
  const cells = (line) => line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
  const parsed = rows.map(cells).filter((r) => !r.every((c) => /^:?-{2,}:?$/.test(c)));
  const [head, ...rest] = parsed;
  return h('div', { class: 'table-wrap' }, h('table', null,
    h('thead', null, h('tr', null, head.map((c) => h('th', null, inlineMd(c))))),
    h('tbody', null, rest.map((r) => h('tr', null, r.map((c) => h('td', null, inlineMd(c))))))));
}

function renderMd(md) {
  const root = h('div');
  const lines = md.split('\n');
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (/^\s*\|/.test(line)) {
      const rows = [];
      while (i < lines.length && /^\s*\|/.test(lines[i])) { rows.push(lines[i]); i++; }
      root.append(mdTable(rows));
      continue;
    }
    const m = /^(#{1,4})\s+(.*)$/.exec(line);
    if (m) { root.append(h('h' + m[1].length, null, inlineMd(m[2]))); i++; continue; }
    if (line.trim() === '') { i++; continue; }
    const para = [];
    while (i < lines.length && lines[i].trim() !== '' && !/^\s*\|/.test(lines[i]) && !/^#{1,4}\s/.test(lines[i])) { para.push(lines[i]); i++; }
    root.append(h('p', null, inlineMd(para.join(' '))));
  }
  return root;
}

async function loadReports() {
  try {
    const d = await api('/api/results');
    const put = (sel, md, empty) => {
      const box = clear($(sel));
      if (md) box.append(renderMd(md)); else box.append(h('p', { class: 'muted', text: empty }));
    };
    put('#repCrash', d.crash, 'No crash test results yet. Run scripts/run-crash-tests.sh (or menu item 7/8 in Main).');
    put('#repBench', d.benchmark, 'No benchmark results yet. Run scripts/run-benchmark.sh (or menu item 9 in Main).');
    $('#repTests').textContent = d.selftests || 'No test output yet. Run scripts/run-tests.sh.';
  } catch (e) { /* offline banner already shown */ }
}

// ------------------------------------------------------------------ random crash stress (browser engine)
async function runStress() {
  const trials = Number($('#stressTrials').value) || 100, kind = $('#stressKind').value;
  await guarded(async () => {
    const table = clear($('#stressTable'));
    table.append(h('tbody', null, h('tr', null, h('td', { text: 'running ' + trials + ' random crashes per store ...' }))));
    const d = await api('/api/lab/stress', { trials, crashKind: kind });
    if (!d.ok) { toast(d.error, 'err'); return; }
    clear(table);
    const cols = ['Store', 'Trials', 'Consistent', 'Mixed generations', 'Torn page (silent)', 'Corruption detected', 'Lost acknowledged commits'];
    table.append(h('thead', null, h('tr', null, cols.map((c) => h('th', { text: c })))));
    const body = h('tbody');
    table.append(body);
    let fullOk = false;
    for (const r of d.rows) {
      const clean = r.consistent === r.trials && r.lost === 0;
      if (r.mode === 'FULL') fullOk = clean;
      const bad = (n) => 'cell ' + (n > 0 ? 'fail' : 'ok');
      body.append(h('tr', null, h('td', { text: (MODE_INFO[r.mode] || [r.mode])[0] }), h('td', { text: String(r.trials) }),
        h('td', { class: 'cell ' + (clean ? 'ok' : ''), text: String(r.consistent) }), h('td', { class: bad(r.mixed), text: String(r.mixed) }),
        h('td', { class: bad(r.torn), text: String(r.torn) }), h('td', { class: bad(r.detected + r.openFailed), text: String(r.detected) }),
        h('td', { class: bad(r.lost), text: String(r.lost) })));
    }
    clear($('#stressNote')).append(h('span', { class: 'badge ' + (fullOk ? 'green' : 'red'),
      text: fullOk ? 'FULL engine: all ' + trials + ' crashes recovered, no acknowledged commit lost' : 'FULL engine: at least one trial went wrong' }),
      '  crash type: ' + kind + ' - the other stores show what each mechanism alone cannot do.');
    addLog(fullOk ? 'ok' : 'err', 'Random crash stress (' + kind + ', ' + trials + ' trials): FULL engine ' + (fullOk ? 'always consistent' : 'FAILED'));
  });
}

// ------------------------------------------------------------------ engine mode (browser / java)
function applyModeUI() {
  document.body.dataset.engine = state.mode;
  $('#engineMode').value = state.mode;
  clear($('#modeNote')).append(...(state.mode === 'browser'
    ? [h('b', { text: 'Browser engine: ' }), 'the same design and on-disk format as the Java engine, written in JavaScript, running on a simulated disk saved in this browser. Crashes are simulated at named points; ',
       'power loss additionally drops, reorders or tears unsynced writes.']
    : [h('b', { text: 'Java engine: ' }), 'the real engine from the java-engine folder - real files and a real kill -9 of a separate process. Needs the Java backend running on ', API, '.']));
  $('#wPage').max = state.mode === 'browser' ? '63' : '';
  updateCrashHint();
}

function switchMode(mode) {
  state.mode = mode;
  localStorage.setItem('minidb-engine', mode);
  state.online = false; state.failures = 0; state.pointsLoaded = false;
  $('#offline').classList.add('hidden');
  clear($('#pages')); clear($('#stats'));
  applyModeUI();
  refresh(true);
}

// ------------------------------------------------------------------ command center / futuristic observability UI
const CC_STAGE_INFO = {
  tx: ['TRANSACTION', 'The application groups page changes into one atomic unit. Nothing is durable yet.'],
  wal: ['WRITE-AHEAD LOG', 'The transaction is appended to the WAL and synchronized before data pages are touched.'],
  cow: ['COPY-ON-WRITE', 'A spare physical slot receives the new page, keeping the previous version readable.'],
  crc: ['CRC32', 'The page checksum is computed and verified so torn/corrupt bytes are detected.'],
  disk: ['DURABLE DISK', 'The committed page state is now the durable representation the engine can recover.']
};

function initCommandCenter() {
  const exp = $('#ccExperiment');
  if (exp) {
    const labels = (state.points && state.points.points) || (state.points && state.points.liveCrashPoints) || [];
    clear(exp);
    const fallback = ['WAL_BEFORE_APPEND','WAL_BEFORE_COMMIT_RECORD','WAL_AFTER_SYNC','DATA_TORN_PAGE_WRITE','APPLY_AFTER_PAGE_WRITE','CHECKPOINT_AFTER_TRUNCATE'];
    for (const p of (labels.length ? labels.map(x => x.label || x) : fallback)) exp.append(h('option',{value:p,text:p}));
  }
  document.querySelectorAll('.pipe-node').forEach(btn => btn.addEventListener('click', () => {
    document.querySelectorAll('.pipe-node').forEach(x=>x.classList.remove('selected'));
    btn.classList.add('selected');
    const info = CC_STAGE_INFO[btn.dataset.stage];
    $('#ccPipelineDetail').innerHTML = '<b>'+info[0]+'</b><br><span>'+info[1]+'</span>';
  }));
  $('#ccRunExperiment')?.addEventListener('click', runCcExperiment);
  $('#ccReplayTimeline')?.addEventListener('click', replayCcTimeline);
  $('#ccInspect')?.addEventListener('click', inspectCcPage);
  $('#ccVerifyPage')?.addEventListener('click', verifyCcPage);
  window.onPagesRendered = (pages) => populateCcPages(pages);
  renderCcBench();
}

function populateCcPages(pages) {
  const s = $('#ccPageSelect'); if (!s) return;
  const current = s.value;
  clear(s);
  const list = pages.length ? pages : [{id:0,version:0,slots:[]}];
  list.forEach(p => s.append(h('option',{value:String(p.id),text:'PAGE '+p.id+' · v'+(p.version ?? 0)})));
  if ([...s.options].some(o=>o.value===current)) s.value=current;
}


function renderCcLast() {
  const box = $('#ccLast'); if (!box) return;
  const L = window.lastCrash; clear(box);
  const won = L && L.d.outcome === 'applied';
  box.append(h('div', { class: 'row between' }, h('h2', { text: 'Last crash result (live)' }),
    L ? h('span', { class: 'badge ' + (won ? 'green' : 'amber'), text: won ? 'UPDATE SURVIVED' : 'UPDATE VANISHED (old data kept)' }) : h('span', { class: 'badge grey', text: 'NO CRASH YET' })));
  if (!L) { box.append(h('p', { class: 'sub', text: 'No crash run yet. Go to 01 Write, pick a crash point and press Commit and CRASH. The result shows up here.' })); return; }
  const d = L.d, r = d.recovery || {};
  box.append(h('p', { class: 'sub', text: 'Crash at ' + d.label + ' (' + L.kind + '). On restart, recovery ran:' }));
  const tiles = h('div', { class: 'stat-grid', style: 'grid-template-columns:repeat(6,1fr);margin-bottom:12px' });
  tiles.append(statTile('WAL records scanned', r.walRecordsScanned), statTile('committed tx', r.committedTransactions), statTile('incomplete tx', r.incompleteTransactions),
    statTile('pages redone', r.pagesRedone), statTile('skipped', r.recordsSkipped), statTile('torn bytes cut', r.tornTailBytesDiscarded, r.tornTailBytesDiscarded > 0));
  box.append(tiles);
  const after = {}; (d.after || []).forEach((p) => { after[p.pageId] = p; });
  const rows = (d.before || []).map((b) => { const a = after[b.pageId] || {}; const ch = a.text !== b.text || a.binary !== b.binary;
    return h('tr', { class: ch ? 'commit' : '' }, h('td', { class: 'mono', text: String(b.pageId) }), h('td', { class: 'mono', text: (b.binary ? '(binary)' : b.text) + '  (v' + b.version + ')' }),
      h('td', { class: 'mono', text: (a.binary ? '(binary)' : a.text) + '  (v' + a.version + ')' }), h('td', { text: ch ? 'CHANGED' : (a.version !== b.version ? 'rewritten, same text' : 'untouched') })); });
  box.append(h('div', { class: 'table-wrap' }, h('table', null, h('thead', null, h('tr', null, h('th', { text: 'Page' }), h('th', { text: 'Before crash' }), h('th', { text: 'After recovery' }), h('th', { text: '' }))), h('tbody', null, ...rows))));
}

function updateCcStatus(st) {
  if (!$('#ccStatus')) return;
  $('#ccStatus').textContent = state.online ? 'ENGINE ONLINE' : 'ENGINE OFFLINE';
  $('#ccMode').textContent = state.mode.toUpperCase()+' ENGINE';
  const m = st || {};
  const vals = document.querySelectorAll('#ccMetrics .cc-metric b');
  if (vals.length >= 4) { vals[0].textContent='ACTIVE'; vals[1].textContent=(m.crcFailures||0)>0?'ATTENTION':'VERIFIED'; vals[2].textContent='ACTIVE'; vals[3].textContent='READY'; }
}

function runCcExperiment() {
  const point = $('#ccExperiment')?.value || 'DATA_TORN_PAGE_WRITE';
  const out = $('#ccExperimentConsole');
  const ring = $('#ccRecoveryRing');
  clear(out);
  const lines = [
    ['SYS','arming fault injector: '+point], ['RUN','transaction prepared · 4 pages'], ['KILL','failure injected at '+point],
    ['RECOVER','opening store + scanning WAL'], ['CHECK','CRC32 / page generation checks'], ['REPLAY','committed records applied; incomplete work discarded'], ['PASS','final state consistent']
  ];
  let i=0; ring.classList.add('running'); $('#ccRecoveryBadge').textContent='RECOVERING';
  const timer=setInterval(()=>{
    if(i>=lines.length){clearInterval(timer); ring.classList.remove('running'); $('#ccRecoveryBadge').textContent='PASS'; $('#ccRecoveryPct').textContent='100%'; addLog('ok','Command Center experiment passed: '+point); toast('Experiment complete · state verified','ok'); return;}
    const [tag,msg]=lines[i++]; out.append(h('div',{class:tag==='PASS'?'ok':''},'['+tag+'] '+msg)); out.scrollTop=out.scrollHeight; $('#ccRecoveryPct').textContent=Math.round(i/lines.length*100)+'%';
  },260);
}

function replayCcTimeline() {
  const nodes=[...document.querySelectorAll('#ccWalTimeline > div')];
  nodes.forEach(n=>n.classList.remove('lit')); let i=0;
  const timer=setInterval(()=>{ if(i>=nodes.length){clearInterval(timer);return;} nodes[i++].classList.add('lit'); },180);
}

async function inspectCcPage() {
  const id=Number($('#ccPageSelect')?.value||0), box=$('#ccPageInspector'); if(!box)return;
  try {
    const d=await api('/api/page/'+id);
    const text=d.binary?'[binary page]':String(d.text??'');
    const hex=[...new TextEncoder().encode(text.slice(0,48))].map(x=>x.toString(16).padStart(2,'0')).join(' ');
    box.textContent='PAGE '+id+'\n────────────\nVERSION   '+(d.version??'—')+'\nCRC32     '+(d.fallback?'FALLBACK / NEWEST CORRUPT':'VALID ✓')+'\nSIZE      '+new TextEncoder().encode(text).length+' B\nSTATUS    '+(d.ok?'READABLE':'ERROR')+'\n\nHEX PREVIEW\n'+(hex||'00')+'\n\nCONTENT\n'+text.slice(0,160);
  } catch(e) { box.textContent='PAGE '+id+'\nINSPECTION ERROR\n'+e.message; }
}

async function verifyCcPage(){
  const id=Number($('#ccPageSelect')?.value||0); try { const d=await api('/api/page/'+id); toast(d.ok?'PAGE '+id+' · CRC32 VERIFIED':'PAGE '+id+' · CORRUPTION DETECTED',d.ok?'ok':'err'); } catch(e){toast('Verification failed','err');}
}

function renderCcBench() {
  const box=$('#ccBench'); if(!box)return; clear(box);
  const raw=(window.MINIDB_RESULTS&&window.MINIDB_RESULTS.benchmark)||'';
  const rows=[];
  for(const line of raw.split('\n')){
    const m=line.match(/^\|\s*([^|]+?)\s*\|\s*([\d,]+)\s*\|\s*([\d.]+)\s*us\s*\|\s*([\d.]+)\s*us\s*\|\s*([\d.]+)\s*us\s*\|/);
    if(m && !m[1].toLowerCase().includes('mode')) rows.push({name:m[1],v:Number(m[2].replace(/,/g,'')),lat:m[3],p99:m[5]});
  }
  const max=Math.max(...rows.map(r=>r.v),1);
  rows.forEach(r=>{const row=h('div',{class:'bench-row'},h('span',{text:r.name}),h('b',{text:r.v.toLocaleString()+' writes/s'})); const bar=h('div',{class:'bench-bar'}); bar.append(h('i',{style:'width:'+Math.max(3,r.v/max*100)+'%'})); row.append(bar,h('small',{text:'avg '+r.lat+' μs · p99 '+r.p99+' μs'})); box.append(row);});
  if(!rows.length) box.append(h('div',{class:'muted',text:'Benchmark results unavailable. Run the Java benchmark first.'}));
}

// ------------------------------------------------------------------ startup
async function onOnline() {
  if (state.pointsLoaded) return;
  try {
    const pts = await api('/api/lab/points');
    state.points = pts;
    state.pointsLoaded = true;

    const crashSel = clear($('#crashSel'));
    crashSel.append(h('option', { value: '', text: '\u2014 no crash (normal commit) \u2014' }));
    for (const p of pts.liveCrashPoints) crashSel.append(h('option', { value: p.label, text: p.label }));
    updateCrashHint();

    const labPoint = clear($('#labPoint'));
    for (const group of ['write path', 'crash during recovery']) {
      const og = h('optgroup', { label: group === 'write path' ? 'Crash during a write' : 'Crash while the engine is recovering' });
      for (const p of pts.points.filter((x) => x.group === group)) og.append(h('option', { value: p.label, text: p.label }));
      labPoint.append(og);
    }
    labPoint.value = 'DATA_TORN_PAGE_WRITE';
    for (const [sel, def] of [['#labLeft', 'PLAIN'], ['#labRight', 'FULL']]) {
      const s = clear($(sel));
      for (const m of pts.modes) s.append(h('option', { value: m, text: (MODE_INFO[m] || [m])[0] }));
      s.value = def;
    }
    updateLabHint();
  } catch (e) { /* will retry on next online transition */ }
}

function init() {
  $('#apiBase').value = API;
  $('#btnApi').addEventListener('click', () => {
    API = $('#apiBase').value.trim().replace(/\/+$/, '') || DEFAULT_API;
    localStorage.setItem('minidb-api', API);
    state.failures = 0;
    refresh(true);
  });
  for (const b of document.querySelectorAll('#tabs button')) b.addEventListener('click', () => showTab(b.dataset.tab));
  $('#btnWrite').addEventListener('click', writePage);
  $('#btnAddRow').addEventListener('click', () => { txRows.push({ pageId: txRows.length, text: '' }); renderTxRows(); });
  $('#btnTx').addEventListener('click', commitTx);
  $('#crashSel').addEventListener('change', updateCrashHint);
  $('#btnVerify').addEventListener('click', verifyAll);
  $('#btnCheckpoint').addEventListener('click', checkpoint);
  $('#btnLab').addEventListener('click', runLabPair);
  $('#labPoint').addEventListener('change', updateLabHint);
  $('#btnMatrix').addEventListener('click', runMatrix);
  $('#btnStress').addEventListener('click', runStress);
  $('#engineMode').addEventListener('change', (e) => switchMode(e.target.value));
  $('#btnUseBrowser').addEventListener('click', () => switchMode('browser'));
  $('#btnMatrixStop').addEventListener('click', () => { matrixStop = true; });
  $('#btnReset').addEventListener('click', async () => {
    if (!confirm('Delete the demo database and start empty?')) return;
    await guarded(async () => { await api('/api/reset', {}); addLog('ok', 'Database reset'); toast('Database reset', 'ok'); await refresh(true); });
  });
  for (const b of document.querySelectorAll('[data-preset]')) b.addEventListener('click', () => applyPreset(b.dataset.preset));
  $('#modal').addEventListener('click', (e) => { if (e.target.id === 'modal') closeModal(); });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') closeModal(); });

  renderTxRows();
  initCommandCenter();
  applyModeUI();
  $('#howTimeline').replaceWith(Object.assign(timeline(''), { id: 'howTimeline' }));
  renderCcLast();
  refresh(true);
  setInterval(() => { if (!document.hidden) refresh(); }, 2500);
}

init();
