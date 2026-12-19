# TailDesk Android client

English · [繁體中文](README.zh-TW.md)

An Android remote-desktop client for TailRemote hosts. Connecting, encoding and decoding, and the input protocol are all in Rust (`crates/tr-ffi`); this directory is the Kotlin layer around it: the UI, touch, HTTP signaling and the connection lifecycle.

## Status: built in the cloud, connected to a real host from the emulator

- **Built on a GitHub Actions Linux machine** (`.github/workflows/ci.yml`, 2026-12-16, two runs, for commits `e113796` and `d4666a9`): `cargo ndk` built `libtr_ffi.so` for arm64-v8a and x86_64 with the NDK,
  Gradle 8.9 with Android Gradle Plugin 8.7.3 can read the configuration files here, the 68 tests of `testDebugUnitTest` passed, and `assembleDebug` produced a debug APK.
- **Connected from the emulator to a real TailRemote v2.1.0 host** (commit `f577960`, `.github/workflows/real-host.yml`): the emulator ran on a cloud Linux machine and the host on a second, Windows machine, joined by a WireGuard tunnel. The app connected in Direct mode in about five seconds, decoded and showed the host's desktop, sent text that appeared in the host's Notepad, and a swipe, a tap and a long-press drag injected with `adb` took effect on the host; the connection lasted through a rotation and about five minutes. Details under "What was checked and what was not" in the top-level README.
- **It has never been run on a physical device, and no finger has touched it.** The two-finger gestures, Tailscale Serve mode and reconnecting after a real network interruption are untested in practice.
- **Started on a cloud emulator** (Android 14, API 34, x86_64): the debug APK installed, `MainActivity` cold-started successfully and stayed in the foreground, and there was no FATAL in logcat. After the interface redesign (commit `0ca23d8`), each of the eight screens was opened once using the demo arguments and the process was still alive each time, and the 79 tests of `testDebugUnitTest` passed; the screenshots are in `docs/showcase/raw/android-*.png`. The eight screens were captured again with the English interface at commit `97fff0b`.
- No release build or signing has been done.

Checks done before the cloud builds (done outside the repository):

| Check | How | Result |
|---|---|---|
| JNI names and signatures | Compiled `NativeBridge.kt` to class files, worked out the JNI symbol names from the 20 native methods in them, and compared them one by one with the exports of `crates/tr-ffi/src/android_jni.rs`; the 6 methods of `Listener` were compared with the names and signatures in `jni_logic.rs` | All match |
| The three classes that do not depend on Android | `SessionLogic`, `HostEndpoint`, `SessionHandle` and their unit tests were put in a temporary project outside the repository (plain Kotlin/JVM 2.0.21 and JDK 21, not an Android project), compiled and run | 68 tests passed |
| Syntax and types of the remaining Kotlin files | In the same temporary project, compiled against **hand-written** stand-ins for the Android classes | It compiles. The stand-ins were written from memory, so this can only catch errors in the Kotlin itself and does not prove the code is right against the real Android API |

The unit tests in `app/src/test` were run in the cloud with `./gradlew testDebugUnitTest`; 68 passed.

## Files

| Path | Contents |
|---|---|
| `app/src/main/java/com/taildesk/mobile/NativeBridge.kt` | The JNI functions exported by Rust and the `Listener` callback interface. Names and types must match Rust exactly |
| `…/SessionHandle.kt` | Wraps the native handle: it is destroyed only once, and after destroy any further use from any thread is a no-op |
| `…/SessionLogic.kt` | The connection's decisions (what to do when which event arrives in which state). No `android.*`, so it can be tested on the JVM |
| `…/SessionController.kt` | Carries out what `SessionLogic` decides: HTTP, prepare, offer, start, reconnecting, teardown |
| `…/HostEndpoint.kt` | Checks the host URL the user entered and decides between Serve and Direct mode |
| `…/TailRemoteApiClient.kt` | `/api/auth`, `/api/status`, `/api/offer`, `DELETE /api/sessions/{id}` |
| `…/TailscaleNetProbe.kt` | Looks up the addresses of the Tailscale and LAN interfaces, and the level of the hardware HEVC decoder |
| `…/RemoteSessionView.kt` | The remote screen (SurfaceView) and the trackpad gestures |
| `…/MainActivity.kt` | The only screen |
| `…/Displays.kt` | The host's display list: cleaning up `/api/status` entries and choosing which display a connection uses. No `android.*` |
| `…/SavedHosts.kt` | Remembered hosts (name and address, never the token) and their serialization. No `android.*` |
| `…/StreamMode.kt` | Stream modes (Data saver / Standard / High frame rate) mapped to the offer's fps and bitrate |
| `…/ClipboardTyping.kt` | Planning "type the clipboard as keystrokes": normalization and typeable/untypeable counts. No `android.*` |
| `app/src/test/java/com/taildesk/mobile/` | JVM unit tests for `SessionLogic`, `HostEndpoint`, `SessionHandle`, `Displays`, `SavedHosts`, `StreamMode`, `ClipboardTyping` |

## How to build

You need to provide these yourself: a Rust toolchain, `cargo-ndk`, the Android NDK, the Android SDK (platform 35 and the matching build-tools), JDK 17 or later, and Gradle 8.9 or later.

1. At the top level of the repository, build the native library, with output to `android/app/src/main/jniLibs/` (this directory is not kept in the repository):

   ```bash
   cargo ndk -t arm64-v8a --platform 28 -o android/app/src/main/jniLibs build -p tr-ffi --release
   ```

   `--platform 28` is there because the decoding layer uses `AMediaCodec_getName` and `AMediaFormat_getRect`, which according to the NDK headers exist only from API 28; cargo-ndk's default API level is lower, so linking should fail to find the symbols. With `--platform 28` it builds in the cloud; whether it fails without it was not tried. The command in `scripts/build-all.sh` carries the same argument; that script itself has never been run.

2. Let Gradle find the SDK: set the `ANDROID_HOME` environment variable, or write `sdk.dir=<SDK path>` in `android/local.properties` (this file is not kept in the repository).

3. Build and test:

   ```bash
   cd android
   gradle assembleDebug          # produces app/build/outputs/apk/debug/app-debug.apk
   gradle testDebugUnitTest      # JVM unit tests, no device needed
   ```

### Why there is no Gradle wrapper

`gradlew` only works together with the binary file `gradle/wrapper/gradle-wrapper.jar`. The repository does not carry this binary. Use the Gradle you installed yourself (8.9 or later); if you want a wrapper, generate it yourself by running `gradle wrapper --gradle-version 8.9` under `android/`.

## Chosen defaults

| Item | Value | Reason |
|---|---|---|
| applicationId, namespace | `com.taildesk.mobile` | This package name is hard-coded in the JNI symbol names |
| minSdk | 28 | The native decoding layer uses NDK functions from API 28 (see above) |
| targetSdk, compileSdk | 35 | |
| Android Gradle Plugin | 8.7.3 | Requires Gradle 8.9 or later |
| Kotlin | 2.0.21 | The code uses `data object`, which needs at least 1.9 |
| Java bytecode | 17 | |
| Dependencies | Only the Kotlin standard library; the tests additionally use JUnit 4.13.2 | No androidx, Compose, analytics or crash-reporting packages |
| Obfuscation and shrinking | Off | Native code looks up the methods of `NativeBridge` and `NativeBridge.Listener` by name |
| Signing | Not configured | There is no key in the repository; prepare your own for a release build |
| Permissions | `INTERNET`, `ACCESS_NETWORK_STATE` | Connecting to the host; reading the addresses of the VPN and Wi-Fi interfaces |
| Backup | `allowBackup="false"` | There is no data to back up |

## How cleartext HTTP is handled

A Direct mode host only offers `http://<IP>:<port>`, with no TLS, so the app must be able to send cleartext HTTP. Android's network security config can only allow cleartext by domain name, not by IP range, and the host's address is not known before installation, so `res/xml/network_security_config.xml` allows cleartext for the whole app. The actual restrictions are in the code:

- `HostEndpoint.parse` only lets `http://` connect to IPv4 addresses in the private ranges (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16) and the Tailscale range (100.64.0.0/10). Every other address and all host names require `https://`.
- HTTP requests do not follow redirects.
- The app has no WebView and no other component that makes HTTP requests.
- HTTPS trusts only the system's built-in certificates.

When no scheme is written: an IPv4 address is treated as `http://`, anything else as `https://`.

The token can be written in the URL (`?token=…`) or entered in a separate field. It is kept only in memory and is not written to disk or to the log; after the system kills the app it has to be entered again.

## Connection behavior

Flow: (in Direct mode and with a token) `POST /api/auth` → `GET /api/status` → `prepareSession` → `POST /api/offer` → `startAndroidSession`.

- **A failed first connection is not retried automatically**; the reason is shown directly.
- **Only a lost connection** (the native side reports connection lost) leads to reconnecting. The interval is asked from Rust's `reconnectDelayMs` (starting at 500 ms and doubling each time, capped at 30 seconds, at least 2 seconds in Direct mode; once the accumulated wait exceeds 180 seconds it gives up and tells the user). Every reconnect is a new prepare and offer; the old native handle is destroyed first, and the old session is DELETEd the next time the host is confirmed reachable, before the new offer is sent.
- While reconnecting: when the host cannot be reached, on HTTP 5xx, when no local address is found or when the answer is not accepted, it keeps trying; HTTP 401 goes back to entering the token; other 4xx end it directly.
- The reconnect count goes back to zero only after a connection is really established.
- **The HEVC decoder fails**: DELETE this session and offer again with H.264 only, done once per connection. If the H.264 decoder fails or there is an engine error, it ends without reconnecting.
- **Characters that cannot be typed on a Linux host**: it shows how many characters were not sent.
- **Returning to the foreground**: it requests a keyframe.
- **Disconnect**: the native handle is destroyed only once; callbacks that arrive late afterwards do not touch the handle and do not update the screen.
- While in the background it does not disconnect on its own and does not pause reconnecting.

The requested picture size is the screen's actual pixels (the long side as the width), 60 fps, no audio, and the pointer is drawn by the phone itself.

## Touch

| Gesture | Action |
|---|---|
| Move one finger | Move the pointer (relative movement, like a trackpad) |
| Tap with one finger | Left button |
| Hold one finger for 0.42 seconds, then move | Drag with the left button held |
| Move two fingers | Scroll |
| Tap with two fingers | Right button |

The "Keyboard" button opens a text input row: tap "Send" to send the typed text to the host in one piece, and there are two more keys, Enter and Backspace. The Ctrl+Alt+Del button appears only when the host is Windows.

## Known limitations

- Only the host's primary display is used and displays cannot be switched; `/api/status` is not read again when the host's display configuration changes.
- No audio, clipboard or file transfer.
- Keys on a physical keyboard are not handled. The only modifier keys are Ctrl, Alt, Shift and Meta on the on-screen key row.
- The pointer is drawn only as a dot and does not change with the host's cursor shape.
- Bitrate and picture quality are fixed; there is no data-saving setting.
- Following `scripts/build-all.sh`, only arm64-v8a is built (the cloud build adds x86_64 for the emulator). Whether `libtr_ffi.so` meets the 16 KB page-size alignment requirement has not been checked.
- When the host version is outside the known set (2.1.0 verified live; 2.2.0-2.3.1 protocol-checked), it only gives a notice once and does not block the connection.
