package devs.org.ultrafocus.activities

import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import devs.org.ultrafocus.utils.InstallGuardManager
import devs.org.ultrafocus.utils.InstallGuardManager.Phase

/** Control screen for the timed install lock. Built in code, so no layout XML. */
class InstallGuardActivity : AppCompatActivity() {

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
    private lateinit var txtHelp: TextView
    private lateinit var btnEnable: MaterialButton
    private lateinit var btnRequest: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnCloseWindow: MaterialButton
    private lateinit var btnDisable: MaterialButton
    private lateinit var btnRelease: MaterialButton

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

        root.addView(label("Install Guard v" + packageManager.getPackageInfo(packageName, 0).versionName, 24f, bold = true))
        txtBadge = label("", 13f).also { root.addView(it) }
        txtStatus = label("", 20f, bold = true).also {
            it.setPadding(0, dp(20), 0, dp(4))
            root.addView(it)
        }
        txtDetail = label("", 15f).also { root.addView(it) }
        txtHelp = label("", 13f).also {
            it.setPadding(0, dp(12), 0, dp(4))
            it.setTextIsSelectable(true)
            root.addView(it)
        }

        btnEnable = button("Turn on Install Guard") { confirmEnable() }.also { root.addView(it) }
        btnRequest = button("Request install window") { requestWindow() }.also { root.addView(it) }
        btnCancel = button("Cancel request") { cancelRequest() }.also { root.addView(it) }
        btnCloseWindow = button("Lock again now") { closeWindow() }.also { root.addView(it) }
        btnDisable = button("Turn off Install Guard") { confirmDisable() }.also { root.addView(it) }
        btnRelease = button("Release Device Owner") { confirmRelease() }.also { root.addView(it) }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    // ── Rendering ─────────────────────────────────────────────────────────

    private fun refresh() {
        val s = InstallGuardManager.snapshot(this)
        val t = s.timing

        txtBadge.text = if (s.isTestBuild) {
            "TEST BUILD: timers are in minutes, escape buttons are always on"
        } else {
            "STRICT BUILD: real timers, escapes only during an open window"
        }

        txtHelp.text = ""
        txtDetail.text = ""

        if (!s.isDeviceOwner) {
            txtStatus.text = "Not Device Owner yet"
            txtDetail.text = "Install Guard needs UltraFocus to be the Device Owner. " +
                "Remove every account from the phone first, then run this from your laptop:"
            txtHelp.text = "adb shell dpm set-device-owner devs.org.ultrafocus/.services.DeviceAdmin"
        } else {
            when (s.phase) {
                Phase.OFF -> {
                    txtStatus.text = "Guard is off"
                    txtDetail.text = "Device Owner is active. Turning the guard on blocks all app " +
                        "installs until you request a window and wait ${fmt(t.cooldownMs)}."
                }
                Phase.LOCKED -> {
                    txtStatus.text = "Installs blocked"
                    txtDetail.text = "Request a window and it opens after ${fmt(t.cooldownMs)}, " +
                        "then stays open for ${fmt(t.windowMs)}.\n" +
                        "Failsafe: a window opens by itself in ${fmt(s.failsafeAt - now())} " +
                        "if you never ask for one."
                }
                Phase.COOLDOWN -> {
                    txtStatus.text = "Window opens in ${fmt(s.openAt - now())}"
                    txtDetail.text = "Installs are still blocked. It then stays open for ${fmt(t.windowMs)}."
                }
                Phase.WINDOW_OPEN -> {
                    txtStatus.text = "Installs allowed for ${fmt(s.closeAt - now())}"
                    txtDetail.text = "After this it locks again and does NOT start another cooldown " +
                        "by itself."
                }
            }
        }

        val on = s.isDeviceOwner && s.phase != Phase.OFF
        btnEnable.visibleIf(s.isDeviceOwner && s.phase == Phase.OFF)
        btnRequest.visibleIf(s.phase == Phase.LOCKED)
        btnCancel.visibleIf(s.phase == Phase.COOLDOWN)
        btnCloseWindow.visibleIf(s.phase == Phase.WINDOW_OPEN)
        btnDisable.visibleIf(on && s.canDisable)
        btnRelease.visibleIf(s.isDeviceOwner && s.canDisable)
    }

    // ── Actions ───────────────────────────────────────────────────────────

    private fun confirmEnable() {
        val t = InstallGuardManager.timing(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("Turn on Install Guard?")
            .setMessage(
                "All app installs and updates through installers will be blocked right now. " +
                    "To install something you'll request a window, wait ${fmt(t.cooldownMs)}, " +
                    "and then have ${fmt(t.windowMs)} to install."
            )
            .setPositiveButton("Turn on") { _, _ ->
                if (!InstallGuardManager.enable(this)) toast("Not Device Owner")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestWindow() {
        if (!InstallGuardManager.requestWindow(this)) toast("Can't request right now")
        refresh()
    }

    private fun cancelRequest() {
        InstallGuardManager.cancelRequest(this)
        refresh()
    }

    private fun closeWindow() {
        InstallGuardManager.closeWindowNow(this)
        refresh()
    }

    private fun confirmDisable() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Turn off Install Guard?")
            .setMessage("Installs will be allowed again immediately.")
            .setPositiveButton("Turn off") { _, _ ->
                if (!InstallGuardManager.disable(this)) toast("Not allowed right now")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmRelease() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Release Device Owner?")
            .setMessage(
                "UltraFocus stops being Device Owner and every restriction it set is removed. " +
                    "You'd need adb to make it Device Owner again."
            )
            .setPositiveButton("Release") { _, _ ->
                if (InstallGuardManager.releaseDeviceOwner(this)) toast("Device Owner released")
                else toast("Not allowed right now")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Small helpers ─────────────────────────────────────────────────────

    private fun now() = System.currentTimeMillis()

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
        visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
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
