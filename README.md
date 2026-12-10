# MirageMobile

<p align="center">
  <img src="app/src/main/res/mipmap-nodpi/ic_launcher.png" width="128" alt="Mirage 图标">
</p>
<div align="center">

# Mirage

### Mirage壁纸助手

**面向 Android 的 Wallpaper Engine 创意工坊下载、内置独立动态壁纸服务、离线烘焙、MPKG 转换、设备互传与无线传输工具。**

[English](README_EN.md) · 简体中文

![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Architecture](https://img.shields.io/badge/Architecture-ARM64%20%7C%20Universal-blue)
![Language](https://img.shields.io/badge/Language-%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87%20%7C%20English-blue)
![Java](https://img.shields.io/badge/Java-17%20%7C%2021-ED8B00?logo=openjdk&logoColor=white)
![Gradle](https://img.shields.io/badge/Gradle-8.11.1-02303A?logo=gradle&logoColor=white)
![Version](https://img.shields.io/badge/Version-v1.1.0-blue)
![License](https://img.shields.io/badge/License-GPL--3.0--only-blue)

</div>

> [!IMPORTANT]
> **MirageMobile 仍在持续迭代中。**
>
> 部分复杂着色器场景、不同品牌系统的桌面联动或机型媒体编解码差异仍需要更多实机反馈。提交 Issue 时请附带 Android 版本、设备型号、桌面启动器与复现步骤。

> [!TIP]
> **QQ 交流群欢迎进群交流**：`2160040437`

---

## 项目简介

**MirageMobile（Mirage壁纸助手）** 是一款面向 Android 10 及以上系统的独立 Wallpaper Engine 伴侣工具，无需依赖 Windows 桌面端，即可直接在移动端完成**获取 / 导入 → 实时预览 → 设为桌面动态壁纸 → 离线烘焙 / MPKG 转换 → 无线传输**的完整工作流：

- **独立 `:wallpaper` 动态壁纸服务与中低端机型适配**：以 Direct-Boot 感知进程直接运行 `video`（OpenGL ES 2.0 硬件无缝循环、4K 硬件上限自动降级软解与线性色彩滤镜）、`scene`（原生 Vulkan，ARM64，含无 Timeline Semaphore 的 `VkFence` / RGB8 / 深度格式回退与旋转 Swapchain 稳定重构）与 `web`（隔离 WebView VirtualDisplay）三类动态壁纸；支持正交算力/内存设备分级、温态隐藏零延迟回桌面、电池温度迟滞与低电量渐进降帧（保留 30 fps 保底并支持「始终保持帧率」开关）、横竖屏独立构图锚定、多屏划屏与陀螺仪自定义视差、按需音频律动频谱可视化与播放列表自动轮换。
- **全屏交互预览与平板/折叠屏自适应**：直接预览 `scene` / `video` / `web` 壁纸，实时调节并持久化 `project.json` 自定义属性、切换横竖屏独立填充模式与声音开关，支持 1×–4× 双指与滚轮/触控板缩放、拖拽平移与防误触拖拽锁、横向页锚点设定以及截取当前帧保存至系统相册；大屏设备自动切换顶栏胶囊/自适应多列网格（小/中/大密度平滑形变）、侧滑筛选栏与右侧完整预览详情面板（免跳转即可查看简介、标签、订阅与局部无闪烁评论翻页）。
- **离线视频烘焙（`:scene_bake`）**：将 `scene`、`web` 与 `video` 壁纸在独立后台进程流水线处理为低功耗 BT.709 SDR MP4 视频壁纸（`scene` 支持 `AHardwareBuffer`/EGL 零拷贝直通 `MediaCodec`、全画质渲染与跨会话共享着色器缓存，`web` 支持虚拟时钟双帧流水线与单遍实时音视频捕获，`video` 支持两级 HDR10 / HLG / 杜比视界色调映射、AAC 直通及 8-bit SDR H.264/HEVC 无损快速封装；统一采用异步 `MediaCodec` 回调编码，支持可选硬件 HEVC（H.265）编码、编码器尺寸上限二分回退、「原生分辨率」点对点裁剪对齐预览与无音频自动跳过）；烘焙完成后支持直接播放、保存至相册、自动应用到桌面或封装为 `PKGM0014` MPKG。
- **Steam 创意工坊、四队列并发调度与批量操作**：支持访客浏览、账号密码 / Steam Guard / 手机扫码登录与订阅同步、可选激活码免登录通道、独立的作者搜索模式（壁纸 / 作者分段切换与卡片视图）、流式视频预览、本地视频导入；支持列表多选过滤、本机壁纸长按拖拽自定义排序、长按/横滑批量连选与底部悬浮批量操作栏（批量下载、批量转换、批量发送、批量烘焙）；**传输、下载、MPKG 转换、视频烘焙四条队列**各自独立并发执行，并在全新 Miuix Compose 统一队列界面中支持同组等待任务拖拽调序。
- **Mirage 设备互传（Peer Sync）与官方 App 无线传输**：支持同局域网 MirageMobile 设备通过 mDNS/NSD 自动发现或二维码扫码配对（基于 SPAKE2-P256 密钥协商与信任代际机制），直接加密互传原始 `scene` / `video` / `web` 壁纸；Peer Sync 与官方 App 均支持 FIFO 传输排队、置顶优先、实时速率/预计剩余时间、单条/批量取消与失败重试；同时保留原文件 `.zip` / `.mpkg` 导出，以及 Wi-Fi 四位 PIN 码配对或手动输入 `127.0.0.1` / 局域网 IPv4 发送至官方 Wallpaper Engine Android App。
- **统一物理弹簧动效、多进程自回收、完整双语与 GitHub 应用内更新**：View 与 Compose 层共享 `MirageMotion` / `MirageViewMotion` Q 弹丝滑动效体系（遵循系统减弱动态效果），覆盖标签页方向切换、即时乐观翻页与滚轮翻页条、侧栏平滑推挤、密度形变与全局弹窗进退场；`:scene` / `:scene_preview` / `:scene_bake` 辅助进程与主 UI 进程均支持闲置自动退出释放内存，同时保持 `:wallpaper` 常驻零延迟；在「设置 → 通用 → 语言」支持「跟随系统 / 简体中文 / English」（兼容 Android 13+ 系统应用语言并跨进程同步）；「设置 → 软件更新」与「关于」支持通过 `update-feeds` 检查稳定版 / 测试版更新并校验 SHA-256。

---

## 核心功能

### 1. 内置动态壁纸引擎与设置中心（`:scene-engine`）

| 壁纸类型 | 渲染与播放引擎 | 关键能力 |
|---|---|---|
| `video` | OpenGL ES 2.0 + `SeamlessVideoLooper` | 无轮询硬件解码无缝循环（帧率上限与运行速率提示）、1080p 硬解上限机型自动切换 4K 软解回退（含伴随音轨）、播放倍速（`0.5×–2.0×`）、水平镜像、像素风最近邻锐化、线性色彩滤镜（亮度/对比度/饱和度/色相）实时调节 |
| `scene` | 原生 Vulkan + GLSLang + QuickJS（`arm64-v8a`） | 实时粒子/物理/脚本渲染、Vulkan 1.1 入门级 GPU 兼容（`VkFence` / RGB8→RGBA8 / 深度格式回退与 VMA 版本钳制）、平板旋转 Swapchain 稳定重建、多线程运行时 BC→ETC2 转码与 LRU 磁盘缓存、延迟 Choreographer 节奏与 ADPF 性能提示、按需音频频谱、桌面触控交互、`project.json` 自定义属性 |
| `web` | 隔离 WebView VirtualDisplay | 隔离静态资源服务 + SSRF 防护、VirtualDisplay 直接缩放与屏幕旋转防护、带确认机制的 `WebMessagePort` 流式通信、引用计数定时器暂停、桌面触控传递与音频输出捕获 |

- **横竖屏独立构图、拖拽锁与多屏视差**：新配置默认关闭桌面视差以呈现无裁切原生画面（保留已有用户偏好）；支持为**竖屏与横屏**分别保存填充模式与视口锚点，在全屏预览中提供防误触**拖拽锁定**开关、顶部 HUD 布局以及双指 / 鼠标滚轮 / 触控板缩放，也可按需开启系统桌面滑动视差、陀螺仪体感视差（预设 50%–200% 或自定义 `1–1000`）与 Material You / 图标文字取色提示。
- **播放列表、分级功耗防护与进程生命周期**：支持顺序 / 随机 / 按时段自动轮换壁纸（固定间隔或解锁切换）、按 `lowCompute` / `lowMemory` 正交维度进行设备性能分级、后台隐藏温态保持与非破坏性内存回收（回桌面零延迟）、结合系统 `ThermalStatus` / 电池温度迟滞与 ≤ 20% 未充电低电量的渐进降帧策略（高压下保持 30 fps 保底，并提供「始终保持帧率」开关按需关闭）、按需启停音频频谱采集、锁屏自动暂停、系统与小米 / 华为 / 荣耀省电模式自动冻结解码及崩溃自恢复保护；同时通过 `DedicatedProcessLifecycle`（`:scene` / `:scene_preview` / `:scene_bake` 组件销毁后 1.5 秒自动退出）与 `MainProcessIdleExit`（主 UI 进程后台无活跃任务自动退出）回收闲置内存，`:wallpaper` 进程保持常驻不受影响。

### 2. 离线视频烘焙（`:scene_bake`）

- **`scene` 全画质零拷贝流水线烘焙**：离线场景烘焙与低内存实时运行降级策略解耦，始终以完整画质（HDR、MSAA、完整粒子与纹理）导出；默认启用 Vulkan → `AHardwareBuffer` / `EGLImage` / `SYNC_FD` → `MediaCodec` 双线程零拷贝渲染与编码流水线（不可用时自动回退至双缓冲流水线 CPU 读回与 GPU HDR→SDR 下变换）；结合原生批量预热、并行编码器启动、共享着色器/管线缓存（预预处理 SPIR-V 磁盘缓存 + 多阶段并行编译 + 持久化描述符集）、多线程软件 BC1/2/3 解码及空音轨自动禁用。
- **`web` 流水线烘焙与音频捕获**：通过预对齐 VirtualDisplay/SurfaceTexture 几何尺寸避免过采样、优化信元窗口的虚拟时钟流控重叠 Chromium 渲染与硬件编码、基于脏帧检测零等待复用静态画面并批量执行预热；支持无音频网页快速跳过音频链路，以及性能满足时直接单遍实时捕获音视频（48 kHz 立体声 AAC 批处理）。
- **`video` SDR 离线烘焙与无损快速封装**：通过 `VideoWallpaperBaker` 与 `VideoBakeProbe` 支持将视频壁纸离线烘焙为标准 BT.709 SDR MP4，内置两级 HDR10 / HLG / 杜比视界（Dolby Vision）色调映射、AAC 音轨直通、覆盖 8-bit SDR H.264 与 HEVC 的无损快速封装通道及独立解码喂帧线程，支持完整源时长或自定义截取时长。
- **异步编码管线、可选 HEVC 与灵活参数配置**：统一由 `Mp4BakeEncoder` 提供异步 `MediaCodec` 回调编码与独立复用线程（零 B 帧、保留运行速率提示、异步预览写入）；在支持硬件 HEVC 编码的设备上提供可选 **HEVC (H.265)** 输出（默认 H.264，异常自动回退）；当硬件编码器受宏块或面积上限拒绝目标竖屏尺寸时自动二分缩放并回显最终输出分辨率；提供 **「原生分辨率（Native）」**、`720p` / `1080p` 与自定义宽高（`256–3840`，短边 `≤ 2160`）、`24 / 30 / 60 fps`、预设/完整/自定义时长（`3–300` 秒）与预热时长（`0–60` 秒）。
- **实时裁剪对齐预览**：通过 `ScenePreviewService`（`:scene_preview` 进程 `SharedMemory` 零拷贝直写双缓冲）与自适应双栏 Compose 对齐组件实时拖拽/滑块调整裁切范围；可选「烘焙完成后自动设为桌面壁纸」。

### 3. 创意工坊、四队列管理、批量操作与无线传输

- **Steam 创意工坊、作者搜索与动态预览**：支持关键词 / 标签 / 类型 / 分级 / 排序筛选、可收起搜索栏与专用**「壁纸 / 作者」分段搜索**（含作者资料卡片、17 位 Steam ID 直查与登录后自动刷新）、详情与侧栏内嵌**局部无闪烁评论翻页**、乐观翻页即时响应（翻页保持右侧预览面板不收回）、滚动页码条，以及相册/文件本地视频导入；支持可见范围内（露出高度 ≥ 50%）动态 GIF/WebP 封面同时播放（上限 20 MB）、按机型分级控制的本机视频列表预览并发数，并可在通用设置中一键开关「列表动态预览」。
- **本机库排序、多选筛选与批量操作**：已下载壁纸支持与工坊一致的多选类型与分级筛选、长按拖拽自定义排列顺序并持久化（`DownloadedLibraryOrder`）；已下载 / 创意工坊 / 已订阅均支持长按或横滑批量连选，通过底部悬浮操作栏（`MiuixBatchActionBar`）一键批量下载、批量转换 MPKG、批量发送到设备或批量离线烘焙（统一参数配置与网页壁纸信任确认）。
- **四条独立并发队列与拖拽调序**：**传输、下载、MPKG 转换、视频烘焙**四条队列独立并发调度，互不阻塞；全新 Miuix Compose 任务队列界面按分类标签汇总进行中大卡、等待组与失败记录，支持**拖动把手或长按拖拽调整同队列等待任务顺序**、置顶优先、暂停/继续/跳过/取消、分片断点续传及按通道清空失败记录。
- **Mirage 设备互传（Peer Sync）与官方 App 无线传输**：通过 mDNS/NSD 局域网发现与扫码配对建立信任关系（SPAKE2-P256 认证、信任代际管理、单次发送限制与忙碌冲突保护），Peer Sync 与官方 App 均支持 **FIFO 队列连续发送**、实时速度/剩余时间展示与可直达队列界面的底部传输条；同时支持场景转换 MPKG（均衡 ¼ / 高质量 ½ / 原尺寸纹理缩放、像素艺术优化）、无损视频 MPKG、`PKGM0014` 视频烘焙封装、Wi-Fi PIN 码或手动 IP（端口 `7889`）发送至官方 App、原文件 `.zip` / `.mpkg` 导出及视频直接保存至相册。

### 4. 平板适配、动效体系、设置布局与 GitHub 自动更新

- **平板与折叠屏自适应 + 物理弹簧动效**：基于 `WindowLayout` 断点提供自适应顶栏、双栏/多栏响应式网格（支持小/中/大卡片密度实时切换与形变动效）、定宽不挤压平滑侧滑筛选栏与右侧完整预览面板（展开/收起时动态锚定卡片像素尺寸不跳变）；统一 `MirageMotion` / `MirageViewMotion` 阻尼谐振子弹簧体系覆盖标签切换、翻页、点击反馈与所有模态弹窗进退场。
- **设置页面分区**：账号与下载 → 壁纸与设备（桌面动态壁纸 `VideoWallpaperSettingsActivity`、Mirage 设备互传 `PeerSyncActivity`、发送到官方 App） → 通用（外观模式、语言、列表动态预览开关、存储管理——支持清理缓存、按壁纸删除或单独删除转换生成的 MPKG） → 软件更新（自动检查更新、接收测试版更新开关、立即检查） → 关于。
- **更新机制（`AppUpdater`）**：优先拉取 `update-feeds` 分支静态 `update.json`（失败时自动回退至 GitHub Releases API），按 `arm64-v8a` / `universal` ABI 筛选安装包并校验 SHA-256 摘要，随后经 `FileProvider` 拉起系统安装器。

---

## 技术架构与工程结构

```text
MirageMobile/
├── .github/
│   ├── actions/setup-android-build/   # CI 与 Release 复用的环境初始化与原生缓存 Composite Action
│   ├── scripts/update_feeds.py        # 带分页的 GitHub Releases 聚合与 update.json 生成脚本
│   └── workflows/
│       ├── ci.yml                     # Android CI（代码规范 + 单测 + Lint + clang-format + APK + 滚动预发布）
│       ├── release.yml                # Tag / 手动触发构建签名 Release 与 Draft 发布
│       └── update-feeds.yml           # Release 发布/编辑时同步 update.json 到 update-feeds 分支
├── buildSrc/                          # Gradle 构建插件任务（:checkCodeStyle、原生头生成、APK 资产裁剪）
├── mirage-common/                     # 跨模块纯 Java 17 公共库（JSON 清洗、SSRF 防护、语言工具与单测）
├── app/                               # 主应用（Compose/Miuix UI、平板自适应、弹簧动效、四队列调度、Peer Sync、MPKG）
│   └── src/
│       ├── main/
│       │   ├── assets/licenses/       # 第三方开源许可文本与 NOTICE.txt
│       │   ├── cpp/                   # 原生 ETC2 / bcdec / LZ4 编解码与免登录原生配置
│       │   ├── kotlin/                # Compose / Miuix 组件、队列/批量栏/翻页/动效与 MirageColors 语义色板
│       │   └── resources/             # 外置 GLSL 兼容性着色器资源（.vert / .frag）
│       └── test/                      # 协议、传输与多选筛选、平板布局与弹簧、排序调序、同步对抗与烘焙分辨率单测
├── scene-engine/                      # 独立 :wallpaper 服务、:scene / :scene_preview 预览与 :scene_bake 离线烘焙引擎
│   ├── native/
│   │   ├── build.sh                   # 编译 libmirage_scene.so（调用 third_party/ 上游依赖）
│   │   ├── cmake/AndroidDeps.cmake    # 接入 Vulkan-Headers 与 freetype 上游子模块
│   │   ├── jni/                       # SceneBridge / SceneBakeBridge / SceneBridgeInternal / LogRedirect
│   │   └── patches/                   # Android 编译适配补丁
│   └── src/
│       ├── main/                      # 多进程壁纸服务、双方向构图预览、设备分级、离线烘焙组件与 web_wallpaper_shim.js
│       └── test/                      # 场景/网页/视频离线烘焙、设备分级、双方向构图、拖拽锁、播放优化与生命周期单测
├── steam-core/                        # Steam 会话、认证、工坊查询与 CDN 分片下载（含双语提示）
└── third_party/
    ├── MirageWallpaper/               # 上游 Mirage Wallpaper 子模块
    ├── Vulkan-Headers/                # 上游 Khronos Vulkan 头文件子模块
    └── freetype/                      # 上游 FreeType 字体库子模块
```

---

## 系统与构建要求

### 运行要求

- **Android 10（API 29）及以上**（原生 `scene` Vulkan 渲染、实时预览与离线场景烘焙需要 **`arm64-v8a`** 且支持 **Vulkan 1.1+** 的设备；`video`、`web`、工坊下载及 MPKG 转换传输同时提供 Universal 安装包）。

### 开发环境

| 依赖 | 版本 / 说明 |
|---|---|
| JDK | 17 或 21 |
| Android SDK Platform | API 35 |
| Android Build Tools | 35.0.0 |
| Android NDK | `27.2.12479018` |
| CMake | `>= 4.3.1`（`CMake` 可通过 `CMAKE_BIN` 指定） |
| Ninja | 用于 `scene-engine/native/build.sh`（可通过 `NINJA_BIN` 指定） |
| `glslangValidator` | 用于 `wavsen` 着色器编译（可通过 `GLSLANG_VALIDATOR` 指定） |
| Gradle Wrapper | `8.11.1` |

---

## 从源码构建

### 1. 克隆仓库并初始化全部子模块

```bash
git clone https://github.com/dawalishi821/MirageMobile.git
cd MirageMobile
git submodule update --init --recursive
```

通过环境变量 `ANDROID_HOME` 或根目录 `local.properties` 配置 Android SDK 路径：

```bash
export ANDROID_HOME=/path/to/android-sdk
```

### 2. 运行代码规范检查、单元测试与 Lint

```bash
./gradlew :checkCodeStyle \
  :mirage-common:test :steam-core:test :scene-engine:testDebugUnitTest :app:testDebugUnitTest \
  :scene-engine:lintDebug :app:lintDebug
```

- **编译器严格模式**：根 [build.gradle](build.gradle) 为所有子模块永久启用 Java `-Xlint:all,-serial,-processing,-classfile,-path -Werror` 与 Kotlin `-Wextra -Werror`。
- **仓库规范门禁（`:checkCodeStyle`）**：由 [CodeStyleCheckTask.groovy](buildSrc/src/main/groovy/cn/mirage/gradle/CodeStyleCheckTask.groovy) 提供（同时挂入 `./gradlew check` 与 CI），离线校验 LF 换行、无 TAB 与尾随空格、文件权限、导入顺序、常量命名、行宽（Java/Kotlin/Groovy ≤ 120、C/C++ ≤ 100）、XML 4 空格缩进、Compose 语义色板、禁止 `!!` / 空 `catch` / 未加花括号的控制语句。
- **C/C++ 格式**：自有 JNI 与 NDK 源码遵循 [.clang-format](.clang-format)（通过 [.clang-format-ignore](.clang-format-ignore) 跳过 `third_party/` 与 vendored 代码），并在 CI 中执行 `clang-format --dry-run --Werror` 校验。

### 3. Debug 构建

```bash
./gradlew :app:assembleDebug
```

产物输出在 `app/build/outputs/apk/debug/`，命名格式为 `Mirage-<versionCode>-<commit>-Android-debug-<abi>.apk`（支持仅构建单架构：`./gradlew :app:assembleDebug -PciArm64Only=true`）。

### 4. Release 构建与签名配置

正式版签名读取 `~/.android/mirage-mobile-helper/signing.properties` 或环境变量 `MIRAGE_SIGNING_PROPERTIES`：

```properties
storeFile=release.keystore
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

```bash
MIRAGE_SIGNING_PROPERTIES=/path/to/signing.properties ./gradlew :app:assembleRelease
```

#### GitHub Actions 自动化构建与发布

仓库内置 [ci.yml](.github/workflows/ci.yml)（推送/PR 到 `main` 时运行 `:checkCodeStyle`、全模块单元测试、Lint、脚本语法与 `clang-format` 检查，生成 `arm64-v8a` / `universal` 的 Debug 与 Release APK Artifacts，并在推送至 `main` 且具备完整签名配置时自动替换发布滚动 `prerelease` 预发布版及 `SHA256SUMS.txt` 并同步 `update-feeds`）、[release.yml](.github/workflows/release.yml)（推送 `v*` 标签或手动触发正式/测试版草稿发布）及 [update-feeds.yml](.github/workflows/update-feeds.yml)（自动维护 `update-feeds` 分支的 `update.json`）。构建时 `versionCode` 默认自动取 Git 提交计数（可通过 `-PmirageVersionCode` 覆盖）。配置好 `SIGNING_STORE_BASE64`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD` 与可选 `DIRECT_WORKSHOP_PROPERTIES` Secrets 即可使用。

> [!IMPORTANT]
> 切勿将签名密钥库、密码、外部下载配置或用户 Steam 凭据提交至仓库；不同签名生成的安装包无法覆盖升级。

---

## 鸣谢与许可证

MirageMobile 的开发得益于以下开源项目：

- **[Mirage Wallpaper](https://github.com/laobamac/MirageWallpaper)** — 上游原生 `SceneRenderer` 场景内核、应用图标与 Wi-Fi 配对协议参考。
- **[Vulkan-Headers](https://github.com/KhronosGroup/Vulkan-Headers)** & **[FreeType](https://gitlab.freedesktop.org/freetype/freetype)** — 原生场景引擎渲染依赖。
- **[miuix](https://github.com/compose-miuix-ui/miuix)** — Compose UI 组件库。
- **[JavaSteam](https://github.com/Longi94/JavaSteam)** — Steam 认证、创意工坊查询与内容下载支持。
- **[pkg2mpkg](app/src/main/assets/licenses/pkg2mpkg-LICENSE.txt)** — 内置着色器兼容规则与 PKG/TEX 转换参考。
- **[bcdec](https://github.com/iOrange/bcdec)** & **[LZ4](https://github.com/lz4/lz4)** — 原生 BC 纹理条带解码与 TEX mip 压缩。

完整开源声明与许可见 [NOTICE.txt](app/src/main/assets/licenses/NOTICE.txt)、[GNU GPL v3.0 协议](app/src/main/assets/licenses/MirageWallpaper-GPL-3.0.txt) 及 [app/src/main/cpp/README.md](app/src/main/cpp/README.md)。MirageMobile 基于 **[GPL-3.0-only](LICENSE)** 协议开源。

> **免责声明**：MirageMobile 是独立开发的第三方开源工具，与 Valve、Steam 或 Wallpaper Engine 官方团队没有任何隶属、授权或赞助关系。
