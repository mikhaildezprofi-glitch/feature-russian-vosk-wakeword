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
import java.util.concurrent.atomic.AtomicBoolean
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
    private val closed = AtomicBoolean(false)
    private val recorderReleased = AtomicBoolean(false)
    private val recognizerReleased = AtomicBoolean(false)

    init {
        if (sampleRateHz != REQUIRED_SAMPLE_RATE) {
            closeRecognizerOnce()
            throw IllegalArgumentException("Vosk audio capture requires 16 kHz")
        }
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) {
            closeRecognizerOnce()
            throw IOException("Invalid AudioRecord buffer size: $minBytes")
        }
        recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBytes, frameSamples * 2)
            )
        } catch (error: SecurityException) {
            closeRecognizerOnce()
            throw IOException("Microphone permission is unavailable", error)
        } catch (error: RuntimeException) {
            closeRecognizerOnce()
            throw IOException("Failed to create microphone recorder", error)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            closeRecognizerOnce()
            throw IOException("Failed to initialize microphone recorder")
        }
    }

    @Synchronized
    fun startListening(listener: RecognitionListener): Boolean {
        if (closed.get() || worker != null) return false
        val thread = RecognitionThread(listener)
        worker = thread
        try {
            thread.start()
            return true
        } catch (error: RuntimeException) {
            worker = null
            close()
            throw error
        }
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stop()
        val activeThread = synchronized(this) { worker }
        if (activeThread != null && activeThread.isAlive) {
            // AudioRecord.stop() normally unblocks read(). If the worker does
            // not exit in time, release the recorder as a last-resort unblock.
            Log.w(TAG, "Vosk audio worker did not stop within the first timeout; releasing recorder")
            releaseRecorderOnce()
            try {
                activeThread.join(FORCED_STOP_JOIN_TIMEOUT_MS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val remainingThread = synchronized(this) { worker }
        if (remainingThread == null || !remainingThread.isAlive) {
            releaseRecorderOnce()
            closeRecognizerOnce()
        } else {
            Log.e(TAG, "Vosk worker is still stopping; it will release native resources in finally")
        }
    }

    private fun releaseRecorderOnce() {
        if (recorderReleased.compareAndSet(false, true)) {
            runCatching { recorder.release() }
        }
    }

    private fun closeRecognizerOnce() {
        if (recognizerReleased.compareAndSet(false, true)) {
            runCatching { recognizer.close() }
                .onFailure { Log.w(TAG, "Failed to close Vosk recognizer", it) }
        }
    }

    fun shutdown() = close()

    private inner class RecognitionThread(
        private val listener: RecognitionListener
    ) : Thread("Vosk-AudioRecord") {
        override fun run() {
            var started = false
            val buffer = ShortArray(frameSamples)
            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("AudioRecord did not start")
                }
                started = true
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
                        mainHandler.post { if (!closed.get()) listener.onResult(result) }
                    } else {
                        val partial = recognizer.partialResult
                        mainHandler.post { if (!closed.get()) listener.onPartialResult(partial) }
                    }
                }
            } catch (error: Exception) {
                if (!isInterrupted && !closed.get()) {
                    mainHandler.post { if (!closed.get()) listener.onError(error) }
                }
            } finally {
                runCatching {
                    if (started && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                }
                if (!isInterrupted) {
                    val finalResult = runCatching { recognizer.finalResult }.getOrNull()
                    if (finalResult != null) {
                        mainHandler.post { if (!closed.get()) listener.onFinalResult(finalResult) }
                    }
                }
                // Do not leave the last microphone frame in the worker's heap.
                buffer.fill(0)
                synchronized(this@VoskAudioRecordService) {
                    if (worker === this) worker = null
                }
                // If close() timed out while this thread was stopping, the
                // worker owns the final release to avoid racing AudioRecord.read().
                if (closed.get()) {
                    releaseRecorderOnce()
                    closeRecognizerOnce()
                }
            }
        }
    }

    private companion object {
        const val TAG = "VoskAudioRecordService"
        const val REQUIRED_SAMPLE_RATE = 16000
        const val FRAME_SECONDS = 0.2f
        const val STOP_JOIN_TIMEOUT_MS = 1500L
        const val FORCED_STOP_JOIN_TIMEOUT_MS = 500L
    }
}
