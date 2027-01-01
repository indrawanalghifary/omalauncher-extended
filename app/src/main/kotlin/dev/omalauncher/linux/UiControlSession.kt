package dev.omalauncher.linux

class UiControlSession(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    enum class PermissionChoice {
        ALLOW_ONCE,
        ALLOW_THIS_TURN,
        CANCEL,
    }

    enum class Policy {
        OFF,
        PER_APP,
        ALWAYS,
    }

    data class PromptRequest(
        val id: Long,
        val source: String,
        val targetPkg: String,
        val targetLabel: String,
        val summary: String,
        val timeoutMs: Long = PROMPT_TIMEOUT_MS,
        val createdAtMs: Long,
    )

    data class Snapshot(
        val active: Boolean = false,
        val source: String = "",
        val targetPkg: String = "",
        val targetLabel: String = "",
        val lastAction: String = "",
        val lastActionAtMs: Long = 0L,
        val captureHidden: Boolean = false,
        val pendingPrompt: PromptRequest? = null,
    )

    private val lock = Any()
    private val turnGrants = LinkedHashMap<String, Long>()
    private var nextPromptId = 1L
    private var active = false
    private var source = ""
    private var targetPkg = ""
    private var targetLabel = ""
    private var lastAction = ""
    private var lastActionAtMs = 0L
    private var captureHidden = false
    private var pendingPrompt: PromptRequest? = null

    @Volatile var onChanged: ((Snapshot) -> Unit)? = null

    fun snapshot(): Snapshot = synchronized(lock) { buildSnapshotLocked() }

    fun shouldPrompt(
        policyValue: String,
        targetPackage: String,
        action: String,
    ): Boolean {
        if (!needsPromptForAction(action)) return false
        return when (parsePolicy(policyValue)) {
            Policy.OFF -> false
            Policy.ALWAYS -> true
            Policy.PER_APP ->
                synchronized(lock) {
                    val now = nowMs()
                    pruneExpiredLocked(now)
                    val key = normalizeTarget(targetPackage)
                    val expires = turnGrants[key] ?: return@synchronized true
                    expires <= now
                }
        }
    }

    fun beginPrompt(
        sourceName: String,
        targetPackage: String,
        targetDisplayLabel: String,
        summary: String,
        timeoutMs: Long = PROMPT_TIMEOUT_MS,
    ): PromptRequest {
        val snap: Snapshot
        val request: PromptRequest
        synchronized(lock) {
            val now = nowMs()
            val cleanSource = normalizeSource(sourceName)
            val cleanPkg = normalizeTarget(targetPackage)
            val cleanLabel = targetDisplayLabel.trim().ifEmpty { cleanPkg }
            val cleanSummary = summary.trim().ifEmpty { "control $cleanLabel" }.take(MAX_SUMMARY_LEN)
            request =
                PromptRequest(
                    id = nextPromptId++,
                    source = cleanSource,
                    targetPkg = cleanPkg,
                    targetLabel = cleanLabel,
                    summary = cleanSummary,
                    timeoutMs = timeoutMs,
                    createdAtMs = now,
                )
            active = true
            source = cleanSource
            targetPkg = cleanPkg
            targetLabel = cleanLabel
            lastAction = cleanSummary
            lastActionAtMs = now
            pendingPrompt = request
            snap = buildSnapshotLocked()
        }
        onChanged?.invoke(snap)
        return request
    }

    fun completePrompt(
        promptId: Long,
        choice: PermissionChoice,
    ) {
        val snap: Snapshot
        synchronized(lock) {
            val current = pendingPrompt
            val pkg = current?.targetPkg ?: targetPkg
            if (current != null && current.id != promptId) return
            pendingPrompt = null
            val now = nowMs()
            pruneExpiredLocked(now)
            when (choice) {
                PermissionChoice.ALLOW_THIS_TURN -> {
                    turnGrants[normalizeTarget(pkg)] = now + TURN_LEASE_MS
                    active = true
                    lastActionAtMs = now
                }
                PermissionChoice.ALLOW_ONCE -> {
                    active = true
                    lastActionAtMs = now
                }
                PermissionChoice.CANCEL -> {
                    turnGrants.remove(normalizeTarget(pkg))
                    if (turnGrants.isEmpty()) {
                        active = false
                        lastAction = ""
                        lastActionAtMs = 0L
                    }
                }
            }
            snap = buildSnapshotLocked()
        }
        onChanged?.invoke(snap)
    }

    fun touchLease(
        sourceName: String,
        targetPackage: String,
        targetDisplayLabel: String,
        action: String,
    ) {
        val snap: Snapshot
        synchronized(lock) {
            val now = nowMs()
            pruneExpiredLocked(now)
            val cleanSource = normalizeSource(sourceName)
            val cleanPkg = normalizeTarget(targetPackage)
            val cleanLabel = targetDisplayLabel.trim().ifEmpty { cleanPkg }
            if (turnGrants.containsKey(cleanPkg)) {
                turnGrants[cleanPkg] = now + TURN_LEASE_MS
            }
            active = true
            source = cleanSource
            targetPkg = cleanPkg
            targetLabel = cleanLabel
            lastAction = action.trim().take(MAX_SUMMARY_LEN)
            lastActionAtMs = now
            snap = buildSnapshotLocked()
        }
        onChanged?.invoke(snap)
    }

    fun setCaptureHidden(hidden: Boolean) {
        val snap: Snapshot
        synchronized(lock) {
            if (captureHidden == hidden) return
            captureHidden = hidden
            snap = buildSnapshotLocked()
        }
        onChanged?.invoke(snap)
    }

    fun expireIfIdle(): Boolean {
        val snap: Snapshot
        val expired: Boolean
        synchronized(lock) {
            val now = nowMs()
            pruneExpiredLocked(now)
            if (!active || pendingPrompt != null) return false
            val idle = now - lastActionAtMs
            expired = idle >= ACTIVE_GLOW_MS
            if (expired) {
                active = false
                lastAction = ""
            }
            snap = buildSnapshotLocked()
        }
        if (expired) onChanged?.invoke(snap)
        return expired
    }

    fun hasActiveGrant(targetPackage: String): Boolean =
        synchronized(lock) {
            val now = nowMs()
            pruneExpiredLocked(now)
            (turnGrants[normalizeTarget(targetPackage)] ?: 0L) > now
        }

    fun stop(): Snapshot {
        val snap: Snapshot
        synchronized(lock) {
            turnGrants.clear()
            active = false
            source = ""
            targetPkg = ""
            targetLabel = ""
            lastAction = ""
            lastActionAtMs = 0L
            captureHidden = false
            pendingPrompt = null
            snap = buildSnapshotLocked()
        }
        onChanged?.invoke(snap)
        return snap
    }

    fun remainingIdleMs(): Long =
        synchronized(lock) {
            if (!active || pendingPrompt != null) return@synchronized 0L
            (ACTIVE_GLOW_MS - (nowMs() - lastActionAtMs)).coerceAtLeast(0L)
        }

    private fun pruneExpiredLocked(now: Long) {
        val it = turnGrants.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= now) it.remove()
        }
    }

    private fun buildSnapshotLocked(): Snapshot =
        Snapshot(
            active = active,
            source = source,
            targetPkg = targetPkg,
            targetLabel = targetLabel,
            lastAction = lastAction,
            lastActionAtMs = lastActionAtMs,
            captureHidden = captureHidden,
            pendingPrompt = pendingPrompt,
        )

    companion object {
        const val TURN_LEASE_MS = 120_000L
        const val ACTIVE_GLOW_MS = 18_000L
        const val PROMPT_TIMEOUT_MS = 120_000L
        private const val MAX_SUMMARY_LEN = 180

        fun parsePolicy(value: String?): Policy =
            when (value?.trim()?.lowercase()) {
                "off" -> Policy.OFF
                "always" -> Policy.ALWAYS
                else -> Policy.PER_APP
            }

        fun normalizeTarget(pkg: String?): String =
            pkg?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "unknown" } ?: "android"

        fun normalizeSource(source: String?): String =
            source?.trim()?.takeIf { it.isNotEmpty() }?.take(32) ?: "terminal"

        fun needsPromptForAction(action: String?): Boolean =
            when (action?.trim()?.lowercase()) {
                null, "", "wait", "wait-focus", "policy", "awake", "overlay", "interact", "stop", "ocr" -> false
                else -> true
            }
    }
}
