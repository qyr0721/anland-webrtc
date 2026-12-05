# 核对记录（每一项「已核实」的依据）

> 本机**没有** JDK / Android SDK / NDK / C 编译器，所以本项目的核对全部是
> 「离线可复现」的静态核对。这里记录**每一项结论是怎么来的**，接手者可以原样复跑。

## 1. libwebrtc 125 的 API 签名

**为什么必须做**：`org.webrtc` 的 Java API 在不同版本间改过（嵌套类 → 顶层类、方法增删）。
凭记忆写必定编译不过，而本机没有 JDK，连编译都验证不了。

**做法**：直接取 AAR 里的 `classes.jar`，用自写的 class 文件解析器打印真实签名。

```bash
curl -L -o webrtc.aar \
  https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/125.6422.07/android-125.6422.07.aar
unzip -o webrtc.aar classes.jar -d aar

python tools/javap.py aar/classes.jar PeerConnection
python tools/javap.py aar/classes.jar 'PeerConnection$Observer'
python tools/javap.py aar/classes.jar 'PeerConnection$RTCConfiguration'
python tools/javap.py aar/classes.jar 'PeerConnectionFactory$Builder'
python tools/javap.py aar/classes.jar 'PeerConnectionFactory$InitializationOptions$Builder'
python tools/javap.py aar/classes.jar SurfaceTextureHelper
python tools/javap.py aar/classes.jar VideoCapturer
python tools/javap.py aar/classes.jar CapturerObserver
python tools/javap.py aar/classes.jar DataChannel
python tools/javap.py aar/classes.jar 'DataChannel$Init'
python tools/javap.py aar/classes.jar SdpObserver
python tools/javap.py aar/classes.jar RtpParameters
python tools/javap.py aar/classes.jar 'RtpParameters$Encoding'
python tools/javap.py aar/classes.jar HardwareVideoEncoderFactory
python tools/javap.py aar/classes.jar DefaultVideoEncoderFactory
python tools/javap.py aar/classes.jar EglBase
python tools/javap.py aar/classes.jar IceCandidateErrorEvent
python tools/javap.py aar/classes.jar CandidatePairChangeEvent
```

**结论（写代码时依据的几条）**：

| 结论 | 说明 |
|---|---|
| `IceCandidateErrorEvent`、`CandidatePairChangeEvent` 是**顶层类** | 不是 `PeerConnection.` 嵌套类。最初写成嵌套类，靠这一步改对了 |
| `DataChannel.Observer.onMessage(DataChannel.Buffer)` | `Buffer` 是 `ByteBuffer` + `boolean binary` |
| `RtpParameters.Encoding(String rid, boolean active, Double maxBitrateBps)` | 构造签名即如此；`maxFramerate` 是 `Double` 字段 |
| `PeerConnectionFactory.Builder` 需要 `EglBase.Context` + `InitializationOptions` | 见 `WebRtcExporter.start()` |
| `VideoCapturer.initialize(SurfaceTextureHelper, Context, CapturerObserver)` | 自定义 capturer 必须实现 `startCapture/stopCapture/changeCaptureFormat/isDone` |
| `SurfaceTextureHelper.setTextureSize(int,int)` 与 `SurfaceTexture.setDefaultBufferSize` 必须同时设 | 否则分辨率变化后帧被裁/拉伸 |

复跑方式与本次完全一致；`tools/javap.py` 不依赖 JDK、不依赖网络。

## 2. Java 语法

```bash
python -m pip install javalang
python tools/parse_java.py
```

对改过的 9 个 `.java`（3 个既有类 + 6 个新增类）全部解析通过。**限制**：javalang 只查语法，不查类型、不查
`org.webrtc` API 是否存在 —— 类型层面靠 §1 的签名核对，真正的类型检查只能等 JDK 编译。

## 3. `buffer_turns` 语义

- `native_consumer.c` 里 `buffer_turns` 由 `ANativeWindow_setBuffersTransform` 使用，
  **取值 `-1` 表示无变换**。
- 直接 `turns & 3` 会把 `-1` 算成 `3`（270°），是个静默的方向错误。
- `webrtc_tap_capture()` 里先判断 `< 0` 再取模。

复跑：`grep -n "buffer_turns" consumers/anland_v5/android_consumer/app/src/main/jni/native_consumer.c`

## 4. 触摸坐标语义

观看端给的是「旋转后画面」上的归一化坐标，producer 要的是**原始 buffer 像素**。

- 验证 producer 侧收什么：`producers/denial/anland_backend/seat_input.rs`、
  `producers/gamescope/anland_backend/input.c`、
  `producers/gnome/.../meta-anland-input.c` 都按 buffer 尺寸换算；
- 验证 action 编码：`libdisplay_producer/anland_device.h` → `DOWN=0, UP=1, MOVE=2`；
- 因此 `RemoteInput.toBuffer(nx, ny)` 先按转数做**逆映射**，再乘 buffer 尺寸。
  例：90° 顺时针时 `(x,y) → (y, 1-x)`。

## 5. 输入编码空间

```bash
grep -n "BTN_" producers/niri/anland_backend/input.rs
grep -n "WHEEL_STEP" consumers/anland_v5/android_consumer/app/src/main/java/com/anland/consumer/ImmersiveMode.java
grep -n "INPUT_TYPE_" common/protocol.h
```

| 项 | 值 | 依据 |
|---|---|---|
| 鼠标左/右/中 | `0x110` / `0x111` / `0x112` | evdev `BTN_LEFT/BTN_RIGHT/BTN_MIDDLE` |
| 滚轮 | 一格 10 轴单位；竖直轴 0，横向轴 1 | 与 `ImmersiveMode` 的既有步进一致 |
| 键盘 | evdev 码（producer 内部 +8 后给 xkb） | `producers/*/input` 里的 keycode 处理 |
| 文本 | `INPUT_TYPE_TEXT_INPUT`，UTF-8 | `common/protocol.h` |

## 6. JNI 一致性

`Native.java` 的 4 个声明 ↔ `native_consumer.c` 的 `Java_com_anland_consumer_Native_*`：

```bash
grep -n "nativeWebRtc" app/src/main/java/com/anland/consumer/Native.java
grep -n -A5 "Java_com_anland_consumer_Native_nativeWebRtc" app/src/main/jni/native_consumer.c
```

`nativeWebRtcAttach` 是 5 参数（`handle, Surface, w, h, fps`）。**参数个数错不会编译报错**，
只会运行时 `UnsatisfiedLinkError`，所以上机第一件事就是看这条日志。

## 7. 明确**没有**验证的

- 没有编译过（无 JDK/SDK/NDK）。
- 没有上过真机。
- dma-buf 能否被 `eglCreateImageKHR` 导入，取决于设备 gralloc 与 buffer usage，
  只能上机验证（`HANDOFF.md` §5.3①）。
- 性能、发热、延迟全部未测。
