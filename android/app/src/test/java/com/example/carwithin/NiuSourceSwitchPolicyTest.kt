package com.example.carwithin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NiuSourceSwitchPolicyTest {
    @Test
    fun carLifeSwitchKeepsNiuOutputSessionButPreservesOtherModels() {
        assertFalse(NiuSourceSwitchPolicy.shouldStopOutputBeforeCarLife(
            usesNiuFxPro = true,
            testPattern = true,
        ))
        assertTrue(NiuSourceSwitchPolicy.shouldStopOutputBeforeCarLife(
            usesNiuFxPro = false,
            testPattern = true,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldStopOutputBeforeCarLife(
            usesNiuFxPro = false,
            testPattern = false,
        ))
    }

    @Test
    fun marksReadyOnlyAfterNiuVideoBytesAreSent() {
        assertTrue(NiuSourceSwitchPolicy.shouldMarkReady(
            usesNiuFxPro = true,
            outputSessionCurrent = true,
            bytesSent = 1,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldMarkReady(
            usesNiuFxPro = true,
            outputSessionCurrent = true,
            bytesSent = 0,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldMarkReady(
            usesNiuFxPro = true,
            outputSessionCurrent = true,
            bytesSent = -1,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldMarkReady(
            usesNiuFxPro = true,
            outputSessionCurrent = false,
            bytesSent = 1,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldMarkReady(
            usesNiuFxPro = false,
            outputSessionCurrent = true,
            bytesSent = 1,
        ))
    }

    @Test
    fun carLifeFailureKeepsOnlyActiveNiuOutputSession() {
        assertTrue(NiuSourceSwitchPolicy.shouldKeepOutputOnCarLifeFailure(
            usesNiuFxPro = true,
            outputSessionActive = true,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldKeepOutputOnCarLifeFailure(
            usesNiuFxPro = true,
            outputSessionActive = false,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldKeepOutputOnCarLifeFailure(
            usesNiuFxPro = false,
            outputSessionActive = true,
        ))
    }

    @Test
    fun staleExitCallbackCannotFinishANewerInstrumentSession() {
        val earlierSession = Any()
        val currentSession = Any()

        assertFalse(NiuSourceSwitchPolicy.shouldCompleteExit(
            exiting = true,
            expectedSession = currentSession,
            callbackSession = earlierSession,
        ))
        assertFalse(NiuSourceSwitchPolicy.shouldCompleteExit(
            exiting = false,
            expectedSession = earlierSession,
            callbackSession = earlierSession,
        ))
        assertTrue(NiuSourceSwitchPolicy.shouldCompleteExit(
            exiting = true,
            expectedSession = currentSession,
            callbackSession = currentSession,
        ))
    }

    @Test
    fun onlyAcknowledgedExitIsSuccessAndOtherResultsKeepTheirCause() {
        assertNull(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.ACKNOWLEDGED,
            detail = null,
            previousFailure = null,
        ))
        assertEquals("此前发生的投屏错误", NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.ACKNOWLEDGED,
            detail = null,
            previousFailure = "此前发生的投屏错误",
        ))
        assertTrue(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.TIMED_OUT,
            detail = null,
            previousFailure = null,
        )!!.startsWith("未确认退出："))
        assertEquals(
            "未确认退出：退出帧发送失败：socket reset；此前错误：小牛仪表投屏失败：video",
            NiuSourceSwitchPolicy.niuExitFailure(
                NiuExitResult.WRITE_FAILED,
                detail = "socket reset",
                previousFailure = "小牛仪表投屏失败：video",
            ),
        )
        assertTrue(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.NOT_STARTED,
            detail = "启动握手未完成",
            previousFailure = null,
        )!!.contains("未发送退出帧"))
        assertTrue(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.HEARTBEAT_FAILED,
            detail = "broken pipe",
            previousFailure = null,
        )!!.contains("broken pipe"))
        assertTrue(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.INTERRUPTED,
            detail = null,
            previousFailure = null,
        )!!.startsWith("未确认退出："))
        assertTrue(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.CHANNEL_CLOSED,
            detail = null,
            previousFailure = null,
        )!!.startsWith("未确认退出："))
        assertTrue(NiuSourceSwitchPolicy.niuExitFailure(
            NiuExitResult.FALLBACK,
            detail = "退出流程超过 40 秒仍未收到结果",
            previousFailure = null,
        )!!.startsWith("未确认退出："))
    }
}
