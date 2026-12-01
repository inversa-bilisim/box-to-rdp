#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Inversa
# Builds libboxtordp.so and collects all native libraries (stripped) into app/src/main/jniLibs/<abi>.
# Usage: native/build-jni.sh [abi]   (default: armeabi-v7a). Run native/build-native.sh first.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/env.sh"
ABI="${1:-armeabi-v7a}"
API=26

SDK="$ROOT/toolchain/android-sdk"
NDK="$(ls -d "$SDK"/ndk/* | sort -V | tail -1)"
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
PREFIX="$ROOT/native/prefix/$ABI"
BUILD="$ROOT/native/build/$ABI/jni"
OUT="$ROOT/app/src/main/jniLibs/$ABI"

# see build-native.sh: 16 KB page alignment is a 64-bit requirement, pointless on armeabi-v7a
case "$ABI" in
  armeabi-v7a) PAGE_LDFLAGS="" ;;
  *) PAGE_LDFLAGS="-Wl,-z,max-page-size=16384" ;;
esac

cmake -S "$ROOT/app/src/main/cpp" -B "$BUILD" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-$API \
  -DCMAKE_SHARED_LINKER_FLAGS="$PAGE_LDFLAGS" \
  -DCMAKE_BUILD_TYPE=Release -DNATIVE_PREFIX="$PREFIX" >/dev/null
cmake --build "$BUILD"

rm -rf "$OUT"
mkdir -p "$OUT"
for lib in libcrypto.so libssl.so libwinpr3.so libfreerdp3.so libfreerdp-client3.so; do
  cp "$PREFIX/lib/$lib" "$OUT/$lib"
done
cp "$BUILD/libboxtordp.so" "$OUT/"
"$STRIP" --strip-unneeded "$OUT"/*.so
ls -la "$OUT"
