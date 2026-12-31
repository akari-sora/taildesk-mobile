# TailDesk

[English](README.md) · 繁體中文 · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailDesk 是 Android、iPhone 和 iPad 上的 App，讓你看到自己電腦的畫面，並直接操作它。

電腦上要先執行 [TailRemote](https://github.com/LewisOrton/tailremote)，那是另一個開放原始碼的程式，支援 Mac、Windows 和 Linux。TailDesk 只能連 TailRemote，不能連 VNC、Windows 遠端桌面或 TeamViewer。適合已經在用 TailRemote、或打算用它，並透過 [Tailscale](https://tailscale.com) 或同一個區域網路連到自己電腦的人。

![手機和平板上的電腦清單、橫放和直放的遠端畫面，以及按鍵列](docs/showcase/android-0.3.0.png)

*0.3.0 版的 Android 畫面（示範模式）：手機和平板上的電腦清單、遠端畫面和按鍵列。*

## 能做什麼

| | Android | iPhone、iPad |
| --- | --- | --- |
| 觸控像觸控板：移動、點擊、右鍵、拖曳、捲動、縮放 | 有 | 有 |
| 觸控筆（S Pen、Apple Pencil）指哪裡就點哪裡，沒有筆壓 | 有 | 有 |
| 輸入任何語言的文字；Esc、Ctrl、方向鍵、F1 到 F12；Windows 的 Ctrl+Alt+Del | 有 | 有 |
| 電腦清單，看得到是否在線；透過另一台喚醒睡著的電腦 | 有 | 有 |
| 實體鍵盤、滑鼠和觸控板 | 有 | 沒有 |
| 快速鍵清單、密碼輸入、把剪貼簿逐字打過去 | 有 | 沒有 |
| 文字雙向複製貼上 | 有 | 沒有 |
| 聽電腦的聲音（一開始是關的） | 有 | 沒有 |
| 檔案雙向傳輸：照片和檔案傳到電腦，電腦上複製的檔案存到手機 | 有 | 沒有 |
| 自己編排的快速鍵按鈕、完整的電腦鍵盤、畫面旁邊黑邊上的按鈕 | 有 | 沒有 |
| 直接觸控（點哪裡游標就到哪裡）、僅觀看、浮在其他 App 上的小窗 | 有 | 沒有 |
| 選擇螢幕 | 有 | 只有主螢幕 |
| 選擇幀率、碼率和畫面大小 | 有 | 沒有：60 fps，最高 25 Mbps |

一次只顯示一台電腦。

**測試到什麼程度：** 0.3.0 在一支實體手機（Galaxy Note9，Android 10）上連過一台真的 Mac，鍵盤、滑鼠和觸控板是在模擬器裡測的。0.4.0 和裡面的新功能都只在模擬器裡測過。還沒試過：Windows 或 Linux 電腦、平板、真的鍵盤滑鼠、真的 iPhone。細節見 [docs/TESTED.md](docs/TESTED.md)（英文）。

## 安裝

**Android 9 以上**，64 位元：從本專案的 Releases 下載 `TailDesk-0.4.1.apk`，在手機上打開，Android 會請你允許安裝。這個 App 沒有上架商店，也不會自動更新。0.3.2 之後的每一版有兩個檔案：`TailDesk-<版本>.apk` 給手機和平板用，`TailDesk-<版本>-x86_64.apk` 只給模擬器和 Intel、AMD 處理器的 Chromebook 用。要確認檔案是真的：

```sh
apksigner verify --print-certs TailDesk-0.4.1.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner` 在 Android SDK 裡：SDK 資料夾底下的 `build-tools/<版本>/apksigner`。

**iPhone 和 iPad（iOS 15 以上）：** 沒有現成的 App，要用裝了 Xcode 的 Mac [自己建置](ios/README.zh-TW.md)。

## 連線

1. 在電腦上裝好 TailRemote。Mac 要允許它「螢幕錄製」和「輔助使用」。
2. 在 TailDesk 輸入 TailRemote 顯示的位址：
   - `https://…` 走 Tailscale。Tailscale 要開著，不用 token。
   - `http://192.168.…:埠號` 是直接連線（Direct 模式），還要輸入 TailRemote 顯示的 token。
3. 按「連線」。之後這台電腦會出現在「我的裝置」，長按可以移除。

沒有電腦也可以用「示範模式」看看介面。

## 權限和隱私

- **沒有人在看。** 不用帳號，沒有廣告、統計或當機回報。我們什麼都收不到。
- **Android 權限：** 網路；讀取網路狀態，用來找 Tailscale 和 Wi-Fi 的位址；通知、前景服務和讓處理器保持醒著，離開 App 之後檔案也傳得完；儲存空間，只有 Android 9 要，用來存收到的檔案；Android 16.1 以上另外有一項，用來接收實體鍵盤的 Win 或 ⌘ 鍵。**iOS** 在直接連線時會詢問區域網路權限。
- **存在裝置上的資料：** 電腦的名稱和位址、喚醒用的網路卡位址，還有你的設定。token、Tailscale 憑證和一組隨機的裝置編號會用 Android Keystore 的金鑰加密，或放在 iOS 鑰匙圈。Android 不會把這些資料放進備份。
- **打開 App 時，** 它會問清單裡的每台電腦是否在線，不會送出 token。Tailscale 沒開、而清單裡有電腦需要它的話，Android 版會請 Tailscale App 連線。
- **`http` 沒有加密。** token 和檔案都是明文傳送，建立加密畫面之前的交換也是。只在你信任的網路使用，或用 Tailscale 位址。Android 版只接受私有網段和 Tailscale 位址的 `http`。
- **「從 Tailscale 匯入」可用可不用。** 它用你自己建立的憑證向 `api.tailscale.com` 查詢你的裝置，只有你按下去才會查。
- **剪貼簿：** 手機的剪貼簿只在你按「貼上」或「把剪貼簿逐字打過去」時讀取。在電腦上複製的文字，要你按「複製到手機」才會寫進手機。
- **檔案：** 只有你在 App 裡選了，或分享給 TailDesk，才會送到電腦。在電腦上複製的檔案會列出來，要你按「存到手機」才會寫進手機，放在 *Download/TailDesk*。
- **其他電腦：** 用 `https` 連上之後，Android 版會問那台電腦，你的 Tailscale 網路裡還有哪些 TailRemote 電腦。它只告訴你有幾台，要加哪幾台由你選。

## 回報問題

在這裡開一個 issue，照表格填寫。不要貼出 token，截圖裡的位址和名稱請先遮掉。資安問題請看 [SECURITY.md](SECURITY.md)（英文）。想幫忙的話請看 [CONTRIBUTING.md](CONTRIBUTING.md)（英文）。

## 建置

`scripts/test.sh` 執行測試，`scripts/build-android.sh` 產生 APK。[docs/BUILDING.md](docs/BUILDING.md)（英文）從一台空的電腦開始說明。版本變更見 [CHANGELOG.md](CHANGELOG.md)（英文）。

## 授權

[AGPL-3.0-only](LICENSE)。協定的來源和內含軟體的授權見 [NOTICE.md](NOTICE.md)（英文）。

App 和這一頁的翻譯是機器翻的，歡迎指正。
