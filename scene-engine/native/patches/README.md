# SceneRenderer Android Porting Layer

This directory maintains the Android NDK porting patches applied on top of the unmodified official upstream **[Mirage Wallpaper](https://github.com/laobamac/MirageWallpaper)** (`third_party/MirageWallpaper`, licensed under GNU GPL-3.0).

## Upstream Dependencies

- **`third_party/MirageWallpaper`**: Official upstream `https://github.com/laobamac/MirageWallpaper.git` (`SceneRenderer` engine and shared runtime assets).
- **`third_party/Vulkan-Headers`**: Official upstream `https://github.com/KhronosGroup/Vulkan-Headers.git` pinned at tag `v1.4.357`.
- **`third_party/freetype`**: Official upstream `https://github.com/freetype/freetype.git` pinned at tag `VER-2-13-3`.
- **`app/src/main/cpp/lz4`**: In-repo LZ4 `1.9.4` C sources reused as the static `sr_lz4` / `PkgConfig::LZ4` target.
- **`app/src/main/cpp/bcdec.h`**: In-repo `bcdec` single-header decoder reused via `sr_bcdec` for BC7 block decoding on Android.

## Modification Notice (GNU GPL v3.0 §5(a))

In accordance with GNU GPL v3.0 Section 5(a), `mirage-wallpaper-android.patch` and `../cmake/AndroidDeps.cmake` apply Android platform adaptations on top of upstream `SceneRenderer` (originally authored by laobamac and contributors, adapted for Android by MirageMobile contributors):

- CMake Android NDK cross-compilation shims (`cmake/AndroidDeps.cmake`), Bionic/Clang C++20 module `-U_FORTIFY_SOURCE` / `__BIONIC_CTYPE_INLINE=inline` compatibility, and `rstd` Android async/libc bindings.
- Optional Vulkan push-descriptor / portability extensions (with cached persistent descriptor sets when push descriptors are unavailable), Vulkan 1.2+ core `timelineSemaphore` compatibility, dynamic `vkCmdPipelineBarrier2` resolution, process-scoped `glslang` initialization with pre-preprocess SPIR-V disk cache (`spvs04`) and parallel multi-stage compilation, BC1/BC2/BC3/BC7 -> ETC2 hardware-compressed transcoding with `etc2-tex` disk cache (using `bcdec` for BC7 block decoding) plus fast multi-threaded software RGBA8 fallback, and pipeline cache persistence.
- Android system font resolution and glyph fallback in `TextRasterizer`.
- Android `AAudio` output/capture (`wavsen`), `MediaCodec` + `AHardwareBuffer` zero-copy video decoding, `AChoreographer` / 2-slot FIFO frame pacing, ADPF performance hints, and zero-copy `AHardwareBuffer` + `SYNC_FD` offline baking / batched warmup / cached GPU-to-CPU readback callbacks used by `SceneBridge.cpp` and `SceneBakeBridge.cpp`.

## How Build-Time Patching Works

`scene-engine/native/build.sh` **never modifies `third_party/MirageWallpaper` in place**. Instead, it:

1. Copies `third_party/MirageWallpaper/SceneRenderer` into `scene-engine/build/native/patched-SceneRenderer/`.
2. Initializes an isolated temporary git repository inside the staging directory, applies `patches/mirage-wallpaper-android.patch` (`git apply --whitespace=nowarn -p2`), and removes the temporary `.git` folder.
3. Copies `scene-engine/native/cmake/AndroidDeps.cmake` into `patched-SceneRenderer/cmake/AndroidDeps.cmake`.
4. Configures and compiles `mirage_scene` via CMake + Ninja against the staged directory, `third_party/Vulkan-Headers`, `third_party/freetype`, `app/src/main/cpp/lz4`, and `app/src/main/cpp/bcdec.h`.
