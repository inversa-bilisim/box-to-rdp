#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Inversa
# Builds OpenSSL + FreeRDP for Android into native/prefix/<abi>.
# Usage: native/build-native.sh [abi]   (default: armeabi-v7a)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/env.sh"
ABI="${1:-armeabi-v7a}"
API=26
JOBS="$(nproc)"

SDK="$ROOT/toolchain/android-sdk"
NDK="$(ls -d "$SDK"/ndk/* | sort -V | tail -1)"
TOOLBIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
FREERDP_SRC="$ROOT/third_party/FreeRDP"
PREFIX="$ROOT/native/prefix/$ABI"
BUILD="$ROOT/native/build/$ABI"

OPENSSL_VERSION="$(sed -n 's/^set(OPENSSL_VERSION "\(.*\)")/\1/p' "$FREERDP_SRC/cmake/DepVersions.cmake")"
OPENSSL_SHA256="$(sed -n 's/^set(OPENSSL_HASH "SHA256=\(.*\)")/\1/p' "$FREERDP_SRC/cmake/DepVersions.cmake")"

# 16 KB memory pages only exist on 64-bit devices, and Play requires support for them from
# API 35 on. NDK r27 does not align to 16 KB by default, so ask the linker for it explicitly.
# Setting it on armeabi-v7a would only pad the 32-bit libraries for nothing.
case "$ABI" in
  armeabi-v7a) OSSL_ARCH=android-arm; PAGE_LDFLAGS="" ;;
  arm64-v8a) OSSL_ARCH=android-arm64; PAGE_LDFLAGS="-Wl,-z,max-page-size=16384" ;;
  x86_64) OSSL_ARCH=android-x86_64; PAGE_LDFLAGS="-Wl,-z,max-page-size=16384" ;;
  *) echo "unsupported abi $ABI" >&2; exit 1 ;;
esac

mkdir -p "$PREFIX" "$BUILD"

# ---------------------------------------------------------------- OpenSSL
if [ ! -f "$PREFIX/lib/libssl.so" ]; then
  echo "== OpenSSL $OPENSSL_VERSION ($OSSL_ARCH)"
  TARBALL="$ROOT/native/build/$OPENSSL_VERSION.tar.gz"
  if [ ! -f "$TARBALL" ]; then
    curl -sSL -o "$TARBALL" \
      "https://github.com/openssl/openssl/releases/download/$OPENSSL_VERSION/$OPENSSL_VERSION.tar.gz"
  fi
  echo "$OPENSSL_SHA256  $TARBALL" | sha256sum -c -
  rm -rf "$BUILD/openssl"
  mkdir -p "$BUILD/openssl"
  tar -xzf "$TARBALL" -C "$BUILD/openssl" --strip-components=1
  (
    cd "$BUILD/openssl"
    export PATH="$TOOLBIN:$PATH" ANDROID_NDK="$NDK" ANDROID_NDK_ROOT="$NDK" ANDROID_NDK_HOME="$NDK" CC=clang
    perl ./Configure "$OSSL_ARCH" shared no-tests no-apps no-docs \
      -U__ANDROID_API__ -D__ANDROID_API__=$API ${PAGE_LDFLAGS:+$PAGE_LDFLAGS} \
      --prefix="$PREFIX" --libdir=lib >/dev/null
    make -j"$JOBS" SHLIB_EXT=.so build_libs >/dev/null
    make SHLIB_EXT=.so install_sw >/dev/null
  )
  rm -rf "$BUILD/openssl"
fi

# ---------------------------------------------------------------- FreeRDP
echo "== FreeRDP ($ABI)"
cp "$ROOT/native/patches/h264_mediacodec.c" "$FREERDP_SRC/libfreerdp/codec/h264_mediacodec.c"
cp "$ROOT/native/patches/h264_sps.h" "$FREERDP_SRC/libfreerdp/codec/h264_sps.h"

cmake -S "$FREERDP_SRC" -B "$BUILD/freerdp" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-$API -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_SHARED_LINKER_FLAGS="$PAGE_LDFLAGS" \
  -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_INSTALL_LIBDIR=lib \
  -DCMAKE_PREFIX_PATH="$PREFIX" -DCMAKE_FIND_ROOT_PATH="$PREFIX" \
  -DOPENSSL_ROOT_DIR="$PREFIX" \
  -DBUILD_SHARED_LIBS=ON \
  -DWITHOUT_WINPR_3x_DEPRECATED=ON -DWITHOUT_FREERDP_3x_DEPRECATED=ON \
  -DWITH_CLIENT_SDL=OFF -DWITH_SAMPLE=OFF -DWITH_SERVER=OFF -DWITH_MANPAGES=OFF \
  -DWITH_SYSTEMD=OFF -DWITH_CLIENT=ON -DWITH_CLIENT_COMMON=ON \
  -DWITH_INTERNAL_RC4=ON -DWITH_INTERNAL_MD4=ON -DWITH_INTERNAL_MD5=ON \
  -DWITH_OPENSSL=ON \
  -DWITH_MEDIACODEC=ON -DWITH_FFMPEG=OFF -DWITH_SWSCALE=OFF -DWITH_OPENH264=OFF \
  -DWITH_VAAPI_H264_ENCODING=OFF -DWITH_DSP_FFMPEG=OFF -DWITH_VIDEO_FFMPEG=OFF \
  -DWINPR_UTILS_IMAGE_PNG=OFF -DWINPR_UTILS_IMAGE_WEBP=OFF -DWINPR_UTILS_IMAGE_JPEG=OFF \
  -DWITH_OPUS=OFF -DWITH_CJSON_REQUIRED=OFF -DWITH_JSON_DISABLED=ON -DWITH_AAD=OFF \
  -DWITH_URIPARSER=OFF -DWITH_FUSE=OFF -DWITH_KRB5=OFF -DWITH_PCSC=OFF -DWITH_PKCS11=OFF \
  -DCHANNEL_PRINTER_CLIENT=OFF -DCHANNEL_RDPECAM_CLIENT=OFF -DCHANNEL_URBDRC=OFF \
  -DWITH_NEON=ON -DWITH_VERBOSE_WINPR_ASSERT=OFF -DBUILD_TESTING=OFF

cmake --build "$BUILD/freerdp" -j"$JOBS"
cmake --install "$BUILD/freerdp" >/dev/null

echo "== done: $PREFIX"
ls -la "$PREFIX/lib"/*.so
