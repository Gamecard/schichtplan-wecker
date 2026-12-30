package de.schichtwecker.app

/**
 * Play-Store-Variante (`play`-Flavor):
 * Enthält keinerlei Selbst-Update- oder Netzwerk-Code (0 Berechtigungen, 100 % Google-Play-konform).
 * Updates erfolgen im Play Store ausschließlich über Google Play selbst.
 */
object AppUpdater {
    const val IS_SUPPORTED: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun onActivityResumed(activity: MainActivity) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun checkForUpdate(
        activity: MainActivity,
        manual: Boolean,
        onCheckingChanged: ((Boolean) -> Unit)? = null
    ) = Unit
}
