"""与手机端 VisionLocal 一致的本地启发式检测器（Python 版，用于电脑端测试）。

检测三类固定 UI：
  - bubble 聊天气泡：左下角亮色图标
  - input  聊天输入框：左下角深色横条
  - send   发送/回车键：右下角高饱和彩色键
"""

import cv2
import numpy as np

CLASSES = [
    # 聊天
    "bubble", "input", "send", "reveal", "chat_text",
    # 操作
    "joystick", "jump", "camera", "emote_bar",
    # 交互（通用交互键 + 细分）
    "light", "interact", "hold_interact",
    # 信息栏
    "white_candle", "season_candle", "wing_count", "settings",
    # 世界元素
    "candle", "spirit", "dragon", "winged_light",
    # 椅子（细分）
    "bench_stone", "bench_wood", "bench_other",
    # 玩家
    "player_lit", "player_dark", "other",
    # 遇境场景大门
    "gate_isle", "gate_prairie", "gate_forest", "gate_valley",
    "gate_wasteland", "gate_vault", "gate_eden",
    # 交互细分（坐下交互键已开始标注）
    "sit_interact",
    # 云巢大门（新类，需新标样本）
    "gate_aviary",
    # 新增（2026-08-31，APK素材+玩家叫法核名；无用的已砍）
    "fly_switch",     # 滑翔/飞行切换键（操作）
    "dark_plant",     # 黑暗植物（烧花）
    "crab",           # 螃蟹
    "meditation",     # 冥想打坐点（传送）
    "portal",         # 传送门/漩涡
    "boat",           # 小船/码头
    # 新增（2026-09-13，社交动作键）—— 追加在末尾，旧标签索引不受影响
    "piggyback",      # 背背键（背起好友）
    "hug",            # 抱抱键（拥抱好友）
    "princess_carry", # 公主抱键（横抱/新娘抱）
    # 新增（2026-12-17）—— 同样追加在末尾，旧标签索引不受影响
    "friend_tree",    # 好友树界面（点玩家后弹出的右侧好友树面板）
    "gold_wing_btn",  # 小金人按键（屏幕上的小金人图标按键）
]

# 旧 23 类 → 新 33 类 的索引迁移表（改类目前已标数据用）
OLD_TO_NEW = {
    0: 0, 1: 1, 2: 2, 3: 3, 4: 4, 5: 5, 6: 6, 7: 7, 8: 8, 9: 9,
    10: 10,   # interact → sit_interact
    11: 12,   # white_candle
    12: 13,   # season_candle
    13: 14,   # wing_count
    14: 15,   # settings
    15: 16,   # candle
    16: 17,   # spirit
    17: 18,   # dragon
    18: 19,   # winged_light
    19: 20,   # bench → bench_stone
    20: 23,   # player_lit
    21: 24,   # player_dark
    22: 25,   # other
}


def detect_bubble(img):
    h, w = img.shape[:2]
    x0, x1 = 0, int(w * 0.28)
    y0, y1 = int(h * 0.60), int(h * 0.99)
    roi = cv2.cvtColor(img[y0:y1, x0:x1], cv2.COLOR_BGR2GRAY)
    scale = 4
    small = cv2.resize(roi, (max(1, roi.shape[1] // scale), max(1, roi.shape[0] // scale)))
    small = cv2.GaussianBlur(small, (5, 5), 0)
    _, th = cv2.threshold(small, 160, 255, cv2.THRESH_BINARY)
    contours, _ = cv2.findContours(th, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not contours:
        return None
    c = max(contours, key=cv2.contourArea)
    if cv2.contourArea(c) < 12:
        return None
    M = cv2.moments(c)
    if M["m00"] == 0:
        return None
    cx = int(M["m10"] / M["m00"]) * scale + x0
    cy = int(M["m01"] / M["m00"]) * scale + y0
    return cx, cy


def detect_input(img):
    h, w = img.shape[:2]
    x_max = int(w * 0.35)
    y0, y1 = int(h * 0.70), int(h * 0.99)
    g = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    best, best_len = None, 0
    for y in range(y0, y1, 2):
        run, start = 0, 0
        for x in range(x_max):
            if g[y, x] < 95:
                if run == 0:
                    start = x
                run += 1
                if run > best_len:
                    best_len = run
                    best = (start + run // 2, y)
            else:
                run = 0
    if best_len < int(w * 0.08):
        return None
    return best


def detect_send(img):
    h, w = img.shape[:2]
    x0, x1 = int(w * 0.55), int(w * 0.98)
    y0, y1 = int(h * 0.55), int(h * 0.98)
    roi = img[y0:y1, x0:x1].astype(np.int16)
    b, g, r = cv2.split(roi)
    sat = np.maximum.reduce([r, g, b]) - np.minimum.reduce([r, g, b])
    bright = (r + g + b) / 3.0
    score = sat.astype(np.float32) * np.where(bright > 60, 1.0, 0.3)
    idx = np.unravel_index(int(np.argmax(score)), score.shape)
    if score[idx] < 45:
        return None
    return x0 + idx[1], y0 + idx[0]


def detect_all(img):
    """返回 {'bubble': (x, y) 或 None, ...}（像素坐标）"""
    return {
        "bubble": detect_bubble(img),
        "input": detect_input(img),
        "send": detect_send(img),
    }


def pct(w, h, px):
    if px is None:
        return None
    return (px[0] * 100.0 / w, px[1] * 100.0 / h)
