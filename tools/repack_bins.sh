#!/usr/bin/env bash
# 把 assets 里的 .bin（gzip 过的 tar）重新打一遍，抹掉 owner / mtime。
#
# 为什么要这个：tar 默认把打包机器的「用户名 / 组 ID」写进每个条目的头里，
# 一 grep 就能反推出打包者的账号名 —— 属于「真实路径与用户名」那一类。
# gzip 还会在头里记打包时间和原始文件名，用 -n 去掉。
#
# 用法：bash repack_bins.sh <输入.bin> <输出.bin>
set -e
IN="$1"; OUT="$2"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

gzip -dc "$IN" > "$WORK/in.tar"
mkdir "$WORK/x"
tar -xf "$WORK/in.tar" -C "$WORK/x"

# --owner/--group + --numeric-owner：条目头里的 uid/gid 和名字都归零
# --mtime：所有条目同样的时间（固定值，避免泄露构建日期）
# 排序保证可复现：同样的输入，字节级同样的输出
( cd "$WORK/x" && find . -print0 | LC_ALL=C sort -z | \
  tar --null --no-recursion --owner=0 --group=0 --numeric-owner \
      --mtime='2026-01-01 00:00:00 UTC' -cf "$WORK/out.tar" --files-from - )

gzip -9 -n -c "$WORK/out.tar" > "$OUT"
echo "  打包完成 $(stat -c%s "$OUT" 2>/dev/null || echo '?') 字节"
