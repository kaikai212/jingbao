# 电脑端：标注 + 识别测试

## 环境

```bash
pip install opencv-python numpy
```

## 1. 抽帧（可选，用于把网上视频变成图片）

```bash
python extract_frames.py --video sky.mp4 --out frames --every 30
```

## 2. 标注

把手机导出的 ZIP 解压（含 `images/`），然后：

```bash
python label.py --data C:/skyai_dataset
```

操作：左侧大图，左键拖拽画框 → 右键删框 → 点框拖动/改大小 → 右侧分类按钮选类别 → 上一张/下一张自动保存。
标注写入 `labels/xxx.txt`（YOLO 框格式：class cx cy w h，归一化 0~1）。

类别（46 个，与 `app/src/main/assets/yolo/labels.txt` 一致，按分组排列）：
聊天（bubble/input/send/reveal/chat_text）、操作（joystick/jump/camera/emote_bar/fly_switch/gold_wing_btn）、
交互（light/interact/hold_interact/sit_interact/piggyback/hug/princess_carry）、
信息栏（white_candle/season_candle/wing_count/settings/friend_tree）、
世界元素（candle/spirit/dragon/winged_light/dark_plant/crab/meditation/portal/boat）、
椅子（bench_stone/bench_wood/bench_other）、玩家（player_lit/player_dark/other）、
遇境大门（gate_isle…gate_aviary 8 扇）。
推荐用 `label_gui.py`（46 类 + 智能标注 + 地图标注 + 训练面板入口）；`label.py` 是旧版轻量标注器。

也可以双击 `start_label.bat`，把数据集目录路径拖进窗口。

## 3. 测试当前识别能力

```bash
python test_recognition.py --data C:/skyai_dataset --out C:/skyai_out
```

输出每类命中率（检测点与标注点距离 < 8% 图片宽算命中），并把标注/检测对比图
写到 `--out`，直接看哪类准、哪类偏。

## 4. 达标后封装回手机

用 `../ml/train_yolo.py` 训练 YOLO11n → `../ml/export_tflite.py` 导出
`sky_yolo_int8.tflite` 放进 `app/src/main/assets/yolo/`，手机端自动优先用模型。
