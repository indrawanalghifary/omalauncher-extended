package dev.omalauncher

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.omalauncher.linux.UiControlSession
import dev.omalauncher.system.AppLanguage
import dev.omalauncher.ui.KeyIndicated
import dev.omalauncher.ui.LauncherDirection
import dev.omalauncher.ui.PermissionBottomSheetCard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class HostBridgeConfirmActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        AppLanguage.applyTo(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (application !is App || pending == null) {
            finish()
            return
        }
        activeActivity = java.lang.ref.WeakReference(this)
        val summary = intent.getStringExtra(EXTRA_SUMMARY).orEmpty()
        val uiMode = intent.getBooleanExtra(EXTRA_UI_MODE, false)
        val source = intent.getStringExtra(EXTRA_SOURCE).orEmpty().ifEmpty { "terminal" }
        val targetLabel = intent.getStringExtra(EXTRA_TARGET).orEmpty().ifEmpty { "android" }
        val timeoutMs = intent.getLongExtra(EXTRA_TIMEOUT_MS, DEFAULT_TIMEOUT_MS)
        val createdAtMs = intent.getLongExtra(EXTRA_CREATED_AT_MS, System.currentTimeMillis())
        if (summary.isBlank()) {
            answer(UiControlSession.PermissionChoice.CANCEL)
            finish()
            return
        }
        setContent {
            KeyIndicated {
                LauncherDirection {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.42f))
                                .clickable {
                                    answer(UiControlSession.PermissionChoice.CANCEL)
                                    finish()
                                }
                                .navigationBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        PermissionBottomSheetCard(
                            title =
                                if (uiMode) {
                                    stringResource(R.string.ui_control_title, source)
                                } else {
                                    stringResource(R.string.host_bridge_confirm_title)
                                },
                            message =
                                if (uiMode) {
                                    stringResource(R.string.ui_control_message, source, targetLabel, summary)
                                } else {
                                    summary
                                },
                            timeoutMs = timeoutMs,
                            createdAtMs = createdAtMs,
                            showTurnOption = uiMode,
                            onChoice = { choice ->
                                answer(choice)
                                finish()
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeActivity?.get() === this) activeActivity = null
        if (isFinishing) answer(UiControlSession.PermissionChoice.CANCEL)
    }

    companion object {
        private const val EXTRA_SUMMARY = "summary"
        private const val EXTRA_UI_MODE = "ui_mode"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_TARGET = "target"
        private const val EXTRA_TIMEOUT_MS = "timeout_ms"
        private const val EXTRA_CREATED_AT_MS = "created_at_ms"
        private const val DEFAULT_TIMEOUT_MS = 60_000L
        private val mutex = Mutex()

        @Volatile private var pending: CompletableDeferred<UiControlSession.PermissionChoice>? = null
        @Volatile private var activeActivity: java.lang.ref.WeakReference<HostBridgeConfirmActivity>? = null

        fun completePending(choice: UiControlSession.PermissionChoice) {
            val d = pending
            if (d != null && d.complete(choice)) {
                activeActivity?.get()?.let { act ->
                    act.runOnUiThread {
                        if (!act.isFinishing) act.finish()
                    }
                }
            }
        }

        suspend fun request(
            context: Context,
            summary: String,
        ): Boolean =
            requestChoice(
                context = context,
                uiMode = false,
                source = "linux",
                targetLabel = "android",
                summary = summary,
                timeoutMs = DEFAULT_TIMEOUT_MS,
            ) != UiControlSession.PermissionChoice.CANCEL

        suspend fun requestUi(
            context: Context,
            source: String,
            targetLabel: String,
            summary: String,
            timeoutMs: Long = UiControlSession.PROMPT_TIMEOUT_MS,
        ): UiControlSession.PermissionChoice =
            requestChoice(
                context = context,
                uiMode = true,
                source = source,
                targetLabel = targetLabel,
                summary = summary,
                timeoutMs = timeoutMs,
            )

        private suspend fun requestChoice(
            context: Context,
            uiMode: Boolean,
            source: String,
            targetLabel: String,
            summary: String,
            timeoutMs: Long,
        ): UiControlSession.PermissionChoice =
            mutex.withLock {
                val deferred = CompletableDeferred<UiControlSession.PermissionChoice>()
                pending = deferred
                try {
                    val intent =
                        Intent(context, HostBridgeConfirmActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(EXTRA_SUMMARY, summary)
                            .putExtra(EXTRA_UI_MODE, uiMode)
                            .putExtra(EXTRA_SOURCE, source)
                            .putExtra(EXTRA_TARGET, targetLabel)
                            .putExtra(EXTRA_TIMEOUT_MS, timeoutMs)
                            .putExtra(EXTRA_CREATED_AT_MS, System.currentTimeMillis())
                    runCatching { context.startActivity(intent) }.onFailure { return UiControlSession.PermissionChoice.CANCEL }
                    withTimeoutOrNull(timeoutMs) { deferred.await() } ?: UiControlSession.PermissionChoice.CANCEL
                } finally {
                    pending = null
                }
            }

        private fun answer(choice: UiControlSession.PermissionChoice) {
            pending?.complete(choice)
            pending = null
        }
    }
}
