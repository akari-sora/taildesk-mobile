import com.android.tools.profgen.ArtProfile
import com.android.tools.profgen.ArtProfileSerializer
import com.android.tools.profgen.DexFile
import com.android.tools.profgen.Diagnostics
import com.android.tools.profgen.HumanReadableProfile
import com.android.tools.profgen.ObfuscationMap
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
            // 拿掉用不到的程式和資源。原生程式用名稱找的東西、為什麼不改名，見 proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("stable")
        }
        debug {
            // 指定了金鑰時 debug 版也用同一把，兩種才能互相覆蓋安裝
            signingConfigs.findByName("stable")?.let { signingConfig = it }
        }
    }

    // 一種處理器一個 APK：手機和平板是 arm64-v8a，模擬器和 Intel、AMD 的 Chromebook 是 x86_64。
    // 只打包已經編好程式庫的那幾種，不然會做出一個打不開的 APK；都還沒編（只跑單元測試）就兩種都列。
    // 不知道會裝到哪一種機器上的（.revyl 的雲端裝置）加 -PoneApk：全部放在一個 APK 裡
    splits {
        abi {
            isEnable = !providers.gradleProperty("oneApk").isPresent
            reset()
            val known = listOf("arm64-v8a", "x86_64")
            val built = known.filter { file("src/main/jniLibs/$it/libtr_ffi.so").exists() }
            include(*built.ifEmpty { known }.toTypedArray())
            isUniversalApk = false
        }
    }

    packaging {
        // Kotlin 給反射和其他程式庫看的說明檔，App 執行時不會讀
        resources.excludes += setOf("kotlin/**", "META-INF/*.version", "META-INF/*.kotlin_module", "kotlin-tooling-metadata.json")
    }
    // 給 Google Play 看的相依清單，加密過，別人讀不了；這個 App 不在 Play 上
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        // 桌面的 Java 不准程式自己設 Origin，Android 可以；主機沒看到 Origin 會拒絕，所以測試要看得到它
        unitTests.all { it.systemProperty("sun.net.http.allowRestrictedHeaders", "true") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // 全部是 Kotlin，編譯時就查過空值了，不用每個函式進來再查一次參數
        freeCompilerArgs.addAll("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
    }
}

dependencies {
    // App 本身只用 Android 平台和 Kotlin 標準函式庫（外掛自己會加）。下面這個只給 JVM 單元測試用。
    testImplementation("junit:junit:4.13.2")
}

/**
 * 把 startup-profile.txt 變成 assets/art-profile/baseline.prof。Android 15 起，不經過商店安裝的 APK 也會讀這個檔案，
 * 安裝時就先編好開 App 會用到的程式；更舊的 Android 不看它。Android Gradle Plugin 自己做的那一份
 * （src/main/baseline-prof.txt）放在別的位置，要靠 Google Play 或 androidx 的程式庫才有用，這裡兩個都沒有。
 * 檔案裡記著 dex 的檢查碼，所以要等 R8 做完才能做。
 */
abstract class StartupProfile : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rules: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val dex: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun make() {
        val problems = Diagnostics { throw GradleException("startup-profile.txt: $it") }
        val profile = checkNotNull(HumanReadableProfile(rules.get().asFile, problems))
        val files = dex.asFileTree.matching { include("**/*.dex") }.files.sortedBy { it.name }
        if (files.map { it.name } != listOf("classes.dex")) throw GradleException("expected one classes.dex, found ${files.map { it.name }}")
        val out = assets.file("art-profile/baseline.prof").get().asFile
        out.parentFile.mkdirs()
        out.outputStream().use {
            ArtProfile(profile, ObfuscationMap.Empty, listOf(DexFile(files.single().inputStream(), "classes.dex")))
                .save(it, ArtProfileSerializer.V0_1_5_S)
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val task = tasks.register<StartupProfile>("startupProfile") {
            rules.set(layout.projectDirectory.file("startup-profile.txt"))
            dex.from(tasks.named("minifyReleaseWithR8").map { it.outputs.files })
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, StartupProfile::assets)
    }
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
