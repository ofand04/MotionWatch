package com.ofand04.motionwatch.stream

import java.net.URI

/** Validates and joins Telegram's separate RTMP server URL and stream key. */
object TelegramRtmpEndpoint {
    fun build(serverUrl: String, streamKey: String): String {
        val server = serverUrl.trim()
        val key = streamKey.trim().trim('/')
        require(server.isNotBlank()) { "Enter Telegram's RTMP server URL" }
        require(key.isNotBlank()) { "Enter Telegram's RTMP stream key" }

        val uri = try {
            URI(server)
        } catch (_: Exception) {
            throw IllegalArgumentException("The RTMP server URL is not valid")
        }
        require(uri.scheme.equals("rtmp", ignoreCase = true) || uri.scheme.equals("rtmps", ignoreCase = true)) {
            "The server URL must begin with rtmp:// or rtmps://"
        }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "Enter only Telegram's server URL, without a username, query, or fragment"
        }
        require(!key.contains("\n") && !key.contains("\r") && !key.contains(" ")) {
            "The stream key must not contain spaces or line breaks"
        }
        require(!key.contains("://") && !key.contains('?') && !key.contains('#')) {
            "Enter the stream key separately from the server URL"
        }
        return server.trimEnd('/') + "/" + key
    }
}
