# TailDesk for iPhone and iPad

English · [繁體中文](README.zh-TW.md)

This folder is the Swift part of the app, made with UIKit. Encryption, the connection and the input protocol are in Rust (`crates/tr-ffi`), used through `include/taildesk_ffi.h`.

There is no ready-made app to download. On record are builds for the simulator only; nobody has recorded a build for a real device yet. See [docs/TESTED.md](../docs/TESTED.md).

## Build

You need a Mac with Xcode, Rust from [rustup](https://rustup.rs) and [XcodeGen](https://github.com/yonaskolb/XcodeGen) (`brew install xcodegen`).

**In the simulator** (Mac with Apple silicon; no Apple account needed):

```sh
rustup toolchain install                       # the version named in rust-toolchain.toml
rustup target add aarch64-apple-ios-sim
cargo build -p tr-ffi --release --locked --target aarch64-apple-ios-sim
cd ios
xcodegen generate
open TailDesk.xcodeproj
```

In Xcode choose the scheme `TailDesk` and a simulator, then *Run*.

**On your own iPhone or iPad:** the same with the target `aarch64-apple-ios`. In Xcode, under *Signing & Capabilities*, choose your own team and replace the bundle identifier `com.example.taildesk` with one of your own. A free Apple account is enough; the app then has to be installed again every 7 days. `xcodegen generate` writes the project anew and with it these two settings, so choose them again after it.

**Tests:** they need neither the Rust library nor an account.

```sh
xcodebuild test -project TailDesk.xcodeproj -scheme TailDeskTests \
  -destination 'platform=iOS Simulator,name=<name of a simulator>' CODE_SIGNING_ALLOWED=NO
```

`xcrun simctl list devices available` shows the names.

**If linking fails** because of `-lresolv` or `-liconv`: this command shows which system libraries the Rust part needs. The list belongs to `OTHER_LDFLAGS` in `project.yml`.

```sh
cargo rustc -p tr-ffi --release --target aarch64-apple-ios --crate-type staticlib -- --print native-static-libs
```

`project.yml` names `libtr_ffi.a` with its full path, because `-ltr_ffi` would find the dynamic library beside it first.

## Files

| File in `TailDesk/` | Contents |
|---|---|
| `MainViewController.swift` | Connect page, list of computers, page with the remote picture |
| `RemoteSessionView.swift` | Touch and Apple Pencil, pointer, zoom |
| `KeyRowView.swift`, `SettingsViewController.swift`, `Theme.swift` | Key row, settings, colours and sizes |
| `SessionController.swift` | One connection from start to end; the only file that calls the Rust part |
| `SessionDecisions.swift` | Decisions: what to do when something happens. No UIKit, tested by `TailDeskTests` |
| `VideoDecoderPipeline.swift` | Decodes the video with VideoToolbox and shows it |
| `TailRemoteApiClient.swift`, `HostReport.swift`, `Takeover.swift` | HTTP requests to the computer, what it says about itself, whether another device took over |
| `Discovery.swift`, `TailscaleApiClient.swift`, `TailscaleNetProbe.swift` | List of computers, Keychain, waking, import from Tailscale |
| `AppSettings.swift` | Settings, kept in `UserDefaults` |
| `DemoMode.swift`, `PerfProbe.swift` | Demo mode (`-demo session` and others), measuring the drawing speed |

## Decisions

| | |
|---|---|
| iOS version | 15 or later |
| Picture | 60 frames per second, at most 25 Mbps, in the size of the screen; main display only |
| Video format | HEVC if both sides can, otherwise H.264. If HEVC fails, once more with H.264. The simulator uses H.264 |
| First connection fails | The app says why and does not try again by itself |
| Connection lost later | Reconnects by itself; the Rust part decides when and for how long |
| No picture after 20 seconds | Gives up |
| Token, Tailscale credential, device number | In the Keychain, on this device only. A token is stored after the computer has accepted it, and deleted with the computer |
| List of computers | In `UserDefaults`, without tokens |

## Local network and unencrypted HTTP

In direct mode TailRemote offers only `http://<IP>:<port>`, which iOS blocks by default. `Info.plist` opens only `NSAllowsLocalNetworking`: IP addresses, names without a domain and `.local`. So enter an IP address, not a name. Whether iOS also counts Tailscale addresses (100.x) among them has not been tried on a device.

iOS asks for access to the local network at the first direct connection. If you refuse, the app reports that the host didn't answer in time. The switch is in *Settings → Privacy & Security → Local Network*. Connections through Tailscale do not need it.

## Known limits

- No real keyboard, no choice of display, no typing of the clipboard, no sound.
- In the background iOS stops the app, and the connection ends. When you come back, it reconnects.
