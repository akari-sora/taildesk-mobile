#!/usr/bin/env bash
# Builds the Android app: the Rust library first, then Gradle. Works on macOS and Linux, needs no GitHub Actions.
#   scripts/build-android.sh [native] [test] [debug] [release]      default: native test debug
#     native    libtr_ffi.so for arm64-v8a (phones) and x86_64 (emulators), into android/app/src/main/jniLibs
#     test      unit tests on the JVM
#     debug     app-debug.apk
#     release   app-release.apk; stops unless TAILDESK_KEYSTORE names the signing key (scripts/release.sh also checks which one)
#   ABIS="arm64-v8a" scripts/build-android.sh native debug          only one of the two
# Needs: rustup, cargo-ndk, a JDK (17 to 23), the Android SDK and the NDK named in app/build.gradle.kts. docs/BUILDING.md says how to get them.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD

die() { printf 'build-android: %s\n' "$1" >&2; exit 1; }
step() { printf '\n== %s\n' "$1"; }

[[ $# -gt 0 ]] || set -- native test debug
for what in "$@"; do
  case $what in native|test|debug|release) ;; *) sed -n '2,9s/^# \{0,1\}//p' "$0" >&2; exit 2 ;; esac
done

if [[ -z "${ANDROID_HOME:-}" ]]; then
  for dir in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    [[ -d $dir ]] && export ANDROID_HOME=$dir && break
  done
fi
[[ -d "${ANDROID_HOME:-}" ]] || die "no Android SDK at ${ANDROID_HOME:-ANDROID_HOME, ~/Library/Android/sdk or ~/Android/Sdk}; docs/BUILDING.md says how to install it"
export ANDROID_HOME
ndk=$(sed -n 's/^ *ndkVersion = "\(.*\)"/\1/p' android/app/build.gradle.kts)
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$ndk}
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
  JAVA_HOME=$(/usr/libexec/java_home -v 17 2>/dev/null || true)
  [[ -n $JAVA_HOME ]] && export JAVA_HOME || unset JAVA_HOME
fi

JNI=$ROOT/android/app/src/main/jniLibs
BRIDGE=$ROOT/android/app/src/main/java/com/taildesk/mobile/NativeBridge.kt

need_java() {
  local java=${JAVA_HOME:+$JAVA_HOME/bin/}java major
  major=$("$java" -version 2>&1 | sed -n 's/.* version "\([0-9]*\).*/\1/p' | head -1) || true
  [[ -n $major ]] || die "no JDK found; install JDK 17 or 21, or set JAVA_HOME"
  (( major >= 17 )) || die "the JDK found is too old, the Android build needs 17 or later; set JAVA_HOME to a newer one"
  # Gradle 8.11 runs on Java 23 at most: https://docs.gradle.org/current/userguide/compatibility.html
  (( major <= 23 )) || printf 'build-android: JDK %s is newer than Gradle 8.11 supports; if the next step fails, use JDK 17 or 21\n' "$major" >&2
}

native() {
  command -v cargo >/dev/null || die "Rust is missing: https://rustup.rs"
  command -v cargo-ndk >/dev/null || die "cargo-ndk is missing: cargo install cargo-ndk --locked"
  [[ -d $ANDROID_NDK_HOME ]] || die "no NDK at $ANDROID_NDK_HOME; install it with: android sdk install ndk/$ndk (docs/BUILDING.md, step 3)"
  local abis=${ABIS:-"arm64-v8a x86_64"} abi args=()
  for abi in $abis; do args+=(-t "$abi"); done
  step "Rust library for $abis (NDK ${ANDROID_NDK_HOME##*/})"
  # API 28 is the app's minSdk; the decoder uses NDK functions that exist from there on
  cargo ndk "${args[@]}" --platform 28 -o "$JNI" build -p tr-ffi --release --locked

  local bin declared exported align
  bin=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
  declared=$(grep -c 'external fun' "$BRIDGE")
  for abi in $abis; do
    exported=$("$bin/llvm-nm" -D --defined-only "$JNI/$abi/libtr_ffi.so" | grep -c ' Java_com_taildesk_mobile_NativeBridge_')
    [[ $exported == "$declared" ]] || die "$abi exports $exported JNI functions, NativeBridge.kt declares $declared"
    # Android 15 and later may use 16 KB pages: every LOAD segment has to be aligned to at least 0x4000
    align=$("$bin/llvm-readelf" -lW "$JNI/$abi/libtr_ffi.so" | awk '$1 == "LOAD" { print $NF }' | sort -u | tr '\n' ' ')
    for a in $align; do (( a >= 0x4000 )) || die "$abi has a LOAD segment aligned to $a, 16 KB pages need 0x4000"; done
    printf '%s: %s bytes, %s JNI functions, LOAD alignment %s\n' "$abi" "$(wc -c < "$JNI/$abi/libtr_ffi.so" | tr -d ' ')" "$exported" "$align"
  done
}

gradle_run() { (cd android && ./gradlew --console=plain "$@"); }

need_native() { ls "$JNI"/*/libtr_ffi.so >/dev/null 2>&1 || die "no native library yet: scripts/build-android.sh native"; }

unit_tests() {
  step "Android unit tests"
  gradle_run testDebugUnitTest
  python3 - <<'EOF'
import glob, xml.etree.ElementTree as ET
total = [0, 0, 0, 0]
for path in glob.glob("android/app/build/test-results/testDebugUnitTest/*.xml"):
    suite = ET.parse(path).getroot()
    for i, key in enumerate(("tests", "failures", "errors", "skipped")):
        total[i] += int(suite.get(key, 0))
print("ANDROID_UNIT_TESTS tests=%d failures=%d errors=%d skipped=%d" % tuple(total))
raise SystemExit(0 if total[0] and not any(total[1:]) else 1)
EOF
}

# Before the long part: a missing JDK should not show up only after the native library is built
case " $* " in *" test "*|*" debug "*|*" release "*) need_java ;; esac

for what in "$@"; do
  case $what in
    native) native ;;
    test) unit_tests ;;
    debug) need_native; step "debug APK"; gradle_run assembleDebug
      ls -l android/app/build/outputs/apk/debug/app-debug.apk
      printf 'Install it on a connected phone: adb install -r android/app/build/outputs/apk/debug/app-debug.apk\n' ;;
    release) need_native; step "release APK"; gradle_run assembleRelease; ls -l android/app/build/outputs/apk/release/app-release.apk ;;
  esac
done
