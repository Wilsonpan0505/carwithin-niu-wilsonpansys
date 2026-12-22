package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

internal val carLifeFrameRates = listOf(20, 30, 60)
private const val DEFAULT_CARLIFE_FPS = 60

internal enum class CarLifeResolutionMode(val title: String, val note: String) {
    AUTO("自动冗余", "800×336 → 960×400 → 1024×430 → 848×480"),
    INSTRUMENT_PROPORTIONAL("车机等比高清", "默认·按当前仪表比例放大"),
    PHONE_PROPORTIONAL("手机等比横屏", "按手机屏幕比例自动适配"),
    WIDE_960("960×400 宽屏", "约 2.4:1，缩放填满 800×336"),
    WIDE_1024("1024×430 宽屏", "约 2.38:1，缩放填满 800×336"),
    HD_1080("1920×1080", "16:9 1080p"),
    HD_900("1600×900", "16:9 超清"),
    HD_720("1280×720", "16:9 偏大字"),
    SD_480("848×480", "原版小屏大字"),
}

private val DEFAULT_CARLIFE_RESOLUTION_MODE = CarLifeResolutionMode.AUTO

/** One canvas request in the NIU redundancy chain. */
internal data class CarLifeCanvasChoice(
    val mode: CarLifeResolutionMode,
    val width: Int,
    val height: Int,
    val label: String,
) {
    val size: String get() = "${width}×${height}"
}

internal fun proportionalCanvasSize(
    sourceWidth: Int,
    sourceHeight: Int,
    forceLandscape: Boolean,
    maxLong: Int = 1920,
    maxShort: Int = 1080,
): Pair<Int, Int> {
    val rawW = sourceWidth.coerceAtLeast(1)
    val rawH = sourceHeight.coerceAtLeast(1)
    val (w, h) = if (forceLandscape && rawH > rawW) rawH to rawW else rawW to rawH
    val landscape = w >= h
    val limitW = if (landscape) maxLong else maxShort
    val limitH = if (landscape) maxShort else maxLong
    val scale = minOf(limitW.toDouble() / w, limitH.toDouble() / h)
    fun align8(value: Double, limit: Int): Int {
        val rounded = ((value / 8.0) + 0.5).toInt() * 8
        return rounded.coerceIn(320, limit and -8)
    }
    return align8(w * scale, limitW) to align8(h * scale, limitH)
}

internal fun resolveCarLifeCanvas(
    mode: CarLifeResolutionMode,
    model: InstrumentModel,
    phoneWidth: Int,
    phoneHeight: Int,
): Pair<Int, Int> = when (mode) {
    CarLifeResolutionMode.AUTO ->
        if (model.usesNiuFxPro) model.profile?.let { it.width() to it.height() } ?: (800 to 336)
        else {
            val profile = model.profile
            if (profile != null) proportionalCanvasSize(profile.width(), profile.height(), forceLandscape = false)
            else proportionalCanvasSize(phoneWidth, phoneHeight, forceLandscape = true)
        }
    CarLifeResolutionMode.PHONE_PROPORTIONAL ->
        proportionalCanvasSize(phoneWidth, phoneHeight, forceLandscape = true)
    CarLifeResolutionMode.INSTRUMENT_PROPORTIONAL -> {
        val profile = model.profile
        if (profile != null) proportionalCanvasSize(profile.width(), profile.height(), forceLandscape = false)
        else proportionalCanvasSize(phoneWidth, phoneHeight, forceLandscape = true)
    }
    CarLifeResolutionMode.WIDE_960 -> 960 to 400
    CarLifeResolutionMode.WIDE_1024 -> 1024 to 430
    CarLifeResolutionMode.HD_1080 -> 1920 to 1080
    CarLifeResolutionMode.HD_900 -> 1600 to 900
    CarLifeResolutionMode.HD_720 -> 1280 to 720
    CarLifeResolutionMode.SD_480 -> InstrumentOutput.WIDTH to InstrumentOutput.HEIGHT
}

/**
 * NIU 5-inch dashboards reserve 800×336 for the video layer.  CarWith may
 * reject a non-16:9 canvas, so AUTO keeps the native size first and falls
 * back to wide canvases that still fill the same output, then to the standard
 * CarLife 848×480 canvas.
 */
internal fun carLifeCanvasPlan(
    mode: CarLifeResolutionMode,
    model: InstrumentModel,
    phoneWidth: Int,
    phoneHeight: Int,
): List<CarLifeCanvasChoice> {
    if (model.usesNiuFxPro && mode == CarLifeResolutionMode.AUTO) {
        // Ask for the instrument's native size only. Whatever the host reports back
        // (some hosts force their own canvas) is accepted and FIT into this output;
        // we never probe alternative sizes, matching current CarWithin behaviour.
        val width = model.profile?.width() ?: 800
        val height = model.profile?.height() ?: 336
        return listOf(
            CarLifeCanvasChoice(CarLifeResolutionMode.INSTRUMENT_PROPORTIONAL, width, height, "原生 ${width}×${height}"),
        )
    }
    val (width, height) = resolveCarLifeCanvas(mode, model, phoneWidth, phoneHeight)
    return listOf(CarLifeCanvasChoice(mode, width, height, mode.title))
}

internal fun carLifeCanvasPath(
    host: String,
    choice: CarLifeCanvasChoice,
    actualWidth: Int,
    actualHeight: Int,
    outputWidth: Int,
    outputHeight: Int,
    index: Int,
    total: Int,
): String {
    val prefix = if (total > 1) "第 ${index + 1}/$total 档 · " else ""
    val source = "$host · $prefix${choice.label}"
    val output = "${outputWidth}×${outputHeight}"
    return if (actualWidth == choice.width && actualHeight == choice.height) {
        "$source → $output" + when {
            actualWidth == outputWidth && actualHeight == outputHeight -> "（1:1）"
            choice.width == 848 && outputWidth == 800 -> "（FIT 留边）"
            else -> "（缩放填充）"
        }
    } else {
        "$source · 宿主覆盖 ${actualWidth}×${actualHeight} → $output（FIT）"
    }
}

internal fun browserCanvasSize(width: Int, height: Int): Pair<Int, Int>? {
    if (width !in 320..8192 || height !in 320..8192) return null
    val scale = minOf(1.0, 1920.0 / width, 1080.0 / height)
    val fittedWidth = (width * scale).toInt() and -2
    val fittedHeight = (height * scale).toInt() and -2
    return (fittedWidth to fittedHeight).takeIf { fittedWidth >= 320 && fittedHeight >= 320 }
}

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val showAllP2pDevices: Boolean = false,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val pictureReady: Boolean = false,
    /** Kept here rather than in the activity, which the system may recreate while the user is in the car host. */
    val fullAmapPending: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val niuReady: Boolean = false,
    val niuFailure: String? = null,
    val testPattern: Boolean = false,
    /** True while the instrument is held on the standby screen. */
    val standby: Boolean = false,
    /** True while the NIU instrument is processing 05 08 / 06 08 exit. */
    val exiting: Boolean = false,
    val fps: Int = DEFAULT_CARLIFE_FPS,
    /** When false, CarLife media audio is not replayed; navigation prompts still play. */
    val carLifeMediaAudio: Boolean = true,
    /** Force CarLife sounds out of the phone speaker instead of the routed Bluetooth device. */
    val carLifeSpeakerOutput: Boolean = false,
    /** After the instrument is held, auto-open CarLife so it replaces the standby without a tap. */
    val autoEnterCarLife: Boolean = true,
    /** Video frame trailer CRC (true) or 00 00 (false) — a firmware dialect switch. */
    val niuVideoCrc: Boolean = true,
    /** 15 / 30 / 60 fps quality tier for the supported 2025 NIU family. */
    val niuQualityTier: NiuQualityTier = NiuQualityTier.LOW,
    /** Custom NIU model size/rate (used when model == NIU_CUSTOM). */
    val customWidth: Int = 800,
    val customHeight: Int = 336,
    val customFps: Int = 30,
    val customBitrate: Int = 2500000,
    val resolutionMode: CarLifeResolutionMode = DEFAULT_CARLIFE_RESOLUTION_MODE,
    val resolvedCanvasWidth: Int = InstrumentOutput.WIDTH,
    val resolvedCanvasHeight: Int = InstrumentOutput.HEIGHT,
    /** Human-readable route the current CarLife canvas actually took. */
    val canvasPath: String = "",
    val canvasDetail: String = "",
    val model: InstrumentModel = InstrumentModel.BROWSER,
    val logs: List<String> = emptyList(),
    val browserUrl: String? = null,
    val browserSound: Boolean = false,
    val browserScreens: List<String> = emptyList(),
    val vehicleLabel: String = "",
    val thinkerRideDevice: ThinkerRideBle.Device? = null,
    val easyConnBleDevice: EasyConnBleLink.Device? = null,
    val niuBleDevice: NiuBleLink.Device? = null,
    /** NIU cloud login state, used to auto-fetch the per-vehicle BLE key. */
    val niuLoggedIn: Boolean = false,
    val niuAccount: String = "",
    val niuLoginBusy: Boolean = false,
    val niuLoginMsg: String = "",
    val niuCodeBusy: Boolean = false,
    val niuCodeSent: Boolean = false,
    /** How many scooters are bound to the logged-in account. */
    val niuBoundCount: Int = 0,
    /** Bound vehicles read from the rider's own NIU account, with cloud capability flags. */
    val niuVehicles: List<NiuVehicleOption> = emptyList(),
    /** The vehicle chosen in the picker / matched from the connected instrument. */
    val niuSelectedVehicle: NiuVehicleOption? = null,
    val niuVehicleStatus: String = "",
    val niuCloudBusy: Boolean = false,
    val niuTokenExpired: Boolean = false,
    /** Which bound vehicle the currently connected instrument matched (for display/diagnostics). */
    val niuVehicleLabel: String = "",
    /** Where the current handshake key came from: 云端密钥 / 内置密钥(回退). */
    val niuBleKeySource: String = "",
    val benchmarkRunning: Boolean = false,
    val benchmarkReport: String = "",
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val cloud = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private val batteryPrefs by lazy { getSharedPreferences("bms_connection", MODE_PRIVATE) }
    private val batteryEnabledState by lazy { MutableStateFlow(batteryPrefs.getBoolean("enabled", false)) }
    internal val batteryEnabled get() = batteryEnabledState.asStateFlow()
    private val batteryDeviceState by lazy {
        val id = batteryPrefs.getString("id", null)
        val name = batteryPrefs.getString("name", null)
        val remembered = if (id != null && name != null) {
            RememberedBattery(id, name, batteryPrefs.getString("protocol", null))
        } else {
            getSharedPreferences("xiaoha_battery", MODE_PRIVATE).getString("device", null)
                ?.let { RememberedBattery("xiaoha/$it", it, null) }
        }
        MutableStateFlow(remembered)
    }
    internal val rememberedBattery get() = batteryDeviceState.asStateFlow()

    private val stopBatteryDiscoveryTask = Runnable { stopBatteryDiscovery() }
    private var antRetryDelay = 2000L
    private val retryAntBattery = Runnable { reconnectRememberedAnt() }

    private fun reconnectRememberedAnt() {
        val device = batteryDeviceState.value ?: return
        if (batteryEnabledState.value && device.protocol == ReadOnlyBms.ANT.name) {
            bms.reconnectAnt(device.id, device.name)
        }
    }

    internal fun resumeAntBattery() {
        main.removeCallbacks(retryAntBattery)
        antRetryDelay = 2000L
        reconnectRememberedAnt()
    }

    private fun scheduleAntRetry() {
        if (!batteryEnabledState.value || batteryDeviceState.value?.protocol != ReadOnlyBms.ANT.name) return
        main.removeCallbacks(retryAntBattery)
        main.postDelayed(retryAntBattery, antRetryDelay)
        antRetryDelay = (antRetryDelay * 2).coerceAtMost(30000L)
    }

    internal fun findBatteryDevices() {
        if (!batteryEnabledState.value) return
        main.removeCallbacks(retryAntBattery)
        bms.stopScan()
        bms.start()
        xiaoha.start()
        main.removeCallbacks(stopBatteryDiscoveryTask)
        main.postDelayed(stopBatteryDiscoveryTask, 15000)
    }

    internal fun stopBatteryDiscovery() {
        main.removeCallbacks(stopBatteryDiscoveryTask)
        bms.stopScan()
        if (batteryDeviceState.value?.id?.startsWith("xiaoha/") != true) xiaoha.stop(clearResults = false)
    }

    internal fun setBatteryReading(enabled: Boolean) {
        batteryPrefs.edit().putBoolean("enabled", enabled).apply()
        batteryEnabledState.value = enabled
        batteryCard.setReadingEnabled(enabled, batteryDeviceState.value?.name)
        if (!enabled) {
            main.removeCallbacks(retryAntBattery)
            main.removeCallbacks(stopBatteryDiscoveryTask)
            bms.stopScan()
            bms.disconnect()
            xiaoha.stop()
        }
    }

    internal fun rememberBattery(device: BmsDevice) {
        rememberBattery(RememberedBattery(device.device.address, device.label, device.protocol.name))
        xiaoha.stop()
        batteryCard.read(device.label, null)
        bms.connect(device)
    }

    internal fun rememberXiaoha(identity: String) {
        rememberBattery(RememberedBattery("xiaoha/$identity", identity, null))
        bms.stopScan()
        bms.disconnect()
        batteryCard.read(identity, null)
        xiaoha.select(identity)
        xiaoha.start()
    }

    private fun rememberBattery(device: RememberedBattery) {
        main.removeCallbacks(retryAntBattery)
        antRetryDelay = 2000L
        batteryDeviceState.value = device
        batteryPrefs.edit().putString("id", device.id).putString("name", device.name)
            .putString("protocol", device.protocol).apply()
    }

    internal fun resumeRememberedBattery(): Boolean {
        val device = batteryDeviceState.value ?: return false
        if (!batteryEnabledState.value) return false
        if (device.protocol == ReadOnlyBms.ANT.name) resumeAntBattery()
        else if (device.protocol == null) xiaoha.start()
        else bms.start { candidate ->
            if (candidate.device.address == device.id && candidate.protocol.name == device.protocol) rememberBattery(candidate)
        }
        return true
    }
    internal val batteryCard by lazy { BatteryCard(this, preview::setBatteryCard) }
    internal val batteryHistory by lazy { BatteryRideHistory(this) }
    internal val xiaoha: XiaohaBattery by lazy {
        XiaohaBattery(this) {
            val source = xiaoha.state.value
            val id = source.selected?.let { id -> "xiaoha/$id" }.orEmpty()
            if (batteryEnabledState.value && batteryDeviceState.value?.id == id) {
                batteryCard.read("小哈", it)
                batteryHistory.read(id, it)
            }
        }
    }
    internal val bms: BmsBattery by lazy {
        BmsBattery(this, ::scheduleAntRetry) {
            if (it != null && batteryDeviceState.value?.protocol == ReadOnlyBms.ANT.name) {
                antRetryDelay = 2000L
            }
            val source = bms.state.value
            if (batteryEnabledState.value && batteryDeviceState.value?.id == source.address) {
                batteryCard.read(source.connected.orEmpty(), it)
                batteryHistory.read(source.address.orEmpty(), it)
            }
        }
    }
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    internal lateinit var vehicleBle: NinebotVehicleBle
        private set
    internal val thinkerRideScanner by lazy { ThinkerRideBle.Scanner(this) }
    internal val easyConnBleScanner by lazy { EasyConnBleLink.Scanner(this) }
    private var easyConnBleLink: EasyConnBleLink? = null
    internal val niuBleScanner by lazy { NiuBleLink.Scanner(this) }
    private var niuBleLink: NiuBleLink? = null
    private var niuHotspot: NiuHotspot? = null
    private var hotspotRecovery = 0
    private var lastHotspotRecoveryMs = 0L
    private var niuHost: String? = null
    /** Active WifiNetworkSpecifier callback while auto-joining the U3 dashboard hotspot. */
    private var niuDirectWifiCallback: ConnectivityManager.NetworkCallback? = null
    private var benchmark: ThroughputBenchmark? = null
    private var route: P2pController.Route? = null
    private var apRoute = false
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var niuExitSession: InstrumentOutput? = null
    private var switchableSource: SwitchableFrameSource? = null
    private var browser: LanPreviewServer? = null
    @Volatile private var browserAvc: BrowserAvcFeed? = null
    private var browserUsesJpeg = false
    private var browserSizingViewer: String? = null
    private var foreground = false
    private var boundToActivity = false
    private var autoOutput = false
    private var ninebotRecoveryAttempts = 0
    private var needsVehicleNavigation = false
    private var vehicleNavigationReady = false
    private var canReconnectVehicleWifi = false
    private var pendingVehicleTarget: Target? = null
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }
    private var niuVehiclesRefreshAt = 0L

    /**
     * Test hook: lets an attached debugger trigger the NIU provisioning flow
     * without tapping the UI (HyperOS blocks injected input events).
     */
    private val niuTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != ACTION_NIU_AUTO) return
            val model = state.value.model
            if (!model.usesReverseAp) {
                record("调试触发：当前型号不是小牛 Wi-Fi 车型")
                return
            }
            record("调试触发：开始小牛配网")
            connectInstrumentAp()
        }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching {
            StandbyPattern.setLogo(android.graphics.BitmapFactory.decodeResource(resources, R.drawable.niu_logo))
        }
        runCatching {
            StandbyPattern.setTypeface(
                androidx.core.content.res.ResourcesCompat.getFont(this, R.font.chakra_petch_bold)
            )
        }
        runCatching {
            StandbyPattern.setCjkTypeface(
                androidx.core.content.res.ResourcesCompat.getFont(this, R.font.smiley_sans)
            )
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(niuTestReceiver, IntentFilter(ACTION_NIU_AUTO), android.content.Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(niuTestReceiver, IntentFilter(ACTION_NIU_AUTO))
        }

        NiuCloudClient.setRegion(settings.getString("niu_region", NiuCloudClient.Region.DOMESTIC.name))
        val savedName = settings.getString("model", null)
        val savedModel = if (savedName == "PHONE") InstrumentModel.BROWSER
            else InstrumentModel.entries.find { it.name == savedName }
        val savedResKey = settings.getString("carlife_resolution_mode", null)
        val initialModel = savedModel ?: state.value.model
        val defaultResMode = if (initialModel.usesNiuFxPro) CarLifeResolutionMode.AUTO
            else CarLifeResolutionMode.INSTRUMENT_PROPORTIONAL
        val savedResMode = CarLifeResolutionMode.entries.find { it.name == savedResKey } ?: defaultResMode
        val (phoneW, phoneH) = phoneScreenSize()
        val (canvasW, canvasH) = resolveCarLifeCanvas(savedResMode, initialModel, phoneW, phoneH)
        val storedNiuToken = niuToken()
        val tokenExpired = storedNiuToken.isNotEmpty() && niuTokenExpired()
        mutableState.update {
            it.copy(fps = settings.getInt("fps", DEFAULT_CARLIFE_FPS).takeIf { fps -> fps in carLifeFrameRates } ?: DEFAULT_CARLIFE_FPS,
                carLifeMediaAudio = settings.getBoolean("carlife_media_audio", true),
                carLifeSpeakerOutput = settings.getBoolean("carlife_speaker_output", false),
                autoEnterCarLife = settings.getBoolean("auto_enter_carlife", true),
                niuVideoCrc = settings.getBoolean("niu_video_crc", true),
                niuQualityTier = NiuQualityTier.fromStored(
                    settings.getString("niu_quality_tier", null),
                    settings.getBoolean("niu_high_quality", false),
                ),
                customWidth = settings.getInt("niu_custom_w", 800),
                customHeight = settings.getInt("niu_custom_h", 336),
                customFps = settings.getInt("niu_custom_fps", 30),
                customBitrate = settings.getInt("niu_custom_bitrate", 2500000),
                resolutionMode = savedResMode,
                resolvedCanvasWidth = canvasW,
                resolvedCanvasHeight = canvasH,
                model = initialModel, browserScreens = savedBrowserScreens(),
                browserSound = settings.getBoolean("browser_sound", false),
                showAllP2pDevices = settings.getBoolean("show_all_p2p_devices", false),
                vehicleLabel = settings.getString("vehicle_label", "").orEmpty(),
                thinkerRideDevice = settings.getString("thinkerride_address", null)?.let { address ->
                    ThinkerRideBle.Device(address, settings.getString("thinkerride_name", "ThinkerRide") ?: "ThinkerRide")
                },
                easyConnBleDevice = settings.getString("easyconn_ble_address", null)?.let { address ->
                    EasyConnBleLink.Device(address, settings.getString("easyconn_ble_name", "EasyConn") ?: "EasyConn")
                },
                niuBleDevice = settings.getString("niu_ble_address", null)?.let { address ->
                    NiuBleLink.Device(address, settings.getString("niu_ble_name", "NIU Link") ?: "NIU Link")
                },
                niuLoggedIn = storedNiuToken.isNotEmpty() && !tokenExpired,
                niuAccount = niuAccount(),
                niuTokenExpired = tokenExpired)
        }
        if (storedNiuToken.isNotEmpty() && !tokenExpired) {
            main.post { refreshNiuVehicles(force = false) }
        } else if (tokenExpired) {
            main.post { refreshNiuToken() }
        }
        vehicleBle = NinebotVehicleBle(this, ::record, ::vehicleNavigationChanged)
        vehicleBle.useSize(state.value.model)
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) {
                if (apRoute || state.value.model.usesEasyConnBle || !state.value.model.isInstrument) return
                if (next != route) stopOutput()
                route = next
                mutableState.update { it.copy(
                    connected = next != null,
                    connecting = false,
                    connection = next?.let { "已连接 " + it.target().name() } ?: it.connection,
                    output = if (next == null && autoOutput) "等待连接仪表" else it.output,
                ) }
                if (next != null) {
                    val key = state.value.model.name
                    settings.edit().putString("target_name_" + key, next.target().name())
                        .putString("target_mac_" + key, next.target().mac()).apply()
                    if (needsVehicleNavigation && vehicleNavigationReady && pendingVehicleTarget == next.target()) {
                        bindVehicleTarget(next.target())
                    }
                    pendingVehicleTarget = null
                    if (autoOutput) startOutput(false)
                }
            }
            override fun connectionStatus(message: String, connecting: Boolean) {
                if (apRoute || state.value.model.usesEasyConnBle || !state.value.model.isInstrument) return
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
        batteryCard.setReadingEnabled(batteryEnabledState.value, batteryDeviceState.value?.name)
        if (batteryEnabledState.value && NinebotVehicleBle.permissions(true).all {
                checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }) resumeRememberedBattery()
    }

    override fun onBind(intent: Intent): IBinder {
        boundToActivity = true
        return LocalBinder()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        boundToActivity = false
        releaseForegroundIfIdle()
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> {
                stopOutput()
                stopCarLife()
            }
            ACTION_NIU_AUTO -> {
                // Explicit-service trigger used from adb: MIUI drops implicit
                // broadcasts to runtime receivers.
                record("调试触发：开始小牛配网")
                if (state.value.model.usesReverseAp) connectInstrumentAp()
                else record("调试触发：当前型号不是小牛 Wi-Fi 车型")
            }
        }
        return START_NOT_STICKY
    }

    internal fun scan() {
        if (state.value.model.isInstrument && !apRoute) p2p.scan()
    }

    internal fun setShowAllP2pDevices(enabled: Boolean) {
        settings.edit().putBoolean("show_all_p2p_devices", enabled).apply()
        mutableState.update { it.copy(showAllP2pDevices = enabled) }
    }

    internal fun selectModel(model: InstrumentModel) {
        if (source != null || state.value.connecting || route != null || output != null) return
        if (state.value.model == model) return
        if (state.value.model.usesThinkerRide) thinkerRideScanner.stop()
        if (state.value.model.usesEasyConnBle) easyConnBleScanner.stop()
        val (canvasW, canvasH) = resolvedCanvasFor(state.value.resolutionMode, model)
        mutableState.update {
            it.copy(model = model, resolvedCanvasWidth = canvasW, resolvedCanvasHeight = canvasH,
                peers = emptyList(), connection = "仪表未连接", output = "投屏未开始", niuFailure = null,
                niuSelectedVehicle = null)
        }
        vehicleBle.useSize(model)
        settings.edit().putString("model", model.name).apply()
    }

    internal fun scanThinkerRide() {
        if (state.value.model.usesThinkerRide && output == null) thinkerRideScanner.start()
    }

    internal fun scanNiuBle() {
        if (state.value.model.usesReverseAp && output == null) niuBleScanner.start()
    }

    /** Stored NIU cloud access token, or "" if the user has not logged in. */
    internal fun niuToken(): String {
        val enc = settings.getString("niu_token_enc", "").orEmpty()
        if (enc.isNotEmpty()) return SecureStore.decrypt(enc)
        // Migrate a legacy plaintext token on first read.
        val legacy = settings.getString("niu_token", "").orEmpty()
        if (legacy.isNotEmpty()) {
            settings.edit().putString("niu_token_enc", SecureStore.encrypt(legacy)).remove("niu_token").apply()
        }
        return legacy
    }

    private fun niuTokenExpired(): Boolean {
        val expiresAt = settings.getLong("niu_token_expires_at", 0L)
        return expiresAt > 0L && System.currentTimeMillis() >= expiresAt - 60_000L
    }

    private fun niuAccount(): String {
        val enc = settings.getString("niu_account_enc", "").orEmpty()
        if (enc.isNotEmpty()) return SecureStore.decrypt(enc)
        val legacy = settings.getString("niu_account", "").orEmpty()
        if (legacy.isNotEmpty()) {
            settings.edit().putString("niu_account_enc", SecureStore.encrypt(legacy)).remove("niu_account").apply()
        }
        return legacy
    }

    private fun saveNiuLogin(token: String, account: String) {
        val refresh = NiuCloudClient.lastRefreshToken.orEmpty()
        settings.edit()
            .putString("niu_token_enc", SecureStore.encrypt(token))
            .putString("niu_account_enc", SecureStore.encrypt(account))
            .putString("niu_region", NiuCloudClient.currentRegionName())
            .putLong("niu_token_expires_at", NiuCloudClient.lastTokenExpiresAt)
            .putString("niu_refresh_token_enc",
                if (refresh.isBlank()) "" else SecureStore.encrypt(refresh))
            .putLong("niu_refresh_expires_at", NiuCloudClient.lastRefreshExpiresAt)
            .putBoolean("niu_token_expired", false)
            .remove("niu_token").remove("niu_account")
            .apply()
    }

    private data class CachedKeys(
        val keys: List<String>,
        val panel: String?,
        val label: String?,
        val sku: String?,
        val features: Map<String, Boolean>,
        val ts: Long,
    )

    private fun cacheKey(mac: String) = "niukey_" + mac.replace(":", "").uppercase()

    private fun loadCachedKeys(mac: String): CachedKeys? {
        val enc = settings.getString(cacheKey(mac), "").orEmpty()
        if (enc.isEmpty()) return null
        return runCatching {
            val json = org.json.JSONObject(SecureStore.decrypt(enc))
            val ts = json.optLong("ts", 0L)
            if (ts <= 0L || System.currentTimeMillis() - ts > 7L * 24 * 3600 * 1000) return null
            val arr = json.optJSONArray("keys") ?: return null
            val keys = (0 until arr.length()).mapNotNull { arr.optString(it) }.filter { it.length == 16 }
            if (keys.isEmpty()) return null
            val panel = json.optString("panel").ifBlank { null }
            val label = json.optString("label").ifBlank { null }
            val sku = json.optString("sku").ifBlank { null }
            val features = json.optJSONObject("features")?.let { objectMap ->
                objectMap.keys().asSequence().associateWith { objectMap.optBoolean(it) }
            }.orEmpty()
            CachedKeys(keys, panel, label, sku, features, ts)
        }.getOrNull()
    }

    private fun saveCachedKeys(
        mac: String,
        keys: List<String>,
        panel: String?,
        label: String?,
        sku: String?,
        features: Map<String, Boolean>,
    ) {
        if (keys.isEmpty()) return
        val json = org.json.JSONObject().apply {
            put("keys", org.json.JSONArray(keys))
            put("panel", panel ?: "")
            put("label", label ?: "")
            put("sku", sku ?: "")
            put("features", org.json.JSONObject(features))
            put("ts", System.currentTimeMillis())
        }
        settings.edit().putString(cacheKey(mac), SecureStore.encrypt(json.toString())).apply()
    }

    /** Log into the NIU cloud so the per-vehicle BLE key can be fetched automatically. */
    internal fun loginNiuCloud(account: String, password: String) {
        val acc = account.trim()
        if (acc.isEmpty() || password.isEmpty()) {
            mutableState.update { it.copy(niuLoginMsg = "请输入小牛账号和密码") }
            return
        }
        mutableState.update { it.copy(niuLoginBusy = true, niuLoginMsg = "正在登录小牛账号…") }
        cloud.execute {
            val result = NiuCloudClient.login(acc, password)
            main.post {
                result.onSuccess { token ->
                    saveNiuLogin(token, acc)
                    mutableState.update {
                        it.copy(niuLoggedIn = true, niuAccount = acc, niuLoginBusy = false,
                            niuTokenExpired = false, niuBoundCount = 0,
                            niuLoginMsg = "登录成功，正在读取账号车辆和投屏能力…")
                    }
                    record("小牛账号已登录：$acc，开始读取车辆列表")
                    refreshNiuVehicles(force = true)
                }.onFailure { error ->
                    mutableState.update {
                        it.copy(niuLoginBusy = false, niuLoginMsg = "登录失败：" + (error.message ?: "网络错误"))
                    }
                }
            }
        }
    }

    internal fun logoutNiuCloud() {
        settings.edit()
            .remove("niu_token").remove("niu_account")
            .remove("niu_token_enc").remove("niu_account_enc")
            .remove("niu_region").remove("niu_token_expires_at")
            .remove("niu_refresh_token_enc").remove("niu_refresh_expires_at")
            .remove("niu_selected_sn")
            .apply()
        mutableState.update {
            it.copy(niuLoggedIn = false, niuAccount = "", niuLoginMsg = "已退出登录（使用内置密钥）",
                niuVehicles = emptyList(), niuSelectedVehicle = null, niuBoundCount = 0,
                niuVehicleStatus = "", niuTokenExpired = false)
        }
    }

    /** Send an SMS/email login code to the given NIU account. */
    internal fun sendNiuVerifyCode(account: String) {
        val acc = account.trim()
        if (acc.isEmpty()) {
            mutableState.update { it.copy(niuLoginMsg = "请输入手机号或邮箱") }
            return
        }
        mutableState.update { it.copy(niuCodeBusy = true, niuLoginMsg = "正在发送验证码…") }
        cloud.execute {
            val result = NiuCloudClient.sendVerifyCode(acc)
            main.post {
                result.onSuccess {
                    mutableState.update {
                        it.copy(niuCodeBusy = false, niuCodeSent = true, niuLoginMsg = "验证码已发送，请查收短信/邮件")
                    }
                }.onFailure { error ->
                    mutableState.update {
                        it.copy(niuCodeBusy = false, niuLoginMsg = "发送验证码失败：" + (error.message ?: "网络错误"))
                    }
                }
            }
        }
    }

    /** Login with the SMS/email code the user received. */
    internal fun loginNiuCloudByCode(account: String, code: String) {
        val acc = account.trim()
        val cd = code.trim()
        if (acc.isEmpty() || cd.isEmpty()) {
            mutableState.update { it.copy(niuLoginMsg = "请输入手机号/邮箱和验证码") }
            return
        }
        mutableState.update { it.copy(niuLoginBusy = true, niuLoginMsg = "正在用验证码登录…") }
        cloud.execute {
            val result = NiuCloudClient.loginWithCode(acc, cd)
            main.post {
                result.onSuccess { token ->
                    saveNiuLogin(token, acc)
                    mutableState.update {
                        it.copy(niuLoggedIn = true, niuAccount = acc, niuLoginBusy = false,
                            niuTokenExpired = false, niuBoundCount = 0,
                            niuLoginMsg = "登录成功，正在读取账号车辆和投屏能力…")
                    }
                    record("小牛账号已登录（验证码）：$acc，开始读取车辆列表")
                    refreshNiuVehicles(force = true)
                }.onFailure { error ->
                    mutableState.update {
                        it.copy(niuLoginBusy = false, niuLoginMsg = "验证码登录失败：" + (error.message ?: "网络错误"))
                    }
                }
            }
        }
    }

    /** Refresh the bound-vehicle list and each vehicle's cloud capability flags. */
    internal fun refreshNiuVehicles(force: Boolean = false) {
        if (state.value.niuCloudBusy) return
        if (!force && System.currentTimeMillis() - niuVehiclesRefreshAt < 10 * 60_000L) return
        if (niuTokenExpired()) {
            refreshNiuToken()
            return
        }
        val token = niuToken()
        if (token.isBlank()) {
            mutableState.update { it.copy(niuLoginMsg = "请先登录小牛账号", niuVehicleStatus = "未登录") }
            return
        }
        mutableState.update { it.copy(niuCloudBusy = true, niuVehicleStatus = "正在读取账号车辆…") }
        cloud.execute {
            val boundResult = NiuCloudClient.fetchBoundVehicles(token)
            val bound = boundResult.getOrNull().orEmpty().take(8)
            val options = bound.map { vehicle ->
                val detail = NiuCloudClient.fetchVehicleDetail(token, vehicle.sn).getOrNull()
                val features = detail?.features.orEmpty()
                val kind = NiuVehiclePolicy.classify(features)
                val model = NiuVehiclePolicy.modelForSku(vehicle.model)
                    ?: InstrumentModel.NIU_FXPRO.takeIf { kind == NiuProjectionKind.PHONE_WIFI }
                NiuVehicleOption(
                    sn = vehicle.sn,
                    name = vehicle.name,
                    sku = vehicle.model,
                    panel = detail?.panel,
                    features = features,
                    model = model,
                    kind = kind,
                    deviceVersion = detail?.deviceVersion,
                    imageUrl = detail?.imageUrl ?: vehicle.imageUrl,
                )
            }
            main.post {
                niuVehiclesRefreshAt = System.currentTimeMillis()
                val preferred = options.firstOrNull { it.supported }
                val savedSn = settings.getString("niu_selected_sn", "").orEmpty()
                val current = state.value.niuSelectedVehicle
                    ?: options.firstOrNull { it.sn == savedSn }
                val selected = if (boundResult.isFailure) null
                    else current?.let { old -> options.firstOrNull { it.sn == old.sn } }
                        ?: preferred
                        ?: options.singleOrNull()
                mutableState.update {
                    it.copy(
                        niuCloudBusy = false,
                        niuVehicles = options,
                        niuBoundCount = options.size,
                        niuSelectedVehicle = if (boundResult.isFailure || options.isEmpty()) null
                            else it.niuSelectedVehicle,
                        niuVehicleStatus = when {
                            boundResult.isFailure -> "车辆列表读取失败：" + (boundResult.exceptionOrNull()?.message ?: "网络错误")
                            options.isEmpty() -> "账号名下没有读到车辆"
                            else -> "已读取 ${options.size} 台车；点车型可查看投屏方式"
                        },
                        niuLoginMsg = when {
                            boundResult.isFailure -> "车辆列表读取失败，请检查网络后重试"
                            options.isEmpty() -> "账号名下没有读到车辆"
                            else -> "登录成功：已读取 ${options.size} 台车，可选车型按账号过滤"
                        },
                        niuTokenExpired = false,
                    )
                }
                if (selected != null) {
                    selectNiuVehicle(selected)
                    record("小牛账号车辆：" + options.joinToString("；") { "${it.displayName}=${it.statusLabel}" })
                }
            }
        }
    }

    /** Pick one bound vehicle; the picker never offers an incompatible model. */
    internal fun selectNiuVehicle(option: NiuVehicleOption) {
        option.model?.let { model -> selectModel(model) }
        mutableState.update {
            it.copy(
                niuSelectedVehicle = option,
                niuVehicleLabel = option.displayName,
                niuVehicleStatus = "${option.displayName} · ${option.statusLabel}",
                niuFailure = if (option.supported) null else it.niuFailure,
            )
        }
        settings.edit()
            .putString("niu_selected_sn", option.sn)
            .putString("vehicle_label", option.displayName)
            .apply()
        if (!option.supported) {
            mutableState.update {
                it.copy(niuFailure = NiuVehiclePolicy.preflightMessage(option))
            }
        }
    }

    /** Null means allowed; a non-null string blocks the connection before BLE/hotspot work. */
    internal fun niuPreflightMessage(): String? {
        if (!state.value.niuLoggedIn) return null
        val selected = state.value.niuSelectedVehicle
            ?: return if (state.value.niuCloudBusy || state.value.niuVehicles.isEmpty()) {
                "正在读取账号车辆，请稍候再连接"
            } else {
                "请先选择账号名下的车型"
            }
        return NiuVehiclePolicy.preflightMessage(selected)
    }

    private fun refreshNiuToken() {
        val refreshEnc = settings.getString("niu_refresh_token_enc", "").orEmpty()
        val refresh = if (refreshEnc.isNotEmpty()) SecureStore.decrypt(refreshEnc) else ""
        if (refresh.isBlank()) {
            mutableState.update {
                it.copy(niuLoggedIn = false, niuTokenExpired = true,
                    niuLoginMsg = "登录已过期，请重新登录小牛账号")
            }
            return
        }
        cloud.execute {
            NiuCloudClient.refresh(refresh).onSuccess { token ->
                main.post {
                    saveNiuLogin(token, niuAccount())
                    mutableState.update {
                        it.copy(niuLoggedIn = true, niuTokenExpired = false,
                            niuLoginMsg = "登录已刷新，正在读取车辆…")
                    }
                    refreshNiuVehicles(force = true)
                }
            }.onFailure { error ->
                main.post {
                    mutableState.update {
                        it.copy(niuLoggedIn = false, niuTokenExpired = true,
                            niuLoginMsg = "登录已过期，请重新登录：" + (error.message ?: "刷新失败"))
                    }
                }
            }
        }
    }

    internal fun selectNiuBleDevice(device: NiuBleLink.Device) {
        if (!state.value.model.usesReverseAp || output != null) return
        niuBleScanner.stop()
        settings.edit()
            .putString("niu_ble_address", device.address)
            .putString("niu_ble_name", device.name)
            .apply()
        mutableState.update { it.copy(niuBleDevice = device, niuFailure = null) }
        record("已选择小牛仪表蓝牙 ${device.name} (${device.address})")
    }

    internal fun clearNiuBleSelection(): Boolean {
        val current = state.value
        if (!current.model.usesReverseAp || output != null || source != null || current.connecting || current.exiting) return false
        niuBleScanner.stop()
        mutableState.update {
            if (!it.model.usesReverseAp || output != null || source != null || it.connecting || it.exiting) it
            else it.copy(niuBleDevice = null, niuFailure = null)
        }
        val updated = state.value
        val cleared = updated.model.usesReverseAp && output == null && source == null && !updated.connecting &&
            !updated.exiting && updated.niuBleDevice == null
        if (cleared) settings.edit().remove("niu_ble_address").remove("niu_ble_name").apply()
        return cleared
    }

    internal fun niuHotspotSsid(): String = settings.getString("niu_hotspot_ssid", "").orEmpty()

    internal fun niuHotspotPassword(): String = settings.getString("niu_hotspot_password", "").orEmpty()

    internal fun saveNiuHotspot(ssid: String, password: String) {
        settings.edit()
            .putString("niu_hotspot_ssid", ssid.trim())
            .putString("niu_hotspot_password", password)
            .apply()
        record("已保存手机 Wi-Fi $ssid")
    }

    internal fun selectThinkerRideDevice(device: ThinkerRideBle.Device) {
        if (!state.value.model.usesThinkerRide || output != null || device !in thinkerRideScanner.state.value.devices) return
        thinkerRideScanner.stop()
        settings.edit().putString("thinkerride_address", device.address).putString("thinkerride_name", device.name).apply()
        mutableState.update { it.copy(thinkerRideDevice = device) }
        if (autoOutput) prepareInstrument(canReconnectVehicleWifi)
    }

    internal fun scanEasyConnBle(includeAllNamed: Boolean = false) {
        if (state.value.model.usesEasyConnBle && !state.value.connecting && !state.value.connected) {
            easyConnBleScanner.start(includeAllNamed)
        }
    }

    internal fun connectEasyConnBle(device: EasyConnBleLink.Device) {
        if (!state.value.model.usesEasyConnBle || state.value.connecting || route != null) return
        easyConnBleScanner.stop()
        settings.edit()
            .putString("easyconn_ble_address", device.address)
            .putString("easyconn_ble_name", device.name)
            .apply()
        val phoneId = settings.getString("easyconn_ble_phone_id", null)
            ?: java.util.UUID.randomUUID().toString().also { id ->
                settings.edit().putString("easyconn_ble_phone_id", id).apply()
            }
        mutableState.update { it.copy(easyConnBleDevice = device, connecting = true, connected = false) }
        easyConnBleLink?.close()
        lateinit var link: EasyConnBleLink
        link = EasyConnBleLink(
            context = applicationContext,
            device = device,
            phoneId = phoneId,
            onStatus = { message, connecting ->
                if (easyConnBleLink === link) {
                    mutableState.update { it.copy(connection = message, connecting = connecting) }
                }
            },
            onLog = ::record,
            onRoute = { next ->
                if (easyConnBleLink !== link) return@EasyConnBleLink
                if (next != route) stopOutput()
                apRoute = false
                route = next
                mutableState.update {
                    it.copy(
                        connected = true,
                        connecting = false,
                        connection = "已连接 ${device.name} (${next.remote().hostAddress})",
                    )
                }
                if (autoOutput) startOutput(false)
            },
            onFailed = { reason ->
                if (easyConnBleLink !== link) return@EasyConnBleLink
                easyConnBleLink = null
                stopOutput()
                route = null
                mutableState.update {
                    it.copy(
                        connected = false,
                        connecting = false,
                        connection = reason,
                        output = if (autoOutput) "等待连接仪表" else it.output,
                    )
                }
            },
        )
        easyConnBleLink = link
        link.start()
    }

    internal fun connect(device: WifiP2pDevice) {
        val current = state.value
        if (!current.model.matchesP2p(device.deviceName, current.showAllP2pDevices)) return
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess {
                if (needsVehicleNavigation && vehicleNavigationReady) pendingVehicleTarget = it
                p2p.connect(it, false)
            }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun disconnect() {
        niuBleLink?.let { link ->
            niuBleLink = null
            link.close()
        }
        niuHotspot?.close()
        niuHotspot = null
        niuHost = null
        niuBleScanner.stop()
        val bleLink = easyConnBleLink
        if (bleLink != null) {
            easyConnBleLink = null
            bleLink.close()
            stopOutput()
            releaseNiuDirectWifi()
            apRoute = false
            route = null
            mutableState.update { it.copy(connected = false, connecting = false, connection = "仪表未连接") }
            return
        }
        if (!apRoute) {
            p2p.disconnect()
            return
        }
        stopOutput()
        releaseNiuDirectWifi()
        apRoute = false
        route = null
        mutableState.update { it.copy(connected = false, connection = "仪表未连接") }
    }

    internal fun connectInstrumentAp() {
        val model = state.value.model
        if (!model.supportsAp || route != null || state.value.connecting) return
        if (model.usesDashboardInstrumentWifi) {
            connectNiuDashboardWifi()
            return
        }
        if (model.usesReverseAp) {
            connectNiuReverseAp()
            return
        }
        val address = model.apGateway
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val candidates = connectivity.allNetworks.mapNotNull { network ->
            if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return@mapNotNull null
            val properties = connectivity.getLinkProperties(network) ?: return@mapNotNull null
            val gateway = if (model.usesThinkerRide) null else {
                properties.routes.firstNotNullOfOrNull { candidate ->
                    val ip = candidate.gateway as? Inet4Address
                    ip?.takeIf { candidate.isDefaultRoute && (address == null || ip.hostAddress == address) }
                } ?: return@mapNotNull null
            }
            if (model.usesNamedAp) {
                val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                val ssid = runCatching { wifi.connectionInfo.ssid }.getOrNull()?.removeSurrounding("\"")
                if (!model.matches(ssid)) return@mapNotNull null
            }
            val local = properties.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return@mapNotNull null
            P2pController.Route(null, properties.interfaceName.orEmpty(), local, gateway, network)
        }
        val target = if (model.usesThinkerRide) {
            val active = connectivity.activeNetwork
            candidates.firstOrNull { it.network() == active } ?: candidates.singleOrNull()
        } else candidates.singleOrNull()
        if (target == null) {
            val hint = when {
                model.usesThinkerRide -> "请先在系统设置中加入仪表所在的 Wi-Fi 热点"
                address == null -> "请先加入当前档位对应的仪表 Wi-Fi，并允许系统读取 Wi-Fi 名称"
                else -> "请先在系统 Wi-Fi 中加入对应仪表热点（网关 $address）"
            }
            mutableState.update { it.copy(connection = hint) }
            return
        }
        apRoute = true
        route = target
        mutableState.update { it.copy(connected = true, connection = "已连接仪表热点 · AP") }
        if (autoOutput) startOutput(false)
    }

    /**
     * The FX Pro T-Box joins the phone's own hotspot, so the phone is the AP and
     * the car is the client.  The instrument only joins Wi-Fi after it receives
     * the 133c configuration frame over BLE, so provisioning runs first and the
     * hotspot route is resolved once the instrument reports back.
     */
    /**
     * U3 Pro 2026 (DASHBOARD_WIFI): the user has already joined the instrument's
     * own Wi-Fi hotspot in system settings. We do NOT create a phone hotspot and
     * do NOT run BLE Wi-Fi provisioning — we simply connect TCP 11119 to the
     * current Wi-Fi gateway (the instrument), exactly like CarWithin's DASHBOARD_WIFI.
     */
    private fun connectNiuDashboardWifi() {
        val device = state.value.niuBleDevice
        keepRunning()
        niuHost = null
        if (device == null) {
            niuBleScanner.start()
            mutableState.update {
                it.copy(connecting = false,
                    connection = "U3 需要先选中 NIU Link 仪表（用它的 MAC 推导车机热点名）")
            }
            return
        }
        val token = niuToken()
        if (token.isBlank()) {
            mutableState.update {
                it.copy(connecting = false,
                    connection = "U3 自动连车机热点需要先登录小牛账号（取 bleAes 推网络密码）",
                    niuFailure = "未登录小牛账号")
            }
            return
        }
        val mac = device.address.replace(":", "").replace("-", "").uppercase()
        if (mac.length < 6) {
            mutableState.update { it.copy(connecting = false, connection = "仪表 MAC 无效", niuFailure = "仪表 MAC 无效") }
            return
        }
        val last6 = mac.substring(mac.length - 6)
        val candidates = listOf("NIU Link+ $last6", "DIRECT-NIU-$last6")
        mutableState.update {
            it.copy(connecting = true, connection = "正在向云端获取仪表热点密码（${candidates.first()}）…", niuFailure = null)
        }
        record("小牛仪表热点候选：$candidates，云端取 bleAes")
        cloud.execute {
            val secret = NiuCloudClient.fetchBleSecretByMac(token, device.address)
            main.post {
                if (!state.value.connecting) return@post
                val bleAes = secret.getOrNull()?.bleAes?.trim().orEmpty()
                if (bleAes.length < 8) {
                    mutableState.update {
                        it.copy(connecting = false,
                            connection = "云端未返回 bleAes，无法推导仪表热点密码（请确认已绑定该车）",
                            niuFailure = "云端未返回 bleAes")
                    }
                    return@post
                }
                val pwd = bleAes.substring(bleAes.length - 8)
                record("小牛仪表热点密码：bleAes 后 8 位，开始自动连接 ${candidates.first()}")
                joinNiuDirectWifi(candidates, 0, pwd)
            }
        }
    }

    private fun joinNiuDirectWifi(candidates: List<String>, index: Int, pwd: String) {
        releaseNiuDirectWifi()
        val ssid = candidates.getOrNull(index) ?: return
        if (Build.VERSION.SDK_INT < 29) {
            mutableState.update {
                it.copy(connecting = false,
                    connection = "Android 10 以下无法自动连热点，请在系统 WiFi 手动连 $ssid",
                    niuFailure = "系统版本过低")
            }
            return
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            mutableState.update { it.copy(connecting = false, connection = "系统 Connectivity 不可用", niuFailure = "无 Connectivity") }
            return
        }
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pwd).build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { onNiuDirectWifiAvailable(network) }
            }

            override fun onUnavailable() {
                main.post {
                    releaseNiuDirectWifi()
                    if (!state.value.connecting) return@post
                    if (index + 1 < candidates.size) {
                        record("连不上 $ssid，改试 ${candidates[index + 1]}")
                        joinNiuDirectWifi(candidates, index + 1, pwd)
                    } else {
                        mutableState.update {
                            it.copy(connecting = false,
                                connection = "连不上仪表热点 $ssid（密码可能不是 bleAes 后 8 位）。反复失败需抓 BLE hots-info",
                                niuFailure = "仪表热点连接失败")
                        }
                        record("小牛自动连热点失败：所有候选都不通（$candidates）")
                    }
                }
            }

            override fun onLost(network: Network) {
                main.post { if (state.value.outputRunning) record("U3 仪表热点已断开") }
            }
        }
        niuDirectWifiCallback = callback
        mutableState.update { it.copy(connection = "正在自动连接仪表热点 $ssid…") }
        runCatching { cm.requestNetwork(request, callback, 20_000) }.onFailure { error ->
            niuDirectWifiCallback = null
            mutableState.update {
                it.copy(connecting = false, connection = "发起连接失败：${error.message}",
                    niuFailure = error.message ?: "连接失败")
            }
        }
    }

    private fun onNiuDirectWifiAvailable(network: Network) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val lp = cm.getLinkProperties(network) ?: return
        val iface = lp.interfaceName.orEmpty()
        val local = lp.linkAddresses.mapNotNull { it.address as? Inet4Address }.firstOrNull { it.isSiteLocalAddress }
        val gateway = lp.routes.firstNotNullOfOrNull { r -> (r.gateway as? Inet4Address)?.takeIf { r.isDefaultRoute } }
        val target = gateway ?: local
        if (local == null || target == null) {
            mutableState.update { it.copy(connecting = false, connection = "连上热点但读不到网关", niuFailure = "网关不可用") }
            releaseNiuDirectWifi()
            return
        }
        apRoute = true
        niuHost = target.hostAddress
        route = P2pController.Route(null, iface, local, target, network)
        mutableState.update {
            it.copy(connected = true, connecting = false,
                connection = "仪表热点 · $iface ${local.hostAddress} → ${target.hostAddress}:11119")
        }
        record("U3 已连仪表热点：$iface ${local.hostAddress}，目标 ${target.hostAddress}:11119")
        if (output == null) startOutput(false, standby = true)
        maybeAutoEnterCarLife()
    }

    private fun releaseNiuDirectWifi() {
        val callback = niuDirectWifiCallback ?: return
        niuDirectWifiCallback = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
    }

    private fun connectNiuReverseAp() {
        if (state.value.model.usesDashboardInstrumentWifi) {
            connectNiuDashboardWifi()
            return
        }
        niuPreflightMessage()?.let { reason ->
            mutableState.update {
                it.copy(connecting = false, niuFailure = reason, connection = reason)
            }
            record("小牛能力预检拒绝：" + reason)
            return
        }
        val device = state.value.niuBleDevice
        if (device == null) {
            niuBleScanner.start()
            mutableState.update {
                it.copy(connection = "请在下方选择小牛仪表蓝牙（NIU Link）")
            }
            return
        }
        // Go foreground first: MIUI kills a background service while the
        // hotspot is being brought up, which used to abort provisioning here.
        keepRunning()
        mutableState.update {
            it.copy(connecting = true, connection = "正在创建系统热点…", niuFailure = null)
        }
        niuHost = null
        val previousHotspot = niuHotspot
        if (previousHotspot?.ready == true) {
            val ssid = previousHotspot.ssid
            val password = previousHotspot.password
            if (!ssid.isNullOrBlank() && !password.isNullOrBlank()) {
                record("复用当前热点 $ssid，不重新创建")
                mutableState.update { it.copy(connection = "复用当前热点，重新让仪表入网…") }
                startNiuProvisioning(device, ssid, password)
                return
            }
        }
        // Close any previous hotspot before asking the system for a new one.
        record("开始重新配网，创建新的系统热点")
        previousHotspot?.close()
        niuHotspot = null
        val hotspot = NiuHotspot(
            context = applicationContext,
            onReady = { ssid, password ->
                main.post { startNiuProvisioning(device, ssid, password) }
            },
            onLog = ::record,
            onFailed = { reason ->
                main.post {
                    mutableState.update {
                        it.copy(connecting = false, connection = reason, niuFailure = reason)
                    }
                }
            },
            onStopped = { main.post { recoverNiuHotspotAfterStop() } },
        )
        niuHotspot = hotspot
        hotspot.start()
    }

    /**
     * The OS (vivo/MIUI strict background policy, or Jovi/another app taking the
     * Wi-Fi channel) can stop our LocalOnlyHotspot mid-cast; the instrument then
     * loses Wi-Fi and TCP dies ("8 秒无 06 09 心跳"). Rebuild + re-provision
     * automatically, with a small retry budget so we don't loop forever.
     */
    private fun recoverNiuHotspotAfterStop() {
        if (state.value.exiting) return
        val model = state.value.model
        if (!model.usesReverseAp || model.usesDashboardInstrumentWifi) return
        val now = System.currentTimeMillis()
        if (now - lastHotspotRecoveryMs > 60_000) hotspotRecovery = 0
        lastHotspotRecoveryMs = now
        if (hotspotRecovery >= 3) {
            record("热点被系统反复停止，停止自动重建；请允许 App 后台运行 / 关闭省电")
            stopOutput("系统频繁停止手机 Wi-Fi")
            mutableState.update {
                it.copy(connecting = false, connected = false,
                    niuFailure = "系统频繁停止手机 Wi-Fi：请允许 App 后台运行、关闭省电/受限启动后重试")
            }
            return
        }
        hotspotRecovery++
        record("热点被系统停止：自动重建并重新配网（第 ${hotspotRecovery}/3 次）")
        mutableState.update { it.copy(connection = "热点被系统停止，正在自动重建…") }
        main.postDelayed({
            if (state.value.exiting) return@postDelayed
            niuHotspot?.close()
            niuHotspot = null
            stopOutput()
            connectNiuReverseAp()
        }, 800)
    }

    /** Runs once the system hotspot has handed out its SSID and passphrase. */
    private fun startNiuProvisioning(device: NiuBleLink.Device, ssid: String, password: String) {
        NiuFxProProtocol.setVideoCrc(state.value.niuVideoCrc)
        niuPreflightMessage()?.let { reason ->
            mutableState.update { it.copy(connecting = false, niuFailure = reason, connection = reason) }
            record("小牛能力预检拒绝：" + reason)
            return
        }
        if (niuTokenExpired()) {
            mutableState.update { it.copy(connecting = false, connection = "小牛登录已过期，正在刷新…") }
            refreshNiuToken()
            return
        }
        val token = niuToken()
        if (token.isEmpty()) {
            record("未登录小牛账号，使用内置蓝牙密钥连接")
            createNiuLink(device, ssid, password, listOf(NiuBleLink.FALLBACK_BLE_KEY), "内置密钥")
            return
        }
        val cached = loadCachedKeys(device.address)
        if (cached != null && cached.features.isNotEmpty()) {
            val kind = NiuVehiclePolicy.classify(cached.features)
            if (kind != NiuProjectionKind.PHONE_WIFI) {
                val reason = "缓存车型不是 Wi-Fi 投屏（${kind}），按安全策略禁止连接"
                mutableState.update { it.copy(connecting = false, niuFailure = reason, connection = reason) }
                record("小牛能力预检拒绝：$reason")
                return
            }
            (NiuVehiclePolicy.modelForSku(cached.sku) ?: modelForNiuPanel(cached.panel))
                ?.let { autoSelectNiuModel(it) }
            if (!cached.label.isNullOrBlank()) mutableState.update { it.copy(niuVehicleLabel = cached.label) }
            record("使用缓存密钥（${cached.keys.size} 把，7 天内有效，能力=${kind}）")
            mutableState.update { it.copy(connecting = true, connection = "正在使用缓存的车辆密钥…") }
            createNiuLink(device, ssid, password, cached.keys, "云端密钥(缓存)")
            return
        }
        mutableState.update { it.copy(connecting = true, connection = "正在按车辆获取蓝牙密钥…") }
        cloud.execute {
            val resolved = NiuCloudClient.resolveForMac(token, device.address)
            main.post {
                if (!state.value.connecting) return@post
                resolved.onSuccess { match ->
                    val keys = match.secret.candidateKeys()
                    val label = match.vehicle?.label().orEmpty()
                    val kind = NiuVehiclePolicy.classify(match.features)
                    val model = NiuVehiclePolicy.modelForSku(match.vehicle?.model)
                        ?: InstrumentModel.NIU_FXPRO.takeIf { kind == NiuProjectionKind.PHONE_WIFI }
                    val option = match.vehicle?.let { vehicle ->
                        NiuVehicleOption(
                            sn = vehicle.sn,
                            name = vehicle.name,
                            sku = vehicle.model,
                            panel = match.panel,
                            features = match.features,
                            model = model,
                            kind = kind,
                            imageUrl = match.imageUrl ?: match.vehicle?.imageUrl,
                        )
                    }
                    if (option == null) {
                        val reason = "云端没有匹配到当前仪表的车辆，无法确认 Wi-Fi 投屏能力"
                        mutableState.update { it.copy(connecting = false, niuFailure = reason, connection = reason) }
                        record("小牛能力预检拒绝：$reason")
                        return@post
                    }
                    if (!option.supported) {
                        val reason = NiuVehiclePolicy.preflightMessage(option) ?: "该车型不支持 Wi-Fi 投屏"
                        mutableState.update {
                            it.copy(connecting = false, niuFailure = reason, connection = reason,
                                niuSelectedVehicle = option)
                        }
                        record("小牛能力预检拒绝：$reason（${option.statusLabel}）")
                        return@post
                    }
                    mutableState.update { it.copy(niuSelectedVehicle = option) }
                    model?.let { autoSelectNiuModel(it) }
                    if (label.isNotBlank()) mutableState.update { it.copy(niuVehicleLabel = label) }
                    if (keys.isEmpty()) {
                        record("云端未返回有效密钥，回退内置密钥")
                        createNiuLink(device, ssid, password, listOf(NiuBleLink.FALLBACK_BLE_KEY), "内置密钥(回退)")
                    } else {
                        record("匹配车辆：${label.ifBlank { "未命名" }}；面板=${match.panel ?: "未知"}；能力=${option.kind}；密钥 ${keys.size} 把（云端）")
                        saveCachedKeys(device.address, keys, match.panel, label, match.vehicle?.model, match.features)
                        createNiuLink(device, ssid, password, keys, "云端密钥")
                    }
                }.onFailure { error ->
                    val reason = "获取车辆密钥/能力失败：" + (error.message ?: "网络错误")
                    mutableState.update { it.copy(connecting = false, niuFailure = reason, connection = reason) }
                    record(reason)
                }
            }
        }
    }

    /** Last-resort mapping for old cache entries that predate the SKU field. */
    private fun modelForNiuPanel(panel: String?): InstrumentModel? {
        val p = panel?.replace("x", "×")?.replace(" ", "") ?: return null
        return when {
            p.contains("480×192") -> InstrumentModel.NIU_U3_PRO_2026
            p.contains("800×336") || p.contains("800×480") -> InstrumentModel.NIU_FXPRO
            else -> null
        }
    }

    /** Change model at connect time (bypasses selectModel's "not while connecting" guard). */
    private fun autoSelectNiuModel(model: InstrumentModel) {
        if (state.value.model == model) return
        val (canvasW, canvasH) = resolvedCanvasFor(state.value.resolutionMode, model)
        mutableState.update {
            it.copy(model = model, resolvedCanvasWidth = canvasW, resolvedCanvasHeight = canvasH)
        }
        vehicleBle.useSize(model)
        settings.edit().putString("model", model.name).apply()
        record("按仪表面板尺寸自动选车型：${model.title}")
    }

    /** Resolve the profile actually used for output; NIU_CUSTOM builds a user-defined one. */
    private fun niuEffectiveProfile(model: InstrumentModel): StreamProfile? {
        val base = model.profile ?: return null
        if (model != InstrumentModel.NIU_CUSTOM) {
            if (model in NiuVehiclePolicy.supportedModels) {
                val tier = state.value.niuQualityTier
                return StreamProfile(800, 336, tier.fps, tier.bitrate, 0, StreamProfile.Scale.FIT,
                    StreamProfile.Codec.H264, 80, StreamProfile.Transport.NIU_FXPRO_TCP)
            }
            return base
        }
        val w = state.value.customWidth.coerceIn(320, 1920)
        val h = state.value.customHeight.coerceIn(120, 1080)
        val fps = state.value.customFps.coerceIn(5, 60)
        val br = state.value.customBitrate.coerceIn(300_000, 12_000_000)
        return StreamProfile(
            w, h, fps, br, 0, StreamProfile.Scale.FIT,
            StreamProfile.Codec.H264, 80, StreamProfile.Transport.NIU_FXPRO_TCP,
        )
    }

    private fun createNiuLink(
        device: NiuBleLink.Device,
        ssid: String,
        password: String,
        bleKeys: List<String>,
        keySource: String,
    ) {
        mutableState.update { it.copy(connecting = true, connection = "正在通过蓝牙下发 Wi-Fi 配置…", niuBleKeySource = keySource) }
        niuBleLink?.close()
        lateinit var link: NiuBleLink
        link = NiuBleLink(
            context = applicationContext,
            device = device,
            ssid = ssid,
            password = password,
            bleKeys = bleKeys,
            onStatus = { message, connecting ->
                if (niuBleLink === link) {
                    mutableState.update { it.copy(connection = message, connecting = connecting) }
                }
            },
            onLog = ::record,
            onDone = {
                if (niuBleLink !== link) return@NiuBleLink
                // The link stays open: closing it makes the instrument drop Wi-Fi.
                beginNiuProjection()
            },
            onHost = { host ->
                if (niuBleLink !== link) return@NiuBleLink
                niuHost = host
            },
            onFailed = { reason ->
                if (niuBleLink !== link) return@NiuBleLink
                niuBleLink = null
                stopOutput()
                route = null
                apRoute = false
                mutableState.update {
                    it.copy(connected = false, connecting = false, connection = reason, niuFailure = reason)
                }
            },
        )
        niuBleLink = link
        link.start()
    }

    /** SSID and password of the phone's own hotspot, read from the tethering config. */
    private fun phoneHotspotCredentials(): Pair<String, String>? {
        val savedSsid = settings.getString("niu_hotspot_ssid", null)
        val savedPassword = settings.getString("niu_hotspot_password", null)
        if (!savedSsid.isNullOrEmpty() && !savedPassword.isNullOrEmpty()) {
            return savedSsid to savedPassword
        }
        return readSystemHotspot()
    }

    @Suppress("DEPRECATION")
    private fun readSystemHotspot(): Pair<String, String>? {
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return null
        return runCatching {
            val method = wifi.javaClass.getDeclaredMethod("getWifiApConfiguration")
            method.isAccessible = true
            val config = method.invoke(wifi) ?: return null
            val ssidField = config.javaClass.getDeclaredField("SSID").apply { isAccessible = true }
            val passwordField = config.javaClass.getDeclaredField("preSharedKey").apply { isAccessible = true }
            val ssid = (ssidField.get(config) as? String)?.removeSurrounding("\"")
            val password = (passwordField.get(config) as? String)?.removeSurrounding("\"")
            if (ssid.isNullOrEmpty() || password.isNullOrEmpty()) null else ssid to password
        }.getOrNull()
    }

    /**
     * The instrument reports its address as soon as it has joined the hotspot.
     * Give Android a short window to publish the interface, then claim TCP
     * 11119 immediately, which is what the official app does after the BLE
     * read.tcpHost reply.
     */
    private fun beginNiuProjection(attempt: Int = 0) {
        if (niuBleLink == null) return
        if (niuBleLink?.hostTimedOut == true) {
            record("仪表没有加入当前热点，停止自动扫描")
            mutableState.update {
                it.copy(connecting = false, connected = false,
                    connection = "仪表没有加入热点。请给仪表断电重启，再点“连接并占住仪表画面”",
                    niuFailure = "仪表没有加入热点。请给仪表断电重启后重新连接。")
            }
            return
        }
        if (!resolveNiuHotspotRoute()) {
            if (attempt < 12) {
                main.postDelayed({ beginNiuProjection(attempt + 1) }, 250)
            } else {
                mutableState.update {
                    it.copy(connecting = false, connection = "车机已报告地址，但手机 Wi-Fi 接口尚未就绪",
                        niuFailure = "车机已报告地址，但手机 Wi-Fi 接口尚未就绪")
                }
            }
            return
        }
        if (output == null && route != null) {
            if (autoOutput && source != null) startOutput(false)
            else startOutput(false, standby = true)
        }
        maybeAutoEnterCarLife()
    }

    /** After the standby is up, auto-open CarLife so it replaces the hold screen without a tap. */
    private fun maybeAutoEnterCarLife() {
        if (!state.value.autoEnterCarLife) return
        if (source != null || state.value.testPattern || route == null) return
        val hosts = LocalCarLifeHost.installed { pkg ->
            runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }
        val host = hosts.firstOrNull { it == LocalCarLifeHost.XIAOMI } ?: hosts.firstOrNull() ?: return
        record("连上后自动进入 CarLife：${host.title}")
        startCarLife(host = host)
    }

    /** Find the hotspot interface and hand it to the TCP 11119 video session. */
    private fun resolveNiuHotspotRoute(): Boolean {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val activeIface = runCatching {
            connectivity.activeNetwork?.let { connectivity.getLinkProperties(it)?.interfaceName }
        }.getOrNull()
        var match: Pair<String, Inet4Address>? = null
        var bestScore = -1
        try {
            for (networkInterface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val name = networkInterface.name.lowercase()
                if (name == activeIface || name.startsWith("p2p") || name.startsWith("rmnet") ||
                    name.startsWith("dummy") || name.startsWith("tun") || name.startsWith("ip6")) continue
                for (address in Collections.list(networkInterface.inetAddresses)) {
                    val local = address as? Inet4Address ?: continue
                    if (local.isLoopbackAddress || !local.isSiteLocalAddress) continue
                    val bytes = local.address
                    val score =
                        (if (name.startsWith("wlan") || name.startsWith("ap")) 4 else 0) +
                        (if ((bytes[0].toInt() and 0xFF) == 10) 3 else 0) +
                        (if ((bytes[0].toInt() and 0xFF) == 172) 1 else 0) +
                        (if ((bytes[0].toInt() and 0xFF) == 192) 1 else 0)
                    if (score > bestScore) {
                        bestScore = score
                        match = networkInterface.name to local
                    }
                }
            }
        } catch (error: Exception) {
            record("枚举手机 Wi-Fi 接口失败：${error.message}")
        }
        if (match == null) {
            mutableState.update {
                it.copy(connection = "请先打开手机 Wi-Fi，并让车机（NIU）入网")
            }
            return false
        }
        val (iface, local) = match
        apRoute = true
        // Use the address the instrument reported over BLE; scanning only runs
        // when it never answered the read.tcpHost query.
        val remote = niuHost?.let { host ->
            runCatching { java.net.InetAddress.getByName(host) as java.net.Inet4Address }.getOrNull()
        } ?: local
        route = P2pController.Route(null, iface, local, remote, null)
        val detail = if (remote != local) {
            "仪表地址 ${remote.hostAddress}，等待 TCP 11119"
        } else {
            "自动扫描 11119"
        }
        mutableState.update {
            it.copy(connected = true, connecting = false, connection = "小牛热点 · $iface ${local.hostAddress}，$detail")
        }
        record("小牛 Wi-Fi 热路由：$iface ${local.hostAddress}，$detail")
        return true
    }

    private fun vehicleTargetKey(): String? = vehicleBle.state.value.saved?.let {
        "vehicle_route_${it.address}_${state.value.model.name}"
    }

    private fun pairedVehicleTarget(): Target? {
        val key = vehicleTargetKey() ?: return null
        val name = settings.getString(key + "_name", null) ?: return null
        val mac = settings.getString(key + "_mac", null) ?: return null
        return runCatching { Target(name, mac) }.getOrNull()
    }

    internal fun bindConnectedVehicleTarget() {
        val active = route?.target() ?: return
        if (!state.value.model.supportsVehicleBle || source != null) return
        bindVehicleTarget(active)
        record("已为当前车辆保存仪表 ${active.name()}")
    }

    private fun bindVehicleTarget(target: Target) {
        val key = vehicleTargetKey() ?: return
        settings.edit().putString(key + "_name", target.name()).putString(key + "_mac", target.mac()).apply()
    }

    internal fun selectSound(browser: Boolean) {
        if (source != null) return
        settings.edit().putBoolean("browser_sound", browser).apply()
        mutableState.update { it.copy(browserSound = browser) }
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in carLifeFrameRates) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    internal fun setCarLifeMediaAudio(enabled: Boolean) {
        settings.edit().putBoolean("carlife_media_audio", enabled).apply()
        mutableState.update { it.copy(carLifeMediaAudio = enabled) }
        source?.applyMediaAudio(enabled)
        record("CarLife 媒体声音：${if (enabled) "开" else "关"}（导航提示仍保留）")
    }

    internal fun setCarLifeSpeakerOutput(enabled: Boolean) {
        settings.edit().putBoolean("carlife_speaker_output", enabled).apply()
        mutableState.update { it.copy(carLifeSpeakerOutput = enabled) }
        source?.applySpeakerOutput(enabled)
        record("CarLife 声音输出：${if (enabled) "手机外放" else "跟随蓝牙/系统"}")
    }

    /** One-tap equivalent of the "media output off then on" workaround: drop the
     *  current AudioTrack so the next frames rebuild it and re-apply the route. */
    internal fun restartCarLifeAudio() {
        val active = source
        if (active == null) {
            record("重连音频：当前没有 CarLife 会话")
            return
        }
        active.restartAudio()
        record("重连音频：已丢弃当前音轨，下一帧按当前输出重建")
    }

    internal fun setAutoEnterCarLife(enabled: Boolean) {
        settings.edit().putBoolean("auto_enter_carlife", enabled).apply()
        mutableState.update { it.copy(autoEnterCarLife = enabled) }
        record("连上自动进 CarLife：${if (enabled) "开" else "关"}")
    }

    internal fun setNiuVideoCrc(enabled: Boolean) {
        settings.edit().putBoolean("niu_video_crc", enabled).apply()
        mutableState.update { it.copy(niuVideoCrc = enabled) }
        NiuFxProProtocol.setVideoCrc(enabled)
        record("视频帧 CRC：${if (enabled) "真校验" else "填 00（兼容旧固件）"}")
    }

    internal fun setNiuQualityTier(tier: NiuQualityTier) {
        settings.edit()
            .putString("niu_quality_tier", tier.name)
            .putBoolean("niu_high_quality", tier == NiuQualityTier.HIGH)
            .apply()
        mutableState.update { it.copy(niuQualityTier = tier) }
        record("小牛画质档：${tier.title}")
    }

    internal fun setNiuCustom(width: Int, height: Int, fps: Int, bitrate: Int) {
        val w = width.coerceIn(320, 1920)
        val h = height.coerceIn(120, 1080)
        val f = fps.coerceIn(5, 60)
        val b = bitrate.coerceIn(300_000, 12_000_000)
        settings.edit()
            .putInt("niu_custom_w", w).putInt("niu_custom_h", h)
            .putInt("niu_custom_fps", f).putInt("niu_custom_bitrate", b)
            .apply()
        mutableState.update { it.copy(customWidth = w, customHeight = h, customFps = f, customBitrate = b) }
        record("自定义车型：${w}×${h} @${f}fps ${b / 1000}kbps")
    }

    internal fun selectResolutionMode(mode: CarLifeResolutionMode) {
        if (source != null || output != null) return
        val (phoneW, phoneH) = phoneScreenSize()
        val (canvasW, canvasH) = resolveCarLifeCanvas(mode, state.value.model, phoneW, phoneH)
        mutableState.update {
            it.copy(resolutionMode = mode, resolvedCanvasWidth = canvasW, resolvedCanvasHeight = canvasH)
        }
        settings.edit().putString("carlife_resolution_mode", mode.name).apply()
    }

    internal fun resolvedCanvasFor(mode: CarLifeResolutionMode, model: InstrumentModel = state.value.model): Pair<Int, Int> {
        val (phoneW, phoneH) = phoneScreenSize()
        return resolveCarLifeCanvas(mode, model, phoneW, phoneH)
    }

    private fun phoneScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(android.view.WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
        }
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    internal fun displayArea(model: InstrumentModel) =
        requireNotNull(model.profile).let { profile ->
            val saved = settings.getString("output_area_${model.name}", null)
            if (saved == null && model == InstrumentModel.KOVE_800X_HARD) OutputDisplayArea(bottom = 30)
            else OutputDisplayArea.decode(saved)
                .bounded(profile.width(), profile.height())
        }

    internal fun saveDisplayArea(model: InstrumentModel, area: OutputDisplayArea) {
        if (output != null || state.value.model != model) return
        val profile = model.profile ?: return
        val bounded = area.bounded(profile.width(), profile.height())
        settings.edit().putString("output_area_${model.name}", bounded.encode()).apply()
    }

    internal fun startCarLife(
        withInstrument: Boolean = false,
        canReconnect: Boolean = false,
        host: LocalCarLifeHost? = null,
    ): Boolean {
        if (state.value.exiting) {
            record("仪表正在退出投屏，请稍等再启动 CarLife")
            return false
        }
        if (source != null) {
            // A source can still be alive while the output is showing the test
            // pattern. Make the button idempotently bring CarLife back on screen.
            if (output != null) activateCarLifeOutput()
            return true
        }
        mutableState.update { it.copy(niuFailure = null) }
        if (NiuSourceSwitchPolicy.shouldStopOutputBeforeCarLife(
                usesNiuFxPro = state.value.model.usesNiuFxPro,
                testPattern = state.value.testPattern,
            )
        ) stopOutput()
        keepRunning()
        autoOutput = withInstrument && state.value.model.isInstrument
        ninebotRecoveryAttempts = 0
        needsVehicleNavigation = autoOutput && state.value.model.supportsVehicleBle && vehicleBle.state.value.saved != null
        vehicleNavigationReady = false
        canReconnectVehicleWifi = canReconnect
        pendingVehicleTarget = null
        val retryStarterRestart = host == LocalCarLifeHost.BAIDU_CARLIFE && Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        connectCarLifeSource(host, retryStarterRestart)
        if (output != null) startOutput(false)
        if (needsVehicleNavigation) {
            if (vehicleBle.startNavigation()) mutableState.update { it.copy(output = "正在通过蓝牙唤醒九号仪表…") }
            else mutableState.update { it.copy(output = vehicleBle.state.value.status) }
        } else if (autoOutput) prepareInstrument(canReconnect)
        return true
    }

    /** Claim the instrument with a static hold screen, without starting CarLife. */
    internal fun startInstrumentHold() {
        if (state.value.exiting) {
            mutableState.update { it.copy(output = "仪表正在退出投屏，请稍等约 15 秒") }
            return
        }
        if (state.value.model.isNiu) {
            niuPreflightMessage()?.let { reason ->
                mutableState.update { it.copy(niuFailure = reason, connection = reason) }
                record("小牛能力预检拒绝：" + reason)
                return
            }
        }
        if (output != null) {
            switchableSource?.mode = SwitchableFrameSource.Mode.STANDBY
            mutableState.update {
                it.copy(outputRunning = true, testPattern = false, standby = true,
                    output = "占位画面 · 等待选择投屏内容")
            }
            return
        }
        if (route == null) {
            if (source != null) detachCarLifeForSwitch("重新连接仪表")
            if (state.value.model.usesNiuFxPro) connectInstrumentAp()
            else mutableState.update { it.copy(output = "请先连接仪表") }
            return
        }
        startOutput(false, standby = true)
    }

    /** Replace the current frame with the animated test pattern, keeping the same TCP session. */
    internal fun startTestPattern() {
        if (state.value.exiting) {
            mutableState.update { it.copy(output = "仪表正在退出投屏，请稍等约 15 秒") }
            return
        }
        detachCarLifeForSwitch("已切换到测试图")
        if (output != null) {
            switchableSource?.mode = SwitchableFrameSource.Mode.TEST
            mutableState.update {
                it.copy(outputRunning = true, testPattern = true, standby = false,
                    output = "正在发送动态测试图")
            }
        } else if (route != null) {
            startOutput(true)
        } else {
            mutableState.update { it.copy(output = "请先连接仪表") }
        }
    }

    /** Explicitly end the instrument session; unlike stopping CarLife this sends 05 08. */
    internal fun stopInstrument() {
        val active = source
        source = null
        autoOutput = false
        active?.close()
        switchableSource = null
        stopOutput("投屏已停止")
        mutableState.update {
            it.copy(carLifeRunning = false, pictureReady = false, niuReady = false, testPattern = false,
                standby = false, outputRunning = false, source = "投屏已停止",
                canvasPath = "", canvasDetail = "")
        }
    }

    /** Force the already-created encoder session onto the live CarLife bitmap. */
    internal fun activateCarLifeOutput() {
        if (output == null) return
        switchableSource?.mode = SwitchableFrameSource.Mode.CARLIFE
        mutableState.update {
            it.copy(outputRunning = true, testPattern = false, standby = false,
                output = "正在投屏 CarLife")
        }
    }

    private fun detachCarLifeForSwitch(message: String) {
        val active = source ?: return
        source = null
        active.close()
        autoOutput = false
        mutableState.update {
            it.copy(carLifeRunning = false, pictureReady = false, fullAmapPending = false,
                source = message, canvasPath = "", canvasDetail = "")
        }
    }

    private fun connectCarLifeSource(
        host: LocalCarLifeHost?,
        retryStarterRestart: Boolean,
        canvasPlan: List<CarLifeCanvasChoice> = emptyList(),
        canvasIndex: Int = 0,
    ) {
        val browserSize = if (state.value.model == InstrumentModel.BROWSER) {
            settings.getString("browser_preferred_size", null)?.split('×')?.let { parts ->
                val width = parts.getOrNull(0)?.toIntOrNull() ?: return@let null
                val height = parts.getOrNull(1)?.toIntOrNull() ?: return@let null
                browserCanvasSize(width, height)
            }
        } else null
        val fullAmap = Build.VERSION.SDK_INT >= 29 &&
            getSharedPreferences("android_navigation", MODE_PRIVATE).getBoolean("full_amap", false)
        val (phoneW, phoneH) = phoneScreenSize()
        val plan = if (canvasPlan.isNotEmpty()) canvasPlan
            else if (browserSize != null) listOf(
                CarLifeCanvasChoice(CarLifeResolutionMode.PHONE_PROPORTIONAL,
                    browserSize.first, browserSize.second, "浏览器 ${browserSize.first}×${browserSize.second}")
            )
            else if (state.value.model.usesNiuFxPro || fullAmap)
                carLifeCanvasPlan(state.value.resolutionMode, state.value.model, phoneW, phoneH)
            else listOf(
                CarLifeCanvasChoice(CarLifeResolutionMode.SD_480,
                    InstrumentOutput.WIDTH, InstrumentOutput.HEIGHT, "兼容 848×480")
            )
        val index = canvasIndex.coerceIn(0, plan.lastIndex)
        val choice = plan[index]
        val hostLabel = host?.title ?: "车联组件"
        val outputWidth = state.value.model.profile?.width() ?: choice.width
        val outputHeight = state.value.model.profile?.height() ?: choice.height
        val session = CarLifeSession(
            state.value.fps, choice.width, choice.height,
            state.value.model == InstrumentModel.BROWSER && state.value.browserSound,
            host, retryStarterRestart, plan, index, hostLabel, outputWidth, outputHeight,
        )
        source = session
        session.attach(previewSurface)
        val connectTimeout = if (host == LocalCarLifeHost.VIVO_JOVI) 60_000L else 45_000L
        mutableState.update {
            it.copy(
                carLifeRunning = true, pictureReady = false, fullAmapPending = false,
                source = "等待 $hostLabel 的本机 CarLife 连接 · 请求 ${choice.size}",
                canvasPath = "$hostLabel · 准备 ${choice.label}",
                canvasDetail = "请求 ${choice.size} · 第 ${index + 1}/${plan.size} 档",
            )
        }
        receiver.execute { session.link.connect(connectTimeout) }
        if (state.value.model == InstrumentModel.BROWSER) startBrowser()
        if (output != null && !state.value.testPattern) session.enableInstrument(true)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, connectTimeout + 5_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                retryCanvasOrFinish(session, "等待 CarLife 首帧超时，请检查 ${hostLabel} 版本和连接界面")
            }
        }, connectTimeout + 30_000)
    }

    private fun retryCanvasOrFinish(session: CarLifeSession, message: String) {
        if (source !== session) return
        finishSource(session, message)
    }

    private fun vehicleNavigationChanged(ready: Boolean, message: String) {
        if (!needsVehicleNavigation || !autoOutput || source == null) return
        vehicleNavigationReady = ready
        if (ready) {
            prepareInstrument(canReconnectVehicleWifi)
        } else {
            stopOutput(message)
            mutableState.update { it.copy(output = message) }
        }
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        if (state.value.model.usesEasyConnBle) {
            if (route != null) {
                startOutput(false)
                return
            }
            val saved = state.value.easyConnBleDevice
            val canBleReconnect = canReconnect && EasyConnBleLink.hasPermissions(this, scan = false)
            val message = when {
                state.value.connecting -> "正在通过蓝牙与仪表建网…"
                saved == null -> "请先在输出设置中扫描并连接亿连仪表蓝牙"
                !canBleReconnect -> "请在输出设置中授权蓝牙与 Wi-Fi 权限后连接仪表"
                else -> "正在自动通过蓝牙重连 ${saved.name}…"
            }
            mutableState.update { it.copy(output = message) }
            record("CarLife 自动输出 · $message")
            if (saved != null && canBleReconnect && !state.value.connecting) connectEasyConnBle(saved)
            return
        }
        if (state.value.model.usesThinkerRide && state.value.thinkerRideDevice == null) {
            mutableState.update { it.copy(output = "请先扫描并选择仪表蓝牙") }
            return
        }
        val vehicleTarget = if (needsVehicleNavigation) pairedVehicleTarget() else null
        if (route != null && (!needsVehicleNavigation || route?.target() == vehicleTarget)) {
            startOutput(false)
            return
        }
        val model = state.value.model
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (needsVehicleNavigation) vehicleTarget
        else if (name != null && mac != null && model.matchesP2p(name, state.value.showAllP2pDevices)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            needsVehicleNavigation && route != null -> "当前 Wi-Fi 仪表未与此车辆关联，请断开后重新选择仪表"
            state.value.connecting -> "等待连接仪表"
            target == null && needsVehicleNavigation -> "导航已开启，请扫描并选择这辆车的 Wi-Fi 仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (route == null && target != null && canReconnect && !state.value.connecting) p2p.connect(target, true)
    }

    internal fun stopCarLife() {
        val active = source
        if (active != null) {
            if (state.value.model.usesNiuFxPro && output != null) {
                detachCarLifeForSwitch("CarLife 已停止 · 仪表保持占位")
                switchableSource?.mode = SwitchableFrameSource.Mode.STANDBY
                mutableState.update {
                    it.copy(carLifeRunning = false, pictureReady = false, testPattern = false,
                        standby = true, output = "占位画面 · 等待选择投屏内容")
                }
            } else {
                finishSource(active, "CarLife 已停止")
            }
        } else if (state.value.carLifeRunning) {
            if (state.value.model.usesNiuFxPro && output != null) {
                switchableSource?.mode = SwitchableFrameSource.Mode.STANDBY
                mutableState.update {
                    it.copy(carLifeRunning = false, pictureReady = false, testPattern = false,
                        standby = true, source = "CarLife 已停止", output = "占位画面 · 等待选择投屏内容",
                        canvasPath = "", canvasDetail = "")
                }
            } else {
                stopOutput("CarLife 已停止")
                mutableState.update {
                    it.copy(carLifeRunning = false, pictureReady = false, source = "CarLife 已停止",
                        canvasPath = "", canvasDetail = "")
                }
            }
            releaseForegroundIfIdle()
        }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        stopBrowser()
        autoOutput = false
        endVehicleNavigation()
        if (output != null && state.value.model.usesNiuFxPro) {
            switchableSource?.mode = SwitchableFrameSource.Mode.STANDBY
            mutableState.update {
                it.copy(outputRunning = true, testPattern = false, standby = true,
                    output = "占位画面 · 等待选择投屏内容")
            }
        } else if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        val niuFailure = if (state.value.model.usesNiuFxPro && message != "CarLife 已停止") message else null
        mutableState.update {
            it.copy(
                carLifeRunning = false, pictureReady = false, fullAmapPending = false,
                source = message, canvasPath = "", canvasDetail = "",
                niuFailure = niuFailure ?: it.niuFailure,
            )
        }
        record(message)
        releaseForegroundIfIdle()
    }

    internal fun startOutput(
        testPattern: Boolean,
        profileOverride: StreamProfile? = null,
        standby: Boolean = false,
    ) {
        if (state.value.exiting) {
            record("仪表正在退出投屏，暂不能重新开始")
            return
        }
        val target = route ?: return
        if (apRoute && !state.value.model.usesReverseAp) {
            val link = getSystemService(ConnectivityManager::class.java).getLinkProperties(target.network())
            if (link == null || state.value.model.usesThinkerRide && link.linkAddresses.none { it.address == target.local() }) {
                disconnect()
                return
            }
        }
        if (needsVehicleNavigation && (!vehicleNavigationReady || target.target() != pairedVehicleTarget())) return
        if (!testPattern && !standby && source == null) return
        // Keep one encoder/TCP session alive and only swap its frame source.
        // Starting CarLife from standby must not send 05 08 and drop the
        // instrument back to its local UI.
        if (output != null) {
            if (standby || testPattern) detachCarLifeForSwitch("切换仪表画面")
            when {
                standby -> {
                    switchableSource?.mode = SwitchableFrameSource.Mode.STANDBY
                    mutableState.update {
                        it.copy(outputRunning = true, testPattern = false, standby = true,
                            output = "占位画面 · 等待选择投屏内容")
                    }
                }
                testPattern -> {
                    switchableSource?.mode = SwitchableFrameSource.Mode.TEST
                    mutableState.update {
                        it.copy(outputRunning = true, testPattern = true, standby = false,
                            output = "正在发送动态测试图")
                    }
                }
                else -> {
                    source?.enableInstrument(true)
                    switchableSource?.mode = SwitchableFrameSource.Mode.CARLIFE
                    mutableState.update {
                        it.copy(outputRunning = true, testPattern = false, standby = false,
                            output = "正在投屏 CarLife")
                    }
                }
            }
            return
        }
        val settings = state.value
        val model = settings.model
        val preset = profileOverride ?: niuEffectiveProfile(model) ?: return
        val thinkerRideBle = if (model.usesThinkerRide) {
            val device = settings.thinkerRideDevice
            val message = when {
                device == null -> "请先扫描并选择仪表蓝牙"
                !ThinkerRideBle.hasPermissions(this, scan = false) -> "请允许蓝牙权限后重新连接仪表"
                else -> null
            }
            if (device == null || message != null) {
                mutableState.update { it.copy(output = message.orEmpty()) }
                return
            }
            thinkerRideScanner.stop()
            ThinkerRideBle(applicationContext, device.address, model.byteCatBLE)
        } else null
        keepRunning()
        lateinit var session: InstrumentOutput
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(preset.width(), preset.height(), settings.fps.coerceAtMost(30),
                preset.bitrate(), 0, StreamProfile.Scale.FIT)
        } else preset
        var failed: String? = null
        val area = displayArea(model)
        val frameSource = SwitchableFrameSource(preview, profile, area).apply {
            mode = when {
                standby -> SwitchableFrameSource.Mode.STANDBY
                testPattern -> SwitchableFrameSource.Mode.TEST
                else -> SwitchableFrameSource.Mode.CARLIFE
            }
        }
        switchableSource = frameSource
        session = InstrumentOutput(
            this, target, profile, preview, area,
            thinkerRideBle = thinkerRideBle,
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = { reason ->
                main.post {
                    if (output === session) {
                        val finishReason = reason ?: failed ?: "仪表投屏会话异常结束"
                        if (model.usesNiuFxPro) {
                            val failure = if (finishReason.startsWith("小牛仪表投屏失败：")) finishReason
                                else "小牛仪表投屏失败：$finishReason"
                            mutableState.update { it.copy(niuFailure = failure) }
                        }
                        stopOutput(finishReason)
                        if (needsVehicleNavigation) {
                            autoOutput = false
                            endVehicleNavigation()
                        }
                    }
                }
            },
            niuHost = if (model.usesNiuFxPro) niuHost else null,
            frameSource = frameSource,
            onExitFinished = { result, detail ->
                main.post { completeNiuExit(session, result, detail) }
            },
            onThroughput = { encodedFrames, byteCount, statusFrames ->
                main.post {
                    val outputSessionCurrent = output === session
                    if (NiuSourceSwitchPolicy.shouldMarkReady(
                            usesNiuFxPro = model.usesNiuFxPro,
                            outputSessionCurrent = outputSessionCurrent,
                            bytesSent = byteCount,
                        )
                    ) {
                        mutableState.update { it.copy(niuReady = true) }
                    }
                    if (!outputSessionCurrent) return@post
                    val active = benchmark ?: return@post
                    if (active.onThroughput(encodedFrames, byteCount, statusFrames)) {
                        stopOutput()
                        if (active.hasNext()) main.postDelayed({ runBenchmarkStep() }, 400)
                    }
                }
            },
            onTransportLost = { reason ->
                main.post {
                    if (output !== session) return@post
                    val activeSource = source
                    val recover = !testPattern && autoOutput && activeSource != null &&
                        (model == InstrumentModel.NINEBOT_FIVE || model == InstrumentModel.NINEBOT_SEVEN) &&
                        route == target && ninebotRecoveryAttempts < 5
                    mutableState.update {
                        it.copy(connected = false, connection = reason,
                            niuFailure = if (model.usesNiuFxPro) reason else it.niuFailure)
                    }
                    stopOutput(reason)
                    if (model.usesNiuFxPro) resetNiuAfterLoss(reason)
                    if (recover) {
                        val delayMs = (1000L shl ninebotRecoveryAttempts++).coerceAtMost(8000L)
                        main.postDelayed({
                            if (source === activeSource && autoOutput && route == target &&
                                state.value.model == model && output == null) {
                                startOutput(false)
                            }
                        }, delayMs)
                    }
                }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            niuReady = false,
            niuFailure = null,
            testPattern = testPattern && !standby,
            standby = standby,
            output = when {
                model == InstrumentModel.NINEBOT_JPEG -> "等待九号 4.3 寸仪表回应…"
                model.usesThinkerRide -> "正在连接仪表蓝牙，请在仪表上确认配对并长按向上键（UP）"
                standby -> "占位画面 · 等待选择投屏内容"
                testPattern -> "正在发送动态测试图"
                else -> "等待 CarLife 画面"
            },
        ) }
        sender.execute { session.run() }
    }

    private fun resetNiuAfterLoss(reason: String) {
        niuExitSession = null
        val active = source
        source = null
        active?.close()
        autoOutput = false
        switchableSource = null
        route = null
        apRoute = false
        niuHost = null
        niuBleLink?.close()
        niuBleLink = null
        mutableState.update {
            it.copy(connected = false, connecting = false, exiting = false,
                carLifeRunning = false, pictureReady = false, fullAmapPending = false,
                outputRunning = false, niuReady = false, testPattern = false, standby = false,
                source = "连接已断开", connection = reason,
                niuFailure = reason,
                canvasPath = "", canvasDetail = "")
        }
        releaseForegroundIfIdle()
    }

    /**
     * Sweep frame rates and bitrates with the test pattern and report how many
     * frames the instrument actually receives at each step.
     */
    internal fun startBenchmark(fpsSteps: List<Int> = listOf(10, 15, 20, 25, 30),
                                bitrateSteps: List<Int> = listOf(250_000, 500_000, 1_000_000)) {
        if (state.value.benchmarkRunning || route == null) return
        val active = ThroughputBenchmark(
            fpsSteps = fpsSteps,
            bitrateSteps = bitrateSteps,
            onStep = { index, total, fps, bitrate ->
                mutableState.update {
                    it.copy(
                        benchmarkRunning = true,
                        benchmarkReport = "",
                        output = "基准测试 $index/$total：目标 $fps FPS @ ${bitrate / 1000} kbps",
                    )
                }
                record("基准测试 $index/$total：$fps FPS @ ${bitrate / 1000} kbps")
            },
            onResult = { result ->
                benchmark = null
                mutableState.update {
                    it.copy(benchmarkRunning = false, benchmarkReport = result.summary())
                }
                record(result.summary())
            },
        )
        benchmark = active
        runBenchmarkStep()
    }

    private fun runBenchmarkStep() {
        val active = benchmark ?: return
        val base = state.value.model.profile ?: return
        if (!active.hasNext()) return
        startOutput(true, active.nextProfile(base))
    }

    internal fun stopBenchmark() {
        benchmark?.cancel()
        benchmark = null
        mutableState.update { it.copy(benchmarkRunning = false) }
        stopOutput()
    }

    internal fun pauseOutput() {
        try {
            autoOutput = false
            endVehicleNavigation()
            stopOutput()
        } catch (error: Throwable) {
            record("停止投屏异常 · ${error.stackTraceToString()}")
            val active = output
            if (state.value.model.usesNiuFxPro && active != null) {
                niuExitSession = active
                output = null
                switchableSource = null
                mutableState.update {
                    it.copy(outputRunning = false, niuReady = false, testPattern = false,
                        standby = false, exiting = true,
                        niuFailure = "停止投屏异常：${error.message ?: error.javaClass.simpleName}",
                        output = "正在退出投屏，请稍等约 15 秒…")
                }
                runCatching { active.stop() }
                main.postDelayed({
                    completeNiuExit(
                        active,
                        NiuExitResult.FALLBACK,
                        "停止投屏异常后 40 秒内未收到退出结果",
                    )
                }, 40_000L)
            } else {
                runCatching { active?.stop() }
                output = null
                mutableState.update {
                    it.copy(outputRunning = false, niuReady = false, testPattern = false,
                        niuFailure = if (state.value.model.usesNiuFxPro) {
                            "停止投屏异常：${error.message ?: error.javaClass.simpleName}"
                        } else it.niuFailure,
                        output = "投屏已安全停止")
                }
                releaseForegroundIfIdle()
            }
        }
    }

    private fun endVehicleNavigation() {
        if (needsVehicleNavigation) vehicleBle.stopNavigation()
        needsVehicleNavigation = false
        vehicleNavigationReady = false
        pendingVehicleTarget = null
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        record("停止输出 · $message")
        val niuExitPending = state.value.model.usesNiuFxPro
        niuExitSession = session.takeIf { niuExitPending }
        output = null
        switchableSource = null
        runCatching { session.stop() }.onFailure {
            record("投屏收尾异常 · ${it.stackTraceToString()}")
        }
        source?.enableInstrument(browserUsesJpeg)
        // Between benchmark steps the report text must survive the stop.
        if (benchmark == null) {
            mutableState.update {
                it.copy(outputRunning = false, niuReady = false, testPattern = false, standby = false,
                    exiting = niuExitPending, output = message)
            }
        } else {
            mutableState.update {
                it.copy(outputRunning = false, niuReady = false, testPattern = false, standby = false,
                    exiting = niuExitPending)
            }
        }
        if (niuExitPending) {
            if (benchmark == null) {
                mutableState.update { it.copy(output = "正在退出投屏，请稍等约 15 秒…") }
            }
            // The 06 08 callback normally clears this in ~15 s. Keep a
            // fallback so a firmware that never acknowledges can't lock the UI.
            main.postDelayed({
                completeNiuExit(session, NiuExitResult.FALLBACK, "退出流程超过 40 秒仍未收到结果")
            }, 40_000L)
        } else {
            releaseForegroundIfIdle()
        }
    }

    private fun completeNiuExit(session: InstrumentOutput, result: NiuExitResult, detail: String?) {
        if (!state.value.model.isNiu) return
        if (!NiuSourceSwitchPolicy.shouldCompleteExit(
                exiting = state.value.exiting,
                expectedSession = niuExitSession,
                callbackSession = session,
            )
        ) return
        val failure = NiuSourceSwitchPolicy.niuExitFailure(result, detail, state.value.niuFailure)
        niuExitSession = null
        route = null
        apRoute = false
        niuHost = null
        niuBleLink?.close()
        niuBleLink = null
        mutableState.update {
            it.copy(exiting = false, connected = false, niuReady = false, niuFailure = failure,
                connection = if (result == NiuExitResult.ACKNOWLEDGED) "仪表已确认退出" else "仪表退出状态未确认",
                output = if (output == null) "投屏已停止" else it.output)
        }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun setVehicleLabel(value: String) {
        val label = value.trim().take(40)
        settings.edit().putString("vehicle_label", label).apply()
        mutableState.update { it.copy(vehicleLabel = label) }
    }

    private fun savedBrowserScreens() = settings.all.entries.filter { it.key.startsWith("browser_screen_") }
        .sortedBy { it.key }.mapNotNull { it.value as? String }

    private fun recordBrowserScreen(id: String, width: Int, height: Int) {
        val canvas = browserCanvasSize(width, height)
        if (canvas != null && (browserSizingViewer == null || browserSizingViewer == id)) {
            browserSizingViewer = id
            val preferred = "${canvas.first}×${canvas.second}"
            if (settings.getString("browser_preferred_size", null) != preferred) {
                settings.edit().putString("browser_preferred_size", preferred).apply()
                record("浏览器尺寸 ${width}×${height}，下次启动 CarLife 请求 $preferred")
            }
        }
        val key = "browser_screen_$id"
        if (!settings.contains(key) && savedBrowserScreens().size >= 20) return
        val size = "${width}×${height}"
        if (settings.getString(key, null) == size) return
        settings.edit().putString(key, size).apply()
        mutableState.update { it.copy(browserScreens = savedBrowserScreens()) }
    }

    internal fun browserAddress(): Inet4Address? {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks
        return networks.distinct().firstNotNullOfOrNull { network ->
            if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) null
            else connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        }
    }

    internal fun startBrowser() {
        val current = source ?: return
        if (state.value.model != InstrumentModel.BROWSER || browser != null) return
        val address = browserAddress()
        if (address == null) {
            record("请先加入 Wi-Fi，再启动局域网接收")
            mutableState.update { it.copy(output = "请先加入 Wi-Fi，再启动局域网接收") }
            return
        }
        try {
            val avc = BrowserAvcFeed()
            val browserBattery = BrowserBatteryCard { batteryCard.frame.value }
            lateinit var session: LanPreviewServer
            session = LanPreviewServer(address, preview::browserFrame,
                touch = { action, x, y -> main.post { if (browser === session) touch(action, x, y) } },
                viewport = { id, w, h -> main.post { if (browser === session) recordBrowserScreen(id, w, h) } },
                frameIntervalMs = 1000L / state.value.fps,
                avc = avc,
                audio = current.browserAudio,
                batteryOverlay = browserBattery::png,
                requestKeyframe = { current.requestFrame() },
                enableJpeg = { main.post {
                    if (browser === session && !browserUsesJpeg) {
                        browserUsesJpeg = true
                        current.enableInstrument(true)
                        record("浏览器回退到 MJPEG")
                    }
                } },
            )
            browser = session
            browserSizingViewer = null
            browserAvc = avc
            mutableState.update { it.copy(browserUrl = session.url, output = "局域网接收已开启") }
        } catch (failure: java.io.IOException) {
            record("局域网接收启动失败：${failure.message}")
            mutableState.update { it.copy(output = "局域网接收启动失败，请检查端口 9888") }
        }
    }

    private fun stopBrowser() {
        val session = browser ?: return
        browser = null
        browserAvc = null
        browserUsesJpeg = false
        session.close()
        source?.enableInstrument(output != null && !state.value.testPattern)
        mutableState.update { it.copy(browserUrl = null) }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    internal fun setFullAmapPending(pending: Boolean) {
        mutableState.update { it.copy(fullAmapPending = pending && it.carLifeRunning) }
    }

    internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT).format(java.util.Date())
        val line = "$stamp $message"
        mutableState.update { it.copy(logs = (listOf(line) + it.logs).take(200)) }
        appendLogFile(line)
    }

    private val logFileLock = Any()
    private fun appendLogFile(line: String) {
        synchronized(logFileLock) {
            runCatching {
                val file = java.io.File(filesDir, "carwithin.log")
                if (file.exists() && file.length() > 512 * 1024) {
                    val tail = file.readLines().takeLast(500).joinToString("\n") + "\n"
                    file.writeText(tail)
                }
                file.appendText(line + "\n")
            }
        }
    }

    private fun keepRunning() {
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, NiuMainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin X NIU")
            .setContentText("投屏运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(1, notification)
        foreground = true
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null) {
            if (foreground) {
                foreground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            // This is a bound service while MainActivity is visible.  Calling
            // stopSelf() here destroys the binder underneath the Compose screen
            // and can make the next state update look like an app crash.
            if (!boundToActivity) stopSelf()
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(niuTestReceiver) }
        main.removeCallbacks(retryAntBattery)
        main.removeCallbacks(stopBatteryDiscoveryTask)
        thinkerRideScanner.stop()
        easyConnBleScanner.stop()
        easyConnBleLink?.close()
        easyConnBleLink = null
        batteryHistory.stop()
        stopBrowser()
        xiaoha.stop()
        bms.stopScan()
        bms.disconnect()
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        vehicleBle.close()
        p2p.close()
        receiver.shutdownNow()
        sender.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun carWithPhysicalOutput(): android.media.AudioDeviceInfo? {
        val audio = getSystemService(android.media.AudioManager::class.java)
        val outputs = audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        val externalTypes = setOf(
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        val external = outputs.filter { it.type in externalTypes }
        // With multiple devices, respect the system's chosen route instead of guessing.
        return if (external.isEmpty()) {
            outputs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } else {
            external.singleOrNull()
        }
    }

    /** Built-in speaker device, used to force audio off a silent Bluetooth route. */
    private fun builtinSpeakerOutput(): android.media.AudioDeviceInfo? {
        val audio = getSystemService(android.media.AudioManager::class.java)
        return audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private inner class CarLifeSession(val fps: Int, requestedWidth: Int, requestedHeight: Int, wifiSound: Boolean,
                                       val host: LocalCarLifeHost?,
                                       val retryStarterRestart: Boolean,
                                       val canvasPlan: List<CarLifeCanvasChoice>,
                                       val canvasPlanIndex: Int,
                                       val hostLabel: String,
                                       val outputWidth: Int,
                                       val outputHeight: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val browserAudio = if (wifiSound) BrowserAudioFeed() else null
        // CarWith routes USAGE_MEDIA to a privileged loopback mix even when capture
        // is disabled. Its navigation usage stays in the media volume group without
        // feeding the replay back into the captured mix.
        private val xiaomi = host == LocalCarLifeHost.XIAOMI
        private val physicalOutput: (() -> android.media.AudioDeviceInfo?)? = {
            if (state.value.carLifeSpeakerOutput) {
                builtinSpeakerOutput()
            } else if (host == LocalCarLifeHost.VIVO_JOVI || host == LocalCarLifeHost.OPPO) {
                carWithPhysicalOutput()
            } else {
                null
            }
        }
        private val excludeFromCapture = xiaomi || physicalOutput != null
        private val mediaAudio = CarLifeAudio(
            browserAudio, navigation = false, excludeFromCapture = excludeFromCapture,
            physicalOutput = physicalOutput,
            phoneUsage = if (xiaomi) android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                else android.media.AudioAttributes.USAGE_MEDIA,
        )
        private val navigationAudio = CarLifeAudio(
            null, navigation = true, excludeFromCapture = excludeFromCapture,
            physicalOutput = physicalOutput,
        )
        private val devices = object : android.media.AudioDeviceCallback() {
            private fun refresh() {
                if (source !== this@CarLifeSession || closed) return
                mediaAudio.refreshRoute()
                navigationAudio.refreshRoute()
            }
            override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) = refresh()
        }
        private val routing = if (physicalOutput == null) null else runCatching {
            getSystemService(android.media.AudioManager::class.java).also {
                it.registerAudioDeviceCallback(devices, main)
            }
        }.getOrNull()
        private var loggedMediaAudio = false
        private var loggedNavAudio = false

        override fun onAudioFormat(navigation: Boolean, rate: Int, channels: Int, format: Int) {
            record("CarLife 音频格式（${if (navigation) "导航" else "媒体"}）：${rate}Hz ${channels}声道 fmt=$format")
            (if (navigation) navigationAudio else mediaAudio).configure(rate, channels, format)
        }

        override fun onAudioFrame(navigation: Boolean, data: ByteArray, aac: Boolean) {
            if (navigation) {
                if (!loggedNavAudio) {
                    loggedNavAudio = true
                    record("收到 CarLife 导航音频：${data.size}B aac=$aac")
                }
            } else {
                if (!state.value.carLifeMediaAudio) return
                if (!loggedMediaAudio) {
                    loggedMediaAudio = true
                    record("收到 CarLife 媒体音频：${data.size}B aac=$aac")
                }
            }
            (if (navigation) navigationAudio else mediaAudio).accept(data, aac)
        }

        override fun onAudioStopped(navigation: Boolean, pause: Boolean) {
            val audio = if (navigation) navigationAudio else mediaAudio
            when {
                pause -> audio.pause()
                navigation -> audio.endPrompt()
                else -> audio.reset()
            }
        }
        val link = CarLifeLink(this, requestedWidth, requestedHeight, fps).apply {
            // Xiaomi CarWith announces 4.1 and keeps the media channels closed until the version
            // handshake; OPPO Car+ keeps the verified 4.0 / open-everything-first behaviour.
            host?.let { configureHost(it.protocolMinor, it.defersChannels, it.officialDeviceInfo) }
        }
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = requestedWidth
        private var height = requestedHeight
        private val canvasChoice = canvasPlan[canvasPlanIndex]
        var retrying = false
        private var lastPts = 0L
        private var lastReport = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            val path = carLifeCanvasPath(
                hostLabel, canvasChoice, width, height, outputWidth, outputHeight,
                canvasPlanIndex, canvasPlan.size,
            )
            dispatch {
                mutableState.update {
                    it.copy(
                        width = width, height = height,
                        canvasPath = path,
                        canvasDetail = "实际 ${width}×${height} · 输出 ${outputWidth}×${outputHeight}",
                    )
                }
                record("CarLife 画布 · 实际 ${width}×${height}（宿主决定），输出 ${outputWidth}×${outputHeight}")
                record("画布路径 · $path")
                // Accept whatever canvas the host actually opened and FIT it into the
                // fixed instrument output. Some hosts (vivo Jovi InCar) force a canvas
                // and ignore the request; probing/restarting on a size mismatch just
                // dead-loops. Give up only if no first frame arrives (handled below).
                activateCarLifeOutput()
            }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch {
                        mutableState.update { it.copy(pictureReady = true) }
                        record("CarLife 已接收首个完整关键帧")
                    }
                }
                browserAvc?.offer(bytes, key, sps, pps, width, height, lastPts)
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        private val startedAt = SystemClock.elapsedRealtime()

        override fun onClosed(reason: String) = dispatch {
            val starterRestarted = retryStarterRestart && SystemClock.elapsedRealtime() - startedAt < 15000 &&
                reason.startsWith("视频通道断开")
            if (starterRestarted) {
                record("三星 CarLife 启动后重置连接，正在重连一次")
                stopBrowser()
                close()
                connectCarLifeSource(host, retryStarterRestart = false)
            } else retryCanvasOrFinish(this, reason)
        }
        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            if (NiuSourceSwitchPolicy.shouldKeepOutputOnCarLifeFailure(
                    usesNiuFxPro = state.value.model.usesNiuFxPro,
                    outputSessionActive = output != null,
                )
            ) {
                finishSource(this, "CarLife 转码失败 · $message")
            } else {
                stopOutput("仪表转码失败 · " + message)
                record(message)
            }
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        fun applyMediaAudio(enabled: Boolean) {
            mediaAudio.setEnabled(enabled)
        }

        fun applySpeakerOutput(enabled: Boolean) {
            // Drop any live tracks so they rebuild with the new preferred output device.
            mediaAudio.pause()
            navigationAudio.pause()
        }

        fun restartAudio() {
            // Drop the live tracks without touching the negotiated format; the next
            // PCM/AAC frame rebuilds the AudioTrack and re-applies the output route.
            mediaAudio.pause()
            navigationAudio.pause()
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            if ((instrumentDecoder != null) == enabled) return
            instrumentDecoder?.release()
            instrumentDecoder = if (enabled) {
                // Cap the decode->Bitmap render to the output fps (+2) and scale down
                // to the instrument size inside H264Decoder: it renders only the newest
                // frame and drops backlog, which keeps projection latency low.
                H264Decoder(this, outputWidth, outputHeight, fps + 2)
            } else null
            instrumentWaitingForKey = enabled
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            mediaAudio.close()
            navigationAudio.close()
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            preview.clear()
        }
    }

    companion object {
        internal const val ACTION_NIU_AUTO = "com.xmz28.carwithin.NIU_AUTO"
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
    }
}
