package com.example.carwithin

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.carwithin.ui.theme.CarWithinTheme
import com.example.carwithin.ui.theme.NiuColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

/**
 * NIU-only entry point. The generic CarWithin engine is reused, but the
 * first-run flow and normal home are intentionally written for riders who
 * only know "the app puts my phone on the dashboard".
 */
class NiuMainActivity : ComponentActivity() {
    private var projection by mutableStateOf<ProjectionService?>(null)
    private var bound = false
    private var pendingPermissionAction: (() -> Unit)? = null
    private var preferredHost by mutableStateOf<LocalCarLifeHost?>(null)
    private var installedHosts by mutableStateOf(emptyList<LocalCarLifeHost>())
    private var guideRefresh by mutableStateOf(0)
    private var onboardingDone by mutableStateOf(true)
    private var showGuide by mutableStateOf(false)
    private var permissionDenied by mutableStateOf(false)
    private var resumed by mutableStateOf(true)
    private var pendingUpdate by mutableStateOf<AndroidUpdates.Update?>(null)
    private var updatePrompt by mutableStateOf<AndroidUpdates.Update?>(null)
    private var autoUpdateChecked = false
    private var guideStartStep: Int? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as ProjectionService.LocalBinder).service
            projection = service
            if (!service.state.value.model.isNiu) {
                service.selectModel(InstrumentModel.NIU_FXPRO)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            projection = null
        }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pendingPermissionAction
        pendingPermissionAction = null
        guideRefresh++
        permissionDenied = !NiuBleLink.hasPermissions(this, scan = true)
        if (!permissionDenied) action?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onboardingDone = getSharedPreferences("niu_onboarding", MODE_PRIVATE)
            .getBoolean("done", false)
        // Debug-only deep link for screenshots: adb ... --ei guide_step 1
        guideStartStep = intent?.getIntExtra("guide_step", -1)?.takeIf { BuildConfig.DEBUG && it in 0..2 }
        showGuide = guideStartStep != null
        enableEdgeToEdge()
        bound = bindService(Intent(this, ProjectionService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent { CarWithinTheme { NiuRoot() } }
        maybeAutoReportCrash()
    }

    /** On launch after a crash, auto-compose an email with the full diagnostic bundle to the author. */
    private fun maybeAutoReportCrash() {
        val crash = CarWithinApplication.readCrash(this)?.takeIf { it.isNotBlank() } ?: return
        val prefs = getSharedPreferences("niu_crash_report", MODE_PRIVATE)
        val sig = crash.hashCode().toString()
        if (prefs.getString("reported", "") == sig) {
            CarWithinApplication.clearCrash(this)
            return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching {
                val st = projection?.state?.value ?: ProjectionState()
                val report = DiagnosticsReport.build(this, st, preferredHost?.title, "自动崩溃上报（上次运行崩溃）")
                DiagnosticsReport.emailToAuthor(this, report, "自动崩溃上报")
                prefs.edit().putString("reported", sig).apply()
                CarWithinApplication.clearCrash(this)
            }
        }, 2500L)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        guideRefresh++
        projection?.let { service ->
            val state = service.state.value
            if (!state.model.isNiu && !state.outputRunning &&
                !state.connecting && !state.exiting
            ) {
                service.selectModel(InstrumentModel.NIU_FXPRO)
            }
            if (state.niuLoggedIn) service.refreshNiuVehicles(force = false)
        }
        installedHosts = LocalCarLifeHost.installed(this)
        if (preferredHost !in installedHosts) {
            preferredHost = installedHosts.firstOrNull { it == LocalCarLifeHost.XIAOMI }
                ?: installedHosts.firstOrNull()
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun markOnboardingDone() {
        getSharedPreferences("niu_onboarding", MODE_PRIVATE).edit().putBoolean("done", true).apply()
        onboardingDone = true
        showGuide = false
        guideStartStep = null
    }

    private fun requestBle(action: () -> Unit) {
        val missing = NiuBleLink.permissions(scan = true)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) action()
        else {
            pendingPermissionAction = action
            permissions.launch(missing.toTypedArray())
        }
    }

    private fun scanNiuBle() {
        if (!bluetoothEnabled()) {
            Toast.makeText(this, "请先开启蓝牙", Toast.LENGTH_SHORT).show()
            openBluetoothSettings()
            return
        }
        requestBle { projection?.scanNiuBle() }
    }

    private fun changeInstrument() {
        if (!bluetoothEnabled()) return openBluetoothSettings()
        requestBle {
            val service = projection ?: return@requestBle
            if (service.clearNiuBleSelection()) service.scanNiuBle()
        }
    }

    private fun startHold() {
        if (!bluetoothEnabled()) return openBluetoothSettings()
        if (!wifiEnabled()) {
            Toast.makeText(this, "投屏需要开启手机 Wi-Fi", Toast.LENGTH_SHORT).show()
            openWifiSettings()
            return
        }
        requestBle { projection?.startInstrumentHold() }
    }

    private fun startCarLife() {
        val service = projection ?: return
        val host = preferredHost ?: run {
            Toast.makeText(this, "请先安装小米 CarWith 或百度 CarLife+", Toast.LENGTH_SHORT).show()
            return
        }
        requestBle {
            if (service.startCarLife(withInstrument = false, canReconnect = true, host = host))
                host.launch(this, service::record)
        }
    }

    private fun wifiEnabled(): Boolean =
        getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    private fun bluetoothEnabled(): Boolean =
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    /** Addresses already connected under the system GATT profile, usually by the NIU app. */
    private fun gattConnectedAddresses(): Set<String> {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return emptySet()
        val manager = getSystemService(BluetoothManager::class.java) ?: return emptySet()
        return runCatching {
            manager.getConnectedDevices(BluetoothProfile.GATT)
                .mapNotNull { it.address }
                .toSet()
        }.getOrDefault(emptySet())
    }

    private fun openWifiSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
    }

    private fun openBluetoothSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        }
    }

    private fun openCarWithStore() {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.miui.carlink"))
        if (runCatching { startActivity(market) }.isSuccess) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW,
            Uri.parse("https://app.mi.com/details?id=com.miui.carlink"))) }
    }

    private fun canvasLabel(mode: CarLifeResolutionMode): String = when (mode) {
        CarLifeResolutionMode.AUTO -> "自动（推荐）"
        CarLifeResolutionMode.INSTRUMENT_PROPORTIONAL -> "原生 800×336"
        CarLifeResolutionMode.WIDE_960 -> "宽屏 960×400"
        CarLifeResolutionMode.WIDE_1024 -> "宽屏 1024×430"
        CarLifeResolutionMode.SD_480 -> "兼容 848×480"
        else -> mode.title
    }

    private enum class GuideStep { INTRO, PREPARE, CONNECT }

    @Composable
    private fun NiuRoot() {
        var splash by remember { mutableStateOf(true) }
        var credits by remember { mutableStateOf(false) }
        var feedback by remember { mutableStateOf(false) }
        var control by remember { mutableStateOf(false) }
        val service = projection
        val state = service?.state?.collectAsState()?.value ?: ProjectionState()
        val scan = service?.niuBleScanner?.state?.collectAsState()?.value ?: NiuBleLink.ScanState()
        var showEndConfirmation by remember(service, state.outputRunning) { mutableStateOf(false) }
        val wifiOk = remember(guideRefresh) { wifiEnabled() }
        val bluetoothOk = remember(guideRefresh) { bluetoothEnabled() }
        val permissionOk = remember(guideRefresh) { NiuBleLink.hasPermissions(this, scan = true) }
        val dashboard = resolveNiuDashboardStatus(state, wifiOk, bluetoothOk, scan)
        // Check for updates on every app launch (once per process) and prompt if newer.
        LaunchedEffect(Unit) {
            if (!autoUpdateChecked) {
                autoUpdateChecked = true
                NiuUpdates.check().onSuccess { info ->
                    if (info != null) updatePrompt = NiuUpdates.toUpdate(info)
                }
            }
        }
        updatePrompt?.let { update ->
            AlertDialog(
                onDismissRequest = { updatePrompt = null },
                title = { Text("发现新版本 ${update.version}（${update.build}）") },
                text = { Text(update.notes.ifBlank { "是否下载并安装？" }) },
                confirmButton = {
                    TextButton(onClick = { updatePrompt = null; pendingUpdate = update }) { Text("立即更新") }
                },
                dismissButton = {
                    TextButton(onClick = { updatePrompt = null }) { Text("稍后") }
                },
            )
        }
        pendingUpdate?.let { update ->
            UpdateInstallDialog(update, update.build > BuildConfig.VERSION_CODE, resumed) {
                pendingUpdate = null
            }
        }
        DisposableEffect(Unit) {
            val radioChange = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { guideRefresh++ }
            }
            val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION).apply {
                addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(this@NiuMainActivity, radioChange, filter, ContextCompat.RECEIVER_EXPORTED)
            onDispose { unregisterReceiver(radioChange) }
        }
        LaunchedEffect(scan.completed, service) {
            if (state.niuBleDevice == null && !state.connecting && !state.exiting && !state.outputRunning) {
                scan.autoSelection()?.let { service?.selectNiuBleDevice(it) }
            }
        }
        LaunchedEffect(state.carLifeRunning) {
            if (!state.carLifeRunning) control = false
        }
        BackHandler(
            enabled = state.outputRunning && !control && !showGuide && !credits && !feedback && !splash,
        ) {
            showEndConfirmation = true
        }
        DisposableEffect(state.outputRunning) {
            if (state.outputRunning) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        LaunchedEffect(Unit) {
            delay(900)
            splash = false
        }
        if (permissionDenied && !permissionOk) {
            AlertDialog(
                onDismissRequest = { permissionDenied = false },
                title = { Text("需要附近设备权限") },
                text = { Text("投屏需要搜索蓝牙仪表并创建本地热点。请在应用权限中允许附近设备，旧版 Android 还需要位置权限。") },
                confirmButton = { TextButton(onClick = { permissionDenied = false; openAppSettings() }) { Text("打开设置") } },
                dismissButton = { TextButton(onClick = { permissionDenied = false }) { Text("暂不设置") } },
            )
        }
        if (showEndConfirmation && service != null && state.outputRunning) {
            AlertDialog(
                onDismissRequest = { showEndConfirmation = false },
                title = { Text("结束这次投屏？") },
                text = { Text("仪表将切回本地界面，通常需要约 15 秒。请保持通电，等待仪表确认退出。") },
                confirmButton = {
                    TextButton(onClick = {
                        showEndConfirmation = false
                        control = false
                        service.stopInstrument()
                    }) { Text("结束投屏", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { showEndConfirmation = false }) { Text("继续投屏") } },
            )
        }
        when {
            splash -> SplashScreen()
            credits -> CreditsScreen(onBack = { credits = false })
            feedback -> FeedbackScreen(onBack = { feedback = false })
            control && service != null && state.carLifeRunning -> NiuControl(
                service = service,
                state = state,
                host = preferredHost,
                onOpenHost = { preferredHost?.launch(this@NiuMainActivity, service::record) },
                onStandby = {
                    service.stopCarLife()
                    control = false
                },
                onEnd = { showEndConfirmation = true },
                onBack = { control = false },
            )
            !onboardingDone || showGuide -> key(showGuide) {
                OnboardingWizard(
                    service = service,
                    state = state,
                    scan = scan,
                    dashboard = dashboard,
                    wifiOk = wifiOk,
                    bluetoothOk = bluetoothOk,
                    permissionOk = permissionOk,
                    startStep = guideStartStep,
                    onDone = ::markOnboardingDone,
                    onFeedback = { feedback = true },
                    onEnd = { showEndConfirmation = true },
                )
            }
            else -> NiuHome(
                service = service,
                state = state,
                scan = scan,
                status = dashboard,
                onEnd = { showEndConfirmation = true },
                onGuide = { showGuide = true },
                onFeedback = { feedback = true },
                onCredits = { credits = true },
                onControl = { control = true },
            )
        }
    }

    private fun Modifier.page() = safeDrawingPadding().wrapContentWidth().widthIn(max = 600.dp)
        .fillMaxWidth()

    @Composable
    private fun NiuLogo(size: Int = 96) {
        Image(
            painter = painterResource(R.drawable.niu_logo),
            contentDescription = null,
            modifier = Modifier.size(size.dp).clip(RoundedCornerShape((size / 4).dp)),
        )
    }

    @Composable
    private fun NiuModelPicker(
        state: ProjectionState,
        service: ProjectionService?,
        onPick: (InstrumentModel) -> Unit,
    ) {
        var expanded by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Column {
                    Text("车型：${state.niuSelectedVehicle?.displayName ?: state.model.title}")
                    state.niuSelectedVehicle?.nickname?.takeIf { it.isNotBlank() }?.let {
                        Text("昵称：$it", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("更换 ▼")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (state.niuVehicles.isNotEmpty()) {
                    state.niuVehicles.forEach { option ->
                        DropdownMenuItem(
                            enabled = option.supported,
                            leadingIcon = { NiuVehicleThumbnail(option.imageUrl) },
                            text = {
                                Column {
                                    Text(option.displayName, fontWeight = FontWeight.SemiBold)
                                    Text("${option.nickname.ifBlank { "未命名" }} · ${option.statusLabel} · ${option.shortSn}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            },
                            onClick = {
                                service?.selectNiuVehicle(option)
                                onPick(option.model ?: state.model)
                                expanded = false
                            },
                        )
                    }
                } else if (state.niuLoggedIn) {
                    DropdownMenuItem(
                        text = { Text(if (state.niuCloudBusy) "正在读取账号车辆…" else "还没读到账号车辆") },
                        onClick = { service?.refreshNiuVehicles(true); expanded = false },
                        enabled = !state.niuCloudBusy,
                    )
                } else {
                    listOf(
                        InstrumentModel.NIU_FXPRO,
                        InstrumentModel.NIU_NX_PRO_2025,
                        InstrumentModel.NIU_NXT_ULTRA_2025,
                    ).forEach { model ->
                        DropdownMenuItem(
                            text = { Text("${model.title}（登录后自动匹配）") },
                            onClick = { onPick(model); expanded = false },
                        )
                    }
                }
                DropdownMenuItem(
                    text = { Text("刷新账号车辆") },
                    onClick = { service?.refreshNiuVehicles(true); expanded = false },
                    enabled = state.niuLoggedIn && !state.niuCloudBusy,
                )
            }
        }
        if (state.niuVehicleStatus.isNotBlank()) {
            Text(state.niuVehicleStatus,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.niuVehicles.any { it.supported }) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.error)
        }
    }

    @Composable
    private fun NiuVehicleThumbnail(url: String?, size: Int = 48) {
        var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(url) {
            bitmap = if (url.isNullOrBlank()) {
                null
            } else {
                withContext(Dispatchers.IO) {
                    runCatching {
                        URL(url).openStream().use { BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                }
            }
        }
        Surface(
            modifier = Modifier.size(size.dp).clip(RoundedCornerShape(10.dp)),
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            val image = bitmap
            if (image != null) {
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = "车辆照片",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("NIU", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Composable
    private fun NiuSelectedVehicleCard(vehicle: NiuVehicleOption) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
        ) {
            Row(
                Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NiuVehicleThumbnail(vehicle.imageUrl, 64)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(vehicle.displayName, style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold)
                    if (vehicle.nickname.isNotBlank()) {
                        Text("昵称：${vehicle.nickname}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(vehicle.statusLabel, style = MaterialTheme.typography.labelMedium,
                        color = if (vehicle.supported) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    @Composable
    private fun SplashScreen() {
        Surface(Modifier.fillMaxSize(), color = NiuColors.Ink) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                NiuLogo(112)
                Spacer(Modifier.height(24.dp))
                Text("CarWithin X NIU", color = NiuColors.HeroText,
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text("再开发 @wilsonpansys", color = NiuColors.HeroMuted,
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(16.dp))
                Text("Powered by CarWithin · xmz28", color = NiuColors.HeroMuted,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }

    @Composable
    private fun OnboardingWizard(
        service: ProjectionService?,
        state: ProjectionState,
        scan: NiuBleLink.ScanState,
        dashboard: NiuDashboardStatus,
        wifiOk: Boolean,
        bluetoothOk: Boolean,
        permissionOk: Boolean,
        startStep: Int?,
        onDone: () -> Unit,
        onFeedback: () -> Unit,
        onEnd: () -> Unit,
    ) {
        var step by rememberSaveable {
            mutableStateOf(GuideStep.entries.getOrElse(startStep ?: 0) { GuideStep.INTRO })
        }
        var iphoneNotice by remember { mutableStateOf(false) }
        var showAccountSetup by remember { mutableStateOf(false) }
        val busy = state.outputRunning || state.connecting || state.exiting
        fun previous() {
            if (step == GuideStep.INTRO || busy) onDone()
            else step = GuideStep.entries[step.ordinal - 1]
        }
        BackHandler(enabled = !onboardingDone || showGuide) { previous() }
        LaunchedEffect(step, permissionOk, service, wifiOk, bluetoothOk) {
            if (step == GuideStep.CONNECT && permissionOk && wifiOk && bluetoothOk && !busy &&
                state.niuBleDevice == null && !scan.scanning && scan.status.isBlank()
            ) {
                service?.scanNiuBle()
            }
        }
        LaunchedEffect(step, state.outputRunning, state.niuReady, state.exiting) {
            if (step == GuideStep.CONNECT && state.outputRunning && state.niuReady && !state.exiting) {
                delay(400)
                onDone()
            }
        }

        if (iphoneNotice) {
            AlertDialog(
                onDismissRequest = { iphoneNotice = false },
                title = { Text("iPhone 不支持这个 App") },
                text = { Text("CarPlay 需要 iOS 端 CarWithin/CarLink。这个 Android App 只能接收 CarWith / CarLife。请把 iOS 版发给使用 iPhone 的车友。") },
                confirmButton = { TextButton(onClick = { iphoneNotice = false }) { Text("知道了") } },
            )
        }

        val scroll = rememberScrollState()
        LaunchedEffect(step) { scroll.scrollTo(0) }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.page().verticalScroll(scroll)
                .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (step != GuideStep.INTRO) {
                        IconButton(onClick = ::previous) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回上一步")
                        }
                    }
                    Text("连接向导  ·  ${step.ordinal + 1} / 3", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDone) { Text(if (onboardingDone || busy) "回到首页" else "跳过") }
                }
                when (step) {
                    GuideStep.INTRO -> {
                        NiuStatusCard(NiuDashboardStatus(NiuDashboardPhase.NEEDS_DEVICE,
                            "连接小牛仪表", "连接后先显示待机画面，启动 CarLife 后画面会自动替换。"), state)

                        // Step A: prominent account login. Most real scooters need the
                        // cloud-fetched BLE key; the built-in key only works on a few
                        // early-firmware units, so this must not be hidden.
                        if (!state.niuLoggedIn) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("第 1 步：登录小牛账号（大多数车必须）",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer)
                                    Text("用于读取你车辆的蓝牙密钥。不登录只能用内置密钥，只有少数老固件能连上——换车或用别人的车几乎都要登录。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer)
                                    NiuLoginSection(
                                        state = state,
                                        onPasswordLogin = { a, p -> service?.loginNiuCloud(a, p) },
                                        onLogout = { service?.logoutNiuCloud() },
                                    )
                                }
                            }
                        } else {
                            Text("✓ 已登录小牛账号：${state.niuAccount}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary)
                        }

                        Text("第 2 步：选择你的车型", style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold)
                        NiuModelPicker(state, service) { service?.selectModel(it) }
                        Text("登录后这里只显示你账号名下的车；蓝牙图片车型会标红并禁止连接。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)

                        Text("开始前准备", style = MaterialTheme.typography.titleMedium)
                        Text("请先停车，给仪表通电。打开手机 Wi-Fi 和蓝牙，并断开小牛 App 或其他手机的 NIU Link 连接。",
                            style = MaterialTheme.typography.bodyMedium)
                        Text("测试投屏不用安装其他 App。导航需要小米 CarWith 或百度 CarLife+，连上后在手机上操作（车机不能触摸）。",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = { step = GuideStep.PREPARE },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) {
                            Text("开始设置")
                        }
                        TextButton(onClick = { iphoneNotice = true },
                            modifier = Modifier.fillMaxWidth()) {
                            Text("iPhone 与 CarPlay 说明")
                        }
                    }

                    GuideStep.PREPARE -> {
                        Text("检查连接条件", style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.SemiBold)
                        GuideCheckRow("手机 Wi-Fi", wifiOk, "去开启", ::openWifiSettings)
                        GuideCheckRow("手机蓝牙", bluetoothOk, "去开启", ::openBluetoothSettings)
                        GuideCheckRow("附近设备权限", permissionOk, "允许") {
                            requestBle { guideRefresh++ }
                        }
                        Text("把仪表通电，放在手机 1 米内。（App 无法自动确认这一步；连不上时下面会提示怎么排查。）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(
                            onClick = { step = GuideStep.CONNECT },
                            enabled = wifiOk && bluetoothOk && permissionOk,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) { Text(if (state.niuBleDevice == null) "下一步：搜索仪表" else "下一步：连接仪表") }
                        if (!permissionOk) {
                            Text("投屏需要附近设备权限。若已拒绝多次，请到系统设置允许权限。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    GuideStep.CONNECT -> {
                        NiuStatusCard(dashboard, state, scan.scanning)
                        Text("连上后会自动进入 CarLife；若没自动跳，请在手机上打开 CarLife/CarWith 并连接——车机不能触摸，所有操作都在手机上点。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!state.niuLoggedIn) {
                            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("还没登录小牛账号：大多数车会连接失败",
                                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onErrorContainer)
                                    Text("在下方「小牛账号与蓝牙密钥」登录即可，连接时自动获取密钥。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer)
                                }
                            }
                        }
                        when {
                            state.exiting || state.connecting || state.outputRunning && !state.niuReady -> {
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    Text(if (state.exiting) "正在等待仪表确认退出，请保持仪表通电。"
                                        else if (state.outputRunning) "等待仪表响应并发送首帧画面…"
                                        else "正在配置仪表并连接热点…",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                if (state.outputRunning && !state.exiting) {
                                    OutlinedButton(
                                        onClick = onEnd,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                        shape = RoundedCornerShape(12.dp),
                                    ) { Text("结束投屏…") }
                                }
                            }
                            dashboard.phase == NiuDashboardPhase.CONNECTION_LOST -> {
                                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("连不上？按顺序检查这 3 件事：",
                                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                                        Text("1. 关掉小牛 App，并断开其它手机的「NIU Link」蓝牙", style = MaterialTheme.typography.bodySmall)
                                        Text("2. 给仪表断电重启，等仪表屏幕亮起（约 10 秒）", style = MaterialTheme.typography.bodySmall)
                                        Text("3. 确认手机蓝牙 + WiFi 已开、仪表在手机 1 米内", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                if (state.niuBleDevice != null) {
                                    Button(onClick = ::startHold,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                        shape = RoundedCornerShape(16.dp)) { Text("重新连接仪表") }
                                    TextButton(onClick = ::changeInstrument, modifier = Modifier.fillMaxWidth()) {
                                        Text("搜索其他仪表")
                                    }
                                } else {
                                    Button(onClick = ::scanNiuBle,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                        shape = RoundedCornerShape(16.dp)) { Text("重新搜索仪表") }
                                }
                                TextButton(onClick = onFeedback, modifier = Modifier.fillMaxWidth()) {
                                    Text("导出诊断日志")
                                }
                            }
                            else -> {
                                if (dashboard.phase == NiuDashboardPhase.WIFI_REQUIRED) {
                                    Button(onClick = ::openWifiSettings,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                        shape = RoundedCornerShape(16.dp)) { Text("开启手机 Wi-Fi") }
                                } else if (dashboard.phase == NiuDashboardPhase.BLUETOOTH_REQUIRED) {
                                    Button(onClick = ::openBluetoothSettings,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                        shape = RoundedCornerShape(16.dp)) { Text("开启手机蓝牙") }
                                } else if (!permissionOk) {
                                    Button(onClick = { requestBle { guideRefresh++ } },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                        shape = RoundedCornerShape(16.dp)) { Text("允许附近设备权限") }
                                } else {
                                    if (state.niuBleDevice != null) {
                                        NiuInfoCard(
                                            title = "已选仪表",
                                            detail = "${state.niuBleDevice.name} · ${state.niuBleDevice.address}",
                                            actionLabel = "更换仪表",
                                            onAction = ::changeInstrument,
                                        )
                                    } else if (scan.devices.isNotEmpty()) {
                                        NiuDevicePicker(scan.devices, null, gattConnectedAddresses()) {
                                            service?.selectNiuBleDevice(it)
                                        }
                                    }
                                    when {
                                        state.niuBleDevice != null -> Button(
                                            onClick = ::startHold,
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                            shape = RoundedCornerShape(16.dp)) { Text("连接并显示待机画面") }
                                        scan.scanning -> Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                            Text("搜索完成后会自动连接唯一匹配项；发现多台时请手动选择。",
                                                style = MaterialTheme.typography.bodySmall)
                                        }
                                        else -> Button(
                                            onClick = ::scanNiuBle,
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                            shape = RoundedCornerShape(16.dp)) { Text("搜索附近仪表") }
                                    }
                                    if (scan.completed && scan.devices.isEmpty()) {
                                        Text("请确认仪表通电、靠近手机，并断开小牛 App 或其他手机的蓝牙。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        if (state.niuLoggedIn) {
                            TextButton(onClick = { showAccountSetup = !showAccountSetup },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text(if (showAccountSetup) "收起小牛账号设置" else "小牛账号设置")
                            }
                        }
                        if (showAccountSetup || !state.niuLoggedIn) {
                            NiuLoginSection(
                                state = state,
                                onPasswordLogin = { account, password -> service?.loginNiuCloud(account, password) },
                                onLogout = { service?.logoutNiuCloud() },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun GuideCheckRow(
        title: String,
        ok: Boolean,
        action: String,
        onAction: () -> Unit,
    ) {
        Surface(color = if (ok) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (ok) "✓" else "○", fontWeight = FontWeight.SemiBold,
                    color = if (ok) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = onAction, enabled = !ok) { Text(if (ok) "已完成" else action) }
            }
        }
    }

    @Composable
    private fun NiuHome(
        service: ProjectionService?,
        state: ProjectionState,
        scan: NiuBleLink.ScanState,
        status: NiuDashboardStatus,
        onEnd: () -> Unit,
        onGuide: () -> Unit,
        onFeedback: () -> Unit,
        onCredits: () -> Unit,
        onControl: () -> Unit,
    ) {
        var advanced by remember { mutableStateOf(false) }
        var updateChecking by remember { mutableStateOf(false) }
        var updateMsg by remember { mutableStateOf("") }
        val updateScope = rememberCoroutineScope()
        var hostMenu by remember { mutableStateOf(false) }
        var canvasMenu by remember { mutableStateOf(false) }
        val occupied = if (guideRefresh >= 0) gattConnectedAddresses() else emptySet()
        val canChangeConnection = service != null && !state.connecting &&
            !state.outputRunning && !state.exiting

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.page().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NiuLogo(48)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("CarWithin X NIU", style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold)
                        Text("仪表投屏 · ${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = onGuide) { Text("使用说明") }
                }

                if (!state.outputRunning && !state.connecting && !state.exiting) {
                    NiuModelPicker(state, service) { service?.selectModel(it) }
                    state.niuSelectedVehicle?.let { NiuSelectedVehicleCard(it) }
                    state.niuSelectedVehicle?.takeIf { !it.supported }?.let { vehicle ->
                        Surface(color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(NiuVehiclePolicy.preflightMessage(vehicle).orEmpty(),
                                Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }
                }

                NiuStatusCard(status, state, scan.scanning)
                if (canChangeConnection && state.niuBleDevice == null && scan.devices.isNotEmpty()) {
                    NiuDevicePicker(scan.devices, null, occupied) {
                        service?.selectNiuBleDevice(it)
                    }
                }

                when {
                    state.exiting -> {
                        Button(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text("正在退出，请稍候…")
                        }
                    }
                    state.connecting -> {
                        Button(onClick = {}, enabled = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text("正在连接仪表…")
                        }
                    }
                    state.outputRunning && !state.niuReady -> {
                        Button(onClick = {}, enabled = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text("正在准备画面…")
                        }
                        TextButton(onClick = onEnd, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("结束投屏", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    state.outputRunning && state.carLifeRunning -> {
                        if (!state.pictureReady && preferredHost != null) {
                            Button(onClick = { preferredHost?.launch(this@NiuMainActivity) { service?.record(it) } },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                shape = RoundedCornerShape(16.dp)) { Text("重开 ${preferredHost?.title ?: "CarWith"}") }
                        } else {
                            Button(onClick = onControl,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                shape = RoundedCornerShape(16.dp)) { Text("打开手机触控画面") }
                        }
                        TextButton(onClick = onEnd, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("结束投屏", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    state.outputRunning -> {
                        if (preferredHost != null) Button(onClick = ::startCarLife,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) {
                            Icon(ImageVector.vectorResource(R.drawable.ic_output_screen), null)
                            Spacer(Modifier.width(8.dp))
                            Text("启动 ${preferredHost?.title} · 替换画面")
                        } else Button(onClick = { advanced = true; hostMenu = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) { Text("选择 CarWith / CarLife+") }
                        TextButton(onClick = onEnd, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("结束投屏", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    state.model.usesDashboardInstrumentWifi -> {
                        Button(onClick = ::startHold,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) {
                            Icon(Icons.Outlined.PlayArrow, null)
                            Spacer(Modifier.width(8.dp))
                            Text("连接仪表（自动连车机热点）")
                        }
                        Text("App 会用你的小牛账号读出该车热点密码，自动连 DIRECT-NIU-xxxx；系统若弹「连接」确认即可。仅 U3 Pro 走这条，其余车型不变。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    status.phase == NiuDashboardPhase.WIFI_REQUIRED -> {
                        Button(
                            onClick = ::openWifiSettings,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) { Text("开启手机 Wi-Fi") }
                    }
                    status.phase == NiuDashboardPhase.BLUETOOTH_REQUIRED -> {
                        Button(onClick = ::openBluetoothSettings,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) { Text("开启手机蓝牙") }
                    }
                    !NiuBleLink.hasPermissions(this@NiuMainActivity, scan = true) -> {
                        Button(onClick = { requestBle { service?.scanNiuBle() } },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp)) { Text("允许附近设备权限") }
                    }
                    status.phase == NiuDashboardPhase.CONNECTION_LOST -> {
                        Button(
                            onClick = if (state.niuBleDevice != null) ::startHold else ::scanNiuBle,
                            enabled = state.niuBleDevice != null || !scan.scanning,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) { Text(if (state.niuBleDevice == null) "重新搜索仪表" else "重新连接仪表") }
                    }
                    scan.scanning -> {
                        Button(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("正在搜索仪表…")
                        }
                    }
                    state.niuBleDevice == null -> {
                        if (scan.devices.isEmpty()) Button(
                            onClick = ::scanNiuBle,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Icon(Icons.Outlined.Search, null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (scan.completed) "重新搜索仪表" else "搜索附近仪表")
                        } else Text(
                            "请选择列表中匹配的 NIU Link。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        Button(
                            onClick = ::startHold,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Icon(Icons.Outlined.PlayArrow, null)
                            Spacer(Modifier.width(8.dp))
                            Text("连接仪表并显示占位画面")
                        }
                    }
                }

                if (canChangeConnection) {
                    if (state.niuBleDevice != null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Row(
                                Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Outlined.CheckCircle, null,
                                    tint = MaterialTheme.colorScheme.secondary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("当前仪表", style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(state.niuBleDevice.name, style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold)
                                }
                                TextButton(onClick = ::changeInstrument) { Text("更换") }
                            }
                        }
                    }
                    if (state.niuBleDevice == null && !scan.scanning && scan.devices.isEmpty()) {
                        Text("仪表需通电并靠近手机。搜索会在 15 秒后自动停止。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                if (status.phase == NiuDashboardPhase.CONNECTION_LOST) {
                    TextButton(onClick = onFeedback, modifier = Modifier.fillMaxWidth()) {
                        Text("导出诊断日志")
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("更多设置", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { advanced = !advanced }) {
                        Icon(Icons.Outlined.Settings, null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (advanced) "收起" else "设置与帮助")
                    }
                }

                if (advanced) {
                    GroupCard("CarLife 画面与声音") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { hostMenu = true },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                shape = RoundedCornerShape(12.dp),
                            ) { Text(preferredHost?.title ?: "尚未安装") }
                            OutlinedButton(
                                onClick = { canvasMenu = true },
                                enabled = service != null && !state.outputRunning && !state.connecting,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                shape = RoundedCornerShape(12.dp),
                            ) { Text(canvasLabel(state.resolutionMode)) }
                        }
                        DropdownMenu(hostMenu, { hostMenu = false }) {
                            installedHosts.forEach { host ->
                                DropdownMenuItem(text = { Text(host.title) }, onClick = {
                                    preferredHost = host
                                    hostMenu = false
                                })
                            }
                            if (installedHosts.isEmpty()) {
                                DropdownMenuItem(text = { Text("安装 CarWith / CarLife+") }, onClick = {
                                    hostMenu = false
                                    openCarWithStore()
                                })
                            }
                        }
                        DropdownMenu(canvasMenu, { canvasMenu = false }) {
                            listOf(
                                CarLifeResolutionMode.AUTO,
                                CarLifeResolutionMode.INSTRUMENT_PROPORTIONAL,
                                CarLifeResolutionMode.WIDE_960,
                                CarLifeResolutionMode.WIDE_1024,
                                CarLifeResolutionMode.SD_480,
                            ).forEach { mode ->
                                DropdownMenuItem(text = { Text(canvasLabel(mode)) }, onClick = {
                                    service?.selectResolutionMode(mode)
                                    canvasMenu = false
                                })
                            }
                        }
                        Text("推荐“自动”：优先原生 800×336，CarWith 不接受时依次回退。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (state.model in NiuVehiclePolicy.supportedModels) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = { service?.setNiuQualityTier(NiuQualityTier.LOW) },
                                    enabled = state.niuQualityTier != NiuQualityTier.LOW,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("15/1") }
                                OutlinedButton(
                                    onClick = { service?.setNiuQualityTier(NiuQualityTier.BALANCED) },
                                    enabled = state.niuQualityTier != NiuQualityTier.BALANCED,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("30/4") }
                                OutlinedButton(
                                    onClick = { service?.setNiuQualityTier(NiuQualityTier.HIGH) },
                                    enabled = state.niuQualityTier != NiuQualityTier.HIGH,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("60/6") }
                            }
                            Text("三档：15fps/1Mbps、30fps/4Mbps、60fps/6Mbps；先试 30/4，稳定再切 60/6，弱网回 15/1。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(
                            onClick = { service?.setCarLifeMediaAudio(!state.carLifeMediaAudio) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("CarLife 媒体声音：${if (state.carLifeMediaAudio) "开" else "关"}")
                        }
                        Text("关闭只停媒体声音；导航提示仍保留。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(
                            onClick = { service?.setCarLifeSpeakerOutput(!state.carLifeSpeakerOutput) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("声音输出：${if (state.carLifeSpeakerOutput) "手机外放" else "跟随蓝牙/系统"}")
                        }
                        Text("连了仪表蓝牙但没声音时选“手机外放”；用真蓝牙耳机想走耳机就选“跟随蓝牙”。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(
                            onClick = { service?.restartCarLifeAudio() },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("重连音频（没声音时点一下）") }
                        Text("等于把“媒体声音”关一下再开，按当前输出重建音轨。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(
                            onClick = { service?.setAutoEnterCarLife(!state.autoEnterCarLife) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("连上后自动进 CarLife：${if (state.autoEnterCarLife) "开" else "关"}") }
                        Text("开：连上仪表后自动打开 CarLife，画面一到就替换占位，不用再点。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(
                            onClick = { service?.stopCarLife() },
                            enabled = service != null && state.carLifeRunning,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("回到占位画面（停止 CarLife，保留待机）") }
                        OutlinedButton(
                            onClick = { service?.setNiuVideoCrc(!state.niuVideoCrc) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("视频帧 CRC：${if (state.niuVideoCrc) "真校验" else "填 00"}") }
                        Text("默认“真校验”；个别固件不校验，可切“填 00”兼容（实验）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (state.model == InstrumentModel.NIU_CUSTOM) {
                            var cw by remember { mutableStateOf(state.customWidth.toString()) }
                            var ch by remember { mutableStateOf(state.customHeight.toString()) }
                            var cf by remember { mutableStateOf(state.customFps.toString()) }
                            var cb by remember { mutableStateOf((state.customBitrate / 1000).toString()) }
                            Text("自定义车型参数（宽 × 高 / 帧率 / 码率 kbps）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(value = cw, onValueChange = { cw = it }, singleLine = true,
                                    label = { Text("宽") }, modifier = Modifier.weight(1f))
                                OutlinedTextField(value = ch, onValueChange = { ch = it }, singleLine = true,
                                    label = { Text("高") }, modifier = Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(value = cf, onValueChange = { cf = it }, singleLine = true,
                                    label = { Text("帧率") }, modifier = Modifier.weight(1f))
                                OutlinedTextField(value = cb, onValueChange = { cb = it }, singleLine = true,
                                    label = { Text("码率 kbps") }, modifier = Modifier.weight(1f))
                            }
                            Button(
                                onClick = {
                                    service?.setNiuCustom(
                                        cw.toIntOrNull() ?: 800,
                                        ch.toIntOrNull() ?: 336,
                                        cf.toIntOrNull() ?: 30,
                                        (cb.toIntOrNull() ?: 2500) * 1000,
                                    )
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(12.dp),
                            ) { Text("应用自定义参数") }
                        }
                    }
                    GroupCard("版本更新") {
                        OutlinedButton(
                            onClick = {
                                if (!updateChecking) {
                                    updateChecking = true
                                    updateMsg = ""
                                    updateScope.launch {
                                        NiuUpdates.check()
                                            .onSuccess { info ->
                                                if (info == null) {
                                                    updateMsg = "已是最新版本（当前 ${BuildConfig.VERSION_NAME}）"
                                                } else {
                                                    updatePrompt = NiuUpdates.toUpdate(info)
                                                    updateMsg = "发现新版本 ${info.version}（${info.build}）"
                                                }
                                            }
                                            .onFailure { updateMsg = "检查更新失败：${it.message ?: "网络错误"}" }
                                        updateChecking = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text(if (updateChecking) "正在检查更新…" else "检查更新（当前 ${BuildConfig.VERSION_NAME}）") }
                        if (updateMsg.isNotBlank()) {
                            Text(updateMsg, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("更新服务：" + NiuUpdates.BASE,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    GroupCard("调试与诊断") {
                        OutlinedButton(
                            onClick = onFeedback,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("遇到问题 · 导出诊断日志") }
                        if (state.logs.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                state.logs.takeLast(8).reversed().forEach {
                                    Text(it, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        TextButton(onClick = onCredits, modifier = Modifier.fillMaxWidth()) {
                            Text("关于与贡献者")
                        }
                    }
                    Text("返回时会自动切回 CarWithin X NIU 界面。",
                        Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    @Composable
    private fun NiuStatusCard(
        status: NiuDashboardStatus,
        state: ProjectionState,
        scanning: Boolean = false,
    ) {
        val statusTone = when (status.phase) {
            NiuDashboardPhase.CONNECTION_LOST -> NiuColors.DarkError
            NiuDashboardPhase.CARLIFE_READY, NiuDashboardPhase.STANDBY, NiuDashboardPhase.TEST_PATTERN ->
                NiuColors.PositiveSignal
            else -> NiuColors.HeroSignal
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = NiuColors.Ink,
            shape = RoundedCornerShape(24.dp),
        ) {
            Column(
                Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.clip(RoundedCornerShape(8.dp))
                            .background(NiuColors.HeroPanel)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            when (status.phase) {
                                NiuDashboardPhase.CONNECTION_LOST -> "需要处理"
                                NiuDashboardPhase.EXITING -> "正在结束"
                                NiuDashboardPhase.CONNECTING, NiuDashboardPhase.STARTING_OUTPUT -> "正在连接"
                                NiuDashboardPhase.SCANNING -> "正在搜索"
                                NiuDashboardPhase.NO_RESULTS -> "未找到仪表"
                                NiuDashboardPhase.CHOOSE_DEVICE -> "选择仪表"
                                NiuDashboardPhase.BLUETOOTH_REQUIRED, NiuDashboardPhase.WIFI_REQUIRED -> "需要准备"
                                NiuDashboardPhase.CARLIFE_READY, NiuDashboardPhase.STANDBY,
                                NiuDashboardPhase.TEST_PATTERN -> "投屏已就绪"
                                NiuDashboardPhase.CARLIFE_WAITING -> "连接 CarLife"
                                NiuDashboardPhase.READY_TO_CONNECT -> "可以投屏"
                                NiuDashboardPhase.NEEDS_DEVICE -> "开始设置"
                            },
                            color = NiuColors.HeroBrandText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (status.phase == NiuDashboardPhase.CONNECTING ||
                        status.phase == NiuDashboardPhase.STARTING_OUTPUT ||
                        status.phase == NiuDashboardPhase.SCANNING || scanning
                    ) {
                        CircularProgressIndicator(
                            Modifier.size(20.dp),
                            color = NiuColors.HeroSignal,
                            strokeWidth = 2.dp,
                        )
                    }
                }
                Text(status.title, color = NiuColors.HeroText,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold, lineHeight = 28.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Text(status.detail, color = NiuColors.HeroSupport,
                    style = MaterialTheme.typography.bodyMedium, lineHeight = 24.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (state.carLifeRunning && state.pictureReady && state.canvasPath.isNotBlank()) {
                    Text(state.canvasPath, color = NiuColors.HeroMuted,
                        style = MaterialTheme.typography.labelSmall, lineHeight = 18.sp)
                }
                if (state.connecting && state.connection.isNotBlank() &&
                    status.detail != state.connection
                ) {
                    Text(state.connection, color = statusTone,
                        style = MaterialTheme.typography.labelMedium, lineHeight = 18.sp)
                }
            }
        }
    }

    @Composable
    private fun NiuDevicePicker(
        devices: List<NiuBleLink.Device>,
        selected: NiuBleLink.Device?,
        occupied: Set<String>,
        onSelect: (NiuBleLink.Device) -> Unit,
    ) {
        GroupCard("附近的 NIU Link") {
            devices.forEach { device ->
                val isSelected = device == selected
                val isBusy = device.address in occupied
                OutlinedButton(
                    onClick = { onSelect(device) },
                    enabled = !isBusy || isSelected,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start,
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(device.name, fontWeight = FontWeight.SemiBold)
                        Text(device.address, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(if (isSelected) "已选" else if (isBusy) "不可用" else "选择",
                        color = if (isBusy && !isSelected) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary)
                }
            }
            if (occupied.isNotEmpty()) {
                Text("若连接一直失败，请退出小牛 App 或断开另一台手机上的 NIU Link。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            Text("优先选择名称不带“+”的 NIU Link；带“+”的可能是其他模块。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable
    private fun NiuInfoCard(
        title: String,
        detail: String,
        actionLabel: String,
        onAction: () -> Unit,
        isWarning: Boolean = false,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = if (isWarning) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    color = if (isWarning) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onSurface)
                Text(detail, style = MaterialTheme.typography.bodySmall,
                    color = if (isWarning) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onAction, modifier = Modifier.align(Alignment.End)) { Text(actionLabel) }
            }
        }
    }

    @Composable
    private fun GroupCard(title: String, content: @Composable () -> Unit) {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold)
                content()
            }
        }
    }

    @Composable
    private fun CreditsScreen(onBack: () -> Unit) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.page().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NiuLogo(52)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("关于与贡献者", style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold)
                        Text("CarWithin X NIU · 全车型适配", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text("原项目", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Text("CarWithin · xmz28\nhttps://github.com/xmz28/CarWithin",
                    style = MaterialTheme.typography.bodyMedium)
                Text("本应用再开发", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Text("@wilsonpansys\nCarWithin X NIU：全车型适配、占位画面流程、画布冗余与安全退出。",
                    style = MaterialTheme.typography.bodyMedium)
                Text("实车验证与协议适配贡献者", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Text("感谢以下贡献者提供的车型适配、协议分析、实车验证与问题修复；没有他们的工作，通用车型模式不可能覆盖这么多仪表。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                appContributors.forEach { contributor ->
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            contributor.name + (contributor.github?.let { "  @$it" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(contributor.contribution,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                    Text("返回")
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    @Composable
    private fun FeedbackScreen(onBack: () -> Unit) {
        val state = projection?.state?.collectAsState()?.value ?: ProjectionState()
        var note by remember { mutableStateOf("") }
        var message by remember { mutableStateOf("") }
        val crash = CarWithinApplication.readCrash(this)
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.page().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("问题反馈与诊断", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
                Text("不用登录。App 只在本地生成文本和 .txt 文件，不会自动上传；你把它发给 @wilsonpansys 即可。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(3000) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    label = { Text("问题描述 / 复现步骤") },
                    placeholder = { Text("例如：CarWith 已出画，点停止后仪表卡在最后一帧；车型；操作顺序…") },
                )
                Text("反馈会自动包含：App 版本、手机型号、车型、连接/画布状态、最近 500 行日志、上次崩溃。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!crash.isNullOrBlank()) {
                    Text("检测到上次崩溃记录，导出时会一并包含。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = {
                        val report = DiagnosticsReport.build(this@NiuMainActivity, state,
                            preferredHost?.title, note)
                        runCatching { DiagnosticsReport.emailToAuthor(this@NiuMainActivity, report, note) }
                            .onSuccess { message = "已生成邮件（收件人 1650091698@qq.com），请在邮件里点发送" }
                            .onFailure { message = "打开邮件失败：${it.message}" }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("发到作者邮箱 · 1650091698@qq.com（附全部诊断）") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val report = DiagnosticsReport.build(this@NiuMainActivity, state,
                                preferredHost?.title, note)
                            runCatching { DiagnosticsReport.copy(this@NiuMainActivity, report) }
                                .onSuccess { message = "诊断信息已复制到剪贴板" }
                                .onFailure { message = "复制失败：${it.message}" }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("复制诊断信息") }
                    FilledTonalButton(
                        onClick = {
                            val report = DiagnosticsReport.build(this@NiuMainActivity, state,
                                preferredHost?.title, note)
                            val file = DiagnosticsReport.write(this@NiuMainActivity, report)
                            runCatching { DiagnosticsReport.share(this@NiuMainActivity, file) }
                                .onSuccess { message = "已生成诊断文件，请选择微信/邮件发送" }
                                .onFailure { message = "分享失败：${it.message}" }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("分享诊断文件") }
                }
                if (message.isNotBlank()) {
                    Text(message, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                Text("建议同时附上：仪表卡住/黑屏的照片或短视频、操作时间、是否 CarWith、是否刚升级。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("隐私提示：日志可能含本机/仪表 IP、蓝牙地址和 Wi-Fi 名称；发送前可自行删除敏感行。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                    Text("返回")
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun NiuLoginSection(
    state: ProjectionState,
    onPasswordLogin: (String, String) -> Unit,
    onLogout: () -> Unit,
) {
    if (state.niuLoggedIn) {
        Text("已登录小牛账号：${state.niuAccount}",
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        if (state.niuBoundCount > 0) {
            Text("该账号绑定 ${state.niuBoundCount} 台车 · 车型/投屏方式按账号自动过滤",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.niuVehicleLabel.isNotBlank()) {
            Text("当前匹配：${state.niuVehicleLabel}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary)
        }
        Text("连接时会自动按车辆从云端获取蓝牙密钥（可适配别人的车）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onLogout) { Text("退出登录") }
    } else {
        Text("登录小牛账号（自动获取该车蓝牙密钥）",
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        var account by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        OutlinedTextField(
            value = account,
            onValueChange = { account = it },
            singleLine = true,
            label = { Text("小牛账号（手机号/邮箱）") },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            singleLine = true,
            label = { Text("密码") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        Button(
            onClick = { onPasswordLogin(account, password) },
            enabled = !state.niuLoginBusy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = RoundedCornerShape(12.dp),
        ) { Text(if (state.niuLoginBusy) "登录中…" else "登录并自动识别车型") }
        Text("登录后只显示你账号名下的车，并自动判断 Wi-Fi/蓝牙投屏；蓝牙图片车型会直接禁用。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (state.niuLoginMsg.isNotBlank()) {
        Text(state.niuLoginMsg,
            style = MaterialTheme.typography.bodySmall,
            color = if (state.niuLoggedIn) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.error)
    }
}
