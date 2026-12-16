#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
NDK_VERSION="${NDK_VERSION:-27.2.12479018}"

resolve_ndk() {
    if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
        echo "${ANDROID_NDK_HOME}"
        return 0
    fi
    local candidates=(
        "${ANDROID_HOME:+${ANDROID_HOME}/ndk/${NDK_VERSION}}"
        "${ANDROID_SDK_ROOT:+${ANDROID_SDK_ROOT}/ndk/${NDK_VERSION}}"
        "${HOME}/Library/Android/sdk/ndk/${NDK_VERSION}"
        "${HOME}/Android/Sdk/ndk/${NDK_VERSION}"
    )
    local candidate
    for candidate in "${candidates[@]}"; do
        if [[ -n "${candidate}" && -d "${candidate}" ]]; then
            echo "${candidate}"
            return 0
        fi
    done
    return 1
}

resolve_tool() {
    local override="$1"
    local name="$2"
    if [[ -n "${override}" && -x "${override}" ]]; then
        echo "${override}"
        return 0
    fi
    local candidates=()
    local path_bin
    path_bin="$(command -v "${name}" 2>/dev/null || true)"
    if [[ -n "${path_bin}" ]]; then
        candidates+=("${path_bin}")
    fi
    candidates+=("/opt/homebrew/bin/${name}" "/usr/local/bin/${name}")
    local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    local sdk_tool
    if [[ -n "${sdk_root}" && -d "${sdk_root}/cmake" ]]; then
        while IFS= read -r sdk_tool; do
            if [[ -n "${sdk_tool}" ]]; then
                candidates+=("${sdk_tool}")
            fi
        done < <(find "${sdk_root}/cmake" -maxdepth 3 \( -type f -o -type l \) -name "${name}" 2>/dev/null | sort -rV)
    fi
    local p ver latest
    for p in "${candidates[@]}"; do
        if [[ ! -x "${p}" ]]; then
            continue
        fi
        if [[ "${name}" == "cmake" ]]; then
            ver="$("${p}" --version 2>/dev/null | awk 'NR == 1 { v = $3 } END { print v }')"
            if [[ -n "${ver}" && "${ver}" != "4.3.0" ]]; then
                latest="$(printf '%s\n4.3.0\n' "${ver}" | sort -V | tail -n 1)"
                if [[ "${latest}" == "${ver}" ]]; then
                    echo "${p}"
                    return 0
                fi
            fi
        else
            echo "${p}"
            return 0
        fi
    done
    return 1
}

NDK="$(resolve_ndk || true)"
if [[ -z "${NDK}" || ! -f "${NDK}/build/cmake/android.toolchain.cmake" ]]; then
    echo "Android NDK ${NDK_VERSION} not found. Set ANDROID_NDK_HOME or ANDROID_HOME." >&2
    exit 1
fi

CMAKE_BIN="$(resolve_tool "${CMAKE_BIN:-}" cmake || true)"
NINJA_BIN="$(resolve_tool "${NINJA_BIN:-}" ninja || true)"
GLSLANG_BIN="$(resolve_tool "${GLSLANG_VALIDATOR:-}" glslangValidator || true)"
if [[ -z "${CMAKE_BIN}" ]]; then
    echo "cmake not found. Install CMake >= 4.3.1 (required by SceneRenderer) or set CMAKE_BIN." >&2
    exit 1
fi
if [[ -z "${NINJA_BIN}" ]]; then
    echo "ninja not found. Install Ninja or set NINJA_BIN." >&2
    exit 1
fi
if [[ -z "${GLSLANG_BIN}" ]]; then
    echo "glslangValidator not found. Install glslang (required by wavsen shader build) or set GLSLANG_VALIDATOR." >&2
    exit 1
fi
GLSLANG_DIR="$(dirname "${GLSLANG_BIN}")"
export PATH="${GLSLANG_DIR}:${PATH}"

BUILD_TYPE="${BUILD_TYPE:-RelWithDebInfo}"
ABI="${ANDROID_ABI:-arm64-v8a}"

ROOT_DIR="$(cd "${MODULE_DIR}/.." && pwd)"
UPSTREAM_SR_DIR="${ROOT_DIR}/third_party/MirageWallpaper/SceneRenderer"
VULKAN_HEADERS_DIR="${ROOT_DIR}/third_party/Vulkan-Headers"
FREETYPE_DIR="${ROOT_DIR}/third_party/freetype"
LZ4_DIR="${ROOT_DIR}/app/src/main/cpp/lz4"
BCDEC_DIR="${ROOT_DIR}/app/src/main/cpp"
PATCH_FILE="${SCRIPT_DIR}/patches/mirage-wallpaper-android.patch"
ANDROID_DEPS_CMAKE="${SCRIPT_DIR}/cmake/AndroidDeps.cmake"
STAGED_SR_DIR="${MODULE_DIR}/build/native/patched-SceneRenderer"
STAMP_FILE="${STAGED_SR_DIR}/.patch-stamp"

if ! command -v git >/dev/null 2>&1; then
    echo "git not found. git is required to apply the SceneRenderer Android patch." >&2
    exit 1
fi
require_file() {
    local path="$1"
    local message="$2"
    if [[ ! -f "${path}" ]]; then
        echo "${message}" >&2
        exit 1
    fi
}

require_file "${UPSTREAM_SR_DIR}/CMakeLists.txt" \
    "Missing upstream MirageWallpaper at ${UPSTREAM_SR_DIR}. Run: git submodule update --init --recursive"
require_file "${VULKAN_HEADERS_DIR}/include/vulkan/vulkan_core.h" \
    "Missing upstream Vulkan-Headers at ${VULKAN_HEADERS_DIR}. Run: git submodule update --init --recursive"
require_file "${FREETYPE_DIR}/CMakeLists.txt" \
    "Missing upstream FreeType at ${FREETYPE_DIR}. Run: git submodule update --init --recursive"
require_file "${LZ4_DIR}/lz4.c" \
    "Missing LZ4 sources at ${LZ4_DIR}."
require_file "${BCDEC_DIR}/bcdec.h" \
    "Missing bcdec.h at ${BCDEC_DIR}."
require_file "${PATCH_FILE}" \
    "Missing Android patch file at ${PATCH_FILE}."
require_file "${ANDROID_DEPS_CMAKE}" \
    "Missing AndroidDeps.cmake at ${ANDROID_DEPS_CMAKE}."

sha256_stream() {
    if command -v shasum >/dev/null 2>&1; then
        shasum -a 256 | awk '{print $1}'
    elif command -v sha256sum >/dev/null 2>&1; then
        sha256sum | awk '{print $1}'
    else
        echo "Neither shasum nor sha256sum found." >&2
        exit 1
    fi
}

compute_patch_stamp() {
    local upstream_repo="${ROOT_DIR}/third_party/MirageWallpaper"
    {
        cat "${PATCH_FILE}"
        printf '\n--ANDROID_DEPS--\n'
        cat "${ANDROID_DEPS_CMAKE}"
        printf '\n--UPSTREAM--\n'
        if git -C "${upstream_repo}" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
            git -C "${upstream_repo}" rev-parse HEAD
            git -C "${upstream_repo}" status --porcelain -- SceneRenderer
            git -C "${upstream_repo}" diff -- SceneRenderer
        else
            local f
            (cd "${UPSTREAM_SR_DIR}" && find . -type f | LC_ALL=C sort | while IFS= read -r f; do
                printf '%s\n' "${f}"
                cat "${f}"
            done)
        fi
    } | sha256_stream
}

TMP_STAGE_DIR=""
cleanup_tmp_stage() {
    if [[ -n "${TMP_STAGE_DIR}" && -d "${TMP_STAGE_DIR}" ]]; then
        rm -rf "${TMP_STAGE_DIR}"
    fi
}
trap cleanup_tmp_stage EXIT

EXPECTED_STAMP="$(compute_patch_stamp)"
if [[ ! -f "${STAMP_FILE}" ]] || [[ "$(cat "${STAMP_FILE}")" != "${EXPECTED_STAMP}" ]]; then
    TMP_STAGE_DIR="${STAGED_SR_DIR}.tmp"
    rm -rf "${TMP_STAGE_DIR}"
    mkdir -p "${TMP_STAGE_DIR}"
    tar -C "${UPSTREAM_SR_DIR}" --exclude='.git' -cf - . | tar -C "${TMP_STAGE_DIR}" -xf -

    git -C "${TMP_STAGE_DIR}" init -q
    git -C "${TMP_STAGE_DIR}" apply --whitespace=nowarn -p2 "${PATCH_FILE}"
    rm -rf "${TMP_STAGE_DIR}/.git"

    mkdir -p "${TMP_STAGE_DIR}/cmake"
    cp -f "${ANDROID_DEPS_CMAKE}" "${TMP_STAGE_DIR}/cmake/AndroidDeps.cmake"

    mkdir -p "${STAGED_SR_DIR}"
    if command -v rsync >/dev/null 2>&1; then
        rsync -a --delete --checksum "${TMP_STAGE_DIR}/" "${STAGED_SR_DIR}/"
        rm -rf "${TMP_STAGE_DIR}"
    else
        rm -rf "${STAGED_SR_DIR}"
        mv "${TMP_STAGE_DIR}" "${STAGED_SR_DIR}"
    fi
    TMP_STAGE_DIR=""
    printf '%s\n' "${EXPECTED_STAMP}" > "${STAMP_FILE}"
    echo "Staged Android-patched SceneRenderer in ${STAGED_SR_DIR}"
fi

BUILD_DIR="${MODULE_DIR}/build/native/${ABI}-${BUILD_TYPE}"
case "${BUILD_TYPE}" in
    Release)
        VARIANT_DIR="release"
        ;;
    Debug|RelWithDebInfo|MinSizeRel)
        VARIANT_DIR="debug"
        ;;
    *)
        echo "Unsupported BUILD_TYPE: ${BUILD_TYPE} (expected Release, RelWithDebInfo, Debug, or MinSizeRel)." >&2
        exit 1
        ;;
esac
OUT_DIR="${OUT_DIR:-${MODULE_DIR}/build/nativeLibs/${VARIANT_DIR}/${ABI}}"

"${CMAKE_BIN}" \
    -Wno-deprecated \
    -S "${SCRIPT_DIR}" \
    -B "${BUILD_DIR}" \
    -G Ninja \
    -DCMAKE_MAKE_PROGRAM="${NINJA_BIN}" \
    -DCMAKE_TOOLCHAIN_FILE="${NDK}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="${ABI}" \
    -DANDROID_PLATFORM=android-29 \
    -DANDROID_STL=c++_static \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DCMAKE_CXX_MODULE_STD=OFF \
    -DCMAKE_BUILD_TYPE="${BUILD_TYPE}" \
    -DMIRAGE_SCENERENDERER_DIR="${STAGED_SR_DIR}" \
    -DMIRAGE_VULKAN_HEADERS_DIR="${VULKAN_HEADERS_DIR}" \
    -DMIRAGE_FREETYPE_DIR="${FREETYPE_DIR}" \
    -DMIRAGE_LZ4_DIR="${LZ4_DIR}" \
    -DMIRAGE_BCDEC_DIR="${BCDEC_DIR}"

"${CMAKE_BIN}" --build "${BUILD_DIR}" --target mirage_scene --parallel

mkdir -p "${OUT_DIR}"
# Keep unstripped symbols in BUILD_DIR for crash symbolication, while copying the binary to OUT_DIR
# so AGP strips/extracts symbols cleanly during Release packaging (or strip only if requested).
cp -f "${BUILD_DIR}/libmirage_scene.so" "${BUILD_DIR}/libmirage_scene.unstripped.so"
cp -f "${BUILD_DIR}/libmirage_scene.so" "${OUT_DIR}/libmirage_scene.so"
echo "Built ${OUT_DIR}/libmirage_scene.so (${BUILD_TYPE})"
