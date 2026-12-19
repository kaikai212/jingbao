package com.skyai.assistant.vision

import android.graphics.Bitmap
import android.graphics.Color

/**
 * 色块跟踪器（2026-12-15 模拟器实测沉淀）。
 *
 * 为什么要有它：
 *   视觉模型定位一帧要 0.3~1.5 秒，走路却是每帧都要方向。
 *   实测最稳的组合是「模型认一次 → 取目标的颜色 → 本地按颜色每帧跟」：
 *     · 模型给框（语义对，但同一目标两次给的框可能差一倍，甚至给出整屏大框）
 *     · 颜色块给尺寸（像素级稳定，面积增长就是"在靠近"）
 *
 * 三条实测教训（都已落进实现）：
 *   ① **不能全画面找色**：顶部 HUD、左上角悬浮图标、右下跳跃键里都有红点，
 *      曾经把"翅膀图标旁的小红点"当成蜡烛 → 人一直朝屏幕顶端走。→ [uiMask]
 *   ② **太小的块不算目标**：小于种子面积 30% 视为换了目标（红点/花瓣），返回 null 让上层重认。
 *   ③ **面积要按"相对种子"判断**：绝对像素阈值对小目标（18×20 = 0.9% 屏）永远到不了，
 *      会一路走过头。→ [areaRatio]
 *
 * 不依赖 OpenCV：全部用 Bitmap 像素 + 降采样网格，手机 CPU 上 2~5ms。
 */
object ColorTracker {

    /** 跟踪框（归一化 0..1）+ 相对种子的面积比 */
    data class Track(val l: Float, val t: Float, val r: Float, val b: Float, val areaRatio: Float) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
        val w: Float get() = r - l
        val h: Float get() = b - t
    }

    // 降采样网格：192×108 足够分辨光遇里的小蜡烛，且只要 2 万像素
    private const val GW = 192
    private const val GH = 108

    /** UI 遮罩：这些区域一律不参与找色（比例来自实测：顶部能量条 13%、左下摇杆、右下跳跃） */
    private const val UI_TOP = 0.13f
    private const val UI_LEFT = 0.08f
    private const val UI_RIGHT = 0.90f
    private const val UI_BOTTOM = 0.96f

    @Volatile private var hLo = 0f; @Volatile private var hHi = 20f      // 色相范围（0..360）
    @Volatile private var sMin = 0.42f; @Volatile private var vMin = 0.30f
    @Volatile private var a0 = 0f          // 种子面积（网格像素）
    @Volatile private var seeded = false
    @Volatile private var lastCx = -1f; @Volatile private var lastCy = -1f

    fun reset() {
        seeded = false; a0 = 0f; lastCx = -1f; lastCy = -1f
    }

    fun isSeeded(): Boolean = seeded

    /**
     * 用模型给的框取色当种子。
     * @param box 归一化 l,t,r,b
     * @return 取色是否成功
     */
    fun seed(bmp: Bitmap, box: Track): Boolean {
        val g = grid(bmp) ?: return false
        val x1 = (box.l * GW).toInt().coerceIn(0, GW - 4)
        val y1 = (box.t * GH).toInt().coerceIn(0, GH - 4)
        val x2 = (box.r * GW).toInt().coerceIn(x1 + 2, GW - 1)
        val y2 = (box.b * GH).toInt().coerceIn(y1 + 2, GH - 1)

        // 只取框中心 70%，避免把背景/边框颜色混进来（实测混进草地后整屏都是"目标"）
        val cw = ((x2 - x1) * 0.7f).toInt().coerceAtLeast(2)
        val ch = ((y2 - y1) * 0.7f).toInt().coerceAtLeast(2)
        val cx0 = x1 + ((x2 - x1) - cw) / 2
        val cy0 = y1 + ((y2 - y1) - ch) / 2

        val hs = ArrayList<Float>(cw * ch)
        var sSum = 0f; var vSum = 0f; var n = 0
        for (y in cy0 until cy0 + ch) {
            for (x in cx0 until cx0 + cw) {
                val p = g[y * GW + x]
                val hsv = FloatArray(3)
                Color.colorToHSV(p, hsv)
                if (hsv[1] < 0.25f) continue          // 灰度/白色不要
                hs.add(hsv[0]); sSum += hsv[1]; vSum += hsv[2]; n++
            }
        }
        if (n < 6) return false
        hs.sort()
        val medH = hs[hs.size / 2]
        val medS = sSum / n
        val medV = vSum / n

        hLo = (medH - 14f).coerceAtLeast(0f)
        hHi = (medH + 14f).coerceAtMost(360f)
        sMin = (medS * 0.65f).coerceIn(0.25f, 0.95f)
        vMin = (medV * 0.55f).coerceIn(0.18f, 0.95f)

        a0 = ((x2 - x1) * (y2 - y1)).toFloat()
        seeded = true
        lastCx = (x1 + x2) / 2f
        lastCy = (y1 + y2) / 2f
        return true
    }

    /**
     * 每帧跟踪。找不到（或找到的块明显不是同一目标）返回 null，由上层决定重认。
     */
    fun update(bmp: Bitmap): Track? {
        if (!seeded || a0 <= 0f) return null
        val g = grid(bmp) ?: return null
        val mask = BooleanArray(GW * GH)
        val yTop = (GH * UI_TOP).toInt()
        val yBot = (GH * UI_BOTTOM).toInt()
        val xL = (GW * UI_LEFT).toInt()
        val xR = (GW * UI_RIGHT).toInt()
        val hsv = FloatArray(3)
        for (y in yTop until yBot) {
            for (x in xL until xR) {
                Color.colorToHSV(g[y * GW + x], hsv)
                val h = hsv[0]
                val inHue = if (hLo <= hHi) h in hLo..hHi else (h >= hLo || h <= hHi)
                mask[y * GW + x] = inHue && hsv[1] >= sMin && hsv[2] >= vMin
            }
        }

        // 连通块（4 邻域 BFS），取"离上次位置最近 + 面积够大"的那块
        val seen = BooleanArray(GW * GH)
        val stack = IntArray(GW * GH)
        var bestScore = -1f
        var best: Track? = null
        var bestArea = 0
        for (i in 0 until GW * GH) {
            if (!mask[i] || seen[i]) continue
            var sp = 0
            stack[sp++] = i; seen[i] = true
            var minX = GW; var maxX = 0; var minY = GH; var maxY = 0; var cnt = 0
            while (sp > 0) {
                val p = stack[--sp]
                val px = p % GW; val py = p / GW
                cnt++
                if (px < minX) minX = px; if (px > maxX) maxX = px
                if (py < minY) minY = py; if (py > maxY) maxY = py
                // 4 邻域
                if (px > 0 && mask[p - 1] && !seen[p - 1]) { seen[p - 1] = true; stack[sp++] = p - 1 }
                if (px < GW - 1 && mask[p + 1] && !seen[p + 1]) { seen[p + 1] = true; stack[sp++] = p + 1 }
                if (py > 0 && mask[p - GW] && !seen[p - GW]) { seen[p - GW] = true; stack[sp++] = p - GW }
                if (py < GH - 1 && mask[p + GW] && !seen[p + GW]) { seen[p + GW] = true; stack[sp++] = p + GW }
            }
            if (cnt < 6) continue                       // 噪点
            if (cnt < 0.30f * a0) continue              // ③ 比种子小太多 = 换了东西
            val ccx = (minX + maxX) / 2f
            val ccy = (minY + maxY) / 2f
            val d = if (lastCx < 0) 0f else
                kotlin.math.hypot((ccx - lastCx) / GW, (ccy - lastCy) / GH)
            val score = cnt.toFloat() / (1f + d * 4f)   // 大 + 近 优先
            if (score > bestScore) {
                bestScore = score
                bestArea = cnt
                best = Track(
                    minX.toFloat() / GW, minY.toFloat() / GH,
                    (maxX + 1).toFloat() / GW, (maxY + 1).toFloat() / GH,
                    cnt.toFloat() / a0
                )
            }
        }
        val b = best ?: return null
        lastCx = b.cx * GW; lastCy = b.cy * GH
        return b
    }

    /** 到位：面积相对种子涨到 [ratio] 倍（实测小目标取 3~8 之间更稳，默认 3.5） */
    fun arrived(t: Track, ratio: Float = 3.5f, maxOff: Float = 0.14f, selfCx: Float = 0.5f): Boolean =
        t.areaRatio >= ratio && kotlin.math.abs(t.cx - selfCx) <= maxOff

    /** 走过头：涨到过 1.35 倍之后又掉回 80% 以下（说明已经越过目标） */
    fun overshot(t: Track, peak: Float): Boolean = peak > 1.35f && t.areaRatio < peak * 0.8f

    // ---- 内部：降采样成 IntArray 灰度/彩色网格 ----
    private fun grid(bmp: Bitmap): IntArray? {
        if (bmp.width < 8 || bmp.height < 8) return null
        val small = Bitmap.createScaledBitmap(bmp, GW, GH, true)
        val arr = IntArray(GW * GH)
        small.getPixels(arr, 0, GW, 0, 0, GW, GH)
        if (small !== bmp) small.recycle()
        return arr
    }
}
