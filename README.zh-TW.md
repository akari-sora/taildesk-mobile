# taildesk-mobile

[English](README.md) · 繁體中文 · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailRemote 主機的手機用戶端（protocol 查核到 v2.3.1；真主機連線紀錄是 v2.1.0）。核心用 Rust 寫，Android（Kotlin）和 iOS（Swift）各有一層薄殼。
授權是 AGPL-3.0（只有第 3 版，`AGPL-3.0-only`），全文在 [LICENSE](LICENSE)；協定來源和注意事項見 [NOTICE.md](NOTICE.md)。

## 展示

![TailDesk：iPhone 模擬器橫放時看到的遠端 Mac 桌面、Android 模擬器裡看到的遠端 Windows 桌面，旁邊是 Mac 主機自己的螢幕](docs/showcase/hero.png)

**下面每一張手機畫面都是模擬器上的真截圖**，在 GitHub Actions 的機器上由模擬器自己的截圖指令存下來，內容沒有修過
（橫放的幾張存下來是直的，轉正了）；圖上的外框、底色和說明文字是用 `tools/showcase/make_gallery.py` 排上去的。

### 連上真的主機

![iOS 模擬器裡的 TailDesk 連上 macOS 上的 TailRemote v2.1.0：遠端桌面、從手機打的字、主機那邊計數觸控事件的視窗，右邊是主機自己的螢幕](docs/showcase/real-session.png)

**iOS。** iOS 模擬器裡的 TailDesk 用 Direct 模式連上 TailRemote v2.1.0 主機，兩邊跑在同一台 GitHub Actions 的 macOS 機器上（提交 `53f491a`，`.github/workflows/real-host.yml`）。
手機上看到的是那台 Mac 的桌面；從手機送出的字出現在主機開著的文件裡，右邊那張是在主機上截的。
接著由 UI 測試把觸控注入 App，主機上一個小小的監看視窗計數實際收到的事件：單指拖曳讓主機的游標移動，輕點是左鍵點一下，雙指輕點是右鍵點一下，
長按後拖曳會一直按住左鍵，雙指平移會捲動，Esc 鍵和鍵盤打的字也都送到了。
桌面上的文件、監看視窗和桌布是測試腳本開的、設的。

![Android 模擬器裡的 TailDesk 連上 Windows 上的 TailRemote v2.1.0：遠端桌面、從手機打進記事本的字、輕點打開的開始功能表，右邊是主機自己的螢幕](docs/showcase/real-session-android.png)

**Android。** Android 模擬器（API 34，開在 GitHub Actions 的 Linux 機器上）裡的 TailDesk 用 Direct 模式連上另一台 Windows 機器上的 TailRemote v2.1.0 主機，
走的是 workflow 在兩台機器之間架起來的 WireGuard 通道（提交 `f577960`）。
大約五秒連上。從手機送出的字出現在主機的記事本裡，滑動讓主機的游標移動，輕點打開了開始功能表，長按後拖曳移動了一個視窗，
轉橫之後連線還在，一直撐到那一輪結束（大約五分鐘）。

這些沒有涵蓋到的：觸控是測試工具注入的，不是手指按的；Android 的雙指手勢和 iPhone 橫放時的拖曳沒有測到；
Tailscale Serve 模式和實體手機還沒有試過（見下面「檢查過和沒檢查過的」）。

### Android

![Android 的八個畫面：連線頁、連線失敗的訊息、連線中、重新連線中、連線不穩、遠端畫面、特殊鍵列、設定](docs/showcase/android-screens.png)

Android 14（API 34，x86_64）模擬器，提交 `97fff0b` 的 debug APK。
角落標「示範畫面」的幾張是 App 內建的示範模式：測試圖樣是 App 自己在本機畫的，不經過網路、不送出任何輸入。
連線中、重新連線中、連線不穩這幾個狀態，也是示範模式直接切出來給人看版面的，不是真的連線過程。

### iOS

![iOS 的八個畫面：連線頁、連線失敗的訊息、連線中、重新連線中、連線不穩、遠端畫面、特殊鍵列、設定](docs/showcase/ios-screens.png)

iPhone 模擬器（Xcode 16.4），提交 `97fff0b` 的不簽章建置。這一組一樣是示範模式；連上真主機的畫面在上面那一節。

### 橫放

![iPhone 橫放時的遠端 Mac 桌面，和 Android 手機橫放時的遠端 Windows 桌面（都是連上真主機截的）](docs/showcase/landscape.png)

和上面是同樣的兩次連線，各自連上之後把手機轉橫。

### 輪播

![同一批截圖的輪播](docs/showcase/tour.gif)

這是把示範模式的**靜止截圖**一張一張接起來的輪播，**不是錄影**，轉場和手勢的動畫在這裡看不到。

### 流暢度（模擬器上粗量）

| 項目 | Android 模擬器 | iOS 模擬器 |
|---|---|---|
| 冷啟動到第一個畫面，三次 | 4014、2828、2358 ms（`am start -W` 的 TotalTime） | 300、341、301 ms（行程啟動到第一幀） |
| 示範模式下的幀時間 | 91 幀，中位數 109 ms，第 90 百分位 150 ms（`dumpsys gfxinfo`，中間用指令滑動畫面） | 每次 250 幀，平均 16.67 ms，超過 25 ms 的 0 幀（顯示更新回呼的間隔） |

這些數字**只能粗看**：Android 那台模擬器沒有 GPU、用軟體繪圖，量到的慢分不出是 App 還是模擬器；iOS 模擬器跑在雲端的 Mac 上，不代表手機。
量的是示範模式（本機畫的圖樣），**不是真的影像解碼路徑**。實體手機和真主機上的延遲、掉幀都沒有量過。
數字出自提交 `0ca23d8` 那一輪 GitHub Actions。

### 測試輸出

`cargo test --workspace` 在 Linux x86_64 上的輸出原文在 [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt)（95 個測試通過，提交 `53f491a`）。

## 內容

| 路徑 | 內容 |
|---|---|
| `crates/tr-proto` | HTTP 訊號的型別、輸入封包格式、H.264／HEVC 存取單元和 SPS 解析、畫面座標換算、重連間隔 |
| `crates/tr-input` | 指標、滾輪、鍵盤、文字輸入的狀態機 |
| `crates/tr-rtc` | 以 `str0m` 0.26.0 寫的 WebRTC 工作階段，一條 IO 執行緒 |
| `crates/tr-ffi` | 給 iOS 的 C API（`include/taildesk_ffi.h`）和給 Android 的 JNI 入口、MediaCodec 解碼 |
| `tools/desktop-smoke` | 在桌面上對一台主機跑一次連線的命令列工具 |
| `android/` | Android App 的原始碼和 Gradle 設定檔（`*.gradle.kts`；沒有 Gradle wrapper）。見 [android/README.zh-TW.md](android/README.zh-TW.md) |
| `ios/` | iOS App 的原始碼和 XcodeGen 的專案描述 `project.yml`（沒有 `.xcodeproj`，要用 XcodeGen 產生）。見 [ios/README.zh-TW.md](ios/README.zh-TW.md) |

兩個平台的 App 都在 GitHub Actions 上建置過（見下面「雲端建置」），沒有在實體裝置上跑過。Android 模擬器、iOS 模擬器和 `desktop-smoke` 都各自對真主機連過線（見下面「檢查過和沒檢查過的」）。

`tr-ffi` 同時產生動態函式庫和靜態函式庫（`crate-type = ["cdylib", "staticlib"]`）：Android 用 `libtr_ffi.so`；
iOS 的輸出目錄裡 `libtr_ffi.dylib` 和 `libtr_ffi.a` 會並排，所以 `ios/project.yml` 用完整路徑連結 `.a`，不用 `-ltr_ffi`。

## 在桌面上建置和測試

需要 Rust 1.89 以上，以及一個 C 編譯器（原因見下面「加密後端」）。

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # 在桌面上對 Android 的 JNI 和解碼程式做型別檢查
cargo build -p desktop-smoke --release
```

`desktop-smoke <網址> [normal|hold-video-ready|two-moves|kill-held-input]` 的結束碼：
0 至少收到一張關鍵幀；1 連線前的步驟失敗；2 引擎錯誤；3 沒有關鍵幀；4 連線中斷。
`kill-held-input` 會故意硬結束，固定回 0。結束碼 0 不代表各模式要觀察的行為正確，那要在主機那邊看。

## 加密後端

工作區用 `str0m` 的 `rust-crypto` 功能。這個設定仍然會編譯 C 和組合語言：

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0（功能 rcgen）→ aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto` 開了 `dimpl` 的 `rcgen` 功能，而 `dimpl` 的 `rcgen` 功能會帶出它的 `aws-lc-rs` 功能。
所以替 Android 建置時需要 NDK 的工具鏈（`aarch64-linux-android-clang`）；沒有的話會停在 `aws-lc-sys` 的建置腳本。

`cargo tree` 顯示，改用 `str0m` 的 `apple-crypto` 功能時，相依圖裡沒有 `aws-lc-sys`。
這只看過相依圖，沒有編譯過；`str0m-apple-crypto` 的建置腳本會用到 Swift 工具鏈。工作區目前沒有改用它。

## 雲端建置

`.github/workflows/ci.yml` 在 GitHub Actions 上建置，不需要自己的 Mac 或 Android SDK：

| 工作 | 機器 | 做什麼 | 什麼時候跑 |
|---|---|---|---|
| Rust 核心 | Linux | 建置、測試、`host-typecheck`、用 `rust-version` 宣告的最低版本檢查 | 每次推送 |
| Android | Linux | 用 NDK 建 `libtr_ffi.so`（arm64-v8a、x86_64），Gradle 跑單元測試、組 debug APK | 每次推送 |
| Android 模擬器截圖 | Linux | 把 APK 裝進模擬器，用示範參數截每個畫面，粗量啟動時間和幀時間 | 手動觸發，或提交訊息含 `[ci shot]` |
| iOS | macOS | XcodeGen 產生專案、跑單元測試、建 Rust 靜態函式庫、建模擬器用的 App（不簽章）、用示範參數截每個畫面、粗量啟動時間和幀時間 | 手動觸發，或提交訊息含 `[ci ios]` |
| 連真主機（`real-host.yml`） | Windows、Linux、macOS | 下載 TailRemote v2.1.0 主機，在 Windows 或 macOS 機器上跑起來。`desktop-smoke` 和 iOS 模擬器在同一台機器上連；Android 模擬器開在第二台 Linux 機器上（GitHub 代管的機器裡，Linux 那種才有模擬器需要的硬體加速），經由兩台之間架起來的 WireGuard 通道連到 Windows 主機。用 Direct 模式連上去，操作觸控和鍵盤輸入，並截圖 | 非 main 分支上動到這個 workflow、`tools/realhost/` 或 `tools/desktop-smoke/` 的推送，再看提交訊息裡的 `[ci host]`、`[ci host-mac]`、`[ci host-ios]`、`[ci host-android]`；也可以手動執行 |

只改文件（`*.md`、`docs/`、`tools/showcase/`、`LICENSE`）的推送不會觸發；提交訊息含 `[skip ci]` 也不會。
macOS 的機器計費倍率比 Linux 高，所以 iOS 那一項不是每次都跑。
Android 那一項不把 Gradle wrapper 放進版本庫：它用機器上的 Gradle 在空目錄產生 8.9 的 wrapper 再拿來用。

## 檢查過和沒檢查過的

檢查過（Linux x86_64 桌面）：

- 上面「在桌面上建置和測試」那幾個 `cargo` 指令。
- `include/taildesk_ffi.h` 用 C11 編譯器做過語法檢查。
- 封包格式、輸入狀態機、SPS 解析、座標換算、重連間隔、解碼器的判斷邏輯、C API 的執行緒安全，各有單元測試。

公開之前提交歷史改寫過一次：只換了第一個提交上的信箱，檔案內容沒有變。這份文件裡的提交編號是改寫之後的；當時那幾輪 GitHub Actions 的紀錄已經刪掉，在網頁上查不到。

檢查過（GitHub Actions，2026-12-16，提交 `e113796` 和 `d4666a9` 的兩輪）：

- Android：`cargo ndk` 用 NDK 建出 arm64-v8a 和 x86_64 的 `libtr_ffi.so`，匯出的 JNI 符號是 20 個，和 `NativeBridge.kt` 的 `external fun` 數量相同；
  `testDebugUnitTest` 的 68 個測試通過；`assembleDebug` 組出 debug APK，裡面有兩個 ABI 的 `libtr_ffi.so`。
- iOS：XcodeGen 2.49.0 讀得懂 `project.yml`；Xcode 16.4 上 `TailDeskTests` 的 27 個測試通過；
  `tr-ffi` 對 `aarch64-apple-ios-sim` 建出靜態函式庫；`TailDesk` 對模擬器建置並連結成功（不簽章）；
  App 在 iPhone 模擬器上啟動，15 秒後行程還在。
- Android 模擬器（Android 14，API 34，x86_64）：debug APK 裝得上去，`MainActivity` 冷啟動成功並停在前景，12 秒後行程還在，logcat 裡沒有 FATAL。

介面重做之後再檢查過（GitHub Actions，2026-12-16，提交 `0ca23d8`，四項工作都通過）：

- Android：`testDebugUnitTest` 的 79 個測試通過，`assembleDebug` 組出 debug APK。
- iOS：`TailDeskTests` 的 33 個測試通過，`TailDesk` 對模擬器建置並連結成功（不簽章）。
- 兩邊的模擬器：用示範參數把連線頁、連線失敗的訊息、連線中、重新連線中、連線不穩、遠端畫面、特殊鍵列、設定八個畫面各開一次，每次行程都還在，Android 的 logcat 裡沒有 FATAL。
  這只確認畫面出得來；手勢和按鍵是後來對真主機操作的（見下面）。

App 翻譯之後再檢查過（GitHub Actions，2026-12-16，提交 `97fff0b`，四項工作都通過）：

- Rust 核心，包含 `tools/l10n/check.py`：它檢查每個平台上八種語言的字串檔（每種語言的鍵相同、佔位參數相同）。
- Android：單元測試通過，`assembleDebug` 組出含八種語言的 debug APK。
- iOS：`TailDeskTests` 通過，`TailDesk` 對模擬器建置並連結成功（不簽章）。
- 兩邊的模擬器：八個畫面重新截過，這次介面是英文。

對真主機連過線（GitHub Actions，2026-12-16，`.github/workflows/real-host.yml`；主機是上游發行頁的 TailRemote v2.1.0 執行檔，下載後對過官方公布的 SHA-256）：

- `desktop-smoke` 對 Windows 機器上的主機（提交 `c41fe0f`）：Direct 模式連上，收到第一張 H.264 關鍵幀（180145 位元組，紀錄裡讀到的）。
  後來的一輪（提交 `a4fd058`）也送了輸入：打字、移動游標、點開始按鈕、Escape、拖曳、右鍵，在主機上都有作用。
- iOS 模擬器對同一台 macOS 機器上的主機（提交 `00b1b8a`、`4298e48` 和 `53f491a`）：不帶權杖的 `GET /api/status` 回 401；App 約半秒內從「連線中」變成「已連線」；
  截圖裡看得到主機的桌面；App 送出的字出現在主機的文件裡（主機自己的螢幕截圖裡看得到）；主機的狀態顯示一個 direct 工作階段、1024x768、16 fps（第二輪）。
  為了讓主機在沒有人的機器上能擷取畫面和送出輸入，腳本直接改了那台一次性機器的隱私權資料庫（螢幕錄製、輔助使用），自己的 Mac 上要照 TailRemote 的說明手動授權。
- iOS 觸控對那台主機（提交 `53f491a`，UI 測試 `TouchOnRealHostTests`）：測試把觸控注入 App，測試在主機上開的監看視窗記下實際收到的事件。
  單指拖曳 (30, 20) 點，主機的游標移動了 (+135, +90)；輕點得到一次左鍵點擊；雙指輕點得到一次右鍵點擊，不管它是第一個手勢還是接在輕點之後；
  長按後拖曳，左鍵在 18 次移動之間一直按著；雙指平移得到 32 個捲動事件；特殊鍵列的 Esc 鍵送到了（鍵碼 53）；螢幕鍵盤打的 33 個字都送到了。
  雙指觸控是透過 XCTest 的事件介面合成的。
- Android 模擬器對第二台機器上的主機（提交 `f577960`）：模擬器（Android 14，API 34，x86_64）開在有 KVM 的 Linux 機器上，主機在 Windows 機器上，兩台之間用 WireGuard 通道接起來。
  App 在 4.9 秒內連上，主機那邊列得出這個工作階段；App 送出的字出現在主機的記事本裡；滑動讓主機的游標移動；游標停在開始按鈕上時輕點，打開了開始功能表；
  長按後拖曳移動了記事本的視窗；轉橫之後和那一輪結束時（大約五分鐘後）App 都還連著；中斷之後，主機的清單裡就沒有這個工作階段了。
  觸控是用 `adb` 注入的。
  （更早的五輪把模擬器開在主機旁邊的那台 Windows 機器上；標準的代管 Windows 機器給不了模擬器硬體加速，一次都沒有開機完成。）

沒檢查過：

- **沒有手指碰過螢幕。** 上面每一次觸控都是測試工具注入模擬器的。
- Android 對真主機：雙指捲動和雙指右鍵沒有測到（`adb` 的輸入指令注入不了兩根手指）。
- iOS 對真主機：手機橫放時的拖曳沒有量到（那時主機那邊的監看已經停了）。
- Tailscale Serve（https）模式沒有試過；它需要一個開了 HTTPS 憑證的真 tailnet。對真主機只驗過 Direct 模式。
- 延遲和掉幀沒有量過。兩台機器那一輪走的是兩台雲端機器之間的通道，不是家裡或行動網路。
- 沒有在實體裝置上跑過。轉場、手勢回饋、觸覺回饋順不順，沒有人實際用過。
- iOS：沒有對實機的編譯目標（`aarch64-apple-ios`）建置過，沒有簽章過。連結設定裡的 `-lresolv` 可能是多的（見 `ios/README.zh-TW.md`）。
- Android：`libtr_ffi.so` 是否符合 16 KB 分頁的對齊要求沒有檢查過；release 版和簽章沒有做過。
- 連線中斷的偵測和重連：只測了判斷用的純函式，沒有對真的網路中斷測過。
- 把文字拆成按鍵送出（按鍵模式，以及對 Linux 主機時的預設）：對照表是這個專案自己寫的美式鍵盤配置，沒有對主機驗證過；用它打 macOS 鎖定畫面的密碼欄也還沒在實機上試過。

## 我的裝置（裝置發現）

桌面版 TailRemote 的「我的裝置」是讀本機 Tailscale 的 peer 清單再逐台探測；
手機沙盒讀不到那份清單，所以這裡用兩條路做到打開就有裝置：

- **已存裝置自動探測**：連過的裝置會記下來（名稱、位址；權杖只進 Android
  Keystore／iOS Keychain 加密儲存，忘記裝置時一起刪）。打開 App 就平行探測
  每台的 `GET /api/device`（不帶權杖），列出在線、延遲和已連線狀態，
  點一台直接連、長按忘記。Android 在 Tailscale VPN 沒開時會送
  `CONNECT_VPN` 廣播喚醒官方 App（它唯一開放的介面，拿不到 peer 清單）。
- **用短名加裝置**：從連過的主機 `/api/status` 學到 tailnet suffix 後，
  打短名（例如 `mac8`）就能探測加入。探測不帶權杖。
- **Tailscale API 唯讀匯入（可選）**：在 Admin console 建只給
  `devices:core:read` 的 OAuth client，把 ID/secret 貼進 App，
  之後打開 App 會自動重新匯入，整個 tailnet 裡探測確認是 TailRemote
  的桌面裝置會自己出現，新裝置也一樣。憑證驗證成功才存，
  之後可以在 App 裡更換或清除。
  Secret 只存在裝置的安全儲存，可隨時去後台撤銷；建 credential 需要
  tailnet 管理員權限。Tailscale 沒有給第三方 App 的登入授權流程，
  所以這一步沒辦法在 App 內一鍵完成。

- **Wake-on-LAN 喚醒**：裝置在線時會記住它的 MAC、LAN broadcast 和
  subnet（來自 `/api/device`／`/api/status` 的 `lan` 清單，離線裝置則靠
  `wakeablePeers` 補，名稱不唯一或已有 MAC 時不配對，免得寫錯台）。
  離線的已存裝置會出現「喚醒」按鈕，點了請在線的已存主機用
  `POST /api/wake` 送 magic packet，同 subnet 的先試、失敗換下一台
  （上游只接受 Tailnet 路徑，Direct 模式回 403）。封包送出不代表
  叫得醒，relay 跟目標在同一個 LAN 才有效，App 文案會講清楚。
  沒有任何已存裝置在線時會明確提示，不會默默失敗。MAC 不是 secret，
  跟裝置清單一起存；權杖仍然只進 Keystore／Keychain。
  降版到舊 build 會遺失存好的 MAC／broadcast／subnet（WoL 要重學），
  裝置清單本身不受影響。

沒驗證過：這套發現流程還沒有在實體手機上對真的 mac8／mac9 類主機跑過，
OAuth 匯入也還沒有用真的 credential 試過；規則本身有 Rust、Kotlin、Swift
三邊的單元測試。

## 文字輸入模式與特殊鍵列

打好的文字有兩種送法，用鍵盤面板裡送出鈕旁邊的按鈕切換：

- **文字模式**：整段文字用一則 JSON `text` 訊息送出，中日韓字元都送得出去。
- **按鍵模式**：一個字元一組按鍵事件（美式鍵盤配置）。對不到實體鍵的字元送不出去，會回報數量。給不接受文字注入的欄位用，例如 macOS 鎖定畫面的密碼欄。

還沒切換過時，模式依主機平台決定：Linux 主機用按鍵模式（它不處理 `text` 訊息），macOS、Windows 和不知道平台時用文字模式；這時按鈕顯示「自動」。切換過之後以你的選擇為準，會記住、重連也套用，不會被主機平台重置。

特殊鍵是兩列：第一列固定不捲動、永遠看得到（⏎ Enter、Esc、Tab、Ctrl、Alt、Shift、Meta、⌫ Backspace）；第二列可以左右捲（方向鍵、Home、End、PgUp、PgDn、Del、F1-F12）。

## 語言

App 內建英文（預設）、繁體中文、簡體中文、日文、韓文、德文、西班牙文和法文。
介面跟著系統語言走（Android 13 以上也可以用系統裡個別 App 的語言設定），App 裡沒有切換語言的選項。
App 和這幾頁文件的翻譯都是機器翻的，沒有請母語人士看過，歡迎指正。
