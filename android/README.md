# TailDesk for Android

English · [繁體中文](README.zh-TW.md)

This folder is the Kotlin part of the app: screens, touch, keyboard and mouse, the HTTP requests to the computer, and the life of a connection. Video, encryption and the input protocol are in Rust (`crates/tr-ffi`).

How to build it: [docs/BUILDING.md](../docs/BUILDING.md). What was tried on what: [docs/TESTED.md](../docs/TESTED.md).

## Files

All in `app/src/main/java/com/taildesk/mobile/`. Files marked with * need no Android device; they have unit tests in `app/src/test`.

| File | Contents |
|---|---|
| `MainActivity.kt`, `ConnectPage.kt`, `HostRows.kt`* | The main activity, the settings, and the start page with the list of computers |
| `SessionScreen.kt`, `BarLogic.kt`* | The page with the remote picture: floating bar, menus, key panel, messages |
| `RemoteSessionView.kt` | Shows the picture and receives touch, pen and mouse |
| `GestureLogic.kt`*, `GestureMath.kt`*, `StylusLogic.kt`* | What a touch or a pen stroke means |
| `HardwareInput.kt`, `HardwareKeyboard.kt`*, `HardwareKeys.kt`*, `MouseLogic.kt`*, `SystemKeys.kt` | Real keyboard, mouse and touchpad |
| `SessionLogic.kt`* | Decisions: what to do when something happens in a certain state |
| `SessionController.kt` | Carries them out: HTTP, offer, start, reconnect, end |
| `SessionHandle.kt`* | Wraps the native session, so that it is destroyed only once |
| `NativeBridge.kt` | The functions that Rust exports. Names and types have to match exactly |
| `HostEndpoint.kt`* | Checks the address the user typed |
| `TailRemoteApiClient.kt`, `Takeover.kt`* | HTTP requests to the computer; whether another device took over |
| `Discovery.kt`*, `SavedHosts.kt`*, `TailscaleApiClient.kt` | List of computers, online check, waking, import from Tailscale |
| `PeerList.kt`*, `TailscaleImport.kt`* | Other computers: from a connected computer, from Tailscale |
| `HostClipboard.kt`*, `ClipboardPanel.kt`, `ClipboardTyping.kt`* | Copy and paste, typing the clipboard key by key |
| `KeyPanel.kt`, `KeyRepeat.kt`*, `RemoteShortcut.kt`*, `ComputerKeys.kt`*, `SpecialKeys.kt`*, `StickyModifiers.kt`* | The key panel with its three pages: input method, shortcuts of your own, computer keyboard |
| `SideButtons.kt`, `SideKeys.kt`* | Buttons in the black edge beside the picture; whether there is room for them; shape of the small window |
| `TransferCenter.kt`, `TransferQueue.kt`*, `TransferService.kt`, `TransferPanel.kt` | File transfers: one at a time, in a service in the foreground, with progress and cancel |
| `HostFiles.kt`*, `PhoneDownloads.kt`, `ShareActivity.kt`, `SignedIn.kt`* | Files that the computer offers, saving them on the phone, "Share → TailDesk", and signing in to the computer for it |
| `SoundPlayer.kt`, `SoundBuffer.kt`* | Sound of the computer |
| `FastWifi.kt` | Keeps the Wi-Fi of the phone awake while the picture is on the screen |
| `ConnectionPanel.kt`, `ConnectionFacts.kt`*, `LiveStats.kt`* | The panel with the numbers of the connection |
| `Displays.kt`*, `StreamMode.kt`*, `PictureSize.kt`* | Display, frame rate, data rate, picture size |
| `SecureStore.kt`, `ClientId.kt`*, `AppSettings.kt` | Encrypted storage, random device number, settings |

## Decisions

| | |
|---|---|
| Package name | `namespace` `com.taildesk.mobile` is part of the names of the native functions and cannot change. `applicationId` can |
| Android version | 9 (API 28) or later: the decoder uses functions that exist from there on. Target: API 35 |
| Libraries | Only the Kotlin standard library. JUnit 4 for the tests |
| Shrinking | Release builds leave out Kotlin code and resources that nothing uses (R8). `proguard-rules.pro` keeps `NativeBridge` and its `Listener`, because Rust finds their methods by name. Names are not changed, so that a stack trace stays readable. `build.gradle.kts` in this folder names a newer R8 than the Android Gradle Plugin brings, because it leaves out more |
| Start-up profile | `app/startup-profile.txt` lists the code that runs when the app opens and on every touch. The build turns it into `assets/art-profile/baseline.prof`; from Android 15 on, the system compiles this code when the APK is installed. Older versions ignore the file |
| APKs | One per processor type. The library and the code lie in the APK uncompressed: Android runs them from there and does not keep a second, unpacked copy |
| Permissions | `INTERNET`, `ACCESS_NETWORK_STATE`; for file transfers `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WAKE_LOCK` (also for the Wi-Fi while you watch), and `WRITE_EXTERNAL_STORAGE` on Android 9 only; `CAPTURE_KEYBOARD` for the Win and ⌘ keys on Android 16.1 or later |
| Backup | Off. Tokens could not be read on another device anyway |

## Unencrypted HTTP

In direct mode TailRemote offers only `http://<IP>:<port>`. Android can allow unencrypted traffic by host name, not by address range, and the address is not known beforehand. So `res/xml/network_security_config.xml` allows it for the whole app, and the code sets the limits:

- `HostEndpoint.parse` accepts `http://` only with an IPv4 address in 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16 or 100.64.0.0/10 (Tailscale). Everything else needs `https://`.
- Requests do not follow redirects. There is no WebView.
- HTTPS trusts only the certificates that come with Android.

Without `http://` or `https://` in front, an IPv4 address counts as `http://`, everything else as `https://`.

## Where data is kept

- `SecureStore`: tokens, the Tailscale credential and the device number, encrypted with AES-256-GCM; the key never leaves the Android Keystore. A token is stored only after the computer has accepted it, and deleted with the computer.
- `AppSettings`: settings and the list of computers (name, address, display, network card address), not encrypted, readable only for the app. A token in a typed address is removed before the address is stored.
- Log: nothing, unless you switch it on with `adb shell setprop log.tag.TailDesk DEBUG`. Then it holds positions, counts and states, but no typed text, addresses or tokens.

## How a connection behaves

- If the first connection fails, the app says why and does not try again by itself.
- After 2 seconds without a packet from the computer, the app says that the connection is unstable; after 6 seconds it counts as lost and the app reconnects. Waiting starts at 0.5 seconds (2 in direct mode) and doubles up to 30 seconds. After 180 seconds of waiting in all, it gives up. *Try now*, a change of network and returning to the app skip the wait.
- A wrong token goes back to the connect page. Other refusals end the attempt and show the reason that the computer gives.
- If the HEVC decoder fails, the app connects once more with H.264.
- If another device takes over the computer, the app does not fight for it. It asks whether you want it back.
- If HTTP works but no video packet arrives twice in a row, it says that a firewall blocks UDP.
- Display, frame rate and data rate change without a new connection, if TailRemote can do that. The picture size needs a new one.
- Keys and mouse buttons that are held are released when the app goes to the background.

## Touch

| Gesture | Action |
|---|---|
| Move one finger | Move the pointer, like on a trackpad |
| Tap with one, two or three fingers | Left, right or middle click |
| Hold for 0.35 seconds, or tap and hold; then move | Drag |
| Move two fingers | Scroll |
| Pinch | Zoom up to 4 times. Tapping twice with two fingers goes back |

*More → Direct touch* makes the pointer go where the finger is, instead of moving it like on a trackpad. The other gestures stay the same.

With a real keyboard, Ctrl+Alt+Shift together with Z locks the mouse, X switches full screen, K opens the key panel, I the input method, S the shortcut list, and Q disconnects.

## Known limits

- The clipboard is text only, and only on a tap. Files have a panel of their own.
- Files go one after the other. A transfer that breaks off starts from the beginning. No folders.
- Files copied on the computer are offered by TailRemote on a Mac or a Windows computer, and by TailRemote for Linux from 2.5.0.
- Sound is off until you switch it on, in the settings or with *More → Sound* during a connection. Switching it off only stops playing: the computer goes on sending it until the next connection. It plays only while the app is on the screen.
- Android shows its status bar when a mouse rests on the very first row of the screen. Locking the mouse avoids it.
- Typing key by key (text mode *Keys*, *Type clipboard as keystrokes*, passwords) assumes a US keyboard layout on the computer. Characters that such a keyboard does not have are not sent; the app says how many.
- Up to 100 computers in the list. When it is full, the app says so and adds none.
- A Linux computer gets keystrokes instead of text by default, because TailRemote for Linux does not accept text.
