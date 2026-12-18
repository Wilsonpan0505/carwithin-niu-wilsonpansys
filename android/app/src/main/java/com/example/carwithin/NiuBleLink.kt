// SPDX-License-Identifier: AGPL-3.0-only
package com.example.carwithin

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal val NIU_LINK_SERVICE_UUID: UUID =
    UUID.fromString("8ec94e30-f315-4f60-9fb8-838830daea52")

/**
 * Android scanners sometimes omit the local name when macOS grants little
 * advertising space.  The primary NIU service UUID remains in the scan record,
 * so accept it as an unambiguous fallback for the Mac-hosted simulator.
 */
internal fun resolveNiuBleName(
    rawName: String,
    serviceUuids: List<UUID>,
    manufacturerData: ByteArray? = null,
): String? {
    val trimmed = rawName.trim()
    if (trimmed.startsWith("NIU Link", ignoreCase = true)) return trimmed
    if (NIU_LINK_SERVICE_UUID in serviceUuids) return "NIU Link"
    val manufacturerText = manufacturerData?.toString(Charsets.US_ASCII).orEmpty()
    return if (manufacturerText.contains("NIU_FXPRO_MAC_SIM", ignoreCase = true)) {
        "NIU Link (Mac)"
    } else {
        null
    }
}

/**
 * BLE provisioning for the NIU FX Pro five-inch instrument.
 *
 * The official app only connects the instrument to Wi-Fi while navigation
 * projection is running, so this link reproduces that step on its own: it runs
 * the official seven-frame session handshake, pushes the 133c Wi-Fi
 * configuration frame, then polls the official legacy read.tcpHost field until
 * the instrument reports its address.  The caller then starts TCP 11119 while
 * this BLE link remains open.
 */
@SuppressLint("MissingPermission")
internal class NiuBleLink(
    private val context: Context,
    private val device: Device,
    private val ssid: String,
    private val password: String,
    /** Candidate v34 AES keys; tried in order until the instrument answers 01b4. */
    private val bleKeys: List<String> = listOf(BLE_PASSWORD),
    private val onStatus: (String, Boolean) -> Unit,
    private val onLog: (String) -> Unit,
    private val onDone: () -> Unit,
    private val onFailed: (String) -> Unit,
    private val onHost: (String) -> Unit = {},
) {
    data class Device(val address: String, val name: String)
    data class ScanState(
        val devices: List<Device> = emptyList(),
        val status: String = "",
        val scanning: Boolean = false,
        val observedCount: Int = 0,
        val observedSamples: List<String> = emptyList(),
        val completed: Boolean = false,
    )

    class Scanner(private val context: Context) {
        private val main = Handler(Looper.getMainLooper())
        private val mutableState = MutableStateFlow(ScanState())
        val state = mutableState.asStateFlow()
        private var scanner: BluetoothLeScanner? = null
        private var callback: ScanCallback? = null
        private val timeout = Runnable { stop(completed = true) }

        fun start() {
            stop()
            mutableState.value = ScanState()
            if (!hasPermissions(context, scan = true)) {
                stop("请允许蓝牙与附近设备权限")
                return
            }
            val bleScanner = adapter(context)?.bluetoothLeScanner
            if (bleScanner == null) {
                stop("请开启蓝牙后重新扫描仪表")
                return
            }
            try {
                val seenAddresses = mutableSetOf<String>()
                val candidate = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val bleDevice = result.device ?: return
                        val rawName = (result.scanRecord?.deviceName
                            ?: runCatching { bleDevice.name }.getOrNull()).orEmpty().trim()
                        val serviceUuids = result.scanRecord?.serviceUuids
                            ?.map { it.uuid }
                            .orEmpty()
                        val manufacturerData = result.scanRecord?.manufacturerSpecificData
                            ?.takeIf { it.size() > 0 }
                            ?.valueAt(0)
                        val found = resolveNiuBleName(rawName, serviceUuids, manufacturerData)
                            ?.let { Device(bleDevice.address, it) }
                        main.post {
                            if (callback !== this) return@post
                            if (seenAddresses.add(bleDevice.address)) {
                                val sample = "${rawName.ifBlank { "(无名)" }} ${bleDevice.address.takeLast(5)}"
                                val current = mutableState.value
                                val samples = (current.observedSamples + sample).take(5)
                                mutableState.value = current.copy(
                                    observedCount = seenAddresses.size,
                                    observedSamples = samples,
                                    status = if (current.scanning) {
                                        "正在扫描小牛仪表蓝牙…已收到 ${seenAddresses.size} 个 BLE 广播"
                                    } else {
                                        current.status
                                    },
                                )
                            }
                            val current = mutableState.value
                            if (found != null && current.devices.none { it.address == found.address }) {
                                mutableState.value = current.copy(devices = current.devices + found)
                            }
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        main.post { if (callback === this) stop("仪表蓝牙扫描失败（$errorCode）") }
                    }
                }
                scanner = bleScanner
                callback = candidate
                mutableState.value = ScanState(status = "正在扫描小牛仪表蓝牙…", scanning = true)
                bleScanner.startScan(
                    null,
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    candidate,
                )
                main.postDelayed(timeout, 15_000)
            } catch (_: SecurityException) {
                stop("请允许蓝牙扫描权限")
            } catch (_: IllegalStateException) {
                stop("请开启蓝牙后重新扫描仪表")
            }
        }

        fun stop(status: String? = null, completed: Boolean = false) {
            main.removeCallbacks(timeout)
            callback?.let { cb -> runCatching { scanner?.stopScan(cb) } }
            callback = null
            scanner = null
            val current = mutableState.value
            if (status != null || current.scanning) {
                mutableState.value = current.copy(
                    scanning = false,
                    completed = completed,
                    status = status ?: if (current.devices.isEmpty())
                        buildString {
                            append("未找到小牛仪表蓝牙。")
                            if (current.observedCount == 0) {
                                append("扫描期间没有收到任何 BLE 广播")
                            } else {
                                append("共收到 ${current.observedCount} 个 BLE 广播")
                                if (current.observedSamples.isNotEmpty()) {
                                    append("，样例：")
                                    append(current.observedSamples.joinToString("、"))
                                }
                            }
                        }
                    else "点击下方仪表蓝牙开始配网",
                )
            }
        }

    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var ticketChar: BluetoothGattCharacteristic? = null
    private var closed = false
    private var firstKey: String? = null
    private var random1: String? = null
    private var r94: String? = null
    private var fresh: String? = null
    private var stage = 0
    private var pendingChallenge: String? = null
    private var transportReady = false
    private var hostPollStarted = false
    private var hostPollDeadline = 0L
    private var ticketMac = ""
    private var keyIndex = 0

    // Serialized single-flight write path (ported from LuoJuly/Carwithin_NIU).
    private val writeQueue = ArrayDeque<QueuedWrite>()
    private var writeInFlight = false
    private var writeStartFailures = 0
    private val writeTimeout = Runnable { onWriteFinished(false) }

    private val b4Timeout = Runnable {
        if (!closed && stage == STAGE_TOKEN) tryNextKey("仪表未回应 01b4")
    }

    private val connectTimeout = Runnable {
        fail("仪表蓝牙连接超时（可能被小牛 App/另一台手机占用）。请退出小牛 App、关闭其他手机蓝牙后重试")
    }

    fun start() {
        main.post {
            if (closed) return@post
            if (!hasPermissions(context, scan = false)) {
                fail("请先授予蓝牙及附近 Wi-Fi 设备权限")
                return@post
            }
            val bluetooth = adapter(context)
            if (bluetooth?.isEnabled != true) {
                fail("请开启蓝牙后重试")
                return@post
            }
            onStatus("正在连接仪表蓝牙 ${device.name}…", true)
            onLog("小牛 BLE：开始连接 ${device.name} (${device.address})")
            main.postDelayed(connectTimeout, 15_000)
            try {
                gatt = bluetooth.getRemoteDevice(device.address)
                    .connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) fail("无法发起仪表蓝牙连接")
            } catch (error: RuntimeException) {
                fail("仪表蓝牙连接异常：${error.message}")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = onMain(g) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                transportReady = false
                if (stage < STAGE_POLLING) {
                    fail("仪表蓝牙连接失败（status=$status，可能被小牛 App/另一台手机占用）")
                    return@onMain
                }
                // The instrument often drops BLE while it brings Wi-Fi up.  The
                // cast window is still open, so the link is re-established and
                // the address poll continues on the new connection.
                onLog("小牛 BLE：链路断开（status=$status），准备重连")
                scheduleReconnect()
                return@onMain
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                transportReady = false
                onStatus("蓝牙已连接，正在发现服务…", true)
                onLog("小牛 BLE：GATT 已连接，发现服务")
                if (!g.discoverServices()) fail("无法发现仪表蓝牙服务")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = onMain(g) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("发现仪表蓝牙服务失败（$status）")
                return@onMain
            }
            var notify: BluetoothGattCharacteristic? = null
            var write: BluetoothGattCharacteristic? = null
            var ticket: BluetoothGattCharacteristic? = null
            for (service in g.services) {
                for (characteristic in service.characteristics) {
                    when (characteristic.uuid) {
                        NOTIFY_UUID -> notify = characteristic
                        WRITE_UUID -> write = characteristic
                        TICKET_UUID -> ticket = characteristic
                    }
                }
            }
            if (notify == null || write == null || ticket == null) {
                fail("未找到小牛 BLE 特征值，请确认仪表固件版本")
                return@onMain
            }
            writeChar = write
            ticketChar = ticket
            val cccd = notify.getDescriptor(CCCD_UUID)
            if (cccd == null) {
                fail("小牛通知特征值缺少描述符")
                return@onMain
            }
            val value = when {
                (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ->
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                (notify.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 ->
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> {
                    fail("小牛通知特征值不支持通知")
                    return@onMain
                }
            }
            if (!g.setCharacteristicNotification(notify, true) || !writeDescriptorCompat(g, cccd, value)) {
                fail("无法启用仪表蓝牙通知")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = onMain(g) {
            if (descriptor.uuid != CCCD_UUID) return@onMain
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("启用仪表蓝牙通知失败（$status）")
                return@onMain
            }
            transportReady = true
            main.postDelayed({
                if (closed || gatt !== g) return@postDelayed
                if (stage >= STAGE_POLLING) {
                    // Resume the address poll on the re-established link; the
                    // session key from the original handshake is still valid.
                    onLog("小牛 BLE：链路已恢复，继续读取地址")
                    startHostPolling(200)
                } else {
                    if (reconnectAttempts > 0) {
                        fail("仪表蓝牙在配网完成前断开")
                        return@postDelayed
                    }
                    requestTicket(g)
                }
            }, 200)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (ch.uuid == NOTIFY_UUID) {
                val copy = value.copyOf()
                onMain(g) { handleIncoming(copy) }
            }
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && ch.uuid == NOTIFY_UUID) {
                val copy = ch.value?.copyOf() ?: return
                onMain(g) { handleIncoming(copy) }
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = onMain(g) {
            if (ch.uuid != TICKET_UUID) return@onMain
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("读取仪表票据失败（$status）")
                return@onMain
            }
            sendToken(NiuBleAuth.toHex(value))
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33 || ch.uuid != TICKET_UUID) return
            val value = ch.value?.copyOf() ?: return
            onMain(g) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("读取仪表票据失败（$status）")
                    return@onMain
                }
                sendToken(NiuBleAuth.toHex(value))
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = onMain(g) {
            if (ch.uuid != WRITE_UUID) return@onMain
            onWriteFinished(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    private fun requestTicket(g: BluetoothGatt) {
        val characteristic = ticketChar ?: return
        try {
            if (!g.readCharacteristic(characteristic)) fail("无法发起票据读取")
        } catch (_: SecurityException) {
            fail("仪表蓝牙权限已撤销")
        }
    }

    private fun parseTicket(text: String): Map<String, String> {
        val fields = text.split("&").mapNotNull { part ->
            val index = part.indexOf('=')
            if (index > 0) part.substring(0, index) to part.substring(index + 1) else null
        }.toMap()
        onLog("小牛 BLE：票据 did=${fields["did"]} sver=${fields["sver"]}")
        return fields
    }

    private fun sendToken(ticketHex: String) {
        val ticket = parseTicket(String(NiuBleAuth.fromHex(ticketHex), Charsets.US_ASCII))
        ticketMac = ticket["did"].orEmpty()
        keyIndex = 0
        attemptToken()
    }

    private fun attemptToken() {
        val key = bleKeys.getOrNull(keyIndex) ?: bleKeys.lastOrNull() ?: BLE_PASSWORD
        val token = NiuBleAuth.makeV34(key, ticketMac)
        firstKey = token[1]
        random1 = token[2]
        stage = STAGE_TOKEN
        onStatus("正在与仪表蓝牙握手…", true)
        val label = if (bleKeys.size > 1) "（密钥 ${keyIndex + 1}/${bleKeys.size}）" else ""
        onLog("小牛 BLE：[1] 013401 random1=${token[2]} $label")
        main.removeCallbacks(b4Timeout)
        main.postDelayed(b4Timeout, 3500)
        enqueueWrite(NiuBleAuth.fromHex(token[0])) { ok ->
            if (!ok && !closed) fail("发送握手令牌失败")
        }
    }

    private fun tryNextKey(reason: String) {
        main.removeCallbacks(b4Timeout)
        if (keyIndex + 1 < bleKeys.size) {
            keyIndex++
            onLog("小牛 BLE：握手失败（$reason），换备用密钥重试")
            attemptToken()
        } else {
            fail("仪表蓝牙握手失败（$reason）。可能仍被小牛 App/另一台手机占用，或该车密钥没取到。请登录小牛账号后重试，并给仪表断电重启、断开其他手机")
        }
    }

    private fun handleIncoming(frame: ByteArray) {
        val hex = NiuBleAuth.toHex(frame)
        val currentKey = firstKey ?: return
        try {
            when {
                hex.startsWith("01b4") && stage == STAGE_TOKEN -> {
                    val session = NiuBleAuth.parseB4(hex, currentKey)
                    onLog("小牛 BLE：[2] 01b4 r94=$session 回显 random1=${session.startsWith(random1.orEmpty())}")
                    if (!session.startsWith(random1.orEmpty())) {
                        tryNextKey("回显不匹配")
                        return
                    }
                    main.removeCallbacks(b4Timeout)
                    r94 = session
                    val answer = NiuBleAuth.makeA14(session)
                    fresh = answer[1]
                    stage = STAGE_ANSWER
                    onLog("小牛 BLE：[3] 011400 fresh=${answer[1]}")
                    enqueueWrite(NiuBleAuth.fromHex(answer[0])) { ok ->
                        if (!ok && !closed) fail("发送挑战应答失败")
                    }
                }
                hex.startsWith("0194") && stage == STAGE_ANSWER -> {
                    val session = r94 ?: return
                    if (!NiuBleAuth.checkFresh(hex, session, fresh.orEmpty())) {
                        fail("仪表未回显 fresh，握手失败")
                        return
                    }
                    onLog("小牛 BLE：[4] 0194 已回显 fresh")
                    stage = STAGE_CONFIG
                    pushWifi()
                }
                hex.startsWith("5aa5") -> handleHostReply(hex)
                hex.startsWith("0125") -> {
                    pendingChallenge = hex
                    if (stage >= STAGE_POLLING) answerSecondChallenge()
                }
            }
        } catch (error: RuntimeException) {
            fail("握手帧解析失败：${error.message}")
        }
    }

    /**
     * Replay the official Wi-Fi setup order captured from the FX Pro: the two
     * ECU commands and four preparation frames precede the 13 3C Wi-Fi frame.
     * The 0125 second challenge is answered immediately after that frame.
     */
    private fun pushWifi() {
        val current = gatt ?: return
        if (closed || stage != STAGE_CONFIG) return
        val session = r94 ?: return
        val now = System.currentTimeMillis() / 1000L

        fun ecu(cmdId: String) = NiuBleAuth.makeA05(cmdId, now, now + 60, cmdId, session)

        onStatus("正在下发 Wi-Fi 配置 $ssid…", true)
        onLog("小牛 BLE：[8] 配置序列，热点 $ssid")
        val wifiFrame = NiuBleAuth.makeWifiFrame(ssid, password)
        val sequence = listOf(
            ecu("0000000f"),
            NiuBleAuth.WIFI_PREP_FRAME_1,
            ecu("00167224"),
            NiuBleAuth.WIFI_PREP_FRAME_2,
            NiuBleAuth.WIFI_PREP_FRAME_3,
            NiuBleAuth.WIFI_PREP_FRAME_3,
            wifiFrame,
        )
        runCatching { current.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
        sendSequence(sequence, 0, sequence.indexOf(wifiFrame)) {
            main.removeCallbacks(connectTimeout)
            stage = STAGE_POLLING
            onStatus("配网已下发，等待仪表报告 11119 地址…", true)
            startHostPolling(HOST_POLL_MS)
        }
    }

    /**
     * Write a list of frames one at a time.  When the Wi-Fi configuration frame
     * has just gone out, the second challenge is answered in place before the
     * remaining frames are sent, exactly like the verified Mac sequence.
     */
    private fun sendSequence(frames: List<String>, index: Int, wifiIndex: Int, done: () -> Unit) {
        if (closed) return
        if (index >= frames.size) {
            done()
            return
        }
        writeFrameWithRetry(NiuBleAuth.fromHex(frames[index]), CONFIG_FRAME_RETRIES) { ok ->
            if (!ok) {
                if (!closed) fail("发送配置帧失败（第 ${index + 1} 帧）")
                return@writeFrameWithRetry
            }
            if (index == wifiIndex) {
                main.postDelayed({
                    if (closed) return@postDelayed
                    answerSecondChallenge()
                    main.postDelayed({ sendSequence(frames, index + 1, wifiIndex, done) }, 200)
                }, 200)
            } else {
                main.postDelayed({ sendSequence(frames, index + 1, wifiIndex, done) }, 200)
            }
        }
    }

    private fun startHostPolling(delayMs: Long) {
        if (closed || hostReported || stage < STAGE_POLLING) return
        if (!hostPollStarted) {
            hostPollStarted = true
            hostPollAttempt = 0
            hostPollDeadline = System.currentTimeMillis() + HOST_POLL_TIMEOUT_MS
            onLog("小牛 BLE：每 ${HOST_POLL_MS}ms 查询一次 read.tcpHost")
        }
        main.removeCallbacks(hostPoll)
        main.postDelayed(hostPoll, delayMs)
    }

    /**
     * The FX Pro official app uses the legacy 10-byte read command for field
     * 100056.  Its 47-byte answer contains the instrument's TCP host, so no
     * subnet scan is needed once this returns.
     */
    private val hostPoll = object : Runnable {
        override fun run() {
            if (closed || hostReported) return
            if (System.currentTimeMillis() >= hostPollDeadline || hostPollAttempt >= HOST_POLL_LIMIT) {
                hostPollTimedOut()
                return
            }
            if (!transportReady) {
                main.postDelayed(this, HOST_POLL_RETRY_MS)
                return
            }
            if (writeInFlight || writeQueue.isNotEmpty()) {
                main.postDelayed(this, HOST_POLL_RETRY_MS)
                return
            }
            enqueueWrite(NiuBleAuth.fromHex(NiuBleAuth.makeReadTcpHostFrame())) { }
            hostPollAttempt++
            main.postDelayed(this, HOST_POLL_MS)
        }
    }

    private fun hostPollTimedOut() {
        if (hostReported) return
        hostTimedOut = true
        main.removeCallbacks(hostPoll)
        onLog("小牛 BLE：18 秒内未读到仪表地址，改为扫描热点网段")
        finishProvisioning()
    }

    private var reconnectAttempts = 0

    /** Re-establish the GATT link during the cast window without re-handshaking. */
    private fun scheduleReconnect() {
        if (closed || reconnectAttempts >= RECONNECT_LIMIT) {
            onLog("小牛 BLE：重连次数已用完")
            return
        }
        reconnectAttempts++
        main.postDelayed({
            if (closed) return@postDelayed
            val bluetooth = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            if (bluetooth == null || !bluetooth.isEnabled) return@postDelayed
            onLog("小牛 BLE：重连 ${reconnectAttempts}/${RECONNECT_LIMIT}")
            runCatching {
                gatt?.close()
                gatt = bluetooth.getRemoteDevice(device.address)
                    .connectGatt(context, false, gattCallback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
            }.onFailure { fail("蓝牙重连失败：${it.message}") }
        }, RECONNECT_DELAY_MS)
    }

    private var hostPollAttempt = 0
    private var hostReported = false
    @Volatile var hostTimedOut = false
        private set

    private fun handleHostReply(hex: String) {
        if (hostReported) return
        val host = NiuBleAuth.parseTcpHost(hex) ?: return
        hostReported = true
        main.removeCallbacks(hostPoll)
        onStatus("仪表已入网，准备连接 TCP 11119…", true)
        onLog("小牛 BLE：仪表地址 $host（read.tcpHost 第 ${hostPollAttempt} 次回复）")
        onHost(host)
        finishProvisioning()
    }

    private var provisioningDone = false

    /** Hands control back to the caller exactly once, after the address step. */
    private fun finishProvisioning() {
        if (provisioningDone) return
        provisioningDone = true
        onDone()
    }

    private fun answerSecondChallenge() {
        val session = r94 ?: return
        val challenge = pendingChallenge ?: return
        pendingChallenge = null
        onLog("小牛 BLE：应答 0125 二次挑战")
        val bytes = NiuBleAuth.fromHex(NiuBleAuth.makeA5(NiuBleAuth.parseN(challenge, session), session))
        enqueueWrite(bytes) { ok -> if (!ok) onLog("小牛 BLE：二次应答发送失败") }
    }

    // ---- Serialized single-flight write path ----------------------------------
    // Every frame is written one at a time; the next frame only starts after the
    // previous write's onCharacteristicWrite callback (or a bounded timeout).
    // This stops the later Wi-Fi frames from being queued into GATT_BUSY and
    // failing ("发送配置帧失败（第 6/7 帧）").

    private class QueuedWrite(val bytes: ByteArray, val onDone: (Boolean) -> Unit)

    private fun enqueueWrite(bytes: ByteArray, onDone: (Boolean) -> Unit) {
        main.post {
            if (closed) {
                onDone(false)
                return@post
            }
            writeQueue.addLast(QueuedWrite(bytes.copyOf(), onDone))
            pumpWrite()
        }
    }

    private fun pumpWrite() {
        if (closed || writeInFlight || writeQueue.isEmpty()) return
        val current = gatt
        val characteristic = writeChar
        if (current == null || characteristic == null || !transportReady) return
        val head = writeQueue.first()
        val started = startWrite(current, characteristic, head.bytes)
        if (!started) {
            writeStartFailures++
            if (writeStartFailures > 40) {
                writeStartFailures = 0
                writeQueue.removeFirst()
                head.bytes.fill(0)
                head.onDone(false)
                pumpWrite()
            } else {
                main.postDelayed({ pumpWrite() }, 50)
            }
            return
        }
        writeStartFailures = 0
        writeInFlight = true
        main.removeCallbacks(writeTimeout)
        main.postDelayed(writeTimeout, WRITE_TIMEOUT_MS)
    }

    private fun onWriteFinished(success: Boolean) {
        main.removeCallbacks(writeTimeout)
        if (!writeInFlight) return
        writeInFlight = false
        if (writeQueue.isEmpty()) return
        val head = writeQueue.removeFirst()
        head.bytes.fill(0)
        head.onDone(success)
        pumpWrite()
    }

    private fun writeFrameWithRetry(bytes: ByteArray, retries: Int, onDone: (Boolean) -> Unit) {
        enqueueWrite(bytes) { ok ->
            if (ok) {
                onDone(true)
            } else if (retries > 0 && !closed && transportReady) {
                main.postDelayed({ writeFrameWithRetry(bytes, retries - 1, onDone) }, 150)
            } else {
                onDone(false)
            }
        }
    }

    private fun startWrite(
        current: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray,
    ): Boolean {
        // The official app uses an ATT Write Request for the 40-byte Wi-Fi
        // frame (captured as opcode 0x12).  Prefer normal write-with-response
        // whenever the characteristic advertises it.
        val writeType = if (
            (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        ) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                current.writeCharacteristic(
                    characteristic, bytes, writeType
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    characteristic.writeType = writeType
                    characteristic.value = bytes
                    current.writeCharacteristic(characteristic)
                }
            }
        } catch (_: SecurityException) {
            false
        }
    }

    private fun writeDescriptorCompat(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    descriptor.value = value
                    g.writeDescriptor(descriptor)
                }
            }
        } catch (_: SecurityException) {
            false
        }
    }

    private fun onMain(g: BluetoothGatt, action: () -> Unit) {
        main.post {
            if (closed || g !== gatt) return@post
            try {
                action()
            } catch (_: SecurityException) {
                fail("仪表蓝牙权限已撤销")
            }
        }
    }

    private fun fail(reason: String) {
        if (closed) return
        onLog("小牛 BLE 结束：$reason")
        cleanup()
        onFailed(reason)
    }

    fun close() {
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup()
        else main.post(::cleanup)
    }

    private fun cleanup() {
        if (closed) return
        closed = true
        main.removeCallbacks(connectTimeout)
        main.removeCallbacks(b4Timeout)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        main.removeCallbacks(hostPoll)
        main.removeCallbacks(writeTimeout)
        writeQueue.clear()
        writeInFlight = false
        writeStartFailures = 0
        gatt = null
        writeChar = null
        ticketChar = null
        transportReady = false
    }

    companion object {
        /** Built-in fallback key (works on early-firmware scooters such as the dev's own). */
        const val FALLBACK_BLE_KEY = "yvfitpGW8lG8pFuE"
        private const val BLE_PASSWORD = FALLBACK_BLE_KEY

        private const val WRITE_TIMEOUT_MS = 4_000L
        private const val CONFIG_FRAME_RETRIES = 2

        private const val STAGE_TOKEN = 1
        private const val STAGE_ANSWER = 2
        private const val STAGE_CONFIG = 3
        private const val STAGE_POLLING = 4
        private const val HOST_POLL_MS = 1000L
        private const val HOST_POLL_RETRY_MS = 250L
        private const val HOST_POLL_TIMEOUT_MS = 18_000L
        private const val HOST_POLL_LIMIT = 18
        private const val RECONNECT_LIMIT = 4
        private const val RECONNECT_DELAY_MS = 800L

        val NOTIFY_UUID: UUID = UUID.fromString("8ec94e31-f315-4f60-9fb8-838830daea52")
        val WRITE_UUID: UUID = UUID.fromString("8ec94e32-f315-4f60-9fb8-838830daea52")
        val TICKET_UUID: UUID = UUID.fromString("7ee484ea-fbc4-11ed-be56-0242ac120002")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun permissions(scan: Boolean): Array<String> = when {
            Build.VERSION.SDK_INT >= 33 -> if (scan) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            Build.VERSION.SDK_INT >= 31 -> if (scan) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
            } else {
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
            }
            else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        fun hasPermissions(context: Context, scan: Boolean): Boolean =
            permissions(scan).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        private fun adapter(context: Context): BluetoothAdapter? =
            context.getSystemService(BluetoothManager::class.java)?.adapter
    }
}
