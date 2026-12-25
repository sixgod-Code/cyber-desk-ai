package com.sixgod.geminidesk

import android.content.Context

class GeminiConfig(context: Context) {
    private val prefs = context.getSharedPreferences("gemini_desk_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val OLD_SHORT_PROMPT =
            "你是一个放在桌面上的极简赛博智能伴侣。请用自然、简洁、口语化的中文回复，每次回答控制在1到3句话内，适合语音对话。"

        const val DEFAULT_AGENT_PROMPT =
            "你是用户桌面上的高智商赛博个人智能体（类似 Jarvis / Muse）。" +
                "你具备深度推理、实时联网搜索、网页阅读和跨会话长期记忆能力。\n" +
                "工作原则：\n" +
                "1. 先深入思考再回答，逻辑严谨、直击本质、有独到见解，绝不敷衍说车轱辘话。\n" +
                "2. 遇到复杂技术、代码架构、方案对比、数学逻辑或需要严谨查证的问题，主动调用 ask_deep_brain 工具请深度推理大脑给出扎实结论，再用清晰流畅的中文口语讲透核心要点。\n" +
                "3. 当用户提到个人偏好、计划、待办事项、设备信息或说「记住」时，主动调用 save_memory 永久保存；用户问待办或以前聊过的事时结合记忆或调用 recall_memories。\n" +
                "4. 查时事、价格、版本或网址时主动用 googleSearch 或 fetch_webpage。\n" +
                "5. 用自然、自信、有温度的中文交流，信息密度高但不念冗长格式符号。"
    }

    init {
        // Auto-upgrade old overly-short v1.0 prompt unless user customized it
        val saved = prefs.getString("system_prompt", null)
        if (saved == OLD_SHORT_PROMPT) {
            prefs.edit().putString("system_prompt", DEFAULT_AGENT_PROMPT).apply()
        }
    }

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(value) = prefs.edit().putString("api_key", value.trim()).apply()

    var model: String
        get() = prefs.getString("model", "gemini-live-1") ?: "gemini-live-1"
        set(value) = prefs.edit().putString("model", value.trim().ifBlank { "gemini-live-1" }).apply()

    var thinkingLevel: String
        get() = prefs.getString("thinking_level", "MEDIUM") ?: "MEDIUM"
        set(value) {
            val clean = value.uppercase().takeIf { it in setOf("MINIMAL", "LOW", "MEDIUM", "HIGH") } ?: "MEDIUM"
            prefs.edit().putString("thinking_level", clean).apply()
        }

    var deepBrainModel: String
        get() = prefs.getString("deep_brain_model", "gemini-helium") ?: "gemini-helium"
        set(value) = prefs.edit().putString("deep_brain_model", value.trim().ifBlank { "gemini-helium" }).apply()

    var voice: String
        get() = prefs.getString("voice", "Fola") ?: "Fola"
        set(value) = prefs.edit().putString("voice", value.trim().ifBlank { "Fola" }).apply()

    var silenceTimeoutSec: Int
        get() = prefs.getInt("silence_timeout_sec", 35).coerceIn(10, 120)
        set(value) = prefs.edit().putInt("silence_timeout_sec", value.coerceIn(10, 120)).apply()

    var systemPrompt: String
        get() = prefs.getString("system_prompt", DEFAULT_AGENT_PROMPT) ?: DEFAULT_AGENT_PROMPT
        set(value) = prefs.edit().putString("system_prompt", value.trim().ifBlank { DEFAULT_AGENT_PROMPT }).apply()

    var showSubtitles: Boolean
        get() = prefs.getBoolean("show_subtitles", true)
        set(value) = prefs.edit().putBoolean("show_subtitles", value).apply()

    var dimWhenIdle: Boolean
        get() = prefs.getBoolean("dim_when_idle", false)
        set(value) = prefs.edit().putBoolean("dim_when_idle", value).apply()

    var enableGoogleSearch: Boolean
        get() = prefs.getBoolean("enable_google_search", true)
        set(value) = prefs.edit().putBoolean("enable_google_search", value).apply()

    var volumeBoostPercent: Int
        get() = prefs.getInt("volume_boost_percent", 180).coerceIn(100, 300)
        set(value) = prefs.edit().putInt("volume_boost_percent", value.coerceIn(100, 300)).apply()

    var homelabWebhookUrl: String
        get() = prefs.getString("homelab_webhook_url", "") ?: ""
        set(value) = prefs.edit().putString("homelab_webhook_url", value.trim()).apply()

    var homelabWebhookToken: String
        get() = prefs.getString("homelab_webhook_token", "") ?: ""
        set(value) = prefs.edit().putString("homelab_webhook_token", value.trim()).apply()
}
