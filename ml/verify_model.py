# -*- coding: utf-8 -*-
"""训练完成后验证模型：在 val 图 + 未标注新帧上画框，输出对比图。"""
import argparse
import random
from pathlib import Path

import cv2
import numpy as np

CLASS_CN = {
    "bubble": "聊天气泡", "input": "聊天输入框", "send": "发送键", "reveal": "查看",
    "chat_text": "聊天文字", "joystick": "摇杆", "jump": "跳跃键", "camera": "相机",
    "emote_bar": "动作栏", "light": "点火/灯", "interact": "交互键",
    "white_candle": "白蜡", "season_candle": "季节蜡", "wing_count": "光翼数",
    "settings": "设置", "candle": "蜡烛", "spirit": "先祖", "dragon": "冥龙",
    "winged_light": "光之翼", "bench": "长凳", "player_lit": "点亮玩家",
    "player_dark": "小黑", "other": "其他",
}


def draw(img, boxes, names, confs):
    out = img.copy()
    h, w = out.shape[:2]
    rng = random.Random(7)
    colors = {}
    for b, n, c in zip(boxes, names, confs):
        if n not in colors:
            colors[n] = (rng.randint(0, 255), rng.randint(0, 255), rng.randint(0, 255))
        x1, y1, x2, y2 = map(int, b)
        cv2.rectangle(out, (x1, y1), (x2, y2), colors[n], 2)
        label = f"{CLASS_CN.get(n, n)} {c:.2f}"
        tw = cv2.getTextSize(label, cv2.FONT_HERSHEY_SIMPLEX, 0.5, 1)[0][0]
        cv2.rectangle(out, (x1, max(0, y1 - 18)), (x1 + tw + 4, y1), colors[n], -1)
        cv2.putText(out, label, (x1 + 2, y1 - 5), cv2.FONT_HERSHEY_SIMPLEX, 0.5,
                    (255, 255, 255), 1, cv2.LINE_AA)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", default=r"<workspace>\skyai_train\runs\sky_yolo\weights\best.pt")
    ap.add_argument("--val", default=r"<workspace>\skyai_train\val\images")
    ap.add_argument("--extra", default=r"<workspace>\skyai_dataset\images")
    ap.add_argument("--out", default=r"<workspace>\skyai_train\verify_out")
    ap.add_argument("--n", type=int, default=20, help="每组最多输出多少张")
    args = ap.parse_args()

    from ultralytics import YOLO
    model = YOLO(args.weights)

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "val").mkdir(exist_ok=True)
    (out_dir / "extra").mkdir(exist_ok=True)

    # val：有真值，统计 mAP
    val_imgs = sorted(Path(args.val).glob("*.jpg"))
    if val_imgs:
        metrics = model.val(data=r"<workspace>\skyai_train\data.yaml",
                            split="val", imgsz=640, verbose=False)
        print(f"\n[val] mAP50={metrics.box.map50:.3f} mAP50-95={metrics.box.map:.3f}")
        for i, name in enumerate(model.names.values()):
            mp = metrics.box.maps[i]
            if not np.isnan(mp):
                print(f"  {i:2d} {name:<14} {mp:.3f}")

    sel = val_imgs[: args.n]
    for p in sel:
        res = model.predict(str(p), imgsz=640, conf=0.25, verbose=False)[0]
        names = [res.names[int(c)] for c in res.boxes.cls]
        out = draw(cv2.imread(str(p)), res.boxes.xyxy.cpu().numpy(), names,
                   res.boxes.conf.cpu().numpy())
        cv2.imwrite(str(out_dir / "val" / f"{p.stem}_pred.jpg"), out)

    # extra：未标注新帧（后 98 帧中的一部分），纯预测看效果
    extra = sorted(Path(args.extra).glob("*.jpg"))
    if extra:
        last = len(extra)
        tail = extra[max(0, last - 160):]
        picked = tail[: args.n]
        for p in picked:
            res = model.predict(str(p), imgsz=640, conf=0.25, verbose=False)[0]
            names = [res.names[int(c)] for c in res.boxes.cls]
            out = draw(cv2.imread(str(p)), res.boxes.xyxy.cpu().numpy(), names,
                       res.boxes.conf.cpu().numpy())
            cv2.imwrite(str(out_dir / "extra" / f"{p.stem}_pred.jpg"), out)

    print(f"[完成] 验证图已输出到 {out_dir}")


if __name__ == "__main__":
    main()
