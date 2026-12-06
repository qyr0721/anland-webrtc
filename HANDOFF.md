# 交接文档：anland + WebRTC 串流

> 本文件是给**下一个接手的 AI 或人**的唯一入口。仓库里其他中文文档
> （`doc/WebRTC_zh.md`）是给使用者看的功能说明，这里是给改代码的人看的施工账。
>
> 阅读顺序：§0 → §5（现状与风险）→ §10（下一步）。其余按需查。

---

## 0. 一分钟摘要

**任务**：给开源 Android Wayland 宿主 `anland` 加上「把画面以 WebRTC 方式传输」的能力，
实现形态参考 `DroidVM`。

**已做**：完整实现已提交（19 个文件，+2955/−4 行），**并已在本机编译通过**：
`BUILD SUCCESSFUL`，产出 `app-plain-release-unsigned.apk`（6.4MB，arm64-v8a），
已核验 APK 内含 13 个串流类、`Java_com_anland_consumer_Native_nativeWebRtc*` 4 个原生符号、
观看页资源与 `INTERNET`/`ACCESS_NETWORK_STATE` 权限。

**现状**：**已在真机跑通**（OnePlus PKX110 / Android 17 / Droidspaces `ubuntu2` 容器）。
端到端实测 2640×1216 / 41–49fps / 2–4 Mbps / RTT 5–8ms；容器里的 KDE 桌面由
`kwin_wayland --anland` 渲染进 consumer 的 dma-buf，硬件 H.264 编码后由浏览器解码。
`EGLImage` 从跨进程 dma-buf 导入**可行**（`errors` 恒 0），§5.3① 的三级预案不需要了。

**已完成并在真机验证的**：抓帧（含"无 fence"这条路径）、硬件编码、信令与观看页、
后台/熄屏持续串流（前台服务 + 离屏画布）、连接确定性（候选按观众网段裁剪、
ICE-TCP、页面自愈重连）。数字与坑都在 [`docs/verification.md`](docs/verification.md)
§9（首轮）与 §10（后台与确定性）。

**接手第一件事**：读 `docs/verification.md` §9/§10，然后按 §7 装 APK。剩下的功能面
只有**输入回传**（鼠标/键盘经 DataChannel 回容器）没有实测。

**不要做的事**：
- 不要凭记忆写 `org.webrtc.*` 的 API —— 用 `tools/javap.py` 对着 AAR 查（§11.1）。
  本次就是靠编译器抓到了「`setRemoteDescription` 参数顺序是 `(observer, sdp)`」这类错误。
- 不要动 `common/protocol.h` 里的 wire 协议，输入已经能全部映射到既有记录类型。
- 不要删 `.git`：本仓库保留了上游完整历史，rebase 靠它。
- Windows 上构建**必须先解决符号链接**（§6.3），否则 CMake 直接报找不到源文件。

---

## 1. 任务前提：DroidVM 的经验能借鉴什么、不能借鉴什么

原始需求写的是「参考 droidvm」。**实际读代码后的结论：DroidVM 的 Android 端没有 WebRTC。**

| 事实 | 位置 |
|---|---|
| Android 端只有 `WebrtcShareDialog`，向守护进程要 `vm_webrtc_info`，拿到 `http://host:port/?token=` 后**只是弹窗让人复制链接** | `DroidVM/app/.../ui/vm/display/webrtc/WebrtcShareDialog.java` |
| 真正的端点由 **crosvm** 提供：启动参数 `--webrtc-server host:port,token=…` | `DroidVM-Daemon/vm/crosvm_command.cpp` |
| crosvm 自带：一页浏览器观看端、硬件 H.264/H.265 编码、输入经 DataChannel 回到设备 | crosvm 上游功能 |

所以「参考 DroidVM」可参考的是**形态**（端点 + 网页观看端 + DataChannel 回传输入 +
链接带 token），不是代码。anland 与 DroidVM 的画面归属完全不同：

- DroidVM：帧在 VMM 进程内，crosvm 自己就能多接一个出口。
- anland：容器里的合成器把帧渲染进**消费者自己 Surface 的 dma-buf**，消费者把 buffer
  直接交回 SurfaceFlinger，**全程不读一个像素**。帧不在任何「可以顺手接一条线」的地方。

因此挂载点必须自己找，结论见 §3。

---

## 2. 本仓库是什么

- 仓库：`https://github.com/qyr0721/anland-webrtc`（**公开**，分支 `main`，无需凭据即可克隆）
- 基座：`https://github.com/SuperTurtleDev/anland`，GPL-3.0，**基线 commit `457a396`**
  （`Merge pull request #151 from Goldzxcbug/Gold`）。
- 提交历史：`457a396`（上游，完整历史都在）→ `feat(consumer): 把画面以 WebRTC 串流输出`
  → `docs: 交接文档…`。
- 也就是说：**`git diff 457a396 HEAD` 就是全部改动**（28 个文件），可以随时 rebase 到上游新版本。

```bash
git clone https://github.com/qyr0721/anland-webrtc.git    # 公开仓库，无需凭据
git diff --stat 457a396 HEAD
```

```
HANDOFF.md                 ← 本文件
README.md                  ← 上游原文 + 顶部加了指向本文件的一段
doc/WebRTC_zh.md           ← 功能/使用说明（给使用者）
docs/droidvm-findings.md   ← DroidVM 调研记录（避免重做调研）
docs/verification.md       ← 已做过的核对及其依据、核对方法
patches/0001-anland-webrtc.patch  ← 同一套改动的独立补丁（丢到干净上游上 git apply）
tools/                     ← 本次用到的离线核对脚本（§11）
consumers/anland_v5/android_consumer/  ← 改动全部在这里（外加 doc/ 与 res/）
```

改动**只有** Android 消费者这一个 app：daemon、libdisplay_*、producers 一行没动。

---

## 3. 架构与数据流

```
容器内合成器 (producer: niri / kde / gnome / gamescope …)
   │  dma-buf + render fence
   ▼
display_daemon ──► 消费者 = Anland App (原生 native_consumer.c 渲染循环)
                     ├─ 原路径（不变）：buffer → queueBuffer → SurfaceFlinger（零拷贝，屏幕）
                     └─ 新增 tap（仅在有人看时）：dup(render fence) → 有界等待 ≤8ms
                            → EGLImage(dma-buf) → blit 到本 tap 的 window surface
                            → SurfaceTexture → libwebrtc → MediaCodec H.264
                            → DTLS/SRTP → 浏览器 <video>
                     ◄── DataChannel（JSON 文本行）：触摸/按键/滚轮/文本
                            → Native.sendTouch / sendKey / sendMouseScroll / sendTextInput
                            → 既有 INPUT_TYPE_* 记录 → producer
```

三个关键设计决定，改代码前必须理解：

1. **捕获在 `queueBuffer` 之前**。之后再读会和 producer 渲染下一帧打架。为了不牺牲流水线
   深度，对 render fence 做 `dup` 自己等（原始 fence 照旧交给 SurfaceFlinger）。
2. **不新增协议**。输入全部复用既有 `InputEvent` 记录类型，producer 一行没改，所以任意
   producer 后端都能用。
3. **编码不自己写**。`DefaultVideoEncoderFactory` 会自动选到硬件 MediaCodec H.264；
   ICE/DTLS/SRTP/NACK/TWCC 全交给 libwebrtc（`io.github.webrtc-sdk:android:125.6422.07`）。

---

## 4. 改动清单（逐文件，含「坑在哪」）

### 4.1 原生层（JNI）

| 文件 | 行数 | 作用与注意事项 |
|---|---|---|
| `jni/webrtc_tap.h` | 87 | tap 接口。`struct ANativeWindowBuffer` 用**前向声明**（见 §5.2 坑 A） |
| `jni/webrtc_tap.c` | 570 | 全部 EGL 逻辑：私有 `EGLDisplay`/`EGLContext`、dma-buf→`EGLImageKHR`、OES 纹理、四边形 blit、旋转、`eglPresentationTimeANDROID`、`eglSwapBuffers`、帧率闸门、计数器 |
| `jni/native_consumer.c` | +125 | 渲染循环捕获点；4 个 JNI 入口；`nativeStop` 关闸；`nativeDestroy` 销毁 tap |
| `jni/CMakeLists.txt` | +6 | 编译 `webrtc_tap.c`，链接 `EGL`/`GLESv2`（`android`、`nativewindow` 原有） |

**新增 JNI 入口**（`Native.java` 与 C 侧必须严格一致，签名错就是 `UnsatisfiedLinkError`）：

```c
Java_com_anland_consumer_Native_nativeWebRtcAttach(long handle, jobject surface, int w, int h, int fps)
Java_com_anland_consumer_Native_nativeWebRtcSetEnabled(long handle, jboolean enabled)
Java_com_anland_consumer_Native_nativeWebRtcDetach(long handle)
Java_com_anland_consumer_Native_nativeWebRtcStats(long handle, long[] out)   // captured/skipped/errors
```

**捕获点**在 `native_consumer.c` 渲染循环里，`queue_surface_buffer(...)` **之前**：

```c
if (s->tap && rendered == 1 && webrtc_tap_enabled(s->tap)) {
    int cap_fence = rfence >= 0 ? fcntl(rfence, F_DUPFD_CLOEXEC, 0) : -1;
    if (cap_fence >= 0) {
        if (wait_for_render_fd(s, cap_fence, 8))      // 8ms 上限，超时只丢串流
            webrtc_tap_capture(s->tap, anb, s->buffer_turns, completion_ns);
        else
            webrtc_tap_note_skip(s->tap);
        close(cap_fence);
    } else {
        webrtc_tap_note_skip(s->tap);
    }
}
int queue_rc = queue_surface_buffer(s, anb, rfence, idx, completion_ns);   // 原始 fence 照旧
```

生命周期约定（重要，别改坏）：
- tap 在 `nativeWebRtcAttach` 里创建，**只在 `nativeDestroy` 里销毁**。
- `nativeStop`（重连会走）只 `webrtc_tap_set_enabled(false)`，不销毁 —— 否则每次换
  Surface 都要重建 EGL 状态。
- `MainActivity` 侧：`mNative.stop()` **之前**先 `WebRtcStreamManager.onDisplayStopped()`，
  确保 tap 不会活过 buffer 队列。

### 4.2 Java 层（新包 `com.anland.consumer.webrtc`）

| 文件 | 行数 | 作用与注意事项 |
|---|---|---|
| `WebRtcConfig.java` | 96 | SharedPreferences 读写与默认值；令牌生成 |
| `DisplayCapturer.java` | 122 | 自定义 `VideoCapturer`：帧由 tap 画进它的 Surface，本身不采集 |
| `WebRtcExporter.java` | 534 | PeerConnection 生命周期、SDP（非 trickle）、码率上限、连接态驱动 tap 开关与 fps 闸门、几何跟随 |
| `SignalingServer.java` | 329 | 极简 HTTP：`GET /` 观看页、`GET /api/info`、`POST /api/offer`；令牌常量时间比较 |
| `RemoteInput.java` | 188 | DataChannel → JNI；坐标逆旋转；evdev 键码；滚轮 10 单位/格 |
| `WebRtcStreamManager.java` | 145 | 进程内单例：跟随窗口管线启动/停止、拼访问地址 |
| `res/raw/anland_viewer.html` | 355 | 观看页：无外部依赖、H.264 优先、`object-fit: contain` 坐标归一化、指针锁、evdev 键表、`inbound-rtp` 统计 |

### 4.3 既有文件改动

| 文件 | 改动 |
|---|---|
| `Native.java` | 4 个 native 声明 + 4 个 public 包装方法 |
| `MainActivity.java` | `mNative.start(...)` 之后 `onDisplayStarted(...)`；`stop`/`onDestroy` 前解绑 |
| `SettingsActivity.java` | 新增「WebRTC 串流」区块（开关/端口/码率/帧率/显示地址/重置令牌） |
| `AndroidManifest.xml` | `INTERNET`、`ACCESS_NETWORK_STATE`（原先只有 tracy 变体有网络权限，是个**真 bug**） |
| `app/build.gradle` | `implementation 'io.github.webrtc-sdk:android:125.6422.07'` |
| `values/strings.xml`、`values-zh/strings.xml` | 各 +14 条文案 |

---

## 5. 现状：验证过什么、没验证什么

### 5.1 已验证（有据可查，见 `docs/verification.md`）

| 项 | 怎么验的 |
|---|---|
| libwebrtc 125 的每个 API 签名 | 下载 AAR，解出 `classes.jar`，自写 class 文件解析器逐个打印方法/字段，**不凭记忆** |
| Java 语法 | 全部改过的 `.java` 用 `javalang` 解析通过（含新增 6 个类） |
| `buffer_turns` 语义 | 读 `native_consumer.c` 与 `ANativeWindow_setBuffersTransform` 调用点：`-1` = 无变换，**不能**直接 `& 3`（会算成 270°） |
| 触摸坐标语义 | producer 侧收的是**原始 buffer 像素坐标**；producer 各后端（denial/gamescope/gnome）都按 buffer 尺寸归一化 |
| 触屏 action 编码 | `libdisplay_producer/anland_device.h`：`DOWN=0, UP=1, MOVE=2` |
| 输入编码空间 | 鼠标键 evdev `BTN_LEFT=0x110`、`BTN_RIGHT=0x111`、`BTN_MIDDLE=0x112`；滚轮一格 10 轴单位（与 `ImmersiveMode` 一致）；键盘用**evdev 码**，producer 再 `+8` 给 xkb |
| JNI 名称一致性 | `Native.java` 声明 ↔ `native_consumer.c` 的 `Java_com_anland_consumer_Native_*` 逐个对照 |
| **整个 Java + C 编译通过** | 实测 `gradle :app:assemblePlainRelease` 成功（含 clean 全量重建），产物自检见 §6.4 |

### 5.2 编译期：已通过，实际撞到的问题（全部已修，这是记录不是待办）

第一次真正编译，报错只有 3 个，全在预期之外的地方：

| # | 报错 | 真相 | 修法 |
|---|---|---|---|
| 1 | `不兼容的类型: SessionDescription无法转换为SdpObserver`（两处） | **libwebrtc 的 SDP 方法参数是 `(SdpObserver, SessionDescription)`**，我按 `(sdp, observer)` 写了 | 交换参数。我此前「已对照 AAR 核实」的判断在这条上是**错的** —— 说明静态核对替代不了编译器 |
| 2 | `无法为最终变量encodings分配值` | `RtpParameters.encodings` 是 `final List` | 不再赋新列表，直接 `add()` 到既有列表（空表时才加） |
| 3 | `assigning to ANativeWindow* from incompatible type void` | `ANativeWindow_acquire()` 在 NDK 里**返回 void** | 先 `acquire(window)` 再自己保存指针 |

三条都已提交。**结论：剩下的编译错误风险很低**；`ANativeWindowBuffer` 字段（原以为最可能
出问题的 A 项）反而一次通过，因为 `jni/anw_hidden.h` 是仓库既有私有头，NDK 29 下字段名一致。

仍然只能靠上机发现的（编译期看不到）：

**B. JNI 签名**：`nativeWebRtcAttach` 有 5 个参数（含 `Surface`、`fps`）。若 `Native.java`
与 C 侧参数个数/类型不一致，运行时 `UnsatisfiedLinkError`，不是编译错误。已核对过声明，
但**上机第一件事**仍是确认这条不炸。

**C. Gradle 依赖**：`io.github.webrtc-sdk:android:125.6422.07`（约 40MB，4 个 ABI）。
国内直连 maven central 只有 ~140 KB/s，用镜像见 §6.3。

**D. CMake 链接**：`EGL`、`GLESv2` 已链接，`eglCreateImageKHR` 用 `eglGetProcAddress` 动态取，
链接期无问题（已实测）。

### 5.3 未验证 · 运行期风险（按概率，这是真正会卡住的地方）

**① dma-buf 能否被本进程当 `EGLImage` 导入**（最高风险，必须上机）
buffer 是消费者从**自己的** Surface 队列 dequeue 出来的，理论上同进程 gralloc、可导入。
但导入要求 buffer 的 usage 含 **GPU 采样**（`GRALLOC_USAGE_HW_TEXTURE`）。屏幕用 Surface
的 usage 由 SurfaceFlinger 侧决定，通常含 `HW_COMPOSER|HW_TEXTURE`，但**不能假定**。
- 症状：`AnlandWebRtcTap: eglCreateImageKHR failed 0x3003 (EGL_BAD_PARAMETER)`，串流黑屏、
  `errors` 计数上涨，屏幕**正常**。
- 预案 A：先把 buffer `ANativeWindow_lock` 一次再导入、导入后立刻 unlock（部分驱动要求）。
- 预案 B：不要 EGLImage，退回 CPU 拷贝（`ANativeWindow_lock` → `memcpy` → `toI420()`），
  性能差但能通；先证明链路通再优化。
- 预案 C：改 Surface 的 usage —— 需要在 `MainActivity` 创建 Surface 前后调整，或给
  `SurfaceView` 设 `setZOrderMediaOverlay`/自建 `SurfaceTexture`。

**② 旋转方向**：按顺时针实现（对齐 `NATIVE_WINDOW_TRANSFORM_ROT_90`）。若上机发现画面
转了 90° 但方向反了 → 改 `webrtc_tap.c` 的 `turn_transform()` 矩阵符号，**同时**改
`RemoteInput.toBuffer()` 的逆映射（两处必须镜像）。

**③ 捕获面尺寸**：奇数次旋转时捕获面取交换后的尺寸（竖屏 buffer 2400×1080 → 捕获面
1080×2400），纹理旋转后正好填满。若画面被拉伸/压扁，说明这条没有生效（检查
`surfaceWidth()/surfaceHeight()` 与 `updateGeometry(w,h,turns)` 调用链）。

**④ 编码背压倒灌渲染线程**：帧是通过 `eglSwapBuffers` 交给 SurfaceTexture 的，编码器吃不
下时 swap 会被节流，进而**让手机端渲染线程一起等**（表现为手机掉帧，不是串流单独掉帧）。
已有 fps 闸门（`webrtc_tap_set_max_fps`，取设置里的帧率）。真机掉帧先降帧率再降码率；
彻底解法见 §10 第 4 项。

**⑤ HDR**：10bit（`RGBA_1010102`）buffer 直接跳过并计数、只告警一次，不做色调映射。
这是**故意的**（宁可黑屏也不要错色）。

**⑥ 软件编码回落**：若设备没有可用的硬件 H.264，libwebrtc 会回落软件编码，CPU 直接爆。
看 `AnlandRtc` 里的编码器选择日志 + 浏览器 `inbound-rtp.codec`。

---

## 6. 构建（已在本机实测通过）

### 6.1 环境（实测版本）

| 组件 | 版本 | 备注 |
|---|---|---|
| JDK | 17.0.21.1（Microsoft Build） | 便携 zip 解压即用，无需装 |
| Gradle | 8.11.1 | 独立版，**不必**用 wrapper（wrapper 会去 services.gradle.org 慢速下载） |
| Android SDK | platform-36 / build-tools 36.0.0 / platform-tools 37.0.3 | |
| NDK | 29.0.13113456（r29-beta1） | 上游 `app/build.gradle` 指定 |
| CMake | 3.22.1 | AGP 默认 |
| libwebrtc AAR | 125.6422.07 | 约 40MB，构建时自动下载 |

全部装在 `%LOCALAPPDATA%\android-toolchain\`（jdk17 / gradle-8.11.1 / sdk），
`local.properties` 里 `sdk.dir` 指过去（该文件被 `.gitignore` 忽略）。

### 6.2 命令（在新克隆上实测通过：克隆 → 两条命令 → APK）

```bash
# 1) 还原 symlink（Windows 检出必做，见 §6.3①）
sh tools/fix-symlinks.sh

# 2) 干净环境构建（见 §6.3②，不能直接敲 gradle）
sh tools/build-env-i.sh :app:assemblePlainRelease
# 产物：app/build/outputs/apk/plain/release/app-plain-release-unsigned.apk（6.4MB）
```

`clean` 后全量重建实测 20–30 秒（CMake 与 AAR 有缓存时）。

`tools/build-env-i.sh` 支持覆盖：`ANLAND_PROJECT`（工程目录）、`ANLAND_TOOLCHAIN`
（含 `jdk17/`、`gradle-*/`、`sdk/` 的工具链根目录）、`JAVA_HOME` / `ANDROID_HOME` / `GRADLE`。
默认值按 `%LOCALAPPDATA%\android-toolchain\` 猜，换机器时设一遍即可。

`local.properties` 不入库，脚本发现缺失会按 `ANDROID_HOME` 自动生成。**不要手敲
`sdk.dir=C:\...`** —— 见 §6.3④。

### 6.3 Windows 构建的四个坑（**每个都会让构建直接失败，且报错都不指向真因**）

**① 符号链接被写成普通文件（最隐蔽）**
仓库里有 **167 个 git symlink 条目**（`mode 120000`）：`consumers/anland_v5/common →
../../common`、各 producer 目录里的 `common`/`libdisplay_*`、`kwin`/`niri` 等。
Windows 上 `core.symlinks=false` 时，git 会把它们检出成**内容只有目标路径的文本文件**，
于是 CMake 报：

```
Cannot find source file: .../consumers/anland_v5/libdisplay_consumer/display_consumer.c
```

修法：**用 `tools/fix-symlinks.sh`**（只处理 mode=120000 的路径，不碰其它文件）：

```bash
sh tools/fix-symlinks.sh          # 有未提交修改时会拒绝执行，防误伤
sh tools/fix-symlinks.sh --force  # 确认无碍时
# 输出应形如：symlink 条目 167，已是真链接 167 / OK
```

⚠️ **不要用 `git checkout -- .`**：它确实能把链接建回来，但会**同时丢弃工作区里所有未提交
的修改**（本次就这么回滚过一次，靠远端仓库才恢复）。脚本之所以逐路径 checkout，就是为了
避开这一刀。

**② 环境变量块超过 Windows 上限**
本机（以及其他 Agent 环境）`env` 合计约 30KB，接近 32KB 上限，AGP 调 cmake/ninja 时报：

```
xargs: environment is too large for exec
```

**注意这个坑会连坐**：不只是 cmake，`xargs` 这个命令**自己**都会挂（写 `fix-symlinks.sh`
时第一版就用了 `xargs -0`，同样报这句）。所以在这些环境里要避免任何依赖 `xargs` 的写法。

修法：用**干净环境**跑 gradle，只传 `JAVA_HOME / ANDROID_HOME / PATH / TEMP / USERPROFILE /
GRADLE_USER_HOME` 等必需项 —— 已入库为 **`sh tools/build-env-i.sh <gradle 任务...>`**，
不要自己重新拼一遍。

**③ 依赖下载慢**
`repo1.maven.org` 约 140 KB/s、`services.gradle.org` 约 240 KB/s；`dl.google.com`、
`maven.aliyun.com`、`mirrors.cloud.tencent.com` 都是 4–9 MB/s。
用 init script（`~/.gradle/init.d/00-mirrors.gradle`，不改仓库文件）把阿里云排在前面，
Gradle 分发包改用腾讯镜像即可。

**④ `local.properties` 里的反斜杠被当转义符**（最新踩到，且是我自己写进文档的错误做法）
`.properties` 格式里 `\` 是转义符：`C:\Users\...` 中的 `\U` 会被当 Unicode 转义、`\t` 变制表符。
于是 Gradle 在配置阶段抛：

```
A problem occurred configuring project ':app'.
> Failed to notify project evaluation listener.
   > 文件名、目录名或卷标语法不正确。
```

修法：用**正斜杠**写，即 `sdk.dir=C:/Users/xxx/AppData/Local/android-toolchain/sdk`
（`cygpath -m` 的输出）。`tools/build-env-i.sh` 已负责在缺失时自动生成正确内容，
所以正常情况下你不需要手写这个文件；要手写就用 `cygpath -m`，不要用 `cygpath -w`。

### 6.4 产物自检（可复跑，确认「改的东西真的进包了」）

```bash
APK=app/build/outputs/apk/plain/release/app-plain-release-unsigned.apk
unzip -l $APK | grep -E "\.so|\.html"        # libjingle_peerconnection_so.so + res/xx.html
$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe -D --defined-only \
  lib/arm64-v8a/libanland_consumer.so | grep -i webrtc      # 4 个 JNI + 8 个 tap 符号
$SDK/build-tools/36.0.0/aapt2.exe dump permissions $APK | grep -E "INTERNET|NETWORK_STATE"
```

本次实测：APK 6.4MB；`classes.dex` 里有 13 个 `com/anland/consumer/webrtc/*` 类；
`libanland_consumer.so` 导出 `Java_com_anland_consumer_Native_nativeWebRtcAttach/Detach/
SetEnabled/Stats` 与 `webrtc_tap_*` 共 12 个符号；观看页被打包成混淆名 `res/mz.html`
（14KB，AGP 8 的 release 资源路径缩短）；`INTERNET`、`ACCESS_NETWORK_STATE` 在列。

### 6.5 装到设备

`assemblePlainRelease` 产出的是**未签名**包，直接 `adb install` 会被拒。用一次性测试密钥签名：

```bash
keytool -genkeypair -keystore test.jks -alias anland -keyalg RSA -keysize 2048 \
  -validity 10000 -storepass anlandtest -keypass anlandtest -dname "CN=Anland Test"
apksigner sign --ks test.jks --ks-pass pass:anlandtest --key-pass pass:anlandtest \
  --out signed.apk app-plain-release-unsigned.apk
adb install -r signed.apk
```

注意：这是**自签名测试证书**，与设备上已装的官方 anland（不同签名）不能互相覆盖，
先 `adb uninstall com.anland.consumer` 再装。正式发布要换回上游的签名配置。
本次签好的包在交付目录 `anland-webrtc-arm64-signed.apk`（证书指纹 SHA-256
`4bfeaedd…6fa1057d8`，不进仓库）。

---

## 7. 运行与调试

使用步骤（给使用者）：开一个桌面窗口 → 设置 → **WebRTC 串流** → 开开关（默认端口
`8090`、码率 `8000` kbit/s、帧率 `60`）→ 「显示串流地址」→ 另一台设备浏览器打开。

```bash
adb logcat -s AnlandWebRtcTap AnlandRtc AnlandRtcSignal AnlandWebRtcInput AnlandRtcManager
```

| tag | 看什么 |
|---|---|
| `AnlandWebRtcTap` | `capture target WxH`、`capture surface ready`、`eglCreateImageKHR failed`、格式跳过 |
| `AnlandRtc` | offer/answer、连接态、每 5 秒 `tap captured=… skipped=… errors=…` |
| `AnlandRtcSignal` | 端口监听、请求失败、令牌拒绝 |
| `AnlandWebRtcInput` | 每个注入的事件（含旋转后的坐标） |

判据：**`captured` 在涨但浏览器没画面 → 编码/传输问题；`errors` 在涨 → §5.3①；
`skipped` 在涨 → fence 超时或格式不支持。** 这个三分法能省掉一半排查时间。

浏览器侧：DevTools → `pc.getStats()` 的 `inbound-rtp.framesPerSecond / frameWidth`。

---

## 8. 关键常量与约定（改代码别猜，查这里）

| 项 | 值 | 位置 |
|---|---|---|
| 默认端口 / 码率 / 帧率 | 8090 / 8000 kbps / 60 | `WebRtcConfig` |
| prefs key | `webrtc_enabled` `webrtc_port` `webrtc_token` `webrtc_bitrate_kbps` `webrtc_fps` | 同上 |
| HTTP 端点 | `GET /`、`GET /api/info`、`POST /api/offer`；令牌在 `?token=` | `SignalingServer` |
| 触摸 action | `0` down、`1` up、`2` move | `libdisplay_producer/anland_device.h` |
| 触摸坐标 | **原始 buffer 像素**，不是归一化 | producer 各后端 |
| 滚轮 | 一格 = 10 轴单位；竖直轴 0、横向轴 1 | `RemoteInput.WHEEL_STEP` |
| 鼠标键 | `0x110` 左、`0x111` 右、`0x112` 中（evdev） | 同上 |
| 键盘 | **evdev 码**（producer 内部 +8 给 xkb） | `RemoteInput` |
| 文本 | `INPUT_TYPE_TEXT_INPUT`，UTF-8 | 同上 |
| fence 等待上限 | 8 ms | `native_consumer.c` 捕获块 |
| 串流 stream id | `WebRtcExporter.STREAM_ID` | `WebRtcExporter` |
| AAR | `io.github.webrtc-sdk:android:125.6422.07` | `app/build.gradle` |

---

## 9. 已知限制（设计层，不是 bug）

1. **窗口必须开着**：帧来自窗口的 Surface 队列。这是 5.x 单消费者架构决定的。
   → 想「窗口关掉也能推流」需要守护进程侧出口，见 §10 第 6 项。
2. **HDR 内容按 SDR 送**（跳过，不错误映射）。
3. **同时只有一个观看端**：新 offer 关旧连接。
4. **只走局域网**：只有 host candidate，无 STUN/TURN（跨 NAT 需 §10 第 5 项）。
5. **一次 GPU→CPU 回读**：libwebrtc 硬件编码器收 I420，纹理帧要 `toI420()`。
6. **APK 变大 ~40MB**（4 个 ABI 的 libwebrtc）。

---

## 10. 下一步待办（按优先级，含验收标准）

1. ~~**编译通过**~~ **已完成**（`BUILD SUCCESSFUL`，含 clean 全量重建）。验收产物见 §6.4。
2. **上机点亮串流**（← 现在从这里开始）。验收：浏览器出画面，`captured` 稳定增长、`errors` 不涨。
   → 撞 §5.3① 就走预案 A/B/C，**先通再优**。
3. **旋转与触摸**。验收：竖屏画面不变形；四种转数下点击都落在指针处。
   → 注意 §5.3②③，两处矩阵必须一起改。
4. **去掉 GPU→CPU 回读**。做法：`HardwareVideoEncoderFactory` 开 surface 模式，或自写
   `VideoEncoder` 直接转发 MediaCodec 的 NAL 到 `SurfaceTexture`（tap 可以直接画进
   MediaCodec 的 input Surface，连 `DisplayCapturer` 都不需要）。这是性能上最大的一笔。
5. **STUN/TURN**。`RTCConfiguration.iceServers` + 观看页无需改动（非 trickle 也能过 NAT，
   只是建连变慢）。
6. **守护进程侧出口**（`--webrtc-server` 式的等价物）。做法：在 `display_daemon` 里对
   合成器输出再挂一个 tap，或让 producer 直连一个编码进程。收益：窗口关掉也能推、
   可以多观看端。代价：动 daemon，脱离「只改一个 app」的干净边界。
7. **鉴权**：令牌现在是明文在链接里、HTTP 无 TLS。局域网够用；要上公网先加 HTTPS 或
   TURN + DTLS 指纹校验。

---

## 11. 给下一个 AI 的工作方法（这些是踩过的坑，别重复踩）

### 11.1 永远不要凭记忆写 libwebrtc API

```bash
# 一次性：从 AAR 里取 classes.jar
curl -L -o webrtc.aar https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/125.6422.07/android-125.6422.07.aar
unzip -o webrtc.aar classes.jar -d aar
python tools/javap.py aar/classes.jar PeerConnection        # 方法/字段/签名
python tools/fields.py aar/classes.jar 'RtpParameters$Encoding'   # 只看字段与常量
```

本次就是这样核对了 `PeerConnectionFactory`、`PeerConnection`、`RtpParameters.Encoding`、
`DataChannel`、`SurfaceTextureHelper`、`VideoCapturer`、`PeerConnection.Observer` 等**全部**
用到的类型。这些类型里也有几个反直觉的地方（例如事件类是顶层类
`IceCandidateErrorEvent` / `CandidatePairChangeEvent`，不是 `PeerConnection` 的嵌套类），
照记忆写必错。

**但静态核对 ≠ 编译器**：`setRemoteDescription` 的参数顺序 `(SdpObserver, SessionDescription)`
在手工核对时被读反了，直到编译才被抓出来（§5.2）。所以：**能编译就编译**，javap 只是
没有 JDK 时的替代品。

### 11.2 改完 Java 就跑语法解析（没有 JDK 时）

```bash
python tools/parse_java.py     # 用 javalang 解析改过的文件，列出语法错误
```

它**不查类型**，只查语法。本机现在已有 JDK，直接用 §6.2 的 gradle 编译更有价值。

### 11.3 不要动的东西

- `common/protocol.h` / `libdisplay_producer/anland_device.h`：wire 协议。本次一个字节没改。
- `producers/*`：所有输入语义都是既有能力，改 producer 会让改动失去「任意后端可用」。
- daemon 与 `libdisplay_*`：本次完全没碰，保持可单独替换。

### 11.4 提交规范

一个功能一个 commit，中文标题 + `type(scope):` 前缀（本次：`feat(consumer): …`），
正文写清「为什么」和「未验证项」。上游是 GPL-3.0，衍生分发要保持协议。

### 11.5 本机环境备注（2026-12-06 已补齐工具链）

工具链在 `%LOCALAPPDATA%\android-toolchain\`：`jdk17\`、`gradle-8.11.1\`、`sdk\`（含
platform-36 / build-tools 36.0.0 / ndk 29.0.13113456 / cmake 3.22.1）。
`consumers/anland_v5/android_consumer/local.properties` 已指向该 SDK（gitignore 忽略）。

- 构建**必须**用干净环境跑（§6.3②）：`sh tools/build-env-i.sh :app:assemblePlainRelease`。
- 符号链接用 `sh tools/fix-symlinks.sh`（§6.3①），别用 `git checkout -- .`。
- `anland/` 工作副本已 `git config core.symlinks true`（本地配置，不影响仓库）。
- GitHub：`git@ssh.github.com:443`（22 端口被墙，走 443）；https 凭据在 git credential
  store（用户 `qyr0721`），`gh` CLI 未安装。
- 出网只有 443；`dl.google.com`、`maven.aliyun.com` 快，`repo1.maven.org`、`services.gradle.org` 慢。

### 11.6 备份/恢复的坑

`git checkout -- .` 会**同时**：重建缺失的 symlink（好），以及**丢弃未提交修改**（坏）。
在 Windows 上做符号链接修复前，先把改动 commit 或从远端仓库备份——本次就是这么救回来的。

---

## 12. 相关文档

- `doc/WebRTC_zh.md`：功能说明、构建、使用、限制（用户视角，可直接发给使用者）。
- `docs/droidvm-findings.md`：DroidVM 调研原始记录（发现路径、关键文件、结论）。
- `docs/verification.md`：本次每一项「已核实」的具体依据与核对命令。
- `docs/droidspaces-gpu-and-anland.md`：**Droidspaces 源码级核对**（v7.3.0 / `7bf4efab`）——
  `--gpu` vs `--hw-access` 镜像了什么、kgsl/freedreno 环境、anland broker 的两条 `SO_PEERCRED`
  鉴权、**缓冲由 consumer 分配**（这条旧稿写反了）、KWin 的 `anland` 平台后端是无 DRM/KMS 的
  headless 后端。要判断"能不能绕开 App / 能不能拿硬件编码器"时，先读这份。
- `docs/droidspaces-virtual-display-sunshine.md`：**虚拟屏 + Sunshine 串流设计与可行性**
  （2026-12-06 按源码重写）。关键结论：① `kwin_wayland --anland` 本身就是虚拟屏，只缺一个
  consumer 提供缓冲；② Sunshine 的采集可零代码接入（自带 `kwingrab`：KWin→zkde_screencast→
  PipeWire）；③ 编码是唯一硬骨头，Droidspaces 已把 Venus 的 V4L2 M2M 编码节点镜像进容器
  （`gpu.c` 专为 ffmpeg `v4l2m2m` 探测 `/dev/video*`），那是接硬件编码的正路；VAAPI/Vulkan
  Video 在 Adreno 上都不成立。含 A/B/C/D 四条路线对比、分阶段验收、10 条风险。
- `tools/probe-device.sh`：上面前的设备能力探测（GPU 节点、MediaCodec 编码器、
  `VK_KHR_video_encode_*`、anland socket 现场），决定走哪条编码路线。
- `patches/0001-anland-webrtc.patch`：与 commit 等价的独立补丁。
