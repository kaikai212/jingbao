"""
构建「当前是什么界面」分类器的数据集。

数据来源（全部自动，不需要人手标）：
  1. 已有 1966 帧标注数据集：按标注里的类别反推界面状态（有 input/send=聊天，有 HUD=游戏）
  2. 陪玩采集到的帧：按 label_screens.py 的弱标签分桶

输出：<workspace>\\skyai_screens\\{train,val}\\{game,chat,other}\\
用法：python build_screen_dataset.py
"""
import json
import random
import shutil
from collections import Counter
from pathlib import Path

from PIL import Image

DATASET = Path(r"<workspace>\skyai_dataset")
PLAYLOG_JSONL = Path(r"<workspace>\skyai_screens_playlog.jsonl")
OUT = Path(r"<workspace>\skyai_screens")
SIZE = 224

NAMES = [l.strip() for l in
         (Path(r"app\src\main\assets\yolo\labels.txt")
          .read_text(encoding="utf-8").splitlines()) if l.strip()]
IDX = {n: i for i, n in enumerate(NAMES)}

HUD = {"joystick", "settings", "jump", "wing_count"}
CHAT = {"input", "send"}
WORLD = {"player_dark", "player_lit", "candle", "white_candle", "season_candle", "spirit",
         "light", "interact", "hold_interact", "sit_interact", "emote_bar",
         "chat_text", "bubble", "winged_light", "dragon", "other"}


def world_count(names: set) -> int:
    return sum(1 for n in names
               if n in WORLD or n.startswith("gate_") or n.startswith("bench_"))


def bucket(names: set) -> str:
    if names & CHAT:
        return "chat"
    if names & HUD:
        return "game"
    if world_count(names) >= 3:
        return "game"
    return "other"


def save(src: Path, dst: Path):
    dst.parent.mkdir(parents=True, exist_ok=True)
    try:
        with Image.open(str(src)) as im:
            im = im.convert("RGB")
            w, h = im.size
            if w > h:  # 横屏，居中裁成正方形再缩
                l = (w - h) // 2
                im = im.crop((l, 0, l + h, h))
            im.resize((SIZE, SIZE), Image.BILINEAR).save(dst, quality=90)
        return True
    except Exception:
        return False


def main():
    if OUT.exists():
        shutil.rmtree(OUT)
    items = []  # (src, screen)

    # 1) 已标注数据集：直接用标注类别
    for t in sorted((DATASET / "labels").glob("*.txt")):
        cls = set()
        for line in t.read_text(encoding="utf-8").splitlines():
            p = line.split()
            if len(p) >= 5:
                i = int(p[0])
                if 0 <= i < len(NAMES):
                    cls.add(NAMES[i])
        if not cls:
            continue
        img = DATASET / "images" / (t.stem + ".jpg")
        if img.exists():
            items.append((img, bucket(cls)))

    n_ds = len(items)
    print(f"来自标注数据集：{n_ds} 帧")

    # 2) 陪玩采集：用弱标签
    n_pl = 0
    if PLAYLOG_JSONL.exists():
        for line in PLAYLOG_JSONL.read_text(encoding="utf-8").splitlines():
            r = json.loads(line)
            items.append((Path(r["frame"]), bucket(set(r["classes"]))))
            n_pl += 1
    print(f"来自陪玩采集：{n_pl} 帧")

    counts = Counter(s for _, s in items)
    print(f"\n总样本 {len(items)}，分布：")
    for k, v in counts.most_common():
        print(f"  {k:<8}{v:>6} 帧")

    # 分层抽样划分 train/val（85/15）
    rng = random.Random(20260829)
    by_cls = {}
    for src, s in items:
        by_cls.setdefault(s, []).append(src)
    ok = Counter()
    for s, lst in by_cls.items():
        rng.shuffle(lst)
        n_val = max(1, round(len(lst) * 0.15))
        for i, src in enumerate(lst):
            split = "val" if i < n_val else "train"
            dst = OUT / split / s / f"{split}_{s}_{i:05d}.jpg"
            if save(src, dst):
                ok[(split, s)] += 1

    print(f"\n已生成到 {OUT}")
    for split in ("train", "val"):
        line = "  " + split.ljust(6)
        for s in ("game", "chat", "other"):
            line += f"{s}={ok[(split, s)]:<6}"
        print(line)
    if counts["other"] < 60:
        print("\n⚠️ other 类样本偏少，分类器对真实菜单的识别会很弱，需要补录菜单画面。")


if __name__ == "__main__":
    main()
