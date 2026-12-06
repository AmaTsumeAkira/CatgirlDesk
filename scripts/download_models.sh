#!/usr/bin/env bash
set -euo pipefail

# One-click download & extract offline ONNX models + arm64-v8a .so libs from GitHub Release
REPO="${CATGIRL_REPO:-AmaTsumeAkira/CatgirlDesk}"
TAG="${CATGIRL_RELEASE_TAG:-v2.0}"
ASSET="models-and-jnilibs.tar.gz"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP_TAR="$ROOT/$ASSET"

echo "Downloading $ASSET from $REPO ($TAG)..."
if command -v gh >/dev/null 2>&1; then
  gh release download "$TAG" -R "$REPO" -p "$ASSET" -O "$TMP_TAR" --clobber
else
  URL="https://github.com/$REPO/releases/download/$TAG/$ASSET"
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    curl -fL -H "Authorization: Bearer $GITHUB_TOKEN" "$URL" -o "$TMP_TAR"
  else
    curl -fL "$URL" -o "$TMP_TAR"
  fi
fi

echo "Extracting into $ROOT/android_apk/..."
tar -xzf "$TMP_TAR" -C "$ROOT/android_apk"
rm -f "$TMP_TAR"

ls -lh "$ROOT/android_apk/assets/models/" "$ROOT/android_apk/jniLibs/arm64-v8a/"
echo "=== Models & ARM64 native libraries ready! Now run: cd android_apk && bash build_apk.sh ==="
