import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    packaging {
        jniLibs {
            keepDebugSymbols += setOf(
                "**/libc++_shared.so",
                "**/libimage_processing_util_jni.so",
                "**/libopencv_java4.so",
                "**/libsurface_util_jni.so",
                "**/libtdjni.so"
            )
        }
    }

    namespace = "com.ofand04.motionwatch"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ofand04.motionwatch"
        minSdk = 29
        targetSdk = 36
        versionCode = 4
        versionName = "0.1.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Keep the debug app independently installable and preserve the last
            // known working debug package identity.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Retain the original Android Gradle Plugin packaging behavior. The
            // previous APK installation failure was never proven to be a JNI issue.
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.lifecycle:lifecycle-service:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")

    val cameraXVersion = "1.6.2"
    implementation("androidx.camera:camera-core:$cameraXVersion")
    implementation("androidx.camera:camera-camera2:$cameraXVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraXVersion")
    implementation("androidx.camera:camera-view:$cameraXVersion")

    implementation("androidx.work:work-runtime-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // OpenCV is used only for the low-resolution motion-difference stage.
    implementation("org.opencv:opencv:4.14.0")

    // RootEncoder consumes the CameraX Preview surface supplied by our single camera source.
    implementation("com.github.pedroSG94.RootEncoder:library:2.8.1")

    // Community-built TDLib AAR; not an official Telegram release.
    implementation("io.github.tdlib-android:core:0.1.1")

    testImplementation("junit:junit:4.13.2")
}
