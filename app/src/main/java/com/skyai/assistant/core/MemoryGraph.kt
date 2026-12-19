package com.skyai.assistant.core

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v8.19g296cg110（用户 2026-11-30）：**记忆星图数据层**。
 *
 * 参考实现（开源调研）：
 *  · 忆核大脑 memory-brain：本地证据 + 后台派生摘要 + 3D 面板
 *  · 记忆星脑 Memory Nebula v2：节点=细小柔和圆点、连线=纤细神经丝、遗忘 >70% 缓慢变暗
 *  · dsh-assoc-mem：赫布式边强化 + 指数衰减（重要 = 活得久，不是权重高）
 *  · dsh-xiaofeiyu-memory：retention = exp(-Δt/stability)，常用加固、低阈值转休眠
 *
 * 结构：中心（鲸宝）→ 一级节点（每个人）→ 二级节点（该人的 fact/印象，最多 8 条）。
 * 遗忘：retention = 0.9 · exp(-天数 / 稳定度)，稳定度随好感度与记忆条数放大；
 *   retention 直接驱动节点的辉光强度与亮度（星图越暗 = 忘得越多）。
 */
object MemoryGraph {

    /** 节点类型：0=中心鲸宝 1=人物 2=记忆点 */
    const val KIND_CENTER = 0
    const val KIND_PERSON = 1
    const val KIND_MEMORY = 2

    data class Node(
        val id: String,
        val label: String,
        val sub: String,
        val kind: Int,
        val color: Int,
        var x: Float = 0f,
        var y: Float = 0f,
        var z: Float = 0f,
        /** 记忆保留率 0..1（亮度来源） */
        val retention: Float = 1f,
        /** 父节点下标（-1=无） */
        val parent: Int = -1
    )

    data class Edge(val a: Int, val b: Int, val w: Float = 1f)

    /** 每人一个色相（神经元的"不同颜色区分"） */
    private val PALETTE = intArrayOf(
        0xFF4DD0E1.toInt(), 0xFF9C7CFF.toInt(), 0xFFFFB347.toInt(), 0xFF4DFFB8.toInt(),
        0xFFFF6FB5.toInt(), 0xFF7FB2FF.toInt(), 0xFFFFD463.toInt(), 0xFF5EF0D0.toInt(),
        0xFFFF9E80.toInt(), 0xFFB388FF.toInt()
    )

    fun build(): Pair<List<Node>, List<Edge>> {
        val nodes = ArrayList<Node>()
        val edges = ArrayList<Edge>()

        // 中心：鲸宝
        nodes.add(
            Node(
                id = "me",
                label = Config.ownName.ifBlank { "鲸宝" },
                sub = "中心 · 我自己",
                kind = KIND_CENTER,
                color = 0xFF7FE7FF.toInt(),
                x = 0f, y = 0f, z = 0f, retention = 1f
            )
        )

        val persons = PersonaMemory.list()
            .filter { it.name.isNotBlank() }
            .sortedByDescending { it.lastSeen }
        if (persons.isEmpty()) {
            // 空态：给个提示节点，避免界面空荡
            nodes.add(
                Node(
                    id = "hint", label = "还没有记忆", sub = "认识的人多了，这里会长出星图",
                    kind = KIND_MEMORY, color = 0xFF6B7A99.toInt(),
                    x = 0f, y = 0.55f, z = 0f, retention = 0.5f, parent = 0
                )
            )
            edges.add(Edge(0, 1, 0.4f))
            return nodes to edges
        }

        val n = persons.size
        val golden = Math.PI * (3.0 - sqrt(5.0))   // 黄金角 ≈2.39996
        val now = System.currentTimeMillis()

        for ((i, p) in persons.withIndex()) {
            val col = PALETTE[i % PALETTE.size]
            // —— 一级：人物，Fibonacci 球面均匀分布（半径 1）——
            val yy = 1f - (i + 0.5f) / n * 2f
            val rr = sqrt(max(0.0, 1.0 - yy * yy)).toFloat()
            val th = golden * i
            val px = (rr * cos(th)).toFloat() * 1.02f
            val pz = (rr * sin(th)).toFloat() * 1.02f
            // v8.19g296cg118：曾用 y×1.35 填补长屏上下。
            // v8.19g296cg123：1.35 → 1.06。
            // v8.19g296cg125（用户 11-30 再反馈「还是像被拉长」）：横向 0.92 → **1.02**、
            //  纵向 1.06 → **0.94** —— 不是几何变形，是"瘦长"观感：手机长屏里球只占满宽度时，
            //  纵向天然显得长；把球压成**略扁的横向椭圆**，视觉上立刻"圆润"不瘦长。
            val py = yy * 0.94f

            // —— 遗忘曲线：30 天为基准稳定度，好感/记忆多的人活得更久 ——
            val days = max(0.0, (now - p.lastSeen) / 86_400_000.0)
            val stability = 30.0 * (1.0 + p.affinity / 100.0 + p.facts.size * 0.12)
            val retention = (0.9 * exp(-days / stability)).coerceIn(0.06, 1.0).toFloat()
            val tagN = p.profile.values.sumOf { it.size }

            val pIdx = nodes.size
            nodes.add(
                Node(
                    id = "p_" + p.id,
                    label = p.name,
                    sub = (if (tagN > 0) "$tagN 条档案 · " else "") + "好感 ${p.affinity}",
                    kind = KIND_PERSON, color = col,
                    x = px, y = py, z = pz, retention = retention
                )
            )
            edges.add(Edge(0, pIdx, 0.95f))

            // —— 二级：该人的记忆点 ——
            // v8.19g296cg112：facts 曾恒空导致「0 条记忆」，改用 chatLog 兜底。
            // v8.19g296cg138/139：**档案条目优先**——每条档案一个记忆点
            //  （性格、爱好、爱吃的…），没有档案的人才用最近聊天兜底。
            //  颜色（用户 11-30 明确）：**同一个人的分节点都是这一个颜色，只有不同的人之间才不同色**
            //  —— 上一版按分类上色理解错了，这里统一用该人的颜色 col。
            val mems = ArrayList<Triple<String, String, Int>>()      // (label, sub, color)
            if (tagN > 0) {
                p.profile.forEach { (c, items) ->
                    items.takeLast(3).forEach { mems.add(Triple(it.take(14), "$c：$it", col)) }
                }
                while (mems.size > 8) mems.removeAt(mems.size - 1)     // 每人最多 8 个记忆点
            } else {
                p.chatLog.takeLast(5).forEach { raw ->
                    val body = raw.substringAfter("：", raw).trim()
                    mems.add(Triple((if (body.isEmpty()) raw else body).take(14), raw, col))
                }
            }
            for ((j, m) in mems.withIndex()) {
                val a = (golden * (j + 1) + th).toFloat()
                val r2 = 0.30f + 0.03f * (j % 3)
                val fi = nodes.size
                nodes.add(
                    Node(
                        id = "f_${p.id}_$j",
                        label = m.first,
                        sub = m.second,
                        kind = KIND_MEMORY, color = m.third,
                        x = px + r2 * cos(a),
                        y = py + r2 * sin(a) * 0.72f,
                        z = pz + r2 * sin(a * 0.83f),
                        retention = retention,
                        parent = pIdx
                    )
                )
                edges.add(Edge(pIdx, fi, 0.5f))
            }
        }
        return nodes to edges
    }
}
