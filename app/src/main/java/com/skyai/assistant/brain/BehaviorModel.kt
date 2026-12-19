package com.skyai.assistant.brain

import android.content.Context
import com.skyai.assistant.core.Logx
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 行为策略模型（PC 端 PolicyNet 导出）：36 维语义特征 → (目标X, 目标Y, 按下概率)。
 * 坐标均为全屏归一化 0..1（横屏游戏语义），与分辨率无关。
 * 权重文件 behavior_model.bin：net.0(15→128) + ReLU + net.3(128→64) + ReLU + pos(64→2) + down(64→1)。
 */
object BehaviorModel {

    private const val IN = 36
    private const val H1 = 128
    private const val H2 = 64

    @Volatile
    var ready = false
        private set

    @Volatile
    private var failed = false

    private var w1: FloatArray? = null
    private var b1: FloatArray? = null
    private var w2: FloatArray? = null
    private var b2: FloatArray? = null
    private var w3: FloatArray? = null
    private var b3: FloatArray? = null
    private var w4: FloatArray? = null
    private var b4: FloatArray? = null

    fun init(ctx: Context) {
        if (ready || failed) return
        try {
            ctx.assets.open("behavior_model.bin").use { inp ->
                val buf = ByteBuffer.wrap(inp.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                fun readTensor(): FloatArray {
                    val r = buf.int
                    val c = buf.int
                    require(r in 1..4096 && c in 1..8192 && r * c <= 8192) {
                        "非法张量维度 r=$r c=$c"
                    }
                    val n = r * c
                    val a = FloatArray(n)
                    for (i in 0 until n) a[i] = buf.float
                    return a
                }
                w1 = readTensor(); b1 = readTensor()
                w2 = readTensor(); b2 = readTensor()
                w3 = readTensor(); b3 = readTensor()
                w4 = readTensor(); b4 = readTensor()
                require(!buf.hasRemaining()) { "模型文件有多余字节：${buf.remaining()}" }
                require(w1!!.size == IN * 128) { "模型输入维度不是 $IN，请更新 v2 行为模型" }
            }
            ready = true
            Logx.ok("行为模型已加载（策略MLP）")
        } catch (e: Exception) {
            failed = true
            // v8.19g132 日志整改：原文 `行为模型加载失败：${e.message}` 只说了"失败"两个字，
            // 看日志的人（包括 AI 自己）会以为"自动点击坏了"。实际影响面很小——2026-09-15 追完链路：
            //  · 这个模型只用于「行为测验」预览里画预测靶心（AutoEngine 画标记处 / OverlayService 预览图）
            //  · 它不可用 → lastBehaviorPred 恒为 null → executeBehavior() 首行 `if (pred == null) return false`
            //     → 反而让「④ 行为执行」的**规则白名单**路径得以执行 → 自动点击照常工作
            //     （真机日志实证：模型失败的同时 `✓ 本轮自动点击 hold_interact conf=58%` 正常打出）
            // 所以如实写清"影响什么、不影响什么"，不再让人误判成功能损坏。
            Logx.err("行为模型不可用（${e.message}）→ 仅影响「行为测验」的靶心预览；" +
                "自动点击走规则白名单，不受影响")
        }
    }

    /** 前向：输入 15 维特征，返回 [x, y, downProb]（0..1）。 */
    fun predict(f: FloatArray): FloatArray {
        if (!ready || f.size != IN) return floatArrayOf(0.5f, 0.5f, 0f)
        val a1 = w1!!; val c1 = b1!!
        val a2 = w2!!; val c2 = b2!!
        val a3 = w3!!; val c3 = b3!!
        val a4 = w4!!; val c4 = b4!!

        val h1 = FloatArray(H1)
        for (j in 0 until H1) {
            var s = c1[j]
            val off = j * IN
            for (i in 0 until IN) s += f[i] * a1[off + i]
            h1[j] = if (s > 0f) s else 0f
        }
        val h2 = FloatArray(H2)
        for (j in 0 until H2) {
            var s = c2[j]
            val off = j * H1
            for (i in 0 until H1) s += h1[i] * a2[off + i]
            h2[j] = if (s > 0f) s else 0f
        }
        var px = c3[0]
        var py = c3[1]
        for (i in 0 until H2) {
            px += h2[i] * a3[i]
            py += h2[i] * a3[H2 + i]
        }
        var dl = c4[0]
        for (i in 0 until H2) dl += h2[i] * a4[i]
        val prob = 1f / (1f + Math.exp(-dl.toDouble()).toFloat())
        return floatArrayOf(
            px.coerceIn(0f, 1f),
            py.coerceIn(0f, 1f),
            prob.coerceIn(0f, 1f)
        )
    }
}
