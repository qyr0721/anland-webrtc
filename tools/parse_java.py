"""语法自检：解析改过的 Java 文件。

本机没有 JDK 时，这是唯一的「编译级」检查：只能查语法，不查类型。
用 javalang（pip install javalang），对仓库内消费者 app 的源码逐个 parse。

用法（在仓库根目录）：python tools/parse_java.py [相对路径...]
不带参数时检查 WebRTC 相关的新类 + 三个被改过的既有类。
"""

import glob
import io
import os
import sys

import javalang

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "consumers", "anland_v5", "android_consumer",
                    "app", "src", "main", "java", "com", "anland", "consumer")

DEFAULT = (
    sorted(glob.glob(os.path.join(JAVA, "webrtc", "*.java")))
    + [os.path.join(JAVA, n) for n in ("Native.java", "MainActivity.java",
                                       "SettingsActivity.java")]
)


def main(argv):
    targets = [os.path.join(ROOT, a) for a in argv] if argv else DEFAULT
    bad = 0
    for path in targets:
        try:
            javalang.parse.parse(io.open(path, encoding="utf-8").read())
            print("ok    %s" % os.path.basename(path))
        except Exception as exc:  # noqa: BLE001 - 报告任何解析失败
            bad += 1
            print("FAIL  %s -> %s" % (os.path.basename(path), exc))
    print("%d file(s), %d failure(s)" % (len(targets), bad))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
