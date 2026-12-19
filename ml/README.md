# 光遇本地检测器：数据集与训练

## 1. 在手机里攒数据（推荐）

1. 安装新版 APK → 我的 → 数据集采集。
2. 进游戏，在需要标注的画面点「采集一帧」。
3. 在预览图上点一下目标中心，自动保存一张图 + YOLO 标注。
4. 每个类别至少 50~100 张；聊天气泡/输入框/发送键这三个最关键。

保存位置：

```
Android/data/com.skyai.assistant/files/dataset/
├── images/      （.jpg）
├── labels/      （.txt，YOLO 格式：class cx cy w h）
└── classes.txt
```

也可以用「自动采集」存原始帧，然后在电脑上用 labelImg 或 Roboflow 批量标。

## 2. 训练

```bash
pip install -r requirements.txt
python train_yolo.py --data C:/skyai-dataset --epochs 100
```

脚本会自动把 images/labels 划分成 train/val 并训练 YOLO11n。

## 3. 导出 Android 模型

```bash
python export_tflite.py --weights C:/skyai-dataset/runs/sky_yolo/weights/best.pt
```

把 `sky_yolo_int8.tflite` 与 `labels.txt` 放进：

```
app/src/main/assets/yolo/sky_yolo.tflite
app/src/main/assets/yolo/labels.txt
```

App 的 `VisionLocal` 检测到模型后优先用 YOLO；没有模型时自动退回启发式检测，
所以现在没有模型也能正常用。
