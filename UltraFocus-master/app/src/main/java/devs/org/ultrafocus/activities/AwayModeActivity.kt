package devs.org.ultrafocus.activities

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import devs.org.ultrafocus.utils.AwayModeManager

/** Away mode: phone paused except calls, SMS, WhatsApp, clock and your allowed apps. */
class AwayModeActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000L)
        }
    }

    private lateinit var txtBadge: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtDetail: TextView
    private lateinit var txtInfo: TextView
    private lateinit var btnStart: MaterialButton
    private lateinit var btnAllowed: MaterialButton
    private lateinit var btnEnd: MaterialButton

    private var essentialText = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        root.addView(label("Away Mode", 24f, bold = true))
        txtBadge = label("", 13f).also { root.addView(it) }
        txtStatus = label("", 20f, bold = true).also {
            it.setPadding(0, dp(20), 0, dp(4))
            root.addView(it)
        }
        txtDetail = label("", 15f).also { root.addView(it) }

        btnStart = button("Start Away mode") { chooseDuration() }.also { root.addView(it) }
        btnAllowed = button("Choose extra allowed apps") { chooseAllowedApps() }.also { root.addView(it) }
        btnEnd = button("End now (test build)") { confirmEnd() }.also { root.addView(it) }

        txtInfo = label("", 13f).also {
            it.setPadding(0, dp(20), 0, 0)
            root.addView(it)
        }
    }

    override fun onResume() {
        super.onResume()
        essentialText = buildInfoText()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    // ── Rendering ─────────────────────────────────────────────────────────

    private fun refresh() {
        val s = AwayModeManager.status(this)

        txtBadge.text = if (s.isTestBuild) {
            "TEST BUILD: short timers, End now always works"
        } else {
            "STRICT BUILD: no early exit, ends by itself (max ${fmt(s.timing.maxMs)})"
        }

        txtDetail.text = ""
        if (!s.isDeviceOwner) {
            txtStatus.text = "Not Device Owner yet"
            txtDetail.text = "Away mode needs UltraFocus to be the Device Owner."
        } else if (!s.active) {
            txtStatus.text = "Away mode is off"
            txtDetail.text = "Pick a timer and the phone is paused except calls, SMS, " +
                "WhatsApp, the clock and the apps you allow."
        } else {
            txtStatus.text = "Away for ${fmt(s.endAt - System.currentTimeMillis())}"
            val sb = StringBuilder("Paused ${s.pausedCount} apps.")
            if (s.failed.isNotEmpty()) {
                sb.append("\nCouldn't pause (protected by the system): ")
                sb.append(s.failed.joinToString(", "))
            }
            txtDetail.text = sb.toString()
        }

        txtInfo.text = essentialText

        btnStart.visibleIf(s.isDeviceOwner && !s.active)
        // In the strict build the allowlist is frozen while Away is on (no mid-session loophole).
        btnAllowed.visibleIf(s.isDeviceOwner && (!s.active || s.isTestBuild))
        btnEnd.visibleIf(s.active && s.canEndNow)
    }

    private fun buildInfoText(): String {
        val ess = AwayModeManager.essentialApps(this).joinToString(", ") { it.label }
        val extras = AwayModeManager.getExtraAllowed(this)
        val extraLabels = AwayModeManager.selectableApps(this)
            .filter { it.pkg in extras }
            .joinToString(", ") { it.label }
        return "Always allowed: " + (if (ess.isEmpty()) "(none found)" else ess) +
            "\nYour extras: " + (if (extraLabels.isEmpty()) "none" else extraLabels)
    }

    // ── Actions ───────────────────────────────────────────────────────────

    private fun chooseDuration() {
        val presets = AwayModeManager.timing(this).presetsMin
        val labels = presets.map { presetLabel(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("How long?")
            .setItems(labels) { _, which -> confirmStart(presets[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmStart(minutes: Int) {
        val s = AwayModeManager.status(this)
        val exit = if (s.canEndNow) "This is a test build, so End now will work."
        else "You will NOT be able to end it early."
        MaterialAlertDialogBuilder(this)
            .setTitle("Start Away mode for ${presetLabel(minutes)}?")
            .setMessage(
                "Every app except the always-allowed and your extra apps will be paused. " +
                    exit
            )
            .setPositiveButton("Start") { _, _ ->
                if (!AwayModeManager.start(this, minutes * 60_000L)) toast("Can't start right now")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseAllowedApps() {
        val apps = AwayModeManager.selectableApps(this)
        if (apps.isEmpty()) {
            toast("No other apps found")
            return
        }
        val current = AwayModeManager.getExtraAllowed(this)
        val checked = BooleanArray(apps.size) { apps[it].pkg in current }
        MaterialAlertDialogBuilder(this)
            .setTitle("Also allow during Away mode")
            .setMultiChoiceItems(apps.map { it.label }.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Save") { _, _ ->
                val chosen = apps.filterIndexed { i, _ -> checked[i] }.map { it.pkg }.toSet()
                // Keep previously saved extras that are no longer listed (e.g. uninstalled).
                val listed = apps.map { it.pkg }.toSet()
                AwayModeManager.setExtraAllowed(this, chosen + (current - listed))
                essentialText = buildInfoText()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmEnd() {
        MaterialAlertDialogBuilder(this)
            .setTitle("End Away mode now?")
            .setMessage("All paused apps come back immediately.")
            .setPositiveButton("End") { _, _ ->
                if (!AwayModeManager.endNow(this)) toast("Not allowed right now")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Small helpers ─────────────────────────────────────────────────────

    private fun presetLabel(min: Int): String = when {
        min < 60 -> "$min min"
        min % 60 == 0 -> "${min / 60} h"
        else -> "${min / 60} h ${min % 60} min"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, sizeSp: Float, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun button(text: String, onClick: () -> Unit) = MaterialButton(this).apply {
        this.text = text
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
        setOnClickListener { onClick() }
    }

    private fun MaterialButton.visibleIf(show: Boolean) {
        visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun fmt(ms: Long): String {
        val total = maxOf(ms, 0L) / 1000
        val d = total / 86_400
        val h = (total % 86_400) / 3_600
        val m = (total % 3_600) / 60
        val s = total % 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${s.toString().padStart(2, '0')}s"
            else -> "${s}s"
        }
    }
}
