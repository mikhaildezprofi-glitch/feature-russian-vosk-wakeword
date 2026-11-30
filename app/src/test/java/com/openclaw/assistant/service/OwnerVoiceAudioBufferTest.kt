package com.openclaw.assistant.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OwnerVoiceAudioBufferTest {

    @Test
    fun wakeSnapshotContainsOnlyLatestFourSeconds() {
        OwnerVoiceAudioBuffer.clear()
        repeat(5) { frameIndex ->
            OwnerVoiceAudioBuffer.addFrame(ShortArray(16_000) { (frameIndex + 1).toShort() })
        }

        OwnerVoiceAudioBuffer.captureForWake()
        val snapshot = OwnerVoiceAudioBuffer.consumePending()

        assertEquals(64_000, snapshot?.size)
        assertEquals(2.toShort(), snapshot?.first())
        assertEquals(5.toShort(), snapshot?.last())
        assertNull(OwnerVoiceAudioBuffer.consumePending())
        OwnerVoiceAudioBuffer.clear()
    }

    @Test
    fun discardLiveFramesPreservesFrozenWakeSnapshot() {
        OwnerVoiceAudioBuffer.clear()
        OwnerVoiceAudioBuffer.addFrame(ShortArray(8_000) { 3 })
        OwnerVoiceAudioBuffer.captureForWake()
        OwnerVoiceAudioBuffer.addFrame(ShortArray(8_000) { 9 })

        OwnerVoiceAudioBuffer.discardLiveFrames()
        val snapshot = OwnerVoiceAudioBuffer.consumePending()

        assertEquals(3.toShort(), snapshot?.first())
        assertEquals(3.toShort(), snapshot?.last())
        OwnerVoiceAudioBuffer.clear()
    }

    @Test
    fun bufferOwnsDetachedFrameCopies() {
        OwnerVoiceAudioBuffer.clear()
        val source = ShortArray(8_000) { 11 }
        OwnerVoiceAudioBuffer.addFrame(source)
        source.fill(0)

        OwnerVoiceAudioBuffer.captureForWake()
        val snapshot = OwnerVoiceAudioBuffer.consumePending()

        assertEquals(11.toShort(), snapshot?.first())
        assertNotEquals(0.toShort(), snapshot?.last())
        OwnerVoiceAudioBuffer.clear()
    }

    @Test
    fun clearDiscardsBufferedAndPendingAudio() {
        OwnerVoiceAudioBuffer.clear()
        OwnerVoiceAudioBuffer.addFrame(ShortArray(8_000) { 7 })
        OwnerVoiceAudioBuffer.captureForWake()
        OwnerVoiceAudioBuffer.clear()

        assertNull(OwnerVoiceAudioBuffer.consumePending())
    }
}
