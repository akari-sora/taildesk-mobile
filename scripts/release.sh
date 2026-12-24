#!/usr/bin/env bash
# Builds the release APK and stops unless it can be installed over the published ones.
#   TAILDESK_KEYSTORE=/path/to/keystore scripts/release.sh        -> dist/TailDesk-<version>.apk and its SHA-256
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
  # Both ABIs: arm64-v8a for phones and tablets, x86_64 for emulators and Chromebooks
  scripts/build-android.sh native test release
fi

apk=android/app/build/outputs/apk/release/app-release.apk
[[ -f $apk ]] || die "no release APK at $apk"
sdk=${ANDROID_HOME:-}
for dir in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do [[ -z $sdk && -d $dir ]] && sdk=$dir; done
tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
# zipalign knows -P (page size) from 35.0.0 on
[[ $(printf '%s\n' 35 "${tools##*/}" | sort -V | head -1) == 35 ]] || die "build-tools ${tools##*/} are too old for the 16 KB check: android sdk install build-tools/35.0.0"

found=$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
[[ -n $found ]] || die "the APK is not signed"
if [[ $found != "$CERTIFICATE" ]]; then
  rm -f "$apk"
  die "signed with certificate $found, the published APKs have $CERTIFICATE; the APK was deleted"
fi

badging=$("$tools/aapt2" dump badging "$apk")
version=$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<<"$badging")
code=$(sed -n "s/^package:.* versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
grep -q "^package: name='com.taildesk.mobile'" <<<"$badging" || die "unexpected package name"
"$tools/zipalign" -c -P 16 4 "$apk" || die "the native library in the APK is not aligned for 16 KB pages"

mkdir -p dist
out=dist/TailDesk-$version.apk
cp "$apk" "$out"
# macOS has shasum, a small Linux only sha256sum
sum="shasum -a 256"; command -v shasum >/dev/null || sum=sha256sum
(cd dist && $sum "TailDesk-$version.apk" | tee "TailDesk-$version.apk.sha256")
printf 'version %s (versionCode %s), certificate as published, %s bytes: %s\n' "$version" "$code" "$(wc -c < "$out" | tr -d ' ')" "$out"
