# 鲸宝（Jingbao）· SkyAIAssistant

> 基于 **YOLO + 本地视觉 + 多模态大模型** 的 Android 端《光·遇》游戏助手（学习/研究用）。
> 不是脚本宏，也不是外挂注入：通过 Android 无障碍服务 + 截屏，让模型像人一样 **观察 → 思考 → 行动 → 看结果 → 改主意**。

> [!WARNING]
> **仅供学习与技术研究使用。**
> 在《光·遇》中使用自动化操作可能违反其用户协议并导致账号被封禁，风险自负。
> 本项目**不包含**任何游戏素材、解包资源、账号数据或训练数据集，也不提供任何反封号/绕过反作弊的能力。
> 不得用于商业代练、外挂售卖或破坏游戏公平性的用途。与 thatgamecompany / 网易均无关。

---

## 目录

- [它能做什么](#它能做什么)
- [核心架构](#核心架构)
- [目录结构](#目录结构)
- [快速开始（构建 APK）](#快速开始构建-apk)
- [模型与数据](#模型与数据)
- [本地工具链（PC）](#本地工具链pc)
- [使用与配置](#使用与配置)
- [许可与声明](#许可与声明)

---

## 它能做什么

- **智能操控（AgentLoop）**：每轮截屏 → YOLO 检测框 + 画面摘要 → 当前多模态模型思考 → 输出一个动作（走/转/点/交互/进图/查说明书…）→ 执行 → 看画面变化验证 → 下一轮。
- **无障碍节点树读文字**：通过 `AccessibilityService` 直接读取界面节点树里的文本（聊天面板/聊天气泡/输入框/按钮/面板标题等），拿到的是真实 UI 文本而不是 OCR 猜字；OCR（PP-OCR）只用于定位/触发辅助，**不进回复正文链**。
- **YOLO 46 类本地检测**：门（8 种 `gate_*`）、玩家、烛火、点火键、交互键、坐具、好友树、各类 UI 等（见 `app/src/main/assets/yolo/labels.txt`）。
- **操作说明书（SkyManual）**：牵手 / 点人好友树 / 认门 / 进门 / 点亮 / 交互键 / 收季蜡·白蜡·红蜡 / 收爱心 / 回遇境 / 确认框 / 跑图 等；按聊天触发词自动注入上下文，也可由模型按需 `manual` 查询。
- **地图分类器（36 地点）与屏幕分类器**（game / chat / menu / black），辅助理解当前状态。
- **行为执行（旧通道）**：本地开关控制的响应式自动点击（点火/落座/牵手/拥抱/抱背/公主抱），好友树打开时自动暂停社交键点击。
- **跑图流程**：`跑图` 触发联动说明书（认门 → 进门 → 找烛火 `candle` → 有 `light` 点火键就点 → 转视角扫一圈）。
- **对话/陪聊能力**：独立的聊天回复链路（LLM + 画面摘要 + 人像记忆），默认关闭自动回复时不会打扰聊天。
- **独立工具**：PC 端标注器 / YOLO 训练面板（`pc/`）、训练与导出脚本（`ml/`）。

## 核心架构

```
Android (Kotlin)
├─ acc/      无障碍服务：手势注入 tap / dragHold、读取界面节点树文本（聊天/面板）、截屏授权
├─ capture/  MediaProjection 抓帧
├─ brain/    决策层
│   ├─ AgentLoop.kt   模型驱动的主闭环（每 1.5s 一拍的观察→思考→动作→验证）
│   ├─ AutoEngine.kt  巡检/感知合并/旧任务链/行为执行
│   ├─ SkyManual.kt   说明书库（触发词注入 + manual 查询 + 跑图联动）
│   ├─ ClassCatalog.kt / IntentEngine.kt / BehaviorModel.kt / NavBrain.kt ...
├─ vision/   本地视觉
│   ├─ YoloDetector.kt      ONNX Runtime 加载 sky_yolo.onnx（46 类）
│   ├─ MapClassifier.kt     map_cls.onnx（36 地点）
│   ├─ ScreenClassifier.kt  screen_cls.tflite（4 状态）
│   └─ RapidFull/RapidRec   PP-OCRv4（场景文字）
├─ net/      大模型客户端（OpenAI 兼容 /chat/completions，自定义 Base URL/Model/Key）
│   ├─ DeepSeekClient.kt、VisionClient.kt、SmartControl.kt、ModelCatalog.kt
└─ core/     Config（SharedPreferences 配置）、LocalJudge（本地文本判定）

assets/
├─ yolo/sky_yolo.onnx        YOLO11n，46 类目标检测（imgsz=640，输出 [1,50,8400]）
├─ yolo/map_cls.onnx        地图分类器，36 类（imgsz=320）
├─ yolo/screen_cls.tflite   屏幕分类器（game/chat/menu/black）
├─ ppocr_*.onnx / ppocr_keys.txt   PP-OCRv4 文字识别（只用于提示/触发，不参与回复正文）
├─ localjudge/              BGE 小模型 + 分类头（本地意图判定）
├─ behavior_model.bin       行为模型权重（小 MLP）
├─ han_words.txt / template_coords.json

ml/   训练/导出/评测脚本（Python：ultralytics、onnxruntime、opencv、PIL）
pc/   桌面端工具：标注器 label_gui.py、训练面板 train_panel.py、检测/抽帧等
```

## 目录结构

```
.
├─ app/
│  ├─ build.gradle
│  ├─ proguard-rules.pro
│  └─ src/main/
│     ├─ AndroidManifest.xml
│     ├─ java/com/skyai/assistant/    # 全部 Kotlin 源码
│     ├─ res/                         # 布局 / 图标 / 教程图
│     └─ assets/                      # 模型与词典（只含可公开分发的模型）
├─ ml/       # YOLO / 分类器 / 屏幕分类训练与导出脚本
├─ pc/       # 标注器、训练面板、抽帧/检测/识别测试
├─ LICENSE   # AGPL-3.0
├─ THIRD_PARTY_NOTICES.md
└─ README.md
```

## 快速开始（构建 APK）

**环境要求**

- JDK 17
- Android SDK Platform 35 + Build-Tools（`ANDROID_HOME` 或 `local.properties` 指定 `sdk.dir`）
- 网络可访问 Maven（或自行配置离线缓存）

**构建**

```bash
git clone https://github.com/kaikai212/jingbao.git
cd jingbao

# 在工程根目录创建 local.properties（不要提交）
# sdk.dir=/path/to/Android/Sdk

./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

> 说明：`app/build.gradle` 的 release 签名默认使用 `~/.android/debug.keystore`（用户目录下 Android 调试证书，口令 `android`）。
> 这是为了旧版本覆盖安装能沿用本地数据；正式分发请替换为你自己的发布签名，**不要把 keystore 提交到仓库**。
> 首次构建会下载 Gradle/依赖，耗时取决于网络。

**安装到手机**

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

### 预编译 APK（Releases）

- 第一个公开版本 **v1.35**（versionCode 630，341MB）已附在 [Releases](https://github.com/kaikai212/jingbao/releases)，文件名 `Jingbao-v1.35.apk`，可直接 `adb install`。
- 说明：该 APK 是 2026-12-04 的历史构建（versionName 1.35）；仓库 `main` 的源码版本号已经更新到 **1.36 / versionCode 712**，想要最新功能请按上面步骤自行构建。

安装后按应用内「帮助」/教程完成：开启无障碍服务 → 授权录屏 → 配置模型 API Key。

## 模型与数据

仓库内只附带 **可公开分发的模型成品**，方便直接体验；**不附带任何训练图片、标注数据集、用户日志或游戏素材**。

| 文件 | 任务 | 输入/输出 | 类别 |
|---|---|---|---|
| `assets/yolo/sky_yolo.onnx` | YOLO11n 目标检测（App 直接用） | `[1,3,640,640]` → `[1,50,8400]` | 46 类（`labels.txt`） |
| `ml/sky_yolo.pt` | 上面模型的 PyTorch 原始权重（供继续微调/重导出，5.5MB） | — | 同上 46 类 |
| `assets/yolo/map_cls.onnx` | 地图分类（ResNet-style） | `[1,3,320,320]` → 36 | 36 个地点（`map_cls_labels.txt`） |
| `assets/yolo/screen_cls.tflite` | 屏幕状态四分类 | 224×224 | game / chat / menu / black |
| `assets/ppocr_*.onnx` | PP-OCRv4 检测+识别 | 图像 → 文本 | 场景文字（触发/辅助，不进回复链） |
| `assets/localjudge/*` | BGE-small + 分类头 | 文本 → 概率 | 本地意图判定 |

**重新训练 / 微调**

```bash
pip install ultralytics onnxruntime opencv-python numpy pillow
# 1) 标注：pc/label_gui.py 或 pc/训练面板
# 2) 训练 YOLO11n（脚本会自动划分 train/val、按需微调并把 best.pt 部署到 ml/ 与 pc/）：
python ml/train_yolo.py --data /path/to/your_dataset --epochs 100 --ver 11
# 3) 把训练出的 best.pt 导出成 App 用的 ONNX（opset=12, imgsz=640, dynamic=False）：
python - <<'PY'
from ultralytics import YOLO
YOLO("ml/sky_yolo.pt").export(format="onnx", imgsz=640, opset=12, dynamic=False, simplify=False, half=False, int8=False, batch=1)
PY
# 把导出文件改名为 app/src/main/assets/yolo/sky_yolo.onnx，并同步 labels.txt
```

> 训练数据请自行采集并清洗（建议只截取游戏画面，避免包含昵称/聊天等个人信息）；不要把数据集提交到公开仓库。

## 本地工具链（PC）

### `pc/` 标注与训练面板

- `label_gui.py`：标注工具（类别 46 个，含好友树/能量翼图标等；支持地图分类标注与 YOLO 预标）
- `train_panel.py`：训练面板（一键训练 YOLO11n / YOLO26n、过拟合自动停、考卷评测/人工审核标注、检测可视化）
- `detect.py` / `frame_picker.py` / `extract_frames.py` / `screenshot_calib` 等辅助工具

依赖：Python 3.9+；通用依赖见根目录 `requirements.txt`（`pip install -r requirements.txt`）。标注器基础功能只需 `opencv-python numpy pillow`，训练/推理需要 `ultralytics`、`onnxruntime`、`torch`（Tkinter 为 Python 自带）。
> 部分 `ml/` 脚本是开发期的参考/实验脚本，里面的默认路径写成 `<workspace>…` 占位符，用前请把路径改成你自己的目录或传参（主训练入口 `ml/train_yolo.py` 已用相对仓库路径）。

### `ml/` 训练与评测脚本

- 数据准备：`build_map_dataset.py`、`build_screen_dataset*.py`、`migrate_labels.py`、`rebuild_train.py`
- 训练：`train_yolo.py`、`train_cls.py`、`train_screen_cls.py`
- 评测/导出：`eval_compare.py`、`verify_model.py`、`export_tflite.py`、`gen_html.py`
- 脚本里的路径参数（`--data` 等）需按你的目录修改；仓库中的示例路径已脱敏。

## 使用与配置

1. **模型/API**：在「模型」页选择供应商（DeepSeek / 智谱 GLM / 通义千问 / Kimi / 豆包 / OpenAI / 硅基流动 / 自定义 OpenAI 兼容端点），填入你自己的 API Key。
   - 智能操控需要**支持图片输入的多模态模型**；纯文本模型无法看懂画面。
   - 本仓库不含任何 API Key，也请不要把你自己的 Key 提交到仓库或截图里。
2. **权限**：开启无障碍服务 + 录屏授权；在「权限」页按引导逐项开启。
3. **智能操控**：默认关闭；开启前会弹出确认（每步都会调用模型，token 消耗较高）。开启「视觉理解」后智能操控才可用；模型每步看画面、思考、出动作。
4. **我的技能**：内置说明书触发词注入（牵手、认门、进门、点亮、收蜡烛、收爱心、跑图等），可按需在设置中开关。
5. **校园/测试注意**：本项目使用 AccessibilityService 注入手势，**不是** root/hook 注入；但游戏方仍可能检测自动化行为，请自行评估风险。

## 许可与声明

- 本项目代码与文档采用 **AGPL-3.0**（见 `LICENSE`）。
- `sky_yolo.onnx` 及其训练/推理基于 [Ultralytics YOLO](https://github.com/ultralytics/ultralytics)（**AGPL-3.0**）；分发本项目（含模型）须遵守 AGPL-3.0 的开源义务。
- 其它第三方组件见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。
- **免责声明**：本项目仅供学习 Android 无障碍、本地视觉模型部署与 LLM Agent 闭环等技术；使用本项目进行游戏自动化操作所产生的一切后果（包括但不限于账号封禁、数据丢失）由使用者自行承担。作者不对任何游戏账号或第三方服务负责。
