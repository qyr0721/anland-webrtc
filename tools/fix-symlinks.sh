#!/bin/sh
# Windows 检出修复：把 git 的 symlink 条目还原成真正的符号链接。
#
# 为什么需要它：本仓库有 167 个文件在 git 里是 mode 120000（符号链接），例如
#   consumers/anland_v5/common      -> ../../common
#   libdisplay_producer/protocol.h  -> ../common/protocol.h
# Windows 上（core.symlinks=false 或无权限）git 会把它们写成「内容只有目标路径的普通
# 文本文件」。于是 CMake 报找不到 display_consumer.c / protocol.h，报错却不指向真因。
#
# 本脚本只处理 mode=120000 的条目，且绝不会执行 `git checkout -- .`：
# 后者会顺带丢弃工作区里所有未提交的修改（这是踩过的坑）。
#
# 用法：
#   sh tools/fix-symlinks.sh          # 有未提交修改时拒绝执行
#   sh tools/fix-symlinks.sh --force  # 仍只动 symlink 路径
set -e
cd "$(dirname "$0")/.."

FORCE=0
[ "$1" = "--force" ] && FORCE=1

if [ "$FORCE" -eq 0 ]; then
    # 只关心「被修改」的文件；untracked（??）不受影响，不用管。
    dirty=$(git status --porcelain | grep -E '^(.M|M.|MM|AM|MD)' | head -5 || true)
    if [ -n "$dirty" ]; then
        echo "工作区有未提交的修改，先提交或备份，再跑本脚本：" >&2
        echo "$dirty" >&2
        echo "（为安全起见已中止；确认无碍可加 --force）" >&2
        exit 1
    fi
fi

git config core.symlinks true

# 注意：这里不能用 xargs —— 本机/Agent 环境的环境变量块约 30KB，贴着 Windows 32KB
# 上限，xargs 自己就会报 "environment is too large for exec"（与构建失败同源）。
# 改用位置参数一次性交给 git checkout。
LIST=${TMPDIR:-/tmp}/.anland-symlinks.$$
git ls-files -s | awk '$1 == "120000" { print $4 }' > "$LIST"
total=$(wc -l < "$LIST" | tr -d ' ')

set --
while IFS= read -r f; do
    set -- "$@" "$f"
done < "$LIST"
[ "$#" -gt 0 ] && git checkout -- "$@"
rm -f "$LIST"

links=0
for f in "$@"; do
    [ -L "$f" ] && links=$((links + 1))
done

echo "symlink 条目 $total，已是真链接 $links"
if [ "$links" -ne "$total" ]; then
    echo "仍有 $((total - links)) 个未修复。若在 Windows 上，可能是：未开启开发者模式、" >&2
    echo "或当前用户无创建符号链接权限（需 SeCreateSymbolicLinkPrivilege）。" >&2
    echo "变通：用 WSL / Linux 侧编译，或在管理员 Git Bash 里重跑。" >&2
    exit 1
fi
echo OK
