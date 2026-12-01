package com.openclaw.assistant.service

/**
 * Pure retry policy for microphone initialization and capture failures.
 * Attempts are counted across consecutive failures and reset only after a
 * stable listening interval or an explicit session restart.
 */
internal object AudioRetryPolicy {
    const val MAX_ATTEMPTS = 5

    fun delayForAttempt(attempt: Int): Long? {
        if (attempt !in 1..MAX_ATTEMPTS) return null
        return (2_000L * attempt).coerceAtMost(10_000L)
    }
}
