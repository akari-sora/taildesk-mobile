# TailDesk iPhone 和 iPad 版

[English](README.md) · 繁體中文

這個目錄是 App 的 Swift 部分，用 UIKit 寫成。加密、連線和輸入協定在 Rust（`crates/tr-ffi`）裡，透過 `include/taildesk_ffi.h` 使用。

沒有現成的 App 可以下載。目前只有模擬器版的建置紀錄，還沒有人留下實體裝置版的建置紀錄。見 [docs/TESTED.md](../docs/TESTED.md)（英文）。

## 建置

需要一台裝了 Xcode 的 Mac、用 [rustup](https://rustup.rs) 安裝的 Rust，還有 [XcodeGen](https://github.com/yonaskolb/XcodeGen)（`brew install xcodegen`）。

**在模擬器裡**（Apple 晶片的 Mac，不需要 Apple 帳號）：

```sh
rustup toolchain install                       # rust-toolchain.toml 指定的版本
rustup target add aarch64-apple-ios-sim
cargo build -p tr-ffi --release --locked --target aarch64-apple-ios-sim
cd ios
xcodegen generate
open TailDesk.xcodeproj
```

在 Xcode 選 `TailDesk` 這個 scheme 和一個模擬器，然後按執行。

**在自己的 iPhone 或 iPad 上：** 步驟相同，編譯目標換成 `aarch64-apple-ios`。在 Xcode 的 *Signing & Capabilities* 選自己的 team，並把 `com.example.taildesk` 換成自己的識別碼。免費的 Apple 帳號就可以，但 App 每 7 天要重裝一次。`xcodegen generate` 會重寫專案，這兩項設定要再選一次。

**測試：** 不需要 Rust 函式庫，也不需要帳號。

```sh
xcodebuild test -project TailDesk.xcodeproj -scheme TailDeskTests \
  -destination 'platform=iOS Simulator,name=<模擬器名稱>' CODE_SIGNING_ALLOWED=NO
```

`xcrun simctl list devices available` 會列出名稱。

**如果連結失敗**，而且和 `-lresolv` 或 `-liconv` 有關：下面的指令會列出 Rust 部分需要的系統函式庫，清單寫在 `project.yml` 的 `OTHER_LDFLAGS`。

```sh
cargo rustc -p tr-ffi --release --target aarch64-apple-ios --crate-type staticlib -- --print native-static-libs
```

`project.yml` 寫的是 `libtr_ffi.a` 的完整路徑，因為 `-ltr_ffi` 會先找到旁邊的動態函式庫。

## 檔案

| `TailDesk/` 裡的檔案 | 內容 |
|---|---|
| `MainViewController.swift` | 連線頁、電腦清單、遠端畫面那一頁 |
| `RemoteSessionView.swift` | 觸控和 Apple Pencil、游標、縮放 |
| `KeyRowView.swift`、`SettingsViewController.swift`、`Theme.swift` | 按鍵列、設定、顏色和尺寸 |
| `SessionController.swift` | 一次連線從頭到尾；只有這個檔案會呼叫 Rust 部分 |
| `SessionDecisions.swift` | 決策：遇到某件事時做什麼。不用 UIKit，由 `TailDeskTests` 測試 |
| `VideoDecoderPipeline.swift` | 用 VideoToolbox 解碼並顯示影像 |
| `TailRemoteApiClient.swift`、`HostReport.swift`、`Takeover.swift` | 對電腦的 HTTP 請求、電腦回報的狀態、判斷是不是被另一台裝置接手 |
| `Discovery.swift`、`TailscaleApiClient.swift`、`TailscaleNetProbe.swift` | 電腦清單、鑰匙圈、喚醒、從 Tailscale 匯入 |
| `AppSettings.swift` | 設定，存在 `UserDefaults` |
| `DemoMode.swift`、`PerfProbe.swift` | 示範模式（`-demo session` 等）、量測繪圖速度 |

## 選擇和理由

| | |
|---|---|
| iOS 版本 | 15 以上 |
| 畫面 | 每秒 60 張、最高 25 Mbps、大小照這台裝置的螢幕；只有主螢幕 |
| 影像格式 | 兩邊都支援就用 HEVC，否則用 H.264。HEVC 失敗時用 H.264 再連一次。模擬器用 H.264 |
| 第一次連線失敗 | App 會說明原因，不會自己再試 |
| 之後斷線 | 自己重新連線，多久試一次、試到什麼時候由 Rust 部分決定 |
| 20 秒沒有畫面 | 放棄 |
| token、Tailscale 憑證、裝置編號 | 放在鑰匙圈，只留在這台裝置。電腦接受 token 之後才會存下來，移除電腦時一起刪掉 |
| 電腦清單 | 放在 `UserDefaults`，不含 token |

## 區域網路和沒有加密的 HTTP

Direct 模式下，TailRemote 只提供 `http://<IP>:<埠號>`，iOS 預設會擋下來。`Info.plist` 只打開 `NSAllowsLocalNetworking`，放行 IP 位址、沒有網域的名稱和 `.local`。所以請輸入 IP 位址，不要輸入名稱。Tailscale 的位址（100.x）算不算在內，還沒有在裝置上試過。

第一次直接連線時，iOS 會詢問區域網路權限。如果拒絕，App 會顯示主機沒有及時回應。開關在「設定 → 隱私權與安全性 → 區域網路」。透過 Tailscale 連線不需要這個權限。

## 已知的限制

- 不支援實體鍵盤、選擇螢幕、逐字打出剪貼簿和聲音。
- 退到背景時 iOS 會停住 App，連線就會中斷。回到 App 時會重新連線。
