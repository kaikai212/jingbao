#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""严格对比：9-04 旧模型(35类) vs 新训练模型(44类)

同一批验证图片、同一 imgsz。旧模型用「35 类裁剪考卷」（标签过滤掉新类行），
新模型用「44 类完整考卷」。前 35 类严格可比；新 9 类旧模型没有 → 记 0。
结果存 JSON，供 HTML 报告生成。
"""
import json
import shutil
from pathlib import Path

from ultralytics import YOLO

SRC_VAL = Path(r"<workspace>\skyai_train\val")
V35 = Path(r"<workspace>\skyai_train\val35")
OLD = Path(r"<repo>\ml\_backup_sky_yolo_0913_031828.pt")
NEW = Path(r"<workspace>\skyai_train\runs\sky_yolo\weights\best.pt")
DATA44 = Path(r"<workspace>\skyai_train\data.yaml")

NAMES35 = [
    "bubble", "input", "send", "reveal", "chat_text", "joystick", "jump",
    "camera", "emote_bar", "light", "interact", "hold_interact",
    "white_candle", "season_candle", "wing_count", "settings", "candle",
    "spirit", "dragon", "winged_light", "bench_stone", "bench_wood",
    "bench_other", "player_lit", "player_dark", "other",
    "gate_isle", "gate_prairie", "gate_forest", "gate_valley",
    "gate_wasteland", "gate_vault", "gate_eden", "sit_interact", "gate_aviary",
]


def build_val35():
    """35 类裁剪考卷：同一批图片（硬链接），标签过滤掉 class>=35 的行"""
    if (V35 / "data35.yaml").exists():
        print("val35 已存在，跳过构建")
        return
    for split in ("images", "labels"):
        (V35 / split).mkdir(parents=True, exist_ok=True)
        src = SRC_VAL / split
        for f in src.iterdir():
            if not f.is_file():
                continue
            dst = V35 / split / f.name
            if split == "images":
                try:
                    os_link = getattr(__import__("os"), "link")
                    if not dst.exists():
                        os_link(f, dst)
                except OSError:
                    shutil.copy2(f, dst)
            else:
                keep = []
                for line in f.read_text(encoding="utf-8").splitlines():
                    p = line.split()
                    if len(p) >= 5 and int(float(p[0])) < len(NAMES35):
                        keep.append(line)
                dst.write_text("\n".join(keep) + ("\n" if keep else ""), encoding="utf-8")
    names = "\n".join(f"  {i}: {n}" for i, n in enumerate(NAMES35))
    (V35 / "data35.yaml").write_text(
        f"# 35 类裁剪考卷（供旧模型评估）\npath: {V35.as_posix()}\n"
        "train: images\nval: images\n\nnames:\n" + names + "\n", encoding="utf-8")
    print(f"val35 构建完成：{len(list((V35/'images').iterdir()))} 张图")


def eval_model(path, data, tag):
    print(f"[评估] {tag}: {path}")
    model = YOLO(str(path))
    r = model.val(data=str(data), split="val", imgsz=640, plots=False, verbose=False)
    per = {}
    ap50 = getattr(r.box, "ap50", None)
    ap = getattr(r.box, "ap", None)
    # v8.19 修复（重大 BUG）：ap50/ap 数组只包含「有 GT 的类」，顺序由
    # r.box.ap_class_index 决定——不是全局类索引！原实现用全局索引 i 去索引
    # 短数组 → 逐类表整体错位（实测 light 报 0.99 实际 0.61）。
    idx_map = getattr(r.box, "ap_class_index", None)
    if idx_map is not None and ap50 is not None and ap is not None:
        for j, ci in enumerate(idx_map):
            nm = str(r.names[int(ci)])
            per[nm] = {
                "map50": float(ap50[j]) if j < len(ap50) else 0.0,
                "map": float(ap[j]) if j < len(ap) else 0.0,
            }
    overall = {
        "map50": float(r.box.map50), "map": float(r.box.map),
        "p": float(r.box.mp), "r": float(r.box.mr),
    }
    print(f"  mAP50={overall['map50']:.4f}  mAP50-95={overall['map']:.4f}  "
          f"P={overall['p']:.4f}  R={overall['r']:.4f}")
    return per, overall


def main():
    build_val35()
    data35 = V35 / "data35.yaml"

    per_old, ov_old = eval_model(OLD, data35, "旧模型 9-04 (35类)")
    per_new, ov_new = eval_model(NEW, DATA44, "新模型 0913 (44类)")

    all_names = list(dict.fromkeys(NAMES35 + list(per_new.keys())))
    rows = []
    for nm in all_names:
        o = per_old.get(nm, {}).get("map50")
        n = per_new.get(nm, {}).get("map50", 0.0)
        o = 0.0 if o is None else o   # 旧模型没有的类 = 0
        rows.append({"name": nm, "old": round(o, 4), "new": round(n, 4),
                     "diff": round(n - o, 4)})
    rows.sort(key=lambda r: -r["diff"])

    out = {"old": {"path": str(OLD), "overall": ov_old},
           "new": {"path": str(NEW), "overall": ov_new},
           "val_images": len(list((SRC_VAL / "images").iterdir())),
           "rows": rows}
    dst = Path(r"<repo>\ml\compare_0904_vs_0913.json")
    dst.write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"\n逐类数据已存 → {dst}")
    for r in rows[:12]:
        print(f"  {r['name']:<16} 旧 {r['old']:.3f} → 新 {r['new']:.3f}  ({r['diff']:+.3f})")


if __name__ == "__main__":
    main()
