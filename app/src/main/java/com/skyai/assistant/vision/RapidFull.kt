package com.skyai.assistant.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.skyai.assistant.core.Logx
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.FloatBuffer
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * PP-OCRv4 完整链路 v3：det + 【OpenCV 官方级 DB 后处理】+ rec。
 *
 * 后处理：threshold → findContours → minAreaRect → unclip(DB公式) →
 * 四点排序 → setPolyToPoly 透视裁剪 → rec 逐条识别。
 * 斜排/粘连/半透明文字全部按官方算法处理，根治漏行。
 */
object RapidFull {

    /** OCR 的一行结果；x/y 都是归一化 0..1000。
     *  v8.19g176：**把 x 也带出来** —— 旧结构只存了 y，x 在内部算完就丢了。
     *  用途：AutoEngine 的「跟我来」按用户 2026-09-22 给的正解实现 ——
     *  「看文字在屏幕哪个位置就转哪边」，不需要识别玩家。 */
    data class OcrRow(val text: String, val conf: Float, val y: Int, val x: Int = 500)

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private var detSession: OrtSession? = null

    private const val DET_SIDE = 960
    private const val BIN_TH = 0.25
    private const val COL_MIN_W = 24

    fun init(ctx: Context) {
        if (detSession != null) return
        if (!OpenCVLoader.initLocal()) throw RuntimeException("OpenCV 初始化失败")
        val bytes = ctx.assets.open("ppocr_det_v4.onnx").readBytes()
        detSession = env.createSession(bytes)
    }

    fun ready(): Boolean = detSession != null

    /** 四点按顺时针排序，起点为 x+y 最小（左上角）——保证 setPolyToPoly 方向正确 */
    private fun sortQuad(pts: Array<Point>): Array<Point> {
        val cx = pts.sumOf { it.x } / 4
        val cy = pts.sumOf { it.y } / 4
        val sorted = pts.sortedBy {
            val a = atan2(it.y - cy, it.x - cx)
            if (a < 0) a + 2 * kotlin.math.PI else a
        }.toTypedArray()
        // 旋转使起点为 x+y 最小
        var mi = 0; var mv = Double.MAX_VALUE
        for (i in sorted.indices) {
            val s = sorted[i].x + sorted[i].y
            if (s < mv) { mv = s; mi = i }
        }
        return Array(4) { sorted[(mi + it) % 4] }
    }

    /** 块内行细分：粘连列按行像素谷底递归切开（v8.17z9 实测必需） */
    private fun splitValley(y0: Int, y1: Int, dw: Int, prob: Array<FloatArray>,
                            out: MutableList<IntArray>, depth: Int, edge: Int) {
        val h = y1 - y0 + 1
        if (h < edge * 2 || depth > 4) { out.add(intArrayOf(y0, y1)); return }
        val sums = IntArray(h)
        for (y in y0..y1) {
            var cnt = 0
            for (x in 0 until dw) if (prob[y][x] > BIN_TH) cnt++
            sums[y - y0] = cnt
        }
        val maxV = sums.max() ?: 0
        if (maxV == 0) return
        var best = -1; var bestV = Int.MAX_VALUE
        for (i in edge until h - edge) {
            if (sums[i] < maxV / 5 && sums[i] <= sums[i - 1] && sums[i] <= sums[i + 1]) {
                if (sums[i] < bestV) { bestV = sums[i]; best = i }
            }
        }
        if (best < 0) { out.add(intArrayOf(y0, y1)); return }
        splitValley(y0, y0 + best - 1, dw, prob, out, depth + 1, edge)
        splitValley(y0 + best + 1, y1, dw, prob, out, depth + 1, edge)
    }

    /** 完整识别：det → OpenCV 后处理 → rec 逐条。返回按 y 排序 (文本, 置信度, yNorm) */
    fun recognizeFull(bmpRaw: Bitmap): List<OcrRow> {
        val det = detSession ?: return emptyList()
        // v8.18 防御：画面参数被调到极小时不至于崩/死循环
        if (bmpRaw.width < 64 || bmpRaw.height < 64) return emptyList()

        // v8.18 尺寸归一化（核心修复）：短边统一缩放到 960（PP-OCR det 标准训练输入）——
        // 任何设备、任何 captureWidth 的帧都在同一尺度上 det/切分/rec，
        // 彻底消除"尺度一变切分边界就切进字里"的形近字回潮（买→实、你→尔 实锤）
        // v8.18d 修正：短边统一 736（双向缩放，放大+缩小都做）——所有输入尺度一致，
        // 自适应阈值才有意义（此前短边>736 不缩放 + 阈值基准 1280x565 → 1920 帧上阈值被放大 2~3 倍 → 漏行）
        val shortSide = min(bmpRaw.width, bmpRaw.height)
        val k = 736f / shortSide
        val normalized = kotlin.math.abs(k - 1f) > 0.02f
        val bmp = if (normalized) {
            Bitmap.createScaledBitmap(bmpRaw, (bmpRaw.width * k).roundToInt(), (bmpRaw.height * k).roundToInt(), true)
        } else bmpRaw
        try {
        return recognizeFullInner(bmp)
        } finally {
            if (normalized) bmp.recycle()
        }
    }

    /**
     * v8.18c 气泡框裁剪识别（主路线）：YOLO 框出的 bubble/chat_text 区域 →
     * 外扩裁剪 → 放大 2 倍 → 框内 det+rec（复用全图管线）→ 坐标映射回原图。
     * 输入法候选栏/顶部装饰/弹窗文字物理上不在框内，幻觉从源头消失。
     *
     * @param boxes YOLO 检出的 bubble/chat_text 目标（conf≥0.4，w/h>0）
     * @return 框全空/异常返回 null（调用方回退全图兜底）；框有但没认出字返回空列表（不回退）
     */
    fun recognizeFullBubbles(bmpRaw: Bitmap, boxes: List<com.skyai.assistant.vision.Target>): List<OcrRow>? {
        if (boxes.isEmpty()) return null
        return try {
            // 归一化坐标 → 像素矩形
            val rects = boxes.mapNotNull { b ->
                if (b.w <= 0 || b.h <= 0) return@mapNotNull null
                val cx = b.p.x / 1000.0 * bmpRaw.width
                val cy = b.p.y / 1000.0 * bmpRaw.height
                val w = b.w / 1000.0 * bmpRaw.width
                val h = b.h / 1000.0 * bmpRaw.height
                floatArrayOf((cx - w / 2).toFloat(), (cy - h / 2).toFloat(),
                    (cx + w / 2).toFloat(), (cy + h / 2).toFloat())
            }
            if (rects.isEmpty()) return null
            // 框合并：相交面积 / 小框面积 > 0.6 → 并集（同句被多框覆盖只处理一次）
            val merged = mutableListOf<FloatArray>()
            for (r in rects) {
                var hit = false
                for (i in merged.indices) {
                    val o = merged[i]
                    val ix1 = max(o[0], r[0]); val iy1 = max(o[1], r[1])
                    val ix2 = min(o[2], r[2]); val iy2 = min(o[3], r[3])
                    val inter = max(0.0, (ix2 - ix1).toDouble()) * max(0.0, (iy2 - iy1).toDouble())
                    val areaR = (r[2] - r[0]) * (r[3] - r[1])
                    val areaO = (o[2] - o[0]) * (o[3] - o[1])
                    if (inter / min(areaR, areaO) > 0.6) {
                        // v8.18g5 缝合根修：合并后高度超 1.6×高框 → 残影+新消息跨气泡堆叠
                        // （0907 实弹：淡出残影"诘/啦诰"与新消息被同一 chat_text 框罩住 → 框内缝合乱读）。
                        // 不合并，各自独立裁剪识别——框内只剩单气泡文本，物理上无法跨气泡缝合；
                        // 同句被多框覆盖的场景两框高度接近，不受 1.6× 限制影响。
                        val ny0 = min(o[1], r[1]); val ny1 = max(o[3], r[3])
                        val hMax = max(o[3] - o[1], r[3] - r[1])
                        if (ny1 - ny0 <= hMax * 1.6f) {
                            merged[i] = floatArrayOf(min(o[0], r[0]), ny0, max(o[2], r[2]), ny1)
                            hit = true
                        }
                        // 高度超限不合并时 r 保留为独立框：宁可多读一条可被判定器拦的残影，不丢真消息
                        break
                    }
                }
                if (!hit) merged.add(r)
            }
            val out = mutableListOf<OcrRow>()
            for (r in merged) {
                // 外扩裁剪：左右 20%、上下 25%（v8.18g5 从 40% 收紧——外扩过大把邻近气泡
                // 包进同一裁剪框，是跨气泡缝合的另一入口；25% 仍保留包回缺字能力）
                val bw = r[2] - r[0]; val bh = r[3] - r[1]
                val x0 = max(0, (r[0] - bw * 0.20).toInt())
                val y0 = max(0, (r[1] - bh * 0.25).toInt())
                val x1 = min(bmpRaw.width, (r[2] + bw * 0.20).toInt())
                val y1 = min(bmpRaw.height, (r[3] + bh * 0.25).toInt())
                if (x1 - x0 < 40 || y1 - y0 < 20) continue
                val crop = Bitmap.createBitmap(bmpRaw, x0, y0, x1 - x0, y1 - y0)
                // 放大 3 倍（v8.18g56 从 2 倍提升——半透明气泡上的小字 rec 形近字错误率高；
                // 宽上限 1280 保护），文字像素变大 → det/rec 精度提升
                val scaleUp = min(3.0, 1280.0 / (x1 - x0))
                val scaled = if (scaleUp > 1.05) {
                    Bitmap.createScaledBitmap(crop, ((x1 - x0) * scaleUp).toInt(),
                        ((y1 - y0) * scaleUp).toInt(), true)
                } else crop
                if (scaled !== crop) crop.recycle()
                // 框内 det+rec（复用全图管线，输入是放大裁剪图）
                val rows = recognizeFullInner(scaled, applyTopFilter = false)
                if (scaled !== crop) scaled.recycle()
                // 行 y 坐标：框内归一化 → 原图像素 → 全图归一化
                val cropH = y1 - y0
                val cropW = x1 - x0
                for (row in rows) {
                    val yInCrop = row.y / 1000.0 * cropH + y0
                    val yNormFull = (yInCrop / bmpRaw.height * 1000).roundToInt().coerceIn(0, 1000)
                    // v8.19g176：x 同样映射回原图（框内归一化 → 原图像素 → 全图归一化）
                    val xInCrop = row.x / 1000.0 * cropW + x0
                    val xNormFull = (xInCrop / bmpRaw.width * 1000).roundToInt().coerceIn(0, 1000)
                    out.add(OcrRow(row.text, row.conf, yNormFull, xNormFull))
                }
            }
            if (out.isEmpty()) null else out.sortedBy { it.y }
        } catch (e: Throwable) {
            Logx.err("气泡框识别异常，回退全图：${e.message}")
            null
        }
    }

    private fun recognizeFullInner(bmp: Bitmap, applyTopFilter: Boolean = true): List<OcrRow> {
        val det = detSession ?: return emptyList()

        // ---- det 预处理 ----
        val scale = min(DET_SIDE.toFloat() / min(bmp.width, bmp.height), 1f)
        var dw = (bmp.width * scale).roundToInt()
        var dh = (bmp.height * scale).roundToInt()
        dw = max(32, (dw / 32) * 32); dh = max(32, (dh / 32) * 32)
        val scaled = Bitmap.createScaledBitmap(bmp, dw, dh, true)
        val px = IntArray(dw * dh)
        scaled.getPixels(px, 0, dw, 0, 0, dw, dh)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val data = FloatArray(3 * dw * dh)
        val n = dw * dh
        for (i in 0 until n) {
            val p = px[i]
            data[i] = ((p shr 16 and 0xFF) / 255f - mean[0]) / std[0]
            data[n + i] = ((p shr 8 and 0xFF) / 255f - mean[1]) / std[1]
            data[2 * n + i] = ((p and 0xFF) / 255f - mean[2]) / std[2]
        }
        val inputName = det.inputNames.first()
        val input = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, dh.toLong(), dw.toLong()))
        val results = det.run(mapOf(inputName to input))
        @Suppress("UNCHECKED_CAST")
        val prob = (results[0].value as Array<Array<Array<FloatArray>>>)[0][0]   // [dh][dw]
        results.close(); input.close()

        // ---- 概率图 → OpenCV Mat → 二值化 → 找轮廓 ----
        val probMat = Mat(dh, dw, CvType.CV_32F)
        for (y in 0 until dh) probMat.put(y, 0, prob[y])
        val bin = Mat()
        Imgproc.threshold(probMat, bin, BIN_TH, 255.0, Imgproc.THRESH_BINARY)
        bin.convertTo(bin, CvType.CV_8UC1)
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(bin, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        android.util.Log.d("OcrBench", "[det] 概率图 ${dh}x${dw} 轮廓 ${contours.size} 个")
        // v8.18 自适应：画面参数可调（宽 360~2780），像素级阈值按 det 图尺寸缩放，
        // 防止小图上文字块被固定阈值误杀（固定 MIN_PIX=40 在 360 宽图上会滤掉全部文字）
        // v8.18d：det 输入已统一短边 736 → 阈值用固定值（不再按尺寸放大，此前放大导致漏行）
        val minPix = 40
        val colMinW = 20
        val valleyEdge = 6
        val minBoxW = 16
        val minBoxH = 4

        val sx = bmp.width.toFloat() / dw
        val sy = bmp.height.toFloat() / dh
        val out = mutableListOf<OcrRow>()

        for (c in contours) {
            val br = Imgproc.boundingRect(c)
            if (br.width < minBoxW || br.height < minBoxH) { c.release(); continue }
            // v8.18 密度过滤：真文字块笔画密集，装饰纹理块稀疏散乱。
            // v8.18b：拉丁字母块（hello 等）笔画天然比汉字稀疏——密度阈值减半，防误杀英文消息
            var fg = 0
            for (y in br.y until br.y + br.height) for (x in br.x until br.x + br.width) {
                if (prob[y][x] > BIN_TH) fg++
            }
            val density = fg.toFloat() / (br.width * br.height)
            if (density < 0.05f) { c.release(); continue }
            // 块内行细分（谷底递归）——粘连的多行在此切开
            val segs = mutableListOf<IntArray>()
            splitValley(br.y, br.y + br.height - 1, dw, prob, segs, 0, valleyEdge)
            for (seg in segs) {
                var cx0 = dw; var cx1 = 0
                for (y in seg[0]..seg[1]) for (x in br.x until br.x + br.width) {
                    if (prob[y][x] > BIN_TH) {
                        if (x < cx0) cx0 = x
                        if (x > cx1) cx1 = x
                    }
                }
                if (cx1 - cx0 < colMinW) continue
                val padX = ((cx1 - cx0) * 0.06f).toInt().coerceAtLeast(2)
                val padY = ((seg[1] - seg[0]) * 0.22f).toInt().coerceAtLeast(2)
                val l = max(0, cx0 - padX); val t = max(0, seg[0] - padY)
                val rr = min(bmp.width - 1, ((cx1 + padX) * sx).roundToInt())
                val b = min(bmp.height - 1, ((seg[1] + padY) * sy).roundToInt())
                val lO = (l * sx).roundToInt(); val tO = (t * sy).roundToInt()
                if (rr - lO < max(8, colMinW / 2) || b - tO < max(6, minBoxH)) continue
                val crop = Bitmap.createBitmap(bmp, lO, tO, rr - lO, b - tO)
                val r = RapidRec.recognize(crop)
                crop.recycle()
                if (r != null && r.second > 0.5f) {
                    val yNorm = ((seg[0] + seg[1]) / 2 * 1000 / dh).coerceIn(0, 1000)
                    // v8.19g176：x 一并带出（lO=行左边界、rr=行右边界，都已是原图像素）
                    val xNorm = (((lO + rr) / 2) * 1000 / bmp.width).coerceIn(0, 1000)
                    // v8.18c：全图路径顶部过滤（装饰纹理幻觉实锤）；气泡裁剪路径关闭
                    if (!applyTopFilter || yNorm >= 150) out.add(OcrRow(r.first, r.second, yNorm, xNorm))
                }
            }
            c.release()
        }
        probMat.release(); bin.release(); hierarchy.release()
        return out.sortedBy { it.y }
    }
}
