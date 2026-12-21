package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NiuFrameGuardTest {
    @Test
    fun largeFramesAreDroppedTwiceThenTheStreamKeepsSending() {
        val guard = NiuFrameGuard(128 * 1024, 2, 6_000)

        val first = guard.onFrame(160 * 1024, 4_000_000, 1_000)
        assertTrue(first.drop())
        assertTrue(first.requestKeyframe())
        assertEquals(2_000_000, first.bitrate())

        val second = guard.onFrame(200 * 1024, 4_000_000, 2_000)
        assertTrue(second.drop())
        assertEquals(2_000_000, second.bitrate())

        assertNull(guard.onFrame(180 * 1024, 4_000_000, 3_000))
        assertTrue(guard.protecting())
    }

    @Test
    fun quietPeriodRestoresTheOriginalBitrate() {
        val guard = NiuFrameGuard(128 * 1024, 2, 6_000)
        guard.onFrame(160 * 1024, 4_000_000, 1_000)

        val restore = guard.onFrame(40 * 1024, 4_000_000, 7_100)
        assertFalse(restore.drop())
        assertTrue(restore.requestKeyframe())
        assertEquals(4_000_000, restore.bitrate())
        assertFalse(guard.protecting())
    }

    @Test
    fun normalFramesDoNothing() {
        val guard = NiuFrameGuard(128 * 1024, 2, 6_000)
        assertNull(guard.onFrame(90 * 1024, 4_000_000, 1_000))
        assertFalse(guard.protecting())
    }
}
