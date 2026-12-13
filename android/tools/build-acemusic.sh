#!/usr/bin/env bash
# Build ACE Music's two native programs for Android (arm64): acemusic-lm (the looped language
# model on llama.cpp) and acemusic-audio (the DiT and the audio decoder on ggml). They are PIE
# executables shipped as lib*.so so the package installer extracts them into the app's native
# library folder, from where the generation service starts them.
#
# Two CPU levels, chosen at run time from /proc/cpuinfo: armv8.2 with dotprod and fp16 (every
# phone with enough memory for this model), and the same with i8mm (faster int8 matmuls).
# Everything is linked statically (llama.cpp, ggml, libc++), so nothing clashes with the ggml
# libraries yue2.cpp brings.
#
# usage: build-acemusic.sh <ndk dir> <out dir>    (out dir gets arm64-v8a/lib*.so)
# The sources: the acemusic submodule plus patches/acemusic-android.patch, applied to a copy.
set -euo pipefail

NDK=${1:?ndk dir}
OUT=${2:?out dir}
HERE=$(cd "$(dirname "$0")/.." && pwd)            # android/
SRC=$HERE/app/src/main/cpp/acemusic
PATCH=$HERE/patches/acemusic-android.patch
WORK=$HERE/app/build/acemusic
API=34
LLAMA_REV=ed2153e708de813c35559102aed43b3085179c27
LLAMA_SHA=6f8b8d144bbbfca47c5c0e9b3b636d6b320f84b2978ba507dc275d155479ae06

SDK=$(cd "$NDK/../.." && pwd)
CMAKE_BIN=$(ls -d "$SDK"/cmake/*/bin 2>/dev/null | sort -V | tail -1)
CMAKE=${CMAKE_BIN:+$CMAKE_BIN/cmake}
CMAKE=${CMAKE:-cmake}
NINJA=${CMAKE_BIN:+$CMAKE_BIN/ninja}
STRIP=$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip | head -1)

[ -f "$SRC/src/cpp/CMakeLists.txt" ] || { echo "acemusic submodule missing: git submodule update --init" >&2; exit 1; }
mkdir -p "$WORK"

# The sources, patched, in the build folder (the submodule stays clean). Redone when the
# submodule commit or the patch changes.
stamp="$(git -C "$SRC" rev-parse HEAD) $(shasum -a 256 "$PATCH" | cut -d' ' -f1)"
if [ "$(cat "$WORK/src.stamp" 2>/dev/null)" != "$stamp" ]; then
    rm -rf "$WORK/src"
    mkdir -p "$WORK/src"
    git -C "$SRC" archive HEAD src/cpp | tar -x -C "$WORK/src"
    patch -s -p1 -d "$WORK/src" < "$PATCH"
    echo "$stamp" > "$WORK/src.stamp"
fi

# llama.cpp at ACE's pinned revision with ACE's llama.patch (the looped Qwen3.5 graph).
if [ "$(cat "$WORK/llama.stamp" 2>/dev/null)" != "$LLAMA_REV" ]; then
    rm -rf "$WORK/llama.cpp" "$WORK/llama.tar.gz"
    curl -sSL -o "$WORK/llama.tar.gz" "https://github.com/ggml-org/llama.cpp/archive/$LLAMA_REV.tar.gz"
    echo "$LLAMA_SHA  $WORK/llama.tar.gz" | shasum -a 256 -c - >/dev/null
    mkdir -p "$WORK/llama.cpp"
    tar -xzf "$WORK/llama.tar.gz" -C "$WORK/llama.cpp" --strip-components 1
    (cd "$WORK/llama.cpp" && GIT_CEILING_DIRECTORIES="$WORK" git apply "$WORK/src/src/cpp/llama.patch")
    rm "$WORK/llama.tar.gz"
    echo "$LLAMA_REV" > "$WORK/llama.stamp"
fi

mkdir -p "$OUT/arm64-v8a"
for variant in dotprod i8mm; do
    case $variant in
        dotprod) arch=armv8.2-a+dotprod+fp16 ;;
        i8mm) arch=armv8.2-a+dotprod+fp16+i8mm ;;
    esac
    build=$WORK/build-$variant
    "$CMAKE" -S "$WORK/src/src/cpp" -B "$build" -G Ninja ${NINJA:+-DCMAKE_MAKE_PROGRAM=$NINJA} \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API -DANDROID_STL=c++_static \
        -DCMAKE_BUILD_TYPE=Release -DLLAMA_DIR="$WORK/llama.cpp" \
        -DBUILD_SHARED_LIBS=OFF -DGGML_NATIVE=OFF -DGGML_CPU_ARM_ARCH=$arch \
        -DGGML_OPENMP=OFF -DGGML_METAL=OFF -DGGML_VULKAN=OFF -DGGML_BACKEND_DL=OFF \
        -DLLAMA_OPENSSL=OFF -DLLAMA_CURL=OFF \
        -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384 -Wl,--gc-sections" >/dev/null
    "$CMAKE" --build "$build" --target acemusic-lm acemusic-audio
    for tool in lm audio; do
        "$STRIP" -o "$OUT/arm64-v8a/libacemusic_${tool}_${variant}.so" "$build/acemusic-$tool"
    done
done
ls -la "$OUT/arm64-v8a"
