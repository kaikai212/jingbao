package com.skyai.assistant.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.widget.OverScroller
import androidx.appcompat.widget.AppCompatEditText

/**
 * v8.19g199：**带惯性滑动的多行输入框**（用户要求：像浏览器那样，松手还能继续滑）。
 *
 * 背景：Android 多行 EditText 的滚动由 TextView 的 `scrollTo` 实现，是"拖拽式"——
 * 手指抬起即停，**没有 fling（惯性）**。浏览器/列表那种"甩一下继续滚"的观感需要自己补。
 *
 * 做法：VelocityTracker 记录速度 + OverScroller 做衰减动画：
 *  · DOWN  记轨迹，并立刻停住上一段惯性（手指按住=刹住）
 *  · MOVE  按手指位移 scrollTo（与原生拖拽手感一致），两端 clamp 不越界
 *  · UP    取竖向速度交给 fling，速度太小（<60px/s）就不启动，避免"抖一下就滑很远"
 *
 * 安全阀：**只在内容超出可视高度时接管**（maxScroll > 0）；否则完全走原生逻辑，
 * 这样正常短文本的点击定位光标、长按选词等行为一概不受影响。
 */
class FlingEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    private val scroller = OverScroller(context)
    private val tracker = VelocityTracker.obtain()
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var lastY = 0f
    private var downY = 0f
    private var dragging = false
    private var moved = false          // 本次手势是否已经变成"滑动"（而非点击）

    /** 可滚动区间（px）。<=0 表示内容未超出，不需要接管 */
    private fun maxScroll(): Int {
        val l = layout ?: return 0
        return (l.height + paddingTop + paddingBottom - height).coerceAtLeast(0)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (maxScroll() <= 0) return super.onTouchEvent(ev)   // 没超高 → 全部原生

        //  v8.19g206 修复（用户反馈"快速下滑老是选中文字、误触复制"）：
        // g202 让 super 收 DOWN、滑动期间不给 MOVE ⇒ super 只看得到 DOWN，
        // **手指按住超过长按阈值（500ms）它就判为长按 → 触发选词/放大镜**。
        // 快速下滑一次常常超过 500ms，于是每次滑都选中一段文字。
        // 修法：**一旦判定为滑动（位移超过 touchSlop）就 cancelLongPress()**，
        // 并在抬手时给 super 补一个 ACTION_CANCEL —— 告诉它"这次不是点击、也不是长按"。
        // 单击（不滑）仍完全交给 super，所以**光标定位、长按选词、复制这些功能都保留**。
        return when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = ev.y
                lastY = ev.y
                dragging = true
                moved = false
                scroller.forceFinished(true)                  // 按下即刹住惯性
                tracker.clear()
                tracker.addMovement(ev)
                super.onTouchEvent(ev)                        // 建立点击上下文
            }
            MotionEvent.ACTION_MOVE -> {
                tracker.addMovement(ev)
                if (!moved && kotlin.math.abs(ev.y - downY) > touchSlop) {
                    moved = true
                    cancelLongPress()                         //  关键：别让它变成长按选词
                }
                if (moved) {
                    val dy = (lastY - ev.y).toInt()
                    if (dy != 0) {
                        lastY = ev.y
                        scrollTo(0, (scrollY + dy).coerceIn(0, maxScroll()))
                    }
                    true
                } else {
                    super.onTouchEvent(ev)                    // 还在死区里 → 交给原生判断
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (moved) {
                    // 这次是滑动：给 super 一个 CANCEL 收尾，避免它把 DOWN 当成"待完成点击"
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                    if (dragging) {
                        dragging = false
                        tracker.addMovement(ev)
                        tracker.computeCurrentVelocity(1000, 6000f)
                        val vy = (tracker.yVelocity * 1.15f).toInt()
                        if (kotlin.math.abs(vy) > 60) {
                            scroller.fling(0, scrollY, 0, -vy, 0, 0, 0, maxScroll())
                            postInvalidateOnAnimation()
                        }
                    }
                    true
                } else {
                    dragging = false
                    super.onTouchEvent(ev)                    // 真点击 → 原生处理（光标/选词照旧）
                }
            }
            else -> super.onTouchEvent(ev)
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(0, scroller.currY.coerceIn(0, maxScroll()))
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        try { tracker.recycle() } catch (_: Throwable) {}
    }
}
