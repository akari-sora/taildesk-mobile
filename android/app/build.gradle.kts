import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.taildesk.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.taildesk.mobile"
        // 28：原生解碼那一層用到的 NDK 函式（AMediaCodec_getName、AMediaFormat_getRect）從 API 28 才有
        minSdk = 28
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
    }

    buildTypes {
        release {
            // 不做混淆和縮減：原生程式用名稱找 NativeBridge 和 NativeBridge.Listener 的方法，改了名就對不上。
            // 這裡沒有設定簽章，發行版要自己準備金鑰。
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // App 本身只用 Android 平台和 Kotlin 標準函式庫（外掛自己會加）。下面這個只給 JVM 單元測試用。
    testImplementation("junit:junit:4.13.2")
}
