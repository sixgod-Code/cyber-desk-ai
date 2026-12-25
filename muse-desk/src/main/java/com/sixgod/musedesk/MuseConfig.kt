package com.sixgod.musedesk

import android.content.Context
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

class MuseConfig(context: Context) {
    private val prefs = context.getSharedPreferences("muse_desk_prefs", Context.MODE_PRIVATE)

    init {
        if (prefs.getString("device_id", null).isNullOrBlank()) {
            prefs.edit().putString("device_id", UUID.randomUUID().toString()).apply()
        }
        if (prefs.getString("node_id", null).isNullOrBlank()) {
            val rnd = ByteArray(4).also { SecureRandom().nextBytes(it) }
            val hex = rnd.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("node_id", "muse-oppo-$hex").apply()
        }
        if (prefs.getString("mac", null).isNullOrBlank()) {
            val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
            b[0] = ((b[0].toInt() and 0xFE) or 0x02).toByte() // locally administered unicast
            val macStr = b.joinToString(":") { "%02x".format(it) }
            prefs.edit().putString("mac", macStr).apply()
        }
    }

    var sdkToken: String
        get() = prefs.getString("sdk_token", "") ?: ""
        set(value) = prefs.edit().putString("sdk_token", value.trim()).apply()

    var deviceId: String
        get() = prefs.getString("device_id", "") ?: ""
        set(value) {
            if (value.isNotBlank()) prefs.edit().putString("device_id", value.trim()).apply()
        }

    var nodeId: String
        get() = prefs.getString("node_id", "muse-oppo-0001") ?: "muse-oppo-0001"
        set(value) {
            if (value.isNotBlank()) prefs.edit().putString("node_id", value.trim()).apply()
        }

    var mac: String
        get() = prefs.getString("mac", "02:00:00:00:00:01") ?: "02:00:00:00:00:01"
        set(value) {
            if (value.isNotBlank()) prefs.edit().putString("mac", value.trim()).apply()
        }

    var accessToken: String
        get() = prefs.getString("access_token", "") ?: ""
        set(value) = prefs.edit().putString("access_token", value.trim()).apply()

    var refreshToken: String
        get() = prefs.getString("refresh_token", "") ?: ""
        set(value) = prefs.edit().putString("refresh_token", value.trim()).apply()

    var username: String
        get() = prefs.getString("username", "") ?: ""
        set(value) = prefs.edit().putString("username", value.trim()).apply()

    var apiUrlV2: String
        get() = prefs.getString("api_url_v2", "https://api.muse.ai")?.ifBlank { "https://api.muse.ai" }
            ?: "https://api.muse.ai"
        set(value) = prefs.edit().putString("api_url_v2", value.trim().ifBlank { "https://api.muse.ai" }).apply()

    var noiseHost: String
        get() = prefs.getString("noise_host", "hatch.metaaivm.com")?.ifBlank { "hatch.metaaivm.com" }
            ?: "hatch.metaaivm.com"
        set(value) = prefs.edit().putString("noise_host", value.trim().ifBlank { "hatch.metaaivm.com" }).apply()

    var preferredVmId: String
        get() = prefs.getString("preferred_vm_id", "") ?: ""
        set(value) = prefs.edit().putString("preferred_vm_id", value.trim()).apply()

    var silenceTimeoutSec: Int
        get() = prefs.getInt("silence_timeout_sec", 25).coerceIn(10, 120)
        set(value) = prefs.edit().putInt("silence_timeout_sec", value.coerceIn(10, 120)).apply()

    var showSubtitles: Boolean
        get() = prefs.getBoolean("show_subtitles", true)
        set(value) = prefs.edit().putBoolean("show_subtitles", value).apply()

    var dimWhenIdle: Boolean
        get() = prefs.getBoolean("dim_when_idle", false)
        set(value) = prefs.edit().putBoolean("dim_when_idle", value).apply()

    var volumeBoostPercent: Int
        get() = prefs.getInt("volume_boost_percent", 180).coerceIn(100, 300)
        set(value) = prefs.edit().putInt("volume_boost_percent", value.coerceIn(100, 300)).apply()

    val isPaired: Boolean
        get() = accessToken.isNotBlank() && refreshToken.isNotBlank()

    fun clearPairing() {
        prefs.edit()
            .remove("access_token")
            .remove("refresh_token")
            .remove("username")
            .remove("preferred_vm_id")
            .apply()
    }

    fun importLinuxConfigJson(jsonText: String): Boolean {
        return try {
            val obj = JSONObject(jsonText.trim())
            val at = obj.optString("access_token")
            val rt = obj.optString("refresh_token")
            if (at.isBlank() || rt.isBlank()) return false
            accessToken = at
            refreshToken = rt
            obj.optString("device_id").takeIf { it.isNotBlank() }?.let { deviceId = it }
            obj.optString("node_id").takeIf { it.isNotBlank() }?.let { nodeId = it }
            obj.optString("sdk_token").takeIf { it.isNotBlank() }?.let { sdkToken = it }
            obj.optString("username").takeIf { it.isNotBlank() }?.let { username = it }
            obj.optString("api_url_v2").takeIf { it.isNotBlank() }?.let { apiUrlV2 = it }
            obj.optString("noise_host").takeIf { it.isNotBlank() }?.let { noiseHost = it }
            obj.optString("preferred_vm_id").takeIf { it.isNotBlank() }?.let { preferredVmId = it }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun exportConfigJson(): String {
        return JSONObject().apply {
            put("device_id", deviceId)
            put("node_id", nodeId)
            put("mac", mac)
            put("sdk_token", sdkToken)
            put("username", username)
            put("api_url_v2", apiUrlV2)
            put("noise_host", noiseHost)
            put("preferred_vm_id", preferredVmId)
            put("paired", isPaired)
        }.toString(2)
    }
}
