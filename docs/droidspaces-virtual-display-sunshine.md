# Droidspaces 的 GPU 通路、虚拟屏，以及用 Sunshine 做 GPU 加速串流

> 状态：**调研 + 设计稿，未实现、未上机**。文中每条"事实"都标了来源（仓库路径 / 符号名），
> 推断与建议单独标注。写作时间 2026-12-06。
>
> 结论先行：**虚拟屏可行，而且比想象的干净**——因为 anland 协议的消费侧接口
> `push_dmabufs(fds, buf_info)` 与 Surface / SurfaceFlinger / anland App 完全无关。
> 真正难的不是"虚拟屏"，是**在 Android 上给 Sunshine 找到硬件编码器**：它没有 MediaCodec
> 后端，而 VAAPI 在 Adreno 上不存在。

---

## 1. Droidspaces 是怎么让容器用上 GPU 的

### 1.1 设备节点：只给 render 节点

`ravindu644/Droidspaces-OSS` → `src/hw/gpu.c`。两种模式：

| 模式 | 行为 |
|---|---|
| `--gpu` | 把固定表里的节点镜像进容器的私有 tmpfs `/dev`，**只带 render 节点**（`/dev/dri/renderD*`），因为 render 节点可被多进程共享，而 card 节点需要 DRM master |
| `--hw-access` | 直接把宿主 devtmpfs 原样暴露（含 card 节点），再用同一张表补齐缺失节点 |

扫描目录表（`gpu_scan_dirs`）原文即为：`/dev/dri`(renderD*)、`/dev/nvidia*`、`/dev/video*`、
`/dev/nvidia-caps`、`/dev/mali*`、`/dev/kgsl*`、`/dev/dma_heap`；静态节点另有
`/dev/binder`、`/dev/vndbinder`、`/dev/hwbinder`、`/dev/ion`、`/dev/ashmem` 等。

对我们重要的三条：**`/dev/kgsl-3d0`（Adreno 的 GPU 节点）、`/dev/dma_heap/*`（分配 dma-buf）、
`/dev/video*`（硬件编解码器）都在表里**。

### 1.2 Mesa：走 freedreno/kgsl，不是 DRM

`Goldzxcbug/Droidspaces-rootfs-Desktop-builder` → `scripts/desktops/anland-next.sh` 的
`configure_environment()` 写进 `/etc/environment` 的变量：

```
ANLAND_RUNTIME_DIR=/run/anland
MESA_LOADER_DRIVER_OVERRIDE=kgsl
GALLIUM_DRIVER=kgsl
FD_FORCE_KGSL=1
```

配套的 Mesa 来自 `lfdevs/mesa-for-android-container`（为 PRoot/Chroot/LXC/Droidspaces 构建的
Mesa，含 turnip / freedreno）。也就是说容器里的 GL 是 **freedreno Gallium 直接和
`/dev/kgsl-3d0` 说话**，不经过 DRM/KMS；Vulkan 走 turnip（同样 KGSL 后端）。

这解释了"GPU 调用"的本质：**GPU 是真的宿主 GPU，零模拟**，容器里的合成器（KWin/Mutter/niri）
正常用 EGL/GLES 渲染，驱动把命令提交到 KGSL。

### 1.3 显示：Droidspaces 内嵌了 anland 的 broker，但消费端仍是 App

`src/android/anland/anland.c`（201 行）干的事（据文件头注释与代码）：

- 为**每个容器**生成一个宿主侧 socket，路径在 `<workspace>/Net/<name>.asock`；
- 用 `ds_spawn_daemon` fork 出一个常驻进程跑 anland 的 `libdisplay_daemon` epoll 循环；
- 把 socket bind-mount 到容器的 `/run/display.sock`（post-pivot）；
- 容器内的 **patched KWin 作为 producer** 连 `/run/display.sock`。

**关键一句（原文）**：

> The Android consumer app connects to the same socket (via its root fd-helper) and a
> patched KWin ("producer") inside the container connects to /run/display.sock; the
> daemon just brokers their handshake.

所以 Droidspaces 并没有解决"必须开 App"：**App 就是消费端**，它提供 buffer 队列（来自
`SurfaceView` 的 `ANativeWindow`），帧最终交给 SurfaceFlinger 上屏。

`Goldzxcbug/Droidspaces-rootfs-Desktop-builder` → `docs/zh/桌面与Anland.md` 也印证了这个流程：
装 `virtual-drm-daemon.zip`（Magisk 模块）+ `app-debug.apk`，容器开硬件访问/特权/`nocaps`/
`noseccomp`，绑定挂载 `/data/local/tmp/display_daemon.sock → /run/display.sock`。

---

## 2. 为什么"虚拟屏"这件事可以做到（协议层面的依据）

anland 的消费侧就是 `libdisplay_consumer`，我读过它的全部对外接口。**它是纯 POSIX C**
（只 include `errno/fcntl/poll/pthread/stdatomic/stdlib/string/sys-eventfd/mman/socket/time/unistd`，
全文**没有任何** `android/`、`ANativeWindow`、`AHardwareBuffer`、`__android_log` 符号）。

契约只有五个调用：

```c
int  set_screen_info(ctx, uint32_t w, uint32_t h, uint32_t format, uint32_t refresh);
int  push_dmabufs(ctx, const int *fds, const struct buf_info *infos, int count);
int  select_dmabuf(ctx, int idx);          /* 把 idx 写到共享 memfd，eventfd 通知 producer */
int  wait_render_done(ctx, int stop_fd, int *fence_fd); /* 收回 render fence */
int  refresh_done(ctx);                    /* = wait_render_done(ctx, -1, &fd) */
```

`struct buf_info` 只有 `{stride, width, height, format, modifier, offset}`；
buffer 本体是**调用方给的 dma-buf fd**，经 `send_fds`（SCM_RIGHTS）传给 daemon。
另有 `display_event {id, refresh_mhz, width, height, action, format, announcement}` 支持
ADD/UPDATE/REMOVE 多显示器，`DISPLAY_DIRECT_FDS` 是 4 个 fd 的直连通道（ready eventfd、
fence peer、data peer、index memfd）。

**推论（这是整篇的地基）**：消费端只需要满足三件事——
① 有几个 dma-buf fd；② 有 `buf_info`；③ 能跑 select → 等 fence → 还 buffer 的循环。
它**不需要** Surface、不需要 ANativeWindow、不需要 SurfaceFlinger、不需要 App 进程。
现有 App 之所以必需，纯粹是因为**没人实现这个最小消费端**。

顺带说明现有实现的位置关系：`native_consumer.c` 里 `ANativeWindow_fromSurface` → 
`dequeueBuffer` → 渲染 → `queueBuffer`，buffer 由 SurfaceFlinger 的 BufferQueue 分配。
daemon 侧（`libdisplay_daemon` / `daemon/daemon.c`）**完全没有 gralloc / GraphicBuffer /
AHardwareBuffer**，它只转发 fd。所以"buffer 由谁分配"是纯粹的消费端选择。

---

## 3. 虚拟屏的三种做法（含否掉的）

### 方案 A（推荐）：写一个 headless sink 进程，自己分配 dma-buf，自己当消费端

```
容器内合成器 (KWin/Mutter/niri, GPU=KGSL)
        │  渲染进 dmabuf（GPU 直接写显存）
        ▼
/run/display.sock  ←→  anland display_daemon（仅转发 fd，无改动）
        ▲
        │  push_dmabufs(fds) / select / wait_render_done
   headless sink（新，~300 行 C，链接 libdisplay_consumer）
        │  1) 分配 buffer：AHardwareBuffer_allocate(USAGE_GPU_*) 或 libdmabufheap
        │  2) 不出屏：永远不 queueBuffer 到 SurfaceFlinger
        ▼
   [编码侧]  WebRTC(libwebrtc+MediaCodec)  或  Sunshine(自定义采集后端)
```

要点：

- **sink 必须以 root 身份连 broker**。Droidspaces 内嵌的那份 broker 不是上游原样：
  `src/android/anland/display_daemon.c` 加了角色认证——consumer 要求 `SO_PEERCRED.uid == 0`
  （原文理由：App 通过 su helper 递 fd 后 helper 就退出了，只能校验 uid，查不了 pid），
  producer 要求 PID namespace 与守护进程不同（`peer_in_container()`）。普通用户身份的 sink 会被丢弃。
  更麻烦的是：**如果 sink 跑在容器里并想当 consumer，uid 检查在容器 namespace 里未必是 0**，
  需要实测；否则只能把 sink 放 Android 侧（root daemon，和现有 `virtual-drm-daemon` 同级）。
- **同一时刻只有一个 consumer、一个 producer**（`ctx->consumer` / `ctx->producer` 单实例，
  单线程 epoll）。想同时喂 WebRTC 和 Sunshine，必须在 sink 内部做 tee（一份 dma-buf 给两个
  编码器），不能开两个消费端。
- **buffer 分配**用 `AHardwareBuffer_allocate`（NDK 公开 API，走平台 gralloc，能带 UBWC，
  这对 KGSL 渲染性能重要）或 `libdmabufheap`；导出 fd 用 native_handle（私有但稳定）。
  直接 `open("/dev/dma_heap/system")` + `DMA_HEAP_IOCTL_ALLOC` 也能拿到 fd，**但没有 UBWC**，
  Adreno 渲染会退回非压缩路径，帧率会掉——只在探测阶段用作兜底。
- **可编译性已验证（不是推演）**：用本仓库现成的 NDK r29 clang 交叉编译
  `libdisplay_consumer/display_consumer.c`：
  - `aarch64-linux-android30-clang -O2 -Wall -Wextra` → **通过，无警告**，导出
    `create_display_ctx_direct` / `connect_to_deamon*` / `push_dmabufs` 等全套符号；
  - `aarch64-linux-android29-clang` → **失败**：`memfd_create` 未声明。原因是 bionic 的
    `sys/mman.h` 用 `__BIONIC_AVAILABILITY_GUARD(30)` 把它锁在 API 30 以上
    （另需 `_GNU_SOURCE`，clang 的 gnu* 模式默认给）。
  → **sink 的 minSdk 必须 ≥ 30**，与本 App 一致（`app/build.gradle` 里就是 `minSdk 30`）。
- **sink 放哪里**：libdisplay_consumer 是可移植的，所以 sink 可以放 Android 侧（root daemon），
  也可以放容器里（但受上面 uid 检查约束）。放 Android 侧的好处是能直接调 MediaCodec；
  放容器里的好处是能和 Sunshine 同进程，且不需要额外的跨 ABI 桥。
- **不需要 App、不需要亮屏、不需要 SurfaceFlinger**：帧从不进 BufferQueue，屏幕是否点亮、
  App 是否在前台都不影响。这是用户要的"虚拟屏"。
- 分辨率/刷新率由 sink 的 `set_screen_info()` 决定，与手机物理屏解耦（可以做 1080p/1440p 任意档）。

### 方案 B：让合成器出 headless 输出，用 wlroots screencopy 抓

只对 wlroots 系（niri/hyprland/mango）可行；KWin/Mutter 没有 `wlr-screencopy`。
而且这条路**绕开了 anland**（不经过 anland 的 buffer），等于另起一套，与"在 anland 上显示"
的目标冲突。可作为**旁路验证**手段，不作主路径。

### 方案 C：造一个虚拟 DRM 连接器（vkms）

`vkms` 是 Linux 的虚拟 KMS 驱动，Android 内核基本不带，且需要自定义内核 +
Droidspaces 的内核补丁链（`Goldzxcbug/Droidspaces_Kernel_patch` 里没有 vkms）。
Sunshine 的 `kmsgrab` 需要真实 CRTC/plane。**结论：不可行，不要在这上面花时间。**

---

## 4. Sunshine 接入：采集好办，编码是硬骨头

### 4.1 采集侧

Sunshine 的采集是插件式的：`src/platform/common.h` 里 `platf::display_t` 要求实现
`capture(push_captured_image_cb, pull_free_image_cb, &cursor)`，图像类型是 `platf::img_t`。
Linux 现有后端（`src/platform/linux/`）：`kmsgrab`(DRM plane)、`wlgrab`(wlr-screencopy)、
`x11grab`、`portalgrab`+`pipewire`。

**没有一个能用**：我们既没有 DRM 连接器（方案 C 否掉），也没有 wlroots 合成器（KWin/Mutter）。
所以要写 **`src/platform/linux/anlandgrab.cpp`**：实现 `platf::display_t`，内部就是方案 A 的
sink 循环，`img_t` 包装 dma-buf，`alloc_img` 从池里取，`capture()` 阻塞在 `wait_render_done`。
图像生命周期天然对齐：`pull_free_image_cb` ↔ `select_dmabuf`，`push_captured_image_cb` ↔
`refresh_done`。

### 4.2 编码侧（真问题）

Sunshine 在 Linux 的编码器只有四种（README 的 capture→encoding 兼容表 + `src/platform/linux/`）：
**VAAPI（AMD/Intel）、Vulkan Video、NVENC(CUDA)、Software(x264)**。逐一对 Adreno + Android 判定：

| 编码器 | 在 Adreno/Android 上的可行性 |
|---|---|
| VAAPI | ✗ 需要 VA driver。Adreno 没有；`libva-v4l2-request` 只覆盖 Hantro/RPi 这类 stateless 硬编，不适用 |
| NVENC/CUDA | ✗ 无 NVIDIA |
| Software x264 | ✓ 能跑但那是 **CPU 编码**，而且 Sunshine 的 software 路径会把帧从 GPU 拉回 RAM（`avcodec_software_encode_device_t::convert` 要 `img_t->data`），1080p60 中端 SoC 直接跪 |
| Vulkan Video | **待探测**。`vulkan_encode.cpp` 支持 H264/HEVC/AV1，且已经具备 `VK_EXT_image_drm_format_modifier` 的 dma-buf 导入能力（`get_supported_capture_modifiers()`）。若设备驱动暴露 `VK_KHR_video_encode_h264/hevc`，这就是**零拷贝 GPU 编码，不用改编码器** |
| MediaCodec | ✗ **Sunshine 根本没有这个后端**。而它才是 Android 上唯一保证存在的硬编路径 |

所以"Sunshine + GPU 加速"成立的条件是二者之一：

1. **设备支持 Vulkan Video encode** → 只需写采集后端（4.1），零拷贝全 GPU，工作量中等；
2. **不支持** → 必须新增 MediaCodec 后端，而这里有个跨 ABI 的坎：

> Sunshine 跑在容器里（glibc，Droidspaces 容器），而 MediaCodec 是 `libmediandk`（bionic）。
> glibc 进程无法链接 `libmediandk.so`。

两个绕法：
- **编码 helper（推荐）**：Android 侧 bionic 小进程（NDK 编）持有 `AMediaCodec`（surface 输入），
  从 socket 收 dma-buf fd → EGL 把 dma-buf 画进 codec 的 input Surface（全 GPU）→ 输出 H.264
  AU 回传；容器侧给 Sunshine 加一个"外部编码器"后端，只负责把 AU 塞进它的分包器。
  代价：要动 Sunshine 的 `video.cpp` 编码器抽象（它假设自己编码）。
- **整套搬到 Android 侧**：把 Sunshine 交叉编译成 bionic 可执行（缺 NDK 移植层，工作量最大，
  且 Sunshine 依赖 ffmpeg/libva/libdrm 一堆）。

### 4.3 一个反直觉的结论

**如果目标只是"手机画面推到远端、硬件编码"，我们现在的 libwebrtc 路子已经是硬编了**
（MediaCodec H.264，已在 APK 里验证）。Sunshine 带来的增量是：Moonlight 生态、多客户端、
码率/自适应算法成熟、手柄/输入映射完善——**不是编码加速**。
所以要不要迁移到 Sunshine，取决于你要不要 Moonlight 那套客户端体验；性能上不迁移反而更省事。

本设计的取舍：**虚拟屏先做（对两条路都有用），Sunshine 后做（取决于探测结果）**。

---

## 5. 目标架构（推荐路径）

```
┌─ 容器 (Droidspaces LXC, glibc) ─────────────────────────────┐
│  KDE/GNOME/niri ──EGL/KGSL──► 渲染进 anland 提供的 dmabuf    │
│        │                                                    │
│        └── producer 连 /run/display.sock ─────────┐          │
│                                                   │          │
│  [可选] Sunshine + anlandgrab 采集后端 ◄──────────┼──┐      │
└───────────────────────────────────────────────────┼──┼──────┘
                                                     │  │
┌─ Android (bionic) ─────────────────────────────────▼──┴──────┐
│  display_daemon（仅转发 fd，零改动）                          │
│        ▲                                                     │
│        │ push_dmabufs / select / wait_render_done            │
│  headless sink（新）：AHardwareBuffer 分配 → 永不上屏          │
│        │                                                     │
│        ├─► 编码 A：libwebrtc + MediaCodec（已有，硬件）        │
│        └─► 编码 B：MediaCodec helper（NDK，surface 输入）      │
└──────────────────────────────────────────────────────────────┘
```

时间轴（一帧）：producer 渲染完 → 发 render fence（sync_file fd）→ sink `wait_render_done`
拿到 fence → `poll(fence)` 等到 GPU 写完 → 把 dma-buf 交给编码器（EGLImage/VkImage，
**不经过 CPU**）→ 编码完 `refresh_done()` 还 buffer → producer 可再次渲染该 buffer。

fence 必须真的等：不等就会编码到半张图（撕裂/花屏），这是这类零拷贝管线最常见的 bug。

---

## 6. 分阶段计划与验收

**P0 设备探测（不改代码，先定路线）**
`tools/probe-device.sh`（已入库）：收集 GPU 节点、dma_heap、Vulkan Video 扩展、
MediaCodec 编码器列表、Sunshine 依赖、anland socket。验收：明确 Vulkan Video 是否可用 →
决定 P3a / P3b。

**P1 headless sink（核心，独立可用）**
新增 `consumers/headless/`，链接 `libdisplay_consumer`，实现上述循环，帧先"丢弃 + 统计"
（验证 buffer 轮转与 fence 语义），再接到现有 libwebrtc。
验收：不开 anland App、不亮屏，`captured` 稳定增长、`fence 超时=0`、无花屏；
分辨率可改（例如 1920×1080@60）而物理屏不变。

**P2 接 WebRTC（复用已完成的编码路径）**
验收：浏览器看到画面，触摸/键盘经既有 DataChannel 注入，与现在行为一致但**不需要 App 窗口**。

**P3a 若 Vulkan Video 可用**：写 `anlandgrab.cpp` 采集后端，交给 Sunshine 的 `vulkan_encode`。
验收：Moonlight 连上，`vulkaninfo` 侧看到硬件编码会话，CPU 占用显著低于 x264。

**P3b 否则**：Android 侧 MediaCodec helper（socket 收 dmabuf、surface 输入、回 AU）+ Sunshine
外部编码器后端。工作量最大，收益是 Moonlight 生态。

---

## 7. 风险与未验证项

1. **`AHardwareBuffer` 的 fd 导出**属私有接口（native_handle），Android 大版本间可能变；
   兜底是 `libdmabufheap` → `DMA_HEAP_IOCTL_ALLOC`（公开 ioctl），代价是失去 UBWC。
2. **UBWC/压缩格式**：若 sink 用非 UBWC buffer，KGSL 渲染性能下降；`buf_info.modifier`
   必须如实填（当前 App 路径是 SurfaceFlinger 分配，天然正确）。
3. **KGSL 能否把 sink 分配的 buffer 当渲染目标**：App 路径证明了"Android 分配 → 容器
   freedreno 导入"可行；反向（容器分配 → sink 导入）未验证，但 dma-buf 语义上对称。
4. **Sunshine 没有虚拟显示器概念**：它从 KMS 枚举"显示器"，自定义后端要一并解决
   `display_t` 的尺寸/刷新率上报（`display->width/height/logical_*`），否则 Moonlight 端
   分辨率/触控映射会错。这是 P3 的隐藏工作量。
5. **多客户端/多 sink**：daemon 目前是"一个消费端"模型（`select_dmabuf` 单事件循环）。
   要让 WebRTC 与 Sunshine 并存，需要在 sink 内部做 tee（一份 dma-buf 给两个编码器），
   而不是开两个消费端。
6. **HDR**：现有 WebRTC 路径对 10bit 直接跳过；Sunshine 的 Vulkan/VAAPI 路径对 10bit 有
   自己的处理，`buf_info.format` 要映射到 DRM fourcc。
7. **握手 fd 数量两版不一致**（写 sink 前必须核对）：上游 `display_daemon.c` 接受
   `fd_count >= MAX_FDS - 1`（=4，正好是 `DISPLAY_DIRECT_FDS` 的 4 个直连 fd），而
   Droidspaces 内嵌版 `deposit()` 要求 `nfds == MAX_FDS`（=5，否则打印
   "consumer hello with N fds, expected 5: ignored" 并丢弃）。sink 要按**实际连的
   哪个 broker** 对齐，不能照抄一种。这条我没在设备上验证过，属于阅读代码得出的疑点。
8. 全部未上机。以上每条判断都基于源码阅读，不是实测。

---

## 8. 参考（可复核）

- `ravindu644/Droidspaces-OSS`：`src/hw/gpu.c`（节点表/两种模式）、
  `src/android/anland/anland.c`（per-container broker）、`src/android/virgl.c`（VirGL 备选）、
  `src/android/x11.c`（Termux:X11 备选）
- `Goldzxcbug/Droidspaces-rootfs-Desktop-builder`：`docs/zh/桌面与Anland.md`（宿主端准备步骤）、
  `scripts/desktops/anland-next.sh`（kgsl 环境变量）、`scripts/lib/anland-build.sh`（包分发）
- `lfdevs/mesa-for-android-container`：容器内 Mesa（freedreno/turnip）
- `LizardByte/Sunshine`：`src/platform/common.h`（`display_t` 契约）、
  `src/platform/linux/{kmsgrab,wlgrab,x11grab,portalgrab,pipewire}.cpp`（采集）、
  `src/platform/linux/{vaapi,vulkan_encode}.cpp`（编码）、README 的兼容表
- 本仓库：`libdisplay_consumer/display_consumer.c`（消费侧契约）、`common/protocol.h`（buf_info/
  display_event/AUDIO_MSG_*）、`consumers/anland_v5/android_consumer/app/src/main/jni/
  native_consumer.c`（现有 App 路径的 dequeue/queue 循环）
