package dev.omalauncher.ui.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.omalauncher.InstantActivity
import dev.omalauncher.R
import dev.omalauncher.Runtime
import dev.omalauncher.VoiceActivity
import dev.omalauncher.linux.JobState
import dev.omalauncher.linux.LinuxState
import dev.omalauncher.system.AppLanguage
import dev.omalauncher.system.ScreenLock
import dev.omalauncher.system.declares
import dev.omalauncher.system.hasPermission
import dev.omalauncher.ui.CodeBlock
import dev.omalauncher.ui.Icons
import dev.omalauncher.ui.LauncherStyle
import dev.omalauncher.ui.LeftToRight
import dev.omalauncher.ui.Mono
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.TextSize
import dev.omalauncher.ui.card
import dev.omalauncher.ui.home.MicIcon
import dev.omalauncher.ui.home.VoiceIcon
import dev.omalauncher.voice.Act
import dev.omalauncher.voice.OnlineVoiceStore
import dev.omalauncher.voice.Speech
import dev.omalauncher.voice.SttMode
import dev.omalauncher.voice.TtsMode
import dev.omalauncher.voice.VoiceSession
import dev.omalauncher.voice.VoiceSession.Phase
import kotlinx.coroutines.delay

object VoiceOverlay {
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var owner: OverlayOwner? = null
    private var activeRuntime: Runtime? = null
    private var screenWidth = 0
    private var screenHeight = 0
    private var lastX: Int? = null
    private var lastY: Int? = null
    private var preTypingY: Int? = null
    private var typingActive = false
    private var onExitTyping: (() -> Unit)? = null
    private var usingAccessibilityOverlay = false
    private var lastDisplayId: Int = Display.DEFAULT_DISPLAY
    private var lastExpanded: Boolean = false
    private var restoreRuntime: Runtime? = null
    private var restoreDisplayId: Int = Display.DEFAULT_DISPLAY
    private var restoreExpanded: Boolean = false
    private var pendingAccessibilityUpgrade: Boolean = false

    var isShowing by mutableStateOf(false)
        private set

    var isHidden by mutableStateOf(false)
        private set

    var windowFocused by mutableStateOf(false)
        private set

    var collapsedForPermission by mutableStateOf(false)
        private set

    var uiControlActive by mutableStateOf(false)
        private set

    var uiPermissionPending by mutableStateOf(false)
        private set

    fun syncUiControlState(
        active: Boolean,
        permissionPending: Boolean,
    ) {
        uiControlActive = active
        uiPermissionPending = permissionPending
        collapsedForPermission = permissionPending
    }

    fun canShow(context: Context): Boolean =
        ScreenLock.serviceContext != null ||
            (context.declares(Manifest.permission.SYSTEM_ALERT_WINDOW) && Settings.canDrawOverlays(context))

    fun onAccessibilityUnbound(context: Context? = null) {
        if (!isShowing || !usingAccessibilityOverlay) return
        val rt = activeRuntime ?: return dismiss(context)
        val appCtx = context?.applicationContext ?: return dismiss(null)
        val stillEnabled = ScreenLock.isEnabled(appCtx)
        val savedDisplay = lastDisplayId
        val savedExpanded = lastExpanded
        val wasHidden = isHidden
        detachViewOnly()
        if (appCtx.declares(Manifest.permission.SYSTEM_ALERT_WINDOW) && Settings.canDrawOverlays(appCtx)) {
            val reattached =
                tryShow(
                    appCtx = appCtx,
                    runtime = rt,
                    targetDisplayId = savedDisplay,
                    sourceCtx = appCtx,
                    windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    reattach = true,
                    initialExpanded = savedExpanded,
                )
            if (reattached) {
                isHidden = wasHidden
                rootView?.visibility = if (wasHidden) View.GONE else View.VISIBLE
                pendingAccessibilityUpgrade = stillEnabled
                restoreRuntime = null
                Log.i(TAG, "overlay fell back to app overlay while accessibility unbound upgrade=$stillEnabled")
                return
            }
        }
        isShowing = false
        isHidden = false
        activeRuntime = null
        if (stillEnabled) {
            restoreRuntime = rt
            restoreDisplayId = savedDisplay
            restoreExpanded = savedExpanded
            pendingAccessibilityUpgrade = false
            Log.i(TAG, "overlay awaiting accessibility rebind")
        } else {
            rt.voice.closed()
            runCatching { appCtx.stopService(Intent(appCtx, VoiceOverlayService::class.java)) }
        }
    }

    fun onAccessibilityBound(context: Context) {
        val appCtx = context.applicationContext
        val a11yCtx = ScreenLock.serviceContext ?: return
        if (isShowing && pendingAccessibilityUpgrade && !usingAccessibilityOverlay) {
            val rt = activeRuntime ?: return
            val savedDisplay = lastDisplayId
            val savedExpanded = lastExpanded
            val wasHidden = isHidden
            pendingAccessibilityUpgrade = false
            detachViewOnly()
            val upgraded =
                tryShow(
                    appCtx = appCtx,
                    runtime = rt,
                    targetDisplayId = savedDisplay,
                    sourceCtx = a11yCtx,
                    windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    reattach = true,
                    initialExpanded = savedExpanded,
                )
            if (upgraded) {
                isHidden = wasHidden
                rootView?.visibility = if (wasHidden) View.GONE else View.VISIBLE
                Log.i(TAG, "overlay upgraded back to accessibility overlay")
                return
            }
            if (appCtx.declares(Manifest.permission.SYSTEM_ALERT_WINDOW) && Settings.canDrawOverlays(appCtx)) {
                val restoredFallback =
                    tryShow(
                        appCtx = appCtx,
                        runtime = rt,
                        targetDisplayId = savedDisplay,
                        sourceCtx = appCtx,
                        windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        reattach = true,
                        initialExpanded = savedExpanded,
                    )
                if (restoredFallback) {
                    isHidden = wasHidden
                    rootView?.visibility = if (wasHidden) View.GONE else View.VISIBLE
                    return
                }
            }
            isShowing = false
            isHidden = false
            activeRuntime = null
            rt.voice.closed()
            runCatching { appCtx.stopService(Intent(appCtx, VoiceOverlayService::class.java)) }
            return
        }
        val rt = restoreRuntime ?: return
        restoreRuntime = null
        if (isShowing) return
        val restored =
            tryShow(
                appCtx = appCtx,
                runtime = rt,
                targetDisplayId = restoreDisplayId,
                sourceCtx = a11yCtx,
                windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                reattach = true,
                initialExpanded = restoreExpanded,
            )
        if (!restored) {
            rt.voice.closed()
            runCatching { appCtx.stopService(Intent(appCtx, VoiceOverlayService::class.java)) }
        }
    }

    fun setOverlayHidden(hidden: Boolean) {
        isHidden = hidden
        rootView?.visibility = if (hidden) View.GONE else View.VISIBLE
    }

    fun toggle(
        context: Context,
        runtime: Runtime,
        targetDisplayId: Int = Display.DEFAULT_DISPLAY,
    ): Boolean {
        if (isShowing) {
            dismiss(context)
            return true
        }
        return show(context, runtime, targetDisplayId)
    }

    @SuppressLint("InlinedApi")
    fun show(
        context: Context,
        runtime: Runtime,
        targetDisplayId: Int = Display.DEFAULT_DISPLAY,
    ): Boolean {
        if (isShowing) return true
        restoreRuntime = null
        pendingAccessibilityUpgrade = false
        val appCtx = context.applicationContext
        val a11yCtx = ScreenLock.serviceContext
        if (a11yCtx != null && tryShow(appCtx, runtime, targetDisplayId, a11yCtx, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)) {
            return true
        }
        if (appCtx.declares(Manifest.permission.SYSTEM_ALERT_WINDOW) && Settings.canDrawOverlays(appCtx)) {
            return tryShow(appCtx, runtime, targetDisplayId, appCtx, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
        return false
    }

    @SuppressLint("InlinedApi")
    private fun tryShow(
        appCtx: Context,
        runtime: Runtime,
        targetDisplayId: Int,
        sourceCtx: Context,
        windowType: Int,
        reattach: Boolean = false,
        initialExpanded: Boolean = false,
    ): Boolean {
        val dm = appCtx.getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(targetDisplayId)
        val winCtx =
            if (windowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY && (display == null || display.displayId == Display.DEFAULT_DISPLAY)) {
                sourceCtx
            } else {
                val baseCtx = if (display != null) sourceCtx.createDisplayContext(display) else sourceCtx
                if (Build.VERSION.SDK_INT >= 30) {
                    runCatching { baseCtx.createWindowContext(windowType, null) }.getOrElse { baseCtx }
                } else {
                    baseCtx
                }
            }
        val wm = winCtx.getSystemService(WindowManager::class.java) ?: return false
        val metrics = winCtx.resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        val density = metrics.density
        val newOwner = OverlayOwner()
        val uiCtx = ContextThemeWrapper(winCtx, R.style.Theme_Omalauncher_Dialog).also(AppLanguage::applyTo)
        loadPosition(appCtx)
        val defaultX = (screenWidth - (92 * density).toInt()).coerceAtLeast(0)
        val defaultY = (screenHeight * 0.28f).toInt().coerceAtLeast(0)
        val startX = (lastX ?: defaultX).coerceIn(0, (screenWidth - (64 * density).toInt()).coerceAtLeast(0))
        val startY = (lastY ?: defaultY).coerceIn(0, (screenHeight - (64 * density).toInt()).coerceAtLeast(0))
        val lp =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = startX
                y = startY
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        val container =
            object : FrameLayout(uiCtx) {
                override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                    super.onWindowFocusChanged(hasWindowFocus)
                    windowFocused = hasWindowFocus
                }

                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (typingActive && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        onExitTyping?.invoke()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                setViewTreeLifecycleOwner(newOwner)
                setViewTreeSavedStateRegistryOwner(newOwner)
            }
        val composeView =
            ComposeView(uiCtx).apply {
                setViewTreeLifecycleOwner(newOwner)
                setViewTreeSavedStateRegistryOwner(newOwner)
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    LeftToRight {
                        VoiceOverlayContent(
                            runtime = runtime,
                            initialExpanded = initialExpanded,
                            onExpandedChanged = { lastExpanded = it },
                            onMoveBy = { dx, dy -> moveBy(dx, dy) },
                            onDragEnd = { savePosition(appCtx) },
                            onSetFocusable = { focusable -> VoiceOverlay.setWindowFocusable(focusable) },
                            onRegisterExitTyping = { callback -> onExitTyping = callback },
                            onOpenFull = {
                                dismiss(appCtx)
                                InstantActivity.startInstantly(appCtx, Intent(appCtx, VoiceActivity::class.java))
                            },
                            onDismiss = { dismiss(appCtx) },
                        )
                    }
                }
            }
        container.addView(composeView, FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        val added = runCatching { wm.addView(container, lp) }.isSuccess
        if (!added) {
            runCatching { newOwner.destroy() }
            return false
        }
        windowManager = wm
        rootView = container
        layoutParams = lp
        owner = newOwner
        activeRuntime = runtime
        lastDisplayId = targetDisplayId
        lastExpanded = initialExpanded
        usingAccessibilityOverlay = windowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        isHidden = false
        isShowing = true
        if (!reattach) {
            runtime.start()
            runtime.voice.opened()
            startServiceIfAllowed(appCtx)
        }
        return true
    }

    private fun detachViewOnly() {
        val view = rootView
        val wm = windowManager
        val curOwner = owner
        rootView = null
        windowManager = null
        layoutParams = null
        owner = null
        preTypingY = null
        typingActive = false
        onExitTyping = null
        windowFocused = false
        usingAccessibilityOverlay = false
        if (view != null && wm != null) runCatching { wm.removeViewImmediate(view) }
        runCatching { curOwner?.destroy() }
    }

    fun dismiss(context: Context? = null) {
        val rt = activeRuntime ?: restoreRuntime
        activeRuntime = null
        restoreRuntime = null
        pendingAccessibilityUpgrade = false
        restoreExpanded = false
        lastExpanded = false
        isHidden = false
        isShowing = false
        detachViewOnly()
        rt?.voice?.closed()
        context?.applicationContext?.let { appCtx ->
            runCatching { appCtx.stopService(Intent(appCtx, VoiceOverlayService::class.java)) }
        }
    }

    private fun moveBy(
        dx: Float,
        dy: Float,
    ) {
        val view = rootView ?: return
        val wm = windowManager ?: return
        val lp = layoutParams ?: return
        val maxX = (screenWidth - view.width).coerceAtLeast(0)
        val maxY = (screenHeight - view.height).coerceAtLeast(0)
        lp.x = (lp.x + dx.toInt()).coerceIn(0, maxX)
        lp.y = (lp.y + dy.toInt()).coerceIn(0, maxY)
        lastX = lp.x
        lastY = lp.y
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private fun loadPosition(context: Context) {
        if (lastX != null && lastY != null) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_X) && prefs.contains(KEY_Y)) {
            lastX = prefs.getInt(KEY_X, 0)
            lastY = prefs.getInt(KEY_Y, 0)
        }
    }

    private fun savePosition(context: Context) {
        val x = lastX ?: return
        val y = lastY ?: return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_X, x).putInt(KEY_Y, y).apply()
    }

    private fun setWindowFocusable(focusable: Boolean) {
        typingActive = focusable
        val view = rootView ?: return
        val wm = windowManager ?: return
        val lp = layoutParams ?: return
        val nextFlags =
            if (focusable) {
                lp.flags and FOCUS_FLAGS_MASK.inv()
            } else {
                (lp.flags and FOCUS_FLAGS_MASK.inv()) or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
        val nextSoftInput =
            if (focusable) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        val flagsChanged =
            ((lp.flags xor nextFlags) and FOCUS_FLAGS_MASK) != 0 || lp.softInputMode != nextSoftInput
        var nextY = lp.y
        if (focusable) {
            val threshold = (screenHeight * 0.42f).toInt()
            if (screenHeight > 0 && lp.y > threshold) {
                if (preTypingY == null) preTypingY = lp.y
                nextY = (screenHeight * 0.16f).toInt().coerceAtLeast(0)
            }
        } else {
            val savedY = preTypingY
            if (savedY != null) {
                preTypingY = null
                nextY = savedY.coerceIn(0, (screenHeight - view.height).coerceAtLeast(0))
            }
        }
        val changed = flagsChanged || nextY != lp.y
        if (!changed) return
        val nextLp =
            WindowManager.LayoutParams().apply {
                copyFrom(lp)
                flags = nextFlags
                softInputMode = nextSoftInput
                y = nextY
            }
        runCatching { wm.updateViewLayout(view, nextLp) }
            .onSuccess {
                layoutParams = nextLp
                Log.i(TAG, "overlay updated focusable=$focusable flags=0x${nextLp.flags.toString(16)} sim=0x${nextLp.softInputMode.toString(16)}")
            }.onFailure { Log.e(TAG, "updateViewLayout failed", it) }
        if (!focusable) {
            windowFocused = false
            view.clearFocus()
        }
    }

    @SuppressLint("InlinedApi")
    private fun startServiceIfAllowed(appCtx: Context) {
        if (!appCtx.declares(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE)) return
        if (!appCtx.hasPermission(Manifest.permission.RECORD_AUDIO)) return
        runCatching {
            ContextCompat.startForegroundService(appCtx, Intent(appCtx, VoiceOverlayService::class.java))
        }
    }

    private const val TAG = "VoiceOverlay"
    private const val BASE_FLAGS =
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    private const val FOCUS_FLAGS_MASK =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
    private const val PREFS = "voice_overlay"
    private const val KEY_X = "x"
    private const val KEY_Y = "y"

    private class OverlayOwner :
        LifecycleOwner,
        SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry get() = saved.savedStateRegistry

        init {
            saved.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }
}

class VoiceOverlayService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.voice_overlay_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_STOP) {
            VoiceOverlay.dismiss(this)
            stopSelf()
            return START_NOT_STICKY
        }
        val notif = buildNotification()
        val started =
            runCatching {
                if (Build.VERSION.SDK_INT >= 30 && hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
            }.isSuccess
        if (!started) stopSelf()
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                1,
                Intent(this, VoiceOverlayService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        return Notification
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.voice)
            .setContentTitle(getString(R.string.voice_overlay_channel))
            .setContentText(getString(R.string.voice_overlay_running))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.voice_overlay_close), stopIntent).build())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "voice_overlay"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_STOP = "dev.omalauncher.voice.STOP_OVERLAY"
    }
}

@Composable
private fun VoiceOverlayContent(
    runtime: Runtime,
    initialExpanded: Boolean,
    onExpandedChanged: (Boolean) -> Unit,
    onMoveBy: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onSetFocusable: (Boolean) -> Unit,
    onRegisterExitTyping: (() -> Unit) -> Unit,
    onOpenFull: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val session = runtime.voice
    val speaker = runtime.speaker
    val speech = remember { Speech(context.applicationContext) { speaker.locale } }
    val linux by runtime.bootstrap.state.collectAsState()
    var expanded by remember { mutableStateOf(initialExpanded) }
    var pickingAgent by remember { mutableStateOf(false) }
    var pickingModel by remember { mutableStateOf(false) }
    var modelQuery by remember { mutableStateOf("") }
    var modelSearchRef by remember { mutableStateOf<EditText?>(null) }
    var typing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var editTextRef by remember { mutableStateOf<EditText?>(null) }

    val active by remember { derivedStateOf { speech.listening || speaker.speaking || session.busy || session.approvals.isNotEmpty() } }

    LaunchedEffect(expanded) {
        onExpandedChanged(expanded)
    }

    DisposableEffect(Unit) {
        onRegisterExitTyping {
            typing = false
            pickingModel = false
        }
        speaker.warmUp()
        session.wake()
        onDispose { speech.cancel() }
    }

    DisposableEffect(view, active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(expanded, typing, pickingModel) {
        val focusable = expanded && (typing || pickingModel)
        onSetFocusable(focusable)
        if (!focusable) {
            val target = editTextRef ?: modelSearchRef ?: view
            val imm = target.context.getSystemService(InputMethodManager::class.java)
            target.windowToken?.let { imm?.hideSoftInputFromWindow(it, 0) }
            target.clearFocus()
        }
    }

    LaunchedEffect(expanded, typing, editTextRef, VoiceOverlay.windowFocused) {
        if (!expanded || !typing) return@LaunchedEffect
        val edit = editTextRef ?: return@LaunchedEffect
        edit.post {
            edit.requestFocus()
            if (VoiceOverlay.windowFocused) {
                val imm = edit.context.getSystemService(InputMethodManager::class.java)
                imm?.restartInput(edit)
                imm?.showSoftInput(edit, 0)
            }
        }
    }

    LaunchedEffect(expanded, pickingModel, typing, modelSearchRef, VoiceOverlay.windowFocused) {
        if (!expanded || !pickingModel || typing) return@LaunchedEffect
        val edit = modelSearchRef ?: return@LaunchedEffect
        edit.post {
            edit.requestFocus()
            if (VoiceOverlay.windowFocused) {
                val imm = edit.context.getSystemService(InputMethodManager::class.java)
                imm?.restartInput(edit)
                imm?.showSoftInput(edit, 0)
            }
        }
    }

    LaunchedEffect(session.approvals.size) {
        if (session.approvals.isNotEmpty() && !expanded && !VoiceOverlay.collapsedForPermission) expanded = true
    }

    LaunchedEffect(VoiceOverlay.collapsedForPermission) {
        if (VoiceOverlay.collapsedForPermission && expanded) {
            typing = false
            pickingModel = false
            pickingAgent = false
            expanded = false
        }
    }

    val yellow = Palette.named("yellow") ?: Palette.accent
    val busy = session.busy
    val now by produceState(System.currentTimeMillis(), busy) {
        while (busy) {
            value = System.currentTimeMillis()
            delay(1000)
        }
    }
    val elapsed = if (busy && session.since > 0) ((now - session.since) / 1000).let { "%d:%02d".format(it / 60, it % 60) } else ""
    val onlineCfg = OnlineVoiceStore.get(context)

    fun toggleTalk() {
        if (speech.listening) {
            speech.stop()
            return
        }
        speaker.stop()
        val after = session.sendAfter.takeIf { it > 0 } ?: OVERLAY_QUIET_STOP_MS
        speech.start(hold = true, quietStop = after, waitStop = OVERLAY_QUIET_STOP_MS) { heard ->
            val text = heard.trim()
            if (text.isEmpty()) return@start
            if (OnlineVoiceStore.get(context).reviewStt) {
                val base = (editTextRef?.text?.toString() ?: draft).trimEnd()
                val combined = if (base.isEmpty()) text else "$base $text"
                draft = combined
                editTextRef?.setText(combined)
                editTextRef?.setSelection(combined.length)
                expanded = true
                typing = true
            } else {
                session.ask(text)
            }
        }
    }

    fun sendDraft() {
        val text = (editTextRef?.text?.toString() ?: draft).trim()
        if (text.isEmpty()) return
        draft = ""
        editTextRef?.setText("")
        session.ask(text)
    }

    val orbColor =
        when {
            session.approvals.isNotEmpty() || VoiceOverlay.uiPermissionPending -> yellow
            speech.listening -> Palette.accent
            speaker.speaking -> Palette.accent
            VoiceOverlay.uiControlActive -> Palette.accent
            busy -> Palette.green
            else -> Palette.muted
        }

    if (!expanded) {
        Row(
            Modifier
                .clip(CircleShape)
                .background(Palette.surface.copy(alpha = 0.94f))
                .border(1.5.dp, orbColor.copy(alpha = 0.85f), CircleShape)
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = onDragEnd) { change, dragAmount ->
                        change.consume()
                        onMoveBy(dragAmount.x, dragAmount.y)
                    }
                }.padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val orbDesc = stringResource(R.string.voice_tap)
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(orbColor.copy(alpha = if (speech.listening) 0.25f else 0.1f))
                    .semantics { contentDescription = orbDesc }
                    .clickable {
                        if (session.approvals.isNotEmpty()) {
                            expanded = true
                        } else if (session.agent != null && speech.available) {
                            toggleTalk()
                        } else {
                            expanded = true
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                VoiceIcon(orbColor)
            }
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable { expanded = true },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    Icons.Chevron,
                    stringResource(R.string.voice_overlay_expand),
                    Modifier.size(16.dp).rotate(180f),
                    colorFilter = ColorFilter.tint(Palette.muted),
                )
            }
        }
        return
    }

    val options = if (linux == LinuxState.Installed) session.linked else session.voiceAgents
    val installed = session.voiceAgents
    val installing = session.installing
    val agentName = (installing ?: session.agent)?.name ?: stringResource(R.string.activity_voice)
    val status =
        when {
            speech.listening && speech.preparing -> stringResource(R.string.voice_listening_preparing)
            speech.listening -> stringResource(if (busy) R.string.voice_listening_working else R.string.voice_listening)
            session.phase == Phase.Starting -> stringResource(R.string.voice_starting)
            session.approvals.isNotEmpty() -> stringResource(if (session.approvals.first().choices != null) R.string.voice_needs_answer else R.string.voice_needs_ok, elapsed)
            busy -> stringResource(R.string.voice_working, elapsed)
            speaker.speaking -> stringResource(R.string.voice_tap_over)
            else -> stringResource(R.string.voice_tap)
        }
    val modeLabel =
        when (onlineCfg.sttMode) {
            SttMode.Auto -> stringResource(R.string.voice_mode_auto)
            SttMode.AndroidOnline -> stringResource(R.string.voice_online)
            SttMode.Cloud -> stringResource(R.string.voice_mode_cloud)
        }
    val listState = rememberLazyListState()
    val entries =
        buildList {
            addAll(session.transcript.takeLast(12))
            if (session.reply.isNotBlank()) add(VoiceSession.Entry("agent", session.reply))
            if (speech.listening && speech.text.isNotBlank()) add(VoiceSession.Entry("hearing", speech.text))
        }
    LaunchedEffect(entries.size, session.reply.length, speech.text.length) {
        if (entries.isNotEmpty()) listState.animateScrollToItem(entries.lastIndex)
    }

    Column(
        Modifier
            .width(316.dp)
            .heightIn(max = 460.dp)
            .card(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = onDragEnd) { change, dragAmount ->
                        change.consume()
                        onMoveBy(dragAmount.x, dragAmount.y)
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val pickable = options.size > 1 && !busy && !speech.listening
            BasicText(
                if (options.size > 1) "$agentName ▾" else agentName,
                Modifier
                    .weight(1f)
                    .clip(LauncherStyle.shape(6.dp))
                    .clickable(enabled = pickable) {
                        pickingModel = false
                        pickingAgent = !pickingAgent
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                style = Mono.copy(color = Palette.accent, fontSize = TextSize.Item),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                modeLabel,
                Modifier
                    .clip(LauncherStyle.shape(6.dp))
                    .background(Palette.background)
                    .clickable {
                        val next =
                            when (onlineCfg.sttMode) {
                                SttMode.Auto -> SttMode.AndroidOnline
                                SttMode.AndroidOnline -> SttMode.Cloud
                                SttMode.Cloud -> SttMode.Auto
                            }
                        OnlineVoiceStore.update(context) {
                            it.copy(
                                sttMode = next,
                                ttsMode =
                                    if (it.ttsMode == TtsMode.Off) {
                                        TtsMode.Off
                                    } else {
                                        when (next) {
                                            SttMode.Auto -> TtsMode.Auto
                                            SttMode.AndroidOnline -> TtsMode.AndroidOnline
                                            SttMode.Cloud -> TtsMode.Cloud
                                        }
                                    },
                            )
                        }
                    }.padding(horizontal = 6.dp, vertical = 3.dp),
                style = Mono.copy(color = if (onlineCfg.sttMode == SttMode.Auto) Palette.muted else Palette.accent, fontSize = TextSize.Small),
                maxLines = 1,
            )
            OverlayIconButton(Icons.More, stringResource(R.string.voice_overlay_fullscreen), onClick = onOpenFull)
            OverlayIconButton(Icons.Chevron, stringResource(R.string.voice_overlay_minimize)) {
                typing = false
                pickingAgent = false
                pickingModel = false
                expanded = false
            }
            OverlayIconButton(Icons.Close, stringResource(R.string.voice_overlay_close), onClick = onDismiss)
        }

        AnimatedVisibility(pickingAgent) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 170.dp)
                    .clip(LauncherStyle.shape(8.dp))
                    .background(Palette.background)
                    .verticalScroll(rememberScrollState())
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for (candidate in options) {
                    val isInstalled = candidate in installed
                    val isCurrent = candidate.bin == (installing ?: session.agent)?.bin
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(LauncherStyle.shape(6.dp))
                            .background(if (isCurrent) Palette.surface else Color.Transparent)
                            .clickable {
                                pickingAgent = false
                                speaker.stop()
                                if (isInstalled) {
                                    session.switchTo(candidate)
                                } else {
                                    speech.cancel()
                                    session.install(candidate)
                                }
                            }.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            candidate.name,
                            Modifier.weight(1f),
                            style = Mono.copy(color = if (isCurrent) Palette.accent else Palette.foreground, fontSize = TextSize.Small),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!isInstalled) {
                            val sub =
                                if (runtime.agents.states[candidate.bin] is JobState.Working) {
                                    stringResource(R.string.linux_job_installing)
                                } else {
                                    stringResource(R.string.agents_install)
                                }
                            BasicText(sub, style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small))
                        }
                    }
                }
            }
        }

        if (session.models.isNotEmpty()) {
            val currentModelLabel =
                (session.models.firstOrNull { it.id == session.currentModel }?.name ?: session.currentModel.orEmpty())
                    .substringAfter(" / ")
                    .ifBlank { stringResource(R.string.voice_model) }
            val modelPickable = !busy && !speech.listening
            BasicText(
                "$currentModelLabel ▾",
                Modifier
                    .clip(LauncherStyle.shape(6.dp))
                    .background(Palette.background)
                    .clickable(enabled = modelPickable) {
                        pickingAgent = false
                        typing = false
                        if (!pickingModel) modelQuery = ""
                        pickingModel = !pickingModel
                    }.padding(horizontal = 6.dp, vertical = 3.dp),
                style = Mono.copy(color = if (modelPickable) Palette.accent else Palette.muted, fontSize = TextSize.Small),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        AnimatedVisibility(pickingModel) {
            val searchHint = stringResource(R.string.files_search)
            val fgArgb = Palette.foreground.toArgb()
            val hintArgb = Palette.muted.toArgb()
            val currentSetFocusableModel by rememberUpdatedState(onSetFocusable)
            val q = modelQuery.trim().lowercase()
            val filteredModels =
                if (q.isEmpty()) {
                    session.models.toList()
                } else {
                    session.models.filter { it.name.lowercase().contains(q) || it.id.lowercase().contains(q) }
                }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(LauncherStyle.shape(8.dp))
                    .background(Palette.background)
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(LauncherStyle.shape(6.dp))
                        .background(Palette.surface)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AndroidView(
                        modifier = Modifier.weight(1f),
                        factory = { ctx ->
                            EditText(ctx).apply {
                                background = null
                                isSingleLine = true
                                maxLines = 1
                                inputType = InputType.TYPE_CLASS_TEXT
                                imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                                typeface = Typeface.MONOSPACE
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, TextSize.Small.value)
                                setPadding(0, 0, 0, 0)
                                isFocusable = true
                                isFocusableInTouchMode = true
                                isCursorVisible = true
                                setTextColor(fgArgb)
                                setHintTextColor(hintArgb)
                                hint = searchHint
                                setText(modelQuery)
                                addTextChangedListener(
                                    object : TextWatcher {
                                        override fun beforeTextChanged(
                                            s: CharSequence?,
                                            start: Int,
                                            count: Int,
                                            after: Int,
                                        ) {}

                                        override fun onTextChanged(
                                            s: CharSequence?,
                                            start: Int,
                                            before: Int,
                                            count: Int,
                                        ) {}

                                        override fun afterTextChanged(s: Editable?) {
                                            val next = s?.toString().orEmpty()
                                            if (modelQuery != next) modelQuery = next
                                        }
                                    },
                                )
                                setOnClickListener {
                                    currentSetFocusableModel(true)
                                    requestFocus()
                                    val imm = context.getSystemService(InputMethodManager::class.java)
                                    imm?.restartInput(this)
                                    imm?.showSoftInput(this, 0)
                                }
                                modelSearchRef = this
                            }
                        },
                        update = { edit ->
                            edit.hint = searchHint
                            edit.setTextColor(fgArgb)
                            edit.setHintTextColor(hintArgb)
                            if (edit.text.toString() != modelQuery) {
                                edit.setText(modelQuery)
                                edit.setSelection(modelQuery.length)
                            }
                            modelSearchRef = edit
                        },
                        onRelease = { edit ->
                            if (modelSearchRef === edit) modelSearchRef = null
                        },
                    )
                    if (modelQuery.isNotEmpty()) {
                        Image(
                            Icons.Close,
                            stringResource(R.string.voice_overlay_close),
                            Modifier
                                .size(14.dp)
                                .clickable { modelQuery = "" },
                            colorFilter = ColorFilter.tint(Palette.muted),
                        )
                    }
                }
                if (filteredModels.isEmpty()) {
                    BasicText(
                        stringResource(R.string.files_no_matches),
                        Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
                    )
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (model in filteredModels) {
                            val isCurrent = model.id == session.currentModel
                            BasicText(
                                model.name.substringAfter(" / "),
                                Modifier
                                    .fillMaxWidth()
                                    .clip(LauncherStyle.shape(6.dp))
                                    .background(if (isCurrent) Palette.surface else Color.Transparent)
                                    .clickable {
                                        pickingModel = false
                                        modelQuery = ""
                                        session.selectModel(model.id)
                                    }.padding(horizontal = 8.dp, vertical = 6.dp),
                                style = Mono.copy(color = if (isCurrent) Palette.accent else Palette.foreground, fontSize = TextSize.Small),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        BasicText(status, style = Mono.copy(color = orbColor, fontSize = TextSize.Small), maxLines = 1, overflow = TextOverflow.Ellipsis)

        val trouble = session.notice ?: speech.error ?: speaker.problem
        if (trouble != null) {
            BasicText(
                trouble,
                Modifier.fillMaxWidth().clip(LauncherStyle.shape(6.dp)).background(Palette.background).padding(6.dp),
                style = Mono.copy(color = Palette.red, fontSize = TextSize.Small),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val approval = session.approvals.firstOrNull()
        if (approval != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(LauncherStyle.shape(10.dp))
                    .background(Palette.background)
                    .border(1.dp, yellow.copy(alpha = 0.6f), LauncherStyle.shape(10.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val choices = approval.choices
                if (choices != null) {
                    BasicText(stringResource(R.string.voice_asks, agentName), style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small))
                    BasicText(approval.label, style = Mono.copy(color = Palette.foreground, fontSize = TextSize.Small), maxLines = 4, overflow = TextOverflow.Ellipsis)
                    for (choice in choices) {
                        Row {
                            OverlayAnswer(choice, Palette.accent) { session.ask(choice) }
                        }
                    }
                    if (choices.isEmpty()) {
                        BasicText(stringResource(R.string.voice_your_answer), style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OverlayAnswer(stringResource(R.string.voice_type), Palette.accent, filled = true) { typing = true }
                            OverlayAnswer(stringResource(R.string.voice_skip), Palette.muted) { session.reply(approval.id, null) }
                        }
                    } else {
                        Row {
                            OverlayAnswer(stringResource(R.string.voice_skip), Palette.muted) { session.reply(approval.id, null) }
                        }
                    }
                } else {
                    val showDetail = approval.detail.isNotEmpty() && approval.detail != approval.label
                    val what =
                        if (showDetail && approval.act.verb == Act.Verb.Run && approval.act.what.isNotEmpty() && approval.detail.startsWith(approval.act.what)) {
                            stringResource(R.string.voice_do_command)
                        } else {
                            approval.said
                        }
                    BasicText(stringResource(R.string.voice_wants, agentName, what), style = Mono.copy(color = Palette.foreground, fontSize = TextSize.Small))
                    if (showDetail) {
                        Box(Modifier.heightIn(max = 80.dp).verticalScroll(rememberScrollState())) {
                            CodeBlock(approval.detail)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OverlayAnswer(stringResource(R.string.voice_allow), Palette.green, filled = true) { session.answer(approval.id, true) }
                        OverlayAnswer(stringResource(R.string.voice_always), Palette.accent) { session.answer(approval.id, true, always = true) }
                        OverlayAnswer(stringResource(R.string.voice_deny), Palette.red) { session.answer(approval.id, false) }
                    }
                }
            }
        }

        if (entries.isNotEmpty()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val activeAgentIdx = if (speaker.speaking && speaker.highlight != null) entries.indexOfLast { it.who == "agent" } else -1
                itemsIndexed(entries) { idx, e ->
                    val bg =
                        when (e.who) {
                            "you", "hearing" -> Palette.background
                            else -> Color.Transparent
                        }
                    val color =
                        when (e.who) {
                            "hearing" -> Palette.accent
                            "note" -> Palette.muted
                            else -> Palette.foreground
                        }
                    val text = if (e.who == "you-image" || e.who == "image") e.text.substringAfterLast('|').substringAfterLast('/') else e.text
                    val h = if (idx == activeAgentIdx) speaker.highlight else null
                    val annotated = rememberHighlightedSpeech(text, h)
                    BasicText(
                        annotated,
                        Modifier.fillMaxWidth().clip(LauncherStyle.shape(6.dp)).background(bg).padding(horizontal = 6.dp, vertical = 4.dp),
                        style = Mono.copy(color = color, fontSize = TextSize.Small),
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (typing) {
            val hintText = stringResource(R.string.voice_message, agentName)
            val fgArgb = Palette.foreground.toArgb()
            val hintArgb = Palette.muted.toArgb()
            val currentSend by rememberUpdatedState(::sendDraft)
            val currentSetFocusable by rememberUpdatedState(onSetFocusable)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .clip(LauncherStyle.shape(8.dp))
                        .background(Palette.background)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth(),
                        factory = { ctx ->
                            EditText(ctx).apply {
                                background = null
                                isSingleLine = true
                                maxLines = 1
                                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                                imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                                typeface = Typeface.MONOSPACE
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, TextSize.Small.value)
                                setPadding(0, 0, 0, 0)
                                isFocusable = true
                                isFocusableInTouchMode = true
                                isCursorVisible = true
                                setTextColor(fgArgb)
                                setHintTextColor(hintArgb)
                                hint = hintText
                                setText(draft)
                                setOnEditorActionListener { _, actionId, event ->
                                    val isSend = actionId == EditorInfo.IME_ACTION_SEND
                                    val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                                    if (isSend || isEnter) {
                                        currentSend()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                addTextChangedListener(
                                    object : TextWatcher {
                                        override fun beforeTextChanged(
                                            s: CharSequence?,
                                            start: Int,
                                            count: Int,
                                            after: Int,
                                        ) {}

                                        override fun onTextChanged(
                                            s: CharSequence?,
                                            start: Int,
                                            before: Int,
                                            count: Int,
                                        ) {}

                                        override fun afterTextChanged(s: Editable?) {
                                            val next = s?.toString().orEmpty()
                                            if (draft != next) draft = next
                                        }
                                    },
                                )
                                setOnClickListener {
                                    currentSetFocusable(true)
                                    requestFocus()
                                    val imm = context.getSystemService(InputMethodManager::class.java)
                                    imm?.restartInput(this)
                                    imm?.showSoftInput(this, 0)
                                }
                                editTextRef = this
                            }
                        },
                        update = { edit ->
                            edit.hint = hintText
                            edit.setTextColor(fgArgb)
                            edit.setHintTextColor(hintArgb)
                            if (edit.text.toString() != draft) {
                                edit.setText(draft)
                                edit.setSelection(draft.length)
                            }
                            editTextRef = edit
                        },
                        onRelease = { edit ->
                            if (editTextRef === edit) editTextRef = null
                        },
                    )
                }
                BasicText(
                    stringResource(R.string.voice_send),
                    Modifier
                        .clip(LauncherStyle.shape(8.dp))
                        .background(Palette.accent)
                        .clickable { sendDraft() }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    style = Mono.copy(color = Palette.background, fontSize = TextSize.Small),
                )
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(if (speech.listening) Palette.accent else Palette.background)
                    .border(1.dp, if (speech.listening) Palette.accent else orbColor.copy(alpha = 0.6f), CircleShape)
                    .clickable(enabled = session.agent != null && installing == null) { toggleTalk() },
                contentAlignment = Alignment.Center,
            ) {
                MicIcon(if (speech.listening) Palette.background else Palette.foreground)
            }
            if (busy) {
                BasicText(
                    stringResource(R.string.voice_stop),
                    Modifier
                        .clip(LauncherStyle.shape(8.dp))
                        .border(1.dp, Palette.red.copy(alpha = 0.7f), LauncherStyle.shape(8.dp))
                        .clickable { session.stop() }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    style = Mono.copy(color = Palette.red, fontSize = TextSize.Small),
                )
            }
            BasicText(
                stringResource(R.string.voice_type),
                Modifier
                    .clip(LauncherStyle.shape(8.dp))
                    .background(if (typing) Palette.accent.copy(alpha = 0.2f) else Palette.background)
                    .clickable {
                        pickingModel = false
                        typing = !typing
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                style = Mono.copy(color = if (typing) Palette.accent else Palette.muted, fontSize = TextSize.Small),
            )
            Spacer(Modifier.weight(1f))
            BasicText(
                (if (session.approveAll) "● " else "○ ") + stringResource(R.string.voice_allow_all),
                Modifier
                    .clip(LauncherStyle.shape(8.dp))
                    .clickable { session.approveEverything(!session.approveAll) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                style = Mono.copy(color = if (session.approveAll) yellow else Palette.muted, fontSize = TextSize.Small),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun OverlayIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) = Box(
    Modifier
        .size(28.dp)
        .clip(CircleShape)
        .clickable(onClick = onClick),
    contentAlignment = Alignment.Center,
) {
    Image(icon, label, Modifier.size(16.dp), colorFilter = ColorFilter.tint(Palette.muted))
}

@Composable
private fun RowScope.OverlayAnswer(
    label: String,
    color: Color,
    filled: Boolean = false,
    onClick: () -> Unit,
) = Box(
    Modifier
        .weight(1f)
        .clip(LauncherStyle.shape(6.dp))
        .then(if (filled) Modifier.background(color) else Modifier.border(1.dp, color.copy(alpha = 0.6f), LauncherStyle.shape(6.dp)))
        .clickable(onClick = onClick)
        .padding(vertical = 6.dp),
    contentAlignment = Alignment.Center,
) {
    BasicText(label, style = Mono.copy(color = if (filled) Palette.background else color, fontSize = TextSize.Small), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private const val OVERLAY_QUIET_STOP_MS = 30_000L
