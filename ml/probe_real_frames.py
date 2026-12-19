#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""用真实运行帧（无标注）检验模型实战表现

思路：实战帧没有 GT，不能算 mAP，但可以统计「各类被检出的比例 + 平均置信度」，
并与 val 集上的统计对照，暴露泛化差距（val 分数高但实战检出少 = 考卷太简单）。

用法：
  python probe_real_frames.py --model <模型> --frames <目录> [--limit 200]
"""
import argparse
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np
from ultralytics import YOLO

ap = argparse.ArgumentParser()
ap.add_argument("--model", required=True)
ap.add_argument("--frames", required=True, help="真实运行帧目录（jpg/png）")
ap.add_argument("--limit", type=int, default=200, help="最多处理多少张（0=全部）")
ap.add_argument("--conf", type=float, default=0.35, help="检出置信度阈值（与 App 侧接近）")
ap.add_argument("--imgsz", type=int, default=640)
ap.add_argument("--out", default=r"<repo>\ml\real_frame_probe.json")
args = ap.parse_args()

frames = sorted(
    list(Path(args.frames).glob("*.jpg")) + list(Path(args.frames).glob("*.png"))
)
if args.limit > 0:
    frames = frames[: args.limit]
print(f"真实帧 {len(frames)} 张 | 模型 {args.model} | conf>={args.conf}")

model = YOLO(args.model)
names = model.names

img_with_cls = defaultdict(int)      # 类 -> 出现在多少张图里
conf_sum = defaultdict(float)        # 类 -> 置信度累加
conf_cnt = defaultdict(int)
boxes_per_img = []

for i, fp in enumerate(frames, 1):
    r = model.predict(str(fp), imgsz=args.imgsz, conf=args.conf, verbose=False)[0]
    seen = set()
    n = 0
    if r.boxes is not None and len(r.boxes):
        cls = r.boxes.cls.cpu().numpy().astype(int)
        cf = r.boxes.conf.cpu().numpy()
        n = len(cls)
        for c, v in zip(cls, cf):
            nm = names.get(int(c), str(c))
            seen.add(nm)
            conf_sum[nm] += float(v)
            conf_cnt[nm] += 1
    for nm in seen:
        img_with_cls[nm] += 1
    boxes_per_img.append(n)
    if i % 25 == 0:
        print(f"  …{i}/{len(frames)}")

total = len(frames)
print("\n" + "=" * 68)
print(f"实战帧检出统计（{total} 张，共检出 {sum(boxes_per_img)} 框，"
      f"平均 {np.mean(boxes_per_img):.1f} 框/张）")
print("=" * 68)
print(f"{'类别':<18}{'出现图数':>9}{'占比':>8}{'框数':>7}{'均置信':>8}")
rows = sorted(img_with_cls.items(), key=lambda kv: -kv[1])
for nm, c in rows:
    print(f"{nm:<18}{c:>9}{c * 100.0 / total:>7.1f}%{conf_cnt[nm]:>7}{conf_sum[nm] / max(1, conf_cnt[nm]):>8.3f}")

print("\n关键按键类在实战帧中的检出率：")
for key in ["light", "interact", "hold_interact", "sit_interact", "jump", "bubble",
            "input", "send", "settings", "joystick"]:
    c = img_with_cls.get(key, 0)
    if c or key in ("light", "interact", "hold_interact", "send"):
        avg = conf_sum[key] / max(1, conf_cnt[key]) if conf_cnt[key] else 0
        print(f"  {key:<16}{c:>5}/{total}  占 {c * 100.0 / total:>5.1f}%  均置信 {avg:.3f}")

import json
json.dump({
    "frames": total,
    "model": args.model,
    "conf": args.conf,
    "boxes_per_img_mean": float(np.mean(boxes_per_img)),
    "class_img_count": dict(img_with_cls),
    "class_box_count": dict(conf_cnt),
    "class_conf_mean": {k: conf_sum[k] / max(1, conf_cnt[k]) for k in conf_cnt},
}, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
print(f"\n已存 → {args.out}")
