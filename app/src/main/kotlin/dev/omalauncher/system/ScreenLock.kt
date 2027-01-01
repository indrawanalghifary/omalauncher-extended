package dev.omalauncher.system

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.omalauncher.App
import dev.omalauncher.DesktopActivity
import dev.omalauncher.SpotlightActivity
import dev.omalauncher.SpotlightOverlay
import dev.omalauncher.ui.UiControlOverlay
import dev.omalauncher.ui.voice.VoiceOverlay

class ScreenLock : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private var swallowAltSpaceUp = false

    @MainThread
    override fun onServiceConnected() {
        connected = this
        VoiceOverlay.onAccessibilityBound(applicationContext)
        UiControlOverlay.onAccessibilityBound(applicationContext)
    }

    @MainThread
    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) {
            connected = null
            VoiceOverlay.onAccessibilityUnbound(applicationContext)
            UiControlOverlay.onAccessibilityUnbound(applicationContext)
        }
        return super.onUnbind(intent)
    }

    @MainThread
    override fun onDestroy() {
        if (connected === this) {
            connected = null
            VoiceOverlay.onAccessibilityUnbound(applicationContext)
            UiControlOverlay.onAccessibilityUnbound(applicationContext)
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (swallowAltSpaceUp && event.keyCode == KeyEvent.KEYCODE_SPACE && event.action == KeyEvent.ACTION_UP) {
            swallowAltSpaceUp = false
            return true
        }
        val isAltSpace =
            event.keyCode == KeyEvent.KEYCODE_SPACE &&
                event.isAltPressed &&
                !event.isCtrlPressed &&
                !event.isMetaPressed &&
                !event.isShiftPressed
        if (!isAltSpace) return false
        if (DesktopActivity.isForeground || SpotlightOverlay.isShowing || SpotlightActivity.isForeground) {
            return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            swallowAltSpaceUp = true
            val now = SystemClock.uptimeMillis()
            if (now - lastTriggerMs >= DEBOUNCE_MS) {
                lastTriggerMs = now
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    (application as? App)?.runtime?.openSpotlight(caller = this)
                } else {
                    main.post { (application as? App)?.runtime?.openSpotlight(caller = this) }
                }
            }
        }
        return true
    }

    companion object {
        private const val DEBOUNCE_MS = 250L

        private var connected by mutableStateOf<ScreenLock?>(null)

        @Volatile private var declaredHere: Boolean? = null

        @Volatile private var lastTriggerMs = 0L

        val on: Boolean get() = connected != null

        val serviceContext: Context? get() = connected

        fun isEnabled(context: Context): Boolean {
            if (on) return true
            val enabled =
                runCatching {
                    Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                }.getOrNull() ?: return false
            val component = ComponentName(context, ScreenLock::class.java)
            val full = component.flattenToString()
            val shortName = component.flattenToShortString()
            return enabled.split(':').any { it.equals(full, ignoreCase = true) || it.equals(shortName, ignoreCase = true) }
        }

        fun declared(context: Context): Boolean =
            declaredHere ?: runCatching { context.packageManager.getServiceInfo(ComponentName(context, ScreenLock::class.java), 0) }.isSuccess.also { declaredHere = it }

        @MainThread
        fun lock(): Boolean = connected?.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) == true

        fun settings(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
