# TailDesk

English · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md)

TailDesk is an app for Android, iPhone and iPad that shows the screen of your own computer and lets you control it from there.

The computer has to run [TailRemote](https://github.com/LewisOrton/tailremote), a separate open-source program for Mac, Windows and Linux. TailDesk talks to nothing else: not to VNC, Windows Remote Desktop or TeamViewer. It is for people who use TailRemote already, or want to, and reach their computer over [Tailscale](https://tailscale.com) or in the same local network.

![The list of computers on a phone and a tablet, and a session upright and across, with the key row](docs/showcase/android-0.3.0.png)

*Version 0.3.0 on Android, in demo mode: the list of computers on a phone and a tablet, a session, and the key row.*

## What it does

| | Android | iPhone, iPad |
| --- | --- | --- |
| Touch works like a trackpad: move, click, right click, drag, scroll, zoom | yes | yes |
| Pen (S Pen, Apple Pencil) points directly; no pressure | yes | yes |
| Type text in any language; Esc, Ctrl, arrows, F1 to F12; Ctrl+Alt+Del for Windows | yes | yes |
| List of your computers with online state; wake a sleeping one through another | yes | yes |
| Real keyboard, mouse and touchpad | yes | no |
| Shortcut list, password field, typing the clipboard key by key | yes | no |
| Copy and paste text in both directions | yes | no |
| Hear the computer (switched off at first) | yes | no |
| Files both ways: photos and files to the computer, files copied on the computer to the phone | yes | no |
| Shortcut buttons of your own, a full computer keyboard, buttons in the black edge beside the picture | yes | no |
| Direct touch (the pointer goes where you tap), view only, small window over other apps | yes | no |
| Choose the display | yes | main display only |
| Choose frame rate, data rate and picture size | yes | no: 60 fps, up to 25 Mbps |

It shows one computer at a time.

**How far it is tested:** version 0.3.0 was used on one real phone (Galaxy Note9, Android 10) with one real Mac, and in emulators with keyboard, mouse and touchpad. Version 0.4.0 and everything new in it were tested only in an emulator. Not tried with it: a Windows or Linux computer, a tablet, a real keyboard or mouse, a real iPhone. [docs/TESTED.md](docs/TESTED.md) has the details.

## Install

**Android 9 or later**, 64-bit: download `TailDesk-0.4.2.apk` from the releases of this project and open it on the phone. Android asks you to allow the installation. The app is in no store and does not update itself. Releases after 0.3.2 have two files: `TailDesk-<version>.apk` is the one for phones and tablets, `TailDesk-<version>-x86_64.apk` is only for emulators and Chromebooks with an Intel or AMD processor. To check that the file is genuine:

```sh
apksigner verify --print-certs TailDesk-0.4.2.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner` is part of the Android SDK: `build-tools/<version>/apksigner` in its folder.

**iPhone and iPad (iOS 15 or later):** there is no ready-made app. You need a Mac with Xcode to [build it](ios/README.md).

## Connect

1. Set up TailRemote on the computer. On a Mac, allow it *Screen Recording* and *Accessibility*.
2. In TailDesk, enter the address that TailRemote shows:
   - `https://…` goes through Tailscale. Tailscale has to be on; there is no token.
   - `http://192.168.…:port` is the direct way ("Direct mode"). Enter the token that TailRemote shows as well.
3. Tap *Connect*. The computer is now in the list under *My devices*. A long press removes it.

With *Demo mode* you can look around without a computer.

## Permissions and privacy

- **Nobody watches.** No account, no advertising, no statistics, no crash reports. We receive nothing.
- **Android permissions:** internet; reading the network state, to find the Tailscale and Wi-Fi address; notifications, a service in the foreground and keeping the processor awake, so that a file transfer finishes when you leave the app; storage, on Android 9 only, to save received files; and on Android 16.1 or later, receiving the Win or ⌘ key of a real keyboard. **iOS** asks for the local network when you connect directly.
- **On your device** the app keeps names and addresses of your computers, their network card addresses for waking them, and your settings. Tokens, the Tailscale credential and a random device number are encrypted with a key in the Android Keystore, or are in the iOS Keychain. Android does not put any of it in backups.
- **When you open the app** it asks every computer in your list whether it is online, without the token. If Tailscale is off and a computer in the list needs it, the Android app asks the Tailscale app to connect.
- **`http` is not encrypted.** The token travels in the clear, and so do files and the exchange that sets up the encrypted picture. Use it only in a network you trust, or with a Tailscale address. The Android app refuses `http` for anything but private and Tailscale addresses.
- **"Import from Tailscale" is optional.** It asks `api.tailscale.com` for your devices with a credential that you create, and only when you tap it.
- **The clipboard** of your phone is read only when you tap *Paste* or *Type clipboard as keystrokes*. Text that you copied on the computer goes to the phone only when you tap *Copy to phone*.
- **Files** go to a computer only when you choose them in the app or share them to TailDesk. Files that you copied on the computer are offered, and come to the phone only when you tap *Save to phone*. They end up in *Download/TailDesk*.
- **Other computers:** after you connect over `https`, the Android app asks that computer for the other TailRemote computers in your Tailscale network. It shows how many there are; you choose which ones to add.

## Report a fault

Open an issue here and fill in the form. Never post a token, and remove addresses and names from screenshots. For security problems see [SECURITY.md](SECURITY.md). If you want to help: [CONTRIBUTING.md](CONTRIBUTING.md).

## Build

`scripts/test.sh` runs the tests, `scripts/build-android.sh` makes an APK. [docs/BUILDING.md](docs/BUILDING.md) starts from an empty computer. What changed: [CHANGELOG.md](CHANGELOG.md).

## Licence

[AGPL-3.0-only](LICENSE). Where the protocol comes from, and the licences of the parts inside: [NOTICE.md](NOTICE.md).

The translations of the app and of this page were made by machine. Corrections are welcome.
