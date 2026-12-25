package com.sixgod.geminidesk

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private val memoryStore: AgentMemoryStore,
    private val toolRunner: AgentToolRunner,
    private val listener: Listener
) {
    interface Listener {
        fun onSetupComplete()
        fun onAudioOutput(pcm24k: ByteArray)
        fun onInterrupted()
        fun onTurnComplete()
        fun onTranscript(isUser: Boolean, text: String)
        fun onToolStatus(toolName: String, running: Boolean, summary: String)
        fun onError(message: String)
        fun onClosed(reason: String)
    }

    private val tag = "GeminiLiveClient"
    private val ready = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val toolScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        val genConfig = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put("speechConfig", JSONObject().apply {
                put("voiceConfig", JSONObject().apply {
                    put("prebuiltVoiceConfig", JSONObject().apply {
                        put("voiceName", config.voice)
                    })
                })
            })
            // UPPERCASE thinkingLevel required on BidiGenerateContent v1beta
            val level = config.thinkingLevel.uppercase()
            if (level in setOf("MINIMAL", "LOW", "MEDIUM", "HIGH")) {
                put("thinkingConfig", JSONObject().put("thinkingLevel", level))
            }
        }

        val fullPrompt = config.systemPrompt + memoryStore.buildMemoryPromptBlock()

        val setup = JSONObject().apply {
            put("model", modelName)
            put("generationConfig", genConfig)
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", fullPrompt)))
            })
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            put("tools", toolRunner.buildToolDeclarations())
        }
        ws.send(JSONObject().put("setup", setup).toString())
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

            // Handle Async / NON_BLOCKING Agent Function Calling
            obj.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                handleToolCalls(calls)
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
                    if (part.optBoolean("thought", false)) continue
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

            // Under LOW/MEDIUM/HIGH thinking, BidiGenerateContent emits interactionStatus == "IDLE" when turn truly settles
            val interactionStatus = sc.optString("interactionStatus")
            val turnComplete = sc.optBoolean("turnComplete", false)
            if (config.thinkingLevel != "MINIMAL") {
                if (interactionStatus.equals("IDLE", ignoreCase = true) ||
                    (turnComplete && interactionStatus.isBlank())
                ) {
                    listener.onTurnComplete()
                }
            } else if (turnComplete) {
                listener.onTurnComplete()
            }
        } catch (e: Throwable) {
            Log.w(tag, "Parse server message failed", e)
        }
    }

    private fun handleToolCalls(calls: JSONArray) {
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val callId = call.optString("id")
            val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            if (callId.isBlank() || name.isBlank()) continue

            val label = when (name) {
                "ask_deep_brain" -> "深脑深度推理中..."
                "save_memory" -> "写入长期记忆..."
                "recall_memories" -> "检索长期记忆..."
                "delete_memory" -> "更新记忆库..."
                "fetch_webpage" -> "读取网页内容..."
                "call_homelab_webhook" -> "执行 HomeLab 指令..."
                else -> "调用工具 $name..."
            }
            listener.onToolStatus(name, true, label)

            toolScope.launch {
                val resultObj = toolRunner.execute(name, args)
                if (closed.get()) return@launch
                val responsePayload = JSONObject().put(
                    "toolResponse",
                    JSONObject().put(
                        "functionResponses",
                        JSONArray().put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", name)
                                .put("response", resultObj)
                        )
                    )
                )
                webSocket?.send(responsePayload.toString())
                val doneMsg = resultObj.optString("result").take(42)
                listener.onToolStatus(name, false, doneMsg)
            }
        }
    }

    fun close() {
        closed.set(true)
        ready.set(false)
        toolScope.cancel()
        try {
            webSocket?.close(1000, "client_idle")
        } catch (_: Throwable) {
        }
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }
}
