#!/usr/bin/env bash
set -euo pipefail

# Builds xjasonlyu/tun2socks for both arm64-v8a and armeabi-v7a as app/libs/tun2socks.aar
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NATIVE_DIR="$ROOT_DIR/native/tun2socks"
OUT_AAR="$ROOT_DIR/app/libs/tun2socks.aar"

export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/28.2.13676358}"
export PATH="$PATH:$(go env GOPATH)/bin"

if [ ! -d "$NATIVE_DIR" ]; then
  mkdir -p "$(dirname "$NATIVE_DIR")"
  git clone --depth 1 https://github.com/xjasonlyu/tun2socks.git "$NATIVE_DIR"
fi

mkdir -p "$(dirname "$OUT_AAR")"
cd "$NATIVE_DIR"
gomobile init
gomobile bind -target=android/arm64,android/arm -androidapi 29 -o "$OUT_AAR" ./duallink_bridge
echo "Built $OUT_AAR (arm64-v8a + armeabi-v7a)"
