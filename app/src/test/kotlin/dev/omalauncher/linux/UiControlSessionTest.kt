package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiControlSessionTest {
    @Test fun policyModesControlPrompting() {
        var now = 1_000L
        val session = UiControlSession { now }

        assertFalse(session.shouldPrompt("off", "com.whatsapp", "action"))
        assertTrue(session.shouldPrompt("always", "com.whatsapp", "action"))
        assertTrue(session.shouldPrompt("per-app", "com.whatsapp", "action"))
        assertTrue(session.shouldPrompt("per-app", "com.whatsapp", "open"))
        assertFalse(session.shouldPrompt("per-app", "com.whatsapp", "wait"))
        assertFalse(session.shouldPrompt("always", "com.whatsapp", "wait-focus"))
        assertFalse(session.shouldPrompt("always", "com.whatsapp", "policy"))
    }

    @Test fun allowOnceDoesNotGrantTurnLease() {
        var now = 1_000L
        val session = UiControlSession { now }

        val req = session.beginPrompt("agy", "com.whatsapp", "WhatsApp", "tap 100 200")
        assertNotNull(session.snapshot().pendingPrompt)
        session.completePrompt(req.id, UiControlSession.PermissionChoice.ALLOW_ONCE)

        assertNull(session.snapshot().pendingPrompt)
        assertTrue(session.snapshot().active)
        assertFalse(session.hasActiveGrant("com.whatsapp"))
        assertTrue(session.shouldPrompt("per-app", "com.whatsapp", "action"))
    }

    @Test fun allowThisTurnGrantsSlidingPerAppLease() {
        var now = 1_000L
        val session = UiControlSession { now }

        val req = session.beginPrompt("opencode", "com.whatsapp", "WhatsApp", "open-uri")
        session.completePrompt(req.id, UiControlSession.PermissionChoice.ALLOW_THIS_TURN)

        assertTrue(session.hasActiveGrant("com.whatsapp"))
        assertFalse(session.shouldPrompt("per-app", "com.whatsapp", "action"))
        assertTrue(session.shouldPrompt("per-app", "com.android.chrome", "action"))

        now += 90_000L
        session.touchLease("opencode", "com.whatsapp", "WhatsApp", "tap 500 900")
        now += 90_000L
        assertTrue(session.hasActiveGrant("com.whatsapp"))
        assertFalse(session.shouldPrompt("per-app", "com.whatsapp", "action"))

        now += UiControlSession.TURN_LEASE_MS + 1L
        assertFalse(session.hasActiveGrant("com.whatsapp"))
        assertTrue(session.shouldPrompt("per-app", "com.whatsapp", "action"))
    }

    @Test fun cancelAndStopRevokeStateCleanly() {
        var now = 5_000L
        val session = UiControlSession { now }

        val r1 = session.beginPrompt("codex", "com.whatsapp", "WhatsApp", "tap 1 2")
        session.completePrompt(r1.id, UiControlSession.PermissionChoice.ALLOW_THIS_TURN)
        val r2 = session.beginPrompt("codex", "com.android.chrome", "Chrome", "open")
        session.completePrompt(r2.id, UiControlSession.PermissionChoice.CANCEL)

        assertFalse(session.hasActiveGrant("com.android.chrome"))
        assertTrue(session.hasActiveGrant("com.whatsapp"))
        assertTrue(session.snapshot().active)

        session.setCaptureHidden(true)
        assertTrue(session.snapshot().captureHidden)

        val stopped = session.stop()
        assertFalse(stopped.active)
        assertFalse(stopped.captureHidden)
        assertNull(stopped.pendingPrompt)
        assertFalse(session.hasActiveGrant("com.whatsapp"))
    }

    @Test fun glowExpiresAfterIdleWindow() {
        var now = 10_000L
        val session = UiControlSession { now }

        session.touchLease("omp", "com.android.chrome", "Chrome", "swipe")
        assertTrue(session.snapshot().active)

        now += UiControlSession.ACTIVE_GLOW_MS - 1_000L
        assertFalse(session.expireIfIdle())
        assertTrue(session.snapshot().active)

        now += 1_000L
        assertTrue(session.expireIfIdle())
        assertFalse(session.snapshot().active)
        assertEquals("", session.snapshot().lastAction)
    }

    @Test fun stalePromptCompletionIsIgnored() {
        var now = 1_000L
        val session = UiControlSession { now }

        val r1 = session.beginPrompt("agy", "com.whatsapp", "WhatsApp", "tap")
        val r2 = session.beginPrompt("agy", "com.android.chrome", "Chrome", "open")
        session.completePrompt(r1.id, UiControlSession.PermissionChoice.ALLOW_THIS_TURN)
        assertEquals(r2.id, session.snapshot().pendingPrompt?.id)
        assertFalse(session.hasActiveGrant("com.android.chrome"))
    }
}
