#!/usr/bin/env bash
# For .gitlab-ci.yml: installs an Android emulator, starts it in the background and waits until it is ready.
#   EMULATOR_IMAGE   system image, default system-images;android-34;default;x86_64
#   EMULATOR_ACCEL   off tries it without /dev/kvm, which takes many minutes; default on
# Accepts no licence: sdkmanager and avdmanager get no input.
set -euo pipefail
image=${EMULATOR_IMAGE:-system-images;android-34;default;x86_64}
accel=${EMULATOR_ACCEL:-on}
if [[ $accel == on && ! ( -r /dev/kvm && -w /dev/kvm ) ]]; then
  echo 'emulator: no usable /dev/kvm here. The runner has to pass it on: devices = ["/dev/kvm"] under [runners.docker] in its config.toml' >&2
  exit 1
fi
[[ $accel == on ]] || export ANDROID_I_WANT_MY_TCG=yes

export ANDROID_AVD_HOME=${ANDROID_AVD_HOME:-$HOME/.android/avd}
mkdir -p "$ANDROID_AVD_HOME"
sdkmanager --sdk_root="$ANDROID_HOME" --install emulator platform-tools "$image" < /dev/null > /tmp/sdkmanager.log || { tail -n 20 /tmp/sdkmanager.log; exit 1; }
avdmanager create avd --force -n ci -k "$image" -d pixel_6 < /dev/null
# Where the command-line tools are not in cmdline-tools/latest, avdmanager writes this path from the folder above the SDK,
# and the emulator does not find its system
sed -i "s#^image\.sysdir\.1 *=.*#image.sysdir.1=${image//;//}/#" "$ANDROID_AVD_HOME/ci.avd/config.ini"

# Its own session, so that it outlives this script
setsid nohup "$ANDROID_HOME/emulator/emulator" -avd ci -no-window -no-audio -no-boot-anim -no-snapshot -accel "$accel" \
  -gpu swiftshader_indirect > emulator.log 2>&1 < /dev/null &
emulator=$!
adb=$ANDROID_HOME/platform-tools/adb
for (( waited = 0; waited < ${EMULATOR_WAIT:-480}; waited += 5 )); do
  kill -0 "$emulator" 2>/dev/null || { echo 'emulator: it ended by itself' >&2; tail -n 40 emulator.log >&2; exit 1; }
  # On a slow computer the system can restart once after it said that it was ready, so ask for what comes next as well
  if [[ $(timeout 10 "$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]] &&
     timeout 10 "$adb" shell pm path android 2>/dev/null | grep -q '^package:'; then
    echo "emulator: ready after about $waited s, Android $("$adb" shell getprop ro.build.version.release | tr -d '\r')"
    exit 0
  fi
  sleep 5
done
echo 'emulator: not ready in time' >&2
tail -n 40 emulator.log >&2
exit 1
