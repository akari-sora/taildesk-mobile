#!/usr/bin/env bash
# Builds the Android app: the Rust library first, then Gradle. Works on macOS and Linux, needs no GitHub Actions.
#   scripts/build-android.sh [native] [test] [debug] [release]      default: native test debug
#     native    libtr_ffi.so for arm64-v8a (phones) and x86_64 (emulators), into android/app/src/main/jniLibs
#     test      unit tests on the JVM
#     debug     one APK per processor type: app-arm64-v8a-debug.apk for phones, app-x86_64-debug.apk for emulators
#     release   the same with -release; stops unless TAILDESK_KEYSTORE names the signing key (scripts/release.sh also checks which one)
#   ABIS="arm64-v8a" scripts/build-android.sh native debug          only one of the two
#   TAILDESK_PLAIN_STD=1 scripts/build-android.sh native            with Rust's ready-made standard library, 9 % larger
# Needs: rustup, cargo-ndk, a JDK (17 to 23), the Android SDK and the NDK named in app/build.gradle.kts. docs/BUILDING.md says how to get them.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD

die() { printf 'build-android: %s\n' "$1" >&2; exit 1; }
step() { printf '\n== %s\n' "$1"; }

[[ $# -gt 0 ]] || set -- native test debug
for what in "$@"; do
  case $what in native|test|debug|release) ;; *) sed -n '2,11s/^# \{0,1\}//p' "$0" >&2; exit 2 ;; esac
done

if [[ -z "${ANDROID_HOME:-}" ]]; then
  for dir in "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" /usr/local/lib/android/sdk /opt/android-sdk; do
    [[ -n $dir && -d $dir ]] && export ANDROID_HOME=$dir && break
  done
fi
[[ -d "${ANDROID_HOME:-}" ]] || die "no Android SDK at ${ANDROID_HOME:-ANDROID_HOME, ~/Library/Android/sdk or ~/Android/Sdk}; docs/BUILDING.md says how to install it"
export ANDROID_HOME
ndk=$(sed -n 's/^ *ndkVersion = "\(.*\)"/\1/p' android/app/build.gradle.kts)
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${NDK_HOME:-$ANDROID_HOME/ndk/$ndk}}}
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
  # Gradle packages every library that lies there. An old one from an earlier build would look new
  rm -f "$JNI"/arm64-v8a/libtr_ffi.so "$JNI"/x86_64/libtr_ffi.so
  step "Rust library for $abis (NDK ${ANDROID_NDK_HOME##*/})"
  # The ready-made standard library is built for speed and carries the code that prints backtraces. This builds it again
  # from the source of the same pinned compiler, for size. -Z is an unstable option, RUSTC_BOOTSTRAP lets the stable
  # compiler take it. Panics still unwind, so catch_unwind in tr-ffi keeps working
  local std=(-Z build-std=std,panic_unwind -Z build-std-features=optimize_for_size) bootstrap=1
  if [[ -n "${TAILDESK_PLAIN_STD:-}" ]]; then std=() bootstrap=0; else
    rustup component list --installed | grep -q '^rust-src' || rustup component add rust-src
  fi
  # Panic messages name source files: not the ones of whoever built it, and the same library wherever it is built
  # The flags are separated by an invisible sign and not by spaces, because the paths may contain some
  local home=${CARGO_HOME:-$HOME/.cargo} sysroot flags sep=$'\x1f' flag
  sysroot=$(rustc --print sysroot)
  flags=${CARGO_ENCODED_RUSTFLAGS:-}
  [[ -n $flags ]] || for flag in ${RUSTFLAGS:-}; do flags+=${flags:+$sep}$flag; done
  for flag in "$home/registry/src=/cargo" "$home/git=/cargo-git" "$sysroot=/rust" "$ROOT=/taildesk"; do
    flags+=${flags:+$sep}--remap-path-prefix=$flag
  done
  # The crypto library's C code carries tables for unwinding the stack, which only a debugger or a crash report would use:
  # a Rust panic never passes through C. A crash report still names the place, but not who called it from inside C
  local target key no_tables="-fno-unwind-tables -fno-asynchronous-unwind-tables"
  for target in aarch64_linux_android x86_64_linux_android; do
    key=CFLAGS_$target
    export "$key=${!key:+${!key} }$no_tables"
  done
  # API 28 is the app's minSdk; the decoder uses NDK functions that exist from there on
  RUSTC_BOOTSTRAP=$bootstrap CARGO_ENCODED_RUSTFLAGS=$flags \
    cargo ndk "${args[@]}" --platform 28 -o "$JNI" build -p tr-ffi --release --locked ${std[@]+"${std[@]}"}

  local bin declared exported bad_und align
  bin=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
  declared=$(grep -c 'external fun' "$BRIDGE")
  for abi in $abis; do
    exported=$("$bin/llvm-nm" -D --defined-only "$JNI/$abi/libtr_ffi.so" | grep -c ' Java_com_taildesk_mobile_NativeBridge_')
    [[ $exported == "$declared" ]] || die "$abi exports $exported JNI functions, NativeBridge.kt declares $declared"
    # Every strong undefined symbol must come from Bionic (@LIBC*) or Android NDK (ANativeWindow_*, AMedia*);
    # compiler builtins like __aarch64_cas4_acq_rel are not in libc.so and would fail dlopen on phones
    bad_und=$("$bin/llvm-readelf" -W --dyn-syms "$JNI/$abi/libtr_ffi.so" | awk '$7 == "UND" && $5 == "GLOBAL" && $8 !~ /@LIBC/ && $8 !~ /^(ANativeWindow|AMediaCodec|AMediaFormat)_/ { print $8 }')
    [[ -z $bad_und ]] || die "$abi has unresolved non-NDK symbols: $bad_und"
    # Android 15 and later may use 16 KB pages: every LOAD segment has to be aligned to at least 0x4000
    align=$("$bin/llvm-readelf" -lW "$JNI/$abi/libtr_ffi.so" | awk '$1 == "LOAD" { print $NF }' | sort -u | tr '\n' ' ')
    for a in $align; do (( a >= 0x4000 )) || die "$abi has a LOAD segment aligned to $a, 16 KB pages need 0x4000"; done
    printf '%s: %s bytes, %s JNI functions, LOAD alignment %s\n' "$abi" "$(wc -c < "$JNI/$abi/libtr_ffi.so" | tr -d ' ')" "$exported" "$align"
  done
}

gradle_run() { (cd android && ./gradlew --console=plain "$@"); }

APK=android/app/build/outputs/apk

# One APK for every native library there is. An APK without its library would install and then not start
apks() {
  local abi apk inside
  rm -f "$APK/$1"/*.apk
  case $1 in debug) gradle_run assembleDebug ;; release) gradle_run assembleRelease ;; esac
  for abi in arm64-v8a x86_64; do
    [[ -f $JNI/$abi/libtr_ffi.so ]] || continue
    apk=$APK/$1/app-$abi-$1.apk
    inside=$(unzip -l "$apk" | awk '$4 ~ /^lib\// { print $4 }')
    [[ $inside == "lib/$abi/libtr_ffi.so" ]] || die "$apk has to contain exactly lib/$abi/libtr_ffi.so, it contains: ${inside:-no library}"
    ls -l "$apk"
  done
}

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
    debug) need_native; step "debug APK"; apks debug
      [[ ! -f $APK/debug/app-arm64-v8a-debug.apk ]] || printf 'Install it on a connected phone: adb install -r %s\n' "$APK/debug/app-arm64-v8a-debug.apk" ;;
    release) need_native; step "release APK"; apks release ;;
  esac
done
