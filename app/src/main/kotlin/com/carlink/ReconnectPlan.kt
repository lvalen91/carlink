package com.carlink

/**
 * Reconnect decision helpers — pure functions so the backoff curve, per-cause budgets and
 * the attach/replug shortcut are unit-testable without USB hardware or coroutines.
 *
 * Deliberately not a class: the reconnect loop in [CarlinkManager] is a handful of fields
 * and one job. A state-machine object would add indirection without removing a branch.
 */
internal object ReconnectPlan {
    /** What failed. Budgets differ so discovery/permission retries cannot starve USB retries. */
    enum class Cause { USB, NOT_FOUND, PERMISSION, INIT }

    /** Historical curve, unchanged: 2 s, 4 s, 8 s, 16 s, 30 s (capped). */
    const val INITIAL_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 30_000L
    const val USB_BUDGET = 5
    const val NOT_FOUND_BUDGET = 2
    const val PERMISSION_BUDGET = 2
    const val INIT_BUDGET = 2

    fun budget(cause: Cause): Int =
        when (cause) {
            Cause.USB -> USB_BUDGET
            Cause.NOT_FOUND -> NOT_FOUND_BUDGET
            Cause.PERMISSION -> PERMISSION_BUDGET
            Cause.INIT -> INIT_BUDGET
        }

    /** Delay before the given 1-based attempt; clamped so a large attempt cannot overflow. */
    fun delay(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 20)
        return (INITIAL_DELAY_MS shl shift).coerceAtMost(MAX_DELAY_MS)
    }

    /**
     * Discovery and permission failures retry only after a prior session: at cold boot an
     * absent adapter is normal, and GM AAOS 14+ rejects some adapters at USB admission
     * before permission is requestable (documents/reference/app-notes.md) — a loop there
     * would spam the permission dialog with no chance of success.
     */
    fun eligible(cause: Cause, hadPriorSession: Boolean): Boolean =
        cause == Cause.USB || cause == Cause.INIT || hadPriorSession

    /** Attempts used against the budget; a cause change restarts the count. */
    fun attemptsFor(
        currentCause: Cause?,
        currentAttempts: Int,
        newCause: Cause,
    ): Int = if (currentCause == newCause) currentAttempts else 0

    fun status(cause: Cause, attempt: Int): String =
        when (cause) {
            Cause.USB -> "Reconnecting ($attempt/$USB_BUDGET)..."
            Cause.NOT_FOUND -> "Box not found — retrying ($attempt/$NOT_FOUND_BUDGET)..."
            Cause.PERMISSION -> "USB permission denied — retrying ($attempt/$PERMISSION_BUDGET)..."
            Cause.INIT -> "Box init failed — retrying ($attempt/$INIT_BUDGET)..."
        }

    fun giveUpStatus(cause: Cause, hadPriorSession: Boolean): String =
        when (cause) {
            Cause.USB -> if (hadPriorSession) "Phone not reconnecting — reboot box" else "Box not responding — unplug and replug box"
            Cause.NOT_FOUND -> "Box not found — check the adapter connection"
            Cause.PERMISSION -> "USB permission denied — grant access in settings"
            Cause.INIT -> "Box init failed — reboot box"
        }

    /**
     * A physical re-attach should start immediately — but only when the manager is idle
     * (a live session must not be restarted) and not released (a released manager's scope
     * is cancelled, so a start would never run).
     */
    fun attachStartsImmediately(
        released: Boolean,
        disconnected: Boolean,
    ): Boolean = !released && disconnected

    /**
     * Whether another permission dialog may be shown. [requests] is the number already
     * shown this session cycle; the budget counts DIALOGS, so after the second denial the
     * answer is false and the user is not asked a third time.
     */
    fun shouldRetryPermission(requests: Int): Boolean = requests < PERMISSION_BUDGET

    /**
     * After the backoff delay elapses, only attempt if the manager is still disconnected.
     * A session that recovered on its own must not be restarted by a stale timer.
     */
    fun shouldAttemptAfterDelay(disconnected: Boolean): Boolean = disconnected
}
