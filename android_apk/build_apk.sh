#!/usr/bin/env bash
set -euo pipefail

# Auto-detect Android SDK across macOS / Linux / CI
if [ -n "${ANDROID_HOME:-}" ] && [ -d "${ANDROID_HOME}" ]; then
  SDK="$ANDROID_HOME"
elif [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -d "${ANDROID_SDK_ROOT}" ]; then
  SDK="$ANDROID_SDK_ROOT"
elif [ -d "$HOME/Library/Android/sdk" ]; then
  SDK="$HOME/Library/Android/sdk"
elif [ -d "$HOME/Android/Sdk" ]; then
  SDK="$HOME/Android/Sdk"
else
  echo "ERROR: Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 1
fi

BT="${ANDROID_BUILD_TOOLS:-$(ls -d "$SDK/build-tools/"* 2>/dev/null | sort -V | tail -n 1)}"
PLATFORM="${ANDROID_PLATFORM:-$(ls -d "$SDK/platforms/android-"* 2>/dev/null | sort -V | tail -n 1)/android.jar}"
if [ -z "$BT" ] || [ ! -x "$BT/aapt2" ] || [ ! -f "$PLATFORM" ]; then
  echo "ERROR: Android build-tools or android.jar missing under $SDK" >&2
  exit 1
fi

DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD="$DIR/build"

# Preflight check for offline ONNX models & ARM64 native libraries
if [ ! -f "$DIR/assets/models/speaker.onnx" ] || [ ! -f "$DIR/jniLibs/arm64-v8a/libonnxruntime.so" ]; then
  echo "ERROR: Offline ONNX models or arm64-v8a .so libs are missing!" >&2
  echo "Run:  bash $DIR/../scripts/download_models.sh" >&2
  exit 1
fi

echo "Using SDK: $SDK"
echo "Using build-tools: $(basename "$BT") | platform: $(basename "$(dirname "$PLATFORM")")"

rm -rf "$BUILD"
mkdir -p "$BUILD/obj" "$BUILD/dex" "$BUILD/stage/lib/arm64-v8a"

# 0. Auto-sync static/ -> assets/static/ so frontend & art edits are never missed
if [ -d "$DIR/../static" ]; then
  mkdir -p "$DIR/assets/static"
  rsync -a --delete --exclude '.DS_Store' --exclude '*.webm' "$DIR/../static/" "$DIR/assets/static/"
fi

# 1. Compile resources & link assets into base APK
# Store large binary assets uncompressed for fast install & AssetFileDescriptor streaming
"$BT/aapt2" compile --dir "$DIR/res" -o "$BUILD/res.zip"
"$BT/aapt2" link \
  --manifest "$DIR/AndroidManifest.xml" \
  -I "$PLATFORM" \
  -A "$DIR/assets" \
  -0 onnx -0 webm -0 mp3 -0 wav -0 jpg -0 jpeg -0 png -0 webp -0 wasm -0 task -0 ort -0 mp4 \
  -o "$BUILD/unaligned.apk" \
  "$BUILD/res.zip"

# 2. Compile all Java sources
javac --release 11 \
  -classpath "$PLATFORM" \
  -d "$BUILD/obj" \
  "$DIR/src/com/xiaoyu/catgirldesk/"*.java

# 3. Convert class files to DEX
"$BT/d8" --lib "$PLATFORM" --output "$BUILD/dex" \
  $(find "$BUILD/obj" -name '*.class')

# 4. Pack classes.dex & native arm64-v8a libraries into APK
(cd "$BUILD/dex" && zip -q "$BUILD/unaligned.apk" classes.dex)
cp "$DIR/jniLibs/arm64-v8a/"*.so "$BUILD/stage/lib/arm64-v8a/"
# Store .so uncompressed (required for modern Android zipalign -p 4KB page alignment)
(cd "$BUILD/stage" && zip -q -0 -r "$BUILD/unaligned.apk" lib)

# 5. Align APK (-p ensures 4KB page alignment for shared libraries)
"$BT/zipalign" -f -p 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

# 6. Sign APK
KS="$DIR/debug.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -storepass android -alias androiddebugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=CatgirlDesk,O=Local,C=CN" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$DIR/CatgirlDesk-standalone.apk" "$BUILD/aligned.apk"

cp "$DIR/CatgirlDesk-standalone.apk" "$DIR/CatgirlDesk.apk"
ls -lh "$DIR/CatgirlDesk-standalone.apk"
echo "=== STANDALONE APK BUILT SUCCESSFULLY ==="
