"""光遇数据集标注器（图形界面版）。

全中文操作：
  左侧大图，右侧点按钮选类别。
  顶部「常用」区自动统计你标得最多的类目，固定在最高处。
  分组标题可点击展开/收起。
  左键在图上拖拽 = 画新框（当前类别）
  左键点已有框 = 选中（单击不拖）
  拖拽 = 总是画新框（包括从已有框内部开始拖）
  拖框边/Ctrl+拖框内部 = 移动已选框，拖右下角手柄改大小
  右键点框 = 删除
  上一张/下一张自动保存；界面底部有状态提示。
"""

import argparse
import json
import os
import queue
import shutil
import threading
import traceback
from collections import Counter
from pathlib import Path

import cv2
import numpy as np
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from PIL import Image, ImageTk
from detect import CLASSES, OLD_TO_NEW
from frame_picker import FramePicker
from sky_maps import MAPS
from train_panel import detect_versions
from ui_positions import apply_ui_prior, load_ui_positions

CLASS_CN = {
    "bubble": "聊天按钮",
    "input": "聊天输入框",
    "send": "发送键",
    "reveal": "聊天唤出点",
    "chat_text": "聊天文字气泡",
    "joystick": "移动摇杆",
    "jump": "跳跃键",
    "camera": "视角滑动区",
    "emote_bar": "动作栏",
    "light": "点火键",
    "interact": "交互键",
    "hold_interact": "牵手交互键",
    "white_candle": "白蜡数量",
    "season_candle": "季蜡数量",
    "wing_count": "光翼数量",
    "settings": "设置按钮",
    "candle": "烛火",
    "spirit": "先祖",
    "dragon": "冥龙",
    "winged_light": "光翼",
    "bench_stone": "石头椅子",
    "bench_wood": "木椅子",
    "bench_other": "其他椅子",
    "player_lit": "已点火玩家",
    "player_dark": "小黑(未点火)",
    "other": "其他",
    "gate_isle": "晨岛大门",
    "gate_prairie": "云野大门",
    "gate_forest": "雨林大门",
    "gate_valley": "霞谷大门",
    "gate_wasteland": "暮土大门",
    "gate_vault": "禁阁大门",
    "gate_eden": "暴风眼大门",
    "gate_aviary": "云巢大门",
    "sit_interact": "坐下交互键",
    "fly_switch": "滑翔/飞行切换键",
    "dark_plant": "黑暗植物（烧花）",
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

CLASS_GROUPS = [
    ("聊天", ["bubble", "input", "send", "reveal", "chat_text"]),
    ("操作", ["joystick", "jump", "camera", "emote_bar", "fly_switch", "gold_wing_btn"]),
    ("交互（通用+细分）", ["light", "interact", "hold_interact", "sit_interact",
                        "piggyback", "hug", "princess_carry"]),
    ("信息栏", ["white_candle", "season_candle", "wing_count", "settings", "friend_tree"]),
    ("世界元素", ["candle", "spirit", "dragon", "winged_light",
                 "dark_plant", "crab", "meditation", "portal", "boat"]),
    ("椅子（细分）", ["bench_stone", "bench_wood", "bench_other"]),
    ("玩家", ["player_lit", "player_dark", "other"]),
    ("遇境大门", ["gate_isle", "gate_prairie", "gate_forest", "gate_valley",
                  "gate_wasteland", "gate_vault", "gate_eden", "gate_aviary"]),
]

COLORS = [
    "#4CAF50", "#2196F3", "#E91E63", "#FF9800", "#00BCD4",
    "#795548", "#F44336", "#9C27B0", "#FFC107",
    "#FF5722", "#3F51B5",
    "#FFD700", "#FFB74D", "#26A69A", "#78909C",
    "#8BC34A", "#A1887F", "#607D8B", "#00E5FF", "#CDDC39",
    "#5C6BC0", "#37474F", "#9E9E9E",
    "#7E57C2", "#29B6F6", "#66BB6A", "#FF7043",
    "#EC407A", "#26C6DA", "#D4E157", "#8D6E63",
    "#5D4037", "#455A64", "#00695C", "#B388FF",
    "#FF8A65", "#4DD0E1", "#AED581", "#F48FB1", "#80CBC4",
    "#DCE775", "#9575CD", "#FFD54F", "#A5D6A7", "#E57373",
    # 2026-12-17 新类（friend_tree / gold_wing_btn）需要第 46 个颜色，否则按钮创建 COLORS[i] 越界
    "#90A4AE", "#FFAB91",
]

COMMON_TOP = 8

# 地图下拉：按大区域分组（暮土一组 / 晨岛一组…），长名字也能看全
def map_gui_items():
    from sky_maps import GROUPS
    out = []
    for realm, names in GROUPS:
        out.append(f"── {realm} ──")
        out.extend(names)
    return out


def imread_any(p):
    """读图统一入口：Windows 下 cv2.imread 不支持非 ASCII 路径（如「QQ图片xxx.jpg」→ 返回 None），
    改用 np.fromfile + cv2.imdecode，中文文件名/路径也能读。读不出返回 None（不抛异常）。"""
    try:
        buf = np.fromfile(str(p), dtype=np.uint8)
        if buf.size == 0:
            return None
        return cv2.imdecode(buf, cv2.IMREAD_COLOR)
    except Exception:
        return None

MAP_GUI_ITEMS = map_gui_items()


def clean_map_name(v):
    return "" if v.startswith("──") else v

HANDLE = 8
MIN_BOX = 6
EDGE_PX = 6          # 判断“点到框边”的容差（画布像素）
DRAG_THRESHOLD = 3   # 超过该像素才算拖拽，否则视为单击

class LabelerApp:
    def __init__(self, root: tk.Tk, data: Path, keep_dark: bool, stems: set | None = None):
        self.root = root
        root.title("光遇数据集标注器")
        root.geometry("1180x760")
        root.minsize(960, 620)

        self.data = data
        self.img_dir = data / "images"
        self.lbl_dir = data / "labels"
        self.img_dir.mkdir(parents=True, exist_ok=True)
        self.lbl_dir.mkdir(parents=True, exist_ok=True)
        self.files = self._collect(keep_dark)
        if stems:
            self.files = [f for f in self.files if f.stem in stems]
            if not self.files:
                messagebox.showerror("错误", "--stems 名单中没有匹配到 images/ 里的图片")
                raise SystemExit(1)
            root.title(f"光遇数据集标注器  [{len(self.files)} 帧]")
        if not self.files:
            messagebox.showerror("错误", "images/ 里没有可用图片")
            raise SystemExit(1)

        self.idx = 0
        self.cur = 0
        self.boxes = []      # [cls, x1, y1, x2, y2] 图片像素坐标
        self.sel = -1
        self.mode = None     # draw / move / resize
        self.drag0 = None
        self._press_inside = -1
        self._press_img = (0, 0)
        self.dirty = False
        self.zoom = 1.0

        self.img_bgr = None
        self.img_pil = None
        self.photo = None
        self.scale = 1.0
        self.offx = 0.0
        self.offy = 0.0
        self.canvas_items = []
        self.handle_items = []

        # 高频类目统计：recent = 最近使用（越新越靠前），usage = 累计次数
        self.usage = Counter()
        self.recent = []
        self._seed_usage()
        self.usage_file = data / "usage.json"
        if self.usage_file.exists():
            try:
                saved = json.loads(self.usage_file.read_text(encoding="utf-8"))
                if isinstance(saved, dict):
                    counts = saved.get("usage", saved)
                    for k, v in counts.items():
                        if k.isdigit():
                            self.usage[int(k)] = int(v)
                    rec = saved.get("recent", [])
                    if isinstance(rec, list):
                        self.recent = [int(x) for x in rec if str(x).lstrip("-").isdigit()]
            except Exception:
                pass

        self.group_frames = {}
        self.group_headers = {}
        self.group_state = {}
        self.common_buttons = []
        self.model = None
        self.maps_data = {"maps": MAPS, "frames": {}}
        self._maps_file = self.data / "maps.json"
        if self._maps_file.exists():
            try:
                self.maps_data = json.loads(self._maps_file.read_text(encoding="utf-8"))
            except Exception:
                pass
        self.train_panel = None
        self._updating_list = False
        self._q = queue.Queue()
        self._poll_q()
        self._build_ui()
        self._load(0)
        self._refresh_common()
        self._refresh_class_btns()
        self._draw()
        self._refresh_frame_list(0)

    # 线程安全：工作线程不直接碰 tkinter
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
        self.root.after(80, self._poll_q)

    # ------------------------------------------------------------ 文件

    def _collect(self, keep_dark: bool) -> list:
        # images/（手标）+ images_aug/（APK 图标自动标注，可打开核对）
        self._lbl_of = {}
        files = []
        for sub, lbl_sub in (("images", "labels"), ("images_aug", "labels_aug")):
            d = self.data / sub
            if not d.exists():
                continue
            # v8.19：同样按修改时间排序（新图在后）
            for p in sorted(list(d.glob("*.jpg")) + list(d.glob("*.png")),
                            key=lambda q: (q.stat().st_mtime, q.name)):
                self._lbl_of[str(p)] = lbl_sub
                files.append(p)
        if keep_dark:
            return files
        # 2026-12-17：启动不再每次全量解码 4149 张（昨天"卡"的根因=冷盘全量 imread）——
        # 结果按 (mtime,size) 缓存到 _collect_cache.json；只有新增/改动的图才重新解码。
        cache_file = Path(__file__).resolve().parent / "_collect_cache.json"
        cache = {}
        try:
            if cache_file.exists():
                cache = json.loads(cache_file.read_text(encoding="utf-8"))
                if not isinstance(cache, dict):
                    cache = {}
        except Exception:
            cache = {}
        kept, skipped = [], []
        dirty_cache = False
        for f in files:
            try:
                st = f.stat()
                key = str(f)
                c = cache.get(key)
                ok = None
                if isinstance(c, list) and len(c) == 3 and c[0] == int(st.st_mtime) and c[1] == st.st_size:
                    ok = bool(c[2])
                if ok is None:
                    img = imread_any(f)
                    ok = (img is not None) and (img.mean() >= 12)
                    cache[key] = [int(st.st_mtime), st.st_size, 1 if ok else 0]
                    dirty_cache = True
                if ok:
                    kept.append(f)
                else:
                    skipped.append(f.name)
            except Exception:
                skipped.append(f.name)
        if dirty_cache:
            try:
                cache_file.write_text(json.dumps(cache, ensure_ascii=False), encoding="utf-8")
            except Exception:
                pass
        if skipped:
            print(f"自动跳过 {len(skipped)} 张黑屏/废帧：{skipped[:3]} ...")
        return kept

    def _seed_usage(self):
        for p in self.lbl_dir.glob("*.txt"):
            try:
                for line in p.read_text(encoding="utf-8").splitlines():
                    parts = line.split()
                    if parts and parts[0].lstrip("-").isdigit():
                        self.usage[int(parts[0])] += 1
            except Exception:
                pass

    def _save_usage(self):
        try:
            self.usage_file.write_text(
                json.dumps({"usage": dict(self.usage), "recent": self.recent},
                           ensure_ascii=False),
                encoding="utf-8",
            )
        except Exception:
            pass

    def _bump(self, cls):
        self.usage[cls] += 1
        if cls in self.recent:
            self.recent.remove(cls)
        self.recent.insert(0, cls)
        del self.recent[12:]

    def _common_list(self):
        """最近使用优先，不足 8 个用默认顺序补齐，保证固定 8 个。"""
        out = [c for c in self.recent if 0 <= c < len(CLASSES)]
        for i in range(len(CLASSES)):
            if len(out) >= COMMON_TOP:
                break
            if i not in out:
                out.append(i)
        return out[:COMMON_TOP]

    def _lbl(self) -> Path:
        sub = self._lbl_of.get(str(self.files[self.idx]), "labels")
        return self.data / sub / (self.files[self.idx].stem + ".txt")

    def _read_boxes(self):
        p = self._lbl()
        if not p.exists():
            return []
        h, w = self.img_bgr.shape[:2]
        out = []
        for line in p.read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) < 5:
                continue
            cls, cx, cy, bw, bh = map(float, parts[:5])
            x1 = (cx - bw / 2) * w
            y1 = (cy - bh / 2) * h
            x2 = (cx + bw / 2) * w
            y2 = (cy + bh / 2) * h
            out.append([int(cls), int(x1), int(y1), int(x2), int(y2)])
        return out

    def _save(self):
        if self.img_bgr is None:
            return
        h, w = self.img_bgr.shape[:2]
        lines = []
        for cls, x1, y1, x2, y2 in self.boxes:
            cx = ((x1 + x2) / 2) / w
            cy = ((y1 + y2) / 2) / h
            bw = abs(x2 - x1) / w
            bh = abs(y2 - y1) / h
            lines.append(f"{cls} {cx:.4f} {cy:.4f} {bw:.4f} {bh:.4f}")
        self._lbl().write_text("\n".join(lines), encoding="utf-8")
        self.dirty = False
        self._save_usage()

    # ------------------------------------------------------------ 界面

    def _btn(self, parent, text, cmd, bg="#4D8BFF"):
        b = tk.Button(parent, text=text, command=cmd, font=("Microsoft YaHei", 10),
                      relief=tk.FLAT, bg=bg, fg="white", padx=10, pady=4,
                      activebackground="#3567D8")
        b.pack(side=tk.LEFT, padx=4, pady=6)
        return b

    def _build_ui(self):
        top = tk.Frame(self.root, bg="#EAF1FB")
        top.pack(side=tk.TOP, fill=tk.X)
        self.btn_prev = self._btn(top, "◀ 上一张", self._prev)
        self.btn_next = self._btn(top, "下一张 ▶", self._next)
        self.btn_save = self._btn(top, "✓ 保存", self._save)
        self.btn_del = self._btn(top, "✕ 删除选中", self._delete_sel)
        self.btn_undo = self._btn(top, "↩ 撤销", self._undo)
        self._btn(top, "📋 复制上一张", self._copy_prev)
        self._btn(top, "✨ 智能标注", self._smart_label, bg="#8B7CFF")
        self._btn(top, "＋ 放大", lambda: self._zoom(1.25))
        self._btn(top, "－ 缩小", lambda: self._zoom(0.8))
        self._btn(top, "适应窗口", lambda: self._zoom(0))
        self.progress = tk.Label(top, text="0/0", bg="#EAF1FB", font=("Microsoft YaHei", 11))
        self.progress.pack(side=tk.RIGHT, padx=12)

        # ---- 工具行：导入 / 跳转 / 地图 / 批量智能标注 / 训练 ----
        tools = tk.Frame(self.root, bg="#EAF1FB")
        tools.pack(side=tk.TOP, fill=tk.X)
        self._btn(tools, "＋ 导入图片", self._import_images, bg="#2E7D32")
        tk.Label(tools, text="跳转帧:", bg="#EAF1FB", font=("Microsoft YaHei", 10)).pack(side=tk.LEFT)
        self.jump_var = tk.StringVar()
        jump_entry = tk.Entry(tools, textvariable=self.jump_var, width=10,
                              font=("Microsoft YaHei", 10))
        jump_entry.pack(side=tk.LEFT, pady=6)
        jump_entry.bind("<Return>", lambda e: self._jump_to())
        self._btn(tools, "跳转", self._jump_to)
        self._btn(tools, "🗺 地图批量标注", self._map_batch, bg="#00897B")
        tk.Label(tools, text="地图:", bg="#EAF1FB", font=("Microsoft YaHei", 10)).pack(side=tk.LEFT, padx=(12, 0))
        self.map_var = tk.StringVar(value="")
        self.map_combo = ttk.Combobox(tools, textvariable=self.map_var, state="readonly",
                                      values=[""] + MAP_GUI_ITEMS, width=20,
                                      font=("Microsoft YaHei", 10))
        self.map_combo.pack(side=tk.LEFT, pady=6)
        self._btn(tools, "应用到选中帧", self._apply_map, bg="#EF6C00")
        self._btn(tools, "🔎 识别地图", self._predict_map, bg="#5C6BC0")
        tk.Label(tools, text="智能标注模型:", bg="#EAF1FB",
                 font=("Microsoft YaHei", 10)).pack(side=tk.LEFT, padx=(12, 0))
        self.ai_versions = detect_versions()
        self.ai_model_combo = ttk.Combobox(tools, state="readonly", width=26,
                                           font=("Microsoft YaHei", 9))
        self.ai_model_combo["values"] = [n for n, _ in self.ai_versions]
        if self.ai_versions:
            self.ai_model_combo.current(1 if len(self.ai_versions) > 1 else 0)
        self.ai_model_combo.pack(side=tk.LEFT, pady=6)
        self._btn(tools, "✨ 智能标注（选帧）", self._smart_all, bg="#8B7CFF")
        self._btn(tools, "⚙ 训练 / 测验", self._open_train, bg="#37474F")

        body = tk.Frame(self.root)
        body.pack(fill=tk.BOTH, expand=True)

        self.canvas = tk.Canvas(body, bg="#141A26", highlightthickness=0)
        self.canvas.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        self.canvas.bind("<Configure>", lambda e: self._draw())
        self.canvas.bind("<Button-1>", self._on_press)
        self.canvas.bind("<B1-Motion>", self._on_drag)
        self.canvas.bind("<ButtonRelease-1>", self._on_release)
        self.canvas.bind("<Button-3>", self._on_right)

        panel = tk.Frame(body, bg="#FFFFFF", width=270)
        panel.pack(side=tk.RIGHT, fill=tk.Y)
        panel.pack_propagate(False)

        panel_canvas = tk.Canvas(panel, bg="#FFFFFF", highlightthickness=0, width=270)
        self.panel_canvas = panel_canvas
        vsb = tk.Scrollbar(panel, orient="vertical", command=panel_canvas.yview)
        panel_canvas.configure(yscrollcommand=vsb.set)
        vsb.pack(side=tk.RIGHT, fill=tk.Y)
        panel_canvas.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)

        inner = tk.Frame(panel_canvas, bg="#FFFFFF")
        panel_canvas.create_window((0, 0), window=inner, anchor="nw")
        inner.bind(
            "<Configure>",
            lambda e: panel_canvas.configure(scrollregion=panel_canvas.bbox("all")),
        )
        panel_canvas.bind_all(
            "<MouseWheel>",
            lambda e: panel_canvas.yview_scroll(int(-e.delta / 120), "units"),
        )

        # ---- 常用（自动统计，固定最上方） ----
        tk.Label(inner, text="⭐ 常用（自动统计）", bg="#FFF8E1",
                 font=("Microsoft YaHei", 12, "bold"), fg="#B26A00",
                 anchor="w").pack(fill=tk.X, padx=12, pady=(10, 4))
        self.common_frame = tk.Frame(inner, bg="#FFF8E1")
        self.common_frame.pack(fill=tk.X, padx=12, pady=(0, 4))

        tk.Label(inner, text="所有类别（点标题展开/收起）", bg="#FFFFFF",
                 font=("Microsoft YaHei", 11, "bold"), fg="#1A2540",
                 anchor="w").pack(fill=tk.X, padx=12, pady=(8, 2))

        # ---- 分组（可展开/收起） ----
        self.class_btns = []
        for group, names in CLASS_GROUPS:
            header = tk.Button(
                inner, text=f"▍{group}  ▼", anchor="w", relief=tk.FLAT,
                bg="#EAF1FB", fg="#3567D8", activebackground="#DCE8FA",
                font=("Microsoft YaHei", 12, "bold"),
                command=lambda g=group: self._toggle_group(g),
            )
            header.pack(fill=tk.X, padx=8, pady=(6, 0))
            self.group_headers[group] = header
            frame = tk.Frame(inner, bg="#FFFFFF")
            frame.pack(fill=tk.X, padx=12)
            self.group_frames[group] = frame
            self.group_state[group] = True
            for name in names:
                i = CLASSES.index(name)
                b = tk.Button(
                    frame, text=f"{i}  {CLASS_CN.get(name, name)}", anchor="w",
                    bg=COLORS[i % len(COLORS)], fg="white", activebackground=COLORS[i % len(COLORS)],
                    font=("Microsoft YaHei", 11), relief=tk.FLAT, bd=0,
                    command=lambda k=i: self._set_class(k),
                )
                b._cls_id = i   # 记住真实类别号，避免按位置显示错位
                b.pack(fill=tk.X, pady=2)
                self.class_btns.append(b)

        hint = tk.Label(
            inner,
            text="操作说明\n左键拖 = 画新框（框内拖也行）\n单击框 = 选中\n拖框边/Ctrl+拖框内 = 移动\n拖右下角 = 改大小\n右键 = 删除该框\nn/p = 上/下一张  s = 保存\n底部列表可多选帧并批量标地图",
            justify=tk.LEFT, bg="#F5F8FE", fg="#6B7A99",
            font=("Microsoft YaHei", 10),
        )
        hint.pack(fill=tk.X, padx=12, pady=12)

        # ---- 底部帧列表（可多选） ----
        flist = tk.Frame(self.root, bg="#0F1626")
        flist.pack(side=tk.BOTTOM, fill=tk.X)
        tk.Label(flist, text="帧列表（Ctrl/Shift 多选，单击跳转，可批量标地图）",
                 bg="#0F1626", fg="#90A4AE", font=("Microsoft YaHei", 9)).pack(anchor="w", padx=6)
        fl = tk.Frame(flist, bg="#0F1626")
        fl.pack(fill=tk.X)
        self.frame_list = tk.Listbox(fl, selectmode=tk.EXTENDED, height=6,
                                     bg="#0F1626", fg="#E0E0E0", highlightthickness=0,
                                     font=("Microsoft YaHei", 9), activestyle="none")
        fsb = tk.Scrollbar(fl, orient=tk.VERTICAL, command=self.frame_list.yview)
        self.frame_list.config(yscrollcommand=fsb.set)
        fsb.pack(side=tk.RIGHT, fill=tk.Y)
        self.frame_list.pack(side=tk.LEFT, fill=tk.X, expand=True)
        self.frame_list.bind("<<ListboxSelect>>", self._on_frame_list)

        self.status = tk.Label(self.root, text="", anchor="w", bg="#1A2540", fg="white",
                               font=("Microsoft YaHei", 11))
        self.status.pack(side=tk.BOTTOM, fill=tk.X)

        self.root.bind("<n>", lambda e: self._next())
        self.root.bind("<p>", lambda e: self._prev())
        self.root.bind("<s>", lambda e: self._save())
        self.root.bind("<Control-z>", lambda e: self._undo())
        self.root.bind("<Control-Z>", lambda e: self._undo())
        self.root.bind("<Delete>", lambda e: self._delete_sel())
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _toggle_group(self, group):
        frame = self.group_frames[group]
        header = self.group_headers[group]
        if self.group_state[group]:
            frame.pack_forget()
            self.group_state[group] = False
            header.config(text=f"▍{group}  ▶")
        else:
            # 固定插回自己的标题下面，避免被排到最底部
            frame.pack(fill=tk.X, padx=12, after=header)
            self.group_state[group] = True
            header.config(text=f"▍{group}  ▼")
        self.panel_canvas.configure(scrollregion=self.panel_canvas.bbox("all"))

    def _set_class(self, i):
        self.cur = i
        self._refresh_class_btns()
        self._refresh_common()
        self._status()

    def _refresh_class_btns(self):
        for b in self.class_btns:
            cid = b._cls_id
            b.config(
                bg=COLORS[cid % len(COLORS)] if cid == self.cur else "#EEF3FB",
                fg="white" if cid == self.cur else "#1A2540",
            )

    def _refresh_common(self):
        for w in self.common_frame.winfo_children():
            w.destroy()
        self.common_buttons = []
        top = self._common_list()
        for col, i in enumerate(top):
            if i >= len(CLASSES):
                continue
            name = CLASS_CN.get(CLASSES[i], CLASSES[i])
            b = tk.Button(
                self.common_frame, text=f"{i} {name}",
                bg=COLORS[i % len(COLORS)] if i == self.cur else "#FFFFFF",
                fg="white" if i == self.cur else "#1A2540",
                activebackground=COLORS[i % len(COLORS)],
                font=("Microsoft YaHei", 10), relief=tk.FLAT, bd=1,
                command=lambda k=i: self._set_class(k),
            )
            b.grid(row=col // 2, column=col % 2, sticky="ew", padx=2, pady=2)
            self.common_buttons.append(b)
        self.common_frame.grid_columnconfigure(0, weight=1, uniform="c")
        self.common_frame.grid_columnconfigure(1, weight=1, uniform="c")

    # ------------------------------------------------------------ 加载/绘制

    def _load(self, i):
        # 2026-12-17 修闪退：原来 imread 返回 None 就 raise SystemExit —— 在 Tk 按钮回调里抛 SystemExit
        #   整个进程直接退出（窗口瞬间消失=闪退）。现在读不出就在列表里找下一张能读的并提示，绝不退出。
        n = len(self.files)
        img = imread_any(self.files[i])
        if img is None:
            bad = self.files[i].name
            img = None
            for step in range(1, n):
                j = (i + step) % n
                img2 = imread_any(self.files[j])
                if img2 is not None:
                    self._status_msg(f"⚠ 「{bad}」读不出来，已跳过")
                    i = j
                    img = img2
                    break
            if img is None:
                messagebox.showerror("读取失败", f"所有图片都读不出来（例如 {bad}）")
                return False
        self.idx = i
        self.img_bgr = img
        rgb = cv2.cvtColor(self.img_bgr, cv2.COLOR_BGR2RGB)
        self.img_pil = Image.fromarray(rgb)
        self.boxes = self._read_boxes()
        self.sel = -1
        self.mode = None
        self._press_inside = -1
        self._press_img = (0, 0)
        self.dirty = False
        self.zoom = 1.0
        self._status()
        if hasattr(self, "frame_list"):
            self._refresh_frame_list(i)

    def _fit_scale(self):
        cw = max(self.canvas.winfo_width(), 200)
        ch = max(self.canvas.winfo_height(), 200)
        iw, ih = self.img_pil.size
        return min(cw / iw, ch / ih)

    def _zoom(self, factor):
        if factor == 0:
            self.zoom = 1.0
        else:
            self.zoom = max(0.3, min(4.0, self.zoom * factor))
        self._draw()

    def _to_canvas(self, x, y):
        return self.offx + x * self.scale, self.offy + y * self.scale

    def _to_img(self, cx, cy):
        return (cx - self.offx) / self.scale, (cy - self.offy) / self.scale

    def _draw(self):
        self.canvas.delete("all")
        if self.img_pil is None:
            return
        self.scale = self._fit_scale() * self.zoom
        iw, ih = self.img_pil.size
        dw, dh = iw * self.scale, ih * self.scale
        cw = max(self.canvas.winfo_width(), 200)
        ch = max(self.canvas.winfo_height(), 200)
        self.offx = (cw - dw) / 2
        self.offy = (ch - dh) / 2
        self.photo = ImageTk.PhotoImage(self.img_pil.resize((int(dw), int(dh)), Image.LANCZOS))
        self.canvas.create_image(self.offx, self.offy, anchor=tk.NW, image=self.photo)
        self.canvas_items = []
        self.handle_items = []
        for bi, (cls, x1, y1, x2, y2) in enumerate(self.boxes):
            self._draw_box(bi, cls, x1, y1, x2, y2)

    def _draw_box(self, bi, cls, x1, y1, x2, y2):
        cx1, cy1 = self._to_canvas(x1, y1)
        cx2, cy2 = self._to_canvas(x2, y2)
        color = COLORS[cls % len(COLORS)]
        width = 3 if bi == self.sel else 2
        outline = "#FFFFFF" if bi == self.sel else color
        item = self.canvas.create_rectangle(
            cx1, cy1, cx2, cy2, outline=outline, width=width, tags=(f"box{bi}",)
        )
        self.canvas_items.append(item)
        label = CLASS_CN.get(CLASSES[cls], CLASSES[cls])
        self.canvas.create_text(
            cx1 + 4, cy1 - 8, anchor="nw", text=label, fill=color,
            font=("Microsoft YaHei", 10, "bold"), tags=(f"box{bi}",)
        )
        if bi == self.sel:
            hx, hy = self._to_canvas(x2, y2)
            h = self.canvas.create_rectangle(
                hx - HANDLE, hy - HANDLE, hx + HANDLE, hy + HANDLE,
                fill="#FFFFFF", outline=color, width=2, tags=("handle",)
            )
            self.handle_items.append(h)

    # ------------------------------------------------------------ 鼠标

    def _hit(self, cx, cy):
        x, y = self._to_img(cx, cy)
        for i in range(len(self.boxes) - 1, -1, -1):
            _, x1, y1, x2, y2 = self.boxes[i]
            if x1 <= x <= x2 and y1 <= y <= y2:
                return i
        return -1

    def _hit_edge(self, cx, cy):
        """点到某框边框附近则返回该框，用于拖动移动。"""
        x, y = self._to_img(cx, cy)
        eps = EDGE_PX / self.scale
        for i in range(len(self.boxes) - 1, -1, -1):
            _, x1, y1, x2, y2 = self.boxes[i]
            on_x = x1 - eps <= x <= x2 + eps
            on_y = y1 - eps <= y <= y2 + eps
            near_border = (
                (abs(x - x1) <= eps or abs(x - x2) <= eps) and on_y
            ) or (
                (abs(y - y1) <= eps or abs(y - y2) <= eps) and on_x
            )
            if near_border:
                return i
        return -1

    def _on_press(self, e):
        # 右下角手柄：改大小
        if self.sel >= 0 and self.handle_items:
            hx1, hy1, hx2, hy2 = self.canvas.coords(self.handle_items[-1])
            if hx1 <= e.x <= hx2 and hy1 <= e.y <= hy2:
                self.mode = "resize"
                self.drag0 = (e.x, e.y)
                return

        # 框边：直接进入移动模式
        edge_hit = self._hit_edge(e.x, e.y)
        if edge_hit >= 0:
            self.sel = edge_hit
            self.mode = "move"
            self.drag0 = (e.x, e.y)
            self._draw()
            self._status()
            return

        # 框内部：先不决定——单击=选中，拖拽=画新框
        hit = self._hit(e.x, e.y)
        x, y = self._to_img(e.x, e.y)
        self._press_inside = hit
        self._press_img = (x, y)
        if hit >= 0:
            self.mode = "pending"
            self.sel = -1
            self._status()
            return

        # 空白处：直接画新框
        self.sel = -1
        self.mode = "draw"
        self.drag0 = (x, y)
        self._draw()
        self._status()

    def _on_drag(self, e):
        if self.mode is None:
            return
        x, y = self._to_img(e.x, e.y)

        if self.mode == "pending":
            # 开始拖拽后决定意图：Ctrl=移动已选框，否则=画新框
            dx = abs(x - self._press_img[0]) * self.scale
            dy = abs(y - self._press_img[1]) * self.scale
            if max(dx, dy) < DRAG_THRESHOLD:
                return
            if e.state & 0x0004:  # Ctrl 按下
                if self._press_inside >= 0:
                    self.sel = self._press_inside
                    self.mode = "move"
                    self.drag0 = (e.x, e.y)
                    self._draw()
                else:
                    self.mode = "draw"
                    self.drag0 = self._press_img
            else:
                self.mode = "draw"
                self.drag0 = self._press_img

        if self.mode == "draw":
            x0, y0 = self.drag0
            self._draw_preview(x0, y0, x, y)
        elif self.mode == "move" and 0 <= self.sel < len(self.boxes):
            b = self.boxes[self.sel]
            w = b[3] - b[1]
            h = b[4] - b[2]
            b[1] = int(x - w / 2)
            b[2] = int(y - h / 2)
            b[3] = b[1] + w
            b[4] = b[2] + h
            self.dirty = True
            self._draw()
        elif self.mode == "resize" and 0 <= self.sel < len(self.boxes):
            b = self.boxes[self.sel]
            b[3] = int(max(b[1] + MIN_BOX, x))
            b[4] = int(max(b[2] + MIN_BOX, y))
            self.dirty = True
            self._draw()

    def _draw_preview(self, x0, y0, x1, y1):
        self.canvas.delete("preview")
        cx0, cy0 = self._to_canvas(x0, y0)
        cx1, cy1 = self._to_canvas(x1, y1)
        self.canvas.create_rectangle(
            cx0, cy0, cx1, cy1, outline=COLORS[self.cur % len(COLORS)], width=2, tags=("preview",)
        )

    def _on_release(self, e):
        if self.mode == "pending":
            # 单击：选中框内目标；空白单击 = 取消选中
            self.sel = self._press_inside if self._press_inside >= 0 else -1
            self.mode = None
            self.canvas.delete("preview")
            self._draw()
            self._status()
            return
        if self.mode == "draw":
            x0, y0 = self.drag0
            x1, y1 = self._to_img(e.x, e.y)
            if abs(x1 - x0) >= MIN_BOX and abs(y1 - y0) >= MIN_BOX:
                self.boxes.append([
                    self.cur, int(min(x0, x1)), int(min(y0, y1)),
                    int(max(x0, x1)), int(max(y0, y1)),
                ])
                self.sel = len(self.boxes) - 1
                self._bump(self.cur)
                self._refresh_common()
                self.dirty = True
        self.mode = None
        self.canvas.delete("preview")
        self._draw()
        self._status()

    def _on_right(self, e):
        hit = self._hit(e.x, e.y)
        if hit >= 0:
            cls = self.boxes[hit][0]
            del self.boxes[hit]
            self.usage[cls] = max(0, self.usage[cls] - 1)
            self._refresh_common()
            if self.sel == hit:
                self.sel = -1
            elif self.sel > hit:
                self.sel -= 1
            self.dirty = True
            self._draw()
            self._status()

    # ------------------------------------------------------------ 帧列表 / 导入 / 地图 / 批量

    def _refresh_frame_list(self, sel_idx=None, force=False):
        # 2026-12-17：切图(sel_idx=i)只移动选中行（不重建 4100+ 行）；首次/导入/标地图后(force=True)才重建整个列表，
        #   否则标完地图右侧帧列表里的 [地图名] 标签不刷新（用户 12-17 反馈"标了地图右边不显示"）。
        self._updating_list = True
        try:
            if force or sel_idx is None or not getattr(self, "_frame_list_ready", False):
                self.frame_list.delete(0, tk.END)
                frames = self.maps_data.get("frames", {})
                for i, f in enumerate(self.files):
                    m = frames.get(f.stem, "")
                    tag = f"  [{m}]" if m else ""
                    self.frame_list.insert(tk.END, f"{i + 1}. {f.name}{tag}")
                self._frame_list_ready = True
            if sel_idx is not None and 0 <= sel_idx < len(self.files):
                self.frame_list.selection_clear(0, tk.END)
                self.frame_list.selection_set(sel_idx)
                self.frame_list.see(sel_idx)
        finally:
            self._updating_list = False

    def _on_frame_list(self, e):
        if self._updating_list:
            return
        sel = self.frame_list.curselection()
        if len(sel) == 1:
            i = sel[0]
            if i != self.idx:
                if self.dirty:
                    self._save()
                self._load(i)
                self._draw()
                self._refresh_class_btns()

    def _import_images(self):
        files = filedialog.askopenfilenames(
            title="选择要导入的图片（可多选）",
            filetypes=[("图片", "*.jpg *.jpeg *.png *.bmp")])
        if not files:
            return
        added = 0
        first_new = None
        import time as _t
        try:
            for fp in files:
                src = Path(fp)
                if src.suffix.lower() not in (".jpg", ".jpeg", ".png", ".bmp"):
                    continue
                dst = self.img_dir / src.name
                if dst.exists():
                    dst = self.img_dir / f"{_t.strftime('%Y%m%d%H%M%S')}_{src.stem}{src.suffix}"
                shutil.copy2(src, dst)
                # v8.19 修复：copy2 会保留源文件的 mtime —— 新导入的图时间戳还是老的，
                # "按 mtime 排序"就会失效（新图插回中间）。显式设为当前时间，保证排在最后。
                os.utime(dst, None)
                if not (self.lbl_dir / f"{dst.stem}.txt").exists():
                    (self.lbl_dir / f"{dst.stem}.txt").write_text("", encoding="utf-8")
                added += 1
                if first_new is None:
                    first_new = dst.name
        except Exception as e:
            # v8.19：Tkinter 回调里的异常默认静默——必须弹窗，否则"点了没反应"
            traceback.print_exc()
            messagebox.showerror("导入失败", f"{e}\n\n详细错误已打印到控制台")
            return
        if added == 0:
            self._status_msg("没有可导入的图片")
            return
        # v8.19（0913 修复）：按**修改时间**排序——新导入的图排在最后。
        # 原按文件名字典序排 → 新图文件名会"插进"旧图之间（老图/新图交替，如 1/10/100/2…），
        # 且会让新图落进训练脚本的"字典序前 15% 验证集"，不参与训练（实际训少了图片）。
        self.files = sorted(
            list(self.img_dir.glob("*.jpg")) + list(self.img_dir.glob("*.png")),
            key=lambda p: (p.stat().st_mtime, p.name),
        )
        self._refresh_frame_list()
        idx = next((i for i, f in enumerate(self.files) if f.name == first_new), self.idx)
        self._load(idx)
        self._draw()
        self._status_msg(f"已导入 {added} 张新图，并跳到第一张新图；可继续标注或点「智能标注全部未标」")

    def _jump_to(self):
        text = self.jump_var.get().strip()
        if not text:
            return
        if text.isdigit():
            i = int(text) - 1
            if 0 <= i < len(self.files):
                if self.dirty:
                    self._save()
                self._load(i)
                self._draw()
                self._status_msg(f"已跳转到第 {i + 1} 帧")
            else:
                self._status_msg(f"帧号超出范围（1~{len(self.files)}）")
            return
        low = text.lower()
        for i, f in enumerate(self.files):
            if low in f.name.lower():
                if self.dirty:
                    self._save()
                self._load(i)
                self._draw()
                self._status_msg(f"已跳转到 {f.name}")
                return
        self._status_msg(f"没找到包含「{text}」的帧")

    def _apply_map(self):
        sel = list(self.frame_list.curselection())
        if len(sel) <= 1:
            sel = [self.idx]
        name = clean_map_name(self.map_var.get())
        if not name:
            self._status_msg("请先在地图下拉框选择地图名")
            return
        frames = self.maps_data.setdefault("frames", {})
        for i in sel:
            if 0 <= i < len(self.files):
                frames[self.files[i].stem] = name
        self._maps_file.write_text(
            json.dumps(self.maps_data, ensure_ascii=False, indent=1), encoding="utf-8")
        self._refresh_frame_list(self.idx, force=True)
        self._status()
        self._status_msg(f"已给 {len(sel)} 帧标记地图：{name}（已保存，训练时可用于地图分类）")

    def _map_batch(self):
        FramePicker(self.root, self.files, self.maps_data,
                    title="选择要标地图的帧（缩略图多选）",
                    preselect=[], callback=self._apply_map_picked)

    def _apply_map_picked(self, idx):
        if not idx:
            self._status_msg("没有选择任何帧")
            return
        win = tk.Toplevel(self.root)
        win.title("选择地图")
        win.geometry("300x140")
        win.transient(self.root)
        tk.Label(win, text=f"给选中的 {len(idx)} 帧标地图：",
                 font=("Microsoft YaHei", 10)).pack(pady=(16, 6))
        var = tk.StringVar(value="遇境")
        ttk.Combobox(win, textvariable=var, values=[""] + MAP_GUI_ITEMS,
                     state="readonly", width=20).pack(pady=4)

        def ok():
            frames = self.maps_data.setdefault("frames", {})
            mv = clean_map_name(var.get())
            if not mv:
                self._status_msg("选的是分组标题，没标上")
                win.destroy()
                return
            for i in idx:
                if 0 <= i < len(self.files):
                    frames[self.files[i].stem] = mv
            self._maps_file.write_text(
                json.dumps(self.maps_data, ensure_ascii=False, indent=1), encoding="utf-8")
            self._refresh_frame_list(self.idx, force=True)
            self._status()
            win.destroy()
            self._status_msg(f"已给 {len(idx)} 帧标记地图：{mv}")

        tk.Button(win, text="✓ 确定", command=ok, bg="#2E7D32", fg="white",
                  font=("Microsoft YaHei", 10)).pack(pady=8)

    def _predict_map(self):
        cls_best = self.data.parent / "skyai_train" / "runs" / "sky_cls" / "weights" / "best.pt"
        if not cls_best.exists():
            self._status_msg("还没有训练过地图分类模型，请先给帧标好地图再训练")
            return

        def worker():
            try:
                from ultralytics import YOLO
                model = YOLO(str(cls_best))
                r = model.predict(str(self.files[self.idx]), imgsz=320, verbose=False)[0]
                name = r.names[int(r.probs.top1)]
                self._post(lambda: self._status_msg(f"模型识别当前帧地图：{name}"))
            except Exception as e:
                self._post(lambda: self._status_msg(f"地图识别失败：{e}"))

        threading.Thread(target=worker, daemon=True).start()

    def _smart_all(self):
        if not self._load_smart_model():
            self._status_msg("没有可用模型，请先训练")
            return
        # 默认不预选，提供「只选未标注」按钮；用户用 Ctrl/Shift 自行选择
        unlabeled = []
        for i, img in enumerate(self.files):
            lbl = self.lbl_dir / f"{img.stem}.txt"
            if not lbl.exists() or not lbl.read_text(encoding="utf-8").strip():
                unlabeled.append(i)
        FramePicker(self.root, self.files, self.maps_data,
                    title="选择要智能标注的帧（可点「只选未标注」）",
                    preselect=[], unlabeled=set(unlabeled),
                    callback=self._smart_annotate_idx)

    def _remap_preds(self, preds):
        """旧 23 类模型预测 → 新 33 类编号（新模型原样返回）。"""
        names = getattr(self.model, "names", None)
        if names and len(names) == len(OLD_TO_NEW):
            return [[OLD_TO_NEW.get(c, c), x1, y1, x2, y2]
                    for c, x1, y1, x2, y2 in preds]
        return preds

    def _smart_annotate_idx(self, idx):
        if not idx:
            self._status_msg("没有选择任何帧")
            return
        targets = [self.files[i] for i in idx]

        def worker():
            positions = load_ui_positions()
            total = 0
            for n, img in enumerate(targets):
                self._post(lambda n=n, t=len(targets): self._status_msg(
                    f"智能标注中：{n + 1}/{t}  {img.name}"))
                try:
                    res = self.model.predict(str(img), imgsz=640, conf=0.25, iou=0.45, verbose=False)[0]
                    bgr = imread_any(img)
                    if bgr is None:
                        continue
                    h, w = bgr.shape[:2]
                    preds, confs = [], []
                    if res.boxes is not None and len(res.boxes) > 0:
                        xyxy = res.boxes.xyxy.cpu().numpy()
                        cl = res.boxes.cls.cpu().numpy().astype(int)
                        cf = res.boxes.conf.cpu().numpy()
                        for b, c, f_ in zip(xyxy, cl, cf):
                            x1, y1, x2, y2 = map(int, b)
                            preds.append([int(c), x1, y1, x2, y2])
                            confs.append(float(f_))
                    preds = self._remap_preds(preds)
                    preds, confs = apply_ui_prior(preds, w, h, positions, k=3.0, confs=confs)
                    lines = []
                    for (c, x1, y1, x2, y2), cf_ in zip(preds, confs):
                        bw, bh = x2 - x1, y2 - y1
                        lines.append(f"{c} {(x1 + x2) / 2 / w:.6f} {(y1 + y2) / 2 / h:.6f} "
                                     f"{bw / w:.6f} {bh / h:.6f}")
                    (self.lbl_dir / f"{img.stem}.txt").write_text("\n".join(lines), encoding="utf-8")
                    total += len(preds)
                except Exception as e:
                    print("智能标注失败：", img, e)
            self._post(lambda: self._status_msg(
                f"智能标注完成：{len(targets)} 张，共 {total} 个框；请人工抽查修正"))
            self._post(self._refresh_frame_list, self.idx, True)

        threading.Thread(target=worker, daemon=True).start()

    def _open_train(self):
        from train_panel import TrainPanel
        if self.train_panel is None or not self.train_panel.winfo_exists():
            self.train_panel = TrainPanel(self.root, self.data,
                                          self.data.parent / "skyai_train")
        else:
            self.train_panel.lift()

    # ------------------------------------------------------------ 操作

    def _delete_sel(self):
        if 0 <= self.sel < len(self.boxes):
            cls = self.boxes[self.sel][0]
            del self.boxes[self.sel]
            self.usage[cls] = max(0, self.usage[cls] - 1)
            self._refresh_common()
            self.sel = -1
            self.dirty = True
            self._draw()
            self._status()

    def _undo(self):
        if self.boxes:
            cls = self.boxes[-1][0]
            self.boxes.pop()
            self.usage[cls] = max(0, self.usage[cls] - 1)
            self._refresh_common()
            self.sel = -1
            self.dirty = True
            self._draw()
            self._status()

    def _prev_boxes(self):
        """读取上一张的标注框（归一化 → 当前图尺寸），没有返回 None。"""
        if self.idx <= 0:
            return None
        prev = self.files[self.idx - 1]
        prev_img = imread_any(prev)
        if prev_img is None:
            return None
        ph, pw = prev_img.shape[:2]
        h, w = self.img_bgr.shape[:2]
        p = self.lbl_dir / (prev.stem + ".txt")
        if not p.exists():
            return None
        out = []
        for line in p.read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) < 5:
                continue
            cls, cx, cy, bw, bh = map(float, parts[:5])
            x1 = int((cx - bw / 2) * w)
            y1 = int((cy - bh / 2) * h)
            x2 = int((cx + bw / 2) * w)
            y2 = int((cy + bh / 2) * h)
            out.append([int(cls), x1, y1, x2, y2])
        return out

    def _copy_prev(self):
        """复制上一张标注框到当前图（位置原样搬过来）。"""
        boxes = self._prev_boxes()
        if not boxes:
            self._status_msg("没有上一张的标注可复制")
            return
        if self.dirty:
            self._save()
        self.boxes = [list(b) for b in boxes]
        self.sel = -1
        self.dirty = True
        self._draw()
        self._status_msg(f"已复制上一张的 {len(self.boxes)} 个框，拖动微调即可")

    def _smart_label(self):
        """智能标注：上一张标注完成后，若当前图与上一张相似，自动搬框；
        位置有移动时用模板匹配跟踪每个框的新位置。
        若已训练 YOLO 模型，则优先用模型预测（模型 = 你标注数据训练出来的）。"""
        if self._load_smart_model():
            try:
                results = self.model.predict(
                    self.img_bgr, imgsz=640, conf=0.25, iou=0.45, verbose=False
                )
                r = results[0]
                preds = []
                confs = []
                if r.boxes is not None and len(r.boxes) > 0:
                    xyxy = r.boxes.xyxy.cpu().numpy()
                    cls = r.boxes.cls.cpu().numpy().astype(int)
                    conf = r.boxes.conf.cpu().numpy()
                    for box, c, cf in zip(xyxy, cls, conf):
                        x1, y1, x2, y2 = map(int, box)
                        preds.append([int(c), x1, y1, x2, y2])
                        confs.append(float(cf))
                preds = self._remap_preds(preds)
                # 固定 UI 按屏幕位置先验过滤（跳跃/摇杆靠位置区分）
                h, w = self.img_bgr.shape[:2]
                preds, confs = apply_ui_prior(
                    preds, w, h, positions=None, k=3.0, confs=confs
                )
                if preds:
                    if self.dirty:
                        self._save()
                    self.boxes = preds
                    self.sel = -1
                    self.dirty = True
                    self._draw()
                    self._status_msg(
                        f"模型自动标注 {len(preds)} 个框（置信度>0.25），请检查微调"
                    )
                    return
            except Exception as e:
                print("模型推理失败，回退到上一张学习：", e)
        boxes = self._prev_boxes()
        if not boxes:
            self._status_msg("没有上一张的标注可学习")
            return
        if self.idx <= 0 or self.img_bgr is None:
            return
        prev_img = imread_any(self.files[self.idx - 1])
        if prev_img is None:
            return
        if self.dirty:
            self._save()

        def small(img):
            g = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
            return cv2.resize(g, (160, 72))

        diff = float(cv2.absdiff(small(prev_img), small(self.img_bgr)).mean())
        similar = diff < 28
        moved = 0
        new_boxes = []
        h, w = self.img_bgr.shape[:2]
        for cls, x1, y1, x2, y2 in boxes:
            if similar:
                new_boxes.append([cls, x1, y1, x2, y2])
                continue
            # 模板匹配：用上一张该框的小图，在当前图里找最相似位置
            pad = 6
            tpl = prev_img[max(0, y1 - pad):y2 + pad, max(0, x1 - pad):x2 + pad]
            if tpl.size == 0 or tpl.shape[0] < 4 or tpl.shape[1] < 4:
                new_boxes.append([cls, x1, y1, x2, y2])
                continue
            res = cv2.matchTemplate(self.img_bgr, tpl, cv2.TM_CCOEFF_NORMED)
            _, maxv, _, maxloc = cv2.minMaxLoc(res)
            if maxv >= 0.72:
                nx1 = max(0, maxloc[0] + pad)
                ny1 = max(0, maxloc[1] + pad)
                bw = x2 - x1
                bh = y2 - y1
                new_boxes.append([cls, nx1, ny1, min(w, nx1 + bw), min(h, ny1 + bh)])
                moved += 1
            else:
                new_boxes.append([cls, x1, y1, x2, y2])

        self.boxes = new_boxes
        self.sel = -1
        self.dirty = True
        self._draw()
        if similar:
            self._status_msg(f"画面相似，已自动标注 {len(self.boxes)} 个框")
        else:
            self._status_msg(f"已学习并自动标注 {len(self.boxes)} 个框（模板匹配修正 {moved} 个），请检查微调")

    def _load_model(self):
        """加载训练好的 YOLO 模型（懒加载，没装 ultralytics 也不影响标注）。"""
        if self.model is not None:
            return True
        cands = [
            Path(__file__).resolve().parent.parent / "ml" / "sky_yolo.pt",
            Path(__file__).resolve().parent / "sky_yolo.pt",
            self.data.parent / "skyai_train" / "runs" / "sky_yolo" / "weights" / "best.pt",
        ]
        for p in cands:
            if p.exists():
                try:
                    from ultralytics import YOLO
                    self.model = YOLO(str(p))
                    print("已加载模型：", p)
                    return True
                except Exception as e:
                    print("加载模型失败：", e)
                    return False
        return False

    def _load_smart_model(self):
        """按工具行下拉框选择的版本加载模型（智能标注用）。"""
        # 每次使用前刷新版本列表，防止训练后仍显示旧快照
        self.ai_versions = detect_versions()
        self.ai_model_combo["values"] = [n for n, _ in self.ai_versions]
        i = self.ai_model_combo.current()
        if not (0 <= i < len(self.ai_versions)):
            i = 1 if len(self.ai_versions) > 1 else 0
            self.ai_model_combo.current(i)
        weight = self.ai_versions[i][1]
        try:
            p = Path(weight)
            sig = (str(p), p.stat().st_mtime_ns, p.stat().st_size)
            if self.model is None or getattr(self, "_model_sig", None) != sig:
                from ultralytics import YOLO
                self.model = YOLO(weight)
                self._model_sig = sig
                print("智能标注模型已切换：", self.ai_versions[i][0])
            return True
        except Exception as e:
            self._status_msg(f"模型加载失败：{e}")
            return False

    def _status_msg(self, msg):
        self.status.config(text=f"{msg}  ｜  当前类别：{CLASS_CN.get(CLASSES[self.cur], CLASSES[self.cur])}")

    def _next(self):
        if self.idx + 1 < len(self.files):
            if self.dirty:
                self._save()
            self._load(self.idx + 1)
            self._draw()
            self._refresh_class_btns()

    def _prev(self):
        if self.idx > 0:
            if self.dirty:
                self._save()
            self._load(self.idx - 1)
            self._draw()
            self._refresh_class_btns()

    def _status(self):
        name = self.files[self.idx].name if self.files else ""
        cls = CLASS_CN.get(CLASSES[self.cur], CLASSES[self.cur])
        map_name = self.maps_data.get("frames", {}).get(
            self.files[self.idx].stem, "未标") if self.files else ""
        self.progress.config(text=f"{self.idx + 1}/{len(self.files)}")
        self.status.config(
            text=f"当前类别：{cls}  ｜  已画 {len(self.boxes)} 个框  ｜  "
                 f"地图：{map_name}  ｜  图片：{name}"
        )

    def _on_close(self):
        if self.dirty:
            self._save()
        self._save_usage()
        self.root.destroy()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="数据集目录（含 images/）")
    ap.add_argument("--keep-dark", action="store_true", help="保留黑屏帧")
    ap.add_argument("--stems", default="", help="只加载指定帧：文本文件，每行一个文件主名（标注后仍保存到原 labels/）")
    args = ap.parse_args()
    root = tk.Tk()
    stems = None
    if args.stems:
        p = Path(args.stems)
        if p.exists():
            stems = {l.strip() for l in p.read_text(encoding="utf-8").splitlines() if l.strip()}
    LabelerApp(root, Path(args.data), keep_dark=args.keep_dark, stems=stems)
    root.mainloop()


if __name__ == "__main__":
    main()
