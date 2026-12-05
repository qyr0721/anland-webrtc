# tools/ — 构建辅助与离线核对脚本

## 构建（Windows 检出必做）

```bash
sh tools/fix-symlinks.sh                    # 还原 167 个 mode=120000 的符号链接
sh tools/build-env-i.sh :app:assemblePlainRelease
```

**`fix-symlinks.sh`**：Windows 上 git 会把符号链接检出成「内容只有目标路径的文本文件」，
导致 CMake 报找不到 `display_consumer.c`（报错不指向真因）。脚本只处理 mode=120000 的条目，
逐路径 `git checkout`，**不碰任何有修改的文件**；工作区脏时会拒绝执行（`--force` 可跳过该检查）。
刻意不用 `xargs` —— 见下。

**`build-env-i.sh`**：用 `env -i` 只传构建必需的变量后调用 gradle。当前环境变量合计约 30KB，
贴着 Windows 32KB 上限，直接跑 `gradle` 会让 AGP 调 cmake/ninja 时报
`xargs: environment is too large for exec`。可覆盖 `ANLAND_PROJECT` / `ANLAND_TOOLCHAIN` /
`JAVA_HOME` / `ANDROID_HOME` / `GRADLE`。

它还会在 `local.properties` 缺失时按 `ANDROID_HOME` 自动生成（`cygpath -m` 的正斜杠形式）。
手写的话**必须用正斜杠**：`.properties` 里反斜杠是转义符，`C:\Users` 的 `\U` 会被当 Unicode
转义，Gradle 报「文件名、目录名或卷标语法不正确」。

> 注意这个坑会连坐：`xargs` 命令**自己**也会因环境块过大而失败，所以这两个脚本里都避免用它。

## 离线核对（没有 JDK 时也能读 AAR）

本机没有 JDK / Android SDK，下面这几个脚本是本次开发的「眼睛」：**不凭记忆写 API**。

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
