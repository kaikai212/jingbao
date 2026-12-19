package com.skyai.assistant.core

import android.content.Context
import android.os.Build
import android.view.WindowManager

/**
 * v8.19g296cg180（用户 12-04「能做到自动获取长宽比，自动根据现在数据启动时就直接算好吗」）：
 * **游戏按钮按 dp 从屏幕边角定位**，不再写死百分比。
 *
 * 为什么：光遇（Unity）的 UI 是"距边缘固定 dp"，换分辨率时像素值随密度走；
 * 而百分比会随长宽比漂移（20:9 与 16:9 的底部按钮，百分比差 3~5% → 点空）。
 *
 * 常数来自当前真机反推（横屏 2780×1264 / 420dpi）：
 *   摇杆   左 138dp  下 96dp
 *   跳跃   右 181dp  下 132dp
 *   聊天   左  90dp  下 38dp
 *   发送   右 119dp  下 47dp
 *   设置   右  92dp  上 38dp
 *
 * 坐标口径与 [Screen] 一致：x 用长边、y 用短边（光遇是横屏游戏），
 * 输出 0..1000 归一化，供 YOLO/模板/点击共用。
 */
object UILayout {

    @Volatile private var gameW = 0
    @Volatile private var gameH = 0
    @Volatile private var density = 1f
    @Volatile private var insetBottomPx = 0
    @Volatile private var insetTopPx = 0

    /** dp → 像素（按当前设备密度） */
    private fun dp(v: Float): Float = v * density

    private fun nx(px: Float): Int =
        if (gameW <= 0) 0 else (px / gameW * 1000f).toInt().coerceIn(0, 1000)

    private fun ny(py: Float): Int =
        if (gameH <= 0) 0 else (py / gameH * 1000f).toInt().coerceIn(0, 1000)

    /** 读真实分辨率 / 密度 / 系统栏高度（每次启动、以及分辨率变化时调用） */
    @Suppress("DEPRECATION")
    fun refresh(ctx: Context) {
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = android.util.DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            gameW = maxOf(dm.widthPixels, dm.heightPixels)
            gameH = minOf(dm.widthPixels, dm.heightPixels)
            density = if (dm.density > 0f) dm.density else dm.densityDpi / 160f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val b = wm.currentWindowMetrics.bounds
                    gameW = maxOf(b.width(), b.height())
                    gameH = minOf(b.width(), b.height())
                } catch (_: Throwable) {}
            }
            // 系统栏高度用资源估算（status_bar / navigation_bar），拿不到就 0
            try {
                val rid = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
                if (rid > 0) insetTopPx = ctx.resources.getDimensionPixelSize(rid)
                val nid = ctx.resources.getIdentifier("navigation_bar_height", "dimen", "android")
                if (nid > 0) insetBottomPx = ctx.resources.getDimensionPixelSize(nid)
            } catch (_: Throwable) {}
            Logx.i("布局自适应：${gameW}x${gameH} @${"%.2f".format(density)}x" +
                "（短边 ${gameH}px）｜摇杆(${joystick().first},${joystick().second})" +
                "｜跳跃(${jump().first},${jump().second})｜聊天(${chatBubble().first},${chatBubble().second})")
        } catch (t: Throwable) {
            Logx.err("布局自适失败：${t.message}")
        }
    }

    private fun ready() = gameW > 0 && gameH > 0

    /** 左下摇杆中心 */
    fun joystick(): Pair<Int, Int> =
        if (!ready()) 130 to 800
        else nx(dp(138f)) to ny(gameH - dp(96f) - insetBottomPx)

    /** 右下跳跃键 */
    fun jump(): Pair<Int, Int> =
        if (!ready()) 829 to 725
        else nx(gameW - dp(181f)) to ny(gameH - dp(132f) - insetBottomPx)

    /** 右上设置齿轮 */
    fun settings(): Pair<Int, Int> =
        if (!ready()) 913 to 78
        else nx(gameW - dp(92f)) to ny(dp(38f) + insetTopPx)

    /**
     * 左下聊天唤出（**只用于启动日志自检**，不参与实际点击）。
     * 聊天/输入框/发送三点的取点在 [com.skyai.assistant.coord.TemplateCoordinator.sendChatInternal]，
     * 优先级是「截图校准 > 手动校准 > 内置模板」，与这里无关——用户 12-04 明确要求保持原样。
     */
    fun chatBubble(): Pair<Int, Int> =
        if (!ready()) 85 to 922
        else nx(dp(90f)) to ny(gameH - dp(38f) - insetBottomPx)

    /** 顶部斗篷能量条（短边 6.9% 处） */
    fun wingBar(): Pair<Int, Int> = 498 to 69

    /** 当前屏幕长宽比（长边/短边），用于日志与调试 */
    fun aspect(): Float = if (!ready()) 0f else gameW.toFloat() / gameH
}
