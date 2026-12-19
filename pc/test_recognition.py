"""电脑端识别测试：加载标注，跑本地启发式检测，输出命中率与标注对比图。

用法：python test_recognition.py --data C:/skyai_dataset --out C:/skyai_out
数据目录结构：images/*.jpg + labels/*.txt（YOLO 中心点格式）。
只评估 0=聊天按钮 1=输入框 2=发送键 三类；命中 = 检测点与标注框中心距离 < 8% 图片宽。
"""

import argparse
from pathlib import Path

import cv2
import numpy as np
from detect import detect_all, pct


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--out", default="recog_out")
    args = ap.parse_args()

    root = Path(args.data)
    img_dir = root / "images"
    lbl_dir = root / "labels"
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    files = sorted(img_dir.glob("*.jpg"))
    if not files:
        raise SystemExit(f"images/ 里没有图片：{img_dir}")

    stats = {0: [0, 0], 1: [0, 0], 2: [0, 0]}  # class -> [hit, total]
    det_names = {0: "bubble", 1: "input", 2: "send"}

    for f in files:
        lbl = lbl_dir / (f.stem + ".txt")
        if not lbl.exists():
            continue
        img = cv2.imread(str(f))
        h, w = img.shape[:2]
        det = detect_all(img)
        gts = {}
        for line in lbl.read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) >= 3:
                gts[int(parts[0])] = (float(parts[1]) * w, float(parts[2]) * h)

        vis = img.copy()
        hit_any = False
        for cls, (gx, gy) in gts.items():
            if cls not in stats:
                continue
            stats[cls][1] += 1
            d = det.get(det_names[cls])
            if d is None:
                cv2.circle(vis, (int(gx), int(gy)), 12, (0, 0, 255), 3)
                cv2.putText(vis, f"miss-{det_names[cls]}", (int(gx) + 14, int(gy) - 10),
                            cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 0, 255), 2)
                continue
            dx = d[0] - gx
            dy = d[1] - gy
            dist = np.hypot(dx, dy)
            hit = dist < w * 0.08
            if hit:
                stats[cls][0] += 1
                hit_any = True
            color = (0, 255, 0) if hit else (0, 165, 255)
            cv2.circle(vis, d, 12, color, 3)
            cv2.line(vis, d, (int(gx), int(gy)), color, 2)
            cv2.putText(vis, f"{det_names[cls]} {'hit' if hit else 'off'} "
                             f"{int(dist)}px", (d[0] + 14, d[1] - 10),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.55, color, 2)
        if gts and (hit_any or True):
            cv2.imwrite(str(out / f.name), vis)

    print("\n=== 识别测试结果 ===")
    total_hit = total = 0
    for cls in (0, 1, 2):
        hit, n = stats[cls]
        total_hit += hit
        total += n
        rate = hit / n * 100 if n else 0
        print(f"{det_names[cls]:8s} 命中 {hit}/{n}  ({rate:.1f}%)")
    print(f"总体 {total_hit}/{total}  ({total_hit / total * 100:.1f}%)" if total else "无标注数据")
    print(f"对比图输出到：{out}")


if __name__ == "__main__":
    main()
