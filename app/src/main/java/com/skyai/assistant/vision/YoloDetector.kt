package com.skyai.assistant.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.skyai.assistant.core.Logx
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * YOLO 语义目标检测（ONNX Runtime，FP32）。
 * v8.18：从 TFLite 迁移到 ONNX——ml/sky_yolo.pt（9/4 新训）导出 ONNX，
 * 与 MapClassifier/PP-OCR 同用 onnxruntime-android，不再依赖 TensorFlow。
 *
 * 流程：letterbox 640 → NCHW 1x3x640x640 → ONNX 推理 → [1,4+nc,8400] 解析 → NMS。
 * 资源位置：assets/yolo/sky_yolo.onnx + assets/yolo/labels.txt（46 类；2026-12-19 换 YOLO11n 46类：新增 friend_tree 好友树 / gold_wing_btn 小金人按键）。
 * 注意：labels.txt 必须与 ONNX 训练类别顺序严格一致（nc=46 → 输出 [1,50,8400]）。
 */
object YoloDetector {

    private const val INPUT = 640
    private const val MIN_CONF = 0.25f
    private const val NMS_IOU = 0.45f
    private const val ANCHORS = 8400

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    @Volatile private var session: OrtSession? = null
    @Volatile private var inputName: String = ""
    @Volatile private var labels: Array<String> = emptyArray()
    @Volatile private var ready = false
    @Volatile private var failed = false

    /** 初始化（可放后台线程调用，幂等）。 */
    fun init(context: Context) {
        if (ready || failed) return
        synchronized(this) {
            if (ready || failed) return
            try {
                val bytes = context.assets.open("yolo/sky_yolo.onnx").readBytes()
                session = env.createSession(bytes)
                inputName = session!!.inputNames.first()
                val lbl = context.assets.open("yolo/labels.txt").use { ins ->
                    ins.bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }
                }
                labels = if (lbl.isNotEmpty()) lbl.toTypedArray() else emptyArray()
                ready = true
                Logx.ok("YOLO 语义模型已加载（ONNX）：${labels.size} 类")
            } catch (e: Throwable) {
                failed = true
                Logx.err("YOLO 模型加载失败，回退启发式识别：${e.message}")
            }
        }
    }

    /**
     * 语义目标检测。模型不可用 / 无检出 / 异常时返回 null（调用方走启发式兜底）。
     */
    fun detect(bmp: Bitmap): List<Target>? {
        val sess = session ?: return null
        if (!ready) return null
        return try {
            val w = bmp.width
            val h = bmp.height
            val scale = minOf(INPUT.toFloat() / w, INPUT.toFloat() / h)
            val nw = (w * scale).toInt()
            val nh = (h * scale).toInt()
            val dw = (INPUT - nw) / 2f
            val dh = (INPUT - nh) / 2f

            val resized = Bitmap.createScaledBitmap(bmp, nw, nh, true)
            val letter = Bitmap.createBitmap(INPUT, INPUT, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(letter)
            canvas.drawColor(android.graphics.Color.rgb(114, 114, 114))
            canvas.drawBitmap(resized, dw, dh, null)
            resized.recycle()

            // 输入：float32 NCHW 1x3x640x640，RGB 0..1
            val pixels = IntArray(INPUT * INPUT)
            letter.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT)
            letter.recycle()
            val plane = INPUT * INPUT
            val input = FloatArray(3 * plane)
            for (i in 0 until plane) {
                val p = pixels[i]
                input[i] = ((p shr 16) and 0xFF) / 255f
                input[plane + i] = ((p shr 8) and 0xFF) / 255f
                input[2 * plane + i] = (p and 0xFF) / 255f
            }
            val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong()))
            val results = sess.run(mapOf(inputName to tensor))
            val output0 = results[0].value as Array<Array<FloatArray>>   // [1][39][8400]
            val o = output0[0]
            results.close()
            tensor.close()

            val nc = labels.size
            val raw = ArrayList<FloatArray>() // [x1,y1,x2,y2,conf,cls]
            for (j in 0 until ANCHORS) {
                val cx = o[0][j]
                val cy = o[1][j]
                val bw = o[2][j]
                val bh = o[3][j]
                var bestC = 0
                var bestS = o[4][j]
                for (c in 1 until nc) {
                    val s = o[4 + c][j]
                    if (s > bestS) {
                        bestS = s
                        bestC = c
                    }
                }
                if (bestS < MIN_CONF) continue
                val x1 = (cx - bw / 2f - dw) / scale
                val y1 = (cy - bh / 2f - dh) / scale
                val x2 = (cx + bw / 2f - dw) / scale
                val y2 = (cy + bh / 2f - dh) / scale
                if (x2 <= x1 || y2 <= y1) continue
                raw.add(floatArrayOf(x1, y1, x2, y2, bestS, bestC.toFloat()))
            }
            if (raw.isEmpty()) return null
            raw.sortByDescending { it[4] }

            val out = ArrayList<Target>()
            val used = BooleanArray(raw.size)
            for (i in raw.indices) {
                if (used[i]) continue
                val a = raw[i]
                val px = (((a[0] + a[2]) / 2) / w * 1000).toInt().coerceIn(0, 1000)
                val py = (((a[1] + a[3]) / 2) / h * 1000).toInt().coerceIn(0, 1000)
                val bw = ((a[2] - a[0]) / w * 1000).toInt().coerceIn(0, 1000)
                val bh = ((a[3] - a[1]) / h * 1000).toInt().coerceIn(0, 1000)
                out.add(Target(labels[a[5].toInt()], P(px, py), a[4].toDouble(), bw, bh))
                for (k in i + 1 until raw.size) {
                    if (used[k]) continue
                    val b = raw[k]
                    val ix1 = maxOf(a[0], b[0]); val iy1 = maxOf(a[1], b[1])
                    val ix2 = minOf(a[2], b[2]); val iy2 = minOf(a[3], b[3])
                    val iw = maxOf(0f, ix2 - ix1); val ih = maxOf(0f, iy2 - iy1)
                    val inter = iw * ih
                    val areaA = (a[2] - a[0]) * (a[3] - a[1])
                    val areaB = (b[2] - b[0]) * (b[3] - b[1])
                    if (inter / (areaA + areaB - inter + 1e-9f) > NMS_IOU) used[k] = true
                }
            }
            if (out.isEmpty()) null else out
        } catch (e: Throwable) {
            Logx.err("YOLO 推理失败：${e.message}")
            null
        }
    }
}
