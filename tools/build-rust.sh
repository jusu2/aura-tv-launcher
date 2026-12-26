#!/usr/bin/env bash
# Reproducible dual-ABI (armeabi-v7a + arm64-v8a) release build for rust/aura-engine.
# Requires Rust targets `armv7-linux-androideabi` + `aarch64-linux-android` and ANDROID_NDK_HOME.
# Outputs stripped libaura_engine.so directly into app/src/main/jniLibs/<abi>/.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
CRATE_DIR="$ROOT_DIR/rust/aura-engine"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  echo "ERROR: Set ANDROID_NDK_HOME (e.g. NDK r27c) before running this script." >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_ARCH="$(uname -m)"
case "$HOST_OS" in
  darwin) PREBUILT="darwin-x86_64" ;;
  linux)  PREBUILT="linux-x86_64" ;;
  *) echo "Unsupported host OS: $HOST_OS" >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$PREBUILT/bin"
[[ -d "$TOOLCHAIN" ]] || { echo "Toolchain not found: $TOOLCHAIN" >&2; exit 1; }

cd "$CRATE_DIR"
cargo test

export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$TOOLCHAIN/armv7a-linux-androideabi24-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android24-clang"

# Android minSdk 26 (8.0+) guarantees ARMv7 NEON; enable +neon so LLVM auto-vectorizes pixel/color kernels on 32-bit TVs.
RUSTFLAGS="-C target-feature=+neon" \
AURA_NDK_CC="$TOOLCHAIN/armv7a-linux-androideabi24-clang" \
AURA_NDK_AR="$TOOLCHAIN/llvm-ar" \
  cargo build --release --target armv7-linux-androideabi

AURA_NDK_CC="$TOOLCHAIN/aarch64-linux-android24-clang" \
AURA_NDK_AR="$TOOLCHAIN/llvm-ar" \
  cargo build --release --target aarch64-linux-android

mkdir -p "$OUT_DIR/armeabi-v7a" "$OUT_DIR/arm64-v8a"
cp -f target/armv7-linux-androideabi/release/libaura_engine.so "$OUT_DIR/armeabi-v7a/libaura_engine.so"
cp -f target/aarch64-linux-android/release/libaura_engine.so "$OUT_DIR/arm64-v8a/libaura_engine.so"

ls -lh "$OUT_DIR/armeabi-v7a/libaura_engine.so" "$OUT_DIR/arm64-v8a/libaura_engine.so"
