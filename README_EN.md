# MirageMobile

<p align="center">
  <img src="app/src/main/res/mipmap-nodpi/ic_launcher.png" width="128" alt="Mirage Icon">
</p>
<div align="center">

# Mirage

### MirageMobile

**A self-contained Android companion for Wallpaper Engine: Workshop downloads, standalone live wallpaper service, offline video baking, MPKG conversion, peer-to-peer sync, and wireless transfer.**

English · [简体中文](README.md)

![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Architecture](https://img.shields.io/badge/Architecture-ARM64%20%7C%20Universal-blue)
![Language](https://img.shields.io/badge/Language-%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87%20%7C%20English-blue)
![Java](https://img.shields.io/badge/Java-17%20%7C%2021-ED8B00?logo=openjdk&logoColor=white)
![Gradle](https://img.shields.io/badge/Gradle-8.11.1-02303A?logo=gradle&logoColor=white)
![Version](https://img.shields.io/badge/Version-v1.1.0-blue)
![License](https://img.shields.io/badge/License-GPL--3.0--only-blue)

</div>

> [!IMPORTANT]
> **MirageMobile is actively evolving.**
>
> Complex shader scenes, OEM launcher interactions, and device codec behavior benefit greatly from real-device feedback. Please include your Android version, device model, launcher, and reproduction steps when filing an issue.

> [!TIP]
> **QQ Group**: `2160040437`

---

## Overview

**MirageMobile** (launcher name **Mirage**, Chinese name **Mirage壁纸助手**) brings a self-contained Wallpaper Engine workflow to devices running Android 10 and later without requiring the Windows desktop app — covering **Acquire / Import → Live Preview → Set as Live Wallpaper → Offline Baking / MPKG Conversion → Wireless Transfer**:

- **Standalone `:wallpaper` Live Wallpaper Service & Low-End Adaptation**: Runs `video` (GLES 2.0 seamless hardware looping, automatic HW-to-SW 4K decoder fallback on 1080p-capped VPUs & linear color tuning), `scene` (native Vulkan, ARM64, with Vulkan 1.1 `VkFence`/RGB8/depth fallbacks and rotation-safe swapchain recreation), and `web` (isolated WebView VirtualDisplay) live wallpapers directly in a Direct-Boot-aware process; includes orthogonal compute/memory device profiling, warm-hide zero-latency home return, battery-temperature hysteresis & low-battery throttling (with a 30 fps floor and an opt-out "Always Keep Frame Rate" setting), dual-orientation framing, launcher scroll & custom gyroscope parallax, on-demand audio spectrum visualizer, and wallpaper rotation playlists.
- **Interactive Fullscreen Preview & Tablet/Foldable Adaptation**: Preview `scene`, `video`, and `web` wallpapers in real time with persisted `project.json` property overrides, independent portrait/landscape fill modes, audio mute control, 1×–4× pinch & trackpad/mouse-wheel zoom, pan gestures with a drag-lock toggle, home-page anchor selection, and one-tap frame capture to the Gallery; large screens adapt with top-tab chrome, multi-column grids (smooth S/M/L density morphing), fixed-width sliding filter sidebars, and full-featured right-hand preview inspectors (complete actions, tags, descriptions, subscription toggles, and in-place paginated comments).
- **Offline Video Baking (`:scene_bake`)**: Bake `scene`, `web`, and `video` wallpapers in an isolated background process into low-power BT.709 SDR MP4 video wallpapers (`scene` decouples full-quality HDR/MSAA baking from low-memory guards and uses a zero-copy Vulkan → `AHardwareBuffer`/EGL → `MediaCodec` pipeline with shared shader/pipeline caches; `web` uses geometry-aligned VirtualDisplay virtual-clock pipelining and single-pass live A/V capture; `video` supports two-tier HDR10 / HLG / Dolby Vision tone-mapping, AAC passthrough, and lossless fast-remux for 8-bit SDR H.264/HEVC; all share async `MediaCodec` callback encoding, optional hardware **HEVC (H.265)** output, binary-search encoder dimension clamping, Native physical panel presets, and responsive crop-alignment preview).
- **Steam Workshop, 4-Queue Concurrency & Batch Actions**: Browse as a guest, sign in with Steam credentials / Steam Guard / QR code to sync subscriptions, optionally activate sign-in-free downloads, search creators in a dedicated segmented Wallpapers/Creators mode, stream preview videos, or import local videos; supports multi-select filtering and persisted drag-to-reorder in Downloads, drag-to-multi-select sweeps with a floating batch action bar (batch download, convert, send, bake), and **4 independent concurrent queues** (Transfer, Download, MPKG Conversion, Video Bake) with a redesigned Miuix Compose queue screen supporting drag-to-reorder.
- **Mirage Peer Sync & Official App Wireless Transfer**: Pair nearby Android devices running MirageMobile over LAN via mDNS/NSD discovery or QR code scanning (authenticated with SPAKE2-P256 and trust generations) to transfer original `scene`, `video`, and `web` wallpapers directly with encryption; both Peer Sync and official Wallpaper Engine Android App channels support FIFO transfer queuing, prioritization, live speed/ETA, per-item/bulk cancellation, and retry alongside `.zip`/`.mpkg` export, direct Gallery video saving, and Wi-Fi PIN / manual IPv4 (`127.0.0.1` or LAN, TCP port `7889`) pairing.
- **Unified Physics Motion, Idle Auto-Exit, Bilingual UI & GitHub Updater**: Shared `MirageMotion` / `MirageViewMotion` bouncy-and-silky spring physics across View and Compose layers (respecting Reduce Motion) power directional tab transitions, immediate optimistic page flips, rolling pagination bars, sliding panes with anchored tile widths, density morphs, and modal dialog enter/exit transitions; helper processes (`:scene`, `:scene_preview`, `:scene_bake`) and the main UI process auto-exit when idle while keeping `:wallpaper` resident; switch between Follow System, Simplified Chinese, and English in **Settings → General → Language** (Android 13+ per-app locales, synced across processes), customize Light/Dark/System themes, and check for Stable or Beta updates from `update-feeds` with SHA-256 verification.

---

## Core Capabilities

### 1. Standalone Live Wallpaper Engine & Settings (`:scene-engine`)

| Wallpaper Type | Engine & Rendering | Key Features |
|---|---|---|
| `video` | OpenGL ES 2.0 + `SeamlessVideoLooper` | Polling-free hardware-decoded seamless looping (with FPS cap & operating-rate hints), automatic HW-to-SW `MediaCodec` fallback for 4K video on 1080p-capped VPUs (with companion audio), playback speed (`0.5×–2.0×`), horizontal flip, pixel-art nearest-neighbor scaling, linear `mediump` brightness/contrast/saturation/hue tuning |
| `scene` | Native Vulkan + GLSLang + QuickJS (`arm64-v8a`) | Real-time physics/particles/script shaders, Vulkan 1.1 entry-level GPU compatibility (`VkFence`/barrier fallback, RGB8→RGBA8 expansion, depth fallback, VMA version clamping), rotation-safe swapchain recreation, multi-threaded runtime BC→ETC2 transcoding with LRU disk cache, delayed Choreographer pacing & ADPF CPU timing, on-demand audio visualizer, home touch forwarding, custom `project.json` properties |
| `web` | Isolated WebView VirtualDisplay | Isolated static server + SSRF guard, direct VirtualDisplay scaling with rotation guards, ACKed `WebMessagePort` streaming, ref-counted timer pausing, home touch forwarding, stepped/live Web Audio capture |

- **Dual-Orientation Framing, Drag Lock & Multi-Page Parallax**: Parallax defaults to Off on fresh setups for uncropped, zero-overscan framing (existing preferences are preserved); persist independent **portrait and landscape** fill modes and framed anchors, toggle **drag lock** inside the top-HUD live preview, zoom via pinch or trackpad/mouse wheel, or enable home scroll / gyro parallax presets (50%–200% or custom `1–1000`), home page count, and Material You / system text contrast hints.
- **Playlists, Tiered Power Management & Process Lifecycle**: Automatic playlist rotation (Sequential, Shuffle, or Time-of-Day; timed interval or unlock switching), orthogonal `lowCompute`/`lowMemory` runtime device profiling, warm-hide non-destructive memory trimming for zero-latency home return, progressive thermal & ≤ 20% unplugged low-battery throttling combining `ThermalStatus` with battery-temperature hysteresis (maintaining a 30 fps floor with an opt-out "Always Keep Frame Rate" toggle), on-demand audio visualizer gating, lock-screen pause, system & OEM (Xiaomi/Huawei/Honor) battery-saver auto-freeze, and crash-loop protection; `DedicatedProcessLifecycle` auto-exits `:scene`, `:scene_preview`, and `:scene_bake` 1.5s after component teardown and `MainProcessIdleExit` exits the main UI process when idle in background while keeping `:wallpaper` resident.

### 2. Offline Video Baking (`:scene_bake`)

- **Full-Quality Zero-Copy Pipelined `scene` Baking**: Decouples offline baking from low-memory runtime guards so exports always render at full quality (HDR, MSAA, full particles and textures); uses a two-thread Vulkan → `AHardwareBuffer` / `EGLImage` / `SYNC_FD` → `MediaCodec` zero-copy render/encode pipeline (with automatic fallback to pipelined CPU readback and GPU HDR→SDR downconversion), native batched warm-up, parallel encoder startup, persistent shared shader/pipeline caches (pre-preprocess SPIR-V disk cache, parallel multi-stage compilation, cached persistent descriptor sets), multi-threaded software BC1/2/3 decoding, and automatic empty-audio-track skipping.
- **Pipelined `web` Baking & Audio Capture**: Pre-aligns VirtualDisplay/SurfaceTexture geometry to avoid oversampling, overlaps Chromium rendering and encoding via tuned credit-window virtual-clock stepping, reuses unchanged textures via dirty-frame detection with batched JS warm-up, fast-skips silent pages, and uses single-pass live A/V capture (48 kHz stereo AAC with batched audio reads) when sustained FPS meets the target rate.
- **SDR `video` Baking & Lossless Fast-Remux**: `VideoWallpaperBaker` and `VideoBakeProbe` bake video wallpapers into standard BT.709 SDR MP4 with two-tier HDR10 / HLG / Dolby Vision tone-mapping, AAC passthrough, lossless fast-remux for hardware-decodable 8-bit SDR H.264 and HEVC, a decoupled decoder feeder thread, and full-source or custom duration trimming.
- **Async Encoding, Optional HEVC & Flexible Options**: Unified `Mp4BakeEncoder` uses async `MediaCodec` video callbacks with a dedicated muxer thread (zero B-frames, preserved operating-rate hints, async preview saving); exposes optional hardware **HEVC (H.265)** encoding when supported (defaulting to H.264 with automatic fallback), binary-searches safe output dimensions when hardware macroblock/area caps reject portrait sizes, and offers **Native** physical panel presets (auto-locking crop alignment), `720p` / `1080p`, custom resolutions (`256–3840`, short edge `≤ 2160`), `24 / 30 / 60 fps`, preset/full-source/custom durations (`3–300` s), and warm-up durations (`0–60` s).
- **Live Crop-Alignment Preview**: Includes real-time crop-alignment preview (`ScenePreviewService` in `:scene_preview` with zero-copy direct `SharedMemory` double buffering + responsive dual-column Compose alignment overlay) and optional automatic activation upon bake completion.

### 3. Workshop, 4-Queue Scheduler, Batch Actions & Wireless Transfer

- **Workshop, Creator Search & Animated Previews**: Search by keyword, Steam ID, genre, type, or rating with collapsible search bars and a dedicated **Wallpapers / Creators** segmented toggle (creator profile cards, 17-digit Steam ID lookup, and automatic re-query after Steam sign-in); browse details and in-place paginated comments without scroll jumps, flip pages optimistically with immediate placeholder cards (keeping the tablet preview inspector open) and a rolling pagination bar, or import local videos via Gallery/file picker; all visible (≥ 50% height) GIF/WebP covers up to 20 MB animate simultaneously alongside a tier-aware local video preview cap and an **Animated List Previews** toggle in General settings.
- **Library Reordering, Multi-Select Filters & Batch Actions**: Local Downloads supports multi-select Type/Rating filters matching Workshop and persisted drag-to-reorder (`DownloadedLibraryOrder`); long-press or horizontal drag-to-multi-select across Downloads, Workshop, and Subscribed surfaces a floating batch action bar (`MiuixBatchActionBar`) for batch downloading, MPKG conversion, device sending, and offline baking with unified parameter and web-trust dialogs.
- **4 Independent Concurrent Queues & Drag-to-Reorder**: Separate **Transfer, Download, MPKG Conversion, and Bake** lanes execute in parallel; the redesigned Miuix Compose task queue screen groups active hero cards, waiting rows, and failed records under category tabs with **drag-to-reorder** across all 4 queues, prioritization, pause/resume/cancel/skip, chunk-verified resumption, and per-lane failure clearing.
- **Mirage Peer Sync & Official App Pairing**: Discover trusted MirageMobile peers over LAN via mDNS/NSD or QR pairing (SPAKE2-P256 mutual key exchange, trust generations, offer size limits, busy-peer protection); both Peer Sync and official Wallpaper Engine Android App channels support **FIFO transfer queuing**, live speed/ETA reporting, and an inline transfer bar linking directly to the queue screen, alongside Scene/Video MPKG conversion (`PKGM0014`), `.zip`/`.mpkg` export, direct Gallery video saving, and Wi-Fi PIN / manual IP (`7889`) pairing.

### 4. Tablet UI, Physics Motion, Settings & In-App Updater

- **Tablet/Foldable Adaptive UI & Spring Motion**: `WindowLayout` breakpoints deliver adaptive top-tab chrome, multi-column responsive grids with S/M/L density morphing, fixed-width sliding filter sidebars, and full-featured right-hand preview inspectors while dynamically anchoring tile widths so cards never jump mid-slide; unified `MirageMotion` / `MirageViewMotion` damped harmonic springs animate tab switches, pagination, press feedback, and modal dialog enter/exit transitions.
- **Settings Layout**: Account & Downloads → Wallpaper & Devices (Live Wallpaper `VideoWallpaperSettingsActivity`, Mirage Peer Sync `PeerSyncActivity`, Send to Official App) → General (Appearance, Language, Animated List Previews toggle, Storage Management with cache cleanup, per-wallpaper removal, and selective deletion of converted MPKGs) → Software Update (Automatic Update Checks, Receive Beta Updates toggle, Check Now) → About.
- **GitHub `AppUpdater`**: Queries static `update.json` on the `update-feeds` branch (falling back to the GitHub Releases API when needed), selects the matching `arm64-v8a` or `universal` APK, verifies its SHA-256 digest before launch, and hands off to Android's package installer via `FileProvider`.

---

## Architecture & Project Structure

```text
MirageMobile/
├── .github/
│   ├── actions/setup-android-build/   # Shared Composite Action for SDK/NDK setup, secrets & native cache
│   ├── scripts/update_feeds.py        # Paginated GitHub Releases feed generator for update.json
│   └── workflows/
│       ├── ci.yml                     # Android CI (code style + tests + Lint + clang-format + APKs + rolling prerelease)
│       ├── release.yml                # Tag / manual signed release builds and Draft GitHub Releases
│       └── update-feeds.yml           # Publishes/updates update.json on the update-feeds branch
├── buildSrc/                          # Gradle build logic (:checkCodeStyle, native config header, APK stripper)
├── mirage-common/                     # Pure Java 17 shared module (JSON sanitizer, SSRF guard, locale + tests)
├── app/                               # Main Android app (Compose/Miuix UI, tablet layouts, spring motion, 4-queue scheduler, Peer Sync, MPKG)
│   └── src/
│       ├── main/
│       │   ├── assets/licenses/       # Third-party license texts & NOTICE.txt
│       │   ├── cpp/                   # Native ETC2 / bcdec / LZ4 codecs & sign-in-free Workshop config
│       │   ├── kotlin/                # Compose / Miuix components, queue/batch/pagination/motion & MirageColors tokens
│       │   └── resources/             # Externalized GLSL compatibility shaders (.vert / .frag)
│       └── test/                      # Protocol, queue/filter, tablet/spring, ordering, sync adversarial & bake resolution tests
├── scene-engine/                      # Standalone :wallpaper service, :scene / :scene_preview preview & :scene_bake baker
│   ├── native/
│   │   ├── build.sh                   # Builds libmirage_scene.so from third_party/ upstream sources
│   │   ├── cmake/AndroidDeps.cmake    # Wires Vulkan-Headers and freetype submodules
│   │   ├── jni/                       # SceneBridge / SceneBakeBridge / SceneBridgeInternal / LogRedirect
│   │   └── patches/                   # Android compatibility patches
│   └── src/
│       ├── main/                      # Multi-process wallpaper service, dual-orientation preview, tiering, baker & web_wallpaper_shim.js
│       └── test/                      # Scene/web/video baking, device profiling, dual-orientation framing, drag lock & lifecycle tests
├── steam-core/                        # Steam sessions, auth, Workshop queries & CDN downloads (localized)
└── third_party/
    ├── MirageWallpaper/               # Upstream Mirage Wallpaper submodule
    ├── Vulkan-Headers/                # Upstream Khronos Vulkan-Headers submodule
    └── freetype/                      # Upstream FreeType submodule
```

---

## Requirements

### Runtime

- **Android 10 (API 29) or later** (`scene` Vulkan live wallpapers, preview, and offline scene baking require an **ARM64 (`arm64-v8a`)** device with **Vulkan 1.1+**; `video`, `web`, Workshop downloads, and MPKG conversion/transfer also ship in the Universal APK).

### Build Environment

| Dependency | Version / Notes |
|---|---|
| JDK | 17 or 21 |
| Android SDK Platform | API 35 |
| Android Build Tools | 35.0.0 |
| Android NDK | `27.2.12479018` |
| CMake | `>= 4.3.1` (override via `CMAKE_BIN`) |
| Ninja | Required by `scene-engine/native/build.sh` (override via `NINJA_BIN`) |
| `glslangValidator` | Compiles `wavsen` shaders (override via `GLSLANG_VALIDATOR`) |
| Gradle Wrapper | `8.11.1` |

---

## Building from Source

### 1. Clone and Initialize All Submodules

```bash
git clone https://github.com/dawalishi821/MirageMobile.git
cd MirageMobile
git submodule update --init --recursive
```

Point Gradle to your Android SDK via `ANDROID_HOME` or `local.properties`:

```bash
export ANDROID_HOME=/path/to/android-sdk
```

### 2. Run Code Style Checks, Unit Tests, and Lint

```bash
./gradlew :checkCodeStyle \
  :mirage-common:test :steam-core:test :scene-engine:testDebugUnitTest :app:testDebugUnitTest \
  :scene-engine:lintDebug :app:lintDebug
```

- **Strict Compiler Warnings**: Root [build.gradle](build.gradle) permanently enforces Java `-Xlint:all,-serial,-processing,-classfile,-path -Werror` and Kotlin `-Wextra -Werror` across all subprojects.
- **Repository Style Guardrail (`:checkCodeStyle`)**: Implemented in [CodeStyleCheckTask.groovy](buildSrc/src/main/groovy/cn/mirage/gradle/CodeStyleCheckTask.groovy) (wired into `./gradlew check` and CI) with zero external dependencies; enforces LF endings, no tabs or trailing whitespace, file permissions, import ordering, constant naming, line widths (Java/Kotlin/Groovy ≤ 120, C/C++ ≤ 100), 4-space XML indentation, Compose `MirageColors` semantic tokens, and forbids `!!`, bare empty `catch` blocks, and unbraced control statements.
- **C/C++ Formatting**: First-party JNI and NDK sources conform to [.clang-format](.clang-format) (with third-party/vendored code excluded via [.clang-format-ignore](.clang-format-ignore)), verified in CI with `clang-format --dry-run --Werror`.

### 3. Debug Build

```bash
./gradlew :app:assembleDebug
```

Generated APKs are placed under `app/build/outputs/apk/debug/` as `Mirage-<versionCode>-<commit>-Android-debug-<abi>.apk` (pass `-PciArm64Only=true` to build only the `arm64-v8a` split locally).

### 4. Release Build & Signing

Release signing reads `~/.android/mirage-mobile-helper/signing.properties` or `MIRAGE_SIGNING_PROPERTIES`:

```properties
storeFile=release.keystore
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

```bash
MIRAGE_SIGNING_PROPERTIES=/path/to/signing.properties ./gradlew :app:assembleRelease
```

#### GitHub Actions CI & Releases

The repository includes [ci.yml](.github/workflows/ci.yml) (runs `:checkCodeStyle`, all module unit tests, Lint, script syntax checks, and `clang-format`, builds `arm64-v8a` + `universal` Debug and Release APK artifacts on pushes/PRs to `main`, and on `main` pushes with signing secrets automatically publishes the rolling `prerelease` build with `SHA256SUMS.txt` and syncs `update-feeds`), [release.yml](.github/workflows/release.yml) (creates Draft GitHub Releases on `v*` tags or manual `workflow_dispatch` with stable/beta support), and [update-feeds.yml](.github/workflows/update-feeds.yml) (maintains `update.json` on the `update-feeds` branch). Build `versionCode` defaults to the Git commit count (overridable via `-PmirageVersionCode`). Configure `SIGNING_STORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`, and optionally `DIRECT_WORKSHOP_PROPERTIES` in **Settings → Secrets and variables → Actions**.

> [!IMPORTANT]
> Never commit signing keystores, passwords, external download configs, or user Steam credentials. Android rejects in-place upgrades across different signing keys.

---

## Acknowledgments & License

MirageMobile builds upon and thanks the following open-source projects:

- **[Mirage Wallpaper](https://github.com/laobamac/MirageWallpaper)** — Upstream native `SceneRenderer` engine, app icon, and Wi-Fi pairing protocol reference.
- **[Vulkan-Headers](https://github.com/KhronosGroup/Vulkan-Headers)** & **[FreeType](https://gitlab.freedesktop.org/freetype/freetype)** — Native scene renderer build dependencies.
- **[miuix](https://github.com/compose-miuix-ui/miuix)** — Compose UI component library.
- **[JavaSteam](https://github.com/Longi94/JavaSteam)** — Steam authentication, Workshop queries, and content downloads.
- **[pkg2mpkg](app/src/main/assets/licenses/pkg2mpkg-LICENSE.txt)** — Built-in shader compatibility rules and PKG/TEX conversion reference.
- **[bcdec](https://github.com/iOrange/bcdec)** & **[LZ4](https://github.com/lz4/lz4)** — Native BC texture decoding and TEX mip compression.

See [NOTICE.txt](app/src/main/assets/licenses/NOTICE.txt), [GNU GPL v3.0](app/src/main/assets/licenses/MirageWallpaper-GPL-3.0.txt), and [app/src/main/cpp/README.md](app/src/main/cpp/README.md) for full notices. MirageMobile is licensed under **[GPL-3.0-only](LICENSE)**.

> **Disclaimer**: MirageMobile is an independent third-party open-source project and is not affiliated with, endorsed by, or sponsored by Valve, Steam, or the Wallpaper Engine team.
