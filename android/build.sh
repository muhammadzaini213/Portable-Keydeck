#!/usr/bin/env bash
# Build KeyDeck APK without Gradle, using Android build-tools directly.
# Requirements: JDK (via mise in this folder) + Android SDK build-tools/platform.
#
# Signing: android/debug.keystore. Releases must always use the same key, or
# the APK cannot be installed as an update. Settings (environment):
#   ANDROID_KEYSTORE_PASSWORD  keystore password      (default: android)
#   ANDROID_KEY_ALIAS          key alias              (default: keydeck)
#   ANDROID_KEY_PASSWORD       key password           (default: keystore password)
#   ANDROID_REQUIRE_KEYSTORE=1 fail instead of generating a throwaway keystore
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/data/SDKs/android}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-34.0.0}"
PLATFORM_VERSION="${PLATFORM_VERSION:-android-34}"

BT="$SDK/build-tools/$BUILD_TOOLS_VERSION"
PLATFORM="$SDK/platforms/$PLATFORM_VERSION/android.jar"
AAPT2="$BT/aapt2"
D8="$BT/d8"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"
ZXING="$HERE/libs/core-3.5.3.jar"

if command -v mise >/dev/null 2>&1; then
    MISE_JAVA="$(cd "$HERE" && mise where java 2>/dev/null || true)"
    if [ -n "$MISE_JAVA" ]; then
        JAVA_HOME="${JAVA_HOME:-$MISE_JAVA}"
    fi
fi

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
    echo "JAVA_HOME is not set and mise java was not found." >&2
    exit 1
fi

export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
JAVAC="$JAVA_HOME/bin/javac"
JAR="$JAVA_HOME/bin/jar"
KEYTOOL="$JAVA_HOME/bin/keytool"

for path in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" "$PLATFORM" "$ZXING"; do
    if [ ! -e "$path" ]; then
        echo "Missing required file: $path" >&2
        exit 1
    fi
done

BUILD="$HERE/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "[1/7] Compiling resources with aapt2"
"$AAPT2" compile --dir "$HERE/res" -o "$BUILD/res.zip"

echo "[2/7] Linking manifest + resources"
"$AAPT2" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$PLATFORM" \
    --manifest "$HERE/AndroidManifest.xml" \
    --java "$BUILD/gen" \
    "$BUILD/res.zip"

echo "[3/7] Compiling Java sources"
# Quoted, so paths with spaces work in the javac argument file.
find "$HERE/src" -name '*.java' | sort | sed 's/.*/"&"/' > "$BUILD/sources.txt"
echo "\"$BUILD/gen/id/keydeck/app/R.java\"" >> "$BUILD/sources.txt"
"$JAVAC" --release 8 -encoding UTF-8 \
    -classpath "$PLATFORM:$ZXING" \
    -d "$BUILD/classes" \
    @"$BUILD/sources.txt"

echo "[4/7] Converting bytecode to DEX"
"$JAR" cf "$BUILD/classes.jar" -C "$BUILD/classes" .
"$D8" --release --lib "$PLATFORM" --min-api 21 \
    --output "$BUILD/dex" \
    "$BUILD/classes.jar" "$ZXING"

echo "[5/7] Packaging APK"
cp "$BUILD/app-unsigned.apk" "$BUILD/unaligned.apk"
(cd "$BUILD/dex" && zip -q "$BUILD/unaligned.apk" classes*.dex)
"$ZIPALIGN" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

echo "[6/7] Signing APK"
KEYSTORE="$HERE/debug.keystore"
KS_PASS="${ANDROID_KEYSTORE_PASSWORD:-android}"
KEY_ALIAS="${ANDROID_KEY_ALIAS:-keydeck}"
KEY_PASS="${ANDROID_KEY_PASSWORD:-$KS_PASS}"
if [ ! -f "$KEYSTORE" ]; then
    if [ "${ANDROID_REQUIRE_KEYSTORE:-0}" = "1" ]; then
        echo "No signing keystore at $KEYSTORE and ANDROID_REQUIRE_KEYSTORE=1." >&2
        echo "Set the ANDROID_KEYSTORE_BASE64 secret (see README, Releases)." >&2
        exit 1
    fi
    echo "      (no keystore: generating a throwaway debug key)"
    "$KEYTOOL" -genkeypair -v \
        -keystore "$KEYSTORE" \
        -storepass "$KS_PASS" -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=KeyDeck Debug, OU=Dev, O=KeyDeck, L=Local, ST=Local, C=US" \
        >/dev/null 2>&1
    chmod 600 "$KEYSTORE"
fi
OUT="$HERE/KeyDeck.apk"
export KS_PASS KEY_PASS
"$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-pass env:KS_PASS \
    --key-pass env:KEY_PASS \
    --ks-key-alias "$KEY_ALIAS" \
    --out "$OUT" \
    "$BUILD/aligned.apk"

echo "[7/7] Verifying APK"
"$APKSIGNER" verify --verbose "$OUT"
echo
echo "Built: $OUT"
ls -lh "$OUT"
