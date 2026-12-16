cmake_minimum_required(VERSION 4.3.1)
# Prevent CMake 4.5+ on Linux hosts from probing host GCC libstdc++ std.cc
# and synthesizing @cmake_cxx_std@ targets when cross-compiling with Android NDK.
set(CMAKE_CXX_MODULE_STD OFF)
set(CMAKE_CXX_COMPILER_IMPORT_STD "")
project(MirageSceneAndroid C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Keep _FORTIFY_SOURCE=2 on glslang, pure-C targets, and LogRedirect.cpp.
# -U_FORTIFY_SOURCE is attached only via rstd/wavsen C++20 module targets
# inside SceneRenderer/Vendor/CMakeLists.txt where Bionic fortify inline wrappers
# conflict with C++20 module `export using ::fn;` and PCM consistency.
add_compile_options(
    $<$<COMPILE_LANGUAGE:CXX>:-DEIGEN_MPL2_ONLY>
)

get_filename_component(MIRAGE_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../.." ABSOLUTE)
set(MIRAGE_SCENERENDERER_DIR
    "${CMAKE_CURRENT_SOURCE_DIR}/../build/native/patched-SceneRenderer"
    CACHE PATH "Path to staged Android-patched SceneRenderer directory")
set(MIRAGE_VULKAN_HEADERS_DIR
    "${MIRAGE_REPO_ROOT}/third_party/Vulkan-Headers"
    CACHE PATH "Path to upstream Khronos Vulkan-Headers")
set(MIRAGE_FREETYPE_DIR
    "${MIRAGE_REPO_ROOT}/third_party/freetype"
    CACHE PATH "Path to upstream FreeType")
set(MIRAGE_LZ4_DIR
    "${MIRAGE_REPO_ROOT}/app/src/main/cpp/lz4"
    CACHE PATH "Path to in-repo LZ4 sources")
set(MIRAGE_BCDEC_DIR
    "${MIRAGE_REPO_ROOT}/app/src/main/cpp"
    CACHE PATH "Path to in-repo bcdec.h header")

add_subdirectory(
    "${MIRAGE_SCENERENDERER_DIR}"
    sr
)

add_library(mirage_scene SHARED
    jni/SceneBridge.cpp
    jni/SceneBakeBridge.cpp
    jni/LogRedirect.cpp
)
set_property(TARGET mirage_scene PROPERTY CXX_SCAN_FOR_MODULES ON)
set_source_files_properties(jni/LogRedirect.cpp PROPERTIES COMPILE_OPTIONS "-D_FORTIFY_SOURCE=2")
target_compile_options(mirage_scene PRIVATE
    -Wall
    -Wextra
    -Wno-unused-parameter
    -pthread
    -fstack-protector-strong
    -ffunction-sections
    -fdata-sections
)
target_link_libraries(mirage_scene PRIVATE
    SceneRenderer::Engine
    EGL
    GLESv2
    android
    log
    vulkan
)
target_link_options(mirage_scene PRIVATE
    -pthread
    -Wl,--gc-sections
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/mirage_scene.map
    -Wl,--exclude-libs,ALL
    -Wl,--icf=safe
    -Wl,--pack-dyn-relocs=android+relr
    -Wl,-z,max-page-size=16384
)
