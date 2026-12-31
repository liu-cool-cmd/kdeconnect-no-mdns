#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
VERSION="${1:-1.1.0}"
BUILD_DIR="$ROOT/build"

BUILD_TOOLS="$(ls -1 "$SDK_DIR/build-tools" | sort -V | tail -n1)"
PLATFORM="$(ls -1 "$SDK_DIR/platforms" | sort -V | tail -n1)"

AAPT2="$SDK_DIR/build-tools/$BUILD_TOOLS/aapt2"
D8="$SDK_DIR/build-tools/$BUILD_TOOLS/d8"
ZIPALIGN="$SDK_DIR/build-tools/$BUILD_TOOLS/zipalign"
APKSIGNER="$SDK_DIR/build-tools/$BUILD_TOOLS/apksigner"
ANDROID_JAR="$SDK_DIR/platforms/$PLATFORM/android.jar"

rm -rf "$BUILD_DIR/stubs-classes" "$BUILD_DIR/app-classes" "$BUILD_DIR/gen" "$BUILD_DIR/dex"
mkdir -p "$BUILD_DIR/stubs-classes" "$BUILD_DIR/app-classes" "$BUILD_DIR/gen" "$BUILD_DIR/dex"

"$AAPT2" compile --dir "$ROOT/src/main/res" -o "$BUILD_DIR/res.zip"
"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/src/main/AndroidManifest.xml" \
  -A "$ROOT/src/main/assets" \
  --java "$BUILD_DIR/gen" \
  -o "$BUILD_DIR/unsigned.apk" \
  "$BUILD_DIR/res.zip"

javac --release 11 -d "$BUILD_DIR/stubs-classes" $(find "$ROOT/stubs" -name '*.java')
javac --release 11 -classpath "$ANDROID_JAR:$BUILD_DIR/stubs-classes" -d "$BUILD_DIR/app-classes" $(find "$ROOT/src/main/java" -name '*.java')

"$D8" --release --min-api 23 --lib "$ANDROID_JAR" --classpath "$BUILD_DIR/stubs-classes" --output "$BUILD_DIR/dex" $(find "$BUILD_DIR/app-classes" -name '*.class')

(cd "$BUILD_DIR/dex" && zip -q -u "$BUILD_DIR/unsigned.apk" classes.dex)

"$ZIPALIGN" -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

KEYSTORE="${KEYSTORE_PATH:-$BUILD_DIR/release-local.keystore}"
KS_PASS="${KEYSTORE_PASS:-kdeconnectnomdns}"
KEY_ALIAS="${KEY_ALIAS:-kdeconnectnomdns}"
KEY_PASS="${KEY_PASS:-$KS_PASS}"

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storetype PKCS12 \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -alias "$KEY_ALIAS" \
    -storepass "$KS_PASS" -keypass "$KEY_PASS" \
    -dname "CN=KDE Connect No-mDNS, O=liu-cool-cmd, C=US"
fi

OUT_APK="$BUILD_DIR/kdeconnect-no-mdns-v${VERSION}.apk"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$KS_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --key-pass "pass:$KEY_PASS" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

"$APKSIGNER" verify --print-certs "$OUT_APK"
(cd "$BUILD_DIR" && sha256sum "kdeconnect-no-mdns-v${VERSION}.apk" | tee "kdeconnect-no-mdns-v${VERSION}.sha256")
