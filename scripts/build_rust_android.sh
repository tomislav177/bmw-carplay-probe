#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUST_DIR="$ROOT_DIR/rust/spotify-connect-jni"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
TARGET="aarch64-linux-android"
API_LEVEL="31"

# Locate Android NDK (prefer explicit env, then newest installed under ANDROID_HOME/ndk)
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_DIR" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    NDK_DIR="$(ls -1d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$NDK_DIR" ] && [ -d "/opt/android-sdk/ndk" ]; then
    NDK_DIR="$(ls -1d /opt/android-sdk/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi

if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or install ndk;28.2.13676358 via sdkmanager." >&2
    exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$HOST_OS" in
    linux) HOST_TAG="linux-x86_64" ;;
    darwin) HOST_TAG="darwin-x86_64" ;;
    *) echo "Unsupported host OS: $HOST_OS" >&2; exit 1 ;;
esac

TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG"
CC_BIN="$TOOLCHAIN/bin/${TARGET}${API_LEVEL}-clang"
AR_BIN="$TOOLCHAIN/bin/llvm-ar"

if [ ! -x "$CC_BIN" ]; then
    echo "ERROR: Expected NDK clang not found at $CC_BIN" >&2
    exit 1
fi

echo "==> Building libbmw_spotify_connect.so for $TARGET (API $API_LEVEL, 16 KB page alignment)"
echo "    NDK: $NDK_DIR"

export CC_aarch64_linux_android="$CC_BIN"
export AR_aarch64_linux_android="$AR_BIN"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_BIN"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR_BIN"
# Explicit 16 KB ELF page alignment required for Android 15–17 (Galaxy S25 Snapdragon 8 Elite)
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

cargo build --manifest-path "$RUST_DIR/Cargo.toml" --target "$TARGET" --release

mkdir -p "$OUT_DIR"
cp "$RUST_DIR/target/$TARGET/release/libbmw_spotify_connect.so" "$OUT_DIR/libbmw_spotify_connect.so"
ls -lh "$OUT_DIR/libbmw_spotify_connect.so"
