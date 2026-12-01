#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Inversa
# Recreates toolchain/ and third_party/ on a fresh machine (about 5 GB, needs curl, unzip, git, perl, make).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
TC="$ROOT/toolchain"
mkdir -p "$TC" "$ROOT/third_party"

if [ ! -x "$TC/jdk/bin/java" ]; then
  curl -sSL -o "$TC/jdk.tar.gz" "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse"
  mkdir -p "$TC/jdk" && tar -xzf "$TC/jdk.tar.gz" -C "$TC/jdk" --strip-components=1 && rm "$TC/jdk.tar.gz"
fi
export JAVA_HOME="$TC/jdk"

if [ ! -x "$TC/android-sdk/cmdline-tools/latest/bin/sdkmanager" ]; then
  curl -sSL -o "$TC/cmdtools.zip" https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip
  mkdir -p "$TC/android-sdk/cmdline-tools" && unzip -q "$TC/cmdtools.zip" -d "$TC/android-sdk/cmdline-tools"
  mv "$TC/android-sdk/cmdline-tools/cmdline-tools" "$TC/android-sdk/cmdline-tools/latest" && rm "$TC/cmdtools.zip"
fi
yes | "$TC/android-sdk/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null 2>&1 || true
"$TC/android-sdk/cmdline-tools/latest/bin/sdkmanager" \
  "platforms;android-36" "build-tools;36.0.0" "ndk;27.2.12479018" "cmake;3.31.6" >/dev/null

if [ ! -d "$ROOT/third_party/FreeRDP" ]; then
  git clone --depth 1 --branch 3.31.1 https://github.com/FreeRDP/FreeRDP.git "$ROOT/third_party/FreeRDP"
fi

echo "sdk.dir=$TC/android-sdk" > "$ROOT/local.properties"
echo "done. Next: . ./env.sh && native/build-native.sh && native/build-jni.sh && ./gradlew --no-daemon :app:assembleDebug"
