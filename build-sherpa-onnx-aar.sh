#!/usr/bin/env bash
set -euo pipefail

# Build sherpa-onnx AAR from source for arm64-v8a
#
# Usage:
#   ./build-sherpa-onnx-aar.sh                    # clones sherpa-onnx
#   ./build-sherpa-onnx-aar.sh /path/to/sherpa-onnx  # uses existing checkout

SHERPA_ONNX_VERSION="2.0.4"
# sherpa-onnx 2.0.4 defaults to ONNX Runtime 1.28.2. With the Parakeet int8
# model, 1.28.2 decoded about 65% slower than 1.23.2 (x86_64 host benchmark,
# identical transcripts). Stay on 1.17.1, the runtime the app shipped with
# sherpa-onnx 1.12.23.
ONNXRUNTIME_VERSION="1.17.1"
REPO_ROOT="$(cd "$(dirname "$0")" && pwd)"
AAR_OUTPUT="${REPO_ROOT}/app/libs/sherpa-onnx-${SHERPA_ONNX_VERSION}.aar"

# Determine sherpa-onnx source directory
if [ -n "${1:-}" ]; then
    SHERPA_DIR="$(cd "$1" && pwd)"
    echo "Using existing sherpa-onnx at: $SHERPA_DIR"
else
    SHERPA_DIR="${REPO_ROOT}/sherpa-onnx-src"
    if [ ! -d "$SHERPA_DIR" ]; then
        echo "Cloning sherpa-onnx v${SHERPA_ONNX_VERSION}..."
        git clone --depth 1 --branch "v${SHERPA_ONNX_VERSION}" \
            https://github.com/k2-fsa/sherpa-onnx.git "$SHERPA_DIR"
    else
        CACHED_VERSION=$(git -C "$SHERPA_DIR" describe --tags --exact-match 2>/dev/null || echo unknown)
        if [ "$CACHED_VERSION" != "v${SHERPA_ONNX_VERSION}" ]; then
            echo "ERROR: $SHERPA_DIR is at ${CACHED_VERSION}, expected v${SHERPA_ONNX_VERSION}."
            echo "Remove it (rm -rf \"$SHERPA_DIR\") and run this script again."
            exit 1
        fi
        echo "Using cached sherpa-onnx v${SHERPA_ONNX_VERSION} at: $SHERPA_DIR"
    fi
fi

# Find Android NDK
if [ -z "${ANDROID_NDK:-}" ]; then
    # Try standard SDK location
    SDK_DIR="${ANDROID_HOME:-${HOME}/Android/Sdk}"
    NDK_DIR=$(find "${SDK_DIR}/ndk" -maxdepth 1 -name '27.*' -type d 2>/dev/null | sort -V | tail -1)
    if [ -z "$NDK_DIR" ]; then
        NDK_DIR=$(find "${SDK_DIR}/ndk" -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1)
    fi
    if [ -z "$NDK_DIR" ] || [ "$NDK_DIR" = "${SDK_DIR}/ndk" ]; then
        echo "ERROR: Android NDK not found. Set ANDROID_NDK or install via sdkmanager."
        exit 1
    fi
    export ANDROID_NDK="$NDK_DIR"
fi
echo "Using NDK: $ANDROID_NDK"

# Step 1: Build native libraries
echo "Building native libraries for arm64-v8a..."
cd "$SHERPA_DIR"
export SHERPA_ONNX_ENABLE_TTS=OFF
export SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF
export SHERPA_ONNX_ONNXRUNTIME_VERSION="$ONNXRUNTIME_VERSION"

# Reproducible build: F-Droid rebuilds the release APK and compares it with the
# GitHub one, so the native libs must not depend on the build machine.
# - file-prefix-map strips absolute paths (__FILE__ in log messages, debug info)
# - build-id=none drops the build ID, which hashes in those paths
# The NDK (legacy) toolchain file ignores CFLAGS/LDFLAGS from the environment
# and sherpa's script has no hook for extra cmake args, so patch its cmake call.
# fdroid build sets this to the commit date, CI leaves it unset: pin it
export SOURCE_DATE_EPOCH=0
export REPRO_CFLAGS="-ffile-prefix-map=${SHERPA_DIR}=. -ffile-prefix-map=${ANDROID_NDK}=/ndk"
export REPRO_LDFLAGS="-Wl,--build-id=none"
CMAKE_LINE='cmake -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \'
if ! grep -q 'REPRO_CFLAGS' build-android-arm64-v8a.sh; then
    if ! grep -qF "$CMAKE_LINE" build-android-arm64-v8a.sh; then
        echo "ERROR: cmake call in build-android-arm64-v8a.sh changed; update the reproducibility patch."
        exit 1
    fi
    sed -i 's|^cmake -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \\$|&\n    -DCMAKE_C_FLAGS="$REPRO_CFLAGS" -DCMAKE_CXX_FLAGS="$REPRO_CFLAGS" -DCMAKE_SHARED_LINKER_FLAGS="$REPRO_LDFLAGS" \\|' \
        build-android-arm64-v8a.sh
fi
grep -q 'REPRO_CFLAGS' build-android-arm64-v8a.sh || { echo "ERROR: reproducibility patch failed"; exit 1; }
# Flags only apply on first configure: always start from a clean build dir
rm -rf build-android-arm64-v8a
./build-android-arm64-v8a.sh

# Step 2: Copy .so files into AAR module
JNILIBS_DIR="android/SherpaOnnxAar/sherpa_onnx/src/main/jniLibs/arm64-v8a"
mkdir -p "$JNILIBS_DIR"
cp build-android-arm64-v8a/install/lib/lib*.so "$JNILIBS_DIR/"
echo "Copied .so files to $JNILIBS_DIR:"
ls -la "$JNILIBS_DIR/"

# Step 3: Assemble AAR
echo "Assembling AAR..."
cd android/SherpaOnnxAar
# F-Droid sets GRADLE=gradle (its build server doesn't run gradle wrappers)
if [ -n "${GRADLE:-}" ]; then
    $GRADLE :sherpa_onnx:assembleRelease
else
    chmod +x gradlew
    ./gradlew :sherpa_onnx:assembleRelease
fi

# Step 4: Copy AAR to output location
mkdir -p "$(dirname "$AAR_OUTPUT")"
cp "${SHERPA_DIR}/android/SherpaOnnxAar/sherpa_onnx/build/outputs/aar/sherpa_onnx-release.aar" \
   "$AAR_OUTPUT"
echo "AAR built successfully: $AAR_OUTPUT"
ls -la "$AAR_OUTPUT"
