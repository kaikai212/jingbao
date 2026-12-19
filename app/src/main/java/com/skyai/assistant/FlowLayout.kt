package com.skyai.assistant

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * v8.19g296cg138（用户 11-30「人像记忆大改动：角色卡点进三级界面，里面分爱好/爱吃的/性格…」）：
 * **极简流式布局**——子 View 从左到右排，排满一行自动换行。用于人像档案的标签墙。
 * 不处理 margin，列间距/行间距用 [hGap] / [vGap]（像素）。
 */
class FlowLayout @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : ViewGroup(ctx, attrs) {

    var hGap = 0
    var vGap = 0

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    private fun place(measure: Boolean, widthSpec: Int, heightSpec: Int, w: Int) {
        var x = paddingLeft
        var y = paddingTop
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            if (measure) measureChild(c, widthSpec, heightSpec)
            val cw = c.measuredWidth
            val ch = c.measuredHeight
            if (x > paddingLeft && x + cw > w) {
                x = paddingLeft
                y += rowH + vGap
                rowH = 0
            }
            if (!measure) c.layout(x, y, x + cw, y + ch)
            x += cw + hGap
            rowH = maxOf(rowH, ch)
        }
        if (measure) {
            val totalH = if (childCount == 0) 0 else y + rowH
            setMeasuredDimension(w, resolveSize(totalH + paddingBottom, heightSpec))
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val full = MeasureSpec.getSize(widthMeasureSpec)
        place(true, widthMeasureSpec, heightMeasureSpec, full - paddingRight)
        // place(true,…) 内部已按内容高度 setMeasuredDimension；这里校正成父给定的宽度
        setMeasuredDimension(full, measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place(false, 0, 0, r - l - paddingRight)
    }
}
