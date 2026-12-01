package com.openclaw.assistant.speech

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRecognizerRecoveryPolicyTest {

    @Test
    fun shouldRetry_allowsOnlyThreeConsecutiveRecoveries() {
        assertTrue(SpeechRecognizerRecoveryPolicy.shouldRetry(1))
        assertTrue(SpeechRecognizerRecoveryPolicy.shouldRetry(2))
        assertTrue(SpeechRecognizerRecoveryPolicy.shouldRetry(3))
        assertFalse(SpeechRecognizerRecoveryPolicy.shouldRetry(4))
    }

    @Test
    fun shouldRetry_rejectsInvalidAttemptNumbers() {
        assertFalse(SpeechRecognizerRecoveryPolicy.shouldRetry(0))
        assertFalse(SpeechRecognizerRecoveryPolicy.shouldRetry(-1))
    }
}
