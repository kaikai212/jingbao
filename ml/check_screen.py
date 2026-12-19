"""问 glm-4.5v 一张截图当前是什么界面。用于核验抓到的帧对不对。"""
import argparse
import base64
import json
import urllib.request
from pathlib import Path

from PIL import Image

KEY = "a3779669cbb647559cb171f1216c26cc.d6DGLGJ04yB1XmOR"
URL = "https://open.bigmodel.cn/api/paas/v4/chat/completions"
TMP = Path(r"<workspace>\test_vlm_tmp.jpg")

Q = ("这是《光·遇》截图。请判断当前最上层的界面是哪一个："
     "A=正常游戏主画面；B=聊天面板（有输入框/发送键/聊天记录）；"
     "C=动作或表情选择列表（一排动作/表情图标让你选）；"
     "D=其他功能菜单（请说明名字）。"
     "第一行只输出【A】/【B】/【C】/【D】，第二行起说明理由并列出关键元素（60字内）。")


def ask(p: Path) -> str:
    with Image.open(str(p)) as im:
        im = im.convert("RGB")
        w, h = im.size
        s = 800 / max(w, h)
        if s < 1:
            im = im.resize((int(w * s), int(h * s)))
        im.save(str(TMP), quality=85)
    b64 = base64.b64encode(TMP.read_bytes()).decode()
    # 注意：glm-4.5v 会先吐思考链，token 给少了正文就是空的（finish_reason=length）
    body = json.dumps({"model": "glm-4.5v", "max_tokens": 1600, "messages": [
        {"role": "user", "content": [
            {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + b64}},
            {"type": "text", "text": Q}]}]}).encode()
    req = urllib.request.Request(URL, data=body, headers={
        "Content-Type": "application/json", "Authorization": "Bearer " + KEY})
    with urllib.request.urlopen(req, timeout=180) as r:
        j = json.loads(r.read().decode("utf-8"))
    ch = j["choices"][0]
    m = ch.get("message", {})
    content = (m.get("content") or "").strip()
    if content:
        return content
    # 正文为空 → 退回思考链，并标注这是不完整结果
    reason = (m.get("reasoning_content") or "").strip()
    return f"[正文被思考链吃光(finish={ch.get('finish_reason')})] {reason[:400]}"


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("paths", nargs="+")
    args = ap.parse_args()
    for p in args.paths:
        print(f"--- {Path(p).name} ---")
        print(ask(Path(p))[:600])
        print()
