package com.ofand04.motionwatch.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TelegramChatIdTest {
    @Test
    fun parsesBotApiChannelId() {
        assertEquals(1234567890L, TelegramChatId.parseChannelId("-1001234567890"))
    }

    @Test
    fun acceptsPositiveTdlibChannelId() {
        assertEquals(1234567890L, TelegramChatId.parseChannelId(" 1234567890 "))
    }

    @Test
    fun rejectsNonChannelIds() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("-123456")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("9007199254740992")
        }
    }
}
