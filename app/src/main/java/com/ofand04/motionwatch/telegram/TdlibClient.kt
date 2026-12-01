package com.ofand04.motionwatch.telegram

import android.content.Context
import android.os.Build
import com.ofand04.motionwatch.crypto.EncryptedSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** TDLib session owner. Login uses the user's Telegram account, never a bot token. */
class TdlibClient(
    private val context: Context,
    private val settings: EncryptedSettingsStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow("Not connected")
    val status: StateFlow<String> = _status
    private val _updates = MutableSharedFlow<TdApi.Update>(replay = 32, extraBufferCapacity = 64)
    val updates: SharedFlow<TdApi.Update> = _updates.asSharedFlow()
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var nativeClient: Client? = null

    @Volatile
    private var parametersSubmitted = false

    fun initialize() {
        if (nativeClient != null || !initialized.compareAndSet(false, true)) return
        val credentials = runCatching {
            settings.get(KEY_API_ID).toIntOrNull() to settings.get(KEY_API_HASH)
        }.getOrElse { error ->
            _status.value = "Could not read encrypted Telegram settings: ${safeError(error)}"
            initialized.set(false)
            return
        }
        val apiId = credentials.first
        val apiHash = credentials.second
        if (apiId == null || apiId <= 0 || apiHash.isBlank()) {
            _status.value = "Enter your Telegram API ID and hash first"
            initialized.set(false)
            return
        }

        try {
            Client.execute(TdApi.SetLogVerbosityLevel(0))
            nativeClient = Client.create(
                { result ->
                    if (result is TdApi.Update) {
                        _updates.tryEmit(result)
                        if (result is TdApi.UpdateAuthorizationState) handleAuthorizationState(result.authorizationState)
                    }
                },
                { error -> _status.value = "TDLib update error: ${safeError(error)}" },
                { error -> _status.value = "TDLib error: ${safeError(error)}" }
            )
            _status.value = "Connecting to Telegram"
        } catch (error: Exception) {
            initialized.set(false)
            _status.value = "Could not start TDLib: ${safeError(error)}"
        }
    }

    private fun handleAuthorizationState(state: TdApi.AuthorizationState?) {
        val name = state?.javaClass?.simpleName.orEmpty()
        when (name) {
            "AuthorizationStateWaitTdlibParameters" -> {
                if (!parametersSubmitted) {
                    parametersSubmitted = true
                    scope.launch {
                        try {
                            val apiId = settings.get(KEY_API_ID).toInt()
                            val apiHash = settings.get(KEY_API_HASH)
                            val database = java.io.File(context.noBackupFilesDir, "motionwatch/tdlib/database")
                            val files = java.io.File(context.noBackupFilesDir, "motionwatch/tdlib/files")
                            database.mkdirs()
                            files.mkdirs()
                            val parameters = TdApi.SetTdlibParameters(
                                false,
                                database.absolutePath,
                                files.absolutePath,
                                settings.getOrCreateDatabaseKey(),
                                true,
                                true,
                                true,
                                false,
                                apiId,
                                apiHash,
                                Locale.getDefault().toLanguageTag().ifBlank { "en" },
                                Build.MODEL.ifBlank { "Android" },
                                Build.VERSION.RELEASE.orEmpty(),
                                "MotionWatch/0.1.3"
                            )
                            // TDLib publishes the next authorization state itself. Do not
                            // overwrite a fast AuthorizationStateReady update here; doing so
                            // made returning users look logged out after reopening the app.
                            send(parameters)
                        } catch (error: Exception) {
                            parametersSubmitted = false
                            _status.value = "TDLib setup failed: ${safeError(error)}"
                        }
                    }
                }
            }
            "AuthorizationStateWaitPhoneNumber" -> _status.value = "Enter your Telegram phone number"
            "AuthorizationStateWaitCode" -> _status.value = "Enter the Telegram login code"
            "AuthorizationStateWaitPassword" -> _status.value = "Enter your Telegram two-step verification password"
            "AuthorizationStateWaitEmailAddress" -> _status.value = "Enter the recovery email address requested by Telegram"
            "AuthorizationStateWaitEmailCode" -> _status.value = "Enter the email verification code"
            "AuthorizationStateWaitOtherDeviceConfirmation" -> _status.value = "Confirm the login on your other Telegram device"
            "AuthorizationStateReady" -> _status.value = "Telegram account authorized"
            "AuthorizationStateLoggingOut", "AuthorizationStateClosing" -> _status.value = "Telegram session closing"
            "AuthorizationStateClosed" -> {
                _status.value = "Telegram session closed"
                nativeClient = null
                initialized.set(false)
                parametersSubmitted = false
            }
            else -> if (name.isNotBlank()) _status.value = "Telegram: ${name.removePrefix("AuthorizationState")}"
        }
    }

    suspend fun submitPhoneNumber(phone: String) {
        require(phone.trim().startsWith("+")) { "Enter the phone number with its country code, for example +212…" }
        sendDynamic("SetAuthenticationPhoneNumber", phone.trim(), null)
    }

    suspend fun submitLoginCode(code: String) {
        require(code.isNotBlank())
        sendDynamic("CheckAuthenticationCode", code.trim())
    }

    suspend fun submitPassword(password: String) {
        require(password.isNotBlank())
        sendDynamic("CheckAuthenticationPassword", password)
    }

    suspend fun submitEmailAddress(email: String) {
        require(email.contains('@'))
        sendDynamic("SetAuthenticationEmailAddress", email.trim())
    }

    suspend fun submitEmailCode(code: String) {
        val codeObject = createApiObject("EmailAddressAuthenticationCode", code.trim())
        sendDynamic("CheckAuthenticationEmailCode", codeObject)
    }

    suspend fun awaitReady(timeoutMillis: Long = 120_000L) {
        initialize()
        withTimeout(timeoutMillis) { status.first { it == "Telegram account authorized" } }
    }

    data class RtmpCredentials(val groupCallId: Int, val endpoint: String)

    suspend fun createRtmpLive(chatId: Long, title: String = "MotionWatch") : RtmpCredentials {
        awaitReady()
        val call = sendDynamic("CreateVideoChat", chatId, title, 0, true)
        val groupCallId = readLong(call, "id").toInt()
        try {
            val credentials = sendDynamic("GetVideoChatRtmpUrl", chatId)
            val baseUrl = readString(credentials, "url")
            val streamKey = readString(credentials, "streamKey", "stream_key")
            require(baseUrl.startsWith("rtmp://") || baseUrl.startsWith("rtmps://")) {
                "Telegram returned an unsupported RTMP endpoint"
            }
            require(streamKey.isNotBlank()) { "Telegram returned an empty RTMP stream key" }
            val endpoint = baseUrl.trimEnd('/') + "/" + streamKey.trimStart('/')
            return RtmpCredentials(groupCallId, endpoint)
        } catch (error: Exception) {
            runCatching { sendDynamic("EndGroupCall", groupCallId) }
            throw error
        }
    }

    suspend fun endGroupCall(groupCallId: Int) {
        if (groupCallId > 0 && nativeClient != null) sendDynamic("EndGroupCall", groupCallId)
    }

    /** Logs out this TDLib session without deleting its database or settings. */
    suspend fun logOut() {
        val current = nativeClient ?: run {
            _status.value = "Telegram is not connected"
            return
        }
        check(current === nativeClient) { "Telegram client changed; retry logout" }
        sendDynamic("LogOut")
        withTimeout(30_000L) { status.first { it == "Telegram session closed" } }
    }

    /**
     * Sends a motion-triggered JPEG to the configured channel. The caller owns and
     * deletes the temporary file only after this method returns or throws.
     */
    suspend fun sendPhoto(chatId: Long, jpegFile: java.io.File, width: Int, height: Int, caption: String) {
        awaitReady()
        require(jpegFile.isFile && jpegFile.length() in 1..(10L * 1024L * 1024L)) {
            "Motion snapshot is missing, empty, or larger than Telegram's 10 MB limit"
        }
        require(width > 0 && height > 0 && width <= 10_000 && height <= 10_000) {
            "Motion snapshot dimensions are not supported"
        }

        val inputFile = createApiObject("InputFileLocal", jpegFile.absolutePath)
        val formattedText = createFormattedText(caption)
        val photoContent = createPhotoContent(inputFile, formattedText, width, height)
        val message = sendDynamicMessage(chatId, photoContent)
        val localMessageId = readLong(message, "id")
        val result = withTimeout(10 * 60 * 1000L) {
            updates.first { update ->
                val simple = update.javaClass.simpleName
                (simple == "UpdateMessageSendSucceeded" || simple == "UpdateMessageSendFailed") &&
                    runCatching { readLong(update, "oldMessageId", "old_message_id") }.getOrNull() == localMessageId
            }
        }
        when (result.javaClass.simpleName) {
            "UpdateMessageSendSucceeded" -> Unit
            "UpdateMessageSendFailed" -> {
                val error = readField(result, "error")
                val messageText = error?.let { runCatching { readString(it, "message") }.getOrNull() }
                    ?: "Telegram reported that the motion snapshot upload failed"
                throw IllegalStateException(sanitizeMessage(messageText))
            }
            else -> throw IllegalStateException("Unexpected Telegram photo upload response")
        }
    }

    private fun createFormattedText(text: String): Any {
        val entityClass = Class.forName("org.drinkless.tdlib.TdApi\$TextEntity")
        val entities = java.lang.reflect.Array.newInstance(entityClass, 0)
        return createApiObject("FormattedText", text, entities)
    }

    private fun createPhotoContent(inputFile: Any, formattedText: Any, width: Int, height: Int): Any {
        val photoClass = Class.forName("org.drinkless.tdlib.TdApi\$InputMessagePhoto")
        val constructor = photoClass.constructors.firstOrNull { candidate ->
            candidate.parameterTypes.isNotEmpty() && candidate.parameterTypes[0].isAssignableFrom(inputFile.javaClass) &&
                candidate.parameterTypes.any { it.isAssignableFrom(formattedText.javaClass) }
        } ?: throw IllegalStateException("The installed TDLib build has no compatible InputMessagePhoto constructor")

        var integerIndex = 0
        var inputFileUsed = false
        val arguments = Array<Any?>(constructor.parameterTypes.size) { index ->
            val parameter = constructor.parameterTypes[index]
            when {
                parameter.isAssignableFrom(inputFile.javaClass) && !inputFileUsed -> {
                    inputFileUsed = true
                    inputFile
                }
                parameter.isAssignableFrom(formattedText.javaClass) -> formattedText
                parameter.isArray && parameter.componentType == Integer.TYPE -> intArrayOf()
                parameter == Integer.TYPE || parameter == Integer::class.java -> when (integerIndex++) {
                    0 -> width
                    1 -> height
                    else -> 0
                }
                parameter == java.lang.Boolean.TYPE || parameter == java.lang.Boolean::class.java -> false
                else -> null
            }
        }
        return constructor.newInstance(*arguments)
    }

    private suspend fun sendDynamicMessage(chatId: Long, content: Any): TdApi.Object {
        val messageClass = Class.forName("org.drinkless.tdlib.TdApi\$SendMessage")
        val constructor = messageClass.constructors.firstOrNull { candidate ->
            candidate.parameterTypes.isNotEmpty() &&
                (candidate.parameterTypes[0] == java.lang.Long.TYPE || candidate.parameterTypes[0] == java.lang.Long::class.java) &&
                candidate.parameterTypes.any { it.isAssignableFrom(content.javaClass) }
        } ?: throw IllegalStateException("The installed TDLib build has no compatible SendMessage constructor")
        val parameters = constructor.parameterTypes
        val contentIndex = parameters.indexOfFirst { it.isAssignableFrom(content.javaClass) }
        val arguments = Array<Any?>(parameters.size) { index ->
            when {
                index == 0 -> chatId
                index == contentIndex -> content
                parameters[index] == java.lang.Long.TYPE || parameters[index] == java.lang.Long::class.java -> 0L
                parameters[index] == java.lang.Integer.TYPE || parameters[index] == java.lang.Integer::class.java -> 0
                parameters[index] == java.lang.Boolean.TYPE || parameters[index] == java.lang.Boolean::class.java -> false
                else -> null
            }
        }
        @Suppress("UNCHECKED_CAST")
        return send(constructor.newInstance(*arguments) as TdApi.Function<TdApi.Object>)
    }

    private suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T =
        suspendCancellableCoroutine { continuation ->
            val current = nativeClient
            if (current == null) {
                continuation.resumeWithException(IllegalStateException("TDLib has not been initialized"))
                return@suspendCancellableCoroutine
            }
            try {
                current.send(function) { result ->
                    if (continuation.isActive) {
                        when (result) {
                            is TdApi.Error -> continuation.resumeWithException(
                                IllegalStateException("Telegram error ${result.code}: ${result.message}")
                            )
                            else -> {
                                @Suppress("UNCHECKED_CAST")
                                continuation.resume(result as T)
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    private suspend fun sendDynamic(name: String, vararg arguments: Any?): TdApi.Object {
        @Suppress("UNCHECKED_CAST")
        val function = createApiObject(name, *arguments) as TdApi.Function<TdApi.Object>
        return send(function)
    }

    private fun createApiObject(name: String, vararg arguments: Any?): Any {
        val className = "org.drinkless.tdlib.TdApi\$$name"
        val apiClass = Class.forName(className)
        val constructor = apiClass.constructors.firstOrNull { candidate ->
            candidate.parameterTypes.size == arguments.size &&
                candidate.parameterTypes.indices.all { index -> accepts(candidate.parameterTypes[index], arguments[index]) }
        } ?: throw IllegalStateException("The installed TDLib build does not expose $name with the expected parameters")
        return constructor.newInstance(*arguments)
    }

    private fun accepts(parameter: Class<*>, argument: Any?): Boolean {
        if (argument == null) return !parameter.isPrimitive
        val expected = when (parameter) {
            java.lang.Long.TYPE -> java.lang.Long::class.java
            java.lang.Integer.TYPE -> java.lang.Integer::class.java
            java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
            java.lang.Float.TYPE -> java.lang.Float::class.java
            java.lang.Double.TYPE -> java.lang.Double::class.java
            else -> parameter
        }
        return expected.isAssignableFrom(argument.javaClass)
    }

    private fun readLong(target: Any, vararg names: String): Long =
        (readField(target, *names) as? Number)?.toLong()
            ?: throw IllegalStateException("TDLib response did not contain ${names.first()}")

    private fun readString(target: Any, vararg names: String): String =
        readField(target, *names) as? String
            ?: throw IllegalStateException("TDLib response did not contain ${names.first()}")

    private fun readField(target: Any, vararg names: String): Any? {
        val wanted = names.map { it.replace("_", "").lowercase(Locale.ROOT) }.toSet()
        val field = target.javaClass.fields.firstOrNull {
            Modifier.isPublic(it.modifiers) && it.name.replace("_", "").lowercase(Locale.ROOT) in wanted
        }
        return field?.get(target)
    }

    private fun safeError(error: Throwable): String = sanitizeMessage(error.message ?: error.javaClass.simpleName)

    private fun sanitizeMessage(message: String): String = message
        .replace(Regex("(?i)(phone|code|password|hash|key)=\\S+"), "$1=[hidden]")
        .replace(Regex("(?i)rtmps?://\\S+"), "[RTMP endpoint hidden]")
        .take(180)

    companion object {
        private const val KEY_API_ID = "telegram_api_id"
        private const val KEY_API_HASH = "telegram_api_hash"
    }
}
