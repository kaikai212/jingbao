# -*- coding: utf-8 -*-
"""固定 UI 控件位置先验。

光遇里很多按键长得几乎一样（移动摇杆 / 跳跃键），只能靠“屏幕位置”区分。
本模块从标注数据统计每个固定 UI 类别的归一化中心位置（均值 + 标准差），
训练时禁用水平翻转保持位置一致，推理/智能标注时用该先验过滤明显跑偏的框。
"""

import json
from collections import defaultdict
from pathlib import Path

# 固定出现在屏幕特定区域的 UI 类别索引（见 detect.CLASSES / data.yaml）
UI_CLASSES = [
    0,   # bubble      聊天气泡按钮（左下）
    1,   # input       聊天输入框（左下）
    2,   # send        发送键（右下）
    3,   # reveal      聊天唤出点
    5,   # joystick    移动摇杆（左下）
    6,   # jump        跳跃键（右下）
    7,   # camera      视角滑动区
    8,   # emote_bar   动作栏（右）
    9,   # light       点火键
    10,  # interact 交互键（通用）
    11,  # hold_interact 牵手交互键
    12,  # white_candle 白蜡数量（左上）
    13,  # season_candle 季蜡数量（左上）
    14,  # wing_count  光翼数量（左上）
    15,  # settings    设置（右上）
    26,  # gate_isle 晨岛大门
    27,  # gate_prairie 云野大门
    28,  # gate_forest 雨林大门
    29,  # gate_valley 霞谷大门
    30,  # gate_wasteland 暮土大门
    31,  # gate_vault 禁阁大门
    32,  # gate_eden 暴风眼大门
    33,  # sit_interact 坐下交互键
    34,  # gate_aviary 云巢大门（新类）
]

DEFAULT_OUT = Path(r"<workspace>\skyai_train\ui_positions.json")


def _collect_centers(labels_dirs):
    """从多个 labels 目录收集每个类别的归一化中心点。"""
    centers = defaultdict(list)
    for d in labels_dirs:
        d = Path(d)
        if not d.exists():
            continue
        for f in d.glob("*.txt"):
            try:
                for line in f.read_text(encoding="utf-8").splitlines():
                    p = line.split()
                    if len(p) < 5:
                        continue
                    c = int(p[0])
                    if c not in UI_CLASSES:
                        continue
                    cx, cy = float(p[1]), float(p[2])
                    centers[c].append((cx, cy))
            except Exception:
                continue
    return centers


def compute_ui_positions(labels_dirs, out_path=DEFAULT_OUT):
    """统计并保存位置先验，返回 {cls: {cx, cy, sx, sy}}。"""
    centers = _collect_centers(labels_dirs)
    stats = {}
    for c in UI_CLASSES:
        pts = centers.get(c, [])
        if len(pts) < 3:
            continue
        xs = [p[0] for p in pts]
        ys = [p[1] for p in pts]
        mx, my = sum(xs) / len(xs), sum(ys) / len(ys)
        sx = (sum((x - mx) ** 2 for x in xs) / len(xs)) ** 0.5
        sy = (sum((y - my) ** 2 for y in ys) / len(ys)) ** 0.5
        stats[c] = {
            "cx": round(mx, 4),
            "cy": round(my, 4),
            "sx": max(round(sx, 4), 0.01),
            "sy": max(round(sy, 4), 0.01),
            "n": len(pts),
        }
    out_path = Path(out_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(
        json.dumps({"ui_classes": UI_CLASSES, "positions": stats},
                   ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    return stats


def load_ui_positions(path=DEFAULT_OUT):
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        return {int(k): v for k, v in data.get("positions", {}).items()}
    except Exception:
        return {}


def apply_ui_prior(boxes, img_w, img_h, positions=None, k=3.0, confs=None):
    """按位置先验过滤固定 UI 框。

    boxes:  [(cls, x1, y1, x2, y2), ...] 像素坐标
    confs:  可选的并行置信度列表；过滤后会同步返回
    返回 (filtered_boxes, filtered_confs_or_None)
    """
    if positions is None:
        positions = load_ui_positions()
    if not positions or not boxes:
        return boxes, confs
    ok = []
    ok_conf = []
    for i, b in enumerate(boxes):
        cls, x1, y1, x2, y2 = b
        if cls not in positions:
            ok.append(b)
            if confs is not None:
                ok_conf.append(confs[i])
            continue
        pos = positions[cls]
        cx = ((x1 + x2) / 2) / img_w
        cy = ((y1 + y2) / 2) / img_h
        if (abs(cx - pos["cx"]) > k * pos["sx"]
                or abs(cy - pos["cy"]) > k * pos["sy"]):
            continue  # 位置跑偏，丢弃
        ok.append(b)
        if confs is not None:
            ok_conf.append(confs[i])
    return ok, (ok_conf if confs is not None else None)


def print_summary(positions=None):
    from detect import CLASSES
    if positions is None:
        positions = load_ui_positions()
    if not positions:
        print("暂无位置先验，请先训练一次生成 ui_positions.json")
        return
    print("固定 UI 位置先验（归一化中心）：")
    for c in sorted(positions):
        p = positions[c]
        print(f"  {c:2d} {CLASSES[c]:<14} cx={p['cx']:.3f} cy={p['cy']:.3f} "
              f"±({p['sx']:.3f},{p['sy']:.3f}) n={p['n']}")


if __name__ == "__main__":
    import sys
    dirs = sys.argv[1:] or [
        r"<workspace>\skyai_train\train\labels",
        r"<workspace>\skyai_train\val\labels",
    ]
    compute_ui_positions(dirs)
    print_summary()
