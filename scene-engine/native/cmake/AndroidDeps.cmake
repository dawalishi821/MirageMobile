# Android cross-compilation dependency shims for SceneRenderer.
# Staged into ${STAGED_SR_DIR}/cmake/AndroidDeps.cmake and included from
# SceneRenderer/CMakeLists.txt before add_subdirectory(Vendor) when building
# with the Android NDK.

get_filename_component(_mirage_repo_root "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
if(NOT DEFINED MIRAGE_VULKAN_HEADERS_DIR OR "${MIRAGE_VULKAN_HEADERS_DIR}" STREQUAL "")
    set(MIRAGE_VULKAN_HEADERS_DIR "${_mirage_repo_root}/third_party/Vulkan-Headers")
endif()
if(NOT DEFINED MIRAGE_FREETYPE_DIR OR "${MIRAGE_FREETYPE_DIR}" STREQUAL "")
    set(MIRAGE_FREETYPE_DIR "${_mirage_repo_root}/third_party/freetype")
endif()
if(NOT DEFINED MIRAGE_LZ4_DIR OR "${MIRAGE_LZ4_DIR}" STREQUAL "")
    set(MIRAGE_LZ4_DIR "${_mirage_repo_root}/app/src/main/cpp/lz4")
endif()
if(NOT DEFINED MIRAGE_BCDEC_DIR OR "${MIRAGE_BCDEC_DIR}" STREQUAL "")
    set(MIRAGE_BCDEC_DIR "${_mirage_repo_root}/app/src/main/cpp")
endif()

if(NOT EXISTS "${MIRAGE_VULKAN_HEADERS_DIR}/include/vulkan/vulkan_core.h")
    message(FATAL_ERROR
        "Missing Vulkan-Headers at ${MIRAGE_VULKAN_HEADERS_DIR}. "
        "Run `git submodule update --init --recursive` to fetch third_party/Vulkan-Headers.")
endif()
if(NOT EXISTS "${MIRAGE_FREETYPE_DIR}/CMakeLists.txt")
    message(FATAL_ERROR
        "Missing FreeType at ${MIRAGE_FREETYPE_DIR}. "
        "Run `git submodule update --init --recursive` to fetch third_party/freetype.")
endif()
if(NOT EXISTS "${MIRAGE_LZ4_DIR}/lz4.c")
    message(FATAL_ERROR
        "Missing LZ4 sources at ${MIRAGE_LZ4_DIR}.")
endif()
if(NOT EXISTS "${MIRAGE_BCDEC_DIR}/bcdec.h")
    message(FATAL_ERROR
        "Missing bcdec.h at ${MIRAGE_BCDEC_DIR}.")
endif()

# Keep _FORTIFY_SOURCE=2 globally; C++20 module targets in Vendor/CMakeLists.txt
# opt out locally via PUBLIC target_compile_options so module importers keep
# matching PCM preprocessor state while glslang and pure-C targets stay fortified.
# Note: -DEIGEN_MPL2_ONLY is already set globally by scene-engine/native/CMakeLists.txt.

set(WAVSEN_USE_FFMPEG OFF CACHE BOOL "Disable FFmpeg in wavsen on Android" FORCE)
set(WAVSEN_USE_MEDIACODEC ON CACHE BOOL "Build Android NDK MediaCodec decoders" FORCE)
set(WAVSEN_AUDIO_BACKEND "aaudio" CACHE STRING "Audio backend for wavsen on Android" FORCE)

# 1. Vulkan headers v1.4.357 (NDK r27 sysroot ships older v275 headers that lack
#    newer enum/extension names referenced by the engine) + NDK libvulkan.so.
if(NOT TARGET Vulkan::Vulkan)
    add_library(Vulkan::Vulkan INTERFACE IMPORTED GLOBAL)
    target_include_directories(Vulkan::Vulkan BEFORE INTERFACE
        "${MIRAGE_VULKAN_HEADERS_DIR}/include"
    )
    target_link_libraries(Vulkan::Vulkan INTERFACE vulkan)
endif()
set(Vulkan_FOUND TRUE)

# 2. In-repo LZ4 1.9.4 -> PkgConfig::LZ4.
if(NOT TARGET sr_lz4)
    add_library(sr_lz4 STATIC
        "${MIRAGE_LZ4_DIR}/lz4.c"
    )
    set_property(TARGET sr_lz4 PROPERTY POSITION_INDEPENDENT_CODE ON)
    target_include_directories(sr_lz4 PUBLIC
        "${MIRAGE_LZ4_DIR}"
    )
endif()
if(NOT TARGET PkgConfig::LZ4)
    add_library(PkgConfig::LZ4 INTERFACE IMPORTED GLOBAL)
    target_link_libraries(PkgConfig::LZ4 INTERFACE sr_lz4)
    target_include_directories(PkgConfig::LZ4 INTERFACE
        "${MIRAGE_LZ4_DIR}"
    )
endif()

# 3. Upstream FreeType (static, minimal optional deps) -> Freetype::Freetype.
set(FT_DISABLE_ZLIB         ON  CACHE BOOL "" FORCE)
set(FT_DISABLE_BZIP2        ON  CACHE BOOL "" FORCE)
set(FT_DISABLE_PNG          ON  CACHE BOOL "" FORCE)
set(FT_DISABLE_HARFBUZZ     ON  CACHE BOOL "" FORCE)
set(FT_DISABLE_BROTLI       ON  CACHE BOOL "" FORCE)
set(FT_ENABLE_ERROR_STRINGS OFF CACHE BOOL "" FORCE)
set(_sr_prev_build_shared "${BUILD_SHARED_LIBS}")
set(BUILD_SHARED_LIBS OFF)
add_subdirectory("${MIRAGE_FREETYPE_DIR}"
                 "${CMAKE_CURRENT_BINARY_DIR}/_vendor_freetype"
                 EXCLUDE_FROM_ALL)
set(BUILD_SHARED_LIBS "${_sr_prev_build_shared}")
set_property(TARGET freetype PROPERTY POSITION_INDEPENDENT_CODE ON)
if(NOT TARGET Freetype::Freetype)
    add_library(Freetype::Freetype INTERFACE IMPORTED GLOBAL)
    target_link_libraries(Freetype::Freetype INTERFACE freetype)
endif()
set(Freetype_FOUND TRUE)

# 4. Empty PkgConfig::FONTCONFIG stub (Android glyph fallback avoids fontconfig).
if(NOT TARGET PkgConfig::FONTCONFIG)
    add_library(PkgConfig::FONTCONFIG INTERFACE IMPORTED GLOBAL)
endif()

# 5. In-repo bcdec.h -> sr_bcdec (used for BC7 block decoding on Android).
if(NOT TARGET sr_bcdec)
    add_library(sr_bcdec INTERFACE IMPORTED GLOBAL)
    target_include_directories(sr_bcdec INTERFACE
        "${MIRAGE_BCDEC_DIR}"
    )
endif()
