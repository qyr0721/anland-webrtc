# tools/ — 离线核对脚本

本机没有 JDK / Android SDK，下面这两个脚本是本次开发的「眼睛」：**不凭记忆写 API**。

## `javap.py` —— 读 AAR 里的真实方法签名

```bash
curl -L -o webrtc.aar \
  https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/125.6422.07/android-125.6422.07.aar
unzip -o webrtc.aar classes.jar -d aar

python tools/javap.py aar/classes.jar PeerConnection
python tools/javap.py aar/classes.jar 'PeerConnection$Observer'
```

内嵌类用 `$` 作分隔（如 `PeerConnection$RTCConfiguration`）。输出包含方法、字段、构造
函数的真实签名，等价于 `javap` 的公开视图，但**不需要 JDK**。

## `fields.py` —— 只看字段与常量

```bash
python tools/fields.py aar/classes.jar 'RtpParameters$Encoding'
python tools/fields.py aar/classes.jar 'PeerConnection$PeerConnectionState'
```

枚举常量、`public final` 字段的调试用；比 `javap.py` 输出更短。

## `parse_java.py` —— Java 语法自检

```bash
python -m pip install javalang
python tools/parse_java.py              # 默认检查 WebRTC 相关文件
python tools/parse_java.py path/A.java  # 或指定文件（相对仓库根）
```

**只查语法，不查类型**。类型层面只能等装了 JDK 真编译，或靠 `javap.py` 对着 AAR 逐条核对。
