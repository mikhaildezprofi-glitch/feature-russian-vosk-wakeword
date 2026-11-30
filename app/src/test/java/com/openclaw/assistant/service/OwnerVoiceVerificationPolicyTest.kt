package com.openclaw.assistant.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerVoiceVerificationPolicyTest {

    @Test
    fun provisionalThresholdIsExplicitlyMediumStarterValue() {
        assertEquals(0.70f, OwnerVoiceVerificationPolicy.PROVISIONAL_THRESHOLD, 0.0001f)
    }

    @Test
    fun missingProfileFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.MissingProfile,
            OwnerVoiceVerificationPolicy.evaluate(null, floatArrayOf(1f, 0f), 0.8f)
        )
    }

    @Test
    fun missingCalibrationThresholdFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.MissingThreshold,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(1f, 0f)), floatArrayOf(1f, 0f), null)
        )
    }

    @Test
    fun invalidThresholdFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.MissingThreshold,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(1f, 0f)), floatArrayOf(1f, 0f), 1.1f)
        )
    }

    @Test
    fun nonFiniteThresholdFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.MissingThreshold,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(1f, 0f)), floatArrayOf(1f, 0f), Float.NaN)
        )
    }

    @Test
    fun nonFiniteEmbeddingFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.InvalidInput,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(1f, 0f)), floatArrayOf(Float.NaN, 0f), 0.5f)
        )
    }

    @Test
    fun missingCandidateFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.InvalidInput,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(1f, 0f)), null, 0.5f)
        )
    }

    @Test
    fun matchingEmbeddingIsAcceptedAgainstSuppliedThreshold() {
        val result = OwnerVoiceVerificationPolicy.evaluate(
            listOf(floatArrayOf(1f, 0f)), floatArrayOf(1f, 0f), 0.99f
        )
        assertTrue(result is OwnerVoiceVerificationPolicy.Decision.Accepted)
        assertEquals(1f, (result as OwnerVoiceVerificationPolicy.Decision.Accepted).similarity, 0.0001f)
    }

    @Test
    fun belowThresholdEmbeddingIsRejected() {
        val result = OwnerVoiceVerificationPolicy.evaluate(
            listOf(floatArrayOf(1f, 0f)), floatArrayOf(0.8f, 0.6f), 0.9f
        )
        assertTrue(result is OwnerVoiceVerificationPolicy.Decision.Rejected)
        assertEquals(0.8f, (result as OwnerVoiceVerificationPolicy.Decision.Rejected).similarity, 0.0001f)
    }

    @Test
    fun multipleEnrollmentSamplesUseMeanSimilarity() {
        val result = OwnerVoiceVerificationPolicy.evaluate(
            listOf(floatArrayOf(1f, 0f), floatArrayOf(0.8f, 0.6f)),
            floatArrayOf(1f, 0f),
            0.95f
        )
        assertTrue(result is OwnerVoiceVerificationPolicy.Decision.Rejected)
        assertEquals(0.9f, (result as OwnerVoiceVerificationPolicy.Decision.Rejected).similarity, 0.0001f)
    }

    @Test
    fun dimensionMismatchFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.InvalidInput,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(1f, 0f)), floatArrayOf(1f), 0.5f)
        )
    }

    @Test
    fun zeroMagnitudeEmbeddingFailsClosed() {
        assertEquals(
            OwnerVoiceVerificationPolicy.Decision.InvalidInput,
            OwnerVoiceVerificationPolicy.evaluate(listOf(floatArrayOf(0f, 0f)), floatArrayOf(1f, 0f), 0.5f)
        )
    }
}
