package com.openclaw.assistant.service

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.IOException
import kotlin.math.sqrt

/**
 * Foreground-only, in-memory mono PCM capture shared by enrollment and the
 * future live verification flow. The caller must ensure it is the sole
 * microphone owner (Vosk/SpeechRecognizer must be stopped first).
 *
 * Audio is never written to disk or transmitted.
 */
internal object OwnerVoiceAudioRecorder {
    private const val RECORD_SECONDS = 4
    private const val MIN_RMS = 0.006f

    fun capture(
        sampleRate: Int = OwnerVoiceEmbeddingEngine.SAMPLE_RATE,
        seconds: Int = RECORD_SECONDS
    ): FloatArray {
        require(sampleRate == OwnerVoiceEmbeddingEngine.SAMPLE_RATE) {
            "Owner voice capture requires 16 kHz audio"
        }
        require(seconds >= 2) { "Capture at least two seconds of speech" }

        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) throw IOException("AudioRecord returned invalid buffer size: $minBuffer")

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, sampleRate * 2)
            )
        } catch (error: SecurityException) {
            throw IOException("Microphone permission is not available", error)
        } catch (error: IllegalArgumentException) {
            throw IOException("Microphone configuration is not supported", error)
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IOException("Microphone could not be initialized")
        }

        val pcm = ShortArray(sampleRate * seconds)
        try {
            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("Microphone did not enter recording state")
                }
                var offset = 0
                while (offset < pcm.size) {
                    val count = recorder.read(pcm, offset, pcm.size - offset)
                    if (count <= 0) throw IOException("Microphone read failed: $count")
                    offset += count
                }
            } finally {
                runCatching {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
                }
                recorder.release()
            }

            val samples = FloatArray(pcm.size) { pcm[it] / 32768.0f }
            try {
                val rms = sqrt(samples.sumOf { it.toDouble() * it.toDouble() } / samples.size).toFloat()
                if (rms < MIN_RMS) {
                    throw IOException("Recording is too quiet; try again closer to the phone")
                }
                return samples
            } catch (error: Exception) {
                samples.fill(0f)
                throw error
            }
        } finally {
            // Also wipe partially captured audio if recording fails mid-stream.
            pcm.fill(0)
        }
    }
}
