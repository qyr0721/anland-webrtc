# AGENTS.md — 接手本仓库先读这里

本仓库是 `SuperTurtleDev/anland`（Android Wayland 宿主）的魔改分支：**把 Android 消费者
的画面以 WebRTC 推给浏览器观看**（EGL tap on dma-buf + libwebrtc + 网页观看端 + DataChannel
回传输入）。

仓库地址：`https://github.com/qyr0721/anland-webrtc`（公开，**无需凭据即可克隆/读取**）。
基线是上游 commit `457a396`，上游完整历史都在，可随时 rebase。

> **你要读的唯一长文档是 [`HANDOFF.md`](HANDOFF.md)**（约 500 行：施工账、逐文件规则、
> 已验证/未验证清单、错误预案、待办）。本文件只负责让你别走错第一步。

## 现在是什么状态

**两条路，别走错：**

| 路线 | 状态 |
|---|---|
| **A. 容器内端点（现在的主线）** | **已跑通真机**：容器里 KWin → C sink（自分配 dma-buf、mmap 读帧、RGBA→I420）→ `/dev/shm` 环 → aiortc → 浏览器；输入走 DataChannel → `push_input_event` 回 KWin。见 [`docs/container-webrtc.md`](docs/container-webrtc.md)。代码在 `container/`，**不需要 EGL，也不需要 uinput**。 |
| B. Android App 内 libwebrtc | 已上机点亮（见 `HANDOFF.md` §真机实测），但**手机开热点时不可用**：`wlan2` 被标 `LOCAL_NETWORK`，libwebrtc 的 NetworkMonitor 不给它候选，ICE 永远 checking。这是路线 A 存在的原因。 |

路线 A 的构成：

| 文件 | 职责 |
|---|---|
| `container/anland_sink.c` | headless consumer：`/dev/dma_heap/system` 分配 buffer、`select_dmabuf`/`wait_render_done`、mmap 读像素、I420 转换、shm 发布、输入桥（`push_input_event`） |
| `container/frame_source.py` | shm 环读端，包成 aiortc `VideoStreamTrack`（最新帧胜出） |
| `container/rtc_sender.py` | 信令 + PeerConnection + 输入翻译（DataChannel JSON → 文本行 → sink） |
| `container/viewer.html` | 观看页：H.264 优先、object-fit contain 的坐标归一化、evdev 键表、指针/滚轮/键盘 |
| `container/start.sh` / `anland-*.service` | 容器内 systemd 启动（sink 与 sender 分开，sink 必须活过观看端） |
| `container/host-net.sh` | 宿主 DNAT + 策略路由（**重启即失，需重跑**） |
| `container/client_test.py` | 容器内自测：不依赖浏览器就能验证发送端 |


## 两步把工程恢复到能编译（Windows 检出必做）

```bash
```bash
git clone https://github.com/qyr0721/anland-webrtc.git && cd anland-webrtc

# 1. 还原 167 个符号链接。仓库里有 167 个 mode=120000 条目，Windows 检出会写成文本文件，
#    导致 CMake 报「找不到 display_consumer.c / protocol.h」——报错不指向真因。
sh tools/fix-symlinks.sh

# 2. 编译（local.properties 缺省时脚本会自动生成，见下）
sh tools/build-env-i.sh :app:assemblePlainRelease
```

`tools/build-env-i.sh` 不是可选封装：

- 当前环境变量合计约 30KB，贴着 Windows 32KB 上限，直接跑 `gradle` 会让 AGP 调 cmake/ninja
  时报 **`xargs: environment is too large for exec`**；同理脚本里不能用 `xargs`（它自己也会挂）。
- 它会按 `ANLAND_TOOLCHAIN` / `JAVA_HOME` / `ANDROID_HOME` 推导路径，并在缺少
  `local.properties` 时自动生成（用 `cygpath -m` 的正斜杠形式）。
  **别手敲 `sdk.dir=C:\...`**：`.properties` 里反斜杠是转义符，`\U` 会被当 Unicode 转义，
  Gradle 随即报「文件名、目录名或卷标语法不正确」，报错完全不指向真因。

## 硬规则（违反会白跑几小时）

1. **不要凭记忆写 `org.webrtc.*` API**。用 `tools/javap.py` 直接读 AAR 的 `classes.jar`：
   `python tools/javap.py <aar-or-classes.jar> PeerConnection`。这次就是这么发现
   `setRemoteDescription` 参数顺序是 `(SdpObserver, SessionDescription)`（我原先记反了，
   一直以为是「已核对」，直到编译器报错）。
2. **不要动 wire 协议**：`common/protocol.h`、`libdisplay_producer/anland_device.h`。
   本次一个字节没改，所有输入都已映射到既有记录类型。
3. **不要改 `producers/*`**：改动要在「任意 producer 后端都能用」的边界内。
4. **不要在 Windows 上 `git checkout -- .`**：会顺带丢弃所有未提交修改（踩过）。
   要重建链接用 `tools/fix-symlinks.sh`，它只动 symlink 路径。
5. **旋转必须两处一起改**：捕获面尺寸交换（`WebRtcExporter.surfaceWidth/Height`）+ 触摸
   坐标逆映射（`RemoteInput`）。只改一处 → 竖屏画面压扁或点不到。
   注意 `buffer_turns = -1` 表示「无变换」，`-1 & 3` 会错成 270°。

## 代码地图

| 文件 | 职责 |
|---|---|
| `jni/webrtc_tap.c` `.h` | 捕获核心：EGL 上下文、dma-buf→EGLImage、旋转着色器、present 到 SurfaceTexture、帧率闸门 |
| `jni/native_consumer.c` | 在 `queueBuffer` **之前**插入捕获（`dup` render fence 自己等，8ms 上限，超时只丢该帧） |
| `java/.../webrtc/WebRtcExporter.java` | PeerConnection / SDP / 码率 / 生命周期 |
| `java/.../webrtc/DisplayCapturer.java` | `VideoCapturer` 实现，按外部推来的帧喂 libwebrtc |
| `java/.../webrtc/SignalingServer.java` | HTTP 信令 + 令牌 + 观看页下发 |
| `java/.../webrtc/RemoteInput.java` | DataChannel → `push_input_event`（触摸/按键/滚轮/文本） |
| `java/.../webrtc/WebRtcStreamManager.java` | 单例，跟随显示启停与几何变化 |
| `res/raw/anland_viewer.html` | 浏览器观看端（H.264 优先、坐标归一化、evdev 键表、统计） |
| `doc/WebRTC_zh.md` | 架构与使用说明 |

## 下一步（按优先级）

0. **已在真机跑通**，先读 [`docs/verification.md`](docs/verification.md) §9（首轮：
   抓帧/编码/信令全通，`EGLImage` 导入跨进程 dma-buf **可行**）与 §10（后台/熄屏
   持续串流、连接确定性）。实测 2640×1216 / 41–49fps / 2–4 Mbps。
   装 APK 后开「WebRTC 串流」，页面会自己显示**手机侧可达地址**与串流状态；
   卡住时先看页面提示，再看日志：
   ```bash
   adb logcat -s AnlandWebRtcTap AnlandRtc AnlandRtcSignal AnlandRtcSink AnlandRtcService
   ```
1. **输入回传实测**（唯一没有上机验证的功能面）：鼠标/键盘经 DataChannel 回容器。
2. **虚拟屏 / headless sink**（Droidspaces + Sunshine 方向）——**已拆到独立仓库**：
   <https://github.com/qyr0721/droidspaces-research>。本仓库只做 anland 消费端推流，
   那边的产物（容器内桌面由 Sunshine 抓取）不在这里，避免两套东西混在一起。
   三句话结论：
   - **虚拟屏不用造**：`kwin_wayland --anland` 是 KWin 的一个独立平台后端
     （`producers/kde/anland_backend/`，surfaceless EGL，无 DRM/KMS），只缺一个 consumer
     提供 dma-buf —— 而 `push_dmabufs` 的缓冲**就是 consumer 自己分配的**（纯 POSIX，无 Surface）。
   - **Sunshine 采集可零代码**：它自带 `kwingrab`（KWin → `zkde_screencast` → PipeWire），
     Sunshine 放容器里原生跑（官方有 aarch64 构建），别想着移植到 bionic。
   - **只有编码是真难点**：VAAPI/Vulkan Video 在 Adreno 上都不成立；正路是 Droidspaces 已经
     镜像进容器的 **Venus V4L2 M2M 编码节点**（`gpu.c` 专门为 ffmpeg `v4l2m2m` 探测 `/dev/video*`）。
     想最快拿到硬件编码，还有路线 D：Android 侧 headless sink + `MediaCodec.createInputSurface()`
     + 现有 libwebrtc，等于把本项目去掉"App 窗口"这一层。
   上机前先跑 `sh tools/probe-device.sh`。
3. 去掉 GPU→CPU 回读：`HardwareVideoEncoderFactory` 开 surface 模式，或 tap 直接画进
   MediaCodec 的 input Surface（连 `DisplayCapturer` 都可省）。性能上最大的一笔。
4. STUN/TURN：`RTCConfiguration.iceServers`。现在只走 LAN host candidate。
5. 守护进程侧出口（`--webrtc-server` 的等价物）：窗口关掉也能推、支持多观看端。
   代价是要动 daemon，脱离「只改一个 app」的干净边界。

## 其它

- 基座与协议：`README.md` / `README_zh.md`（上游原文）、`doc/`。
- 上游基线 commit `457a396`，**保留完整历史**，可直接 rebase 到新版上游。
- 许可证 GPL-3.0，衍生分发需保持。
