package com.sixgod.geminidesk

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AgentMemoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("gemini_agent_memory", Context.MODE_PRIVATE)
    private val lock = Any()

    fun saveMemory(category: String, content: String): String {
        val clean = content.trim()
        if (clean.isEmpty()) return "空内容，未保存"
        val cat = category.trim().ifBlank { "fact" }
        synchronized(lock) {
            val arr = loadArray("memories")
            // Deduplicate identical content
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("content").equals(clean, ignoreCase = true)) {
                    obj.put("category", cat)
                    obj.put("ts", nowStr())
                    saveArray("memories", arr)
                    return "已更新记忆: [$cat] $clean"
                }
            }
            val item = JSONObject()
                .put("category", cat)
                .put("content", clean)
                .put("ts", nowStr())
            arr.put(item)
            // Keep latest 60 durable memories
            val trimmed = if (arr.length() > 60) {
                val next = JSONArray()
                for (i in arr.length() - 60 until arr.length()) next.put(arr.get(i))
                next
            } else arr
            saveArray("memories", trimmed)
            return "已永久记住: [$cat] $clean"
        }
    }

    fun listMemories(category: String? = null): String {
        synchronized(lock) {
            val arr = loadArray("memories")
            if (arr.length() == 0) return "当前没有任何长期记忆。"
            val filter = category?.trim()?.takeIf { it.isNotEmpty() && it != "all" }
            val sb = StringBuilder()
            var count = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cat = o.optString("category", "fact")
                if (filter != null && !cat.equals(filter, ignoreCase = true)) continue
                count++
                sb.append("$count. [$cat] ${o.optString("content")} (${o.optString("ts")})\n")
            }
            return if (count == 0) "分类 [$filter] 下暂无记忆。" else sb.toString().trim()
        }
    }

    fun deleteMemory(keyword: String): String {
        val kw = keyword.trim()
        if (kw.isEmpty()) return "请提供要删除的关键词"
        synchronized(lock) {
            val arr = loadArray("memories")
            val next = JSONArray()
            var removed = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("content").contains(kw, ignoreCase = true)) {
                    removed++
                } else {
                    next.put(o)
                }
            }
            saveArray("memories", next)
            return if (removed > 0) "已删除 $removed 条包含「$kw」的记忆。" else "未找到包含「$kw」的记忆。"
        }
    }

    fun recordRecentTurn(role: String, text: String) {
        val clean = text.trim()
        if (clean.length < 2) return
        synchronized(lock) {
            val arr = loadArray("recent_turns")
            arr.put(JSONObject().put("role", role).put("text", clean.take(260)).put("ts", nowStr()))
            val trimmed = if (arr.length() > 8) {
                val next = JSONArray()
                for (i in arr.length() - 8 until arr.length()) next.put(arr.get(i))
                next
            } else arr
            saveArray("recent_turns", trimmed)
        }
    }

    fun buildMemoryPromptBlock(): String {
        val sb = StringBuilder()
        sb.append("\n\n【当前本地时间】").append(nowFullStr())
        synchronized(lock) {
            val mems = loadArray("memories")
            if (mems.length() > 0) {
                sb.append("\n\n【用户长期记忆与待办（跨会话持久）】\n")
                for (i in 0 until mems.length()) {
                    val o = mems.optJSONObject(i) ?: continue
                    sb.append("- [").append(o.optString("category", "fact")).append("] ")
                        .append(o.optString("content")).append("\n")
                }
            }
            val recent = loadArray("recent_turns")
            if (recent.length() > 0) {
                sb.append("\n【最近对话上下文（断连续接）】\n")
                for (i in 0 until recent.length()) {
                    val o = recent.optJSONObject(i) ?: continue
                    sb.append(o.optString("role")).append(": ").append(o.optString("text")).append("\n")
                }
            }
        }
        return sb.toString()
    }

    fun clearAll() {
        synchronized(lock) {
            prefs.edit().remove("memories").remove("recent_turns").apply()
        }
    }

    fun memoryCount(): Int = synchronized(lock) { loadArray("memories").length() }

    private fun loadArray(key: String): JSONArray {
        val raw = prefs.getString(key, null) ?: return JSONArray()
        return try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
    }

    private fun saveArray(key: String, arr: JSONArray) {
        prefs.edit().putString(key, arr.toString()).apply()
    }

    private fun nowStr(): String = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
    private fun nowFullStr(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss (EEEE)", Locale.CHINA).format(Date())
}
