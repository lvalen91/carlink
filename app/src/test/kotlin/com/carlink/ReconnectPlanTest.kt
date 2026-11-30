package com.carlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReconnectPlan] is pure Kotlin (no Android, no coroutines), so the backoff curve, per-cause
 * budgets, eligibility rules and status text are all verifiable on the JVM without hardware.
 */
class ReconnectPlanTest {
    @Test
    fun usbCurveIsUnchangedFromTheOriginal() {
        assertEquals(
            listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L),
            (1..5).map { ReconnectPlan.delay(it) },
        )
    }

    @Test
    fun delayIsCappedAndCannotOverflow() {
        assertEquals(30_000L, ReconnectPlan.delay(6))
        assertEquals(30_000L, ReconnectPlan.delay(Int.MAX_VALUE))
    }

    @Test
    fun budgetsArePerCause() {
        assertEquals(5, ReconnectPlan.budget(ReconnectPlan.Cause.USB))
        assertEquals(2, ReconnectPlan.budget(ReconnectPlan.Cause.NOT_FOUND))
        assertEquals(2, ReconnectPlan.budget(ReconnectPlan.Cause.PERMISSION))
        assertEquals(2, ReconnectPlan.budget(ReconnectPlan.Cause.INIT))
    }

    @Test
    fun usbAndInitRetryWithoutPriorSession() {
        assertTrue(ReconnectPlan.eligible(ReconnectPlan.Cause.USB, hadPriorSession = false))
        assertTrue(ReconnectPlan.eligible(ReconnectPlan.Cause.INIT, hadPriorSession = false))
    }

    @Test
    fun discoveryAndPermissionRequirePriorSession() {
        // Cold boot: absent adapter is normal; GM AAOS 14+ rejects at USB admission.
        assertFalse(ReconnectPlan.eligible(ReconnectPlan.Cause.NOT_FOUND, hadPriorSession = false))
        assertFalse(ReconnectPlan.eligible(ReconnectPlan.Cause.PERMISSION, hadPriorSession = false))
        assertTrue(ReconnectPlan.eligible(ReconnectPlan.Cause.NOT_FOUND, hadPriorSession = true))
        assertTrue(ReconnectPlan.eligible(ReconnectPlan.Cause.PERMISSION, hadPriorSession = true))
    }

    @Test
    fun sameCauseKeepsCountingAndNewCauseRestarts() {
        assertEquals(3, ReconnectPlan.attemptsFor(ReconnectPlan.Cause.USB, 3, ReconnectPlan.Cause.USB))
        assertEquals(0, ReconnectPlan.attemptsFor(ReconnectPlan.Cause.USB, 3, ReconnectPlan.Cause.NOT_FOUND))
        assertEquals(0, ReconnectPlan.attemptsFor(null, 0, ReconnectPlan.Cause.USB))
    }

    @Test
    fun statusTextCarriesAttemptAndBudget() {
        assertEquals("Reconnecting (2/5)...", ReconnectPlan.status(ReconnectPlan.Cause.USB, 2))
        assertEquals("Box not found — retrying (1/2)...", ReconnectPlan.status(ReconnectPlan.Cause.NOT_FOUND, 1))
        assertEquals("USB permission denied — retrying (1/2)...", ReconnectPlan.status(ReconnectPlan.Cause.PERMISSION, 1))
        assertEquals("Box init failed — retrying (2/2)...", ReconnectPlan.status(ReconnectPlan.Cause.INIT, 2))
    }

    @Test
    fun giveUpTextDiffersForUsbByPriorSession() {
        assertEquals(
            "Phone not reconnecting — reboot box",
            ReconnectPlan.giveUpStatus(ReconnectPlan.Cause.USB, hadPriorSession = true),
        )
        assertEquals(
            "Box not responding — unplug and replug box",
            ReconnectPlan.giveUpStatus(ReconnectPlan.Cause.USB, hadPriorSession = false),
        )
    }

    @Test
    fun attachOnlyStartsWhenIdleAndNotReleased() {
        assertTrue(ReconnectPlan.attachStartsImmediately(released = false, disconnected = true))
        // A live session must not be restarted by an attach event.
        assertFalse(ReconnectPlan.attachStartsImmediately(released = false, disconnected = false))
        // A released manager's scope is cancelled; a start would never run.
        assertFalse(ReconnectPlan.attachStartsImmediately(released = true, disconnected = true))
    }

    @Test
    fun fullUsbBudgetWalksTheCurve() {
        var attempts = 0
        var cause: ReconnectPlan.Cause? = null
        val delays = mutableListOf<Long>()
        repeat(ReconnectPlan.USB_BUDGET) {
            attempts = ReconnectPlan.attemptsFor(cause, attempts, ReconnectPlan.Cause.USB)
            cause = ReconnectPlan.Cause.USB
            delays += ReconnectPlan.delay(attempts + 1)
            attempts++
        }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L), delays)
        assertEquals(ReconnectPlan.USB_BUDGET, attempts)
    }

    // ---- Grafts: permission cap, suppression at fire time, attach dedupe ------------------

    @Test
    fun permissionDialogIsShownExactlyTheBudgetThenStops() {
        // Simulate the call site: a dialog was denied (requests++), then ask about a retry.
        var requests = 0
        val retried = mutableListOf<Boolean>()
        repeat(5) {
            requests++
            retried += ReconnectPlan.shouldRetryPermission(requests)
        }
        // After denial 1 the second dialog is allowed; after denial 2 no further dialog is
        // shown, so the user is prompted exactly PERMISSION_BUDGET times in total.
        assertEquals(listOf(true, false, false, false, false), retried)
    }

    @Test
    fun noPermissionRetryBeforeAnyDialog() {
        assertTrue(ReconnectPlan.shouldRetryPermission(0))
    }

    @Test
    fun delayedAttemptIsSuppressedWhenSessionRecovered() {
        // The timer fires after the delay; a session that came back must not be restarted.
        assertFalse(ReconnectPlan.shouldAttemptAfterDelay(disconnected = false))
        assertTrue(ReconnectPlan.shouldAttemptAfterDelay(disconnected = true))
    }
}
