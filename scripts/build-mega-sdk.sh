#!/usr/bin/env bash
#
# Builds the official MEGA C++ SDK (BSD-2-Clause) for the Android ABIs this app ships, and lays out
# what the app needs: libmega.so per ABI and the SWIG-generated Java classes.
#
# The pinning, the toolchain and the feature switches are all deliberate. See the KDoc on the Gradle
# task that calls this in androidApp/build.gradle.kts for why.
#
# Two switches look wrong for a sync backend and are not, because the SDK's own Java facade
# (MegaApiJava, the class the adapter drives) is written against them: `isChatNotifiable` is declared
# only under ENABLE_CHAT, and MegaApiJava calls the httpServer group whose implementation is compiled
# only under HAVE_LIBUV, so with either switch off the facade does not build or does not link. The
# adapter calls none of that surface; keeping them on is the price of driving the supported facade
# instead of the raw SWIG MegaApi and its directors by hand.
set -euo pipefail

: "${MEGA_WORK_DIR:?MEGA_WORK_DIR must be set}"
: "${MEGA_NDK_ROOT:?MEGA_NDK_ROOT must be set}"
: "${MEGA_ABIS:?MEGA_ABIS must be set}"
SDK_COMMIT="${MEGA_SDK_COMMIT:?MEGA_SDK_COMMIT must be set}"
: "${VCPKG_ROOT:?VCPKG_ROOT must be set, pointing at a bootstrapped vcpkg checkout}"

JOBS="${MEGA_BUILD_JOBS:-$(nproc)}"
SDK_SRC="${MEGA_WORK_DIR}/sdk"
JNI_OUT="${MEGA_WORK_DIR}/jniLibs"
JAVA_OUT="${MEGA_WORK_DIR}/java/nz/mega/sdk"

if [ ! -f "${MEGA_NDK_ROOT}/ndk-build" ]; then
    echo "MEGA_NDK_ROOT does not look like an Android NDK: ${MEGA_NDK_ROOT}" >&2
    exit 1
fi

STRIP_TOOL=$(ls "${MEGA_NDK_ROOT}"/toolchains/llvm/prebuilt/*/bin/llvm-strip 2>/dev/null | head -1)
if [ -z "${STRIP_TOOL}" ]; then
    echo "llvm-strip not found in ${MEGA_NDK_ROOT}" >&2
    exit 1
fi

mkdir -p "${MEGA_WORK_DIR}"

if [ ! -d "${SDK_SRC}/.git" ]; then
    git clone --quiet https://github.com/meganz/sdk.git "${SDK_SRC}"
fi
git -C "${SDK_SRC}" fetch --quiet origin "${SDK_COMMIT}" 2>/dev/null || true
git -C "${SDK_SRC}" checkout --quiet "${SDK_COMMIT}"

export ANDROID_NDK_HOME="${MEGA_NDK_ROOT}"
export VCPKG_ROOT
mkdir -p "${JNI_OUT}" "${JAVA_OUT}"

# The SDK's CMake build stages only the Java it generates, but the class the app drives — MegaApiJava,
# with its Delegate* listeners — is hand-written in the source tree, together with a few Android and
# Swing helpers that need platform libraries an app module is not a place to build. Copy the portable
# sources and skip anything that imports Android, AWT or Swing, so the module never compiles glue it
# does not use.
for source in "${SDK_SRC}"/bindings/java/nz/mega/sdk/*.java; do
    if grep -qE '^import (android|androidx|java\.awt|javax\.swing)\.' "${source}"; then
        continue
    fi
    cp -f "${source}" "${JAVA_OUT}/"
done

# The listener interfaces are Kotlin in the SDK tree rather than SWIG output, and MegaApiJava's
# own signatures name six of them, so the app module compiles them from the generated directory.
for interface in \
    MegaGlobalListenerInterface \
    MegaListenerInterface \
    MegaLoggerInterface \
    MegaRequestListenerInterface \
    MegaSyncListenerInterface \
    MegaTransferListenerInterface; do
    cp -f "${SDK_SRC}/bindings/java/nz/mega/sdk/${interface}.kt" "${JAVA_OUT}/"
done

for ABI in ${MEGA_ABIS}; do
    BUILD_DIR="${MEGA_WORK_DIR}/build-${ABI}"
    echo "=== MEGA SDK ${SDK_COMMIT} for ${ABI} ==="
    # Licensing guard: these switches must stay OFF. FreeImage (GPL), FFmpeg (LGPL/GPL) and
    # libmediainfo (LGPL) would put copyleft code into the distributed libmega.so. See NOTICE.
    cmake -S "${SDK_SRC}" --preset mega-android -B "${BUILD_DIR}" \
        -DVCPKG_ROOT="${VCPKG_ROOT}" \
        -DCMAKE_BUILD_TYPE=Release \
        -DANDROID_PLATFORM=28 \
        -DANDROID_ABI="${ABI}" \
        -DENABLE_MEDIA_FILE_METADATA=OFF \
        -DUSE_FREEIMAGE=OFF \
        -DUSE_FFMPEG=OFF \
        -DUSE_PDFIUM=OFF \
        -DENABLE_CHAT=ON \
        -DUSE_LIBUV=ON
    cmake --build "${BUILD_DIR}" -j "${JOBS}"

    mkdir -p "${JNI_OUT}/${ABI}"
    cp -f "${BUILD_DIR}/bindings/java/libmega.so" "${JNI_OUT}/${ABI}/libmega.so"
    "${STRIP_TOOL}" --strip-unneeded "${JNI_OUT}/${ABI}/libmega.so"
    cp -f "${BUILD_DIR}"/bindings/java/nz/mega/sdk/*.java "${JAVA_OUT}/"
done

echo "=== produced ==="
ls -la "${JNI_OUT}"/*/libmega.so
echo "java classes: $(find "${JAVA_OUT}" -name '*.java' | wc -l), kotlin interfaces: $(find "${JAVA_OUT}" -name '*.kt' | wc -l)"
