package com.sixgod.geminidesk

import android.content.Context

class GeminiConfig(context: Context) {
    private val prefs = context.getSharedPreferences("gemini_desk_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(value) = prefs.edit().putString("api_key", value.trim()).apply()

    var model: String
        get() = prefs.getString("model", "gemini-live-1") ?: "gemini-live-1"
        set(value) = prefs.edit().putString("model", value.trim().ifBlank { "gemini-live-1" }).apply()

    var voice: String
        get() = prefs.getString("voice", "Fola") ?: "Fola"
        set(value) = prefs.edit().putString("voice", value.trim().ifBlank { "Fola" }).apply()

    var silenceTimeoutSec: Int
        get() = prefs.getInt("silence_timeout_sec", 25).coerceIn(10, 120)
        set(value) = prefs.edit().putInt("silence_timeout_sec", value.coerceIn(10, 120)).apply()

    var systemPrompt: String
        get() = prefs.getString(
            "system_prompt",
            "你是一个放在桌面上的极简赛博智能伴侣。请用自然、简洁、口语化的中文回复，每次回答控制在1到3句话内，适合语音对话。"
        ) ?: ""
        set(value) = prefs.edit().putString("system_prompt", value.trim()).apply()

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
}
