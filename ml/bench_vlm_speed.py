"""测不同配置下 VLM 看一张图的耗时，找领航能用的最快档。

领航只需要模型吐一个方向词，不需要长篇大论，
所以重点测：小图 + 极少输出额度 + 关掉思考链 能压到多少秒。
"""
import base64
import json
import time
import urllib.request
from pathlib import Path

from PIL import Image

KEY = "a3779669cbb647559cb171f1216c26cc.d6DGLGJ04yB1XmOR"
URL = "https://open.bigmodel.cn/api/paas/v4/chat/completions"
TMP = Path(r"<workspace>\test_vlm_tmp.jpg")

# 领航提示词：只要一个方向词，禁止解释
Q = ("这是《光·遇》游戏画面。目标：去这张地图里玩家聚集聊天的热点。\n"
     "只回答一个字母，不要任何解释：\n"
     "F=正前方继续走  L=左前方  R=右前方  B=需要后退绕行  J=前方要跳  A=已经到达热点")


def ask(img: Path, model: str, px: int, maxtok: int, thinking: str | None = None) -> tuple[float, str, int]:
    with Image.open(str(img)) as im:
        im = im.convert("RGB")
        w, h = im.size
        s = px / max(w, h)
        if s < 1:
            im = im.resize((int(w * s), int(h * s)))
        im.save(str(TMP), quality=80)
    b64 = base64.b64encode(TMP.read_bytes()).decode()
    body = {"model": model, "max_tokens": maxtok, "messages": [{"role": "user", "content": [
        {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + b64}},
        {"type": "text", "text": Q}]}]}
    if thinking is not None:
        body["thinking"] = {"type": thinking}
    req = urllib.request.Request(URL, data=json.dumps(body).encode(),
                                headers={"Content-Type": "application/json",
                                         "Authorization": "Bearer " + KEY})
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=120) as r:
        j = json.loads(r.read().decode("utf-8"))
    dt = time.time() - t0
    m = j["choices"][0]["message"]
    ans = (m.get("content") or "").strip()[:20]
    if not ans:
        ans = "[空→" + (m.get("reasoning_content") or "")[:8] + "…]"
    return dt, ans, j.get("usage", {}).get("completion_tokens", 0)


if __name__ == "__main__":
    img = Path(r"<workspace>\check_player.png")
    if not img.exists():
        raise SystemExit("缺测试图")
    cases = [
        ("glm-4.5v  900px tok1600(原设置)", "glm-4.5v", 900, 1600, None),
        ("glm-4.5v  512px tok32", "glm-4.5v", 512, 32, None),
        ("glm-4.5v  384px tok32", "glm-4.5v", 384, 32, None),
        ("glm-4.5v  384px tok32 关思考", "glm-4.5v", 384, 32, "disabled"),
        ("glm-4v-flash 384px tok32", "glm-4v-flash", 384, 32, None),
        ("glm-4v-flash 256px tok16", "glm-4v-flash", 256, 16, None),
    ]
    print(f"{'配置':<32}{'耗时':>8}{'输出token':>10}  回答")
    for name, model, px, mt, th in cases:
        try:
            dt, ans, tok = ask(img, model, px, mt, th)
            print(f"{name:<32}{dt:>7.1f}s{tok:>10}  {ans}")
        except Exception as e:
            msg = getattr(e, "read", lambda: b"")()
            try:
                msg = json.loads(msg.decode("utf-8")).get("error", {}).get("message", "")
            except Exception:
                msg = str(e)
            print(f"{name:<32}{'失败':>8}        {msg[:60]}")
