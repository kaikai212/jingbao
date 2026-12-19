#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""把模型的检出结果画在干净实战帧上，生成可视化图供人工核对"""
import os
import shutil

from ultralytics import YOLO

OUT = r"<workspace>\ocr_test\_detect_vis"
SRC = r"<workspace>\ocr_test\_clean_probe"
MODEL = r"<repo>\ml\sky_yolo.pt"

if os.path.isdir(OUT):
    shutil.rmtree(OUT)

m = YOLO(MODEL)
m.predict(
    source=SRC,
    imgsz=640,
    conf=0.30,
    save=True,
    project=r"<workspace>\ocr_test",
    name="_detect_vis",
    exist_ok=True,
    verbose=False,
)

files = sorted(os.listdir(OUT)) if os.path.isdir(OUT) else []
print(f"生成可视化图 {len(files)} 张 → {OUT}")
for f in files[:10]:
    print("  ", f)
