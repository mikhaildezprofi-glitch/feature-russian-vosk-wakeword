package com.openclaw.assistant.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OwnerVoiceEmbeddingEngineTest {

    @Test
    fun averageAndNormalize_returnsUnitVector() {
        val result = OwnerVoiceEmbeddingEngine.averageAndNormalize(
            listOf(floatArrayOf(1f, 0f), floatArrayOf(1f, 0f))
        )

        assertArrayEquals(floatArrayOf(1f, 0f), result, 0.0001f)
    }

    @Test
    fun cosineSimilarity_matchesIdenticalVectors() {
        val similarity = OwnerVoiceEmbeddingEngine.cosineSimilarity(
            floatArrayOf(1f, 0f),
            floatArrayOf(1f, 0f)
        )

        assertEquals(1f, similarity, 0.0001f)
    }

    @Test
    fun cosineSimilarity_returnsZeroForOrthogonalVectors() {
        val similarity = OwnerVoiceEmbeddingEngine.cosineSimilarity(
            floatArrayOf(1f, 0f),
            floatArrayOf(0f, 1f)
        )

        assertEquals(0f, similarity, 0.0001f)
    }

    @Test
    fun profileCodec_roundTripsEmbedding() {
        val original = floatArrayOf(0.25f, -0.5f, 0.75f)
        val decoded = OwnerVoiceProfileCodec.decode(OwnerVoiceProfileCodec.encode(original))

        assertNotNull(decoded)
        assertArrayEquals(original, decoded!!, 0.000001f)
    }

    @Test
    fun profileCodec_rejectsCorruptData() {
        assertNull(OwnerVoiceProfileCodec.decode("0.1,broken,0.3"))
        assertNull(OwnerVoiceProfileCodec.decode(""))
    }

    @Test
    fun pcm16Conversion_usesFullSignedRange() {
        val converted = OwnerVoiceEmbeddingEngine.pcm16ToFloat(
            shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE)
        )

        assertArrayEquals(floatArrayOf(-1.0f, 0.0f, 32767 / 32768.0f), converted, 0.000001f)
    }
}
