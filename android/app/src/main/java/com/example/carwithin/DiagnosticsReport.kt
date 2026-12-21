package com.example.carwithin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.bluetooth.BluetoothManager
import android.net.wifi.WifiManager
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local-only diagnostic bundle: no login, server, or network is required. */
internal object DiagnosticsReport {
    /** Where "my model doesn't work" reports are emailed to. */
    const val AUTHOR_EMAIL = "1650091698@qq.com"
    fun build(
        context: Context,
        state: ProjectionState,
        host: String?,
        note: String,
    ): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).format(Date())
        val logs = readLogFile(context).ifBlank {
            state.logs.asReversed().joinToString("\n")
        }
        val crash = CarWithinApplication.readCrash(context)
        return buildString {
            appendLine("CarWithin X NIU · 诊断反馈")
            appendLine("时间：$stamp")
            appendLine()
            appendLine("【App】")
            appendLine("包名：${context.packageName}")
            appendLine("版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
            appendLine("构建：${if (BuildConfig.DEBUG) "debug" else "release"}")
            appendLine()
            appendLine("【设备】")
            appendLine("厂商/型号：${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("设备/硬件：${Build.DEVICE} / ${Build.HARDWARE}")
            appendLine("Android：${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）")
            appendLine("ABI：${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}")
            appendLine()
            appendLine("【当前状态】")
            appendLine("车型：${state.model.title}")
            appendLine("车联组件：${host ?: "未选择"}")
            appendLine("连接：${state.connection}")
            appendLine("仪表连接：${if (state.connected) "是" else "否"} / 连接中：${state.connecting}")
            appendLine("输出：${state.output}")
            appendLine("CarLife：${if (state.carLifeRunning) "运行" else "停止"}"
                + " / 画面：${if (state.pictureReady) "就绪" else "未就绪"}")
            appendLine("输出会话：${if (state.outputRunning) "运行" else "停止"}"
                + " / 占位：${if (state.standby) "是" else "否"}"
                + " / 测试图：${if (state.testPattern) "是" else "否"}")
            appendLine("小牛画质档：${state.niuQualityTier.title}")
            appendLine("画布请求：${state.resolvedCanvasWidth}×${state.resolvedCanvasHeight}")
            appendLine("画布路径：${state.canvasPath.ifBlank { "无" }}")
            appendLine("画布详情：${state.canvasDetail.ifBlank { "无" }}")
            appendLine("实际画面：${state.width}×${state.height} / ${state.fps} FPS")
            appendLine("NIU BLE：${state.niuBleDevice?.name ?: "未选择"}"
                + (state.niuBleDevice?.address?.let { "（$it）" } ?: ""))
            appendLine("小牛账号：${if (state.niuLoggedIn) "已登录（${state.niuAccount}）" else "未登录"}")
            appendLine("小牛账号车辆：")
            if (state.niuVehicles.isEmpty()) {
                appendLine("  （未读取/无车辆）")
            } else {
                state.niuVehicles.forEach { vehicle ->
                    appendLine("  - ${vehicle.displayName} · ${vehicle.shortSn}")
                    appendLine("    SKU=${vehicle.sku.ifBlank { "未知" }} / 面板=${vehicle.panel ?: "未知"} / 方式=${vehicle.kind}")
                    appendLine("    照片=${vehicle.imageUrl ?: "无"}")
                    appendLine("    能力=" + vehicle.features.entries.joinToString(",") { "${it.key}=${it.value}" })
                    appendLine("    支持=${vehicle.supported} / 状态=${vehicle.statusLabel}")
                }
            }
            state.niuSelectedVehicle?.let { appendLine("当前小牛车辆：${it.displayName} · ${it.statusLabel}") }
            appendLine("蓝牙密钥来源：${state.niuBleKeySource.ifBlank { "未知" }}")
            val btOn = runCatching {
                context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
            }.getOrNull()
            val wifiOn = runCatching {
                context.applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled
            }.getOrNull()
            appendLine("开关状态：蓝牙=${btOn ?: "?"} / Wi-Fi=${wifiOn ?: "?"}")
            appendLine()
            appendLine("【问题描述】")
            appendLine(note.trim().ifBlank { "（未填写，请补充：车型、操作步骤、卡死/黑屏/退出异常）" })
            appendLine()
            appendLine("【最近日志】")
            appendLine(logs.take(30_000))
            if (!crash.isNullOrBlank()) {
                appendLine()
                appendLine("【上次崩溃】")
                appendLine(crash.take(20_000))
            }
            appendLine()
            appendLine("提示：把本文本或 .txt 文件发给 @wilsonpansys；如方便请附仪表照片/短视频。")
        }
    }

    fun write(context: Context, report: String): File {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        return File(dir, "niufx-report-$stamp.txt").apply { writeText(report) }
    }

    fun copy(context: Context, report: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("CarWithin X NIU 诊断", report))
    }

    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "CarWithin X NIU 反馈 ${BuildConfig.VERSION_NAME}")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "发送诊断日志"))
    }

    /** Compose an email to the author with the full diagnostic bundle attached. */
    fun emailToAuthor(context: Context, report: String, note: String = "") {
        val file = write(context, report)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        val subject = "CarWithin X NIU 车型无法使用反馈 ${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
        val body = buildString {
            appendLine("车型无法使用，以下为完整诊断（已附 .txt）。")
            appendLine("请补充：车型、操作步骤、现象（卡死/黑屏/无画面等）。")
            if (note.isNotBlank()) appendLine("问题描述：$note")
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(AUTHOR_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(send, "把全部诊断发到 $AUTHOR_EMAIL"))
        }.onFailure {
            // Fall back to a plain mailto (no attachment) if no email/share target.
            val mailto = Intent(Intent.ACTION_SENDTO).apply {
                data = android.net.Uri.parse("mailto:$AUTHOR_EMAIL")
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, body + "\n\n" + report.take(20000))
            }
            runCatching { context.startActivity(mailto) }
        }
    }

    private fun readLogFile(context: Context): String = runCatching {
        val file = File(context.filesDir, "carwithin.log")
        if (!file.isFile) return@runCatching ""
        file.readLines().takeLast(2000).joinToString("\n")
    }.getOrDefault("")
}
