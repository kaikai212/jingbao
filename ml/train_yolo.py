"""
光遇本地检测器训练脚本（YOLO11n）。

用法：
  1) 手机 App「我的 → 数据集采集」攒截图并打标；
  2) 把 Android/data/com.skyai.assistant/files/dataset/ 复制到电脑；
  3) 按标注划分 train/val（下面有自动划分逻辑，也可手工整理）；
  4) pip install -r requirements.txt
  5) python train_yolo.py --data C:/skyai-dataset --epochs 100

精进模式：如果数据集里已经有一版 sky_yolo/best.pt，会自动从它继续微调
（低学习率 + 冻结骨干），而不是从 COCO 重新开始；每天标完新框跑一遍即可。
"""

import sys
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass
import argparse
import shutil
import sys
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "pc"))
from ui_positions import compute_ui_positions, print_summary  # noqa: E402


def split_dataset(root: Path, val_ratio: float = 0.15, seed: int = 42,
                  min_per_class: int = 30, dry: bool = False):
    """把 train/ val/ images/ 三处的图**收拢后统一重分**为 train/ 与 val/。

    v8.19g269（2026-10-20 用户实锤）：旧实现只读 `images/`，而划分一次后该目录恒为空
      → 每次训练都 `if not images: return`（静默跳过）→ 新拍的 300 张全落 train，
      val 三周不变 ✗ 于是"新数据练了，验证集根本测不出来"。

    新规则：
      ① 收拢 train/images + val/images + images/（stem 去重，先到先得）
      ② **按类分层**：每个类在 val 里至少 `min_per_class` 个框（稀有类优先补），
         再用随机图把 val 补到 val_ratio（上限 30%，防小数据集 val 过大）
      ③ 固定 seed → 可复现；数据不变时划分结果也不变
      ④ dry=True 只打印分配结果，不动文件
    """
    import random, shutil, re
    # v8.19g270：**数据集已由 rebuild_train.py 划好时不要重复划分** —— 否则会覆盖它固定/扩卷的考卷。
    tr_d = root / "train" / "images"; va_d = root / "val" / "images"
    if tr_d.exists() and va_d.exists() and any(tr_d.iterdir()) and any(va_d.iterdir()):
        print("[划分] train/ 与 val/ 均非空 → 沿用 rebuild_train.py 的划分（不重复切分）")
        return
    rng = random.Random(seed)

    exts = (".jpg", ".jpeg", ".png")
    # ---- ① 收拢（先 train、再 val、再 images）----
    img_of, lbl_of = {}, {}
    for split in ("train", "val", ""):
        base = root / split if split else root
        for sub, store in (("images", img_of), ("labels", lbl_of)):
            d = base / sub
            if not d.exists():
                continue
            for p in d.iterdir():
                if sub == "images":
                    if p.suffix.lower() in exts and p.stem not in store:
                        store[p.stem] = p
                elif p.suffix.lower() == ".txt" and p.stem not in store:
                    store[p.stem] = p
    stems = [k for k in img_of if k in lbl_of]      # 只收"图+标签都在"的
    missing = [k for k in img_of if k not in lbl_of]
    if not stems:
        print("[划分] 没有可用的 图+标签 配对，跳过")
        return
    print(f"[划分] 收拢到 {len(stems)} 组（train/val/images 合并去重）"
          + (f"；缺标签 {len(missing)} 张已忽略" if missing else ""))

    # ---- ② 每张图包含哪些类 ----
    cls_of, cls_boxes, cls_imgs = {}, {}, {}
    for st in stems:
        cs, nb = set(), {}
        try:
            for line in open(lbl_of[st], encoding="utf-8", errors="ignore"):
                p = line.split()
                if len(p) >= 5:
                    c = int(p[0]); cs.add(c); nb[c] = nb.get(c, 0) + 1
        except Exception:
            pass
        cls_of[st] = cs
        for c, n in nb.items():
            cls_boxes[c] = cls_boxes.get(c, 0) + n
            cls_imgs.setdefault(c, []).append(st)

    # ---- ③ 分层挑 val：稀有类优先 ----
    n_total = len(stems)
    cap = max(1, int(n_total * min(0.30, max(val_ratio, 0.10))))
    val = set()
    val_box = {}
    for c in sorted(cls_boxes, key=lambda x: cls_boxes[x]):      # 框少的类先补
        pool = [st for st in sorted(cls_imgs.get(c, [])) if st not in val]
        rng.shuffle(pool)
        i = 0
        while val_box.get(c, 0) < min_per_class and i < len(pool) and len(val) < cap:
            st = pool[i]; i += 1
            if st in val:
                continue
            val.add(st)
            for cc, n in [(cc, 1) for cc in cls_of[st]]:
                val_box[cc] = val_box.get(cc, 0) + 1
    # ---- 补到 val_ratio ----
    rest = [st for st in sorted(stems) if st not in val]
    rng.shuffle(rest)
    target = max(int(n_total * val_ratio), len(val))
    while len(val) < min(target, cap) and rest:
        val.add(rest.pop())

    val_l = sorted(val)
    tr_l = [st for st in sorted(stems) if st not in val]
    # ---- 统计（如实报：每类 val 框数）----
    def boxes_in(subset):
        m = {}
        for st in subset:
            for line in open(lbl_of[st], encoding="utf-8", errors="ignore"):
                p = line.split()
                if len(p) >= 5:
                    m[int(p[0])] = m.get(int(p[0]), 0) + 1
        return m
    vb = boxes_in(val_l)
    names = {}
    yml = root / "data.yaml"
    if yml.exists():
        for line in open(yml, encoding="utf-8", errors="ignore"):
            mm = re.match(r"\s*(\d+):\s*(\S+)", line)
            if mm:
                names[int(mm.group(1))] = mm.group(2)
    thin = [(names.get(c, str(c)), cls_boxes[c], vb.get(c, 0)) for c in sorted(cls_boxes)]
    thin = [x for x in thin if x[2] < min_per_class]
    print(f"[划分] 共 {n_total} 张 → train {len(tr_l)} / val {len(val_l)}（val 目标 {val_ratio:.0%}，分层下限 {min_per_class}/类）")
    if thin:
        print("[划分] ⚠ 这些类在 val 里仍不足下限（总数太少，已尽量多分）：")
        for n_, tot, got in thin:
            print(f"         {n_:16s} 全库 {tot:5d} 框 → val {got:4d} 框")

    if dry:
        print("[划分] dry-run：未改动任何文件")
        return

    # ---- ④ 拷贝到暂存 → 清空 → 按分配写回（安全可回滚）----
    stage = root / "_split_stage"
    if stage.exists():
        shutil.rmtree(stage)
    (stage / "images").mkdir(parents=True, exist_ok=True)
    (stage / "labels").mkdir(parents=True, exist_ok=True)
    for st in stems:
        shutil.copy2(img_of[st], stage / "images" / img_of[st].name)
        shutil.copy2(lbl_of[st], stage / "labels" / lbl_of[st].name)
    print(f"[划分] 已暂存 {len(stems)} 组到 _split_stage（回滚点）")

    for split in ("train", "val"):
        for sub in ("images", "labels"):
            d = root / split / sub
            if d.exists():
                for p in d.iterdir():
                    if p.is_file():
                        p.unlink()
            else:
                d.mkdir(parents=True, exist_ok=True)
    for st, split in [(st, "val") for st in val_l] + [(st, "train") for st in tr_l]:
        shutil.copy2(stage / "images" / img_of[st].name, root / split / "images" / img_of[st].name)
        shutil.copy2(stage / "labels" / lbl_of[st].name, root / split / "labels" / lbl_of[st].name)
    # 旧 val/ 里可能存在但未被收拢的残留文件不动；stage 保留供核对
    print(f"[完成] 共 {n_total} 张，已分层划分 train/val（暂存目录 _split_stage 可删除）")


def make_overfit_cb(patience=8, drop=0.003):
    """2026-12-18：过拟合自动停（Ultralytics on_fit_epoch_end 回调，11 / 26 通用）。
    判据（验证集，每轮算完 val 后）：
      A. 明显过拟合：已连续 ≥3 轮没刷新 mAP50-95 峰值，且比峰值回落 ≥ drop，
         同时 val/box_loss 比峰值那轮回升 >1% → 立即停；
      B. 停滞保底：连续 patience 轮 mAP50-95 没刷新峰值 → 停。
    停时 trainer.stop=True → Ultralytics 跳出训练、用峰值 best.pt 做 final_eval 后正常收尾。
    """
    st = {"best": -1.0, "best_ep": 0, "best_box": float("nan"), "stale": 0, "done": False}

    def cb(trainer):
        try:
            if st["done"] or getattr(trainer, "stop", False):
                return
            m = getattr(trainer, "metrics", None) or {}
            cur = m.get("metrics/mAP50-95(B)")
            if cur is None:
                return
            cur = float(cur)
            vbox = m.get("val/box_loss")
            vbox = float(vbox) if vbox is not None else float("nan")
            ep = int(getattr(trainer, "epoch", 0)) + 1
            if cur > st["best"] + 1e-9:
                st["best"], st["best_ep"], st["best_box"], st["stale"] = cur, ep, vbox, 0
                return
            st["stale"] += 1
            bb = st["best_box"]
            overfit = (st["stale"] >= 3 and cur <= st["best"] - drop and
                       bb == bb and vbox == vbox and vbox > bb * 1.01)
            why = ""
            if overfit:
                why = (f"val mAP50-95 从峰值 {st['best']:.3f}(@ep{st['best_ep']}) 回落 {st['best'] - cur:.3f}，"
                       f"val/box_loss {bb:.3f}→{vbox:.3f} 回升，已 {st['stale']} 轮没新高")
            elif patience > 0 and st["stale"] >= patience:
                why = f"连续 {st['stale']} 轮 mAP50-95 没刷新峰值 {st['best']:.3f}(@ep{st['best_ep']})（停滞/过拟合）"
            if why:
                st["done"] = True
                trainer.stop = True
                print(f"\n[过拟合自动停] epoch {ep}：{why} → 停训，保留峰值 best.pt（ep{st['best_ep']}）并做最终验证", flush=True)
        except Exception as e:
            print(f"[过拟合监测] 跳过（{e}）", flush=True)

    return cb


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="数据集根目录")
    ap.add_argument("--epochs", type=int, default=50,
                    help="精进模式建议 30~50；首次全量训练用 100~120")
    ap.add_argument("--imgsz", type=int, default=640)
    ap.add_argument("--batch", type=int, default=8,
                    help="低内存训练建议 4~8；Windows 页面文件小时不要用 16")
    ap.add_argument("--workers", type=int, default=2,
                    help="Windows DataLoader worker 数；内存不足时用 1~2")
    ap.add_argument("--plots", type=int, default=0,
                    help="是否生成训练过程图；0=关闭，可显著减少内存")
    ap.add_argument("--cache", type=int, default=0,
                    help="是否缓存图片到内存/磁盘；0=关闭")
    ap.add_argument("--weights", default="",
                    help="起始权重；留空则自动：有 sky_yolo/best.pt 用它继续，否则 yolo11n.pt")
    ap.add_argument("--lr0", type=float, default=0.0,
                    help="起始学习率；0 表示自动（精进 0.002，首次 0.01）")
    ap.add_argument("--freeze", type=int, default=-1,
                    help="冻结前 N 层；-1 表示自动（精进冻结 10 层，首次不冻结）")
    ap.add_argument("--fliplr", type=float, default=0.0,
                    help="水平翻转概率。固定 UI 靠位置区分（跳跃/摇杆），默认 0 保持位置一致")
    ap.add_argument("--device", default="",
                    help="训练设备；留空自动：有 NVIDIA 显卡用 0，否则 cpu")
    ap.add_argument("--val-ratio", type=float, default=0.15, help="验证集比例（默认 15%%）")
    ap.add_argument("--val-min-per-class", type=int, default=30,
                    help="分层下限：每个类在 val 里至少多少框（稀有类优先补）")
    ap.add_argument("--patience", type=int, default=0,
                    help="早停耐心：0=关闭（用户选多少 epoch 就跑多少）；>0 = N 轮无改善才停")
    # 2026-12-18 用户："给 11 和 26 都加上，发现过拟合就自动停训完成"
    ap.add_argument("--overfit-stop", type=int, default=1,
                    help="过拟合自动停：1=开（默认，11/26 都生效）/ 0=关")
    ap.add_argument("--overfit-patience", type=int, default=8,
                    help="过拟合早停：mAP50-95 连续 N 轮不刷新峰值 → 自动停训（保留峰值 best.pt）")
    ap.add_argument("--overfit-drop", type=float, default=0.003,
                    help="过拟合判据：mAP50-95 比峰值回落超过该值、且 val/box_loss 回升 → 提前停")
    ap.add_argument("--name", default="sky_yolo", help="训练输出目录名")
    ap.add_argument("--ver", default="11", choices=["11", "26"],
                    help="检测底座：11=yolo11n（默认）/ 26=yolo26n（端到端无 NMS；输出默认 sky_yolo26）")
    ap.add_argument("--no-deploy", action="store_true",
                    help="训练完不自动更新标注器模型（调试用）")
    ap.add_argument("--split-only", action="store_true", help="只划分数据集，不训练")
    args = ap.parse_args()

    root = Path(args.data)
    if not root.exists():
        raise SystemExit(f"数据集目录不存在：{root}")

    split_dataset(root, val_ratio=args.val_ratio, min_per_class=args.val_min_per_class)
    if args.split_only:
        return

    from ultralytics import YOLO

    # 自动选择起始权重：优先上次训练好的模型（精进），否则 COCO 预训练（首次）
    # 2026-12-18：支持 --ver 26（YOLO26n 端到端）——输出目录默认 sky_yolo26，与 11 的 sky_yolo 分开
    ML_ROOT = Path(__file__).resolve().parent
    if args.ver == "26":
        base_w = ML_ROOT / "weights" / "yolo26n.pt"
        if not base_w.exists():
            base_w = ML_ROOT / "yolo26n.pt"
        if args.name == "sky_yolo":
            args.name = "sky_yolo26"
    else:
        base_w = ML_ROOT / "yolo11n.pt"
        if not base_w.exists():
            base_w = Path("yolo11n.pt")
    prev_best = root / "runs" / args.name / "weights" / "best.pt"
    if args.weights:
        weights = Path(args.weights)
    elif prev_best.exists():
        weights = prev_best
    else:
        weights = base_w

    incremental = weights.exists() and weights.name not in ("yolo11n.pt", "yolo26n.pt")
    # 只要当前有一版 best.pt，训练前一律备份（包括“全新训练”也会覆盖它）
    cur_best = root / "runs" / args.name / "weights" / "best.pt"
    if cur_best.exists():
        backup_dir = root / "runs" / args.name / "backups"
        backup_dir.mkdir(parents=True, exist_ok=True)
        stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
        backup = backup_dir / f"best_{stamp}.pt"
        shutil.copy2(cur_best, backup)
        print(f"[备份] 训练前已备份当前模型到 {backup}")
    if incremental:
        print(f"[精进] 从 {weights} 继续微调")

    lr0 = args.lr0 if args.lr0 > 0 else (0.002 if incremental else 0.01)
    freeze = args.freeze if args.freeze >= 0 else (10 if incremental else 0)
    import torch
    device = args.device or ("0" if torch.cuda.is_available() else "cpu")
    print(f"[配置] weights={weights} incremental={incremental} "
          f"lr0={lr0} freeze={freeze} fliplr={args.fliplr} device={device}")
    if device != "cpu":
        print(f"[GPU] 使用 {torch.cuda.get_device_name(0)}")

    model = YOLO(str(weights))
    if args.overfit_stop:
        try:
            model.add_callback("on_fit_epoch_end", make_overfit_cb(args.overfit_patience, args.overfit_drop))
            print(f"[过拟合自动停] 已开启：mAP50-95 连续 {args.overfit_patience} 轮不新高 或 "
                  f"回落≥{args.overfit_drop:.3f}+val/box_loss回升 → 自动停训（保留峰值 best.pt）")
        except Exception as e:
            print(f"[提示] 注册过拟合监测失败：{e}")
    results = model.train(
        data=str(root / "data.yaml"),
        epochs=args.epochs,
        imgsz=args.imgsz,
        batch=args.batch,
        workers=args.workers,
        lr0=lr0,
        freeze=freeze,
        fliplr=args.fliplr,
        patience=args.patience,   # v8.19g268：原硬编码 30（用户选 150 轮却在第 33 轮被早停掐断）
                                  # → 改为可配，默认 0 = 关闭早停，选多少跑多少
        plots=bool(args.plots),
        cache=bool(args.cache),
        device=device,
        project=str(root / "runs"),
        name=args.name,
        exist_ok=True,
    )

    # 把新模型同步到标注器使用的路径，方便直接点「✨智能标注」
    best = root / "runs" / args.name / "weights" / "best.pt"
    if best.exists() and not args.no_deploy:
        if args.ver == "26":
            # YOLO26 不覆盖 pc/sky_yolo.pt（标注器默认模型仍是 11）；单独放一份
            dsts = (
                ML_ROOT / "sky_yolo26.pt",
                ML_ROOT.parent / "pc" / "sky_yolo26.pt",
            )
        else:
            _repo = Path(__file__).resolve().parent.parent
            dsts = (
                _repo / "pc" / "sky_yolo.pt",
                _repo / "ml" / "sky_yolo.pt",
            )
        for dst in dsts:
            try:
                shutil.copy2(best, dst)
                print(f"[部署] 已更新标注器模型：{dst}")
            except Exception as e:
                print(f"[提示] 更新 {dst} 失败：{e}")

    # 用最新标注统计固定 UI 位置先验（供智能标注/测验过滤跑偏框）
    try:
        compute_ui_positions([
            root / "train" / "labels",
            root / "val" / "labels",
        ])
        print("[先验] 已更新 ui_positions.json")
        print_summary()
    except Exception as e:
        print(f"[提示] 生成位置先验失败：{e}")
    print(f"[完成] 训练结果：{results}")


if __name__ == "__main__":
    main()
