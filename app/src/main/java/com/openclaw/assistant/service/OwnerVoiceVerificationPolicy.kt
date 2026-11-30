package com.openclaw.assistant.service

/**
 * Provisional speaker-similarity policy.
 *
 * The starter threshold is intentionally diagnostic only. It is not calibrated
 * for the target device and must never be used to block or authorize commands.
 */
internal object OwnerVoiceVerificationPolicy {
    const val PROVISIONAL_THRESHOLD = 0.70f

    sealed class Decision {
        data class Accepted(val similarity: Float) : Decision()
        data class Rejected(val similarity: Float) : Decision()
        data object MissingProfile : Decision()
        data object MissingThreshold : Decision()
        data object InvalidInput : Decision()
    }

    fun evaluate(
        enrolledProfile: FloatArray?,
        candidateEmbedding: FloatArray?,
        calibratedThreshold: Float?
    ): Decision {
        if (enrolledProfile == null || enrolledProfile.isEmpty()) {
            return Decision.MissingProfile
        }
        if (calibratedThreshold == null || !calibratedThreshold.isFinite() ||
            calibratedThreshold !in -1.0f..1.0f
        ) {
            return Decision.MissingThreshold
        }
        if (candidateEmbedding == null || candidateEmbedding.isEmpty() ||
            enrolledProfile.size != candidateEmbedding.size ||
            enrolledProfile.any { !it.isFinite() } ||
            candidateEmbedding.any { !it.isFinite() } ||
            enrolledProfile.all { it == 0f } ||
            candidateEmbedding.all { it == 0f }
        ) {
            return Decision.InvalidInput
        }

        val similarity = try {
            OwnerVoiceEmbeddingEngine.cosineSimilarity(enrolledProfile, candidateEmbedding)
        } catch (_: IllegalArgumentException) {
            return Decision.InvalidInput
        }
        return if (similarity >= calibratedThreshold) {
            Decision.Accepted(similarity)
        } else {
            Decision.Rejected(similarity)
        }
    }
}
