package com.openclaw.assistant.service

import java.util.ArrayDeque

/**
 * Short-lived in-memory rolling PCM window fed by the same AudioRecord frames
 * Vosk consumes. The latest window is handed to the post-wake diagnostic check;
 * no audio is written to disk or sent over the network.
 */
internal object OwnerVoiceAudioBuffer {
    private const val SAMPLE_RATE = 16_000
    private const val WINDOW_SECONDS = 4
    private const val MAX_SAMPLES = SAMPLE_RATE * WINDOW_SECONDS

    private val frames = ArrayDeque<ShortArray>()
    private var bufferedSamples = 0
    private var pendingWakeSamples: ShortArray? = null

    @Synchronized
    fun clear() {
        discardLiveFrames()
        pendingWakeSamples?.fill(0)
        pendingWakeSamples = null
    }

    /** Clear only the live rolling window while preserving a frozen wake snapshot. */
    @Synchronized
    fun discardLiveFrames() {
        frames.forEach { it.fill(0) }
        frames.clear()
        bufferedSamples = 0
    }

    @Synchronized
    fun addFrame(samples: ShortArray) {
        if (samples.isEmpty()) return
        val ownedFrame = samples.copyOf()
        frames.addLast(ownedFrame)
        bufferedSamples += ownedFrame.size

        while (bufferedSamples > MAX_SAMPLES && frames.isNotEmpty()) {
            val oldest = frames.removeFirst()
            val excess = bufferedSamples - MAX_SAMPLES
            if (oldest.size > excess) {
                val remainder = oldest.copyOfRange(excess, oldest.size)
                oldest.fill(0)
                frames.addFirst(remainder)
                bufferedSamples -= excess
            } else {
                bufferedSamples -= oldest.size
                oldest.fill(0)
            }
        }
    }

    /** Freeze the rolling window at the instant Vosk detects the wake phrase. */
    @Synchronized
    fun captureForWake() {
        val snapshot = ShortArray(bufferedSamples)
        var offset = 0
        frames.forEach { frame ->
            frame.copyInto(snapshot, destinationOffset = offset)
            offset += frame.size
        }
        pendingWakeSamples?.fill(0)
        pendingWakeSamples = snapshot.takeIf { it.isNotEmpty() }
        frames.forEach { it.fill(0) }
        frames.clear()
        bufferedSamples = 0
    }

    /** Consume exactly once so the PCM is promptly released after verification. */
    @Synchronized
    fun consumePending(): ShortArray? {
        val samples = pendingWakeSamples
        pendingWakeSamples = null
        return samples
    }
}
