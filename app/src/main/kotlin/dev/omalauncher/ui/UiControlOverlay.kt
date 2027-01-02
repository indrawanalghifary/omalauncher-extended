package dev.omalauncher.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.omalauncher.R
import dev.omalauncher.linux.UiControlSession
import dev.omalauncher.system.AppLanguage
import dev.omalauncher.system.ScreenLock
import dev.omalauncher.system.declares
import kotlinx.coroutines.delay

object UiControlOverlay {
    private var glowWm: WindowManager? = null
    private var glowView: FrameLayout? = null
    private var glowOwner: OverlayOwner? = null
    private var glowUsingA11y = false

    private var pillWm: WindowManager? = null
    private var pillView: FrameLayout? = null
    private var pillOwner: OverlayOwner? = null
    private var pillUsingA11y = false

    private var promptWm: WindowManager? = null
    private var promptView: FrameLayout? = null
    private var promptOwner: OverlayOwner? = null
    private var promptUsingA11y = false
    private var onPromptChoice: ((UiControlSession.PermissionChoice) -> Unit)? = null
    private var onReturnAction: (() -> Unit)? = null
    private var onStopAction: (() -> Unit)? = null

    private var lastContext: Context? = null
    private var lastSnapshot: UiControlSession.Snapshot = UiControlSession.Snapshot()
    private var overlayEnabled by mutableStateOf(true)
    private var snapshotState by mutableStateOf(UiControlSession.Snapshot())

    var isShowing by mutableStateOf(false)
        private set

    var isPromptShowing by mutableStateOf(false)
        private set

    fun canShow(context: Context): Boolean =
        ScreenLock.serviceContext != null ||
            (context.declares(Manifest.permission.SYSTEM_ALERT_WINDOW) && Settings.canDrawOverlays(context))

    fun setCallbacks(
        onReturn: () -> Unit,
        onStop: () -> Unit,
    ) {
        onReturnAction = onReturn
        onStopAction = onStop
    }

    fun update(
        context: Context,
        snapshot: UiControlSession.Snapshot,
        showOverlay: Boolean,
        onChoice: ((UiControlSession.PermissionChoice) -> Unit)? = null,
    ) {
        lastContext = context.applicationContext
        lastSnapshot = snapshot
        overlayEnabled = showOverlay
        snapshotState = snapshot
        if (onChoice != null) onPromptChoice = onChoice

        val wantGlowAndPill = showOverlay && (snapshot.active || snapshot.pendingPrompt != null)
        val wantPrompt = snapshot.pendingPrompt != null

        if (wantGlowAndPill && canShow(context)) {
            showGlowIfNeeded(context)
            if (!wantPrompt) {
                showPillIfNeeded(context)
            } else {
                detachPill()
            }
        } else {
            detachGlow()
            detachPill()
        }

        if (wantPrompt && canShow(context)) {
            showPromptIfNeeded(context)
        } else {
            detachPrompt()
        }

        applyCaptureHidden(snapshot.captureHidden)
        isShowing = glowView != null || pillView != null || promptView != null
        isPromptShowing = promptView != null
    }

    fun applyCaptureHidden(hidden: Boolean) {
        val vis = if (hidden) View.GONE else View.VISIBLE
        glowView?.visibility = vis
        pillView?.visibility = vis
        promptView?.visibility = vis
    }

    fun dismiss() {
        detachPrompt()
        detachPill()
        detachGlow()
        isShowing = false
        isPromptShowing = false
        onPromptChoice = null
    }

    fun onAccessibilityBound(context: Context) {
        val ctx = context.applicationContext
        lastContext = ctx
        if (glowView != null && !glowUsingA11y) detachGlow()
        if (pillView != null && !pillUsingA11y) detachPill()
        if (promptView != null && !promptUsingA11y) detachPrompt()
        update(ctx, lastSnapshot, overlayEnabled, onPromptChoice)
    }

    fun onAccessibilityUnbound(context: Context? = null) {
        val ctx = context?.applicationContext ?: lastContext ?: return dismiss()
        if (glowUsingA11y) detachGlow()
        if (pillUsingA11y) detachPill()
        if (promptUsingA11y) detachPrompt()
        update(ctx, lastSnapshot, overlayEnabled, onPromptChoice)
    }

    @SuppressLint("InlinedApi")
    private fun resolveWindow(
        context: Context,
    ): Pair<WindowManager, Pair<Context, Pair<Int, Boolean>>>? {
        val appCtx = context.applicationContext
        val a11y = ScreenLock.serviceContext
        val (sourceCtx, windowType, isA11y) =
            when {
                a11y != null -> Triple(a11y, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, true)
                appCtx.declares(Manifest.permission.SYSTEM_ALERT_WINDOW) && Settings.canDrawOverlays(appCtx) ->
                    Triple(appCtx, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, false)
                else -> return null
            }
        val winCtx =
            if (!isA11y && Build.VERSION.SDK_INT >= 30) {
                runCatching { sourceCtx.createWindowContext(windowType, null) }.getOrElse { sourceCtx }
            } else {
                sourceCtx
            }
        val wm = winCtx.getSystemService(WindowManager::class.java) ?: return null
        val uiCtx = ContextThemeWrapper(winCtx, R.style.Theme_Omalauncher_Dialog).also(AppLanguage::applyTo)
        return wm to (uiCtx to (windowType to isA11y))
    }

    private fun showGlowIfNeeded(context: Context) {
        if (glowView != null) return
        val (wm, rest) = resolveWindow(context) ?: return
        val (uiCtx, typePair) = rest
        val (windowType, isA11y) = typePair
        val owner = OverlayOwner()
        val lp =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        val container =
            FrameLayout(uiCtx).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                visibility = if (lastSnapshot.captureHidden) View.GONE else View.VISIBLE
            }
        val compose =
            ComposeView(uiCtx).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    EdgeGlowBorder(waitingPermission = snapshotState.pendingPrompt != null)
                }
            }
        container.addView(compose)
        runCatching { wm.addView(container, lp) }
            .onSuccess {
                glowWm = wm
                glowView = container
                glowOwner = owner
                glowUsingA11y = isA11y
            }.onFailure {
                owner.destroy()
                Log.w(TAG, "glow addView failed", it)
            }
    }

    private fun showPillIfNeeded(context: Context) {
        if (pillView != null) return
        val (wm, rest) = resolveWindow(context) ?: return
        val (uiCtx, typePair) = rest
        val (windowType, isA11y) = typePair
        val owner = OverlayOwner()
        val lp =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (8 * uiCtx.resources.displayMetrics.density).toInt()
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
                }
            }
        val container =
            FrameLayout(uiCtx).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                visibility = if (lastSnapshot.captureHidden) View.GONE else View.VISIBLE
            }
        val compose =
            ComposeView(uiCtx).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    LeftToRight {
                        UiControlStatusPill(
                            targetLabel = snapshotState.targetLabel.ifEmpty { snapshotState.targetPkg },
                            onReturn = { onReturnAction?.invoke() },
                            onStop = { onStopAction?.invoke() },
                        )
                    }
                }
            }
        container.addView(compose)
        runCatching { wm.addView(container, lp) }
            .onSuccess {
                pillWm = wm
                pillView = container
                pillOwner = owner
                pillUsingA11y = isA11y
            }.onFailure {
                owner.destroy()
                Log.w(TAG, "pill addView failed", it)
            }
    }

    private fun showPromptIfNeeded(context: Context) {
        if (promptView != null) return
        val (wm, rest) = resolveWindow(context) ?: return
        val (uiCtx, typePair) = rest
        val (windowType, isA11y) = typePair
        val owner = OverlayOwner()
        val lp =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
        val container =
            FrameLayout(uiCtx).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                visibility = if (lastSnapshot.captureHidden) View.GONE else View.VISIBLE
            }
        val compose =
            ComposeView(uiCtx).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    LeftToRight {
                        val req = snapshotState.pendingPrompt
                        if (req != null) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                PermissionBottomSheetCard(
                                    title = stringResource(R.string.ui_control_title, req.source),
                                    message = stringResource(R.string.ui_control_message, req.source, req.targetLabel, req.summary),
                                    timeoutMs = req.timeoutMs,
                                    createdAtMs = req.createdAtMs,
                                    showTurnOption = true,
                                    onChoice = { choice -> onPromptChoice?.invoke(choice) },
                                )
                            }
                        }
                    }
                }
            }
        container.addView(compose)
        runCatching { wm.addView(container, lp) }
            .onSuccess {
                promptWm = wm
                promptView = container
                promptOwner = owner
                promptUsingA11y = isA11y
            }.onFailure {
                owner.destroy()
                Log.w(TAG, "prompt addView failed", it)
            }
    }

    private fun detachGlow() {
        val view = glowView ?: return
        runCatching { glowWm?.removeViewImmediate(view) }
        glowOwner?.destroy()
        glowView = null
        glowWm = null
        glowOwner = null
        glowUsingA11y = false
    }

    private fun detachPill() {
        val view = pillView ?: return
        runCatching { pillWm?.removeViewImmediate(view) }
        pillOwner?.destroy()
        pillView = null
        pillWm = null
        pillOwner = null
        pillUsingA11y = false
    }

    private fun detachPrompt() {
        val view = promptView ?: return
        runCatching { promptWm?.removeViewImmediate(view) }
        promptOwner?.destroy()
        promptView = null
        promptWm = null
        promptOwner = null
        promptUsingA11y = false
    }

    private const val TAG = "UiControlOverlay"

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

@Composable
private fun EdgeGlowBorder(waitingPermission: Boolean) {
    val transition = rememberInfiniteTransition(label = "edge_glow")
    val pulse by transition.animateFloat(
        initialValue = 0.62f,
        targetValue = 0.98f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = if (waitingPermission) 1300 else 1900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "pulse",
    )
    val blue = Color(0xFF7FA6FF)
    val lavender = Color(0xFFB39DFF)
    val cyan = Color(0xFF66D9FF)
    Canvas(Modifier.fillMaxSize()) {
        val edge = (size.minDimension * 0.085f).coerceIn(28.dp.toPx(), 64.dp.toPx())
        val innerAlpha = pulse * 0.42f
        val outerAlpha = pulse * 0.72f
        val cTop = if (waitingPermission) lavender else blue
        val cSide = if (waitingPermission) blue else cyan
        drawRect(
            brush =
                Brush.verticalGradient(
                    colors = listOf(cTop.copy(alpha = outerAlpha), cSide.copy(alpha = innerAlpha * 0.55f), Color.Transparent),
                    startY = 0f,
                    endY = edge * 1.25f,
                ),
            topLeft = Offset.Zero,
            size = Size(size.width, edge * 1.25f),
        )
        drawRect(
            brush =
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, lavender.copy(alpha = innerAlpha * 0.5f), blue.copy(alpha = outerAlpha)),
                    startY = size.height - edge * 1.25f,
                    endY = size.height,
                ),
            topLeft = Offset(0f, size.height - edge * 1.25f),
            size = Size(size.width, edge * 1.25f),
        )
        drawRect(
            brush =
                Brush.horizontalGradient(
                    colors = listOf(cSide.copy(alpha = outerAlpha), lavender.copy(alpha = innerAlpha * 0.55f), Color.Transparent),
                    startX = 0f,
                    endX = edge,
                ),
            topLeft = Offset.Zero,
            size = Size(edge, size.height),
        )
        drawRect(
            brush =
                Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, lavender.copy(alpha = innerAlpha * 0.55f), cSide.copy(alpha = outerAlpha)),
                    startX = size.width - edge,
                    endX = size.width,
                ),
            topLeft = Offset(size.width - edge, 0f),
            size = Size(edge, size.height),
        )
    }
}

@Composable
private fun UiControlStatusPill(
    targetLabel: String,
    onReturn: () -> Unit,
    onStop: () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier =
            Modifier
                .padding(horizontal = 12.dp)
                .widthIn(max = 340.dp)
                .clip(shape)
                .background(Palette.surface.copy(alpha = 0.94f))
                .border(1.dp, Palette.accent.copy(alpha = 0.65f), shape)
                .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(Color(0xFF8AB4F8)),
        )
        BasicText(
            text = stringResource(R.string.ui_control_active, targetLabel.ifEmpty { "android" }),
            style = Mono.copy(color = Palette.foreground, fontSize = TextSize.Small, fontWeight = FontWeight.Medium),
            modifier = Modifier.weight(1f, fill = false),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = stringResource(R.string.ui_control_return),
            style = Mono.copy(color = Palette.accent, fontSize = TextSize.Small, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false,
            modifier =
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onReturn)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        BasicText(
            text = stringResource(R.string.ui_control_stop),
            style = Mono.copy(color = Palette.red, fontSize = TextSize.Small, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false,
            modifier =
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onStop)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun PermissionBottomSheetCard(
    title: String,
    message: String,
    timeoutMs: Long,
    createdAtMs: Long,
    showTurnOption: Boolean,
    onChoice: (UiControlSession.PermissionChoice) -> Unit,
) {
    var nowMs by remember(createdAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(createdAtMs, timeoutMs) {
        while (true) {
            delay(1000L)
            nowMs = System.currentTimeMillis()
        }
    }
    val remainingSec = (((createdAtMs + timeoutMs) - nowMs).coerceAtLeast(0L) / 1000L).toInt()
    val cardShape = RoundedCornerShape(24.dp)
    val buttonShape = RoundedCornerShape(22.dp)
    val primaryBg = Color(0xFFB1C5F8)
    val primaryFg = Color(0xFF1A2033)
    val sheetBg = Color(0xFF21242D)
    val outline = Color(0xFF6B7285)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(sheetBg.copy(alpha = 0.98f))
                .border(1.dp, outline.copy(alpha = 0.35f), cardShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 18.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = title,
            style = Mono.copy(color = Color.White, fontSize = TextSize.Item, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = message,
            style = Mono.copy(color = Color(0xFFE1E5F0), fontSize = TextSize.Body),
            maxLines = 5,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = stringResource(R.string.ui_control_remaining, remainingSec),
            style = Mono.copy(color = Color(0xFF9EA6BA), fontSize = TextSize.Small),
        )
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(buttonShape)
                    .background(primaryBg)
                    .clickable { onChoice(UiControlSession.PermissionChoice.ALLOW_ONCE) }
                    .padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = stringResource(R.string.ui_control_allow_once),
                style = Mono.copy(color = primaryFg, fontSize = TextSize.Item, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
            )
        }
        if (showTurnOption) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(buttonShape)
                        .background(primaryBg.copy(alpha = 0.9f))
                        .clickable { onChoice(UiControlSession.PermissionChoice.ALLOW_THIS_TURN) }
                        .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = stringResource(R.string.ui_control_allow_turn),
                    style = Mono.copy(color = primaryFg, fontSize = TextSize.Item, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
                )
            }
        }
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(buttonShape)
                    .border(1.dp, outline.copy(alpha = 0.7f), buttonShape)
                    .clickable { onChoice(UiControlSession.PermissionChoice.CANCEL) }
                    .padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = stringResource(R.string.ui_control_cancel),
                style = Mono.copy(color = Color.White, fontSize = TextSize.Item, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center),
            )
        }
    }
}
