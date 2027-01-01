package dev.omalauncher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import dev.omalauncher.ui.ExtraKeys
import dev.omalauncher.ui.HardwareShortcutGuard
import dev.omalauncher.ui.Icons
import dev.omalauncher.ui.ImagePicker
import dev.omalauncher.ui.KeyboardSink
import dev.omalauncher.linux.DesktopManager
import dev.omalauncher.theme.Style
import dev.omalauncher.ui.LauncherStyle
import dev.omalauncher.ui.LeftToRight
import dev.omalauncher.ui.WidgetAsks
import dev.omalauncher.ui.Mono
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.TextSize
import dev.omalauncher.ui.dispatchWindowScroll
import dev.omalauncher.ui.linuxWindowInput
import dev.omalauncher.ui.terminal.AsciiArt
import dev.omalauncher.ui.terminal.LaunchSplash
import dev.omalauncher.ui.terminal.NativeTerminalView
import dev.omalauncher.ui.terminal.ScreenText
import dev.omalauncher.ui.terminal.TerminalColors
import dev.omalauncher.ui.terminal.TerminalWindows
import dev.omalauncher.wayland.WindowRenderer
import dev.omalauncher.wayland.XdgToplevel
import kotlinx.coroutines.flow.first

class LinuxWindowActivity : InstantActivity() {
    private var window: XdgToplevel? = null
    private val imagePicker = ImagePicker(this) { runtime }
    private val asks = WidgetAsks(this)

    private var terminal by mutableStateOf<TerminalWindows.Window?>(null)
    private var terminalView: NativeTerminalView? = null
    private var windowSurfaceView: View? = null
    private var keyboardSink: KeyboardSink? = null
    private val shortcuts =
        HardwareShortcutGuard(
            sink = { keyboardSink },
            onImagePicker = { runtime.keyboard.pickImages() },
            onAltSpace = { event ->
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    runtime.openSpotlight(currentDisplayId())
                }
                true
            },
        )
    private val preImeHandler: (KeyEvent) -> Boolean = shortcuts::handle

    private var facesLoaded = false

    override fun create(savedInstanceState: Bundle?) {
        if (intent.data?.host == TerminalWindows.HOST) return createTerminal()
        val window = runtime.wm.windowByHandle(intent.data?.lastPathSegment)
        if (window == null) {
            finishAndRemoveTask()
            return
        }
        this.window = window
        setInstantContent {
            LeftToRight {
                AppWindow(
                    runtime,
                    window,
                    onSurfaceView = { windowSurfaceView = it },
                    onSink = {
                        keyboardSink = it
                        it?.onPreImeKey = preImeHandler
                    },
                )
            }
            BackHandler { backInstantly() }
            LaunchedEffect(window) {
                snapshotFlow { window in runtime.wm.appWindows }.first { !it }
                closeInstantly()
            }
            val label = runtime.displayName(window.appId, window.title)
            val appIcon = runtime.iconNamed(runtime.agentOf(window.appId, label)?.name ?: label)
            LaunchedEffect(label, appIcon, Palette.accent) { describeTask(label, appIcon?.asAndroidBitmap()) }
        }
    }

    private fun createTerminal() {
        val initial = runtime.terminalWindows[intent.data?.lastPathSegment]
        if (initial == null) {
            finishAndRemoveTask()
            return
        }
        this.terminal = initial
        attachEndHandler(initial)
        val font = runtime.terminalFont
        setInstantContent {
            val current = terminal ?: return@setInstantContent
            LeftToRight { TerminalWindow(current) }
            BackHandler { backInstantly() }
            val theme = runtime.themes.current
            val terminalText = LauncherStyle.style[Style.TERMINAL_TEXT]
            val desktopScale = LauncherStyle.style[Style.DESKTOP_SCALE]
            LaunchedEffect(theme) { terminalView?.colors = TerminalColors.from(theme?.colors.orEmpty()) }
            LaunchedEffect(font.size, terminalText, desktopScale, current.id) {
                terminalView?.let {
                    val (emPx, padPx) = resolveTerminalSizing()
                    it.emPx = emPx
                    it.padPx = padPx
                }
            }
            LaunchedEffect(font.family) {
                val faces = runtime.terminalWindows.faces(font.family)
                terminalView?.let {
                    it.faces = faces
                    facesLoaded = true
                    startTerminal(it)
                }
            }
            val appIcon = runtime.iconNamed(current.agent?.name ?: current.name)
            LaunchedEffect(current.id, appIcon, Palette.accent) { describeTask(current.name, appIcon?.asAndroidBitmap()) }
        }
    }

    private fun attachEndHandler(w: TerminalWindows.Window) {
        w.onEnd = {
            if (terminal === w) {
                val next = runtime.terminalWindows.windows.lastOrNull { it !== w }
                if (next != null) switchTerminal(next) else closeInstantly()
            }
        }
    }

    private fun switchTerminal(next: TerminalWindows.Window) {
        if (terminal === next) return
        terminal = next
        attachEndHandler(next)
        val v = terminalView ?: return
        v.session = next.session
        val (emPx, padPx) = resolveTerminalSizing()
        v.emPx = emPx
        v.padPx = padPx
        if (next.session == null && facesLoaded && v.columns > 0) startTerminal(v)
        takeKeyboard()
    }

    private fun addNewTerminalSession() {
        val userMode = runtime.style.style.effectiveUserMode() != "off" && runtime.proot.ksuActive
        val w = runtime.terminalWindows.add(null, getString(R.string.activity_terminal), null, runtime.terminalFont.sizeOf(null), userMode)
        switchTerminal(w)
    }

    private fun closeTerminalSession(w: TerminalWindows.Window) {
        val wasActive = terminal === w
        val next = if (wasActive) runtime.terminalWindows.windows.lastOrNull { it !== w } else null
        w.onEnd = null
        runtime.terminalWindows.close(w)
        if (wasActive) {
            if (next != null) switchTerminal(next) else closeInstantly()
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun TerminalWindow(terminal: TerminalWindows.Window) {
        var sink by remember { mutableStateOf<KeyboardSink?>(null) }
        var drawerOpen by remember { mutableStateOf(false) }
        val splash =
            remember {
                if (terminal.command == null || terminal.session != null) return@remember null
                val picked = LauncherStyle.style[Style.TERMINAL_SPLASH]
                AsciiArt.ALL.filter { it.name in picked }.randomOrNull()
            }
        var landing by remember { mutableStateOf<ScreenText?>(null) }
        val density = LocalDensity.current
        val keyboard = (WindowInsets.imeAnimationTarget.getBottom(density) - WindowInsets.navigationBars.getBottom(density)).coerceAtLeast(0)
        val sessions = runtime.terminalWindows.windows
        BackHandler(enabled = drawerOpen) { drawerOpen = false }
        Box(Modifier.fillMaxSize().background(Palette.background).systemBarsPadding()) {
            AndroidView(
                factory = {
                    KeyboardSink(it, runtime.keyboard).also { v ->
                        v.onPreImeKey = preImeHandler
                        sink = v
                        keyboardSink = v
                    }
                },
                modifier = Modifier.size(1.dp),
            )
            Column(Modifier.fillMaxSize().padding(bottom = with(density) { keyboard.toDp() })) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { context ->
                            NativeTerminalView(context).also { v ->
                                terminalView = v
                                val (emPx, padPx) = resolveTerminalSizing()
                                v.emPx = emPx
                                v.padPx = padPx
                                v.colors = TerminalColors.from(runtime.themes.current?.colors.orEmpty())
                                v.onTap = { sink?.takeUnless { it.showing }?.show() }
                                v.onFirstContent = { landing = it }
                                v.onGrid = { _, _, _, _ -> startTerminal(v) }
                                terminal.session?.let { v.session = it }
                                if (hasWindowFocus()) takeKeyboard()
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (splash != null) LaunchSplash(terminal.name, landing, splash, Modifier.background(Palette.background))
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .width(20.dp)
                            .height(180.dp)
                            .systemGestureExclusion()
                            .pointerInput(Unit) {
                                detectHorizontalDragGestures { _, dragAmount ->
                                    if (dragAmount > 12f) drawerOpen = true
                                }
                            },
                    )
                    SessionsButton(sessions.size, Modifier.align(Alignment.BottomStart)) { drawerOpen = true }
                    if (LauncherStyle.style[Style.KEYBOARD_BUTTON]) KeyboardButton(Modifier.align(Alignment.BottomEnd)) { sink?.toggle() }
                }
                if (keyboard > 0) ExtraKeys(runtime, Modifier.background(Palette.background))
            }
            AnimatedVisibility(drawerOpen, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { drawerOpen = false },
                )
            }
            AnimatedVisibility(
                drawerOpen,
                modifier = Modifier.align(Alignment.CenterStart),
                enter = slideInHorizontally { -it },
                exit = slideOutHorizontally { -it },
            ) {
                TerminalSessionsDrawer(
                    sessions = sessions,
                    activeId = terminal.id,
                    onSelect = {
                        switchTerminal(it)
                        drawerOpen = false
                    },
                    onAdd = {
                        addNewTerminalSession()
                        drawerOpen = false
                    },
                    onClose = { closeTerminalSession(it) },
                    onSwipeClose = { drawerOpen = false },
                )
            }
        }
    }

    @Composable
    private fun SessionsButton(
        count: Int,
        modifier: Modifier,
        onClick: () -> Unit,
    ) {
        Box(
            modifier
                .padding(12.dp)
                .clip(CircleShape)
                .background(Palette.surface.copy(alpha = 0.85f))
                .border(1.dp, Palette.border, CircleShape)
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                "≡ $count",
                style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
            )
        }
    }

    @Composable
    private fun TerminalSessionsDrawer(
        sessions: List<TerminalWindows.Window>,
        activeId: String,
        onSelect: (TerminalWindows.Window) -> Unit,
        onAdd: () -> Unit,
        onClose: (TerminalWindows.Window) -> Unit,
        onSwipeClose: () -> Unit,
    ) {
        Column(
            Modifier
                .fillMaxHeight()
                .width(260.dp)
                .background(Palette.background)
                .border(1.dp, Palette.border)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { _, dragAmount ->
                        if (dragAmount < -12f) onSwipeClose()
                    }
                }.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BasicText(
                    stringResource(R.string.terminal_sessions),
                    style = Mono.copy(color = Palette.accent, fontSize = TextSize.Title),
                )
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Palette.surface)
                        .clickable(onClick = onAdd),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        Icons.Plus,
                        stringResource(R.string.terminal_new_session),
                        Modifier.size(18.dp),
                        colorFilter = ColorFilter.tint(Palette.accent),
                    )
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                itemsIndexed(sessions, key = { _, w -> w.id }) { index, w ->
                    val active = w.id == activeId
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(LauncherStyle.shape(8.dp))
                            .background(if (active) Palette.surface else Color.Transparent)
                            .clickable { onSelect(w) }
                            .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            BasicText(
                                "${index + 1} · ${w.name}",
                                style = Mono.copy(color = if (active) Palette.accent else Palette.foreground, fontSize = TextSize.Item),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            w.command?.let { cmd ->
                                BasicText(
                                    cmd,
                                    style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable { onClose(w) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                Icons.Close,
                                stringResource(R.string.terminal_close_session),
                                Modifier.size(16.dp),
                                colorFilter = ColorFilter.tint(Palette.muted),
                            )
                        }
                    }
                }
            }
        }
    }

    /** Claude Code doesn't draw its first frame again whole after a resize. */
    private fun startTerminal(v: NativeTerminalView) {
        val terminal = terminal ?: return
        if (terminal.session != null || !facesLoaded || v.columns == 0) return
        v.session =
            runCatching { runtime.terminalWindows.start(terminal, v.columns, v.rows, v.cellWidth, v.cellHeight) }.getOrElse {
                Log.w(TAG, "can't start the terminal", it)
                runtime.terminalWindows.close(terminal)
                closeInstantly()
                return
            }
    }

    private fun takeKeyboard() {
        val v = terminalView ?: return
        runtime.keyboard.target = v
        v.keyboardFocus = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val v = terminalView ?: return
        if (hasFocus) {
            takeKeyboard()
        } else {
            if (runtime.keyboard.target === v) runtime.keyboard.target = null
            v.keyboardFocus = false
        }
    }

    private fun currentDisplayId(): Int =
        (if (Build.VERSION.SDK_INT >= 30) display else getWindow().decorView.display)?.displayId ?: Display.DEFAULT_DISPLAY

    private fun resolveTerminalSizing(): Pair<Float, Int> {
        val displayId = currentDisplayId()
        if (displayId != Display.DEFAULT_DISPLAY) {
            val ext = runtime.desktop.externalDisplays.firstOrNull { it.id == displayId }
            val dm = resources.displayMetrics
            val w = ext?.width ?: dm.widthPixels
            val h = ext?.height ?: dm.heightPixels
            val eff = runtime.desktop.effectiveScaleFor(w, h)
            val textDp = runtime.style.style[Style.TERMINAL_TEXT]
            return DesktopManager.externalTerminalEmPx(textDp, eff) to DesktopManager.externalTerminalPadPx(eff)
        }
        val font = runtime.terminalFont
        return font.emPx(terminal?.ownSize ?: font.size) to font.padPx
    }

    override fun onStart() {
        super.onStart()
        runtime.screenStarted()
    }

    override fun onResume() {
        super.onResume()
        runtime.desktop.registerForegroundHost(currentDisplayId(), this)
        runtime.registerSourceActivity(this)
        window?.let(runtime.wm::focus)
        if (terminal != null) takeKeyboard()
        runtime.keyboard.imagePicker = imagePicker
        runtime.keyboard.onPreImeKey = preImeHandler
        asks.resumed(runtime)
    }

    override fun onStop() {
        super.onStop()
        runtime.screenStopped()
    }

    override fun onDestroy() {
        super.onDestroy()
        windowSurfaceView = null
        keyboardSink = null
        terminal?.let { t ->
            if (runtime.keyboard.target === terminalView) runtime.keyboard.target = null
            t.onEnd = null
            if (isFinishing) runtime.terminalWindows.close(t)
        }
        val w = window ?: return
        if (isFinishing && w in runtime.wm.appWindows) runtime.wm.close(w)
    }

    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int,
    ) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        data?.add(
            KeyboardShortcutGroup(
                getString(R.string.shortcuts_group_omalauncher),
                listOf(
                    KeyboardShortcutInfo(getString(R.string.shortcut_spotlight), KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON),
                    KeyboardShortcutInfo(getString(R.string.shortcut_toggle_gboard), KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON),
                    KeyboardShortcutInfo(getString(R.string.shortcut_import_image), KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON),
                ),
            ),
        )
    }

    // Lint flags super.dispatchKeyEvent: ComponentActivity marks its override @RestrictTo, but Activity's is public API.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (shortcuts.handle(event)) return true
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.isMetaPressed && event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) backInstantly()
            return true
        }
        if (terminal != null) {
            if (event.keyCode == KeyEvent.KEYCODE_W && event.isMetaPressed && event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) closeInstantly()
                return true
            }
            if (runtime.keyboard.target === terminalView && runtime.keyboard.handle(event)) return true
            return super.dispatchKeyEvent(event)
        }
        if (runtime.keyboard.handle(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val tv = terminalView
        if (tv != null && tv.onGenericMotionEvent(event)) return true
        val w = window
        if (w != null && dispatchWindowScroll(runtime.wm, w, event, windowSurfaceView)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    /** Android sends the lift of keys held as the window goes, like Super, elsewhere. */
    override fun onPause() {
        super.onPause()
        shortcuts.reset()
        if (runtime.keyboard.onPreImeKey === preImeHandler) runtime.keyboard.onPreImeKey = { false }
        runtime.desktop.unregisterForegroundHost(this)
        runtime.unregisterSourceActivity(this)
        runtime.keyboard.releaseHeld()
        if (runtime.keyboard.imagePicker === imagePicker) runtime.keyboard.imagePicker = null
        asks.paused(runtime)
    }

    private companion object {
        const val TAG = "linux-window"
    }
}

/** Recents shows the manifest label, but it does use the task icon. */
internal fun taskIcon(
    name: String,
    background: Int,
    accent: Int,
): Bitmap {
    val size = 192
    val bmp = createBitmap(size, size)
    val canvas = Canvas(bmp)
    canvas.drawColor(background)
    val words = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
    val initials =
        when {
            words.size >= 2 -> "${words[0][0]}${words[1][0]}".uppercase()
            words.isNotEmpty() -> words[0].take(2).replaceFirstChar(Char::uppercase)
            else -> "◆"
        }
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textSize = size * 0.42f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
    val y = size / 2f - (paint.descent() + paint.ascent()) / 2
    canvas.drawText(initials, size / 2f, y, paint)
    return bmp
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppWindow(
    runtime: Runtime,
    window: XdgToplevel,
    onSurfaceView: (View?) -> Unit = {},
    onSink: (KeyboardSink?) -> Unit = {},
) {
    var sink by remember { mutableStateOf<KeyboardSink?>(null) }
    var surfaceView by remember { mutableStateOf<WindowSurfaceView?>(null) }
    val background = Palette.background.toArgb()
    val desktopScale = LauncherStyle.style[Style.DESKTOP_SCALE]
    LaunchedEffect(desktopScale) {
        surfaceView?.refreshScale()
    }
    val density = LocalDensity.current
    val keyboard = (WindowInsets.imeAnimationTarget.getBottom(density) - WindowInsets.navigationBars.getBottom(density)).coerceAtLeast(0)
    Box(
        Modifier
            .fillMaxSize()
            .background(Palette.background)
            .systemBarsPadding(),
    ) {
        AndroidView(
            factory = { KeyboardSink(it, runtime.keyboard).also { v -> sink = v; onSink(v) } },
            modifier = Modifier.size(1.dp),
        )
        // A SurfaceView that changes size shows its last frame stretched until the next one.
        AndroidView(
            factory = { context -> WindowSurfaceView(context, runtime, window).also { surfaceView = it; onSurfaceView(it) } },
            update = { it.background = background },
            modifier = Modifier.fillMaxSize(),
        )
        val keyboardHeight = with(density) { keyboard.toDp() }
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(keyboardHeight).background(Palette.background))
        Column(Modifier.fillMaxSize().padding(bottom = keyboardHeight)) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { surfaceView?.visibleHeight = it.height },
            ) {
                // Over the SurfaceView, which Compose's pointer input doesn't reach.
                Box(Modifier.fillMaxSize().linuxWindowInput(runtime.wm, window) { sink?.takeUnless { it.showing }?.show() })
                if (LauncherStyle.style[Style.KEYBOARD_BUTTON]) KeyboardButton(Modifier.align(Alignment.BottomEnd)) { sink?.toggle() }
            }
            // Only over a docked keyboard: a hardware keyboard's toolbar takes no height.
            if (keyboard > 0) ExtraKeys(runtime, Modifier.background(Palette.background))
        }
    }
}

/** Android gives a focused button the key that comes before the window has the keyboard, like the Enter that opened it. */
@Composable
private fun KeyboardButton(
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .padding(12.dp)
            .size(40.dp)
            .background(Palette.overlay, CircleShape)
            .focusProperties { canFocus = false }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText("⌨", style = Mono.copy(color = Palette.foreground))
    }
}

private class WindowSurfaceView(
    context: Context,
    private val runtime: Runtime,
    private val window: XdgToplevel,
) : SurfaceView(context),
    SurfaceHolder.Callback {
    private val renderer = WindowRenderer(runtime.server, window)

    var background by renderer::background

    private var surfaceWidth = 0
    private var surfaceHeight = 0

    var visibleHeight = 0
        set(value) {
            if (value == field) return
            field = value
            layoutWindow()
        }

    fun refreshScale() = layoutWindow()

    private fun layoutWindow() {
        if (surfaceWidth == 0) return
        val h = if (visibleHeight in 1..surfaceHeight) visibleHeight else surfaceHeight
        renderer.visibleHeight = h
        val displayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        val external = displayId != Display.DEFAULT_DISPLAY
        val scale = if (external) runtime.desktop.scaleFor(surfaceWidth, h) else 0
        runtime.wm.applyAppLayout(window, surfaceWidth, h, scale, displayId)
    }

    init {
        holder.addCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        window.renderer = renderer
    }

    override fun onDetachedFromWindow() {
        if (window.renderer === renderer) window.renderer = null
        renderer.release()
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) {
        surfaceWidth = width
        surfaceHeight = height
        renderer.attach(holder.surface, width, height)
        layoutWindow()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) = renderer.detach()
}
