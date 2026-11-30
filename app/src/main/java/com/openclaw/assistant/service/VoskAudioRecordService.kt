package com.openclaw.assistant.service

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import java.io.Closeable
import java.io.IOException
import kotlin.math.max

/**
 * Owns the microphone and feeds each captured PCM frame to Vosk.
 *
 * The optional frame listener receives a copy of the exact same 16 kHz,
 * mono PCM16 audio consumed by Vosk. It must do minimal work and must not
 * retain audio unless the caller explicitly needs to build an in-memory
 * utterance buffer. No audio is persisted or transmitted by this class.
 */
internal class VoskAudioRecordService(
    private val recognizer: Recognizer,
    private val sampleRate: Float
) : Closeable {
    fun interface AudioFrameListener {
        fun onAudioFrame(samples: ShortArray)
    }

    @Volatile
    var audioFrameListener: AudioFrameListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sampleRateHz = sampleRate.toInt()
    private val frameSamples = (sampleRateHz * FRAME_SECONDS).toInt()
    private val recorder: AudioRecord
    @Volatile private var worker: RecognitionThread? = null

    init {
        require(sampleRateHz == REQUIRED_SAMPLE_RATE) {
            "Vosk audio capture requires 16 kHz"
        }
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) throw IOException("Invalid AudioRecord buffer size: $minBytes")
        recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBytes, frameSamples * 2)
            )
        } catch (error: SecurityException) {
            throw IOException("Microphone permission is unavailable", error)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IOException("Failed to initialize microphone recorder")
        }
    }

    @Synchronized
    fun startListening(listener: RecognitionListener): Boolean {
        if (worker != null) return false
        val thread = RecognitionThread(listener)
        worker = thread
        thread.start()
        return true
    }

    fun stop(): Boolean {
        val thread = synchronized(this) { worker } ?: return false
        thread.interrupt()
        runCatching {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
        }
        try {
            thread.join(STOP_JOIN_TIMEOUT_MS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(this) {
            if (!thread.isAlive && worker === thread) worker = null
        }
        return true
    }

    @Synchronized
    override fun close() {
        stop()
        recorder.release()
    }

    fun shutdown() = close()

    private inner class RecognitionThread(
        private val listener: RecognitionListener
    ) : Thread("Vosk-AudioRecord") {
        override fun run() {
            var started = false
            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("AudioRecord did not start")
                }
                started = true
                val buffer = ShortArray(frameSamples)
                while (!isInterrupted) {
                    val count = recorder.read(buffer, 0, buffer.size)
                    if (count < 0) throw IOException("AudioRecord read failed: $count")
                    if (count == 0) continue

                    // The observer receives a detached copy of the same frame
                    // before Vosk consumes it. Observer failures must not stop ASR.
                    try {
                        audioFrameListener?.onAudioFrame(buffer.copyOf(count))
                    } catch (error: Exception) {
                        Log.w(TAG, "Audio frame observer failed; continuing Vosk recognition", error)
                    }

                    if (recognizer.acceptWaveForm(buffer, count)) {
                        val result = recognizer.result
                        mainHandler.post { listener.onResult(result) }
                    } else {
                        val partial = recognizer.partialResult
                        mainHandler.post { listener.onPartialResult(partial) }
                    }
                }
            } catch (error: Exception) {
                if (!isInterrupted) {
                    mainHandler.post { listener.onError(error) }
                }
            } finally {
                if (started && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { recorder.stop() }
                }
                if (!isInterrupted) {
                    val finalResult = runCatching { recognizer.finalResult }.getOrNull()
                    if (finalResult != null) {
                        mainHandler.post { listener.onFinalResult(finalResult) }
                    }
                }
                synchronized(this@VoskAudioRecordService) {
                    if (worker === this) worker = null
                }
            }
        }
    }

    private companion object {
        const val TAG = "VoskAudioRecordService"
        const val REQUIRED_SAMPLE_RATE = 16000
        const val FRAME_SECONDS = 0.2f
        const val STOP_JOIN_TIMEOUT_MS = 1500L
    }
}
