"""
用 glm-4.5v 给聚类代表图自动命名。
产出：命名建议表（组号 -> 描述 + 建议标签），人工确认后回填。
"""
import base64
import json
import time
import urllib.request
from pathlib import Path

from PIL import Image

KEY = "a3779669cbb647559cb171f1216c26cc.d6DGLGJ04yB1XmOR"
URL = "https://open.bigmodel.cn/api/paas/v4/chat/completions"
MODEL = "glm-4.5v"

PROMPT = (
    "这是《光·遇》游戏或其相关界面的截图。请判断这是："
    "游戏主画面（HUD：摇杆/跳跃/设置/光翼数），还是某个功能界面。"
    "如果是功能界面，说出它的名字（如：聊天面板/好友树/星盘/设置/动作栏/先祖兑换树/衣柜/商店/加载黑屏）。"
    "格式：第一行只写【标签：xxx】，第二行起简述理由（60字内）。看不清就写【标签：不确定】。"
)


TMP_JPG = Path(r"<workspace>\test_vlm_tmp.jpg")


def ask(p: Path, maxtok=1200):
    with Image.open(str(p)) as im:
        im = im.convert("RGB")
        w, h = im.size
        s = 700 / max(w, h)
        if s < 1:
            im = im.resize((int(w * s), int(h * s)))
        im.save(str(TMP_JPG), quality=85)
        b64 = base64.b64encode(TMP_JPG.read_bytes()).decode()
    body = json.dumps({"model": MODEL, "max_tokens": maxtok, "messages": [{"role": "user", "content": [
        {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + b64}},
        {"type": "text", "text": PROMPT}]}]}).encode()
    req = urllib.request.Request(URL, data=body, headers={
        "Content-Type": "application/json", "Authorization": "Bearer " + KEY})
    with urllib.request.urlopen(req, timeout=150) as r:
        j = json.loads(r.read().decode("utf-8"))
    m = j["choices"][0]["message"]
    return (m.get("content") or "").strip(), (m.get("reasoning_content") or "")


def main():
    d = Path(r"<workspace>\skyai_playlog\play_20260829_144247\clusters")
    imgs = sorted(d.glob("*.jpg"))
    imgs = [p for p in imgs if not p.name.startswith("联系表") and ".tmp." not in p.name]
    out = d / "命名建议.jsonl"
    print(f"共 {len(imgs)} 张代表图，模型 {MODEL}\n")
    f = out.open("w", encoding="utf-8")
    for i, p in enumerate(imgs, 1):
        t0 = time.time()
        try:
            content, reasoning = ask(p)
            tag = "?"
            for line in content.splitlines():
                if "标签" in line:
                    tag = line.strip("【】 *#").replace("标签：", "").replace("标签:", "").strip()
                    break
            print(f"[{i:>2}/{len(imgs)}] {p.name[:26]:<28} -> {tag}   ({time.time()-t0:.0f}s)")
            f.write(json.dumps({"img": p.name, "tag": tag, "answer": content,
                                "time_s": round(time.time() - t0, 1)}, ensure_ascii=False) + "\n")
            f.flush()
        except Exception as e:
            print(f"[{i:>2}/{len(imgs)}] {p.name[:26]:<28} -> 失败: {e}")
            f.write(json.dumps({"img": p.name, "tag": "失败", "error": str(e)}, ensure_ascii=False) + "\n")
    f.close()
    print(f"\n完成 -> {out}")


if __name__ == "__main__":
    main()
