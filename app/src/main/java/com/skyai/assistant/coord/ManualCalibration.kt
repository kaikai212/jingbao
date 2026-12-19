package com.skyai.assistant.coord

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.vision.P
import kotlin.math.abs

/**
 * 手动校准引擎（含拖动调整模式）。
 *
 * 阶段一（校准）：全屏触摸层引导记录 3 个核心点（聊天气泡、输入框、发送键）。
 * 阶段二（调整）：校准完成后进入调整模式——触摸层收缩到顶部悬浮球面板以下，
 *   屏幕显示所有点的编号标记，用户可拖动任意点到正确位置（修正偏差），
 *   确认无误后点悬浮球面板的「保存校准」写入 Config。
 */
object ManualCalibration {

    private var wm: WindowManager? = null
    private var touchLayer: CalibOverlayView? = null
    private var onStep: ((String) -> Unit)? = null
    private var onSave: ((List<CalibPoint>) -> Unit)? = null

    private var step = 0
    private var finished = false
    private var adjusting = false
    /** 已收集的校准点（调整模式可拖动修改） */
    private val points = mutableListOf<CalibPoint>()
    /** 调整模式当前选中的点索引 */
    private var selectedIdx = -1
    /** 上次注入手势的时间：忽略无障碍注入事件的回响 */
    /** 上次记录点击的时间：防止光速连点 */
    private var lastTapTs = 0L
    /** 注入手势期间忽略可能返回到触摸层的系统事件。 */
    private var lastInjectTs = 0L
    /** 按下点坐标（游戏横屏语义，保存/注入用） */
    private var downX = 0f; private var downY = 0f
    /** 按下点窗口坐标（触摸层内坐标，红圈显示用——与手指同窗口，所见即所得） */
    private var downWinX = 0f; private var downWinY = 0f
    /** 触摸层在屏幕坐标系中的 Y 偏移（调整模式避开顶部面板） */
    private var layerOffsetY = 0
    private val handler = Handler(Looper.getMainLooper())

    private val hints = listOf(
        "第 1/3 步 · 点左下角聊天气泡。红圈出现后，我会替你把这一下同步到游戏。",
        "第 2/3 步 · 聊天面板弹出后，点左下角的文字输入位置，不要点屏幕中央。",
        "第 3/3 步 · 键盘弹出后，点右下角的发送／回车键。完成后可拖红点微调。"
    )

    /**
     * @param onStep 每步提示文字回调（显示在悬浮球面板上）
     * @param onSave 调整完成确认保存回调
     */
    fun start(ctx: Context, onStep: (String) -> Unit, onSave: (List<CalibPoint>) -> Unit) {
        dismiss()
        this.onStep = onStep
        this.onSave = onSave
        step = 0
        points.clear()
        finished = false
        adjusting = false
        selectedIdx = -1
        Screen.refresh(ctx)

        wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // ① 触摸层：自绘反馈（红圈/轨迹/标记与手指同一窗口坐标系，所见即所得）
        layerOffsetY = 0
        val tl = CalibOverlayView(ctx).apply {
            onCalibTouch = { winX, winY, rawX, rawY, action ->
                if (rawX > 0f || rawY > 0f) {
                    // 保存/注入用屏幕绝对坐标 rawX/rawY → 横屏游戏语义百分比
                    val gx = (rawX / Screen.gameWidth * 100f).coerceIn(0f, 100f)
                    val gy = (rawY / Screen.gameHeight * 100f).coerceIn(0f, 100f)
                    onTouch(gx, gy, winX, winY, action)
                }
            }
        }
        touchLayer = tl
        wm!!.addView(tl, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ))

        Logx.i("手动校准已启动")
        onStep?.invoke(hints[0])
    }

    // ---------------------------------------------------------------- 触摸处理

    /**
     * @param gx/gy 横屏游戏语义百分比（rawX/rawY 换算，保存/注入用）
     * @param winX/winY 触摸层窗口内坐标（红圈/轨迹显示用，与手指同窗口）
     */
    private fun onTouch(gx: Float, gy: Float, winX: Float, winY: Float, action: Int) {
        if (finished) return
        if (adjusting) {
            handleAdjust(gx, gy, winX, winY, action)
            return
        }
        if (System.currentTimeMillis() - lastInjectTs >= 300) {
            handleTap(gx, gy, winX, winY, action)
        }
    }

    /** 短按处理：DOWN 记录按下点，UP 触发记录+注入 */
    private fun handleTap(gx: Float, gy: Float, winX: Float, winY: Float, action: Int) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                downX = gx; downY = gy
                downWinX = winX; downWinY = winY
                touchLayer?.showTap(winX, winY)
            }
            MotionEvent.ACTION_UP -> {
                val now = System.currentTimeMillis()
                if (now - lastTapTs < 500) {
                    Logx.i("校准点击间隔过短（<500ms），忽略本次")
                    return
                }
                lastTapTs = now
                onTap(downX, downY, downWinX, downWinY)
            }
        }
    }

    private fun onTap(gx: Float, gy: Float, winX: Float, winY: Float) {
        // 红圈已在 DOWN 时画在窗口内（与手指同位置）
        Logx.ok("校准 ${step + 1}/3：记录(${gx.toInt()}%, ${gy.toInt()}%)")

        val point = when (step) {
            0 -> CalibPoint("bubble", gx, gy)
            1 -> CalibPoint("input", gx, gy)
            2 -> CalibPoint("send", gx, gy)
            else -> CalibPoint("?", gx, gy)
        }
        points.add(point)

        step++
        if (step >= hints.size) {
            enterAdjust()
        } else {
            onStep?.invoke(hints[step])
            Logx.i("校准步骤 ${step + 1}/${hints.size} 已记录")
        }
        // 触摸层会拦住用户点击；短暂放开并通过无障碍把本次点击送回游戏，
        // 这样下一步的聊天/键盘界面能自然出现。
        injectTapToGame(gx, gy)
    }

    // ---------------------------------------------------------------- 调整模式

    /** 校准完成 → 进入调整模式：显示各点标记，触摸层收缩让出顶部面板区，可拖动微调 */
    private fun enterAdjust() {
        adjusting = true
        val ctx = touchLayer?.context ?: return
        val d = ctx.resources.displayMetrics.density
        layerOffsetY = (300 * d).toInt()
        touchLayer?.viewOffsetY = layerOffsetY.toFloat()
        val lp = touchLayer?.layoutParams as? WindowManager.LayoutParams
        if (lp != null) {
            // 用触摸层当前实际高度（跟随屏幕方向），不依赖 Screen 缓存
            val fullH = touchLayer?.height ?: Screen.gameHeight
            lp.height = (fullH - layerOffsetY).coerceAtLeast(1)
            lp.y = layerOffsetY
            try { wm?.updateViewLayout(touchLayer!!, lp) } catch (_: Exception) {}
        }
        touchLayer?.showPoints(points, -1)
        onStep?.invoke("三点已记录 ✓ 如红点偏离，再拖到正确位置；确认无误点【保存三点坐标】")
        Logx.ok("进入调整模式：${points.size} 个点，可拖动微调")
    }

    private fun handleAdjust(gx: Float, gy: Float, winX: Float, winY: Float, action: Int) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                // 选中距离最近的点（15% 屏幕宽度内）
                selectedIdx = -1
                var best = 15f
                points.forEachIndexed { i, p ->
                    val dist = abs(p.cx - gx) + abs(p.cy - gy)
                    if (dist < best) { best = dist; selectedIdx = i }
                }
                if (selectedIdx >= 0) {
                    Logx.i("调整：选中点${selectedIdx + 1}（${points[selectedIdx].label}）")
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (selectedIdx < 0 || selectedIdx >= points.size) return
                val old = points[selectedIdx]
                // 平移：中心移动，区域随之平移
                val dx = gx - old.cx
                val dy = gy - old.cy
                points[selectedIdx] = old.copy(
                    cx = gx, cy = gy,
                    left = (old.left + dx).coerceIn(0f, 100f),
                    top = (old.top + dy).coerceIn(0f, 100f),
                    right = (old.right + dx).coerceIn(0f, 100f),
                    bottom = (old.bottom + dy).coerceIn(0f, 100f)
                )
                touchLayer?.showPoints(points, selectedIdx)
            }
            MotionEvent.ACTION_UP -> {
                if (selectedIdx >= 0) {
                    val p = points[selectedIdx]
                    Logx.ok("调整：点${selectedIdx + 1}（${p.label}）→ (${p.cx.toInt()}%, ${p.cy.toInt()}%)")
                }
                selectedIdx = -1
                touchLayer?.showPoints(points, -1)
            }
        }
    }

    /** 悬浮球面板「保存校准」按钮：确认并写入 */
    fun confirm() {
        if (!adjusting || finished) return
        Logx.ok("校准确认保存：${points.map { "${it.label}(${it.cx.toInt()}%,${it.cy.toInt()}%)" }}")
        val cb = onSave
        val st = onStep
        dismiss()
        try { st?.invoke("校准已保存 ✓") } catch (_: Exception) {}
        try { cb?.invoke(points) } catch (e: Exception) { Logx.err("保存回调异常：${e.message}") }
        onSave = null
    }

    /** 放弃校准（悬浮球面板「收起/退出」时调用） */
    fun cancel() {
        if (finished) return
        Logx.i("校准已取消")
        dismiss()
        onSave = null
    }

    /** 将当前教学点击转发到游戏。若无障碍未开启，仍记录坐标，用户可后续微调。 */
    private fun injectTapToGame(xPct: Float, yPct: Float) {
        val svc = SkyAccessibilityService.instance ?: return
        val tl = touchLayer ?: return
        val w = wm ?: return
        val lp = tl.layoutParams as? WindowManager.LayoutParams ?: return
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        try { w.updateViewLayout(tl, lp) } catch (_: Exception) {}
        lastInjectTs = System.currentTimeMillis()
        val point = P((xPct * 10).toInt().coerceIn(10, 990), (yPct * 10).toInt().coerceIn(10, 990))
        svc.tapNoWait(Screen.toPxX(point.x), Screen.toPxY(point.y), 50)
        handler.postDelayed({
            if (touchLayer === tl) {
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                try { w.updateViewLayout(tl, lp) } catch (_: Exception) {}
            }
        }, 300)
    }

    /** 幂等清理 */
    private fun dismiss() {
        finished = true
        handler.removeCallbacksAndMessages(null)
        touchLayer?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        touchLayer = null; wm = null
    }
}

/**
 * 校准触摸层（自绘反馈）：红圈/滑动轨迹/调整标记都画在本窗口内，
 * 与手指触控使用同一窗口坐标系——窗口被系统安全区裁切/偏移也不影响显示正确性（所见即所得）。
 */
private class CalibOverlayView(ctx: Context) : View(ctx) {

    /** 触摸回调：winX/winY=窗口内坐标（显示用），rawX/rawY=屏幕绝对坐标（换算保存用） */
    var onCalibTouch: ((winX: Float, winY: Float, rawX: Float, rawY: Float, action: Int) -> Unit)? = null

    private val circlePaint = Paint().apply {
        color = Color.rgb(255, 40, 40); style = Paint.Style.STROKE; strokeWidth = 8f
    }
    private val fillPaint = Paint().apply { color = Color.argb(60, 255, 40, 40) }
    private val textPaint = Paint().apply {
        color = Color.WHITE; textSize = 34f; isAntiAlias = true
    }
    private val selectedPaint = Paint().apply {
        color = Color.rgb(80, 200, 255); style = Paint.Style.STROKE; strokeWidth = 10f
    }
    private var tapX = -1f; private var tapY = -1f
    private var trailX1 = -1f; private var trailY1 = -1f
    private var trailX2 = -1f; private var trailY2 = -1f
    private var pts: List<CalibPoint> = emptyList()
    private var sel = -1

    /** 窗口在屏幕坐标系中的 Y 偏移（调整模式触摸层收缩到面板下方） */
    @Volatile
    var viewOffsetY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        onCalibTouch?.invoke(event.x, event.y, event.rawX, event.rawY, event.action)
        return true
    }

    /** 点击红圈：窗口内坐标（=手指位置） */
    fun showTap(x: Float, y: Float) {
        tapX = x; tapY = y
        trailX1 = -1f; pts = emptyList()
        invalidate()
    }

    /** 滑动轨迹：窗口内坐标 */
    fun showTrail(x1: Float, y1: Float, x2: Float, y2: Float) {
        trailX1 = x1; trailY1 = y1
        trailX2 = x2; trailY2 = y2
        invalidate()
    }

    /** 调整模式标记：百分比 → 窗口内坐标 */
    fun showPoints(list: List<CalibPoint>, selectedIdx: Int = -1) {
        pts = list; sel = selectedIdx
        tapX = -1f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (tapX >= 0) {
            canvas.drawCircle(tapX, tapY, 34f, circlePaint)
            canvas.drawCircle(tapX, tapY, 12f, fillPaint)
        }
        if (trailX1 >= 0) {
            canvas.drawRect(trailX1, trailY1, trailX2, trailY2, circlePaint)
        }
        if (pts.isNotEmpty()) {
            pts.forEachIndexed { i, p ->
                // 屏幕语义（横屏：长边=gameWidth）→ 窗口内坐标（扣窗口偏移）
                val cx = p.cx / 100f * Screen.gameWidth
                val cy = p.cy / 100f * Screen.gameHeight - viewOffsetY
                canvas.drawCircle(cx, cy, if (i == sel) 46f else 34f, if (i == sel) selectedPaint else circlePaint)
                canvas.drawCircle(cx, cy, 12f, fillPaint)
                canvas.drawText("${i + 1}", cx + 24f, cy - 26f, textPaint)
            }
        }
    }
}

/** 校准点：可选含区域 (left/top/right/bottom 百分比)，用于方向键和滑动范围 */
data class CalibPoint(
    val label: String,     // bubble/input/send/exit/move/swipe
    val cx: Float,        // 中心 X%
    val cy: Float,        // 中心 Y%
    val left: Float = cx, val top: Float = cy,
    val right: Float = cx, val bottom: Float = cy
)
