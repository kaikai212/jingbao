# -*- coding: utf-8 -*-
"""用 maps.json 已标注的 1936 帧训练"我在哪个地图"分类器。

标签比预想的细：不只有"哪张图"，还分了大厅和图内
（暮土大厅 / 暮土 / 暮土一图 是三个不同类）。

预处理与界面分类器保持一致：整图 resize 到 224，**不做中心裁剪**
（中心裁剪会把 HUD 和门这类关键证据裁掉，之前踩过这个坑）。
"""
import json
import random
import shutil
from collections import Counter
from pathlib import Path

from PIL import Image

MAPS_JSON = Path(r"<workspace>\skyai_dataset\maps.json")
IMG_DIR = Path(r"<workspace>\skyai_dataset\images")
SIZE = 224
VAL_RATIO = 0.2
MIN_TRAIN_PER_CLASS = 200      # 过采样目标：每类训练图数量
OUT = Path(r"<workspace>\sky_maps_cls") / \
    __import__("time").strftime("%m%d_%H%M")


def main():
    labels = json.loads(MAPS_JSON.read_text(encoding="utf-8"))["frames"]
    by_cls = {}
    missing = 0
    for fid, cls in labels.items():
        stem = fid[:-4] if fid.endswith("_raw") else fid
        p = IMG_DIR / f"{stem}.jpg"
        if not p.exists():
            missing += 1
            continue
        by_cls.setdefault(cls, []).append(p)

    print(f"标注 {len(labels)} 帧，找到图片 {sum(len(v) for v in by_cls.values())} 张"
          f"（缺 {missing} 张）")
    for c, v in sorted(by_cls.items(), key=lambda x: -len(x[1])):
        print(f"  {c:<10} {len(v)}")

    random.seed(0)
    for cls, files in by_cls.items():
        random.shuffle(files)
        n_val = max(1, int(len(files) * VAL_RATIO)) if len(files) >= 5 else 0
        val_files = files[:n_val]
        train_files = files[n_val:] if n_val else files
        if not train_files:
            train_files = files
        (OUT / "train" / cls).mkdir(parents=True, exist_ok=True)
        (OUT / "val" / cls).mkdir(parents=True, exist_ok=True)
        for i, src in enumerate(train_files):
            save(src, OUT / "train" / cls / f"{i:05d}.jpg")
        for i, src in enumerate(val_files):
            save(src, OUT / "val" / cls / f"{i:05d}.jpg")

        # 过采样：样本少的类复制补齐，避免被大类淹没
        need = MIN_TRAIN_PER_CLASS - len(train_files)
        if need > 0 and train_files:
            k = 0
            while need > 0:
                src = train_files[k % len(train_files)]
                save(src, OUT / "train" / cls / f"aug{k:05d}.jpg")
                k += 1
                need -= 1
        print(f"    → train {len(train_files)} 张（补齐到 "
              f"{len(list((OUT / 'train' / cls).glob('*.jpg')))}），"
              f"val {len(val_files)} 张")

    print(f"\n数据集 → {OUT}")
    return OUT


def save(src: Path, dst: Path):
    with Image.open(str(src)) as im:
        im.convert("RGB").resize((SIZE, SIZE), Image.BILINEAR).save(dst, quality=90)


if __name__ == "__main__":
    main()
