# 第三方组件与许可声明 / Third-Party Notices

本项目整体以 **GNU Affero General Public License v3.0 (AGPL-3.0)** 发布（见 `LICENSE`）。
以下为项目使用/分发的第三方组件与资源：

| 组件 / 文件 | 用途 | 许可 | 说明 |
|---|---|---|---|
| [Ultralytics YOLO](https://github.com/ultralytics/ultralytics)（YOLO11n / YOLO26n 训练与导出） | 训练/导出 `assets/yolo/sky_yolo.onnx`；`ml/train_yolo.py` 推理导出 | **AGPL-3.0** | `sky_yolo.onnx` 及其衍生模型受 AGPL-3.0 约束；再分发/提供服务需遵守 AGPL-3.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime)（Android / Python） | 加载运行 `.onnx` 模型 | MIT | |
| [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)（PP-OCRv4 det/rec 模型） | `assets/ppocr_det_v4.onnx`、`assets/ppocr_rec_v4_mobile.onnx`、`ppocr_keys.txt` | Apache-2.0 | 来自官方预训练模型 |
| [BAAI BGE](https://github.com/FlagOpen/FlagEmbedding)（`bge-small-zh` 等） | `assets/localjudge/bge.onnx` + `head.bin` + `vocab.txt` | MIT | 用于本地文本判定（LocalJudge） |
| jieba 词典 | `assets/han_words.txt`（按词频筛出的 2 字词） | MIT | 来源 jieba 项目 |
| [Google ML Kit](https://developers.google.com/ml-kit) / TFLite | 屏幕分类 `screen_cls.tflite` | Apache-2.0 / Google APIs 条款 | 训练/导出脚本见 `ml/` |
| 自训练权重 `screen_cls.tflite`、`map_cls.onnx`、`behavior_model.bin`、`localjudge/head.bin` | 屏幕/地图/行为/文本判定 | 随本项目 AGPL-3.0 发布 | 不含任何游戏原始素材 |

> 说明：本仓库**不包含**《光·遇》的游戏美术、音频、地图原始数据、APK 或解包资源；训练数据集（截图/标注）与日志也**不在仓库内**（涉及版权与隐私，需使用者自行采集并标注）。
> 本项目与 thatgamecompany / 网易无关，未获其授权或认可。
