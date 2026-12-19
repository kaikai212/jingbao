"""
离线对比：旧 TFLite（8/26 18:15，App 现装） vs 新 TFLite（8/29 03:31，待装）
用 val 集带标注真机帧，对照 GT 算「GT 召回率」，而不是只看检出数量。

用法（用 <workspace>\\export_venv 的 python 跑）：
  python compare_tflite_old_new.py --num 40
"""

import argparse
import random
from pathlib import Path

import numpy as np
import tensorflow as tf
from PIL import Image

VAL_IMG = Path(r"<workspace>\skyai_train\val\images")
VAL_LBL = Path(r"<workspace>\skyai_train\val\labels")
LABELS = Path(r"app\src\main\assets\yolo\labels.txt")

NEW = Path(r"<workspace>\skyai_train\tflite_out_0829\best_float32.tflite")
OLD = Path(r"app\src\main\assets\yolo\sky_yolo_20260826_1815.tflite.bak")

IMGSZ = 640
CONF = 0.25
IOU_NMS = 0.45
IOU_MATCH = 0.50


def load_labels():
    return [l.strip() for l in LABELS.read_text(encoding="utf-8").splitlines() if l.strip()]


def letterbox(im: Image.Image, size=IMGSZ):
    """YOLO 标准 letterbox：等比缩放 + 灰边填充，返回图与 (缩放比, pad_x, pad_y)"""
    w, h = im.size
    r = min(size / w, size / h)
    nw, nh = int(round(w * r)), int(round(h * r))
    im2 = im.resize((nw, nh), Image.BILINEAR)
    canvas = Image.new("RGB", (size, size), (114, 114, 114))
    pad_x, pad_y = (size - nw) / 2, (size - nh) / 2
    canvas.paste(im2, (int(pad_x), int(pad_y)))
    return canvas, (r, pad_x, pad_y)


def prep(path):
    im = Image.open(path).convert("RGB")
    im_lb, meta = letterbox(im)
    x = np.asarray(im_lb, dtype=np.float32) / 255.0
    x = np.transpose(x, (2, 0, 1))[None]  # NHWC -> NCHW for onnx-style
    x = np.transpose(x, (0, 2, 3, 1)).copy()  # back to NHWC
    return x, meta, im.size


def nms(boxes, scores, cls, iou_thr):
    order = scores.argsort()[::-1]
    keep = []
    while order.size > 0:
        i = order[0]
        keep.append(i)
        if order.size == 1:
            break
        rest = order[1:]
        xx1 = np.maximum(boxes[i, 0], boxes[rest, 0])
        yy1 = np.maximum(boxes[i, 1], boxes[rest, 1])
        xx2 = np.minimum(boxes[i, 2], boxes[rest, 2])
        yy2 = np.minimum(boxes[i, 3], boxes[rest, 3])
        inter = np.clip(xx2 - xx1, 0, None) * np.clip(yy2 - yy1, 0, None)
        area_i = (boxes[i, 2] - boxes[i, 0]) * (boxes[i, 3] - boxes[i, 1])
        area_r = (boxes[rest, 2] - boxes[rest, 0]) * (boxes[rest, 3] - boxes[rest, 1])
        union = area_i + area_r - inter
        iou = inter / np.maximum(union, 1e-6)
        order = rest[iou <= iou_thr]
    return keep


def decode(out, conf_thr=CONF):
    """out: [1, 39, 8400] -> boxes(xyxy,640空间) scores cls（无需 sigmoid）"""
    o = out[0].T  # [8400, 39]
    cls_scores = o[:, 4:]
    conf = cls_scores.max(axis=1)
    cls = cls_scores.argmax(axis=1)
    m = conf >= conf_thr
    if not m.any():
        return np.zeros((0, 4)), np.zeros((0,)), np.zeros((0,), dtype=int)
    o, conf, cls = o[m], conf[m], cls[m]
    cx, cy, w, h = o[:, 0], o[:, 1], o[:, 2], o[:, 3]
    boxes = np.stack([cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2], axis=1)
    keep = nms(boxes, conf, cls, IOU_NMS)
    return boxes[keep], conf[keep], cls[keep]


def read_gt(txt, src_size, meta):
    """YOLO txt -> 640 空间 xyxy + 类别"""
    r, pad_x, pad_y = meta
    w, h = src_size
    boxes, cls = [], []
    if not txt.exists():
        return np.zeros((0, 4)), np.zeros((0,), dtype=int)
    for line in txt.read_text(encoding="utf-8").splitlines():
        p = line.split()
        if len(p) < 5:
            continue
        c = int(p[0])
        cx, cy, bw, bh = map(float, p[1:5])
        x1 = (cx - bw / 2) * w * r + pad_x
        y1 = (cy - bh / 2) * h * r + pad_y
        x2 = (cx + bw / 2) * w * r + pad_x
        y2 = (cy + bh / 2) * h * r + pad_y
        boxes.append([x1, y1, x2, y2])
        cls.append(c)
    if not boxes:
        return np.zeros((0, 4)), np.zeros((0,), dtype=int)
    return np.array(boxes), np.array(cls, dtype=int)


def iou_matrix(a, b):
    if len(a) == 0 or len(b) == 0:
        return np.zeros((len(a), len(b)))
    xx1 = np.maximum(a[:, None, 0], b[None, :, 0])
    yy1 = np.maximum(a[:, None, 1], b[None, :, 1])
    xx2 = np.minimum(a[:, None, 2], b[None, :, 2])
    yy2 = np.minimum(a[:, None, 3], b[None, :, 3])
    inter = np.clip(xx2 - xx1, 0, None) * np.clip(yy2 - yy1, 0, None)
    ua = ((a[:, 2] - a[:, 0]) * (a[:, 3] - a[:, 1]))[:, None]
    ub = ((b[:, 2] - b[:, 0]) * (b[:, 3] - b[:, 1]))[None, :]
    return inter / np.maximum(ua + ub - inter, 1e-6)


class Runner:
    def __init__(self, path):
        self.it = tf.lite.Interpreter(model_path=str(path))
        self.it.allocate_tensors()
        self.inp = self.it.get_input_details()[0]
        self.out = self.it.get_output_details()[0]

    def __call__(self, x):
        self.it.set_tensor(self.inp["index"], x)
        self.it.invoke()
        return self.it.get_tensor(self.out["index"])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--num", type=int, default=40, help="抽样张数")
    ap.add_argument("--seed", type=int, default=20260829)
    ap.add_argument("--stems", default="", help="只测指定帧：文本文件，每行一个文件主名")
    args = ap.parse_args()

    names = load_labels()
    print(f"类别数：{len(names)}")

    imgs = sorted(VAL_IMG.glob("*.jpg"))
    if args.stems:
        want = set(l.strip() for l in Path(args.stems).read_text(encoding="utf-8").splitlines() if l.strip())
        imgs = [p for p in imgs if p.stem in want]
        print(f"[筛选] 只测名单内 {len(imgs)} 张")
    else:
        random.Random(args.seed).shuffle(imgs)
        imgs = imgs[: args.num]

    runners = {"新8/29": Runner(NEW), "旧8/26": Runner(OLD)}
    stat = {k: {"det": 0, "hit": 0, "gt": 0, "conf": [], "per_img": []} for k in runners}
    ncls = len(names)
    per_cls = {k: {"gt": np.zeros(ncls, dtype=int), "hit": np.zeros(ncls, dtype=int)} for k in runners}

    for ip in imgs:
        x, meta, src_size = prep(ip)
        gt_b, gt_c = read_gt(VAL_LBL / (ip.stem + ".txt"), src_size, meta)
        n_gt = len(gt_b)
        for tag, run in runners.items():
            pb, pc, pl = decode(run(x))
            hit = 0
            for gi in range(n_gt):
                per_cls[tag]["gt"][gt_c[gi]] += 1
            if n_gt and len(pb):
                iou = iou_matrix(gt_b, pb)
                for gi in range(n_gt):
                    cand = np.where((iou[gi] >= IOU_MATCH) & (pl == gt_c[gi]))[0]
                    if cand.size:
                        hit += 1
                        per_cls[tag]["hit"][gt_c[gi]] += 1
            stat[tag]["det"] += len(pb)
            stat[tag]["gt"] += n_gt
            stat[tag]["hit"] += hit
            stat[tag]["conf"].extend(pc.tolist())
            stat[tag]["per_img"].append((ip.name, n_gt, len(pb), hit))

    print(f"\n抽样 {len(imgs)} 张 val 帧 | 置信度阈值 {CONF} | NMS IoU {IOU_NMS} | 匹配 IoU {IOU_MATCH}\n")
    print(f"{'模型':<10}{'GT框总数':>10}{'检出框':>10}{'GT命中':>10}{'召回率':>10}{'平均置信':>10}{'框/张':>10}")
    for tag, s in stat.items():
        rec = s["hit"] / s["gt"] * 100 if s["gt"] else 0
        mc = np.mean(s["conf"]) if s["conf"] else 0
        print(f"{tag:<10}{s['gt']:>10}{s['det']:>10}{s['hit']:>10}{rec:>9.1f}%{mc:>10.3f}{s['det']/len(imgs):>10.1f}")

    print("\n分类别召回率（只列 GT 框数 >= 5 的类）：")
    print(f"{'类别':<16}{'GT框':>7}{'新8/29':>10}{'旧8/26':>10}{'差值':>9}")
    rows = []
    for c in range(ncls):
        g = int(per_cls["新8/29"]["gt"][c])
        if g == 0:
            continue
        rn = per_cls["新8/29"]["hit"][c] / g * 100
        ro = per_cls["旧8/26"]["hit"][c] / g * 100
        rows.append((names[c], g, rn, ro, rn - ro))
    for nm, g, rn, ro, d in sorted(rows, key=lambda r: -abs(r[4])):
        mark = "  <-- 新明显好" if d >= 5 else ("  <-- 旧明显好" if d <= -5 else "")
        print(f"{nm:<16}{g:>7}{rn:>9.1f}%{ro:>9.1f}%{d:>+8.1f}%{mark}")
    new_only = [names[c] for c in range(ncls)
                if per_cls["新8/29"]["hit"][c] > 0 and per_cls["旧8/26"]["hit"][c] == 0]
    old_only = [names[c] for c in range(ncls)
                if per_cls["旧8/26"]["hit"][c] > 0 and per_cls["新8/29"]["hit"][c] == 0]
    both_zero = [names[c] for c in range(ncls)
                 if per_cls["新8/29"]["gt"][c] > 0
                 and per_cls["新8/29"]["hit"][c] == 0 and per_cls["旧8/26"]["hit"][c] == 0]
    print(f"\n新模型独有检出（旧为 0）：{', '.join(new_only) if new_only else '无'}")
    print(f"旧模型独有检出（新为 0）：{', '.join(old_only) if old_only else '无'}")
    print(f"两个模型都检不出的类（有 GT 但全漏）：{', '.join(both_zero) if both_zero else '无'}")
    rare = [(names[c], int(per_cls["新8/29"]["gt"][c])) for c in range(ncls)
            if 0 < per_cls["新8/29"]["gt"][c] < 5]
    if rare:
        print(f"val 集样本极少的类（GT<5，召回率不可信）："
              + "，".join(f"{n}({g})" for n, g in rare))

    print("\n逐张差异（GT框 / 新检出命中 / 旧检出命中）：")
    worse = better = 0
    for i, (name, n_gt, _, _) in enumerate(stat["新8/29"]["per_img"]):
        nh = stat["新8/29"]["per_img"][i][3]
        oh = stat["旧8/26"]["per_img"][i][3]
        nd = stat["新8/29"]["per_img"][i][2]
        od = stat["旧8/26"]["per_img"][i][2]
        flag = "新胜" if nh > oh else ("旧胜" if oh > nh else "平")
        if nh > oh:
            better += 1
        elif oh > nh:
            worse += 1
        if flag != "平":
            print(f"  {name}  GT={n_gt:<3} 新: {nh}/{nd:<3} 旧: {oh}/{od:<3} -> {flag}")
    print(f"\n汇总：新胜 {better} 张，旧胜 {worse} 张，持平 {len(imgs)-better-worse} 张")

    # 配对 bootstrap：判断差异是否超出噪声
    import json as _json
    new_h = np.array([r[3] for r in stat["新8/29"]["per_img"]], dtype=float)
    old_h = np.array([r[3] for r in stat["旧8/26"]["per_img"]], dtype=float)
    new_g = np.array([r[1] for r in stat["新8/29"]["per_img"]], dtype=float)
    diff = new_h - old_h
    rng = np.random.default_rng(20260829)
    n = len(diff)
    boots = np.array([diff[rng.integers(0, n, n)].mean() for _ in range(10000)])
    lo, hi = np.percentile(boots, [2.5, 97.5])
    mean_d = diff.mean()
    print(f"\n配对 bootstrap（10000 次重采样，指标=每张图命中数差 新-旧）：")
    print(f"  平均差 {mean_d:+.4f} 框/张，95% 置信区间 [{lo:+.4f}, {hi:+.4f}]")
    print(f"  总 GT {int(new_g.sum())} 框，命中差总计 {int(diff.sum()):+d} 框")
    if lo > 0:
        print("  结论：新模型显著更好（置信区间不含 0）")
    elif hi < 0:
        print("  结论：旧模型显著更好（置信区间不含 0）")
    else:
        print("  结论：置信区间跨过 0，两者差异不显著（在噪声范围内）")

    dump = Path(r"<repo>\ml\per_image_hits.json")
    _json.dump([{"name": r[0], "gt": r[1], "new_hit": r[3],
                 "old_hit": stat["旧8/26"]["per_img"][i][3]} for i, r in enumerate(stat["新8/29"]["per_img"])],
               dump.open("w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(f"  逐张数据已存 -> {dump}")


if __name__ == "__main__":
    main()
