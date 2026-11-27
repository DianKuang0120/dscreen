#!/usr/bin/env bash
#
# Dependency-free DScreen APK build.
#
# Uses only the Android SDK command line tools and JDK 17:
#   aapt2 (compile + link) -> javac -> d8 -> zip -> zipalign -> apksigner
#
# No Gradle, no AndroidX, no Kotlin, no Maven artifacts.
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

# ---------------------------------------------------------------------------
# Toolchain
# ---------------------------------------------------------------------------
# JDK 17 is required by the task; DS_JAVA_HOME overrides it explicitly.
export JAVA_HOME="${DS_JAVA_HOME:-/usr/lib/jvm/java-17-openjdk}"
if [ ! -x "$JAVA_HOME/bin/javac" ]; then
    echo "error: JDK not found at $JAVA_HOME (set DS_JAVA_HOME)" >&2
    exit 1
fi
export PATH="$JAVA_HOME/bin:$PATH"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}"
BUILD_TOOLS="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"

AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

for tool in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER"; do
    if [ ! -x "$tool" ]; then
        echo "error: missing executable: $tool" >&2
        exit 1
    fi
done
for cmd in javac keytool zip unzip; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
        echo "error: missing command: $cmd" >&2
        exit 1
    fi
done
if [ ! -f "$ANDROID_JAR" ]; then
    echo "error: missing android.jar: $ANDROID_JAR" >&2
    exit 1
fi

BUILD="$ROOT/build"
GEN="$BUILD/gen"
CLASSES="$BUILD/classes"
DEX="$BUILD/dex"
APK="$ROOT/dscreen.apk"
KEYSTORE="$ROOT/debug.keystore"
KEY_ALIAS="androiddebugkey"
KEY_PASS="android"
MIN_SDK=26
TARGET_SDK=34

# ---------------------------------------------------------------------------
# Clean (idempotent build)
# ---------------------------------------------------------------------------
rm -rf "$BUILD"
rm -f "$APK" "$APK.idsig"
mkdir -p "$GEN" "$CLASSES" "$DEX"

echo "== [1/6] aapt2 compile (res/) =="
"$AAPT2" compile --dir "$ROOT/res" -o "$BUILD/res.zip"

echo "== [2/6] aapt2 link (R.java + unsigned APK) =="
"$AAPT2" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$ROOT/AndroidManifest.xml" \
    --java "$GEN" \
    --min-sdk-version "$MIN_SDK" \
    --target-sdk-version "$TARGET_SDK" \
    "$BUILD/res.zip"

echo "== [3/6] javac (JAVA_HOME=$JAVA_HOME) =="
# Note: modern javac rejects -bootclasspath together with --release/target 17
# ("option --boot-class-path not allowed with target 17"), so android.jar is
# supplied via -classpath while --release 17 pins the language level. This is
# the supported equivalent of the old -bootclasspath android.jar invocation.
SOURCES=()
while IFS= read -r file; do
    SOURCES+=("$file")
done < <(find "$ROOT/src" "$GEN" -name '*.java' -print | sort)
if [ "${#SOURCES[@]}" -eq 0 ]; then
    echo "error: no Java sources found" >&2
    exit 1
fi
javac \
    --release 17 \
    -encoding UTF-8 \
    -Xlint:all,-options,-deprecation \
    -classpath "$ANDROID_JAR" \
    -d "$CLASSES" \
    "${SOURCES[@]}"

echo "== [4/6] d8 (--release --min-api $MIN_SDK) =="
CLASS_FILES=()
while IFS= read -r file; do
    CLASS_FILES+=("$file")
done < <(find "$CLASSES" -name '*.class' -print | sort)
if [ "${#CLASS_FILES[@]}" -eq 0 ]; then
    echo "error: no class files produced" >&2
    exit 1
fi
"$D8" \
    --release \
    --min-api "$MIN_SDK" \
    --lib "$ANDROID_JAR" \
    --output "$DEX" \
    "${CLASS_FILES[@]}"

echo "== [5/6] package, align, sign =="
cp "$BUILD/app-unsigned.apk" "$BUILD/app.apk"
# Store classes.dex uncompressed (as AGP does) so the loader can mmap it directly;
# zipalign below guarantees the required 4-byte alignment.
( cd "$DEX" && zip -q -X -0 "$BUILD/app.apk" classes.dex )
"$ZIPALIGN" -f 4 "$BUILD/app.apk" "$BUILD/app-aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    echo "-- generating debug keystore: $KEYSTORE"
    keytool -genkeypair \
        -keystore "$KEYSTORE" \
        -storepass "$KEY_PASS" \
        -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

"$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEY_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --v4-signing-enabled false \
    --out "$APK" \
    "$BUILD/app-aligned.apk"

echo "== [6/6] verify signature =="
"$APKSIGNER" verify --print-certs "$APK"

echo
echo "APK: $APK"
ls -l "$APK"
