#!/usr/bin/env bash
set -euo pipefail

apk="${1:?APK path required}"
abi="${2:?APK ABI required}"
package=local.tvvoice
activity="$package/.SettingsActivity"

trap 'adb logcat -d -b crash -t 100 >&2 || true' ERR
echo "SDK: $(adb shell getprop ro.build.version.sdk | tr -d '\r')"
echo "ABIs: $(adb shell getprop ro.product.cpu.abilist | tr -d '\r')"
adb shell settings put global verifier_verify_adb_installs 0 || true
adb shell settings put global package_verifier_enable 0 || true
adb shell pm wait-for-handler || true
timeout 120 adb push "$apk" /data/local/tmp/tvvoice-smoke.apk
timeout 120 adb shell pm install -r --abi "$abi" /data/local/tmp/tvvoice-smoke.apk
adb shell rm -f /data/local/tmp/tvvoice-smoke.apk || true
adb shell dumpsys package "$package" | grep "primaryCpuAbi=$abi"
timeout 60 adb shell am start -W -n "$activity"
adb shell input keyevent KEYCODE_DPAD_DOWN

# Verify our process is alive with zero app crashes, and allow brief retry if first-boot
# emulator SystemUI/setup dialogs momentarily steal window focus on API 36.
if adb logcat -d -b crash | grep -F "Process: $package" >/dev/null 2>&1; then
  echo "ERROR: $package crashed during smoke test" >&2
  exit 1
fi

resumed=0
for attempt in 1 2 3; do
  if adb shell dumpsys activity activities |
    grep -E "(mResumedActivity|topResumedActivity|ResumedActivity:).*local\.tvvoice/(local\.tvvoice\.)?\.?SettingsActivity"; then
    resumed=1
    break
  fi
  echo "Attempt $attempt: $activity not top-resumed yet; re-focusing..."
  timeout 30 adb shell am start -W -n "$activity" >/dev/null
  sleep 2
done

if [ "$resumed" -ne 1 ]; then
  adb shell dumpsys activity activities | grep -iE "Resumed|tvvoice" >&2 || true
  exit 1
fi
adb shell pidof "$package" >/dev/null
