package de.schichtwecker.app

import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import de.schichtwecker.app.uniffi.GithubUpdateInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * Direkter GitHub-Release-Updater für die `github`-Build-Variante (`Gamecard/schichtplan-wecker`).
 *
 * - 0 externe Bibliotheken (`HttpsURLConnection` + `MessageDigest("SHA-256")` + `FileProvider`).
 * - Kein Hintergrunddienst (0 MB Standby-RAM): prüft nur auf Knopfdruck oder max. 1× alle 24 h beim Öffnen.
 * - Die Versionsauswertung, Domain-Prüfung und SHA-256-Digest-Extraktion liegen im Rust-Core.
 */
object AppUpdater {
    const val IS_SUPPORTED: Boolean = true

    private const val TAG = "SchichtplanUpdater"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/Gamecard/schichtplan-wecker/releases/latest"
    private const val MAX_API_JSON_BYTES = 512 * 1024
    private const val MAX_APK_BYTES = 100L * 1024L * 1024L

    private var checkInFlight: Boolean = false
    private var downloadJob: Job? = null
    private var autoCheckedThisProcess: Boolean = false
    private var cacheCleanedThisProcess: Boolean = false
    private var pendingApkForInstallPermission: File? = null

    fun onActivityResumed(activity: MainActivity) {
        // 1. Falls der Nutzer gerade „Unbekannte Apps installieren“ erlaubt hat -> Installation direkt fortsetzen
        val pendingFile = pendingApkForInstallPermission
        if (pendingFile != null) {
            if (pendingFile.isFile && activity.packageManager.canRequestPackageInstalls()) {
                pendingApkForInstallPermission = null
                launchApkInstaller(activity, pendingFile)
                return
            } else if (!pendingFile.isFile) {
                pendingApkForInstallPermission = null
            }
        }

        // 2. Alte heruntergeladene APKs im Cache einmal pro Prozessstart wegräumen
        if (!cacheCleanedThisProcess && downloadJob?.isActive != true && pendingApkForInstallPermission == null) {
            cacheCleanedThisProcess = true
            activity.lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    File(activity.cacheDir, "updates").listFiles()?.forEach { it.delete() }
                }
            }
        }

        // 3. Optionaler Auto-Check beim Öffnen (max. 1× pro 24 Stunden, nicht während des Einrichtungs-Wizards)
        if (autoCheckedThisProcess || checkInFlight || activity.isWizardCurrentlyOpen()) return
        val engine = CoreHolder.get(activity)
        val nowMs = System.currentTimeMillis()
        if (!engine.shouldAutoCheckUpdates(nowMs)) return

        autoCheckedThisProcess = true
        checkForUpdate(activity, manual = false, onCheckingChanged = null)
    }

    fun checkForUpdate(
        activity: MainActivity,
        manual: Boolean,
        onCheckingChanged: ((Boolean) -> Unit)? = null
    ) {
        if (checkInFlight) return
        checkInFlight = true
        onCheckingChanged?.invoke(true)

        val engine = CoreHolder.get(activity)
        val currentVersion = activity.installedVersionName()

        activity.lifecycleScope.launch {
            try {
                val releaseJson = withContext(Dispatchers.IO) {
                    fetchLatestReleaseJson(currentVersion)
                }
                val nowMs = System.currentTimeMillis()
                runCatching { engine.recordUpdateCheck(nowMs) }

                val updateInfo = engine.evaluateGithubRelease(currentVersion, releaseJson)
                if (activity.isFinishing || activity.isDestroyed) return@launch

                if (updateInfo != null) {
                    showUpdateAvailableDialog(activity, updateInfo, currentVersion)
                } else if (manual) {
                    val msg = engine.translate("update.up_to_date")
                        .replace("{version}", currentVersion)
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "GitHub-Update-Prüfung fehlgeschlagen", e)
                if (manual && !activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(
                        activity,
                        engine.translate("update.check_failed"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                checkInFlight = false
                if (!activity.isFinishing && !activity.isDestroyed) {
                    onCheckingChanged?.invoke(false)
                }
            }
        }
    }

    private fun fetchLatestReleaseJson(currentVersion: String): String {
        val conn = (java.net.URL(LATEST_RELEASE_API).openConnection() as HttpsURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Schichtwecker-Android/$currentVersion")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("GitHub API HTTP $code")
            }
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Unsicheres Protokoll bei Redirect: ${conn.url.protocol}")
            }
            return conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_API_JSON_BYTES) {
                        throw IOException("GitHub-API-Antwort überschreitet 512 KB")
                    }
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun showUpdateAvailableDialog(
        activity: MainActivity,
        info: GithubUpdateInfo,
        currentVersion: String
    ) {
        val eng = CoreHolder.get(activity)
        val sizeStr = formatBytes(info.assetSizeBytes.toLong())
        val title = eng.translate("update.available_title")
            .replace("{version}", info.versionName)
        val header = eng.translate("update.available_body")
            .replace("{version}", info.versionName)
            .replace("{size}", sizeStr)
            .replace("{current}", currentVersion)

        val fullMessage = if (info.releaseNotes.isNotBlank()) {
            "$header\n\n${eng.translate("update.notes_heading")}\n${info.releaseNotes}"
        } else {
            header
        }

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(fullMessage)
            .setPositiveButton(eng.translate("update.install_now")) { _, _ ->
                startDownloadAndInstall(activity, info, currentVersion)
            }
            .setNegativeButton(eng.translate("update.later"), null)
            .show()
    }

    private fun startDownloadAndInstall(
        activity: MainActivity,
        info: GithubUpdateInfo,
        currentVersion: String
    ) {
        if (downloadJob?.isActive == true) return
        val eng = CoreHolder.get(activity)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padH = UiStyles.dp(activity, 22)
            val padV = UiStyles.dp(activity, 14)
            setPadding(padH, padV, padH, padV)
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = info.assetSizeBytes == 0uL
        }
        val statusView = TextView(activity).apply {
            textSize = 13f
            setPadding(0, UiStyles.dp(activity, 8), 0, 0)
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            text = if (info.assetSizeBytes > 0uL) {
                eng.translate("update.downloading_progress")
                    .replace("{done}", formatBytes(0L))
                    .replace("{total}", formatBytes(info.assetSizeBytes.toLong()))
            } else {
                ""
            }
        }
        container.addView(progressBar)
        container.addView(statusView)

        val progressDialog = AlertDialog.Builder(activity)
            .setTitle(eng.translate("update.downloading_title"))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(eng.translate("common.cancel")) { _, _ ->
                downloadJob?.cancel()
            }
            .create()
        progressDialog.show()

        downloadJob = activity.lifecycleScope.launch {
            var verifiedApk: File? = null
            try {
                verifiedApk = withContext(Dispatchers.IO) {
                    val dir = File(activity.cacheDir, "updates").apply {
                        mkdirs()
                        listFiles()?.forEach { it.delete() }
                    }
                    val partFile = File(dir, "download.apk.part")
                    val safeName = info.assetName
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .takeIf { it.endsWith(".apk", ignoreCase = true) }
                        ?: "Schichtwecker-${info.versionName}.apk"
                    val finalFile = File(dir, safeName)

                    val conn = (java.net.URL(info.downloadUrl).openConnection() as HttpsURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        instanceFollowRedirects = true
                        setRequestProperty("Accept", "application/octet-stream")
                        setRequestProperty("User-Agent", "Schichtwecker-Android/$currentVersion")
                    }
                    try {
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            throw IOException("APK-Download HTTP $code")
                        }
                        if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                            throw IOException("Unsicheres Protokoll beim APK-Redirect: ${conn.url.protocol}")
                        }
                        val expectedTotal = conn.contentLengthLong
                            .takeIf { it > 0L }
                            ?: info.assetSizeBytes.toLong()

                        val digest = MessageDigest.getInstance("SHA-256")
                        var downloaded = 0L
                        var lastUiUpdateMs = 0L

                        conn.inputStream.use { input ->
                            FileOutputStream(partFile).use { output ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    downloaded += n
                                    if (downloaded > MAX_APK_BYTES) {
                                        throw IOException("APK überschreitet Größenlimit (100 MB)")
                                    }
                                    digest.update(buf, 0, n)
                                    output.write(buf, 0, n)

                                    val now = System.currentTimeMillis()
                                    if (now - lastUiUpdateMs >= 100L) {
                                        lastUiUpdateMs = now
                                        val snapDone = downloaded
                                        withContext(Dispatchers.Main) {
                                            if (progressDialog.isShowing) {
                                                if (expectedTotal > 0L) {
                                                    progressBar.isIndeterminate = false
                                                    progressBar.progress =
                                                        ((snapDone * 100L) / expectedTotal).toInt().coerceIn(0, 100)
                                                    statusView.text = eng.translate("update.downloading_progress")
                                                        .replace("{done}", formatBytes(snapDone))
                                                        .replace("{total}", formatBytes(expectedTotal))
                                                } else {
                                                    progressBar.isIndeterminate = true
                                                    statusView.text = formatBytes(snapDone)
                                                }
                                            }
                                        }
                                    }
                                }
                                output.fd.sync()
                            }
                        }

                        withContext(Dispatchers.Main) {
                            if (progressDialog.isShowing) {
                                progressBar.isIndeterminate = true
                                statusView.text = eng.translate("update.verifying")
                            }
                        }

                        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                        val expectedSha = info.sha256Hex?.lowercase(Locale.ROOT)
                        if (expectedSha != null && actualSha != expectedSha) {
                            partFile.delete()
                            throw ChecksumMismatchException(
                                "Erwartet: $expectedSha, erhalten: $actualSha"
                            )
                        }

                        if (finalFile.exists()) finalFile.delete()
                        if (!partFile.renameTo(finalFile)) {
                            partFile.copyTo(finalFile, overwrite = true)
                            partFile.delete()
                        }
                        finalFile
                    } catch (t: Throwable) {
                        partFile.delete()
                        throw t
                    } finally {
                        conn.disconnect()
                    }
                }

                if (progressDialog.isShowing) progressDialog.dismiss()
                if (activity.isFinishing || activity.isDestroyed) return@launch
                requestOrLaunchInstall(activity, verifiedApk)
            } catch (ce: CancellationException) {
                runCatching { if (progressDialog.isShowing) progressDialog.dismiss() }
                throw ce
            } catch (cme: ChecksumMismatchException) {
                Log.e(TAG, "SHA-256-Prüfsumme ungültig: ${cme.message}")
                runCatching { if (progressDialog.isShowing) progressDialog.dismiss() }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    AlertDialog.Builder(activity)
                        .setMessage(eng.translate("update.checksum_failed"))
                        .setPositiveButton(eng.translate("common.ok"), null)
                        .show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "APK-Download fehlgeschlagen", e)
                runCatching { if (progressDialog.isShowing) progressDialog.dismiss() }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(
                        activity,
                        eng.translate("update.download_failed"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun requestOrLaunchInstall(activity: MainActivity, apkFile: File) {
        val eng = CoreHolder.get(activity)
        if (!activity.packageManager.canRequestPackageInstalls()) {
            pendingApkForInstallPermission = apkFile
            AlertDialog.Builder(activity)
                .setTitle(eng.translate("update.install_perm_title"))
                .setMessage(eng.translate("update.install_perm_msg"))
                .setPositiveButton(eng.translate("rel.open")) { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${activity.packageName}".toUri()
                    )
                    runCatching { activity.startActivity(intent) }.onFailure {
                        pendingApkForInstallPermission = null
                        Toast.makeText(
                            activity,
                            eng.translate("update.install_failed"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton(eng.translate("common.cancel")) { _, _ ->
                    pendingApkForInstallPermission = null
                }
                .show()
            return
        }
        launchApkInstaller(activity, apkFile)
    }

    private fun launchApkInstaller(activity: MainActivity, apkFile: File) {
        val eng = CoreHolder.get(activity)
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.apkprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Paket-Installer konnte nicht gestartet werden", e)
            Toast.makeText(
                activity,
                eng.translate("update.install_failed"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 KB"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.getDefault(), "%.1f MB", mb)
        } else {
            String.format(Locale.getDefault(), "%d KB", (bytes / 1024L).coerceAtLeast(1L))
        }
    }

    private class ChecksumMismatchException(msg: String) : IOException(msg)
}
