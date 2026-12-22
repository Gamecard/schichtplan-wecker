package de.schichtwecker.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import de.schichtwecker.app.databinding.ActivityMainBinding
import java.util.TimeZone

/**
 * Schlanke native XML-Haupt-Activity (Meilenstein 3 Grundgerüst; wird in Meilenstein 4
 * zur vollständigen 3-Tab-Oberfläche Plan / Wecker / Schichtplan ausgebaut).
 */
class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.d("SchichtplanAlarm", "POST_NOTIFICATIONS granted: $granted")
        checkFullScreenIntentPermission()
        refreshSummary()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Initialisiert CoreHolder (inkl. einmaliger v1.21-Migration) und synchronisiert den 1-Alarm-Wecker
        AlarmCoordinator.syncNextAlarm(this)
        requestNecessaryPermissions()

        binding.mainBtnTestAlarm.setOnClickListener {
            val engine = CoreHolder.get(this)
            val ok = AlarmCoordinator.scheduleTestAlarm(this)
            val msgKey = if (ok) "native.toast.testAlarm" else "native.toast.testAlarmFailed"
            Toast.makeText(this, engine.translate(msgKey), Toast.LENGTH_LONG).show()
        }

        refreshSummary()
    }

    override fun onResume() {
        super.onResume()
        AlarmCoordinator.syncNextAlarm(this)
        refreshSummary()
    }

    @SuppressLint("SetTextI18n")
    private fun refreshSummary() {
        val engine = CoreHolder.get(this)
        val summary = engine.getWidgetSummary(
            nowUtcMs = System.currentTimeMillis(),
            tzId = TimeZone.getDefault().id
        )

        binding.mainNextAlarm.text = summary.nextAlarmLine
        binding.mainTodaySummary.text = summary.todayLine
        binding.mainTomorrowSummary.text = summary.tomorrowLine
        binding.mainBtnTestAlarm.text = engine.translate("check.test_btn")

        val issue = Reliability.alarmPermissionIssue(this)
        if (issue.isNotEmpty()) {
            val warnKey = if (issue == "exact") "perm.exact" else "perm.fullscreen"
            binding.mainPermissionBanner.text = "⚠️ ${engine.translate(warnKey)}"
            binding.mainPermissionBanner.visibility = View.VISIBLE
            binding.mainPermissionBanner.setOnClickListener {
                ReliabilityTargets.fromPermissionIssue(issue)?.let { target ->
                    Reliability.open(this, target)
                }
            }
        } else {
            binding.mainPermissionBanner.visibility = View.GONE
        }
    }

    private fun requestNecessaryPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            checkFullScreenIntentPermission()
        }
    }

    private fun checkFullScreenIntentPermission() {
        if (!Reliability.canUseFullScreenIntent(this)) {
            val engine = CoreHolder.get(this)
            AlertDialog.Builder(this)
                .setTitle(engine.translate("native.fullscreen.title"))
                .setMessage(engine.translate("native.fullscreen.message"))
                .setPositiveButton(engine.translate("native.fullscreen.openSettings")) { _, _ ->
                    Reliability.open(this, "full_screen")
                }
                .setNegativeButton(engine.translate("native.fullscreen.later"), null)
                .show()
        }
    }
}
