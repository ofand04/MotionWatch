package com.ofand04.motionwatch.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TelegramRtmpEndpointTest {
    @Test
    fun joinsSecureTelegramServerAndKey() {
        assertEquals(
            "rtmps://dc5-1.rtmp.t.me/s/secret-key",
            TelegramRtmpEndpoint.build("rtmps://dc5-1.rtmp.t.me/s/", "secret-key")
        )
    }

    @Test
    fun rejectsIncompleteOrUnsafeCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramRtmpEndpoint.build("rtmps://dc5-1.rtmp.t.me/s/", "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramRtmpEndpoint.build("https://example.com", "secret")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramRtmpEndpoint.build("rtmp://example.com/live", "key with space")
        }
    }
}
