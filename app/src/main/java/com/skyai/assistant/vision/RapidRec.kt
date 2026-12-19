package com.skyai.assistant.vision

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import java.nio.FloatBuffer

/**
 * v8.19g296ca（2026-10-31）：**正式架构 = mobile 单档**（用户拍板，大模型已删除）。
 *
 * 为什么要删：v8.19g296 起文本 100% 以节点树为准（零错字），OCR 只剩两个粗活——
 *   ① 触发层"有没有字/字在哪"（内容以树为准，念错无所谓）
 *   ② det 小模型(4.5MB) 出文字框 = 位置兜底（rec 念出的字被直接无视）
 * 86.3MB 大模型的"念得准"已无价值 → 移出 assets，APK 瘦 76MB，每轮 OCR 提速。
 * 备份：<workspace>\ocr_model_backup\ppocr_rec_v4.onnx（想恢复双档时拷回 assets）。
 *
 * 现状：恒用 mobile(10.9MB) 单档；MF 双档/大模型升级路径已随大模型一并移除。
 * 字符字典（6623 字）存在 ONNX metadata "character" 里，启动时读一次。
 */
object RapidRec {

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private var session: ai.onnxruntime.OrtSession? = null       // mobile 单档（正式架构）
    private var charset: List<String> = emptyList()

    /** 输入高度固定 48（PP-OCR rec 标准），宽按比例缩放，上限 480 */
    private const val IMG_H = 48
    private const val MAX_W = 480

    fun init(ctx: Context) {
        if (session != null) return
        try {
            charset = ctx.assets.open("ppocr_keys.txt").bufferedReader(Charsets.UTF_8).readLines()
            val accel = Config.accelRec
            val mkOpts: () -> ai.onnxruntime.OrtSession.SessionOptions = {
                val o = ai.onnxruntime.OrtSession.SessionOptions()
                when (accel) {
                    "xnnpack" -> o.addXnnpack(mapOf("intra_op_num_threads" to "4"))
                    "nnapi" -> o.addNnapi()
                }
                o
            }
            val mkSession: (ByteArray) -> ai.onnxruntime.OrtSession = { bytes ->
                if (accel == "cpu") env.createSession(bytes) else {
                    try {
                        env.createSession(bytes, mkOpts())
                    } catch (e: Exception) {
                        Logx.err("加速档 $accel 创建失败，回退 CPU：${e.message}")
                        env.createSession(bytes)
                    }
                }
            }
            session = mkSession(ctx.assets.open("ppocr_rec_v4_mobile.onnx").readBytes())
            Logx.ok("RapidRec 就绪（mobile 单档正式架构）：字典 ${charset.size} 字 ｜ 加速=$accel")
        } catch (e: Exception) {
            Logx.err("RapidRec 初始化失败：${e.message}")
            session = null
        }
    }

    fun ready(): Boolean = session != null && charset.isNotEmpty()

    //  识别耗时汇总（2026-10-05 加速档 A/B 用）：节流汇总，每 3s 至多一条
    private var statN = 0
    private var statMs = 0L
    private var statLastLog = 0L

    /** 识别一个裁剪出的文本行图，返回 (文本, 置信度)；失败返回 null */
    fun recognize(crop: Bitmap): Pair<String, Float>? {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val r = recognizeInner(crop)
        val dt = android.os.SystemClock.elapsedRealtime() - t0
        statN++; statMs += dt
        if (statN >= 8 || (statN > 0 && t0 - statLastLog > 3000)) {
            Logx.i(String.format(" rec %d行/%dms（均%dms）", statN, statMs, if (statN > 0) statMs / statN else 0))
            statN = 0; statMs = 0; statLastLog = t0
        }
        return r
    }

    private fun recognizeInner(crop: Bitmap): Pair<String, Float>? {
        val s = session ?: return null
        if (charset.isEmpty()) return null
        // v8.19g296ca：mobile 单档直出——大模型升级路径已随 86.3MB 模型删除。
        // lastMfUpgradeTs 保留字段（恒 0），兼容 AutoEngine 里的旧引用。
        return recognizeWith(s, crop)
    }

    /** v8.19g295：最近一次 MF 升级（小模型 conf<0.7 → 大模型）的时间戳，0=本次会话从未升级 */
    @Volatile var lastMfUpgradeTs: Long = 0L
        private set

    /** 用指定 session 识别（原 recognize 主体，2026-10-05 拆出以支持双模型） */
    private fun recognizeWith(s: ai.onnxruntime.OrtSession, crop: Bitmap): Pair<String, Float>? {
        return try {
            // 预处理：resize 到 48 高，RGB CHW，归一化 (x/255-0.5)/0.5
            val w = (crop.width.toFloat() * IMG_H / crop.height).toInt().coerceIn(16, MAX_W)
            val scaled = Bitmap.createScaledBitmap(crop, w, IMG_H, true)
            val pixels = IntArray(w * IMG_H)
            scaled.getPixels(pixels, 0, w, 0, 0, w, IMG_H)
            if (scaled !== crop) scaled.recycle()
            val data = FloatArray(3 * IMG_H * w)
            val n = IMG_H * w
            for (i in 0 until n) {
                val px = pixels[i]
                data[i] = ((px shr 16 and 0xFF) / 255f - 0.5f) / 0.5f
                data[n + i] = ((px shr 8 and 0xFF) / 255f - 0.5f) / 0.5f
                data[2 * n + i] = ((px and 0xFF) / 255f - 0.5f) / 0.5f
            }
            val inputName = s.inputNames.first()
            val input = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, IMG_H.toLong(), w.toLong()))
            val results = s.run(mapOf(inputName to input))
            val raw = results[0]
            // 输出 [1, T, C]（T=时间步，C=6625 类：0=blank，1..6623=字典，6624=空格）
            @Suppress("UNCHECKED_CAST")
            val seq = (raw.value as Array<Array<FloatArray>>)[0]
            raw.close()
            input.close()

            val sb = StringBuilder()
            var lastIdx = -1
            var confSum = 0f
            var confN = 0
            for (step in seq) {
                var best = 0
                var bestP = -1f
                for (c in step.indices) {
                    if (step[c] > bestP) { bestP = step[c]; best = c }
                }
                if (best != 0 && best != lastIdx) {          // 0=blank；去重相邻
                    when {
                        best == charset.size + 1 -> sb.append(' ')   // space 类
                        best - 1 < charset.size -> sb.append(charset[best - 1])
                    }
                }
                if (best != 0) { confSum += bestP; confN++ }
                lastIdx = best
            }
            val conf = if (confN > 0) confSum / confN else 0f
            val text = sb.toString().trim()
            if (text.isEmpty()) null else text to conf
        } catch (e: Exception) {
            Logx.err("RapidRec 识别失败：${e.message}")
            null
        }
    }
}
