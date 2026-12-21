# taildesk-mobile

English · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

A mobile client for [TailRemote](https://github.com/LewisOrton/tailremote) hosts (protocol checked up to v2.4.0; live-host sessions recorded against v2.1.0). The core is written in Rust; Android (Kotlin) and iOS (Swift) each have a thin shell on top of it.
The license is AGPL-3.0 (version 3 only, `AGPL-3.0-only`); the full text is in [LICENSE](LICENSE). For where the protocol comes from and other notes, see [NOTICE.md](NOTICE.md).


## Showcase

![TailDesk: the remote Mac desktop in the iPhone simulator in landscape, the remote Windows desktop in the Android emulator, and the Mac host's own screen](docs/showcase/hero.png)

**Every phone screen below is a real screenshot from an emulator or simulator**, saved on a GitHub Actions machine by the emulator's or simulator's own screenshot command, with its content not retouched
(landscape shots that were saved in portrait orientation have been rotated upright); the frames, background and captions in the pictures were laid out with `tools/showcase/make_gallery.py`.

### Connected to a real host

![TailDesk in the iOS simulator connected to TailRemote v2.1.0 on macOS: the remote desktop, text typed from the phone, the host-side window that counts touch events, and on the right the host's own screen](docs/showcase/real-session.png)

**iOS.** TailDesk in the iOS simulator connected in Direct mode to a TailRemote v2.1.0 host, both running on the same GitHub Actions macOS machine (commit `53f491a`, `.github/workflows/real-host.yml`).
The phone shows that Mac's desktop; text sent from the phone appears in the document open on the host, and the picture on the right was taken on the host itself.
A UI test then injected touches into the app while a small monitor window on the host counted what arrived: a one-finger drag moved the host's pointer, a tap made a left click, a two-finger tap made a right click,
a long press followed by a drag held the left button down, a two-finger pan scrolled, and the Esc key and text from the keyboard arrived.
The document, the monitor window and the wallpaper on the desktop were opened and set by the test script.

![TailDesk in the Android emulator connected to TailRemote v2.1.0 on Windows: the remote desktop, text typed from the phone in Notepad, the Start menu opened by a tap, and on the right the host's own screen](docs/showcase/real-session-android.png)

**Android.** TailDesk in the Android emulator (API 34, on a GitHub Actions Linux machine) connected in Direct mode to a TailRemote v2.1.0 host on a second machine running Windows,
through a WireGuard tunnel that the workflow sets up between the two (commit `f577960`).
It connected in about five seconds. Text sent from the phone appeared in Notepad on the host, a swipe moved the host's pointer, a tap opened the Start menu, a long press followed by a drag moved a window,
and the connection lasted through a rotation and to the end of the run (about five minutes).

What this does not cover: the touches were injected by test tools, not made by a finger; the two-finger gestures on Android and the drag with the iPhone in landscape were not exercised;
Tailscale Serve mode and a physical phone have not been tried (see "What was checked and what was not" below).

### Android

![Eight Android screens: the connect page, a connection-failure message, Connecting, Reconnecting, Unstable, the remote screen, the special-key row, Settings](docs/showcase/android-screens.png)

Android 14 (API 34, x86_64) emulator, the debug APK of commit `97fff0b`.
The ones marked "Demo screen" in the corner are the app's built-in demo mode: the test pattern is drawn locally by the app itself, nothing goes over the network, and no input is sent.
The Connecting, Reconnecting and Unstable states are also switched on directly by demo mode to show the layout; they are not a real connection in progress.

### iOS

![Eight iOS screens: the connect page, a connection-failure message, Connecting, Reconnecting, Unstable, the remote screen, the special-key row, Settings](docs/showcase/ios-screens.png)

iPhone simulator (Xcode 16.4), an unsigned build of commit `97fff0b`. This set is demo mode as well; the screens from the connection to a real host are in the section above.

### Landscape

![The remote Mac desktop with the iPhone in landscape and the remote Windows desktop with the Android phone in landscape (both captured while connected to a real host)](docs/showcase/landscape.png)

The same connections as above; each phone was turned to landscape after connecting.

### Slideshow

![A slideshow of the same set of screenshots](docs/showcase/tour.gif)

This is a slideshow made by joining the demo-mode **still screenshots** one after another. It is **not a screen recording**; transition and gesture animations cannot be seen here.

### Smoothness (rough measurements on the emulator and the simulator)

| Item | Android emulator | iOS simulator |
|---|---|---|
| Cold start to the first screen, three runs | 4014, 2828, 2358 ms (TotalTime from `am start -W`) | 300, 341, 301 ms (process start to first frame) |
| Frame time in demo mode | 91 frames, median 109 ms, 90th percentile 150 ms (`dumpsys gfxinfo`, with the screen swiped by commands in between) | 250 frames each time, average 16.67 ms, 0 frames over 25 ms (interval between display-refresh callbacks) |

These numbers are **only a rough guide**: the Android emulator had no GPU and rendered in software, so the slowness measured cannot be attributed to either the app or the emulator; the iOS simulator ran on a cloud Mac and does not represent a phone.
What was measured is demo mode (a locally drawn pattern), **not the real video decoding path**. Latency and dropped frames on a physical phone and with a real host have not been measured.
The numbers come from the GitHub Actions run for commit `0ca23d8`.

### Test output

The verbatim output of `cargo test --workspace` on Linux x86_64 is in [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt) (95 tests passed, at commit `53f491a`).

## Contents

| Path | Contents |
|---|---|
| `crates/tr-proto` | Types for HTTP signaling, the input packet format, H.264/HEVC access-unit and SPS parsing, screen coordinate conversion, reconnect intervals |
| `crates/tr-input` | State machines for pointer, scroll wheel, keyboard and text input |
| `crates/tr-rtc` | The WebRTC session, written with `str0m` 0.26.0, on one IO thread |
| `crates/tr-ffi` | The C API for iOS (`include/taildesk_ffi.h`), and the JNI entry points and MediaCodec decoding for Android |
| `tools/desktop-smoke` | A command-line tool that runs one connection against a host from the desktop |
| `android/` | Source of the Android app and its Gradle configuration files (`*.gradle.kts`; there is no Gradle wrapper). See [android/README.md](android/README.md) |
| `ios/` | Source of the iOS app and the XcodeGen project description `project.yml` (there is no `.xcodeproj`; generate it with XcodeGen). See [ios/README.md](ios/README.md) |

The apps for both platforms have been built on GitHub Actions (see "Cloud builds" below) and have not been run on a physical device. The Android emulator, the iOS simulator and `desktop-smoke` have each connected to a real host (see "What was checked and what was not" below).

`tr-ffi` produces both a dynamic library and a static library (`crate-type = ["cdylib", "staticlib"]`): Android uses `libtr_ffi.so`;
in the iOS output directory `libtr_ffi.dylib` and `libtr_ffi.a` sit side by side, so `ios/project.yml` links the `.a` by its full path instead of using `-ltr_ffi`.

## Building and testing on the desktop

Requires Rust 1.89 or later and a C compiler (for the reason, see "Crypto backend" below).

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # type-check the Android JNI and decoding code on the desktop
cargo build -p desktop-smoke --release
```

Exit codes of `desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]`:
0 at least one keyframe was received; 1 a step before connecting failed; 2 engine error; 3 no keyframe; 4 the connection dropped.
`kill-held-input` deliberately ends abruptly and always returns 0. Exit code 0 does not mean that the behavior each mode is meant to exercise is correct; that has to be checked on the host side.

## Crypto backend

The workspace uses `str0m`'s `rust-crypto` feature. This configuration still compiles C and assembly:

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0 (feature rcgen) → aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto` enables `dimpl`'s `rcgen` feature, and `dimpl`'s `rcgen` feature pulls in its `aws-lc-rs` feature.
So building for Android needs the NDK toolchain (`aarch64-linux-android-clang`); without it the build stops at the `aws-lc-sys` build script.

`cargo tree` shows that with `str0m`'s `apple-crypto` feature instead, `aws-lc-sys` is not in the dependency graph.
Only the dependency graph was looked at; nothing was compiled. The build script of `str0m-apple-crypto` uses the Swift toolchain. The workspace has not switched to it so far.

## Cloud builds

`.github/workflows/ci.yml` builds on GitHub Actions, so you do not need your own Mac or Android SDK:

| Job | Machine | What it does | When it runs |
|---|---|---|---|
| Rust core | Linux | Build, test, `host-typecheck`, and a check with the minimum version declared in `rust-version` | Every push |
| Android | Linux | Builds `libtr_ffi.so` with the NDK (arm64-v8a, x86_64); Gradle runs the unit tests and assembles the debug APK | Every push |
| Android emulator screenshots | Linux | Installs the APK in the emulator, captures each screen using the demo arguments, and roughly measures start-up time and frame time | Triggered manually, or when the commit message contains `[ci shot]` |
| iOS | macOS | XcodeGen generates the project, runs the unit tests, builds the Rust static library, builds the app for the simulator (unsigned), captures each screen using the demo arguments, and roughly measures start-up time and frame time | Triggered manually, or when the commit message contains `[ci ios]` |
| Connect to a real host (`real-host.yml`) | Windows, Linux, macOS | Downloads the TailRemote v2.1.0 host and runs it on a Windows or macOS machine. `desktop-smoke` and the iOS simulator connect on that same machine; the Android emulator runs on a second, Linux machine (among the hosted machines, the Linux ones have the hardware acceleration the emulator needs) and reaches the Windows host through a WireGuard tunnel set up between the two. It connects in Direct mode, drives touch and keyboard input, and takes screenshots | Pushes on non-main branches that touch this workflow, `tools/realhost/` or `tools/desktop-smoke/`, and then depending on `[ci host]`, `[ci host-mac]`, `[ci host-ios]`, `[ci host-android]` in the commit message; it can also be run manually |

Pushes that change only documentation (`*.md`, `docs/`, `tools/showcase/`, `LICENSE`) do not trigger it; neither does a commit message containing `[skip ci]`.
macOS machines are billed at a higher multiplier than Linux, so the iOS job does not run every time.
The Android job does not put a Gradle wrapper in the repository: it uses the machine's Gradle to generate an 8.9 wrapper in an empty directory and then uses that.

## What was checked and what was not

Checked (Linux x86_64 desktop):

- The `cargo` commands in "Building and testing on the desktop" above.
- `include/taildesk_ffi.h` was syntax-checked with a C11 compiler.
- The packet format, the input state machines, SPS parsing, coordinate conversion, reconnect intervals, the decoder's decision logic and the thread safety of the C API each have unit tests.

The commit history was rewritten once before the repository was made public: only the email address on the first commit was replaced, and file contents did not change. The commit IDs in this document are the ones after the rewrite; the records of the GitHub Actions runs from that time have been deleted and cannot be found on the web.

Checked (GitHub Actions, 2026-12-16, two runs, for commits `e113796` and `d4666a9`):

- Android: `cargo ndk` built `libtr_ffi.so` for arm64-v8a and x86_64 with the NDK; 20 JNI symbols are exported, the same number as the `external fun` declarations in `NativeBridge.kt`;
  the 68 tests of `testDebugUnitTest` passed; `assembleDebug` produced a debug APK that contains `libtr_ffi.so` for both ABIs.
- iOS: XcodeGen 2.49.0 can read `project.yml`; the 27 tests of `TailDeskTests` passed on Xcode 16.4;
  `tr-ffi` built a static library for `aarch64-apple-ios-sim`; `TailDesk` built and linked for the simulator (unsigned);
  the app started on an iPhone simulator and its process was still alive after 15 seconds.
- Android emulator (Android 14, API 34, x86_64): the debug APK installed, `MainActivity` cold-started successfully and stayed in the foreground, the process was still alive after 12 seconds, and there was no FATAL in logcat.

Checked again after the interface redesign (GitHub Actions, 2026-12-16, commit `0ca23d8`, all four jobs passed):

- Android: the 79 tests of `testDebugUnitTest` passed, and `assembleDebug` produced a debug APK.
- iOS: the 33 tests of `TailDeskTests` passed, and `TailDesk` built and linked for the simulator (unsigned).
- The emulator and the simulator: using the demo arguments, each of the eight screens (the connect page, a connection-failure message, Connecting, Reconnecting, Unstable, the remote screen, the special-key row, Settings) was opened once; the process was still alive every time, and there was no FATAL in Android's logcat.
  This only confirms that the screens appear; gestures and keys were exercised later, against a real host (below).

Checked again after the apps were translated (GitHub Actions, 2026-12-16, commit `97fff0b`, all four jobs passed):

- Rust core, including `tools/l10n/check.py`, which checks the string catalogs of the eight languages on each platform (same keys and the same placeholders in every language).
- Android: the unit tests passed and `assembleDebug` produced a debug APK with the eight languages.
- iOS: `TailDeskTests` passed, and `TailDesk` built and linked for the simulator (unsigned).
- The emulator and the simulator: the eight screens were captured again, now with the interface in English.

Connected to a real host (GitHub Actions, 2026-12-16, `.github/workflows/real-host.yml`; the host is the TailRemote v2.1.0 executable from the upstream release page, checked after download against the officially published SHA-256):

- `desktop-smoke` against the host on a Windows machine (commit `c41fe0f`): it connected in Direct mode and received the first H.264 keyframe (180145 bytes, as read from the log).
  A later run (commit `a4fd058`) also sent input: typed text, pointer moves, a click on the Start button, Escape, a drag and a right click each took effect on the host.
- The iOS simulator against the host on the same macOS machine (commits `00b1b8a`, `4298e48` and `53f491a`): `GET /api/status` without a token returned 401; the app went from "Connecting" to "Connected" in about half a second;
  the host's desktop is visible in the screenshot; the text sent by the app appeared in the host's document (visible in the host's own screenshot); the host's status showed one direct session, 1024x768, 16 fps (second run).
  So that the host could capture the screen and send input on a machine with nobody at it, the script edited that disposable machine's privacy database directly (Screen Recording, Accessibility); on your own Mac, grant these by hand as TailRemote's instructions describe.
- iOS touch against that host (commit `53f491a`, the UI test `TouchOnRealHostTests`): the test injected touches into the app, and a monitor window that the test opened on the host recorded what arrived.
  A one-finger drag by (30, 20) points moved the host's pointer by (+135, +90); a tap gave one left click; a two-finger tap gave one right click, both as the very first gesture and after a tap;
  a long press followed by a drag kept the left button down for 18 moves; a two-finger pan gave 32 scroll events; the Esc key of the special-key row arrived (key code 53); 33 characters typed on the on-screen keyboard arrived.
  The two-finger touches were synthesized through XCTest's event interface.
- The Android emulator against the host on a second machine (commit `f577960`): the emulator (Android 14, API 34, x86_64) ran on a Linux machine with KVM and the host on a Windows machine, joined by a WireGuard tunnel between the two.
  The app connected in 4.9 seconds and the host listed the session; text sent from the app appeared in the host's Notepad; a swipe moved the host's pointer; a tap with the pointer on the Start button opened the Start menu;
  a long press followed by a drag moved the Notepad window; the app was still connected after a rotation and at the end of the run, about five minutes later; after disconnecting, the session was gone from the host's list.
  The touches were injected with `adb`.
  (Five earlier attempts ran the emulator on the Windows machine beside the host; the standard hosted Windows machines have no hardware acceleration for it, and it never booted.)

Not checked:

- **No finger has touched the screen.** Every touch above was injected by a test tool into an emulator or a simulator.
- Android against a real host: two-finger scrolling and the two-finger right click were not exercised (`adb`'s input command cannot inject two fingers).
- iOS against a real host: dragging with the phone in landscape was not measured (the host-side monitor had already stopped by then).
- Tailscale Serve (https) mode has not been tried; it needs a real tailnet with HTTPS certificates turned on. Against a real host only Direct mode has been verified.
- Latency and dropped frames have not been measured. The two-machine run goes through a tunnel between two cloud machines, not a home or mobile network.
- It has not been run on a physical device. Nobody has actually used it to see whether transitions, gesture feedback and haptic feedback are smooth.
- iOS: it has not been built for the device target (`aarch64-apple-ios`) and has not been signed. `-lresolv` in the link settings may be unnecessary (see `ios/README.md`).
- Android: whether `libtr_ffi.so` meets the 16 KB page-size alignment requirement has not been checked; no release build or signing has been done.
- Detecting a dropped connection and reconnecting: only the pure functions that make the decision were tested; it was not tested against a real network interruption.
- Sending text as keystrokes (key mode, and by default against a Linux host): the mapping table is a US keyboard layout written by this project itself and has not been verified against a host, and typing into a macOS lock-screen password field with it has not been tried on a physical device.

## Host version compatibility

Upstream changes from v2.1.0 to v2.4.0 were checked item by item against
the changelog and the web viewer's offer code (`web/session.js`,
`web/api.js`):

- **v2.2.0**: phone-matched virtual displays, display switcher, IME/media
  key mapping. No signaling break; existing display listing and input
  events keep working.
- **v2.3.0**: per-device multi-window coexistence and takeover (#81) via a
  stable `clientId` in the offer — this app now generates one per device,
  stores it in Keystore/Keychain, and sends it on every offer. Opt-in
  HDR10 (`hdr: true`, needs Main10 HEVC decode) is **not** requested: the
  decode pipeline here is 8-bit, so streams stay SDR. Wide-gamut P3,
  stereo Opus, and Swap Ctrl/Cmd are host/viewer-side and need no client
  change. H.264 Main-level probing and dual-stack ICE fixes are
  viewer/host-side.
- **v2.3.1 / v2.3.2**: macOS Serve 403 and Windows cursor hotfixes; no
  protocol change.
- **v2.4.0**: DataChannel control/input migrated from JSON to binary
  opcodes. Mouse/wheel/key frames (0x01-0x06) are unchanged; text is now
  binary 0x07, magnify 0x08, SAS is plain text, and host messages
  (cursor/sas-result/clipboard/host-update) are binary 0x10-0x16. This
  app dual-sends text and SAS in both formats and parses both host
  formats, so older hosts keep working. The real-host scripts default
  to v2.4.0; the workflow pin itself still needs the repo owner to
  update it (the integration that pushed this cannot write workflow
  files), so CI still runs v2.1.0 until then.

Honest status: protocol compatibility is checked up to v2.4.0, but the
recorded live-host sessions are still against v2.1.0. Until the
real-host CI runs green on v2.4.0, treat newer hosts as
protocol-checked, not verified.

## My devices (device discovery)

The desktop TailRemote panel reads the local Tailscale peer list and probes
each peer; a phone sandbox cannot read that list, so this app gets
"devices already there on open" two ways:

- **Saved devices with auto-probe**: connected devices are remembered
  (name and address; the token only goes into Android Keystore / iOS
  Keychain encrypted storage and is deleted when you forget the device).
  On open, every saved device is probed in parallel with
  `GET /api/device` (no token sent), showing online state, latency and
  whether it is being viewed. Tap to connect, long-press to forget.
  On Android, if the Tailscale VPN is off, the app sends the official
  app's `CONNECT_VPN` broadcast to wake it (its only exposed interface;
  it does not return the peer list).
- **Add by short name**: after learning the tailnet suffix from a
  connected host's `/api/status`, a short name such as `mac8` can be
  probed and added. Probing sends no token.
- **Tailscale API read-only import (optional)**: create an OAuth client
  in the admin console with only the `devices:core:read` scope and paste
  its ID/secret into the app; on open the app re-imports automatically
  and the desktop devices in the whole tailnet that answer a probe as
  TailRemote hosts appear, including new ones. The credential is only
  saved after it verifies, and can be replaced or cleared in the app.
  The secret stays in secure
  storage on the device and can be revoked in the console at any time;
  creating the credential needs tailnet admin access. Tailscale offers
  no sign-in authorization flow for third-party apps, so this step
  cannot be done with one tap inside the app.

- **Wake-on-LAN**: while a device is online, the app remembers its MAC,
  LAN broadcast address and subnet (from the `lan` list in
  `/api/device` / `/api/status`, plus `wakeablePeers` for offline
  devices on the same LAN — matched by name only when the name is
  unambiguous and no MAC is known yet). An offline saved device then
  shows a Wake button; tapping it asks online saved hosts to send the
  magic packet via `POST /api/wake`, trying hosts on the same subnet
  first and falling through to the next host on failure (the upstream
  host only accepts this over the tailnet, not Direct mode). A sent
  packet only wakes the device if the relay is actually on its LAN, and
  the app says so. If no saved device is online, the app says so
  instead of failing silently. The MAC is not a secret and is stored
  with the device list; tokens still only live in Keystore / Keychain.
  Downgrading to an older build loses the stored MAC/broadcast/subnet
  (Wake-on-LAN has to relearn them); the device list itself stays
  intact.

Not verified: this discovery flow has not run on a physical phone
against real hosts, and the OAuth import has not been tried with a real
credential; the rules themselves have unit tests in Rust, Kotlin and Swift.

## Stylus (S Pen / Apple Pencil)

A pen does not use the finger trackpad gestures. The cursor sits under the
pen tip (absolute positioning), pen-down holds the mouse button, pen-up
releases it, and pen hover moves the cursor without a button. On Android
the stylus side button and the eraser end act as the right button
(secondary side button: middle; read at pen-down only, and whether every
device reports it in the down event is not verified on hardware). Apple
Pencil is always the left button — squeeze/barrel roll are not wired, so
there is no Pencil right-click. Finger and palm touches are ignored
while the pen is down and until they all lift. Pen-down in the letterbox
area is ignored rather than clamped to the edge, and absolute pen
positioning does not edge-follow the zoomed view.

Pressure, tilt and barrel roll are **not** sent: the current TailRemote
host protocol has no field for them and drops oversized input frames, so
there is nothing to forward to yet. Details and the 120 Hz / HDR /
external-display feasibility notes are in
[docs/stylus-and-display.md](docs/stylus-and-display.md). Not verified on
physical pen hardware; the mapping rules have unit tests in Kotlin and
Swift.

## Text input modes and the key rows

Typed text can be sent two ways, switchable from the button next to Send in the keyboard panel:

- **Text mode** sends the whole string as one JSON `text` message. Every character gets through, including CJK.
- **Key mode** sends one key event per character (US keyboard layout). Characters with no physical key cannot be sent and are reported. Use this for fields that reject text injection, such as the macOS lock-screen password field.

Until you switch, the mode follows the host platform: Linux hosts get key mode (they do not handle the `text` message), macOS, Windows and unknown platforms get text mode. The button shows "Auto" in that state. Once you switch, your choice wins, is remembered across reconnects, and is not reset by the host platform.

The special keys are two rows: the first row is fixed and always visible (⏎ Enter, Esc, Tab, Ctrl, Alt, Shift, Meta, ⌫ Backspace); the second row scrolls sideways (arrow keys, Home, End, PgUp, PgDn, Del, F1-F12).

## Languages

The apps ship in English (default), Traditional Chinese, Simplified Chinese, Japanese, Korean, German, Spanish and French.
They follow the system language (on Android 13 and later the per-app language setting also works); there is no in-app language switch.
The translations of the apps and of these pages were machine-made and have not been reviewed by native speakers; corrections are welcome.
