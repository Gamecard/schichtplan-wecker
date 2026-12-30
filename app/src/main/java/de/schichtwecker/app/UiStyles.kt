package de.schichtwecker.app

import android.animation.ObjectAnimator
import android.content.Context
import android.text.Spanned
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.text.HtmlCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import de.schichtwecker.app.uniffi.ShiftType

/**
 * Gemeinsame, zustandslose Darstellungs- und Edge-to-Edge-WindowInsets-Helfer für alle XML-Views.
 */
object UiStyles {

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun fromSafeHtml(html: String): Spanned =
        HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT)

    fun mascotDrawableFor(face: String): Int = when (face) {
        "sleepy" -> R.drawable.mascot_sleepy
        "excited" -> R.drawable.mascot_excited
        "wink" -> R.drawable.mascot_wink
        "oops" -> R.drawable.mascot_oops
        else -> R.drawable.mascot_happy
    }

    /** Einmaliger kurzer Hüpfer des Maskottchens (keine Dauer-Animation -> 0 % Akkuverbrauch). */
    fun hopMascot(view: View) {
        ObjectAnimator.ofFloat(view, View.TRANSLATION_Y, 0f, -dp(view.context, 8).toFloat(), 0f).apply {
            duration = 280L
            start()
        }
    }

    /** Liefert `(hintergrundFarbe, textFarbe)` passend zum aktuellen Light/Dark-Theme. */
    fun shiftColors(context: Context, shift: ShiftType): Pair<Int, Int> {
        val (bgRes, fgRes) = when (shift) {
            ShiftType.FREE -> R.color.shift_free_bg to R.color.shift_free_fg
            ShiftType.EARLY -> R.color.shift_early_bg to R.color.shift_early_fg
            ShiftType.LATE -> R.color.shift_late_bg to R.color.shift_late_fg
            ShiftType.NIGHT -> R.color.shift_night_bg to R.color.shift_night_fg
            ShiftType.EMPTY -> R.color.shift_empty_bg to R.color.shift_empty_fg
        }
        return ContextCompat.getColor(context, bgRes) to ContextCompat.getColor(context, fgRes)
    }

    /**
     * Wendet Status-Bar- und Display-Cutout-Insets sicher auf eine obere Leiste an,
     * ohne das ursprüngliche XML-Padding bei erneuten Inset-Dispatches mehrfach aufzuaddieren.
     */
    fun applyTopBarInsets(view: View) {
        val baseLeft = view.paddingLeft
        val baseTop = view.paddingTop
        val baseRight = view.paddingRight
        val baseBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom
            )
            insets
        }
    }

    /**
     * Wendet Navigation-Bar- (und optional IME-/Tastatur-)Insets sicher auf eine untere Leiste
     * oder ein Bottom-Sheet an.
     */
    fun applyBottomBarInsets(view: View, includeIme: Boolean = false) {
        val baseLeft = view.paddingLeft
        val baseTop = view.paddingTop
        val baseRight = view.paddingRight
        val baseBottom = view.paddingBottom
        val mask = if (includeIme) {
            WindowInsetsCompat.Type.navigationBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
        } else {
            WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
        }
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(mask)
            v.setPadding(
                baseLeft + bars.left,
                baseTop,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    /**
     * Wendet alle System-Bar- und Display-Cutout-Insets (oben, unten, links, rechts) auf ein
     * Vollbild-Container-Layout an (z. B. `AlarmActivity` im Hoch- und Querformat).
     */
    fun applySystemBarsInsets(view: View) {
        val baseLeft = view.paddingLeft
        val baseTop = view.paddingTop
        val baseRight = view.paddingRight
        val baseBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }
}
