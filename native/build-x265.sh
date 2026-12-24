#!/usr/bin/env bash
# Builds the x265 encoder (GPL) as a static library for Android.
# Usage: native/build-x265.sh   (finds the SDK in ANDROID_SDK or ANDROID_HOME)
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_SDK:-${ANDROID_HOME:-/c/Users/ASUS/Android/sdk}}"
[ -f "$SDK/cmake/3.31.6/bin/ninja.exe" ] && EXE=.exe || EXE=
NDK="$SDK/ndk/29.0.14206865"
CMAKE="$SDK/cmake/3.31.6/bin/cmake$EXE"
TAG=4.2
[ -d x265 ] || git clone --depth 1 --branch $TAG https://bitbucket.org/multicoreware/x265_git.git x265
# x265 compiles its hand-written routines without saying what for; tell the compiler it is a phone.
sed -i "s/set(ARM_ARGS -O3)$/set(ARM_ARGS -O3 --target=aarch64-linux-android30)/" x265/source/CMakeLists.txt
for ABI in arm64-v8a x86_64; do
  # Hand-written speed-ups: on for phones; off for the PC's virtual phone (would need an extra assembler).
  ASM=ON; [ $ABI = x86_64 ] && ASM=OFF
  build() { # folder, extra settings
    "$CMAKE" -G Ninja -S x265/source -B "$1" \
      -DCMAKE_MAKE_PROGRAM="$SDK/cmake/3.31.6/bin/ninja$EXE" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-30 -DCMAKE_BUILD_TYPE=Release \
      -DENABLE_SHARED=OFF -DENABLE_CLI=OFF -DENABLE_PIC=ON -DENABLE_ASSEMBLY=$ASM -DENABLE_LIBNUMA=OFF "${@:2}"
    "$CMAKE" --build "$1"
  }
  mkdir -p out/$ABI
  # 10-bit (for HDR) under its own names, then the normal 8-bit one that knows about it.
  build build/$ABI-10 -DHIGH_BIT_DEPTH=ON -DEXPORT_C_API=OFF
  cp build/$ABI-10/libx265.a out/$ABI/libx265_main10.a
  # x265 only listens to LINKED_10BIT when an extra library is named.
  build build/$ABI -DEXTRA_LIB=x265_main10.a -DLINKED_10BIT=ON
  cp build/$ABI/libx265.a out/$ABI/
done
mkdir -p out/include && cp x265/source/x265.h build/arm64-v8a/x265_config.h out/include/
