"""
把训练好的 YOLO 导出成 Android 用的 TFLite（INT8 量化）。

用法：python export_tflite.py --weights C:/skyai-dataset/runs/sky_yolo/weights/best.pt
导出后把 sky_yolo_int8.tflite 和 labels.txt 放进：
  app/src/main/assets/yolo/sky_yolo.tflite
  app/src/main/assets/yolo/labels.txt
App 的 VisionLocal 会自动优先加载它（未加载时走启发式检测兜底）。
"""

import argparse
import shutil
from pathlib import Path

from ultralytics import YOLO


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", required=True, help="best.pt 路径")
    ap.add_argument("--out", default="sky_yolo_int8.tflite")
    args = ap.parse_args()

    model = YOLO(args.weights)
    # 向上查找数据集根目录下的 data.yaml（用于 INT8 量化校准）
    data = None
    d = Path(args.weights).parent
    while d != d.parent:
        cand = d / "data.yaml"
        if cand.exists():
            data = str(cand)
            break
        d = d.parent
    if not data:
        raise SystemExit("找不到 data.yaml（量化校准数据）")
    model.export(
        format="tflite",
        imgsz=640,
        batch=1,
        int8=True,
        data=data,
    )
    src = Path(args.weights).parent / "best_int8.tflite"
    if not src.exists():
        cand = Path(args.weights).parent / "best_int8_edgetpu.tflite"
        if cand.exists():
            src = cand
    out = Path(args.out)
    shutil.copy2(src, out)
    print(f"[完成] 导出到 {out}（无 NMS，App 端自行解码+NMS）。")


if __name__ == "__main__":
    main()
