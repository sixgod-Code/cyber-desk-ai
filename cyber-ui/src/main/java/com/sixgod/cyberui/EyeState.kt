package com.sixgod.cyberui

enum class EyeState {
    IDLE,
    WAKING,
    LISTENING,
    THINKING,
    SPEAKING,
    HAPPY,
    PAIRING,
    ERROR
}

data class EyeTheme(
    val primaryColor: Int,
    val glowColor: Int,
    val accentColor: Int,
    val errorColor: Int
) {
    companion object {
        val GEMINI_CYAN = EyeTheme(
            primaryColor = 0xFF00E5FF.toInt(),
            glowColor = 0x5500E5FF.toInt(),
            accentColor = 0xFF4FC3F7.toInt(),
            errorColor = 0xFFFF7043.toInt()
        )
        val MUSE_VIOLET = EyeTheme(
            primaryColor = 0xFFA78BFA.toInt(),
            glowColor = 0x55A78BFA.toInt(),
            accentColor = 0xFF34D399.toInt(),
            errorColor = 0xFFFF7043.toInt()
        )
    }
}
