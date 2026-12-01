package com.openclaw.assistant.speech

/**
 * Prevents repeated Android SpeechRecognizer client/busy errors from causing
 * an unbounded create-cancel-destroy loop.
 */
internal object SpeechRecognizerRecoveryPolicy {
    const val MAX_RETRIES = 3

    fun shouldRetry(attempt: Int): Boolean = attempt in 1..MAX_RETRIES
}
