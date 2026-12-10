package devs.org.ultrafocus.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import devs.org.ultrafocus.activities.BlockedAppActivity
import devs.org.ultrafocus.activities.SoftBlockActivity
import devs.org.ultrafocus.database.AppDatabase
import devs.org.ultrafocus.repository.AppRepository
import devs.org.ultrafocus.utils.ContentBlockManager
import devs.org.ultrafocus.utils.KioskOverlayManager
import devs.org.ultrafocus.utils.KioskPrefs
import devs.org.ultrafocus.utils.FocusApps
import devs.org.ultrafocus.model.SessionPhase
import devs.org.ultrafocus.utils.SoftBlockManager
import devs.org.ultrafocus.utils.SpecificScreenManager
import devs.org.ultrafocus.utils.TemporaryAccessManager
import devs.org.ultrafocus.utils.WebAllowlistManager
import devs.org.ultrafocus.utils.WebBlockMode
import devs.org.ultrafocus.utils.WebsiteBlockManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.Calendar

// Window types that are never meaningfully "a different app" for deep-work
// tracking purposes, regardless of which package happens to own them —
// keyboards, accessibility overlays (including this app's own block screen),
// the split-screen divider, and the magnifier. Deliberately excludes
// TYPE_SYSTEM (notification shade) — see DeepWorkSessionManager for why.
private val DEEP_WORK_EXEMPT_WINDOW_TYPES = setOf(
    AccessibilityWindowInfo.TYPE_INPUT_METHOD,
    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
    AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER,
    AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY
)

class BlockerAccessibilityService : AccessibilityService() {

    private data class BrowserConfig(
        val packageName: String,
        val addressBarIds: List<String>
    )

    private val browserConfigs = listOf(
        BrowserConfig("com.android.chrome", listOf("com.android.chrome:id/url_bar")),
        BrowserConfig("org.mozilla.firefox", listOf("org.mozilla.firefox:id/mozac_browser_toolbar_url_view")),
        BrowserConfig("com.microsoft.emmx", listOf("com.microsoft.emmx:id/url_bar")),
        BrowserConfig("com.sec.android.app.sbrowser", listOf("com.sec.android.app.sbrowser:id/location_bar_edit_text")),
        BrowserConfig("com.opera.browser", listOf("com.opera.browser:id/url_field")),
        BrowserConfig("com.opera.mini.native", listOf("com.opera.mini.native:id/url_field")),
        BrowserConfig("com.brave.browser", listOf("com.brave.browser:id/url_bar")),
        BrowserConfig("com.duckduckgo.mobile.android", listOf("com.duckduckgo.mobile.android:id/url_bar")),
        BrowserConfig("com.transsion.phoenix", listOf("com.transsion.phoenix:id/url_bar"))
    )

    private val browserPackages = browserConfigs.map { it.packageName }.toSet()

    // Chrome preview / ephemeral tab IDs
    private val chromePreviewIds = listOf(
        "com.android.chrome:id/ephemeral_tab_view",
        "com.android.chrome:id/preview_tab_view"
        // tab_modal removed: it is a general dialog type (e.g. "Leave page?"),
        // not specific to preview tabs, and fires during new-tab-in-group creation.
    )

    private val chromeTabSwitcherIds = listOf(
        "com.android.chrome:id/tab_switcher_toolbar",
        "com.android.chrome:id/tab_switcher_recycler_view",
        "com.android.chrome:id/carousel_tab_switcher",
        "com.android.chrome:id/tab_switcher"
    )

    private val previewCloseIds = listOf(
        "com.android.chrome:id/close_button",
        "com.android.chrome:id/ephemeral_tab_close",
        "com.android.chrome:id/preview_close",
        "com.android.chrome:id/action_close"
    )
    private val previewCloseDescriptions = listOf("close", "dismiss", "exit preview", "x")

    // Packages exempt from keyword scanning
    private val contentScanExemptPackages = setOf(
        "com.android.systemui", "com.android.launcher3",
        "com.google.android.apps.nexuslauncher", "com.transsion.xlauncher",
        "com.hihonor.android.launcher", "com.miui.home",
        "com.sec.android.app.launcher", "com.android.inputmethod.latin",
        "com.google.android.inputmethod.latin", "com.samsung.android.honeyboard",
        "com.swiftkey.swiftkeyapp", "com.transsion.inputmethod"
    )

    private lateinit var appRepository: AppRepository
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var timedFeaturesJob: Job? = null
    private var isServiceReady = false
    private lateinit var kioskOverlayManager: KioskOverlayManager

    // ── Kiosk lock exemptions ────────────────────────────────────────────────

    // Always reachable, lock or no lock — resolved via the standard "who
    // handles ACTION_DIAL" query (no extra permission needed), plus a static
    // fallback list for common phone/InCallUI packages in case resolution
    // fails on a given OEM skin. Known limitation: this doesn't enumerate
    // every OEM's exact incoming-call UI package, just the common ones.
    private val dialerPackages: Set<String> by lazy {
        val resolved = try {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_DIAL), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        } catch (_: Exception) { null }
        setOfNotNull(resolved) + setOf(
            "com.google.android.dialer", "com.android.dialer", "com.android.server.telecom",
            "com.android.incallui", "com.samsung.android.dialer", "com.samsung.android.incallui",
            "com.transsion.phonebook"
        )
    }

    // System UI (quick settings, volume panel, notification shade) and the
    // HiOS launcher get a 10s grace instead of an instant block — see the
    // kioskGraceStartMs field doc below for how the grace itself works.
    // Also doubles as the single source of truth for the friendly labels
    // used when the session timer pauses immediately on entry (see the
    // Deep Work tracking call above) — one list, not two.
    private val kioskGracePackages = mapOf(
        "com.android.systemui" to "System UI",
        "com.transsion.hilauncher" to "Home screen",
        "com.transsion.xlauncher" to "Home screen"
    )
    private val KIOSK_GRACE_MS = 4_000L

    // Cumulative — NOT reset each time you re-enter systemui/the launcher.
    // Only resets when ground truth resolves to an allowed app or the dialer.
    // Without this, tapping home for <10s at a time, repeatedly, would dodge
    // the block indefinitely; with it, lingering across any number of bounces
    // still adds up and blocks once the 10s total is spent.
    private var kioskGraceStartMs: Long? = null

    /**
     * Detects volume changes made via the quick-settings slider (or any other method
     * that changes the actual stream volume — physical buttons, assistant, etc.).
     * Shows the kiosk quick-switch tile whenever the music stream volume changes.
     * Registered in onServiceConnected, unregistered in onDestroy.
     */
    private val volumeObserver by lazy {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var lastVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (current != lastVolume &&
                    devs.org.ultrafocus.utils.DeepWorkSessionManager.state.value.phase != SessionPhase.IDLE) {
                    lastVolume = current
                    val sessionPkg = devs.org.ultrafocus.utils.DeepWorkSessionManager
                        .state.value.primaryAppPackage
                    kioskOverlayManager.show(alwaysIncludePkg = sessionPkg)
                }
            }
        }
    }

    private val currentlyBlockedApps = mutableSetOf<String>()
    private var blockedAppInfos: List<devs.org.ultrafocus.model.AppInfo> = emptyList()

    @Volatile private var blockedHostsCache: Set<String> = emptySet()

    private var lastScanTime: Long = 0
    private val scanIntervalMs = 50L

    private var lastBlockedPackage: String? = null
    private var lastBlockTime: Long = 0
    private val blockCooldownMs = 800L

    private var lastBlockedWebsiteKey: String? = null
    private var lastWebsiteBlockTime: Long = 0
    private val websiteBlockCooldownMs = 1500L

    private var previewClickJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        configureServiceInfo()
        try {
            val db = AppDatabase.getDatabase(this)
            appRepository = AppRepository(db)
            loadBlockedApps()
            isServiceReady = true
        } catch (_: Exception) {}

        // Independent ground-truth check for the deep work tracker — see
        // DeepWorkSessionManager.groundTruthProvider for why this exists.
        devs.org.ultrafocus.utils.DeepWorkSessionManager.groundTruthProvider = {
            try {
                (windows.firstOrNull { it.isActive } ?: windows.firstOrNull { it.isFocused })
                    ?.root?.packageName?.toString()
            } catch (_: Exception) {
                null
            }
        }
        devs.org.ultrafocus.utils.DeepWorkSessionManager.kioskGraceLabelProvider = { pkg ->
            kioskGracePackages[pkg]
        }

        kioskOverlayManager = KioskOverlayManager(this)

        // Observe actual music-stream volume changes so the quick-switch tile appears
        // when the user adjusts volume via quick settings, assistant, or any method
        // other than physical keys (which are handled by onKeyEvent as a fallback).
        contentResolver.registerContentObserver(
            Settings.System.CONTENT_URI,
            true,
            volumeObserver
        )

        // Persistent corner timer: shows lock icon + countdown whenever a
        // session is active — kiosk is now tied directly to session phase,
        // not a separate toggle (see class doc on kioskGraceStartMs above).
        serviceScope.launch {
            devs.org.ultrafocus.utils.DeepWorkSessionManager.state.collectLatest { state ->
                if (state.phase != SessionPhase.IDLE) {
                    kioskOverlayManager.showPersistentTimer()
                } else {
                    kioskOverlayManager.hidePersistentTimer()
                    kioskGraceStartMs = null // fresh accumulator for the next session
                }
            }
        }

        // Heartbeat for the timed Device Owner features (Install Guard windows, Away mode
        // start/end, schedules). This service stays alive while enabled and the system restarts
        // it if it dies, unlike an alarm, which some ROMs cancel or delay. evaluate() is
        // idempotent and thread-safe.
        timedFeaturesJob?.cancel()
        timedFeaturesJob = serviceScope.launch(Dispatchers.Default) {
            while (true) {
                devs.org.ultrafocus.utils.AwayModeManager.noteHeartbeat()
                try {
                    devs.org.ultrafocus.utils.InstallGuardManager.evaluate(applicationContext)
                } catch (e: Exception) {
                    devs.org.ultrafocus.utils.AwayModeManager.noteError("InstallGuard", e)
                }
                try {
                    devs.org.ultrafocus.utils.AwayModeManager.evaluate(applicationContext)
                } catch (e: Exception) {
                    devs.org.ultrafocus.utils.AwayModeManager.noteError("AwayMode", e)
                }
                delay(5_000L)
            }
        }
    }

    private fun configureServiceInfo() {
        serviceInfo = serviceInfo.apply {
            eventTypes =
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
    }

    private fun loadBlockedApps() {
        serviceScope.launch {
            try {
                appRepository.getBlockedAppsFlow().collectLatest { appInfos ->
                    blockedAppInfos = appInfos
                }
            } catch (_: Exception) {}
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                val hosts = WebsiteBlockManager.getRules(this@BlockerAccessibilityService)
                    .filter { it.mode == WebBlockMode.GENERAL }
                    .map { it.host }
                    .toSet()
                blockedHostsCache = hosts
            } catch (_: Exception) {}
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isServiceReady || event == null) return

        val packageName = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: ""

        // ── Deep Work session tracking (additive) ───────────────────────
        // Reports real foreground-app changes to the session manager for
        // auto-pause/auto-resume. Deliberately runs before the self-package
        // early-return below and is fully guarded so it can never affect
        // the existing blocking behaviour.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            try {
                val windowType = try {
                    windows.firstOrNull { it.id == event.windowId }?.type
                } catch (_: Exception) {
                    null
                }
                val isExemptWindowType = windowType != null && windowType in DEEP_WORK_EXEMPT_WINDOW_TYPES
                // System UI / HiOS launcher: the session should stop crediting
                // focus time the MOMENT you land here, even though the kiosk
                // block itself waits KIOSK_GRACE_MS before actually bouncing
                // you back — the timer and the block are deliberately on two
                // different clocks now. See onForegroundAppChanged's doc.
                val immediatePauseLabel = kioskGracePackages[packageName]
                devs.org.ultrafocus.utils.DeepWorkSessionManager.onForegroundAppChanged(
                    packageName, className, isExemptWindowType, immediatePauseLabel
                )
            } catch (_: Exception) {}
        }

        if (packageName == this.packageName) return

        // ── Kiosk lock: active whenever a session is running or paused ────────
        // No longer a separate on/off toggle — starting a session activates
        // it, and it releases the instant the session ends. That happens
        // either automatically (target reached, no overtime — see
        // DeepWorkSessionManager.tick) or via crash-recovery on next launch
        // if the process dies. There is deliberately no in-app override.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            devs.org.ultrafocus.utils.DeepWorkSessionManager.state.value.phase != SessionPhase.IDLE) {

            val windowType = try {
                windows.firstOrNull { it.id == event.windowId }?.type
            } catch (_: Exception) { null }
            val isNonAppWindow = packageName == "android" ||
                (windowType != null && windowType in DEEP_WORK_EXEMPT_WINDOW_TYPES)

            if (!isNonAppWindow) {
                val sessionPkg = devs.org.ultrafocus.utils.DeepWorkSessionManager
                    .state.value.primaryAppPackage
                // sessionPkg can be several focus apps joined with "|" — allow every one of them
                val allowed = KioskPrefs.getAllowedPackages(this) + FocusApps.packages(sessionPkg)

                // Ground truth, not the raw event package — same reasoning as
                // the preview blocker below: AnkiDroid's WebView reports as
                // com.android.chrome, so without this every Show Answer tap
                // in a locked session would read "Chrome" (not allowed)
                // instead of "AnkiDroid" (allowed).
                val groundTruth = devs.org.ultrafocus.utils.DeepWorkSessionManager
                    .groundTruthProvider?.invoke()
                val checkPkg = groundTruth ?: packageName

                when {
                    checkPkg in dialerPackages -> {
                        kioskGraceStartMs = null
                    }
                    checkPkg in allowed -> {
                        kioskGraceStartMs = null
                    }
                    checkPkg in kioskGracePackages -> {
                        val start = kioskGraceStartMs
                            ?: System.currentTimeMillis().also { kioskGraceStartMs = it }
                        if (System.currentTimeMillis() - start >= KIOSK_GRACE_MS) {
                            performBlock(checkPkg, reason = "kiosk-grace-expired")
                            return
                        }
                        // else: still within the cumulative grace window — allow silently
                    }
                    else -> {
                        kioskGraceStartMs = null
                        performBlock(checkPkg, reason = "kiosk-not-allowed")
                        return
                    }
                }
            }
            // Non-app window, allowed app, or dialer — falls through to normal
            // content blocking below.
        }
        if (browserPackages.contains(packageName) &&
            event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {

            // Guard 1: active-window package — AnkiDroid's embedded WebView fires
            // TYPE_VIEW_CLICKED as "com.android.chrome" even when Anki is foreground.
            val activeRoot = rootInActiveWindow
            if (activeRoot == null || activeRoot.packageName?.toString() != packageName) return

            // Guard 2: ground-truth — catches the bottom-of-button edge case where
            // AnkiDroid's WebView sub-window briefly surfaces as the active window,
            // making rootInActiveWindow look like Chrome even though Anki is foreground.
            val groundTruth = devs.org.ultrafocus.utils.DeepWorkSessionManager
                .groundTruthProvider?.invoke()
            if (groundTruth != null && groundTruth != packageName) return

            // Guard 3: new-tab action — any "new tab" or "add tab" button must never
            // trigger preview blocking, even when the previous tab was a blocked site.
            val clickedId = try { event.source?.viewIdResourceName } catch (_: Exception) { null }
            if (clickedId != null && (
                clickedId.contains("new_tab", ignoreCase = true) ||
                clickedId.contains("add_tab", ignoreCase = true) ||
                clickedId.contains("open_new_tab", ignoreCase = true))) return

            // Immediate text check
            val previewTriggerMatch = findPreviewTriggerFromNode(activeRoot)
            if (previewTriggerMatch != null) {
                val shown = previewTriggerMatch.take(80)
                closePreviewAndExit(packageName, reason = "click-immediate-text: \"$shown\"")
                return
            }

            // Delayed scan — 800ms so Chrome fully settles after tab creation.
            // 400ms was not long enough: when opening a new tab from a blocked
            // site's tab, Chrome's DOM still reported blocked URLs mid-transition.
            previewClickJob?.cancel()
            previewClickJob = serviceScope.launch {
                delay(800)
                val delayedRoot = rootInActiveWindow ?: return@launch
                if (delayedRoot.packageName?.toString() != packageName) return@launch

                // Ground truth at scan time — second chance to catch false events
                val delayedTruth = devs.org.ultrafocus.utils.DeepWorkSessionManager
                    .groundTruthProvider?.invoke()
                if (delayedTruth != null && delayedTruth != packageName) return@launch

                // New-tab / internal-page URL guard
                val url = captureBrowserUrl(delayedRoot, packageName)
                val isInternalPage = url.isNullOrBlank() ||
                    url.equals("Search or type URL", ignoreCase = true) ||
                    url.startsWith("chrome://", ignoreCase = true) ||
                    url.startsWith("about:", ignoreCase = true)

                if (!isInternalPage) {
                    val previewNode = findChromePreviewNode(delayedRoot, packageName)
                    if (previewNode != null) {
                        try {
                            if (scanForBlockedUrls(delayedRoot, packageName) ||
                                isAnyBlockedHostCurrentlyBlockable(previewNode)) {
                                closePreviewAndExit(packageName, reason = "click-delayed-preview-scan")
                            }
                        } finally {
                            runCatching { previewNode.recycle() }
                        }
                    }
                    // Not a preview: nothing else to do here. The main
                    // scanning loop below already runs scanForBlockedUrls on
                    // every content change independently, so this branch
                    // doesn't need its own redundant call — and a prior
                    // attempt at fixing this bug added exactly that
                    // redundant call, which is itself a plausible source of
                    // false positives, since address-bar text can be
                    // momentarily stale during any tab transition.
                }
            }
            return
        }

        // ── Main scanning loop ────────────────────────────────────────────
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {

            val currentTime = System.currentTimeMillis()
            if (currentTime - lastScanTime > scanIntervalMs) {
                lastScanTime = currentTime

                // Split‑screen guard
                val visibleWindows = windows
                val isRealSplitScreen = !visibleWindows.isNullOrEmpty() &&
                    visibleWindows.any { window ->
                        window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
                    }

                if (isRealSplitScreen) {
                    val blockedPkg = visibleWindows!!
                        .mapNotNull { it.root?.packageName?.toString() }
                        .firstOrNull { pkg ->
                            pkg != this.packageName &&
                            blockedAppInfos.any { it.packageName == pkg && shouldBlockNow(it) }
                        }
                    if (blockedPkg != null) {
                        try {
                            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                            am.killBackgroundProcesses(blockedPkg)
                        } catch (_: Exception) {}
                        performBlock(blockedPkg, reason = "split-screen-guard")
                        return
                    }
                }

                val rootNode = rootInActiveWindow ?: event.source ?: return
                val rootPkg = rootNode.packageName?.toString().orEmpty()
                if (rootPkg == this.packageName) return

                if (isBrowser(packageName, rootNode)) {
                    // URL check (normal pages)
                    if (scanForBlockedUrls(rootNode, packageName)) return

                    // This is the path that actually explains "new tab" false
                    // blocks surviving the click-handler fixes above: it runs
                    // on every content change, not just clicks, and previously
                    // had no new-tab/internal-page guard and scanned the WHOLE
                    // tree for blocked hostnames instead of just the preview.
                    val url = captureBrowserUrl(rootNode, packageName)
                    val isInternalPage = url.isNullOrBlank() ||
                        url.equals("Search or type URL", ignoreCase = true) ||
                        url.startsWith("chrome://", ignoreCase = true) ||
                        url.startsWith("about:", ignoreCase = true)

                    if (!isInternalPage) {
                        val previewNode = findChromePreviewNode(rootNode, packageName)
                        if (previewNode != null) {
                            try {
                                if (isAnyBlockedHostCurrentlyBlockable(previewNode)) {
                                    closePreviewAndExit(packageName, reason = "mainloop-preview-scan")
                                    return
                                }
                            } finally {
                                runCatching { previewNode.recycle() }
                            }
                        }
                    }
                } else {
                    if (!contentScanExemptPackages.contains(packageName) &&
                        scanForBlockedContent(rootNode, packageName, hostnameCheck = false)) {
                        performBlock(packageName, reason = "content-scan")
                        return
                    }
                }
            }
        }

        // Activity & specific screen blocker
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (packageName == this.packageName) return

            if (className.isNotEmpty() &&
                SpecificScreenManager.isScreenBlocked(this, className)) {
                performBlock(packageName, reason = "specific-screen-blocked")
                return
            }

            val appInfo = blockedAppInfos.find { it.packageName == packageName }
            if (appInfo != null && shouldBlockNow(appInfo)) {
                performBlock(packageName, reason = "scheduled-app-block")
            }
        }
    }

    // ── Schedule‑aware hostname checker for previews ──────────────────────
    /**
     * Recursively scans visible text nodes for blocked hostnames.
     * For each host found, it checks [WebsiteBlockManager.shouldBlockUrl] with a
     * synthetic URL. Only returns true if at least one host is currently blockable
     * (i.e. within its schedule and not temporarily allowed).
     */
    private fun isAnyBlockedHostCurrentlyBlockable(rootNode: AccessibilityNodeInfo): Boolean {
        if (blockedHostsCache.isEmpty()) return false
        return isAnyBlockedHostRecursive(rootNode, HashSet())
    }

    private fun isAnyBlockedHostRecursive(node: AccessibilityNodeInfo, visited: MutableSet<Int>): Boolean {
        if (!node.isVisibleToUser) return false
        val key = System.identityHashCode(node)
        if (!visited.add(key)) return false

        val combined = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString()
        ).joinToString(" ").lowercase()

        if (combined.isNotBlank()) {
            for (host in blockedHostsCache) {
                if (combined.contains(host) &&
                    WebsiteBlockManager.shouldBlockUrl(this, "https://$host")) {
                    return true
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (isAnyBlockedHostRecursive(child, visited)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    // ── Preview close logic ───────────────────────────────────────────────
    private fun closePreviewAndExit(packageName: String, reason: String = "unknown") {
        if (TemporaryAccessManager.isAllowed(packageName)) return

        val now = System.currentTimeMillis()
        if (lastBlockedPackage == packageName && now - lastBlockTime < blockCooldownMs) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        lastBlockedPackage = packageName
        lastBlockTime = now
        debugToast("closePreviewAndExit", reason)

        val root = rootInActiveWindow
        if (root != null && findAndClickPreviewClose(root)) {
            serviceScope.launch {
                delay(300)
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        performGlobalAction(GLOBAL_ACTION_BACK)
        serviceScope.launch {
            delay(350)
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(350)
            if (rootInActiveWindow?.packageName?.toString() == packageName) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(200)
            }
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    private fun findAndClickPreviewClose(rootNode: AccessibilityNodeInfo): Boolean {
        for (id in previewCloseIds) {
            val nodes = try { rootNode.findAccessibilityNodeInfosByViewId(id) } catch (_: Exception) { null }
            if (!nodes.isNullOrEmpty()) {
                for (node in nodes) {
                    if (node.isClickable) {
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        node.recycle()
                        return true
                    }
                    node.recycle()
                }
            }
        }
        return findCloseByDescription(rootNode, HashSet())
    }

    private fun findCloseByDescription(node: AccessibilityNodeInfo, visited: MutableSet<Int>): Boolean {
        val key = System.identityHashCode(node)
        if (!visited.add(key)) return false

        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        if (previewCloseDescriptions.any { desc.contains(it) || text.contains(it) }) {
            if (node.isClickable) {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findCloseByDescription(child, visited)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    private fun isBrowserInPageView(rootNode: AccessibilityNodeInfo, packageName: String): Boolean {
        val config = browserConfigs.firstOrNull { it.packageName == packageName } ?: return false
        for (viewId in config.addressBarIds) {
            val nodes = try { rootNode.findAccessibilityNodeInfosByViewId(viewId) } catch (_: Exception) { null }
            if (!nodes.isNullOrEmpty()) {
                nodes.forEach { runCatching { it.recycle() } }
                return true
            }
        }
        return false
    }

    /**
     * If Chrome is currently showing a link/tab preview (an "ephemeral tab"),
     * returns the specific preview container node — caller must recycle it.
     * Returns null if not in a preview, or if the tab switcher is showing
     * (never a preview).
     *
     * Callers must scan for blocked hostnames WITHIN this node only, never
     * the whole screen. The old whole-tree scan could pick up unrelated
     * text — other tabs' titles in a tab-group strip, "Recently closed"
     * suggestions on the new-tab page — and false-block on content that
     * was never actually showing in the preview itself. This is the real
     * cause behind "new tab" false blocks surviving three rounds of
     * click-handler-only fixes: this function is also called from the
     * periodic main-scanning-loop below, which runs on every content
     * change independent of any click and had none of those guards.
     */
    private fun findChromePreviewNode(rootNode: AccessibilityNodeInfo, packageName: String): AccessibilityNodeInfo? {
        if (packageName != "com.android.chrome") return null
        for (id in chromeTabSwitcherIds) {
            val nodes = try { rootNode.findAccessibilityNodeInfosByViewId(id) } catch (_: Exception) { null }
            if (!nodes.isNullOrEmpty()) {
                nodes.forEach { runCatching { it.recycle() } }
                return null
            }
        }
        for (id in chromePreviewIds) {
            val nodes = try { rootNode.findAccessibilityNodeInfosByViewId(id) } catch (_: Exception) { null }
            if (!nodes.isNullOrEmpty()) {
                val match = nodes.first()
                nodes.drop(1).forEach { runCatching { it.recycle() } }
                return match
            }
        }
        return null
    }

    private fun captureBrowserUrl(rootNode: AccessibilityNodeInfo, packageName: String): String? {
        val config = browserConfigs.firstOrNull { it.packageName == packageName }
            ?: return captureGenericBrowserUrl(rootNode, packageName)
        for (viewId in config.addressBarIds) {
            val nodes = try { rootNode.findAccessibilityNodeInfosByViewId(viewId) } catch (_: Exception) { null }
            if (nodes.isNullOrEmpty()) continue
            try {
                for (node in nodes) {
                    val text = node.text?.toString()?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    val candidate = if (text.isNotBlank()) text else desc
                    if (candidate.isNotBlank()) return candidate
                }
            } finally {
                nodes.forEach { runCatching { it.recycle() } }
            }
        }
        return null
    }

    // ── Any-browser support ───────────────────────────────────────────────
    // Browsers that aren't in browserConfigs are found from the system's list of
    // apps that open web links; their address bar is found by heuristics (and the
    // view id that worked is remembered). Built-in browsers never use this path.

    private var browserCandidatesCache: Set<String> = emptySet()
    private var browserCandidatesAtMs = 0L
    private val confirmedBrowsers = mutableSetOf<String>()
    private val learnedUrlBarIds = mutableMapOf<String, String>()
    private val browserProbeAtMs = mutableMapOf<String, Long>()

    private val urlBarExcludeTokens = setOf(
        "tab", "tabs", "card", "suggest", "suggestion", "suggestions", "history",
        "bookmark", "bookmarks", "download", "downloads", "item", "list", "row",
        "popup", "dropdown", "icon", "share", "clear", "button", "favicon", "title"
    )

    private val urlLikeRegex = Regex(
        "^(https?://|www\\.)?[\\w-]+(\\.[\\w-]+)+(:\\d+)?([/?#]\\S*)?$",
        RegexOption.IGNORE_CASE
    )

    /** Packages that can open an https link (cached, refreshed every 10 minutes). */
    private fun browserCandidates(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - browserCandidatesAtMs > 10 * 60_000L) {
            browserCandidatesAtMs = now
            browserCandidatesCache = try {
                val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com"))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                packageManager
                    .queryIntentActivities(probe, android.content.pm.PackageManager.MATCH_ALL)
                    .mapNotNull { it.activityInfo?.packageName }
                    .filter { it != this.packageName }
                    .toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }
        return browserCandidatesCache
    }

    /**
     * True for the built-in browsers, and for any other browser-capable app once
     * its address bar has actually been seen. Apps without an address bar are
     * never treated as browsers, so normal content blocking still applies to them.
     */
    private fun isBrowser(pkg: String, root: AccessibilityNodeInfo): Boolean {
        if (pkg in browserPackages || pkg in confirmedBrowsers) return true
        if (pkg == this.packageName || pkg !in browserCandidates()) return false
        if (root.packageName?.toString() != pkg) return false
        val now = System.currentTimeMillis()
        if (now - (browserProbeAtMs[pkg] ?: 0L) < 3000L) return false
        browserProbeAtMs[pkg] = now
        val bar = findGenericUrlBar(root, pkg) ?: return false
        runCatching { bar.recycle() }
        confirmedBrowsers.add(pkg)
        return true
    }

    private fun idTokens(id: String): List<String> =
        id.substringAfter('/').lowercase().split('_', '-', '.', ':').filter { it.isNotEmpty() }

    private fun isUrlBarNode(n: AccessibilityNodeInfo): Boolean {
        val rawId = n.viewIdResourceName ?: return false
        val tokens = idTokens(rawId)
        if (tokens.any { it in urlBarExcludeTokens }) return false
        val hinted = tokens.any {
            it == "url" || it == "omnibox" || it.startsWith("urlb") || it.startsWith("urlf") ||
                it.startsWith("address") || it.startsWith("location")
        }
        if (!hinted) return false
        val editLike = n.isEditable ||
            n.className?.toString()?.contains("EditText") == true ||
            tokens.contains("toolbar") || tokens.contains("omnibox") || tokens.contains("bar")
        if (!editLike) return false
        val text = (n.text?.toString() ?: n.contentDescription?.toString())?.trim().orEmpty()
        return urlLikeRegex.matches(text)
    }

    /** Returns the address-bar node (caller must recycle it), or null. */
    private fun findGenericUrlBar(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        // Fast path: the view id that worked on an earlier scan
        learnedUrlBarIds[pkg]?.let { id ->
            val nodes = try { root.findAccessibilityNodeInfosByViewId(id) } catch (_: Exception) { null }
            if (!nodes.isNullOrEmpty()) {
                val hit = nodes.first()
                nodes.drop(1).forEach { runCatching { it.recycle() } }
                return hit
            }
        }
        // Slow path: bounded walk of the window
        val budget = intArrayOf(400)
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val hit = walkForUrlBar(child, budget)
            if (hit == null) {
                child.recycle()
                continue
            }
            if (hit !== child) child.recycle()
            hit.viewIdResourceName?.let { learnedUrlBarIds[pkg] = it }
            return hit
        }
        return null
    }

    private fun walkForUrlBar(node: AccessibilityNodeInfo, budget: IntArray): AccessibilityNodeInfo? {
        if (budget[0] <= 0) return null
        budget[0] = budget[0] - 1
        if (isUrlBarNode(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val hit = walkForUrlBar(child, budget)
            if (hit == null) {
                child.recycle()
                continue
            }
            if (hit !== child) child.recycle()
            return hit
        }
        return null
    }

    private fun captureGenericBrowserUrl(root: AccessibilityNodeInfo, pkg: String): String? {
        val node = findGenericUrlBar(root, pkg) ?: return null
        return try {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            (if (text.isNotBlank()) text else desc).ifBlank { null }
        } finally {
            runCatching { node.recycle() }
        }
    }

    // Requires the SAME captured url to be seen on a second, later scan
    // pass — at least URL_CONFIRM_DELAY_MS after the first — before
    // scanForBlockedUrls acts on it. See the function doc below for why.
    private var pendingScanUrl: String? = null
    private var pendingScanUrlSeenAtMs: Long = 0
    private val URL_CONFIRM_DELAY_MS = 350L

    /**
     * Reads the address bar and redirects away if it matches a blocked
     * rule. Runs unconditionally on every scan pass AND every delayed
     * click-scan, with no preview check at all — this had NO stability
     * guard through five rounds of fixing preview-detection logic
     * elsewhere in this file. A tab transition (new tab, new tab in
     * group, tab-switch animation) can leave the PREVIOUS tab's committed
     * URL sitting in the omnibox for a moment before it updates, and a
     * single instantaneous read can't tell that apart from genuinely
     * navigating to a blocked site. Requiring the same url to persist
     * across two reads, a beat apart, can.
     */
    private fun scanForBlockedUrls(rootNode: AccessibilityNodeInfo, packageName: String): Boolean {
        val currentUrl = captureBrowserUrl(rootNode, packageName) ?: run {
            pendingScanUrl = null
            return false
        }

        val matchesAllowlist = WebAllowlistManager.isBlockedByAllowlist(this, currentUrl)
        val matchesSchedule = !matchesAllowlist && WebsiteBlockManager.shouldBlockUrl(this, currentUrl)
        if (!matchesAllowlist && !matchesSchedule) {
            pendingScanUrl = null
            return false
        }

        val now = System.currentTimeMillis()
        if (pendingScanUrl != currentUrl) {
            pendingScanUrl = currentUrl
            pendingScanUrlSeenAtMs = now
            return false // first sighting of this exact url — not confirmed yet
        }
        if (now - pendingScanUrlSeenAtMs < URL_CONFIRM_DELAY_MS) {
            return false // seen twice already, but still too close together
        }
        pendingScanUrl = null

        if (matchesAllowlist) {
            val blockKey = WebAllowlistManager::class.java.simpleName
            if (blockKey == lastBlockedWebsiteKey && now - lastWebsiteBlockTime < websiteBlockCooldownMs) return true
            lastBlockedWebsiteKey = blockKey
            lastWebsiteBlockTime = now
            debugToast("scanForBlockedUrls", "allowlist: $currentUrl")
            tryRedirectBrowserTab(rootNode, packageName)
            performGlobalAction(GLOBAL_ACTION_HOME)
            performRedirectToGoogle(packageName)
            return true
        }

        val blockKey = WebsiteBlockManager.normalizeHost(currentUrl)
        if (blockKey == lastBlockedWebsiteKey && now - lastWebsiteBlockTime < websiteBlockCooldownMs) return true
        lastBlockedWebsiteKey = blockKey
        lastWebsiteBlockTime = now
        debugToast("scanForBlockedUrls", "schedule: $currentUrl")
        tryRedirectBrowserTab(rootNode, packageName)
        performGlobalAction(GLOBAL_ACTION_HOME)
        performRedirectToGoogle(packageName)
        return true
    }

    private fun tryRedirectBrowserTab(rootNode: AccessibilityNodeInfo, packageName: String) {
        val config = browserConfigs.firstOrNull { it.packageName == packageName }
        if (config == null) {
            // Not a built-in browser: use the heuristically-found address bar
            val bar = findGenericUrlBar(rootNode, packageName) ?: return
            try {
                bar.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val args = Bundle()
                args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    "https://www.google.com"
                )
                bar.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } finally {
                runCatching { bar.recycle() }
            }
            return
        }
        for (viewId in config.addressBarIds) {
            val nodes = try { rootNode.findAccessibilityNodeInfosByViewId(viewId) } catch (_: Exception) { null }
            if (nodes.isNullOrEmpty()) continue
            try {
                val urlNode = nodes.firstOrNull() ?: continue
                urlNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val args = Bundle()
                args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    "https://www.google.com"
                )
                urlNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                return
            } finally {
                nodes.forEach { runCatching { it.recycle() } }
            }
        }
    }

    private fun containsPreviewTrigger(text: String): Boolean {
        val norm = text.lowercase()
        // Deliberately narrow: only match explicit preview-page labels.
        // The old bare norm.contains("preview") caused new-tab pages and any
        // element with the word "preview" (e.g. image previews) to fire the blocker.
        return norm.contains("preview page") || norm.contains("open preview")
    }

    /**
     * Returns the exact matched text if some node's text/contentDescription
     * contains a preview trigger phrase, or null otherwise. Returning the
     * actual match (not just a boolean) is deliberate: this exact check
     * fired on a plain "new tab" click with no delay and no navigation
     * involved at all, which strongly suggests it's matching something in
     * Chrome's OWN UI unrelated to any real preview — most likely an
     * accessibility content-description on the tab strip meant for screen
     * readers. Surfacing the matched string in the block toast (see call
     * site) tells us exactly what, instead of guessing at Chrome's
     * internals a further time.
     */
    private fun findPreviewTriggerFromNode(node: AccessibilityNodeInfo?): String? {
        if (node == null) return null
        return findPreviewTriggerFromNodeWithVisited(node, HashSet())
    }

    private fun findPreviewTriggerFromNodeWithVisited(node: AccessibilityNodeInfo?, visited: MutableSet<Int>): String? {
        if (node == null) return null
        val key = System.identityHashCode(node)
        if (!visited.add(key)) return null
        val text = listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).joinToString(" ").trim()
        if (text.isNotBlank() && containsPreviewTrigger(text)) return text
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findPreviewTriggerFromNodeWithVisited(child, visited)
            child.recycle()
            if (match != null) return match
        }
        return null
    }

    private fun scanForBlockedContent(
        node: AccessibilityNodeInfo,
        foregroundPackage: String = "",
        hostnameCheck: Boolean = false
    ): Boolean {
        if (!node.isVisibleToUser) return false
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        if (!text.isNullOrEmpty() && ContentBlockManager.containsBlockedContent(this, text)) return true
        if (!desc.isNullOrEmpty() && ContentBlockManager.containsBlockedContent(this, desc)) return true
        if (hostnameCheck && blockedHostsCache.isNotEmpty()) {
            val combined = listOfNotNull(text, desc).joinToString(" ").lowercase()
            if (combined.isNotBlank() && blockedHostsCache.any { combined.contains(it) }) return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (scanForBlockedContent(child, foregroundPackage, hostnameCheck)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    private fun shouldBlockNow(appInfo: devs.org.ultrafocus.model.AppInfo): Boolean {
        val timeConfig = appInfo.fromTime
        if (timeConfig.isNullOrEmpty()) return true
        val now = Calendar.getInstance()
        val currentMinute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        for (range in timeConfig.split(",")) {
            val parts = range.split("-")
            if (parts.size == 2) {
                try {
                    val start = parseTime(parts[0])
                    val end = parseTime(parts[1])
                    if (currentMinute in start..end) return true
                } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun parseTime(t: String): Int {
        val split = t.trim().split(":")
        return split[0].toInt() * 60 + split[1].toInt()
    }

    private fun performRedirectToGoogle(browserPkg: String? = null) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addCategory(Intent.CATEGORY_BROWSABLE)
                // Same browser that hit the blocked site, so ITS tab leaves the page
                if (browserPkg != null) setPackage(browserPkg)
            })
        } catch (_: Exception) {
            if (browserPkg != null) performRedirectToGoogle(null)
        }
    }

    /**
     * Temporary, low-noise diagnostic aid: shows exactly which mechanism
     * fired a block and what triggered it. Only runs on an actual block
     * action, not on every scan pass, so it shouldn't be spammy. Added
     * after five rounds of guessing at preview-detection logic to fix
     * "new tab" false blocks — this replaces guessing with a direct report
     * of which of the several distinct block mechanisms in this file is
     * actually responsible, next time it happens.
     */
    // Flip to true if you ever want the 🔍 block diagnostics back.
    private val showDebugToasts = false

    private fun debugToast(source: String, detail: String) {
        if (!showDebugToasts) return
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            try {
                android.widget.Toast.makeText(
                    this, "🔍 $source: $detail", android.widget.Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {}
        }
    }

    private fun performBlock(packageName: String, reason: String = "unknown") {
        if (packageName == this.packageName) return
        if (TemporaryAccessManager.isAllowed(packageName)) return
        try {
            val currentTime = System.currentTimeMillis()
            if (lastBlockedPackage == packageName && currentTime - lastBlockTime < blockCooldownMs) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                return
            }
            currentlyBlockedApps.add(packageName)
            lastBlockedPackage = packageName
            lastBlockTime = currentTime
            debugToast("performBlock", "$reason -> $packageName")

            performGlobalAction(GLOBAL_ACTION_BACK)
            performGlobalAction(GLOBAL_ACTION_HOME)

            val isSoft = SoftBlockManager.isSoftBlocked(this, packageName)
            // Silent block: BACK + HOME above is the whole reaction for normal blocks.
            // A page still shows for soft-blocked apps (challenge code) and for the
            // split-screen guard (BlockedAppActivity is non-resizeable, which is what
            // forces split-screen to close).
            val showPage = isSoft || reason == "split-screen-guard"
            serviceScope.launch {
                if (!showPage) {
                    delay(1000)
                    currentlyBlockedApps.remove(packageName)
                    return@launch
                }
                delay(50)
                try {
                    val intent = if (isSoft) {
                        val challenge = SoftBlockManager.generateChallenge(this@BlockerAccessibilityService, packageName)
                        Intent(this@BlockerAccessibilityService, SoftBlockActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            putExtra("blocked_package", packageName)
                            putExtra("challenge_code", challenge)
                        }
                    } else {
                        Intent(this@BlockerAccessibilityService, BlockedAppActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            putExtra("blocked_package", packageName)
                        }
                    }
                    startActivity(intent)
                    delay(1000)
                    currentlyBlockedApps.remove(packageName)
                } catch (_: Exception) {
                    currentlyBlockedApps.remove(packageName)
                }
            }
        } catch (_: Exception) {
            currentlyBlockedApps.remove(packageName)
        }
    }

    override fun onInterrupt() {}

    /**
     * Physical volume key fallback — shows the kiosk tile when hardware buttons work.
     * The ContentObserver (volumeObserver) handles quick-settings slider changes.
     * Always returns false so the volume still changes.
     */
    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null &&
            event.action == KeyEvent.ACTION_DOWN &&
            devs.org.ultrafocus.utils.DeepWorkSessionManager.state.value.phase != SessionPhase.IDLE &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
             event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            val sessionPkg = devs.org.ultrafocus.utils.DeepWorkSessionManager
                .state.value.primaryAppPackage
            kioskOverlayManager.show(alwaysIncludePkg = sessionPkg)
        }
        return false
    }

    override fun onDestroy() {
        super.onDestroy()
        try { contentResolver.unregisterContentObserver(volumeObserver) } catch (_: Exception) {}
        previewClickJob?.cancel()
        timedFeaturesJob?.cancel()
        serviceScope.cancel()
        isServiceReady = false
        currentlyBlockedApps.clear()
        if (::kioskOverlayManager.isInitialized) {
            kioskOverlayManager.hidePersistentTimer()
            kioskOverlayManager.destroy()
        }
        devs.org.ultrafocus.utils.DeepWorkSessionManager.groundTruthProvider = null
        devs.org.ultrafocus.utils.DeepWorkSessionManager.kioskGraceLabelProvider = null
    }
}
