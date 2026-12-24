# A real phone with a real Mac

Checks what arrives on a Mac with TailRemote when somebody uses TailDesk on a phone. The result of 24 December 2026 is in [docs/TESTED.md](../../../docs/TESTED.md).

Take a Mac that nobody uses right now: connecting ends the session of whoever is watching it, and a window opens on it. `connections` in its `/api/status` has to be 0.

1. **On the Mac:** build the window that writes down what arrives, and start it. Its log has to reach this computer, for example over ssh:

   ```sh
   swiftc -O -swift-version 5 -o hostwatch tools/realhost/hostwatch.swift
   ssh the-mac './hostwatch --log /tmp/hw.jsonl & tail -F /tmp/hw.jsonl' > hw.log
   ```

2. **The phone reaches the Mac by itself** (Tailscale is on, or both are in one network): connect in the app and go to step 4.
3. **It does not:** this computer passes everything on over the USB cable. It has to be in the Tailscale network.

   ```sh
   "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android28-clang -O2 -o udprelay tools/realhost/phone/udprelay.c
   python3 tools/realhost/phone/relay.py the-mac.your-tailnet.ts.net PHONE_IP &
   adb reverse tcp:18600 tcp:18600; adb reverse tcp:18601 tcp:18601
   adb push udprelay /data/local/tmp/
   adb shell 'cd /data/local/tmp; ./udprelay 18610 18600 & toybox nc -s PHONE_IP -p 18602 -L toybox nc 127.0.0.1 18601' &
   ```

   Then connect in the app to `http://PHONE_IP:18602`, without a token. `PHONE_IP` is the address of the phone in its Wi-Fi.

4. Hold the phone upright, touch nothing in the app, and run the command below. The first time it moves the pointer into the window, then clicks, drags and presses keys there. **Do not tap in the app before that:** a tap beside a button is a click on whatever lies under the pointer, and a dialog of the system may lie there. Then open the keys in the app and run it again for the text and the key row:

   ```sh
   python3 tools/realhost/phone/drive.py SERIAL hw.log
   ```

The second time it also measures how often a key press is on the phone 300 ms later. It clicks nothing while the pointer is outside of the window.
