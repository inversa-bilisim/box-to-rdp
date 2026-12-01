# SPDX-License-Identifier: GPL-3.0-or-later
# Source this before building:  . ./env.sh
# Everything the build needs lives under toolchain/, nothing has to be installed in the container.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export JAVA_HOME="$ROOT/toolchain/jdk"
export ANDROID_SDK_ROOT="$ROOT/toolchain/android-sdk"
export GRADLE_USER_HOME="$ROOT/toolchain/gradle-home"
CMAKE_DIR="$(ls -d "$ANDROID_SDK_ROOT"/cmake/*/bin 2>/dev/null | sort -V | tail -1)"
export PATH="$JAVA_HOME/bin:${CMAKE_DIR:+$CMAKE_DIR:}$PATH"
