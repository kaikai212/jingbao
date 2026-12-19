package com.skyai.assistant.vision

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.skyai.assistant.core.Logx
import java.nio.FloatBuffer

/**
 * 地图分类器（手机端）：
 * 把电脑端训好的 map_cls 导出成 ONNX 塞进 APK，
 * 用 onnxruntime-android 在手机本地认"现在在哪个图"。
 *
 * 输入：正方形 RGB（尺寸运行时从模型 shape 读取，旧 13 类 320、28 类 224），
 *       像素归一化 0~1，CHW 排列（ultralytics classify 标准）
 * 输出：[1,N] logits → argmax 得类别名
 */
object MapClassifier {

    // v8.18g119：输入尺寸从模型 shape 动态读取——今天换装的 28 类 map_cls.onnx 是
    // 224 输入，旧代码写死 320 → 每轮 ORT_INVALID_ARGUMENT（Got: 320 Expected: 224），
    // 地图分类全程静默失败。init 时读模型真实尺寸覆盖此默认值。
    private var size = 320
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var labels: List<String> = emptyList()
    private var ready = false

    fun init(ctx: Context) {
        if (ready) return
        try {
            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions()
            val bytes = ctx.assets.open("yolo/map_cls.onnx").readBytes()
            val s = e.createSession(bytes, opts)
            labels = ctx.assets.open("yolo/map_cls_labels.txt")
                .bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }
            // 读模型输入尺寸 [1,3,H,W] → 取 H
            try {
                val shape = s.inputInfo.values.firstOrNull()?.info?.let { it as? ai.onnxruntime.TensorInfo }?.shape
                if (shape != null && shape.size >= 4 && shape[2] > 0) {
                    size = shape[2].toInt()
                }
            } catch (_: Throwable) { }
            env = e; session = s
            ready = labels.size >= 2
            Logx.i("地图分类器就绪：${labels.size} 地点，输入 ${size}x${size}（onnxruntime）")
        } catch (e: Throwable) {
            Logx.err("地图分类器加载失败：${e.message}")
        }
    }

    /**
     * 分类一帧，返回 "暮土大厅" 之类的地点名；模型不可用返回 null。
     * @param force 忽略节流（AutoEngine 自己做节流，这里只推理）
     */
    fun classify(bmp: Bitmap): String? {
        val s = session ?: return null
        val e = env ?: return null
        return try {
            val scaled = if (bmp.width == size && bmp.height == size) bmp
                         else Bitmap.createScaledBitmap(bmp, size, size, true)
            val pixels = IntArray(size * size)
            scaled.getPixels(pixels, 0, size, 0, 0, size, size)
            if (scaled !== bmp) scaled.recycle()

            // RGB 0~1 归一化，CHW
            val buf = FloatBuffer.allocate(3 * size * size)
            for (p in pixels) {
                buf.put(((p shr 16) and 0xFF) / 255f)
            }
            for (p in pixels) {
                buf.put(((p shr 8) and 0xFF) / 255f)
            }
            for (p in pixels) {
                buf.put((p and 0xFF) / 255f)
            }
            buf.flip()

            val tensor = OnnxTensor.createTensor(e, buf, longArrayOf(1, 3, size.toLong(), size.toLong()))
            val result = s.run(mapOf("images" to tensor))
            tensor.close()
            val out = result.get(0).value
            result.close()
            val logits = when (out) {
                is Array<*> -> (out[0] as? FloatArray) ?: FloatArray(labels.size)
                is FloatArray -> out
                else -> FloatArray(labels.size)
            }
            var best = 0
            for (i in logits.indices) if (logits[i] > logits[best]) best = i
            labels.getOrNull(best) ?: "未知"
        } catch (e: Throwable) {
            Logx.err("地图分类失败：${e.message}")
            null
        }
    }
}
