package devs.org.ultrafocus.activities

import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.provider.Settings
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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
import devs.org.ultrafocus.utils.AwaySchedule
import devs.org.ultrafocus.utils.AwayScheduleMath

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
    private lateinit var txtStats: TextView
    private lateinit var btnStart: MaterialButton
    private lateinit var btnExit: MaterialButton
    private lateinit var btnCancelExit: MaterialButton
    private lateinit var btnSchedules: MaterialButton
    private lateinit var btnAllowed: MaterialButton
    private lateinit var btnEnd: MaterialButton
    private lateinit var btnDiag: MaterialButton

    // Mon..Sun, with Calendar day-of-week numbers (Sun=1 ... Sat=7).
    private val dayNames = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val dayDows = intArrayOf(2, 3, 4, 5, 6, 7, 1)

    private var essentialText = ""
    private var heartbeatOn = true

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
        txtStats = label("", 14f).also {
            it.setPadding(0, dp(12), 0, 0)
            root.addView(it)
        }

        btnStart = button("Start Away mode") { chooseDuration() }.also { root.addView(it) }
        btnExit = button("Emergency exit") { confirmExit() }.also { root.addView(it) }
        btnCancelExit = button("Cancel emergency exit") {
            AwayModeManager.cancelEmergencyExit(this)
            refresh()
        }.also { root.addView(it) }
        btnEnd = button("End now (test build)") { confirmEnd() }.also { root.addView(it) }
        btnSchedules = button("Schedules") { showSchedules() }.also { root.addView(it) }
        btnAllowed = button("Choose extra allowed apps") { chooseAllowedApps() }.also { root.addView(it) }
        btnDiag = button("Diagnostics") { showDiagnostics() }.also { root.addView(it) }

        txtInfo = label("", 13f).also {
            it.setPadding(0, dp(20), 0, 0)
            root.addView(it)
        }
    }

    override fun onResume() {
        super.onResume()
        essentialText = buildInfoText()
        heartbeatOn = isAccessibilityOn()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    // ── Rendering ─────────────────────────────────────────────────────────

    private fun refresh() {
        val s = AwayModeManager.status(this)
        val now = System.currentTimeMillis()

        txtBadge.text = if (s.isTestBuild) {
            "TEST BUILD: short timers, End now always works"
        } else {
            "STRICT BUILD: no instant exit, ends by itself (max ${fmt(s.timing.maxMs)})"
        }

        txtDetail.text = ""
        if (!s.isDeviceOwner) {
            txtStatus.text = "Not Device Owner yet"
            txtDetail.text = "Away mode needs UltraFocus to be the Device Owner."
        } else if (!s.active) {
            txtStatus.text = "Away mode is off"
            txtDetail.text = "Pick a timer and the phone is paused except calls, SMS, " +
                "WhatsApp, the clock and the apps you allow."
            if (!heartbeatOn && AwayModeManager.getSchedules(this).isNotEmpty()) {
                txtDetail.text = txtDetail.text.toString() +
                    "\n\nWarning: turn ON the UltraFocus accessibility service. It keeps " +
                    "schedules reliable; without it they can start late or not at all."
            }
        } else {
            txtStatus.text = "Away for ${fmt(s.endAt - now)}"
            val sb = StringBuilder()
            if (s.source == "schedule") sb.append("Started by a schedule.\n")
            sb.append("Paused ${s.pausedCount} apps.")
            if (s.exitAt > 0L) sb.append("\nEmergency exit: ending in ${fmt(s.exitAt - now)}.")
            if (s.failed.isNotEmpty()) {
                sb.append("\nCouldn't pause (protected by the system): ")
                sb.append(s.failed.joinToString(", "))
            }
            txtDetail.text = sb.toString()
        }

        val st = AwayModeManager.stats(this)
        txtStats.text = "Today ${fmtMin(st.todayMin)}  |  Last 7 days ${fmtMin(st.weekMin)}  |  " +
            "Streak ${st.streakDays} day${if (st.streakDays == 1) "" else "s"}"
        txtInfo.text = essentialText

        val exitPending = s.active && s.exitAt > 0L
        btnExit.text = "Emergency exit (ends in ${fmt(s.exitWaitMs)}" +
            (if (s.exitsLeft >= 0) ", ${s.exitsLeft} left this week)" else ")")
        btnStart.visibleIf(s.isDeviceOwner && !s.active)
        btnExit.visibleIf(s.active && !exitPending)
        btnCancelExit.visibleIf(exitPending)
        btnEnd.visibleIf(s.active && s.canEndNow)
        btnSchedules.visibleIf(s.isDeviceOwner)
        // In the strict build the allowlist is frozen while Away is on (no mid-session loophole).
        btnAllowed.visibleIf(s.isDeviceOwner && (!s.active || s.isTestBuild))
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
        val labels = (presets.map { presetLabel(it) } + "Custom...").toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("How long?")
            .setItems(labels) { _, which ->
                if (which < presets.size) confirmStart(presets[which]) else customDuration()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun customDuration() {
        val t = AwayModeManager.timing(this)
        val minMin = (t.minMs / 60_000L).toInt()
        val maxMin = (t.maxMs / 60_000L).toInt()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "minutes ($minMin to $maxMin)"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Custom length")
            .setView(input)
            .setPositiveButton("Next") { _, _ ->
                val m = input.text.toString().trim().toIntOrNull()
                if (m == null || m < minMin || m > maxMin) toast("Enter $minMin to $maxMin minutes")
                else confirmStart(m)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmStart(minutes: Int) {
        val s = AwayModeManager.status(this)
        val exit = if (s.canEndNow) "This is a test build, so End now will work."
        else "There is no instant exit. An emergency exit waits ${fmt(s.exitWaitMs)}."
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

    private fun showDiagnostics() {
        val report = AwayModeManager.diagnose(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("Diagnostics")
            .setMessage(report)
            .setPositiveButton("Run check now") { _, _ ->
                AwayModeManager.forceScheduleCheck(this)
                refresh()
                showDiagnostics()
            }
            .setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("UltraFocus diagnostics", report))
                toast("Copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun confirmExit() {
        val s = AwayModeManager.status(this)
        if (s.exitsLeft == 0) {
            toast("No emergency exits left this week. Calls and SMS still work.")
            return
        }
        val limit = if (s.exitsLeft > 0) " You have ${s.exitsLeft} left this week." else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("Emergency exit?")
            .setMessage(
                "Away mode will end in ${fmt(s.exitWaitMs)}. You can cancel before then.$limit " +
                    "Is this a real emergency?"
            )
            .setPositiveButton("Start the countdown") { _, _ ->
                if (!AwayModeManager.requestEmergencyExit(this)) toast("Already counting down")
                refresh()
            }
            .setNegativeButton("Stay away", null)
            .show()
    }

    // ── Schedules ─────────────────────────────────────────────────────────

    private fun showSchedules() {
        val list = AwayModeManager.getSchedules(this)
        val labels = (list.map { scheduleLabel(it) } + "+ Add schedule").toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(if (list.isEmpty()) "No schedules yet" else "Schedules")
            .setItems(labels) { _, which ->
                if (which < list.size) scheduleOptions(list[which]) else addScheduleDays()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun scheduleOptions(sch: AwaySchedule) {
        if (!AwayModeManager.canEditSchedules(this)) {
            toast("Locked while Away mode is running")
            return
        }
        val test = AwayModeManager.canEndNow(this) // true only in the test build
        if (test) {
            val toggle = if (sch.enabled) "Turn off" else "Turn on"
            MaterialAlertDialogBuilder(this)
                .setTitle(scheduleLabel(sch))
                .setItems(arrayOf(toggle, "Delete")) { _, which ->
                    if (which == 0) AwayModeManager.setScheduleEnabled(this, sch.id, !sch.enabled)
                    else AwayModeManager.removeSchedule(this, sch.id)
                    showSchedules()
                }
                .setNegativeButton("Back") { _, _ -> showSchedules() }
                .show()
        } else if (sch.removeAt > 0L) {
            MaterialAlertDialogBuilder(this)
                .setTitle(scheduleLabel(sch))
                .setItems(arrayOf("Keep it (cancel deletion)")) { _, _ ->
                    AwayModeManager.cancelScheduleRemoval(this, sch.id)
                    showSchedules()
                }
                .setNegativeButton("Back") { _, _ -> showSchedules() }
                .show()
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle(scheduleLabel(sch))
                .setItems(arrayOf("Delete (takes 24 h to apply)")) { _, _ ->
                    AwayModeManager.removeSchedule(this, sch.id)
                    toast("It keeps running for 24 h, then is deleted")
                    showSchedules()
                }
                .setNegativeButton("Back") { _, _ -> showSchedules() }
                .show()
        }
    }

    private fun addScheduleDays() {
        if (!AwayModeManager.canEditSchedules(this)) {
            toast("Locked while Away mode is running")
            return
        }
        // Default: Mon to Fri.
        val checked = BooleanArray(7) { it < 5 }
        MaterialAlertDialogBuilder(this)
            .setTitle("Which days?")
            .setMultiChoiceItems(dayNames, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Next") { _, _ ->
                var mask = 0
                for (i in 0 until 7) if (checked[i]) mask = mask or (1 shl (dayDows[i] - 1))
                if (mask == 0) toast("Pick at least one day") else addScheduleTime(mask)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addScheduleTime(mask: Int) {
        TimePickerDialog(this, { _, hour, minute -> addScheduleDuration(mask, hour * 60 + minute) }, 9, 0, true)
            .show()
    }

    private fun addScheduleDuration(mask: Int, startMin: Int) {
        val t = AwayModeManager.timing(this)
        val maxMin = (t.maxMs / 60_000L).toInt()
        val options = listOf(30, 60, 120, 180, 240, 360, 480, 720).filter { it <= maxMin }
        val labels = options.map { presetLabel(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("For how long?")
            .setItems(labels) { _, which ->
                if (AwayModeManager.addSchedule(this, mask, startMin, options[which])) {
                    toast("Schedule added")
                    offerStartIfInsideWindow()
                } else {
                    toast("Couldn't add schedule")
                    showSchedules()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** A schedule only starts at its start time, so if you add one mid-window, ask first. */
    private fun offerStartIfInsideWindow() {
        val now = System.currentTimeMillis()
        val newest = AwayModeManager.getSchedules(this).lastOrNull()
        val occ = newest?.let { AwayScheduleMath.occurrenceContaining(it, now) }
        if (newest == null || occ == null || AwayModeManager.status(this).active) {
            showSchedules()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("It's already inside that window")
            .setMessage(
                "Schedules start at their start time. Start Away mode now for the remaining " +
                    "${fmt(occ[1] - now)}?"
            )
            .setPositiveButton("Start now") { _, _ ->
                if (!AwayModeManager.startFromSchedule(this, newest.id)) toast("Couldn't start")
                refresh()
            }
            .setNegativeButton("Not now") { _, _ -> showSchedules() }
            .show()
    }

    private fun isAccessibilityOn(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(packageName, ignoreCase = true)
    }

    private fun scheduleLabel(s: AwaySchedule): String {
        val h = s.startMin / 60
        val m = s.startMin % 60
        val time = "%02d:%02d".format(h, m)
        val state = when {
            s.removeAt > 0L -> " (deleting in ${fmt(s.removeAt - System.currentTimeMillis())})"
            !s.enabled -> " (off)"
            else -> ""
        }
        val next = if (s.enabled && s.removeAt == 0L) {
            AwayScheduleMath.nextStartAfter(s, System.currentTimeMillis())?.let {
                "\nnext start: " + java.text.SimpleDateFormat("EEE HH:mm", java.util.Locale.getDefault()).format(it)
            } ?: ""
        } else ""
        return daysText(s.daysMask) + " " + time + " for " + presetLabel(s.durMin) + state + next
    }

    private fun daysText(mask: Int): String {
        val monFri = (2..6).fold(0) { a, d -> a or (1 shl (d - 1)) }
        val all = 0x7F
        if (mask == all) return "Every day"
        if (mask == monFri) return "Mon-Fri"
        val parts = ArrayList<String>()
        for (i in 0 until 7) if ((mask and (1 shl (dayDows[i] - 1))) != 0) parts.add(dayNames[i])
        return parts.joinToString(", ")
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

    private fun fmtMin(min: Int): String =
        if (min < 60) "${min}m" else "${min / 60}h ${min % 60}m"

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
