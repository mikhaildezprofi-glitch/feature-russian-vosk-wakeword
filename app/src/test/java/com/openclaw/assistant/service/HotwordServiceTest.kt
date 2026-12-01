package com.openclaw.assistant.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HotwordServiceTest {

    @Test
    fun shouldCopyModel_returnsFalse_whenVersionsMatchAndDirValid() {
        val currentVersion = 10
        val savedVersion = 10
        val targetDirExists = true
        val targetDirNotEmpty = true

        val result = HotwordService.shouldCopyModel(
            currentVersion,
            savedVersion,
            targetDirExists,
            targetDirNotEmpty
        )

        assertFalse("Should NOT copy when versions match and dir is valid", result)
    }

    @Test
    fun shouldCopyModel_returnsTrue_whenVersionsMismatch() {
        val currentVersion = 11
        val savedVersion = 10
        val targetDirExists = true
        val targetDirNotEmpty = true

        val result = HotwordService.shouldCopyModel(
            currentVersion,
            savedVersion,
            targetDirExists,
            targetDirNotEmpty
        )

        assertTrue("Should copy when versions mismatch", result)
    }

    @Test
    fun shouldCopyModel_returnsTrue_whenDirMissing() {
        val currentVersion = 10
        val savedVersion = 10
        val targetDirExists = false
        val targetDirNotEmpty = false // irrelevant if exists is false, but usually empty

        val result = HotwordService.shouldCopyModel(
            currentVersion,
            savedVersion,
            targetDirExists,
            targetDirNotEmpty
        )

        assertTrue("Should copy when target dir is missing", result)
    }

    @Test
    fun shouldCopyModel_returnsTrue_whenDirEmpty() {
        val currentVersion = 10
        val savedVersion = 10
        val targetDirExists = true
        val targetDirNotEmpty = false

        val result = HotwordService.shouldCopyModel(
            currentVersion,
            savedVersion,
            targetDirExists,
            targetDirNotEmpty
        )

        assertTrue("Should copy when target dir is empty", result)
    }
    @Test
    fun audioRetryPolicy_usesIncreasingBoundedDelays() {
        assertEquals(2_000L, AudioRetryPolicy.delayForAttempt(1))
        assertEquals(4_000L, AudioRetryPolicy.delayForAttempt(2))
        assertEquals(6_000L, AudioRetryPolicy.delayForAttempt(3))
        assertEquals(8_000L, AudioRetryPolicy.delayForAttempt(4))
        assertEquals(10_000L, AudioRetryPolicy.delayForAttempt(5))
    }

    @Test
    fun audioRetryPolicy_stopsAfterMaximumAttempts() {
        assertNull(AudioRetryPolicy.delayForAttempt(0))
        assertNull(AudioRetryPolicy.delayForAttempt(6))
    }

}
