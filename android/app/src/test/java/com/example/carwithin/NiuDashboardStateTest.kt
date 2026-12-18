package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NiuDashboardStateTest {
    @Test
    fun exitStateTakesPriorityOverWifiAndConnectionText() {
        val state = ProjectionState(
            exiting = true,
            connection = "仪表连接失败",
            outputRunning = false,
        )

        assertEquals(NiuDashboardPhase.EXITING, resolveNiuDashboardStatus(state, false).phase)
    }

    @Test
    fun outputDoesNotClaimInstrumentReadyUntilFramesAreConfirmed() {
        val starting = ProjectionState(outputRunning = true)
        val sending = ProjectionState(outputRunning = true, standby = true, niuReady = true)

        assertEquals(NiuDashboardPhase.STARTING_OUTPUT, resolveNiuDashboardStatus(starting, true).phase)
        assertEquals(NiuDashboardPhase.STANDBY, resolveNiuDashboardStatus(sending, true).phase)
    }

    @Test
    fun carLifeNeedsItsOwnPictureReadySignal() {
        val waiting = ProjectionState(carLifeRunning = true)
        val ready = ProjectionState(carLifeRunning = true, pictureReady = true)

        assertEquals(NiuDashboardPhase.CARLIFE_WAITING, resolveNiuDashboardStatus(waiting, true).phase)
        assertEquals(NiuDashboardPhase.CARLIFE_READY, resolveNiuDashboardStatus(ready, true).phase)
    }

    @Test
    fun reconnectFailureIsVisibleBeforeAnOldDeviceSelection() {
        val state = ProjectionState(
            niuBleDevice = NiuBleLink.Device("AA:BB:CC:DD:EE:FF", "NIU Link"),
            connection = "仪表没有加入热点，请断电重启",
        )

        val status = resolveNiuDashboardStatus(state, true)
        assertEquals(NiuDashboardPhase.CONNECTION_LOST, status.phase)
        assertEquals("连接需要重试", status.title)
    }

    @Test
    fun scanSelectsOnlyOneCompletedPlainDevice() {
        val plain = NiuBleLink.Device("AA:BB:CC:DD:EE:FF", "NIU Link")
        val plus = NiuBleLink.Device("11:22:33:44:55:66", "NIU Link+")

        assertEquals(null, NiuBleLink.ScanState(devices = listOf(plain)).autoSelection())
        assertEquals(null, NiuBleLink.ScanState(devices = listOf(plain), scanning = true,
            completed = true).autoSelection())
        assertEquals(plain, NiuBleLink.ScanState(devices = listOf(plain, plus), completed = true)
            .autoSelection())
        assertEquals(null, NiuBleLink.ScanState(devices = listOf(plus), completed = true).autoSelection())
        assertEquals(null, NiuBleLink.ScanState(devices = listOf(plain, plus, NiuBleLink.Device(
            "AA:AA:AA:AA:AA:AA", "NIU Link")), completed = true).autoSelection())
    }

    @Test
    fun dashboardExplainsMissingRadiosAndOffersSearchAfterNoResults() {
        assertEquals(NiuDashboardPhase.WIFI_REQUIRED,
            resolveNiuDashboardStatus(ProjectionState(), wifiEnabled = false).phase)
        assertEquals(NiuDashboardPhase.BLUETOOTH_REQUIRED,
            resolveNiuDashboardStatus(ProjectionState(), wifiEnabled = true, bluetoothEnabled = false).phase)
        assertEquals(NiuDashboardPhase.NO_RESULTS,
            resolveNiuDashboardStatus(ProjectionState(), true, scan = NiuBleLink.ScanState(
                status = "未找到小牛仪表蓝牙", completed = true,
            )).phase)
    }

    @Test
    fun confirmedExitIsDistinctFromExitNotConfirmed() {
        val confirmed = resolveNiuDashboardStatus(ProjectionState(
            connection = "仪表已确认退出",
            niuFailure = "此前发生的投屏错误",
        ), true)
        assertEquals(NiuDashboardPhase.READY_TO_CONNECT, confirmed.phase)
        assertEquals("仪表已确认退出", confirmed.title)
        assertTrue(confirmed.detail.contains("仪表已切回本地界面"))
        assertEquals(NiuDashboardPhase.CONNECTION_LOST,
            resolveNiuDashboardStatus(ProjectionState(niuFailure = "未确认退出：仪表没有回应"), true).phase)
    }
}
