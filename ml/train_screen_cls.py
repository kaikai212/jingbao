"""训练界面分类器。数据目录用带时间戳的那个（脚本每次生成新的）。

用法：
  G:\\Python\\python.exe train_screen_cls.py --data <workspace>\\skyai_screens_v2_0829_204205 --name v3_nocrop
"""
import argparse
from pathlib import Path

from ultralytics import YOLO

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--name", default="screen_cls")
    ap.add_argument("--epochs", type=int, default=30)
    ap.add_argument("--imgsz", type=int, default=224)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--project", default=r"<workspace>\skyai_screens_v2_runs")
    args = ap.parse_args()

    m = YOLO("yolo11n-cls.pt")
    m.train(data=args.data, epochs=args.epochs, imgsz=args.imgsz,
            batch=args.batch, workers=2, project=args.project,
            name=args.name, plots=True)
    print(f"\n模型目录：{Path(args.project) / args.name}")
