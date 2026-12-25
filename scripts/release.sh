#!/usr/bin/env bash
# Builds the release APKs, one per processor type, and stops unless they can be installed over the published ones.
#   TAILDESK_KEYSTORE=/path/to/keystore scripts/release.sh        -> dist/TailDesk-<version>.apk for phones and tablets,
#       dist/TailDesk-<version>-x86_64.apk for emulators and Chromebooks with an Intel or AMD processor, and their SHA-256
# Only whoever holds the published key can use it. With a key of your own: scripts/build-android.sh release (docs/BUILDING.md).
# It publishes nothing. Nothing about the key is printed except the certificate's fingerprint, which is public.
set -euo pipefail
cd "$(dirname "$0")/.."

# The certificate of v0.1.5 to v0.2.1. Android refuses an update that is signed with another one.
CERTIFICATE=3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c

die() { printf 'release: %s\n' "$1" >&2; exit 1; }

[[ -n "${TAILDESK_KEYSTORE:-}" ]] || die "set TAILDESK_KEYSTORE to the published signing key (docs/BUILDING.md)"
[[ -f "$TAILDESK_KEYSTORE" ]] || die "TAILDESK_KEYSTORE points to a file that does not exist"

if [[ "${CHECK_KEY_ONLY:-}" != 1 ]]; then
  ABIS="arm64-v8a x86_64" scripts/build-android.sh native test release
fi

sdk=${ANDROID_HOME:-}
for dir in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do [[ -z $sdk && -d $dir ]] && sdk=$dir; done
tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
# zipalign knows -P (page size) from 35.0.0 on
[[ $(printf '%s\n' 35 "${tools##*/}" | sort -V | head -1) == 35 ]] || die "build-tools ${tools##*/} are too old for the 16 KB check: android sdk install build-tools/35.0.0"
# macOS has shasum, a small Linux only sha256sum
sum="shasum -a 256"; command -v shasum >/dev/null || sum=sha256sum

apk_for() { printf 'android/app/build/outputs/apk/release/app-%s-release.apk' "$1"; }

# Stops unless the APK for this processor type is signed, named, aligned and filled as it has to be. Sets version and code
check() {
  local abi=$1 apk found badging
  apk=$(apk_for "$abi")
  [[ -f $apk ]] || die "no release APK at $apk"
  found=$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
  [[ -n $found ]] || die "the $abi APK is not signed"
  if [[ $found != "$CERTIFICATE" ]]; then
    rm -f "$apk"
    die "signed with certificate $found, the published APKs have $CERTIFICATE; the $abi APK was deleted"
  fi
  badging=$("$tools/aapt2" dump badging "$apk")
  version=$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<<"$badging")
  code=$(sed -n "s/^package:.* versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
  grep -q "^package: name='com.taildesk.mobile'" <<<"$badging" || die "unexpected package name"
  # On the wrong processor an APK like this does not install at all, so a mix-up has to be noticed here
  grep -q "^native-code: '$abi'$" <<<"$badging" || die "the $abi APK does not contain exactly the $abi library"
  unzip -l "$apk" assets/art-profile/baseline.prof >/dev/null || die "the $abi APK has no start-up profile"
  "$tools/zipalign" -c -P 16 4 "$apk" || die "the native library in the $abi APK is not aligned for 16 KB pages"
}

# Both before anything is copied: a release has both files or none
check arm64-v8a
check x86_64

mkdir -p dist
for abi in arm64-v8a x86_64; do
  # The one for phones keeps the name that the releases have always had
  suffix=; [[ $abi == arm64-v8a ]] || suffix=-$abi
  out=TailDesk-$version$suffix.apk
  cp "$(apk_for "$abi")" "dist/$out"
  (cd dist && $sum "$out" | tee "$out.sha256")
  printf 'version %s (versionCode %s) for %s, certificate as published, %s bytes: dist/%s\n' "$version" "$code" "$abi" "$(wc -c < "dist/$out" | tr -d ' ')" "$out"
done
