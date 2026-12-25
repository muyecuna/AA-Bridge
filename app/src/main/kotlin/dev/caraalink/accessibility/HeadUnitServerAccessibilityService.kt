package dev.caraalink.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * Mirror-mode touch replay only: car touches are replayed on the phone
 * screen as accessibility gestures, and the car's Back key becomes a phone
 * Back press. Ported from upstream CarAALink (GPL-3.0), trimmed to the
 * gesture/back parts -- upstream's Android Auto head-unit-server automation
 * is not included (AA Bridge starts that server by hand).
 */
class HeadUnitServerAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HeadUnitServerAccessibilityService? = null

        /** True when the user has switched this service on in system settings. */
        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val mine = ComponentName(context, HeadUnitServerAccessibilityService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == mine }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    fun backOnPhone() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /** Replays a car tap/swipe on the phone screen while mirroring. */
    fun dispatchStroke(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = android.graphics.Path().apply {
            moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
            lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }
}
