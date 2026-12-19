"""
生成标注补强计划：按「App 判断层依赖度 × 当前数据缺口」排序，
用上下文框面积收窄候选帧，输出可直接喂给标注器的名单。

思路：牵手键只在「已点亮玩家(player_lit)离得近」时出现，坐下键只在「椅子离得近」时出现。
框面积越大 = 离得越近 = 按钮越可能出现在画面上。

用法：python annotation_plan.py
"""
import json
from collections import Counter
from pathlib import Path

SRC = Path(r"<workspace>\skyai_dataset")
LBL = SRC / "labels"
OUT = Path(r"<repo>\ml\annotation_plan")
OUT.mkdir(parents=True, exist_ok=True)

NAMES = [l.strip() for l in
         (Path(r"app\src\main\assets\yolo\labels.txt")
          .read_text(encoding="utf-8").splitlines()) if l.strip()]
IDX = {n: i for i, n in enumerate(NAMES)}

# 读每帧：类别 -> 最大框面积
frame_cls, frame_area = {}, {}
for t in sorted(LBL.glob("*.txt")):
    s, a = set(), {}
    for line in t.read_text(encoding="utf-8").splitlines():
        p = line.split()
        if len(p) < 5:
            continue
        c = int(p[0])
        try:
            w, h = float(p[3]), float(p[4])
        except ValueError:
            continue
        s.add(c)
        a[c] = max(a.get(c, 0.0), w * h)
    frame_cls[t.stem] = s
    frame_area[t.stem] = a

total = Counter()
for s in frame_cls.values():
    for c in s:
        total[c] += 1
n_frames = len(frame_cls)

maps = {}
mp = SRC / "maps.json"
if mp.exists():
    maps = json.loads(mp.read_text(encoding="utf-8")).get("frames", {})

print(f"数据集：{n_frames} 帧\n")


def by_area(names, cap):
    """按上下文类最大框面积降序取前 cap 帧"""
    want = {IDX[n] for n in names if n in IDX}
    scored = []
    for s, a in frame_area.items():
        m = max((a[c] for c in want if c in a), default=0.0)
        if m > 0:
            scored.append((m, s))
    scored.sort(reverse=True)
    return [s for _, s in scored[:cap]]


def in_maps(keywords, cap=None):
    got = sorted(s for s, m in maps.items()
                 if m and any(k in m for k in keywords) and s in frame_cls)
    return got[:cap] if cap else got


def dump(name, stems, note):
    p = OUT / f"{name}.txt"
    p.write_text("\n".join(stems) + ("\n" if stems else ""), encoding="utf-8")
    return p.name, len(stems)


PLAN = [
    ("hold_interact", "牵手键", 150,
     ["player_lit"], 80,
     "v8.11.3 牵手执行直接依赖；按 player_lit 框面积取最近的"),
    ("sit_interact", "坐下键", 150,
     ["bench_stone", "bench_wood", "bench_other"], 80,
     "v8.11.3 坐下执行直接依赖；按椅子框面积取最近的"),
    ("send", "发送键", 100,
     ["input"], 60,
     "聊天发送链终点；与输入框同屏，标过 input 的帧可直接补"),
    ("camera", "视角滑动区", 80,
     None, 60,
     "零标注；右侧常驻滑动区，任意帧都能标"),
    ("dragon", "冥龙", 100,
     None, 173,
     "零标注；仅暮土/暮土一图会出现（暮土大厅 932 帧是安全区，已排除）"),
    ("bench_wood", "木椅子", 60,
     ["bench_stone", "bench_other"], 60,
     "零标注；判断层三类椅子之一，与坐下强相关"),
    ("winged_light", "光翼拾取", 100,
     None, 120,
     "零标注；数据集无晨岛帧，云野仅 22 帧，可能需新录"),
]

print("=" * 92)
print(f"{'类别':<15}{'中文':<8}{'现有框':>7}{'目标框':>7}{'需补':>7}{'候选帧':>7}  说明")
print("=" * 92)
rows = []
for cls, cn, target, ctx, cap, note in PLAN:
    have = int(total[IDX[cls]])
    if ctx:
        stems = by_area(ctx, cap)
    elif cls == "camera":
        stems = sorted(frame_cls)[:: max(1, n_frames // cap)][:cap]
    elif cls == "dragon":
        stems = in_maps(["暮土", "墓土"], cap)
        stems = [s for s in stems if maps.get(s) != "暮土大厅"]
    elif cls == "winged_light":
        stems = in_maps(["云野", "雨林", "霞谷", "禁阁"], cap)
    else:
        stems = []
    fn, n = dump(cls, stems, note)
    rows.append((cls, cn, have, target, max(0, target - have), n, note, fn))
    print(f"{cls:<15}{cn:<8}{have:>7}{target:>7}{max(0,target-have):>7}{n:>7}  {note}")

print("\n名单文件（每行一个帧主名，可直接喂标注器）：")
for cls, cn, have, target, need, n, note, fn in rows:
    print(f"  {fn:<24} {n:>4} 帧")

need_sum = sum(r[4] for r in rows)
frame_sum = sum(r[5] for r in rows)
print(f"\n合计需补约 {need_sum} 个框，候选帧合计 {frame_sum} 张（有重叠）")
print(f"输出目录：{OUT}")
print("\n注意：interact（通用交互键）保留原样不要重标，避免污染旧标注。")
