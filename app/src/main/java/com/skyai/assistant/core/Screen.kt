package com.skyai.assistant.core

import android.content.Context
import android.util.DisplayMetrics
import android.view.WindowManager

/** 屏幕真实分辨率工具，用于把视觉模型返回的归一化坐标换算成像素坐标 */
object Screen {

    @Volatile var widthPx = 1080
    @Volatile var heightPx = 2340
    @Volatile var densityDpi = 420

    @Suppress("DEPRECATION")
    fun refresh(ctx: Context) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        widthPx = dm.widthPixels
        heightPx = dm.heightPixels
        densityDpi = dm.densityDpi
        // v8.19g296cg180：同一时刻按 dp 边距算好游戏按钮位置（见 UILayout）
        try { UILayout.refresh(ctx) } catch (_: Throwable) {}
    }

    /** 视觉模型统一使用 0..1000 归一化坐标。
     *  光遇是横屏游戏：x 方向 = 物理长边，y 方向 = 物理短边。
     *  App 界面是竖屏（getRealMetrics 返回 宽=短边），这里强制按横屏语义换算，
     *  否则同一个百分比会被方向尺寸算错（偏差可达 2.66 倍）。 */
    fun toPxX(norm: Int): Float = (norm.coerceIn(0, 1000) / 1000f) * maxOf(widthPx, heightPx)
    fun toPxY(norm: Int): Float = (norm.coerceIn(0, 1000) / 1000f) * minOf(widthPx, heightPx)

    /** 横屏宽度/高度（游戏坐标系） */
    val gameWidth: Int get() = maxOf(widthPx, heightPx)
    val gameHeight: Int get() = minOf(widthPx, heightPx)
}
