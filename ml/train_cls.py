# -*- coding: utf-8 -*-
"""光遇地图分类模型训练（YOLO11n-cls）。

数据来源：标注器里给帧标记的“地图名”（skyai_dataset/maps.json）。
按 train/val 划分复制成 分类标准目录结构：cls/{train,val}/{地图名}/*.jpg
"""

import sys
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass
import time
import argparse
import json
import shutil
from pathlib import Path


def build_cls_dataset(train_root: Path, source_dataset: Path):
    """从 maps.json 的**地图标注帧**独立划分 train/val（v8.19g273 重写）。

    旧实现读 `train_root/train|val/images`（检测任务的划分 ✗）→ 一旦检测的 train 目录为空
    （例如换了新的 ds_* 目录、旧目录被重建），cls 就会 train=0 / val 全满，训练直接失败 ✗✗
    新实现：**从 skyai_dataset/images + maps.json 自己分层划分**（cls 与检测是两个任务，划分必须独立）。
    """
    maps_path = source_dataset / "maps.json"
    if not maps_path.exists():
        raise SystemExit("还没有 maps.json，请先在标注器里给帧选择地图")
    data = json.loads(maps_path.read_text(encoding="utf-8"))
    frames = data.get("frames", {})
    if not frames:
        raise SystemExit("maps.json 里还没有任何帧的地图标注")

    src_img = source_dataset / "images"
    by_cls = {}
    for stem, name in frames.items():
        for ext in (".jpg", ".png", ".jpeg"):
            p = src_img / (stem + ext)
            if p.exists():
                by_cls.setdefault(name, []).append(p)
                break

    import time as _t
    cls_root = train_root / ("cls_" + _t.strftime("%Y%m%d_%H%M%S"))   # 新目录，永不批量删除
    import random
    rng = random.Random(42)
    n = {"train": 0, "val": 0}
    per = {}
    for name in sorted(by_cls):
        imgs = sorted(by_cls[name])
        rng.shuffle(imgs)
        n_val = max(1, round(len(imgs) * 0.15)) if len(imgs) >= 3 else 0
        if len(imgs) - n_val < 1:          # 至少留 1 张训练
            n_val = 0
        val_set = set(p.name for p in imgs[:n_val])
        for split in ("train", "val"):
            d = cls_root / split / name
            d.mkdir(parents=True, exist_ok=True)
        for p in imgs:
            split = "val" if p.name in val_set else "train"
            shutil.copy2(p, cls_root / split / name / p.name)
            n[split] += 1
        per[name] = (len(imgs) - n_val, n_val)

    if n["train"] == 0:
        raise SystemExit("没有任何可用于训练的地图帧")

    print(f"[分类数据] train={n['train']} val={n['val']} ｜地图 {len(by_cls)} 类")
    thin = [(k, v[0] + v[1]) for k, v in per.items() if v[0] + v[1] < 10]
    if thin:
        print("[分类数据] 注意：这些地图样本偏少（<10 帧，准确率会不稳）：" +
              "、".join("%s(%d)" % (k, c) for k, c in thin))
    return cls_root


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="训练集根目录（skyai_train）")
    ap.add_argument("--source", required=True, help="源数据集目录（含 maps.json）")
    ap.add_argument("--epochs", type=int, default=40)
    ap.add_argument("--imgsz", type=int, default=320)
    ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--workers", type=int, default=2)
    ap.add_argument("--plots", type=int, default=0)
    ap.add_argument("--weights", default="",
                    help="起始权重；留空自动用上次 sky_cls/best.pt，否则 yolo11n-cls.pt")
    ap.add_argument("--patience", type=int, default=0,
                    help="早停耐心：0=关闭（选多少 epoch 就跑多少）；>0 = N 轮无改善才停")
    ap.add_argument("--name", default="sky_cls")
    ap.add_argument("--device", default="", help="留空自动：有 NVIDIA 显卡用 0，否则 cpu")
    args = ap.parse_args()

    root = Path(args.data)
    source = Path(args.source)
    cls_root = build_cls_dataset(root, source)

    from ultralytics import YOLO

    prev = root / "runs" / args.name / "weights" / "best.pt"
    if args.weights:
        weights = Path(args.weights)
    elif prev.exists():
        weights = prev
    else:
        weights = Path("yolo11n-cls.pt")
    print(f"[分类训练] 起始权重：{weights}")
    import torch
    device = args.device or ("0" if torch.cuda.is_available() else "cpu")
    if device != "cpu":
        print(f"[GPU] 使用 {torch.cuda.get_device_name(0)}")
    model = YOLO(str(weights))
    model.train(
        data=str(cls_root),
        epochs=args.epochs,
        imgsz=args.imgsz,
        batch=args.batch,
        workers=args.workers,
        plots=bool(args.plots),
        lr0=0.002 if weights.name != "yolo11n-cls.pt" else 0.01,
        freeze=10 if weights.name != "yolo11n-cls.pt" else 0,
        patience=args.patience,   # v8.19g268：原硬编码 20 → 默认 0 = 关闭早停
        device=device,
        project=str(root / "runs"),
        name=args.name,
        exist_ok=True,
    )
    # v8.19g272：训完**自动同步**应用侧类别文件 —— 应用按「索引→名字」读模型输出，
    # 类别顺序必须与训练时一致（YOLO cls 用**按名字排序**的文件夹 ✓ 所以这里也按排序写）。
    # 以前这个文件靠手工维护 → 加新地图忘了同步就会**整幅图名错位** ✗
    try:
        tr_dir = cls_root / "train"   # 必须读 cls 数据集本身（不是检测数据集的 train ✗）
        cls_names = sorted([d.name for d in tr_dir.iterdir() if d.is_dir()]) if tr_dir.exists() else []
        if cls_names:
            lab = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "yolo" / "map_cls_labels.txt"
            lab.parent.mkdir(parents=True, exist_ok=True)
            lab.write_text("\n".join(cls_names) + "\n", encoding="utf-8")
            print(f"[同步] 应用侧类别文件已更新：{len(cls_names)} 类 → {lab}")
            print("       注意：需重新构建 APK 装机才生效")
    except Exception as e:
        print("[同步失败]", e)

    # v8.19g272：**自动导出并部署** map_cls.onnx 到应用资源（原来靠手工 ✗ 忘了等于白训）
    # 应用侧已从模型 shape 动态读输入尺寸（v8.18g119 ✓）→ 导出尺寸无约束
    try:
        import shutil as _sh
        best_pt = Path(args.data) / "runs" / args.name / "weights" / "best.pt"
        if best_pt.exists():
            from ultralytics import YOLO as _YOLO
            m = _YOLO(str(best_pt))
            onnx_path = m.export(format="onnx", imgsz=args.imgsz, opset=12, simplify=True)
            dst = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "yolo" / "map_cls.onnx"
            _sh.copy2(onnx_path, dst)
            print(f"[部署] map_cls.onnx 已导出并复制 → {dst}（{dst.stat().st_size/1048576:.1f}MB）")
            print("       注意：需重新构建 APK 装机才生效")
        else:
            print("[部署] 未找到 best.pt，跳过（路径：%s）" % best_pt)
    except Exception as e:
        print("[部署失败]", e)

    print("[完成] 地图分类训练结束")


if __name__ == "__main__":
    main()
