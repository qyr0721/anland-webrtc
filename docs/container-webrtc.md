# 容器内 WebRTC 端点（热点场景的正路）

## 为什么必须换架构

Android App 里跑 libwebrtc，在手机开热点的场景下**不可能**连上。原因在 Android
网络栈，不在代码：

- 手机开热点时 `wlan2` 被标为 `LOCAL_NETWORK`（无 `NET_CAPABILITY_INTERNET`）；
- libwebrtc 的 `NetworkMonitorAutoDetect` 只上报有 INTERNET 能力的网络；
- 默认网络是蜂窝（10.183.200.110 / IPv6），SDP 里没有热点网段候选；
- 浏览器在 10.95.177.x，拿到运营商地址，ICE 永远 checking。

已验证无效的手段（别再试）：

| 手段 | 结果 |
|---|---|
| `WebRTC-BindUsingDefaultNetwork/Disabled/` field trial | 字符串在 libwebrtc 125 的 .so 里**不存在** |
| `bindProcessToNetwork(wlan2)` | libwebrtc 退化到只在 127.0.0.1/::1 建 ICE socket |
| `NetworkChangeDetectorFactory` 注入（伪装 WIFI + 主动 onNetworkConnect） | native 层只给 wlan2 一个 TCP active 端口 9 的占位候选，无 UDP |
| 关蜂窝 / 加 /32 路由 | 只解决 PC 侧，手机侧候选问题依旧 |

DroidVM 不受影响，因为它的 WebRTC 是**预编译 crosvm 的 `--webrtc-server`**，跑在 Linux
网络栈里（导出 virtio-gpu 帧），没有 Android 的 NetworkCapabilities 过滤。源码未公开
（`Droid-VM/crosvm` 公开分支里没有 webrtc 代码），无法照抄实现，但可以照抄**架构**：
把 WebRTC 端点放进 Linux 容器。

## 已验证可行的架构（2026-12-06，真机）

```
浏览器 (10.95.177.86)
   │  HTTP 信令 :8190  +  UDP ICE/RTP
   ▼
手机热点 10.95.177.9
   │  DNAT → 172.28.188.53
   ▼
Droidspaces ubuntu2 容器 (172.28.188.53)
   └─ aiortc rtc_sender.py (Python, Linux 网络栈)
        └─ 画面源：待接（当前是测试图案）
```

### 实测结果

```
t=1  state=new
PAGE: track / connecting / connected / datachannel open
t=6  state=connected  ice=connected  videoWidth=640
end  state=connected  ice=connected  videoWidth=640
```

浏览器截图确认测试图案正常显示，无黑屏无变形。**热点地址端到端打通**。

## 复现步骤

### 1. 容器里装依赖

```sh
apt-get update && apt-get install -y python3-venv ffmpeg
python3 -m venv /opt/rtc
/opt/rtc/bin/pip install aiortc aiohttp
```

注意：`pip install aiortc` 不会自动装 aiohttp（Debian 包冲突），要单独装。

### 2. 部署 PoC

`container/rtc_sender.py` 和 `container/viewer.html` 放进容器 `/opt/rtc/`。
rootfs 直接映射在手机 `/mnt/Droidspaces/ubuntu2`，容器内部只读时从宿主映射路径写。

### 3. 启动

```sh
cd /opt/rtc
RTC_PORT=8190 RTC_ADVERTISE=10.95.177.9 setsid /opt/rtc/bin/python rtc_sender.py \
  > /tmp/rtc.log 2>&1 < /dev/null &
```

`RTC_ADVERTISE` 必填：answer 里 host 候选会被改写成这个地址，否则浏览器拿到容器
IP 172.28.x 连不上。服务器脚本的 `rewriteCandidates` 先 `splitlines()` 再
`rstrip("\r")`，最后用 `\r\n` 拼回——直接替换会产生 `\r\r\n`，Edge 报
`a=setup:active Invalid SDP line`。

### 4. 手机上的网络转发（关键，全都要）

```sh
# TCP 信令 :8190 → 容器
iptables -t nat -A PREROUTING -p tcp -d 10.95.177.9 --dport 8190 \
  -j DNAT --to-destination 172.28.188.53:8190

# UDP ICE/RTP 高端口 → 容器（端口是动态的，必须整段转发）
iptables -t nat -A PREROUTING -p udp -d 10.95.177.9 --dport 10000:65000 \
  -j DNAT --to-destination 172.28.188.53

# 容器回包路由：Android 的 ip rule 把源 172.28/16 强制送 local_network 表，
# 那张表没有到 10.95.177.x 的路由，包会被丢。加更高优先级规则走 wlan2 表。
ip rule add from 172.28.0.0/16 to 10.95.177.0/24 lookup wlan2 pref 6000
```

最后一条是本轮最关键的发现：没有它，SYN 到手机、SYN-ACK 从容器出来到 ds-br0 后
就消失（tcpdump 只有 `ds-br0 In`，没有 `wlan2 Out`），任何 iptables SNAT 规则都
不生效——因为路由决策在 POSTROUTING 之前就把包分流走了。

### 5. 浏览器打开

```
http://10.95.177.9:8190/?token=48d3aaac8bc88ec0
```

用 `rtctest/ctest.js` 跑自动化验证（Edge 有 H.264）。

## 已知问题 / 下一步

- **画面源还没接**：当前 PoC 发的是 ffmpeg 生成的 test pattern。x11grab 抓到的是
  黑屏 + 鼠标，因为 KWin 的画面走 anland dma-buf，不在 X11 根窗口。
  下一步要在容器里拿到真实桌面：KWin screencast（D-Bus + PipeWire）、
  或给 anland 加一个容器内 consumer、或改用 qvnc 后端。
- **iptables/ip rule 是临时的**，重启手机/容器后要重加。正式方案应该用
  Droidspaces 的 `--port` 启动参数替代 DNAT，但策略路由仍需保留。
- 竖屏比例：容器 anland-1 输出固定 1920x1200，手机是 2640x1216 竖屏。
  容器方案里可以让 WebRTC 直接输出 1216x1920，避开 anland 的 mode 限制。
- 输入回传：DataChannel 已 open，但还没接到容器里的 KDE（要跑 uinput）。

## 2026-12-06 20:00 追加：容器内 consumer 验证通过

**容器内可以直接当 anland consumer，Android App 完全不需要了。**

实测（ubuntu2 容器，uid=0，`/run/display.sock`）：

```
connect(/run/display.sock) rc=0
set_screen_info(1216x1920 fmt=0) rc=0
broker 日志:
  consumer deposited 5 fds
  fds delivered to producer
  screen info 1216x1920 fmt=0
```

意义：
- 容器 root 满足 broker 的 uid==0 鉴权；
- `connect_to_deamon()` 是纯 POSIX Unix socket，1384 行 C 代码可直接 gcc 编译
  （容器里 apt install build-essential 即可）；
- screen info 由 consumer 指定，所以竖屏 1216x1920 绕开了 KWin 后端固定 1920x1200 的问题；
- producer（KWin）把帧渲染进容器提供的 dma-buf，**画面从这一刻起就在容器里**。

完整链路（已验证前 3 段）：

```
容器内 KWin(producer) → 容器 consumer (dma-buf) → [待移植] EGL 导入 → aiortc → DNAT → 浏览器
  ✅                      ✅                        ⬜              ✅      ✅       ✅
```

剩余工作：
1. 把 `webrtc_tap.c` 的 EGL 导入从 Android 版改写为 Mesa 版：
   Android 用 `eglCreateImageKHR` + `GL_TEXTURE_EXTERNAL_OES` + `ANativeWindowBuffer`；
   容器里要用 `EGL_LINUX_DMA_BUF_EXT` + `glReadPixels` 或 dma-buf → memfd → aiortc。
2. C consumer 持续收帧 → 通过共享内存/socket 把 RGB 帧喂给 Python aiortc。
3. DataChannel 输入经 uinput 回容器 KDE。

---

## 2026-12-06 20:45 追加：真实画面 + 输入已打通（上面三项全部完成，且都不需要 EGL / uinput）

```
容器 KWin (producer, llvmpipe)
   │ 渲染进 consumer 自己分配的 dma-buf
   ▼
/opt/anland/sink (C, consumer)            ← container/anland_sink.c
   ├─ /dev/dma_heap/system 分配 3 × 1216x1920 ABGR8888，mmap 常驻
   ├─ select_dmabuf → wait_render_done(render fence) → 直接读像素
   ├─ RGBA8888 → I420（BT.601）
   └─ 发布到 /dev/shm/anland_frames（3 槽、seqlock 式最新帧环）
        │
        ▼
rtc_sender.py (aiortc)  ── libx264/H.264 ── SRTP ──▶ 浏览器 <video>
        ▲
        └─ DataChannel JSON → /tmp/anland_input.sock (SOCK_DGRAM)
             → sink: InputEvent → push_input_event() → KWin
```

三个决定，都是把 Android 版的复杂度砍掉而不是搬过来：

1. **不要 EGL**。Android 版必须 `eglCreateImageKHR`，是因为 buffer 属于
   SurfaceFlinger，消费者只是借来看。容器里 buffer 是**自己**从 dma_heap 分配的，
   于是可以 `mmap` 直读 —— 而且容器里 EGL 只有 llvmpipe（`GBM platform:
   eglInitialize failed`，ZINK 选不到 pdev），本来也没有 GPU 能留住像素。
   HANDOFF §5.3① 那个「最高风险、只能上机看」的导入问题，在这条路径上**不存在**。
2. **不要 uinput**。consumer 本来就能给 producer 发 `INPUT_TYPE_*`，这是既有 wire
   协议（Android 版的触摸/键盘路径就是这么走的）。所以输入是
   `push_input_event()`，不新建虚拟设备、不碰 KWin 的 libinput。
3. **不改协议、不改 daemon、不改 producer**。daemon 与 `libdisplay_*` 一行没动。

### 实测（PKX110，热点 10.95.177.9，PC 10.95.177.86）

| 项 | 结果 |
|---|---|
| sink 出帧 | 8 秒渲染 414 帧（~52 fps 生产）、按 30 fps 闸门发布 187 帧、fence 超时 0 |
| 浏览器 | Edge：`connected` / 1216×1920 / 30 fps / RTT 5 ms / H.264（`CIT01_96`） |
| 画面 | 真实 Kubuntu 26.04 锁屏，竖屏不变形，无黑屏 |
| 输入 | 移动/点击/滚轮/键盘 13 个事件全部到达；锁屏被唤醒、密码框获得焦点、光标可见 |
| 容器内自测 | `container/client_test.py`：6 秒 179 帧，证明发送端本身没问题 |
| CPU（单核%） | kwin 98（llvmpipe 软件合成，与本方案无关）、sink 32、python 27 |

### 跑起来（一键）

```sh
# 把脚本推到手机
adb push container/host-up.sh container/host-down.sh container/host-net.sh \
    /data/local/tmp/anland-rtc/

# 启动：探测热点地址 / 容器地址 / compositor pid，装 DNAT + 策略路由，
# 起 sink + sender，最后打印带 token 的链接
adb shell "su -c 'sh /data/local/tmp/anland-rtc/host-up.sh'"

# 停止：杀两个进程并撤掉网络规则
adb shell "su -c 'sh /data/local/tmp/anland-rtc/host-down.sh'"
```

`host-up.sh` 替你做三件以前要手敲的事：探测地址、调 `host-net.sh`、用**正确的
nsenter 参数**起进程。其中 `-n` 是关键——漏了它 sender 会监听在宿主的网络栈上，
DNAT 转过去是死端口，观看页只表现为超时，没有任何报错。这个坑真实踩过一次：
宿主 `ss -lntp` 显示 8190 在监听、容器里 `ss` 什么都没有、PC 连不上。

**token 不再是源码里的常量**。取值顺序：`RTC_TOKEN` 环境变量 → `/opt/rtc/token`
→ 随机生成并写入（0600）。`host-up.sh` 首次运行生成一个并存在 `container/token`，
之后复用。旧版本所有部署共享同一个密钥，读过仓库的人能看任何一台的屏幕。

`RTC_BITRATE=6000000`（aiortc 默认 1 Mbps 会把 1216×1920 糊成一片，启动时改了
`codecs.h264.DEFAULT_BITRATE/MAX_BITRATE`）。

### 和 App 路线（8090）互斥

KWin 的 anland 后端只有 `m_primary` 一个会话（`anland_backend.cpp` 的
`consumer reconnected` / "This backend now serves a NEW consumer session"）。
两条路线同时连，先连的占着，后连的 `select_dmabuf` 返回 EAGAIN 后 sink 直接
`break` 退出（不重试）。

所以 8190 要出画面，必须先 `am force-stop com.anland.consumer`。`host-up.sh`
检测到 app 在跑会明确警告，而不是留一个黑屏让人猜。

### 调试入口

| 位置 | 看什么 |
|---|---|
| `/tmp/sink.log` | `dmabuf[i] fd=… mapped=…`、`input bridge listening`、退出时的 `rendered/published/timeouts/input` |
| `/tmp/rtc.log` | `frame source: … 3 slots`、`track frames=… seq=…`、`connection …` |
| `GET /api/info` | `frames.seq` 在涨 = sink 在发帧；`input_events` 在涨 = 输入到达 |
| 浏览器 DevTools | `pc.getStats()` 的 `inbound-rtp.frameWidth/framesPerSecond` |

判据：**`frames.seq` 不涨 → sink 没拿到帧（看 sink.log）；`input_events` 涨但桌面
没反应 → 坐标/键码映射；画面糊 → 码率。**

`sink.log` 里出现 `select_dmabuf(1): Resource temporarily unavailable` 紧跟
`loop done: rendered=0`，是 app 占着显示会话（见上一节），不是网络问题。

### 仍然没做

- ~~宿主规则不持久~~ **已解决**：`container/boot.sh` 装到 `/data/adb/service.d/`，
  开机轮询等热点出现后补 iptables + ip rule；容器侧 `run_at_boot=1`，systemd 单元
  已 enabled，sink/sender 随容器自起。**开关**：`touch /data/adb/anland-rtc/disabled`
  即跳过（日志 `/data/adb/anland-rtc/boot.log`）。
- **自启不覆盖"热点晚于 5 分钟才开"**：脚本最多等 5 分钟，超时就退出，需要手动
  `host-up.sh`。开机时热点默认不开的机器会走到这条路径。
- **单观看端**、令牌明文在 URL、HTTP 无 TLS（局域网够用）。页面、`/api/info`、
  `/offer` 三处现在都校验 token 且用 `compare_digest`，但同网段仍可嗅探 URL
  拿到令牌——要真安全得上 TLS + 短期令牌。
- **码率策略**：静态画面 ~2 Mbps，一旦变化冲到 17 Mbps。要么按需编码（只在
  damage 时发），要么把分辨率降到 810×1280 换帧率。
- **触摸语义**：现在走绝对指针（桌面用法）；手机竖屏观看想用手指直接点时，
  观看页要改发 `t:"touch"`，sink 侧已经支持（`T` 行 → `INPUT_TYPE_TOUCH` +
  `TOUCH_FRAME`），只是当前 viewer 没启用。

