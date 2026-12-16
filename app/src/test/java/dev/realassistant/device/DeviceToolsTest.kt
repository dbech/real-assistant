package dev.realassistant.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceToolsTest {

    @Test
    fun confirmationOutcomeMapsApprovedDeniedAndTimedOutMessages() {
        assertNull(DeviceTools.confirmationError(ConfirmationOutcome.APPROVED))

        val denied = checkNotNull(DeviceTools.confirmationError(ConfirmationOutcome.DENIED))
        assertTrue(denied.getBoolean("isError"))
        assertEquals("The user declined this screen action.", denied.getString("message"))

        val timedOut = checkNotNull(DeviceTools.confirmationError(ConfirmationOutcome.TIMED_OUT))
        assertTrue(timedOut.getBoolean("isError"))
        assertEquals(
            "Approval timed out — the user may not have seen the prompt inside Real Assistant. Tell them to open Real Assistant to approve before retrying.",
            timedOut.getString("message"),
        )
    }

    @Test
    fun rateLimiterReportsExactPerMinuteWaitSecondsAndPerSessionCap() {
        var nowMs = 1_000L
        val limiter = ScreenActionRateLimiter { nowMs }

        // 15 actions spread from t=1000ms to t=15000ms fill the per-minute window.
        repeat(15) { idx ->
            nowMs = 1_000L + idx * 1_000L
            assertNull(limiter.reserveSlot())
        }

        // At t=25_000ms, oldest action (t=1_000ms) expires at t=61_000ms -> 36s remaining.
        nowMs = 25_000L
        assertEquals(
            "Too many screen actions in the last minute. Wait about 36s before trying again.",
            limiter.reserveSlot(),
        )

        // Sub-second remainder rounds up to at least 1s.
        nowMs = 60_500L
        assertEquals(
            "Too many screen actions in the last minute. Wait about 1s before trying again.",
            limiter.reserveSlot(),
        )

        // Advance past the entire first minute so 15 more actions succeed (reaching 30 total).
        nowMs = 120_000L
        repeat(15) {
            assertNull(limiter.reserveSlot())
        }

        // 31st action hits the hard per-session cap even after waiting another minute.
        nowMs = 300_000L
        assertEquals(
            "Reached the maximum number of screen actions for this conversation. Tell the user to start a new conversation in Real Assistant to continue.",
            limiter.reserveSlot(),
        )

        // Reset restores capacity for a fresh session.
        limiter.reset()
        assertNull(limiter.reserveSlot())
    }
}
