"""分类别评估界面分类器（总准确率会骗人，必须看每一类）。"""
import argparse
from pathlib import Path

from ultralytics import YOLO

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--split", default="val")
    args = ap.parse_args()

    m = YOLO(args.model)
    print(f"模型 {Path(args.model).parent.parent.name}  数据 {Path(args.data).name}")
    print(f"{'真实类别':<10}{'样本':>6}{'判对':>6}{'准确率':>9}   判错去向")
    for cls in sorted(p.name for p in (Path(args.data) / args.split).iterdir() if p.is_dir()):
        imgs = sorted((Path(args.data) / args.split / cls).glob("*.jpg"))
        imgs = [p for p in imgs if not p.name.startswith("aug")]
        if not imgs:
            continue
        ok = 0
        wrong = {}
        for p in imgs:
            r = m(str(p), imgsz=224, verbose=False)[0]
            pred = r.names[r.probs.top1]
            if pred == cls:
                ok += 1
            else:
                wrong[pred] = wrong.get(pred, 0) + 1
        print(f"{cls:<10}{len(imgs):>6}{ok:>6}{ok/len(imgs)*100:>8.1f}%   {wrong or '—'}")
