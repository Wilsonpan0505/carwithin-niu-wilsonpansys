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
        get() = model != null && kind == NiuProjectionKind.PHONE_WIFI

    val supported: Boolean
        get() = phoneHotspotAllowed && model in NiuVehiclePolicy.supportedModels

    val displayName: String
        get() = sku.ifBlank { name }

    val nickname: String
        get() = name.takeIf { it.isNotBlank() && it != displayName }.orEmpty()

    val shortSn: String
        get() = if (sn.length > 4) "SN …${sn.takeLast(4)}" else "SN …"

    val statusLabel: String
        get() = when {
            supported -> "手机 Wi-Fi · 可投屏"
            model == null && kind == NiuProjectionKind.PHONE_WIFI ->
                "Wi-Fi 车型，未匹配到本版预设"
            model != null && kind == NiuProjectionKind.PHONE_WIFI ->
                "已识别 ${model.title}，本版暂未开放自动匹配"
            kind == NiuProjectionKind.BLUETOOTH_IMAGE -> "仅蓝牙图片投屏 · 不支持"
            kind == NiuProjectionKind.BLUETOOTH_TEXT -> "仅蓝牙导航提示 · 不支持"
            kind == NiuProjectionKind.WIFI_DIRECT -> "Wi-Fi 直连 · 本版未适配"
            else -> "投屏方式未知 · 已禁止"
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
            wifi -> NiuProjectionKind.PHONE_WIFI
            p2p -> NiuProjectionKind.WIFI_DIRECT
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
                "该车型只支持蓝牙图片投屏，本 App 不能使用蓝牙投屏，已停止。"
            option.kind == NiuProjectionKind.BLUETOOTH_TEXT ->
                "该车型只支持蓝牙导航提示（不是 Wi-Fi 投屏），已停止。"
            option.kind == NiuProjectionKind.WIFI_DIRECT ->
                "该车型是 Wi-Fi 直连车型，本版尚未适配这种连接方式。"
            option.model == null && option.kind == NiuProjectionKind.PHONE_WIFI ->
                "这辆车是 Wi-Fi 车型，但没匹配到本版的仪表预设，请把诊断日志发给我。"
            option.model != null && option.kind == NiuProjectionKind.PHONE_WIFI ->
                "已识别 ${option.model.title}，但本版暂未开放这种车型的自动匹配。"
            else -> "云端没有返回明确的 Wi-Fi 投屏能力，按安全策略禁止连接。"
        }
    }
}
