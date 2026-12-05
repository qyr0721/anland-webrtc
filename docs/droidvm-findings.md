# DroidVM 调研记录

> 目的：把「参考 droidvm」这句话落到具体代码事实，避免接手者重做一遍调研。
> 结论在第 4 节，赶时间直接看那里。

## 1. 涉及仓库

| 仓库 | 作用 |
|---|---|
| `Droid-VM/DroidVM` | Android 端 App（Kotlin/Java，含 `webui/`） |
| `Droid-VM/DroidVM-Daemon` | 设备侧守护进程（C++），负责拼 crosvm 命令行 |
| `Droid-VM/DroidVM-WebUI` | 浏览器前端资源 |
| crosvm（上游 Google） | 真正的虚拟机 + 显示出口 |

`DroidVM` 仓库里 `grep -ri webrtc` 只有 3 个命中文件，全部与「展示链接」有关：

```
app/src/main/java/cn/classfun/droidvm/lib/store/vm/DisplayExporter.java
app/src/main/java/cn/classfun/droidvm/lib/store/vm/DisplayTransportCap.java
app/src/main/java/cn/classfun/droidvm/ui/vm/display/webrtc/WebrtcShareDialog.java
```

`DisplayTransportCap` 只声明能力和端口号；`WebrtcShareDialog` 请求 `vm_webrtc_info`，
把返回的 `http://host:port/?token=…` 显示出来让人复制。**没有任何 `org.webrtc.*` 引用**，
没有 `PeerConnectionFactory`、没有 `VideoCapturer`、`app/build.gradle` 里也没有
`webrtc-sdk` 之类的依赖。

## 2. 真正的端点：crosvm 的 `--webrtc-server`

`DroidVM-Daemon/vm/crosvm_command.cpp` 在拼接 crosvm 启动参数时，按 `DisplayExporter`
的能力决定是否加上：

```
--webrtc-server <host>:<port>,token=<token>
```

crosvm 侧提供：

- 一页自带观看页（浏览器打开即出画面，无需外部前端）；
- 硬件 H.264/H.265 编码（走 virtio-gpu 的显示资源）；
- 输入经 **DataChannel** 回传到 guest（鼠标/键盘/触摸）；
- token 放在 URL query，用于「谁可以连这次会话」。

所以 DroidVM 的整体形态是：**设备上有个进程自带 WebRTC 端点 → App 只负责发现和展示
链接**。这也是为什么它的代码量看起来「几乎没有 WebRTC 实现」。

## 3. anland 与 DroidVM 的结构差异

| | DroidVM | anland 5.x |
|---|---|---|
| 谁拥有帧 | crosvm 进程内，帧是 virtio-gpu 资源 | 容器内合成器渲染进**消费者自己 Surface 的 dma-buf** |
| 显示路径 | crosvm → WebRTC / 或 WebUI 推流 | 消费者 dequeue buffer → producer 渲染 → 消费者 `queueBuffer` 给 SurfaceFlinger |
| 消费者是否读像素 | 不适用 | **从不读像素**（零拷贝是它的核心卖点） |
| Android 侧权限 | 展示链接 | 持有全部帧、输入通道、网络权限 |
| 可挂载点 | crosvm 参数里加一个 flag | 必须在 `queueBuffer` 之前把 buffer「借出来」读一次 |

结论：anland 没有「顺手接一条线」的位置，**必须新增一个 EGL tap**。

## 4. 最终采用的形态（复刻的部分 / 不复刻的部分）

复刻（形态层面）：

- 端点由**设备侧**提供，不是云端中转 → 局域网直连，延迟最低；
- 观看端是**一页 HTML**，不需要装客户端；
- 链接带 `token`，控制「谁能建立会话」；
- 输入走 **DataChannel**，不额外开 socket。

不复刻（因为结构不同）：

- 不把 crosvm 拉进来，不引入 virtio-gpu 显示资源路径；
- 不新增 wire 协议 —— anland 已有 `INPUT_TYPE_TOUCH / KEY / POINTER_AXIS /
  POINTER_BUTTON / TEXT_INPUT`，足够表达观看端的全部输入；
- 不做 WebUI 那一套工程化前端，观看页是单个 355 行的自包含 HTML。

## 5. 参考价值还剩什么

1. **参数化的思路**：`--webrtc-server host:port,token=` 这种「一行参数开一个出口」的
   设计，对应到本仓库就是设置页里的四个字段（开关/端口/码率/帧率）+ 令牌。
2. **非 trickle 的取舍**：局域网内等 ICE 收集完再交换 SDP，省掉一个状态机，值得抄。
3. **输入即 DataChannel 文本行**：比开第二个 socket 或走 HTTP 轮询稳，也天然有序。
4. **硬件编码优先**：crosvm 明确用 H.264/H.265 硬编，对应到 libwebrtc 就是
   `DefaultVideoEncoderFactory` + 观看页 `setCodecPreferences` 把 H.264 排第一。

## 6. 如果以后要走「守护进程侧出口」

DroidVM 那条路（daemon 里开端点）在 anland 里的等价物是：让 `display_daemon` 对合成器
输出再挂一个 tap，或让 producer 把帧同时写进一个编码进程。收益是**窗口关掉也能推流**、
可多观看端；代价是要动 daemon 和 IPC，脱离「只改 Android 消费者一个 app」的干净边界。
见 `HANDOFF.md` §10 第 6 项。
