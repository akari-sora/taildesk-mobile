# TailDesk Android 版

[English](README.md) · 繁體中文

這個目錄是 App 的 Kotlin 部分：畫面、觸控、鍵盤和滑鼠、對電腦的 HTTP 請求，還有一次連線從開始到結束的流程。影像、加密和輸入協定在 Rust（`crates/tr-ffi`）裡。

怎麼建置：[docs/BUILDING.md](../docs/BUILDING.md)（英文）。在什麼環境試過：[docs/TESTED.md](../docs/TESTED.md)（英文）。

## 檔案

都在 `app/src/main/java/com/taildesk/mobile/`。標 * 的不需要 Android 裝置，單元測試在 `app/src/test`。

| 檔案 | 內容 |
|---|---|
| `MainActivity.kt`、`ConnectPage.kt`、`HostRows.kt`* | 主要的 Activity、設定，以及列出電腦的首頁 |
| `SessionScreen.kt`、`BarLogic.kt`* | 遠端畫面那一頁：浮動控制列、選單、按鍵面板、訊息 |
| `RemoteSessionView.kt` | 顯示畫面，接收觸控、筆和滑鼠 |
| `GestureLogic.kt`*、`GestureMath.kt`*、`StylusLogic.kt`* | 判斷觸控和筆的動作是什麼意思 |
| `HardwareInput.kt`、`HardwareKeyboard.kt`*、`HardwareKeys.kt`*、`MouseLogic.kt`*、`SystemKeys.kt` | 實體鍵盤、滑鼠和觸控板 |
| `SessionLogic.kt`* | 決策：在某個狀態下遇到某件事，接下來做什麼 |
| `SessionController.kt` | 照決策執行：HTTP、offer、啟動、重連、結束 |
| `SessionHandle.kt`* | 包住原生的工作階段，確保只銷毀一次 |
| `NativeBridge.kt` | Rust 匯出的函式，名稱和型別要完全一致 |
| `HostEndpoint.kt`* | 檢查使用者輸入的位址 |
| `TailRemoteApiClient.kt`、`Takeover.kt`* | 對電腦的 HTTP 請求；判斷是不是被另一台裝置接手 |
| `Discovery.kt`*、`SavedHosts.kt`*、`TailscaleApiClient.kt` | 電腦清單、在線檢查、喚醒、從 Tailscale 匯入 |
| `PeerList.kt`*、`TailscaleImport.kt`* | 其他電腦：從連上的電腦或從 Tailscale 得知 |
| `HostClipboard.kt`*、`ClipboardPanel.kt`、`ClipboardTyping.kt`* | 複製貼上、把剪貼簿逐字打過去 |
| `KeyPanel.kt`、`KeyRepeat.kt`*、`RemoteShortcut.kt`*、`ComputerKeys.kt`*、`SpecialKeys.kt`*、`StickyModifiers.kt`* | 按鍵面板的三頁：輸入法、自己編的快捷鍵、電腦鍵盤 |
| `SideButtons.kt`、`SideKeys.kt`* | 畫面旁邊黑邊裡的按鈕；判斷位置夠不夠；小窗的形狀 |
| `TransferCenter.kt`、`TransferQueue.kt`*、`TransferService.kt`、`TransferPanel.kt` | 傳檔案：一次一個，在前景服務裡進行，有進度，可以取消 |
| `HostFiles.kt`*、`PhoneDownloads.kt`、`ShareActivity.kt`、`SignedIn.kt`* | 電腦提供的檔案、存到手機、「分享 → TailDesk」，以及為此向電腦認證 |
| `SoundPlayer.kt`、`SoundBuffer.kt`* | 電腦的聲音 |
| `FastWifi.kt` | 看著畫面時不讓手機的 Wi-Fi 打瞌睡 |
| `ConnectionPanel.kt`、`ConnectionFacts.kt`*、`LiveStats.kt`* | 顯示連線數字的面板 |
| `Displays.kt`*、`StreamMode.kt`*、`PictureSize.kt`* | 螢幕、幀率、碼率、畫面大小 |
| `SecureStore.kt`、`ClientId.kt`*、`AppSettings.kt` | 加密儲存、隨機的裝置編號、設定 |

## 選擇和理由

| | |
|---|---|
| 套件名稱 | `namespace` 的 `com.taildesk.mobile` 是原生函式名稱的一部分，不能改；`applicationId` 可以改 |
| Android 版本 | 9（API 28）以上，因為解碼用到的函式從那一版才有。目標是 API 35 |
| 函式庫 | 只有 Kotlin 標準函式庫；測試另外用 JUnit 4 |
| 縮減 | 正式版會拿掉沒有用到的 Kotlin 程式碼和資源（R8）。Rust 用名稱尋找 `NativeBridge` 和 `Listener` 的方法，所以 `proguard-rules.pro` 保留這兩個。名稱不混淆，錯誤紀錄才看得懂。這個資料夾的 `build.gradle.kts` 指定了比 Android Gradle Plugin 內附更新的 R8，因為它拿掉的更多 |
| 啟動設定檔 | `app/startup-profile.txt` 列出打開 App 時和每次觸控都會跑的程式，建置時變成 `assets/art-profile/baseline.prof`。Android 15 起，安裝 APK 時系統就先把這些編好；更舊的版本不看這個檔案 |
| APK | 一種處理器一個。原生函式庫和程式碼在 APK 裡不壓縮：Android 直接從那裡執行，不會另外解開一份 |
| 權限 | `INTERNET`、`ACCESS_NETWORK_STATE`；傳檔案用的 `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`、`WAKE_LOCK`（看畫面時也用來不讓 Wi-Fi 睡著），以及只在 Android 9 用到的 `WRITE_EXTERNAL_STORAGE`；還有 Android 16.1 以上接收 Win 和 ⌘ 鍵用的 `CAPTURE_KEYBOARD` |
| 備份 | 關閉。token 換到別的裝置本來就讀不出來 |

## 沒有加密的 HTTP

Direct 模式下，TailRemote 只提供 `http://<IP>:<埠號>`。Android 只能照主機名稱開放未加密的流量，不能照位址範圍，而位址事先不會知道。所以 `res/xml/network_security_config.xml` 對整個 App 開放，限制寫在程式裡：

- `HostEndpoint.parse` 只在位址是 10.0.0.0/8、172.16.0.0/12、192.168.0.0/16 或 100.64.0.0/10（Tailscale）的 IPv4 時接受 `http://`，其他都要 `https://`。
- 請求不跟著轉址走。App 裡沒有 WebView。
- HTTPS 只信任 Android 內建的憑證。

前面沒寫 `http://` 或 `https://` 時，IPv4 位址當成 `http://`，其他當成 `https://`。

## 資料放在哪裡

- `SecureStore`：token、Tailscale 憑證和裝置編號，用 AES-256-GCM 加密，金鑰不會離開 Android Keystore。電腦接受 token 之後才會存下來，移除電腦時一起刪掉。
- `AppSettings`：設定和電腦清單（名稱、位址、螢幕、網路卡位址），沒有加密，只有這個 App 讀得到。輸入的位址裡如果有 token，存之前會先拿掉。
- 紀錄檔：平常什麼都不寫。執行 `adb shell setprop log.tag.TailDesk DEBUG` 之後，會寫座標、次數和狀態，不會寫輸入的文字、位址或 token。

## 連線的行為

- 第一次連線失敗時，App 會說明原因，不會自己再試。
- 2 秒沒收到電腦的封包就顯示連線不穩，6 秒就當成斷線並重新連線。等待時間從 0.5 秒開始（Direct 模式 2 秒），每次加倍，最長 30 秒；累計等超過 180 秒就放棄。按「現在試」、換了網路或回到 App 時不用等完。
- token 不對會回到連線頁。其他的拒絕會結束連線，並顯示電腦給的原因。
- HEVC 解碼器失敗時，用 H.264 再連一次。
- 別的裝置接手這台電腦時，App 不會搶回來，會問你要不要拿回來。
- HTTP 通、但連續兩次都收不到影像封包時，會說明防火牆擋住了 UDP。
- TailRemote 支援的話，換螢幕、幀率和碼率不用重新連線。換畫面大小需要。
- App 退到背景時，會放開還按著的按鍵和滑鼠鍵。

## 觸控

| 手勢 | 動作 |
|---|---|
| 單指移動 | 移動游標，像觸控板 |
| 一指、兩指、三指輕點 | 左鍵、右鍵、中鍵 |
| 按住 0.35 秒，或輕點後再按住，然後移動 | 拖曳 |
| 兩指移動 | 捲動 |
| 兩指開合 | 縮放，最大 4 倍。用兩指連點兩下回到原來大小 |

「更多 → 直接觸控」讓游標直接到手指的位置，不再像觸控板那樣移動。其他手勢都一樣。

使用實體鍵盤時，Ctrl+Alt+Shift 加上 Z 鎖住滑鼠，X 切換全螢幕，K 打開按鍵面板，I 切換輸入法，S 打開快速鍵清單，Q 中斷連線。

## 已知的限制

- 剪貼簿只有文字，而且要按了才會動。檔案有自己的面板。
- 檔案一個一個傳。中斷的檔案要從頭再傳。不能傳資料夾。
- 在電腦上複製的檔案，Mac 和 Windows 版的 TailRemote 會提供給手機；Linux 版要 2.5.0 以上。
- 聲音要自己打開：在設定裡，或連線時按「更多 → 聲音」。關掉只是不播放，電腦到下一次連線之前還是會送。App 不在畫面上時不會播放。
- 滑鼠停在螢幕最上面那一排時，Android 會叫出狀態列。鎖定滑鼠就不會。
- 逐鍵輸入（「按鍵」模式、把剪貼簿逐字打過去、密碼）假設電腦用美式鍵盤配置。那種鍵盤上沒有的字不會送出，App 會說有幾個。
- 清單最多 100 台電腦，滿了會說，不會再加。
- Linux 電腦預設送按鍵而不是文字，因為 Linux 版的 TailRemote 不接受文字。
