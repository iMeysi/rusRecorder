#!/usr/bin/env bash
set -euo pipefail

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  echo "ERROR: Please export ANDROID_NDK_HOME=/path/to/android-sdk/ndk/<version>"
  exit 1
fi

echo "==> [1/2] Building ultra-light Rust engine (arm64-v8a, API 28+)..."
(
  cd rust-core
  cargo ndk -t arm64-v8a --platform 28 -o ../android-app/app/src/main/jniLibs build --release
)

echo "==> Rust shared library size:"
ls -lh android-app/app/src/main/jniLibs/arm64-v8a/librust_screen_recorder.so

echo "==> [2/2] Building minimal Android Release APK..."
(
  cd android-app
  gradle assembleRelease
)

echo "==> Done! APK ready at:"
echo "    android-app/app/build/outputs/apk/release/app-release.apk"
