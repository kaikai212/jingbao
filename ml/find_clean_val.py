"""
算出「新旧两个模型都没训练过」的真正留出集。

背景：rebuild_train.py 用 random.Random(42) 对「全量排序图片列表」采样。
数据集从 1219 涨到 1966 后划分完全变了，导致当前 val 里混进了旧模型的训练图
（旧模型开卷考）。本脚本复现旧划分，剔除污染样本。
"""
import random
from pathlib import Path
from datetime import datetime

SRC = Path(r"<workspace>\skyai_dataset\images")
CUR_VAL = Path(r"<workspace>\skyai_train\val\images")
CUTOFF = datetime(2026, 8, 26, 18, 0)

OUT = Path(r"<repo>\ml\clean_val_stems.txt")


def split_val(names, seed=42, ratio=0.15):
    rng = random.Random(seed)
    n_val = max(1, round(len(names) * ratio))
    return set(p.stem for p in rng.sample(sorted(names), n_val)), n_val


all_imgs = sorted(SRC.glob("*.jpg"))
old_imgs = [p for p in all_imgs
            if datetime.fromtimestamp(p.stat().st_mtime) <= CUTOFF]

print(f"全量帧 {len(all_imgs)}，8/26 18:00 前的旧帧 {len(old_imgs)}")

old_val, n_old_val = split_val(old_imgs)
old_train = set(p.stem for p in old_imgs) - old_val
print(f"复现旧划分：val {n_old_val} / train {len(old_train)}  （文档记录 183 / 1036）")

cur_val, n_cur_val = split_val(all_imgs)
print(f"复现当前划分：val {n_cur_val} / train {len(all_imgs) - n_cur_val}")

actual_cur_val = set(p.stem for p in CUR_VAL.glob("*.jpg"))
print(f"磁盘实际当前 val：{len(actual_cur_val)} 张")
print(f"复现与磁盘一致率：{len(cur_val & actual_cur_val)}/{len(actual_cur_val)}")

contaminated = actual_cur_val & old_train
clean = actual_cur_val - old_train
print()
print(f"污染（旧模型训练过、现在却在 val 里）：{len(contaminated)} 张")
print(f"真正留出（新旧模型都没训练过）：{len(clean)} 张")

OUT.write_text("\n".join(sorted(clean)) + "\n", encoding="utf-8")
print(f"\n已写出留出集名单 -> {OUT}")
