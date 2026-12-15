// Ablauftests: App bleibt im Speicher (WebView wird nicht neu geladen) – Rückkehr am nächsten Tag,
// Weckzeit nach dem Klingeln am selben Tag ändern, Scharfstellen beim Start.
// Ausführen: cd tests && npm install && npm test
const fakeClock = require('./fake-clock');
const { JSDOM } = require('jsdom');
const fs = require('fs');
const path = require('path');
const { withLang } = require('./lang-bridge');
const ASSETS = process.argv[2] || path.join(__dirname, '..', 'app', 'src', 'main', 'assets');
const html = fs.readFileSync(path.join(ASSETS, 'index.html'), 'utf8')
  .replace('<link rel="stylesheet" href="app.css">', () => '<style>' + fs.readFileSync(path.join(ASSETS, 'app.css'), 'utf8') + '</style>')
  .replace('<script src="app.js"></script>', () => '<script>' + fs.readFileSync(path.join(ASSETS, 'app.js'), 'utf8') + '</script>');
const LS = 'schichtplan-native-v1';
let fails = 0;
const ok = (c, m) => { console.log((c ? 'OK   ' : 'FAIL ') + m); if (!c) fails++; };
const sleep = ms => new Promise(r => setTimeout(r, ms));
const at = (y, mo, d, h, mi) => new Date(y, mo - 1, d, h, mi, 0).getTime();

/* Verstellbare Uhr: dasselbe Fenster erlebt einen späteren Zeitpunkt (App bleibt im Speicher) */
let win = null;
function setClock(ms) { fakeClock(globalThis, ms); if (win) fakeClock(win, ms); }

function makeBridge() {
  return withLang({
    store: {}, windowSyncs: 0,
    setAlarmForDateSilent(y, mo, d, h, mi, key) {
      if (at(y, mo, d, h, mi) <= Date.now()) return false;
      this.store[key] = { y, mo, d, h, mi }; return true;
    },
    setAlarmForDate(...a) { return this.setAlarmForDateSilent(...a); },
    cancelAlarm(key) {
      const had = key in this.store || key + '#snooze' in this.store;
      delete this.store[key]; delete this.store[key + '#snooze']; return had;
    },
    cancelAllAlarms() { this.store = {}; return 0; },
    getScheduledKeys() { return JSON.stringify(Object.keys(this.store)); },
    getScheduledAlarms() {
      return JSON.stringify(Object.entries(this.store).filter(([k]) => !k.endsWith('#snooze')).map(([key, v]) => ({ key, ...v })));
    },
    syncAlarmWindow() { this.windowSyncs++; return 0; },
    isStoreMigrated() { return true; }, setStoreMigrated() {},
    getAlarmOptions() { return '{}'; }, setAlarmOptions() { return true; }, updateWidget() {},
    /* Android: Wecker löst aus → Eintrag verschwindet aus dem nativen Speicher */
    fire(key) { delete this.store[key]; }
  }, ASSETS);
}
function open(storage, bridge) {
  const start = Date.now();
  const dom = new JSDOM(html, {
    runScripts: 'dangerously', pretendToBeVisual: true, url: 'https://localhost/',
    beforeParse(w) {
      fakeClock(w, start);
      for (const k in storage) w.localStorage.setItem(k, storage[k]);
      w.localStorage.setItem('schichtplan-wizard-done', '1');
      w.Android = bridge; w.scrollTo = () => {};
    }
  });
  win = dom.window; return win;
}
const state = w => JSON.parse(w.localStorage.getItem(LS));
function pickTime(w, chipId, v) {
  w.document.getElementById(chipId).click();
  const n = w.document.getElementById('tsNative'); n.value = v; n.dispatchEvent(new w.Event('change'));
  w.document.getElementById('tsApply').click();
}
const base = () => ({
  startDate: '2026-10-26', weeksCount: 1, bundesland: 'NI', pattern: [2, 2, 2, 2, 2, 1, 1], exceptions: [],
  alarmTimes: { 1: '07:00', 2: '05:30', 3: '13:00', 4: '21:00' },
  alarmEnabled: { 1: false, 2: true, 3: false, 4: false }, autoSchedule: { 1: false, 2: true, 3: false, 4: false, free: false },
  activeAlarms: [], freeAlarm: { enabled: false, time: '07:00', days: [0, 1, 2, 3, 4] }, wizardDone: true
});
const todayCell = w => { const c = w.document.querySelector('.cday.today .dnum'); return c && c.textContent; };

(async () => {
  // ── 1. App bleibt über Nacht offen, Wecker klingelt, Nutzer kehrt zurück
  {
    setClock(at(2026, 11, 2, 20, 0));
    const br = makeBridge(), w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    ok(todayCell(w) === '2.' && /03\.11|Morgen|morgen/.test(w.document.getElementById('nextAlarm').textContent), 'Abend: heute = 2., nächster Wecker morgen');
    setClock(at(2026, 11, 3, 5, 0)); w.onAppResumed(); await sleep(20);
    ok(/heute/i.test(w.document.getElementById('nextAlarm').textContent), 'Rückkehr vor dem Wecker: „Nächster Wecker“ = heute (ist: ' + w.document.getElementById('nextAlarm').textContent.trim() + ')');
    setClock(at(2026, 11, 3, 5, 40)); br.fire('shift-2026-11-03-t2');
    w.onAppResumed(); await sleep(20);
    ok(todayCell(w) === '3.', 'Rückkehr am nächsten Tag: Kalender markiert den 3. (ist: ' + todayCell(w) + ')');
    const nx = w.document.getElementById('nextAlarm').textContent;
    ok(/orgen/.test(nx), 'Rückkehr: „Nächster Wecker“ = morgen, nicht der schon geklingelte (ist: ' + nx.trim() + ')');
    ok(w.document.getElementById('hdrCalDay').textContent === '3', 'Rückkehr: Datum im Kopf ist der 3.');
    ok(!state(w).activeAlarms.some(a => a.alarmKey === 'shift-2026-11-03-t2'), 'Rückkehr: geklingelter Wecker ist aus der Liste');
  }
  // ── 2. Rückkehr wirft Eingaben nicht weg: gewählter Monat und offenes Tages-Sheet bleiben
  {
    setClock(at(2026, 11, 3, 10, 0));
    const br = makeBridge(), w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    const d = w.document;
    d.getElementById('nextM').click(); const title = d.getElementById('mTitle').textContent;
    d.querySelectorAll('.cday.click')[4].click();
    w.onAppResumed(); await sleep(20);
    ok(d.getElementById('mTitle').textContent === title, 'Rückkehr am selben Tag: gewählter Monat bleibt');
    ok(d.getElementById('overlay').classList.contains('open'), 'Rückkehr: offenes Tages-Sheet bleibt offen');
  }
  // ── 3. Weckzeit zum Ausprobieren: klingelt, danach am selben Tag neue Uhrzeit
  {
    setClock(at(2026, 11, 3, 10, 0));
    const br = makeBridge(), w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    pickTime(w, 'tp2', '10:05'); await sleep(900);
    ok(br.store['shift-2026-11-03-t2'] && br.store['shift-2026-11-03-t2'].mi === 5, 'Früh auf 10:05 → Wecker für heute gestellt');
    setClock(at(2026, 11, 3, 10, 6)); br.fire('shift-2026-11-03-t2');
    pickTime(w, 'tp2', '10:15'); await sleep(900);
    const a = br.store['shift-2026-11-03-t2'];
    ok(a && a.h === 10 && a.mi === 15, 'nach dem Klingeln auf 10:15 → klingelt heute noch einmal');
    ok(state(w).activeAlarms.filter(x => x.alarmKey === 'shift-2026-11-03-t2').length === 1, 'genau ein Eintrag für heute in der Liste');
  }
  // ── 4. Laufendes Schlummern wird durch den Abgleich nicht gelöscht
  {
    setClock(at(2026, 11, 3, 5, 0));
    const br = makeBridge(), w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    setClock(at(2026, 11, 3, 5, 31)); br.fire('shift-2026-11-03-t2');
    br.store['shift-2026-11-03-t2#snooze'] = { y: 2026, mo: 11, d: 3, h: 5, mi: 36 };
    w.onAppResumed(); pickTime(w, 'tp3', '13:30'); await sleep(900);
    ok('shift-2026-11-03-t2#snooze' in br.store, 'Schlummer-Wecker bleibt nach Rückkehr und Abgleich bestehen');
    ok(!('shift-2026-11-03-t2' in br.store), 'der schon geklingelte Wecker (05:30) wird nicht neu gestellt');
  }
  // ── 5. Start ohne jede Änderung: Wecker werden trotzdem scharf gestellt (neues Handy aus Sicherung)
  {
    setClock(at(2026, 11, 3, 10, 0));
    const br = makeBridge(); let w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    const saved = w.localStorage.getItem(LS); br.windowSyncs = 0;
    w = open({ [LS]: saved }, br); await sleep(50);
    ok(br.windowSyncs > 0, 'Start ohne Planänderung ruft syncAlarmWindow (' + br.windowSyncs + '×)');
  }
  // ── 6. Gelöscht bleibt gelöscht: von Hand geänderter Schicht-Wecker, später eingeschalteter Vorwecker
  {
    setClock(at(2026, 11, 3, 10, 0));
    const br = makeBridge(), w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    const d = w.document, key = 'shift-2026-11-05-t2', key2 = 'shift-2026-11-06-t2';
    const day = n => [...d.querySelectorAll('.cday.click')].find(c => c.querySelector('.dnum').textContent === n + '.').click();
    const otherChange = async v => { pickTime(w, 'tp3', v); await sleep(900); };
    day(5); d.getElementById('scnBtn').click(); await sleep(20);
    day(5); pickTime(w, 'sqt', '06:10'); d.getElementById('ssetBtn').click(); await sleep(20);
    ok(br.store[key] && br.store[key].h === 6 && state(w).activeAlarms.find(a => a.alarmKey === key).auto === false, 'Schicht-Wecker am 5. von Hand auf 06:10');
    await otherChange('13:15');
    ok(br.store[key] && br.store[key].h === 6, 'Abgleich lässt den von Hand gestellten Wecker in Ruhe');
    day(5); d.getElementById('scnBtn').click(); await sleep(20); await otherChange('13:20');
    ok(!br.store[key], 'von Hand gestellter Wecker gelöscht → kein automatischer kommt zurück');
    day(6); d.getElementById('scnBtn').click(); await sleep(20);
    const p = d.getElementById('preSel'); p.value = '30'; p.dispatchEvent(new w.Event('change', { bubbles: true })); await sleep(900);
    ok(br.store['pre-shift-2026-11-09-t2'], 'Vorwecker eingeschaltet: am 9. vorhanden');
    ok(!br.store['pre-' + key2] && !br.store['pre-' + key], 'kein Vorwecker an Tagen mit gelöschtem Wecker');
    d.getElementById('ae2').click(); await sleep(900); d.getElementById('ae2').click(); await sleep(900);
    ok(br.store[key] && br.store[key2], 'Schalter aus und wieder an stellt alle Früh-Wecker wieder her');
  }
  // ── 7. Verpasster Wecker bleibt im Android-Speicher (z. B. nach „Beenden erzwingen“): Rückkehr gleicht nicht jedes Mal neu ab
  {
    setClock(at(2026, 11, 3, 10, 0));
    const br = makeBridge(); br.store['shift-2026-11-03-t2'] = { y: 2026, mo: 11, d: 3, h: 5, mi: 30 };
    let calls = 0; const orig = br.getScheduledKeys; br.getScheduledKeys = function () { calls++; return orig.call(this); };
    const w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    calls = 0; w.onAppResumed(); w.onAppResumed(); w.onAppResumed(); await sleep(20);
    ok(calls === 0, 'Rückkehr ohne neues Ereignis: kein erneuter Abgleich (' + calls + ' Abfragen)');
  }
  // ── 8. Monatswechsel über Nacht: Kalender springt mit, ein anderer gewählter Monat und das offene Tages-Sheet bleiben
  {
    setClock(at(2026, 11, 30, 20, 0));
    const br = makeBridge(), w = open({ [LS]: JSON.stringify(base()) }, br); await sleep(50);
    const d = w.document;
    d.querySelector('.cday.click').click();
    setClock(at(2026, 12, 1, 6, 0)); w.onAppResumed(); await sleep(20);
    ok(/Dezember 2026/.test(d.getElementById('mTitle').textContent) && todayCell(w) === '1.', 'Monatswechsel: Kalender zeigt Dezember, heute = 1. (ist: ' + d.getElementById('mTitle').textContent + ')');
    ok(d.getElementById('overlay').classList.contains('open'), 'Tageswechsel: offenes Tages-Sheet bleibt offen');
    d.getElementById('nextM').click(); d.getElementById('nextM').click();
    setClock(at(2027, 1, 1, 6, 0)); w.onAppResumed(); await sleep(20);
    ok(/Februar 2027/.test(d.getElementById('mTitle').textContent), 'anderer gewählter Monat bleibt beim Monatswechsel stehen (ist: ' + d.getElementById('mTitle').textContent + ')');
  }
  console.log(fails ? '\n' + fails + ' Test(s) fehlgeschlagen' : '\nalle Tests bestanden');
  process.exit(fails ? 1 : 0);
})();
