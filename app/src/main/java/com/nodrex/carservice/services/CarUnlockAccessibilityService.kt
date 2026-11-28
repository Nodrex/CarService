package com.nodrex.carservice.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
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

class CarUnlockAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    companion object {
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
        AppLogger.log("CarUnlockAccessibilityService: Service connected and ready")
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
        if (!keyguardManager.isKeyguardLocked && !keyguardManager.isDeviceLocked) {
            AppLogger.log("CarUnlockAccessibilityService: Device is already unlocked")
            return true
        }

        AppLogger.log("CarUnlockAccessibilityService: Starting auto-PIN unlock sequence (${pin.length} digits)...")

        // Step 1: Check if PIN pad digits are already visible; if not, perform an upward swipe to reveal the PIN pad
        if (!isPinPadVisible()) {
            AppLogger.log("CarUnlockAccessibilityService: PIN pad not yet visible -> swiping up on lock screen to reveal bouncer...")
            performSwipeUpToBouncer()
            delay(750)
        }

        // Step 2: Wait up to 1.5s for the PIN pad or password entry node to appear
        var roots = getAllWindowRoots()
        var retries = 0
        while (!isPinPadVisible(roots) && retries < 5) {
            delay(300)
            roots = getAllWindowRoots()
            retries++
        }

        // Step 3: Enter each digit of the PIN
        var allDigitsEntered = true
        for ((index, digitChar) in pin.withIndex()) {
            val currentRoots = getAllWindowRoots()
            val clicked = clickDigitOnPinPad(currentRoots, digitChar)
            AppLogger.log("CarUnlockAccessibilityService: Digit #${index + 1} -> clicked=$clicked")
            if (!clicked) {
                allDigitsEntered = false
                break
            }
            delay(140)
        }

        // Fallback: If individual digit buttons couldn't be clicked, try setting text on an EditText PIN field
        if (!allDigitsEntered) {
            val currentRoots = getAllWindowRoots()
            val textSet = trySetPinInEditText(currentRoots, pin)
            if (textSet) {
                AppLogger.log("CarUnlockAccessibilityService: Entered PIN directly into EditText field")
                allDigitsEntered = true
            }
        }

        // Step 4: Click Enter / OK button if the lock screen doesn't auto-submit on the last digit
        delay(250)
        if (keyguardManager.isKeyguardLocked || keyguardManager.isDeviceLocked) {
            val currentRoots = getAllWindowRoots()
            val enterClicked = clickEnterOrConfirmKey(currentRoots)
            AppLogger.log("CarUnlockAccessibilityService: Clicked Enter/OK key = $enterClicked")
        }

        // Step 5: Wait up to 1.2s for the keyguard to finish dismissing
        var verifyAttempt = 0
        while (verifyAttempt < 6 && (keyguardManager.isKeyguardLocked || keyguardManager.isDeviceLocked)) {
            delay(200)
            verifyAttempt++
        }

        val unlocked = !keyguardManager.isDeviceLocked && !keyguardManager.isKeyguardLocked
        AppLogger.log(
            "CarUnlockAccessibilityService: Auto-PIN unlock finished -> unlocked=$unlocked " +
                "(isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked})"
        )
        return unlocked
    }

    private fun getAllWindowRoots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows?.forEach { window ->
                window.root?.let { result.add(it) }
            }
        } catch (_: Throwable) {
        }
        if (result.isEmpty()) {
            rootInActiveWindow?.let { result.add(it) }
        }
        return result
    }

    private fun isPinPadVisible(roots: List<AccessibilityNodeInfo> = getAllWindowRoots()): Boolean {
        return findDigitNode(roots, '1') != null && findDigitNode(roots, '5') != null
    }

    private fun clickDigitOnPinPad(roots: List<AccessibilityNodeInfo>, digit: Char): Boolean {
        val node = findDigitNode(roots, digit) ?: return false
        return clickNodeOrTapBounds(node)
    }

    private fun findDigitNode(roots: List<AccessibilityNodeInfo>, digit: Char): AccessibilityNodeInfo? {
        val digitStr = digit.toString()
        val expectedIdSuffixes = listOf(
            "key$digitStr",
            "digit_$digitStr",
            "numpad_key_$digitStr",
            "pin_key_$digitStr"
        )

        for (root in roots) {
            // 1. Match by viewIdResourceName (e.g. com.android.systemui:id/key1)
            val byId = findNodeBFS(root) { node ->
                val resId = node.viewIdResourceName?.lowercase() ?: ""
                expectedIdSuffixes.any { suffix -> resId.endsWith("/$suffix") || resId.endsWith(":id/$suffix") }
            }
            if (byId != null) return byId

            // 2. Match by exact text or leading digit (e.g. "1" or "2 ABC") or contentDescription
            val byText = findNodeBFS(root) { node ->
                val text = node.text?.toString()?.trim() ?: ""
                val desc = node.contentDescription?.toString()?.trim() ?: ""
                text == digitStr ||
                    (text.startsWith(digitStr) && text.length <= 6 && text.drop(1).all { !it.isDigit() }) ||
                    desc == digitStr ||
                    desc.startsWith("$digitStr ")
            }
            if (byText != null) return byText
        }
        return null
    }

    private fun clickEnterOrConfirmKey(roots: List<AccessibilityNodeInfo>): Boolean {
        val enterIdSuffixes = listOf("key_enter", "enter", "ok", "confirm", "done")
        val enterLabels = listOf("enter", "ok", "done", "unlock")

        for (root in roots) {
            val node = findNodeBFS(root) { candidate ->
                val resId = candidate.viewIdResourceName?.lowercase() ?: ""
                val text = candidate.text?.toString()?.trim()?.lowercase() ?: ""
                val desc = candidate.contentDescription?.toString()?.trim()?.lowercase() ?: ""

                enterIdSuffixes.any { suffix -> resId.endsWith("/$suffix") || resId.endsWith(":id/$suffix") } ||
                    text in enterLabels ||
                    desc in enterLabels
            }
            if (node != null && clickNodeOrTapBounds(node)) {
                return true
            }
        }
        return false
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

    private fun clickNodeOrTapBounds(node: AccessibilityNodeInfo): Boolean {
        var clickable: AccessibilityNodeInfo? = node
        var depth = 0
        while (clickable != null && depth < 3) {
            if (clickable.isClickable && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            clickable = clickable.parent
            depth++
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
            return performTapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return false
    }

    private fun performTapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun performSwipeUpToBouncer() {
        val metrics = resources.displayMetrics
        val centerX = metrics.widthPixels / 2f
        val startY = metrics.heightPixels * 0.80f
        val endY = metrics.heightPixels * 0.25f

        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 250L))
            .build()
        dispatchGesture(gesture, null, null)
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
