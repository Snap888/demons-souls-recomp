#!/bin/bash
# Builds SDL2 2.30.12 and glslang 15.4.0 for arm64-v8a (Android API 29) into one prefix, for
# android/build_so.sh. glslang without SPIRV-Tools (ENABLE_OPT=OFF): the Vulkan backend's shaders do not
# need its optimizer (rsx_shader_spirv.cpp). Sources are downloaded into deps/android/src (beside the SDK:
# android/env.sh), which setup/cleanup.py --android deletes once the prefix is built. Runs on Linux, macOS and
# Windows (Git Bash): android/env.sh.
#
#   android/build_deps.sh
#
# Environment: android/env.sh (ANDROID_HOME, ANDROID_NDK, DES_ANDROID_PREFIX, DES_ANDROID_SRC).
set -eo pipefail
here=$(cd "$(dirname "$0")" && pwd)
# In Termux on an Android device the compiler is Termux's own clang: no NDK and none of env.sh.
ON_DEVICE=; [ "$(uname -o 2>/dev/null)" = Android ] && ON_DEVICE=1
if [ -n "$ON_DEVICE" ]; then
  root=$(cd "$here/.." && pwd)
  SRC=${DES_ANDROID_SRC:-$root/deps/android/src}
  OUT=${DES_ANDROID_PREFIX:-$root/deps/android/prefix-arm64}
else
  . "$here/env.sh"
  SRC=$SRC_DIR
  OUT=$PREFIX
fi
SDL_V=2.30.12
GLSLANG_V=15.4.0
[ -n "$ON_DEVICE" ] || [ -f "$NDK/build/cmake/android.toolchain.cmake" ] || { echo "ERROR: no NDK at '$NDK' (ANDROID_NDK)" >&2; exit 1; }
mkdir -p "$SRC"
cd "$SRC"
# fetch <folder> <url>: <folder>.tar.gz downloaded (or already there) and unpacked. Each step is complete or not
# there at all, so a run that was stopped goes on cleanly.
fetch() {
  [ -f "$1/.unpacked" ] && return 0
  [ ! -f "$1.tar.gz" ] && [ -f "$1/CMakeLists.txt" ] && return 0   # unpacked by an earlier version of this script
  [ -f "$1.tar.gz" ] || { curl -fsSL --retry 3 -o "$1.tar.gz.part" "$2" && mv "$1.tar.gz.part" "$1.tar.gz"; }
  rm -rf "$1"
  tar -xzf "$1.tar.gz" || { rm -f "$1.tar.gz"; echo "ERROR: $1.tar.gz was damaged; run this again" >&2; return 1; }
  : > "$1/.unpacked"
}
fetch SDL2-$SDL_V https://github.com/libsdl-org/SDL/releases/download/release-$SDL_V/SDL2-$SDL_V.tar.gz
# DES_SDL_ONLY=1: only SDL2 (the shell APK holds no glslang; the release workflow)
[ -n "${DES_SDL_ONLY:-}" ] || fetch glslang-$GLSLANG_V https://github.com/KhronosGroup/glslang/archive/refs/tags/$GLSLANG_V.tar.gz
X=(-G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$OUT")
SDL_X=()
if [ -n "$ON_DEVICE" ]; then
  flags=--target=aarch64-linux-android29
  X+=(-DANDROID_NDK="$here/termux-ndk")   # the one NDK file SDL2 wants: android/termux-ndk
  # This libSDL2 is only linked against: at run time the APK's own is used. So libmain.so must ask for
  # "libSDL2.so" (Termux's cmake would give it a versioned soname), and SDL's OpenGL ES renderer is not needed.
  SDL_X=(-DSDL_OPENGLES=OFF -DCMAKE_PLATFORM_NO_VERSIONED_SONAME=ON)
  X+=(-DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++ -DCMAKE_C_FLAGS=$flags -DCMAKE_CXX_FLAGS=$flags)
else
  X+=(-DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=29)
fi
cmake -S SDL2-$SDL_V -B build-sdl "${X[@]}" -DSDL_SHARED=ON -DSDL_STATIC=OFF -DSDL_TEST=OFF ${SDL_X[@]+"${SDL_X[@]}"}
ninja -C build-sdl install

# Build the rootless AdrenoTools loader and its linker hooks for Android APKs.
# Termux-on-device builds have no NDK sysroot; they retain the system Vulkan driver.
if [ -z "$ON_DEVICE" ]; then
  ADRENO_SRC="$SRC/libadrenotools"
  if [ ! -f "$ADRENO_SRC/CMakeLists.txt" ]; then
    git clone --depth 1 --recurse-submodules https://github.com/bylaws/libadrenotools.git "$ADRENO_SRC"
  else
    git -C "$ADRENO_SRC" submodule update --init --depth 1
  fi
  cmake -S "$ADRENO_SRC" -B build-adrenotools "${X[@]}" -DBUILD_SHARED_LIBS=ON -DGEN_INSTALL_TARGET=ON -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
  ninja -C build-adrenotools install
fi
[ -z "${DES_SDL_ONLY:-}" ] || { echo "SDL2 + AdrenoTools (when NDK-built) for arm64-v8a in $OUT"; exit 0; }
cmake -S glslang-$GLSLANG_V -B build-glslang "${X[@]}" -DENABLE_OPT=OFF -DGLSLANG_TESTS=OFF \
      -DENABLE_GLSLANG_BINARIES=OFF -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON
ninja -C build-glslang install
echo "SDL2 $SDL_V + glslang $GLSLANG_V for arm64-v8a in $OUT"
# The Java side of SDL (org.libsdl.app) in android/app/src/main/java is SDL2-$SDL_V/android-project's, unchanged.
