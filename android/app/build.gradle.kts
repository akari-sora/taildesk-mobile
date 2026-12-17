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
        versionCode = 6
        versionName = "0.1.5"
    }

    // 發行版簽章：金鑰放在版控外（CI 用 DEBUG_KEYSTORE_BASE64 secret 解到 ~/.android/debug.keystore，
    // 本機放同一個位置即可）。沒有金鑰檔時退回 debug 簽章，至少還裝得起來；
    // 但那把金鑰是 Gradle 現生的，每台機器不同，不能覆蓋安裝別人打的包。
    val stableKeystore = file(
        System.getenv("TAILDESK_KEYSTORE")
            ?: "${System.getProperty("user.home")}/.android/debug.keystore"
    )
    signingConfigs {
        create("stable") {
            if (stableKeystore.exists()) {
                storeFile = stableKeystore
                storePassword = System.getenv("TAILDESK_KEYSTORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("TAILDESK_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("TAILDESK_KEY_PASSWORD") ?: "android"
            }
        }
    }

    buildTypes {
        release {
            // 不做混淆和縮減：原生程式用名稱找 NativeBridge 和 NativeBridge.Listener 的方法，改了名就對不上。
            isMinifyEnabled = false
            signingConfig = if (stableKeystore.exists()) {
                signingConfigs.getByName("stable")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            // debug 版也用同一把固定金鑰，debug／release 之間才能互相覆蓋安裝
            if (stableKeystore.exists()) {
                signingConfig = signingConfigs.getByName("stable")
            }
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
