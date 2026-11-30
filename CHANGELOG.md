# MotionWatch Changelog

## 0.1.2 — debug, preview, and motion-recording repair

### Build variants
- Restored the separate debug application ID suffix (`.debug`) and `-debug` version suffix from the last known working configuration.
- Restored the original non-legacy JNI library packaging setting; the prior APK install failure was not proven to be an ABI extraction issue.
- Added the CameraX `camera-view` dependency for the in-app preview.

### Camera preview
- Added an on-screen CameraX `PreviewView` for motion-monitoring mode.
- The foreground camera service remains the single camera lifecycle owner. The activity attaches its preview surface while visible and detaches it when backgrounded.
- Added an explicit idle/live-mode preview message so an unavailable in-app preview is not mistaken for an inactive camera. Android's camera privacy indicator remains OS-controlled.

### Motion-triggered recording
- Added a deterministic motion state tracker with consecutive-frame start confirmation, hysteresis, and a quiet-time release.
- Changed recording from continuous capture to motion-triggered capture.
- Recording continues for five seconds after movement ends and rolls over at five-minute segment boundaries.
- Stopping while idle wakes the monitoring loop; stopping during capture waits for CameraX finalization and encrypted import.

### Storage and recovery
- Recovery now attempts to import parseable staged MP4s regardless of whether their names begin with `finalized_`.
- Unparseable staged MP4s are retained in app-private storage and surfaced in the recording history instead of being silently deleted.
- Added an import journal that ties staged plaintext to its encrypted recording ID, preventing duplicate imports if the process dies after ciphertext commit but before index completion.
- Indexed plaintext remnants are removed only when the matching encrypted recording exists; failed index commits remain recoverable.

### Telegram independence
- Local recording and encrypted storage no longer require Telegram configuration, including when optional Telegram fields contain invalid values.
- Upload work is enqueued at startup and after recording only when Telegram API credentials and a channel ID are configured.
- Telegram live mode now validates its required settings before attempting to start.
- Microphone permission is optional; denying it no longer blocks camera monitoring and recording without audio.

### Tests
- Added unit tests for motion start confirmation, release hysteresis, quiet-time transitions, renewed movement, post-motion recording tail, and five-minute segment rollover.

### Verification status
- 11 pure Kotlin unit-test methods passed in an isolated JVM harness: motion-state transitions, segment-recording policy, and Telegram channel ID parsing. This is not a substitute for the Android Gradle test task.
- Six Android XML files parsed successfully; whitespace, conflict-marker, and content-hygiene scans passed.
- Gradle 8.13 download/build was attempted but blocked because this environment could not resolve `services.gradle.org`. No APK was generated.
- Android Gradle tests, lint, CI, APK installation, camera preview, recording, and physical-device behavior remain unverified and must be run on an Android-capable environment.
