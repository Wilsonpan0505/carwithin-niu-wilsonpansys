package com.example.carwithin

/** How a bound NIU vehicle exposes navigation / picture projection. */
internal enum class NiuProjectionKind {
    PHONE_WIFI,
    WIFI_DIRECT,
    BLUETOOTH_IMAGE,
    BLUETOOTH_TEXT,
    UNKNOWN,
}

internal enum class NiuQualityTier(
    val fps: Int,
    val bitrate: Int,
    val title: String,
) {
    LOW(15, 1_000_000, "省流 15fps/1Mbps"),
    BALANCED(30, 4_000_000, "均衡 30fps/4Mbps"),
    HIGH(60, 6_000_000, "高清 60fps/6Mbps");

    companion object {
        fun fromStored(value: String?, legacyHighQuality: Boolean): NiuQualityTier =
            entries.firstOrNull { it.name == value }
                ?: if (legacyHighQuality) HIGH else LOW
    }
}

/**
 * One vehicle read from the rider's own NIU cloud account.  The SKU comes from
 * `v5/scooter/list` (`sku_name`); the capability flags and panel size come from
 * `v5/scooter/detail/{sn}`.
 */
internal data class NiuVehicleOption(
    val sn: String,
    val name: String,
    val sku: String,
    val panel: String?,
    val features: Map<String, Boolean>,
    val model: InstrumentModel?,
    val kind: NiuProjectionKind,
    val deviceVersion: String? = null,
    val imageUrl: String? = null,
) {
    val phoneHotspotAllowed: Boolean
        get() = kind == NiuProjectionKind.PHONE_WIFI

    /** U3 Pro 2026：P2P（手机去连仪表热点），走 App 内置的车机热点连接流程。 */
    val p2pDashboard: Boolean
        get() = kind == NiuProjectionKind.WIFI_DIRECT && model == InstrumentModel.NIU_U3_PRO_2026

    val supported: Boolean
        get() = phoneHotspotAllowed || p2pDashboard

    val displayName: String
        get() = sku.ifBlank { name }

    val nickname: String
        get() = name.takeIf { it.isNotBlank() && it != displayName }.orEmpty()

    val shortSn: String
        get() = if (sn.length > 4) "SN …${sn.takeLast(4)}" else "SN …"

    val statusLabel: String
        get() = when {
            phoneHotspotAllowed -> "手机 Wi-Fi · 可投屏（FX Pro 800×336）"
            p2pDashboard -> "仪表 Wi-Fi（P2P）· 可投屏（480×192）"
            kind == NiuProjectionKind.BLUETOOTH_IMAGE -> "蓝牙图片（PIC）· 该车型不可用"
            kind == NiuProjectionKind.BLUETOOTH_TEXT -> "Bluetooth 蓝牙导航 · 该车型不可用"
            kind == NiuProjectionKind.WIFI_DIRECT -> "Wi-Fi Direct（P2P）· 该车型不可用"
            else -> "未识别到 WiFi 投屏 · 该车型不可用"
        }
}

internal object NiuVehiclePolicy {
    val supportedModels = setOf(
        InstrumentModel.NIU_FXPRO,
        InstrumentModel.NIU_NX_PRO_2025,
        InstrumentModel.NIU_NXT_ULTRA_2025,
    )

    /**
     * The cloud reports e.g. `FX 顶配版 电光蓝`, `NX Pro 2025`, `小牛 NXT 大师 2025`.
     * Colour / trim suffixes are intentionally ignored after the model token.
     */
    fun modelForSku(raw: String?): InstrumentModel? {
        val sku = raw.orEmpty()
            .uppercase()
            .replace(Regex("[\\s_-]+"), "")
            .removePrefix("小牛")
        if (sku.isEmpty()) return null
        return when {
            sku.matches(Regex("FX(?:2025款?)?(?:顶配版|PRO)(?:2025款?)?(?:5寸|5英寸|5寸屏)?(?![A-Z0-9]).*")) ->
                InstrumentModel.NIU_FXPRO
            sku.matches(Regex("NX(?:2025款?)?PRO(?:2025款?)?(?:5寸|5英寸|5寸屏)?(?![A-Z0-9]).*")) ->
                InstrumentModel.NIU_NX_PRO_2025
            sku.matches(Regex("NXT(?:2025款?)?(?:ULTRA|大师版?)(?:2025款?)?(?:5寸|5英寸|5寸屏)?(?![A-Z0-9]).*")) ->
                InstrumentModel.NIU_NXT_ULTRA_2025
            // FXT Ultra 与 FX Pro 共用 800×336 手机热点方案；本版先用 FX Pro 参数。
            sku.matches(Regex("FXT(?:2025款?)?ULTRA(?:2025款?)?(?:5寸|5英寸|5寸屏)?(?![A-Z0-9]).*")) ->
                InstrumentModel.NIU_FXPRO
            sku.matches(Regex("U3(?:2026款?)?PRO(?:2026款?)?(?:4\\.3寸|4.3英寸)?(?![A-Z0-9]).*")) ->
                InstrumentModel.NIU_U3_PRO_2026
            else -> null
        }
    }

    fun classify(features: Map<String, Boolean>): NiuProjectionKind {
        val wifi = features["wifi_navigation"] == true
        val p2p = features["p2p_navigation"] == true
        val bluetoothImage = features["bluetooth_pic_navigation"] == true
        val bluetoothText = features["bluetooth_navigation"] == true
        return when {
            // 1) P2P（手机连仪表热点）最优先，绝不按 FX Pro 手机热点流程处理。
            p2p -> NiuProjectionKind.WIFI_DIRECT
            // 2) wifi=true 且非 P2P → FX Pro 同款手机热点流程。
            wifi -> NiuProjectionKind.PHONE_WIFI
            // 3) P2P、wifi 都为 false 的蓝牙方式 → 不支持。
            bluetoothImage -> NiuProjectionKind.BLUETOOTH_IMAGE
            bluetoothText -> NiuProjectionKind.BLUETOOTH_TEXT
            else -> NiuProjectionKind.UNKNOWN
        }
    }

    /** 2025 Pro panels report 800×480 even though the shared output preset is 800×336. */
    fun panelMatches(model: InstrumentModel?, panel: String?): Boolean {
        if (panel.isNullOrBlank()) return true
        val normalized = panel.replace("x", "×").replace(" ", "")
        return when (model) {
            InstrumentModel.NIU_FXPRO,
            InstrumentModel.NIU_NX_PRO_2025,
            InstrumentModel.NIU_NXT_ULTRA_2025 -> normalized in setOf("800×480", "800×336")
            InstrumentModel.NIU_U3_PRO_2026 -> normalized == "480×192"
            else -> true
        }
    }

    fun preflightMessage(option: NiuVehicleOption?): String? {
        if (option == null) return null
        if (option.supported) return null
        return when {
            option.kind == NiuProjectionKind.BLUETOOTH_IMAGE ->
                "该车型不可用于此软件（检测到蓝牙图片 PIC）。"
            option.kind == NiuProjectionKind.BLUETOOTH_TEXT ->
                "该车型不可用于此软件（检测到 Bluetooth 蓝牙导航）。"
            option.kind == NiuProjectionKind.WIFI_DIRECT ->
                "该车型不可用于此软件（P2P 直连，目前仅支持 U3 Pro 的仪表热点方式）。"
            else -> "该车型不可用于此软件（未识别到 wifi_navigation=true）。"
        }
    }
}
