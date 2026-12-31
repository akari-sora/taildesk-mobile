# Android hardware-input regression

The regular JVM rules tests are part of `scripts/check.sh`. The additional
device gate deliberately sends real Linux uinput mouse and keyboard reports
to a running Android app, receives the WebRTC input on the synthetic test
host, and compares coordinates and event order. It does not use a real
computer, network account, production signing key, or a physical phone.

## Issue #16: automatic gate

Use a **new disposable** Android 14+ emulator with `/system/bin/uinput`.
Choose an ARM64 image on Apple silicon or x86_64 on Linux CI. Build the
APK and matching native test-host binary:

```sh
# For Apple silicon; use x86_64 on Linux.
ABIS=arm64-v8a scripts/build-android.sh native debug
cargo ndk -t arm64-v8a --platform 28 build -p test-host --features picture --release --locked
python3 tools/test-host/android/run_issue16.py \
  --serial emulator-5554 \
  --apk android/app/build/outputs/apk/debug/app-debug.apk \
  --host-bin target/aarch64-linux-android/release/test-host \
  --libcxx "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" \
  --out /tmp/taildesk-issue16
```

The serial must name the disposable emulator, not a phone. The runner
refuses an existing TailDesk installation; it starts a dedicated synthetic
host inside the emulator, configures the 1920x1080 landscape window,
installs the candidate, connects, checks both fitted side margins, the
buttons of the app in the right one, and a stationary click, wheel and
two-finger scroll after release, then stops its host and removes its
temporary forwarding. The emulator remains available for examination.
Screenshots, the received input JSONL and the pass/fail transcript are saved
in the output directory. Use `--full` to additionally run the normal
hardware suite; `--case` selects an individual named case for diagnosis.

Run these issue-specific checks locally or on a dedicated test runner.
The harness writes test evidence into the output directory.
The usual UI device farm can still be used for installation, layout,
rotation and keyboard shortcut smoke tests, but those do not replace
the packet-level checks. For the exact physical OEM device, field
acceptance remains separate.
