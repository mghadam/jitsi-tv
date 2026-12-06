import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val tvLocalProps = Properties().apply {
    val file = rootProject.file("tv.local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun localProp(key: String, default: String): String =
    (tvLocalProps.getProperty(key) ?: default)
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

android {
    namespace = "com.bravia.jitsinative"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bravia.jitsinative"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        buildConfigField("String", "DEFAULT_SERVER_URL", "\"${localProp("jitsi.server", "https://meet.jit.si")}\"")
        buildConfigField("String", "DEFAULT_ROOM", "\"${localProp("jitsi.room", "")}\"")
        buildConfigField("String", "DEFAULT_DISPLAY_NAME", "\"${localProp("jitsi.name", "TV User")}\"")
        buildConfigField("String", "DEFAULT_USERNAME", "\"${localProp("jitsi.username", "")}\"")
        buildConfigField("String", "DEFAULT_PASSWORD", "\"${localProp("jitsi.password", "")}\"")
        buildConfigField("boolean", "DEFAULT_AUTO_JOIN", "${localProp("jitsi.autoJoin", "false").toBoolean()}")
        buildConfigField("boolean", "DEFAULT_FORCE_TURN_RELAY", "${localProp("jitsi.forceTurnRelay", "false").toBoolean()}")

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            pickFirsts += listOf(
                "**/libc++_shared.so",
                "**/libfbjni.so",
                "**/libjsi.so"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.herohan:UVCAndroid:1.0.13")

    // Patched react-native-webrtc AAR with CameraCaptureController.class removed
    implementation(files("libs/react-native-webrtc-patched.aar"))
    implementation("org.jitsi:webrtc:124.0.0")

    implementation("org.jitsi.react:jitsi-meet-sdk:11.6.3") {
        isTransitive = true
        exclude(group = "com.facebook.react", module = "react-native-webrtc")
    }
}
