package com.sixgod.musedesk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class MuseVm(
    val vmUrl: String,
    val vmAuthToken: String,
    val vmName: String,
    val vmId: String,
    val isDefault: Boolean
)

data class FetchVmsResult(
    val vms: List<MuseVm>,
    val httpStatus: Int?
)

data class RefreshResult(
    val accessToken: String?,
    val refreshToken: String?,
    val httpStatus: Int?
)

class MuseApiClient {
    companion object {
        const val DEFAULT_API_BASE = "https://api.muse.ai"
        const val DEFAULT_NOISE_HOST = "hatch.metaaivm.com"
        private const val USER_AGENT = "musegadget-android/1.0.0"
        private val ALLOWED_API_URLS = setOf("https://api.muse.ai", "https://hatch-api.meta.ai")
        private val ALLOWED_NOISE_HOSTS = setOf("hatch.metaaivm.com")
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun isApiAllowed(url: String): Boolean = url.isBlank() || url in ALLOWED_API_URLS
        fun isNoiseAllowed(host: String): Boolean = host.isBlank() || host in ALLOWED_NOISE_HOSTS
        fun normalizeRoot(apiUrlV2: String): String {
            val clean = apiUrlV2.trim().trimEnd('/')
            return if (clean in ALLOWED_API_URLS) clean else DEFAULT_API_BASE
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun fetchVms(
        accessToken: String,
        apiRoot: String = DEFAULT_API_BASE
    ): FetchVmsResult = withContext(Dispatchers.IO) {
        val root = normalizeRoot(apiRoot)
        val req = Request.Builder()
            .url("$root/fetch_vms")
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", USER_AGENT)
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful || raw.isBlank()) {
                    return@withContext FetchVmsResult(emptyList(), code)
                }
                val data = JSONObject(raw)
                if (data.optString("error_title").isNotBlank() || data.optString("backend_error_code").isNotBlank()) {
                    return@withContext FetchVmsResult(emptyList(), code)
                }
                val arr = data.optJSONArray("vm_list") ?: return@withContext FetchVmsResult(emptyList(), code)
                val list = mutableListOf<MuseVm>()
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val vmUrl = e.optString("vm_ws_url").ifBlank { e.optString("vm_url") }
                    val vmToken = e.optString("vm_auth_token")
                    if (vmUrl.isNotBlank() && vmToken.isNotBlank()) {
                        list.add(
                            MuseVm(
                                vmUrl = vmUrl,
                                vmAuthToken = vmToken,
                                vmName = e.optString("vm_name", ""),
                                vmId = e.optString("vm_id", ""),
                                isDefault = e.optBoolean("default", false)
                            )
                        )
                    }
                }
                FetchVmsResult(list, code)
            }
        } catch (_: Throwable) {
            FetchVmsResult(emptyList(), null)
        }
    }

    suspend fun wakeVm(
        accessToken: String,
        vmId: String,
        apiRoot: String = DEFAULT_API_BASE
    ): Int? = withContext(Dispatchers.IO) {
        if (vmId.isBlank()) return@withContext null
        val root = normalizeRoot(apiRoot)
        val body = JSONObject().put("vm_id", vmId).toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("$root/vm/wake")
            .post(body)
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", USER_AGENT)
            .build()
        try {
            client.newCall(req).execute().use { it.code }
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun refreshDeviceToken(
        refreshToken: String,
        deviceId: String,
        sdkToken: String?,
        apiRoot: String = DEFAULT_API_BASE
    ): RefreshResult = withContext(Dispatchers.IO) {
        val root = normalizeRoot(apiRoot)
        val rawRefresh = refreshToken.substringAfterLast(':')
        val bodyObj = JSONObject().put("device_id", deviceId)
        if (!sdkToken.isNullOrBlank()) {
            bodyObj.put("sdk_token", sdkToken)
        }
        val req = Request.Builder()
            .url("$root/device_token/refresh")
            .post(bodyObj.toString().toRequestBody(JSON_MEDIA))
            .header("Authorization", "Bearer hatch_refresh:$rawRefresh")
            .header("User-Agent", USER_AGENT)
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful || raw.isBlank()) {
                    return@withContext RefreshResult(null, null, code)
                }
                val rootJson = JSONObject(raw)
                val payload = rootJson.optJSONObject("payload") ?: rootJson
                val at = payload.optString("access_token").takeIf { it.isNotBlank() }
                val rt = payload.optString("refresh_token").takeIf { it.isNotBlank() }
                RefreshResult(at, rt, code)
            }
        } catch (_: Throwable) {
            RefreshResult(null, null, null)
        }
    }
}
