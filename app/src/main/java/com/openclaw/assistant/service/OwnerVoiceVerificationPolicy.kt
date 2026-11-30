package com.openclaw.assistant.service

/**
 * Pure decision policy for speaker verification.
 *
 * A threshold must come from device-specific owner/non-owner calibration.
 * This class deliberately has no default threshold and is not wired into
 * command routing until calibration and replay testing are complete.
 */
internal object OwnerVoiceVerificationPolicy {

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
