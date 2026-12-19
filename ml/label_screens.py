"""
给一批帧自动打「当前是什么界面」的弱标签，用来训练屏幕分类器。

思路：不让人手工标，用现有 YOLO 检测结果反推界面状态。
  game   = 有游戏 HUD（joystick/settings/jump/wing_count）且没有聊天输入框
  chat   = 有 input/send（聊天面板开着）
  other  = 既没有 HUD 也没有聊天面板（菜单/背包/过场/加载，这一类才是关键）

用法：
  G:\\Python\\python.exe label_screens.py --frames <目录> --out screens.jsonl
"""
import argparse
import json
from collections import Counter
from pathlib import Path

from ultralytics import YOLO

WEIGHTS = Path(r"<workspace>\skyai_train\runs\sky_yolo\weights\best.pt")
HUD = {"joystick", "settings", "jump", "wing_count"}
CHAT = {"input", "send"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--frames", required=True, help="帧目录")
    ap.add_argument("--out", required=True, help="输出 jsonl")
    ap.add_argument("--conf", type=float, default=0.25)
    args = ap.parse_args()

    frames = sorted(list(Path(args.frames).glob("*.png")) +
                    list(Path(args.frames).glob("*.jpg")))
    if not frames:
        raise SystemExit(f"{args.frames} 里没有图片")

    print(f"待处理 {len(frames)} 帧，模型 {WEIGHTS.name}")
    model = YOLO(str(WEIGHTS))
    names = model.names

    counts = Counter()
    skipped = 0
    with open(args.out, "w", encoding="utf-8") as f:
        for i, p in enumerate(frames):
            # 抓到一半的坏图（PNG 缓冲不完整）直接跳过，不要让整批中断
            try:
                from PIL import Image
                with Image.open(str(p)) as im:
                    im.verify()
            except Exception:
                skipped += 1
                continue
            try:
                res = model(str(p), imgsz=640, conf=args.conf, verbose=False)[0]
            except Exception:
                skipped += 1
                continue
            cls = {names[int(c)] for c in res.boxes.cls.tolist()} if res.boxes is not None else set()
            has_hud = bool(cls & HUD)
            has_chat = bool(cls & CHAT)
            if has_chat:
                screen = "chat"
            elif has_hud:
                screen = "game"
            else:
                screen = "other"
            counts[screen] += 1
            f.write(json.dumps({
                "frame": str(p),
                "name": p.name,
                "screen": screen,
                "classes": sorted(cls),
                "n": len(res.boxes) if res.boxes is not None else 0,
            }, ensure_ascii=False) + "\n")
            if (i + 1) % 50 == 0:
                print(f"  {i + 1}/{len(frames)}  游戏{counts['game']} 聊天{counts['chat']} 其他{counts['other']}")

    print(f"\n完成 -> {args.out}（跳过坏图 {skipped} 张）")
    print(f"  游戏主画面 game : {counts['game']}")
    print(f"  聊天面板   chat : {counts['chat']}")
    print(f"  菜单/其他  other: {counts['other']}")
    print("\nother 类才是训练「认界面」的关键样本；少于 50 张就需要另外补录。")


if __name__ == "__main__":
    main()
