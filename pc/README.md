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

类别（23 个，按分组排列）：聊天（聊天按钮/聊天输入框/发送键/聊天唤出点/聊天文字气泡）、
操作（移动摇杆/跳跃键/视角滑动区/动作栏）、交互（点火键/交互键）、
信息栏（白蜡数量/季蜡数量/光翼数量/设置按钮）、世界元素（烛火/先祖/冥龙/光翼拾取/长凳桌）、
玩家（已点火玩家/小黑/其他）。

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
