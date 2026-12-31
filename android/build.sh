#!/usr/bin/env sh
set -eu

# Build TV Voice Android TV APK (100% Kotlin + Jetpack Compose + Composables UI).
# Configure via environment variables (never hardcode personal paths):
#   JAVA_HOME       - JDK 17/21 installation
#   ANDROID_HOME    - Android SDK root (falls back to ANDROID_SDK_ROOT)
#   TARGET_MIN_SDK  - Optional minSdkVersion (defaults to 30)
#   TARGET_ABIS     - Optional space-separated ABIs to package (defaults to all)
#   APP_VERSION     - Optional versionName (defaults to 0.2.0)
#   APP_VERSION_CODE - Optional versionCode (defaults to 2)
#   OUTPUT_APK      - Optional output APK filename (defaults to voice.apk)
#   KEYSTORE_PATH   - Optional PKCS12 signing keystore (defaults to ./local.p12)
#   KEYSTORE_PASS   - Optional keystore password (defaults to "android")
#   KEY_ALIAS       - Optional keystore key alias (defaults to "local")

if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

keystore="${KEYSTORE_PATH:-local.p12}"
storepass="${KEYSTORE_PASS:-android}"
keyalias="${KEY_ALIAS:-local}"
min_sdk="${TARGET_MIN_SDK:-30}"
abis="${TARGET_ABIS:-}"
ver_name="${APP_VERSION:-0.2.0}"
ver_code="${APP_VERSION_CODE:-2}"
output_apk="${OUTPUT_APK:-voice.apk}"

if [ ! -f "$keystore" ]; then
  keytool -genkeypair -keystore "$keystore" -storepass "$storepass" -alias "$keyalias" \
    -keyalg RSA -validity 3650 -dname CN=TVVoice
fi

./gradlew --no-daemon assembleRelease \
  "-PtargetMinSdk=$min_sdk" \
  "-PtargetAbis=$abis" \
  "-PappVersionName=$ver_name" \
  "-PappVersionCode=$ver_code" \
  "-PkeystorePath=$keystore" \
  "-PkeystorePass=$storepass" \
  "-PkeyAlias=$keyalias"

built_apk="../build/android/outputs/apk/release/tvvoice-android-release.apk"
if [ ! -f "$built_apk" ]; then
  built_apk="$(find ../build/android/outputs/apk/release -name '*.apk' | head -n 1)"
fi
cp "$built_apk" "$output_apk"
ls -lh "$output_apk"
