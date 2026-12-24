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
  "$CMAKE" -G Ninja -S x265/source -B build/$ABI \
    -DCMAKE_MAKE_PROGRAM="$SDK/cmake/3.31.6/bin/ninja$EXE" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-30 -DCMAKE_BUILD_TYPE=Release \
    -DENABLE_SHARED=OFF -DENABLE_CLI=OFF -DENABLE_PIC=ON -DENABLE_ASSEMBLY=$ASM -DENABLE_LIBNUMA=OFF
  "$CMAKE" --build build/$ABI
  mkdir -p out/$ABI && cp build/$ABI/libx265.a out/$ABI/
done
mkdir -p out/include && cp x265/source/x265.h build/arm64-v8a/x265_config.h out/include/
