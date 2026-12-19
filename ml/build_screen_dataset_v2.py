"""
把「用户确认过的组标签」回填到全部帧上，生成界面分类数据集 v2。

标签来源（可信度递减）：
  1. 用户亲口确认：#16=纯黑屏过渡(loading)  #20=雨林云层里(仍是游戏画面！)
  2. glm-4.5v 自动命名（游戏主画面/星盘/聊天面板/鲸宝页面/分享面板）
方法：复现"前150帧"那次聚类（确定性，同文件同序同结果）作为码本，
      全部 450 帧按哈希最近邻归到码本组，超出阈值的不收（宁缺勿错）。

输出：<workspace>\\skyai_screens_v2\\{train,val}\\{game,chat,black,menu}\\
"""
import random
import time
from collections import Counter, defaultdict
from pathlib import Path

from PIL import Image

FRAMES = Path(r"<workspace>\skyai_playlog\play_20260829_144247\frames")
DATASET = Path(r"<workspace>\skyai_dataset")
OUT = Path(r"<workspace>\skyai_screens_v2")
SIZE = 224
THR = 18
CODEBOOK_N = 150          # 用户看过的联系表来自前 150 帧那次聚类
CODEBOOK_THRESHOLD = 18

NAMES = [l.strip() for l in
         (Path(r"app\src\main\assets\yolo\labels.txt")
          .read_text(encoding="utf-8").splitlines()) if l.strip()]

# ---- 组号 -> 界面标签（glm-4.5v 命名 + 用户确认修正） ----
GROUP_LABEL = {}
for g in (1, 2, 5, 9, 10, 11, 12, 13, 14, 17, 18, 19, 20, 21, 22, 23, 24):
    GROUP_LABEL[g] = "game"          # 20 号用户确认是雨林云层，仍在游戏内
for g in (6, 7, 15):
    GROUP_LABEL[g] = "chat"          # 星盘：暂归 chat 大类（都是"打开的界面"）
GROUP_LABEL[8] = "chat"
# 3=鲸宝App页面 / 4=安卓分享面板：各只剩 1 张，且都不是光遇菜单，
# 留着既训不出东西又会误导（会被当成"菜单"的代表），本次**不收录**。
GROUP_LABEL[16] = "black"            # 用户确认：纯黑屏，地图切换过渡

# 参与训练的类（menu 已录够 31 张，纳入）
CLASSES_TO_TRAIN = ("game", "chat", "black", "menu")

HUD = {"joystick", "settings", "jump", "wing_count"}
CHATC = {"input", "send"}


def mean_brightness(p: Path) -> float | None:
    """整图平均亮度(0~255)，用于挑出近纯黑的过渡帧"""
    try:
        with Image.open(str(p)) as im:
            g = im.convert("L").resize((32, 32), Image.BILINEAR)
            return sum(list(g.getdata())) / (32 * 32)
    except Exception:
        return None


def ahash(p: Path, n: int = 12):
    try:
        with Image.open(str(p)) as im:
            g = im.convert("L").resize((n, n), Image.BILINEAR)
            px = list(g.getdata())
        avg = sum(px) / len(px)
        return "".join("1" if v > avg else "0" for v in px)
    except Exception:
        return None


def ham(a, b):
    return sum(1 for x, y in zip(a, b) if x != y)


def bucket_by_labels(cls: set) -> str:
    """标注数据集的帧：按检测类别反推（无黑屏样本，只能给 game/chat）"""
    if cls & CHATC:
        return "chat"
    if cls & HUD:
        return "game"
    world = sum(1 for n in cls if n in {
        "player_dark", "player_lit", "candle", "white_candle", "season_candle", "spirit",
        "light", "interact", "hold_interact", "sit_interact", "emote_bar",
        "chat_text", "bubble", "winged_light", "dragon"} or n.startswith("gate_")
        or n.startswith("bench_"))
    return "game" if world >= 3 else "game"   # 有标注的基本都在游戏里


def main():
    files = sorted(list(FRAMES.glob("*.png")) + list(FRAMES.glob("*.jpg")))
    hashes = {}
    for f in files:
        h = ahash(f)
        if h:
            hashes[f] = h
    print(f"有效帧 {len(hashes)}/{len(files)}")

    # --- 码本：复现前 150 帧那次聚类 ---
    book = []
    for f in list(hashes)[:CODEBOOK_N]:
        h = hashes[f]
        for c in book:
            if ham(h, c[0]) <= CODEBOOK_THRESHOLD:
                c[1].append(f)
                break
        else:
            book.append([h, [f]])
    rep_to_label = {i: GROUP_LABEL.get(i) for i in range(1, len(book) + 1)}
    print(f"码本 {len(book)} 组，有标签的 {sum(1 for v in rep_to_label.values() if v)} 组")

    # --- 全部帧按最近邻归组 ---
    labeled = []
    unmatched = 0
    for f, h in hashes.items():
        best, bd = None, 10 ** 9
        for i, (rep, _) in enumerate(book, 1):
            d = ham(h, rep)
            if d < bd:
                bd, best = d, i
        lab = rep_to_label.get(best) if bd <= THR + 6 else None
        if lab:
            labeled.append((f, lab))
        else:
            unmatched += 1
    print(f"回填成功 {len(labeled)} 帧，无法归组（宁缺勿错）{unmatched} 帧")
    print("  分布：", dict(Counter(l for _, l in labeled)))

    # --- 标注数据集补充 game/chat + black（量大、免费） ---
    # black = 完全无标注 **且** 画面几乎全黑（过门/切图的过渡帧）。
    # 实测数据集里有 33 张平均亮度<20 的近纯黑帧，不用用户专门录。
    BLACK_BRIGHTNESS = 25.0
    n_black = 0
    for t in sorted((DATASET / "labels").glob("*.txt")):
        img = DATASET / "images" / (t.stem + ".jpg")
        if not img.exists():
            continue
        lines = [l for l in t.read_text(encoding="utf-8").splitlines() if l.strip()]
        if lines:
            cls = set()
            for line in lines:
                p = line.split()
                if len(p) >= 5 and 0 <= int(p[0]) < len(NAMES):
                    cls.add(NAMES[int(p[0])])
            if cls:
                labeled.append((img, bucket_by_labels(cls)))
        else:
            b = mean_brightness(img)
            if b is not None and b < BLACK_BRIGHTNESS:
                labeled.append((img, "black"))
                n_black += 1
    # --- 用户手工录的菜单帧（capture_menu.py 产出）---
    RAW = Path(r"<workspace>\skyai_screens_raw")
    MIN_MENU = 30          # 少于这个数不收，训不出东西还拖累别的类
    menu_frames = []
    # 抓错的批次：emote_panel 的 20:35 那批抓到的是好友树/游戏画面，不是动作栏
    BAD_PREFIXES = ("emote_panel_2035",)
    for d in sorted(RAW.iterdir()) if RAW.exists() else []:
        if not d.is_dir() or d.name.startswith("_probe"):
            continue
        menu_frames += [p for p in d.glob("*.png")
                        if not p.name.startswith(BAD_PREFIXES)]
    if len(menu_frames) >= MIN_MENU:
        for p in menu_frames:
            labeled.append((p, "menu"))
        print(f"收录手工录制的菜单帧 {len(menu_frames)} 张 -> menu 类")
    elif menu_frames:
        print(f"已有手工菜单帧 {len(menu_frames)} 张，不足 {MIN_MENU} 张，本轮不收（继续录）")

    print(f"从标注数据集白捡黑屏帧 {n_black} 张（无标注且亮度 < {BLACK_BRIGHTNESS}）")

    # --- 落盘 ---
    # 沙箱禁止删除（rmtree/unlink 都会 FAIL_CLOSED），所以每次写到带时间戳的新目录
    out = OUT.parent / (OUT.name + "_" + time.strftime("%m%d_%H%M%S"))
    rng = random.Random(20260829)
    by_cls = defaultdict(list)
    dropped = Counter(l for _, l in labeled if l not in CLASSES_TO_TRAIN)
    for src, lab in labeled:
        if lab in CLASSES_TO_TRAIN:
            by_cls[lab].append(src)
    if dropped:
        print(f"未收录（样本不足/不代表光遇界面）：{dict(dropped)}")
    ok = Counter()
    for lab, lst in by_cls.items():
        rng.shuffle(lst)
        n_val = max(1, round(len(lst) * 0.15))
        for i, src in enumerate(lst):
            split = "val" if i < n_val else "train"
            dst = out / split / lab / f"{split}_{lab}_{i:05d}.jpg"
            try:
                dst.parent.mkdir(parents=True, exist_ok=True)
                with Image.open(str(src)) as im:
                    im = im.convert("RGB")
                    # 光遇是横屏 2780x1264（2.2:1）。
                    # 之前用「居中裁正方形」，会把左边的摇杆和右边的设置/跳跃键全裁掉——
                    # 而 HUD 恰恰是判断"在游戏里"最关键的证据！
                    # 改成整图缩放（会横向压缩变形，但 CNN 分类不受影响，且信息完整）。
                    im.resize((SIZE, SIZE), Image.BILINEAR).save(dst, quality=90)
                ok[(split, lab)] += 1
            except Exception as e:
                print(f"  存图失败 {src.name}: {e}")

    # --- 过采样少数类（black/menu） ---
    base = ok[("train", "game")]
    for lab in ("black", "menu"):
        d = out / "train" / lab
        if not d.exists():
            print(f"⚠️ {lab} 类样本为 0，跳过（需要专门录制：过门看黑屏、逐个开菜单）")
            continue
        cur = len(list(d.glob("*.jpg")))
        factor = max(1, min(12, base // max(cur, 1)))
        files = [p for p in d.glob("*.jpg") if not p.name.startswith("aug")]
        for k in range(1, factor):
            for p in files:
                (d / f"aug{k}_{p.name}").write_bytes(p.read_bytes())
        print(f"过采样 {lab}: {cur} -> {len(list(d.glob('*.jpg')))}")

    print(f"\n数据集 -> {out}")
    for split in ("train", "val"):
        print("  " + split.ljust(6) + "  ".join(
            f"{c}={ok[(split, c)]}" for c in ("game", "chat", "black", "menu")))


if __name__ == "__main__":
    main()
