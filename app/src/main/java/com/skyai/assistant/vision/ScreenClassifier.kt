package com.skyai.assistant.vision

import android.content.Context
import android.graphics.Bitmap
import com.skyai.assistant.core.Logx
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 界面分类器（TFLite float32，由 yolo11n-cls 微调而来）。
 *
 * 存在的意义：YOLO 是**闭集检测器**，只能输出训练过的 35 个类。
 * 没标注过的界面（好友树 / 星盘 / 商店 / 先祖兑换树 …）它一个框都检不出，
 * 判断层会误以为"没情况"→ 挂机或乱走；或者误点进二级界面后卡死出不来。
 * 这个分类器补上"我现在到底在哪个界面"这一层。
 *
 * 类别顺序 = 训练目录的字母序（务必与 assets/yolo/screen_cls_labels.txt 一致）：
 *   0=black 黑屏过渡   1=chat 聊天面板   2=game 游戏主画面   3=menu 功能菜单
 *
 * 预处理**必须**和训练时一致：整图直接缩放到 224×224，/255 归一化。
 * 注意不要做 letterbox——训练时是直接 resize（此前做中心裁剪把 HUD 裁掉，
 * 导致 game 类只有 99.6%；改成整图 resize 后才到 100%）。
 */
object ScreenClassifier {

    private const val INPUT = 224
    private const val CLASSES = 4

    /** 低于该置信度就不采信，交给原来的 HUD 启发式兜底。 */
    private const val MIN_CONF = 0.60f

    @Volatile private var interpreter: Interpreter? = null
    @Volatile private var labels: Array<String> = emptyArray()
    @Volatile private var ready = false
    @Volatile private var failed = false

    /** 初始化（幂等，可后台线程调用）。 */
    fun init(context: Context) {
        if (ready || failed) return
        synchronized(this) {
            if (ready || failed) return
            try {
                val bytes = context.assets.open("yolo/screen_cls.tflite").use { it.readBytes() }
                val model = ByteBuffer
                    .allocateDirect(bytes.size)
                    .order(ByteOrder.nativeOrder())
                    .apply { put(bytes); rewind() }
                interpreter = Interpreter(model, Interpreter.Options().apply { setNumThreads(2) })
                labels = context.assets.open("yolo/screen_cls_labels.txt").use { ins ->
                    ins.bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }
                }.toTypedArray()
                ready = true
                Logx.ok("界面分类器已加载：${labels.joinToString("/")}")
            } catch (e: Exception) {
                failed = true
                Logx.err("界面分类器加载失败（将回退 HUD 启发式）：${e.message}")
            }
        }
    }

    fun isReady() = ready

    /**
     * 判定当前界面。返回 (类别名, 置信度)；不可用或置信度不足时返回 null，
     * 调用方应回退到原来的 HUD 启发式。
     */
    fun classify(bmp: Bitmap): Pair<String, Float>? {
        val itp = interpreter ?: return null
        if (!ready) return null
        return try {
            val resized = Bitmap.createScaledBitmap(bmp, INPUT, INPUT, true)
            val buf = ByteBuffer.allocateDirect(INPUT * INPUT * 3 * 4).order(ByteOrder.nativeOrder())
            val px = IntArray(INPUT * INPUT)
            resized.getPixels(px, 0, INPUT, 0, 0, INPUT, INPUT)
            for (c in px) {
                buf.putFloat(((c shr 16) and 0xFF) / 255f)
                buf.putFloat(((c shr 8) and 0xFF) / 255f)
                buf.putFloat((c and 0xFF) / 255f)
            }
            buf.rewind()
            if (resized !== bmp) resized.recycle()

            val out = Array(1) { FloatArray(CLASSES) }
            itp.run(buf, out)
            val probs = out[0]
            // 手动 softmax（yolo11n-cls 导出的 tflite 输出未归一化 logits）
            var max = Float.NEGATIVE_INFINITY
            for (v in probs) if (v > max) max = v
            var sum = 0f
            for (i in probs.indices) {
                probs[i] = kotlin.math.exp(probs[i] - max)
                sum += probs[i]
            }
            var best = 0
            for (i in probs.indices) {
                probs[i] /= sum
                if (probs[i] > probs[best]) best = i
            }
            val conf = probs[best]
            val name = labels.getOrNull(best) ?: return null
            if (conf < MIN_CONF) return null
            name to conf
        } catch (e: Exception) {
            Logx.err("界面分类异常：${e.message}")
            null
        }
    }
}
