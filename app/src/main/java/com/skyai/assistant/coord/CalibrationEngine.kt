package com.skyai.assistant.coord

import android.graphics.Bitmap
import android.graphics.Color
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.vision.P

/**
 * 自学习校准引擎：在手机上自动检测聊天气泡、聊天输入框、键盘回车/发送键的屏幕位置。
 *
 * 原理：截屏 → 图像分析（亮度/色彩扫描）→ 找到目标区域中心 → 返回百分比坐标。
 * 校准结果保存到 Config，后续运行直接复用，不再依赖模板图。
 */
object CalibrationEngine {

    private fun grab(): Bitmap? = CaptureService.instance?.grab()

    private fun gray(pixel: Int): Float =
        Color.red(pixel) * 0.299f + Color.green(pixel) * 0.587f + Color.blue(pixel) * 0.114f

    private fun toPct(x: Int, y: Int, w: Int, h: Int) =
        P((x * 1000 / w).coerceIn(10, 990), (y * 1000 / h).coerceIn(10, 990))

    // ---------------------------------------------------------------- 聊天气泡

    /**
     * 在游戏主界面截图中检测聊天气泡图标位置。
     *
     * 光遇聊天气泡特征：屏幕左下角或左上角的一个白色/亮色图标，周围是较暗的游戏画面。
     * 策略：扫描左下方区域，找最亮的孤立区域（气泡图标通常比周围亮）。
     */
    fun detectChatBubble(): P? {
        val raw = grab() ?: return null
        return try {
            val w = raw.width; val h = raw.height
            // 搜索左下角 25%×30% 区域（聊天气泡在光遇左下角）
            var bestX = 0; var bestY = 0; var bestScore = 0f
            for (y in h * 70 / 100 until h * 98 / 100 step 6) {
                for (x in 0 until w * 25 / 100 step 6) {
                    var sum = 0f; var cnt = 0
                    for (dy in -6..6 step 3) {
                        for (dx in -6..6 step 3) {
                            val px = (x + dx).coerceIn(0, w - 1)
                            val py = (y + dy).coerceIn(0, h - 1)
                            sum += gray(raw.getPixel(px, py))
                            cnt++
                        }
                    }
                    val avg = sum / cnt
                    // 越亮越高分
                    if (avg > bestScore) { bestScore = avg; bestX = x; bestY = y }
                }
            }
            raw.recycle()
            Logx.ok("检测到聊天气泡：像素($bestX,$bestY) 亮度=${bestScore.toInt()}")
            toPct(bestX, bestY, w, h)
        } catch (e: Exception) {
            raw.recycle()
            Logx.err("聊天气泡检测失败：${e.message}")
            null
        }
    }

    // ---------------------------------------------------------------- 输入框

    /**
     * 在聊天界面截图中检测半透明聊天输入框位置。
     * 输入框特征：画面中下部一条暗色半透明水平长条，宽度覆盖屏幕大部分。
     */
    fun detectInputBox(): P? {
        val raw = grab() ?: return null
        return try {
            val w = raw.width; val h = raw.height
            // 缩小到 1/4 加速
            val sw = w / 4; val sh = h / 4
            val small = Bitmap.createScaledBitmap(raw, sw, sh, true)
            raw.recycle()

            var bestY = sh * 30 / 100; var bestLen = 0
            for (y in sh * 20 / 100 until sh * 75 / 100 step 2) {
                var run = 0; var maxRun = 0
                for (x in 0 until sw) {
                    if (gray(small.getPixel(x, y)) < 80) { run++; if (run > maxRun) maxRun = run }
                    else run = 0
                }
                if (maxRun > bestLen) { bestLen = maxRun; bestY = y }
            }
            // v8.18g119：暗条不足屏宽 40% = 画面里没有输入框，如实返回 null。
            // 旧版找不到时用 30% 高度默认值兜底还打 ✓，"验证"永远假成功，
            // 掩盖了点击坐标/键盘动画等真实问题（0903 实测假坐标 (1354,380) 即 30% 默认值）。
            if (bestLen < sw * 40 / 100) {
                small.recycle()
                Logx.i("未检测到聊天输入框（最长暗条仅 ${bestLen * 100 / sw}% 屏宽）")
                return null
            }
            var left = 0; var right = sw - 1
            for (x in 0 until sw / 2) {
                if (gray(small.getPixel(x, bestY)) < 90) { left = x; break }
            }
            for (x in sw - 1 downTo sw / 2) {
                if (gray(small.getPixel(x, bestY)) < 90) { right = x; break }
            }
            small.recycle()

            val realX = (left + right) * 2; val realY = bestY * 4
            Logx.ok("检测到聊天输入框：原始像素($realX,$realY)")
            toPct(realX, realY, w, h)
        } catch (e: Exception) {
            raw.recycle()
            Logx.err("输入框检测失败：${e.message}")
            null
        }
    }

    // ---------------------------------------------------------------- 回车/发送键

    /**
     * 在键盘弹出后的截图中检测回车/发送键位置。
     *
     * 大多数 Android 输入法在横屏时：
     *   - 键盘占据屏幕底部约 35-45%
     *   - 回车/发送键在最右下角，通常颜色比周围按键更鲜艳（蓝色或彩色）
     *
     * 策略：扫描右下角区域，找颜色最鲜艳（饱和度最高）的键位。
     */
    fun detectEnterKey(): P? {
        val raw = grab() ?: return null
        return try {
            val w = raw.width; val h = raw.height
            val sw = w / 4; val sh = h / 4
            val small = Bitmap.createScaledBitmap(raw, sw, sh, true)
            raw.recycle()

            // 只搜索底部 45%（键盘区域）的右侧 40%
            val yStart = sh * 55 / 100
            // v8.19g287/289：**发送键检测扫到手势区**（极少数机型发完消息跳回桌面）的根因修复——
            //   95% 屏高在横屏（高 1264）上距底只剩 63px，若注入点击被系统判成上滑 = HOME。
            //    22:03 实测教训：原打算收到 88%，但本机真实发送键在 y=1141px（90.3%），
            //   收到 88% 会把正常发送键排除在外 → 检测失败。改为 **94%**（1188px，距底 76px）：
            //   既保留 90% 的真实发送键，又砍掉最贴底的 6% 危险带。
            //   只有「发送消息时闪退」开关打开才生效；关闭时保持原 95%，行为零变化。
            val yEnd = if (com.skyai.assistant.core.Config.sendFlashGuard) sh * 94 / 100 else sh * 95 / 100
            val xStart = sw * 60 / 100
            val xEnd = sw * 95 / 100

            var bestX = 0; var bestY = 0; var bestSat = 0f

            for (y in yStart until yEnd step 3) {
                for (x in xStart until xEnd step 3) {
                    val pixel = small.getPixel(x, y)
                    val r = Color.red(pixel); val g = Color.green(pixel); val b = Color.blue(pixel)
                    // 饱和度 = max(R,G,B) - min(R,G,B)，发送键通常比其他键更鲜艳
                    val sat = (maxOf(r, g, b) - minOf(r, g, b)).toFloat()
                    val bright = (r + g + b) / 3f
                    // 只考虑有一定亮度的键（排除黑背景）
                    if (bright > 40 && sat > bestSat) {
                        // 额外检查：是否是蓝色系（很多输入法发送键是蓝色）
                        val isBlueish = b > r * 0.9f && b > g * 0.7f
                        val score = sat * if (isBlueish) 1.3f else 1.0f
                        if (score > bestSat) {
                            bestSat = score
                            bestX = x; bestY = y
                        }
                    }
                }
            }
            small.recycle()

            if (bestSat < 15) {
                Logx.i("键盘检测：未找到明显发送键（饱和度=$bestSat），用默认右下角")
                // 回退：键盘最右下区域
                bestX = (sw * 90 / 100)
                bestY = (sh * 88 / 100)
            }

            val realX = bestX * 4; val realY = bestY * 4
            Logx.ok("检测到发送键：原始像素($realX,$realY) 饱和度=${bestSat.toInt()}")
            toPct(realX, realY, w, h)
        } catch (e: Exception) {
            raw.recycle()
            Logx.err("发送键检测失败：${e.message}")
            null
        }
    }
}
