/* recovery-story.js - the "Recovery story" page (page 02).
   Explains, in plain words and with the REAL data of the last crash, what was written, where it died, what was left on the
   disk, what the Recovery Manager decided step by step, and what the final result is.
   Purely presentation: reads the result of /api/tx (d) and never touches the engine.
   Uses h() / clear() / $() from app.js. All database text is inserted with textContent only. */
'use strict';
(function () {

  // ---------------------------------------------------------------- plain-language texts
  const Q = (t) => '\u201c' + t + '\u201d';

  // The commit path, in plain words. "key" = the crash point that kills the program at this moment.
  const LADDER = [
    { key: 'WAL_BEFORE_APPEND', text: 'You press Save. The database is about to write your change.' },
    { key: 'WAL_TORN_RECORD', text: 'Your change is written into the DIARY (the write-ahead log), one entry per page.' },
    { key: 'WAL_BEFORE_COMMIT_RECORD', text: 'All entries are in the diary, but the \u201cDONE\u201d stamp is not written yet.' },
    { key: 'WAL_AFTER_COMMIT_BEFORE_SYNC', text: 'The \u201cDONE\u201d stamp is written, but still only in memory \u2013 not forced onto the disk.' },
    { key: 'WAL_AFTER_SYNC', text: 'The diary is forced onto the disk. From now on the change is PROMISED \u2013 it can no longer be lost.', promise: true },
    { key: 'DATA_TORN_PAGE_WRITE', text: 'The new pages are copied into the main REGISTER (the data file), each into a spare slot next to the old copy.' },
    { key: 'APPLY_AFTER_PAGE_WRITE', text: 'Some pages are copied, the others are still old.' },
    { key: 'APPLY_BEFORE_SYNC', text: 'All pages are copied, but not yet forced onto the disk.' },
    { key: 'APPLY_DONE_BEFORE_CHECKPOINT', text: 'The register is synced and every page is checked. The save is complete.' },
    { key: 'CHECKPOINT_AFTER_TRUNCATE', text: 'The diary is erased, because it is no longer needed.' },
  ];

  const MEANING = {
    WAL_BEFORE_APPEND: 'The program died before it wrote anything at all. Nothing of your change exists on the disk.',
    WAL_TORN_RECORD: 'The program died while writing an entry into the diary, so that entry is only half written.',
    WAL_BEFORE_COMMIT_RECORD: 'All your entries were in the diary, but the program died before writing the \u201cDONE\u201d stamp. Without that stamp the change was never promised.',
    WAL_AFTER_COMMIT_BEFORE_SYNC: 'The \u201cDONE\u201d stamp was written, but the program died before forcing it onto the disk. Whether it survived depends on luck, and both outcomes are fine as long as the result is all-or-nothing.',
    WAL_AFTER_SYNC: 'The diary, with its \u201cDONE\u201d stamp, was safely on the disk, but the program died before copying anything into the register.',
    DATA_TORN_PAGE_WRITE: 'The program died in the middle of copying a page into the register, so that page is left half written.',
    APPLY_AFTER_PAGE_WRITE: 'The program died after copying some pages but before copying the rest.',
    APPLY_BEFORE_SYNC: 'All pages were copied, but not yet forced onto the disk, when the program died.',
    APPLY_DONE_BEFORE_CHECKPOINT: 'The save was completely done. The program died just before erasing the diary.',
    CHECKPOINT_AFTER_TRUNCATE: 'The program died while erasing the diary.',
  };

  const GLOSSARY = [
    ['Page', 'One stored item, for example \u201cPage 0 holds alice=100\u201d.'],
    ['Register (data file)', 'The main storage where the pages live. Every page has two slots, an old copy and a spare.'],
    ['Diary (write-ahead log)', 'A notebook. Before touching the register, the database first writes the planned change here.'],
    ['\u201cDONE\u201d stamp (COMMIT)', 'Written last. It proves that the diary holds the complete change, not just a part.'],
    ['Seal (CRC32 checksum)', 'A fingerprint stored with every page and diary entry. A half-written or damaged one no longer matches its seal.'],
    ['Version', 'A counter that grows with every save. A higher version is always the newer data.'],
  ];

  const CHAPTERS = [
    ['What you tried', '1'], ['The crash', '2'], ['What was left behind', '3'], ['Recovery', '4'], ['The result', '5'],
  ];

  // ---------------------------------------------------------------- state
  let S = null;            // { d, writes, chapter, all }
  let timer = null;

  const root = () => $('#rsRoot');
  const go = (name) => { if (window.goToPage) window.goToPage(name); };
  const crashKey = (d) => (d && d.crashed && d.label ? d.label.split(' ')[0] : '');

  function valueOf(p, withVersion) {
    if (!p) return h('span', { class: 'muted', text: '(did not exist)' });
    if (p.status !== 'valid') return h('span', { class: 'badge red', text: 'DAMAGED' });
    const t = p.binary ? '(binary data)' : p.text === '' || p.text === null ? '(empty)' : Q(p.text);
    return withVersion && p.version !== null && p.version !== undefined ? [t, ' ', h('small', { class: 'rs-ver', text: 'v' + p.version })] : t;
  }
  const plural = (n, one, many) => n + ' ' + (n === 1 ? one : many);

  // ---------------------------------------------------------------- public entry point
  window.showRecoveryStory = function (d, writes) {
    stopPlay();
    S = { d, writes: (writes || []).map((w) => ({ pageId: Number(w.pageId), text: w.text })), chapter: 0, all: false };
    render();
    go('recovery');
  };

  // ---------------------------------------------------------------- shell
  function render() {
    const r = clear(root());
    if (!S) { r.append(emptyView()); return; }
    r.append(topBar(), nav());
    if (S.all) CHAPTERS.forEach((c, i) => r.append(chapterShell(i, true)));
    else r.append(chapterShell(S.chapter, false));
    r.append(bottomBar());
  }

  function emptyView() {
    const demo = (name, label) => h('button', { class: 'btn small', text: label, onclick: () => { applyPreset(name); commitTx(); } });
    return h('div', { class: 'card rs-empty' },
      h('h2', { text: 'No crash to explain yet' }),
      h('p', { class: 'muted', text: 'Go to page 01, pick a crash point and press \u201cCommit and CRASH\u201d. You will land here automatically, and this page will tell the story of what happened to your data, step by step.' }),
      h('p', { class: 'muted small', text: 'Or start one of the ready-made demos:' }),
      h('div', { class: 'presets' },
        demo('durable', '1 \u00b7 Crash AFTER the save is promised \u2192 data survives'),
        demo('early', '2 \u00b7 Crash BEFORE the \u201cDONE\u201d stamp \u2192 the save is cancelled'),
        demo('torn', '3 \u00b7 Crash in the middle of copying a page')),
      h('div', { class: 'row', style: 'margin-top:14px' }, h('button', { class: 'btn primary', text: '\u2190 Go to Write & commit', onclick: () => go('write') })));
  }

  function topBar() {
    const d = S.d;
    return h('div', { class: 'rs-top card' },
      h('div', { class: 'rs-top-l' },
        h('span', { class: 'badge ' + (d.crashed ? 'red' : 'grey'), text: d.crashed ? (d.kind === 'power' ? '\u26a1 power cut' : '\ud83d\udca5 program killed') : 'no crash happened' }),
        d.crashed ? h('code', { text: d.label }) : null,
        h('span', { class: 'muted small', text: d.simulated ? 'Browser engine (simulated disk)' : 'Java engine (real files, real kill -9)' })),
      h('div', { class: 'row wrap' },
        h('button', { class: 'btn small', id: 'rsPlay', text: timer ? '\u23f8 Pause' : '\u25b6 Play the story', onclick: togglePlay }),
        h('label', { class: 'row rs-all', style: 'margin:0' },
          h('input', { type: 'checkbox', checked: S.all ? 'checked' : null, onchange: (e) => { S.all = e.target.checked; render(); } }), 'show all chapters')));
  }

  function nav() {
    return h('div', { class: 'rs-nav' }, CHAPTERS.map((c, i) => h('button', {
      class: 'rs-chip' + (i === S.chapter && !S.all ? ' active' : '') + (i < S.chapter && !S.all ? ' done' : ''),
      onclick: () => { stopPlay(); S.chapter = i; S.all = false; render(); },
    }, h('b', { text: c[1] }), h('span', { text: c[0] }))));
  }

  function bottomBar() {
    const last = S.chapter === CHAPTERS.length - 1;
    const nextTarget = last || S.all;
    return h('div', { class: 'rs-bottom' },
      S.all ? h('span') : h('button', { class: 'btn', text: '\u2190 Previous', disabled: S.chapter === 0 ? 'disabled' : null, onclick: () => { stopPlay(); S.chapter--; render(); scrollTop(); } }),
      h('div', { class: 'row wrap' },
        h('button', { class: 'btn ghost', text: '\u2190 Try another crash', onclick: () => go('write') }),
        nextTarget
          ? h('button', { class: 'btn primary', text: 'Open the Dashboard \u2192', onclick: () => go('dashboard') })
          : h('button', { class: 'btn primary', text: 'Next: ' + CHAPTERS[S.chapter + 1][0] + ' \u2192', onclick: () => { stopPlay(); S.chapter++; render(); scrollTop(); } })));
  }

  function scrollTop() { const n = $('#rsRoot'); if (n) n.scrollIntoView({ block: 'start', behavior: 'smooth' }); }

  function togglePlay() { timer ? stopPlay() : startPlay(); }
  function startPlay() {
    if (S.all) S.all = false;
    if (S.chapter >= CHAPTERS.length - 1) S.chapter = 0;
    timer = setInterval(() => {
      if (S.chapter >= CHAPTERS.length - 1) { stopPlay(); render(); return; }
      S.chapter++; render();
    }, 5500);
    render();
  }
  function stopPlay() { if (timer) { clearInterval(timer); timer = null; const b = $('#rsPlay'); if (b) b.textContent = '\u25b6 Play the story'; } }

  function chapterShell(i, withNumber) {
    const body = [ch0, ch1, ch2, ch3, ch4][i]();
    return h('section', { class: 'rs-chapter' },
      h('div', { class: 'rs-ch-head' }, h('span', { class: 'rs-ch-num', text: String(i + 1) }), h('h2', { text: CHAPTERS[i][0] })),
      body);
  }

  // ---------------------------------------------------------------- chapter 1: what you tried
  function ch0() {
    const d = S.d, beforeMap = new Map((d.before || []).map((p) => [p.pageId, p]));
    const rows = S.writes.map((w) => h('tr', null,
      h('td', { text: 'Page ' + w.pageId }), h('td', { class: 'mono' }, valueOf(beforeMap.get(w.pageId), true)),
      h('td', { class: 'rs-arrow', text: '\u2192' }), h('td', { class: 'mono rs-new', text: Q(w.text) })));
    return h('div', { class: 'stack' },
      h('div', { class: 'card' },
        h('p', { class: 'rs-lead' }, 'You asked the database to save ', h('b', { text: plural(S.writes.length, 'page', 'pages') }),
          ' in ONE go. Databases call this a ', h('i', { text: 'transaction' }), '.'),
        h('div', { class: 'table-wrap' }, h('table', null,
          h('thead', null, h('tr', null, h('th', { text: 'Page' }), h('th', { text: 'Value before' }), h('th'), h('th', { text: 'Value you wanted' }))),
          h('tbody', null, rows))),
        S.writes.some((w) => { const b = beforeMap.get(w.pageId); return b && b.status === 'valid' && b.text === w.text; })
          ? h('p', { class: 'muted small', style: 'margin-top:8px', text: 'Some values look identical to what is already stored (for example if you ran a demo before). That is fine: every save still gets a new, higher version number (v\u2026), so the database can always tell a new save from an old one.' })
          : null,
        S.writes.length > 1
          ? h('p', { class: 'muted', style: 'margin-top:10px', text: 'Think of a bank transfer: taking money from one account and adding it to another must either both happen or neither. Half of it would be a disaster.' })
          : null,
        h('p', { class: 'rs-lead', style: 'margin-top:14px' }, d.crashed
          ? ['Then, on purpose, the program was ', h('b', { class: 'rs-red', text: d.kind === 'power' ? 'hit by a power cut' : 'killed (kill -9)' }), ' at one exact moment of the save. The next chapter shows when.']
          : 'The chosen crash point was never reached, so the program simply finished the save.'),
        d.crashed ? h('p', { class: 'muted small', text: d.kind === 'power'
          ? 'A power cut is the harshest case: whatever was not yet forced onto the disk can be lost, reordered or left half written.'
          : 'When a program is killed, the computer still keeps everything the program had already written. Only the program stops.' }) : null),
      h('div', { class: 'card' },
        h('h3', { text: 'Six words you need' }),
        h('div', { class: 'rs-gloss' }, GLOSSARY.map((g) => h('div', { class: 'rs-gl' }, h('b', { text: g[0] }), h('span', { text: g[1] }))))),
      h('div', { class: 'rs-promise' }, h('b', { text: 'The promise of this database: ' }),
        'after any crash your save is either 100% there or 100% gone. Never half. The following chapters show how.'));
  }

  // ---------------------------------------------------------------- chapter 2: the crash
  function ch1() {
    const d = S.d, key = crashKey(d), hit = LADDER.findIndex((s) => s.key === key);
    const ul = h('ul', { class: 'rs-ladder' });
    LADDER.forEach((s, i) => {
      let cls = 'rs-rung';
      if (d.crashed && hit >= 0) cls += i < hit ? ' passed' : i === hit ? ' hit' : ' later';
      ul.append(h('li', { class: cls + (s.promise ? ' promise' : '') },
        h('span', { class: 'rs-dot', text: d.crashed && i < hit ? '\u2713' : d.crashed && i === hit ? '\ud83d\udca5' : String(i + 1) }),
        h('div', null,
          h('div', { text: s.text }),
          s.promise ? h('small', { class: 'rs-promise-tag', text: 'POINT OF NO RETURN: before this line the save can still vanish; after it, it is guaranteed' }) : null,
          i === hit ? h('small', { class: 'rs-hit-tag', text: '\u2190 the program died here' }) : null)));
    });
    return h('div', { class: 'stack' },
      h('div', { class: 'card' },
        h('p', { class: 'rs-lead', text: 'This is how every save works, from top to bottom. Green ticks are finished, the red mark is where the crash hit, the grey steps never happened.' }),
        ul),
      d.crashed ? h('div', { class: 'rs-callout bad' }, h('b', { text: 'What this means: ' }), MEANING[key] || (d.what || '')) : h('div', { class: 'rs-callout' }, 'No crash this time.'));
  }

  // ---------------------------------------------------------------- chapter 3: what was left behind
  function diaryView(st) {
    const w = st.wal, box = h('div', { class: 'rs-diary' });
    if (!w.records.length && !w.tornBytes) { box.append(h('div', { class: 'muted', text: 'The diary is empty. Nothing of this save reached it.' })); return box; }
    for (const tx of st.txs) {
      const recs = w.records.filter((r) => r.txId === tx.txId);
      box.append(h('div', { class: 'rs-tx ' + (tx.committed ? 'ok' : 'no') },
        h('div', { class: 'rs-tx-head' }, h('b', { text: 'Save #' + tx.txId }),
          tx.committed ? h('span', { class: 'badge green', text: '\u2714 has the DONE stamp' }) : h('span', { class: 'badge amber', text: 'no DONE stamp' })),
        recs.map((r) => h('div', { class: 'rs-entry ' + r.type },
          r.type === 'BEGIN' ? 'Started saving' : r.type === 'COMMIT' ? '\u2714 DONE stamp' : ['New content for Page ' + r.pageId + ': ', h('span', { class: 'mono', text: r.binary ? '(binary)' : Q(r.text || '') })]))));
    }
    if (w.tornBytes > 0) box.append(h('div', { class: 'rs-tx bad' }, h('div', { class: 'rs-entry torn', text: '\u26a0 a half-written entry (' + w.tornBytes + ' damaged bytes) \u2013 cut off in the middle' })));
    return box;
  }

  function registerView(st) {
    return h('div', { class: 'rs-register' }, st.diskBefore.length
      ? st.diskBefore.map((pg) => h('div', { class: 'rs-pg' },
        h('div', { class: 'rs-pg-head' }, h('b', { text: 'Page ' + pg.pageId })),
        h('div', { class: 'rs-slots' }, pg.slots.map((sl) => slotView(sl, pg.current === sl.slot)))))
      : h('div', { class: 'muted', text: 'The register is still empty.' }));
  }

  function slotView(sl, cur) {
    let main, sub;
    if (sl.state === 'valid') { main = sl.binary ? '(binary)' : sl.text === '' ? '(empty)' : Q(sl.text); sub = 'version ' + sl.version + ' \u00b7 seal OK'; }
    else if (sl.state === 'corrupt') { main = 'HALF WRITTEN'; sub = 'seal does not match'; }
    else { main = 'empty'; sub = 'never used'; }
    return h('div', { class: 'rs-slot ' + sl.state + (cur ? ' current' : '') },
      h('b', { text: 'Slot ' + (sl.slot === 0 ? 'A' : 'B') }), h('div', { class: 'rs-slot-main', text: main }), h('small', { text: sub }),
      cur ? h('em', { text: 'copy in use' }) : null);
  }

  function diskFacts(d, st) {
    const out = [], w = st.wal, anyStamp = st.txs.some((t) => t.committed);
    if (!w.records.length && !w.tornBytes) out.push('The diary is empty: no part of this save reached it.');
    else {
      if (st.txs.length && !anyStamp) out.push('The diary holds entries for this save, but no \u201cDONE\u201d stamp.');
      if (anyStamp) out.push('The diary holds the \u201cDONE\u201d stamp, so the save is promised.');
      if (w.tornBytes > 0) out.push('The last diary entry is cut in half (' + w.tornBytes + ' damaged bytes).');
    }
    const before = new Map((d.before || []).map((p) => [p.pageId, p.version]));
    let updated = 0;
    for (const wr of S.writes) {
      const pg = st.diskBefore.find((p) => p.pageId === wr.pageId);
      const cur = pg && pg.current >= 0 ? pg.slots[pg.current].version : -1;
      const old = before.has(wr.pageId) && before.get(wr.pageId) !== null ? before.get(wr.pageId) : -1;
      if (cur > old) updated++;
    }
    if (S.writes.length) out.push(updated === 0 ? 'The register still has the OLD values everywhere.'
      : updated === S.writes.length ? 'The register already holds the NEW values everywhere.'
        : 'The register is half-updated: ' + updated + ' of ' + S.writes.length + ' pages already have the new value. This is exactly the mess recovery has to sort out.');
    const bad = st.diskBefore.filter((p) => p.slots.some((s) => s.state === 'corrupt'));
    if (bad.length) out.push('Page ' + bad.map((p) => p.pageId).join(', ') + ' has a half-written copy. The older copy next to it is still intact, which is why a spare slot is used.');
    else if (crashKey(d) === 'DATA_TORN_PAGE_WRITE')
      out.push('Note: only half of the new page reached the disk, but your text is so short that this half already contained all of it (the rest of a page is empty space), so the copy still looks valid. With a full page of data it would be visibly broken: try Crash Lab \u2192 DATA_TORN_PAGE_WRITE.');
    if (d.kind === 'power') out.push('Because this was a power cut, anything not yet forced onto the disk may also be missing or scrambled.');
    return out;
  }

  function ch2() {
    const d = S.d, st = d.story;
    if (!d.crashed) return h('div', { class: 'card' }, h('p', { text: 'No crash happened, so nothing was left behind to repair.' }));
    if (!st) {
      return h('div', { class: 'card' },
        h('p', { class: 'rs-lead', text: 'The exact picture of the disk right after the crash is recorded by the Browser engine.' }),
        h('p', { class: 'muted', text: 'This run used the Java engine, which restarted the program and recovered in a real process. The report of that real recovery is in the next chapter.' }));
    }
    return h('div', { class: 'stack' },
      h('p', { class: 'rs-lead', text: 'This is exactly what the crash left on the disk, before the restart touched anything. Two places matter: the diary and the register.' }),
      h('div', { class: 'cols-2 rs-two' },
        h('div', { class: 'card' }, h('h3', { text: 'The diary (write-ahead log)' }), h('p', { class: 'muted small', text: 'Planned changes are written here first.' }), diaryView(st)),
        h('div', { class: 'card' }, h('h3', { text: 'The register (data file)' }), h('p', { class: 'muted small', text: 'Each page has two slots: the old copy and a spare for the new one.' }), registerView(st))),
      h('div', { class: 'rs-callout' }, h('b', { text: 'In short' }), h('ul', null, diskFacts(d, st).map((t) => h('li', { text: t })))));
  }

  // ---------------------------------------------------------------- chapter 4: recovery
  function stepCard(n, title, plain, body) {
    return h('div', { class: 'card rs-step' },
      h('div', { class: 'rs-step-head' }, h('span', { class: 'rs-step-n', text: n }), h('h3', { text: title })),
      h('p', { class: 'muted', text: plain }), body);
  }

  function ch3() {
    const d = S.d, r = d.recovery, st = d.story;
    if (!d.crashed) return h('div', { class: 'card' }, h('p', { text: 'There was no crash, so recovery had nothing to do.' }));

    // A: read the diary
    const torn = r.tornTailBytesDiscarded;
    const a = h('ul', { class: 'rs-list' },
      h('li', { text: plural(r.walRecordsScanned, 'diary entry', 'diary entries') + ' could be read correctly.' }),
      h('li', { class: torn > 0 ? 'warn' : '', text: torn > 0 ? 'The end of the diary had ' + torn + ' bytes of a half-written entry. Its seal did not match, so recovery cut it off and treated it as if it was never written.' : 'No damaged entries were found.' }));

    // B: which saves have the stamp
    let bBody;
    if (st) {
      bBody = st.txs.length ? h('ul', { class: 'rs-list' }, st.txs.map((t) => t.committed
        ? h('li', { class: 'ok', text: '\u2714 Save #' + t.txId + ' has the DONE stamp \u2192 it is promised, recovery will finish it.' })
        : h('li', { class: 'no', text: '\u2718 Save #' + t.txId + ' has no DONE stamp \u2192 ignored. It never reached the register, so there is nothing to undo.' })))
        : h('div', { class: 'muted', text: 'There is no save in the diary, so there is nothing to finish.' });
    } else {
      bBody = h('ul', { class: 'rs-list' },
        h('li', { class: r.committedTransactions ? 'ok' : '', text: plural(r.committedTransactions, 'save has', 'saves have') + ' the DONE stamp \u2192 promised, will be finished.' }),
        h('li', { class: r.incompleteTransactions ? 'no' : '', text: plural(r.incompleteTransactions, 'save has', 'saves have') + ' no DONE stamp \u2192 ignored, nothing to undo.' }));
    }

    // C: bring the register up to date
    let cBody;
    if (st) {
      const items = st.decisions.map((x) => x.action === 'redo'
        ? h('li', { class: 'ok' }, h('b', { text: 'Page ' + x.pageId + ': ' }), 'diary has version ' + x.logVersion + ', register has ' + (x.diskVersion < 0 ? 'nothing' : 'version ' + x.diskVersion) + '. The diary is newer \u2192 ',
          h('span', { class: 'badge green', text: 'COPY' }), ' ', h('span', { class: 'mono', text: x.binary ? '(binary)' : Q(x.text || '') }), ' into the register.')
        : h('li', null, h('b', { text: 'Page ' + x.pageId + ': ' }), 'diary and register both have version ' + x.logVersion + '. Already up to date \u2192 ', h('span', { class: 'badge grey', text: 'SKIP' }), '.'));
      const dmg = st.diskBefore.filter((p) => p.slots.some((s) => s.state === 'corrupt')).map((p) => p.pageId);
      cBody = h('div', null,
        items.length ? h('ul', { class: 'rs-list' }, items) : h('div', { class: 'muted', text: 'No promised change was missing from the register, so nothing had to be copied.' }),
        dmg.length ? h('p', { class: 'rs-note', text: 'Page ' + dmg.join(', ') + ' had a half-written copy. It was repaired from the diary, and the older intact copy was kept the whole time.' }) : null,
        h('p', { class: 'muted small', text: 'Every copy goes into the spare slot first, is checked against its seal, and only then becomes the current one. The old copy is never destroyed.' }));
    } else {
      cBody = h('ul', { class: 'rs-list' },
        h('li', { class: r.pagesRedone ? 'ok' : '', text: plural(r.pagesRedone, 'page was', 'pages were') + ' copied from the diary into the register.' }),
        h('li', { text: plural(r.recordsSkipped, 'page was', 'pages were') + ' already up to date and skipped.' }));
    }

    // D: tidy up
    const dText = (!st || st.walCleared)
      ? 'The diary was erased and given a new generation number, so old entries can never be replayed by mistake.'
      : 'The diary was already empty.';
    const dBody = h('ul', { class: 'rs-list' }, h('li', { text: dText }), h('li', { text: 'Recovery took ' + fmtMs(r.millis) + '.' }),
      h('li', { class: 'muted', text: 'Recovery can be run twice, or even be interrupted itself, and still ends in the same result.' }));

    return h('div', { class: 'stack' },
      h('p', { class: 'rs-lead', text: 'The next time the database starts, it does not trust anything. It runs these four steps by itself, every single time.' }),
      stepCard('1', 'Read the diary', 'Go through the diary from the start and stop at the first entry that is incomplete or damaged.', a),
      stepCard('2', 'Check for the \u201cDONE\u201d stamp', 'Only saves that were fully written, and stamped, count. The rest are treated as if you never pressed Save.', bBody),
      stepCard('3', 'Bring the register up to date', 'For every promised page, compare the version in the diary with the version in the register. Newer wins.', cBody),
      stepCard('4', 'Tidy up', 'The diary has done its job.', dBody));
  }

  // ---------------------------------------------------------------- chapter 5: result
  function ch4() {
    const d = S.d, r = d.recovery;
    if (!d.crashed) return h('div', { class: 'card' }, h('p', { text: 'The save finished normally. Nothing to recover.' }));
    const V = {
      applied: ['good', '\u2714 Your save SURVIVED \u2013 completely',
        r.pagesRedone > 0
          ? 'The \u201cDONE\u201d stamp was already safe in the diary when the crash hit, so recovery finished the job: every page now has the new value.'
          : 'Everything was already in the register when the crash hit. Recovery only checked it and cleaned up the diary.'],
      rolled_back: ['good', '\u2714 Your save was CANCELLED \u2013 completely',
        'There was no safe \u201cDONE\u201d stamp, so recovery treated the save as if you had never pressed it. Every page keeps its old value, and not one page is half-changed.'],
      partial: ['bad', '\u2718 PARTIAL RESULT \u2013 this must never happen', 'Some pages changed and others did not. That would be a bug in the engine.'],
      not_crashed: ['neutral', 'No crash happened', 'The program finished normally.'],
    }[d.outcome] || ['neutral', d.outcome, ''];

    const bm = new Map((d.before || []).map((p) => [p.pageId, p])), am = new Map((d.after || []).map((p) => [p.pageId, p]));
    const ids = [...new Set([...bm.keys(), ...am.keys()])].sort((a, b) => a - b);
    const table = h('table', null,
      h('thead', null, h('tr', null, h('th', { text: 'Page' }), h('th', { text: 'Before the save' }), h('th'), h('th', { text: 'After the crash + recovery' }), h('th'))),
      h('tbody', null, ids.map((id) => {
        const b = bm.get(id), a = am.get(id), changed = (b ? b.text : null) !== (a ? a.text : null) || (b ? b.version : null) !== (a ? a.version : null);
        const wanted = S.writes.some((w) => w.pageId === id);
        return h('tr', { class: changed && wanted ? 'changed' : '' }, h('td', { text: String(id) }), h('td', { class: 'mono' }, valueOf(b, true)),
          h('td', { class: 'rs-arrow', text: '\u2192' }), h('td', { class: 'mono' }, valueOf(a, true)),
          h('td', null, wanted ? (changed ? h('span', { class: 'badge green', text: 'updated' }) : h('span', { class: 'badge grey', text: 'unchanged' })) : h('span', { class: 'muted small', text: 'not part of this save' })));
      })));

    const kv = h('dl', { class: 'kv' });
    for (const [k, v] of [['diary entries read', r.walRecordsScanned], ['saves with DONE stamp', r.committedTransactions], ['saves without stamp (ignored)', r.incompleteTransactions],
      ['pages copied from diary', r.pagesRedone], ['entries already up to date', r.recordsSkipped], ['torn diary bytes dropped', r.tornTailBytesDiscarded],
      ['damaged copies at start', r.corruptSlotsAtOpen], ['pages with no intact copy', r.unrecoverablePages], ['recovery time', fmtMs(r.millis)]]) kv.append(h('dt', { text: k }), h('dd', { text: String(v) }));

    return h('div', { class: 'stack' },
      h('div', { class: 'rs-verdict ' + V[0] }, h('h2', { text: V[1] }), h('p', { text: V[2] }),
        d.crashed ? h('div', { class: 'small' }, 'This is what the design promises for this crash point: ',
          d.expectationMet ? h('span', { class: 'badge green', text: 'as expected' }) : h('span', { class: 'badge red', text: 'NOT as expected' })) : null),
      h('div', { class: 'card' }, h('h3', { text: 'Your pages: before \u2192 after' }), h('div', { class: 'table-wrap' }, table)),
      h('details', { class: 'card rs-tech' }, h('summary', { text: 'Technical details (for the curious)' }), kv,
        h('h3', { style: 'margin-top:14px', text: d.simulated ? 'What the crash injector reported' : 'Output of the killed process' }), h('pre', { text: d.childOutput || '(no output)' })));
  }

  // ---------------------------------------------------------------- wiring
  const back = document.getElementById('btnRsBack');
  if (back) back.addEventListener('click', () => go('write'));
  render();
})();
