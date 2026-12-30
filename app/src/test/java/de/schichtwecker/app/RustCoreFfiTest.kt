package de.schichtwecker.app

import de.schichtwecker.app.uniffi.AlarmTriggerKind
import de.schichtwecker.app.uniffi.DstResolution
import de.schichtwecker.app.uniffi.HolidayAlarmConfig
import de.schichtwecker.app.uniffi.LocalDate
import de.schichtwecker.app.uniffi.SchichtplanEngine
import de.schichtwecker.app.uniffi.ShiftType
import de.schichtwecker.app.uniffi.StartMode
import de.schichtwecker.app.uniffi.WallTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * End-to-End JVM-Unit-Test der generierten Mozilla-UniFFI-Kotlin-Bindings gegen die echte
 * Rust-Bibliothek (`libschichtplan_core.so`).
 */
class RustCoreFfiTest {

    @Test
    fun uniffi_bridge_computes_dst_spring_forward_and_autumn_fallback_from_kotlin() {
        val engine = SchichtplanEngine.newInMemory("de")
        // Start Montag 22.03.2027, durchgehend Frühschicht
        engine.setStartDate(LocalDate(2027, 3u, 22u), StartMode.ISO_WEEK)
        engine.setPattern(1u, List(7) { ShiftType.EARLY }, repeat = true)
        // Weckzeit 02:30 Uhr -> fällt am Sonntag 28.03.2027 genau in die Sommerzeit-Lücke (02:00 -> 03:00)!
        engine.setShiftAlarm(ShiftType.EARLY, enabled = true, time = WallTime(2u, 30u))

        val beforeSpringGapMs = Instant.parse("2027-03-28T00:00:00Z").toEpochMilli()
        val springAlarm = engine.computeNextAlarm(beforeSpringGapMs, "Europe/Berlin")
        assertNotNull(springAlarm)
        assertEquals(
            DstResolution.GapShifted(WallTime(3u, 0u)),
            springAlarm!!.dstResolution
        )
        assertEquals(Instant.parse("2027-03-28T01:00:00Z").toEpochMilli(), springAlarm.triggerUtcMs)

        // Herbst-Zeitumstellung Sonntag 31.10.2027: 02:30 existiert zweimal -> früheres Auftreten (00:30 UTC)!
        val beforeAutumnAmbiguousMs = Instant.parse("2027-10-30T23:00:00Z").toEpochMilli()
        val autumnAlarm = engine.computeNextAlarm(beforeAutumnAmbiguousMs, "Europe/Berlin")
        assertNotNull(autumnAlarm)
        assertEquals(DstResolution.AmbiguousEarliest, autumnAlarm!!.dstResolution)
        assertEquals(Instant.parse("2027-10-31T00:30:00Z").toEpochMilli(), autumnAlarm.triggerUtcMs)
    }

    @Test
    fun uniffi_bridge_migrates_v1_21_state_and_returns_legacy_request_codes() {
        val engine = SchichtplanEngine.newInMemory("de")
        val legacyState = """
            {
              "startDate": "2026-12-21",
              "weeksCount": 2,
              "patternRepeat": true,
              "country": "DE",
              "bundesland": "BY",
              "pattern": [2,2,2,2,2,1,1, 3,3,3,3,3,1,1],
              "alarmTimes": {"1":"07:00","2":"05:30","3":"13:00","4":"21:00"},
              "alarmEnabled": {"1":false,"2":true,"3":false,"4":false},
              "autoSchedule": {"1":false,"2":true,"3":false,"4":false,"free":false}
            }
        """.trimIndent()
        val legacyStore = """
            {
              "shift-2026-12-28-t3": {"message":"Spät","millis":1798459200000,"rc":424242,"y":2026,"mo":12,"d":28,"h":13,"mi":0}
            }
        """.trimIndent()

        val report = engine.migrateFromV1(
            legacyAppStateJson = legacyState,
            legacyAlarmStoreJson = legacyStore,
            legacyAlarmOptionsJson = null,
            legacyLanguageSetting = "de",
            legacyDesignSetting = "classic",
            legacyRingtoneUri = null,
            legacyRingtoneName = null,
            nowUtcMs = Instant.parse("2026-12-22T12:00:00Z").toEpochMilli(),
            tzId = "Europe/Berlin"
        )
        assertTrue(report.performed)
        assertEquals(listOf(424242), report.legacyRequestCodesToCancel)
        assertTrue(engine.getState().migratedFromV1)
        assertEquals("BY", engine.getState().regionCode)
    }

    @Test
    fun uniffi_ui_viewmodels_and_wizard_workflow_are_stateless_and_localized() {
        val engine = SchichtplanEngine.newInMemory("de")
        val nowMs = Instant.parse("2027-01-04T08:00:00Z").toEpochMilli()
        val tz = "Europe/Berlin"

        // Einrichtungs-Assistent: Vorlage "fs" (2 Wochen Früh/Spät) wählen und übernehmen
        var draft = engine.getWizardInitialDraft(nowMs, tz)
        draft = engine.applyWizardTemplate(draft, "fs")
        val step2Vm = engine.getWizardView(draft, 1u, nowMs, tz)
        assertEquals(2u.toUByte(), draft.weeksCount)
        assertTrue(step2Vm.templates.any { it.id == "fs" && it.isActive })

        engine.commitWizardDraft(draft)
        assertTrue(engine.getState().wizardDone)

        // Plan-, Wecker-, Schicht-, Tages-Sheet- & Alle-Wecker-Views abrufen
        val planVm = engine.getPlanTabView(2027, 1u, nowMs, tz)
        assertTrue(planVm.hasNextAlarm)
        assertTrue(planVm.totalUpcomingCount > 200u)
        assertEquals(3, planVm.previewAlarms.size)

        val weckerVm = engine.getWeckerTabView(nowMs, tz)
        assertEquals(4, weckerVm.shiftRows.size)
        assertTrue(weckerVm.shiftRows[1].enabled) // Frühschicht durch Wizard aktiv

        val schichtVm = engine.getSchichtTabView(nowMs, tz)
        assertEquals(2u.toUByte(), schichtVm.weeksCount)
        assertEquals(16, schichtVm.regionOptions.size) // 16 deutsche Bundesländer

        val dayVm = engine.getDaySheetView(LocalDate(2027, 1u, 5u), nowMs, tz)
        assertEquals(1, dayVm.alarmsOnDay.size)

        val allVm = engine.getAllAlarmsView(nowMs, tz)
        assertTrue(allVm.groups.isNotEmpty())
    }

    @Test
    fun uniffi_fresh_install_without_wizard_initializes_start_date_and_schedules_alarm() {
        val engine = SchichtplanEngine.newInMemory("de")
        val nowMs = Instant.parse("2026-12-22T18:30:00Z").toEpochMilli()

        // Neuinstallation (keine v1-Altdaten) + Assistent übersprungen:
        engine.migrateFromV1(null, null, null, null, null, null, null, nowMs, "Europe/Berlin")
        engine.markWizardSeen()
        assertEquals(LocalDate(2026, 12u, 21u), engine.getState().startDate)

        // Schichtrhythmus + Frühschicht-Wecker direkt eintragen (inkl. festem GMT-Offset-Fallback):
        engine.setPattern(1u, List(7) { ShiftType.EARLY }, repeat = true)
        engine.setShiftAlarm(ShiftType.EARLY, enabled = true, time = WallTime(5u, 30u))
        val next = engine.computeNextAlarm(nowMs, "GMT+01:00")
        assertNotNull(next)
        assertEquals("shift-2026-12-23-t2", next!!.alarmKey)
    }

    @Test
    fun uniffi_holiday_alarm_overrides_shift_alarm_and_supports_silent_no_time_mode() {
        val engine = SchichtplanEngine.newInMemory("de")
        engine.setStartDate(LocalDate(2026, 12u, 28u), StartMode.ISO_WEEK)
        engine.setPattern(1u, List(7) { ShiftType.EARLY }, repeat = true)
        engine.setShiftAlarm(ShiftType.EARLY, enabled = true, time = WallTime(5u, 30u))

        val nowMs = Instant.parse("2026-12-31T23:30:00Z").toEpochMilli() // 01.01.2027 00:30 CET
        val tz = "Europe/Berlin"

        // Aktiv ohne Uhrzeit -> 01.01.2027 komplett ohne Wecker, nächster ist 02.01.2027
        engine.setHolidayAutoWithToast(true, nowMs, tz)
        val silentNext = engine.computeNextAlarm(nowMs, tz)
        assertNotNull(silentNext)
        assertEquals(LocalDate(2027, 1u, 2u), silentNext!!.wallDate)

        // Aktiv mit 09:15 -> 01.01.2027 klingelt der Feiertags-Wecker statt 05:30 Frühschicht
        engine.setHolidayAlarm(HolidayAlarmConfig(enabled = true, time = WallTime(9u, 15u)))
        val holidayNext = engine.computeNextAlarm(nowMs, tz)
        assertNotNull(holidayNext)
        assertEquals("holiday-2027-01-01", holidayNext!!.alarmKey)
        assertEquals(AlarmTriggerKind.Holiday, holidayNext.kind)
        assertEquals(WallTime(9u, 15u), holidayNext.wallTime)

        val vm = engine.getWeckerTabView(nowMs, tz)
        assertTrue(vm.holidayAlarm.enabled)
        assertEquals("09:15", vm.holidayAlarm.timeText)
    }

    @Test
    fun uniffi_github_updater_parses_release_digest_and_tracks_daily_cooldown() {
        val engine = SchichtplanEngine.newInMemory("de")
        val sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val json = """
            {
              "tag_name": "v2.3.0",
              "draft": false,
              "prerelease": false,
              "body": "Neu: GitHub-Updater",
              "assets": [
                {
                  "name": "Schichtwecker-2.3.0.apk",
                  "size": 2500000,
                  "digest": "sha256:$sha",
                  "browser_download_url": "https://github.com/Gamecard/schichtplan-wecker/releases/download/v2.3.0/Schichtwecker-2.3.0.apk"
                }
              ]
            }
        """.trimIndent()

        val info = engine.evaluateGithubRelease("2.2.0", json)
        assertNotNull(info)
        assertEquals("2.3.0", info!!.versionName)
        assertEquals(sha, info.sha256Hex)

        val now = 1_800_000_000_000L
        assertTrue(engine.shouldAutoCheckUpdates(now))
        engine.recordUpdateCheck(now)
        assertEquals(false, engine.shouldAutoCheckUpdates(now + 1_000L))
        engine.setAutoCheckUpdates(false)
        assertEquals(false, engine.shouldAutoCheckUpdates(now + 90_000_000L))
    }
}
