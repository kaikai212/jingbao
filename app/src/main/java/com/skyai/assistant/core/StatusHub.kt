package com.skyai.assistant.core

/**
 * 全局状态总线：让悬浮窗（游戏内）里的状态变化实时同步回主界面。
 *
 * 典型场景：用户在游戏里的悬浮球完成「手动校准」并保存后，
 * 主界面主页的"运行状态 ③ 手动校准完成"要立刻变成"完成"，
 * 无需等用户切回 App 触发 onResume。
 */
object StatusHub {

    @Volatile
    var onUpdate: (() -> Unit)? = null

    /** 通知订阅者刷新（可能来自后台线程，交给调用方切主线程） */
    fun notifyUpdate() {
        try { onUpdate?.invoke() } catch (_: Exception) {}
    }
}
