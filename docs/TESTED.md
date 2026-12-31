# What has been tested

This page says what was tried on what, so that you do not have to guess. "Not recorded" means: there is no record in this repository.

## Version 0.4.0, 31 December 2026

**Automatic tests:** 173 for the core, 418 for the Android logic. On GitLab, `core` and `android` passed on 29 December for the state before the last changes to the mouse (`b909563`). The iOS app has no changes and was neither built nor tested for this version.

**Nothing of what is new was tried on a real phone or with a real computer.** Everything below happened in an Android 11 emulator (x86_64, no hardware acceleration) with the test host as a Mac, in the release build, unless it says otherwise. The test host notes the size and checksum of the files it receives and lists the input.

- Files to the computer: two files chosen in the app, and one through *Share → TailDesk*. The app was sent to the background in between, and the transfer went on. The files on the host are identical (checksum). The network of this emulator sometimes stands still for ten seconds, also for other programs while TailDesk is closed. The test host gives up by then, and the app says that the connection broke off; *Retry* sent the file.
- Files from the computer: two files, identical, in *Download/TailDesk*. Cancelling a running download leaves no half file behind.
- Buttons in the black edge: portrait, landscape, the size of the inner display of a foldable (1968 × 2184), and a screen of 1920 × 1080 with mouse and keyboard. *Show desktop* and *all windows* arrive as the right keys. Turning the phone both ways keeps their gaps.
- The window changed from the outer to the inner size and back during a session, with the key panel open. The session went on.
- Key panel: a shortcut with ⌘, the computer keyboard with held Ctrl, the Fn row, sorting the shortcuts and recording one of your own.
- Direct touch, dragging with it, view only (nothing arrives), small window.
- Sound switched on during a connection: the host answers the new offer and the connection stays. The emulator has no loudspeaker, so nobody heard it.
- Ten screens of the demo mode, eight upright and two sideways, and one of them turned back upright: no crash.
- The first tap after connecting goes to the button that was tapped, and the navigation bar stays away. Until it was repaired in this version, Android 11 took that tap for itself and showed the bar, right over the buttons in the black edge. Seen and repaired only in this emulator; no other version of Android was tried for this.

**The decoder that refuses the settings for low delay** ([#17](https://github.com/akari-sora/taildesk-mobile/issues/17)): the decoder of this emulator refuses them too, with the same message as the tablet, `AMediaCodec_configure failed: media_status_t(-10000)`. The published 0.3.2 shows no picture there, 0.4.0 does. That was H.264. HEVC takes the same way through the code, but the test host does not send it. Nobody has confirmed the repair on the MatePad yet.

**Update from 0.3.2:** two computers were saved in the published 0.3.2, signed again with a test key, because the real one is not on the computer that did this. After installing 0.4.0 over it both were still in the list, and the one that was online connected with its saved token.

**Mouse and keyboard** (a virtual USB mouse and keyboard, screen 1920 × 1080 with black bars left and right): typing, Ctrl+C, clicks with five buttons, the wheel, dragging and the locked mouse arrive as they should. These are the cases of `tools/test-host/android/hardware_input.py`, brought to Android 11 for this; those for the corners, the touchpad and unplugging were left out. A click on *Show desktop* sends only the shortcut; until it was repaired in this version, the computer got a click as well. Dragging from the picture onto a button does not press the button.

**The mouse in the black edges and after unlocking** ([#16](https://github.com/akari-sora/taildesk-mobile/issues/16)): the screen of the reporter, 1920 × 1080 with a picture of 1512 × 982, on Android 11, with a virtual USB mouse, keyboard and touchpad.

- In the edge the arrow stands where the cursor of the computer is, at the edge of the picture. A right click and one notch of the wheel arrive there, once each.
- Beside the four buttons in the edge the usual pointer stays visible. The wheel over a button, or over the note about something copied on the computer, sends nothing.
- Lock the mouse, move far away, unlock, and then without moving: a right click, the wheel and a two-finger scroll of the touchpad arrive where the pointer is, not where the cursor was while locked.

The same three points hold in an Android 14 emulator (x86_64, no hardware acceleration) with the test host as Windows. It is so slow that keys got lost and a crash of its Bluetooth took the focus away from the app, so the first run failed in 10 places. With Bluetooth off and long waits between the steps, and after two repairs in the test script itself, every one of them passed.

The repair without the rest of this version, on top of 0.3.2, passed 27 checks of the edges and of the first click and wheel after unlocking on 29 December, in an Android 14 emulator (ARM64) with the test host as Windows. Of the larger set in `tools/test-host/android`, 56 of 58 passed there; the two that failed, taps on a touchpad, fail with 0.3.2 as well.

**Not tried with the mouse:** the device of the reporter, zoom together with the edges, a cursor that the computer draws into the picture, and TailRemote itself.

**Compared with 0.3.0 in the same emulator** (eight cold starts each, twice): opening the app takes 4.4 to 4.5 s instead of 5.0 to 5.5 s, and it needs 23 MB of memory instead of 25.5 MB. A phone is many times faster than this emulator, so only the relation means something. Delay of the picture and battery were not measured.

**Big pictures** (loopback on a computer, 60 pictures per second of 50 KB, a key frame of 400 KB every second, client busy for 5 ms per picture): before, 60 to 180 of 600 pictures were lost in 6 of 7 runs; with the larger buffer none in 7 runs. Android limits the buffer (512 KB on that emulator); with that much, 1 of 4 runs lost 60.

**Android 15 emulator** (25 December): the release build installs, and the system compiles the code of the start-up profile during the installation. The effect on opening the app was too small to measure in the emulator.

**Not tried:** a real phone, a real foldable, TailRemote itself on any system, sound that somebody hears, Android 9 (which needs the storage permission to save files), the low-delay setting of the chips on Android 9 and 10 (no emulator has them, so only its choice is tested), folding during a transfer, a slow or breaking mobile connection, delay and battery.

## Version 0.3.2, 26 December 2026

- All 159 core tests and 330 Android unit tests passed. The wake tests cover returning before or after the original two-minute deadline and a wake request sent while the app was away. The signed APK was installed over 0.3.1 in emulators with Android 10 and Android 16; it opened, went to the home screen and came back without a crash. No real phone was used, and no computer was really woken.
- The iOS logic tests passed on an iPhone 17e simulator running iOS 27.1 before the version bump. The cancellation test that failed on iOS 18.5 in 0.3.1 has not been rerun on 18.5.

**Independent field report, 28 December 2026 ([issue #16](https://github.com/akari-sora/taildesk-mobile/issues/16#issuecomment-8153392436)).** A Sunniwell Z96A (RK3568, Android 11, 1920×1080, no touchscreen), USB keyboard/mouse and TailRemote 2.5.0: the reporter upgraded from 0.2.1 to the published 0.3.2 APK and injected relative mouse and keyboard events through the device's input path. Both ordinary mouse pointing and pointer capture (Ctrl+Alt+Shift+Z) worked; no TailDesk exception was reported. This is independent user evidence, not a maintainer-run full compatibility test. Aspect-fit margins were expected for the 1512×982 stream; the system pointer returned on the first movement after unlocking. The 2.5.0 warning remains until broader compatibility is checked.

## Version 0.3.1, 26 December 2026

- All 159 core tests passed on rerun. The first run missed the sound timing limit (5.22 ms median, limit 5 ms). All 327 Android unit tests passed.
- On an Android 16 emulator, a saved computer stayed in the list after updating from 0.3.0. Its status settled on Offline after a refresh, a quick return and a trip to the home screen. Both APKs used the same temporary test key. No real phone was used for this version.
- The unsigned iOS simulator app compiled. All 101 tests passed on iOS 27.1. On iOS 18.5, cancelling a scan after the first reply still started a second check in the test. The same test failed on all five repeats.

## Version 0.3.0, 24 December 2026

**Automatic tests:** 159 for the core (`scripts/test.sh`), 321 for the Android logic (`scripts/build-android.sh test`), 98 for the iOS logic (scheme `TailDeskTests`, on a Mac). They check decisions and message formats. They do not touch a screen.

**A real phone with a real Mac.** Galaxy Note9 (Android 10) and a Mac with macOS 27.2 and TailRemote 2.3.1. The phone was not in the Tailscale network, so a third computer passed everything on: the messages over its `https` connection to the Mac, the video packets over a USB cable. Taps and keys were sent by commands (`adb`), not by fingers, into a window on the Mac that writes down what arrives. [tools/realhost/phone](../tools/realhost/phone/README.md) repeats this.

- The picture arrives as HEVC. The effect of a key press was on the phone 300 ms later in 46 of 52 tries (12 of 12, 19 of 20, 15 of 20), and at the next look 2 seconds later in the other 6. The app showed every picture as soon as it arrived, so the Mac probably sent those late.
- Moving, one click per tap, dragging, letters, an arrow key, a function key and typed text arrived, each key with its release.
- Changing the quality kept the connection. *Sharp* made one new connection.
- Another device took the Mac over: the phone stopped and asked, and did not fight for it. *Take back* worked.
- The connection was frozen for 8 seconds: the phone said "unstable", then "reconnecting", and came back by itself.

**The same phone with the test host** (`tools/test-host`, running on the phone):

- 0.3.0 was installed over the published 0.2.1. The list and the token stayed.
- A key press on a still picture was visible after 300 ms in 15 of 15 tries. With 0.2.1: 0 of 15.
- Sound for 12 minutes: 1 gap, and the delay did not grow. All 23,418 pictures sent to the decoder were shown.

**Android emulator (Android 16) with the test host:** `tools/test-host/android/hardware_input.py` plugs in a virtual USB keyboard, mouse and touchpad and compares 48 cases with what the host received, once as a Mac and once as a Windows computer. `stream_changes.py` changes display, stream mode and picture size (11 cases). Also tried there: copy and paste in both directions, Japanese through the input method, moving the app to a second display.

**iPhone simulator (iOS 18.5) with the test host:** picture, typed Chinese text, takeover, and a host that stops answering. Touch was not tried there.

**From a Mac to a Mac over `https`,** with the same core but without the app (`tools/desktop-smoke`): video and sound packets arrive. Nothing was playing, so nobody has heard the sound of a real computer yet.

**Not tried with this version:**

- a Windows or Linux computer with TailRemote
- a tablet, Samsung DeX, a real keyboard or mouse, a real S Pen or Apple Pencil
- the phone itself in the Tailscale network
- waking a computer, and the import from Tailscale with a real credential
- the iOS app on a real device; it was built only for the simulator

## TailRemote versions

| TailRemote | |
| --- | --- |
| 2.1.0 | Real sessions, with TailDesk 0.1.0 (below) |
| 2.3.1 | Real session with TailDesk 0.3.0 (above) |
| 2.2.0, 2.3.0, 2.3.2, 2.4.0 | Compared with the source code and change log of TailRemote; no recorded session. The app says so once |
| any other | The app says once that it does not know this version, and connects anyway |

## Earlier sessions: version 0.1.0, 16 December 2026

Made by a workflow that no longer exists, with TailRemote 2.1.0, in Direct mode, on GitHub's machines. The touches were made by test programs, not by fingers.

- **iOS simulator with a Mac.** The picture was visible. Moving, tapping, right click with two fingers, dragging, scrolling, the Esc key and typed text all arrived.
- **Android emulator (Android 14) with a Windows computer.** The connection lasted for the five minutes of the test and through a rotation. Moving, tapping, dragging and typed text arrived. Gestures with two fingers were not tried.

The pictures in `docs/showcase` come from these runs, so they show version 0.1.0. Only `android-0.3.0.png` is new; it shows the demo mode.

## Never recorded in any version

- A Linux computer
- Delay over a mobile network, and battery use
