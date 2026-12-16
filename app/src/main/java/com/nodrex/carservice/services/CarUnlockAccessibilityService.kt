package com.nodrex.carservice.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class CarUnlockAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val BOUNCER_POLL_INTERVAL_MS = 200L
        private const val BOUNCER_POLL_TIMEOUT_MS = 3_000L
        private const val INITIAL_BOUNCER_WAIT_MS = 800L
        private const val TAP_STROKE_DURATION_MS = 70L
        private const val INTER_DIGIT_DELAY_MS = 270L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 1_500L

        @Volatile
        private var instance: CarUnlockAccessibilityService? = null

        fun isServiceConnected(): Boolean = instance != null

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val expectedComponentName = "${context.packageName}/${CarUnlockAccessibilityService::class.java.canonicalName}"
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabledServices.split(':').any { it.equals(expectedComponentName, ignoreCase = true) }
        }

        /**
         * Attempts to automatically unlock the device using the saved PIN from [ObdSettingsRepository]
         * if `isAutoUnlockEnabled == true`.
         */
        suspend fun attemptAutoPinUnlock(context: Context): Boolean {
            val settings = ObdSettingsRepository(context.applicationContext).settingsFlow.first()
            if (!settings.isAutoUnlockEnabled) {
                AppLogger.log("CarUnlockAccessibilityService: Auto-unlock is disabled in Settings")
                return false
            }

            val pin = settings.savedPin.trim()
            if (pin.isEmpty()) {
                AppLogger.log("CarUnlockAccessibilityService: Auto-unlock enabled, but no PIN is saved in Settings")
                return false
            }

            val service = instance
            if (service == null) {
                AppLogger.log(
                    "CarUnlockAccessibilityService: Auto-unlock skipped -> AccessibilityService is not active " +
                        "(enabledInSettings=${isAccessibilityServiceEnabled(context)})"
                )
                return false
            }

            return service.performUnlockSequence(pin)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLogger.init(applicationContext)
        instance = this
        val info = serviceInfo
        val caps = info?.capabilities ?: 0
        val canGestures = (caps and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        val canRetrieveContent = (caps and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) != 0
        AppLogger.log(
            "CarUnlockAccessibilityService: Service connected and ready | " +
                "device=${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), " +
                "canGestures=$canGestures, canRetrieveContent=$canRetrieveContent, flags=0x${Integer.toHexString(info?.flags ?: 0)}"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand unlock is triggered directly by RouterActivity via attemptAutoPinUnlock()
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        AppLogger.log("CarUnlockAccessibilityService: Service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun performUnlockSequence(pin: String): Boolean {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val displayMetrics = resources.displayMetrics

        AppLogger.log(
            "CarUnlockAccessibilityService: === Starting auto-PIN unlock (${pin.length} digits) | " +
                "device=${Build.MANUFACTURER} ${Build.MODEL} SDK=${Build.VERSION.SDK_INT}, " +
                "screenInteractive=${powerManager.isInteractive}, " +
                "isKeyguardLocked=${keyguardManager.isKeyguardLocked}, " +
                "isDeviceLocked=${keyguardManager.isDeviceLocked}, " +
                "screen=${displayMetrics.widthPixels}x${displayMetrics.heightPixels} ==="
        )
        logActiveWindowsSummary("UnlockStart")

        if (!keyguardManager.isKeyguardLocked && !keyguardManager.isDeviceLocked) {
            AppLogger.log("CarUnlockAccessibilityService: Device is already unlocked")
            return true
        }

        // Step 1: Give requestDismissKeyguard()'s bouncer animation a brief window to appear
        var bouncerReady = waitForPinPadReady(timeoutMs = INITIAL_BOUNCER_WAIT_MS)

        // Step 2: Multi-zone fast upward flings (avoiding Pixel's center under-display fingerprint sensor)
        // Attempt 1: Right side (x=78%, y=84% -> 20%, brisk 180ms fling)
        if (!bouncerReady) {
            AppLogger.log("CarUnlockAccessibilityService: PIN bouncer not visible yet -> Attempt 1: right-side fast fling (avoiding center fingerprint sensor)...")
            val swipe1 = performSwipeUpToBouncer(xFraction = 0.78f, startYFraction = 0.84f, endYFraction = 0.20f, durationMs = 180L, label = "RightFastFling")
            AppLogger.log("CarUnlockAccessibilityService: Attempt 1 swipe completed=$swipe1 -> polling up to 2200ms...")
            bouncerReady = waitForPinPadReady(timeoutMs = 2_200L)
        }

        // Attempt 2: Left side (x=22%, y=76% -> 18%, brisk 160ms fling)
        if (!bouncerReady) {
            logActiveWindowsSummary("BouncerNotReadyAfterSwipe1")
            AppLogger.log("CarUnlockAccessibilityService: PIN bouncer still not ready -> Attempt 2: left-side fast fling...")
            val swipe2 = performSwipeUpToBouncer(xFraction = 0.22f, startYFraction = 0.76f, endYFraction = 0.18f, durationMs = 160L, label = "LeftFastFling")
            AppLogger.log("CarUnlockAccessibilityService: Attempt 2 swipe completed=$swipe2 -> polling up to 2000ms...")
            bouncerReady = waitForPinPadReady(timeoutMs = 2_000L)
        }

        // Attempt 3: Very bottom edge below fingerprint sensor (x=50%, y=95% -> 22%, 180ms fling)
        if (!bouncerReady) {
            logActiveWindowsSummary("BouncerNotReadyAfterSwipe2")
            AppLogger.log("CarUnlockAccessibilityService: PIN bouncer still not ready -> Attempt 3: bottom-edge upward fling...")
            val swipe3 = performSwipeUpToBouncer(xFraction = 0.50f, startYFraction = 0.95f, endYFraction = 0.22f, durationMs = 180L, label = "BottomEdgeFling")
            AppLogger.log("CarUnlockAccessibilityService: Attempt 3 swipe completed=$swipe3 -> polling up to 2000ms...")
            bouncerReady = waitForPinPadReady(timeoutMs = 2_000L)
        }

        if (!bouncerReady) {
            logActiveWindowsSummary("BouncerFailedToAppear")
            logSystemUiClickableNodes("BouncerFailedToAppear")
            AppLogger.log("CarUnlockAccessibilityService: ERROR - PIN pad did not appear after 3 swipe attempts; aborting digit taps")
            return false
        }

        // Small settle delay so bouncer slide-in animation finishes and bounds stabilize
        delay(200)

        val initialPinEntryState = describePinEntryState(getAllWindowRoots())
        AppLogger.log("CarUnlockAccessibilityService: PIN pad READY! Initial pinEntry -> $initialPinEntryState")

        // Step 3: Tap each digit using real touch coordinates via dispatchGesture()
        var allDigitsEntered = true
        for ((index, digitChar) in pin.withIndex()) {
            if (!keyguardManager.isKeyguardLocked && !keyguardManager.isDeviceLocked) {
                AppLogger.log("CarUnlockAccessibilityService: Device unlocked early before Digit #${index + 1}")
                break
            }

            val currentRoots = getAllWindowRoots()
            val match = findDigitNodeWithBounds(currentRoots, digitChar)
            if (match == null) {
                AppLogger.log("CarUnlockAccessibilityService: Digit #${index + 1} -> NOT FOUND on PIN pad!")
                logActiveWindowsSummary("Digit${index + 1}NotFound")
                allDigitsEntered = false
                break
            }

            val (node, rect) = match
            val maskedId = maskDigit(node.viewIdResourceName, digitChar)
            val maskedDesc = maskDigit(node.contentDescription?.toString(), digitChar)
            val cx = rect.exactCenterX()
            val cy = rect.exactCenterY()

            // Primary method: real touch gesture via dispatchGesture() on exact node center
            val gestureSuccess = performTapAt(cx, cy)
            var fallbackClickUsed = false
            var tapSucceeded = gestureSuccess

            if (!gestureSuccess) {
                fallbackClickUsed = true
                tapSucceeded = performAccessibilityClickFallback(node)
            }

            delay(INTER_DIGIT_DELAY_MS)

            val postPinEntryState = describePinEntryState(getAllWindowRoots())
            AppLogger.log(
                "CarUnlockAccessibilityService: Digit #${index + 1} -> " +
                    "pkg=${node.packageName}, resId=$maskedId, cls=${node.className}, " +
                    "desc='$maskedDesc', bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}], " +
                    "tap=(${cx.toInt()},${cy.toInt()}), gestureOk=$gestureSuccess, " +
                    "fallbackClick=$fallbackClickUsed, ok=$tapSucceeded | pinEntry: $postPinEntryState"
            )

            if (!tapSucceeded) {
                allDigitsEntered = false
                break
            }
        }

        // Fallback: Only try EditText ACTION_SET_TEXT if digit buttons couldn't be tapped at all
        if (!allDigitsEntered) {
            val currentRoots = getAllWindowRoots()
            val textSet = trySetPinInEditText(currentRoots, pin)
            if (textSet) {
                AppLogger.log("CarUnlockAccessibilityService: Fallback entered PIN into EditText field")
                allDigitsEntered = true
            }
        }

        // Step 4: Tap Enter / OK key via dispatchGesture() if keyguard didn't auto-confirm
        delay(200)
        if (keyguardManager.isKeyguardLocked || keyguardManager.isDeviceLocked) {
            val currentRoots = getAllWindowRoots()
            val enterMatch = findEnterKeyWithBounds(currentRoots)
            if (enterMatch != null) {
                val (enterNode, enterRect) = enterMatch
                val ecx = enterRect.exactCenterX()
                val ecy = enterRect.exactCenterY()
                val enterGestureOk = performTapAt(ecx, ecy)
                var enterFallback = false
                var enterOk = enterGestureOk
                if (!enterGestureOk) {
                    enterFallback = true
                    enterOk = performAccessibilityClickFallback(enterNode)
                }
                AppLogger.log(
                    "CarUnlockAccessibilityService: Enter/OK key -> " +
                        "pkg=${enterNode.packageName}, resId=${enterNode.viewIdResourceName}, " +
                        "cls=${enterNode.className}, desc='${enterNode.contentDescription}', " +
                        "bounds=[${enterRect.left},${enterRect.top},${enterRect.right},${enterRect.bottom}], " +
                        "tap=(${ecx.toInt()},${ecy.toInt()}), gestureOk=$enterGestureOk, " +
                        "fallbackClick=$enterFallback, ok=$enterOk"
                )
            } else {
                AppLogger.log("CarUnlockAccessibilityService: Enter/OK key not found (device may use auto-confirm or different view ID)")
                logSystemUiClickableNodes("EnterKeyNotFound")
            }
        } else {
            AppLogger.log("CarUnlockAccessibilityService: Keyguard already dismissed before Enter/OK tap (auto-confirm)")
        }

        // Step 5: Poll up to 1.6s for SystemUI keyguard dismissal to complete
        var verifyAttempt = 0
        while (verifyAttempt < 8 && (keyguardManager.isKeyguardLocked || keyguardManager.isDeviceLocked)) {
            delay(200)
            verifyAttempt++
        }

        val unlocked = !keyguardManager.isDeviceLocked && !keyguardManager.isKeyguardLocked
        val finalPinEntry = if (!unlocked) describePinEntryState(getAllWindowRoots()) else "dismissed"
        if (!unlocked) {
            logActiveWindowsSummary("UnlockFailedFinal")
            logSystemUiClickableNodes("UnlockFailedFinal")
        }
        AppLogger.log(
            "CarUnlockAccessibilityService: === Auto-PIN unlock finished -> unlocked=$unlocked " +
                "(isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked}, " +
                "finalPinEntry=$finalPinEntry) ==="
        )
        return unlocked
    }

    /**
     * Polls window roots every 200ms until keyguard PIN pad buttons ('1', '5', '9') are visible
     * with valid non-empty on-screen bounds.
     */
    private suspend fun waitForPinPadReady(timeoutMs: Long): Boolean {
        var elapsed = 0L
        var lastSignature = ""
        while (elapsed <= timeoutMs) {
            val roots = getAllWindowRoots()
            val key1 = findDigitNodeWithBounds(roots, '1')
            val key5 = findDigitNodeWithBounds(roots, '5')
            val key9 = findDigitNodeWithBounds(roots, '9')

            val sig = "roots=${roots.size},k1=${key1 != null},k5=${key5 != null},k9=${key9 != null}"
            if (sig != lastSignature) {
                AppLogger.log("CarUnlockAccessibilityService: Bouncer poll @ ${elapsed}ms -> $sig")
                lastSignature = sig
            }

            if (key1 != null && key5 != null && key9 != null) {
                AppLogger.log(
                    "CarUnlockAccessibilityService: PIN pad detected at ${elapsed}ms " +
                        "(k1=${key1.second.toShortString()}, k5=${key5.second.toShortString()}, k9=${key9.second.toShortString()})"
                )
                return true
            }
            if (elapsed >= timeoutMs) break
            delay(BOUNCER_POLL_INTERVAL_MS)
            elapsed += BOUNCER_POLL_INTERVAL_MS
        }
        return false
    }

    private fun getAllWindowRoots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        try {
            // Put SystemUI / Keyguard windows FIRST so we always prioritize lock-screen views
            val sortedWindows = windows?.sortedByDescending { window ->
                val pkg = window.root?.packageName?.toString() ?: ""
                if (pkg == SYSTEM_UI_PACKAGE) 1 else 0
            }
            sortedWindows?.forEach { window ->
                window.root?.let { result.add(it) }
            }
        } catch (_: Throwable) {
        }
        if (result.isEmpty()) {
            rootInActiveWindow?.let { result.add(it) }
        }
        return result
    }

    private fun findDigitNodeWithBounds(
        roots: List<AccessibilityNodeInfo>,
        digit: Char
    ): Pair<AccessibilityNodeInfo, Rect>? {
        val digitStr = digit.toString()
        val expectedIdSuffixes = listOf(
            "key$digitStr",
            "digit_$digitStr",
            "numpad_key_$digitStr",
            "pin_key_$digitStr"
        )

        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels

        fun isValidOnScreenBounds(node: AccessibilityNodeInfo): Rect? {
            if (!node.isVisibleToUser) return null
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.isEmpty || rect.width() <= 0 || rect.height() <= 0) return null
            if (rect.exactCenterX() <= 0f || rect.exactCenterY() <= 0f) return null
            if (rect.exactCenterX() >= screenWidth || rect.exactCenterY() >= screenHeight) return null
            return rect
        }

        // Pass 1: Strict viewIdResourceName match inside SystemUI across ALL windows first
        for (root in roots) {
            val bySystemUiId = findNodeBFS(root) { node ->
                val pkg = node.packageName?.toString() ?: ""
                val resId = node.viewIdResourceName?.lowercase() ?: ""
                pkg == SYSTEM_UI_PACKAGE &&
                    expectedIdSuffixes.any { suffix -> resId.endsWith("/$suffix") || resId.endsWith(":id/$suffix") } &&
                    isValidOnScreenBounds(node) != null
            }
            if (bySystemUiId != null) {
                val rect = isValidOnScreenBounds(bySystemUiId)
                if (rect != null) return bySystemUiId to rect
            }
        }

        // Pass 2: Any package viewIdResourceName match with valid bounds
        for (root in roots) {
            val byAnyId = findNodeBFS(root) { node ->
                val resId = node.viewIdResourceName?.lowercase() ?: ""
                expectedIdSuffixes.any { suffix -> resId.endsWith("/$suffix") || resId.endsWith(":id/$suffix") } &&
                    isValidOnScreenBounds(node) != null
            }
            if (byAnyId != null) {
                val rect = isValidOnScreenBounds(byAnyId)
                if (rect != null) return byAnyId to rect
            }
        }

        // Pass 3: Fallback text/contentDescription match ONLY inside SystemUI and in the lower 70%
        // of the screen (to never accidentally match the lock-screen clock or status bar!)
        val minBouncerY = (screenHeight * 0.30f).toInt()
        for (root in roots) {
            val byText = findNodeBFS(root) { node ->
                val pkg = node.packageName?.toString() ?: ""
                if (pkg != SYSTEM_UI_PACKAGE) return@findNodeBFS false
                val rect = isValidOnScreenBounds(node) ?: return@findNodeBFS false
                if (rect.top < minBouncerY) return@findNodeBFS false

                val text = node.text?.toString()?.trim() ?: ""
                val desc = node.contentDescription?.toString()?.trim() ?: ""
                val matchesDigit = text == digitStr ||
                    (text.startsWith(digitStr) && text.length <= 6 && text.drop(1).all { !it.isDigit() }) ||
                    desc == digitStr ||
                    desc.startsWith("$digitStr ") ||
                    desc.startsWith("$digitStr,")

                matchesDigit && (node.isClickable || node.parent?.isClickable == true)
            }
            if (byText != null) {
                val target = if (byText.isClickable) byText else (byText.parent ?: byText)
                val rect = isValidOnScreenBounds(target) ?: isValidOnScreenBounds(byText)
                if (rect != null) return target to rect
            }
        }

        return null
    }

    private fun findEnterKeyWithBounds(
        roots: List<AccessibilityNodeInfo>
    ): Pair<AccessibilityNodeInfo, Rect>? {
        val enterIdSuffixes = listOf("key_enter", "key_ok", "enter", "ok", "confirm", "done")
        val enterLabels = listOf("enter", "ok", "done", "unlock", "confirm")

        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels

        fun isValidOnScreenBounds(node: AccessibilityNodeInfo): Rect? {
            if (!node.isVisibleToUser) return null
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.isEmpty || rect.width() <= 0 || rect.height() <= 0) return null
            if (rect.exactCenterX() <= 0f || rect.exactCenterY() <= 0f) return null
            if (rect.exactCenterX() >= screenWidth || rect.exactCenterY() >= screenHeight) return null
            return rect
        }

        // Pass 1: Strict viewIdResourceName inside SystemUI
        for (root in roots) {
            val byId = findNodeBFS(root) { candidate ->
                val pkg = candidate.packageName?.toString() ?: ""
                val resId = candidate.viewIdResourceName?.lowercase() ?: ""
                pkg == SYSTEM_UI_PACKAGE &&
                    enterIdSuffixes.any { suffix -> resId.endsWith("/$suffix") || resId.endsWith(":id/$suffix") } &&
                    isValidOnScreenBounds(candidate) != null
            }
            if (byId != null) {
                val rect = isValidOnScreenBounds(byId)
                if (rect != null) return byId to rect
            }
        }

        // Pass 2: Fallback by contentDescription / text inside SystemUI lower 70%
        val minBouncerY = (screenHeight * 0.30f).toInt()
        for (root in roots) {
            val byLabel = findNodeBFS(root) { candidate ->
                val pkg = candidate.packageName?.toString() ?: ""
                if (pkg != SYSTEM_UI_PACKAGE) return@findNodeBFS false
                val rect = isValidOnScreenBounds(candidate) ?: return@findNodeBFS false
                if (rect.top < minBouncerY) return@findNodeBFS false

                val text = candidate.text?.toString()?.trim()?.lowercase() ?: ""
                val desc = candidate.contentDescription?.toString()?.trim()?.lowercase() ?: ""
                text in enterLabels || desc in enterLabels
            }
            if (byLabel != null) {
                val rect = isValidOnScreenBounds(byLabel)
                if (rect != null) return byLabel to rect
            }
        }
        return null
    }

    private fun describePinEntryState(roots: List<AccessibilityNodeInfo>): String {
        val entryIdSuffixes = listOf("pinentry", "passwordentry", "simpinentry")
        for (root in roots) {
            val entryNode = findNodeBFS(root) { candidate ->
                val pkg = candidate.packageName?.toString() ?: ""
                val resId = candidate.viewIdResourceName?.lowercase() ?: ""
                pkg == SYSTEM_UI_PACKAGE && (
                    entryIdSuffixes.any { suffix -> resId.endsWith("/$suffix") || resId.endsWith(":id/$suffix") } ||
                        candidate.isPassword
                    )
            }
            if (entryNode != null) {
                val textLen = entryNode.text?.length ?: 0
                val descLen = entryNode.contentDescription?.length ?: 0
                val childCount = entryNode.childCount
                return "resId=${entryNode.viewIdResourceName}, cls=${entryNode.className}, " +
                    "textLen=$textLen, descLen=$descLen, children=$childCount, isPassword=${entryNode.isPassword}"
            }
        }
        return "notFound"
    }

    private fun logActiveWindowsSummary(tag: String) {
        try {
            val windowList = windows ?: emptyList()
            val summary = windowList.joinToString("; ") { w ->
                val r = w.root
                val rect = Rect()
                w.getBoundsInScreen(rect)
                "type=${w.type},pkg=${r?.packageName},title=${w.title},focused=${w.isFocused},bounds=${rect.toShortString()}"
            }
            AppLogger.log("CarUnlockAccessibilityService [$tag]: Active windows (${windowList.size}) -> [$summary]")
        } catch (e: Throwable) {
            AppLogger.log("CarUnlockAccessibilityService [$tag]: Could not inspect windows (${e.message})")
        }
    }

    /**
     * Logs visible SystemUI nodes with resource IDs (safe: does not log any PIN text values)
     * so we can inspect exact keyguard bouncer IDs/bounds if unlock fails.
     */
    private fun logSystemUiClickableNodes(tag: String) {
        try {
            val roots = getAllWindowRoots().filter { it.packageName?.toString() == SYSTEM_UI_PACKAGE }
            val items = mutableListOf<String>()
            for (root in roots) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                while (queue.isNotEmpty() && items.size < 40) {
                    val node = queue.removeFirst()
                    val resId = node.viewIdResourceName
                    if (node.isVisibleToUser && (!resId.isNullOrBlank() || node.isClickable)) {
                        val rect = Rect()
                        node.getBoundsInScreen(rect)
                        if (!rect.isEmpty) {
                            val shortId = (resId?.substringAfterLast('/') ?: "noId").replace(Regex("[0-9]"), "X")
                            val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
                            val safeDesc = (node.contentDescription?.toString() ?: "")
                                .replace(Regex("[0-9]"), "X")
                                .take(20)
                            items.add("$shortId($cls,click=${node.isClickable},en=${node.isEnabled},desc='$safeDesc',${rect.toShortString()})")
                        }
                    }
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let { queue.add(it) }
                    }
                }
            }
            AppLogger.log("CarUnlockAccessibilityService [$tag]: SystemUI nodes (${items.size}) -> ${items.joinToString(", ")}")
        } catch (e: Throwable) {
            AppLogger.log("CarUnlockAccessibilityService [$tag]: Failed dumping SystemUI nodes (${e.message})")
        }
    }

    private fun maskDigit(value: String?, digit: Char): String {
        if (value == null) return "null"
        return value.replace(digit, 'X')
    }

    private fun trySetPinInEditText(roots: List<AccessibilityNodeInfo>, pin: String): Boolean {
        for (root in roots) {
            val editNode = findNodeBFS(root) { candidate ->
                candidate.isEditable || candidate.className?.toString()?.contains("EditText", ignoreCase = true) == true
            }
            if (editNode != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, pin)
                }
                if (editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return true
                }
            }
        }
        return false
    }

    private fun performAccessibilityClickFallback(node: AccessibilityNodeInfo): Boolean {
        var clickable: AccessibilityNodeInfo? = node
        var depth = 0
        while (clickable != null && depth < 3) {
            if (clickable.isClickable && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            clickable = clickable.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private suspend fun performTapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_STROKE_DURATION_MS))
            .build()
        return dispatchGestureAndAwait(gesture)
    }

    private suspend fun performSwipeUpToBouncer(
        xFraction: Float = 0.78f,
        startYFraction: Float = 0.84f,
        endYFraction: Float = 0.20f,
        durationMs: Long = 180L,
        label: String = "SwipeUp"
    ): Boolean {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * xFraction
        val startY = metrics.heightPixels * startYFraction
        val endY = metrics.heightPixels * endYFraction

        AppLogger.log(
            "CarUnlockAccessibilityService [$label]: Swipe-up coordinates=(${x.toInt()}, ${startY.toInt()} -> ${endY.toInt()}, ${durationMs}ms)"
        )
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGestureAndAwait(gesture)
    }

    private suspend fun dispatchGestureAndAwait(gesture: GestureDescription): Boolean {
        val startMs = System.currentTimeMillis()
        val result = withTimeoutOrNull(GESTURE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            AppLogger.log("CarUnlockAccessibilityService: dispatchGesture -> onCancelled by OS after ${System.currentTimeMillis() - startMs}ms")
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    mainHandler
                )
                if (!dispatched) {
                    AppLogger.log("CarUnlockAccessibilityService: dispatchGesture returned FALSE synchronously")
                    if (cont.isActive) cont.resume(false)
                }
            }
        }
        if (result == null) {
            AppLogger.log("CarUnlockAccessibilityService: dispatchGesture callback TIMED OUT after ${GESTURE_CALLBACK_TIMEOUT_MS}ms")
        }
        return result ?: false
    }

    private fun findNodeBFS(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (predicate(current)) {
                return current
            }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }
}
