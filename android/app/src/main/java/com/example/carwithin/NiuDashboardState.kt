package com.example.carwithin

internal enum class NiuDashboardPhase {
    EXITING,
    CONNECTING,
    CARLIFE_READY,
    CARLIFE_WAITING,
    STANDBY,
    TEST_PATTERN,
    STARTING_OUTPUT,
    CONNECTION_LOST,
    WIFI_REQUIRED,
    BLUETOOTH_REQUIRED,
    SCANNING,
    NO_RESULTS,
    CHOOSE_DEVICE,
    NEEDS_DEVICE,
    READY_TO_CONNECT,
}

internal data class NiuDashboardStatus(
    val phase: NiuDashboardPhase,
    val title: String,
    val detail: String,
)

internal fun NiuBleLink.ScanState.autoSelection(): NiuBleLink.Device? =
    devices.filterNot { '+' in it.name }.singleOrNull()?.takeIf { completed && !scanning }

internal fun resolveNiuDashboardStatus(
    state: ProjectionState,
    wifiEnabled: Boolean,
    bluetoothEnabled: Boolean = true,
    scan: NiuBleLink.ScanState = NiuBleLink.ScanState(),
): NiuDashboardStatus {
    if (state.exiting) return NiuDashboardStatus(
        NiuDashboardPhase.EXITING,
        "正在结束投屏",
        "正在等待仪表回应，通常需要约 15 秒。请保持仪表通电。",
    )
    if (state.connecting) return NiuDashboardStatus(
        NiuDashboardPhase.CONNECTING,
        "正在连接仪表",
        state.connection.ifBlank { "正在配置仪表 Wi-Fi 并等待车机响应。" },
    )
    if (state.outputRunning && !state.niuReady) return NiuDashboardStatus(
        NiuDashboardPhase.STARTING_OUTPUT,
        "正在建立投屏连接",
        "等待仪表响应并发送第一帧画面，请保持仪表通电。",
    )
    if (state.carLifeRunning && state.pictureReady) return NiuDashboardStatus(
        NiuDashboardPhase.CARLIFE_READY,
        "CarLife 画面已就绪",
        "停车后可在手机上单指点击或拖动画面。",
    )
    if (state.carLifeRunning) return NiuDashboardStatus(
        NiuDashboardPhase.CARLIFE_WAITING,
        "等待 CarLife 画面",
        state.source.ifBlank { "请在 CarWith 中完成无线连接，再回到这里。" },
    )
    if (state.outputRunning && state.standby && state.niuReady) return NiuDashboardStatus(
        NiuDashboardPhase.STANDBY,
        "正在发送待机画面",
        if (state.source.contains("失败") || state.source.contains("断开"))
            "${state.source}。已回到待机，可重新启动 CarLife。"
        else "请查看仪表。可切换到测试图或 CarLife，不用重新连接。",
    )
    if (state.outputRunning && state.testPattern && state.niuReady) return NiuDashboardStatus(
        NiuDashboardPhase.TEST_PATTERN,
        "正在发送测试图",
        "请查看仪表上的动态图案。切回待机不会断开连接。",
    )
    if (state.outputRunning && state.niuReady) return NiuDashboardStatus(
        NiuDashboardPhase.STARTING_OUTPUT,
        "投屏正在运行",
        state.output.ifBlank { "仪表视频链路已确认。" },
    )
    if (state.connection == "仪表已确认退出") return NiuDashboardStatus(
        NiuDashboardPhase.READY_TO_CONNECT,
        "仪表已确认退出",
        state.niuFailure?.takeIf { it.isNotBlank() && !it.startsWith("未确认退出") }
            ?.let { "仪表已切回本地界面。结束前发生的投屏错误：$it" }
            ?: "可以重新连接并投屏。",
    )
    val failure = state.niuFailure ?: state.connection.takeIf { text ->
        text.contains("断开") || text.contains("失败") || text.contains("异常") ||
            text.contains("没有加入热点") || text.contains("超时") || text.contains("尚未就绪")
    }
    if (!failure.isNullOrBlank()) return NiuDashboardStatus(
        NiuDashboardPhase.CONNECTION_LOST,
        if (failure.startsWith("未确认退出")) "请检查仪表是否已退出" else "连接需要重试",
        failure,
    )
    if (!wifiEnabled) return NiuDashboardStatus(
        NiuDashboardPhase.WIFI_REQUIRED,
        "请开启手机 Wi-Fi",
        "开启 Wi-Fi 后，手机才能创建用于投屏的本地热点。",
    )
    if (!bluetoothEnabled) return NiuDashboardStatus(
        NiuDashboardPhase.BLUETOOTH_REQUIRED,
        "请开启手机蓝牙",
        "需要蓝牙来搜索仪表并配置 Wi-Fi。",
    )
    if (state.niuBleDevice == null && scan.scanning) return NiuDashboardStatus(
        NiuDashboardPhase.SCANNING,
        "正在搜索附近仪表",
        if (scan.devices.isEmpty()) "请给仪表通电并靠近手机。搜索最多需要 15 秒。"
        else "已发现 ${scan.devices.size} 台设备。可以直接选择，也可以等搜索结束。",
    )
    if (state.niuBleDevice == null && scan.devices.isNotEmpty()) return NiuDashboardStatus(
        NiuDashboardPhase.CHOOSE_DEVICE,
        "选择你的仪表",
        "已发现 ${scan.devices.size} 台设备，请根据名称和蓝牙地址选择。",
    )
    if (state.niuBleDevice == null && scan.status.isNotBlank()) return NiuDashboardStatus(
        NiuDashboardPhase.NO_RESULTS,
        if (scan.completed) "没有找到附近仪表" else "搜索没有完成",
        if (scan.completed) "确认仪表已通电，退出小牛 App，并断开其他手机的蓝牙连接。" else scan.status,
    )
    if (state.niuBleDevice == null) return NiuDashboardStatus(
        NiuDashboardPhase.NEEDS_DEVICE,
        "连接你的仪表",
        "给 FX Pro 通电，把手机靠近仪表，再搜索 NIU Link。",
    )
    return NiuDashboardStatus(
        NiuDashboardPhase.READY_TO_CONNECT,
        "准备连接仪表",
        "连接后先显示待机画面，再选择测试图或 CarLife。",
    )
}
