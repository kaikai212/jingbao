"""从视频里每隔 N 帧抽一帧存成 jpg，供标注/测试。

用法：python extract_frames.py --video sky.mp4 --out frames --every 30
"""

import argparse
from pathlib import Path

import cv2


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--video", required=True)
    ap.add_argument("--out", default="frames")
    ap.add_argument("--every", type=int, default=30, help="每隔多少帧抽一帧")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    cap = cv2.VideoCapture(args.video)
    if not cap.isOpened():
        raise SystemExit(f"无法打开视频：{args.video}")
    fps = cap.get(cv2.CAP_PROP_FPS) or 30
    total = int(cap.get(cv2.CAP_PROP_FRAME_COUNT))
    print(f"视频 {total} 帧，{fps:.1f} fps，抽帧间隔 {args.every}")

    idx = 0
    saved = 0
    while True:
        ok, frame = cap.read()
        if not ok:
            break
        if idx % args.every == 0:
            name = f"f{idx:06d}_{saved:04d}.jpg"
            cv2.imwrite(str(out / name), frame, [cv2.IMWRITE_JPEG_QUALITY, 90])
            saved += 1
        idx += 1
    cap.release()
    print(f"完成：保存 {saved} 帧到 {out}")


if __name__ == "__main__":
    main()

