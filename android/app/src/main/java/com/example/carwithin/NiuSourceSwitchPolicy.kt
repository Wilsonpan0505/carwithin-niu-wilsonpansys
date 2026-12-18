package com.example.carwithin

internal object NiuSourceSwitchPolicy {
    fun shouldStopOutputBeforeCarLife(usesNiuFxPro: Boolean, testPattern: Boolean): Boolean =
        testPattern && !usesNiuFxPro

    fun shouldMarkReady(
        usesNiuFxPro: Boolean,
        outputSessionCurrent: Boolean,
        bytesSent: Long,
    ): Boolean = usesNiuFxPro && outputSessionCurrent && bytesSent > 0

    fun shouldKeepOutputOnCarLifeFailure(usesNiuFxPro: Boolean, outputSessionActive: Boolean): Boolean =
        usesNiuFxPro && outputSessionActive

    fun shouldCompleteExit(
        exiting: Boolean,
        expectedSession: Any?,
        callbackSession: Any,
    ): Boolean = exiting && expectedSession === callbackSession

    fun niuExitFailure(
        result: NiuExitResult,
        detail: String?,
        previousFailure: String?,
    ): String? {
        val reason = when (result) {
            NiuExitResult.ACKNOWLEDGED -> return previousFailure?.takeIf { it.isNotBlank() }
            NiuExitResult.NOT_STARTED -> "投屏会话未启动，未发送退出帧"
            NiuExitResult.WRITE_FAILED -> withDetail("退出帧发送失败", detail)
            NiuExitResult.HEARTBEAT_FAILED -> withDetail("退出心跳发送失败", detail)
            NiuExitResult.TIMED_OUT -> "等待 06 08 确认超时"
            NiuExitResult.INTERRUPTED -> "等待退出确认被中断"
            NiuExitResult.CHANNEL_CLOSED -> withDetail("TCP 通道未建立或已关闭，未收到 06 08", detail)
            NiuExitResult.FALLBACK -> detail?.takeIf { it.isNotBlank() }
                ?: "退出流程超过 40 秒仍未收到结果"
        }
        return buildString {
            append("未确认退出：")
            append(reason)
            previousFailure?.takeIf { it.isNotBlank() }?.let {
                append("；此前错误：")
                append(it)
            }
        }
    }

    private fun withDetail(reason: String, detail: String?): String =
        detail?.takeIf { it.isNotBlank() }?.let { "$reason：$it" } ?: reason
}
