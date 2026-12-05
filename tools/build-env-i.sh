#!/bin/sh
# 用「干净环境」调用 gradle。
#
# 为什么需要它：Agent 环境（以及本机）的环境变量合计约 30KB，贴着 Windows 32KB
# 的环境块上限，AGP 调 cmake/ninja 时会报
#   xargs: environment is too large for exec
# 构建因此直接失败，且报错不指向真因。这个脚本只把构建真正需要的变量传进去。
#
# 用法：
#   sh tools/build-env-i.sh --version                    # 验证环境
#   sh tools/build-env-i.sh :app:assemblePlainRelease    # 编译
#   sh tools/build-env-i.sh clean :app:assemblePlainRelease
#
# 可覆盖的变量（都有默认值，默认值适合本机布局）：
#   ANLAND_PROJECT    Android 工程目录（默认 <repo>/consumers/anland_v5/android_consumer）
#   ANLAND_TOOLCHAIN  工具链根目录（含 jdk17/、gradle-*/、sdk/）
#   JAVA_HOME / ANDROID_HOME / GRADLE 也可直接指定
set -e

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
PROJ=${ANLAND_PROJECT:-$REPO_ROOT/consumers/anland_v5/android_consumer}

# Windows 路径 <-> POSIX 路径。没有 cygpath（Linux/macOS）时原样使用。
w() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
# 正斜杠的 Windows 路径（C:/Users/...）。写 local.properties 必须用它：
# .properties 里反斜杠是转义符，C:\Users 会被解释成 \U 转义，Gradle 于是报
# 「文件名、目录名或卷标语法不正确」——报错完全不指向真因。
m() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }

DEFAULT_TOOL=${LOCALAPPDATA:-}
if [ -n "$DEFAULT_TOOL" ]; then
    DEFAULT_TOOL=$(w "$DEFAULT_TOOL")
    DEFAULT_TOOL="$DEFAULT_TOOL\\android-toolchain"
fi
TOOL=${ANLAND_TOOLCHAIN:-$DEFAULT_TOOL}
TOOL_POSIX=$(if [ -n "$TOOL" ] && command -v cygpath >/dev/null 2>&1; then cygpath -u "$TOOL"; else printf '%s' "$TOOL"; fi)

# JDK：优先显式 JAVA_HOME，其次工具链内的 jdk17
JH=${JAVA_HOME:-}
[ -n "$JH" ] || JH="$TOOL\\jdk17"
JH_POSIX=$(if command -v cygpath >/dev/null 2>&1; then cygpath -u "$JH" 2>/dev/null || printf '%s' "$JH"; else printf '%s' "$JH"; fi)

# SDK：优先显式 ANDROID_HOME / ANDROID_SDK_ROOT，其次工具链内的 sdk
AH=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
[ -n "$AH" ] || AH="$TOOL\\sdk"

# Gradle：显式 GRADLE > 工具链内 gradle-*/bin/gradle > PATH 上的 gradle
GRADLE_BIN=${GRADLE:-}
if [ -z "$GRADLE_BIN" ] && [ -d "$TOOL_POSIX" ]; then
    for d in "$TOOL_POSIX"/gradle-*/bin/gradle; do
        [ -x "$d" ] && GRADLE_BIN=$d
    done
fi
if [ -z "$GRADLE_BIN" ]; then
    if [ -x "$PROJ/gradlew" ]; then
        GRADLE_BIN=$PROJ/gradlew
    elif command -v gradle >/dev/null 2>&1; then
        GRADLE_BIN=$(command -v gradle)
    else
        echo "找不到 gradle：设 GRADLE=/path/to/gradle，或装到 \$ANLAND_TOOLCHAIN/gradle-*/" >&2
        exit 127
    fi
fi

if [ ! -d "$PROJ" ]; then
    echo "工程目录不存在: $PROJ（用 ANLAND_PROJECT 指定）" >&2
    exit 1
fi

JAVA_BIN_DIR=$(dirname "$JH_POSIX")/bin

# env -i 里必须给 Windows 风格的路径，否则 JVM / cmake 起不来
TEMP_WIN=$(w "${TMPDIR:-${TEMP:-/tmp}}")
USERPROFILE_WIN=$(w "$HOME")
HOMEDRIVE_WIN=${USERPROFILE_WIN%%:*}:      # C:\Users\x  ->  C:
HOMEPATH_WIN=${USERPROFILE_WIN#*:}         # C:\Users\x  ->  \Users\x

# local.properties 不入库（gitignore），缺少时按 ANDROID_HOME 自动生成，
# 省掉一个「照文档手敲却敲错」的机会。已存在则不动（可能是有意指向别的 SDK）。
if [ ! -f "$PROJ/local.properties" ] && [ -n "$AH" ]; then
    printf 'sdk.dir=%s\n' "$(m "$AH")" > "$PROJ/local.properties"
    echo "已生成 $PROJ/local.properties : sdk.dir=$(m "$AH")" >&2
fi

if [ ! -d "$(m "$AH" 2>/dev/null || printf '%s' "$AH")" ] && [ -n "$AH" ]; then
    echo "警告：ANDROID_HOME 不存在: $AH（先装 SDK，或设 ANLAND_TOOLCHAIN/JAVA_HOME/ANDROID_HOME）" >&2
fi

exec env -i \
    SystemRoot='C:\Windows' \
    ComSpec='C:\Windows\system32\cmd.exe' \
    windir='C:\Windows' \
    PATHEXT='.COM;.EXE;.BAT;.CMD' \
    TEMP="$TEMP_WIN" \
    TMP="$TEMP_WIN" \
    USERPROFILE="$USERPROFILE_WIN" \
    HOMEDRIVE="$HOMEDRIVE_WIN" \
    HOMEPATH="$HOMEPATH_WIN" \
    HOME="$HOME" \
    GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}" \
    JAVA_HOME="$JH" \
    ANDROID_HOME="$AH" \
    ANDROID_SDK_ROOT="$AH" \
    ANLAND_TOOLCHAIN="$TOOL" \
    PATH="/c/Windows/system32:/c/Windows:/c/Windows/System32/Wbem:/c/Windows/System32/WindowsPowerShell/v1.0:$JAVA_BIN_DIR:$(dirname "$GRADLE_BIN"):/usr/bin:/bin" \
    "$GRADLE_BIN" -p "$(w "$PROJ")" "$@"
