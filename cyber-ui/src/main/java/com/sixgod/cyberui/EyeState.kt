package com.sixgod.cyberui

enum class EyeState {
    IDLE,
    WAKING,
    LISTENING,
    THINKING,
    SPEAKING,
    HAPPY,
    LOVE,
    SURPRISED,
    CURIOUS,
    WINK,
    SLEEPY,
    CONFUSED,
    PAIRING,
    ERROR
}

data class EyeTheme(
    val primaryColor: Int,
    val glowColor: Int,
    val accentColor: Int,
    val blushColor: Int,
    val loveColor: Int,
    val errorColor: Int
) {
    companion object {
        val GEMINI_CYAN = EyeTheme(
            primaryColor = 0xFF00E5FF.toInt(),
            glowColor = 0x5500E5FF.toInt(),
            accentColor = 0xFF4FC3F7.toInt(),
            blushColor = 0xFFFF6EA8.toInt(),
            loveColor = 0xFFFF5C93.toInt(),
            errorColor = 0xFFFF7043.toInt()
        )
        val MUSE_VIOLET = EyeTheme(
            primaryColor = 0xFFA78BFA.toInt(),
            glowColor = 0x55A78BFA.toInt(),
            accentColor = 0xFF34D399.toInt(),
            blushColor = 0xFFFF7EB6.toInt(),
            loveColor = 0xFFFF5C93.toInt(),
            errorColor = 0xFFFF7043.toInt()
        )
    }
}

object EmotionDetector {
    private val loveKeywords = listOf("爱你", "喜欢你", "么么", "抱抱", "晚安", "love you", "sweet dreams")
    private val happyKeywords = listOf("哈哈", "太棒", "恭喜", "开心", "太好了", "不错", "awesome", "great!", "haha")
    private val surprisedKeywords = listOf("天哪", "真的吗", "居然", "哇", "不可思议", "whoa", "wow", "amazing")
    private val confusedKeywords = listOf("抱歉", "不好意思", "没听清", "不确定", "sorry", "not sure")

    fun detectReaction(text: String): EyeState? {
        val lower = text.lowercase()
        return when {
            loveKeywords.any { lower.contains(it) } -> EyeState.LOVE
            happyKeywords.any { lower.contains(it) } -> EyeState.HAPPY
            surprisedKeywords.any { lower.contains(it) } -> EyeState.SURPRISED
            confusedKeywords.any { lower.contains(it) } -> EyeState.CONFUSED
            else -> null
        }
    }
}
