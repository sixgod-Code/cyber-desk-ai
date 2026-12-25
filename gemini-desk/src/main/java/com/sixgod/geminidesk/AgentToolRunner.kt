package com.sixgod.geminidesk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Dual-Brain & Agent Tool Executor for Gemini Desk.
 * Connects the low-latency Live voice layer to flagship reasoning models,
 * persistent cross-session memory, web content fetching, and optional HomeLab webhooks.
 */
class AgentToolRunner(
    private val config: GeminiConfig,
    private val memory: AgentMemoryStore
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    fun buildToolDeclarations(): JSONArray {
        val tools = JSONArray()
        if (config.enableGoogleSearch) {
            tools.put(JSONObject().put("googleSearch", JSONObject()))
        }

        val decls = JSONArray()

        // 1. Deep Brain Reasoning Tool (delegates complex reasoning/coding/analysis to flagship model)
        decls.put(
            funcDecl(
                name = "ask_deep_brain",
                description = "调用高智商深度推理大脑（带联网搜索）来解决复杂分析、技术架构、代码排查、深度对比、数学计算或专业决策问题。凡是需要严谨思考、方案权衡或高准确度的问题都应调用此工具。",
                properties = JSONObject()
                    .put("question", prop("STRING", "需要深度分析的完整问题"))
                    .put("context", prop("STRING", "相关背景信息（可选）")),
                required = listOf("question")
            )
        )

        // 2. Persistent Memory Save
        decls.put(
            funcDecl(
                name = "save_memory",
                description = "将用户的个人偏好、重要事实、待办事项或项目记录永久保存到本地跨会话记忆中，下次唤醒时仍能记住。",
                properties = JSONObject()
                    .put("category", prop("STRING", "分类：preference（偏好）、todo（待办）、fact（事实）或 note（备忘）"))
                    .put("content", prop("STRING", "要记住的精炼内容")),
                required = listOf("category", "content")
            )
        )

        // 3. Persistent Memory Recall
        decls.put(
            funcDecl(
                name = "recall_memories",
                description = "读取所有已保存的用户长期记忆和待办事项。",
                properties = JSONObject()
                    .put("category", prop("STRING", "可选分类过滤，填 all 返回全部")),
                required = emptyList()
            )
        )

        // 4. Persistent Memory Delete
        decls.put(
            funcDecl(
                name = "delete_memory",
                description = "按关键词删除已完成或过期的长期记忆与待办事项。",
                properties = JSONObject()
                    .put("keyword", prop("STRING", "要删除的记忆关键词")),
                required = listOf("keyword")
            )
        )

        // 5. Fetch Webpage
        decls.put(
            funcDecl(
                name = "fetch_webpage",
                description = "抓取指定公开网页 URL 的正文纯文本内容，用于阅读文章、文档或 GitHub 页面。",
                properties = JSONObject()
                    .put("url", prop("STRING", "以 https:// 或 http:// 开头的完整网址")),
                required = listOf("url")
            )
        )

        // 6. Current Local Time
        decls.put(
            funcDecl(
                name = "get_current_time",
                description = "获取当前精确的本地日期、星期和时间。",
                properties = JSONObject(),
                required = emptyList()
            )
        )

        // 7. Optional HomeLab / Automation Webhook
        if (config.homelabWebhookUrl.isNotBlank()) {
            decls.put(
                funcDecl(
                    name = "call_homelab_webhook",
                    description = "向用户配置的本地 HomeLab / 自动化 Webhook（如服务器状态巡检、n8n、Home Assistant）发送指令并返回执行结果。",
                    properties = JSONObject()
                        .put("action", prop("STRING", "动作名称，如 status / check / notify / trigger"))
                        .put("payload", prop("STRING", "附加 JSON 或文本参数")),
                    required = listOf("action")
                )
            )
        }

        tools.put(JSONObject().put("functionDeclarations", decls))
        return tools
    }

    suspend fun execute(name: String, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val resultText = try {
            when (name) {
                "ask_deep_brain" -> runDeepBrain(
                    question = args.optString("question"),
                    context = args.optString("context")
                )
                "save_memory" -> memory.saveMemory(
                    category = args.optString("category", "fact"),
                    content = args.optString("content")
                )
                "recall_memories" -> memory.listMemories(args.optString("category"))
                "delete_memory" -> memory.deleteMemory(args.optString("keyword"))
                "fetch_webpage" -> fetchWebpage(args.optString("url"))
                "get_current_time" -> SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEEE (z)", Locale.CHINA).format(Date())
                "call_homelab_webhook" -> callHomelabWebhook(
                    action = args.optString("action"),
                    payload = args.optString("payload")
                )
                else -> "未知工具: $name"
            }
        } catch (e: Throwable) {
            "工具执行异常: ${e.message ?: e.javaClass.simpleName}"
        }
        JSONObject().put("result", resultText)
    }

    private fun runDeepBrain(question: String, context: String): String {
        if (question.isBlank()) return "问题为空"
        val apiKey = config.apiKey
        if (apiKey.isBlank()) return "未配置 API Key"

        val candidates = listOf(config.deepBrainModel, "gemini-helium", "gemini-3.5-flash-lite")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val prompt = buildString {
            append("你是用户桌面智能体的幕后旗舰深度推理大脑。请给出精准、深入、结构清晰、无废话的专业结论（便于语音助手直接提炼播报，核心要点控制在 300 字内）。\n")
            if (context.isNotBlank()) append("背景：").append(context).append("\n")
            append("问题：").append(question)
        }

        val bodyJson = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
            put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.4)
                put("thinkingConfig", JSONObject().put("thinkingLevel", "MEDIUM"))
            })
        }.toString()

        var lastErr = "无可用推理模型"
        for (model in candidates) {
            val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$encodedKey"
            val req = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && raw.isNotBlank()) {
                        val root = JSONObject(raw)
                        val parts = root.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (i in 0 until parts.length()) {
                                val p = parts.optJSONObject(i) ?: continue
                                if (p.optBoolean("thought", false)) continue
                                val t = p.optString("text")
                                if (t.isNotBlank()) sb.append(t)
                            }
                            if (sb.isNotEmpty()) {
                                return "[深脑 $model] ${sb.toString().trim()}"
                            }
                        }
                    } else {
                        lastErr = "$model HTTP ${resp.code}"
                    }
                }
            } catch (e: Throwable) {
                lastErr = "$model: ${e.message}"
            }
        }
        return "深脑调用失败 ($lastErr)"
    }

    private fun fetchWebpage(rawUrl: String): String {
        val url = rawUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "仅支持 http/https 网址"
        }
        // Basic SSRF protection: block loopback / link-local / private LAN for generic webpage fetch
        val host = try { URI(url).host.orEmpty() } catch (_: Throwable) { "" }
        if (host.isBlank()) return "无效 URL"
        val addr = try { InetAddress.getByName(host) } catch (_: Throwable) { null }
        if (addr != null && (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress)) {
            return "出于安全策略，fetch_webpage 不访问内网地址（如需调内网请使用 HomeLab Webhook）"
        }

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 12) CyberDeskAgent/1.2")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return "网页抓取失败: HTTP ${resp.code}"
            val html = resp.body?.string().orEmpty()
            val cleaned = html
                .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
                .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
                .replace(Regex("(?s)<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            return cleaned.take(4500).ifBlank { "网页内容为空" }
        }
    }

    private fun callHomelabWebhook(action: String, payload: String): String {
        val url = config.homelabWebhookUrl.trim()
        if (url.isBlank()) return "尚未在设置中配置 HomeLab Webhook URL"
        val body = JSONObject()
            .put("action", action)
            .put("payload", payload)
            .put("source", "gemini-desk")
            .toString()
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(jsonMedia))
        if (config.homelabWebhookToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.homelabWebhookToken}")
        }
        http.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            return if (resp.isSuccessful) {
                raw.take(2000).ifBlank { "Webhook 执行成功 (HTTP ${resp.code})" }
            } else {
                "Webhook 返回 HTTP ${resp.code}: ${raw.take(300)}"
            }
        }
    }

    private fun funcDecl(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>
    ): JSONObject {
        val params = JSONObject()
            .put("type", "OBJECT")
            .put("properties", properties)
        if (required.isNotEmpty()) {
            params.put("required", JSONArray(required))
        }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("behavior", "NON_BLOCKING") // Required by Gemini Live v1beta under LOW/MEDIUM/HIGH thinking
            .put("parameters", params)
    }

    private fun prop(type: String, description: String): JSONObject {
        return JSONObject().put("type", type).put("description", description)
    }
}
