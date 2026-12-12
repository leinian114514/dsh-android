# -*- coding: utf-8 -*-
"""DSH 文字图标 + 右下角「非官方」角标。

技术现实：launcher 图标最小 48dp。48px 画布上写「非官方」三个字，
字号只有 3~4px，等于糊成一个灰点。所以：
  · 512 / 192 上标签可读
  · 96 及以下基本只能看出「有个角标」
如果要求所有尺寸都读得清，正解是把标语放在 App 名称或启动页，而不是图标。
"""
import os

from PIL import Image, ImageDraw, ImageFont

# 输出目录：项目内的 build/icon-preview（build/ 已在 .gitignore 里）。
# 不要写死个人机器上的素材路径 —— 这个脚本会随仓库公开，
# 写死 `E:\AI\_assets\AI立绘` 既泄露目录结构，也让别人 clone 下来直接跑不起来。
OUT = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'build', 'icon-preview')
SIZES = [48, 72, 96, 144, 192]
PREVIEW = 512
FONT = r'C:\Windows\Fonts\arialbd.ttf'
FONT_CN = r'C:\Windows\Fonts\msyhbd.ttc'

BG = (27, 42, 74)        # 深藏蓝
FG = (255, 255, 255)
BADGE_BG = (255, 255, 255, 46)   # 半透明白胶囊
BADGE_FG = (240, 244, 255)


def cn_font(size):
    for p in (FONT_CN, r'C:\Windows\Fonts\msyh.ttc', FONT):
        if os.path.isfile(p):
            return ImageFont.truetype(p, size)
    raise SystemExit('没有中文字体')


def render(size, text='DSH', badge='非官方'):
    scale = 4
    S = size * scale
    img = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # 圆角底
    d.rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.22), fill=BG + (255,))

    # 主文字 DSH：缩到 0.56 宽度，整体上移，给右下角让位
    fs = int(S * 0.36)
    font = ImageFont.truetype(FONT, fs)
    bbox = d.textbbox((0, 0), text, font=font)
    tw = bbox[2] - bbox[0]
    if tw > 0:
        fs = int(fs * (S * 0.56) / tw)
        font = ImageFont.truetype(FONT, fs)
        bbox = d.textbbox((0, 0), text, font=font)
    tw = bbox[2] - bbox[0]
    th = bbox[3] - bbox[1]
    x = (S - tw) / 2 - bbox[0]
    y = S * 0.44 - th / 2 - bbox[1]
    d.text((x, y), text, font=font, fill=FG + (255,))

    # 右下角胶囊标签
    if badge:
        # 占位符字号 0.10S（试过 0.075S，实机上偏小看不清）。
        # 再大就会顶到 DSH 的字母下缘（DSH 底部约在 0.62S，胶囊上沿 0.78S，还剩 0.16S 余量）。
        bfs = max(6, int(S * 0.10))
        bf = cn_font(bfs)
        bb = d.textbbox((0, 0), badge, font=bf)
        bw = bb[2] - bb[0]
        bh = bb[3] - bb[1]
        padx = int(bfs * 0.50)
        pady = int(bfs * 0.28)
        cw = bw + padx * 2
        ch = bh + pady * 2
        margin = int(S * 0.048)
        cx1 = S - margin - cw
        cy1 = S - margin - ch
        # 半透明胶囊
        layer = Image.new('RGBA', (S, S), (0, 0, 0, 0))
        dl = ImageDraw.Draw(layer)
        dl.rounded_rectangle([cx1, cy1, cx1 + cw, cy1 + ch],
                             radius=ch // 2, fill=BADGE_BG)
        img.alpha_composite(layer)
        d = ImageDraw.Draw(img)
        d.text((cx1 + padx - bb[0], cy1 + pady - bb[1]), badge, font=bf,
               fill=BADGE_FG + (255,))

    return img.resize((size, size), Image.LANCZOS)


def main():
    os.makedirs(OUT, exist_ok=True)
    p = os.path.join(OUT, 'icon-dsh-badge.png')
    render(PREVIEW).save(p)
    print('预览:', p)
    for s in SIZES:
        render(s).save(os.path.join(OUT, 'icon-dsh-badge-%d.png' % s))
        print('  %dpx ok' % s)

    # 对比图：带角标 vs 不带，同时还放几个小尺寸直观对比可读性
    # 「v1 无角标」那张是历史参考图，不是本项目产物 —— 找不到就跳过，
    # 别为了做对比图去依赖某台机器上的个人素材目录。
    v1 = os.path.join(OUT, 'icon-dsh-v1-deepblue.png')
    if not os.path.isfile(v1):
        print('跳过对比图：没有 %s（可选，把历史无角标图放这就行）' % v1)
        return
    names = [v1, p]
    labels = ['v1 无角标', 'v1 + 非官方角标']
    pad = 28
    cell = PREVIEW
    smalls = [192, 96, 48]
    small_w = sum(smalls) + 20 * (len(smalls) - 1)
    W = max(len(names) * cell + (len(names) + 1) * pad, small_w + 2 * pad)
    H = cell + 90 + max(smalls) + 70
    sheet = Image.new('RGBA', (W, H), (248, 249, 252, 255))
    dd = ImageDraw.Draw(sheet)
    lab = cn_font(28)
    for i, (n, lb) in enumerate(zip(names, labels)):
        im = Image.open(n)   # names 里已经是绝对路径
        x = pad + i * (cell + pad)
        sheet.alpha_composite(im, (x, pad))
        dd.text((x, pad + cell + 12), lb, font=lab, fill=(60, 60, 70, 255))
    # 下面一行：192/96/48 实际大小的角标版
    y0 = pad + cell + 70
    x = pad
    for sm in smalls:
        im = Image.open(os.path.join(OUT, 'icon-dsh-badge-%d.png' % sm))
        sheet.alpha_composite(im, (x, y0))
        dd.text((x, y0 + sm + 6), '%dpx' % sm, font=cn_font(20), fill=(110, 110, 120, 255))
        x += sm + 20
    sp = os.path.join(OUT, '_DSH图标-角标对比.png')
    sheet.save(sp)
    print('对比图:', sp)


if __name__ == '__main__':
    main()
