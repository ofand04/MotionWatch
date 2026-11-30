# Third-party notices

MotionWatch includes or depends on the following third-party components. Their licenses apply to those components and are not replaced by the MotionWatch MIT license.

| Component | Version | License | Project |
|---|---:|---|---|
| AndroidX Core, AppCompat, Activity, Lifecycle | Pinned in `app/build.gradle.kts` | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| CameraX | 1.6.2 | Apache-2.0 | https://developer.android.com/jetpack/androidx/releases/camera |
| WorkManager | 2.11.1 | Apache-2.0 | https://developer.android.com/jetpack/androidx/releases/work |
| OpenCV Android | 4.14.0 | Apache-2.0 | https://opencv.org/ |
| RootEncoder | 2.8.1 | Apache-2.0 | https://github.com/pedroSG94/RootEncoder |
| TDLib Android prebuilt core AAR | 0.1.1 | Boost Software License 1.0, as declared by its Maven metadata | https://github.com/AkashPriyadarshii/tdlib-android |
| TDLib | Version bundled by the above AAR | Boost Software License 1.0 | https://github.com/tdlib/td |
| Kotlin Gradle plugin / standard library | 2.3.10 | Apache-2.0 | https://kotlinlang.org/ |
| Gradle | 8.13 | Apache-2.0 | https://gradle.org/ |

The TDLib Android AAR is a community-maintained distribution, not an official Telegram release. Its published Maven metadata identifies `io.github.tdlib-android:core:0.1.1` and declares Boost Software License 1.0. Review its source, build provenance, included native binaries, license, and update policy before publishing an application that redistributes it.

OpenCV is initialized with `OpenCVLoader.initLocal()`. RootEncoder's stream-client logging is disabled, and TDLib log verbosity is set to fatal-only. These measures reduce accidental credential exposure but do not substitute for a complete security audit.

The license terms for the exact dependency artifacts resolved by Gradle must be checked before distribution. Do not assume this table replaces the complete license notices bundled with or required by those artifacts.
