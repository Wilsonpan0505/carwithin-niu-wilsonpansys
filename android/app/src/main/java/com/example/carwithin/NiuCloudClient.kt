package com.example.carwithin

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Minimal NIU cloud client, reverse-engineered from com.niu.cloud 5.20.8.
 *
 *   Login:      POST https://account.niu.com/v3/api/oauth2/token
 *               form: account, password=md5hex(password), grant_type=password,
 *                     app_id=niu_ktdrr960, scope=base  -> token.access_token
 *
 *   Ble secret: GET  https://app-api.niu.com/v5/device/bluetooth_secret?mac=<MAC>
 *               header: token: <access_token>, X-No-Encrypt: 1
 *               -> { bleMac, blePassword, bleAes, bleSign, bleName }
 *
 * `blePassword` is the 16-byte AES key used by the v34 (013401) BLE handshake;
 * newer firmware vehicles may instead expect `bleAes`, so we expose both as
 * candidate keys and let the BLE link try them in order.
 */
internal object NiuCloudClient {
    private const val APP_ID = "niu_ktdrr960"
    private const val SCOPE = "base"
    private const val USER_AGENT =
        "manager/5.20.8 (android; Android 14; zh-CN);lang=zh-CN;clientIdentifier=niu"

    internal enum class Region(val title: String, val accountHost: String, val apiHost: String) {
        DOMESTIC("国内", "https://account.niu.com/", "https://app-api.niu.com/"),
        OVERSEAS("海外", "https://account-fk.niu.com/", "https://app-api-fk.niu.com/"),
    }

    @Volatile private var region = Region.DOMESTIC
    @Volatile var lastTokenExpiresAt: Long = 0L
        private set
    @Volatile var lastRefreshToken: String? = null
        private set
    @Volatile var lastRefreshExpiresAt: Long = 0L
        private set

    fun setRegion(name: String?) {
        region = Region.entries.firstOrNull { it.name == name } ?: Region.DOMESTIC
    }

    fun currentRegionName(): String = region.name

    data class BleSecret(
        val mac: String?,
        val blePassword: String?,
        val bleAes: String?,
        val bleSign: String?,
    ) {
        /** Keys to try for the v34 handshake, best-guess first. */
        fun candidateKeys(): List<String> =
            listOfNotNull(blePassword, bleAes)
                .map { it.trim() }
                .filter { it.length == 16 }
                .distinct()
    }

    fun login(account: String, password: String): Result<String> = runCatching {
        val form = buildString {
            append("account=").append(enc(account))
            append("&password=").append(md5Hex(password))
            append("&grant_type=password")
            append("&app_id=").append(APP_ID)
            append("&scope=").append(SCOPE)
        }
        loginAtRegions(form.toByteArray(Charsets.UTF_8), "password")
    }

    /**
     * Ask the server to send an SMS/email login code.
     * NOTE: the official app first obtains a behaviour-risk token (Geetest4 / NetEase
     * Yidun) via a device SDK before this call. We send an empty risk_token; some
     * accounts (low risk) are accepted, high-risk ones return an error that we surface.
     */
    fun sendVerifyCode(account: String, countryCode: String = "86"): Result<Unit> = runCatching {
        val isEmail = account.contains("@")
        val query = buildString {
            if (isEmail) {
                append("email=").append(enc(account))
                append("&logon_mode=mail")
            } else {
                append("mobile=").append(enc(account))
                append("&logon_mode=mobile")
                append("&country_code=").append(enc(countryCode))
            }
            append("&type=login")
            append("&risk_token=")
        }
        request(
            "${region.accountHost}v3/api/auth/verify/code?$query",
            method = "GET",
            contentType = "application/json",
            headers = mapOf("X-No-Encrypt" to "1"),
        )
        Unit
    }

    /** Login with an SMS/email code (v3/api/oauth2/token, grant_type=captcha). */
    fun loginWithCode(account: String, code: String, countryCode: String = "86"): Result<String> = runCatching {
        val isEmail = account.contains("@")
        val form = buildString {
            append("account=").append(enc(account))
            append("&captcha=").append(enc(code))
            append("&grant_type=captcha")
            append("&app_id=").append(APP_ID)
            append("&scope=").append(SCOPE)
            if (!isEmail) append("&country_code=").append(enc(countryCode))
        }
        loginAtRegions(form.toByteArray(Charsets.UTF_8), "captcha")
    }

    /**
     * Refresh an access token using the refresh_token returned by login.
     * The NIU endpoint follows the OAuth2 refresh_token grant shape.
     */
    fun refresh(refreshToken: String): Result<String> = runCatching {
        if (refreshToken.isBlank()) error("refresh_token 为空")
        val form = buildString {
            append("refresh_token=").append(enc(refreshToken))
            append("&grant_type=refresh_token")
            append("&app_id=").append(APP_ID)
            append("&scope=").append(SCOPE)
        }
        loginAtRegions(form.toByteArray(Charsets.UTF_8), "refresh_token", allowOtherRegion = false)
    }

    private fun loginAtRegions(body: ByteArray, kind: String, allowOtherRegion: Boolean = true): String {
        val candidates = if (allowOtherRegion) {
            listOf(region) + Region.entries.filterNot { it == region }
        } else {
            listOf(region)
        }
        var lastError: Throwable? = null
        for (candidate in candidates) {
            try {
                region = candidate
                val response = request(
                    "${candidate.accountHost}v3/api/oauth2/token",
                    method = "POST",
                    contentType = "application/x-www-form-urlencoded",
                    headers = mapOf("X-No-Encrypt" to "1"),
                    body = body,
                )
                val json = JSONObject(response)
                val token = findAccessToken(json)
                    ?: error("登录响应里没有 access_token：$response")
                parseTokenMeta(json)
                return token
            } catch (error: Throwable) {
                lastError = error
                if (kind == "refresh_token") break
            }
        }
        throw (lastError ?: IllegalStateException("登录失败"))
    }

    private fun parseTokenMeta(root: JSONObject) {
        val token = findObjectWith(root, setOf("access_token")) ?: return
        val now = System.currentTimeMillis()
        val rawExpires = token.optLong("token_expires_in", 0L)
        lastTokenExpiresAt = normalizeExpiry(rawExpires, now)
        lastRefreshToken = token.optString("refresh_token").takeIf { it.isNotBlank() }
        lastRefreshExpiresAt = normalizeExpiry(token.optLong("refresh_token_expires_in", 0L), now)
    }

    private fun normalizeExpiry(value: Long, nowMs: Long): Long {
        if (value <= 0L) return 0L
        val nowSeconds = nowMs / 1000L
        return if (value > nowSeconds + 60L) value * 1000L else nowMs + value * 1000L
    }

    /** Fetch the BLE auth secret for a vehicle, keyed by its BLE MAC. */
    fun fetchBleSecretByMac(token: String, mac: String): Result<BleSecret> = runCatching {
        val candidates = listOf(mac, mac.replace(":", "").uppercase()).distinct()
        var lastError: Throwable? = null
        for (m in candidates) {
            try {
                val body = request(
                    "${region.apiHost}v5/device/bluetooth_secret?mac=${enc(m)}&_=${System.currentTimeMillis() % 100000}",
                    method = "GET",
                    contentType = "application/json",
                    headers = mapOf("token" to token, "X-No-Encrypt" to "1"),
                )
                parseBleSecret(body)?.let { return@runCatching it }
            } catch (error: Throwable) {
                lastError = error
            }
        }
        throw (lastError ?: IllegalStateException("云端未返回该车密钥"))
    }

    /** Fallback: fetch by vehicle SN (v5/ble/bleinfo). */
    fun fetchBleSecretBySn(token: String, sn: String): Result<BleSecret> = runCatching {
        val body = request(
            "${region.apiHost}v5/ble/bleinfo?sn=${enc(sn)}&_=${System.currentTimeMillis() % 100000}",
            method = "GET",
            contentType = "application/json",
            headers = mapOf("token" to token, "X-No-Encrypt" to "1"),
        )
        parseBleSecret(body) ?: error("bleinfo 未返回 ble* 字段：$body")
    }

    // ---- Multi-vehicle support -------------------------------------------------

    data class BoundVehicle(
        val sn: String,
        val name: String,
        val model: String,
        val imageUrl: String? = null,
    ) {
        fun label(): String = if (model.isBlank() || name == model) name else "$model · $name"
    }

    data class VehicleDetail(
        val panel: String?,
        val features: Map<String, Boolean>,
        val deviceVersion: String?,
        val imageUrl: String? = null,
    )

    /** Key + which bound vehicle (and its panel size) the connected MAC maps to. */
    data class VehicleMatch(
        val secret: BleSecret,
        val vehicle: BoundVehicle?,
        val panel: String?,
        val features: Map<String, Boolean> = emptyMap(),
        val imageUrl: String? = null,
    )

    fun fetchBoundVehicles(token: String): Result<List<BoundVehicle>> = runCatching {
        val body = request(
            region.apiHost + "v5/scooter/list?_=" + (System.currentTimeMillis() % 100000),
            method = "GET",
            contentType = "application/json",
            headers = mapOf("token" to token, "X-No-Encrypt" to "1"),
        )
        val arr = findVehicleArray(JSONObject(body)) ?: return@runCatching emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val sn = firstNonBlank(item, "sn_id", "sn") ?: continue
                val name = firstNonBlank(item, "scooter_name", "vehicleName", "nickName", "name", "vehicleNickName")
                    ?: "车辆"
                val model = firstNonBlank(
                    item, "sku_name", "skuName", "model", "vehicleModel", "vehicleType",
                    "seriesName", "product_type", "productType",
                ).orEmpty()
                add(BoundVehicle(
                    sn = sn,
                    name = name,
                    model = model,
                    imageUrl = firstNonBlank(
                        item, "index_scooter_img", "list_scooter_img",
                        "index_scooter_img_dark", "list_scooter_img_dark",
                    ),
                ))
            }
        }.distinctBy { it.sn }
    }

    fun fetchVehiclePanel(token: String, sn: String): Result<String?> = runCatching {
        fetchVehicleDetail(token, sn).map { it.panel }.getOrThrow()
    }

    /** Read a vehicle's panel size and projection capability flags in one call. */
    fun fetchVehicleDetail(token: String, sn: String): Result<VehicleDetail> = runCatching {
        val body = request(
            region.apiHost + "v5/scooter/detail/" + enc(sn),
            method = "GET",
            contentType = "application/json",
            headers = mapOf("token" to token, "X-No-Encrypt" to "1"),
        )
        val root = JSONObject(body)
        VehicleDetail(
            panel = findScreenResolution(root),
            features = parseProjectionFeatures(root),
            deviceVersion = findString(root, "device_version") ?: findString(root, "deviceVersion"),
            imageUrl = findString(root, "index_scooter_img") ?: findString(root, "list_scooter_img"),
        )
    }

    /**
     * Resolve the connected instrument (by BLE MAC) to its key and bound-vehicle info,
     * so an account with several scooters auto-picks the right vehicle, model and key.
     */
    fun resolveForMac(token: String, mac: String): Result<VehicleMatch> = runCatching {
        val target = normalizeMac(mac)
        var secret: BleSecret? = fetchBleSecretByMac(token, mac).getOrNull()
        var vehicle: BoundVehicle? = null
        var panel: String? = null
        var features: Map<String, Boolean> = emptyMap()
        var imageUrl: String? = null
        val bound = fetchBoundVehicles(token).getOrNull().orEmpty()
        for (candidate in bound) {
            val bySn = fetchBleSecretBySn(token, candidate.sn).getOrNull() ?: continue
            val snMac = normalizeMac(bySn.mac.orEmpty())
            if (snMac.isNotEmpty() && snMac == target) {
                vehicle = candidate
                fetchVehicleDetail(token, candidate.sn).getOrNull()?.let { detail ->
                    panel = detail.panel
                    features = detail.features
                    imageUrl = detail.imageUrl
                }
                if (secret == null) secret = bySn
                break
            }
        }
        val finalSecret = secret ?: throw IllegalStateException("云端未返回该车密钥")
        VehicleMatch(finalSecret, vehicle, panel, features, imageUrl)
    }

    private val featureTypes = mapOf(
        "16" to "cast_navigation",
        "17" to "wifi_navigation",
        "18" to "bluetooth_pic_navigation",
        "52" to "sup_conf_network",
        "54" to "p2p_navigation",
    )

    private val featureNames = setOf(
        "cast_navigation",
        "wifi_navigation",
        "bluetooth_pic_navigation",
        "bluetooth_navigation",
        "p2p_navigation",
        "sup_conf_network",
        "dashboard_ble",
    )

    /**
     * Parse both shapes seen in the wild:
     *   "features": [{"featureName":"wifi_navigation","isSupport":true}, ...]
     *   "featureDic": {"17":{"isSupport":"1"}, ...}
     * Conflicting duplicate values are removed instead of guessed.
     */
    internal fun parseProjectionFeatures(root: JSONObject): Map<String, Boolean> {
        val holder = findObjectWith(root, setOf("features", "featureDic", "feature_dic")) ?: root
        val flags = mutableMapOf<String, Boolean>()
        val conflicts = mutableSetOf<String>()

        fun supported(row: JSONObject): Boolean? = when (
            (row.opt("isSupport") ?: row.opt("is_support"))?.toString()?.lowercase()
        ) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }

        fun ingest(row: JSONObject, id: String? = null) {
            val names = listOfNotNull(
                firstNonBlank(row, "featureName", "feature_name")?.takeIf { it in featureNames },
                featureTypes[firstNonBlank(row, "featureType", "feature_type").orEmpty()],
                id?.let { featureTypes[it] },
            ).distinct()
            if (names.size != 1) {
                conflicts.addAll(names)
                return
            }
            val value = supported(row) ?: return
            val key = names.single()
            if (flags.put(key, value)?.let { it != value } == true) conflicts += key
        }

        holder.optJSONArray("features")?.let { rows ->
            for (index in 0 until rows.length()) rows.optJSONObject(index)?.let { ingest(it) }
        }
        val dictionary = holder.optJSONObject("featureDic") ?: holder.optJSONObject("feature_dic")
        if (dictionary != null) {
            for (id in featureTypes.keys) dictionary.optJSONObject(id)?.let { ingest(it, id) }
            for (id in dictionary.keys()) {
                if (id in featureTypes) continue
                val row = dictionary.optJSONObject(id) ?: continue
                if (firstNonBlank(row, "featureName", "feature_name") == "dashboard_ble") {
                    ingest(row)
                }
            }
        }
        return flags - conflicts
    }

    private fun normalizeMac(value: String): String =
        value.replace(":", "").replace("-", "").trim().uppercase()

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optString(key).trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    private fun findVehicleArray(obj: Any?): JSONArray? {
        when (obj) {
            is JSONObject -> {
                for (key in listOf("data", "items", "list", "vehicles", "scooters", "bindList")) {
                    obj.optJSONArray(key)?.let { return it }
                }
                for (key in obj.keys()) findVehicleArray(obj.opt(key))?.let { return it }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) findVehicleArray(obj.opt(i))?.let { return it }
            }
        }
        return null
    }

    private fun findScreenResolution(obj: Any?): String? {
        when (obj) {
            is JSONObject -> {
                for (key in listOf("screen_resolution", "screenResolution")) {
                    if (obj.has(key) && !obj.isNull(key)) {
                        val value = obj.optString(key).trim()
                        if (value.isNotEmpty()) return value
                    }
                }
                for (key in obj.keys()) findScreenResolution(obj.opt(key))?.let { return it }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) findScreenResolution(obj.opt(i))?.let { return it }
            }
        }
        return null
    }

    private fun parseBleSecret(body: String): BleSecret? {
        val node = findObjectWith(JSONObject(body), setOf("blePassword", "bleAes", "bleMac")) ?: return null
        return BleSecret(
            mac = node.optStringOrNull("bleMac") ?: node.optStringOrNull("mac"),
            blePassword = node.optStringOrNull("blePassword"),
            bleAes = node.optStringOrNull("bleAes"),
            bleSign = node.optStringOrNull("bleSign"),
        )
    }

    private fun findAccessToken(root: JSONObject): String? {
        // token.access_token (optionally under data)
        val direct = root.optJSONObject("token")?.optString("access_token").orEmpty()
        if (direct.isNotEmpty()) return direct
        val inData = root.optJSONObject("data")?.optJSONObject("token")?.optString("access_token").orEmpty()
        if (inData.isNotEmpty()) return inData
        // generic recursive search
        return findString(root, "access_token")
    }

    private fun findString(obj: Any?, key: String): String? {
        when (obj) {
            is JSONObject -> {
                val v = obj.optString(key)
                if (v.isNotEmpty()) return v
                for (k in obj.keys()) {
                    findString(obj.opt(k), key)?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    findString(obj.opt(i), key)?.let { return it }
                }
            }
        }
        return null
    }

    private fun findObjectWith(obj: Any?, keys: Set<String>): JSONObject? {
        when (obj) {
            is JSONObject -> {
                if (keys.any { obj.has(it) }) return obj
                for (k in obj.keys()) {
                    findObjectWith(obj.opt(k), keys)?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    findObjectWith(obj.opt(i), keys)?.let { return it }
                }
            }
        }
        return null
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null

    private fun request(
        url: String,
        method: String,
        contentType: String,
        headers: Map<String, String>,
        body: ByteArray? = null,
    ): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6000
            readTimeout = 6000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", contentType)
            for ((k, v) in headers) setRequestProperty(k, v)
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body) }
            }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readAll(it) } ?: ""
            if (code !in 200..299) error("HTTP $code: $text")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun readAll(stream: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        stream.copyTo(out)
        return out.toString("UTF-8")
    }

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun enc(text: String): String =
        java.net.URLEncoder.encode(text, "UTF-8")
}
