package com.skyai.assistant.vision

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.skyai.assistant.core.Logx
import java.util.concurrent.TimeUnit

/**
 * 语义识别层：
 *  - YOLO TFLite 目标检测（唯一识别方式，无启发式兜底）：聊天气泡 / 输入框 / 发送键 /
 *    玩家 / 蜡烛 / 大门 / 交互键等，返回 0..1000 归一化坐标与置信度。
 *  - 中文 OCR：ML Kit 离线识别聊天气泡文字。
 */
object VisionLocal {

    /** 本地检测结果 */
    /** OCR 的一行。x / y 均为归一化 0..1000（画面内位置）；conf = 识别置信度（多帧择优用）。
     *  v8.19g176：**新增 x** —— 「跟我来」要用文字的横向位置定向（看文字在屏幕哪边就往哪边转），
     *  旧结构只存 y，做不到按文字位置转视角。默认 500（居中）兼容旧调用。 */
    data class OcrLine(val text: String, val y: Int, val conf: Float = 1f, val x: Int = 500)

    data class LocalFrame(
        val bubble: P? = null,
        val input: P? = null,
        val send: P? = null,
        val texts: List<String> = emptyList(),
        /** 带纵向位置的 OCR 文本行（用于"名字下方的话归属到那个人"） */
        val lines: List<OcrLine> = emptyList(),
        /** YOLO 语义目标（模型可用时优先产出，驱动自动点击与场景描述） */
        val targets: List<Target> = emptyList()
    )

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** 语义检测：只用 YOLO 模型，无检出就返回空（没有启发式兜底）。 */
    fun detectUi(bmp: Bitmap): LocalFrame = try {
        val yolo = YoloDetector.detect(bmp)
        val list = yolo ?: emptyList()
        fun first(name: String): P? = list.firstOrNull { it.name == name }?.p
        LocalFrame(
            bubble = first("bubble"),
            input = first("input"),
            send = first("send"),
            targets = list
        )
    } catch (e: Exception) {
        Logx.err("语义识别异常：${e.message}")
        LocalFrame()
    }

    /**
     * 中文 OCR：全屏识别聊天文字。约 100~400ms，只在需要时调用。
     * 返回带纵向位置的文本行（用于名字归属）。
     */
    fun ocrLines(bmp: Bitmap): List<OcrLine> {
        // v8.18：Rapid（PP-OCRv4 完整链路 det+rec）为唯一文字识别引擎——
        // 真机实测：行数 ≥ ML Kit、名字/形近字全对（对比数据见 ocr_compare.html）。
        // ML Kit 与智谱代码保留未删，但不再参与主链路。
        return try {
            if (!RapidFull.ready()) return emptyList()
            RapidFull.recognizeFull(bmp)
                .map { OcrLine(it.text, it.y, it.conf, it.x) }
                .filter { it.text.isNotBlank() && it.text.length >= 2 }
                .distinctBy { it.text }
                .take(20)
        } catch (e: Throwable) {
            Logx.err("Rapid OCR 失败：${e.message}")
            emptyList()
        }
    }

    /** 兼容旧调用：只取文本 */
    fun ocrTexts(bmp: Bitmap): List<String> = ocrLines(bmp).map { it.text }

    /**
     * 第 1+2 层完整调用：几何检测 + OCR。
     * @param withOcr 是否执行 OCR（默认 false，几何检测足够快可每轮跑；OCR 可按需低频跑）
     */
    fun analyze(bmp0: Bitmap, withOcr: Boolean = false): LocalFrame {
        // v8.18c：涂掉悬浮窗（球+日志面板）区域——识别引擎看不到自己的日志，
        // 根治"读悬浮窗文字→触发回复→日志更新→再读"的自指循环。
        // 悬浮窗位置是物理屏坐标，按帧/物理比例映射到截图帧坐标。
        var bmp = bmp0
        val rects = com.skyai.assistant.overlay.OverlayService.overlayRects
        if (rects.isNotEmpty()) {
            val sx = bmp0.width.toFloat() / com.skyai.assistant.core.Screen.gameWidth
            val sy = bmp0.height.toFloat() / com.skyai.assistant.core.Screen.gameHeight
            bmp = bmp0.copy(Bitmap.Config.ARGB_8888, true)   // mutable=true：Canvas 绘制必需（false 会导致 Immutable 崩溃）
            val c = android.graphics.Canvas(bmp)
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(114, 114, 114) }
            rects.forEach { c.drawRect(it.left * sx, it.top * sy, it.right * sx, it.bottom * sy, paint) }
        }
        try {
        val geo = detectUi(bmp)
        val lines = if (withOcr) {
            // v8.18c 气泡框主路线（恢复）：配合 AutoEngine 的"常驻文字过滤"——
            // 游戏引导文字常驻画面（>8s 同位置），聊天气泡只存在 2~4s，
            // 常驻的进不了对话流，气泡框裁剪的精准收益得以保留
            val bubbleBoxes = geo.targets.filter {
                (it.name == "bubble" || it.name == "chat_text") && it.conf >= 0.4 && it.w > 0 && it.h > 0
            }
            val rows = if (bubbleBoxes.isNotEmpty()) {
                RapidFull.recognizeFullBubbles(bmp, bubbleBoxes) ?: ocrFull(bmp)
            } else ocrFull(bmp)
            rows.map { OcrLine(it.text, it.y, it.conf, it.x) }
                .filter { it.text.isNotBlank() && it.text.length >= 2 }
                .distinctBy { it.text }
                .take(20)
        } else emptyList()
        return geo.copy(texts = lines.map { it.text }.distinct(), lines = lines)
        } finally {
            if (bmp !== bmp0) bmp.recycle()
        }
    }

    /** 全图识别兜底（原路线） */
    private fun ocrFull(bmp: Bitmap): List<RapidFull.OcrRow> = try {
        RapidFull.recognizeFull(bmp)
    } catch (e: Throwable) {
        Logx.err("全图 OCR 失败：${e.message}")
        emptyList()
    }
}
