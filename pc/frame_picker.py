# -*- coding: utf-8 -*-
"""帧多选窗口 v8.19 列表模式（训练范围 / 智能标注范围共用）。

设计变更（0913，用户反馈）：
  原缩略图网格在数千帧时卡死/渲染不全，且逐个点选太慢。
  改为列表模式：不渲染缩略图（秒开），提供 范围选择/只选未标注/全选反选，
  双击某行可弹出该帧大图预览（按需查看）。
"""

from pathlib import Path

import cv2
import tkinter as tk
from tkinter import ttk
from PIL import Image, ImageTk

MAPS_LIST = []


class FramePicker(tk.Toplevel):
    """选中帧后调用 callback(选中的原始索引列表)。"""

    def __init__(self, master, files, maps_data=None, title="选择帧",
                 preselect=None, callback=None, unlabeled=None):
        super().__init__(master)
        self.files = list(files)
        self.maps_data = maps_data or {"maps": [], "frames": {}}
        self.selected = set(int(i) for i in (preselect or []))
        self.unlabeled = set(int(i) for i in (unlabeled or []))
        self.callback = callback
        self.title(title)
        self.geometry("860x680")
        self.minsize(720, 520)

        n = len(self.files)
        self.labeled = set(range(n)) - self.unlabeled

        # ---------- 顶栏：筛选 ----------
        top = tk.Frame(self, padx=8, pady=6)
        top.pack(fill=tk.X)
        tk.Label(top, text="状态：", font=("Microsoft YaHei", 10)).pack(side=tk.LEFT)
        self.state_var = tk.StringVar(value="全部")
        ttk.Combobox(top, textvariable=self.state_var, state="readonly", width=8,
                     values=["全部", "已标注", "未标注"],
                     font=("Microsoft YaHei", 10)).pack(side=tk.LEFT, padx=4)
        tk.Label(top, text="地图：", font=("Microsoft YaHei", 10)).pack(side=tk.LEFT, padx=(10, 0))
        self.map_var = tk.StringVar(value="全部")
        maps = ["全部"] + [m for m in self.maps_data.get("maps", [])]
        ttk.Combobox(top, textvariable=self.map_var, state="readonly", width=10,
                     values=maps, font=("Microsoft YaHei", 10)).pack(side=tk.LEFT, padx=4)
        ttk.Label(top, text="范围：", font=("Microsoft YaHei", 10)).pack(side=tk.LEFT, padx=(10, 0))
        self.from_var = tk.StringVar()
        self.to_var = tk.StringVar()
        ttk.Entry(top, textvariable=self.from_var, width=6).pack(side=tk.LEFT)
        ttk.Label(top, text="~").pack(side=tk.LEFT)
        ttk.Entry(top, textvariable=self.to_var, width=6).pack(side=tk.LEFT)
        tk.Button(top, text="应用筛选", command=self._apply_filter,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=8)
        for v in (self.state_var, self.map_var):
            v.trace_add("write", lambda *a: self._apply_filter())

        self.count_label = tk.Label(top, text=f"已选 0 / 共 {n} 张",
                                    font=("Microsoft YaHei", 10, "bold"), fg="#1565C0")
        self.count_label.pack(side=tk.RIGHT)

        # ---------- 中部：列表 ----------
        mid = tk.Frame(self)
        mid.pack(fill=tk.BOTH, expand=True)
        cols = ("idx", "name", "state", "map")
        self.tree = ttk.Treeview(mid, columns=cols, show="headings",
                                 selectmode="extended", height=24)
        for cid, txt, w, anchor in (
                ("idx", "序号", 70, "center"), ("name", "文件名", 330, "w"),
                ("state", "状态", 80, "center"), ("map", "地图", 90, "center")):
            self.tree.heading(cid, text=txt)
            self.tree.column(cid, width=w, anchor=anchor)
        vsb = ttk.Scrollbar(mid, orient="vertical", command=self.tree.yview)
        self.tree.configure(yscrollcommand=vsb.set)
        vsb.pack(side=tk.RIGHT, fill=tk.Y)
        self.tree.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        self.tree.bind("<Double-1>", self._preview)

        # ---------- 按钮行 ----------
        btns = tk.Frame(self, padx=8, pady=4)
        btns.pack(fill=tk.X)
        tk.Button(btns, text="全选当前显示", command=self._select_visible,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=3)
        tk.Button(btns, text="反选", command=self._invert,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=3)
        if self.unlabeled:
            tk.Button(btns, text=f"只选未标注（{len(self.unlabeled)}）",
                      command=self._select_unlabeled,
                      font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=3)
        tk.Button(btns, text="清空选择", command=self._clear_sel,
                  font=("Microsoft YaHei", 9)).pack(side=tk.LEFT, padx=3)
        tk.Button(btns, text="取消", command=self.destroy,
                  font=("Microsoft YaHei", 9)).pack(side=tk.RIGHT, padx=4)
        tk.Button(btns, text="✓ 确定（使用选中帧）", command=self._confirm,
                  bg="#2E7D32", fg="white",
                  font=("Microsoft YaHei", 11, "bold")).pack(side=tk.RIGHT, padx=8)

        # ---------- 填充 ----------
        self.frames_map = self.maps_data.get("frames", {})
        self._fill_rows()
        self._sync_tree_selection()
        self._update_count()

    # ---------- 行构建 ----------
    def _state_of(self, i):
        return "未标注" if i in self.unlabeled else "已标注"

    def _fill_rows(self):
        """按当前筛选填充列表（几毫秒，不渲染图片）"""
        self.tree.delete(*self.tree.get_children())
        st = self.state_var.get()
        mp = self.map_var.get()
        frames = self.frames_map
        n = len(self.files)
        for i in range(n):
            if st == "已标注" and i in self.unlabeled:
                continue
            if st == "未标注" and i not in self.unlabeled:
                continue
            m = frames.get(self.files[i].stem, "")
            if mp != "全部" and m != mp:
                continue
            self.tree.insert("", tk.END, iid=str(i), values=(
                i + 1, self.files[i].name, self._state_of(i), m))

    def _apply_filter(self):
        # 范围（1 起始序号）优先：填了起止就按序号范围筛
        try:
            a = int(self.from_var.get())
            b = int(self.to_var.get())
            if a > b:
                a, b = b, a
        except ValueError:
            a, b = 1, len(self.files)
        self._fill_rows()
        # 范围选中：把范围内的行全部加入选择
        for iid in self.tree.get_children():
            if a <= int(iid) + 1 <= b:
                self.tree.selection_add(iid)
        self._sync_from_tree()
        self._update_count()

    # ---------- 选择同步 ----------
    def _sync_from_tree(self):
        self.selected = {int(i) for i in self.tree.selection()}

    def _sync_tree_selection(self):
        for i in self.selected:
            if self.tree.exists(str(i)):
                self.tree.selection_add(str(i))

    def _update_count(self):
        self.count_label.config(
            text=f"已选 {len(self.selected)} / 共 {len(self.files)} 张")

    def _select_visible(self):
        for iid in self.tree.get_children():
            self.selected.add(int(iid))
        self._sync_tree_selection()
        self._update_count()

    def _invert(self):
        allset = set(range(len(self.files)))
        self.selected = allset - self.selected
        self._sync_tree_selection()
        self._update_count()

    def _select_unlabeled(self):
        self.selected = set(self.unlabeled)
        self._sync_tree_selection()
        self._update_count()

    def _clear_sel(self):
        self.selected = set()
        self.tree.selection_remove(*self.tree.selection())
        self._update_count()

    def _preview(self, event):
        sel = self.tree.selection()
        if not sel:
            return
        i = int(sel[0])
        win = tk.Toplevel(self)
        win.title(f"预览：{self.files[i].name}")
        try:
            bgr = cv2.imread(str(self.files[i]))
            from PIL import Image, ImageTk as ITK
            rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
            im = Image.fromarray(rgb)
            im.thumbnail((900, 500))
            ph = ITK.PhotoImage(im)
            lbl = tk.Label(win, image=ph, bg="#111")
            lbl.image = ph
            lbl.pack()
        except Exception as e:
            tk.Label(win, text=f"预览失败：{e}").pack()

    def _confirm(self):
        idx = sorted(self.selected)
        if self.callback:
            self.callback(idx)
        self.destroy()
