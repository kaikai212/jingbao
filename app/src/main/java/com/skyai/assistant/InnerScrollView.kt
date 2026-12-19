package com.skyai.assistant

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.ScrollView

/**
 * v8.19g296cg152（用户 12-01「聊天记录那个框里面不能上下滑动，超出部分就是截断了」）：
 * 嵌在页面 ScrollView 里的聊天框。
 *
 * 两层的 ScrollView 会抢手势：手指在聊天框上滑，外层先拦走 → 聊天框内容不动、看起来"被截断"。
 * 这里在手指按下/移动时直接告诉自己别被父容器拦截（`requestDisallowInterceptTouchEvent`），
 * 于是框内滑动只滚聊天记录；手指落在框外时，系统在 ACTION_DOWN 自动清掉这个标记，整页照常滚。
 */
class InnerScrollView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : ScrollView(ctx, attrs) {

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return super.onTouchEvent(ev)
    }
}
