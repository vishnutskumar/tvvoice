#!/usr/bin/env bash
set -euo pipefail

apk="${1:?APK path required}"
abi="${2:?APK ABI required}"
package=local.tvvoice
activity="$package/.SettingsActivity"

trap 'adb logcat -d -b crash -t 100 >&2 || true' ERR
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.cpu.abilist
adb install --abi "$abi" "$apk"
adb shell dumpsys package "$package" | grep "primaryCpuAbi=$abi"
adb shell am start -W -n "$activity"
adb shell input keyevent KEYCODE_DPAD_DOWN
adb shell dumpsys activity activities |
  grep -E "(mResumedActivity|topResumedActivity).*local\.tvvoice/(local\.tvvoice\.)?\.?SettingsActivity"
