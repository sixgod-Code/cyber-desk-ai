package com.sixgod.geminidesk

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GeminiLiveClient(
    private val config: GeminiConfig,
    private val listener: Listener
) {
    interface Listener {
        fun onSetupComplete()
        fun onAudioOutput(pcm24k: ByteArray)
        fun onInterrupted()
        fun onTurnComplete()
        fun onTranscript(isUser: Boolean, text: String)
        fun onError(message: String)
        fun onClosed(reason: String)
    }

    private val tag = "GeminiLiveClient"
    private val ready = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var webSocket: WebSocket? = null

    fun connect() {
        val key = config.apiKey
        if (key.isBlank()) {
            listener.onError("未配置 Gemini API Key")
            return
        }
        val encodedKey = URLEncoder.encode(key, "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encodedKey"
        val req = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerJson(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (closed.compareAndSet(false, true)) {
                    ready.set(false)
                    listener.onClosed("连接关闭 ($code): $reason")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (closed.compareAndSet(false, true)) {
                    ready.set(false)
                    listener.onClosed("已断开 ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed.compareAndSet(false, true)) {
                    ready.set(false)
                    val code = response?.code
                    val msg = t.message ?: t.javaClass.simpleName
                    listener.onError(if (code != null) "HTTP $code: $msg" else msg)
                }
            }
        })
    }

    private fun sendSetup(ws: WebSocket) {
        val modelName = config.model.let { if (it.startsWith("models/")) it else "models/$it" }
        val setup = JSONObject().apply {
            put("model", modelName)
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().apply {
                            put("voiceName", config.voice)
                        })
                    })
                })
            })
            if (config.systemPrompt.isNotBlank()) {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", config.systemPrompt)))
                })
            }
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            if (config.enableGoogleSearch) {
                put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
            }
        }
        val payload = JSONObject().put("setup", setup).toString()
        ws.send(payload)
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (!ready.get() || closed.get() || pcm16k.isEmpty()) return
        val b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", b64)
            )
        )
        webSocket?.send(msg.toString())
    }

    private fun handleServerJson(raw: String) {
        try {
            val obj = JSONObject(raw)
            if (obj.has("setupComplete")) {
                if (ready.compareAndSet(false, true)) {
                    listener.onSetupComplete()
                }
                return
            }
            if (obj.has("goAway")) {
                if (closed.compareAndSet(false, true)) {
                    ready.set(false)
                    listener.onClosed("服务端会话即将重置")
                }
                return
            }
            val sc = obj.optJSONObject("serverContent") ?: return
            if (sc.optBoolean("interrupted", false)) {
                listener.onInterrupted()
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                listener.onTranscript(true, it)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                listener.onTranscript(false, it)
            }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: continue
                    val dataB64 = inline.optString("data")
                    if (dataB64.isNotEmpty()) {
                        val pcm = Base64.decode(dataB64, Base64.DEFAULT)
                        if (pcm.isNotEmpty()) {
                            listener.onAudioOutput(pcm)
                        }
                    }
                }
            }
            if (sc.optBoolean("turnComplete", false)) {
                listener.onTurnComplete()
            }
        } catch (e: Throwable) {
            Log.w(tag, "Parse server message failed", e)
        }
    }

    fun close() {
        closed.set(true)
        ready.set(false)
        try {
            webSocket?.close(1000, "client_idle")
        } catch (_: Throwable) {
        }
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }
}
