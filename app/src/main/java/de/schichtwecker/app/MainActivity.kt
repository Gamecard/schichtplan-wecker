package de.schichtwecker.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.Cursor
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import de.schichtwecker.app.databinding.ActivityMainBinding
import de.schichtwecker.app.uniffi.AlarmBehavior
import de.schichtwecker.app.uniffi.CoreException
import de.schichtwecker.app.uniffi.Country
import de.schichtwecker.app.uniffi.DayScheduleInfo
import de.schichtwecker.app.uniffi.ExceptionKind
import de.schichtwecker.app.uniffi.FreeDayAlarmConfig
import de.schichtwecker.app.uniffi.HolidayAlarmConfig
import de.schichtwecker.app.uniffi.LocalDate
import de.schichtwecker.app.uniffi.SchichtplanEngine
import de.schichtwecker.app.uniffi.ShiftType
import de.schichtwecker.app.uniffi.StartMode
import de.schichtwecker.app.uniffi.ThemeMode
import de.schichtwecker.app.uniffi.WallTime
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Vollständig native, zustandslose XML-Hauptoberfläche für `schichtplan-wecker` v2.0.
 *
 * - Kein WebView, kein Jetpack Compose (~20–35 MB RAM bei geöffneter App, 0 MB im Standby).
 * - Alle Ansichten (Plan-Kalender, Wecker-Einstellungen, Zuverlässigkeits-Karte, 10-Wochen-Rhythmus,
 *   Feiertage DE/AT/CH, Urlaub, Backup/ICS, Sprachen) lesen direkt aus dem Rust-Core ([CoreHolder]).
 * - Volle Edge-to-Edge-Unterstützung (`targetSdk = 36`, Android 8.0 bis Android 16).
 */
class MainActivity : ComponentActivity() {

    private enum class Tab { PLAN, WECKER, SCHICHT }

    companion object {
        private const val TAG = "SchichtplanAlarm"
        const val ACTION_OPEN_WECKER = "de.schichtwecker.app.action.OPEN_WECKER"
        const val ACTION_OPEN_SCHICHT = "de.schichtwecker.app.action.OPEN_SCHICHT"
        private const val STATE_ACTIVE_TAB = "activeTab"
        private const val STATE_VIEW_YEAR = "viewYear"
        private const val STATE_VIEW_MONTH = "viewMonth"
        private const val STATE_PENDING_EXPORT = "pendingExportText"
        private const val MAX_EXPORT_BUNDLE_CHARS = 200_000
        private const val PRIVACY_URL_DE = "https://gamecard.github.io/schichtplan-wecker/datenschutz.html"
        private const val PRIVACY_URL_EN = "https://gamecard.github.io/schichtplan-wecker/privacy.html"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var overlays: OverlayController

    private var activeTab: Tab = Tab.PLAN
    private var viewYear: Int = 2026
    private var viewMonth: Int = 1 // 1..12

    /** Aktuell ausgewählter Legenden-Pinsel im Bereich Schichtplan (wird beim Tab-Wechsel aufgehoben). */
    private var activeBrush: ShiftType? = null

    /** Ausgewählte Von/Bis-Daten im Formular „Urlaub & Ausnahmen“. */
    private var draftExStart: LocalDate? = null
    private var draftExEnd: LocalDate? = null

    /** Vorgemerkter Text für System-Dateidialog (`CreateDocument`), überlebt Activity-Neuerzeugung. */
    private var pendingExportText: String? = null

    /** Verhindert doppelte Vollbild-Wecker-Dialoge innerhalb derselben Sitzung. */
    private var fullScreenPromptShown: Boolean = false

    private fun engine(): SchichtplanEngine = CoreHolder.get(this)
    private fun tzId(): String = TimeZone.getDefault().id
    private fun nowMs(): Long = System.currentTimeMillis()

    // ── Theme-Override (System / Light / Dark) ab API 26 ohne AppCompat-Overhead ──

    override fun attachBaseContext(newBase: Context) {
        val themedContext = try {
            val themeMode = CoreHolder.get(newBase).getState().theme
            val nightBits = when (themeMode) {
                ThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
                ThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
                ThemeMode.SYSTEM -> null
            }
            if (nightBits != null) {
                val cfg = Configuration(newBase.resources.configuration)
                cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightBits
                newBase.createConfigurationContext(cfg)
            } else {
                newBase
            }
        } catch (_: Exception) {
            newBase
        }
        super.attachBaseContext(themedContext)
    }

    // ── System-Dateidialoge & Berechtigungen ──────────────────────────────

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (!::overlays.isInitialized || !overlays.isWizardOpen) {
            checkFullScreenIntentPermission()
        }
        refreshAllVisible()
    }

    private val ringtonePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val fileName = resolveDisplayNameFromUri(uri) ?: engine().translate("native.ringtone.customName")
            engine().setCustomRingtone(uri.toString(), fileName)
            onStateMutated()
            toast(engine().translate("native.toast.ringtoneSet").replace("{name}", fileName))
        } catch (e: Exception) {
            Log.e(TAG, "Klingelton konnte nicht übernommen werden", e)
            toast(engine().translate("native.toast.fileReadFailed"))
        }
    }

    private val profileSaver = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        writePendingExportToUri(uri, "native.toast.profileSaved")
    }

    private val languageTemplateSaver = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        writePendingExportToUri(uri, "native.toast.langSaved")
    }

    private val calendarSaver = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/calendar")
    ) { uri: Uri? ->
        writePendingExportToUri(uri, "native.toast.calendarSaved")
    }

    private val profileOpener = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val raw = readLimitedText(uri, 1_000_000)
        val eng = engine()
        if (raw == null) {
            toast(eng.translate("native.toast.fileReadFailed"))
            return@registerForActivityResult
        }
        AlertDialog.Builder(this)
            .setMessage(eng.translate("profile.confirm"))
            .setPositiveButton(eng.translate("common.ok")) { _, _ ->
                try {
                    AlarmCoordinator.cancelArmedAlarm(this)
                    eng.importProfileJson(raw, nowMs(), tzId())
                    onStateMutated()
                    val cnt = eng.listUpcomingAlarms(nowMs(), tzId(), 370u).size
                    toast("✅ ${eng.translatePlural("profile.loaded", cnt.toLong())}")
                    recreate()
                } catch (_: CoreException.UnsupportedProfileFormat) {
                    toast(eng.translate("profile.too_new"))
                } catch (_: Exception) {
                    toast(eng.translate("profile.invalid"))
                }
            }
            .setNegativeButton(eng.translate("common.cancel"), null)
            .show()
    }

    private val languageOpener = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val eng = engine()
        val raw = readLimitedText(uri, 512 * 1024)
        if (raw == null) {
            toast(eng.translate("lang.import_failed"))
            return@registerForActivityResult
        }
        try {
            val name = eng.importCustomLanguage(raw)
            runCatching { AlarmReceiver.ensureNotificationChannel(this) }
            onStateMutated()
            toast(eng.translate("lang.imported").replace("{name}", name))
        } catch (_: Exception) {
            toast(eng.translate("lang.import_failed"))
        }
    }

    // ── Activity-Lifecycle ────────────────────────────────────────────────

    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (overlays.handleBackPressed()) return
            if (activeTab != Tab.PLAN) {
                switchTab(Tab.PLAN)
                return
            }
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
            isEnabled = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val calNow = Calendar.getInstance()
        viewYear = savedInstanceState?.getInt(STATE_VIEW_YEAR) ?: calNow.get(Calendar.YEAR)
        viewMonth = savedInstanceState?.getInt(STATE_VIEW_MONTH) ?: (calNow.get(Calendar.MONTH) + 1)
        activeTab = savedInstanceState?.getString(STATE_ACTIVE_TAB)?.let {
            runCatching { Tab.valueOf(it) }.getOrNull()
        } ?: resolveRequestedTab(intent) ?: Tab.PLAN
        pendingExportText = savedInstanceState?.getString(STATE_PENDING_EXPORT)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        UiStyles.applyTopBarInsets(binding.headerBar)
        UiStyles.applyBottomBarInsets(binding.bottomNav)

        overlays = OverlayController(
            activity = this,
            overlayHost = binding.overlayHost,
            onStateMutated = ::onStateMutated,
            onJumpToMonthInPlan = { y, m ->
                viewYear = y
                viewMonth = m
                switchTab(Tab.PLAN)
            }
        )

        onBackPressedDispatcher.addCallback(this, backCallback)
        wireStaticControls()

        // Kanäle sofort beim App-Start anlegen & den einen setAlarmClock()-Wecker synchronisieren
        runCatching { AlarmReceiver.ensureNotificationChannel(this) }
        AlarmCoordinator.syncNextAlarm(this)

        val openInitialWizard = savedInstanceState == null && !engine().getState().wizardDone
        switchTab(activeTab)

        if (openInitialWizard) {
            overlays.openWizard()
        }
        requestInitialPermissions(promptFullScreenNow = !openInitialWizard)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveRequestedTab(intent)?.let { targetTab ->
            if (::overlays.isInitialized) {
                overlays.disposeAll()
            }
            switchTab(targetTab)
        }
    }

    private fun resolveRequestedTab(intent: Intent?): Tab? = when (intent?.action) {
        ACTION_OPEN_WECKER, AlarmClock.ACTION_SHOW_ALARMS -> Tab.WECKER
        ACTION_OPEN_SCHICHT -> Tab.SCHICHT
        else -> null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ACTIVE_TAB, activeTab.name)
        outState.putInt(STATE_VIEW_YEAR, viewYear)
        outState.putInt(STATE_VIEW_MONTH, viewMonth)
        pendingExportText?.takeIf { it.length <= MAX_EXPORT_BUNDLE_CHARS }?.let {
            outState.putString(STATE_PENDING_EXPORT, it)
        }
    }

    override fun onResume() {
        super.onResume()
        AlarmCoordinator.syncNextAlarm(this)
        refreshAllVisible()
        AppUpdater.onActivityResumed(this)
    }

    fun isWizardCurrentlyOpen(): Boolean = ::overlays.isInitialized && overlays.isWizardOpen

    fun installedVersionName(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "2.2.1"

    override fun onDestroy() {
        overlays.disposeAll()
        super.onDestroy()
    }

    /** Zentrale Synchronisation nach jeder Zustandsänderung im Rust-Core. */
    private fun onStateMutated() {
        AlarmCoordinator.syncNextAlarm(this)
        refreshAllVisible()
    }

    private fun refreshAllVisible() {
        bindHeaderAndNav()
        when (activeTab) {
            Tab.PLAN -> bindPlanTab()
            Tab.WECKER -> bindWeckerTab()
            Tab.SCHICHT -> bindSchichtTab()
        }
        overlays.refreshOpenOverlaysIfNeeded()
    }

    private fun switchTab(tab: Tab) {
        if (activeTab == Tab.SCHICHT && tab != Tab.SCHICHT) {
            activeBrush = null
        }
        activeTab = tab
        binding.tabPlan.root.visibility = if (tab == Tab.PLAN) View.VISIBLE else View.GONE
        binding.tabWecker.root.visibility = if (tab == Tab.WECKER) View.VISIBLE else View.GONE
        binding.tabSchicht.root.visibility = if (tab == Tab.SCHICHT) View.VISIBLE else View.GONE

        binding.navBtnPlan.setBackgroundResource(if (tab == Tab.PLAN) R.drawable.bg_chip_active else R.drawable.bg_chip)
        binding.navBtnWecker.setBackgroundResource(if (tab == Tab.WECKER) R.drawable.bg_chip_active else R.drawable.bg_chip)
        binding.navBtnSchicht.setBackgroundResource(if (tab == Tab.SCHICHT) R.drawable.bg_chip_active else R.drawable.bg_chip)

        binding.navLblPlan.setTypeface(null, if (tab == Tab.PLAN) Typeface.BOLD else Typeface.NORMAL)
        binding.navLblWecker.setTypeface(null, if (tab == Tab.WECKER) Typeface.BOLD else Typeface.NORMAL)
        binding.navLblSchicht.setTypeface(null, if (tab == Tab.SCHICHT) Typeface.BOLD else Typeface.NORMAL)

        refreshAllVisible()
    }

    // ── Statische Button-Verdrahtung ──────────────────────────────────────

    private fun wireStaticControls() {
        binding.navBtnPlan.setOnClickListener { switchTab(Tab.PLAN) }
        binding.navBtnWecker.setOnClickListener { switchTab(Tab.WECKER) }
        binding.navBtnSchicht.setOnClickListener { switchTab(Tab.SCHICHT) }

        binding.btnTheme.setOnClickListener {
            engine().cycleTheme()
            recreate()
        }

        binding.hdrMascot.setOnClickListener {
            UiStyles.hopMascot(it)
        }

        // Plan-Tab Navigation
        binding.tabPlan.btnPrevMonth.setOnClickListener {
            if (viewMonth == 1) {
                viewMonth = 12
                viewYear--
            } else {
                viewMonth--
            }
            bindPlanTab()
        }
        binding.tabPlan.btnNextMonth.setOnClickListener {
            if (viewMonth == 12) {
                viewMonth = 1
                viewYear++
            } else {
                viewMonth++
            }
            bindPlanTab()
        }
        binding.tabPlan.btnTodayMonth.setOnClickListener {
            val cal = Calendar.getInstance()
            viewYear = cal.get(Calendar.YEAR)
            viewMonth = cal.get(Calendar.MONTH) + 1
            bindPlanTab()
        }
        binding.tabPlan.btnPlanAllAlarms.setOnClickListener { overlays.openAllAlarms() }
        binding.tabPlan.planNextMascot.setOnClickListener { UiStyles.hopMascot(it) }

        // Wecker-Tab Buttons
        binding.tabWecker.btnWeckerAllAlarms.setOnClickListener { overlays.openAllAlarms() }
        binding.tabWecker.weckerRelBadge.setOnClickListener {
            binding.tabWecker.weckerScroll.smoothScrollTo(0, binding.tabWecker.weckerRelCard.top)
        }
        binding.tabWecker.btnPickRingtone.setOnClickListener {
            runCatching { ringtonePicker.launch(arrayOf("audio/*")) }
                .onFailure { toast(engine().translate("native.toast.filePickerUnavailable")) }
        }
        binding.tabWecker.btnResetRingtone.setOnClickListener {
            engine().setCustomRingtone(null, null)
            onStateMutated()
            toast(engine().translate("native.toast.ringtoneReset"))
        }
        binding.tabWecker.btnRelExtreme.setOnClickListener {
            Reliability.open(this, "battery_saver")
        }
        binding.tabWecker.btnTestAlarm.setOnClickListener {
            val eng = engine()
            val ok = AlarmCoordinator.scheduleTestAlarm(this)
            toast(eng.translate(if (ok) "native.toast.testAlarm" else "native.toast.testAlarmFailed"))
        }

        // Schichtplan-Tab Buttons
        binding.tabSchicht.btnExportProfile.setOnClickListener {
            val eng = engine()
            val json = eng.exportProfileJson(nowMs(), tzId())
            val today = eng.getPlanTabView(viewYear, viewMonth.toUByte(), nowMs(), tzId()).calendar.today
            val name = String.format(Locale.ROOT, "Schichtwecker-Profil-%04d-%02d-%02d.json", today.year, today.month.toInt(), today.day.toInt())
            pendingExportText = json
            runCatching { profileSaver.launch(name) }
                .onFailure { toast(eng.translate("native.toast.fileDialogUnavailable")) }
        }
        binding.tabSchicht.btnImportProfile.setOnClickListener {
            runCatching { profileOpener.launch(arrayOf("application/json", "text/plain", "*/*")) }
                .onFailure { toast(engine().translate("native.toast.fileDialogUnavailable")) }
        }
        binding.tabSchicht.btnExportIcs.setOnClickListener {
            val eng = engine()
            val res = eng.exportIcsCalendar(nowMs(), tzId())
            if (res.eventCount == 0u) {
                toast(eng.translate("backup.ics_empty"))
                return@setOnClickListener
            }
            pendingExportText = res.icsContent
            runCatching { calendarSaver.launch(res.fileName) }
                .onFailure { toast(eng.translate("native.toast.fileDialogUnavailable")) }
        }
        binding.tabSchicht.btnExportLang.setOnClickListener {
            val eng = engine()
            val json = eng.exportLanguageTemplate()
            pendingExportText = json
            runCatching { languageTemplateSaver.launch("schichtwecker-sprache.json") }
                .onFailure { toast(eng.translate("native.toast.fileDialogUnavailable")) }
        }
        binding.tabSchicht.btnImportLang.setOnClickListener {
            runCatching { languageOpener.launch(arrayOf("application/json", "text/plain", "*/*")) }
                .onFailure { toast(engine().translate("native.toast.fileDialogUnavailable")) }
        }
        binding.tabSchicht.btnStartWizard.setOnClickListener { overlays.openWizard() }
        binding.tabSchicht.btnCheckUpdate.setOnClickListener {
            val eng = engine()
            AppUpdater.checkForUpdate(this, manual = true) { checking ->
                binding.tabSchicht.btnCheckUpdate.isEnabled = !checking
                binding.tabSchicht.btnCheckUpdate.text =
                    eng.translate(if (checking) "update.checking" else "update.check_btn")
            }
        }
        binding.tabSchicht.linkLicenses.setOnClickListener { overlays.openLicenses() }
        binding.tabSchicht.linkPrivacy.setOnClickListener {
            val eng = engine()
            val isDe = eng.effectiveLanguageCode() == "de"
            val url = if (isDe) PRIVACY_URL_DE else PRIVACY_URL_EN
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
                .onFailure { toast(eng.translate("native.toast.noBrowser").replace("{url}", url)) }
        }
        binding.tabSchicht.appVersionFooter.setOnClickListener {
            val msg = engine().toggleVisualDesign()
            refreshAllVisible()
            if (binding.hdrMascot.visibility == View.VISIBLE) {
                UiStyles.hopMascot(binding.hdrMascot)
            }
            toast(msg)
        }
    }

    // ── Header & Navigation binden ────────────────────────────────────────

    private fun bindHeaderAndNav() {
        val hv = engine().getHeaderAndNavView(nowMs(), tzId())
        binding.hdrCalDay.text = hv.calDayNumber
        binding.hdrCalMonth.text = hv.calMonthShortUpper
        binding.btnTheme.text = hv.themeIcon
        binding.btnTheme.contentDescription = hv.themeContentDesc

        if (hv.isAnime) {
            binding.hdrMascot.visibility = View.VISIBLE
            binding.hdrMascot.setImageResource(UiStyles.mascotDrawableFor(hv.headerMascotFace))
        } else {
            binding.hdrMascot.visibility = View.GONE
        }

        binding.navLblPlan.text = hv.navPlanLabel
        binding.navLblWecker.text = hv.navWeckerLabel
        binding.navLblSchicht.text = hv.navSchichtLabel
    }

    // ── Tab 1: Plan (Monatskalender, Nächster Wecker, Vorschau) ───────────

    @SuppressLint("SetTextI18n")
    private fun bindPlanTab() {
        val eng = engine()
        val p = binding.tabPlan
        val vm = eng.getPlanTabView(viewYear, viewMonth.toUByte(), nowMs(), tzId())

        // Kritischer Berechtigungs-/Zuverlässigkeits-Banner über dem Kalender
        val relReport = Reliability.evaluateReport(this, eng)
        val permIssue = Reliability.alarmPermissionIssue(this)
        when {
            permIssue == "exact" || AlarmCoordinator.lastArmFailed -> {
                p.planPermWarnBox.visibility = View.VISIBLE
                val warnKey = if (permIssue == "exact") "perm.exact" else "sheet.set_failed"
                p.planPermWarnText.text = "⚠️ ${eng.translate(warnKey)}"
                p.planPermFixBtn.text = eng.translate("perm.allow")
                p.planPermFixBtn.setOnClickListener { Reliability.open(this, "exact_alarm") }
            }
            relReport.firstCritical != null -> {
                val crit = relReport.firstCritical
                p.planPermWarnBox.visibility = View.VISIBLE
                p.planPermWarnText.text = "⚠️ ${crit.text}"
                p.planPermFixBtn.text = eng.translate("rel.open")
                p.planPermFixBtn.setOnClickListener { fixReliabilityCheck(crit) }
            }
            permIssue == "fullscreen" -> {
                p.planPermWarnBox.visibility = View.VISIBLE
                p.planPermWarnText.text = "⚠️ ${eng.translate("perm.fullscreen")}"
                p.planPermFixBtn.text = eng.translate("perm.allow")
                p.planPermFixBtn.setOnClickListener { Reliability.open(this, "full_screen") }
            }
            else -> p.planPermWarnBox.visibility = View.GONE
        }

        // „Nächster Wecker“-Karte (Classic vs. Anime-Sprechblase)
        if (vm.isAnime) {
            p.planNextClassic.visibility = View.GONE
            p.planNextAnimeBox.visibility = View.VISIBLE
            p.planNextMascot.setImageResource(UiStyles.mascotDrawableFor(vm.animeMascotFace))
            p.planNextAnimeGreet.text = vm.animeGreeting
            p.planNextAnimeText.text = UiStyles.fromSafeHtml(vm.animeBubbleHtml)
            if (vm.animeSoonBadge != null) {
                p.planNextAnimeSoon.visibility = View.VISIBLE
                p.planNextAnimeSoon.text = vm.animeSoonBadge
            } else {
                p.planNextAnimeSoon.visibility = View.GONE
            }
        } else {
            p.planNextAnimeBox.visibility = View.GONE
            p.planNextClassic.visibility = View.VISIBLE
            p.planNextClassic.text = UiStyles.fromSafeHtml(vm.nextAlarmClassicHtml)
        }

        // Monatskopf
        p.planMonthTitle.text = vm.calendar.title
        p.btnTodayMonth.text = vm.todayButtonLabel
        p.btnPrevMonth.contentDescription = vm.prevMonthDesc
        p.btnNextMonth.contentDescription = vm.nextMonthDesc

        // Kalender-Grid aufbauen (KW + Mo..So)
        renderMonthCalendarRows(p.planCalendarRows, vm.calendar, vm.todayBadgeLabel)

        // Vorschau der nächsten 3 Wecker
        if (vm.previewAlarms.isEmpty()) {
            p.planUpcomingCard.visibility = View.GONE
        } else {
            p.planUpcomingCard.visibility = View.VISIBLE
            p.planUpcomingHeading.text = vm.nextAlarmsHeading
            p.btnPlanAllAlarms.text = vm.allAlarmsButtonLabel
            p.planUpcomingSummary.text = vm.upcomingSummaryText

            p.planPreviewList.removeAllViews()
            for (item in vm.previewAlarms) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    setPadding(0, UiStyles.dp(this@MainActivity, 6), 0, UiStyles.dp(this@MainActivity, 6))
                    setOnClickListener { overlays.openDaySheet(item.date) }
                }
                row.addView(TextView(this).apply {
                    text = item.dayLabel
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
                    layoutParams = LinearLayout.LayoutParams(UiStyles.dp(this@MainActivity, 88), LinearLayout.LayoutParams.WRAP_CONTENT)
                })
                row.addView(TextView(this).apply {
                    text = item.timeText
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(UiStyles.dp(this@MainActivity, 58), LinearLayout.LayoutParams.WRAP_CONTENT)
                })
                row.addView(TextView(this).apply {
                    text = item.displayName
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                p.planPreviewList.addView(row)
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun renderMonthCalendarRows(
        container: LinearLayout,
        cal: de.schichtwecker.app.uniffi.MonthCalendarView,
        todayBadge: String
    ) {
        container.removeAllViews()
        val kwWidth = UiStyles.dp(this, 26)
        val cellGap = UiStyles.dp(this, 2)

        // Kopfzeile: KW + Mo..So
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, UiStyles.dp(this@MainActivity, 4))
        }
        hdr.addView(TextView(this).apply {
            text = cal.kwHeader
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
            layoutParams = LinearLayout.LayoutParams(kwWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        for (wd in cal.weekdayHeaders) {
            hdr.addView(TextView(this).apply {
                text = wd
                textSize = 11f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        container.addView(hdr)

        fun isOnOrAfterToday(d: LocalDate, t: LocalDate): Boolean {
            if (d.year != t.year) return d.year > t.year
            if (d.month != t.month) return d.month > t.month
            return d.day >= t.day
        }

        val minCellHeight = UiStyles.dp(this, 56)
        for (week in cal.weeks) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, cellGap, 0, cellGap)
            }
            row.addView(TextView(this).apply {
                text = week.isoWeek.toString()
                textSize = 10f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
                layoutParams = LinearLayout.LayoutParams(kwWidth, LinearLayout.LayoutParams.MATCH_PARENT)
            })

            for (cellOpt in week.cells) {
                if (cellOpt == null) {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, minCellHeight, 1f).apply {
                            setMargins(cellGap, 0, cellGap, 0)
                        }
                    })
                } else {
                    row.addView(buildCalendarDayCell(cellOpt, cal.today, todayBadge, isOnOrAfterToday(cellOpt.date, cal.today), minCellHeight, cellGap))
                }
            }
            container.addView(row)
        }
    }

    private fun buildCalendarDayCell(
        info: DayScheduleInfo,
        today: LocalDate,
        todayBadge: String,
        clickable: Boolean,
        minHeightPx: Int,
        marginPx: Int
    ): View {
        val isToday = info.date == today
        val (bgColor, fgColor) = when {
            info.exception != null -> ContextCompat.getColor(this, R.color.shift_exception_bg) to
                ContextCompat.getColor(this, R.color.shift_exception_fg)
            info.holidayId != null && info.shift == ShiftType.EMPTY -> ContextCompat.getColor(this, R.color.shift_holiday_bg) to
                ContextCompat.getColor(this, R.color.shift_holiday_fg)
            else -> UiStyles.shiftColors(this, info.shift)
        }

        val strokeWidth = if (isToday) UiStyles.dp(this, 2) else UiStyles.dp(this, 1)
        val strokeColor = if (isToday) {
            ContextCompat.getColor(this, R.color.primary)
        } else {
            ContextCompat.getColor(this, R.color.outline_border)
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = minHeightPx
            setPadding(UiStyles.dp(this@MainActivity, 3), UiStyles.dp(this@MainActivity, 3), UiStyles.dp(this@MainActivity, 3), UiStyles.dp(this@MainActivity, 3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = UiStyles.dp(this@MainActivity, 8).toFloat()
                setColor(bgColor)
                setStroke(strokeWidth, strokeColor)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(marginPx, 0, marginPx, 0)
            }
            if (clickable) {
                isClickable = true
                isFocusable = true
                setOnClickListener { overlays.openDaySheet(info.date) }
            }
        }

        // Kopfzeile der Zelle: Tag-Nummer + ggf. aktiver Wecker-Punkt
        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topLine.addView(TextView(this).apply {
            text = "${info.date.day}."
            textSize = 11f
            setTypeface(null, if (isToday) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (isToday) ContextCompat.getColor(this@MainActivity, R.color.primary) else fgColor)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (info.scheduledAlarmTimes.isNotEmpty()) {
            topLine.addView(View(this).apply {
                setBackgroundResource(R.drawable.bg_alarm_dot)
                layoutParams = LinearLayout.LayoutParams(UiStyles.dp(this@MainActivity, 6), UiStyles.dp(this@MainActivity, 6))
            })
        }
        box.addView(topLine)

        if (isToday) {
            box.addView(TextView(this).apply {
                text = todayBadge
                textSize = 8f
                maxLines = 1
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
            })
        }

        info.holidayLabel?.let { hol ->
            box.addView(TextView(this).apply {
                text = hol
                textSize = 9f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.shift_holiday_fg))
            })
        }

        val primaryPill = info.exceptionLabel ?: info.shiftLabel.takeIf { it.isNotEmpty() }
        if (primaryPill != null) {
            box.addView(TextView(this).apply {
                text = if (info.isSwapped) "⇄ $primaryPill" else primaryPill
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(null, Typeface.BOLD)
                setTextColor(fgColor)
            })
        }

        return box
    }

    // ── Tab 2: Wecker + Zuverlässigkeits-Karte ────────────────────────────

    @SuppressLint("SetTextI18n")
    private fun bindWeckerTab() {
        val eng = engine()
        val w = binding.tabWecker
        val vm = eng.getWeckerTabView(nowMs(), tzId())
        val state = eng.getState()

        if (vm.isAnime) {
            w.weckerAnimeTipBox.visibility = View.VISIBLE
            w.weckerAnimeTipText.text = vm.animeTipText
        } else {
            w.weckerAnimeTipBox.visibility = View.GONE
        }

        w.weckerPerShiftTitle.text = vm.perShiftTitle
        w.weckerPerShiftIntro.text = vm.perShiftIntro
        w.btnWeckerAllAlarms.text = vm.allAlarmsBtnLabel
        w.weckerSingleHint.text = vm.singleHint

        w.weckerShiftRowsContainer.removeAllViews()
        for (row in vm.shiftRows) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, UiStyles.dp(this@MainActivity, 6), 0, UiStyles.dp(this@MainActivity, 6))
            }
            val dot = View(this).apply {
                val (bg, _) = UiStyles.shiftColors(this@MainActivity, row.shift)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(bg)
                    setStroke(UiStyles.dp(this@MainActivity, 1), ContextCompat.getColor(this@MainActivity, R.color.outline_border))
                }
                layoutParams = LinearLayout.LayoutParams(UiStyles.dp(this@MainActivity, 12), UiStyles.dp(this@MainActivity, 12)).apply {
                    marginEnd = UiStyles.dp(this@MainActivity, 10)
                }
            }
            line.addView(dot)

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = row.label
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
            })
            textCol.addView(TextView(this).apply {
                text = row.statusText
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
            })
            line.addView(textCol)

            val timeChip = Button(this).apply {
                text = row.timeText
                textSize = 15f
                isAllCaps = false
                minWidth = UiStyles.dp(this@MainActivity, 74)
                minHeight = 0
                stateListAnimator = null
                setTypeface(null, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                setPadding(UiStyles.dp(this@MainActivity, 12), 0, UiStyles.dp(this@MainActivity, 12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    UiStyles.dp(this@MainActivity, 38)
                ).apply { marginEnd = UiStyles.dp(this@MainActivity, 8) }
                setOnClickListener {
                    overlays.openTimePickerSheet(row.label, row.time) { chosen ->
                        eng.setShiftAlarm(row.shift, row.enabled, chosen)
                        onStateMutated()
                    }
                }
            }
            line.addView(timeChip)

            val sw = Switch(this).apply {
                isChecked = row.enabled
                contentDescription = row.switchContentDesc
                setOnCheckedChangeListener { _, checked ->
                    val msg = eng.setShiftAutoWithToast(row.shift, checked, nowMs(), tzId())
                    onStateMutated()
                    toast(msg)
                }
            }
            line.addView(sw)
            w.weckerShiftRowsContainer.addView(line)
        }

        w.switchSkipHolidaysShift.setOnCheckedChangeListener(null)
        w.switchSkipHolidaysShift.text = vm.skipHolidaysLabel
        w.switchSkipHolidaysShift.isChecked = vm.skipHolidaysForShifts
        w.switchSkipHolidaysShift.setOnCheckedChangeListener { _, checked ->
            eng.setAlarmBehavior(state.behavior, state.preAlarmMinutes, checked)
            onStateMutated()
        }

        // Feiertage (eigener Wecker, hat Vorrang vor Schicht- & unbelegten Weckern)
        w.weckerHolidayTitle.text = vm.holidayAlarm.title
        w.weckerHolidayIntro.text = vm.holidayAlarm.intro
        w.weckerHolidayKindLabel.text = vm.holidayAlarm.kindLabel
        w.weckerHolidayStatus.text = vm.holidayAlarm.statusText
        w.weckerHolidayDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, R.color.shift_holiday_bg))
            setStroke(UiStyles.dp(this@MainActivity, 1), ContextCompat.getColor(this@MainActivity, R.color.outline_border))
        }
        w.btnHolidayTimeChip.text = vm.holidayAlarm.timeText
        w.btnHolidayTimeChip.setOnClickListener {
            overlays.openTimePickerSheet(
                titleText = vm.holidayAlarm.kindLabel,
                initialTime = vm.holidayAlarm.time ?: WallTime(9u, 0u),
                clearButtonLabel = vm.holidayAlarm.clearTimeLabel,
                onTimeCleared = {
                    eng.setHolidayAlarm(
                        HolidayAlarmConfig(
                            enabled = vm.holidayAlarm.enabled,
                            time = null
                        )
                    )
                    onStateMutated()
                }
            ) { chosen ->
                eng.setHolidayAlarm(
                    HolidayAlarmConfig(
                        enabled = vm.holidayAlarm.enabled,
                        time = chosen
                    )
                )
                onStateMutated()
            }
        }
        w.switchHolidayEnabled.setOnCheckedChangeListener(null)
        w.switchHolidayEnabled.isChecked = vm.holidayAlarm.enabled
        w.switchHolidayEnabled.contentDescription = vm.holidayAlarm.switchContentDesc
        w.switchHolidayEnabled.setOnCheckedChangeListener { _, checked ->
            val msg = eng.setHolidayAutoWithToast(checked, nowMs(), tzId())
            onStateMutated()
            toast(msg)
        }

        // Unbelegte Tage
        w.weckerFreeTitle.text = vm.freeDay.title
        w.weckerFreeIntro.text = vm.freeDay.intro
        w.weckerFreeKindLabel.text = vm.freeDay.kindLabel
        w.weckerFreeStatus.text = vm.freeDay.statusText
        w.btnFreeTimeChip.text = vm.freeDay.timeText
        w.btnFreeTimeChip.setOnClickListener {
            overlays.openTimePickerSheet(vm.freeDay.kindLabel, vm.freeDay.time) { chosen ->
                eng.setFreeDayAlarm(
                    FreeDayAlarmConfig(
                        enabled = vm.freeDay.enabled,
                        time = chosen,
                        weekdays = vm.freeDay.selectedWeekdays
                    )
                )
                onStateMutated()
            }
        }
        w.switchFreeEnabled.setOnCheckedChangeListener(null)
        w.switchFreeEnabled.isChecked = vm.freeDay.enabled
        w.switchFreeEnabled.setOnCheckedChangeListener { _, checked ->
            val msg = eng.setFreeDayAutoWithToast(checked, nowMs(), tzId())
            onStateMutated()
            toast(msg)
        }

        w.weckerFreeWeekdaysHeading.text = vm.freeDay.weekdaysHeading
        w.weckerFreeWeekdaysRow.removeAllViews()
        for (dow in 0 until 7) {
            val dByte = dow.toByte()
            val isSel = vm.freeDay.selectedWeekdays.contains(dByte)
            val chip = Button(this).apply {
                text = vm.freeDay.weekdayShortLabels.getOrElse(dow) { "" }
                textSize = 12f
                isAllCaps = false
                minWidth = 0
                minHeight = 0
                stateListAnimator = null
                setBackgroundResource(if (isSel) R.drawable.bg_chip_active else R.drawable.bg_chip)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                layoutParams = LinearLayout.LayoutParams(0, UiStyles.dp(this@MainActivity, 36), 1f).apply {
                    setMargins(UiStyles.dp(this@MainActivity, 2), 0, UiStyles.dp(this@MainActivity, 2), 0)
                }
                setOnClickListener {
                    val nextDays: MutableList<Byte> = vm.freeDay.selectedWeekdays.toMutableList()
                    if (!nextDays.remove(dByte)) nextDays.add(dByte)
                    eng.setFreeDayAlarm(
                        FreeDayAlarmConfig(
                            enabled = vm.freeDay.enabled,
                            time = vm.freeDay.time,
                            weekdays = nextDays.toByteArray()
                        )
                    )
                    onStateMutated()
                }
            }
            w.weckerFreeWeekdaysRow.addView(chip)
        }

        // Weck-Verhalten
        w.weckerBehaviorTitle.text = vm.behaviorTitle
        w.weckerSnoozeLabel.text = vm.snoozeLabel
        w.weckerPreLabel.text = vm.preAlarmLabel
        w.weckerPreHint.text = vm.preAlarmHint

        w.spinnerSnooze.onItemSelectedListener = null
        w.spinnerSnooze.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, vm.snoozeChoices.map { it.label })
        w.spinnerSnooze.setSelection(vm.snoozeChoices.indexOfFirst { it.minutes == vm.snoozeMinutes }.coerceAtLeast(0))

        w.spinnerPreAlarm.onItemSelectedListener = null
        w.spinnerPreAlarm.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, vm.preAlarmChoices.map { it.label })
        w.spinnerPreAlarm.setSelection(vm.preAlarmChoices.indexOfFirst { it.minutes == vm.preAlarmMinutes }.coerceAtLeast(0))

        var spinnersArmed = false
        w.spinnerSnooze.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!spinnersArmed) return
                val mins = vm.snoozeChoices.getOrNull(pos)?.minutes ?: return
                if (mins != vm.snoozeMinutes) {
                    val cur = eng.getState()
                    eng.setAlarmBehavior(cur.behavior.copy(snoozeMinutes = mins), cur.preAlarmMinutes, cur.skipHolidaysForShifts)
                    onStateMutated()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        w.spinnerPreAlarm.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!spinnersArmed) return
                val mins = vm.preAlarmChoices.getOrNull(pos)?.minutes ?: return
                if (mins != vm.preAlarmMinutes) {
                    val cur = eng.getState()
                    eng.setAlarmBehavior(cur.behavior, mins, cur.skipHolidaysForShifts)
                    onStateMutated()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        w.root.post { spinnersArmed = true }

        w.switchRisingVolume.setOnCheckedChangeListener(null)
        w.switchRisingVolume.text = vm.risingVolumeLabel
        w.switchRisingVolume.isChecked = vm.risingVolume
        w.switchRisingVolume.setOnCheckedChangeListener { _, checked ->
            val cur = eng.getState()
            eng.setAlarmBehavior(cur.behavior.copy(risingVolume = checked), cur.preAlarmMinutes, cur.skipHolidaysForShifts)
            onStateMutated()
        }

        w.switchVibrateOnly.setOnCheckedChangeListener(null)
        w.switchVibrateOnly.text = vm.vibrateOnlyLabel
        w.switchVibrateOnly.isChecked = vm.vibrateOnly
        w.switchVibrateOnly.setOnCheckedChangeListener { _, checked ->
            val cur = eng.getState()
            eng.setAlarmBehavior(cur.behavior.copy(vibrateOnly = checked), cur.preAlarmMinutes, cur.skipHolidaysForShifts)
            onStateMutated()
        }

        // Klingelton
        w.weckerRingtoneTitle.text = vm.ringtoneTitle
        w.weckerRingtoneHint.text = vm.ringtoneHint
        w.weckerRingtoneCurrent.text = if (vm.usesCustomRingtone) "🎵 ${vm.ringtoneDisplayName}" else vm.ringtoneDisplayName
        w.btnPickRingtone.text = vm.ringtonePickBtn
        w.btnResetRingtone.text = vm.ringtoneResetBtn
        w.btnResetRingtone.visibility = if (vm.usesCustomRingtone) View.VISIBLE else View.GONE

        // Zuverlässigkeits-Karte (1-Tap-Prüfung)
        bindReliabilityCard(vm, eng)

        // Test-Alarm
        w.weckerCheckTitle.text = vm.checkTitle
        w.weckerCheckHint.text = vm.checkHint
        w.btnTestAlarm.text = vm.testAlarmBtn
    }

    @SuppressLint("SetTextI18n")
    private fun bindReliabilityCard(vm: de.schichtwecker.app.uniffi.WeckerTabView, eng: SchichtplanEngine) {
        val w = binding.tabWecker
        val report = Reliability.evaluateReport(this, eng)

        w.weckerRelBadge.text = vm.reliabilityBadgeText
        w.weckerRelBadge.visibility = if (report.hasCriticalProblem) View.VISIBLE else View.GONE

        w.weckerRelTitle.text = vm.reliabilityTitle
        w.weckerRelIntro.text = vm.reliabilityIntro
        w.weckerRelExtremeTitle.text = vm.reliabilityExtremeTitle
        w.weckerRelExtremeText.text = UiStyles.fromSafeHtml(vm.reliabilityExtremeHtml)
        w.btnRelExtreme.text = vm.reliabilityExtremeBtn

        w.weckerRelChecksContainer.removeAllViews()

        // Zusammenfassungs-Kopf
        val sumRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiStyles.dp(this@MainActivity, 10), UiStyles.dp(this@MainActivity, 8), UiStyles.dp(this@MainActivity, 10), UiStyles.dp(this@MainActivity, 8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = UiStyles.dp(this@MainActivity, 10).toFloat()
                setColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (report.problemCount == 0) R.color.ok_container else R.color.danger_container
                    )
                )
            }
        }
        if (vm.isAnime) {
            sumRow.addView(ImageView(this).apply {
                setImageResource(UiStyles.mascotDrawableFor(if (report.problemCount == 0) "happy" else "oops"))
                layoutParams = LinearLayout.LayoutParams(UiStyles.dp(this@MainActivity, 36), UiStyles.dp(this@MainActivity, 34)).apply {
                    marginEnd = UiStyles.dp(this@MainActivity, 8)
                }
            })
        } else {
            sumRow.addView(TextView(this).apply {
                text = if (report.problemCount == 0) "✓" else "⚠"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, UiStyles.dp(this@MainActivity, 8), 0)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (report.problemCount == 0) R.color.on_ok_container else R.color.on_danger_container
                    )
                )
            })
        }
        sumRow.addView(TextView(this).apply {
            text = report.summaryText
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (report.problemCount == 0) R.color.on_ok_container else R.color.on_danger_container
                )
            )
        })
        w.weckerRelChecksContainer.addView(sumRow)

        val hasAnyActionable = report.checks.any { !it.isGood }
        if (hasAnyActionable) {
            for (chk in report.checks) {
                val itemRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiStyles.dp(this@MainActivity, 8), 0, UiStyles.dp(this@MainActivity, 4))
                }
                itemRow.addView(TextView(this).apply {
                    text = if (chk.isGood) "✓" else "⚠"
                    textSize = 14f
                    setPadding(0, 0, UiStyles.dp(this@MainActivity, 8), 0)
                    setTextColor(
                        ContextCompat.getColor(
                            this@MainActivity,
                            if (chk.isGood) R.color.primary else R.color.danger
                        )
                    )
                })
                itemRow.addView(TextView(this).apply {
                    text = chk.text
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (!chk.isGood) {
                    itemRow.addView(Button(this).apply {
                        text = vm.reliabilityOpenBtn
                        textSize = 12f
                        isAllCaps = false
                        minWidth = 0
                        minHeight = 0
                        stateListAnimator = null
                        setBackgroundResource(R.drawable.bg_btn_secondary)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                        setPadding(UiStyles.dp(this@MainActivity, 10), UiStyles.dp(this@MainActivity, 6), UiStyles.dp(this@MainActivity, 10), UiStyles.dp(this@MainActivity, 6))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            UiStyles.dp(this@MainActivity, 34)
                        ).apply { marginStart = UiStyles.dp(this@MainActivity, 8) }
                        setOnClickListener {
                            if (chk.id == "notifications" &&
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                Reliability.open(this@MainActivity, chk.target)
                            }
                        }
                    })
                }
                w.weckerRelChecksContainer.addView(itemRow)
            }
        }

        if (report.isPowerSaveMode) {
            w.weckerRelChecksContainer.addView(TextView(this).apply {
                text = "🔋 ${vm.reliabilityPowerSaveInfo}"
                textSize = 12f
                setPadding(0, UiStyles.dp(this@MainActivity, 8), 0, 0)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
            })
        }
    }

    // ── Tab 3: Schichtplan (Startwoche, Rhythmus, Feiertage, Urlaub, Backup, App) ──

    @SuppressLint("SetTextI18n")
    private fun bindSchichtTab() {
        val eng = engine()
        val s = binding.tabSchicht
        val vm = eng.getSchichtTabView(nowMs(), tzId())

        // 1. Startwoche
        s.schichtStartTitle.text = vm.startTitle
        s.schichtStartLabel.text = UiStyles.fromSafeHtml(vm.startLabelHtml)
        s.schichtStartRangeInfo.text = vm.startRangeText
        s.btnToggleStartMode.text = vm.toggleModeBtnLabel

        val curYear = Calendar.getInstance().get(Calendar.YEAR)
        val years = ((minOf(curYear - 5, vm.isoYear))..(maxOf(curYear + 10, vm.isoYear))).toList()

        if (vm.startMode == StartMode.ISO_WEEK) {
            s.schichtKwPickerRow.visibility = View.VISIBLE
            s.btnPickExactStartDate.visibility = View.GONE

            s.spinnerKwNum.onItemSelectedListener = null
            s.spinnerKwYear.onItemSelectedListener = null
            s.spinnerKwNum.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, vm.kwOptions)
            s.spinnerKwNum.setSelection((vm.isoWeek.toInt() - 1).coerceIn(0, (vm.kwOptions.size - 1).coerceAtLeast(0)))
            s.spinnerKwYear.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, years.map { it.toString() })
            s.spinnerKwYear.setSelection(years.indexOf(vm.isoYear).coerceAtLeast(0))

            var kwReady = false
            s.spinnerKwNum.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (!kwReady) return
                    val newKw = (pos + 1).toUByte()
                    if (newKw != vm.isoWeek || eng.getState().startDate == null) {
                        val monday = eng.setStartIsoWeek(vm.isoYear, newKw)
                        viewYear = monday.year
                        viewMonth = monday.month.toInt()
                        onStateMutated()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            s.spinnerKwYear.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (!kwReady) return
                    val newY = years[pos]
                    if (newY != vm.isoYear || eng.getState().startDate == null) {
                        val maxW = eng.getIsoWeeksInYear(newY)
                        val monday = eng.setStartIsoWeek(newY, vm.isoWeek.coerceAtMost(maxW))
                        viewYear = monday.year
                        viewMonth = monday.month.toInt()
                        onStateMutated()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            s.root.post { kwReady = true }
        } else {
            s.schichtKwPickerRow.visibility = View.GONE
            s.btnPickExactStartDate.visibility = View.VISIBLE
            s.btnPickExactStartDate.text = "📅 ${eng.formatDate("format.date", vm.startDate)}"
            s.btnPickExactStartDate.setOnClickListener {
                DatePickerDialog(
                    this,
                    { _, y, m0, d ->
                        val picked = LocalDate(y, (m0 + 1).toUByte(), d.toUByte())
                        eng.setStartDate(picked, StartMode.EXACT_DATE)
                        viewYear = y
                        viewMonth = m0 + 1
                        onStateMutated()
                    },
                    vm.startDate.year,
                    vm.startDate.month.toInt() - 1,
                    vm.startDate.day.toInt()
                ).show()
            }
        }

        s.btnToggleStartMode.setOnClickListener {
            val nextMode = if (vm.startMode == StartMode.ISO_WEEK) StartMode.EXACT_DATE else StartMode.ISO_WEEK
            eng.setStartDate(vm.startDate, nextMode)
            onStateMutated()
        }

        // 2. Rhythmus (1..10 Wochen + Pinsel-Legende + Wisch-/Zieh-Grid)
        s.schichtPatternTitle.text = vm.patternTitle
        s.schichtPatternIntro.text = vm.patternIntro
        s.schichtWeeksLabel.text = vm.weeksLabel
        s.schichtWeeksVal.text = vm.weeksCount.toString()

        s.btnDecWeeks.setOnClickListener {
            if (vm.weeksCount > 1u) {
                eng.setPattern((vm.weeksCount.toInt() - 1).toUByte(), vm.pattern, vm.patternRepeat)
                onStateMutated()
            }
        }
        s.btnIncWeeks.setOnClickListener {
            if (vm.weeksCount < 10u) {
                eng.setPattern((vm.weeksCount.toInt() + 1).toUByte(), vm.pattern, vm.patternRepeat)
                onStateMutated()
            }
        }

        fun updateBrushLegendAndHint() {
            s.schichtLegendRow.removeAllViews()
            val brushTypes = listOf(
                ShiftType.FREE to vm.shiftLabels.getOrElse(0) { "Frei" },
                ShiftType.EARLY to vm.shiftLabels.getOrElse(1) { "Früh" },
                ShiftType.LATE to vm.shiftLabels.getOrElse(2) { "Spät" },
                ShiftType.NIGHT to vm.shiftLabels.getOrElse(3) { "Nacht" }
            )
            for ((st, lbl) in brushTypes) {
                val isSelected = activeBrush == st
                val (bg, fg) = UiStyles.shiftColors(this, st)
                val btn = Button(this).apply {
                    text = lbl
                    textSize = 12f
                    isAllCaps = false
                    minWidth = 0
                    minHeight = 0
                    stateListAnimator = null
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(fg)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = UiStyles.dp(this@MainActivity, 8).toFloat()
                        setColor(bg)
                        setStroke(
                            UiStyles.dp(this@MainActivity, if (isSelected) 3 else 1),
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (isSelected) R.color.primary else R.color.outline_border
                            )
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(0, UiStyles.dp(this@MainActivity, 36), 1f).apply {
                        setMargins(UiStyles.dp(this@MainActivity, 2), 0, UiStyles.dp(this@MainActivity, 2), 0)
                    }
                    setOnClickListener {
                        activeBrush = if (activeBrush == st) null else st
                        updateBrushLegendAndHint()
                    }
                }
                s.schichtLegendRow.addView(btn)
            }

            val curBrush = activeBrush
            if (curBrush != null) {
                val bName = brushTypes.first { it.first == curBrush }.second
                val h1 = eng.translate("pattern.brush_hint").replace("{shift}", bName)
                val h2 = eng.translate("pattern.brush_swipe").replace("{shift}", bName)
                s.schichtPatternHint.text = "$h1 $h2"
            } else {
                s.schichtPatternHint.text = vm.patternTipDefault
            }
        }
        updateBrushLegendAndHint()

        val weekWord = eng.translate("pattern.week")
        RhythmGridRenderer.render(
            container = s.schichtPatternGrid,
            weeksCount = vm.weeksCount.toInt(),
            initialPattern = vm.pattern,
            weekdayHeaders = vm.weekdayHeaders,
            shiftLabels = vm.shiftLabels,
            weekPrefixProvider = { w -> weekWord.replace("{n}", w.toString()) },
            brushProvider = { activeBrush },
            onPatternCommitted = { updated ->
                eng.setPattern(vm.weeksCount, updated, vm.patternRepeat)
                onStateMutated()
            }
        )

        s.switchPatternRepeat.setOnCheckedChangeListener(null)
        s.switchPatternRepeat.text = vm.repeatLabel
        s.switchPatternRepeat.isChecked = vm.patternRepeat
        s.switchPatternRepeat.setOnCheckedChangeListener { _, checked ->
            eng.setPatternRepeat(checked)
            onStateMutated()
        }
        s.schichtRepeatHint.text = vm.repeatHintText

        s.btnClearPattern.text = vm.clearPatternBtn
        s.btnClearPattern.setOnClickListener {
            eng.setPattern(vm.weeksCount, List(vm.weeksCount.toInt() * 7) { ShiftType.EMPTY }, vm.patternRepeat)
            onStateMutated()
        }

        // 3. Feiertage (DE / AT / CH)
        s.schichtHolidaysTitle.text = vm.holidaysTitle
        s.schichtCountryLabel.text = vm.countryLabel
        s.schichtRegionLabel.text = vm.regionFieldLabel
        if (vm.countryHint != null) {
            s.schichtCountryHint.visibility = View.VISIBLE
            s.schichtCountryHint.text = vm.countryHint
        } else {
            s.schichtCountryHint.visibility = View.GONE
        }

        val countries = listOf(Country.DE, Country.AT, Country.CH)
        s.spinnerCountry.onItemSelectedListener = null
        s.spinnerRegion.onItemSelectedListener = null
        s.spinnerCountry.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, vm.countryOptions.map { it.label })
        s.spinnerCountry.setSelection(countries.indexOf(vm.country).coerceAtLeast(0))
        s.spinnerRegion.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, vm.regionOptions.map { it.label })
        s.spinnerRegion.setSelection(vm.regionOptions.indexOfFirst { it.code == vm.regionCode }.coerceAtLeast(0))

        var regionSpinnersReady = false
        s.spinnerCountry.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!regionSpinnersReady) return
                val chosen = countries[pos]
                if (chosen != vm.country) {
                    eng.setRegion(chosen, "")
                    onStateMutated()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        s.spinnerRegion.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!regionSpinnersReady) return
                val code = vm.regionOptions.getOrNull(pos)?.code ?: return
                if (code != vm.regionCode) {
                    eng.setRegion(vm.country, code)
                    onStateMutated()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        s.root.post { regionSpinnersReady = true }

        // 4. Urlaub & Ausnahmen
        s.schichtExceptionsTitle.text = vm.exceptionsTitle
        s.schichtExceptionsHint.text = vm.exceptionsHint
        s.btnExFromDate.text = draftExStart?.let { "${vm.exceptionFromLabel}: ${eng.formatDate("format.date", it)}" }
            ?: "📅 ${vm.exceptionFromLabel}"
        s.btnExToDate.text = draftExEnd?.let { "${vm.exceptionToLabel}: ${eng.formatDate("format.date", it)}" }
            ?: "📅 ${vm.exceptionToLabel}"

        s.btnExFromDate.setOnClickListener {
            val base = draftExStart ?: vm.startDate
            DatePickerDialog(this, { _, y, m0, d ->
                draftExStart = LocalDate(y, (m0 + 1).toUByte(), d.toUByte())
                if (draftExEnd == null) draftExEnd = draftExStart
                bindSchichtTab()
            }, base.year, base.month.toInt() - 1, base.day.toInt()).show()
        }
        s.btnExToDate.setOnClickListener {
            val base = draftExEnd ?: draftExStart ?: vm.startDate
            DatePickerDialog(this, { _, y, m0, d ->
                draftExEnd = LocalDate(y, (m0 + 1).toUByte(), d.toUByte())
                bindSchichtTab()
            }, base.year, base.month.toInt() - 1, base.day.toInt()).show()
        }

        val exKinds = listOf(
            ExceptionKind.VACATION to vm.vacationLabel,
            ExceptionKind.SICK to vm.sickLabel,
            ExceptionKind.TRAINING to vm.trainingLabel
        )
        if (s.spinnerExType.adapter == null || s.spinnerExType.adapter.count != exKinds.size) {
            s.spinnerExType.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, exKinds.map { it.second })
        }
        s.btnAddException.text = vm.exceptionAddBtn
        s.btnAddException.setOnClickListener {
            val start = draftExStart
            if (start == null) {
                toast(eng.translate("exceptions.no_start"))
                return@setOnClickListener
            }
            val end = draftExEnd ?: start
            val (kind, kindLbl) = exKinds[s.spinnerExType.selectedItemPosition.coerceIn(0, exKinds.lastIndex)]
            try {
                eng.addException(UUID.randomUUID().toString(), start, end, kind, null)
                draftExStart = null
                draftExEnd = null
                onStateMutated()
                toast(eng.translate("exceptions.added").replace("{type}", kindLbl))
            } catch (_: CoreException.EndBeforeStart) {
                toast(eng.translate("exceptions.end_before"))
            }
        }

        s.schichtExceptionsList.removeAllViews()
        if (vm.exceptions.isEmpty()) {
            s.schichtExceptionsList.addView(TextView(this).apply {
                text = vm.exceptionNoneText
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
            })
        } else {
            for (ex in vm.exceptions) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiStyles.dp(this@MainActivity, 4), 0, UiStyles.dp(this@MainActivity, 4))
                }
                row.addView(TextView(this).apply {
                    text = "${ex.rangeText}: ${ex.typeLabel}"
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(Button(this).apply {
                    text = "✕"
                    textSize = 13f
                    minWidth = 0
                    minHeight = 0
                    stateListAnimator = null
                    contentDescription = ex.deleteDesc
                    setBackgroundResource(R.drawable.bg_btn_danger)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_danger_container))
                    layoutParams = LinearLayout.LayoutParams(UiStyles.dp(this@MainActivity, 34), UiStyles.dp(this@MainActivity, 32))
                    setOnClickListener {
                        eng.removeException(ex.id)
                        onStateMutated()
                    }
                })
                s.schichtExceptionsList.addView(row)
            }
        }

        // 5. Sichern & Exportieren
        s.schichtBackupTitle.text = vm.backupTitle
        s.schichtBackupHint.text = vm.backupHint
        s.btnExportProfile.text = vm.saveProfileBtn
        s.btnImportProfile.text = vm.loadProfileBtn
        s.btnExportIcs.text = vm.exportIcsBtn
        s.schichtIcsHint.text = vm.icsHint

        // 6. App (Sprache, Assistent, Reset, Version)
        s.schichtAppTitle.text = vm.appTitle
        s.schichtLangLabel.text = vm.languageLabel
        s.schichtLangHint.text = vm.langHint
        s.btnExportLang.text = vm.exportLangBtn
        s.btnImportLang.text = vm.importLangBtn
        s.btnStartWizard.text = vm.startWizardBtn
        if (AppUpdater.IS_SUPPORTED) {
            s.schichtUpdateBox.visibility = View.VISIBLE
            if (s.btnCheckUpdate.isEnabled) {
                s.btnCheckUpdate.text = vm.updateCheckBtn
            }
            s.switchAutoUpdate.setOnCheckedChangeListener(null)
            s.switchAutoUpdate.text = vm.updateAutoLabel
            s.switchAutoUpdate.isChecked = vm.updateAutoEnabled
            s.switchAutoUpdate.setOnCheckedChangeListener { _, checked ->
                eng.setAutoCheckUpdates(checked)
                onStateMutated()
            }
        } else {
            s.schichtUpdateBox.visibility = View.GONE
        }
        s.btnResetAll.text = vm.resetAllBtn
        s.linkPrivacy.text = vm.privacyLinkLabel
        s.linkLicenses.text = vm.licensesLinkLabel

        val langCodes = listOf("auto") + vm.languages.map { it.code }
        val langLabels = listOf(vm.languageAutoLabel) + vm.languages.map { it.displayName }
        s.spinnerLanguage.onItemSelectedListener = null
        s.spinnerLanguage.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, langLabels)
        s.spinnerLanguage.setSelection(langCodes.indexOf(vm.languageSetting).coerceAtLeast(0))

        var langReady = false
        s.spinnerLanguage.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!langReady) return
                val code = langCodes.getOrNull(pos) ?: return
                if (code != vm.languageSetting) {
                    eng.setLanguageSetting(code)
                    runCatching { AlarmReceiver.ensureNotificationChannel(this@MainActivity) }
                    onStateMutated()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        s.root.post { langReady = true }

        s.btnResetAll.setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage(vm.resetConfirmText)
                .setPositiveButton(eng.translate("common.ok")) { _, _ ->
                    AlarmCoordinator.cancelArmedAlarm(this)
                    eng.resetAll(nowMs(), tzId())
                    onStateMutated()
                    toast(eng.translate("app.reset_done"))
                    switchTab(Tab.PLAN)
                }
                .setNegativeButton(eng.translate("common.cancel"), null)
                .show()
        }

        val verName = installedVersionName()
        s.appVersionFooter.text = "${getString(R.string.app_name)} $verName"
    }

    // ── Datei- & Berechtigungs-Helfer ─────────────────────────────────────

    fun fixReliabilityCheck(chk: Reliability.CheckRow) {
        if (chk.id == "notifications" &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            Reliability.open(this, chk.target)
        }
    }

    fun onWizardClosed() {
        checkFullScreenIntentPermission()
    }

    private fun requestInitialPermissions(promptFullScreenNow: Boolean = true) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (promptFullScreenNow) {
            checkFullScreenIntentPermission()
        }
    }

    private fun checkFullScreenIntentPermission() {
        if (!fullScreenPromptShown && !Reliability.canUseFullScreenIntent(this)) {
            fullScreenPromptShown = true
            val eng = engine()
            AlertDialog.Builder(this)
                .setTitle(eng.translate("native.fullscreen.title"))
                .setMessage(eng.translate("native.fullscreen.message"))
                .setPositiveButton(eng.translate("native.fullscreen.openSettings")) { _, _ ->
                    Reliability.open(this, "full_screen")
                }
                .setNegativeButton(eng.translate("native.fullscreen.later"), null)
                .show()
        }
    }

    private fun writePendingExportToUri(uri: Uri?, successKey: String) {
        val content = pendingExportText
        pendingExportText = null
        if (uri == null) return
        val eng = engine()
        try {
            if (content == null) throw IllegalStateException("Kein Export-Inhalt")
            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("Kein OutputStream")
            toast(eng.translate(successKey))
        } catch (e: Exception) {
            Log.e(TAG, "Export fehlgeschlagen", e)
            toast(eng.translate("native.toast.fileSaveFailed"))
        }
    }

    private fun readLimitedText(uri: Uri, maxBytes: Int): String? = try {
        contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (out.size() <= maxBytes) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            if (out.size() > maxBytes) null else out.toString("UTF-8")
        }
    } catch (e: Exception) {
        Log.e(TAG, "Datei lesen fehlgeschlagen", e)
        null
    }

    private fun resolveDisplayNameFromUri(uri: Uri): String? {
        var name: String? = null
        val cursor: Cursor? = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = it.getString(idx)
            }
        }
        return name
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
