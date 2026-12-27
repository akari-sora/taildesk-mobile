# Building and testing

Everything here runs on your own computer: Linux or macOS, on Windows inside WSL. You need no key, no account and none of our machines. The iOS app needs a Mac.

How far do you want to go?

| Goal | Steps |
| --- | --- |
| Run the tests of the core | 1, 2 |
| Put the Android app on your phone | 1, 3, 4, 5 |
| Put the iOS app on your iPhone or iPad | 1 and [ios/README.md](../ios/README.md) |

Run all commands in the top folder of the repository.

What it takes, measured from an empty home folder on 24 December 2026, on Linux with 32 processor threads and a line of more than 300 Mbit/s. A smaller computer or a slower line takes several times as long.

| Step | Download | Time |
| --- | --- | --- |
| 1. Rust | 0.2 GB | 14 s |
| 2. Tests of the core | 50 MB | 65 s |
| 3. Android tools without Android Studio, cargo-ndk | 1.2 GB | 42 s |
| 4. Android app and its unit tests | 0.35 GB | 2 min 43 s |
| **Together** | **1.8 GB** | **under 5 min**, and 8.5 GB of disk space |

## 1. Rust and a compiler

You need git, a C and C++ compiler, and Python 3 for one check:

```sh
sudo apt install build-essential git curl unzip python3    # Debian, Ubuntu, WSL
xcode-select --install                                     # macOS
```

Install Rust with [rustup](https://rustup.rs):

```sh
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- --profile minimal --default-toolchain none
```

It shows what it is going to do and waits for Enter. In a script, where nobody can press it, add `-y`. Then open a new terminal, so that `cargo` is found. A Rust from your distribution does not work here: the version and the Android targets come from `rust-toolchain.toml`, and only rustup reads that file. It downloads them by itself the first time you call `cargo` in this folder.

The two options leave out a second compiler and the offline manual, more than 2 GB that this project does not use. If you have rustup already, you need nothing else. If you want `cargo` in other folders too, run `rustup default stable`.

## 2. The tests of the core

```sh
scripts/test.sh
```

This runs the Rust tests, clippy (a warning is an error), a type check of the Android-only Rust code, and a check of the translations. It ends with `scripts/test.sh: all passed`.

## 3. The Android tools

**A JDK, version 17 or 21.** Gradle 8.11 does not run on Java 24 or later. `sudo apt install openjdk-21-jdk-headless`, or `brew install openjdk@21`. If you have several, let `JAVA_HOME` point to the right one.

**The Android SDK and NDK.** Two ways:

- With [Android Studio](https://developer.android.com/studio): open *SDK Manager*. Under *SDK Platforms* choose Android 15 (API 35). Under *SDK Tools* tick *Show Package Details* and choose Build-Tools 34.0.0, NDK 28.2.13676358 and *Android SDK Platform-Tools*.
- Without it, in the terminal. The zip is the one under [Command line tools only](https://developer.android.com/studio#command-line-tools-only); its folder has to end up as `cmdline-tools/latest`, which it does not do by itself:

  ```sh
  export ANDROID_HOME=~/Android/Sdk              # on a Mac: ~/Library/Android/sdk
  zip=commandlinetools-linux_latest.zip          # on a Mac: commandlinetools-mac_arm64_latest.zip, with an Intel processor mac_x86_64
  curl -fLo "/tmp/$zip" "https://dl.google.com/android/repository/$zip"
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  unzip -q "/tmp/$zip" -d "$ANDROID_HOME/cmdline-tools"
  mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
  android --no-metrics sdk install platform-tools platforms/android-35 build-tools/34.0.0 ndk/28.2.13676358
  ```

  The last command does not ask: by running it you accept [Google's terms](https://developer.android.com/studio/terms). Without `--no-metrics` it reports to Google which commands you use. Older guides use `sdkmanager` here; Google has replaced it with `android`.

  The two `export` lines are gone in the next terminal. The build does not need them, `adb` in step 5 does; put them into `~/.bashrc` (on a Mac `~/.zshrc`) if you want to keep them.

The scripts look for the SDK in `ANDROID_HOME`, then in `~/Library/Android/sdk`, then in `~/Android/Sdk`. They take the NDK from `ANDROID_NDK_HOME` if it is set, otherwise the version named by `ndkVersion` in `android/app/build.gradle.kts`.

**cargo-ndk**, which lets cargo use the NDK:

```sh
cargo install cargo-ndk --locked
```

Gradle does not have to be installed: `android/gradlew` downloads the right version and checks its SHA-256.

## 4. Build the Android app

```sh
scripts/build-android.sh
```

It builds the native library for phones (arm64-v8a) and for emulators on Intel and AMD computers (x86_64), runs the unit tests and makes the debug APKs, one per processor type. In `android/app/build/outputs/apk/debug/`, `app-arm64-v8a-debug.apk` is for phones and tablets and `app-x86_64-debug.apk` for emulators.

```sh
ABIS=arm64-v8a scripts/build-android.sh      # phones only, faster
scripts/build-android.sh test debug          # only some steps: native, test, debug, release
```

The step `native` also compiles the Rust standard library, for size. It uses the Rust version named in `rust-toolchain.toml` and the component `rust-src`, which rustup downloads with it. `TAILDESK_PLAIN_STD=1` takes the finished standard library instead: a little faster to build, about 280 KB larger.

The step `native` stops when the library does not export exactly the functions that `NativeBridge.kt` declares, or when it is not aligned for 16 KB memory pages.

`scripts/check.sh` does steps 2 and 4 in one go. Run it before you send a change. With `--msrv` it also compiles with the oldest Rust named in `Cargo.toml`.

## 5. Put it on a phone

Without a cable, and from WSL, which does not see USB devices by itself: copy `app-arm64-v8a-debug.apk` to the phone and open it there. Android asks you to allow the installation.

With a cable:

1. On the phone, switch on *USB debugging* in the developer options and connect the cable. `adb devices` has to list the phone. If the terminal does not find `adb`: it is in the folder `platform-tools` of the SDK.
2. `adb install -r android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`

If a downloaded TailDesk is already on the phone, this fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: Android accepts an update only from the same signing key, and yours is another one. Either uninstall the downloaded one, **which deletes its saved computers and tokens**, or give your build its own ID, so that both can be installed: change `applicationId` in `android/app/build.gradle.kts`, for example to `org.example.taildesk`. Leave `namespace` as it is; the native library finds its functions by that name.

## Try it without a TailRemote computer

**Demo mode** shows the screens and sends nothing. Tap *Demo mode* in the app, or open one screen directly:

```sh
adb shell am start -n com.taildesk.mobile/.MainActivity --es demo session
```

The others are `computers`, `connect`, `error`, `connecting`, `reconnecting`, `unstable`, `keys`, `shortcuts`, `computer-keys` and `settings`.

**The test host** in `tools/test-host` behaves like a TailRemote computer with three displays. It streams a test picture and lists the input it receives. It does not show or control the computer it runs on.

```sh
cargo run --release -p test-host --features picture -- --token test
```

Phone in the same network: connect to `http://<address of your computer>:8443` with the token `test`. Android emulator: add `--ip 10.0.2.2` to the command and connect to `http://10.0.2.2:8443`. A firewall has to let TCP port 8443 and UDP through.

## A release build with your own key

The published APKs are signed with this certificate. Its key is not in the repository, and nobody else can make an update for them.

```
CN=Android Debug, O=taildesk-mobile, C=TW
SHA-256 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

For your own release build, make a key once and keep it. Without it you cannot update what you installed.

```sh
keytool -genkeypair -keystore ~/my-taildesk.keystore -alias mykey -keyalg RSA -keysize 4096 -validity 10000

export TAILDESK_KEYSTORE=~/my-taildesk.keystore TAILDESK_KEY_ALIAS=mykey
read -rs TAILDESK_KEYSTORE_PASSWORD; export TAILDESK_KEYSTORE_PASSWORD TAILDESK_KEY_PASSWORD="$TAILDESK_KEYSTORE_PASSWORD"
scripts/build-android.sh native test release
```

The APKs are in `android/app/build/outputs/apk/release/`: `app-arm64-v8a-release.apk` for phones, `app-x86_64-release.apk` for emulators. If you give it to others, use your own `applicationId`, and offer them your source code: the licence asks for it.

### For the maintainers

```sh
android --no-metrics sdk install build-tools/35.0.0     # its zipalign can check 16 KB pages
TAILDESK_KEYSTORE=/path/to/the/published.keystore scripts/release.sh
```

`scripts/release.sh` writes `dist/TailDesk-<version>.apk` for phones, `dist/TailDesk-<version>-x86_64.apk` for emulators and the SHA-256 of both, and publishes nothing. Publish both files: the first one does not run on an Intel or AMD emulator. It stops when the certificate is not the one above. Whoever loses this key can never update an installed TailDesk again; users would have to uninstall it and lose their saved computers. Keep two copies in different places.

The version is written in three files: `Cargo.toml` (then `Cargo.lock` follows), `android/app/build.gradle.kts` and `ios/TailDesk/Info.plist`.

## What is where

| Folder | Contents |
| --- | --- |
| `crates/tr-proto` | Messages of the TailRemote protocol, video headers, coordinates, when to reconnect, finding computers |
| `crates/tr-input` | Turns pointer, wheel, keys and text into input messages |
| `crates/tr-rtc` | The WebRTC session, built on `str0m` |
| `crates/tr-ffi` | The C interface for iOS (`include/taildesk_ffi.h`), the JNI interface and the video decoder for Android |
| `android/`, `ios/` | The two apps: [android/README.md](../android/README.md), [ios/README.md](../ios/README.md) |
| `tools/test-host` | The stand-in for a TailRemote computer (above) |
| `tools/desktop-smoke` | Connects to a TailRemote computer from the command line, without an app |
| `tools/l10n` | Checks that every language has the same texts and placeholders |
| `tools/realhost` | Scripts that connect the apps with a real TailRemote computer. **Do not run them on a computer somebody uses**: the Windows ones change the screen resolution and the wallpaper and open the firewall, the macOS ones change privacy settings and replace an installed TailRemote. The macOS ones stop unless `TAILDESK_DISPOSABLE_MACHINE=1` is set. Up to version 0.3.2 a workflow ran them on GitHub's machines. It is gone, because [GitHub's terms](https://docs.github.com/en/site-policy/github-terms/github-terms-for-additional-products-and-features) do not allow remote desktops in Actions, on your own runner neither |

`desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]` ends with 0 when a keyframe arrived, 1 when a step before the connection failed, 2 for an engine error, 3 without a keyframe, 4 when the connection dropped. `kill-held-input` breaks off on purpose and always ends with 0.

## Good to know

- **Behind a proxy:** curl, rustup, cargo and `android` follow `https_proxy`. Java does not, so Gradle stops with "Connect timed out". It needs these lines in `~/.gradle/gradle.properties`:

  ```
  systemProp.https.proxyHost=proxy.example.org
  systemProp.https.proxyPort=3128
  ```
- **After the build** two Java processes stay in memory for up to three hours, to make the next build faster. `(cd android && ./gradlew --stop)` ends them.
- **Why a C compiler?** The encryption goes through `str0m` → `dimpl` → `aws-lc-rs`, and that contains C and assembly.
- **Automatic tests** run on GitLab, where the project is developed. `.gitlab-ci.yml` tests the core and builds and tests the Android app after every push that changes more than documents. The job `emulator` opens every screen in an emulator and is started by hand. The release APK is signed with a key that is made for that run and thrown away, so it is for testing only and cannot update an installed TailDesk.
  - The jobs run only on a runner of your own with the tags `r9700x`, `grok-box`, `ondemand` and `taildesk-mobile`. It needs Docker, 7 GB of memory and 15 GB of disk. In a fork, change the tags to those of your runner.
  - `emulator` needs the tag `kvm` as well, and `devices = ["/dev/kvm"]` under `[runners.docker]` in the `config.toml` of the runner.
  - iOS is not tested there, because that needs a Mac.
- **GitHub Actions** are switched off in the copy on GitHub. `.github/workflows/ci.yml` does the same as the GitLab jobs and also builds the iOS app, for a fork that wants it.
