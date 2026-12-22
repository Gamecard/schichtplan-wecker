package de.schichtwecker.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import de.schichtwecker.app.uniffi.ShiftType
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Baut das 7-Spalten-Wochenraster (bis zu 10 Wochen) auf und unterstützt exakt die Touch-Gesten aus v1.21:
 * - Kurzes Antippen: ohne Pinsel reihum (`Leer -> Frei -> Früh -> Spät -> Nacht`), mit Pinsel setzen/leeren.
 * - 350 ms Gedrückthalten + Ziehen: überträgt die Schicht des ersten Tages (bzw. den Pinsel) in jede Richtung.
 * - Mit aktivem Pinsel waagerecht Wischen: malt sofort ohne Scrollen; senkrecht Wischen scrollt die Seite.
 * - Während des Ziehens werden nur die Zellen im Speicher umgefärbt (0 Disk-I/O); erst beim Loslassen wird gespeichert.
 */
object RhythmGridRenderer {

    private const val HOLD_DELAY_MS = 350L

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    fun render(
        container: LinearLayout,
        weeksCount: Int,
        initialPattern: List<ShiftType>,
        weekdayHeaders: List<String>,
        shiftLabels: List<String>,
        weekPrefixProvider: (Int) -> String,
        brushProvider: () -> ShiftType?,
        onPatternCommitted: (List<ShiftType>) -> Unit
    ) {
        val ctx = container.context
        container.removeAllViews()

        val totalCells = weeksCount * 7
        val workingPattern = MutableList(totalCells) { idx ->
            initialPattern.getOrElse(idx) { ShiftType.EMPTY }
        }
        val cellViews = ArrayList<TextView>(totalCells)

        // Kopfzeile: Wochenspalte + Mo..So
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyles.dp(ctx, 4))
        }
        headerRow.addView(TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(UiStyles.dp(ctx, 46), LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        for (d in 0 until 7) {
            headerRow.addView(TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                gravity = Gravity.CENTER
                text = weekdayHeaders.getOrElse(d) { "" }
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
            })
        }
        container.addView(headerRow)

        fun styleCell(tv: TextView, dayIndex: Int, shift: ShiftType) {
            val dow = dayIndex % 7
            val label = when (shift) {
                ShiftType.EMPTY -> weekdayHeaders.getOrElse(dow) { "" }
                ShiftType.FREE -> shiftLabels.getOrElse(0) { "Frei" }
                ShiftType.EARLY -> shiftLabels.getOrElse(1) { "Früh" }
                ShiftType.LATE -> shiftLabels.getOrElse(2) { "Spät" }
                ShiftType.NIGHT -> shiftLabels.getOrElse(3) { "Nacht" }
            }
            val (bgColor, fgColor) = UiStyles.shiftColors(ctx, shift)
            tv.text = label
            tv.setTextColor(fgColor)
            tv.setTypeface(null, if (shift == ShiftType.EMPTY) Typeface.NORMAL else Typeface.BOLD)
            tv.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = UiStyles.dp(ctx, 8).toFloat()
                setColor(bgColor)
                setStroke(UiStyles.dp(ctx, 1), ContextCompat.getColor(ctx, R.color.outline_border))
            }
        }

        val cellMargin = UiStyles.dp(ctx, 2)
        val cellHeight = UiStyles.dp(ctx, 38)

        for (w in 0 until weeksCount) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, cellMargin, 0, cellMargin)
            }
            row.addView(TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(UiStyles.dp(ctx, 46), LinearLayout.LayoutParams.WRAP_CONTENT)
                text = weekPrefixProvider(w + 1)
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
            })
            for (d in 0 until 7) {
                val idx = w * 7 + d
                val cell = TextView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, cellHeight, 1f).apply {
                        setMargins(cellMargin, 0, cellMargin, 0)
                    }
                    gravity = Gravity.CENTER
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(UiStyles.dp(ctx, 2), 0, UiStyles.dp(ctx, 2), 0)
                }
                styleCell(cell, idx, workingPattern[idx])
                cellViews.add(cell)
                row.addView(cell)
            }
            container.addView(row)
        }

        // Touch-Koordinaten relativ zum `container` auf Zellen-Index abbilden
        fun hitTestCellIndex(localX: Float, localY: Float): Int? {
            val x = localX.toInt()
            val y = localY.toInt()
            for (i in 0 until cellViews.size) {
                val cell = cellViews[i]
                val row = cell.parent as? LinearLayout ?: continue
                val left = row.left + cell.left
                val top = row.top + cell.top
                val right = left + cell.width
                val bottom = top + cell.height
                if (x in left..right && y in top..bottom) {
                    return i
                }
            }
            return null
        }

        val handler = Handler(Looper.getMainLooper())
        val touchSlop = max(ViewConfiguration.get(ctx).scaledTouchSlop, UiStyles.dp(ctx, 8)).toFloat()
        val sampleStepPx = UiStyles.dp(ctx, 10).toFloat().coerceAtLeast(6f)

        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var startIdx: Int? = null
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var isDragging = false
        var isScrollingAborted = false
        var paintShift: ShiftType = ShiftType.EMPTY
        var paintedMultipleCells = false
        var dirtyDuringDrag = false

        fun applyPaintAt(idx: Int) {
            if (workingPattern[idx] != paintShift) {
                workingPattern[idx] = paintShift
                styleCell(cellViews[idx], idx, paintShift)
                dirtyDuringDrag = true
            }
        }

        fun paintSegment(x0: Float, y0: Float, x1: Float, y1: Float) {
            val dist = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
            val steps = max(1, (dist / sampleStepPx).toInt())
            for (s in 1..steps) {
                val t = s.toFloat() / steps.toFloat()
                val hit = hitTestCellIndex(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t) ?: continue
                if (hit != startIdx && !paintedMultipleCells) {
                    paintedMultipleCells = true
                    startIdx?.let { applyPaintAt(it) }
                }
                if (paintedMultipleCells) {
                    applyPaintAt(hit)
                }
            }
        }

        val holdRunnable = Runnable {
            val sIdx = startIdx ?: return@Runnable
            if (isScrollingAborted || activePointerId == MotionEvent.INVALID_POINTER_ID) return@Runnable
            isDragging = true
            paintShift = brushProvider() ?: workingPattern[sIdx]
            container.parent?.requestDisallowInterceptTouchEvent(true)
            container.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }

        fun cycleShift(s: ShiftType): ShiftType = when (s) {
            ShiftType.EMPTY -> ShiftType.FREE
            ShiftType.FREE -> ShiftType.EARLY
            ShiftType.EARLY -> ShiftType.LATE
            ShiftType.LATE -> ShiftType.NIGHT
            ShiftType.NIGHT -> ShiftType.EMPTY
        }

        fun resetGesture() {
            handler.removeCallbacks(holdRunnable)
            activePointerId = MotionEvent.INVALID_POINTER_ID
            startIdx = null
            isDragging = false
            isScrollingAborted = false
            paintedMultipleCells = false
            dirtyDuringDrag = false
        }

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val idx = hitTestCellIndex(event.x, event.y) ?: return@setOnTouchListener false
                    activePointerId = event.getPointerId(0)
                    startIdx = idx
                    downX = event.x
                    downY = event.y
                    lastX = event.x
                    lastY = event.y
                    isDragging = false
                    isScrollingAborted = false
                    paintedMultipleCells = false
                    dirtyDuringDrag = false
                    handler.postDelayed(holdRunnable, HOLD_DELAY_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val pIdx = event.findPointerIndex(activePointerId)
                    if (pIdx < 0) return@setOnTouchListener false
                    val x = event.getX(pIdx)
                    val y = event.getY(pIdx)
                    val dx = x - downX
                    val dy = y - downY

                    if (!isDragging && !isScrollingAborted && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        handler.removeCallbacks(holdRunnable)
                        val brush = brushProvider()
                        if (brush != null && abs(dx) > abs(dy)) {
                            // Waagerechtes Wischen mit aktivem Pinsel -> sofort malen ohne Scrollen
                            isDragging = true
                            paintShift = brush
                            container.parent?.requestDisallowInterceptTouchEvent(true)
                        } else {
                            // Senkrechtes Wischen oder Wischen ohne Halten -> Seite normal scrollen lassen
                            isScrollingAborted = true
                            container.parent?.requestDisallowInterceptTouchEvent(false)
                            return@setOnTouchListener false
                        }
                    }

                    if (isDragging) {
                        paintSegment(lastX, lastY, x, y)
                        lastX = x
                        lastY = y
                        return@setOnTouchListener true
                    }
                    false
                }

                MotionEvent.ACTION_UP -> {
                    val pIdx = event.findPointerIndex(activePointerId)
                    if (pIdx >= 0 && isDragging) {
                        paintSegment(lastX, lastY, event.getX(pIdx), event.getY(pIdx))
                    }
                    val sIdx = startIdx
                    val wasMultiDrag = isDragging && paintedMultipleCells
                    val wasAborted = isScrollingAborted
                    val hadDirty = dirtyDuringDrag
                    resetGesture()

                    if (wasMultiDrag) {
                        if (hadDirty) onPatternCommitted(workingPattern.toList())
                    } else if (!wasAborted && sIdx != null) {
                        // Einfaches Antippen (oder langes Halten auf derselben Zelle ohne Ziehen)
                        val brush = brushProvider()
                        val next = if (brush != null) {
                            if (workingPattern[sIdx] == brush) ShiftType.EMPTY else brush
                        } else {
                            cycleShift(workingPattern[sIdx])
                        }
                        workingPattern[sIdx] = next
                        styleCell(cellViews[sIdx], sIdx, next)
                        onPatternCommitted(workingPattern.toList())
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    val shouldCommit = isDragging && paintedMultipleCells && dirtyDuringDrag
                    resetGesture()
                    if (shouldCommit) onPatternCommitted(workingPattern.toList())
                    true
                }

                else -> false
            }
        }
    }
}
