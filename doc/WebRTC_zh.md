# WebRTC 串流（anland 魔改说明）

本文件描述在 **anland 5.x（`legacy` 分支）** 上新增的「把画面以 WebRTC 方式传输」功能：
整条改动的设计依据、代码位置、构建方式、使用方式与已知限制。

参考实现是 **DroidVM**。需要说明的是：DroidVM 的 Android 端本身并不实现 WebRTC，
它只是向守护进程询问端点信息并把链接展示出来；真正的 WebRTC 端点由
**crosvm 的 `--webrtc-server host:port,token=…`** 提供——一页浏览器观看端、硬件
H.264/H.265 编码、输入经 DataChannel 回到设备。所以「参考 DroidVM」实际参考的是这套
**「端点 + 观看页 + DataChannel 回传输入」** 的形态，而不是把它的 Java 代码搬过来。

---

## 1. 为什么不能照抄 DroidVM 的位置

| | DroidVM | anland 5.x |
|---|---|---|
| 画面所有者 | crosvm 自己，帧就在 VMM 进程内 | 容器里的合成器（KWin/Niri/…）渲染进**消费者自己 Surface 的 dma-buf** |
| 挂载点 | 在 crosvm 里加一个显示出口 | 帧已经交给 SurfaceFlinger，消费者不碰像素 |
| Android 侧角色 | 只发链接 | 拥有全部帧、输入与网络权限 |

anland 的零拷贝路径是：消费者从自己的 Surface 队列 dequeue 一个 buffer → 把该
buffer 的 dma-buf 交给容器里的 producer → producer 渲染进去并回一个 render fence →
消费者把这个 buffer 直接 queue 回 SurfaceFlinger。**消费者从头到尾没有读过一个像素**。

因此要做 WebRTC 出口，必须在「buffer 回到 SurfaceFlinger 之前」把它借出来读一次。
这就是本改动的核心：**一个 EGL tap**，把同一块 dma-buf 作为 `EGLImage` 导入、
画进一张 WebRTC 侧的 Surface，之后编码、RTP、ICE、DTLS 全部交给 libwebrtc。

```
容器内合成器 (producer)
   │  dma-buf + render fence
   ▼
display_daemon ──► 消费者 (Anland App)
                     ├─ 原路径：buffer → SurfaceFlinger（零拷贝，屏幕）
                     └─ 新增：EGLImage(dma-buf) → blit → SurfaceTexture
                                  → libwebrtc 硬件 H.264 → DTLS/SRTP → 浏览器
                     ◄── DataChannel：触摸 / 按键 / 滚轮 / 文本 → push_input_event
```

---

## 2. 改动清单

### 原生层

| 文件 | 作用 |
|---|---|
| `app/src/main/jni/webrtc_tap.h` | tap 接口：附加目标 Surface、开关、提交一帧 |
| `app/src/main/jni/webrtc_tap.c` | EGL 上下文、dma-buf → EGLImage 导入、旋转、present |
| `app/src/main/jni/native_consumer.c` | 渲染循环里插入捕获点；新增 4 个 JNI 入口；生命周期挂接 |
| `app/src/main/jni/CMakeLists.txt` | 编译 `webrtc_tap.c`，链接 `EGL` / `GLESv2` |

### Java 层（新包 `com.anland.consumer.webrtc`）

| 文件 | 作用 |
|---|---|
| `WebRtcConfig.java` | 持久化配置：开关、端口、令牌、码率、帧率 |
| `DisplayCapturer.java` | 自定义 `VideoCapturer`：帧由 tap 画进它的 Surface |
| `WebRtcExporter.java` | PeerConnection 生命周期、SDP 协商、码率上限、连接态驱动 tap 开关 |
| `SignalingServer.java` | 极简 HTTP 端点：观看页 + `POST /api/offer`，令牌鉴权 |
| `RemoteInput.java` | DataChannel → `sendTouch` / `sendKey` / `sendMouseScroll` / `sendTextInput` |
| `WebRtcStreamManager.java` | 进程内单例：跟随当前窗口的管线启动/停止，生成访问地址 |
| `res/raw/anland_viewer.html` | 观看页（无外部依赖，含 codec 偏好、指针/键盘映射、统计） |

### 既有文件

| 文件 | 改动 |
|---|---|
| `Native.java` | 新增 `attachWebRtcSurface` / `setWebRtcCaptureEnabled` / `detachWebRtcSurface` / `webRtcStats` |
| `MainActivity.java` | 管线 start 后挂接串流；销毁前解绑 |
| `SettingsActivity.java` | 新增「WebRTC 串流」设置区块：开关、端口、码率、帧率、地址、令牌重置 |
| `AndroidManifest.xml` | 补 `INTERNET`、`ACCESS_NETWORK_STATE`（原先只有 tracy 变体有网络权限） |
| `app/build.gradle` | 引入 `io.github.webrtc-sdk:android:125.6422.07` |
| `values/strings.xml`、`values-zh/strings.xml` | 新增文案 |

---

## 3. 关键实现细节

### 3.1 捕获点为什么在 queue 之前

`native_consumer.c` 的渲染循环原本不等待 render fence——它把 fence 直接交给
SurfaceFlinger 去等，从而保留流水线深度。捕获必须在 buffer 稳定时读，所以：

1. `dup()` 一份 render fence；
2. 在**渲染线程**上用 `poll()` 等它（上限 8ms）；
3. `webrtc_tap_capture()` 做 blit；
4. 原始 fence 照旧交给 `queueBuffer`。

代价是一次有界的 fence 等待。它只在真正有观看端时发生（`webrtc_tap_enabled()`），
而且超时只是**丢掉这一帧的串流**，不会阻塞屏幕。日志会区分 `captured/skipped/errors`。

### 3.2 旋转

显示路径用 `ANativeWindow_setBuffersTransform` 把 buffer 转正，tap 用同样的
`buffer_turns` 在着色器里做四分之一转（`uRot`/`uOff` 两个 uniform），保证串流画面与
屏幕一致。但**只转纹理会把画面压扁**：竖屏时 buffer 是 2400×1080，屏幕是 1080×2400。
所以捕获面（`SurfaceTexture.setDefaultBufferSize`）在奇数次旋转时取交换后的尺寸，
纹理旋转后正好填满，不拉伸。

触摸要反过来算：观看端给的是「旋转后画面」上的归一化坐标，producer 收的是原始 buffer
像素，因此 `RemoteInput.toBuffer()` 按转数做逆映射（例如 90° 时 `(x,y) → (y, 1-x)`），
再乘以 buffer 尺寸。少了这一步，竖屏下每一次点击都会落错位置。

> 方向按「顺时针」实现（与 `NATIVE_WINDOW_TRANSFORM_ROT_90` 一致）。若真机上发现画面
> 是逆时针，改 `turn_transform()` 里的矩阵符号即可，逆映射随之镜像。

### 3.3 编码

不自己写编码器：`DefaultVideoEncoderFactory` 会自动选到硬件的 `c2.qti.avc.encoder`
一类的 MediaCodec H.264，并由 libwebrtc 处理码率自适应、关键帧请求、NACK/TWCC。
观看页在 `setCodecPreferences` 里把 H.264 排到第一位，避免协商成软件 VP8 抢走桌面的 CPU。

### 3.4 输入

沿用协议里已有的记录类型，不新增协议：

| 观看端动作 | 发送 | producer 收到 |
|---|---|---|
| 单指按下/移动/抬起 | `{t:"touch",a,x,y,id}` | `INPUT_TYPE_TOUCH` + `INPUT_TYPE_TOUCH_FRAME` |
| 滚轮 | `{t:"wheel",dy,dx}` | `INPUT_TYPE_POINTER_AXIS`（竖直=0，横向=1，一格 10 单位） |
| 右键/中键 | `{t:"btn",b:0x111/0x112,p}` | `INPUT_TYPE_POINTER_BUTTON`（evdev BTN_*） |
| 物理键盘 | `{t:"key",a,k}` | `INPUT_TYPE_KEY`（**evdev 码**，producer 再 +8 给 xkb） |
| 中文/组合输入 | `{t:"text",s}` | `INPUT_TYPE_TEXT_INPUT`（UTF-8） |

坐标是相对视频画面的归一化值：`object-fit: contain` 的黑边不属于桌面，点击落在黑边上
不应该变成桌面边缘的点击。

### 3.5 信令

`SignalingServer` 只做三件事：发页面、发 info、换 SDP。没有 WebSocket、没有 trickle：
观看端等 ICE 收集完成再发 offer，服务端等收集完成再回 answer。局域网内是 host
candidate，几毫秒就够；换来的是一个不需要状态机的端点。

令牌放在链接里（`?token=`），常量时间比较。DTLS 本身已经加密媒体流，令牌保护的是
**「谁可以建立这次会话」**——否则同一网段任何人都能看你的桌面。

---

## 4. 构建

前置条件与上游一致（JDK 17、Android SDK 36、NDK 29），额外需要联网拉取 libwebrtc AAR。

```bash
cd consumers/anland_v5/android_consumer
./gradlew :app:assemblePlainRelease
```

产物：`app/build/outputs/apk/plain/release/`。

> AAR 体积约 40MB（含 4 个 ABI），APK 会因此变大；这是把 WebRTC 交给成熟实现而不是
> 自己写 ICE/DTLS 的代价。

## 5. 使用

1. 安装 APK，打开一个桌面窗口（串流跟随窗口的管线，窗口关掉串流就结束）。
2. 设置 → **WebRTC 串流** → 打开开关；按需改端口（默认 8090）、码率（默认 8000 kbit/s）、帧率（默认 60）。
3. 点「显示串流地址」，复制其中一条（手机可能同时有 Wi-Fi 与 USB 网络，每条地址对应一块网卡）。
4. 在另一台设备的浏览器打开该地址：页面自动连接，触摸/鼠标/键盘回传桌面。
5. 断线重开会自动重连；换网后地址会变，重新复制即可。

## 6. 已知限制

- **窗口必须开着**：帧来自窗口的 Surface 队列，窗口关闭后没有帧可捕获。这是 5.x
  单消费者架构决定的，不是 tap 的限制。
- **HDR 内容按 SDR 送出**：10bit（RGBA_1010102）buffer 不做色调映射，tap 会跳过并
  计数（日志里 `format` 警告）。需要 HDR 串流要先补一个 tonemap pass。
- **同一时刻一个观看端**：新 offer 会关掉旧连接，与「一块屏只有一个出口」的既有规则一致。
- **只走局域网**：host candidate，没有 STUN/TURN。跨 NAT 需要自建 TURN 并在
  `RTCConfiguration` 里加 `iceServers`。
- **编码走一次 GPU→CPU 回读**：libwebrtc 的硬件编码器接受 I420，纹理帧需要
  `toI420()`。1080p 下每帧几毫秒；如果需要零回读，可在 `HardwareVideoEncoderFactory`
  上启用 surface 模式，或改为自己实现 `VideoEncoder` 直接转发 MediaCodec 的 NAL。
- **编码背压会传导到渲染线程**：帧是通过 `eglSwapBuffers` 交给 SurfaceTexture 的，
  当编码器吃不下（码率过高、分辨率过高、软件编码）时，交换会被节流，进而让渲染线程
  等待。tap 里有一道帧率闸门（`webrtc_tap_set_max_fps`，取设置里的帧率），保证不会
  把 120Hz 面板的每一帧都塞进队列；真机上仍掉帧时，先降帧率、再降码率。
- **已编译通过，未上真机**：`gradle :app:assemblePlainRelease` 实测成功，产出
  `app-plain-release-unsigned.apk`（6.4MB，arm64-v8a）。但没有在设备上跑过，
  第一次上机请先看
  `logcat -s AnlandWebRtcTap AnlandRtc AnlandRtcSignal AnlandRtcInput`。

## 7. 调试

```bash
adb logcat -s AnlandWebRtcTap AnlandRtc AnlandRtcSignal AnlandRtcInput Anland
```

- `AnlandWebRtcTap`：`capture target WxH`、`capture surface ready`、格式/导入失败
- `AnlandRtc`：offer/answer、连接态、每 5 秒 `tap captured=… skipped=… errors=…`
- `AnlandRtcSignal`：端口监听、请求失败
- 浏览器侧：DevTools 看 `inbound-rtp` 的 `framesPerSecond` / `frameWidth`；画面卡但
  计数在涨，说明是编码/码率问题而不是捕获问题。
