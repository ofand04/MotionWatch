package com.ofand04.motionwatch

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.ofand04.motionwatch.motion.MotionDetectionOverlayView
import com.ofand04.motionwatch.service.CameraMonitoringService
import com.ofand04.motionwatch.stream.TelegramRtmpEndpoint
import com.ofand04.motionwatch.telegram.TelegramChatId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Telegram-inspired three-tab UI. All credentials remain in the encrypted settings store. */
class MainActivity : AppCompatActivity() {
    private lateinit var pageHost: FrameLayout
    private lateinit var cameraPage: View
    private lateinit var telegramPage: View
    private lateinit var activityPage: View
    private lateinit var tabCamera: TextView
    private lateinit var tabTelegram: TextView
    private lateinit var tabActivity: TextView

    private lateinit var apiIdInput: EditText
    private lateinit var apiHashInput: EditText
    private lateinit var phoneInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var emailInput: EditText
    private lateinit var emailCodeInput: EditText
    private lateinit var channelInput: EditText
    private lateinit var serverUrlInput: EditText
    private lateinit var streamKeyInput: EditText
    private lateinit var audioCheck: CheckBox

    private lateinit var cameraPreview: PreviewView
    private lateinit var detectionOverlay: MotionDetectionOverlayView
    private lateinit var previewHint: TextView
    private lateinit var cameraStatus: TextView
    private lateinit var motionStatus: TextView
    private lateinit var telegramStatus: TextView
    private lateinit var activityStatus: TextView
    private lateinit var snapshotStatus: TextView
    private var previewSurfaceProvider: Preview.SurfaceProvider? = null
    private var pendingAction: String? = null

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val cameraGranted = result[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
            result[Manifest.permission.POST_NOTIFICATIONS] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val action = pendingAction
        pendingAction = null
        if (cameraGranted && notificationsGranted && action != null) {
            if (audioCheck.isChecked && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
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
        configureWindow()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { AppGraph.telegram.status.collect { state ->
                    telegramStatus.text = state
                    activityStatus.text = "Telegram: $state"
                } }
                launch { AppGraph.monitoringStatus.collect { state ->
                    cameraStatus.text = state
                    activityStatus.text = "Camera: $state\nMotion: ${AppGraph.motionStatus.value}"
                    previewHint.visibility = if (state.startsWith("Monitoring", true) || state.startsWith("Movement", true)) View.GONE else View.VISIBLE
                    if (state.contains("live streaming", true) || state.contains("connecting to telegram live", true)) {
                        previewHint.text = "Live stream is using the camera.\nOpen your Telegram channel to view the broadcast."
                    } else {
                        previewHint.text = "Camera preview is idle\nStart detection to activate the camera"
                    }
                } }
                launch { AppGraph.motionStatus.collect { state ->
                    motionStatus.text = state
                    activityStatus.text = "Camera: ${AppGraph.monitoringStatus.value}\nMotion: $state"
                    val active = state.startsWith("Movement detected", true)
                    detectionOverlay.update(AppGraph.motionBoxes.value, AppGraph.motionPercentage.value, active)
                } }
                launch { AppGraph.motionBoxes.collect { boxes ->
                    val active = AppGraph.motionStatus.value.startsWith("Movement detected", true)
                    detectionOverlay.update(boxes, AppGraph.motionPercentage.value, active)
                } }
                launch { AppGraph.motionPercentage.collect { percent ->
                    val active = AppGraph.motionStatus.value.startsWith("Movement detected", true)
                    detectionOverlay.update(AppGraph.motionBoxes.value, percent, active)
                } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        previewSurfaceProvider?.let(CameraMonitoringService::attachPreview)
    }

    override fun onStop() {
        previewSurfaceProvider?.let(CameraMonitoringService::detachPreview)
        super.onStop()
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BACKGROUND)
        }
        root.addView(buildTopBar(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58)))
        pageHost = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BACKGROUND)
        }
        root.addView(pageHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        cameraPage = buildCameraPage()
        telegramPage = buildTelegramPage()
        activityPage = buildActivityPage()
        pageHost.addView(cameraPage)
        pageHost.addView(telegramPage)
        pageHost.addView(activityPage)
        root.addView(buildBottomTabs(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64)))
        setContentView(root)
        showTab(TAB_CAMERA)
    }

    private fun buildTopBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), 0, dp(12), 0)
        setBackgroundColor(COLOR_TOPBAR)
        val mark = TextView(this@MainActivity).apply {
            text = "M"
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(COLOR_ACCENT, 50)
        }
        addView(mark, LinearLayout.LayoutParams(dp(38), dp(38)))
        val titleBox = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        titleBox.addView(label("MotionWatch", 18f, Color.WHITE, true))
        titleBox.addView(label("Camera security", 11f, COLOR_MUTED))
        addView(titleBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val menu = TextView(this@MainActivity).apply {
            text = "⋮"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { showOverflowMenu(this) }
        }
        addView(menu, LinearLayout.LayoutParams(dp(44), dp(48)))
    }

    private fun buildBottomTabs(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setBackgroundColor(COLOR_TOPBAR)
        setPadding(dp(6), dp(5), dp(6), dp(5))
        tabCamera = tab("◉", "Camera") { showTab(TAB_CAMERA) }
        tabTelegram = tab("➤", "Telegram") { showTab(TAB_TELEGRAM) }
        tabActivity = tab("≡", "Activity") { showTab(TAB_ACTIVITY) }
        addView(tabCamera, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        addView(tabTelegram, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        addView(tabActivity, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
    }

    private fun tab(icon: String, title: String, action: () -> Unit): TextView = TextView(this).apply {
        text = "$icon\n$title"
        gravity = Gravity.CENTER
        textSize = 12f
        setTextColor(COLOR_MUTED)
        setOnClickListener { action() }
    }

    private fun showTab(tab: Int) {
        cameraPage.visibility = if (tab == TAB_CAMERA) View.VISIBLE else View.GONE
        telegramPage.visibility = if (tab == TAB_TELEGRAM) View.VISIBLE else View.GONE
        activityPage.visibility = if (tab == TAB_ACTIVITY) View.VISIBLE else View.GONE
        val selected = COLOR_ACCENT
        tabCamera.setTextColor(if (tab == TAB_CAMERA) selected else COLOR_MUTED)
        tabTelegram.setTextColor(if (tab == TAB_TELEGRAM) selected else COLOR_MUTED)
        tabActivity.setTextColor(if (tab == TAB_ACTIVITY) selected else COLOR_MUTED)
    }

    private fun buildCameraPage(): View {
        val content = verticalPage()
        content.addView(sectionTitle("Camera", "Live preview and motion detection"))
        val frame = FrameLayout(this).apply {
            background = rounded(Color.BLACK, 16)
            clipToOutline = true
        }
        cameraPreview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.BLACK)
            contentDescription = "MotionWatch camera preview"
        }
        previewSurfaceProvider = cameraPreview.surfaceProvider
        frame.addView(cameraPreview, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(230)))
        detectionOverlay = MotionDetectionOverlayView(this)
        frame.addView(detectionOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(230)))
        previewHint = TextView(this).apply {
            text = "Camera preview is idle\nStart detection to activate the camera"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(22), dp(10), dp(22), dp(10))
            setBackgroundColor(Color.argb(145, 0, 0, 0))
        }
        frame.addView(previewHint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(230)))
        content.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(230)).apply { bottomMargin = dp(12) })
        content.addView(statusCard("Session", "Waiting", { cameraStatus = it }))
        content.addView(statusCard("Motion detection", "Waiting for camera", { motionStatus = it }))

        button(content, "Start motion detection", true) {
            requestCameraMode(CameraMonitoringService.ACTION_START_MONITORING)
        }
        button(content, "Start Telegram live stream", false) {
            requestCameraMode(CameraMonitoringService.ACTION_START_LIVE)
        }
        button(content, "Stop detection / live stream", false) { stopCameraService() }
        content.addView(label("Motion boxes are shown on the live stream when movement is detected. A dated snapshot is sent to the configured channel.", 12f, COLOR_MUTED).apply {
            setPadding(dp(4), dp(12), dp(4), dp(8))
        })
        return wrapPage(content)
    }

    private fun buildTelegramPage(): View {
        val content = verticalPage()
        content.addView(sectionTitle("Telegram", "Account, destination and live-stream setup"))
        val stateCard = card()
        telegramStatus = label(AppGraph.telegram.status.value, 13f, COLOR_ACCENT, true)
        telegramStatus.setPadding(dp(14), dp(13), dp(14), dp(13))
        stateCard.addView(telegramStatus)
        content.addView(stateCard)

        content.addView(sectionTitle("Account", "Credentials are encrypted on this device"))
        apiIdInput = field("API ID", InputType.TYPE_CLASS_NUMBER)
        apiHashInput = field("API Hash", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        phoneInput = field("Phone number, e.g. +212…", InputType.TYPE_CLASS_PHONE)
        content.addView(apiIdInput)
        content.addView(apiHashInput)
        content.addView(phoneInput)
        button(content, "Save Telegram settings", true) { saveSettings() }
        button(content, "Request login code", false) { sendLoginCode() }

        content.addView(sectionTitle("Authentication", "Only fill the field requested by Telegram"))
        codeInput = field("Login code", InputType.TYPE_CLASS_NUMBER)
        passwordInput = field("Two-step verification password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        emailInput = field("Recovery email address", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        emailCodeInput = field("Email verification code", InputType.TYPE_CLASS_NUMBER)
        content.addView(codeInput)
        button(content, "Submit login code", false) { submitCode() }
        content.addView(passwordInput)
        button(content, "Submit two-step password", false) { submitPassword() }
        content.addView(emailInput)
        button(content, "Submit recovery email", false) { submitEmail() }
        content.addView(emailCodeInput)
        button(content, "Submit email code", false) { submitEmailCode() }

        content.addView(sectionTitle("Destination channel", "Use the private channel ID beginning with -100"))
        channelInput = field("Private channel ID (-100…)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED)
        content.addView(channelInput)

        content.addView(sectionTitle("Telegram live stream", "From your channel, choose Stream with another app"))
        serverUrlInput = field("RTMP Server URL (rtmp:// or rtmps://)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        streamKeyInput = field("RTMP Stream Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        content.addView(serverUrlInput)
        content.addView(streamKeyInput)
        audioCheck = CheckBox(this).apply {
            text = "Include microphone audio"
            textSize = 14f
            setTextColor(COLOR_TEXT)
            buttonTintList = android.content.res.ColorStateList.valueOf(COLOR_ACCENT)
            setPadding(dp(2), dp(5), 0, dp(7))
        }
        content.addView(audioCheck)
        button(content, "Save channel and stream settings", true) { saveSettings() }
        button(content, "Log out Telegram account", false) { confirmLogout() }
        content.addView(label("Keep your API Hash and RTMP Stream Key private. The app never displays them in status messages.", 12f, COLOR_MUTED).apply {
            setPadding(dp(4), dp(12), dp(4), dp(22))
        })
        return wrapPage(content)
    }

    private fun buildActivityPage(): View {
        val content = verticalPage()
        content.addView(sectionTitle("Activity", "Current session and detection status"))
        activityStatus = label("Camera: ${AppGraph.monitoringStatus.value}\nMotion: ${AppGraph.motionStatus.value}", 14f, COLOR_TEXT)
        val card = card()
        card.addView(activityStatus)
        content.addView(card)
        snapshotStatus = label("Motion snapshots are sent to the selected Telegram channel during live streaming.", 13f, COLOR_MUTED)
        content.addView(snapshotStatus)
        button(content, "Open Telegram settings", false) { showTab(TAB_TELEGRAM) }
        button(content, "Back to camera", false) { showTab(TAB_CAMERA) }
        content.addView(label("Local video recording and the local recordings library have been removed. Motion screenshots are temporary and deleted after Telegram confirms upload.", 12f, COLOR_MUTED).apply {
            setPadding(dp(4), dp(20), dp(4), dp(16))
        })
        return wrapPage(content)
    }

    private fun verticalPage() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(22))
    }

    private fun wrapPage(content: View): View = ScrollView(this).apply {
        isFillViewport = true
        clipToPadding = false
        addView(content)
    }

    private fun sectionTitle(title: String, subtitle: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), dp(12), dp(2), dp(9))
        addView(label(title, 19f, COLOR_TEXT, true))
        addView(label(subtitle, 12f, COLOR_MUTED).apply { setPadding(0, dp(3), 0, 0) })
    }

    private fun statusCard(title: String, value: String, assign: (TextView) -> Unit): View {
        val box = card()
        box.orientation = LinearLayout.VERTICAL
        box.addView(label(title.uppercase(), 10f, COLOR_MUTED, true))
        val valueText = label(value, 13f, COLOR_ACCENT, true).apply {
            tag = if (title == "Session") "camera_status" else "motion_status"
            setPadding(0, dp(4), 0, 0)
        }
        assign(valueText)
        box.addView(valueText)
        return box
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(COLOR_CARD, 14)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        params.bottomMargin = dp(10)
        layoutParams = params
    }

    private fun field(hintText: String, type: Int): EditText = EditText(this).apply {
        hint = hintText
        inputType = type
        textSize = 14f
        setSingleLine(true)
        setTextColor(COLOR_TEXT)
        setHintTextColor(COLOR_MUTED)
        setPadding(dp(13), dp(8), dp(13), dp(8))
        background = rounded(COLOR_FIELD, 11)
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
        params.bottomMargin = dp(8)
        layoutParams = params
    }

    private fun button(parent: LinearLayout, title: String, prominent: Boolean, action: () -> Unit) {
        val item = TextView(this).apply {
            text = title
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = if (prominent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(if (prominent) Color.WHITE else COLOR_ACCENT)
            background = rounded(if (prominent) COLOR_BUTTON else COLOR_BUTTON_SUBTLE, 12)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { action() }
        }
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        params.topMargin = dp(4)
        params.bottomMargin = dp(6)
        parent.addView(item, params)
    }

    private fun label(textValue: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = textValue
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun restoreSettings() {
        apiIdInput.setText(AppGraph.settings.get(AppSettingsKeys.API_ID))
        apiHashInput.setText(AppGraph.settings.get(AppSettingsKeys.API_HASH))
        phoneInput.setText(AppGraph.settings.get(AppSettingsKeys.PHONE))
        channelInput.setText(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID))
        serverUrlInput.setText(AppGraph.settings.get(AppSettingsKeys.RTMP_SERVER_URL))
        streamKeyInput.setText(AppGraph.settings.get(AppSettingsKeys.RTMP_STREAM_KEY))
        audioCheck.isChecked = AppGraph.settings.getBoolean(AppSettingsKeys.AUDIO_ENABLED, false)
    }

    private fun saveSettings(): Boolean {
        val apiId = apiIdInput.text.toString().trim()
        val apiHash = apiHashInput.text.toString().trim()
        val channel = channelInput.text.toString().trim()
        val serverUrl = serverUrlInput.text.toString().trim()
        val streamKey = streamKeyInput.text.toString().trim()
        if (apiId.isNotEmpty() && (apiId.toIntOrNull() == null || apiId.toInt() <= 0)) {
            toast("Telegram API ID must be a positive number")
            return false
        }
        if (channel.isNotEmpty() && runCatching { TelegramChatId.parseChannelId(channel) }.isFailure) {
            toast("Enter a valid channel ID such as -1001234567890")
            return false
        }
        if (serverUrl.isNotEmpty() xor streamKey.isNotEmpty()) {
            toast("Enter both the RTMP Server URL and Stream Key")
            return false
        }
        if (serverUrl.isNotEmpty()) {
            val validation = runCatching { TelegramRtmpEndpoint.build(serverUrl, streamKey) }
            if (validation.isFailure) {
                toast(validation.exceptionOrNull()?.message ?: "Invalid RTMP settings")
                return false
            }
        }
        AppGraph.settings.put(AppSettingsKeys.API_ID, apiId)
        AppGraph.settings.put(AppSettingsKeys.API_HASH, apiHash)
        AppGraph.settings.put(AppSettingsKeys.PHONE, phoneInput.text.toString().trim())
        AppGraph.settings.put(AppSettingsKeys.CHANNEL_ID, channel)
        AppGraph.settings.put(AppSettingsKeys.RTMP_SERVER_URL, serverUrl)
        AppGraph.settings.put(AppSettingsKeys.RTMP_STREAM_KEY, streamKey)
        AppGraph.settings.putBoolean(AppSettingsKeys.AUDIO_ENABLED, audioCheck.isChecked)
        AppGraph.telegram.initialize()
        toast("Settings saved securely")
        return true
    }

    private fun sendLoginCode() {
        if (!saveSettings()) return
        val phone = phoneInput.text.toString().trim()
        if (apiIdInput.text.toString().trim().toIntOrNull()?.let { it > 0 } != true ||
            apiHashInput.text.toString().isBlank() || phone.isBlank()) {
            toast("Enter your API ID, API Hash and phone number first")
            return
        }
        lifecycleScope.launch {
            runCatching {
                AppGraph.telegram.initialize()
                val authState = withTimeout(40_000L) {
                    AppGraph.telegram.status.first { state ->
                        state == "Telegram account authorized" ||
                            state.contains("enter your telegram phone number", true) ||
                            state.contains("enter the telegram login code", true) ||
                            state.contains("two-step verification", true) ||
                            state.contains("recovery email", true)
                    }
                }
                when {
                    authState == "Telegram account authorized" -> "This Telegram account is already authorized"
                    authState.contains("login code", true) -> "Telegram is already waiting for the login code"
                    else -> {
                        AppGraph.telegram.submitPhoneNumber(phone)
                        "Telegram login code requested"
                    }
                }
            }.onSuccess { toast(it) }
                .onFailure { toast(it.message ?: "Could not request Telegram login code") }
        }
    }

    private fun submitCode() = runTelegramAction("Login code submitted") {
        AppGraph.telegram.submitLoginCode(codeInput.text.toString())
    }

    private fun submitPassword() = runTelegramAction("Two-step password submitted") {
        AppGraph.telegram.submitPassword(passwordInput.text.toString())
    }

    private fun submitEmail() = runTelegramAction("Recovery email submitted") {
        AppGraph.telegram.submitEmailAddress(emailInput.text.toString())
    }

    private fun submitEmailCode() = runTelegramAction("Email verification code submitted") {
        AppGraph.telegram.submitEmailCode(emailCodeInput.text.toString())
    }

    private fun runTelegramAction(successMessage: String, action: suspend () -> Unit) {
        lifecycleScope.launch {
            runCatching { action() }
                .onSuccess { toast(successMessage) }
                .onFailure { toast(it.message ?: "Telegram action failed") }
        }
    }

    private fun requestCameraMode(action: String) {
        if (!saveSettings()) return
        if (action == CameraMonitoringService.ACTION_START_LIVE) {
            if (apiIdInput.text.toString().trim().toIntOrNull()?.let { it > 0 } != true ||
                apiHashInput.text.toString().isBlank() || channelInput.text.toString().isBlank()) {
                toast("Configure Telegram API ID, API Hash and channel ID first")
                showTab(TAB_TELEGRAM)
                return
            }
            if ((serverUrlInput.text.isNotBlank()) xor (streamKeyInput.text.isNotBlank())) {
                toast("Both Telegram RTMP fields are required")
                showTab(TAB_TELEGRAM)
                return
            }
        }
        pendingAction = action
        val required = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) required += Manifest.permission.POST_NOTIFICATIONS
        if (audioCheck.isChecked) required += Manifest.permission.RECORD_AUDIO
        val missing = required.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            pendingAction = null
            startCameraService(action)
        } else {
            permissionRequest.launch(missing.toTypedArray())
        }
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

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setTitle("Log out of Telegram?")
            .setMessage("This logs out the TDLib session on this device. It does not delete your Telegram account or revoke other devices.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Log out") { _, _ ->
                lifecycleScope.launch {
                    runCatching { AppGraph.telegram.logOut() }
                        .onSuccess { toast("Telegram logout requested") }
                        .onFailure { toast(it.message ?: "Telegram logout failed") }
                }
            }
            .show()
    }

    private fun showOverflowMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add("Camera").setOnMenuItemClickListener { showTab(TAB_CAMERA); true }
            menu.add("Telegram settings").setOnMenuItemClickListener { showTab(TAB_TELEGRAM); true }
            menu.add("Activity").setOnMenuItemClickListener { showTab(TAB_ACTIVITY); true }
            menu.add("Stop camera session").setOnMenuItemClickListener { stopCameraService(); true }
            show()
        }
    }

    private fun configureWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = COLOR_TOPBAR
        window.navigationBarColor = COLOR_TOPBAR
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightNavigationBars = false
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        private const val TAB_CAMERA = 0
        private const val TAB_TELEGRAM = 1
        private const val TAB_ACTIVITY = 2
        private const val COLOR_BACKGROUND = 0xFF0E1621.toInt()
        private const val COLOR_TOPBAR = 0xFF17212B.toInt()
        private const val COLOR_CARD = 0xFF1E2C3A.toInt()
        private const val COLOR_FIELD = 0xFF243447.toInt()
        private const val COLOR_TEXT = 0xFFF1F5F9.toInt()
        private const val COLOR_MUTED = 0xFF9AAAB8.toInt()
        private const val COLOR_ACCENT = 0xFF63B3F5.toInt()
        private const val COLOR_BUTTON = 0xFF2B5278.toInt()
        private const val COLOR_BUTTON_SUBTLE = 0xFF213447.toInt()
    }
}
