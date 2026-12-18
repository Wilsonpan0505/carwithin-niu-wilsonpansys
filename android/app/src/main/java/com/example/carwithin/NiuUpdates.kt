package com.example.carwithin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app update check against our own Cloudflare-hosted manifest
 * (web/update.json). Reuses [AndroidUpdates.Update] so the existing
 * download / sha256 / install plumbing (UpdateInstallDialog) works unchanged.
 */
internal object NiuUpdates {
    const val BASE = "https://wilsonpan0505.github.io/carwithin-niu-wilsonpansys"

    data class Info(
        val version: String,
        val build: Int,
        val minSdk: Int,
        val apkName: String,
        val apkUrl: String,
        val sha256: String,
        val size: Long,
        val notes: String,
    )

    /** Returns the newer update if the manifest advertises a build above [current], else null. */
    suspend fun check(current: Int = BuildConfig.VERSION_CODE): Result<Info?> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL("$BASE/update.json").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("Accept-Encoding", "identity")
                check(connection.responseCode == 200) { "更新服务返回 HTTP ${connection.responseCode}" }
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val info = Info(
                    version = json.getString("versionName"),
                    build = json.getInt("versionCode"),
                    minSdk = json.optInt("minSdk", 26),
                    apkName = json.getString("apkName"),
                    apkUrl = json.optString("apkUrl", ""),
                    sha256 = json.getString("sha256"),
                    size = json.getLong("size"),
                    notes = json.optString("notes", ""),
                )
                if (info.build <= current) null else info
            } finally {
                connection.disconnect()
            }
        }
    }

    fun toUpdate(info: Info): AndroidUpdates.Update {
        val tag = "android-v${info.version}"
        val release = AndroidUpdates.Release(
            tag = tag,
            name = "CarWithin X NIU ${info.version}",
            notes = info.notes,
            published = "",
            apkSize = info.size,
            hasManifest = true,
        )
        return AndroidUpdates.Update(
            release = release,
            version = info.version,
            build = info.build,
            minSdk = info.minSdk,
            notes = info.notes,
            download = info.apkUrl.ifBlank { "$BASE/${info.apkName}" },
            size = info.size,
            sha256 = info.sha256,
        )
    }
}
