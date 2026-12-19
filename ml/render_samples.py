# -*- coding: utf-8 -*-
"""用指定模型在最近几帧上出带框效果图（不修改任何数据）。"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "pc"))
from train_panel import CLASS_CN  # noqa: E402

from PIL import Image, ImageDraw, ImageFont  # noqa: E402
from ultralytics import YOLO  # noqa: E402


def main():
    model = YOLO(r"<workspace>\skyai_train\runs\sky_yolo\weights\best.pt")
    src = Path(r"<workspace>\skyai_dataset\images")
    out = Path(r"<workspace>\skyai_train\语义识别效果")
    out.mkdir(parents=True, exist_ok=True)
    imgs = sorted(src.glob("*.jpg"), key=lambda p: p.name)[-4:]
    font = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 24)
    for p in imgs:
        res = model.predict(str(p), imgsz=640, conf=0.25, verbose=False)[0]
        img = Image.open(p).convert("RGB")
        d = ImageDraw.Draw(img)
        if res.boxes is not None and len(res.boxes) > 0:
            for b, c, cf in zip(res.boxes.xyxy, res.boxes.cls, res.boxes.conf):
                x1, y1, x2, y2 = map(int, b)
                d.rectangle([x1, y1, x2, y2], outline=(0, 180, 255), width=3)
                cn = CLASS_CN.get(res.names[int(c)], res.names[int(c)])
                d.text((x1 + 4, max(0, y1 - 34)), f"{cn} {cf:.2f}",
                       fill=(255, 255, 0), font=font,
                       stroke_width=2, stroke_fill=(0, 0, 0))
        img.save(out / f"{p.stem}.jpg", quality=90)
        print(p.name, "boxes:", 0 if res.boxes is None else len(res.boxes))
    print("saved to", out)


if __name__ == "__main__":
    main()
