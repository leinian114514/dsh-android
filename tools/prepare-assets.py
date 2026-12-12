#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 GitHub Release 拉取构建所需的大资源文件。

仓库故意不包含下面三个文件（合计约 229 MB）：

    app/src/main/assets/pkg-dsh.bin                   162 MB   node 运行时打包
    app/src/main/assets/runtime-lib.bin                18 MB   node 运行时依赖
    app/src/main/jniLibs/arm64-v8a/libnodebionic.so    48 MB   bionic node 主程序

原因：GitHub 单文件上限 100 MB（pkg-dsh.bin 直接超了），而且二进制进 git 历史
会让仓库重到没人愿意克隆。

用法
----
    # 从 Release 下载
    python tools/prepare-assets.py --from-release <owner>/<repo> v1.0.0

    # 网络不通时走代理（GitHub 在国内常被 RST）
    python tools/prepare-assets.py --from-release <owner>/<repo> v1.0.0 \
        --proxy https://gh-proxy.com/

    # 从本地目录复制（自己打包好了的话）
    python tools/prepare-assets.py --from-dir /path/to/assets

    # 只看要干什么，不实际下载
    python tools/prepare-assets.py --from-release x/y v1 --dry-run
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys
import urllib.error
import urllib.request

# Windows 的控制台默认走 GBK，脚本里那些 ✓ ✗ ▶ 会直接 UnicodeEncodeError 把
# 整个下载过程打断（在还没开始下载的时候）。统一把两个流切成 UTF-8；
# reconfigure 是 3.7+ 才有的，没有就退回去让 errors='replace' 兜住。
for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass

# 资源清单：Release 里的文件名 -> 仓库内的落地路径 + 期望大小（字节，用于校验）
# ⚠️ 这两个 .bin 的大小在 2026-12-13 repack 后变小了（不是丢内容，是 tar 头洗干净 +
#    排序后 gzip 压得更好；条目内容和总字节数都核对过，与旧包完全一致）。
#    以后每次 repack 都要同步更新这里的数字，否则别人克隆下来会被大小校验判死。
ASSETS = [
    ('pkg-dsh.bin', 'app/src/main/assets/pkg-dsh.bin', 141745753),
    ('runtime-lib.bin', 'app/src/main/assets/runtime-lib.bin', 18899983),
    ('libnodebionic.so', 'app/src/main/jniLibs/arm64-v8a/libnodebionic.so', 50993616),
]

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def human(n: int) -> str:
    return '%.1f MB' % (n / 1024 / 1024)


def check_done(dst: str, expect: int) -> bool:
    """目标文件已经在且大小对得上就算完成。"""
    if not os.path.isfile(dst):
        return False
    got = os.path.getsize(dst)
    if got == expect:
        print('  ✓ 已存在 %s (%s)' % (os.path.relpath(dst, ROOT), human(got)))
        return True
    print('  ⚠️ 已存在但大小不对 %s：%d != %d，会重新拉' % (os.path.relpath(dst, ROOT), got, expect))
    return False


def download(url: str, dst: str, expect: int, dry: bool) -> bool:
    if dry:
        print('  [dry-run] 会下载 %s -> %s' % (url, os.path.relpath(dst, ROOT)))
        return True
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    tmp = dst + '.part'
    print('  下载 %s' % url)
    try:
        req = urllib.request.Request(url, headers={'User-Agent': 'prepare-assets/1.0'})
        with urllib.request.urlopen(req, timeout=60) as r, open(tmp, 'wb') as f:
            total = int(r.headers.get('Content-Length') or 0)
            got = 0
            while True:
                chunk = r.read(1024 * 256)
                if not chunk:
                    break
                f.write(chunk)
                got += len(chunk)
                if total:
                    pct = got * 100 // total
                    print('\r    %s / %s (%d%%)' % (human(got), human(total), pct), end='', flush=True)
        print()
    except urllib.error.HTTPError as e:
        print('\n  ✗ HTTP %s：%s' % (e.code, url))
        if os.path.exists(tmp):
            os.remove(tmp)
        return False
    except Exception as e:
        print('\n  ✗ 下载失败：%s' % e)
        if os.path.exists(tmp):
            os.remove(tmp)
        return False

    got = os.path.getsize(tmp)
    if expect and got != expect:
        print('  ✗ 大小对不上：%d != %d（文件损坏或 Release 版本不对）' % (got, expect))
        os.remove(tmp)
        return False
    os.replace(tmp, dst)
    print('  ✓ %s (%s)' % (os.path.relpath(dst, ROOT), human(got)))
    return True


def main() -> int:
    ap = argparse.ArgumentParser(description='拉取构建所需的大资源文件')
    ap.add_argument('--from-release', nargs=2, metavar=('OWNER/REPO', 'TAG'),
                    help='从 GitHub Release 下载')
    ap.add_argument('--from-dir', help='从本地目录复制（目录里放那三个文件）')
    ap.add_argument('--proxy', default='', help='给 GitHub 地址加代理前缀，如 https://gh-proxy.com/')
    ap.add_argument('--dry-run', action='store_true', help='只打印要做什么')
    a = ap.parse_args()

    if not a.from_release and not a.from_dir:
        ap.error('得给 --from-release 或 --from-dir 之一')

    print('目标仓库根：%s' % ROOT)
    print()

    ok = True
    for name, rel, expect in ASSETS:
        dst = os.path.join(ROOT, rel)
        print('▶ %s  (%s)' % (rel, human(expect)))
        if check_done(dst, expect):
            continue

        if a.from_dir:
            # 按三种可能的位置找，谁先命中用谁：
            #   ① from_dir/<相对路径>        —— 指向另一个完整项目目录时用这个
            #   ② from_dir/<文件名>          —— 平铺目录
            #   ③ 都没有就报错
            cands = [
                os.path.join(a.from_dir, rel.replace('/', os.sep)),
                os.path.join(a.from_dir, name),
            ]
            src = next((c for c in cands if os.path.isfile(c)), None)
            if not src:
                print('  ✗ 本地找不到 %s（试过 %s）' % (name, ' 和 '.join(cands)))
                ok = False
                continue
            if a.dry_run:
                print('  [dry-run] 会复制 %s -> %s' % (src, rel))
                continue
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            shutil.copy2(src, dst)
            print('  ✓ 复制完成 (%s)' % human(os.path.getsize(dst)))
        else:
            owner_repo, tag = a.from_release
            url = 'https://github.com/%s/releases/download/%s/%s' % (owner_repo, tag, name)
            if a.proxy:
                url = a.proxy.rstrip('/') + '/' + url
            if not download(url, dst, expect, a.dry_run):
                ok = False
        print()

    if not ok:
        print('有文件没搞定。常见原因：')
        print('  · Release 里没有这个 tag / 文件名不对')
        print('  · GitHub 被 RST —— 加 --proxy https://gh-proxy.com/')
        print('  · 自己打包的话用 --from-dir')
        return 1

    print('全部就位。可以构建了：')
    print('  ./gradlew clean assembleRelease')
    return 0


if __name__ == '__main__':
    sys.exit(main())
