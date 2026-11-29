// Rhythmus: bis 10 Wochen, Schalter „Rhythmus wiederholen“, Ziehen/Wischen über die Tage.
// Ausführen: cd tests && npm test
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

function makeBridge(store) {
  return withLang({
    store, migrated: true,
    setAlarmForDateSilent(y, mo, d, h, mi, key) {
      if (new Date(y, mo - 1, d, h, mi).getTime() <= Date.now()) return false;
      this.store[key] = { y, mo, d, h, mi }; return true;
    },
    setAlarmForDate(...a) { return this.setAlarmForDateSilent(...a); },
    cancelAlarm(key) { const had = key in this.store; delete this.store[key]; return had; },
    cancelAllAlarms() { for (const k in this.store) delete this.store[k]; return 0; },
    getScheduledKeys() { return JSON.stringify(Object.keys(this.store)); },
    getScheduledAlarms() { return JSON.stringify(Object.entries(this.store).map(([key, v]) => Object.assign({ key }, v))); },
    getAppVersion() { return '1.18'; },
    updateWidget() {}, getAlarmPermissionIssue() { return ''; }, syncAlarmWindow() { return 0; },
    getAlarmOptions() { return JSON.stringify({ snoozeMinutes: 5, risingVolume: false, vibrateOnly: false }); },
    setAlarmOptions() { return true; },
    isStoreMigrated() { return this.migrated; }, setStoreMigrated() { this.migrated = true; },
    exportProfile(json, name) { this.exported = { json, name }; },
    usesCustomRingtone() { return false; }, getCustomRingtoneName() { return ''; },
    testAlarm() {}, pickRingtone() {}, resetRingtone() {}
  }, ASSETS);
}
function open(storage, bridge, wizardDone = true) {
  const dom = new JSDOM(html, {
    runScripts: 'dangerously', pretendToBeVisual: true, url: 'https://localhost/',
    beforeParse(w) { fakeClock(w);
      for (const k in storage) w.localStorage.setItem(k, storage[k]);
      if (wizardDone) w.localStorage.setItem('schichtplan-wizard-done', '1');
      w.Android = bridge; w.scrollTo = () => {};
      // jsdom hat kein Layout: Raster mit 50 px je Tag – x = Wochentag × 50, y = Woche × 50;
      // y ab 1000 → Einrichtung (data-wi), sonst Schichtplan (data-idx)
      w.document.elementFromPoint = (x, y) => {
        const col = Math.round(x / 50), row = Math.round((y % 1000) / 50);
        if (col < 0 || col > 6 || row < 0) return null;
        return w.document.querySelector('.pday[data-' + (y >= 1000 ? 'wi' : 'idx') + '="' + (row * 7 + col) + '"]');
      };
    }
  });
  return dom.window;
}
const state = w => JSON.parse(w.localStorage.getItem(LS));
// Bildpunkt eines Tages (i = Index im Rhythmus)
const px = i => (i % 7) * 50, py = (i, wiz = 0) => Math.floor(i / 7) * 50 + (wiz ? 1000 : 0);
// Zeiger-Ereignis an einem Tag (i = Index)
function ptr(w, type, el, i, wiz = 0) {
  el.dispatchEvent(new w.MouseEvent(type, { bubbles: true, cancelable: true, clientX: px(i), clientY: py(i, wiz), button: 0 }));
}

(async () => {
  const base = {
    startDate: '2026-10-26', weeksCount: 2, bundesland: 'NI',
    pattern: new Array(14).fill(0), exceptions: [],
    alarmTimes: { 1: '07:00', 2: '05:30', 3: '13:00', 4: '21:00' },
    alarmEnabled: { 1: false, 2: false, 3: false, 4: false },
    activeAlarms: [], freeAlarm: { enabled: false, time: '07:00', days: [0, 1, 2, 3, 4] }
  };

  // ── Alte Stände ohne neues Feld: Rhythmus wiederholt sich wie bisher
  let w = open({ [LS]: JSON.stringify(base) }, makeBridge({})); await sleep(50);
  let $ = id => w.document.getElementById(id);
  let cell = i => w.document.querySelector('#patGrid .pday[data-idx="' + i + '"]');
  ok($('patRepeat').checked && /beginnt der Rhythmus wieder mit Woche 1/.test($('patRepeatHint').textContent), 'Standard: Rhythmus wiederholen an, Erklärung sichtbar');

  // ── bis 10 Wochen
  for (let i = 0; i < 12; i++) $('incWeeks').click();
  ok($('weeksVal').textContent === '10' && state(w).weeksCount === 10 && state(w).pattern.length === 70
     && w.document.querySelectorAll('#patGrid .pday').length === 70, 'Wochen + geht bis 10 (70 Tage), nicht weiter');
  for (let i = 0; i < 8; i++) $('decWeeks').click();
  ok(state(w).weeksCount === 2 && state(w).pattern.length === 14, 'Wochen − zurück auf 2');

  // ── Antippen bleibt wie bisher
  cell(0).click(); cell(0).click();
  ok(state(w).pattern[0] === 2, 'Antippen wechselt weiter reihum (leer → Frei → Früh)');

  // ── Gedrückt halten + ziehen überträgt die Schicht des ersten Tags
  ptr(w, 'pointerdown', cell(0), 0);
  await sleep(450);
  ok($('patGrid').classList.contains('pat-drag'), 'nach Gedrückthalten startet das Ziehen');
  [1, 2, 3, 4].forEach(i => ptr(w, 'pointermove', cell(0), i));
  ptr(w, 'pointerup', cell(0), 4);
  cell(0).click();   // Klick nach dem Loslassen darf nichts ändern
  ok(JSON.stringify(state(w).pattern.slice(0, 7)) === '[2,2,2,2,2,0,0]', 'Mo gedrückt halten + bis Fr ziehen → Mo–Fr Früh: ' + JSON.stringify(state(w).pattern.slice(0, 7)));
  ok(!$('patGrid').classList.contains('pat-drag'), 'Ziehen beendet');

  // ── Wischen vor der Haltezeit (ohne Legende) ändert nichts (Seite scrollt)
  ptr(w, 'pointerdown', cell(0), 0);
  ptr(w, 'pointermove', cell(0), 7);
  ptr(w, 'pointerup', cell(0), 7);
  await sleep(450);
  ok(JSON.stringify(state(w).pattern.slice(0, 14)) === '[2,2,2,2,2,0,0,0,0,0,0,0,0,0]', 'schnelles Wischen ohne Halten ändert keine Tage');

  // ── Legende gewählt: über Tage wischen setzt die gewählte Schicht
  w.document.querySelector('#patLegend [data-pick="1"]').click();
  ok(/mehrere Tage wischen/.test($('patHint').textContent), 'Hinweis nennt das Wischen');
  ptr(w, 'pointerdown', cell(5), 5);
  ptr(w, 'pointermove', cell(5), 6);
  ptr(w, 'pointermove', cell(5), 12);
  ptr(w, 'pointermove', cell(5), 13);
  ptr(w, 'pointerup', cell(5), 13);
  cell(5).click();
  ok(JSON.stringify(state(w).pattern) === '[2,2,2,2,2,1,1,0,0,0,0,0,1,1]', 'Frei gewählt + über Sa/So beider Wochen gewischt: ' + JSON.stringify(state(w).pattern));
  cell(7).click();
  ok(state(w).pattern[7] === 1, 'Antippen mit gewählter Legende funktioniert weiter');
  cell(7).click();
  ok(state(w).pattern[7] === 0, '… und nochmal antippen leert den Tag wie bisher');
  w.document.querySelector('#patLegend [data-pick="1"]').click();

  // ── Rhythmus nicht wiederholen: Plan endet nach der letzten Woche
  $('patRepeat').click(); await sleep(20);
  ok(state(w).patternRepeat === false && /bis \d/.test($('patRepeatHint').textContent) && /08\.11\.2026/.test($('patRepeatHint').textContent),
     'Schalter aus: gespeichert, Enddatum genannt: ' + $('patRepeatHint').textContent);
  // Profil enthält den Schalter
  w.Android.exported = null;
  $('exportProfileBtn').click();
  ok(!!w.Android.exported && JSON.parse(w.Android.exported.json).data.patternRepeat === false, 'Profil enthält „Rhythmus wiederholen“');
  w.close();

  // ── Wecker richten sich nach dem Schalter
  const today = new Date(); today.setHours(12, 0, 0, 0);
  const mo = new Date(today); mo.setDate(mo.getDate() - ((mo.getDay() + 6) % 7));
  const ymd = d => d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
  const plan = Object.assign({}, base, {
    startDate: ymd(mo), weeksCount: 2, pattern: [2, 2, 2, 2, 2, 1, 1, 2, 2, 2, 2, 2, 1, 1],
    alarmEnabled: { 1: false, 2: true, 3: false, 4: false }, autoSchedule: { 1: false, 2: true, 3: false, 4: false, free: false }
  });
  const nRep = {}; w = open({ [LS]: JSON.stringify(plan) }, makeBridge(nRep)); await sleep(1200);
  const repCount = Object.keys(nRep).filter(k => /-t2$/.test(k)).length;
  w.close();
  const nOnce = {}; w = open({ [LS]: JSON.stringify(Object.assign({}, plan, { patternRepeat: false })) }, makeBridge(nOnce)); await sleep(1200);
  const onceKeys = Object.keys(nOnce).filter(k => /-t2$/.test(k));
  const end = new Date(mo); end.setDate(end.getDate() + 13);
  ok(repCount > 200, 'wiederholt: Früh-Wecker übers ganze Jahr (' + repCount + ')');
  ok(onceKeys.length > 0 && onceKeys.length <= 10 && onceKeys.every(k => k.slice(6, 16) <= ymd(end)),
     'einmalig: nur Früh-Wecker innerhalb der 2 Wochen (' + onceKeys.length + ')');
  w.close();

  // ── Einmaliger Plan abgelaufen: Schalter „automatisch wecken“ nennt den wahren Grund
  w = open({ [LS]: JSON.stringify(Object.assign({}, base, { startDate: '2026-10-05', patternRepeat: false,
    pattern: [2, 2, 2, 2, 2, 1, 1, 2, 2, 2, 2, 2, 1, 1] })) }, makeBridge({})); await sleep(50);
  $ = id => w.document.getElementById(id);
  $('ae2').click(); await sleep(20);
  ok(/endete am 18\.10\.2026/.test($('toast').textContent) && /Rhythmus wiederholen/.test($('toast').textContent) && $('ae2').checked,
     'abgelaufener Plan: Meldung nennt das Ende statt fehlender Tage: ' + $('toast').textContent);
  ok(/einmaliger Plan seit 18\.10\.2026 zu Ende/.test($('aeState2').textContent), 'abgelaufener Plan: Stand in der Zeile: ' + $('aeState2').textContent);
  $('ae4').click(); await sleep(20);
  ok($('toast').textContent === 'Im Rhythmus gibt es keine Nacht-Tage – erst unter Schichtplan eintragen', 'Schicht, die im Rhythmus fehlt: bisherige Meldung bleibt');
  $('patRepeat').click(); await sleep(1200);   // Abgleich läuft gebündelt nach 800 ms
  ok(/Wecker gestellt/.test($('aeState2').textContent), 'Wiederholen eingeschaltet: Früh-Wecker kommen von selbst: ' + $('aeState2').textContent);
  w.close();

  // ── Wertebereich beim Laden: mehr als 10 Wochen werden auf 10 begrenzt
  w = open({ [LS]: JSON.stringify(Object.assign({}, base, { weeksCount: 25, patternRepeat: 'nein' })) }, makeBridge({})); await sleep(50);
  ok(state(w).weeksCount === 10 && w.document.getElementById('patRepeat').checked, 'Laden: 25 Wochen → 10, ungültiger Schalterwert → Standard an');
  w.close();

  // ── Ziehen: Randfälle
  w = open({ [LS]: JSON.stringify(Object.assign({}, base, { patternRepeat: false })) }, makeBridge({})); await sleep(50);
  $ = id => w.document.getElementById(id);
  cell = i => w.document.querySelector('#patGrid .pday[data-idx="' + i + '"]');
  // Zeiger-Ereignis mit Kennung (jsdom kennt kein PointerEvent)
  const pev = (type, el, i, o) => {
    const e = new w.MouseEvent(type, { bubbles: true, cancelable: true, clientX: px(i), clientY: py(i), button: 0, buttons: o.buttons || 0 });
    ['pointerId', 'pointerType', 'isPrimary'].forEach(k => { if (k in o) Object.defineProperty(e, k, { value: o[k] }); });
    el.dispatchEvent(e);
  };
  // lange gehalten, nicht gezogen → bleibt ein Antippen
  ptr(w, 'pointerdown', cell(5), 5); await sleep(450);
  ptr(w, 'pointerup', cell(5), 5); cell(5).click();
  ok(state(w).pattern[5] === 1, 'lange gehalten ohne Ziehen: Antippen wirkt weiter (leer → Frei)');
  // nach dem Ziehen per Finger (kein Klick vom Browser) zählt der nächste schnelle Tipp
  ptr(w, 'pointerdown', cell(5), 5); await sleep(450);
  ptr(w, 'pointermove', cell(5), 4); ptr(w, 'pointerup', cell(5), 4);
  ptr(w, 'pointerdown', cell(6), 6); ptr(w, 'pointerup', cell(6), 6); cell(6).click();
  ok(state(w).pattern[4] === 1 && state(w).pattern[6] === 1, 'schneller Tipp direkt nach dem Ziehen geht nicht verloren');
  // Maus: außerhalb des Rasters losgelassen → Ziehen endet, gespeichert, Überfahren malt nicht weiter
  const mouse = { pointerId: 1, pointerType: 'mouse', isPrimary: true };
  cell(8).click();   // Di der 2. Woche wird Frei – Quelle fürs Ziehen
  pev('pointerdown', cell(8), 8, Object.assign({ buttons: 1 }, mouse)); await sleep(450);
  pev('pointermove', cell(8), 9, Object.assign({ buttons: 1 }, mouse));
  pev('pointerup', w.document.body, 30, mouse);
  ok(!$('patGrid').classList.contains('pat-drag') && state(w).pattern[9] === 1, 'Maus außerhalb losgelassen: Ziehen beendet und gespeichert');
  pev('pointermove', cell(8), 10, mouse); pev('pointermove', cell(8), 11, mouse);
  ok(state(w).pattern[10] === 0 && cell(10).textContent !== cell(9).textContent, 'Überfahren ohne gedrückte Taste malt nicht weiter');
  // Maustaste außerhalb des Fensters losgelassen (kein pointerup): nächste Bewegung ohne Taste beendet das Ziehen
  pev('pointerdown', cell(9), 9, Object.assign({ buttons: 1 }, mouse)); await sleep(450);
  pev('pointermove', cell(9), 10, Object.assign({ buttons: 1 }, mouse));
  pev('pointermove', cell(9), 11, mouse);
  ok(!$('patGrid').classList.contains('pat-drag') && state(w).pattern[10] === 1 && state(w).pattern[11] === 0, 'Bewegung ohne Taste beendet das Ziehen');
  // zweiter Finger beendet oder übernimmt das Ziehen nicht
  const f1 = { pointerId: 11, pointerType: 'touch', isPrimary: true }, f2 = { pointerId: 12, pointerType: 'touch', isPrimary: false };
  pev('pointerdown', cell(10), 10, f1); await sleep(450);
  pev('pointerdown', cell(0), 0, f2); pev('pointerup', cell(0), 0, f2);
  ok($('patGrid').classList.contains('pat-drag'), 'zweiter Finger beendet das Ziehen nicht');
  pev('pointermove', cell(10), 11, f1); pev('pointerup', cell(10), 11, f1);
  ok(state(w).pattern[11] === 1 && state(w).pattern[0] === 0, 'erster Finger zieht weiter, zweiter ändert nichts');
  // gehalten und sehr schnell gezogen (ein einziges Ereignis Mo→Sa der 1. Woche): kein Tag wird ausgelassen
  const before = state(w).pattern[0];
  ptr(w, 'pointerdown', cell(0), 0); await sleep(450);
  ptr(w, 'pointermove', cell(0), 5); ptr(w, 'pointerup', cell(0), 5);
  ok(state(w).pattern.slice(0, 6).every(v => v === before), 'halten + sehr schnell Mo→Sa gezogen: alle Tage übernommen: ' + JSON.stringify(state(w).pattern.slice(0, 7)));
  // ── Enddatum folgt der Startwoche
  const hintBefore = $('patRepeatHint').textContent;
  $('kwYear').value = '2026'; $('kwYear').dispatchEvent(new w.Event('change', { bubbles: true }));
  $('kwNum').value = '50'; $('kwNum').dispatchEvent(new w.Event('change', { bubbles: true }));
  ok(state(w).startDate === '2026-12-07' && /20\.12\.2026/.test($('patRepeatHint').textContent) && hintBefore !== $('patRepeatHint').textContent,
     'Startwoche geändert: Enddatum im Hinweis folgt: ' + $('patRepeatHint').textContent);
  // ── Profil-Format 2 (Versionen bis 1.17 lehnen es ab, statt den Plan falsch zu lesen)
  for (let i = 0; i < 5; i++) $('incWeeks').click();
  w.Android.exported = null; $('exportProfileBtn').click();
  const prof2 = w.Android.exported.json;
  ok(state(w).weeksCount === 7 && JSON.parse(prof2).format === 2, 'Profil wird als Format 2 geschrieben');
  for (let i = 0; i < 5; i++) $('decWeeks').click();
  w.onProfileImported(prof2); $('cdlgOk').click(); await sleep(20);
  ok(state(w).weeksCount === 7, 'Format 2 wird wieder eingelesen');
  w.onProfileImported(JSON.stringify({ app: 'schichtwecker', format: 3, data: { weeksCount: 3 } }));
  ok(state(w).weeksCount === 7, 'Format 3 wird als zu neu abgelehnt');
  w.close();

  // ── Legende gewählt: waagerecht malt, senkrecht scrollt, gehalten malt in jede Richtung
  w = open({ [LS]: JSON.stringify(base) }, makeBridge({})); await sleep(50);
  $ = id => w.document.getElementById(id);
  cell = i => w.document.querySelector('#patGrid .pday[data-idx="' + i + '"]');
  // Zeiger-Ereignis an Bildpunkten (x/50 = Wochentag, y/50 = Woche)
  const at = (type, el, x, y) => el.dispatchEvent(new w.MouseEvent(type, { bubbles: true, cancelable: true, clientX: x, clientY: y, button: 0 }));
  const touchmove = el => { const e = new w.Event('touchmove', { bubbles: true, cancelable: true }); el.dispatchEvent(e); return e.defaultPrevented; };
  w.document.querySelector('#patLegend [data-pick="2"]').click();
  ok(/seitlich über mehrere Tage wischen/.test($('patHint').textContent) && /gedrückt halten/.test($('patHint').textContent), 'Hinweis nennt seitliches Wischen und Halten');
  // senkrecht gewischt = Scrollen: nichts wird gesetzt, auch wenn der Finger danach über andere Tage läuft
  at('pointerdown', cell(0), 0, 0);
  at('pointermove', cell(0), 5, 30);
  ok(!touchmove(cell(0)), 'Legende + senkrecht wischen: Seite darf scrollen');
  at('pointermove', cell(0), 0, 50);
  at('pointerup', cell(0), 0, 50);
  ok(state(w).pattern.every(v => v === 0) && cell(7).textContent === 'Mo' && !$('patGrid').classList.contains('pat-drag'),
     'Legende + senkrecht wischen setzt keine Tage');
  // waagerecht gewischt: Seite scrollt nicht, Tage werden gesetzt
  at('pointerdown', cell(1), 50, 0);
  at('pointermove', cell(1), 65, 3);
  ok(touchmove(cell(1)), 'Legende + waagerecht wischen: Seite scrollt nicht');
  at('pointermove', cell(1), 100, 0); at('pointermove', cell(1), 150, 0);
  at('pointerup', cell(1), 150, 0);
  ok(JSON.stringify(state(w).pattern.slice(0, 7)) === '[0,2,2,2,0,0,0]', 'Legende + waagerecht wischen setzt Di–Do Früh: ' + JSON.stringify(state(w).pattern.slice(0, 7)));
  // gedrückt halten, dann nach unten ziehen: setzt die gewählte Schicht in jede Richtung
  at('pointerdown', cell(5), 250, 0); await sleep(450);
  ok($('patGrid').classList.contains('pat-drag'), 'Legende + gedrückt halten startet das Ziehen');
  at('pointermove', cell(5), 250, 20);
  ok(touchmove(cell(5)), 'gehalten: Seite scrollt beim Ziehen nach unten nicht');
  at('pointermove', cell(5), 250, 50);
  at('pointerup', cell(5), 250, 50);
  ok(state(w).pattern[5] === 2 && state(w).pattern[12] === 2, 'Legende + halten + nach unten ziehen setzt beide Samstage');
  // gehalten, nicht gezogen: bleibt ein Antippen (setzt die Schicht, leert sie nicht gleich wieder)
  at('pointerdown', cell(6), 300, 0); await sleep(450);
  at('pointerup', cell(6), 300, 0); cell(6).click();
  ok(state(w).pattern[6] === 2, 'Legende + lange gehalten ohne Ziehen: Tag bekommt die Schicht');
  // schnelles Wischen: ein einziges Ereignis von Mo bis Fr der 2. Woche – kein Tag dazwischen wird ausgelassen
  ptr(w, 'pointerdown', cell(7), 7); ptr(w, 'pointermove', cell(7), 11); ptr(w, 'pointerup', cell(7), 11);
  ok(JSON.stringify(state(w).pattern.slice(7, 14)) === '[2,2,2,2,2,2,0]', 'Legende + sehr schnell Mo→Fr gewischt: alle Tage gesetzt: ' + JSON.stringify(state(w).pattern.slice(7, 14)));
  // Loslassen zählt mit: nach dem Ansetzen (waagerecht) kommt kein weiteres Ereignis bis zum Loslassen am Sonntag
  w.document.querySelector('#patLegend [data-pick="3"]').click();
  ptr(w, 'pointerdown', cell(7), 7); at('pointermove', cell(7), 15, 52); ptr(w, 'pointerup', cell(7), 13);
  ok(JSON.stringify(state(w).pattern.slice(7, 14)) === '[3,3,3,3,3,3,3]', 'Legende + schnell gewischt: auch der Tag beim Loslassen wird gesetzt: ' + JSON.stringify(state(w).pattern.slice(7, 14)));
  // Bereich verlassen hebt die Auswahl auf
  w.document.querySelector('#bottomNav .navbtn[data-tab="plan"]').click();
  w.document.querySelector('#bottomNav .navbtn[data-tab="schicht"]').click();
  ok(!w.document.querySelector('#patLegend .pick.active') && !/seitlich/.test($('patHint').textContent), 'Bereich gewechselt: Legenden-Auswahl aufgehoben');
  ptr(w, 'pointerdown', cell(4), 4); ptr(w, 'pointerup', cell(4), 4); cell(4).click();
  ok(state(w).pattern[4] === 1, '… Antippen wechselt wieder reihum (leer → Frei)');
  w.close();

  // ── Einrichtung: bis 10 Wochen und Ziehen
  w = open({ [LS]: JSON.stringify(base) }, makeBridge({}), false); await sleep(50);
  $ = id => w.document.getElementById(id);
  const next = () => $('wizNext').click();
  if ($('wizBg').classList.contains('open')) {
    next();   // Schritt 2: Rhythmus
    for (let i = 0; i < 12; i++) w.document.querySelector('#wizBody [data-wweeks="1"]').click();
    ok($('wizWeeksVal').textContent === '10' && w.document.querySelectorAll('#wizPat .pday').length === 70, 'Einrichtung: bis 10 Wochen');
    const wc = i => w.document.querySelector('#wizPat .pday[data-wi="' + i + '"]');
    wc(0).click(); wc(0).click(); wc(0).click();   // leer → Frei → Früh → Spät
    ptr(w, 'pointerdown', wc(0), 0, 1); await sleep(450);
    [1, 2].forEach(i => ptr(w, 'pointermove', wc(0), i, 1));
    ptr(w, 'pointerup', wc(0), 2, 1); wc(0).click();
    ok([0, 1, 2].every(i => wc(i).textContent === 'Spät') && wc(3).textContent === 'Do', 'Einrichtung: Mo halten + bis Mi ziehen → Mo–Mi Spät');
  } else ok(false, 'Einrichtung öffnet nicht automatisch');
  w.close();

  console.log(fails ? fails + ' Fehler' : 'alle Rhythmus-Tests bestanden');
  process.exit(fails ? 1 : 0);
})();
