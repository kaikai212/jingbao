"""
把一大堆截图压缩成「十几个不同的画面」。

思路：连续截图里绝大部分是重复帧，先感知哈希去重，再聚类，
最后每个簇只留 1 张代表图 → 人只要看十几张就能给几千张定标签。

用法：python cluster_screens.py --frames <目录> --limit 200
"""
import argparse
import time
from collections import defaultdict
from pathlib import Path

from PIL import Image


def ahash(p: Path, n: int = 12):
    """平均哈希：缩小到 n×n 灰度，按均值二值化成 01 串"""
    try:
        with Image.open(str(p)) as im:
            g = im.convert("L").resize((n, n), Image.BILINEAR)
            px = list(g.getdata())
        avg = sum(px) / len(px)
        return "".join("1" if v > avg else "0" for v in px)
    except Exception:
        return None


def ham(a: str, b: str) -> int:
    return sum(1 for x, y in zip(a, b) if x != y)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--frames", required=True)
    ap.add_argument("--limit", type=int, default=0, help="只处理前 N 张（0=全部）")
    ap.add_argument("--thr", type=int, default=18, help="哈希距离阈值，越小簇越多")
    args = ap.parse_args()

    files = sorted(list(Path(args.frames).glob("*.png")) +
                   list(Path(args.frames).glob("*.jpg")))
    if args.limit:
        files = files[: args.limit]
    if not files:
        raise SystemExit("目录里没有图片")

    print(f"处理 {len(files)} 帧…")
    t0 = time.time()
    hashes = {}
    for i, f in enumerate(files, 1):
        h = ahash(f)
        if h:
            hashes[f] = h
        if i % 50 == 0:
            print(f"  {i}/{len(files)}  用时 {time.time()-t0:.0f}s")
    print(f"哈希完成，用时 {time.time()-t0:.1f}s，有效 {len(hashes)} 帧")

    # 按完全相同的哈希去重
    by_hash = defaultdict(list)
    for f, h in hashes.items():
        by_hash[h].append(f)
    print(f"完全相同的重复帧合并后：{len(by_hash)} 个不同画面")

    # 贪心聚类（每个簇选一个代表，近的归进来）
    reps = list(by_hash.keys())
    clusters = []
    for h in reps:
        for c in clusters:
            if ham(h, c[0]) <= args.thr:
                c[1].append(h)
                break
        else:
            clusters.append([h, [h]])

    clusters.sort(key=lambda c: -len(c[1]))
    print(f"聚类后（阈值 {args.thr}）：{len(clusters)} 个画面组\n")

    # 把「帧 -> 组号」映射存盘，供后续按组打标签
    import json as _json
    mapping = {}
    for gi, (rep, members) in enumerate(clusters, 1):
        for h in members:
            for f in by_hash[h]:
                mapping[f.name] = gi
    map_path = Path(args.frames).parent / "clusters.json"
    map_path.write_text(_json.dumps(mapping, ensure_ascii=False, indent=0), encoding="utf-8")
    print(f"帧->组 映射已存：{map_path}\n")
    print(f"{'组':<4}{'帧数':>6}  代表帧")
    for i, (rep, members) in enumerate(clusters[:20], 1):
        n = sum(len(by_hash[m]) for m in members)
        sample = by_hash[rep][0]
        print(f"{i:<4}{n:>6}  {sample.name}")

    # 导出代表图 + 拼一张联系表，方便人一眼看完
    out = Path(args.frames).parent / "clusters"
    out.mkdir(parents=True, exist_ok=True)
    top = clusters[:24]
    reps_files = []
    for i, (rep, members) in enumerate(top, 1):
        src = by_hash[rep][0]
        dst = out / f"{i:02d}_{src.stem}.jpg"
        try:
            with Image.open(str(src)) as im:
                # 光遇是横屏 2780x1264（约 2.2:1），代表图必须保持横屏比例。
                # 之前写成 420x975 的竖版，看起来又瘦又怪（用户当场指出）。
                im.convert("RGB").resize((440, 200), Image.BILINEAR).save(dst, quality=80)
            reps_files.append((i, dst, sum(len(by_hash[m]) for m in members)))
        except Exception:
            pass

    # 联系表：6 列网格，每格左上角标组号
    if reps_files:
        cols = 6
        rows = (len(reps_files) + cols - 1) // cols
        # 单元格也要横屏比例（2.2:1），否则整张表都是竖条
        cw, ch = 330, 150
        sheet = Image.new("RGB", (cols * cw, rows * ch), (245, 245, 245))
        from PIL import ImageDraw
        draw = ImageDraw.Draw(sheet)
        for idx, (i, f, n) in enumerate(reps_files):
            r, c = divmod(idx, cols)
            x, y = c * cw, r * ch
            try:
                with Image.open(str(f)) as im:
                    im = im.convert("RGB").resize((cw - 8, ch - 8), Image.BILINEAR)
                    sheet.paste(im, (x + 4, y + 4))
            except Exception:
                pass
            draw.rectangle([x + 4, y + 4, x + 60, y + 30], fill=(20, 20, 20))
            draw.text((x + 14, y + 10), f"#{i}", fill=(255, 255, 0))
        sheet_path = out / "联系表.jpg"
        sheet.save(sheet_path, quality=85)
        print(f"\n代表图已导出：{out}")
        print(f"联系表（打开这张就能一次看完）：{sheet_path}")
        print("\n请按组号告诉我每个是什么，例如：1=游戏主画面 2=聊天 3=好友树 …")

    print(f"\n结论：{len(files)} 帧 → {len(clusters)} 组，"
          f"你只要看 {len(reps_files)} 张代表图就能给全部定标签。")


if __name__ == "__main__":
    main()
