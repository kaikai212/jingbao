"""电脑端标注器 v2：拖框标注（YOLO 格式）。

用法：
  python label.py --data C:/skyai_dataset
  或双击 start_label.bat 后把数据集目录路径拖进窗口

操作：
  鼠标左键拖拽  画一个框（当前类别）
  鼠标右键      删除点中的框
  数字键 0-9    选择类别（0=聊天按钮 1=唤出点 2=输入框 3=发送键 4=玩家 5=烛火
                 6=先祖 7=冥龙 8=光翼 9=长凳/桌）
  o            类别=其他(10)
  [ / ]        上一个/下一个类别
  n / p        下一张/上一张（自动保存）
  s            保存当前图
  d            删除最后一个框
  q / Esc      退出

标注保存在 labels/同名.txt，每行：class cx cy w h（归一化 0~1）。
"""

import argparse
from pathlib import Path

import cv2
import numpy as np
from detect import CLASSES

WINDOW = "skyai-label"
MIN_BOX = 5


class Labeler:
    def __init__(self, root: Path, keep_dark: bool = False):
        self.root = root
        self.img_dir = root / "images"
        self.lbl_dir = root / "labels"
        self.img_dir.mkdir(parents=True, exist_ok=True)
        self.lbl_dir.mkdir(parents=True, exist_ok=True)
        self.files = sorted(list(self.img_dir.glob("*.jpg")) + list(self.img_dir.glob("*.png")))
        if not keep_dark:
            skipped = []
            kept = []
            for f in self.files:
                img = cv2.imread(str(f))
                if img is None or img.mean() < 12:
                    skipped.append(f.name)
                else:
                    kept.append(f)
            if skipped:
                print(f"自动跳过 {len(skipped)} 张黑屏/废帧，例如：{skipped[:3]}")
                print("想保留这些帧请加参数 --keep-dark")
            self.files = kept
        if not self.files:
            raise SystemExit(f"images/ 里没有图片：{self.img_dir}")

        self.idx = 0
        self.cur = 0
        self.boxes = []  # [(class, x1, y1, x2, y2)] 像素坐标
        self.drag = None  # (x1, y1, x2, y2)
        self.dirty = False
        self.img = None
        self._load(0)

    def _load(self, i: int):
        self.idx = i
        self.img = cv2.imread(str(self.files[i]))
        if self.img is None:
            raise SystemExit(f"无法读取图片：{self.files[i]}")
        self.boxes = self._read_boxes()
        self.drag = None
        self.dirty = False

    def _lbl_path(self) -> Path:
        return self.lbl_dir / (self.files[self.idx].stem + ".txt")

    def _read_boxes(self) -> list:
        p = self._lbl_path()
        if not p.exists():
            return []
        h, w = self.img.shape[:2]
        out = []
        for line in p.read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) < 5:
                continue
            cls, cx, cy, bw, bh = int(parts[0]), float(parts[1]), float(parts[2]), float(parts[3]), float(parts[4])
            x1 = (cx - bw / 2) * w
            y1 = (cy - bh / 2) * h
            x2 = (cx + bw / 2) * w
            y2 = (cy + bh / 2) * h
            out.append((cls, int(x1), int(y1), int(x2), int(y2)))
        return out

    def _save(self):
        h, w = self.img.shape[:2]
        lines = []
        for cls, x1, y1, x2, y2 in self.boxes:
            cx = ((x1 + x2) / 2) / w
            cy = ((y1 + y2) / 2) / h
            bw = abs(x2 - x1) / w
            bh = abs(y2 - y1) / h
            lines.append(f"{cls} {cx:.4f} {cy:.4f} {bw:.4f} {bh:.4f}")
        self._lbl_path().write_text("\n".join(lines), encoding="utf-8")
        self.dirty = False

    def _draw(self):
        show = self.img.copy()
        h, w = show.shape[:2]
        for cls, x1, y1, x2, y2 in self.boxes:
            color = (0, 255, 0) if cls == self.cur else (0, 200, 255)
            cv2.rectangle(show, (x1, y1), (x2, y2), color, 2)
            cv2.putText(show, CLASSES[cls], (x1, max(0, y1 - 6)),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.5, color, 2)
        if self.drag is not None:
            x1, y1, x2, y2 = self.drag
            cv2.rectangle(show, (x1, y1), (x2, y2), (0, 255, 0), 2)
        bar = (f"{self.idx + 1}/{len(self.files)} 类别:{CLASSES[self.cur]} "
               f"框数:{len(self.boxes)}  左键拖框 右键删框  n/p切图 s保存 d删最后 q退出")
        cv2.rectangle(show, (0, 0), (w, 24), (20, 20, 20), -1)
        cv2.putText(show, bar, (6, 17), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (255, 255, 255), 1)
        cv2.imshow(WINDOW, show)

    def on_mouse(self, event, x, y, flags, _):
        if event == cv2.EVENT_LBUTTONDOWN:
            self.drag = (x, y, x, y)
        elif event == cv2.EVENT_MOUSEMOVE and self.drag is not None:
            self.drag = (self.drag[0], self.drag[1], x, y)
        elif event == cv2.EVENT_LBUTTONUP and self.drag is not None:
            x1, y1, x2, y2 = self.drag
            self.drag = None
            if abs(x2 - x1) >= MIN_BOX and abs(y2 - y1) >= MIN_BOX:
                self.boxes.append((self.cur, min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)))
                self.dirty = True
        elif event == cv2.EVENT_RBUTTONDOWN:
            for i in range(len(self.boxes) - 1, -1, -1):
                _, bx1, by1, bx2, by2 = self.boxes[i]
                if bx1 <= x <= bx2 and by1 <= y <= by2:
                    del self.boxes[i]
                    self.dirty = True
                    break

    def run(self):
        cv2.namedWindow(WINDOW)
        cv2.setMouseCallback(WINDOW, self.on_mouse)
        self._draw()
        while True:
            key = cv2.waitKey(0) & 0xFF
            if key in (ord("q"), 27):
                break
            elif ord("0") <= key <= ord("9"):
                self.cur = key - ord("0")
                if self.cur >= len(CLASSES):
                    self.cur = 0
            elif key == ord("o"):
                self.cur = min(len(CLASSES) - 1, 10)
            elif key == ord("["):
                self.cur = (self.cur - 1) % len(CLASSES)
            elif key == ord("]"):
                self.cur = (self.cur + 1) % len(CLASSES)
            elif key == ord("s"):
                self._save()
                print("已保存", self.files[self.idx].name)
            elif key == ord("d"):
                if self.boxes:
                    self.boxes.pop()
                    self.dirty = True
            elif key == ord("n") and self.idx + 1 < len(self.files):
                if self.dirty:
                    self._save()
                self._load(self.idx + 1)
            elif key == ord("p") and self.idx > 0:
                if self.dirty:
                    self._save()
                self._load(self.idx - 1)
            self._draw()
        if self.dirty:
            self._save()
        cv2.destroyAllWindows()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="数据集目录（含 images/）")
    ap.add_argument("--keep-dark", action="store_true", help="保留黑屏帧（默认自动跳过）")
    args = ap.parse_args()
    Labeler(Path(args.data), keep_dark=args.keep_dark).run()


if __name__ == "__main__":
    main()
