#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""新旧模型逐类对比评估（同一验证集，口径与训练完全一致）

为什么用它而不是自己算：ultralytics 的 val() 与训练时的指标同源，
所以分数可直接与 results.csv 的 mAP 对比；且原生支持 .pt / .onnx。

用法：
  python eval_compare.py --old <旧模型.pt|.onnx> --new <新模型.pt|.onnx>
                        [--data <workspace>/skyai_train/data.yaml]
                        [--out <结果json>]

输出：
  1) 总体对照（mAP50 / mAP50-95 / precision / recall，含差值）
  2) 逐类对照表（按提升幅度排序，标出 明显提升/明显下降/持平）
  3) 结果存 JSON，便于多次累积比较
"""
import argparse
import json
from pathlib import Path

from ultralytics import YOLO


def eval_model(path: str, data: str):
    """跑一次 val，返回 (逐类指标 dict, 总体指标 dict, 类别名列表)"""
    model = YOLO(path)
    r = model.val(data=data, imgsz=640, batch=8, plots=False, verbose=False)
    names = r.names  # {idx: name}

    # r.box.ap50 / r.box.ap 为逐类 AP（ultralytics>=8.1）
    ap50 = getattr(r.box, "ap50", None)
    ap = getattr(r.box, "ap", None)
    if ap is None:
        ap = getattr(r.box, "maps", None)

    per = {}
    for i, nm in names.items():
        per[nm] = {
            "map50": float(ap50[i]) if (ap50 is not None and i < len(ap50)) else 0.0,
            "map": float(ap[i]) if (ap is not None and i < len(ap)) else 0.0,
        }
    overall = {
        "map50": float(r.box.map50),
        "map": float(r.box.map),
        "precision": float(r.box.mp),
        "recall": float(r.box.mr),
    }
    return per, overall, list(names.values())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--old", required=True, help="旧模型路径（.pt / .onnx）")
    ap.add_argument("--new", required=True, help="新模型路径（.pt / .onnx）")
    ap.add_argument("--data", default=r"<workspace>\skyai_train\data.yaml",
                    help="数据集配置（必须指向固定的验证集，保证可比）")
    ap.add_argument("--out", default=r"<repo>\ml\eval_compare.json")
    args = ap.parse_args()

    print(f"验证集配置：{args.data}")
    print(f"旧模型：{args.old}")
    print(f"新模型：{args.new}\n")

    print("[1/2] 评估旧模型 …")
    per_old, ov_old, names = eval_model(args.old, args.data)
    print("[2/2] 评估新模型 …")
    per_new, ov_new, _ = eval_model(args.new, args.data)

    print("\n" + "=" * 66)
    print("总体指标对照（mAP 满分 = 1.000）")
    print("=" * 66)
    print(f"{'指标':<14}{'旧':>10}{'新':>10}{'差值':>10}")
    for k, label in (("map50", "mAP@50"), ("map", "mAP@50-95"),
                     ("precision", "精确率 P"), ("recall", "召回率 R")):
        o, n = ov_old[k], ov_new[k]
        print(f"{label:<14}{o:>10.4f}{n:>10.4f}{n - o:>+10.4f}")

    print("\n" + "=" * 66)
    print("逐类对照（按提升幅度排序，只列验证集里有样本的类）")
    print("=" * 66)
    print(f"{'类别':<18}{'旧mAP50':>9}{'新mAP50':>9}{'差值':>9}  判定")
    rows = []
    for nm in names:
        o = per_old.get(nm, {}).get("map50", 0.0)
        n = per_new.get(nm, {}).get("map50", 0.0)
        rows.append((nm, o, n, n - o))
    rows.sort(key=lambda r: -abs(r[3]))
    up = down = flat = 0
    for nm, o, n, d in rows:
        if o == 0 and n == 0:
            continue  # 两边都没学到，不列
        if d >= 0.05:
            mark, up = "✅ 明显提升", up + 1
        elif d <= -0.05:
            mark, down = "❌ 明显下降", down + 1
        else:
            mark, flat = "持平", flat + 1
        print(f"{nm:<18}{o:>9.4f}{n:>9.4f}{d:>+9.4f}  {mark}")

    print(f"\n汇总：明显提升 {up} 类 / 明显下降 {down} 类 / 持平 {flat} 类")

    dump = {
        "data": args.data,
        "old": args.old,
        "new": args.new,
        "overall": {"old": ov_old, "new": ov_new},
        "per_class": {nm: {"old": per_old.get(nm, {}), "new": per_new.get(nm, {})}
                      for nm in names},
    }
    Path(args.out).write_text(json.dumps(dump, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n结果已存 → {args.out}")
    print("（下次再跑，把 --old 指向上次的 --new，就能看连续几版的提升曲线）")


if __name__ == "__main__":
    main()
