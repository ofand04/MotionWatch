package com.ofand04.motionwatch.telegram

/** Converts channel identifiers into the negative chat_id format consumed by TDLib. */
object TelegramChatId {
    private const val CHANNEL_ID_OFFSET = 1_000_000_000_000L
    private const val MAX_CHANNEL_ID = 997_852_516_352L

    /**
     * Accepts a negative Bot API channel dialog ID or a raw positive MTProto
     * supergroup/channel ID. TDLib methods that accept chat_id need the negative
     * dialog ID, not the positive supergroup_id.
     */
    fun parseChannelId(value: String): Long {
        val trimmed = value.trim()
        val supplied = trimmed.toLongOrNull()
            ?: throw IllegalArgumentException("Enter a Telegram channel ID")

        val minimumDialogId = -(CHANNEL_ID_OFFSET + MAX_CHANNEL_ID)
        val maximumDialogId = -(CHANNEL_ID_OFFSET + 1L)
        if (supplied in minimumDialogId..maximumDialogId) {
            // Telegram's Bot API dialog ID is already the negative TDLib chat_id.
            return supplied
        }

        require(supplied in 1L..MAX_CHANNEL_ID) {
            "Enter a Telegram channel ID (negative Bot API ID or positive MTProto ID)"
        }
        return -(CHANNEL_ID_OFFSET + supplied)
    }
}
