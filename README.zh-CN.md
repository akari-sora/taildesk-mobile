# taildesk-mobile

[English](README.md) · [繁體中文](README.zh-TW.md) · 简体中文 · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailRemote 主机的手机客户端（protocol 核对到 v2.3.1；真主机连接记录是 v2.1.0）。核心用 Rust 编写，Android（Kotlin）和 iOS（Swift）各有一层薄壳。
许可证是 AGPL-3.0（仅第 3 版，`AGPL-3.0-only`），全文在 [LICENSE](LICENSE)；协议来源和其他注意事项见 [NOTICE.md](NOTICE.md)。

## 展示

![TailDesk：iPhone 模拟器横屏时看到的远程 Mac 桌面、Android 模拟器里看到的远程 Windows 桌面，以及 Mac 主机自己的屏幕](docs/showcase/hero.png)

**下面每一张手机画面都是模拟器上的真实截图**，在 GitHub Actions 的机器上由模拟器自带的截图命令保存，内容没有修饰过
（横屏的几张保存下来是竖向的，已经转正）；图上的外框、背景和说明文字是用 `tools/showcase/make_gallery.py` 排上去的。

### 连接到真实主机

![iOS 模拟器里的 TailDesk 连接到 macOS 上的 TailRemote v2.1.0：远程桌面、从手机输入的文字、主机那边统计触摸事件的窗口，右边是主机自己的屏幕](docs/showcase/real-session.png)

**iOS。** iOS 模拟器里的 TailDesk 用 Direct 模式连接到 TailRemote v2.1.0 主机，两者运行在同一台 GitHub Actions 的 macOS 机器上（提交 `53f491a`，`.github/workflows/real-host.yml`）。
手机上显示的是那台 Mac 的桌面；从手机发送的文字出现在主机上打开的文档里，右边那张图是在主机本身上截取的。
接着由一个 UI 测试把触摸注入 App，主机上一个小小的监视窗口统计实际收到的事件：单指拖动使主机的光标移动，轻点是一次鼠标左键点击，双指轻点是一次鼠标右键点击，
长按后拖动会一直按住左键，双指平移会滚动，Esc 键和键盘输入的文字也都送达了。
桌面上的文档、监视窗口和壁纸是由测试脚本打开和设置的。

![Android 模拟器里的 TailDesk 连接到 Windows 上的 TailRemote v2.1.0：远程桌面、从手机输入到记事本里的文字、轻点打开的开始菜单，右边是主机自己的屏幕](docs/showcase/real-session-android.png)

**Android。** Android 模拟器（API 34，运行在 GitHub Actions 的 Linux 机器上）里的 TailDesk 用 Direct 模式连接到另一台运行 Windows 的机器上的 TailRemote v2.1.0 主机，
走的是 workflow 在两台机器之间搭建的 WireGuard 隧道（提交 `f577960`）。
大约五秒连接成功。从手机发送的文字出现在主机的记事本里，滑动使主机的光标移动，轻点打开了开始菜单，长按后拖动移动了一个窗口，
旋转屏幕之后连接仍然保持，一直持续到那一轮运行结束（大约五分钟）。

这些没有涵盖的内容：触摸是由测试工具注入的，不是手指操作的；Android 上的双指手势和 iPhone 横屏时的拖动没有测试到；
Tailscale Serve 模式和实体手机还没有试过（见下面“检查过和没检查过的”）。

### Android

![Android 的八个画面：连接页、连接失败的提示、正在连接、正在重新连接、连接不稳定、远程画面、特殊键栏、设置](docs/showcase/android-screens.png)

Android 14（API 34，x86_64）模拟器，提交 `97fff0b` 的 debug APK。
角落标有“演示画面”的几张是 App 内置的演示模式：测试图案由 App 自己在本地绘制，不经过网络，也不发送任何输入。
正在连接、正在重新连接、连接不稳定这几个状态，也是由演示模式直接切换出来展示布局的，不是真实的连接过程。

### iOS

![iOS 的八个画面：连接页、连接失败的提示、正在连接、正在重新连接、连接不稳定、远程画面、特殊键栏、设置](docs/showcase/ios-screens.png)

iPhone 模拟器（Xcode 16.4），提交 `97fff0b` 的未签名构建。这一组同样是演示模式；连接到真实主机的画面在上面那一节。

### 横屏

![iPhone 横屏时的远程 Mac 桌面，和 Android 手机横屏时的远程 Windows 桌面（都是在连接到真实主机时截取的）](docs/showcase/landscape.png)

和上面是同样的两次连接；各自连接成功之后把手机转为横屏。

### 轮播

![同一批截图的轮播](docs/showcase/tour.gif)

这是把演示模式的**静态截图**一张接一张拼起来的轮播。它**不是录屏**；转场和手势的动画在这里看不到。

### 流畅度（模拟器上的粗略测量）

| 项目 | Android 模拟器 | iOS 模拟器 |
|---|---|---|
| 冷启动到第一个画面，三次 | 4014、2828、2358 ms（`am start -W` 的 TotalTime） | 300、341、301 ms（进程启动到第一帧） |
| 演示模式下的帧时间 | 91 帧，中位数 109 ms，第 90 百分位 150 ms（`dumpsys gfxinfo`，期间用命令滑动屏幕） | 每次 250 帧，平均 16.67 ms，超过 25 ms 的有 0 帧（显示刷新回调之间的间隔） |

这些数字**只能作为粗略参考**：Android 模拟器没有 GPU，用软件渲染，测到的慢无法归因于 App 或模拟器中的任何一方；iOS 模拟器运行在云端的 Mac 上，不代表手机。
测量的是演示模式（本地绘制的图案），**不是真实的视频解码路径**。实体手机上以及连接真实主机时的延迟和丢帧都没有测量过。
数字来自提交 `0ca23d8` 的那一轮 GitHub Actions 运行。

### 测试输出

`cargo test --workspace` 在 Linux x86_64 上的原始输出在 [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt)（95 个测试通过，提交 `53f491a`）。

## 内容

| 路径 | 内容 |
|---|---|
| `crates/tr-proto` | HTTP 信令的类型、输入数据包格式、H.264/HEVC 访问单元和 SPS 解析、屏幕坐标转换、重连间隔 |
| `crates/tr-input` | 指针、滚轮、键盘和文本输入的状态机 |
| `crates/tr-rtc` | 用 `str0m` 0.26.0 编写的 WebRTC 会话，运行在一条 IO 线程上 |
| `crates/tr-ffi` | 给 iOS 的 C API（`include/taildesk_ffi.h`），以及给 Android 的 JNI 入口和 MediaCodec 解码 |
| `tools/desktop-smoke` | 在桌面上对一台主机运行一次连接的命令行工具 |
| `android/` | Android App 的源代码及其 Gradle 配置文件（`*.gradle.kts`；没有 Gradle wrapper）。见 [android/README.md](android/README.md) |
| `ios/` | iOS App 的源代码和 XcodeGen 的项目描述 `project.yml`（没有 `.xcodeproj`；要用 XcodeGen 生成）。见 [ios/README.md](ios/README.md) |

两个平台的 App 都在 GitHub Actions 上构建过（见下面“云端构建”），没有在实体设备上运行过。Android 模拟器、iOS 模拟器和 `desktop-smoke` 都各自连接过真实主机（见下面“检查过和没检查过的”）。

`tr-ffi` 同时生成动态库和静态库（`crate-type = ["cdylib", "staticlib"]`）：Android 使用 `libtr_ffi.so`；
在 iOS 的输出目录里 `libtr_ffi.dylib` 和 `libtr_ffi.a` 并排放在一起，所以 `ios/project.yml` 用完整路径链接 `.a`，而不用 `-ltr_ffi`。

## 在桌面上构建和测试

需要 Rust 1.89 或更高版本，以及一个 C 编译器（原因见下面“加密后端”）。

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # type-check the Android JNI and decoding code on the desktop
cargo build -p desktop-smoke --release
```

`desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]` 的退出码：
0 至少收到一个关键帧；1 连接之前的某一步失败；2 引擎错误；3 没有关键帧；4 连接中断。
`kill-held-input` 会故意强行结束，总是返回 0。退出码 0 不代表各模式要检验的行为是正确的；那要在主机那边检查。

## 加密后端

工作区使用 `str0m` 的 `rust-crypto` 特性。这种配置仍然会编译 C 和汇编：

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0 (feature rcgen) → aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto` 启用了 `dimpl` 的 `rcgen` 特性，而 `dimpl` 的 `rcgen` 特性会带入它的 `aws-lc-rs` 特性。
所以为 Android 构建时需要 NDK 的工具链（`aarch64-linux-android-clang`）；没有的话，构建会停在 `aws-lc-sys` 的构建脚本上。

`cargo tree` 显示，改用 `str0m` 的 `apple-crypto` 特性时，依赖图里没有 `aws-lc-sys`。
这只是看过依赖图，没有编译过任何东西。`str0m-apple-crypto` 的构建脚本会用到 Swift 工具链。工作区目前还没有改用它。

## 云端构建

`.github/workflows/ci.yml` 在 GitHub Actions 上构建，所以不需要自己的 Mac 或 Android SDK：

| 任务 | 机器 | 做什么 | 什么时候运行 |
|---|---|---|---|
| Rust 核心 | Linux | 构建、测试、`host-typecheck`，以及用 `rust-version` 声明的最低版本做一次检查 | 每次推送 |
| Android | Linux | 用 NDK 构建 `libtr_ffi.so`（arm64-v8a、x86_64）；Gradle 运行单元测试并打包 debug APK | 每次推送 |
| Android 模拟器截图 | Linux | 把 APK 安装到模拟器里，用演示参数截取每个画面，并粗略测量启动时间和帧时间 | 手动触发，或提交信息包含 `[ci shot]` 时 |
| iOS | macOS | XcodeGen 生成项目、运行单元测试、构建 Rust 静态库、构建模拟器用的 App（未签名）、用演示参数截取每个画面，并粗略测量启动时间和帧时间 | 手动触发，或提交信息包含 `[ci ios]` 时 |
| 连接真实主机（`real-host.yml`） | Windows、Linux、macOS | 下载 TailRemote v2.1.0 主机，并在一台 Windows 或 macOS 机器上运行它。`desktop-smoke` 和 iOS 模拟器在同一台机器上连接；Android 模拟器运行在第二台机器（Linux）上（在托管的机器当中，Linux 的那些才有模拟器需要的硬件加速），通过两台机器之间搭建的 WireGuard 隧道连到 Windows 主机。它用 Direct 模式连接，操作触摸和键盘输入，并截图 | 非 main 分支上改动了这个 workflow、`tools/realhost/` 或 `tools/desktop-smoke/` 的推送，再取决于提交信息里的 `[ci host]`、`[ci host-mac]`、`[ci host-ios]`、`[ci host-android]`；也可以手动运行 |

只修改文档（`*.md`、`docs/`、`tools/showcase/`、`LICENSE`）的推送不会触发它；提交信息包含 `[skip ci]` 时也不会。
macOS 机器的计费倍率比 Linux 高，所以 iOS 任务不是每次都运行。
Android 任务不把 Gradle wrapper 放进仓库：它用机器上的 Gradle 在一个空目录里生成 8.9 的 wrapper，然后使用它。

## 检查过和没检查过的

检查过（Linux x86_64 桌面）：

- 上面“在桌面上构建和测试”里的那些 `cargo` 命令。
- `include/taildesk_ffi.h` 用 C11 编译器做过语法检查。
- 数据包格式、输入状态机、SPS 解析、坐标转换、重连间隔、解码器的判断逻辑和 C API 的线程安全，各有单元测试。

仓库公开之前，提交历史改写过一次：只替换了第一个提交上的电子邮件地址，文件内容没有变。本文档里的提交 ID 是改写之后的；当时那几轮 GitHub Actions 运行的记录已经删除，在网页上查不到。

检查过（GitHub Actions，2026-12-16，两轮运行，对应提交 `e113796` 和 `d4666a9`）：

- Android：`cargo ndk` 用 NDK 构建出 arm64-v8a 和 x86_64 的 `libtr_ffi.so`；导出的 JNI 符号有 20 个，和 `NativeBridge.kt` 里 `external fun` 声明的数量相同；
  `testDebugUnitTest` 的 68 个测试通过；`assembleDebug` 生成了 debug APK，里面包含两个 ABI 的 `libtr_ffi.so`。
- iOS：XcodeGen 2.49.0 能读取 `project.yml`；`TailDeskTests` 的 27 个测试在 Xcode 16.4 上通过；
  `tr-ffi` 为 `aarch64-apple-ios-sim` 构建出静态库；`TailDesk` 为模拟器构建并链接成功（未签名）；
  App 在 iPhone 模拟器上启动，15 秒后进程仍然存活。
- Android 模拟器（Android 14，API 34，x86_64）：debug APK 安装成功，`MainActivity` 冷启动成功并停留在前台，12 秒后进程仍然存活，logcat 里没有 FATAL。

界面重新设计之后再次检查过（GitHub Actions，2026-12-16，提交 `0ca23d8`，四个任务全部通过）：

- Android：`testDebugUnitTest` 的 79 个测试通过，`assembleDebug` 生成了 debug APK。
- iOS：`TailDeskTests` 的 33 个测试通过，`TailDesk` 为模拟器构建并链接成功（未签名）。
- 两边的模拟器：用演示参数把八个画面（连接页、连接失败的提示、正在连接、正在重新连接、连接不稳定、远程画面、特殊键栏、设置）各打开一次；每次进程都仍然存活，Android 的 logcat 里没有 FATAL。
  这只确认了画面能显示出来；手势和按键是后来对真实主机操作的（见下面）。

App 翻译之后再次检查过（GitHub Actions，2026-12-16，提交 `97fff0b`，四个任务全部通过）：

- Rust 核心，包括 `tools/l10n/check.py`，它检查每个平台上八种语言的字符串目录（每种语言的键相同、占位符相同）。
- Android：单元测试通过，`assembleDebug` 生成了包含八种语言的 debug APK。
- iOS：`TailDeskTests` 通过，`TailDesk` 为模拟器构建并链接成功（未签名）。
- 两边的模拟器：八个画面重新截取过，这次界面是英文。

连接过真实主机（GitHub Actions，2026-12-16，`.github/workflows/real-host.yml`；主机是上游发布页上的 TailRemote v2.1.0 可执行文件，下载后与官方公布的 SHA-256 核对过）：

- `desktop-smoke` 对 Windows 机器上的主机（提交 `c41fe0f`）：它用 Direct 模式连接成功，并收到第一个 H.264 关键帧（180145 字节，从日志里读到的）。
  后来的一轮运行（提交 `a4fd058`）还发送了输入：输入文字、移动光标、点击开始按钮、Escape、拖动和右键点击，在主机上都各自生效了。
- iOS 模拟器对同一台 macOS 机器上的主机（提交 `00b1b8a`、`4298e48` 和 `53f491a`）：不带令牌的 `GET /api/status` 返回 401；App 在大约半秒内从“正在连接”变为“已连接”；
  截图里能看到主机的桌面；App 发送的文字出现在主机的文档里（在主机自己的截图里能看到）；主机的状态显示一个 direct 会话、1024x768、16 fps（第二轮运行）。
  为了让主机在无人值守的机器上能够捕获屏幕和发送输入，脚本直接修改了那台一次性机器的隐私数据库（屏幕录制、辅助功能）；在你自己的 Mac 上，请按照 TailRemote 的说明手动授予这些权限。
- iOS 触摸对那台主机（提交 `53f491a`，UI 测试 `TouchOnRealHostTests`）：测试把触摸注入 App，测试在主机上打开的一个监视窗口记录实际收到的事件。
  单指拖动 (30, 20) 点，使主机的光标移动了 (+135, +90)；轻点产生一次左键点击；双指轻点产生一次右键点击，无论它是第一个手势还是跟在一次轻点之后；
  长按后拖动，在 18 次移动期间一直按住左键；双指平移产生 32 个滚动事件；特殊键栏的 Esc 键送达了（键码 53）；在屏幕键盘上输入的 33 个字符都送达了。
  双指触摸是通过 XCTest 的事件接口合成的。
- Android 模拟器对第二台机器上的主机（提交 `f577960`）：模拟器（Android 14，API 34，x86_64）运行在一台带 KVM 的 Linux 机器上，主机在一台 Windows 机器上，两者之间用 WireGuard 隧道连起来。
  App 在 4.9 秒内连接成功，主机列出了这个会话；App 发送的文字出现在主机的记事本里；滑动使主机的光标移动；光标停在开始按钮上时轻点，打开了开始菜单；
  长按后拖动移动了记事本的窗口；旋转屏幕之后以及那一轮运行结束时（大约五分钟后），App 都仍然保持连接；断开之后，这个会话从主机的列表里消失了。
  触摸是用 `adb` 注入的。
  （更早的五次尝试把模拟器运行在主机旁边的那台 Windows 机器上；标准的托管 Windows 机器没有模拟器需要的硬件加速，它一次也没有启动成功。）

没检查过：

- **没有手指碰过屏幕。** 上面每一次触摸都是由测试工具注入模拟器的。
- Android 对真实主机：双指滚动和双指右键点击没有测试到（`adb` 的输入命令无法注入两根手指）。
- iOS 对真实主机：手机横屏时的拖动没有测量到（那时主机那边的监视已经停止了）。
- Tailscale Serve（https）模式没有试过；它需要一个开启了 HTTPS 证书的真实 tailnet。对真实主机只验证过 Direct 模式。
- 延迟和丢帧没有测量过。两台机器的那一轮运行走的是两台云端机器之间的隧道，不是家庭网络或移动网络。
- 没有在实体设备上运行过。转场、手势反馈和触觉反馈是否流畅，还没有人实际用过来确认。
- iOS：没有为真机目标（`aarch64-apple-ios`）构建过，也没有签名过。链接设置里的 `-lresolv` 可能是不必要的（见 `ios/README.md`）。
- Android：`libtr_ffi.so` 是否满足 16 KB 页大小的对齐要求没有检查过；没有做过 release 构建或签名。
- 检测连接中断并重新连接：只测试了做判断用的纯函数；没有针对真实的网络中断测试过。
- 主机是 Linux 时把文字作为按键发送：映射表是本项目自己编写的美式键盘布局，没有对着主机验证过。

## 语言

App 内置英文（默认）、繁体中文、简体中文、日文、韩文、德文、西班牙文和法文。
它们跟随系统语言（在 Android 13 及更高版本上，系统里针对单个 App 的语言设置也有效）；App 内没有语言切换选项。
App 和这些页面的翻译都是机器翻译的，没有经过母语人士审阅；欢迎指正。
