# -*- coding: utf-8 -*-
"""训练 / 测验对比面板（从标注器打开）。

训练：可选全部帧 / 手动选帧 / 按地图筛选；精进默认用全部已标注帧（旧+新）。
测验：同一批图多个模型并排对比 + mAP 柱状图 + 同图识别对比图，旧版本带时间。
"""

import csv
import json
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
import traceback
from collections import Counter
from datetime import datetime
from pathlib import Path

import tkinter as tk
from tkinter import filedialog, messagebox, ttk

from detect import CLASSES, OLD_TO_NEW
from frame_picker import FramePicker
from ui_positions import apply_ui_prior, load_ui_positions

ROOT_DIR = Path(__file__).resolve().parent.parent
ML_DIR = ROOT_DIR / "ml"
PC_DIR = ROOT_DIR / "pc"
# 2026-12-19 开源化：默认路径改为「仓库内 dataset/ 与 skyai_train/」，可用环境变量 SKYAI_DATASET / SKYAI_TRAIN 覆盖
_REPO_ROOT = Path(__file__).resolve().parent.parent
DATASET = Path(os.environ.get("SKYAI_DATASET", _REPO_ROOT / "dataset"))
TRAIN_ROOT = Path(os.environ.get("SKYAI_TRAIN", _REPO_ROOT / "skyai_train"))
RUNS = TRAIN_ROOT / "runs" / "sky_yolo"
WEIGHTS = RUNS / "weights"
BACKUPS = RUNS / "backups"
CLS_RUNS = TRAIN_ROOT / "runs" / "sky_cls"
YAML = TRAIN_ROOT / "data.yaml"
PY = sys.executable

# 2026-12-18 用户：考卷（exam）—— 只用于打分，不参与训练（独立目录，rebuild_train 只读 skyai_dataset）
#   结构与标注器一致：<exam>/images/*.jpg + <exam>/labels/<stem>.txt
#   路径可配置（skyai_train/_exam_dir.txt），默认 skyai_train/exam_v2（可换目录）
EXAM_DEFAULT = TRAIN_ROOT / "exam_v2"     # 开源化：默认放 skyai_train/exam_v2（可用「换目录」改）
EXAM_DIR_FILE = TRAIN_ROOT / "_exam_dir.txt"
EXAM_EXTS = (".jpg", ".jpeg", ".png")


def exam_dir() -> Path:
    """当前考卷目录（可切换；换目录写 _exam_dir.txt）"""
    try:
        if EXAM_DIR_FILE.exists():
            p = Path(EXAM_DIR_FILE.read_text(encoding="utf-8").strip())
            if str(p):
                return p
    except Exception:
        pass
    return EXAM_DEFAULT


def set_exam_dir(p):
    try:
        EXAM_DIR_FILE.write_text(str(Path(p)), encoding="utf-8")
    except Exception:
        pass


def exam_images(d=None):
    d = Path(d) if d else exam_dir()
    idir = d / "images"
    if not idir.is_dir():
        return []
    return sorted(x for x in idir.iterdir() if x.is_file() and x.suffix.lower() in EXAM_EXTS)


def exam_stats():
    """返回 (总张数, 已标注张数, 未标注张数)；已标注=labels/<stem>.txt 存在（含空文件=标了“无目标”）"""
    d = exam_dir()
    imgs = exam_images(d)
    ldir = d / "labels"
    labeled = sum(1 for f in imgs if (ldir / (f.stem + ".txt")).exists())
    return len(imgs), labeled, len(imgs) - labeled

CLASS_CN = {
    "bubble": "聊天按钮", "input": "聊天输入框", "send": "发送键", "reveal": "聊天唤出点",
    "chat_text": "聊天文字气泡", "joystick": "移动摇杆", "jump": "跳跃键",
    "camera": "视角滑动区", "emote_bar": "动作栏", "light": "点火键",
    "interact": "交互键", "hold_interact": "牵手交互键",
    "white_candle": "白蜡数量", "season_candle": "季蜡数量",
    "wing_count": "光翼数量", "settings": "设置按钮", "candle": "烛火",
    "spirit": "先祖", "dragon": "冥龙", "winged_light": "光翼",
    "bench_stone": "石头椅子", "bench_wood": "木椅子", "bench_other": "其他椅子",
    "player_lit": "已点火玩家", "player_dark": "小黑(未点火)", "other": "其他",
    "gate_isle": "晨岛大门", "gate_prairie": "云野大门", "gate_forest": "雨林大门",
    "gate_valley": "霞谷大门", "gate_wasteland": "暮土大门", "gate_vault": "禁阁大门",
    "gate_eden": "暴风眼大门",
    "gate_aviary": "云巢大门",
    "sit_interact": "坐下交互键",
    # v8.19（0913）补齐：与 detect.CLASSES 同步（原缺这 8 类，面板里只会显示英文名）
    "fly_switch": "滑翔/飞行切换键",
    "dark_plant": "黑暗植物(烧花)",
    "crab": "螃蟹",
    "meditation": "冥想打坐点",
    "portal": "传送门/漩涡",
    "boat": "小船/码头",
    "piggyback": "背背键",
    "hug": "抱抱键",
    "princess_carry": "公主抱键",
    "friend_tree": "好友树界面",
    "gold_wing_btn": "小金人按键",
}

EPOCH_RE = re.compile(r"^\s*(\d+)/(\d+)\s+[\d.]+G")
ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")


def fmt_time(ts):
    try:
        return datetime.fromtimestamp(ts).strftime("%Y-%m-%d %H:%M")
    except Exception:
        return "?"


def short_name(display):
    """把「历史版本 2026-08-25 21:30」压缩成易读短名。"""
    s = display.replace("历史版本 ", "v").replace("当前最佳 ", "")
    return s


def detect_versions():
    """列出可用的起始权重（v8.19g274：扫全部位置，按时间倒序）。

    旧实现只看 `skyai_train/runs/sky_yolo/weights/best.pt` ✗ —— 但改成分 ds_* 目录训练后
    新模型落在 `skyai_train/ds_*/runs/sky_yolo/weights/` ✗ → 面板里"当前最佳"永远停在老模型 ✗✗
    """
    cands = []   # (mtime, 显示名, 路径)
    pre = ML_DIR / "yolo11n.pt"
    if pre.exists():
        cands.append((pre.stat().st_mtime, "全新训练（COCO 预训练 yolo11n）", str(pre)))
    pre26 = ML_DIR / "weights" / "yolo26n.pt"
    if pre26.exists():
        cands.append((pre26.stat().st_mtime, "全新训练（COCO 预训练 yolo26n）", str(pre26)))

    # ① 老的固定输出位置
    p0 = WEIGHTS / "best.pt"
    if p0.exists():
        cands.append((p0.stat().st_mtime, "最佳 best.pt · %s（固定目录）" % fmt_time(p0.stat().st_mtime), str(p0)))
    # ② 每个 ds_*/runs/sky_yolo*（新流程的输出；2026-12-18 起支持 sky_yolo26 = YOLO26n）
    for d in sorted(TRAIN_ROOT.glob("ds_*/runs/sky_yolo*/weights/best.pt")):
        run_name = d.parts[-3]
        arch = "YOLO26" if run_name.endswith("26") else "YOLO11"
        cands.append((d.stat().st_mtime, "最佳 best.pt · %s（%s · %s）" % (fmt_time(d.stat().st_mtime), d.parts[-5], arch), str(d)))
    # ③ 手工保留（keep/ 与 backups/）
    for d in sorted(TRAIN_ROOT.glob("keep/**/best.pt")):
        cands.append((d.stat().st_mtime, "保留版 · %s（%s）" % (fmt_time(d.stat().st_mtime), d.parts[-3]), str(d)))
    if BACKUPS.exists():
        for d in BACKUPS.glob("best_*.pt"):
            cands.append((d.stat().st_mtime, "历史版本 %s" % fmt_time(d.stat().st_mtime), str(d)))

    cands.sort(key=lambda x: -x[0])
    seen, items = set(), []
    for _, name, path in cands:
        if path in seen:
            continue
        seen.add(path)
        items.append((name, path))
    return items


def latest_arch_weight(run_name: str):
    """最近一次该训练目录（sky_yolo / sky_yolo26）的 best.pt；无则 None"""
    cands = []
    try:
        cands += list(TRAIN_ROOT.glob(f"ds_*/runs/{run_name}/weights/best.pt"))
        p0 = TRAIN_ROOT / "runs" / run_name / "weights" / "best.pt"
        if p0.exists():
            cands.append(p0)
    except Exception:
        return None
    return max(cands, key=lambda p: p.stat().st_mtime) if cands else None


def track_versions():
    """可用来跑推理/预标/测验的已训练模型（排除 yolo11n.pt 这类 COCO 预训练 80 类权重）"""
    return [(n, w) for n, w in detect_versions() if not Path(w).name.startswith("yolo")]


def latest_cls_dataset():
    """最新一次 build_cls_dataset 生成的 cls 数据集目录（cls_<时间戳>）。"""
    ds = [d for d in TRAIN_ROOT.glob("cls_*") if d.is_dir() and (d / "train").is_dir()]
    if not ds:
        legacy = TRAIN_ROOT / "cls"
        return legacy if legacy.is_dir() else None
    return max(ds, key=lambda d: d.stat().st_mtime)


def cls_versions():
    items = [("全新训练（COCO 预训练）", str(ML_DIR / "yolo11n-cls.pt"))]
    if (CLS_RUNS / "weights" / "best.pt").exists():
        p = CLS_RUNS / "weights" / "best.pt"
        items.append((f"当前地图模型 best.pt · {fmt_time(p.stat().st_mtime)}", str(p)))
    if (CLS_RUNS / "backups").exists():
        for p in sorted((CLS_RUNS / "backups").glob("best_*.pt"), reverse=True):
            items.append((f"历史地图模型 {fmt_time(p.stat().st_mtime)}", str(p)))
    return items


def load_maps(dataset):
    try:
        return json.loads((Path(dataset) / "maps.json").read_text(encoding="utf-8"))
    except Exception:
        return {"maps": [], "frames": {}}


def read_last_metrics(csv_path):
    if not Path(csv_path).exists():
        return None
    with open(csv_path, encoding="utf-8", newline="") as f:
        rows = list(csv.DictReader(f))
    if not rows:
        return None
    r = rows[-1]
    try:
        return {"epoch": r.get("epoch", "?"),
                "mAP50": float(r.get("metrics/mAP50(B)", 0)),
                "mAP50-95": float(r.get("metrics/mAP50-95(B)", 0)),
                "P": float(r.get("metrics/precision(B)", 0)),
                "R": float(r.get("metrics/recall(B)", 0))}
    except Exception:
        return None


def iou(a, b):
    ix1, iy1 = max(a[0], b[0]), max(a[1], b[1])
    ix2, iy2 = min(a[2], b[2]), min(a[3], b[3])
    iw, ih = max(0, ix2 - ix1), max(0, iy2 - iy1)
    inter = iw * ih
    area_a = max(1, (a[2] - a[0]) * (a[3] - a[1]))
    area_b = max(1, (b[2] - b[0]) * (b[3] - b[1]))
    return inter / (area_a + area_b - inter + 1e-9)


def compute_map(preds_by, gts_by, confs_by=None, nc=len(CLASSES)):
    if confs_by is None:
        confs_by = {k: [1.0] * len(v) for k, v in preds_by.items()}
    per_cls = {}
    for c in range(nc):
        hits, n_gt = [], 0
        for img, preds in preds_by.items():
            gts = [g for g in gts_by.get(img, []) if g[0] == c]
            n_gt += len(gts)
            used = set()
            order = sorted(range(len(preds)), key=lambda i: -confs_by[img][i])
            for i in order:
                p = preds[i]
                if p[0] != c:
                    continue
                best, best_i = 0.0, -1
                for gi, g in enumerate(gts):
                    if gi in used:
                        continue
                    v = iou(p[1:], g[1:])
                    if v > best:
                        best, best_i = v, gi
                if best >= 0.5:
                    used.add(best_i)
                    hits.append((confs_by[img][i], True))
                else:
                    hits.append((confs_by[img][i], False))
        if not hits:
            per_cls[c] = 0.0 if n_gt else float("nan")
            continue
        hits.sort(key=lambda x: -x[0])
        tp, prec, rec = 0, [], []
        for k, (_, ok) in enumerate(hits, 1):
            tp += int(ok)
            prec.append(tp / k)
            rec.append(tp / n_gt if n_gt else 0.0)
        ap, prev_r = 0.0, 0.0
        for r, p in zip(rec, prec):
            ap += (r - prev_r) * p
            prev_r = r
        per_cls[c] = ap if n_gt else float("nan")
    vals = [v for v in per_cls.values() if v == v]
    return per_cls, (sum(vals) / len(vals) if vals else 0.0)


def parse_boxes(lbl, w, h):
    out = []
    if not Path(lbl).exists():
        return out
    for line in Path(lbl).read_text(encoding="utf-8").splitlines():
        p = line.split()
        if len(p) < 5:
            continue
        c, cx, cy, bw, bh = map(float, p[:5])
        out.append([int(c), (cx - bw / 2) * w, (cy - bh / 2) * h,
                    (cx + bw / 2) * w, (cy + bh / 2) * h])
    return out


def save_annotated(bgr, preds, out_path, max_w=1100):
    import cv2
    img = bgr.copy()
    h, w = img.shape[:2]
    for c, x1, y1, x2, y2 in preds:
        if not (0 <= c < len(CLASSES)):
            continue   # 其它模型（如 COCO 80 类）的编号超出范围，不画
        color = (255, 160, 0) if c == 6 else (79, 195, 247)
        cv2.rectangle(img, (int(x1), int(y1)), (int(x2), int(y2)), color, 2)
        label = CLASS_CN.get(CLASSES[c], CLASSES[c])
        cv2.putText(img, label, (int(x1), max(10, int(y1) - 6)),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.5, color, 1, cv2.LINE_AA)
    if w > max_w:
        img = cv2.resize(img, (max_w, int(h * max_w / w)))
    cv2.imwrite(str(out_path), img)


def predict_folder(model, imgs, conf, positions, k=3.0, max_imgs=2000, gt_dir=None):
    import cv2, numpy as np
    is_old = len(model.names) == len(OLD_TO_NEW)
    preds_by, confs_by, gts_by = {}, {}, {}
    for p in imgs[:max_imgs]:
        try:
            buf = np.fromfile(str(p), dtype=np.uint8)
            bgr = cv2.imdecode(buf, cv2.IMREAD_COLOR) if buf.size else None
        except Exception:
            bgr = None
        if bgr is None:
            continue
        h, w = bgr.shape[:2]
        res = model.predict(bgr, imgsz=640, conf=conf, verbose=False)[0]
        preds, confs = [], []
        if res.boxes is not None and len(res.boxes) > 0:
            xyxy = res.boxes.xyxy.cpu().numpy()
            cl = res.boxes.cls.cpu().numpy().astype(int)
            cf = res.boxes.conf.cpu().numpy()
            for b, c, f_ in zip(xyxy, cl, cf):
                x1, y1, x2, y2 = map(int, b)
                preds.append([int(c), x1, y1, x2, y2])
                confs.append(float(f_))
        if k > 0:
            preds, confs = apply_ui_prior(preds, w, h, positions, k=k, confs=confs)
        if is_old:
            preds = [[OLD_TO_NEW.get(c, c), x1, y1, x2, y2]
                     for c, x1, y1, x2, y2 in preds]
        preds_by[p.stem] = preds
        confs_by[p.stem] = confs
        # 2026-12-18：考卷结构 images/ + labels/（显式给 gt_dir）；其它场景老规则（图片同目录 stem.txt）
        gtp = (Path(gt_dir) / f"{p.stem}.txt") if gt_dir is not None else (Path(p).parent / f"{p.stem}.txt")
        gts_by[p.stem] = parse_boxes(gtp, w, h)
    return preds_by, confs_by, gts_by


def make_bar_chart(rows, out_path):
    """总体 mAP50 柱状图（横向，越靠上越好）。"""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei"]
    plt.rcParams["axes.unicode_minus"] = False
    rows = sorted(rows, key=lambda r: -r[1])
    names = [short_name(r[0])[:18] for r in rows]
    vals = [r[1] for r in rows]
    fig, ax = plt.subplots(figsize=(7, max(2.6, 0.7 * len(rows))))
    colors = ["#2E7D32", "#1565C0", "#EF6C00", "#8E24AA"][:len(rows)]
    ax.barh(range(len(rows)), vals, color=colors)
    ax.set_yticks(range(len(rows)))
    ax.set_yticklabels(names, fontsize=11)
    ax.invert_yaxis()
    ax.set_xlabel("mAP50（越高越好）", fontsize=11)
    ax.set_title("模型能力对比", fontsize=13, fontweight="bold")
    ax.set_xlim(0, 1.0)
    for i, v in enumerate(vals):
        ax.text(v + 0.01, i, f"{v:.3f}", va="center", fontsize=10)
    fig.tight_layout()
    fig.savefig(str(out_path), dpi=110)
    plt.close(fig)


def make_class_chart(model_names, per_cls_list, out_path, top_n=8):
    """前 N 个常见类别的分组柱状图。"""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei"]
    plt.rcParams["axes.unicode_minus"] = False
    valid = {}
    for c in range(len(CLASSES)):
        vals = [p.get(c, float("nan")) for p in per_cls_list]
        if any(v == v for v in vals):
            valid[c] = vals
    if not valid:
        return None
    ranked = sorted(valid.items(), key=lambda kv: -max(v for v in kv[1] if v == v))
    top = ranked[:top_n]
    labels = [CLASS_CN.get(CLASSES[c], CLASSES[c]) for c, _ in top]
    short = [short_name(n)[:12] for n in model_names]
    x = range(len(top))
    w = 0.8 / max(1, len(short))
    fig, ax = plt.subplots(figsize=(9, 5))
    colors = ["#2E7D32", "#1565C0", "#EF6C00", "#8E24AA"][:len(short)]
    for i, name in enumerate(short):
        vals = [v[i] if i < len(v) and v[i] == v[i] else 0.0 for _, v in top]
        ax.bar([xi + i * w for xi in x], vals, width=w, label=name, color=colors[i])
    ax.set_xticks([xi + w * (len(short) - 1) / 2 for xi in x])
    ax.set_xticklabels(labels, rotation=20, ha="right", fontsize=10)
    ax.set_ylabel("mAP50", fontsize=11)
    ax.set_title("各类别识别能力对比", fontsize=13, fontweight="bold")
    ax.legend(fontsize=10)
    ax.set_ylim(0, 1.05)
    fig.tight_layout()
    fig.savefig(str(out_path), dpi=110)
    plt.close(fig)
    return out_path


def compose_strip(images, headers, out_path, cell_h=280):
    """把多个模型的同图识别结果横向拼成一张对比图。"""
    from PIL import Image, ImageDraw, ImageFont
    try:
        font = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 20)
    except Exception:
        font = ImageFont.load_default()
    cells = []
    for img, head in zip(images, headers):
        im = Image.open(img).convert("RGB")
        ratio = cell_h / im.height
        im = im.resize((int(im.width * ratio), cell_h), Image.LANCZOS)
        pad = 38
        cell = Image.new("RGB", (im.width + 12, cell_h + pad), (250, 250, 250))
        d = ImageDraw.Draw(cell)
        d.text((6, 6), head[:34], fill=(20, 60, 120), font=font)
        cell.paste(im, (6, pad))
        cells.append(cell)
    h = max(c.height for c in cells)
    ws = [c.width for c in cells]
    out = Image.new("RGB", (sum(ws) + 8 * (len(cells) - 1), h), (200, 200, 200))
    x = 0
    for c in cells:
        out.paste(c, (x, 0))
        x += c.width + 8
    out.save(str(out_path))


class TrainPanel(tk.Toplevel):
    def __init__(self, master, dataset, train_root):
        super().__init__(master)
        self.dataset = Path(dataset)
        self.train_root = Path(train_root)
        # 2026-12-19：把模块级路径常量同步为本次传入的 dataset/train_root，
        #   否则面板内部方法仍用默认占位路径（开源后别人一打开就是坏路径）
        global DATASET, TRAIN_ROOT, RUNS, CLS_RUNS, YAML, EXAM_DIR_FILE, EXAM_DEFAULT
        DATASET = self.dataset
        TRAIN_ROOT = self.train_root
        RUNS = TRAIN_ROOT / "runs" / "sky_yolo"
        CLS_RUNS = TRAIN_ROOT / "runs" / "sky_cls"
        YAML = TRAIN_ROOT / "data.yaml"
        EXAM_DIR_FILE = TRAIN_ROOT / "_exam_dir.txt"
        EXAM_DEFAULT = TRAIN_ROOT / "exam_v2"
        self.title("训练 / 测验")
        self.geometry("1120x760")
        self.minsize(940, 620)
        self.train_proc = None
        self.stop_flag = False
        self.stems_file = self.train_root / "selected_stems.txt"
        self._q = queue.Queue()
        self._poll_q()

        nb = ttk.Notebook(self)
        nb.pack(fill=tk.BOTH, expand=True, padx=8, pady=8)
        self.tab_train = ttk.Frame(nb)
        self.tab_test = ttk.Frame(nb)
        nb.add(self.tab_train, text="  训练  ")
        nb.add(self.tab_test, text="  测验对比  ")
        self._build_train()
        self._build_test()
        self._refresh_versions()

    # 线程安全：工作线程里不直接碰 tkinter，统一丢队列，主线程轮询执行
    def _post(self, fn, *args):
        self._q.put(lambda: fn(*args))

    def _poll_q(self):
        try:
            while True:
                fn = self._q.get_nowait()
                try:
                    fn()
                except Exception:
                    traceback.print_exc()
        except queue.Empty:
            pass
        self.after(80, self._poll_q)

    # ------------------------------------------------------------ 训练
    def _build_train(self):
        f = self.tab_train
        left = tk.Frame(f, padx=14, pady=12)
        left.pack(side=tk.LEFT, fill=tk.Y)
        right = tk.Frame(f, padx=8, pady=8)
        right.pack(side=tk.RIGHT, fill=tk.BOTH, expand=True)

        tk.Label(left, text="起始版本（精进从旧模型继续）",
                 font=("Microsoft YaHei", 10, "bold")).pack(anchor="w")
        self.ver_combo = ttk.Combobox(left, state="readonly", width=44)
        self.ver_combo.pack(anchor="w", pady=(2, 4))

        # 2026-12-18 用户：训练时可以多塞一个 YOLO26 版本（单独输出 runs/sky_yolo26）
        tk.Label(left, text="检测底座（可多训一个 YOLO26）",
                 font=("Microsoft YaHei", 10, "bold")).pack(anchor="w", pady=(4, 0))
        self.train_base_var = tk.StringVar(value="YOLO11n（默认）")
        self.base_combo = ttk.Combobox(left, textvariable=self.train_base_var, state="readonly", width=42,
                                       values=["YOLO11n（默认）", "YOLO26n", "YOLO11n + YOLO26n（两个都训）"])
        self.base_combo.pack(anchor="w", pady=(2, 1))
        self.base_combo.bind("<<ComboboxSelected>>", lambda e: self._apply_train_base())
        self.base_note = tk.Label(left, text="", fg="#607D8B", font=("Microsoft YaHei", 8), justify="left")
        self.base_note.pack(anchor="w", pady=(0, 6))

        tk.Label(left, text="训练范围（地图在标注器里标）",
                 font=("Microsoft YaHei", 10, "bold")).pack(anchor="w")
        self.scope_var = tk.StringVar(value="全部标注帧")
        ttk.Combobox(left, textvariable=self.scope_var, state="readonly", width=42,
                     values=["全部标注帧", "手动选择帧"]).pack(anchor="w", pady=2)
        self.btn_pick = tk.Button(left, text="打开缩略图选帧…", command=self._pick_frames,
                                  state="disabled", font=("Microsoft YaHei", 10))
        self.btn_pick.pack(anchor="w", pady=2)
        self.pick_label = tk.Label(left, text="未选择", fg="#546E7A", font=("Microsoft YaHei", 9))
        self.pick_label.pack(anchor="w")
        tk.Label(left, text="精进训练会用全部已标注帧（旧+新一起训，\n避免忘掉旧知识，推荐）",
                 fg="#2E7D32", font=("Microsoft YaHei", 9), justify="left").pack(anchor="w", pady=4)
        self.scope_var.trace_add("write", lambda *a: self.btn_pick.config(
            state="normal" if self.scope_var.get() == "手动选择帧" else "disabled"))

        tk.Label(left, text="检测模型轮数（精进 30~50，首次 100~120）",
                 font=("Microsoft YaHei", 10)).pack(anchor="w", pady=(8, 0))
        self.epochs_var = tk.IntVar(value=40)
        ttk.Spinbox(left, from_=1, to=300, textvariable=self.epochs_var,
                    width=8).pack(anchor="w", pady=2)
        tk.Label(left, text="内置过拟合自动停（YOLO11/26 都生效）：mAP50-95 连续 8 轮不新高，"
                            "或比峰值回落≥0.003 且 val/box_loss 回升 → 自动停训、保留峰值 best.pt",
                 fg="#2E7D32", font=("Microsoft YaHei", 8), wraplength=330,
                 justify="left").pack(anchor="w", pady=(0, 4))

        self.auto_rebuild = tk.BooleanVar(value=True)
        tk.Checkbutton(left, text="开始前自动重建训练集（按上面范围）",
                       variable=self.auto_rebuild, font=("Microsoft YaHei", 10)).pack(anchor="w", pady=3)
        self.train_cls = tk.BooleanVar(value=True)
        self.cls_check = tk.Checkbutton(left, text="同时训练地图分类模型",
                                        variable=self.train_cls, font=("Microsoft YaHei", 10))
        self.cls_check.pack(anchor="w", pady=3)
        tk.Label(left, text="地图模型轮数", font=("Microsoft YaHei", 10)).pack(anchor="w")
        self.cls_epochs_var = tk.IntVar(value=40)
        ttk.Spinbox(left, from_=1, to=200, textvariable=self.cls_epochs_var,
                    width=8).pack(anchor="w", pady=2)
        self.cls_note = tk.Label(left, text="", fg="#C62828", font=("Microsoft YaHei", 9))
        self.cls_note.pack(anchor="w")

        self.btn_start = tk.Button(left, text="▶ 开始训练", command=self.start_train,
                                   bg="#2E7D32", fg="white", font=("Microsoft YaHei", 12, "bold"),
                                   width=16)
        self.btn_start.pack(anchor="w", pady=8)
        self.btn_stop = tk.Button(left, text="■ 停止", command=self.stop_train,
                                  bg="#C62828", fg="white", state="disabled",
                                  font=("Microsoft YaHei", 10), width=16)
        self.btn_stop.pack(anchor="w", pady=4)
        tk.Button(left, text="刷新版本列表", command=self._refresh_versions,
                  font=("Microsoft YaHei", 9)).pack(anchor="w", pady=6)

        self.progress = ttk.Progressbar(right, maximum=100)
        self.progress.pack(fill=tk.X)
        self.prog_label = tk.Label(right, text="等待开始…", fg="#37474F",
                                   font=("Microsoft YaHei", 10))
        self.prog_label.pack(anchor="w", pady=2)
        box = tk.Frame(right)
        box.pack(fill=tk.BOTH, expand=True)
        self.log_text = tk.Text(box, wrap="word", state="disabled", font=("Consolas", 9))
        sb = ttk.Scrollbar(box, command=self.log_text.yview)
        self.log_text.config(yscrollcommand=sb.set)
        sb.pack(side=tk.RIGHT, fill=tk.Y)
        self.log_text.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)

    def _refresh_versions(self):
        self.detect_vers = detect_versions()
        self.ver_combo["values"] = [n for n, _ in self.detect_vers]
        if self.detect_vers:
            self.ver_combo.current(1 if len(self.detect_vers) > 1 else 0)
        n_map = len([v for v in load_maps(self.dataset).get("frames", {}).values() if v])
        self.cls_note.config(
            text=f"已标注地图 {n_map} 张（≥10 张才建议训练地图模型）")
        if hasattr(self, "test_list"):
            self.test_list.delete(0, tk.END)
            for n, _ in self.detect_vers:
                self.test_list.insert(tk.END, n)
            if self.detect_vers:
                self.test_list.selection_set(1 if len(self.detect_vers) > 1 else 0)
        if hasattr(self, "cls_test_list"):
            self.cls_test_list.delete(0, tk.END)
            for n, _ in cls_versions():
                self.cls_test_list.insert(tk.END, n)
            if self.cls_test_list.size():
                self.cls_test_list.selection_set(0)
        # 2026-12-18：考卷预标模型下拉（含 YOLO26 版本）跟着列表刷新
        if hasattr(self, "exam_model_combo"):
            try:
                cur = self.exam_model_var.get()
                vals = ["自动（最新最佳）"] + [n for n, _ in track_versions()]
                self.exam_model_combo["values"] = vals
                if cur not in vals:
                    self.exam_model_var.set("自动（最新最佳）")
            except Exception:
                pass
        try:
            self._apply_train_base()
        except Exception:
            pass

    def _apply_train_base(self):
        """底座变化时：11 轮的『起始版本』只列 11 模型（防把 26 权重当 11 起点）；
        26 轮起点自动（上次 26 best / yolo26n.pt），并在下面一行写明"""
        base = self.train_base_var.get() if hasattr(self, "train_base_var") else "YOLO11n（默认）"
        do11 = not base.startswith("YOLO26n")
        allv = list(getattr(self, "detect_vers", []))
        if do11:
            items = [(n, w) for n, w in allv
                     if ("YOLO26" not in n) and ("yolo26n" not in n.lower())]
            self._ver_items = items
            self.ver_combo["values"] = [n for n, _ in items]
            self.ver_combo.config(state="readonly")
            cur = self.ver_combo.current()
            if cur < 0 or cur >= len(items):
                self.ver_combo.current(1 if len(items) > 1 else 0)
        else:
            # 2026-12-18 用户"我说起始"：底座=YOLO26n 时，起始版本下拉应列 26 系的起始权重
            #   （全新训练 COCO yolo26n / 以后训练出的 YOLO26 best），26 轮按所选起点训
            items = [(n, w) for n, w in allv if ("YOLO26" in n) or ("yolo26n" in Path(w).name.lower())]
            self._ver_items = items
            self.ver_combo["values"] = [n for n, _ in items]
            self.ver_combo.config(state="readonly")
            idx = 0
            if items and not any("YOLO26" in n for n, _ in items):
                # 还没有 26 best → 选 COCO 预训练 yolo26n 那项
                for i, (n, w) in enumerate(items):
                    if "yolo26n" in Path(w).name.lower():
                        idx = i; break
            if items:
                self.ver_combo.current(idx)
        if base.strip() == "YOLO26n":
            self.base_note.config(text="26 轮起点：按上面『起始版本』选（COCO 预训练 yolo26n 或已有 26 best）\n"
                                       "26 输出：ds_*/runs/sky_yolo26/weights/best.pt")
        elif "26" in base:
            w26 = latest_arch_weight("sky_yolo26")
            src = str(w26) if w26 else str(ML_DIR / "weights" / "yolo26n.pt") + "（COCO 预训练）"
            self.base_note.config(text=f"26 轮起点（自动）：{src}\n26 输出：ds_*/runs/sky_yolo26/weights/best.pt")
        else:
            self.base_note.config(text="")

    def _pick_frames(self):
        files = sorted(list((DATASET / "images").glob("*.jpg")))
        maps = load_maps(DATASET)
        FramePicker(self, files, maps, title="选择训练帧（缩略图多选）",
                    callback=self._on_picked)

    def _on_picked(self, idx):
        files = sorted(list((DATASET / "images").glob("*.jpg")))
        stems = [files[i].stem for i in idx]
        self.stems_file.write_text("\n".join(stems), encoding="utf-8")
        self.pick_label.config(text=f"已选 {len(stems)} 帧（已写入训练范围）")

    def log(self, msg):
        self.log_text.config(state="normal")
        self.log_text.insert(tk.END, msg + "\n")
        self.log_text.see(tk.END)
        self.log_text.config(state="disabled")

    def _feed_train_output(self, line, tag="检测"):
        """解析训练子进程输出：\r 进度按段拆开，进度行只更新进度条，其余才进日志。"""
        for part in line.split("\r"):
            part = ANSI_RE.sub("", part).rstrip("\n").strip()
            if not part:
                continue
            m = EPOCH_RE.search(part)
            if m:
                self._post(self._set_prog, int(m.group(1)), int(m.group(2)), tag)
                continue
            self._post(self.log, part)

    def _run_train_proc(self, cmd, tag, log_path):
        """子进程输出写入日志文件（避免 Windows 管道 4KB 死锁），界面轮询读文件。"""
        log_path = Path(log_path)
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with open(log_path, "w", encoding="utf-8", errors="replace") as f:
            proc = subprocess.Popen(
                cmd, cwd=str(ML_DIR), stdout=f, stderr=subprocess.STDOUT,
                creationflags=subprocess.CREATE_NO_WINDOW)
        self.train_proc = proc
        last = 0
        while True:
            if self.stop_flag and proc.poll() is None:
                proc.terminate()
            with open(log_path, "r", encoding="utf-8", errors="replace") as rf:
                rf.seek(last)
                chunk = rf.read()
                last = rf.tell()
            if chunk:
                self._feed_train_output(chunk, tag=tag)
            if proc.poll() is not None:
                break
            time.sleep(0.2)
        # 收尾：读走剩余输出
        with open(log_path, "r", encoding="utf-8", errors="replace") as rf:
            rf.seek(last)
            chunk = rf.read()
        if chunk:
            self._feed_train_output(chunk, tag=tag)
        return proc

    def _set_prog(self, cur, tot, tag="检测"):
        pct = min(100.0, cur / max(1, tot) * 100)
        self.progress["value"] = pct
        self.prog_label.config(text=f"{tag}：第 {cur} / {tot} 轮（{pct:.0f}%）")

    def start_train(self):
        if self.train_proc and self.train_proc.poll() is None:
            messagebox.showinfo("提示", "已有训练在运行")
            return
        base_choice_top = self.train_base_var.get() if hasattr(self, "train_base_var") else "YOLO11n（默认）"
        do11_top = not base_choice_top.startswith("YOLO26n")
        vers_items = getattr(self, "_ver_items", None)
        if vers_items is None:
            vers_items = self.detect_vers
        weight = ""
        if do11_top or base_choice_top.strip() == "YOLO26n":
            i = self.ver_combo.current()
            if not (0 <= i < len(vers_items)):
                messagebox.showwarning("提示", "请选择起始版本")
                return
            weight = vers_items[i][1]
        epochs = self.epochs_var.get()
        scope = self.scope_var.get()
        self.btn_start.config(state="disabled")
        self.btn_stop.config(state="normal")
        self.progress["value"] = 0
        self.stop_flag = False

        def worker():
            try:
                if self.auto_rebuild.get():
                    self._post(self.log, "[1/3] 重建训练集（按所选范围，分层扩卷 val）…")
                    cmd = [PY, str(ML_DIR / "rebuild_train.py"),
                           "--grow-val", "--val-min-per-class", "20", "--grow-val-max", "100"]
                    if scope == "手动选择帧":
                        cmd += ["--stems", str(self.stems_file)]
                    r = subprocess.run(cmd, cwd=str(ML_DIR), capture_output=True,
                                       text=True, encoding="utf-8", errors="replace",
                                       creationflags=subprocess.CREATE_NO_WINDOW)
                    self._post(self.log, (r.stdout or "")[-800:])
                    if r.returncode != 0:
                        self._post(self.log, (r.stderr or "")[-800:])
                        return

                self._post(self.log, "[2/3] 检测模型训练…")
                # v8.19g271：使用 rebuild 刚生成的数据集目录（_current_ds.txt），
                # 而不是固定 train_root —— 保证"全库 N 张都参与训练"且 val 里有新图。
                cur_ds = self.train_root / "_current_ds.txt"
                data_dir = cur_ds.read_text(encoding="utf-8").strip() if cur_ds.exists() else str(self.train_root)
                n_tr = len(list((Path(data_dir) / "train" / "images").iterdir()))
                n_va = len(list((Path(data_dir) / "val" / "images").iterdir()))
                self._post(self.log, f"[数据集] {data_dir} ｜train {n_tr} + val {n_va} = {n_tr + n_va} 张（全库应=3690，少一张都会在这里暴露）")
                # 2026-12-18：底座选择——YOLO11n（默认）/ YOLO26n / 两个都训
                base_choice = base_choice_top
                do11 = do11_top
                do26 = "26" in base_choice
                if do11:
                    cmd = [PY, "-u", str(ML_DIR / "train_yolo.py"), "--data", data_dir,
                           "--epochs", str(epochs), "--weights", weight, "--name", "sky_yolo",
                           # Windows 低内存安全模式：页面文件不足时 8 worker + batch16 会爆内存。
                           "--batch", "4", "--workers", "2", "--plots", "0", "--cache", "0"]
                    proc = self._run_train_proc(
                        cmd, "检测", TRAIN_ROOT / "runs" / "sky_yolo" / "panel_train.log")
                    m = read_last_metrics(Path(data_dir) / "runs" / "sky_yolo" / "results.csv") or read_last_metrics(RUNS / "results.csv")
                    if m:
                        self._post(self.log,
                                   f"[检测模型] epoch={m['epoch']} mAP50={m['mAP50']:.3f} "
                                   f"mAP50-95={m['mAP50-95']:.3f}")
                if do26:
                    if base_choice.strip() == "YOLO26n" and weight:
                        w26 = Path(weight)          # 26-only：用「起始版本」下拉选的 26 起点
                    else:
                        w26 = latest_arch_weight("sky_yolo26")
                    self._post(self.log, f"[YOLO26] 检测训练（起点：{w26 if w26 else 'yolo26n.pt（COCO 预训练）'}）…")
                    cmd26 = [PY, "-u", str(ML_DIR / "train_yolo.py"), "--data", data_dir,
                             "--epochs", str(epochs), "--name", "sky_yolo26", "--ver", "26",
                             "--batch", "4", "--workers", "2", "--plots", "0", "--cache", "0",
                             "--no-deploy"]      # 不覆盖 pc/sky_yolo.pt（现行 11 模型）
                    if w26 is not None:
                        cmd26 += ["--weights", str(w26)]
                    proc26 = self._run_train_proc(
                        cmd26, "检测26", TRAIN_ROOT / "runs" / "sky_yolo26" / "panel_train.log")
                    m26 = read_last_metrics(Path(data_dir) / "runs" / "sky_yolo26" / "results.csv")
                    if m26:
                        self._post(self.log,
                                   f"[YOLO26 检测模型] epoch={m26['epoch']} mAP50={m26['mAP50']:.3f} "
                                   f"mAP50-95={m26['mAP50-95']:.3f}  → ds/.../runs/sky_yolo26/weights/best.pt")
                self._post(self._refresh_versions)
                if self.train_cls.get() and load_maps(self.dataset).get("frames"):
                    self._post(self.log, "[3/3] 地图分类模型训练…")
                    cls_cmd = [PY, "-u", str(ML_DIR / "train_cls.py"), "--data", str(data_dir),
                               "--source", str(self.dataset), "--epochs",
                               str(self.cls_epochs_var.get()), "--name", "sky_cls",
                               "--batch", "4", "--workers", "2", "--plots", "0"]
                    if (CLS_RUNS / "weights" / "best.pt").exists():
                        cls_cmd += ["--weights", str(CLS_RUNS / "weights" / "best.pt")]
                    proc2 = self._run_train_proc(
                        cls_cmd, "地图模型", TRAIN_ROOT / "runs" / "sky_cls" / "panel_train.log")
                    self._post(self.log, "[完成] 地图分类模型训练结束")
                else:
                    self._post(self.log, "[跳过] 未勾选或地图标注不足，跳过地图模型")
            except Exception as e:
                self._post(self.log, f"[错误] {e}\n{traceback.format_exc()}")
            finally:
                self._post(self._train_done)

        threading.Thread(target=worker, daemon=True).start()

    def _train_done(self):
        self.btn_start.config(state="normal")
        self.btn_stop.config(state="disabled")
        self.train_proc = None
        self.prog_label.config(text="训练结束")
        self._refresh_versions()

    def stop_train(self):
        self.stop_flag = True
        self.log("[停止] 正在终止…")

    # ------------------------------------------------------------ 测验对比
    def _build_test(self):
        f = self.tab_test
        top = tk.Frame(f, padx=12, pady=8)
        top.pack(fill=tk.X)

        tk.Label(top, text="对比模型（选 2~4 个，Ctrl/Shift 多选）",
                 font=("Microsoft YaHei", 10, "bold")).grid(row=0, column=0, sticky="nw")
        self.test_list = tk.Listbox(top, selectmode=tk.EXTENDED, height=7,
                                    font=("Microsoft YaHei", 9), width=46)
        sb = ttk.Scrollbar(top, command=self.test_list.yview)
        self.test_list.config(yscrollcommand=sb.set)
        self.test_list.grid(row=1, column=0, rowspan=3, sticky="nsw")
        sb.grid(row=1, column=1, rowspan=3, sticky="nsw")

        opts = tk.Frame(top)
        opts.grid(row=0, column=2, rowspan=4, sticky="n", padx=14)
        tk.Label(opts, text="测试范围", font=("Microsoft YaHei", 10)).pack(anchor="w")
        self.scope_var2 = tk.StringVar(value="验证集（出 mAP）")
        ttk.Combobox(opts, textvariable=self.scope_var2, state="readonly", width=26,
                     values=["验证集（出 mAP）", "指定文件夹（有标签出 mAP）", "考卷（有标注出 mAP）"]).pack(pady=2)
        tk.Label(opts, text="置信度", font=("Microsoft YaHei", 10)).pack(anchor="w", pady=(6, 0))
        self.conf_var = tk.DoubleVar(value=0.25)
        ttk.Spinbox(opts, from_=0.05, to=0.95, increment=0.05,
                    textvariable=self.conf_var, width=8).pack(pady=2)
        tk.Label(opts, text="位置先验 k（0=不用）", font=("Microsoft YaHei", 10)).pack(anchor="w", pady=(6, 0))
        self.k_var = tk.DoubleVar(value=3.0)
        ttk.Spinbox(opts, from_=0.0, to=6.0, increment=0.5,
                    textvariable=self.k_var, width=8).pack(pady=2)
        tk.Label(opts, text="同图对比张数", font=("Microsoft YaHei", 10)).pack(anchor="w", pady=(6, 0))
        self.sample_n = tk.IntVar(value=3)
        ttk.Spinbox(opts, from_=1, to=5, textvariable=self.sample_n, width=8).pack(pady=2)
        self.btn_test = tk.Button(opts, text="▶ 开始对比测验", command=self.start_test,
                                  bg="#1565C0", fg="white", font=("Microsoft YaHei", 11, "bold"))
        self.btn_test.pack(pady=10)

        tk.Label(top, text="地图分类模型（可选）",
                 font=("Microsoft YaHei", 10, "bold")).grid(row=0, column=3, sticky="nw", padx=8)
        self.cls_test_list = tk.Listbox(top, selectmode=tk.EXTENDED, height=7,
                                        font=("Microsoft YaHei", 9), width=36)
        self.cls_test_list.grid(row=1, column=3, rowspan=2, sticky="nsw", padx=8)
        self.btn_cls_test = tk.Button(top, text="测试地图识别", command=self.test_cls,
                                      font=("Microsoft YaHei", 10))
        self.btn_cls_test.grid(row=3, column=3, sticky="w", padx=8)

        self._build_exam(f)

        mid = tk.Frame(f, padx=12)
        mid.pack(fill=tk.X)
        self.test_prog = tk.Label(mid, text="", fg="#37474F", font=("Microsoft YaHei", 10))
        self.test_prog.pack(anchor="w")
        self.test_bar = ttk.Progressbar(mid, maximum=100)
        self.test_bar.pack(fill=tk.X, pady=4)

        # 图区：柱状图 + 同图对比，横向滚动
        img_box = tk.Frame(f, height=250)
        img_box.pack(fill=tk.X)
        img_box.pack_propagate(False)
        self.img_canvas = tk.Canvas(img_box, bg="#FFFFFF", highlightthickness=0)
        hsb = ttk.Scrollbar(img_box, orient="horizontal", command=self.img_canvas.xview)
        self.img_canvas.configure(xscrollcommand=hsb.set)
        hsb.pack(side=tk.BOTTOM, fill=tk.X)
        self.img_canvas.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        self.img_inner = tk.Frame(self.img_canvas, bg="#FFFFFF")
        self.img_canvas.create_window((0, 0), window=self.img_inner, anchor="nw")
        self.img_inner.bind("<Configure>",
                            lambda e: self.img_canvas.configure(scrollregion=self.img_canvas.bbox("all")))
        self._img_refs = []

        out = tk.Frame(f, padx=12, pady=4)
        out.pack(fill=tk.BOTH, expand=True)
        self.test_text = tk.Text(out, wrap="word", state="disabled",
                                 font=("Microsoft YaHei", 10))
        sb2 = ttk.Scrollbar(out, command=self.test_text.yview)
        self.test_text.config(yscrollcommand=sb2.set)
        sb2.pack(side=tk.RIGHT, fill=tk.Y)
        self.test_text.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)

    # ------------------------------------------------------------ 考卷（不参与训练，只用来打分）
    def _build_exam(self, f):
        box = tk.LabelFrame(f, text=" 考卷（只用来打分，不参与训练） ", padx=10, pady=5,
                            font=("Microsoft YaHei", 10, "bold"))
        box.pack(fill=tk.X, padx=12, pady=(4, 0))
        self.exam_lbl = tk.Label(box, text="", anchor="w", justify="left",
                                 font=("Microsoft YaHei", 10), fg="#1A2540")
        self.exam_lbl.pack(fill=tk.X)
        bar = tk.Frame(box)
        bar.pack(fill=tk.X, pady=(4, 0))
        tk.Button(bar, text="📂 导入考卷…", command=self._exam_import,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=(0, 5))
        tk.Button(bar, text="📝 人工标注考卷", command=self._exam_annotate,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=(0, 5))
        tk.Button(bar, text="🤖 YOLO 预标（未标注）→ 打开标注器审核", command=self._exam_autolabel,
                  font=("Microsoft YaHei", 9), bg="#6A1B9A", fg="white").pack(side=tk.LEFT, padx=(0, 5))
        tk.Button(bar, text="🔄 刷新", command=self._exam_refresh,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=(0, 5))
        tk.Button(bar, text="📁 换考卷目录…", command=self._exam_chdir,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=(0, 5))
        tk.Label(bar, text="打完分：测试范围选『考卷（有标注出 mAP）』；答案可用 YOLO 预标后再人工改",
                 fg="#607D8B", font=("Microsoft YaHei", 8)).pack(side=tk.LEFT, padx=4)
        row2 = tk.Frame(box)
        row2.pack(fill=tk.X, pady=(3, 0))
        tk.Label(row2, text="预标模型：", font=("Microsoft YaHei", 9)).pack(side=tk.LEFT)
        self.exam_model_var = tk.StringVar(value="自动（最新最佳）")
        vals = ["自动（最新最佳）"] + [n for n, _ in track_versions()]
        self.exam_model_combo = ttk.Combobox(row2, textvariable=self.exam_model_var,
                                             state="readonly", width=56, values=vals)
        self.exam_model_combo.pack(side=tk.LEFT)
        tk.Label(row2, text="（YOLO11 / YOLO26 都能选；测验对比列表里也同步可选 26）",
                 fg="#607D8B", font=("Microsoft YaHei", 8)).pack(side=tk.LEFT, padx=6)
        self._exam_refresh()

    def _exam_refresh(self):
        d = exam_dir()
        n, lab, un = exam_stats()
        txt = f"考卷目录：{d}   ｜   共 {n} 张   已标注 {lab} 张   未标注 {un} 张"
        try:
            self.exam_lbl.config(text=txt)
        except Exception:
            pass
        return n, lab, un

    def _exam_chdir(self):
        folder = filedialog.askdirectory(title="选择考卷目录（会在里面建 images/ 和 labels/）")
        if not folder:
            return
        p = Path(folder)
        (p / "images").mkdir(parents=True, exist_ok=True)
        (p / "labels").mkdir(parents=True, exist_ok=True)
        set_exam_dir(p)
        n, lab, un = self._exam_refresh()
        self.tlog(f"[考卷] 已切换考卷目录 → {p}（{n} 张，已标 {lab}）")

    def _exam_import(self):
        src = filedialog.askdirectory(title="选择要导入的考卷文件夹（散图 或 含 images/ 子目录的目录）")
        if not src:
            return
        src = Path(src)
        d = exam_dir()
        img_d = d / "images"; lab_d = d / "labels"
        img_d.mkdir(parents=True, exist_ok=True); lab_d.mkdir(parents=True, exist_ok=True)
        cand = src / "images" if (src / "images").is_dir() else src
        files = sorted(x for x in cand.iterdir() if x.is_file() and x.suffix.lower() in EXAM_EXTS)
        if not files:
            messagebox.showwarning("提示", f"「{src}」里没找到 jpg/png 图片")
            return
        added = skipped = lab_added = 0
        for p in files:
            dst = img_d / p.name
            if dst.exists():
                skipped += 1
            else:
                try:
                    shutil.copy2(p, dst); added += 1
                except Exception as e:
                    self.tlog(f"[导入考卷] 复制失败 {p.name}: {e}")
            # 顺带带入已经有的人工标签（不覆盖已经有的）
            tsrc = None
            for cl in (src / "labels" / (p.stem + ".txt"),
                       cand / "labels" / (p.stem + ".txt"),
                       cand / (p.stem + ".txt")):
                if cl.exists():
                    tsrc = cl; break
            if tsrc is not None:
                tdst = lab_d / (p.stem + ".txt")
                if not tdst.exists():
                    try:
                        shutil.copy2(tsrc, tdst); lab_added += 1
                    except Exception:
                        pass
        n, lab, un = self._exam_refresh()
        msg = (f"[导入考卷] 从 {src} 导入：新增 {added} 张（已存在跳过 {skipped} 张）"
               + (f"，带入标签 {lab_added} 张" if lab_added else "")
               + f" → 考卷共 {n} 张（已标 {lab} / 未标 {un}）")
        self.tlog(msg)
        _msg = f"新增 {added} 张（已存在跳过 {skipped} 张）"
        if lab_added:
            _msg += f" | 带入已有标签 {lab_added} 张"
        _msg += f" | 考卷现在共 {n} 张（已标注 {lab} / 未标注 {un}）"
        messagebox.showinfo("导入完成", _msg)

    def _exam_annotate(self):
        d = exam_dir()
        (d / "images").mkdir(parents=True, exist_ok=True)
        (d / "labels").mkdir(parents=True, exist_ok=True)
        try:
            subprocess.Popen([sys.executable, str(PC_DIR / "label_gui.py"), "--data", str(d)],
                             cwd=str(PC_DIR), creationflags=subprocess.CREATE_NO_WINDOW)
            self.tlog(f"[人工标注考卷] 已打开标注器：{d}（标完保存，回来点「刷新」看已标注张数）")
        except Exception as e:
            self.tlog(f"[人工标注考卷] 打开标注器失败：{e}")

    def _exam_autolabel(self):
        """用「对比模型」列表里选中的一个模型给未标注的考卷先标一遍（生成 labels/<stem>.txt，之后可人工改）"""
        sel_names = [self.test_list.get(i) for i in self.test_list.curselection()]
        versions = detect_versions()
        if not versions:
            messagebox.showwarning("提示", "没有找到可用的 YOLO 模型（先训练或检查 skyai_train）")
            return
        pick = None
        wanted = self.exam_model_var.get() if hasattr(self, "exam_model_var") else "自动（最新最佳）"
        if wanted and not wanted.startswith("自动"):
            for n, w in versions:
                if n == wanted:
                    pick = (n, w); break
            if pick is None:
                self.tlog(f"[YOLO 预标] 下拉选的「{wanted}」已不存在 → 改用自动最新")
        if pick is None:
            for n, w in versions:
                if n in sel_names:
                    pick = (n, w); break
        if pick is None:
            # 2026-12-18 用户：不用先选模型——没选就自动用列表第一个（最新最佳）
            pick = versions[0]
            self.tlog(f"[YOLO 预标] 没选模型 → 自动用最新：{pick[0]}")
        else:
            self.tlog(f"[YOLO 预标] 使用模型：{pick[0]}")
        if Path(pick[1]).name.startswith("yolo"):
            messagebox.showwarning("提示", "选的是 COCO 预训练权重（yolo11n.pt，80 类），不能用于考卷预标；请选训练好的 best.pt（11/26 都可以）")
            return
        n, lab, un = exam_stats()
        if un == 0:
            messagebox.showinfo("YOLO 预标", "考卷没有未标注的图（都已存在 label 文件）；如需重标请先在标注器删对应 txt")
            return
        conf = self.conf_var.get()
        self.btn_test.config(state="disabled")

        def worker():
            try:
                from ultralytics import YOLO
                import cv2, numpy as np
                model = YOLO(pick[1])
                d = exam_dir()
                lab_d = d / "labels"; lab_d.mkdir(parents=True, exist_ok=True)
                todo = [p for p in exam_images(d) if not (lab_d / (p.stem + ".txt")).exists()]
                done = nbox = empty = 0
                for k, p in enumerate(todo):
                    buf = np.fromfile(str(p), dtype=np.uint8)
                    bgr = cv2.imdecode(buf, cv2.IMREAD_COLOR) if buf.size else None
                    if bgr is None:
                        continue
                    r = model.predict(bgr, conf=conf, iou=0.45, imgsz=640, verbose=False)[0]
                    lines = []
                    if r.boxes is not None and len(r.boxes) > 0:
                        cls = r.boxes.cls.cpu().numpy().astype(int)
                        xywhn = r.boxes.xywhn.cpu().numpy()
                        for c, bb in zip(cls, xywhn):
                            cx, cy, w_, h_ = map(float, bb)
                            lines.append(f"{int(c)} {cx:.6f} {cy:.6f} {w_:.6f} {h_:.6f}")
                    (lab_d / (p.stem + ".txt")).write_text("\n".join(lines), encoding="utf-8")
                    done += 1; nbox += len(lines)
                    if not lines: empty += 1
                    if (k + 1) % 10 == 0:
                        kk = k + 1
                        self._post(lambda s=f"YOLO 预标 {kk}/{len(todo)}…": self.test_prog.config(text=s))
                self._post(self._exam_refresh)
                self._post(lambda: self.btn_test.config(state="normal"))
                self._post(self.tlog, f"[YOLO 预标] 用模型「{short_name(pick[0])[:24]}」conf={conf:.2f}："
                                      f"预标 {done} 张 / 新增 {nbox} 框（其中 {empty} 张空框）"
                                      f"（已有标注 {lab} 张没动）→ 马上打开标注器界面（预标框已载入：逐张审核/改框/删框，按 s 保存）")
                # 2026-12-18 用户：预标完直接把标注界面打开（不然没有界面可审核/打标/保存）
                if done > 0:
                    self._post(self._exam_annotate)
            except Exception as e:
                self._post(lambda: self.btn_test.config(state="normal"))
                self._post(self.tlog, f"[YOLO 预标] 失败：{e}")
                self._post(self.tlog, traceback.format_exc())

        threading.Thread(target=worker, daemon=True).start()

    def tlog(self, msg):
        self.test_text.config(state="normal")
        self.test_text.insert(tk.END, msg + "\n")
        self.test_text.see(tk.END)
        self.test_text.config(state="disabled")

    def show_images(self, items):
        """items: [(标题, 图片路径)] 显示在横向滚动区。"""
        from PIL import Image, ImageTk
        for w in self.img_inner.winfo_children():
            w.destroy()
        self._img_refs = []
        for title, path in items:
            if not path:
                continue
            if not Path(path).exists():
                continue
            img = Image.open(path)
            img.thumbnail((560, 320))
            ph = ImageTk.PhotoImage(img)
            self._img_refs.append(ph)
            fr = tk.Frame(self.img_inner, bg="#FFFFFF", bd=1, relief=tk.GROOVE)
            fr.pack(side=tk.LEFT, padx=6, pady=4)
            tk.Label(fr, text=title, bg="#FFFFFF", fg="#37474F",
                     font=("Microsoft YaHei", 9, "bold")).pack()
            tk.Label(fr, image=ph, bg="#FFFFFF").pack()

    def start_test(self):
        # 先刷新版本列表（按当前选中项的名字保留勾选），防止训练后索引错位/卡老版本
        old_sel = [self.test_list.get(i) for i in self.test_list.curselection()]
        versions = detect_versions()
        self.test_list.delete(0, tk.END)
        for n, _ in versions:
            self.test_list.insert(tk.END, n)
        for i, (n, _) in enumerate(versions):
            if n in old_sel:
                self.test_list.selection_set(i)
        sel = self.test_list.curselection()
        if len(sel) < 2:
            messagebox.showwarning("提示", "请至少选择 2 个模型对比")
            return
        models = [versions[i] for i in sel if 0 <= i < len(versions)]
        if len(models) > 4:
            models = models[:4]
            self.tlog("（最多同时对比 4 个模型，已自动保留前 4 个）")
        conf = self.conf_var.get()
        k = self.k_var.get()
        n_sample = self.sample_n.get()
        scope = self.scope_var2.get()
        self.folder = ""
        exam_mode = scope.startswith("考卷")
        if exam_mode:
            en, elab, eun = exam_stats()
            if en == 0:
                messagebox.showwarning("提示", "考卷还是空的：先点「导入考卷…」导入图片")
                return
            if elab == 0:
                messagebox.showwarning("提示", "考卷还没有任何标注（0 张已标注）→ 先点「YOLO 预标」或「人工标注考卷」")
                return
            self.folder = str(exam_dir())
        if scope.startswith("指定文件夹"):
            folder = filedialog.askdirectory(title="选择测试图片文件夹")
            if not folder:
                return
            self.folder = folder
        self.btn_test.config(state="disabled")
        self.test_bar["value"] = 0
        self.tlog("=" * 60)
        self.tlog(f"对比测验：conf={conf:.2f}，k={k:.1f}，对比 {len(models)} 个模型，"
                  f"同图对比 {n_sample} 张")

        def worker():
            rows = []
            per_cls_list = []
            samples = {}   # model_name -> [annotated paths]
            sample_imgs = []
            strip_paths = []
            chart1 = None
            chart2 = None
            try:
                from ultralytics import YOLO
                positions = load_ui_positions()
                import cv2
                if scope.startswith("验证集"):
                    sample_imgs = sorted((TRAIN_ROOT / "val" / "images").glob("*.jpg"))[:n_sample]
                elif exam_mode:
                    sample_imgs = exam_images()[:n_sample]
                else:
                    sample_imgs = sorted(Path(self.folder).glob("*.jpg"))[:n_sample]

                out_root = TRAIN_ROOT / "test_out" / "compare"
                out_root.mkdir(parents=True, exist_ok=True)
                for idx, (name, weight) in enumerate(models):
                    self._post(lambda n=name: self.test_prog.config(text=f"正在测验：{n}"))
                    self._post(self.tlog, f"[{idx + 1}/{len(models)}] {name} 评估中…")
                    model = YOLO(weight)
                    is_old = len(model.names) == len(OLD_TO_NEW)
                    if scope.startswith("验证集"):
                        metrics = model.val(data=str(YAML), split="val", imgsz=640,
                                            conf=conf, verbose=False)
                        rows.append([name, float(metrics.box.map50), float(metrics.box.map),
                                     float(metrics.box.p[0]), float(metrics.box.r[0])])
                        pc = {c: float(metrics.box.maps[c]) for c in model.names}
                        if is_old:
                            pc = {OLD_TO_NEW.get(c, c): v for c, v in pc.items()}
                        per_cls_list.append(pc)
                    elif exam_mode:
                        # 考卷：只评「已有标注」的帧（labels/<stem>.txt 存在）；不参与训练
                        ed = exam_dir()
                        imgs = [p for p in exam_images(ed) if (ed / "labels" / (p.stem + ".txt")).exists()]
                        preds_by, confs_by, gts_by = predict_folder(
                            model, imgs, conf, positions, k=k, gt_dir=ed / "labels")
                        pc, mAP = compute_map(preds_by, gts_by, confs_by)
                        rows.append([name, mAP, 0.0, 0.0, 0.0])
                        per_cls_list.append(pc)
                    else:
                        imgs = sorted(Path(self.folder).glob("*.jpg"))
                        preds_by, confs_by, gts_by = predict_folder(
                            model, imgs, conf, positions, k=k)
                        pc, mAP = compute_map(preds_by, gts_by, confs_by)
                        rows.append([name, mAP, 0.0, 0.0, 0.0])
                        per_cls_list.append(pc)

                    # 同图识别：每个模型在同一批图上出框
                    mdir = out_root / f"m{idx}"
                    mdir.mkdir(parents=True, exist_ok=True)
                    paths = []
                    for si, p in enumerate(sample_imgs):
                        import numpy as _np
                        _b = _np.fromfile(str(p), dtype=_np.uint8)
                        bgr = cv2.imdecode(_b, cv2.IMREAD_COLOR) if _b.size else None
                        if bgr is None:
                            continue
                        h, w = bgr.shape[:2]
                        res = model.predict(bgr, imgsz=640, conf=conf, verbose=False)[0]
                        preds = []
                        if res.boxes is not None and len(res.boxes) > 0:
                            xyxy = res.boxes.xyxy.cpu().numpy()
                            cl = res.boxes.cls.cpu().numpy().astype(int)
                            for b, c in zip(xyxy, cl):
                                x1, y1, x2, y2 = map(int, b)
                                preds.append([int(c), x1, y1, x2, y2])
                        if k > 0:
                            preds, _ = apply_ui_prior(preds, w, h, positions, k=k)
                        if is_old:
                            preds = [[OLD_TO_NEW.get(c, c), x1, y1, x2, y2]
                                     for c, x1, y1, x2, y2 in preds]
                        p_out = mdir / f"sample_{si}_{p.stem}.jpg"
                        save_annotated(bgr, preds, str(p_out))
                        paths.append(str(p_out))
                    samples[name] = paths
                    self._post(self.tlog, f"    → {name} 完成（mAP50={rows[-1][1]:.3f}）")
                    self._post(lambda v=(idx + 1) / len(models): self.test_bar.configure(value=v * 100))

                # 拼同图对比条：每个样本一张条，横向放所有模型
                try:
                    for si in range(n_sample):
                        imgs = [samples[m][si] for m, _ in models if len(samples[m]) > si]
                        headers = [short_name(n) for n, _ in models][:len(imgs)]
                        if imgs:
                            sp = out_root / f"同图对比_{si + 1}.jpg"
                            compose_strip(imgs, headers, str(sp))
                            strip_paths.append(str(sp))
                except Exception as e:
                    self._post(self.tlog, f"[提示] 同图对比图生成失败：{e}")

                # 柱状图
                chart1 = out_root / "能力对比_mAP.jpg"
                chart2 = out_root / "能力对比_类别.jpg"
                try:
                    make_bar_chart(rows, chart1)
                except Exception as e:
                    chart1 = None
                    self._post(self.tlog, f"[提示] 柱状图生成失败：{e}")
                try:
                    make_class_chart([n for n, _ in models], per_cls_list, chart2)
                except Exception as e:
                    chart2 = None
                    self._post(self.tlog, f"[提示] 类别图生成失败：{e}")
            except Exception as e:
                try:
                    err = f"[错误] {e}\n{traceback.format_exc()}"
                    (TRAIN_ROOT / "test_out" / "compare" / "error.log").write_text(
                        err, encoding="utf-8")
                    self._post(self.tlog, err)
                except Exception:
                    pass
            self._post(self._render_test, rows, per_cls_list, models,
                       strip_paths, chart1, chart2)

        threading.Thread(target=worker, daemon=True).start()

    def _render_test(self, rows, per_cls_list, models, strip_paths, chart1, chart2):
        self.btn_test.config(state="normal")
        self.test_prog.config(text="完成")
        lines = ["\n" + "=" * 60, "模型对比结果（同一批数据，mAP 越高越好）", "=" * 60,
                 f"{'模型版本（含诞生时间）':<30}{'mAP50':>8}{'mAP50-95':>10}"]
        rows.sort(key=lambda r: -r[1])
        for name, m50, m95, _p, _r in rows:
            lines.append(f"{short_name(name)[:30]:<30}{m50:>8.3f}{m95:>10.3f}")
        if rows:
            best = rows[0][0]
            lines.append(f"\n👉 综合最强：{best}")
        if per_cls_list:
            best_name = rows[0][0] if rows else ""
            best_idx = next((i for i, (n, _) in enumerate(models) if n == best_name), 0)
            ranked = sorted(
                [(c, v) for c, v in per_cls_list[best_idx].items()
                 if 0 <= c < len(CLASSES)],
                key=lambda x: -(x[1] if x[1] == x[1] else -1))
            top = [f"{CLASS_CN.get(CLASSES[c], CLASSES[c])} {v:.2f}"
                   for c, v in ranked[:6] if v == v]
            bot = [f"{CLASS_CN.get(CLASSES[c], CLASSES[c])} {v:.2f}"
                   for c, v in ranked[-5:] if v == v]
            if top:
                lines.append("\n【识别最好】" + "、".join(top))
            if bot:
                lines.append("【偏弱/缺样本】" + "、".join(bot))
        lines.append("\n说明：mAP50 是框得准不准+类别对不对的综合分；偏弱类别多数是标注样本太少。")
        self.tlog("\n".join(lines))
        items = [("整体能力对比", chart1), ("各类别能力对比", chart2)]
        for i, sp in enumerate(strip_paths):
            items.append((f"同图识别对比 {i + 1}（左→右为各模型）", sp))
        self.show_images(items)

    def test_cls(self):
        old_sel = [self.cls_test_list.get(i) for i in self.cls_test_list.curselection()]
        versions = cls_versions()
        self.cls_test_list.delete(0, tk.END)
        for n, _ in versions:
            self.cls_test_list.insert(tk.END, n)
        for i, (n, _) in enumerate(versions):
            if n in old_sel:
                self.cls_test_list.selection_set(i)
        sel = self.cls_test_list.curselection()
        if not sel:
            messagebox.showwarning("提示", "请先选择地图分类模型")
            return
        models = [versions[i] for i in sel if 0 <= i < len(versions)]
        self.btn_cls_test.config(state="disabled")

        def worker():
            try:
                from ultralytics import YOLO
                lines = ["\n" + "=" * 60, "地图分类模型对比（同一验证集，准确率越高越好）", "=" * 60,
                         f"{'模型版本（含诞生时间）':<34}{'准确率':>10}"]
                for name, weight in models:
                    self._post(lambda n=name: self.test_prog.config(text=f"测试地图模型：{n}"))
                    model = YOLO(weight)
                    _cd = latest_cls_dataset()
                    if _cd is None:
                        raise RuntimeError("没有找到地图分类数据集（先跑一次「同时训练地图分类模型」）")
                    m = model.val(data=str(_cd), imgsz=320, verbose=False)
                    acc = float(getattr(m, "top1", 0))
                    lines.append(f"{short_name(name)[:34]:<34}{acc:>10.3f}")
                self._post(self.tlog, "\n".join(lines))
            except Exception as e:
                self._post(self.tlog, f"[错误] {e}\n{traceback.format_exc()}")
            finally:
                self._post(lambda: self.btn_cls_test.config(state="normal"))
                self._post(lambda: self.test_prog.config(text="完成"))

        threading.Thread(target=worker, daemon=True).start()
