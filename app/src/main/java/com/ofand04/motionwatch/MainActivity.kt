package com.ofand04.motionwatch

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.VideoView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import com.ofand04.motionwatch.service.CameraMonitoringService
import com.ofand04.motionwatch.telegram.TelegramChatId
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class MainActivity : AppCompatActivity() {
    private lateinit var apiIdInput: EditText
    private lateinit var apiHashInput: EditText
    private lateinit var phoneInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var emailInput: EditText
    private lateinit var emailCodeInput: EditText
    private lateinit var channelInput: EditText
    private lateinit var audioCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var cameraStatusText: TextView
    private lateinit var motionStatusText: TextView
    private lateinit var recordingsContainer: LinearLayout
    private lateinit var cameraPreview: PreviewView
    private lateinit var previewHintText: TextView
    private var previewSurfaceProvider: Preview.SurfaceProvider? = null
    private var activePlaybackFile: File? = null
    private var pendingAction: String? = null

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val requiredGranted = result[Manifest.permission.CAMERA] == true &&
            (Build.VERSION.SDK_INT < 33 || result[Manifest.permission.POST_NOTIFICATIONS] == true)
        val action = pendingAction
        pendingAction = null
        if (requiredGranted && action != null) {
            if (audioCheck.isChecked &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                audioCheck.isChecked = false
                AppGraph.settings.putBoolean(AppSettingsKeys.AUDIO_ENABLED, false)
                toast("Microphone permission was not granted; continuing without audio")
            }
            startCameraService(action)
        } else if (action != null) {
            toast("Camera and notification permissions are required")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        restoreSettings()
        applyFullscreen()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { AppGraph.telegram.status.collect { statusText.text = it } }
                launch {
                    AppGraph.monitoringStatus.collect { state ->
                        cameraStatusText.text = state
                        val normalized = state.lowercase()
                        val liveModeActive = normalized.startsWith("connecting to telegram live") ||
                            normalized.startsWith("live streaming to telegram")
                        previewHintText.text = when {
                            liveModeActive -> "Telegram Live is using the camera.\nThe on-screen preview is currently available in motion-monitoring mode."
                            else -> "Preview is idle\nStart motion monitoring to activate the camera"
                        }
                        previewHintText.visibility = if (isMotionPreviewActive(state)) View.GONE else View.VISIBLE
                    }
                }
                launch { AppGraph.motionStatus.collect { motionStatusText.text = it } }
                launch { AppGraph.recordingRevision.collect { refreshRecordings() } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        previewSurfaceProvider?.let { CameraMonitoringService.attachPreview(it) }
    }

    override fun onStop() {
        previewSurfaceProvider?.let { CameraMonitoringService.detachPreview(it) }
        super.onStop()
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(32))
            setBackgroundColor(Color.rgb(16, 24, 32))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT))

        content.addView(TextView(this).apply {
            text = "MotionWatch"
            textSize = 30f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        content.addView(TextView(this).apply {
            text = "Camera monitoring · motion analysis · private encrypted recordings"
            textSize = 14f
            setTextColor(Color.rgb(181, 196, 203))
            setPadding(0, dp(6), 0, dp(16))
        })

        section(content, "Live camera preview")
        cameraPreview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.BLACK)
            contentDescription = "MotionWatch live camera preview"
        }
        previewSurfaceProvider = cameraPreview.surfaceProvider
        val previewFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(cameraPreview, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        previewHintText = TextView(this).apply {
            text = "Preview is idle\nStart motion monitoring to activate the camera"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(181, 196, 203))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        previewFrame.addView(previewHintText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        content.addView(previewFrame, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(210)
        ).apply { bottomMargin = dp(10) })
        content.addView(TextView(this).apply {
            text = "The preview appears while motion monitoring is active. When the app is backgrounded, the camera foreground service continues monitoring without the on-screen preview. Android 12+ displays its own camera-use privacy indicator while the camera is active."
            textSize = 12f
            setTextColor(Color.rgb(155, 173, 181))
            setPadding(0, 0, 0, dp(8))
        })

        section(content, "Telegram account")
        apiIdInput = field(content, "Telegram API ID", InputType.TYPE_CLASS_NUMBER)
        apiHashInput = field(content, "Telegram API hash", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        phoneInput = field(content, "Phone number with country code (+212…)", InputType.TYPE_CLASS_PHONE)
        channelInput = field(content, "Private channel ID (TDLib positive or Bot API -100…)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED)
        emailInput = field(content, "Recovery email (only when Telegram requests it)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        codeInput = field(content, "Telegram login code", InputType.TYPE_CLASS_NUMBER)
        passwordInput = field(content, "Telegram two-step verification password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        emailCodeInput = field(content, "Email verification code", InputType.TYPE_CLASS_TEXT)
        audioCheck = CheckBox(this).apply {
            text = "Include microphone audio (optional)"
            setTextColor(Color.WHITE)
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.rgb(36, 184, 168))
            setPadding(0, dp(10), 0, dp(10))
        }
        content.addView(audioCheck)

        addButton(content, "Save Telegram settings", true) { saveSettings() }
        addButton(content, "Send Telegram login code", false) { sendLoginCode() }
        addButton(content, "Verify login code", false) { submitCode() }
        addButton(content, "Submit two-step password", false) { submitPassword() }
        addButton(content, "Submit recovery email", false) { submitEmail() }
        addButton(content, "Verify email code", false) { submitEmailCode() }

        section(content, "Camera modes")
        content.addView(TextView(this).apply {
            text = "MotionWatch analyzes camera frames and starts recording only after movement is confirmed. Recording continues for five seconds after movement ends and is saved in encrypted segments of up to five minutes. Local recording does not require Telegram."
            textSize = 13f
            setTextColor(Color.rgb(181, 196, 203))
            setPadding(0, 0, 0, dp(12))
        })
        addButton(content, "Start motion monitoring", true) { requestCameraMode(CameraMonitoringService.ACTION_START_RECORDING) }
        addButton(content, "Start Telegram live", true) { requestCameraMode(CameraMonitoringService.ACTION_START_LIVE) }
        addButton(content, "Stop camera and live stream", false) { stopCameraService() }

        section(content, "Status")
        statusText = TextView(this).apply {
            text = "Not connected"
            textSize = 14f
            setTextColor(Color.rgb(36, 184, 168))
            setPadding(0, dp(8), 0, dp(12))
        }
        content.addView(statusText)
        content.addView(TextView(this).apply {
            text = "Live broadcasts are published to Telegram and are not end-to-end encrypted. MotionWatch does not start the camera automatically after reboot."
            textSize = 12f
            setTextColor(Color.rgb(155, 173, 181))
            setPadding(0, dp(8), 0, 0)
        })
        section(content, "Camera status")
        cameraStatusText = TextView(this).apply {
            text = AppGraph.monitoringStatus.value
            textSize = 14f
            setTextColor(Color.rgb(36, 184, 168))
            setPadding(0, dp(4), 0, dp(8))
        }
        content.addView(cameraStatusText)

        motionStatusText = TextView(this).apply {
            text = AppGraph.motionStatus.value
            textSize = 13f
            setTextColor(Color.rgb(181, 196, 203))
            setPadding(0, 0, 0, dp(12))
        }
        content.addView(motionStatusText)

        section(content, "Encrypted recordings")
        recordingsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(recordingsContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        addButton(content, "Refresh recordings", false) { refreshRecordings() }

        setContentView(root)
        refreshRecordings()
    }

    private fun refreshRecordings() {
        if (!::recordingsContainer.isInitialized) return
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { AppGraph.recordings.listRecordings() }
            }
            val recoveryResult = runCatching {
                withContext(Dispatchers.IO) { AppGraph.recordings.listRecoveryFiles() }
            }
            recordingsContainer.removeAllViews()
            val entries = result.getOrDefault(emptyList())
            if (result.isFailure) {
                val error = result.exceptionOrNull()
                recordingsContainer.addView(TextView(this@MainActivity).apply {
                    text = "Could not read encrypted recording history: ${error?.message ?: error?.javaClass?.simpleName}"
                    setTextColor(Color.rgb(255, 150, 130))
                    textSize = 13f
                })
            }
            val recoveryFiles = recoveryResult.getOrDefault(emptyList())
            if (recoveryResult.isFailure) {
                recordingsContainer.addView(TextView(this@MainActivity).apply {
                    text = "Could not inspect the private recovery folder. Existing files have not been deleted."
                    setTextColor(Color.rgb(255, 150, 130))
                    textSize = 12f
                })
            }
            if (recoveryFiles.isNotEmpty()) {
                recordingsContainer.addView(TextView(this@MainActivity).apply {
                    text = "Recovery needed: ${recoveryFiles.size} staged item(s) could not yet be safely imported. They have been retained privately instead of deleted."
                    setTextColor(Color.rgb(255, 190, 120))
                    textSize = 13f
                    setPadding(0, dp(6), 0, dp(10))
                })
                recoveryFiles.take(5).forEach { file ->
                    recordingsContainer.addView(TextView(this@MainActivity).apply {
                        text = "${file.name} · ${file.length()} bytes"
                        setTextColor(Color.rgb(181, 196, 203))
                        textSize = 11f
                    })
                }
            }
            if (entries.isEmpty() && result.isSuccess) {
                recordingsContainer.addView(TextView(this@MainActivity).apply {
                    text = "No saved recordings yet."
                    setTextColor(Color.rgb(181, 196, 203))
                    textSize = 13f
                    setPadding(0, dp(4), 0, dp(8))
                })
                return@launch
            }
            entries.forEach { entry ->
                val seconds = (entry.durationMillis / 1000L).coerceAtLeast(0L)
                val duration = String.format("%d:%02d", seconds / 60L, seconds % 60L)
                val created = DateFormat.getDateTimeInstance(
                    DateFormat.MEDIUM, DateFormat.SHORT
                ).format(Date(entry.createdAtMillis))
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setBackgroundColor(Color.rgb(27, 40, 49))
                }
                row.addView(TextView(this@MainActivity).apply {
                    text = "$created · $duration · ${if (entry.uploaded) "Uploaded to Telegram" else "Stored locally / upload pending"}"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                })
                row.addView(TextView(this@MainActivity).apply {
                    text = "Encrypted size: ${entry.encryptedBytes} bytes"
                    textSize = 11f
                    setTextColor(Color.rgb(155, 173, 181))
                    setPadding(0, dp(3), 0, dp(7))
                })
                val actions = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                actions.addView(recordingActionButton("Play") { playRecording(entry) },
                    LinearLayout.LayoutParams(0, dp(42), 1f))
                actions.addView(recordingActionButton("Delete") { confirmDeleteRecording(entry.id) },
                    LinearLayout.LayoutParams(0, dp(42), 1f))
                row.addView(actions)
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.bottomMargin = dp(8)
                recordingsContainer.addView(row, params)
            }
        }
    }

    private fun recordingActionButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(46, 64, 75)))
            setOnClickListener { action() }
        }

    private fun playRecording(entry: com.ofand04.motionwatch.storage.EncryptedRecordingStore.RecordingEntry) {
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { AppGraph.recordings.decryptForPlayback(entry.id) }
            }
            result.onSuccess { file ->
                if (isFinishing || isDestroyed) {
                    file.delete()
                    return@onSuccess
                }
                activePlaybackFile?.delete()
                activePlaybackFile = file
                val player = VideoView(this@MainActivity)
                val controller = MediaController(this@MainActivity)
                controller.setAnchorView(player)
                player.setMediaController(controller)
                val frame = FrameLayout(this@MainActivity).apply {
                    addView(player, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, dp(250)
                    ))
                }
                val dialog = AlertDialog.Builder(this@MainActivity)
                    .setTitle("Encrypted recording")
                    .setView(frame)
                    .setPositiveButton("Close", null)
                    .create()
                dialog.setOnDismissListener {
                    player.stopPlayback()
                    file.delete()
                    if (activePlaybackFile == file) activePlaybackFile = null
                }
                dialog.show()
                player.setOnPreparedListener { player.start() }
                player.setOnErrorListener { _, _, _ ->
                    toast("The recording could not be played")
                    true
                }
                player.setVideoPath(file.absolutePath)
            }.onFailure {
                toast("Could not decrypt recording: ${it.message ?: it.javaClass.simpleName}")
            }
        }
    }

    private fun confirmDeleteRecording(id: String) {
        AlertDialog.Builder(this)
            .setTitle("Delete recording?")
            .setMessage("This permanently deletes the encrypted local recording.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                WorkManager.getInstance(this@MainActivity)
                    .cancelUniqueWork("motionwatch-upload-$id")
                lifecycleScope.launch {
                    val result = runCatching {
                        withContext(Dispatchers.IO) { AppGraph.recordings.deleteRecording(id) }
                    }
                    result.onSuccess {
                        AppGraph.recordingRevision.value += 1
                        toast("Encrypted recording deleted")
                    }.onFailure {
                        toast("Could not delete recording: ${it.message ?: it.javaClass.simpleName}")
                    }
                }
            }
            .show()
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, dp(18), 0, dp(8))
        })
    }

    private fun field(parent: LinearLayout, hint: String, type: Int): EditText {
        val edit = EditText(this).apply {
            this.hint = hint
            inputType = type
            textSize = 14f
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(138, 157, 166))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(32, 46, 55))
        }
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
        params.bottomMargin = dp(8)
        parent.addView(edit, params)
        return edit
    }

    private fun addButton(parent: LinearLayout, label: String, prominent: Boolean, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(if (prominent) Color.rgb(8, 24, 29) else Color.WHITE)
            setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(
                    if (prominent) Color.rgb(36, 184, 168) else Color.rgb(46, 64, 75)
                )
            )
            setOnClickListener { action() }
        }
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        params.topMargin = dp(5)
        params.bottomMargin = dp(5)
        parent.addView(button, params)
    }

    private fun restoreSettings() {
        apiIdInput.setText(AppGraph.settings.get(AppSettingsKeys.API_ID))
        apiHashInput.setText(AppGraph.settings.get(AppSettingsKeys.API_HASH))
        phoneInput.setText(AppGraph.settings.get(AppSettingsKeys.PHONE))
        channelInput.setText(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID))
        audioCheck.isChecked = AppGraph.settings.getBoolean(AppSettingsKeys.AUDIO_ENABLED, false)
    }

    private fun saveSettings(validateTelegram: Boolean = true): Boolean {
        val apiId = apiIdInput.text.toString().trim()
        val apiHash = apiHashInput.text.toString().trim()
        val channel = channelInput.text.toString().trim()
        if (validateTelegram && apiId.isNotEmpty() && (apiId.toIntOrNull() == null || apiId.toInt() <= 0)) {
            toast("Telegram API ID must be a positive number")
            return false
        }
        if (validateTelegram && channel.isNotEmpty() && runCatching { TelegramChatId.parseChannelId(channel) }.isFailure) {
            toast("Enter a positive TDLib channel ID or a Bot API -100… channel ID")
            return false
        }
        AppGraph.settings.put(AppSettingsKeys.API_ID, apiId)
        AppGraph.settings.put(AppSettingsKeys.API_HASH, apiHash)
        AppGraph.settings.put(AppSettingsKeys.PHONE, phoneInput.text.toString().trim())
        AppGraph.settings.put(AppSettingsKeys.CHANNEL_ID, channel)
        AppGraph.settings.putBoolean(AppSettingsKeys.AUDIO_ENABLED, audioCheck.isChecked)
        val telegramConfigured = apiId.toIntOrNull()?.let { it > 0 } == true &&
            apiHash.isNotBlank() && channel.isNotBlank() &&
            runCatching { TelegramChatId.parseChannelId(channel) }.isSuccess
        toast(
            if (telegramConfigured) "Settings saved encrypted"
            else "Local settings saved encrypted · Telegram is not configured or needs correction"
        )
        return true
    }

    private fun sendLoginCode() {
        if (!saveSettings()) return
        if (apiIdInput.text.toString().trim().toIntOrNull()?.let { it > 0 } != true ||
            apiHashInput.text.toString().isBlank() || phoneInput.text.toString().isBlank()
        ) {
            toast("Enter a valid Telegram API ID, API hash, and phone number")
            return
        }
        val phone = phoneInput.text.toString().trim()
        lifecycleScope.launch {
            runCatching {
                AppGraph.telegram.initialize()
                withTimeout(30_000L) {
                    AppGraph.telegram.status.first { it.contains("enter your phone", ignoreCase = true) }
                }
                AppGraph.telegram.submitPhoneNumber(phone)
            }.onSuccess { toast("Telegram login code requested") }
                .onFailure { toast(it.message ?: "Could not request Telegram code") }
        }
    }

    private fun submitCode() {
        lifecycleScope.launch {
            runCatching { AppGraph.telegram.submitLoginCode(codeInput.text.toString()) }
                .onSuccess { toast("Login code submitted") }
                .onFailure { toast(it.message ?: "Code verification failed") }
        }
    }

    private fun submitPassword() {
        lifecycleScope.launch {
            runCatching { AppGraph.telegram.submitPassword(passwordInput.text.toString()) }
                .onSuccess { toast("Password submitted") }
                .onFailure { toast(it.message ?: "Password verification failed") }
        }
    }

    private fun submitEmail() {
        lifecycleScope.launch {
            runCatching { AppGraph.telegram.submitEmailAddress(emailInput.text.toString()) }
                .onSuccess { toast("Recovery email submitted") }
                .onFailure { toast(it.message ?: "Email submission failed") }
        }
    }

    private fun submitEmailCode() {
        lifecycleScope.launch {
            runCatching { AppGraph.telegram.submitEmailCode(emailCodeInput.text.toString()) }
                .onSuccess { toast("Email code submitted") }
                .onFailure { toast(it.message ?: "Email code verification failed") }
        }
    }

    private fun requestCameraMode(action: String) {
        // Offline motion recording must remain usable even when optional Telegram
        // fields are incomplete or invalid. Validate Telegram only for live mode.
        if (!saveSettings(validateTelegram = action == CameraMonitoringService.ACTION_START_LIVE)) return
        if (action == CameraMonitoringService.ACTION_START_LIVE && (
            apiIdInput.text.toString().trim().toIntOrNull()?.let { it > 0 } != true ||
                apiHashInput.text.toString().isBlank() || channelInput.text.toString().isBlank()
        )) {
            toast("Configure Telegram API credentials and a private channel before starting a live stream")
            return
        }
        pendingAction = action
        val required = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) required += Manifest.permission.POST_NOTIFICATIONS
        if (audioCheck.isChecked) required += Manifest.permission.RECORD_AUDIO
        val missing = required.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            pendingAction = null
            startCameraService(action)
        } else permissionRequest.launch(missing.toTypedArray())
    }

    private fun startCameraService(action: String) {
        val audioGranted = audioCheck.isChecked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val intent = Intent(this, CameraMonitoringService::class.java)
            .setAction(action)
            .putExtra(CameraMonitoringService.EXTRA_AUDIO_ENABLED, audioGranted)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopCameraService() {
        startService(Intent(this, CameraMonitoringService::class.java).setAction(CameraMonitoringService.ACTION_STOP))
    }

    private fun isMotionPreviewActive(state: String): Boolean {
        val normalized = state.lowercase()
        if (
            normalized.startsWith("stopped") ||
            normalized.startsWith("monitoring stopped") ||
            normalized.contains("failed") ||
            normalized.contains("interrupted") ||
            normalized.startsWith("could not")
        ) return false
        return normalized.startsWith("camera session bound") ||
            normalized.startsWith("monitoring ·") ||
            normalized.startsWith("movement detected") ||
            normalized.startsWith("recording active") ||
            normalized.startsWith("recording ·") ||
            normalized.startsWith("encrypted recording saved")
    }

    private fun applyFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarColor = Color.rgb(16, 24, 32)
        window.statusBarColor = Color.rgb(16, 24, 32)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        activePlaybackFile?.delete()
        activePlaybackFile = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
