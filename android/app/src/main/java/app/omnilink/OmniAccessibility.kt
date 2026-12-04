package app.omnilink

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch

/**
 * User-enabled Android accessibility bridge.
 *
 * Android requires the device owner to enable this service in Settings.
 * Gestures and text changes are dispatched only after that explicit opt-in.
 */
class OmniAccessibility : AccessibilityService() {
    companion object {
        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        private var active: OmniAccessibility? = null

        fun tap(x: Float, y: Float): Boolean =
            active?.dispatchTap(x, y) ?: throw IllegalStateException("ต้องเปิด Accessibility ของ OmniLink ก่อน")

        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean =
            active?.dispatchSwipe(x1, y1, x2, y2, durationMs)
                ?: throw IllegalStateException("ต้องเปิด Accessibility ของ OmniLink ก่อน")

        fun typeText(text: String): Boolean =
            active?.setFocusedText(text) ?: throw IllegalStateException("ต้องเปิด Accessibility ของ OmniLink ก่อน")

        fun key(name: String): Boolean =
            active?.performKey(name) ?: throw IllegalStateException("ต้องเปิด Accessibility ของ OmniLink ก่อน")

        fun openTarget(target: String, browserPackage: String? = null): Boolean =
            active?.launchTarget(target, browserPackage)
                ?: throw IllegalStateException("ต้องเปิด Accessibility ของ OmniLink ก่อน")
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
        isConnected = true
        serviceInfo = serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event contents are collected or stored.
    }

    override fun onInterrupt() {
        // There is no continuous event processing to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (active === this) {
            active = null
            isConnected = false
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (active === this) {
            active = null
            isConnected = false
        }
        super.onDestroy()
    }

    private fun <T> onMain(action: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val task = FutureTask<T> { action() }
        mainHandler.post(task)
        return task.get(5, TimeUnit.SECONDS)
    }

    private fun dispatch(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(50, 10_000))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)

        mainHandler.post {
            try {
                accepted.set(dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        completed.set(true)
                        finished.countDown()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription) {
                        finished.countDown()
                    }
                }, mainHandler))
            } finally {
                started.countDown()
                if (!accepted.get()) finished.countDown()
            }
        }

        if (!started.await(3, TimeUnit.SECONDS) || !accepted.get()) return false
        return finished.await(12, TimeUnit.SECONDS) && completed.get()
    }

    private fun dispatchTap(x: Float, y: Float): Boolean {
        require(x in 0f..20_000f && y in 0f..20_000f) { "พิกัดแตะอยู่นอกช่วงที่รองรับ" }
        val path = Path().apply { moveTo(x, y) }
        return dispatch(path, 90L)
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        require(listOf(x1, y1, x2, y2).all { it in 0f..20_000f }) { "พิกัดปัดอยู่นอกช่วงที่รองรับ" }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatch(path, durationMs)
    }

    private fun setFocusedText(value: String): Boolean = onMain {
        require(value.length <= 4_000) { "ข้อความยาวเกิน 4,000 ตัวอักษร" }
        val root = rootInActiveWindow ?: return@onMain false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = if (focused?.isEditable == true) focused else findFocusedEditable(root, 0)
        if (target == null || !target.isEditable) return@onMain false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFocusedEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 40) return null
        if (node.isEditable && node.isFocused) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findFocusedEditable(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun performKey(name: String): Boolean = onMain {
        val action = when (name.uppercase()) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> throw IllegalArgumentException("ปุ่มที่รองรับ: BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS")
        }
        performGlobalAction(action)
    }

    private fun launchTarget(target: String, browserPackage: String?): Boolean = onMain {
        val value = target.trim()
        require(value.isNotEmpty() && value.length <= 2_048) { "ปลายทางไม่ถูกต้อง" }
        val intent = if (value.startsWith("https://", true) || value.startsWith("http://", true)) {
            val uri = Uri.parse(value)
            require(uri.scheme == "https" || uri.scheme == "http") { "รองรับเฉพาะ URL http/https" }
            Intent(Intent.ACTION_VIEW, uri).apply {
                if (!browserPackage.isNullOrBlank()) setPackage(browserPackage)
            }
        } else {
            require(value.matches(Regex("[A-Za-z0-9_.]+"))) { "ชื่อแพ็กเกจไม่ถูกต้อง" }
            packageManager.getLaunchIntentForPackage(value) ?: return@onMain false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        true
    }
}
