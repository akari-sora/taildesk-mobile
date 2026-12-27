# What has been tested

This page says what was tried on what, so that you do not have to guess. "Not recorded" means: there is no record in this repository.

## Next version, 27 December 2026 (not released)

**Automatic tests:** 171 for the core, 404 for the Android logic. The iOS logic was not run on this branch.

**Nothing of this was tried on a real phone or with a real computer yet.** Everything below happened in an Android 11 emulator (x86_64, no hardware acceleration) with the test host as a Mac, in the release build. The test host notes the size and checksum of the files it receives and lists the input.

- Files to the computer: two files chosen in the app, and one through *Share → TailDesk*. The app was sent to the background in between, and the transfer went on. The files on the host are identical (checksum).
- Files from the computer: two files, identical, in *Download/TailDesk*. Cancelling a running download leaves no half file behind.
- Buttons in the black edge: portrait, landscape, and the size of the inner display of a foldable (1968 × 2184). *Show desktop* and *all windows* arrive as the right keys.
- The window changed from the outer to the inner size and back during a session, with the key panel open. The session went on.
- Key panel: a shortcut with ⌘, the computer keyboard with held Ctrl, the Fn row, sorting the shortcuts and recording one of your own.
- Direct touch, dragging with it, view only (nothing arrives), small window.
- Sound switched on during a connection: the host answers the new offer and the connection stays. The emulator has no loudspeaker, so nobody heard it.

**Compared with 0.3.0 in the same emulator** (eight cold starts each, twice): opening the app takes 4.4 to 4.5 s instead of 5.0 to 5.5 s, and it needs 23 MB of memory instead of 25.5 MB. A phone is many times faster than this emulator, so only the relation means something. Delay of the picture and battery were not measured.

**On 27 December**, after the larger network buffer, the low-delay setting for Android 9 and 10, the newer R8 and the smaller native library, the release build was tried again in the Android 11 emulator: connecting, coming back by itself after the host was gone, clicks, Esc, text, the menu, the key panel, sound switched on, one file in each direction. The app did not crash. The setting for Android 9 and 10 is for chips that no emulator has, so only its choice is tested, not its effect.

**The steps of `ci.yml`, run on a computer from a fresh copy** (27 December, because GitHub started no machine for them): the core and Android jobs pass, up to and including the release APK, which was signed with a throwaway key. The walk through the emulator screens used Android 11 instead of 14: eight screens upright and two sideways, no crash. It showed that the buttons in the black edge lost their gaps, or got one too many, when the phone was turned. That is repaired, and turning it both ways was looked at again. The iOS job was not run, nor anything with a real TailRemote computer. On the same day the jobs `core` and `android` of the new `.gitlab-ci.yml` were run in their images with 7 GB of memory, and the scripts of `emulator` outside of its image. On GitLab itself nothing has run yet.

**Big pictures** (loopback on a computer, 60 pictures per second of 50 KB, a key frame of 400 KB every second, client busy for 5 ms per picture): before, 60 to 180 of 600 pictures were lost in 6 of 7 runs; with the larger buffer none in 7 runs. Android limits the buffer (512 KB on that emulator); with that much, 1 of 4 runs lost 60.

**Android 15 emulator** (25 December)**:** the release build installs, and the system compiles the code of the start-up profile during the installation. The effect on opening the app was too small to measure in the emulator.

**Not tried:** a real phone, a real foldable, TailRemote itself on any system, sound that somebody hears, Android 9 (which needs the storage permission to save files), folding during a transfer, a slow or breaking mobile connection, delay and battery.

## Version 0.3.2, 26 December 2026

- All 159 core tests and 330 Android unit tests passed. The wake tests cover returning before or after the original two-minute deadline and a wake request sent while the app was away. The signed APK was installed over 0.3.1 in emulators with Android 10 and Android 16; it opened, went to the home screen and came back without a crash. No real phone was used, and no computer was really woken.
- The iOS logic tests passed on an iPhone 17e simulator running iOS 27.1 before the version bump. The cancellation test that failed on iOS 18.5 in 0.3.1 has not been rerun on 18.5.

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
