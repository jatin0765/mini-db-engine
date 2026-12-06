/* Cyberpunk UI layer — purely additive on top of app.js / engine logic.
   Never touches storage-engine behaviour, only presentation + a guided onboarding flow. */
'use strict';

(function () {

  // ============================================================ BOOT SEQUENCE
  const BOOT_LINES = [
    ['ok', 'MINI-DB ENGINE // JATIN PRAKASH'],
    ['dim', 'kernel: browser-runtime  arch: js-vm  mode: simulated-disk'],
    ['dim', 'mounting storage subsystem...'],
    ['ok', '[ OK ] page manager      2 slots/page, CRC32 verify'],
    ['ok', '[ OK ] write-ahead log   fsync before data'],
    ['ok', '[ OK ] copy-on-write     spare-slot writer'],
    ['ok', '[ OK ] recovery manager  replay-on-open'],
    ['warn', '[WARN] java-engine       backend not reachable on 127.0.0.1:8080'],
    ['ok', '[ OK ] falling back      ENGINE = BROWSER (js, no setup needed)'],
    ['dim', 'handing off to crash configurator...'],
  ];

  function runBoot(done) {
    const boot = document.getElementById('boot');
    const box = document.getElementById('bootLines');
    let cancelled = false;
    let i = 0;

    function finish() {
      if (cancelled) return;
      cancelled = true;
      boot.classList.add('hidden');
      done();
    }

    function nextLine() {
      if (cancelled) return;
      if (i >= BOOT_LINES.length) { setTimeout(finish, 350); return; }
      const [kind, text] = BOOT_LINES[i++];
      const div = document.createElement('div');
      div.className = 'ln' + (kind === 'warn' ? ' warn' : '');
      div.textContent = text;
      box.appendChild(div);
      if (i === BOOT_LINES.length) {
        const cur = document.createElement('span');
        cur.className = 'boot-cursor';
        box.appendChild(cur);
      }
      setTimeout(nextLine, kind === 'warn' ? 420 : 130);
    }

    document.getElementById('btnSkipBoot').addEventListener('click', finish);
    document.addEventListener('keydown', function esc(e) {
      if (e.key === 'Escape' && !boot.classList.contains('hidden')) { finish(); document.removeEventListener('keydown', esc); }
    });
    nextLine();
  }

  // ============================================================ CRASH CONFIGURATOR WIZARD
  const wzState = { engine: 'browser', kind: 'process', point: '' };
  let wzStep = 1;
  const TOTAL_STEPS = 3;

  const STEP_DEFS = {
    1: {
      label: 'Which engine do you want to run?',
      key: 'engine',
      opts: [
        { v: 'browser', title: 'Browser engine', sub: 'JavaScript, simulated disk — works instantly, no setup', danger: false },
        { v: 'java', title: 'Java engine', sub: 'Real files + real kill -9 — needs the backend running separately', danger: false },
      ],
    },
    2: {
      label: 'What kind of crash should the system simulate?',
      key: 'kind',
      browserOnly: true,
      opts: [
        { v: 'process', title: 'Process killed (kill -9)', sub: 'The OS page cache survives — only the process dies', danger: false },
        { v: 'power', title: 'Power loss', sub: 'Unsynced writes are lost, reordered or torn', danger: true },
      ],
    },
    3: {
      label: 'When should the writer be killed?',
      key: 'point',
      opts: [
        { v: '', title: 'No crash', sub: 'Commit normally, no simulation', danger: false },
        { v: 'WAL_AFTER_SYNC', title: 'After the commit is durable', sub: 'Expect: data survives the crash', danger: false },
        { v: 'WAL_BEFORE_COMMIT_RECORD', title: 'Before the commit record', sub: 'Expect: the update vanishes completely', danger: true },
        { v: 'DATA_TORN_PAGE_WRITE', title: 'Mid-write (torn page)', sub: 'Expect: garbage in the spare slot, current copy stays valid', danger: true },
      ],
    },
  };

  function renderWizardStep() {
    document.querySelectorAll('.wizard-steps .ws').forEach((el) => {
      const n = Number(el.dataset.ws);
      el.classList.toggle('done', n < wzStep);
      el.classList.toggle('now', n === wzStep);
    });
    const def = STEP_DEFS[wzStep];
    const body = document.getElementById('wizardBody');
    body.innerHTML = '';
    const q = document.createElement('div');
    q.className = 'wz-q';
    const label = document.createElement('label');
    label.textContent = def.label;
    q.appendChild(label);
    const grid = document.createElement('div');
    grid.className = 'wz-opts' + (def.opts.length > 2 ? ' wide' : '');
    for (const o of def.opts) {
      const disabled = def.key === 'engine' ? false : (wzState.engine === 'java' && def.browserOnly);
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'wz-opt' + (wzState[def.key] === o.v ? ' sel' + (o.danger ? ' danger' : '') : '');
      if (disabled) btn.disabled = true;
      const b = document.createElement('b'); b.textContent = o.title;
      const s = document.createElement('span'); s.textContent = o.sub;
      btn.append(b, s);
      btn.addEventListener('click', () => { wzState[def.key] = o.v; renderWizardStep(); });
      grid.appendChild(btn);
    }
    body.appendChild(q);
    body.appendChild(grid);
    document.getElementById('wzBack').style.visibility = wzStep === 1 ? 'hidden' : 'visible';
    document.getElementById('wzNext').textContent = wzStep === TOTAL_STEPS ? 'Start simulation \u2192' : 'Continue \u2192';
  }

  function finishWizard() {
    document.getElementById('wizard').classList.add('hidden');
    try {
      if (typeof switchMode === 'function' && typeof state === 'object') {
        if (state.mode !== wzState.engine) switchMode(wzState.engine);
      }
    } catch (e) { /* app.js not ready yet, ignore */ }
    // apply crash config once the app has loaded its points list
    const applyLater = () => {
      const crashSel = document.getElementById('crashSel');
      const crashKind = document.getElementById('crashKind');
      if (crashSel && [...crashSel.options].some((o) => o.value === wzState.point)) crashSel.value = wzState.point;
      if (crashKind) crashKind.value = wzState.kind;
      if (typeof updateCrashHint === 'function') updateCrashHint();
    };
    setTimeout(applyLater, 400);
    setTimeout(applyLater, 1400);
    goToPage('write');
    if (window.cpToast) window.cpToast('Configuration applied — engine: ' + wzState.engine.toUpperCase() +
      (wzState.point ? ', crash armed at ' + wzState.point : ', no crash armed'));
  }

  function runWizard() {
    wzStep = 1;
    document.getElementById('wizard').classList.remove('hidden');
    renderWizardStep();
    document.getElementById('wzNext').onclick = () => {
      if (wzStep < TOTAL_STEPS) { wzStep++; renderWizardStep(); } else { finishWizard(); }
    };
    document.getElementById('wzBack').onclick = () => { if (wzStep > 1) { wzStep--; renderWizardStep(); } };
    document.getElementById('wzSkip').onclick = () => { finishWizard(); };
  }

  // ============================================================ SOUND (Web Audio, synthesized — no external files)
  let audioCtx = null;
  let soundOn = localStorage.getItem('minidb-sound') !== 'off';
  function ctx() { if (!audioCtx) audioCtx = new (window.AudioContext || window.webkitAudioContext)(); return audioCtx; }
  function beep(freq, dur, type, gain) {
    if (!soundOn) return;
    try {
      const c = ctx();
      const osc = c.createOscillator(); const g = c.createGain();
      osc.type = type || 'sine'; osc.frequency.value = freq;
      g.gain.value = gain || 0.05;
      g.gain.exponentialRampToValueAtTime(0.0001, c.currentTime + dur);
      osc.connect(g); g.connect(c.destination);
      osc.start(); osc.stop(c.currentTime + dur);
    } catch (e) { /* audio unavailable, ignore silently */ }
  }
  function soundCommit() { beep(880, .08, 'sine', .04); }
  function soundWrite() { beep(660, .05, 'triangle', .035); }
  function soundCrash() {
    if (!soundOn) return;
    beep(120, .35, 'sawtooth', .07);
    setTimeout(() => beep(70, .3, 'square', .06), 60);
  }
  function updateSoundBtn() {
    const b = document.getElementById('btnSound');
    b.classList.toggle('on', soundOn);
    b.textContent = soundOn ? '\u266A' : '\u266A\u0338';
    b.title = soundOn ? 'Sound on — click to mute' : 'Sound off — click to enable';
  }

  // ============================================================ HUD ticker
  const hudState = { writes: 0, lastMinuteWrites: [], bootTime: Date.now() };
  function tickUptime() {
    const s = Math.floor((Date.now() - hudState.bootTime) / 1000);
    const hh = String(Math.floor(s / 3600)).padStart(2, '0');
    const mm = String(Math.floor((s % 3600) / 60)).padStart(2, '0');
    const ss = String(s % 60).padStart(2, '0');
    const el = document.getElementById('hudUptime');
    if (el) el.textContent = hh + ':' + mm + ':' + ss;
  }
  setInterval(tickUptime, 1000);

  window.onEngineStats = function (s) {
    const set = (id, v) => { const el = document.getElementById(id); if (el) el.textContent = String(v); };
    set('hudCommits', s.commits ?? 0);
    set('hudVerified', s.pageReads ?? 0);
    set('hudCrc', s.crcFailures ?? 0);
  };

  window.onWriteEvent = function () {
    hudState.writes++;
    const now = Date.now();
    hudState.lastMinuteWrites.push(now);
    hudState.lastMinuteWrites = hudState.lastMinuteWrites.filter((t) => now - t < 10000);
    const el = document.getElementById('hudWrites');
    if (el) el.textContent = String((hudState.lastMinuteWrites.length / 10).toFixed(1));
    soundWrite();
    pulseFire();
  };

  window.onEngineLog = function (kind) {
    if (kind === 'ok') { soundCommit(); pulseFire(); }
    else if (kind === 'err') beep(200, .12, 'square', .04);
  };

  window.onPagesRendered = function () {
    // flash the most recently touched card if we can find one quickly (best-effort, non-critical)
  };

  // ============================================================ PAGE NAV (Write vs Dashboard as separate screens)
  function goToPage(name) {
    document.querySelectorAll('.app-page').forEach((el) => el.classList.toggle('active', el.id === 'page-' + name));
    document.querySelectorAll('.pagenav button').forEach((el) => el.classList.toggle('active', el.dataset.page === name));
    window.scrollTo({ top: 0, behavior: 'instant' in window ? 'instant' : 'auto' });
  }
  window.goToPage = goToPage;

  // ============================================================ INTEGRITY GAUGE
  const GAUGE_CIRC = 326.7;
  window.onEngineStats = (function (orig) {
    return function (s) {
      if (orig) orig(s);
      const total = Math.max(1, (s.pageReads || 0) + (s.pagesWritten || 0));
      const damage = (s.crcFailures || 0) * 4 + (s.fallbackReads || 0) * 2;
      const pct = Math.max(0, Math.min(100, 100 - (damage / total) * 100));
      const fill = document.getElementById('gaugeFill');
      const val = document.getElementById('gaugeVal');
      if (fill) {
        fill.style.strokeDashoffset = String(GAUGE_CIRC * (1 - pct / 100));
        fill.style.stroke = pct > 85 ? 'var(--cyan)' : pct > 50 ? 'var(--amber)' : 'var(--red)';
      }
      if (val) val.textContent = Math.round(pct) + '%';

      bumpStat('stCommits', s.commits);
      bumpStat('stPagesWritten', s.pagesWritten);
      bumpStat('stPageReads', s.pageReads);
      bumpStat('stCheckpoints', s.checkpoints);
      bumpStat('stCrc', s.crcFailures);
      bumpStat('stFallback', s.fallbackReads);
    };
  })(null);

  const lastStatVals = {};
  function bumpStat(id, val) {
    const el = document.getElementById(id);
    if (!el) return;
    const v = el.querySelector('.v');
    if (!v) return;
    if (lastStatVals[id] !== undefined && lastStatVals[id] !== val) {
      v.classList.remove('bump'); void v.offsetWidth; v.classList.add('bump');
    }
    lastStatVals[id] = val;
  }

  // ============================================================ PULSE LINE (EKG-style live activity)
  const pulseCanvas = document.getElementById('pulseLine');
  const pulseSpikes = [];
  function pulseFire() { pulseSpikes.push({ t: performance.now(), h: 0.6 + Math.random() * 0.4 }); }
  function drawPulse() {
    if (!pulseCanvas) { requestAnimationFrame(drawPulse); return; }
    const ctx2 = pulseCanvas.getContext('2d');
    const w = pulseCanvas.width, hgt = pulseCanvas.height, mid = hgt / 2;
    ctx2.clearRect(0, 0, w, hgt);
    ctx2.strokeStyle = 'rgba(0,232,255,.55)';
    ctx2.lineWidth = 1.4;
    ctx2.beginPath();
    const now = performance.now();
    for (let x = 0; x < w; x++) {
      const t = now - (w - x) * 8;
      let y = mid;
      for (const sp of pulseSpikes) {
        const dt = t - sp.t;
        if (dt > -30 && dt < 120) {
          const k = Math.exp(-Math.pow((dt) / 22, 2)) * sp.h;
          y -= k * (mid - 2) * (dt < 0 ? 0.3 : 1);
        }
      }
      x === 0 ? ctx2.moveTo(x, y) : ctx2.lineTo(x, y);
    }
    ctx2.stroke();
    while (pulseSpikes.length && now - pulseSpikes[0].t > 2000) pulseSpikes.shift();
    requestAnimationFrame(drawPulse);
  }
  requestAnimationFrame(drawPulse);

  // ============================================================ MATRIX RAIN (ambient background, always low-opacity)
  (function matrixRain() {
    const canvas = document.getElementById('matrixRain');
    if (!canvas) return;
    const c = canvas.getContext('2d');
    const chars = '01アイウエオカキクケコサシスセソ{}<>/*+-01';
    let cols, drops;
    function size() {
      canvas.width = window.innerWidth; canvas.height = window.innerHeight;
      cols = Math.floor(canvas.width / 16);
      drops = new Array(cols).fill(0).map(() => Math.random() * -50);
    }
    size();
    window.addEventListener('resize', size);
    const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    if (reduce) return; // respect reduced-motion — leave canvas blank
    function frame() {
      c.fillStyle = 'rgba(7,8,12,.14)';
      c.fillRect(0, 0, canvas.width, canvas.height);
      c.fillStyle = '#39ff88';
      c.font = '14px monospace';
      for (let i = 0; i < cols; i++) {
        const ch = chars[Math.floor(Math.random() * chars.length)];
        c.fillText(ch, i * 16, drops[i] * 16);
        if (drops[i] * 16 > canvas.height && Math.random() > 0.975) drops[i] = 0;
        drops[i]++;
      }
      requestAnimationFrame(frame);
    }
    frame();
  })();

  // ============================================================ PARTICLE BURST (on survived-crash recovery)
  function particleBurst(color) {
    const canvas = document.getElementById('particles');
    if (!canvas) return;
    canvas.width = window.innerWidth; canvas.height = window.innerHeight;
    const c = canvas.getContext('2d');
    const cx = canvas.width / 2, cy = canvas.height / 2;
    const parts = Array.from({ length: 46 }, () => ({
      x: cx, y: cy, a: Math.random() * Math.PI * 2, sp: 2 + Math.random() * 5, life: 1,
    }));
    function frame() {
      c.clearRect(0, 0, canvas.width, canvas.height);
      let alive = false;
      for (const p of parts) {
        if (p.life <= 0) continue;
        alive = true;
        p.x += Math.cos(p.a) * p.sp; p.y += Math.sin(p.a) * p.sp; p.life -= 0.02;
        c.globalAlpha = Math.max(0, p.life);
        c.fillStyle = color;
        c.fillRect(p.x, p.y, 3, 3);
      }
      c.globalAlpha = 1;
      if (alive) requestAnimationFrame(frame); else c.clearRect(0, 0, canvas.width, canvas.height);
    }
    frame();
  }

  // ============================================================ CRASH GLITCH + BREACH TAKEOVER
  const BREACH_LINES_KILL = [
    ['dim', 'signal: SIGKILL  target: writer-process'],
    ['bad', '[FATAL] process terminated mid-operation'],
    ['dim', 'disk state: frozen at last fsync boundary'],
    ['dim', 'handing off to recovery manager...'],
  ];
  const BREACH_LINES_POWER = [
    ['dim', 'signal: POWER_LOSS  target: simulated disk'],
    ['bad', '[FATAL] unsynced writes dropped / reordered / torn'],
    ['dim', 'disk state: whatever reached the platter, and no more'],
    ['dim', 'handing off to recovery manager...'],
  ];

  window.onCrashEvent = function (kind) {
    soundCrash();
    document.body.classList.add('glitching', 'shaking');
    const flash = document.getElementById('glitchFlash');
    flash.classList.remove('hit'); void flash.offsetWidth; flash.classList.add('hit');
    setTimeout(() => document.body.classList.remove('glitching', 'shaking'), 400);

    const breach = document.getElementById('breach');
    const title = document.getElementById('breachTitle');
    const linesBox = document.getElementById('breachLines');
    title.textContent = kind === 'power' ? 'POWER LOSS SIMULATED' : 'SIGKILL RECEIVED';
    linesBox.innerHTML = '';
    breach.classList.remove('hidden');
    const lines = kind === 'power' ? BREACH_LINES_POWER : BREACH_LINES_KILL;
    lines.forEach(([cls, text], i) => {
      setTimeout(() => {
        const div = document.createElement('div');
        div.className = 'bl' + (cls === 'bad' ? ' bad' : cls === 'ok' ? ' ok' : '');
        div.textContent = '> ' + text;
        linesBox.appendChild(div);
      }, i * 140);
    });
    setTimeout(() => breach.classList.add('hidden'), 1300 + lines.length * 140);
  };

  window.onCrashOutcome = function (survived) {
    if (survived) {
      particleBurst('#39ff88');
      const badge = document.getElementById('threatBadge');
      if (badge) { badge.textContent = 'THREAT LEVEL: NEUTRALIZED'; badge.classList.remove('active'); }
    } else {
      const badge = document.getElementById('threatBadge');
      if (badge) { badge.textContent = 'THREAT LEVEL: DATA LOST'; badge.classList.add('active'); }
    }
    setTimeout(() => {
      const badge = document.getElementById('threatBadge');
      if (badge) { badge.textContent = 'THREAT LEVEL: NOMINAL'; badge.classList.remove('active'); }
    }, 5000);
  };

  // ============================================================ TOAST helper reuse (falls back if app.js toast missing)
  window.cpToast = function (msg) {
    if (typeof toast === 'function') toast(msg, 'ok');
  };

  // ============================================================ HEX VIEWER
  function bytesFromPage(p) {
    if (p.binary) return null; // raw binary bytes not exposed to the browser client — show a notice instead
    const enc = new TextEncoder();
    return enc.encode(p.text || '');
  }

  window.showHexView = function (p) {
    const bytes = bytesFromPage(p);
    const box = document.createElement('div');
    const h2 = document.createElement('h2'); h2.textContent = 'Page ' + p.pageId + ' — raw bytes';
    box.appendChild(h2);
    if (!bytes) {
      const msg = document.createElement('p'); msg.className = 'muted';
      msg.textContent = 'Binary content (' + (p.size || 0) + ' bytes) — not rendered as text.';
      box.appendChild(msg);
    } else if (bytes.length === 0) {
      const msg = document.createElement('p'); msg.className = 'muted'; msg.textContent = '(empty page — 0 bytes)';
      box.appendChild(msg);
    } else {
      const dump = document.createElement('div'); dump.className = 'hexdump';
      for (let off = 0; off < bytes.length; off += 16) {
        const row = document.createElement('div'); row.className = 'row';
        const offEl = document.createElement('span'); offEl.className = 'off';
        offEl.textContent = off.toString(16).padStart(6, '0').toUpperCase();
        const bytesEl = document.createElement('span'); bytesEl.className = 'bytes';
        const asciiEl = document.createElement('span'); asciiEl.className = 'ascii';
        let hexStr = '', asciiStr = '';
        for (let j = 0; j < 16; j++) {
          const idx = off + j;
          if (idx < bytes.length) {
            const b = bytes[idx];
            hexStr += b.toString(16).padStart(2, '0').toUpperCase() + ' ';
            asciiStr += (b >= 32 && b < 127) ? String.fromCharCode(b) : '.';
          } else hexStr += '   ';
          if (j === 7) hexStr += ' ';
        }
        bytesEl.textContent = hexStr;
        asciiEl.textContent = asciiStr;
        row.append(offEl, bytesEl, asciiEl);
        dump.appendChild(row);
      }
      box.appendChild(dump);
      const note = document.createElement('p'); note.className = 'muted small'; note.style.marginTop = '8px';
      note.textContent = bytes.length + ' bytes shown as UTF-8 encoding of the page content.';
      box.appendChild(note);
    }
    if (typeof openModal === 'function') openModal(box);
  };

  // ============================================================ COMMAND PALETTE
  function commandList() {
    const cmds = [
      { name: 'Go to: Write & commit', hint: 'page', run: () => goToPage('write') },
      { name: 'Go to: Recovery story', hint: 'page', run: () => goToPage('recovery') },
      { name: 'Go to: Database', hint: 'tab', run: () => { goToPage('dashboard'); showTab('db'); } },
      { name: 'Go to: Write-Ahead Log', hint: 'tab', run: () => { goToPage('dashboard'); showTab('wal'); } },
      { name: 'Go to: Crash Lab', hint: 'tab', run: () => { goToPage('dashboard'); showTab('lab'); } },
      { name: 'Go to: Reports', hint: 'tab', run: () => { goToPage('dashboard'); showTab('reports'); } },
      { name: 'Go to: How it works', hint: 'tab', run: () => { goToPage('dashboard'); showTab('how'); } },
      { name: 'Write page', hint: 'action', run: () => { goToPage('write'); document.getElementById('btnWrite').click(); } },
      { name: 'Commit transaction', hint: 'action', run: () => { goToPage('write'); document.getElementById('btnTx').click(); } },
      { name: 'Verify all pages', hint: 'action', run: () => { goToPage('dashboard'); showTab('db'); document.getElementById('btnVerify').click(); } },
      { name: 'Checkpoint WAL', hint: 'action', run: () => { goToPage('dashboard'); showTab('wal'); document.getElementById('btnCheckpoint').click(); } },
      { name: 'Reset database', hint: 'danger', run: () => document.getElementById('btnReset').click() },
      { name: 'Demo 1: crash after commit (survives)', hint: 'preset', run: () => { goToPage('write'); document.querySelector('[data-preset="durable"]').click(); } },
      { name: 'Demo 2: crash before commit (vanishes)', hint: 'preset', run: () => { goToPage('write'); document.querySelector('[data-preset="early"]').click(); } },
      { name: 'Demo 3: torn page write', hint: 'preset', run: () => { goToPage('write'); document.querySelector('[data-preset="torn"]').click(); } },
      { name: 'Run the full crash matrix', hint: 'action', run: () => { goToPage('dashboard'); showTab('lab'); document.getElementById('btnMatrix').click(); } },
      { name: 'Reconfigure crash scenario', hint: 'wizard', run: () => runWizard() },
      { name: 'Toggle sound', hint: 'ui', run: () => document.getElementById('btnSound').click() },
    ];
    return cmds;
  }

  let cmdkActive = 0;
  let cmdkFiltered = [];
  function openCmdk() {
    const el = document.getElementById('cmdk');
    el.classList.remove('hidden');
    const input = document.getElementById('cmdkInput');
    input.value = '';
    renderCmdk('');
    setTimeout(() => input.focus(), 10);
  }
  function closeCmdk() { document.getElementById('cmdk').classList.add('hidden'); }
  function renderCmdk(q) {
    const all = commandList();
    cmdkFiltered = q ? all.filter((c) => c.name.toLowerCase().includes(q.toLowerCase())) : all;
    cmdkActive = 0;
    const list = document.getElementById('cmdkList');
    list.innerHTML = '';
    if (!cmdkFiltered.length) {
      const div = document.createElement('div'); div.className = 'cmdk-item'; div.textContent = 'no matching command';
      list.appendChild(div); return;
    }
    cmdkFiltered.forEach((c, i) => {
      const div = document.createElement('div');
      div.className = 'cmdk-item' + (i === 0 ? ' active' : '');
      const b = document.createElement('b'); b.textContent = c.name;
      const hint = document.createElement('span'); hint.textContent = c.hint;
      div.append(b, hint);
      div.addEventListener('click', () => { c.run(); closeCmdk(); });
      list.appendChild(div);
    });
  }
  function moveCmdk(delta) {
    if (!cmdkFiltered.length) return;
    cmdkActive = (cmdkActive + delta + cmdkFiltered.length) % cmdkFiltered.length;
    [...document.getElementById('cmdkList').children].forEach((el, i) => el.classList.toggle('active', i === cmdkActive));
    const active = document.getElementById('cmdkList').children[cmdkActive];
    if (active) active.scrollIntoView({ block: 'nearest' });
  }

  // ============================================================ WIRE UP
  document.addEventListener('DOMContentLoaded', () => {
    updateSoundBtn();
    document.getElementById('btnSound').addEventListener('click', () => {
      soundOn = !soundOn;
      localStorage.setItem('minidb-sound', soundOn ? 'on' : 'off');
      updateSoundBtn();
      if (soundOn) beep(880, .05, 'sine', .04);
    });

    document.querySelectorAll('.pagenav button').forEach((btn) => btn.addEventListener('click', () => goToPage(btn.dataset.page)));
    const goDash = document.getElementById('btnGoDashboard'); if (goDash) goDash.addEventListener('click', () => goToPage('dashboard'));
    const goWrite = document.getElementById('btnGoWrite'); if (goWrite) goWrite.addEventListener('click', () => goToPage('write'));

    document.getElementById('btnCmdk').addEventListener('click', openCmdk);
    document.addEventListener('keydown', (e) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); openCmdk(); }
      else if (e.key === 'Escape' && !document.getElementById('cmdk').classList.contains('hidden')) closeCmdk();
      else if (!document.getElementById('cmdk').classList.contains('hidden')) {
        if (e.key === 'ArrowDown') { e.preventDefault(); moveCmdk(1); }
        else if (e.key === 'ArrowUp') { e.preventDefault(); moveCmdk(-1); }
        else if (e.key === 'Enter') { e.preventDefault(); const c = cmdkFiltered[cmdkActive]; if (c) { c.run(); closeCmdk(); } }
      }
    });
    document.getElementById('cmdkInput').addEventListener('input', (e) => renderCmdk(e.target.value));
    document.getElementById('cmdk').addEventListener('click', (e) => { if (e.target.id === 'cmdk') closeCmdk(); });

    runBoot(() => runWizard());
  });
})();
