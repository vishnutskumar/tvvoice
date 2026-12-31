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
adb shell dumpsys activity activities |
  grep -E "(mResumedActivity|topResumedActivity).*local\.tvvoice/(local\.tvvoice\.)?\.?SettingsActivity"
