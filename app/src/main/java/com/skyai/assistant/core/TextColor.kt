package com.skyai.assistant.core

import android.graphics.Bitmap

/**
 * v8.19g296cg43（用户 2026-11-21 10:05：「我要的是100%正确！能达到哪句话是谁发的吗」）：
 * **聊天文字颜色取色** —— 光遇给每个玩家分配固定颜色（名字/气泡文字都渲染成该色），
 * 不同玩家颜色必不同、同一玩家颜色必相同。颜色 = 说话人身份指纹，不需要名字。
 *
 * 取色算法（逐行）：
 *   ① 行区域 = y 千分比 ± 行高一半（行高 ≈ 2.2% 屏高），x 在面板内（5%~97%）
 *   ② 只收"文字像素"：亮度 ≥ 110 且饱和度 ≥ 0.25（排除面板半透明深底/背景）
 *   ③ 按 24 步长分 RGB 桶，取最大桶的均值 → 该行主色
 *   ④ 返回 0 表示取不到（该行没有可辨识文字像素）
 *
 * 注意：这是**颜色指纹**，不是名字。LocalJudge 用颜色把行归到同一说话人代号（P1/P2…）。
 */
object TextColor {

    /** 行高占屏高比例（×1000：22‰） */
    private const val ROW_H_PERMILLE = 22
    /** 亮度下限 / 饱和度下限 */
    private const val MIN_LUM = 110f
    private const val MIN_SAT = 0.25f
    /** RGB 分桶步长 */
    private const val BUCKET = 24

    /**
     * 取一行文字的主色。
     * @param yPer 该行 y 千分比（0~1000）
     * @return 打包 RGB（0xRRGGBB），取不到返回 0
     */
    fun pickLineColor(bmp: Bitmap, yPer: Int): Int {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return 0
        val cy = (h * yPer / 1000.0).toInt()
        val half = (h * ROW_H_PERMILLE / 1000.0 / 2).toInt().coerceAtLeast(6)
        val y0 = (cy - half).coerceIn(0, h - 1)
        val y1 = (cy + half).coerceIn(0, h - 1)
        val x0 = (w * 0.05).toInt()
        val x1 = (w * 0.97).toInt().coerceAtMost(w - 1)
        val cols = x1 - x0 + 1
        val rowCount = y1 - y0 + 1
        if (cols <= 0 || rowCount <= 0) return 0
        // getPixels 批量取（getPixel 每像素一次 JNI，一行要 1.3 万次会卡死主循环）
        val px = IntArray(cols * rowCount)
        try {
            bmp.getPixels(px, 0, cols, x0, y0, cols, rowCount)
        } catch (_: Throwable) { return 0 }

        // 分桶统计（key = r/BUCKET<<10 | g/BUCKET<<5 | b/BUCKET）
        val buckets = HashMap<Int, IntArray>(16)   // key -> [count, sumR, sumG, sumB]
        var i = 0
        while (i < px.size) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val mx = maxOf(r, g, b).toFloat()
            val mn = minOf(r, g, b).toFloat()
            val sat = if (mx <= 0f) 0f else (mx - mn) / mx
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            if (lum >= MIN_LUM && sat >= MIN_SAT) {
                val key = ((r / BUCKET) shl 10) or ((g / BUCKET) shl 5) or (b / BUCKET)
                val acc = buckets.getOrPut(key) { IntArray(4) }
                acc[0]++; acc[1] += r; acc[2] += g; acc[3] += b
            }
            i++
        }
        if (buckets.isEmpty()) return 0
        val best = buckets.maxByOrNull { it.value[0] } ?: return 0
        val n = best.value[0]
        if (n < 6) return 0    // 像素太少（该行没有文字/太暗）→ 不可信
        val r = best.value[1] / n
        val g = best.value[2] / n
        val b = best.value[3] / n
        return (r shl 16) or (g shl 8) or b
    }

    /** 颜色 → 稳定代号（同色判定：每通道差 ≤ 36 视为同色） */
    fun sameColor(a: Int, b: Int): Boolean {
        if (a == 0 || b == 0) return false
        return kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= 36 &&
               kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= 36 &&
               kotlin.math.abs((a and 0xFF) - (b and 0xFF)) <= 36
    }
}
