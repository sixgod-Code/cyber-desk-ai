package com.sixgod.musedesk

import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MuseVoiceClient(
    private val config: MuseConfig,
    private val apiClient: MuseApiClient,
    private val listener: Listener
) {
    interface Listener {
        fun onStatus(text: String)
        fun onReady()
        fun onAudioOutput(pcm24k: ByteArray)
        fun onUserSpeechStarted()
        fun onWorking(working: Boolean)
        fun onResponseStarted()
        fun onResponseDone()
        fun onTranscript(delta: String)
        fun onError(message: String)
        fun onEnded(reason: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    private var transport: MuseNoiseTransport? = null
    private var stream: MuseNoiseTransport.NoiseStream? = null
    private var readerJob: Job? = null

    private var callId: String = UUID.randomUUID().toString()
    private var startedAtMs: Long = 0L
    private var threadId: String? = null

    fun start() {
        scope.launch {
            try {
                listener.onStatus("正在查询 Muse 云端 VM...")
                var vmsRes = apiClient.fetchVms(config.accessToken, config.apiUrlV2)
                if (vmsRes.httpStatus == 401) {
                    listener.onStatus("令牌过期，正在刷新 Muse Device Token...")
                    val ref = apiClient.refreshDeviceToken(
                        config.refreshToken,
                        config.deviceId,
                        config.sdkToken,
                        config.apiUrlV2
                    )
                    if (ref.accessToken != null && ref.refreshToken != null) {
                        config.accessToken = ref.accessToken
                        config.refreshToken = ref.refreshToken
                        vmsRes = apiClient.fetchVms(config.accessToken, config.apiUrlV2)
                    } else {
                        listener.onError("Muse 凭证已失效 (${ref.httpStatus ?: "网络错误"})，请重新蓝牙配对")
                        return@launch
                    }
                }
                val vm = pickVm(vmsRes.vms)
                if (vm == null) {
                    listener.onError("未找到可用的 Muse VM (HTTP ${vmsRes.httpStatus ?: "无响应"})")
                    return@launch
                }

                val vmId = vm.vmId.ifBlank { deriveVmId(vm.vmUrl) }
                if (vmId.isNotBlank()) {
                    listener.onStatus("唤醒 Muse VM (${vm.vmName.ifBlank { vmId }})...")
                    apiClient.wakeVm(config.accessToken, vmId, config.apiUrlV2)
                }

                listener.onStatus("建立 Noise XX 加密语音隧道...")
                val nt = MuseNoiseTransport()
                transport = nt
                nt.connect(vm.vmUrl, vm.vmAuthToken)

                callId = UUID.randomUUID().toString()
                startedAtMs = System.currentTimeMillis()
                val st = nt.openStream(
                    method = "POST",
                    path = "/voice/realtime?call_id=$callId",
                    headers = listOf("Content-Type" to "application/x-ndjson; charset=utf-8"),
                    service = MuseNoiseTransport.SERVICE_DAEMON
                )
                stream = st

                val startEvt = JSONObject().apply {
                    put("type", "hatch.voice.call.start")
                    put("call_id", callId)
                    put("device_id", config.deviceId)
                    put("call_media_type", "audio")
                    put("proactive_greeting_enabled", false)
                }
                val offerEvt = JSONObject()
                    .put("type", "hatch.voice.capability.offer")
                    .put("end_call_stop", 1)

                st.sendBody((startEvt.toString() + "\n" + offerEvt.toString() + "\n").toByteArray(Charsets.UTF_8))

                readerJob = scope.launch { readNdjsonLoop(st) }
            } catch (e: Throwable) {
                if (!stopped.get()) {
                    listener.onError(e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    fun sendAudioChunk(pcm24k: ByteArray) {
        if (!ready.get() || stopped.get() || pcm24k.isEmpty()) return
        val st = stream ?: return
        val b64 = Base64.encodeToString(pcm24k, Base64.NO_WRAP)
        val line = JSONObject()
            .put("type", "input_audio_buffer.append")
            .put("audio", b64)
            .put("send_timestamp_ms", System.currentTimeMillis())
            .toString() + "\n"
        scope.launch {
            try {
                st.sendBody(line.toByteArray(Charsets.UTF_8), endBody = false)
            } catch (_: Throwable) {
            }
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        ready.set(false)
        val nt = transport
        val st = stream
        scope.launch {
            try {
                if (nt != null && startedAtMs > 0L) {
                    val body = JSONObject().apply {
                        put("call_id", callId)
                        put("call_started_at", isoUtc(startedAtMs))
                        put("call_ended_at", isoUtc(maxOf(System.currentTimeMillis(), startedAtMs + 1)))
                        threadId?.let { put("thread_id", it) }
                    }
                    try {
                        nt.unaryRequest(
                            "POST",
                            "/voice/end-call",
                            body.toString().toByteArray(Charsets.UTF_8),
                            listOf("Content-Type" to "application/json")
                        )
                    } catch (_: Throwable) {
                    }
                }
                try { st?.sendBody(ByteArray(0), endBody = true) } catch (_: Throwable) {}
            } finally {
                nt?.close()
                readerJob?.cancel()
                scope.cancel()
            }
        }
    }

    private suspend fun readNdjsonLoop(st: MuseNoiseTransport.NoiseStream) {
        val lineBuf = ByteArrayOutputStream()
        try {
            for (chunk in st.chunks) {
                for (b in chunk) {
                    if (b == '\n'.code.toByte()) {
                        val line = lineBuf.toString("UTF-8").trim()
                        lineBuf.reset()
                        if (line.isNotEmpty()) handleEvent(line)
                    } else {
                        lineBuf.write(b.toInt())
                    }
                }
            }
            if (!stopped.get()) listener.onEnded("Muse 通话结束")
        } catch (e: Throwable) {
            if (!stopped.get()) listener.onError(e.message ?: "语音流断开")
        }
    }

    private fun handleEvent(raw: String) {
        val obj = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return
        }
        when (obj.optString("type")) {
            "hatch.voice.session" -> {
                threadId = obj.optString("thread_id").takeIf { it.isNotBlank() }
                if (ready.compareAndSet(false, true)) {
                    listener.onReady()
                }
            }
            "input_audio_buffer.speech_started" -> listener.onUserSpeechStarted()
            "hatch.voice.turn_started" -> listener.onWorking(true)
            "response.created" -> listener.onResponseStarted()
            "response.done" -> {
                listener.onWorking(false)
                listener.onResponseDone()
            }
            "response.output_audio.delta", "response.audio.delta" -> {
                val b64 = obj.optString("delta")
                if (b64.isNotEmpty()) {
                    val pcm = Base64.decode(b64, Base64.DEFAULT)
                    if (pcm.isNotEmpty()) listener.onAudioOutput(pcm)
                }
            }
            "continuous_audio_video.delta" -> {
                val b64 = obj.optString("audio_delta")
                if (b64.isNotEmpty()) {
                    val pcm = Base64.decode(b64, Base64.DEFAULT)
                    if (pcm.isNotEmpty()) listener.onAudioOutput(pcm)
                }
            }
            "response.output_audio_transcript.delta" -> {
                val delta = obj.optString("delta")
                if (delta.isNotEmpty()) listener.onTranscript(delta)
            }
            "error" -> {
                val err = obj.optJSONObject("error")
                val code = err?.optString("code").orEmpty()
                if (!ready.get() || code == "session_dead") {
                    listener.onError("Muse 语音错误: ${code.ifBlank { "error" }}")
                }
            }
        }
    }

    private fun pickVm(vms: List<MuseVm>): MuseVm? {
        if (vms.isEmpty()) return null
        val pref = config.preferredVmId
        if (pref.isNotBlank()) {
            vms.firstOrNull { it.vmId == pref || deriveVmId(it.vmUrl) == pref }?.let { return it }
        }
        return vms.firstOrNull { it.isDefault } ?: vms.first()
    }

    private fun deriveVmId(vmUrl: String): String {
        val host = vmUrl.substringAfter("://", "").substringBefore("/")
        return host.substringBefore(".", "")
    }

    private fun isoUtc(ms: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(ms))
    }
}
