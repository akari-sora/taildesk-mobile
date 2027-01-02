# TailDesk

[English](README.md) · [繁體中文](README.zh-TW.md) · 简体中文 · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailDesk 是 Android、iPhone 和 iPad 上的应用，让你看到自己电脑的画面，并直接操作它。

电脑上要先运行 [TailRemote](https://github.com/LewisOrton/tailremote)，那是另一个开源程序，支持 Mac、Windows 和 Linux。TailDesk 只能连接 TailRemote，不能连接 VNC、Windows 远程桌面或 TeamViewer。适合已经在用 TailRemote、或打算用它，并通过 [Tailscale](https://tailscale.com) 或同一个局域网连接自己电脑的人。

![手机和平板上的电脑列表、横放和竖放的远程画面，以及按键栏](docs/showcase/android-0.3.0.png)

*0.3.0 版的 Android 画面（演示模式）：手机和平板上的电脑列表、远程画面和按键栏。*

## 能做什么

| | Android | iPhone、iPad |
| --- | --- | --- |
| 触摸像触控板：移动、点击、右键、拖动、滚动、缩放 | 有 | 有 |
| 手写笔（S Pen、Apple Pencil）指哪里就点哪里，没有压感 | 有 | 有 |
| 输入任何语言的文字；Esc、Ctrl、方向键、F1 到 F12；Windows 的 Ctrl+Alt+Del | 有 | 有 |
| 电脑列表，能看到是否在线；通过另一台唤醒休眠的电脑 | 有 | 有 |
| 实体键盘、鼠标和触控板 | 有 | 没有 |
| 快捷键列表、密码输入、把剪贴板逐字打过去 | 有 | 没有 |
| 文字双向复制粘贴 | 有 | 没有 |
| 听电脑的声音（默认关闭） | 有 | 没有 |
| 文件双向传输：照片和文件传到电脑，电脑上复制的文件存到手机 | 有 | 没有 |
| 自己编排的快捷键按钮、完整的电脑键盘、画面旁边黑边上的按钮 | 有 | 没有 |
| 直接触控（点哪里光标就到哪里）、仅观看、浮在其他应用上的小窗 | 有 | 没有 |
| 选择显示器 | 有 | 只有主显示器 |
| 选择帧率、码率和画面大小 | 有 | 没有：60 fps，最高 25 Mbps |

一次只显示一台电脑。

**测试到什么程度：** 0.3.0 在一部实体手机（Galaxy Note9，Android 10）上连接过一台真实的 Mac，键盘、鼠标和触控板是在模拟器里测的。0.4.0 和里面的新功能都只在模拟器里测过。还没试过：Windows 或 Linux 电脑、平板、真实的键盘鼠标、真实的 iPhone。详情见 [docs/TESTED.md](docs/TESTED.md)（英文）。

## 安装

**Android 9 及以上**，64 位：从本项目的 Releases 下载 `TailDesk-0.4.2.apk`，在手机上打开，Android 会请你允许安装。这个应用没有上架商店，也不会自动更新。0.3.2 之后的每个版本有两个文件：`TailDesk-<版本>.apk` 给手机和平板用，`TailDesk-<版本>-x86_64.apk` 只给模拟器和 Intel、AMD 处理器的 Chromebook 用。要确认文件是真的：

```sh
apksigner verify --print-certs TailDesk-0.4.2.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner` 在 Android SDK 里：SDK 文件夹下的 `build-tools/<版本>/apksigner`。

**iPhone 和 iPad（iOS 15 及以上）：** 没有现成的应用，要用装有 Xcode 的 Mac [自己构建](ios/README.md)（英文）。

## 连接

1. 在电脑上装好 TailRemote。Mac 要允许它“屏幕录制”和“辅助功能”。
2. 在 TailDesk 输入 TailRemote 显示的地址：
   - `https://…` 走 Tailscale。Tailscale 要开着，不需要 token。
   - `http://192.168.…:端口` 是直接连接（Direct 模式），还要输入 TailRemote 显示的 token。
3. 点“连接”。之后这台电脑会出现在“我的设备”，长按可以移除。

没有电脑也可以用“演示模式”看看界面。

## 权限和隐私

- **没有人在看。** 不需要账号，没有广告、统计或崩溃报告。我们什么都收不到。
- **Android 权限：** 网络；读取网络状态，用来找 Tailscale 和 Wi-Fi 的地址；通知、前台服务和保持处理器唤醒，离开应用后文件也能传完；存储，只有 Android 9 需要，用来保存收到的文件；Android 16.1 及以上另有一项，用来接收实体键盘的 Win 或 ⌘ 键。**iOS** 在直接连接时会询问本地网络权限。
- **存在设备上的数据：** 电脑的名称和地址、唤醒用的网卡地址，还有你的设置。token、Tailscale 凭据和一组随机的设备编号会用 Android Keystore 的密钥加密，或放在 iOS 钥匙串。Android 不会把这些数据放进备份。
- **打开应用时，** 它会问列表里的每台电脑是否在线，不会发送 token。Tailscale 没开、而列表里有电脑需要它的话，Android 版会请 Tailscale 应用连接。
- **`http` 没有加密。** token 和文件都是明文传输，建立加密画面之前的交换也是。只在你信任的网络使用，或用 Tailscale 地址。Android 版只接受私有网段和 Tailscale 地址的 `http`。
- **“从 Tailscale 导入”可用可不用。** 它用你自己创建的凭据向 `api.tailscale.com` 查询你的设备，只有你点它时才会查。
- **剪贴板：** 手机的剪贴板只在你点“粘贴”或“把剪贴板逐字打过去”时读取。在电脑上复制的文字，要你点“复制到手机”才会写进手机。
- **文件：** 只有你在应用里选了，或分享给 TailDesk，才会发送到电脑。在电脑上复制的文件会列出来，要你点“保存到手机”才会写进手机，放在 *Download/TailDesk*。
- **其他电脑：** 用 `https` 连接之后，Android 版会问那台电脑，你的 Tailscale 网络里还有哪些 TailRemote 电脑。它只告诉你有几台，要添加哪几台由你选。

## 报告问题

在这里开一个 issue，按表格填写。不要贴出 token，截图里的地址和名称请先遮住。安全问题请看 [SECURITY.md](SECURITY.md)（英文）。想帮忙的话请看 [CONTRIBUTING.md](CONTRIBUTING.md)（英文）。

## 构建

`scripts/test.sh` 运行测试，`scripts/build-android.sh` 生成 APK。[docs/BUILDING.md](docs/BUILDING.md)（英文）从一台空电脑开始说明。版本变更见 [CHANGELOG.md](CHANGELOG.md)（英文）。

## 许可证

[AGPL-3.0-only](LICENSE)。协议的来源和内含软件的许可证见 [NOTICE.md](NOTICE.md)（英文）。

应用和这一页的翻译是机器翻译的，欢迎指正。
