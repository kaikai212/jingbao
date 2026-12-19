# -*- coding: utf-8 -*-
"""APK 图标 → 数据集增强集（配合直接标注/训练流程）
- 图标来自 sky_apk/icons（从游戏 APK 解码的真实 UI 贴图）
- 合成到游戏风格暗色背景上，生成 YOLO 框
- 类别用数据集 classes.txt 已有 ID（interact=10, bubble=0, candle=15, emote_bar=8），强化已有类，不加新类
- 输出到数据集根 images_aug/ + labels_aug/，不动手标数据
用法: python aug_icons_dataset.py [--data <workspace>/skyai_dataset] [--n 400]
"""
import argparse
import random
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

ICONS = Path(r"<workspace>\sky_apk\icons")
SIZE = 640

# 图标文件 → (类别名, 数据集类ID)
ICON_CLASS = {
    "UiMiscInteractOutline.png": ("interact", 10),
    "UiMiscBubbleA.png": ("bubble", 0),
    "UiMiscBubbleB.png": ("bubble", 0),
    "UiMenuHeartCandle.png": ("candle", 15),
    "CandleAura1.png": ("candle", 15),
    "UiEmoteSit2.png": ("emote_bar", 8),
}


def make_bg(rng):
    top = (12 + rng.randint(0, 30), 16 + rng.randint(0, 34), 40 + rng.randint(0, 50))
    bot = (6 + rng.randint(0, 16), 8 + rng.randint(0, 20), 20 + rng.randint(0, 26))
    bg = Image.new("RGBA", (SIZE, SIZE))
    px = bg.load()
    for y in range(SIZE):
        t = y / SIZE
        for x in range(0, SIZE, 4):
            r = int(top[0] + (bot[0] - top[0]) * t + rng.randint(-6, 6))
            g = int(top[1] + (bot[1] - top[1]) * t + rng.randint(-6, 6))
            b = int(top[2] + (bot[2] - top[2]) * t + rng.randint(-6, 6))
            for dx in range(4):
                if x + dx < SIZE:
                    px[x + dx, y] = (max(0, r), max(0, g), max(0, b), 255)
    return bg


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", default=r"<workspace>\skyai_dataset")
    ap.add_argument("--n", type=int, default=400)
    args = ap.parse_args()
    root = Path(args.data)
    (root / "images_aug").mkdir(parents=True, exist_ok=True)
    (root / "labels_aug").mkdir(parents=True, exist_ok=True)
    rng = random.Random(7)
    lib = {}
    for fname, (cls, cid) in ICON_CLASS.items():
        try:
            lib.setdefault(cid, []).append(Image.open(ICONS / fname).convert("RGBA"))
        except Exception as e:
            print("跳过", fname, e)
    n_boxes = 0
    for i in range(args.n):
        bg = make_bg(rng)
        boxes = []
        for cid, icons in lib.items():
            if rng.random() < 0.75:
                icon = rng.choice(icons)
                if icon.width > 300:
                    icon = icon.resize((128, 128), Image.LANCZOS)
                mw = rng.randint(40, 110)
                ratio = mw / max(icon.size)
                icon = icon.resize((max(1, int(icon.width * ratio)),
                                    max(1, int(icon.height * ratio))), Image.LANCZOS)
                if rng.random() < 0.6:
                    icon = icon.rotate(rng.randint(-15, 15), expand=True,
                                       resample=Image.BICUBIC)
                x = rng.randint(0, max(0, SIZE - icon.width))
                y = rng.randint(0, max(0, SIZE - icon.height))
                bg.alpha_composite(icon, (x, y))
                cx = (x + icon.width / 2) / SIZE
                cy = (y + icon.height / 2) / SIZE
                w = icon.width / SIZE
                h = icon.height / SIZE
                boxes.append((cid, cx, cy, w, h))
                n_boxes += 1
        if rng.random() < 0.3:
            bg = bg.filter(ImageFilter.GaussianBlur(rng.uniform(0.3, 0.8)))
        bg.convert("RGB").save(root / "images_aug" / f"icon_{i:05d}.jpg", quality=90)
        with open(root / "labels_aug" / f"icon_{i:05d}.txt", "w") as f:
            for b in boxes:
                f.write(f"{b[0]} {b[1]:.4f} {b[2]:.4f} {b[3]:.4f} {b[4]:.4f}\n")
    print(f"增强集: {args.n} 张图, {n_boxes} 框 → {root}/images_aug + labels_aug")


if __name__ == "__main__":
    main()
