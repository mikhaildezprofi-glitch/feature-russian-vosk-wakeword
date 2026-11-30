package com.openclaw.assistant.service

import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.Closeable
import java.io.File
import kotlin.math.sqrt

/**
 * On-device speaker embedding extraction.
 *
 * Input must be mono Float PCM in the 16 kHz sample rate expected by the
 * pinned ERes2Net model. This class does not record audio or send it anywhere.
 */
internal class OwnerVoiceEmbeddingEngine(modelFile: File) : Closeable {
    private val extractor = SpeakerEmbeddingExtractor(
        SpeakerEmbeddingExtractorConfig.builder()
            .setModel(modelFile.absolutePath)
            .setNumThreads(2)
            .setDebug(false)
            .setProvider("cpu")
            .build()
    )

    /**
     * Accepts PCM16 frames directly from VoskAudioRecordService without
     * creating a second microphone capture path.
     */
    fun computeEmbedding(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): FloatArray {
        val converted = pcm16ToFloat(samples)
        return try {
            computeEmbedding(converted, sampleRate)
        } finally {
            converted.fill(0f)
        }
    }

    fun computeEmbedding(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): FloatArray {
        require(sampleRate == SAMPLE_RATE) { "Owner voice audio must be 16 kHz mono PCM" }
        require(samples.size >= MIN_SAMPLES) { "Record at least two seconds of clear speech" }
        require(samples.all { it.isFinite() }) { "Audio contains invalid samples" }

        val stream: OnlineStream = extractor.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            if (!extractor.isReady(stream)) {
                throw IllegalArgumentException("Not enough usable speech for voice verification")
            }
            return normalize(extractor.compute(stream))
        } finally {
            stream.release()
        }
    }

    override fun close() {
        extractor.release()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MIN_SAMPLES = SAMPLE_RATE * 2
        internal fun pcm16ToFloat(samples: ShortArray): FloatArray =
            FloatArray(samples.size) { index -> samples[index] / 32768.0f }

        fun averageAndNormalize(embeddings: List<FloatArray>): FloatArray {
            require(embeddings.isNotEmpty()) { "At least one voice sample is required" }
            val dimension = embeddings.first().size
            require(dimension > 0 && embeddings.all { it.size == dimension }) {
                "Voice embeddings have inconsistent dimensions"
            }
            val average = FloatArray(dimension)
            embeddings.forEach { vector ->
                vector.forEachIndexed { index, value ->
                    require(value.isFinite()) { "Voice embedding contains invalid values" }
                    average[index] += value
                }
            }
            for (index in average.indices) average[index] /= embeddings.size
            return normalize(average)
        }

        fun cosineSimilarity(left: FloatArray, right: FloatArray): Float {
            require(left.isNotEmpty() && left.size == right.size) {
                "Voice embeddings have inconsistent dimensions"
            }
            var dot = 0.0
            var leftNorm = 0.0
            var rightNorm = 0.0
            for (index in left.indices) {
                val a = left[index].toDouble()
                val b = right[index].toDouble()
                require(a.isFinite() && b.isFinite()) { "Voice embedding contains invalid values" }
                dot += a * b
                leftNorm += a * a
                rightNorm += b * b
            }
            if (leftNorm <= 0.0 || rightNorm <= 0.0) return 0.0f
            return (dot / (sqrt(leftNorm) * sqrt(rightNorm))).toFloat()
        }

        private fun normalize(vector: FloatArray): FloatArray {
            require(vector.isNotEmpty()) { "Voice embedding is empty" }
            var normSquared = 0.0
            vector.forEach { value ->
                require(value.isFinite()) { "Voice embedding contains invalid values" }
                normSquared += value.toDouble() * value.toDouble()
            }
            require(normSquared > 0.0) { "Voice embedding has zero magnitude" }
            val norm = sqrt(normSquared).toFloat()
            return FloatArray(vector.size) { vector[it] / norm }
        }
    }
}

/**
 * Versioned compact codec. New profiles retain one independent embedding per
 * enrollment recording. Legacy single-vector profiles remain readable.
 */
internal object OwnerVoiceProfileCodec {
    private const val MULTI_PROFILE_PREFIX = "v2|"

    fun encode(embedding: FloatArray): String {
        require(embedding.isNotEmpty() && embedding.all { it.isFinite() })
        return embedding.joinToString(",") { it.toString() }
    }

    fun decode(encoded: String): FloatArray? {
        if (encoded.isBlank() || encoded.startsWith(MULTI_PROFILE_PREFIX)) return null
        val values = encoded.split(',').map { it.toFloatOrNull() ?: return null }
        if (values.isEmpty() || values.any { !it.isFinite() }) return null
        return values.toFloatArray()
    }

    fun encodeProfiles(embeddings: List<FloatArray>): String {
        require(embeddings.isNotEmpty())
        val dimension = embeddings.first().size
        require(dimension > 0 && embeddings.all {
            it.size == dimension && it.all { value -> value.isFinite() }
        }) { "Voice profiles have invalid or inconsistent dimensions" }
        return MULTI_PROFILE_PREFIX + embeddings.joinToString(";") { encode(it) }
    }

    fun decodeProfiles(encoded: String): List<FloatArray>? {
        if (encoded.isBlank()) return null
        if (!encoded.startsWith(MULTI_PROFILE_PREFIX)) {
            return decode(encoded)?.let { listOf(it) }
        }
        val payload = encoded.removePrefix(MULTI_PROFILE_PREFIX)
        if (payload.isBlank()) return null
        val profiles = payload.split(';').map { decode(it) ?: return null }
        val dimension = profiles.firstOrNull()?.size ?: return null
        if (dimension == 0 || profiles.any { it.size != dimension }) return null
        return profiles
    }
}
