# Changelog

## 0.4.2 (2 January 2027)

- **Direct share links from TailRemote 2.6 work.** Pasting or opening a Direct link of the form `http://<address>:7444/t/<code>` (or `/T/`) now reads the short code from the link and signs in with it, on Android and on iPhone/iPad. A saved computer no longer keeps a stale code from such a link. The build also now refuses to ship a native library with unresolved symbols, which is what made Direct mode fail to connect for some 0.4.x installs ([#22](https://github.com/akari-sora/taildesk-mobile/issues/22)); the smaller package size itself is the per-processor split and release slimming, and the native library is in the APK.

## 0.4.1 (1 January 2027)

- **Direct mode works against TailRemote 2.6.0 again.** The host changed how Direct authentication is asked for; the app now asks the host which methods it offers and answers in the new form, and still works with older hosts ([#20](https://github.com/akari-sora/taildesk-mobile/issues/20)). Tailscale connections were not affected.

## 0.4.0 (31 December 2026)

Everything new here was tried only in an emulator so far; [docs/TESTED.md](docs/TESTED.md) says what exactly.

### New on Android

- **Files in both directions.** *Files* sends photos and files from the phone to the computer: to *Downloads*, to the desktop, or into the clipboard to paste there. Files that you copy on the computer are offered on the phone, and *Save to phone* puts them in *Download/TailDesk*. Each file shows its progress and can be cancelled or tried again. A transfer goes on when you leave the app.
- **Share → TailDesk** in any app sends files or photos to one of your computers.
- **Buttons in the black edge.** If the picture leaves enough room beside it, menu, keyboard, *show desktop* and *all windows* sit there and no longer cover the picture. If it does not, the floating bar stays as it was.
- **A key panel with three pages:** the input method; a grid of shortcuts that you can put together, sort and delete; and a full computer keyboard with F keys, arrows and held Ctrl, Alt, Shift and Win or ⌘.
- Four switches in *More*: *Direct touch* (the pointer goes where you tap), *Sound* (now also during a connection, without a new one), *View only* and *Small window* over other apps.

### Smaller and faster

- The APK for phones has 3.4 MB instead of 10.5 MB. There is now one file per processor type: `TailDesk-<version>.apk` for phones and tablets, `TailDesk-<version>-x86_64.apk` for emulators and Chromebooks with an Intel or AMD processor.
- Release builds leave out code that nothing uses, and the native library is built with a standard library compiled for size. The library and the code are stored so that Android runs them straight from the APK.
- The network buffer of the app is larger, so that a big picture that arrives all at once fits much more often. Before, packets were lost when the phone was still busy with the picture before, and the picture stopped until the computer sent it again.
- Phones with Android 9 or 10 now get the low-delay setting of their own chip (Qualcomm, Samsung Exynos, Huawei Kirin); the common setting exists only from Android 11 on. After a fault it is not used again until the app starts anew. How much it helps depends on the phone and was not measured.
- The phone keeps its Wi-Fi awake while you see the picture, so that packets do not wait for the radio. This takes some battery. How much it helps depends on the phone and was not measured.
- From Android 15 on, the code that runs when the app opens is compiled during the installation.

### Faults repaired

- Some decoders refuse the settings for low delay, and the picture never appeared: seen on a Huawei MatePad Pro 2021 with HarmonyOS 4.2 ([#17](https://github.com/akari-sora/taildesk-mobile/issues/17)). The app now tries again without them, and asks for no more than the decoder accepted for the rest of the connection.
- The menu moved under your finger when a note appeared above it or went away. The notes are below the menu now.
- A click with a real mouse on a button of the app, such as the floating bar, also clicked on the computer behind it, and the wheel over it scrolled there. Now both stay in the app.
- With a real mouse in the black edge there was an arrow in the edge, while the cursor of the computer stood at the edge of the picture. Now the arrow is where the cursor of the computer is ([#16](https://github.com/akari-sora/taildesk-mobile/issues/16)). Near a button of the app the usual pointer stays, so that you see what you point at.
- After you let go of the locked mouse, a click, the wheel or a two-finger scroll went to where the cursor had been while it was locked, until you moved the mouse. Now it goes to where the pointer is.
- On Android 11 the first tap after connecting did nothing but bring back the navigation bar, which then stayed and covered the lower edge.

### iPhone and iPad

- No changes.

### Changed inside

- `tools/test-host` takes and offers files, can switch sound on during a connection, and serves an emulator with `--ip 10.0.2.2`.
- The automatic tests run on GitLab, on the maintainer's own runner. The workflow that connected the apps with a real TailRemote on GitHub's machines is gone.

## 0.3.2 (26 December 2026)

- **Android** resumes checking whether a computer has woken up when you return to the app. The two minutes still count from when you sent the wake request.
- **iPhone and iPad** no longer start another check after you leave the list during a scan.

**Upgrading from 0.3.0 on iPhone or iPad?** If you connected to one computer and then added another, the second may have been saved with the first computer’s name and wake address. Updating keeps existing entries. Tap an entry to see its address. Then press and hold the incorrect entry, remove it and connect to that computer again. Removing it also removes its saved token.

## 0.3.1 (26 December 2026)

- **Android** resumes unfinished checks when you return quickly, so computers no longer stay stuck on “Checking”. Refreshing or leaving the list drops queued checks. Updating a row takes less work on long lists.
- **iPhone and iPad** resume interrupted checks when you return to the list. Switching computers clears the previous computer’s name and wake details. The connecting screen hides pairing details from the link.

## 0.3.0 (24 December 2026)

### New on Android

- The start page is the list of your computers, the ones that answer on top, in columns on a tablet. Adding one is behind *+*. There is room for 100; until 0.2.1 the 13th pushed the oldest out without a word.
- *Paste* sends the text in the phone's clipboard. Text that you copied on the computer comes to the phone with *Copy to phone*. Nothing is copied without a tap.
- Sound of the computer. It is off at first; the switch is in the settings.
- A tap on the coloured dot shows the numbers of the connection: direct or through a relay, delay, pictures per second, lost packets, decoder.
- After a connection over `https` to TailRemote 2.4.0 or later, the app offers the other computers of your Tailscale network. You choose which ones to add.
- The remote picture fills the screen. The buttons float over it and hide after 3 seconds; a small handle brings them back. *More → Keep the controls on screen* keeps them.
- Real keyboard, mouse and touchpad. On a Mac, the left Ctrl key of a PC keyboard works as ⌘; *Keyboard and mouse* changes that. The mouse can be locked to the computer, for games and 3D programs.
- Keyboards for Chinese, Japanese and Korean can go through the input method of the device.
- A list of shortcuts that Android would keep for itself, such as switching windows, taking a screenshot or locking the computer.
- A password mode that hides the text and sends it key by key.
- *Change computer* switches to another saved computer without going back to the start page.
- Picture size: *Sharp* asks for the full size of the computer's display, so that text stays clear when you zoom in. Until 0.2.1 the app always asked for the size of the phone. That is still the setting at the start (*Fast*).
- Display, frame rate and data rate change without a new connection, if the computer has TailRemote 2.2.0 or later.

### Faults repaired

- **Android: the picture was always one step behind.** Every picture appeared only when the next one arrived. On a desktop where nothing moved, the last change could stay invisible for up to 3 seconds. On a Galaxy Note9, a key press was visible after 300 ms in 0 of 15 tries with 0.2.1 and in 15 of 15 with 0.3.0.
- **The pointer moved in jumps on a slow connection.** The app sent the next position only after the last one had been confirmed. Now it sends them by time: in a test with 120 ms of delay, about 230 positions per second instead of 5.
- **A dead connection still said "Connected".** For more than 20 seconds the picture stood still and everything you typed or clicked was lost. The app now says so after 2 seconds, stops taking input, and reconnects after 6.
- **Keys could stay pressed on the computer**, for example Ctrl after you left the app. Android now releases everything when the app goes to the background, the connection drops or a keyboard is unplugged.
- **Two devices could throw each other out again and again.** When another device takes over the computer, Android now stops and asks whether you want it back.
- **A Mac without the Accessibility permission** could not be seen on Android at all, although only control needs that permission. Now you see the picture and a note that you can only watch.
- **"Import from Tailscale" did nothing** since 0.2.0. It works again, and only when you tap it.
- If a firewall lets the sign-in through but blocks the video, Android says so instead of trying without end.
- iPhone and iPad have the same repairs for the dead connection, the takeover and the Mac without Accessibility, and room for 100 computers.

### Changed inside

- The Android decoder gives out pictures on a thread of its own.
- `tools/test-host` stands in for a TailRemote computer, with a poor network if wanted. The app can be tested without a real computer.
- `scripts/check.sh` runs all checks on your own computer. Release builds stop without the right signing key, and when the library is not aligned for 16 KB memory pages.
- The documents were written anew, and the building guide starts from an empty computer. Several statements in the old ones were no longer true. The most important: some said that the token is kept only in memory. It is stored, encrypted, once a computer has accepted it.

### Updating

- From 0.1.5 to 0.2.1: install the new APK over the old one. The signature is the same; your computers and tokens stay.
- From an older version: Android refuses the update because the signature is another one. Uninstall the old app first. This deletes the list of computers.
- Going back to an older version means uninstalling, too.
- iPhone and iPad: build the app again. The bundle identifier in Xcode has to be the same as before, otherwise it is a second, empty app.
