# -*- coding: utf-8 -*-
"""从完整标注数据集重建训练集：随机 85/15 划分 + 坐标清洗 + 生成 data.yaml。

支持只训练选定帧：
  --stems 路径   只保留文本文件里列出的文件主名（每行一个）
  --maps 晨岛,云野  只保留 maps.json 里属于这些地图的帧
"""
import sys
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass
import random
import time
import argparse
import json
import os
import shutil
from collections import Counter
from pathlib import Path

SRC = Path(r"<workspace>\skyai_dataset")
DST = Path(r"<workspace>\skyai_train")
SEED = 42
# v8.19：固定验证集名单（落盘）——首次生成后永久复用，保证各版本模型在同一考卷上评分
VAL_STEMS_FILE = DST / "_val_stems.json"

NAMES = [
    "bubble", "input", "send", "reveal", "chat_text", "joystick", "jump",
    "camera", "emote_bar", "light", "interact", "hold_interact",
    "white_candle", "season_candle", "wing_count", "settings", "candle",
    "spirit", "dragon", "winged_light", "bench_stone", "bench_wood",
    "bench_other", "player_lit", "player_dark", "other",
    "gate_isle", "gate_prairie", "gate_forest", "gate_valley",
    "gate_wasteland", "gate_vault", "gate_eden", "sit_interact", "gate_aviary",
    # v8.19（0913）补齐：与 pc/detect.py 的 CLASSES 严格对齐。
    # 原表停在 gate_aviary（35 类）→ 面板训练生成的 data.yaml 恒为 35 类，
    # 后续标注的 fly_switch/dark_plant/crab/meditation/portal/boat 六类白标，
    # 新加的 piggyback/hug 也无法进入训练。顺序必须与 detect.CLASSES 完全一致。
    "fly_switch", "dark_plant", "crab", "meditation", "portal", "boat",
    "piggyback", "hug", "princess_carry",
    # 2026-12-18 修：昨天新加的两个类（detect.CLASSES 索引 44/45）没同步到这里 →
    #   生成的 ds data.yaml 只有 44 类（0-43）→ ultralytics 把 class 44 的标注当"corrupt label"整帧丢弃
    #   （"Label class 44 exceeds dataset class count 44"）→ friend_tree 永远训不进模型。
    "friend_tree", "gold_wing_btn",
]


def sanitize(text: str) -> str:
    out, changed = [], False
    for line in text.splitlines():
        p = line.split()
        if len(p) < 5:
            continue
        try:
            c, x, y, w, h = int(p[0]), *(float(v) for v in p[1:5])
        except ValueError:
            continue
        nx, ny, nw, nh = (min(max(v, 0.0), 1.0) for v in (x, y, w, h))
        if (nx, ny, nw, nh) != (x, y, w, h):
            changed = True
        out.append(f"{c} {nx:.6f} {ny:.6f} {nw:.6f} {nh:.6f}")
    return "\n".join(out) + ("\n" if out else ""), changed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--grow-val", action="store_true",
                    help="扩卷：在固定考卷基础上按类追加新帧进 val（旧 val 名单备份为 _val_stems_old.json）")
    ap.add_argument("--val-min-per-class", type=int, default=30,
                    help="扩卷时每类在 val 里的目标框数下限")
    ap.add_argument("--out", default="",
                    help="输出目录；留空 = 自动建 skyai_train/ds_<时间戳>（永不批量删除，杜绝安全钩子卡死）")
    ap.add_argument("--grow-val-max", type=int, default=80,
                    help="扩卷最多追加多少帧（别把新数据全变成考卷）")
    ap.add_argument("--dry", action="store_true", help="只打印分配结果，不写文件")

    ap.add_argument("--stems", default="", help="只训练指定帧：文本文件，每行一个文件主名")
    ap.add_argument("--maps", default="", help="只训练指定地图（逗号分隔，如 晨岛,云野）")
    args = ap.parse_args()

    # v8.19g271：**不再批量删除**（文件安全钩子会把每个 unlink 拦成"移回收站"，3690 个文件要跑 20 分钟+）
    # → 改为写入 --out 指定目录（默认 skyai_train，可给新目录保证干净）
    OUT = Path(args.out) if getattr(args, "out", "") else (DST / ("ds_" + time.strftime("%Y%m%d_%H%M%S")))
    if not getattr(args, "dry", False):
        for split in ("train", "val"):
            for sub in ("images", "labels"):
                (OUT / split / sub).mkdir(parents=True, exist_ok=True)

    # v8.19：支持 png —— 原只 glob("*.jpg")，数据集里的 png 样本被完全忽略
    imgs = sorted(
        list((SRC / "images").glob("*.jpg")) + list((SRC / "images").glob("*.png")),
        key=lambda p: p.name,
    )
    if not imgs:
        raise SystemExit("源数据集 images/ 为空")

    # 帧范围筛选
    if args.stems:
        stems = set(p.strip() for p in Path(args.stems).read_text(encoding="utf-8").splitlines() if p.strip())
        imgs = [p for p in imgs if p.stem in stems]
        print(f"[筛选] 按指定帧：保留 {len(imgs)} 张")
    if args.maps:
        want = set(x.strip() for x in args.maps.split(",") if x.strip())
        maps_path = SRC / "maps.json"
        frames = {}
        if maps_path.exists():
            try:
                frames = json.loads(maps_path.read_text(encoding="utf-8")).get("frames", {})
            except Exception:
                pass
        imgs = [p for p in imgs if frames.get(p.stem) in want]
        print(f"[筛选] 按地图 {sorted(want)}：保留 {len(imgs)} 张")
    if not imgs:
        raise SystemExit("筛选后没有图片，请检查帧选择或地图标注")

    # v8.19（0913）**固定验证集**——这是"跑分可比"的前提。
    # 原逻辑每次 rebuild 都重新随机切分 → 两次训练的 mAP 是在**不同考卷**上考的，
    # 老模型分数会随切分漂移（用户实测：同批数据老模型 0.7→0.6），永远看不出真实提升。
    # 现改为：验证集名单首次生成后**落盘固定**，后续只复用（新图一律进 train）。
    # 代价：val 占比会随数据增长而下降（这没关系，考卷稳定 > 比例精确）。
    if VAL_STEMS_FILE.exists():
        fixed = set(json.loads(VAL_STEMS_FILE.read_text(encoding="utf-8")))
        cur = {p.stem for p in imgs}
        val_stems = fixed & cur
        print(f"[验证集] 复用已固定名单：{len(val_stems)} 帧"
              f"（名单 {len(fixed)}，其中 {len(fixed - cur)} 帧已不在数据集中）")
        # v8.19g270：**扩卷** —— 固定考卷不含新数据时，新数据的提升永远测不出来（用户 2026-10-20 实锤：
        # 新拍 300 张全进 train，val 三周不变）。这里只**追加**新帧，旧名单原样保留（备份 _val_stems_old.json），
        # 评测时可分"旧卷子集/新卷子集"两组看 —— 既保住跨版本可比，又能量新数据。
        if args.grow_val:
            old_val = set(val_stems)
            # 只在备份不存在时写（重复运行会覆盖真备份 → 本次已踩过：跑两次验证把 500 备份覆盖成 592）
            if not (DST / "_val_stems_old.json").exists():
                try:
                    (DST / "_val_stems_old.json").write_text(
                        json.dumps(sorted(old_val), ensure_ascii=False), encoding="utf-8")
                except Exception:
                    pass
            # 每类当前 val 框数
            def cls_boxes(stems_set):
                m2 = {}
                for st in stems_set:
                    lp = SRC / "labels" / (st + ".txt")
                    if not lp.exists():
                        continue
                    for line in lp.read_text(encoding="utf-8", errors="ignore").splitlines():
                        q = line.split()
                        if len(q) >= 5:
                            m2[int(q[0])] = m2.get(int(q[0]), 0) + 1
                return m2
            # 全库每类
            all_boxes = {}
            img_cls = {}
            for im in imgs:
                lp = SRC / "labels" / (im.stem + ".txt")
                cs = set()
                if lp.exists():
                    for line in lp.read_text(encoding="utf-8", errors="ignore").splitlines():
                        q = line.split()
                        if len(q) >= 5:
                            c = int(q[0]); cs.add(c); all_boxes[c] = all_boxes.get(c, 0) + 1
                img_cls[im.stem] = cs
            vb = cls_boxes(val_stems)
            # 最大覆盖优先 + 限量：每次挑"能补最多缺口的图"，最多追加 grow_val_max 帧
            # （旧实现遇到任何缺口就加 → 一次把 240 张新图全拉进 val ✗ 用户的新数据没得练）
            pool = [im for im in imgs if im.stem not in val_stems]
            added = 0
            while added < args.grow_val_max:
                best, best_gain = None, 0
                for im in pool:
                    if im.stem in val_stems:
                        continue
                    gain = sum(1 for c in img_cls[im.stem]
                               if all_boxes.get(c, 0) >= args.val_min_per_class
                               and vb.get(c, 0) < args.val_min_per_class)
                    if gain > best_gain:
                        best, best_gain = im, gain
                if best is None:
                    break
                val_stems.add(best.stem)
                for c in img_cls[best.stem]:
                    vb[c] = vb.get(c, 0) + 1
                added += 1
            print(f"[验证集] 扩卷：新增 {added} 帧 → val 共 {len(val_stems)} 帧"
                  f"（旧卷 {len(old_val)} 帧保持不变）")
            thin = [(c, all_boxes.get(c, 0), vb.get(c, 0)) for c in sorted(all_boxes)
                    if all_boxes.get(c, 0) >= args.val_min_per_class and vb.get(c, 0) < args.val_min_per_class]
            if thin:
                print("[验证集] 注意：扩卷后仍不足下限的类（可再加新样本）：")
                for c, tot, got in thin:
                    nm = NAMES[c] if c < len(NAMES) else str(c)
                    print(f"         {nm:16s} 全库 {tot:5d} 框 → val {got:4d} 框")
            if not args.dry:
                VAL_STEMS_FILE.write_text(json.dumps(sorted(val_stems), ensure_ascii=False),
                                          encoding="utf-8")
    else:
        rng = random.Random(SEED)
        n_val = max(1, round(len(imgs) * 0.15))
        val_stems = set(p.stem for p in rng.sample(imgs, n_val))
        if not getattr(args, "dry", False):
            VAL_STEMS_FILE.write_text(json.dumps(sorted(val_stems), ensure_ascii=False),
                                      encoding="utf-8")
        print(f"[验证集] 首次生成并固定 {len(val_stems)} 帧 → {VAL_STEMS_FILE.name}")

    if getattr(args, "dry", False):
        nval = len([1 for im in imgs if im.stem in val_stems])
        print(f"[dry] 将划分：train {len(imgs) - nval} / val {nval}（未写任何文件，_val_stems.json 未改动）")
        return

    stats = Counter()
    n_img = {"train": 0, "val": 0}
    for img in imgs:
        split = "val" if img.stem in val_stems else "train"
        src_lbl = SRC / "labels" / f"{img.stem}.txt"
        dst_img = OUT / split / "images" / img.name
        dst_lbl = OUT / split / "labels" / f"{img.stem}.txt"
        # v8.19：优先硬链接（同盘瞬间完成、不占额外空间），跨盘/不支持时回退复制。
        # 只对图片做链接——标签要过 sanitize 改写，必须真实复制。
        # 背景：0913 实测 copy2 复制 2908 张在本机耗时 >11 分钟，硬链接可降到秒级。
        try:
            if dst_img.exists():
                pass
            else:
                try:
                    os.link(img, dst_img)
                except OSError:
                    shutil.copy2(img, dst_img)
        except Exception:
            pass
        if src_lbl.exists():
            txt, changed = sanitize(src_lbl.read_text(encoding="utf-8"))
            dst_lbl.write_text(txt, encoding="utf-8")
            for line in txt.splitlines():
                p = line.split()
                if len(p) >= 5:
                    stats[int(p[0])] += 1
            n_img[split] += 1
        else:
            # 有图没标，写一个空标签文件占位，避免被当背景图跳过
            if not dst_lbl.exists():
                dst_lbl.write_text("", encoding="utf-8")

    yaml_text = (
        f"# 由全部 {len(imgs)} 帧用户标注生成（train {n_img['train']} / val {n_img['val']}）\n"
        f"path: {OUT.as_posix()}\n"
        "train: train/images\n"
        "val: val/images\n\n"
        "names:\n"
    )
    for i, n in enumerate(NAMES):
        yaml_text += f"  {i}: {n}\n"
    (OUT / "data.yaml").write_text(yaml_text, encoding="utf-8")   # v8.19g271：写到 --out 目录

    # 清理旧缓存，确保 ultralytics 重新扫描
    for p in (DST / "train" / "labels.cache", DST / "val" / "labels.cache"):
        if p.exists():
            p.unlink()

    # v8.19g271：**完整性断言** —— "3600 多张一张都不能漏"。写完逐张核对，缺一张就列出名单。
    got = {q.stem for q in (OUT / "train" / "images").iterdir()} | {q.stem for q in (OUT / "val" / "images").iterdir()}
    lost = sorted({p.stem for p in imgs} - got)
    if lost:
        print(f"[完整性][缺失 {len(lost)} 张] {lost[:10]}{'...' if len(lost) > 10 else ''}")
    else:
        print(f"[完整性] 全库 {len(imgs)} 张 → train {n_img['train']} + val {n_img['val']} = {n_img['train'] + n_img['val']} ｜无遗漏（OK）")
    (DST / "_current_ds.txt").write_text(str(OUT), encoding="utf-8")
    print(f"[数据集] 目录：{OUT}（已写入 _current_ds.txt，训练面板自动使用最新）")
    print(f"划分完成：train {n_img['train']} / val {n_img['val']}，共 {len(imgs)} 帧")
    print("各类目框数：")
    for i, n in enumerate(NAMES):
        print(f"  {i:2d} {n:<14} {stats[i]}")


if __name__ == "__main__":
    main()
