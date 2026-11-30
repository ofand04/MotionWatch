# MotionWatch

Native Android camera monitoring with private encrypted recordings, motion analysis, and Telegram delivery.

**Developer:** `ofand04`
**Application ID:** `com.ofand04.motionwatch`
**Minimum Android:** 10 (API 29)
**Build baseline:** Android Gradle Plugin 8.13.2, Gradle 8.13, Kotlin 2.3.10, JDK 17, compile/target SDK 36

## What is included

- **Recording mode:** CameraX records H.264 MP4 segments using the HD quality tier when supported and falls back to SD. Each segment is finalized before the next five-minute segment begins. There can be a short gap at the boundary; this is not gapless recording. Recording stops when free internal storage falls below a 128 MiB reserve.
- **Live mode:** RootEncoder publishes H.264/AAC over RTMP to a Telegram channel. CameraX owns the camera session; its Preview surface feeds the RootEncoder video source, while a separate ImageAnalysis use case supplies motion frames. The two components do not open competing physical camera sessions. RootEncoder is configured for two retries; after an established stream reports a connection failure, a 30-second watchdog waits for recovery and then ends the publishing session if reconnection does not succeed.
- **Motion analysis:** Downscaled grayscale frames are sampled at up to eight frames per second. OpenCV calculates frame differences, with a Kotlin fallback if its native runtime cannot initialize. This is frame-change detection, not person recognition, pose estimation, or identity detection. Person detection and body/pose tracking are deferred until the camera, motion-trigger, recording, encryption, recovery, and playback pipeline has passed physical-device validation.
- **Private recording storage:** Files are created under Android's app-private `noBackupFilesDir`. The active MP4 segment is plaintext while CameraX writes it, but remains in the app sandbox. After CameraX confirms finalization, MotionWatch encrypts it with AES-256-GCM using a non-exportable Android Keystore key and stores it under a random `.mwv` filename. The recording index is encrypted separately.
- **Telegram upload queue:** WorkManager retries uploads when a network is available. Each upload runs as a user-visible long-running worker with a `dataSync` foreground-service notification and a Cancel action. A recording is decrypted to a temporary app-private upload file only for the upload. That plaintext file is deleted in a `finally` block and on the next process recovery. The encrypted original is retained until TDLib reports that the Telegram message send succeeded. Android 15 and later impose an aggregate six-hour-per-24-hour limit on `dataSync` foreground services; Android 16 also applies JobScheduler quotas to long-running workers, so uploads must tolerate interruption and retry.
- **User control:** Camera monitoring starts only after an explicit action in the activity. There is no boot receiver or silent camera restart. A foreground-service notification includes a Stop action. A partial CPU wake lock is held while capture is active and released when capture stops; this can increase battery use.
- **Fullscreen:** The activity uses AndroidX window insets and reapplies immersive mode when it regains focus.

The activity includes a CameraX `PreviewView` for the user-started motion-monitoring mode. The visible foreground service owns the camera session; the activity attaches its preview surface while visible and detaches it when backgrounded. Image analysis remains active in the service while the app is backgrounded, subject to Android camera foreground-service rules. Telegram live mode uses RootEncoder's CameraX preview surface for encoding and does not currently mirror that surface into the activity's `PreviewView`. The current motion detector uses frame differences with a two-frame start threshold and a quiet-time release. It starts a recording only after movement is confirmed, keeps recording for five seconds after movement ends, and finalizes segments at a maximum of five minutes. The encrypted recording library and private recovery staging area are shown in the activity. The debug variant keeps the separate `com.ofand04.motionwatch.debug` application ID.

## Telegram setup

1. Create an API application at [my.telegram.org](https://my.telegram.org) and enter its API ID and API hash in MotionWatch. Settings are stored in an AES-GCM encrypted file with an Android Keystore key.
2. Sign in using an existing Telegram user account: phone number, login code, and (when requested) two-step verification password or email verification. MotionWatch does not use a bot token and does not create a Telegram account.
3. Add the account to the destination private channel with the permissions needed to post messages and manage video chats. Telegram's `can_manage_video_chats` administrator right is required to create the RTMP livestream; `can_post_messages` is required to upload recordings.
4. Enter the channel ID. MotionWatch accepts either the positive TDLib channel ID or the Bot API-style `-100…` channel ID and converts the latter to TDLib's identifier.
5. Start Recording or Telegram Live from the activity. Treat the RTMP URL and stream key as publishing credentials. They are not displayed or written to app logs.

Telegram channel livestreams are **not end-to-end encrypted**. They are published to Telegram's channel livestream service. This project deliberately does not add WebRTC.

Local motion monitoring and recording do not require Telegram credentials; malformed optional Telegram fields are ignored when the user starts offline monitoring. The app currently uses the community-maintained prebuilt TDLib Android AAR `io.github.tdlib-android:core:0.1.1`. It is not an official Telegram release. Its Maven metadata declares the Boost Software License 1.0. Review its source, build provenance, native binaries, update policy, and license before distributing a release. The published AAR may not contain the newest upstream TDLib revision. The current TDLib API documents `createVideoChat` with RTMP mode and `getVideoChatRtmpUrl`; both require the channel administrator's `can_manage_video_chats` right. See the official [TDLib createVideoChat API](https://core.telegram.org/tdlib/docs/classtd_1_1td__api_1_1create_video_chat.html) and [getVideoChatRtmpUrl API](https://core.telegram.org/tdlib/docs/classtd_1_1td__api_1_1get_video_chat_rtmp_url.html).

## Build

### Requirements

- JDK 17
- Android SDK Platform 36 and Build Tools 36.0.0
- `curl`, `unzip`, and `sha256sum` (or `shasum`) for the Gradle bootstrap
- Network access to Google Maven, Maven Central, Gradle distribution hosting, and JitPack

### Linux, macOS, or Termux

```sh
chmod +x gradlew
./gradlew --no-daemon --stacktrace clean testDebugUnitTest lintDebug assembleDebug
```

The included `gradlew` is a small shell bootstrap rather than the generated Gradle wrapper JAR. It downloads the pinned Gradle 8.13 binary distribution, verifies its SHA-256 checksum, and then runs Gradle. The Windows `gradlew.bat` currently directs users to a Unix-compatible shell or a manually installed Gradle 8.13 distribution.

The debug APK uses application ID `com.ofand04.motionwatch.debug` and is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

For a release build:

```sh
./gradlew --no-daemon assembleRelease
```

The release build is minified. Configure your own release signing key through Android Gradle signing configuration before distributing an installable release APK. Never commit a production keystore or passwords.

## GitHub Actions

The included `.github/workflows/android.yml` uses `android-actions/setup-android@v4`, JDK 17, Android API 36, and the project Gradle bootstrap. It runs unit tests and lint, builds the debug APK, and uploads it as a workflow artifact. It does not create a repository, publish a release, or require GitHub secrets.

## Storage and security notes

- Android's per-app Linux UID sandbox prevents ordinary other apps from directly reading MotionWatch's internal files. This is app-private storage, not a separate virtual filesystem.
- Recording segments and the index are encrypted at rest after finalization. An active CameraX MP4 is temporarily plaintext during capture, inside `noBackupFilesDir`.
- TDLib's database and files directories are also under `noBackupFilesDir`; its database encryption key is stored inside the encrypted settings file. TDLib-managed file-cache contents remain inside the Android app sandbox and benefit from device-level storage encryption, but this app does not re-wrap every TDLib cache file with its own AES-GCM recording format. The app-level AES-GCM guarantee applies to MotionWatch recordings, the recording index, settings, and the stored TDLib database key.
- AES-GCM authentication is checked when recordings are decrypted for upload. If the Keystore key is lost, invalidated, or removed by clearing app data/uninstalling the app, the encrypted files can become unrecoverable.
- A plaintext MP4 exists briefly in `upload-staging` during a Telegram upload. It is removed in a `finally` block; leftovers from process death are removed on application recovery.
- Recording import first renames the plaintext source to a private `indexed_<id>.pending-delete` journal. On restart, the app reconciles those journals with committed ciphertext before trying to import other staged MP4s. It attempts to import staged MP4s that Android can parse, including active and failed-finalization files. Staged files that cannot yet be parsed are retained privately and surfaced in the recording-history screen; they are not silently deleted. A failed encrypted-index authentication aborts recovery without deleting the indexed encrypted files.
- `allowBackup=false` and data-extraction exclusions are enabled. Do not add a public storage location, broad file-sharing provider, or backup rule for recordings without a separate security review.
- Telegram and RootEncoder logging are reduced/disabled to avoid leaking publishing credentials. This is a defensive measure, not a complete security audit.
- Microphone capture is optional and requested only when the audio checkbox is enabled.

## Device validation still required

The following behaviors cannot be established by a source-only review and must be exercised on physical Android 10+ devices:

- CameraX Preview/Analysis and VideoCapture combinations across device camera implementations, including the activity preview attaching and detaching while the foreground service remains active.
- Sustained recording, MP4 finalization, interrupted-process recovery, low-storage handling, and five-minute segment boundaries.
- Actual Telegram account authorization, channel permissions, RTMP URL/key issuance, livestream publishing, reconnect behavior, and upload acknowledgement.
- Camera/microphone foreground-service behavior and screen-locked operation on Android 10 through current Android releases.
- Thermal load, wake-lock battery use, CPU usage, storage throughput, and audio/video synchronization.

The pure Kotlin motion-state, recording-policy, and Telegram channel-ID tests were executed in an isolated JVM harness in the current environment (11 test methods passed). XML resources and manifests were parsed, and source whitespace, conflict-marker, and content-hygiene scans passed. These checks do not replace the Android Gradle build. A Gradle 8.13 build was attempted, but the environment could not resolve `services.gradle.org`; therefore Gradle unit tests, Android lint, APK assembly, APK installation, and all camera/device behavior remain unverified. The included CI workflow has not been run against a GitHub repository. Do not treat the project as production-ready until those checks pass.

## Project layout

```text
app/src/main/java/com/ofand04/motionwatch/
  camera/       CameraX-to-RootEncoder shared camera source
  crypto/       Android Keystore cipher and encrypted settings
  motion/       Bounded OpenCV frame-difference analyzer and motion state tracker
  service/      User-started camera foreground service
  storage/      AES-GCM recording store and encrypted metadata index
  stream/       Telegram RTMP publisher
  telegram/     TDLib authorization, channel ID conversion, live call and upload
  upload/       WorkManager upload queue and retry worker

app/src/test/   Unit tests for motion-state transitions, segment recording policy, and Telegram channel ID conversion
.github/        Android CI build workflow
```

## License

MotionWatch source files are distributed under the MIT License in `LICENSE`. Third-party dependencies retain their own licenses; see `THIRD_PARTY_NOTICES.md` and the license terms published with each dependency.
