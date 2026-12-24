#!/usr/bin/env bash
# Everything a change has to pass, in one go: scripts/test.sh, the native library for phones, the app's unit tests, a debug APK.
# Needs no signing key, no phone and no host.
set -euo pipefail
cd "$(dirname "$0")/.."
scripts/test.sh "$@"
ABIS=${ABIS:-arm64-v8a} scripts/build-android.sh native test debug
printf '\nscripts/check.sh: all passed\n'
