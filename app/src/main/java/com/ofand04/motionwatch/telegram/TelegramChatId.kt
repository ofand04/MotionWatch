package com.ofand04.motionwatch.telegram

/** Converts a channel identifier copied from Bot API tooling to TDLib's chat ID. */
object TelegramChatId {
    /**
     * Accepts a positive TDLib chat ID or a Bot API channel ID in the -100… form.
     * This helper intentionally rejects ordinary negative group IDs; MotionWatch targets channels.
     */
    fun parseChannelId(value: String): Long {
        val trimmed = value.trim()
        val normalized = if (trimmed.startsWith("-100")) trimmed.substring(4) else trimmed
        return normalized.toLongOrNull()
            ?.takeIf { it in 1L..MAX_TD_API_INT53 }
            ?: throw IllegalArgumentException("Enter a valid positive TDLib channel ID or a Bot API channel ID in the -100… form")
    }

    private const val MAX_TD_API_INT53 = 9_007_199_254_740_991L
}
