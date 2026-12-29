#!/usr/bin/env bash
set -euo pipefail

# Builds tunnel-go into Android JNI shared libraries using standard Go `-buildmode=c-shared` + Android NDK.
# Zero experimental gomobile dependency; zero runtime binary downloads.
# Output:
#   ../app/src/main/jniLibs/arm64-v8a/libtsnet_tunnel.so
#   ../app/src/main/jniLibs/x86_64/libtsnet_tunnel.so

if ! command -v go >/dev/null 2>&1; then
  echo "Go (1.26+ recommended) is required on PATH." >&2
  exit 1
fi

NDK_HOME="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK_HOME" ]; then
  SDK_ROOT="${ANDROID_HOME:-$HOME/.android/sdk}"
  if [ -d "$SDK_ROOT/ndk" ]; then
    NDK_HOME="$(ls -1d "$SDK_ROOT"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
  fi
fi
if [ -z "$NDK_HOME" ] || [ ! -d "$NDK_HOME" ]; then
  echo "Android NDK not found. Install NDK r28+/r30 LTS or set ANDROID_NDK_HOME." >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$HOST_OS" in
  darwin*) HOST_TAG="darwin-x86_64" ;;
  linux*)  HOST_TAG="linux-x86_64" ;;
  *)       echo "Unsupported host OS: $HOST_OS" >&2; exit 1 ;;
esac

TOOLCHAIN_BIN="$NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
API_LEVEL=26

go mod tidy

build_abi() {
  local abi="$1"
  local goarch="$2"
  local clang_name="$3"
  local out_dir="../app/src/main/jniLibs/$abi"
  mkdir -p "$out_dir"
  local out_so="$out_dir/libtsnet_tunnel.so"

  echo "Building $abi -> $out_so"
  CGO_ENABLED=1 \
  GOOS=android \
  GOARCH="$goarch" \
  CC="$TOOLCHAIN_BIN/$clang_name" \
  CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
  go build -buildmode=c-shared -trimpath -ldflags="-s -w" -o "$out_so" .

  rm -f "$out_dir/libtsnet_tunnel.h"
}

build_abi "arm64-v8a" "arm64" "aarch64-linux-android${API_LEVEL}-clang"
build_abi "x86_64"    "amd64" "x86_64-linux-android${API_LEVEL}-clang"

echo "Built libtsnet_tunnel.so for arm64-v8a and x86_64 successfully."
