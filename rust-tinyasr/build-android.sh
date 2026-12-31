#!/usr/bin/env bash
# Cross-compiles libtinyasr_jni.so for Android (arm64-v8a NEON, armeabi-v7a, x86_64)
# using the Android NDK LLVM linker directly (no extra cargo-ndk binary required).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${REPO_ROOT}/app/src/main/jniLibs"

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_SDK_ROOT}/ndk/27.2.12479018}"
LLVM_BIN="${NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin"

if [[ ! -d "${LLVM_BIN}" ]]; then
  echo "ERROR: Android NDK LLVM toolchain not found at ${LLVM_BIN}" >&2
  exit 1
fi

export PATH="$HOME/.cargo/bin:${PATH}"

build_abi() {
  local RUST_TARGET="$1"
  local ABI_DIR="$2"
  local LINKER_BIN="$3"
  local EXTRA_RUSTFLAGS="$4"

  local TARGET_UPPER
  TARGET_UPPER="$(echo "${RUST_TARGET}" | tr '[:lower:]-' '[:upper:]_')"

  echo "=== Building libtinyasr_jni.so for ${ABI_DIR} (${RUST_TARGET}) ==="
  env \
    "CARGO_TARGET_${TARGET_UPPER}_LINKER=${LLVM_BIN}/${LINKER_BIN}" \
    "CARGO_TARGET_${TARGET_UPPER}_AR=${LLVM_BIN}/llvm-ar" \
    "RUSTFLAGS=${EXTRA_RUSTFLAGS}" \
    cargo build --release \
      --manifest-path "${SCRIPT_DIR}/Cargo.toml" \
      --target "${RUST_TARGET}"

  mkdir -p "${OUT_DIR}/${ABI_DIR}"
  cp "${SCRIPT_DIR}/target/${RUST_TARGET}/release/libtinyasr_jni.so" \
     "${OUT_DIR}/${ABI_DIR}/libtinyasr_jni.so"
}

build_abi "aarch64-linux-android"    "arm64-v8a"   "aarch64-linux-android24-clang"   "-C target-feature=+neon"
build_abi "armv7-linux-androideabi"  "armeabi-v7a" "armv7a-linux-androideabi24-clang"  "-C target-feature=+neon"
build_abi "x86_64-linux-android"     "x86_64"      "x86_64-linux-android24-clang"    ""

echo "=== Built JNI libraries ==="
ls -lh "${OUT_DIR}"/*/libtinyasr_jni.so
