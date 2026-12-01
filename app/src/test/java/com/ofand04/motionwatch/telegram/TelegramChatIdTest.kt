package com.ofand04.motionwatch.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TelegramChatIdTest {
    @Test
    fun preservesBotApiChannelDialogIdForTdlib() {
        assertEquals(-1001234567890L, TelegramChatId.parseChannelId("-1001234567890"))
    }

    @Test
    fun convertsRawPositiveChannelIdToNegativeTdlibChatId() {
        assertEquals(-1001234567890L, TelegramChatId.parseChannelId(" 1234567890 "))
    }

    @Test
    fun acceptsTelegramMaximumChannelDialogId() {
        assertEquals(-1997852516352L, TelegramChatId.parseChannelId("-1997852516352"))
    }

    @Test
    fun rejectsUserAndInvalidChatIds() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("-123456")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("9007199254740992")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramChatId.parseChannelId("not-a-channel")
        }
    }
}
