package com.openclaw.assistant.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun clearDiscardsBufferedAndPendingAudio() {
        OwnerVoiceAudioBuffer.clear()
        OwnerVoiceAudioBuffer.addFrame(ShortArray(8_000) { 7 })
        OwnerVoiceAudioBuffer.captureForWake()
        OwnerVoiceAudioBuffer.clear()

        assertNull(OwnerVoiceAudioBuffer.consumePending())
    }
}
