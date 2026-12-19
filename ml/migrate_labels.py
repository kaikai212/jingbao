# -*- coding: utf-8 -*-
"""旧 23 类标注 → 新 33 类标注 迁移脚本。

先备份 labels 到 labels_backup_v23，再把所有标签的类别编号按 OLD_TO_NEW 重映射。
"""

import shutil
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "pc"))
from detect import OLD_TO_NEW  # noqa: E402

DATASET = Path(r"<workspace>\skyai_dataset")


def main():
    lbl_dir = DATASET / "labels"
    if not lbl_dir.exists():
        raise SystemExit("labels 目录不存在")
    backup = DATASET / "labels_backup_v23"
    if not backup.exists():
        shutil.copytree(lbl_dir, backup)
        print(f"[备份] 已备份旧标签到 {backup}")

    before = Counter()
    after = Counter()
    n_files = 0
    for f in sorted(lbl_dir.glob("*.txt")):
        changed = False
        out = []
        for line in f.read_text(encoding="utf-8").splitlines():
            p = line.split()
            if len(p) < 5:
                continue
            try:
                c = int(p[0])
            except ValueError:
                continue
            before[c] += 1
            nc = OLD_TO_NEW.get(c, c)
            if nc != c:
                changed = True
            after[nc] += 1
            out.append(f"{nc} {p[1]} {p[2]} {p[3]} {p[4]}")
        if changed:
            f.write_text("\n".join(out) + ("\n" if out else ""), encoding="utf-8")
            n_files += 1

    print(f"迁移完成：改动了 {n_files} 个标签文件")
    names = ["bubble", "input", "send", "reveal", "chat_text", "joystick", "jump",
             "camera", "emote_bar", "light", "sit_interact", "hold_interact",
             "white_candle", "season_candle", "wing_count", "settings", "candle",
             "spirit", "dragon", "winged_light", "bench_stone", "bench_wood",
             "bench_other", "player_lit", "player_dark", "other",
             "gate_isle", "gate_prairie", "gate_forest", "gate_valley",
             "gate_wasteland", "gate_vault", "gate_eden"]
    print("迁移后各类框数：")
    for i, n in enumerate(names):
        print(f"  {i:2d} {n:<14} {after[i]}")


if __name__ == "__main__":
    main()
