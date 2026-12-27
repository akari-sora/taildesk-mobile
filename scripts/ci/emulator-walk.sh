#!/usr/bin/env bash
# Opens every screen of TailDesk in its demo mode on the connected emulator and takes a picture of each, upright and
# sideways. Fails if the app has gone or wrote a crash. Needs no host.
#   scripts/ci/emulator-walk.sh APK OUTPUT_DIRECTORY
#   SETTLE   seconds to wait on each screen, default 6
set -euo pipefail
apk=${1:?which APK} out=${2:?where to put the pictures} settle=${SETTLE:-6}
adb=${ANDROID_HOME:?}/platform-tools/adb pkg=com.taildesk.mobile
act=$pkg/com.taildesk.mobile.MainActivity
mkdir -p "$out"

rotate() {
  # 0 is upright, 1 is sideways. Android 11 calls it set-user-rotation, later ones user-rotation
  "$adb" shell cmd window user-rotation lock "$1" > /dev/null 2>&1 || "$adb" shell cmd window set-user-rotation lock "$1"
}
# A picture that did not turn would look like a passed test: compare its width and height
shape() {
  local width height
  read -r width height < <(od -An -tu1 -j16 -N8 "$1" | awk '{ print $1*16777216+$2*65536+$3*256+$4, $5*16777216+$6*65536+$7*256+$8 }')
  if (( width > height )); then echo sideways; else echo upright; fi
}
crashes() { "$adb" logcat -d | grep -A 30 -E 'FATAL EXCEPTION|UnsatisfiedLinkError|Fatal signal' | grep -B 2 -A 30 "$pkg"; }
picture() {
  sleep "$settle"
  if ! "$adb" shell pidof "$pkg" > /dev/null; then
    echo "walk: the app is gone on $1" >&2; crashes | head -n 60 >&2 || true; exit 1
  fi
  "$adb" exec-out screencap -p > "$out/$1.png"
  [[ -s $out/$1.png ]] || { echo "walk: no picture of $1" >&2; exit 1; }
  [[ $1 == "$(shape "$out/$1.png")"* ]] || { echo "walk: the picture of $1 is $(shape "$out/$1.png")" >&2; exit 1; }
  echo "walk: $1 is there"
}
open() { "$adb" shell am start -W -n "$act" ${1:+--es demo "$1"} > /dev/null; }

"$adb" install -r "$apk"
"$adb" shell input keyevent 82 || true
# Pictures are taken of a screen that stands still
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do "$adb" shell settings put global $scale 0; done
rotate 0
"$adb" logcat -c

for state in "" error connecting reconnecting unstable session keys settings; do
  "$adb" shell am force-stop "$pkg"
  open "$state"
  picture "upright-${state:-start}"
done
# Turned while it is open, there and back: what belongs to the old direction must not stay
"$adb" shell am force-stop "$pkg"
open session
rotate 1; picture sideways-session
open keys; picture sideways-keys
open session
rotate 0; picture upright-again-session

if crashes > "$out/crash.txt"; then echo 'walk: the log has a crash of the app' >&2; head -n 60 "$out/crash.txt" >&2; exit 1; fi
rm -f "$out/crash.txt"
echo 'walk: all screens passed'
