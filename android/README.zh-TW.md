# TailDesk Android 用戶端

[English](README.md) · 繁體中文

TailRemote 主機的 Android 遠端桌面用戶端。連線、編解碼和輸入協定都在 Rust（`crates/tr-ffi`）裡，這個目錄是外面那層 Kotlin：畫面、觸控、HTTP 信令和連線的生命週期。

## 現況：在雲端建置過，模擬器對真主機連過線

- **在 GitHub Actions 的 Linux 機器上建置過**（`.github/workflows/ci.yml`，2026-12-16，提交 `e113796` 和 `d4666a9` 的兩輪）：`cargo ndk` 用 NDK 建出 arm64-v8a 和 x86_64 的 `libtr_ffi.so`，
  Gradle 8.9 加 Android Gradle Plugin 8.7.3 讀得懂這裡的設定檔，`testDebugUnitTest` 的 68 個測試通過，`assembleDebug` 組出 debug APK。
- **模擬器對真的 TailRemote v2.1.0 主機連過線**（提交 `f577960`，`.github/workflows/real-host.yml`）：模擬器開在雲端的 Linux 機器上，主機在另一台 Windows 機器上，兩台之間用 WireGuard 通道接起來。App 用 Direct 模式大約五秒連上，解碼並顯示主機的桌面，送出的字出現在主機的記事本裡，用 `adb` 注入的滑動、輕點、長按拖曳在主機上都有作用；轉橫之後連線還在，撐了大約五分鐘。細節在最上層 README 的「檢查過和沒檢查過的」。
- **沒有在實體裝置上執行過，也沒有手指碰過。** 雙指手勢、Tailscale Serve 模式、真的網路中斷之後的重連，都沒有實測。
- **在雲端的模擬器上啟動過**（Android 14，API 34，x86_64）：debug APK 裝得上去，`MainActivity` 冷啟動成功並停在前景，logcat 裡沒有 FATAL。介面重做之後（提交 `0ca23d8`）用示範參數把八個畫面各開一次，行程都還在，`testDebugUnitTest` 的 79 個測試通過；截圖在 `docs/showcase/raw/android-*.png`。提交 `97fff0b` 那一輪用英文介面把八個畫面重新截過。
- release 版和簽章沒有做過。

雲端建置之前做過的檢查（在版本庫外面做的）：

| 檢查 | 做法 | 結果 |
|---|---|---|
| JNI 名稱和簽名 | 把 `NativeBridge.kt` 編成 class 檔，從裡面的 20 個 native 方法算出 JNI 符號名稱，跟 `crates/tr-ffi/src/android_jni.rs` 的匯出逐一比對；`Listener` 的 6 個方法跟 `jni_logic.rs` 裡的名稱和簽名比對 | 全部對得上 |
| 不依賴 Android 的三個類別 | `SessionLogic`、`HostEndpoint`、`SessionHandle` 和它們的單元測試，放進版本庫外面的一個臨時專案（一般的 Kotlin/JVM 2.0.21、JDK 21，不是 Android 專案）編譯並執行 | 68 個測試通過 |
| 其餘 Kotlin 檔的語法和型別 | 同樣在臨時專案裡，對著**手寫的** Android 類別替身編譯 | 編得過。替身是照記憶寫的，所以這只能抓到 Kotlin 本身的錯，不能證明對真正的 Android API 是對的 |

`app/src/test` 裡的單元測試在雲端用 `./gradlew testDebugUnitTest` 跑過，68 個通過。

## 檔案

| 路徑 | 內容 |
|---|---|
| `app/src/main/java/com/taildesk/mobile/NativeBridge.kt` | Rust 匯出的 JNI 函式和 `Listener` 回呼介面。名稱和型別要跟 Rust 完全一樣 |
| `…/SessionHandle.kt` | 包住原生 handle：只 destroy 一次，destroy 之後任何執行緒再用都是空動作 |
| `…/SessionLogic.kt` | 連線的決策（什麼狀態收到什麼事件要做什麼）。沒有 `android.*`，可以在 JVM 上測 |
| `…/SessionController.kt` | 照 `SessionLogic` 的決定去做：HTTP、prepare、offer、start、重連、收尾 |
| `…/HostEndpoint.kt` | 檢查使用者輸入的主機網址，決定是 Serve 還是 Direct 模式 |
| `…/TailRemoteApiClient.kt` | `/api/auth`、`/api/status`、`/api/offer`、`DELETE /api/sessions/{id}` |
| `…/TailscaleNetProbe.kt` | 查 Tailscale 和區網介面的位址、硬體 HEVC 解碼器的 level |
| `…/RemoteSessionView.kt` | 遠端畫面（SurfaceView）和觸控板手勢 |
| `…/MainActivity.kt` | 唯一的畫面 |
| `…/Displays.kt` | 主機螢幕清單：清理 `/api/status` 的項目、挑這次連線用哪台。沒有 `android.*` |
| `…/SavedHosts.kt` | 記住的主機（名稱和位址，絕不存 token）和序列化。沒有 `android.*` |
| `…/StreamMode.kt` | 串流模式（省流量／標準／高幀率）對到 offer 的 fps 和碼率 |
| `…/ClipboardTyping.kt` | 「把剪貼簿逐字打過去」的計畫：正規化和打得出去／打不出去的字元數。沒有 `android.*` |
| `app/src/test/java/com/taildesk/mobile/` | `SessionLogic`、`HostEndpoint`、`SessionHandle`、`Displays`、`SavedHosts`、`StreamMode`、`ClipboardTyping` 的 JVM 單元測試 |

## 怎麼建置

需要自己準備：Rust 工具鏈、`cargo-ndk`、Android NDK、Android SDK（platform 35 和對應的 build-tools）、JDK 17 以上、Gradle 8.9 以上。

1. 在版本庫最上層建置原生函式庫，輸出到 `android/app/src/main/jniLibs/`（這個目錄不進版本庫）：

   ```bash
   cargo ndk -t arm64-v8a --platform 28 -o android/app/src/main/jniLibs build -p tr-ffi --release
   ```

   `--platform 28` 是因為解碼那一層用到 `AMediaCodec_getName` 和 `AMediaFormat_getRect`，照 NDK 的標頭這兩個從 API 28 才有；cargo-ndk 預設的 API 等級比較低，連結時應該會找不到符號。帶 `--platform 28` 在雲端建得過；不帶會不會失敗沒有試。`scripts/build-all.sh` 裡的指令帶同一個參數，那支腳本本身沒有執行過。

2. 讓 Gradle 找得到 SDK：設定環境變數 `ANDROID_HOME`，或在 `android/local.properties` 寫 `sdk.dir=<SDK 路徑>`（這個檔不進版本庫）。

3. 建置和測試：

   ```bash
   cd android
   gradle assembleDebug          # 產生 app/build/outputs/apk/debug/app-debug.apk
   gradle testDebugUnitTest      # JVM 單元測試，不需要裝置
   ```

### 為什麼沒有 Gradle wrapper

`gradlew` 要搭配 `gradle/wrapper/gradle-wrapper.jar` 這個二進位檔才能用。版本庫裡不放這個二進位檔。請用自己裝的 Gradle（8.9 以上）；想要 wrapper 的話在 `android/` 底下執行 `gradle wrapper --gradle-version 8.9` 自己產生。

## 選用的預設值

| 項目 | 值 | 理由 |
|---|---|---|
| applicationId、namespace | `com.taildesk.mobile` | JNI 符號名稱裡寫死了這個套件名稱 |
| minSdk | 28 | 原生解碼層用到 API 28 的 NDK 函式（見上面） |
| targetSdk、compileSdk | 35 | |
| Android Gradle Plugin | 8.7.3 | 需要 Gradle 8.9 以上 |
| Kotlin | 2.0.21 | 程式用到 `data object`，至少要 1.9 |
| Java 位元組碼 | 17 | |
| 相依套件 | 只有 Kotlin 標準函式庫；測試另外用 JUnit 4.13.2 | 沒有 androidx、Compose、分析或當機回報的套件 |
| 混淆和縮減 | 關閉 | 原生程式用名稱找 `NativeBridge` 和 `NativeBridge.Listener` 的方法 |
| 簽章 | 沒有設定 | 版本庫裡沒有金鑰，發行版要自己準備 |
| 權限 | `INTERNET`、`ACCESS_NETWORK_STATE` | 連主機；讀 VPN 和 Wi-Fi 介面的位址 |
| 備份 | `allowBackup="false"` | 沒有要備份的資料 |

## 明文 HTTP 的處理

Direct 模式的主機只提供 `http://<IP>:<埠號>`，沒有 TLS，所以 App 一定要能發明文 HTTP。Android 的 network security config 只能照網域名稱開放明文，不能照 IP 網段，而主機的位址在安裝前不知道，所以 `res/xml/network_security_config.xml` 是整個 App 允許明文。實際的限制在程式裡：

- `HostEndpoint.parse` 只讓 `http://` 連到私有網段（10.0.0.0/8、172.16.0.0/12、192.168.0.0/16）和 Tailscale 網段（100.64.0.0/10）的 IPv4 位址。其他位址和所有主機名稱都要 `https://`。
- HTTP 請求不跟著轉址走。
- App 裡沒有 WebView，也沒有其他會發 HTTP 請求的元件。
- HTTPS 只信任系統內建的憑證。

沒寫協定時：IPv4 位址當成 `http://`，其他當成 `https://`。

token 可以寫在網址裡（`?token=…`）或填在另一個欄位。它只留在記憶體裡，不寫到磁碟，也不寫進 log；App 被系統收掉之後要重新輸入。

## 連線的行為

流程：（Direct 模式且有 token 時）`POST /api/auth` → `GET /api/status` → `prepareSession` → `POST /api/offer` → `startAndroidSession`。

- **第一次連線失敗不自動重試**，直接顯示原因。
- **連線中斷**（原生回報 connection lost）才重連。間隔問 Rust 的 `reconnectDelayMs`（500 ms 起每次加倍，上限 30 秒，Direct 模式至少 2 秒，累計等超過 180 秒就放棄並告訴使用者）。每次重連都是新的 prepare 和 offer；舊的原生 handle 先 destroy，舊的工作階段在下一次確定主機連得到之後、送新的 offer 之前 DELETE。
- 重連途中：連不上、HTTP 5xx、找不到本機位址、answer 不被接受會繼續試；HTTP 401 回到輸入 token；其他 4xx 直接結束。
- 重連次數在真的連上之後才歸零。
- **HEVC 解碼器壞掉**：DELETE 這個工作階段，只用 H.264 重新 offer，一次連線只做一次。H.264 解碼器壞掉或引擎錯誤就結束，不重連。
- **Linux 主機打不出來的字**：顯示有幾個字元沒送出。
- **回到前景**：要一張關鍵幀。
- **中斷**：原生 handle 只 destroy 一次；之後晚到的回呼不會碰到 handle，也不會更新畫面。
- 在背景時不主動斷線，也不暫停重連。

畫面要求的大小是螢幕的實際像素（長邊當寬），60 fps，不要聲音，游標由手機自己畫。

## 觸控

| 手勢 | 動作 |
|---|---|
| 單指移動 | 移游標（相對移動，像觸控板） |
| 單指輕點 | 左鍵 |
| 單指按住 0.42 秒再移動 | 按住左鍵拖曳 |
| 雙指移動 | 捲動 |
| 雙指輕點 | 右鍵 |

「鍵盤」按鈕打開一列文字輸入：打好的字按「送出」整段送到主機，另外有 Enter 和退格兩個按鍵。Ctrl+Alt+Del 按鈕只在主機是 Windows 時出現。

## 已知的限制

- 只用主機的主螢幕，不能切換螢幕；主機的螢幕配置改變時不會重讀 `/api/status`。
- 沒有聲音、剪貼簿、檔案傳輸。
- 不處理實體鍵盤的按鍵。修飾鍵只有畫面上按鍵列的 Ctrl、Alt、Shift、Meta。
- 游標只畫一個圓點，不跟著主機的游標形狀變。
- 位元率和畫質固定，沒有省流量的設定。
- 照 `scripts/build-all.sh` 只建置 arm64-v8a（雲端為了模擬器多建了 x86_64）。`libtr_ffi.so` 是否符合 16 KB 分頁的對齊要求沒有檢查過。
- 主機版本不在已知集合（2.1.0 實測過；2.2.0–2.3.1 protocol 查核過）時只會提醒一次，不會擋下連線。
