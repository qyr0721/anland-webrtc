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

## 7. 编译验证（2026-12-06 补做，本机）

工具链补齐后第一次真编译，`gradle :app:assemblePlainRelease` 报 3 个错误，全部修复：

| 报错 | 真相 | 修法 |
|---|---|---|
| `不兼容的类型: SessionDescription无法转换为SdpObserver` | `PeerConnection.setRemoteDescription/setLocalDescription` 的参数顺序是 **`(SdpObserver, SessionDescription)`** | 交换实参 |
| `无法为最终变量encodings分配值` | `RtpParameters.encodings` 是 `final List` | 改成向既有列表 `add()` |
| `assigning to ANativeWindow* from incompatible type void` | `ANativeWindow_acquire()` 返回 `void` | 先 acquire，再自行保存指针 |

第一条**推翻了我先前手工核对的结论**：当时读 javap 输出把参数顺序看反了。这正是
「静态核对不能替代编译器」的证据，`HANDOFF.md` §5.2 已改成记录而不是预案。

产物自检（可复跑）：

```bash
APK=app/build/outputs/apk/plain/release/app-plain-release-unsigned.apk
unzip -l $APK | grep -E '\.so|\.html'     # libjingle_peerconnection_so.so / res/mz.html
# dex 里 13 个 com/anland/consumer/webrtc/* 类；.so 里 4 个 JNI + 8 个 webrtc_tap_* 符号
aapt2 dump permissions $APK | grep -E 'INTERNET|NETWORK_STATE'
```

结果：APK 6.4MB（arm64-v8a），上述条目全部命中。

## 8. 明确**没有**验证的

- 没有上过真机：启动、出图、输入、旋转、性能全部未测。
- dma-buf 能否被 `eglCreateImageKHR` 导入，取决于设备 gralloc 与 buffer usage，
  只能上机验证（`HANDOFF.md` §5.3①）。
- JNI 签名一致性只在源码层核对过；运行时 `UnsatisfiedLinkError` 与否要上机才知。
- 性能、发热、延迟全部未测。

---

# 9. 真机实测（2026-12-06，OnePlus PKX110 / Android 17）

上面第 8 节全部结清。这一节只记**跑出来的数字**和**踩过的坑**，不含推断。

## 9.1 环境

| 项 | 值 |
|---|---|
| 手机 | OnePlus PKX110，Android 17（SDK 36），arm64-v8a，Adreno 830 |
| 容器 | Droidspaces `ubuntu2`（Ubuntu 26.04），`anland=on`, `privileged=nomask,noseccomp` |
| 合成器 | `kwin_wayland --anland`，Mesa **kgsl**（`kgsl_dri.so`，freedreno 直连 `/dev/kgsl-3d0`） |
| 观看端 | PC 上真 Edge（Playwright 驱动，`--no-proxy-server`），硬解 H.264 |
| 网络 | 手机 `wlan0` 192.168.31.175 与 PC 192.168.31.11 **同一 /24** |

## 9.2 结果

```
虚拟屏出帧（容器内合成器 -> consumer 的 dma-buf）
  queue_fps=60  queued=302/5s  queue_fail=0
  buffer_reuse_us ≈ 51ms      producer_wait_us ≈ 14.5ms

抓帧（webrtc_tap）
  captured ≈ 42 fps   skipped=0   errors=0
  egCreateImageKHR 从未失败 -> 跨进程 dma-buf 导入在这台设备上是可行的

观看端（30s，Edge）
  2640x1216 / 41-44 fps / 4.0 Mbps
  RTT 8ms   jitter 8ms   dropped 21 / 1185   PLI 1   NACK 5

输入通道：DataChannel "anland-input" 建立成功
```

`HANDOFF.md` §5.3① 那条"唯一真卡点"（gralloc 是否接受跨进程 dma-buf 作为
EGLImage 源）**答案是能**，至少 Adreno 830 + 这个 rootfs 的组合可以。三级预案不需要了。

## 9.3 三个真 bug（都已修，见 commit）

1. **`relayout()` 空指针**（上游遗留）：连上桌面后按 HOME（`onStop` 拆掉
   SurfaceView），任何 configuration change 都会在 `relayout()` 崩。
   commit `601c2c3`。
2. **无 fence 的帧被全丢**：`native_consumer.c` 在 `rfence < 0` 时 `note_skip`。
   KWin 的 anland 后端渲染完成后**不下发 fence**，于是 60fps 全部跳过、
   `captured=0 errors=0`，症状和"dma-buf 导入失败"完全一样，极易误判。
   改法：`rendered == 1` 已表示 producer 画完，没有 fence 就没有可等的东西，
   直接取帧。commit `7ad2e30`。
3. **观看页重复连接**：页面加载 250ms 后自动 `connect()`，点按钮又发一个
   offer；导出端按"一屏一编码器"拆掉旧连接，页面统计就挂在被替换的 PC 上——
   画面在动、状态却一直 connecting/failed。`connect()` 改幂等。commit `7ad2e30`。

诊断手段值得留着：`webrtc_tap.c` 里现在有 `skips=` 行，把丢弃原因拆成
`no_window / format / import / fence`，加 `native_consumer.c` pacing 行里的
`tap no_fence= fence_timeout= dup_failed=`。没有这两组计数，前两个 bug 只能靠猜。

## 9.4 网络是这次最大的时间黑洞

手机同时有 `wlan0 192.168.31.175`、`wlan2 10.95.177.9`、`172.28.0.1`（Droidspaces
网桥）等接口。最先测的是 `10.95.177.9`，PC 侧 `Test-NetConnection` 说 TCP 通、
HTTP 却超时——原因是 PC 上 Clash Verge 的 TUN 在拦截，**所有端口（连 9999）都
"连接成功"**，是假阳性。判定方法：拿一个必然关闭的端口做对照。

绕过 TUN 不需要关代理：加一条 `/32` 主机路由比 TUN 的 `0.0.0.0/1` 更精确。

```powershell
route add 10.95.177.9 mask 255.255.255.255 192.168.31.1 if <WLAN-ifindex> metric 1
```

加完立刻暴露真相：PC 在 `192.168.31.x`、`10.95.177.9` 在另一个网段，**根本不通**。
真正可用的是手机 `wlan0` 的 `192.168.31.175`（同 /24，直连路由本身就比 TUN 精确，
连路由都不用加）。

另一个坑：**App 退到后台会被冻结**（`onStop` 主动停流 + 系统冻结），手机自己用
Chrome 看必然打架——Chrome 到前台，accept 队列积压、监听不 accept。要本地自看
只能分屏（只触发 `onPause`）。

---

# 10. 后台持续与连接确定性（2026-12-06 晚，第二轮上机）

§9 之后观众端反馈"一直停在等待连接"，且串流一退到后台就没了。这一节记由此
暴露的两类问题与修法，都在真机上验证过。

## 10.1 后台/熄屏断流

原因：`MainActivity.onStop` 与 `surfaceDestroyed` 都会 `stopNativePipeline()`。
管线一停，exporter 随之 `onDisplayStopped`，串流消失。观众端看到的就是
"页面还在、媒体永远不来"，和"手机坏了"无法区分。

修法（commit `3295040`）：

- `StreamingService`：前台服务（`specialUse`）+ 通知栏"停止串流"，让进程不被冻结。
- 窗口消失时**不拆管线**，而是用 `DiscardSurface`（自建 EGL 线程 + `updateTexImage`）
  重启管线，把呈现目标换成离屏画布；回到前台再重启一次指回 `SurfaceView`。
  **必须重启而不是中途换 Surface**：缓冲区集合是启动时和 Surface 绑定的，中途换
  会让 dequeue 拿到 producer 没在画的一套 buffer，永久卡死。
- 不能用 libwebrtc 的 `SurfaceTextureHelper` 当丢弃消费者：swap 瞬间
  `JNISurfaceTextu` 线程 `SIGSEGV`（SEGV_ACCERR），实测必崩。

**最隐蔽的坑**：重启管线 = 新渲染线程，而 EGL context 是 per-thread 的。
`webrtc_tap.c` 的 `ensure_surface()` 原本只判 `surface != NO_SURFACE && egl_ready`
就直接 return true，新线程没有 current context，于是每帧 `eglSwapBuffers` 失败：
`captured` 卡死、`errors` 每帧 +1、**`skipped` 却是 0**（这条分支不计入跳过）。
只看 `skipped` 会误判成一切正常。修法是每次 capture 前校验
`eglGetCurrentContext() != tap->ctx` 就 `eglMakeCurrent`。

实测（40–50s 一轮，中途按 HOME + 熄屏）：

```
前台 captured=208  ->  HOME + 熄屏  ->  14s 后 captured=1132  skipped=0 errors=0
观众端 50s 全程 connected  2400 帧 / 48fps / 2.6 Mbps / PLI 0 / NACK 0
回到前台：Linux 桌面正常镜像回来（截图确认）
```

## 10.2 "概率性连不上"

手机同时有 `wlan0`、蜂窝、容器网桥。libwebrtc 把**每张网卡**的 host 候选都写进
answer，浏览器可能坐在一条根本不可路由的候选上一直等；默认网络若是蜂窝，候选
甚至只有运营商内网 IP，从 LAN 永远连不上。

| 改动 | 作用 |
|---|---|
| `SdpCandidates.onlyTheViewerSubnet()` | answer 只留与观众来源同 /24 的 host 候选；srflx/relay 不动；全被裁掉时 fail open 返回原文 |
| `tcpCandidatePolicy = ENABLED` | UDP 被代理/TUN/VPN 丢弃时的唯一退路 |
| `candidateNetworkPolicy = LOW_COST` | 优先 Wi-Fi/以太网，别把运营商 IP 塞进 SDP |
| `/api/info` + 页面提示 | 返回这条连接的 `local`（手机侧可达地址）、`remote`、`streaming` |
| 页面自动退避重连 5 次 + 秒数计时 | 不再静默卡住，失败会说出原因 |

判断链路是否真的通，别只看 TCP：**拿一个必然关闭的端口做对照**。这台 PC 上
Clash TUN 会把任意端口都"连上"，`Test-NetConnection` 全是假阳性。

## 10.3 仍然存在的限制

- 后台串流期间手机屏幕不镜像（管线画在离屏画布上），回前台自动恢复。
- 观众端与手机不在同一 /24 时，候选裁剪会 fail open（回到"广播全部候选"）。
- 单 consumer：App 的镜像与串流共用一条 anland 会话，新 offer 会按"一屏一编码器"
  拆掉旧连接，所以别指望同时开两个 viewer。
- 前台服务只保证进程不被冻结；系统极端省电策略下仍可能被杀，此时页面会显示
  "无法连接手机：串流可能已关闭"。

---

# 11. 拆仓 / 卡顿 / 首帧 / 换热点（2026-12-06 第三轮）

## 11.1 仓库拆分

`droidspaces-gpu-and-anland.md`、`droidspaces-virtual-display-sunshine.md` 迁到
**https://github.com/qyr0721/droidspaces-research**。本仓只留 App 内 WebRTC 推流。
`tools/probe-device.sh` 两个方向都要用，只留在 `anland-webrtc`，不重复放。

## 11.2 卡顿与首帧拉伸

症状：首次看到画面时全屏拉伸，几秒后恢复；拖动卡顿严重。

根因是负载：2640x1216@60 的像素量是 1080p 的 **3.4 倍**，手机硬编只能勉强
出帧，捕获缓冲区尺寸与编码尺寸在会话刚起来时短暂不一致，那一帧被拉伸绘制。

- `WebRtcConfig.DEFAULT_FPS` 60 -> 30；
- `WebRtcExporter.encodeSize()` 最长边压到 1920（2640x1216 -> **1920x884**）；
- 大画面时 `fps` 自适应降到 30；
- `webrtc_tap.c` 新增 `skip_geometry`：缓冲区尺寸与编码尺寸不符的帧不发，
  `AnlandRtc: tap` 统计新增 `geometry=` 计数，便于确认首帧拉伸是否消失。

像素量降到原来的 1/5，编码和传输压力同步下降。

## 11.3 换热点连不上：Android 网络能力过滤

比前两轮更根本的问题。手机同时有：

```
wlan0    192.168.31.175   INTERNET + VALIDATED   <- Android 默认网络（112）
wlan2    10.95.177.9      LOCAL_NETWORK（无 INTERNET）  <- 热点
rmnet    蜂窝 / IMS
ds-br0   172.28.0.1       容器网桥
```

libwebrtc 的 `NetworkMonitorAutoDetect` 只上报带 `INTERNET` capability 的
Network。**wlan2 没有这个 capability，所以 SDP 里永远不会出现 10.95.177.9 的
候选**。观众从 10.95.177.x 打开页面：TCP 信令能到（HTTP 服务器绑 0.0.0.0），
媒体却没有任何可配对的地址——浏览器表现就是一直"等待连接"。

`/api/info` 的 `gathered` 字段（裁剪前的全部候选）可以直接确认：
若里面没有观众网段，就是这一层的问题，改页面/改重试都没用。

修法（commit `5f45a9d`，**已编译，待上机验证**）：

- `ViewerNetwork.bind()`：信令知道观众来源 IP，遍历 `getAllNetworks()` 找同
  /24 的 Network，`bindProcessToNetwork()` 把进程绑到那张网卡；
- 必须在 `createPeerConnection()` **之前**绑定，ICE socket 才会建在正确网卡；
- `rewriteCandidates()` 把 answer 里的 host 候选地址改成实际绑定的地址；
- `stop()` 里 `unbind()`，流停了就恢复普通 Wi-Fi client 状态；
- 上一轮加的 `WebRTC-BindUsingDefaultNetwork/Disabled/` field trial 实测无效
  （候选没变化），保留但不要指望它解决 LOCAL_NETWORK。

**待验证**：手机 USB 在提交时掉线，新版 APK 已签名
（`anland-webrtc-arm64-signed.apk`）但尚未安装。重连后要验证的是：
从 `http://10.95.177.9:8090/?token=...` 打开，`/api/info` 的 `candidates`
里出现 `10.95.177.9`，且观众端 `decoded` 增长。
