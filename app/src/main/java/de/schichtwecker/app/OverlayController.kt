package de.schichtwecker.app

import android.annotation.SuppressLint
import android.app.TimePickerDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import de.schichtwecker.app.databinding.OverlayAllAlarmsBinding
import de.schichtwecker.app.databinding.OverlayLicensesBinding
import de.schichtwecker.app.databinding.OverlayWizardBinding
import de.schichtwecker.app.databinding.SheetDayBinding
import de.schichtwecker.app.databinding.SheetTimePickerBinding
import de.schichtwecker.app.uniffi.CoreException
import de.schichtwecker.app.uniffi.Country
import de.schichtwecker.app.uniffi.ExceptionKind
import de.schichtwecker.app.uniffi.LocalDate
import de.schichtwecker.app.uniffi.SchichtplanEngine
import de.schichtwecker.app.uniffi.ShiftType
import de.schichtwecker.app.uniffi.WallTime
import de.schichtwecker.app.uniffi.WizardDraft
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Verwaltet alle On-Demand-Bottom-Sheets und Vollbild-Overlays im `overlayHost` der [MainActivity].
 *
 * Speicherschonend & leak-frei:
 * - Im Ruhezustand existieren 0 Overlay-Views im RAM (`binding == null`).
 * - Beim Schließen (und in `disposeAll()`) werden Adapter gelöst, Views aus dem Host entfernt
 *   und alle `ViewBinding`-Referenzen auf `null` gesetzt.
 */
class OverlayController(
    private val activity: MainActivity,
    private val overlayHost: FrameLayout,
    private val onStateMutated: () -> Unit,
    private val onJumpToMonthInPlan: (year: Int, month: Int) -> Unit
) {

    private var timeSheetBinding: SheetTimePickerBinding? = null
    private var daySheetBinding: SheetDayBinding? = null
    private var daySheetDate: LocalDate? = null

    private var allAlarmsBinding: OverlayAllAlarmsBinding? = null
    private var allAlarmsAdapter: AllAlarmsAdapter? = null

    private var wizardBinding: OverlayWizardBinding? = null
    private var wizardDraft: WizardDraft? = null
    private var wizardStep: Int = 0

    val isWizardOpen: Boolean
        get() = wizardBinding != null

    private var licensesBinding: OverlayLicensesBinding? = null

    private fun engine(): SchichtplanEngine = CoreHolder.get(activity)
    private fun tzId(): String = TimeZone.getDefault().id
    private fun nowMs(): Long = System.currentTimeMillis()

    /**
     * Behandelt die Zurück-Geste in exakt definierter Priorität:
     * Zeit-Sheet -> Assistent (Schritt zurück / Schließen) -> Lizenzen -> Tages-Sheet -> Alle Wecker.
     * @return `true`, wenn ein Overlay behandelt/geschlossen wurde.
     */
    fun handleBackPressed(): Boolean {
        if (timeSheetBinding != null) {
            closeTimePickerSheet()
            return true
        }
        if (wizardBinding != null) {
            handleWizardBack()
            return true
        }
        if (licensesBinding != null) {
            closeLicenses()
            return true
        }
        if (daySheetBinding != null) {
            closeDaySheet()
            return true
        }
        if (allAlarmsBinding != null) {
            closeAllAlarms()
            return true
        }
        return false
    }

    fun refreshOpenOverlaysIfNeeded() {
        daySheetDate?.let { if (daySheetBinding != null) bindDaySheet(it) }
        if (allAlarmsBinding != null) bindAllAlarms()
        if (wizardBinding != null) bindWizardStep()
    }

    fun disposeAll() {
        closeTimePickerSheet()
        closeDaySheet()
        closeAllAlarms()
        closeWizard(markSeen = false)
        closeLicenses()
    }

    private fun updateHostVisibility() {
        overlayHost.visibility = if (overlayHost.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    // ========================================================================
    // 1. Zeitauswahl-Bottom-Sheet (−15 / −5 / +5 / +15 + System-Uhr)
    // ========================================================================

    fun openTimePickerSheet(
        titleText: String,
        initialTime: WallTime,
        clearButtonLabel: String? = null,
        onTimeCleared: (() -> Unit)? = null,
        onTimeConfirmed: (WallTime) -> Unit
    ) {
        closeTimePickerSheet()
        val eng = engine()
        val b = SheetTimePickerBinding.inflate(LayoutInflater.from(activity), overlayHost, true)
        timeSheetBinding = b
        updateHostVisibility()

        UiStyles.applyBottomBarInsets(b.timeSheetPanel, includeIme = true)
        ViewCompat.requestApplyInsets(b.root)

        var totalMinutes = initialTime.hour.toInt() * 60 + initialTime.minute.toInt()

        fun currentWallTime(): WallTime {
            val norm = ((totalMinutes % 1440) + 1440) % 1440
            return WallTime((norm / 60).toUByte(), (norm % 60).toUByte())
        }

        fun updateDigits() {
            val wt = currentWallTime()
            b.timeSheetDigits.text = String.format(Locale.ROOT, "%02d:%02d", wt.hour.toInt(), wt.minute.toInt())
        }

        b.timeSheetTitle.text = titleText
        b.timeSheetHint.text = eng.translate("time.hint")
        b.btnTimeCancel.text = eng.translate("common.cancel")
        b.btnTimeApply.text = eng.translate("time.apply")
        updateDigits()

        b.timeSheetDigits.setOnClickListener {
            val wt = currentWallTime()
            TimePickerDialog(
                activity,
                { _, h, m ->
                    totalMinutes = h * 60 + m
                    updateDigits()
                },
                wt.hour.toInt(),
                wt.minute.toInt(),
                true
            ).show()
        }

        b.btnTimeM15.setOnClickListener { totalMinutes -= 15; updateDigits() }
        b.btnTimeM5.setOnClickListener { totalMinutes -= 5; updateDigits() }
        b.btnTimeP5.setOnClickListener { totalMinutes += 5; updateDigits() }
        b.btnTimeP15.setOnClickListener { totalMinutes += 15; updateDigits() }

        if (onTimeCleared != null && clearButtonLabel != null) {
            b.btnTimeClear.visibility = View.VISIBLE
            b.btnTimeClear.text = clearButtonLabel
            b.btnTimeClear.setOnClickListener {
                closeTimePickerSheet()
                onTimeCleared()
            }
        } else {
            b.btnTimeClear.visibility = View.GONE
            b.btnTimeClear.setOnClickListener(null)
        }

        b.timeSheetScrim.setOnClickListener { closeTimePickerSheet() }
        b.btnTimeCancel.setOnClickListener { closeTimePickerSheet() }
        b.btnTimeApply.setOnClickListener {
            val chosen = currentWallTime()
            closeTimePickerSheet()
            onTimeConfirmed(chosen)
        }
    }

    fun closeTimePickerSheet() {
        timeSheetBinding?.let { overlayHost.removeView(it.root) }
        timeSheetBinding = null
        updateHostVisibility()
    }

    // ========================================================================
    // 2. Tages-Bottom-Sheet (Schichttausch, Schnell-Ausnahme, Einzelwecker)
    // ========================================================================

    fun openDaySheet(date: LocalDate) {
        daySheetDate = date
        if (daySheetBinding == null) {
            val b = SheetDayBinding.inflate(LayoutInflater.from(activity), overlayHost, true)
            daySheetBinding = b
            updateHostVisibility()
            UiStyles.applyBottomBarInsets(b.daySheetContent, includeIme = true)
            ViewCompat.requestApplyInsets(b.root)
            b.daySheetScrim.setOnClickListener { closeDaySheet() }
        }
        bindDaySheet(date)
    }

    private fun bindDaySheet(date: LocalDate) {
        val b = daySheetBinding ?: return
        val eng = engine()
        val vm = try {
            eng.getDaySheetView(date, nowMs(), tzId())
        } catch (_: Exception) {
            closeDaySheet()
            return
        }

        b.daySheetDateTitle.text = vm.titleLong
        b.daySheetBar.text = vm.headerBarTitle
        val (barBg, barFg) = UiStyles.shiftColors(activity, vm.headerBarShift)
        b.daySheetBar.setTextColor(barFg)
        b.daySheetBar.setBackgroundColor(barBg)

        // Schichttausch / Ausnahme-Bereich aufbauen
        b.daySheetSwapContainer.removeAllViews()
        if (vm.hasActiveException) {
            b.daySheetSwapContainer.addView(TextView(activity).apply {
                text = vm.activeExceptionBanner ?: ""
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            })
            val exId = vm.activeExceptionId
            if (exId != null) {
                b.daySheetSwapContainer.addView(makeChipButton(vm.removeExceptionLabel, active = false).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        UiStyles.dp(activity, 36)
                    ).apply { topMargin = UiStyles.dp(activity, 6) }
                    setOnClickListener {
                        eng.removeException(exId)
                        onStateMutated()
                    }
                })
            }
        } else {
            // 1) Schicht für diesen Tag tauschen
            b.daySheetSwapContainer.addView(TextView(activity).apply {
                text = vm.swapShiftHeading
                textSize = 12f
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            })
            val swapRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiStyles.dp(activity, 6), 0, 0)
            }
            val swapOptions: List<Pair<ShiftType?, String>> = listOf(
                null to vm.swapAsPlanLabel,
                ShiftType.FREE to vm.shiftChipLabels.getOrElse(0) { "Frei" },
                ShiftType.EARLY to vm.shiftChipLabels.getOrElse(1) { "Früh" },
                ShiftType.LATE to vm.shiftChipLabels.getOrElse(2) { "Spät" },
                ShiftType.NIGHT to vm.shiftChipLabels.getOrElse(3) { "Nacht" }
            )
            for ((optShift, lbl) in swapOptions) {
                val isSelected = vm.currentOverride == optShift
                swapRow.addView(makeChipButton(lbl, isSelected).apply {
                    setOnClickListener {
                        eng.setDayOverride(date, optShift)
                        onStateMutated()
                    }
                })
            }
            b.daySheetSwapContainer.addView(android.widget.HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(swapRow)
            })

            // 2) Schnell-Ausnahme (Urlaub / Krank / Schulung)
            b.daySheetSwapContainer.addView(TextView(activity).apply {
                text = vm.swapExceptionHeading
                textSize = 12f
                setPadding(0, UiStyles.dp(activity, 10), 0, 0)
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            })
            val exRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiStyles.dp(activity, 6), 0, 0)
            }
            val exChoices = listOf(
                ExceptionKind.VACATION to vm.vacationLabel,
                ExceptionKind.SICK to vm.sickLabel,
                ExceptionKind.TRAINING to vm.trainingLabel
            )
            for ((kind, lbl) in exChoices) {
                exRow.addView(makeChipButton(lbl, active = false).apply {
                    setOnClickListener {
                        eng.addException(UUID.randomUUID().toString(), date, date, kind, null)
                        onStateMutated()
                    }
                })
            }
            b.daySheetSwapContainer.addView(exRow)
        }

        // Wecker-Bereich für diesen Tag
        if (vm.alarmsOnDay.isNotEmpty()) {
            b.daySheetStatusHeadline.visibility = View.VISIBLE
            b.daySheetStatusHeadline.text = vm.statusHeadline
            b.daySheetStatusSubtitle.text = vm.statusSubtitle
            b.daySheetPickerBox.visibility = View.GONE

            b.btnDaySheetPrimary.text = vm.deleteAlarmBtnLabel
            b.btnDaySheetPrimary.setBackgroundResource(R.drawable.bg_btn_danger)
            b.btnDaySheetPrimary.setTextColor(ContextCompat.getColor(activity, R.color.on_danger_container))
            b.btnDaySheetPrimary.setOnClickListener {
                for (a in vm.alarmsOnDay) {
                    eng.deleteOrSuppressAlarm(a.alarmKey)
                }
                onStateMutated()
                toast(eng.translate("sheet.deleted"))
                closeDaySheet()
            }

            b.btnDaySheetSecondary.text = vm.closeBtnLabel
            b.btnDaySheetSecondary.setOnClickListener { closeDaySheet() }
        } else {
            b.daySheetStatusHeadline.visibility = View.GONE
            b.daySheetStatusSubtitle.text = vm.statusSubtitle
            b.daySheetPickerBox.visibility = View.VISIBLE

            var selectedShift = vm.defaultSelectedShift
            var selectedTime = vm.defaultTime

            fun updateTimeChipText() {
                b.btnDaySheetTime.text = String.format(
                    Locale.ROOT,
                    "%02d:%02d",
                    selectedTime.hour.toInt(),
                    selectedTime.minute.toInt()
                )
            }

            fun rebuildTypeChips() {
                b.daySheetTypeChips.removeAllViews()
                val opts = listOf(
                    ShiftType.EMPTY to vm.singleAlarmChipLabel,
                    ShiftType.FREE to vm.shiftChipLabels.getOrElse(0) { "Frei" },
                    ShiftType.EARLY to vm.shiftChipLabels.getOrElse(1) { "Früh" },
                    ShiftType.LATE to vm.shiftChipLabels.getOrElse(2) { "Spät" },
                    ShiftType.NIGHT to vm.shiftChipLabels.getOrElse(3) { "Nacht" }
                )
                for ((st, lbl) in opts) {
                    b.daySheetTypeChips.addView(makeChipButton(lbl, st == selectedShift).apply {
                        setOnClickListener {
                            selectedShift = st
                            selectedTime = when (st) {
                                ShiftType.EMPTY -> vm.singleDefaultTime
                                ShiftType.FREE -> vm.shiftDefaultTimes.getOrElse(0) { vm.defaultTime }
                                ShiftType.EARLY -> vm.shiftDefaultTimes.getOrElse(1) { vm.defaultTime }
                                ShiftType.LATE -> vm.shiftDefaultTimes.getOrElse(2) { vm.defaultTime }
                                ShiftType.NIGHT -> vm.shiftDefaultTimes.getOrElse(3) { vm.defaultTime }
                            }
                            updateTimeChipText()
                            rebuildTypeChips()
                        }
                    })
                }
            }

            rebuildTypeChips()
            updateTimeChipText()

            b.btnDaySheetTime.setOnClickListener {
                openTimePickerSheet(eng.translate("time.title"), selectedTime) { newTime ->
                    selectedTime = newTime
                    updateTimeChipText()
                }
            }

            b.btnDaySheetPrimary.text = vm.setAlarmBtnLabel
            b.btnDaySheetPrimary.setBackgroundResource(R.drawable.bg_btn_primary)
            b.btnDaySheetPrimary.setTextColor(ContextCompat.getColor(activity, R.color.on_primary))
            b.btnDaySheetPrimary.setOnClickListener {
                try {
                    val shiftOpt = if (selectedShift == ShiftType.EMPTY) null else selectedShift
                    eng.setManualAlarm(date, selectedTime, shiftOpt, nowMs(), tzId())
                    onStateMutated()
                    closeDaySheet()
                } catch (_: CoreException.AlarmInPast) {
                    val hhmm = String.format(
                        Locale.ROOT,
                        "%02d:%02d",
                        selectedTime.hour.toInt(),
                        selectedTime.minute.toInt()
                    )
                    val fmtTime = eng.translate("format.time").replace("{time}", hhmm)
                    val msg = eng.translate("sheet.past")
                        .replace("{time}", fmtTime)
                        .replace("{date}", vm.dateShort)
                    toast("⚠️ $msg")
                } catch (e: Exception) {
                    toast(e.localizedMessage ?: eng.translate("sheet.set_failed"))
                }
            }

            b.btnDaySheetSecondary.text = vm.cancelBtnLabel
            b.btnDaySheetSecondary.setOnClickListener { closeDaySheet() }
        }
    }

    fun closeDaySheet() {
        daySheetBinding?.let { overlayHost.removeView(it.root) }
        daySheetBinding = null
        daySheetDate = null
        updateHostVisibility()
    }

    // ========================================================================
    // 3. „Alle Wecker“-Vollbild-Overlay (RecyclerView nach Monaten gruppiert)
    // ========================================================================

    fun openAllAlarms() {
        if (allAlarmsBinding == null) {
            val b = OverlayAllAlarmsBinding.inflate(LayoutInflater.from(activity), overlayHost, true)
            allAlarmsBinding = b
            updateHostVisibility()

            UiStyles.applyTopBarInsets(b.allAlarmsHeader)
            UiStyles.applyBottomBarInsets(b.allAlarmsRecycler)
            ViewCompat.requestApplyInsets(b.root)

            val adapter = AllAlarmsAdapter(
                onDeleteAlarm = { item ->
                    val eng = engine()
                    eng.deleteOrSuppressAlarm(item.alarmKey)
                    onStateMutated()
                    toast(eng.translate("sheet.deleted"))
                },
                onOpenDay = { item ->
                    closeAllAlarms()
                    openDaySheet(item.date)
                }
            )
            allAlarmsAdapter = adapter
            b.allAlarmsRecycler.layoutManager = LinearLayoutManager(activity)
            b.allAlarmsRecycler.adapter = adapter
            b.btnCloseAllAlarms.setOnClickListener { closeAllAlarms() }
        }
        bindAllAlarms()
    }

    private fun bindAllAlarms() {
        val b = allAlarmsBinding ?: return
        val vm = engine().getAllAlarmsView(nowMs(), tzId())
        b.allAlarmsTitle.text = vm.title
        b.allAlarmsSummary.text = vm.summaryText
        b.btnCloseAllAlarms.text = vm.closeLabel

        if (vm.groups.isEmpty() && vm.isAnime) {
            b.allAlarmsEmptyAnime.visibility = View.VISIBLE
            b.allAlarmsEmptyAnimeText.text = vm.emptyAnimeText
        } else {
            b.allAlarmsEmptyAnime.visibility = View.GONE
        }
        allAlarmsAdapter?.submit(vm.groups, vm.deleteDesc)
    }

    fun closeAllAlarms() {
        allAlarmsBinding?.let {
            it.allAlarmsRecycler.adapter = null
            overlayHost.removeView(it.root)
        }
        allAlarmsAdapter = null
        allAlarmsBinding = null
        updateHostVisibility()
    }

    // ========================================================================
    // 4. Geführter Einrichtungs-Assistent (4 Schritte + Abschluss)
    // ========================================================================

    fun openWizard() {
        val eng = engine()
        wizardDraft = eng.getWizardInitialDraft(nowMs(), tzId())
        wizardStep = 0

        if (wizardBinding == null) {
            val b = OverlayWizardBinding.inflate(LayoutInflater.from(activity), overlayHost, true)
            wizardBinding = b
            updateHostVisibility()

            UiStyles.applyTopBarInsets(b.wizardHeader)
            UiStyles.applyBottomBarInsets(b.wizardFooter)
            ViewCompat.requestApplyInsets(b.root)

            b.btnWizardSkip.setOnClickListener {
                closeWizard(markSeen = true)
            }
            b.btnWizardBack.setOnClickListener {
                handleWizardBack()
            }
            b.btnWizardNext.setOnClickListener {
                advanceWizard()
            }
        }
        bindWizardStep()
    }

    private fun handleWizardBack() {
        when {
            wizardStep >= 4 -> finishWizardToPlan()
            wizardStep > 0 -> {
                wizardStep--
                bindWizardStep()
            }
            else -> closeWizard(markSeen = true)
        }
    }

    private fun advanceWizard() {
        val draft = wizardDraft ?: return
        val eng = engine()
        if (wizardStep >= 4) {
            finishWizardToPlan()
            return
        }
        if (wizardStep == 3) {
            eng.commitWizardDraft(draft)
            onStateMutated()
        }
        wizardStep++
        bindWizardStep()
    }

    private fun finishWizardToPlan() {
        val st = engine().getState()
        closeWizard(markSeen = true)
        st.startDate?.let { sd ->
            onJumpToMonthInPlan(sd.year, sd.month.toInt())
        }
    }

    @SuppressLint("SetTextI18n")
    private fun bindWizardStep() {
        val b = wizardBinding ?: return
        var draft = wizardDraft ?: return
        val eng = engine()
        val vm = eng.getWizardView(draft, wizardStep.toUByte(), nowMs(), tzId())

        b.wizardStepText.text = vm.stepIndicatorText
        b.btnWizardSkip.text = vm.skipLabel
        b.btnWizardSkip.visibility = if (wizardStep >= 4) View.INVISIBLE else View.VISIBLE
        b.btnWizardBack.text = vm.backLabel
        b.btnWizardBack.visibility = if (wizardStep == 0 || wizardStep >= 4) View.GONE else View.VISIBLE
        b.btnWizardNext.text = vm.nextLabel

        if (vm.isAnime) {
            b.wizardAnimeBox.visibility = View.VISIBLE
            b.wizardMascot.setImageResource(UiStyles.mascotDrawableFor(vm.mascotFace))
            b.wizardMascotText.text = vm.mascotText
        } else {
            b.wizardAnimeBox.visibility = View.GONE
        }

        b.wizardTitle.text = vm.title
        b.wizardSubtitle.text = vm.subtitle
        b.wizardBodyContainer.removeAllViews()
        b.wizardScroll.scrollTo(0, 0)

        val ctx = activity
        when (wizardStep) {
            0 -> {
                // Schritt 1: Startwoche (KW + Jahr)
                val years = ((draft.kwYear - 1)..(draft.kwYear + 3)).toList()
                b.wizardBodyContainer.addView(makeFieldLabel(vm.kwLabel))
                val kwSpinner = Spinner(ctx).apply {
                    adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, vm.kwOptions)
                    setSelection((draft.kwNum.toInt() - 1).coerceIn(0, (vm.kwOptions.size - 1).coerceAtLeast(0)))
                }
                b.wizardBodyContainer.addView(kwSpinner)

                b.wizardBodyContainer.addView(makeFieldLabel(vm.yearLabel))
                val yearSpinner = Spinner(ctx).apply {
                    adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, years.map { it.toString() })
                    setSelection(years.indexOf(draft.kwYear).coerceAtLeast(0))
                }
                b.wizardBodyContainer.addView(yearSpinner)

                val infoTv = TextView(ctx).apply {
                    text = vm.kwRangeInfo
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, UiStyles.dp(ctx, 12), 0, UiStyles.dp(ctx, 4))
                    setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                }
                b.wizardBodyContainer.addView(infoTv)
                b.wizardBodyContainer.addView(TextView(ctx).apply {
                    text = vm.currentWeekHint
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                })

                var ready = false
                kwSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        if (!ready) return
                        draft = draft.copy(kwNum = (pos + 1).toUByte())
                        wizardDraft = draft
                        infoTv.text = eng.getWizardView(draft, 0u, nowMs(), tzId()).kwRangeInfo
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
                yearSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        if (!ready) return
                        val newYear = years[pos]
                        val maxKw = eng.getIsoWeeksInYear(newYear)
                        draft = draft.copy(kwYear = newYear, kwNum = draft.kwNum.coerceAtMost(maxKw))
                        wizardDraft = draft
                        bindWizardStep()
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
                b.wizardBodyContainer.post { ready = true }
            }

            1 -> {
                // Schritt 2: Schnellstart-Vorlagen + Wochenraster
                b.wizardBodyContainer.addView(makeFieldLabel(vm.quickstartHeading))
                for (tpl in vm.templates) {
                    val card = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundResource(if (tpl.isActive) R.drawable.bg_chip_active else R.drawable.bg_card)
                        setPadding(UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = UiStyles.dp(ctx, 6) }
                        addView(TextView(ctx).apply {
                            text = tpl.title
                            textSize = 14f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                        })
                        addView(TextView(ctx).apply {
                            text = tpl.description
                            textSize = 12f
                            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                        })
                        setOnClickListener {
                            wizardDraft = eng.applyWizardTemplate(draft, tpl.id)
                            bindWizardStep()
                        }
                    }
                    b.wizardBodyContainer.addView(card)
                }

                b.wizardBodyContainer.addView(makeFieldLabel(vm.customizeHeading))
                val weeksRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiStyles.dp(ctx, 6), 0, UiStyles.dp(ctx, 6))
                }
                weeksRow.addView(TextView(ctx).apply {
                    text = vm.weeksLabel
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                weeksRow.addView(makeChipButton("−", false).apply {
                    setOnClickListener {
                        if (draft.weeksCount > 1u) {
                            val newW = (draft.weeksCount.toInt() - 1)
                            val resized = MutableList(newW * 7) { i -> draft.pattern.getOrElse(i) { ShiftType.EMPTY } }
                            wizardDraft = draft.copy(weeksCount = newW.toUByte(), pattern = resized, activeTemplate = null)
                            bindWizardStep()
                        }
                    }
                })
                weeksRow.addView(TextView(ctx).apply {
                    text = draft.weeksCount.toString()
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(UiStyles.dp(ctx, 36), LinearLayout.LayoutParams.WRAP_CONTENT)
                })
                weeksRow.addView(makeChipButton("+", false).apply {
                    setOnClickListener {
                        if (draft.weeksCount < 10u) {
                            val newW = (draft.weeksCount.toInt() + 1)
                            val resized = MutableList(newW * 7) { i -> draft.pattern.getOrElse(i) { ShiftType.EMPTY } }
                            wizardDraft = draft.copy(weeksCount = newW.toUByte(), pattern = resized, activeTemplate = null)
                            bindWizardStep()
                        }
                    }
                })
                b.wizardBodyContainer.addView(weeksRow)

                val gridBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                RhythmGridRenderer.render(
                    container = gridBox,
                    weeksCount = draft.weeksCount.toInt(),
                    initialPattern = draft.pattern,
                    weekdayHeaders = vm.weekdayHeaders,
                    shiftLabels = vm.shiftLabels,
                    weekPrefixProvider = { w -> "W$w" },
                    brushProvider = { null },
                    onPatternCommitted = { updated ->
                        draft = draft.copy(pattern = updated, activeTemplate = null)
                        wizardDraft = draft
                    }
                )
                b.wizardBodyContainer.addView(gridBox)
                b.wizardBodyContainer.addView(TextView(ctx).apply {
                    text = vm.cycleHint
                    textSize = 12f
                    setPadding(0, UiStyles.dp(ctx, 8), 0, 0)
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                })
            }

            2 -> {
                // Schritt 3: Weckzeiten für alle Schichten im Muster
                if (vm.shiftTimeRows.isEmpty()) {
                    b.wizardBodyContainer.addView(TextView(ctx).apply {
                        text = vm.emptyPatternHint
                        textSize = 14f
                        setBackgroundResource(R.drawable.bg_card)
                        setPadding(UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 14))
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                    })
                } else {
                    for (row in vm.shiftTimeRows) {
                        val idx = when (row.shift) {
                            ShiftType.FREE -> 0
                            ShiftType.EARLY -> 1
                            ShiftType.LATE -> 2
                            ShiftType.NIGHT -> 3
                            ShiftType.EMPTY -> continue
                        }
                        val line = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setBackgroundResource(R.drawable.bg_card)
                            setPadding(UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = UiStyles.dp(ctx, 8) }
                        }
                        line.addView(TextView(ctx).apply {
                            text = row.label
                            textSize = 15f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        val timeBtn = makeChipButton(
                            String.format(Locale.ROOT, "%02d:%02d", row.time.hour.toInt(), row.time.minute.toInt()),
                            false
                        ).apply {
                            setOnClickListener {
                                val currentT = wizardDraft?.shiftTimes?.getOrElse(idx) { row.time } ?: row.time
                                openTimePickerSheet(row.label, currentT) { chosen ->
                                    val curD = wizardDraft ?: return@openTimePickerSheet
                                    val times = curD.shiftTimes.toMutableList()
                                    times[idx] = chosen
                                    wizardDraft = curD.copy(shiftTimes = times)
                                    bindWizardStep()
                                }
                            }
                        }
                        line.addView(timeBtn)
                        line.addView(Switch(ctx).apply {
                            isChecked = row.autoEnabled
                            contentDescription = row.autoLabel
                            setOnCheckedChangeListener { _, on ->
                                val curD = wizardDraft ?: return@setOnCheckedChangeListener
                                val autos = curD.shiftAuto.toMutableList()
                                autos[idx] = on
                                wizardDraft = curD.copy(shiftAuto = autos)
                            }
                        })
                        b.wizardBodyContainer.addView(line)
                    }
                    b.wizardBodyContainer.addView(TextView(ctx).apply {
                        text = vm.autoHint
                        textSize = 12f
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                    })
                }
            }

            3 -> {
                // Schritt 4: Land & Bundesland / Kanton
                val countries = listOf(Country.DE, Country.AT, Country.CH)
                b.wizardBodyContainer.addView(makeFieldLabel(vm.countryLabel))
                val cSpinner = Spinner(ctx).apply {
                    adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, vm.countryOptions.map { it.label })
                    setSelection(countries.indexOf(draft.country).coerceAtLeast(0))
                }
                b.wizardBodyContainer.addView(cSpinner)

                b.wizardBodyContainer.addView(makeFieldLabel(vm.regionLabel))
                val rSpinner = Spinner(ctx).apply {
                    adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, vm.regionOptions.map { it.label })
                    setSelection(vm.regionOptions.indexOfFirst { it.code == draft.regionCode }.coerceAtLeast(0))
                }
                b.wizardBodyContainer.addView(rSpinner)

                vm.countryHint?.let { hint ->
                    b.wizardBodyContainer.addView(TextView(ctx).apply {
                        text = hint
                        textSize = 12f
                        setPadding(0, UiStyles.dp(ctx, 8), 0, 0)
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                    })
                }
                b.wizardBodyContainer.addView(TextView(ctx).apply {
                    text = vm.applyHint
                    textSize = 12f
                    setPadding(0, UiStyles.dp(ctx, 10), 0, 0)
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                })

                var ready = false
                cSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        if (!ready) return
                        val chosenCountry = countries[pos]
                        if (chosenCountry != draft.country) {
                            val defReg = when (chosenCountry) {
                                Country.DE -> "NW"
                                Country.AT -> "W"
                                Country.CH -> "ZH"
                            }
                            wizardDraft = draft.copy(country = chosenCountry, regionCode = defReg)
                            bindWizardStep()
                        }
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
                rSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        if (!ready) return
                        val code = vm.regionOptions.getOrNull(pos)?.code ?: return
                        wizardDraft = draft.copy(regionCode = code)
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
                b.wizardBodyContainer.post { ready = true }
            }

            else -> {
                // Abschluss-Zusammenfassung
                b.wizardBodyContainer.addView(TextView(ctx).apply {
                    text = vm.summaryHeadline
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 12))
                    setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                })

                // Kritische Berechtigungen (z. B. Benachrichtigungen / Vollbild-Wecker auf Android 14–16+)
                // direkt im Abschluss-Schritt sichtbar und per 1-Tap freischaltbar machen:
                val relReport = Reliability.evaluateReport(activity, eng)
                val critChecks = relReport.checks.filter { !it.isGood && it.level == Reliability.Level.CRIT }
                if (critChecks.isNotEmpty()) {
                    val warnBox = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundResource(R.drawable.bg_btn_danger)
                        setPadding(UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 12))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = UiStyles.dp(ctx, 10) }
                    }
                    warnBox.addView(TextView(ctx).apply {
                        text = "⚠️ ${relReport.summaryText}"
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_danger_container))
                    })
                    for (chk in critChecks) {
                        val row = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, UiStyles.dp(ctx, 8), 0, 0)
                        }
                        row.addView(TextView(ctx).apply {
                            text = chk.text
                            textSize = 12f
                            setTextColor(ContextCompat.getColor(ctx, R.color.on_danger_container))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        row.addView(makeChipButton(eng.translate("rel.open"), false).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                UiStyles.dp(ctx, 34)
                            ).apply { marginStart = UiStyles.dp(ctx, 8) }
                            setOnClickListener { activity.fixReliabilityCheck(chk) }
                        })
                        warnBox.addView(row)
                    }
                    b.wizardBodyContainer.addView(warnBox)
                }

                val sumBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 10), UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiStyles.dp(ctx, 10) }
                }
                for (row in vm.summaryRows) {
                    sumBox.addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, UiStyles.dp(ctx, 4), 0, UiStyles.dp(ctx, 4))
                        addView(TextView(ctx).apply {
                            text = row.code
                            textSize = 13f
                            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        addView(TextView(ctx).apply {
                            text = row.label
                            textSize = 13f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                        })
                    })
                }
                b.wizardBodyContainer.addView(sumBox)

                b.wizardBodyContainer.addView(TextView(ctx).apply {
                    text = UiStyles.fromSafeHtml(vm.summaryTipHtml)
                    textSize = 13f
                    setBackgroundResource(R.drawable.bg_chip)
                    setPadding(UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10))
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiStyles.dp(ctx, 10) }
                })

                val extBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_chip)
                    setPadding(UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiStyles.dp(ctx, 10) }
                    addView(TextView(ctx).apply {
                        text = UiStyles.fromSafeHtml(vm.summaryExtremeHtml)
                        textSize = 12f
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
                    })
                    addView(makeChipButton(vm.summaryExtremeBtn, false).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            UiStyles.dp(ctx, 36)
                        ).apply { topMargin = UiStyles.dp(ctx, 8) }
                        setOnClickListener { Reliability.open(activity, "battery_saver") }
                    })
                }
                b.wizardBodyContainer.addView(extBox)

                b.wizardBodyContainer.addView(TextView(ctx).apply {
                    text = vm.summaryLaterHint
                    textSize = 12f
                    setPadding(0, UiStyles.dp(ctx, 10), 0, 0)
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
                })
            }
        }
    }

    fun closeWizard(markSeen: Boolean) {
        val wasOpen = wizardBinding != null
        wizardBinding?.let { overlayHost.removeView(it.root) }
        wizardBinding = null
        wizardDraft = null
        updateHostVisibility()
        if (markSeen) {
            runCatching { engine().markWizardSeen() }
            onStateMutated()
            if (wasOpen) {
                activity.onWizardClosed()
            }
        }
    }

    // ========================================================================
    // 5. Open-Source-Lizenzen Vollbild-Overlay
    // ========================================================================

    fun openLicenses() {
        closeLicenses()
        val eng = engine()
        val b = OverlayLicensesBinding.inflate(LayoutInflater.from(activity), overlayHost, true)
        licensesBinding = b
        updateHostVisibility()

        UiStyles.applyTopBarInsets(b.licensesHeader)
        UiStyles.applyBottomBarInsets(b.licensesListContainer)
        ViewCompat.requestApplyInsets(b.root)

        b.licensesTitle.text = eng.translate("lic.title")
        b.btnCloseLicenses.text = eng.translate("common.close")
        b.btnCloseLicenses.setOnClickListener { closeLicenses() }

        val ctx = activity
        b.licensesListContainer.addView(TextView(ctx).apply {
            text = eng.translate("lic.intro")
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
            setPadding(0, 0, 0, UiStyles.dp(ctx, 12))
        })

        data class LicPart(val title: String, val holder: String, val licenseName: String, val assetPath: String)
        val entries = listOf(
            LicPart(
                "Schichtwecker 2.0",
                "© 2026 Codewes · ${eng.translate("lic.app_note")}",
                "PolyForm Noncommercial 1.0.0",
                "licenses/polyform-noncommercial-1.0.0.txt"
            ),
            LicPart(
                "AndroidX (Core, Activity, Lifecycle, RecyclerView)",
                "© The Android Open Source Project",
                "Apache License 2.0",
                "licenses/apache-2.0.txt"
            ),
            LicPart(
                "Kotlin Standard Library & kotlinx.coroutines",
                "© JetBrains s.r.o. and Kotlin contributors",
                "Apache License 2.0",
                "licenses/apache-2.0.txt"
            ),
            LicPart(
                "Java Native Access (JNA)",
                "© JNA Contributors",
                "Apache License 2.0",
                "licenses/apache-2.0.txt"
            ),
            LicPart(
                "Rust Core Crates (Mozilla UniFFI, chrono, chrono-tz, serde, serde_json, thiserror)",
                "© Mozilla Corporation & Rust Crate Authors",
                "Apache License 2.0 / MIT / MPL 2.0",
                "licenses/apache-2.0.txt"
            )
        )

        val showTxt = eng.translate("lic.show")
        val hideTxt = eng.translate("lic.hide")

        for (part in entries) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 12), UiStyles.dp(ctx, 14), UiStyles.dp(ctx, 12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiStyles.dp(ctx, 10) }
            }
            card.addView(TextView(ctx).apply {
                text = part.title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
            })
            card.addView(TextView(ctx).apply {
                text = part.holder
                textSize = 12f
                setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
            })
            card.addView(TextView(ctx).apply {
                text = part.licenseName
                textSize = 12f
                setPadding(0, UiStyles.dp(ctx, 2), 0, UiStyles.dp(ctx, 6))
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
            })
            val bodyTv = TextView(ctx).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                visibility = View.GONE
                setPadding(0, UiStyles.dp(ctx, 8), 0, 0)
                setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
            }
            val toggleBtn = makeChipButton(showTxt, false)
            toggleBtn.setOnClickListener {
                if (bodyTv.visibility == View.GONE) {
                    if (bodyTv.text.isNullOrEmpty()) {
                        bodyTv.text = runCatching {
                            ctx.assets.open(part.assetPath).bufferedReader().use { it.readText() }
                        }.getOrElse { eng.translate("lic.error") }
                    }
                    bodyTv.visibility = View.VISIBLE
                    toggleBtn.text = hideTxt
                } else {
                    bodyTv.visibility = View.GONE
                    toggleBtn.text = showTxt
                }
            }
            card.addView(toggleBtn)
            card.addView(bodyTv)
            b.licensesListContainer.addView(card)
        }
    }

    fun closeLicenses() {
        licensesBinding?.let { overlayHost.removeView(it.root) }
        licensesBinding = null
        updateHostVisibility()
    }

    // ========================================================================
    // Kleine View-Bausteine
    // ========================================================================

    private fun makeFieldLabel(textStr: String): TextView = TextView(activity).apply {
        text = textStr
        textSize = 12f
        setPadding(0, UiStyles.dp(activity, 10), 0, UiStyles.dp(activity, 4))
        setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
    }

    private fun makeChipButton(label: String, active: Boolean): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minWidth = 0
        minHeight = 0
        stateListAnimator = null
        setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
        setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
        setPadding(UiStyles.dp(activity, 12), UiStyles.dp(activity, 6), UiStyles.dp(activity, 12), UiStyles.dp(activity, 6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            UiStyles.dp(activity, 36)
        ).apply { marginEnd = UiStyles.dp(activity, 6) }
    }
}
