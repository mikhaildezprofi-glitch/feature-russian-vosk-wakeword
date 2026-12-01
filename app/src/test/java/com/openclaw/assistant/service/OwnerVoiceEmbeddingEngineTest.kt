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
    fun profileCodec_roundTripsMultipleEnrollmentTemplates() {
        val original = listOf(
            floatArrayOf(0.25f, -0.5f, 0.75f),
            floatArrayOf(0.5f, -0.25f, 0.75f),
            floatArrayOf(0.1f, -0.7f, 0.6f)
        )
        val decoded = OwnerVoiceProfileCodec.decodeProfiles(
            OwnerVoiceProfileCodec.encodeProfiles(original)
        )

        assertNotNull(decoded)
        assertEquals(3, decoded!!.size)
        original.indices.forEach { index ->
            assertArrayEquals(original[index], decoded[index], 0.000001f)
        }
    }

    @Test
    fun profileCodec_readsLegacySingleTemplateAsOneReference() {
        val legacy = floatArrayOf(0.25f, -0.5f, 0.75f)
        val decoded = OwnerVoiceProfileCodec.decodeProfiles(OwnerVoiceProfileCodec.encode(legacy))

        assertNotNull(decoded)
        assertEquals(1, decoded!!.size)
        assertArrayEquals(legacy, decoded.single(), 0.000001f)
    }

    @Test
    fun profileCodec_rejectsCorruptMultiTemplateData() {
        assertNull(OwnerVoiceProfileCodec.decodeProfiles("v2|0.1,0.2;broken"))
        assertNull(OwnerVoiceProfileCodec.decodeProfiles("v2|0.1,0.2;0.1"))
    }

    @Test
    fun pcm16Conversion_usesFullSignedRange() {
        val converted = OwnerVoiceEmbeddingEngine.pcm16ToFloat(
            shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE)
        )

        assertArrayEquals(floatArrayOf(-1.0f, 0.0f, 32767 / 32768.0f), converted, 0.000001f)
    }
}
