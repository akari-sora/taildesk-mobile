import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.taildesk.mobile"
    compileSdk = 35
    // Rust 函式庫用的 NDK；scripts/build-android.sh 從這一行讀版本
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.taildesk.mobile"
        // 28：原生解碼那一層用到的 NDK 函式（AMediaCodec_getName、AMediaFormat_getRect）從 API 28 才有
        minSdk = 28
        targetSdk = 35
        versionCode = 10
        versionName = "0.3.0"
    }

    // 簽章的金鑰放在版控外，用 TAILDESK_KEYSTORE 指過來。發佈過的 APK 都是同一張憑證，
    // 換一張就裝不上去，移除重裝會把裝置清單和 token 一起刪掉，所以正式版沒有指定金鑰就直接停
    // （見檔案最後面），不會悄悄拿這台電腦自己的 debug 金鑰頂替。測試和 debug 版不用設定。
    val stableKeystore = System.getenv("TAILDESK_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { file(it) }
    signingConfigs {
        if (stableKeystore != null) {
            create("stable") {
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
            signingConfig = signingConfigs.findByName("stable")
        }
        debug {
            // 指定了金鑰時 debug 版也用同一把，兩種才能互相覆蓋安裝
            signingConfigs.findByName("stable")?.let { signingConfig = it }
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

// 正式版一定要用發佈過的那把金鑰。憑證對不對由 scripts/release.sh 在打包後比對
gradle.taskGraph.whenReady {
    val packagesRelease = allTasks.any { it.project == project && it.name in setOf("packageRelease", "bundleRelease") }
    if (packagesRelease) {
        val path = System.getenv("TAILDESK_KEYSTORE")
        if (path.isNullOrBlank()) {
            throw GradleException("A release needs the published signing key: set TAILDESK_KEYSTORE (see docs/BUILDING.md)")
        }
        if (!file(path).exists()) throw GradleException("TAILDESK_KEYSTORE points to a file that does not exist")
    }
}
