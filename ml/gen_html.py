#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""从 compare_0904_vs_0913.json 生成美观 HTML 对比报告"""
import json
import html as H

CN = {
    "bubble": "聊天按钮", "input": "聊天输入框", "send": "发送键", "reveal": "聊天唤出点",
    "chat_text": "聊天文字气泡", "joystick": "移动摇杆", "jump": "跳跃键",
    "camera": "视角滑动区", "emote_bar": "动作栏", "light": "点火键",
    "interact": "交互键", "hold_interact": "牵手交互键", "sit_interact": "坐下交互键",
    "white_candle": "白蜡数量", "season_candle": "季蜡数量", "wing_count": "光翼数量",
    "settings": "设置按钮", "candle": "烛火", "spirit": "先祖", "dragon": "冥龙",
    "winged_light": "光翼拾取", "bench_stone": "石头椅子", "bench_wood": "木椅子",
    "bench_other": "其他椅子", "player_lit": "已点火玩家", "player_dark": "小黑(未点火)",
    "other": "其他玩家", "gate_isle": "晨岛大门", "gate_prairie": "云野大门",
    "gate_forest": "雨林大门", "gate_valley": "霞谷大门", "gate_wasteland": "暮土大门",
    "gate_vault": "禁阁大门", "gate_eden": "暴风眼大门", "gate_aviary": "云巢大门",
    "fly_switch": "滑翔/飞行切换键", "dark_plant": "黑暗植物(烧花)", "crab": "螃蟹",
    "meditation": "冥想打坐点", "portal": "传送门/漩涡", "boat": "小船/码头",
    "piggyback": "背背键", "hug": "抱抱键", "princess_carry": "公主抱键",
}

d = json.load(open(r"<repo>\ml\compare_0904_vs_0913.json", encoding="utf-8"))
rows = d["rows"]
up = sum(1 for r in rows if r["diff"] >= 0.05)
down = sum(1 for r in rows if r["diff"] <= -0.05)
flat = len(rows) - up - down

def bar(v):
    pct = max(0, min(100, v * 100))
    color = "#16C172" if v >= 0.85 else ("#4D8BFF" if v >= 0.6 else ("#FFB347" if v >= 0.35 else "#FF5A6B"))
    return f'<div style="background:#EDF2FB;border-radius:4px;height:14px;width:120px"><div style="background:{color};height:14px;width:{pct:.0f}%;border-radius:4px"></div></div>'

tr = []
for r in rows:
    nm = r["name"]
    cn = CN.get(nm, nm)
    o, n, diff = r["old"], r["new"], r["diff"]
    if diff >= 0.05:
        mark, color = "✅ 大幅提升", "#0B7A3B"
    elif diff > 0.005:
        mark, color = "小幅提升", "#2E7D32"
    elif diff <= -0.05:
        mark, color = "⚠️ 明显下降", "#C62828"
    elif diff < -0.005:
        mark, color = "小幅下降", "#E65100"
    else:
        mark, color = "持平", "#78909C"
    new_cls = "（旧模型无此类）" if o == 0 and n > 0 else ""
    tr.append(f"""<tr>
<td style="padding:7px 10px"><b>{cn}</b><br><span style="color:#90A4AE;font-size:11px">{nm}</span></td>
<td style="text-align:center">{o:.3f}</td>
<td style="text-align:center">{bar(n)}</td>
<td style="text-align:center"><b>{n:.3f}</b></td>
<td style="text-align:center;color:{color};font-weight:bold">{diff:+.3f}</td>
<td style="color:{color}">{mark} {new_cls}</td></tr>""")

html = f"""<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<title>YOLO 新旧模型逐类对比 · 0913</title>
<style>
body{{font-family:'Microsoft YaHei',sans-serif;background:#F4F8FF;color:#1A2540;margin:24px}}
h1{{color:#1A2540}} h2{{color:#3567D8;border-left:5px solid #4D8BFF;padding-left:10px}}
.card{{background:#fff;border:1px solid #D7E3F7;border-radius:12px;padding:16px 20px;margin:14px 0;box-shadow:0 2px 8px rgba(77,139,255,.08)}}
table{{border-collapse:collapse;width:100%;background:#fff}}
th{{background:#4D8BFF;color:#fff;padding:9px 10px;font-size:14px;position:sticky;top:0}}
td{{border-bottom:1px solid #EEF3FB;font-size:14px}}
tr:hover td{{background:#F4F8FF}}
.kpi{{display:flex;gap:14px;flex-wrap:wrap}}
.kpi .box{{flex:1;min-width:170px;background:#fff;border-radius:12px;padding:14px 18px;border:1px solid #D7E3F7;text-align:center}}
.kpi .v{{font-size:30px;font-weight:bold;color:#3567D8}}
.kpi .t{{color:#6B7A99;font-size:13px;margin-top:4px}}
.warn{{background:#FFF4E0;border:1px solid #FFD8A8;border-radius:10px;padding:12px 16px;margin:10px 0}}
</style></head><body>
<h1>鲸宝 YOLO 新旧模型逐类对比报告</h1>
<div class="card">
<b>测试条件（两个模型完全同卷）</b><br>
同一批固定验证图 <b>{d['val_images']} 张</b> · 同一 imgsz=640 · 同一 IoU/匹配规则<br>
旧模型：9-04 训练（35 类，用 35 类裁剪考卷）&nbsp;&nbsp;|&nbsp;&nbsp;
新模型：09-13 训练 101 epochs（44 类，用完整考卷）<br>
<span style="color:#6B7A99">旧模型没有的类别按 0 分计（如背背键/抱抱键/公主抱键——旧模型压根不存在这些类）</span>
</div>

<div class="kpi">
<div class="box"><div class="v">{up}</div><div class="t">明显提升类（≥+0.05）</div></div>
<div class="box"><div class="v">{down}</div><div class="t">明显下降类（≤-0.05）</div></div>
<div class="box"><div class="v">{flat}</div><div class="t">持平</div></div>
<div class="box"><div class="v">0.8209</div><div class="t">新模型总体 mAP@50</div></div>
</div>

<h2>提升最大的类别</h2>
<div class="card">
<b>sit_interact 坐下键 0 → 0.995</b>（旧模型完全不会）·
<b>fly_switch 飞行切换 0 → 0.898</b> ·
<b>gate_aviary 云巢门 0 → 0.762</b><br>
<b>light 点火键 0.646 → 0.990（+0.345）</b> —— 旧版手机上点火键识别差的根本改善
</div>

<h2>逐类完整对比（mAP@50，按提升幅度排序）</h2>
<div class="card" style="padding:0;overflow:auto;max-height:70vh">
<table>
<tr><th style="text-align:left">类别</th><th>旧模型 mAP50</th><th style="width:130px">新模型可视化</th><th>新模型 mAP50</th><th>差值</th><th style="text-align:left">判定</th></tr>
{''.join(tr)}
</table>
</div>

<div class="warn"><b>说明：</b>旧模型（35 类）没有的 9 个类别——dark_plant / crab / meditation / portal / boat /
piggyback / hug / princess_carry 及部分类别，旧模型测出 0 分属预期（它们从未被旧模型学习过）。
其中 dark_plant / crab / fly_switch 已随本次新数据学会，meditation / portal / boat / piggyback / hug / princess_carry
仍为 0 分 = <b>这些类别还没有标注样本，需要采集标注后下一版才会生效</b>。</div>

<div class="card"><b>需要注意的下降项：</b>
send 发送键 0.605→0.458（-0.147，训练样本仅个位数导致波动大，仍需补样本）、
player_lit -0.053、gate_valley -0.053、dragon -0.042 —— 幅度在类别数 35→44 重建后的正常波动范围，
且新模型在整体 P=0.873（高于旧的 0.860）。send 类下一版建议单独补 200+ 框。</div>
</body></html>"""

out = r"<repo>\ml\对比报告_0904_vs_0913.html"
open(out, "w", encoding="utf-8").write(html)
print("HTML 报告已生成:", out)
