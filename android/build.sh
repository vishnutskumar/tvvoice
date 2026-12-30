#!/usr/bin/env sh
set -eu

# Build TV Voice Android TV APK (100% Kotlin, K2 compiler, multi-ABI native libraries).
# Configure via environment variables (never hardcode personal paths):
#   JAVA_HOME           - JDK 11+ installation (optional if keytool/java on PATH)
#   ANDROID_BUILD_TOOLS - Directory containing aapt2, d8, apksigner
#   ANDROID_SDK_JAR     - Path to android.jar (API 35 recommended for API 33+ D-pad constants)
#   KOTLIN_STDLIB_JAR   - Optional path to kotlin-stdlib.jar (auto-discovered from kotlinc)
#   R8_JAR              - Optional path to r8.jar for full-mode whole-program DEX shrinking
#   TARGET_MIN_SDK      - Optional minSdkVersion (defaults to 30; 30 covers Android 11+ & Fire OS 8)
#   TARGET_ABIS         - Optional space-separated ABIs to package (defaults to all ABIs under lib/)
#   OUTPUT_APK          - Optional output APK filename (defaults to voice.apk)
#   KEYSTORE_PATH       - Optional PKCS12 signing keystore (defaults to ./local.p12)
#   KEYSTORE_PASS       - Optional keystore password (defaults to "android")

if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

tools="${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS to your Android SDK build-tools directory}"
sdk="${ANDROID_SDK_JAR:?Set ANDROID_SDK_JAR to your android.jar path}"
keystore="${KEYSTORE_PATH:-local.p12}"
storepass="${KEYSTORE_PASS:-android}"
min_sdk="${TARGET_MIN_SDK:-30}"
output_apk="${OUTPUT_APK:-voice.apk}"

if [ -z "${KOTLIN_STDLIB_JAR:-}" ]; then
  kotlinc_bin="$(command -v kotlinc)"
  kotlinc_real="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$kotlinc_bin")"
  kotlin_home="$(dirname "$(dirname "$kotlinc_real")")"
  if [ -f "$kotlin_home/lib/kotlin-stdlib.jar" ]; then
    KOTLIN_STDLIB_JAR="$kotlin_home/lib/kotlin-stdlib.jar"
  elif [ -f "$kotlin_home/libexec/lib/kotlin-stdlib.jar" ]; then
    KOTLIN_STDLIB_JAR="$kotlin_home/libexec/lib/kotlin-stdlib.jar"
  fi
fi

if [ ! -f "$KOTLIN_STDLIB_JAR" ]; then
  echo "kotlin-stdlib.jar not found at $KOTLIN_STDLIB_JAR; set KOTLIN_STDLIB_JAR" >&2
  exit 1
fi

rm -rf classes resources.zip unsigned.apk classes.dex classes*.dex "$output_apk" "$output_apk.idsig"
mkdir -p classes

"$tools/aapt2" compile --dir res -o resources.zip
aapt_assets_flag=""
if [ -d assets ]; then
  aapt_assets_flag="-A assets"
fi
# shellcheck disable=SC2086
"$tools/aapt2" link resources.zip -I "$sdk" --manifest AndroidManifest.xml \
  --min-sdk-version "$min_sdk" --target-sdk-version 30 $aapt_assets_flag -o unsigned.apk

# Compile Kotlin with K2 + zero-overhead runtime assertion elimination for hot DSP loops.
cp_jars="$sdk"
[ -f vosk.jar ] && cp_jars="$cp_jars:vosk.jar"
[ -f jna.jar ] && cp_jars="$cp_jars:jna.jar"

kotlinc \
  -jvm-target 1.8 \
  -no-reflect \
  -Xno-param-assertions \
  -Xno-call-assertions \
  -Xno-receiver-assertions \
  -classpath "$cp_jars" \
  -d classes \
  *.kt

# Collect all compiled class files + optional library jars
dex_inputs="$(find classes -name '*.class' | sort)"
extra_jars="$KOTLIN_STDLIB_JAR"
[ -f vosk.jar ] && extra_jars="$extra_jars vosk.jar"
[ -f jna.jar ] && extra_jars="$extra_jars jna.jar"

if [ -n "${R8_JAR:-}" ] && [ -f "$R8_JAR" ]; then
  # R8 full mode: whole-program inlining, dead-code elimination & stdlib shrinking
  # shellcheck disable=SC2086
  java -cp "$R8_JAR" com.android.tools.r8.R8 \
    --release \
    --min-api 30 \
    --lib "$sdk" \
    --pg-conf proguard-rules.pro \
    --output . \
    $dex_inputs $extra_jars
else
  # D8 release mode: strips debug tables for compact DEX & faster ART JIT/AOT
  # shellcheck disable=SC2086
  "$tools/d8" --release --min-api 30 --lib "$sdk" $dex_inputs $extra_jars
fi

# Package DEX + selected (or all available) Android ABI native libraries (armeabi-v7a, arm64-v8a, x86_64)
so_files=""
if [ -d lib ]; then
  if [ -n "${TARGET_ABIS:-}" ]; then
    for abi in $TARGET_ABIS; do
      if [ -d "lib/$abi" ]; then
        abi_sos="$(find "lib/$abi" -name '*.so' | sort)"
        so_files="$so_files $abi_sos"
      fi
    done
  else
    so_files="$(find lib -name '*.so' | sort)"
  fi
fi
# shellcheck disable=SC2086
zip -0q unsigned.apk classes*.dex $so_files

if [ ! -f "$keystore" ]; then
  keytool -genkeypair -keystore "$keystore" -storepass "$storepass" -alias local \
    -keyalg RSA -validity 3650 -dname CN=TVVoice
fi

"$tools/apksigner" sign --ks "$keystore" --ks-pass "pass:$storepass" --out "$output_apk" unsigned.apk
"$tools/apksigner" verify "$output_apk"
