package com.skyai.assistant.core

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * v8.19g296ced：**各层耗时统计**（用户 2026-11-12 23:26 要求"能检测每层花多少秒"）。
 *
 * 只记内存，不落盘（重启清零）；每层保留最近 10 次，给出「最近一次 / 均值 / 次数」。
 * 用途：个性聊天页实时显示分人层花了多久，判断要不要调参数。
 */
object LayerStats {

    private class Stat {
        var last: Long = -1
        val recent = ArrayDeque<Long>()
    }

    private val map = ConcurrentHashMap<String, Stat>()

    fun record(layer: String, ms: Long) {
        val s = map.getOrPut(layer) { Stat() }
        synchronized(s) {
            s.last = ms
            s.recent.addLast(ms)
            while (s.recent.size > 10) s.recent.removeFirst()
        }
    }

    /** "420ms｜均值 380ms｜10 次" */
    fun line(layer: String): String {
        val s = map[layer] ?: return "—"
        synchronized(s) {
            if (s.last < 0) return "—"
            val avg = if (s.recent.isEmpty()) 0 else s.recent.sum() / s.recent.size
            return "${s.last}ms｜均值 ${avg}ms｜${s.recent.size} 次"
        }
    }

    /** 供日志一行汇总 */
    fun summary(): String = "分人 ${line("分人")}"
}
