package com.skyai.assistant.brain

import com.skyai.assistant.core.LocalJudge
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.PersonaMemory
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.max

/**
 * v8.19g296cg145（用户 11-30）：**记忆读取 · 本地向量检索**。
 *
 * 用户原话：「不要用本地规则，本地规则永远会漏，我要的是更加智能的，如 bge 这种；
 *           注意不要查串，如小鱼说的，不要去皮蛋的档案里面找」。
 *
 * **怎么做**：
 *  - 用项目里**已有的 BGE 编码器**（[LocalJudge]，与分人识别共用同一个模型 / session，不另加载）；
 *  - 对方这句话 → 向量；**只在说话人本人的档案条目里**找最相关的几条 → 塞进回复提示词；
 *  - "你喜欢**吃什么**" ↔ "麻辣兔头" 没有任何字重叠，靠向量语义对上（PC 实测 0.825，第二名 0.687）。
 *
 * **打分**（每个档案条目）：
 *  - 条目分：句子向量 · 把条目写成完整描述句（"他喜欢吃的东西：麻辣兔头"）的向量；
 *  - 锚点分：句子向量 · 该分类"典型问法"句子的向量最大值（7 类各 5~6 句）——
 *    这不是关键词匹配：「你记得我爱吃**啥**吗」锚点里没有"啥"，照样靠向量对上；
 *  - 得分 = max(条目分, 锚点分 × 0.95)。
 *
 * **判定**：top1 ≥ 0.58 且领先第二名 ≥ 0.06 才塞（PC 评测：命中项最低 0.633、负例最高 0.540）；
 *  与 top1 相近的条目（如同为"爱吃的"好几样）一起带上。
 *
 * **300ms + 塞下一条（用户 22:19 明确要求保留，不是冗余）**：
 *  向量计算正常几十毫秒，但**首次遇到某个长度**时 ORT 要做形状特化、引擎同时在跑视觉推理抢 CPU，
 *  都可能超过 300ms。所以照旧：
 *   · 最多等 300ms，算完 → 这条回复就带上；
 *   · 超时 → **这条不塞**，任务在后台继续跑，算完存起来**塞进下一条回复，只塞一次**（2 分钟过期）；
 *   · 同一个人同一时刻只跑一个检索任务，刷屏不叠加。
 *
 * **按人隔离**：[index] 以 personId 为 key，只装这个人自己的条目；检索时候选池 = 该人的档案，
 * 别人的条目**根本不在候选里**，不可能串。
 */
object MemoryRetriever {

    private const val TAU = 0.58f          // 相关阈值
    private const val MARGIN = 0.06f       // 必须领先第二名这么多（防"半斤八两"乱塞）
    private const val ALPHA = 0.95f        // 锚点分权重
    private const val NEAR = 0.05f         // 与 top1 相近的条目一起带上
    private const val MAX_ITEMS = 6        // 一条回复最多带几条
    private const val SYNC_BUILD_MAX = 8   // 条目不超过这么多时当场建索引；更多就后台建、下一条用
    /** 最长同步等待（用户：判断最长 300ms） */
    private const val WAIT_MS = 300L
    /** 后台算完但还没用上的结果，最多留 2 分钟；过期丢弃，避免把很久以前的话题塞进现在的对话 */
    private const val PENDING_TTL_MS = 120_000L

    /** 分类 → 典型问法（语义锚点，用向量比，不是关键词） */
    private val ANCHORS: Map<String, List<String>> = mapOf(
        "爱吃的" to listOf("你喜欢吃什么", "你有喜欢吃的东西吗", "你记得我爱吃什么吗", "你的口味是什么样的", "我最爱吃的是什么"),
        "爱好" to listOf("你平时喜欢做什么", "你有什么爱好", "你喜欢玩什么", "闲下来会干什么", "你的兴趣是什么", "平时都喜欢干嘛"),
        "性格" to listOf("你是个怎样的人", "你性格怎么样", "你脾气好不好", "你是什么样的人", "你个性如何"),
        "不喜欢" to listOf("你不喜欢什么", "你讨厌什么东西", "你最怕什么", "你有什么雷点", "你不喜欢别人怎么做"),
        "口癖" to listOf("你平时说话有什么口头禅", "你说话习惯是什么", "你的口头语是什么"),
        "身份" to listOf("你几岁了", "你多大", "你是学生吗", "你是哪里人", "你做什么工作", "你的年龄"),
        "我们的约定" to listOf("我们说好了什么", "你记得我们的约定吗", "上次答应我的事还记得吗", "我们之前说过的"),
        // v8.19g296cg152：新增第 8 类「生日」——问法锚点（向量比对，不靠关键词）
        "生日" to listOf("你生日是哪天", "你什么时候生日", "你生日是几号", "你哪天的生日", "你多会儿过生日", "生日快乐")
    )

    private class Doc(val cat: String, val item: String, val vec: FloatArray)
    private class Scored(val s: Float, val si: Float, val sa: Float, val d: Doc)

    /** 每个人的档案向量：personId → (档案版本号, 条目向量)。**只装本人条目** */
    private val index = HashMap<String, Pair<Int, List<Doc>>>()
    private val building = HashSet<String>()
    @Volatile private var anchors: Map<String, List<FloatArray>>? = null
    /** v8.19g296cg146：预热**幂等**（App 启动 / 引擎启动 / 服务启动会各调一次，别重复算） */
    @Volatile private var warming = false
    @Volatile private var warmed = false

    /** 检索任务单线程（一次只算一个人；超时后同一个任务继续在后台跑完） */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MemoryRecall").apply { isDaemon = true }
    }
    private val inFlight = HashSet<String>()                 // 正在算的人
    private class Pending(val text: String, val expireAt: Long)
    private val pending = HashMap<String, Pending>()          // 算完但还没被用上的结果

    class Result(val text: String?, val why: String)

    // ---------------------------------------------------------------- 预热

    /**
     * 引擎/App 启动后后台调用：等 BGE 就绪 → 算锚点向量 → 给所有有档案的人建索引 → 自检。
     * 不阻塞任何东西；没预热完之前 [retrieve] 遇到没索引的人会按需建。
     */
    fun warmupAsync() {
        if (warmed || warming) return
        warming = true
        Thread({
            try {
                var waited = 0
                while (!LocalJudge.isReady() && waited < 30_000) {      // 最多等 30 秒
                    Thread.sleep(500); waited += 500
                }
                if (!LocalJudge.isReady()) {
                    Logx.i("记忆读取：BGE 未就绪，跳过预热")
                    warming = false
                    return@Thread
                }
                val t0 = System.currentTimeMillis()
                anchors = ANCHORS.mapValues { (_, L) -> L.mapNotNull { LocalJudge.embedText(it) } }
                val persons = PersonaMemory.list().filter { it.profile.isNotEmpty() }
                var docs = 0
                persons.forEach { p -> docs += (docsFor(p, allowSync = true)?.size ?: 0) }
                selfCheck()
                warmed = true
                Logx.i("记忆读取就绪：锚点 ${ANCHORS.values.sumOf { it.size }} 句｜${persons.size} 人 $docs 条档案已建索引｜${System.currentTimeMillis() - t0}ms")
            } catch (t: Throwable) {
                Logx.err("记忆读取预热失败：${t.message}")
            } finally {
                warming = false
            }
        }, "MemoryRecallWarmup").apply { isDaemon = true }.start()
    }

    /** 档案更新后调用（AI 总结写回 / 手动增删） */
    fun invalidate(pid: String) {
        synchronized(index) { index.remove(pid) }
    }

    // ---------------------------------------------------------------- 检索

    /**
     * 这条回复该带的记忆文字。**只在说话人本人的档案里找**。最多阻塞 [WAIT_MS]。
     * @param said 对方刚说的话（调用方已保证是对方说的、且已识别出是谁）
     */
    fun retrieve(p: PersonaMemory.Person, said: String): Result {
        val pend = consumePending(p.id)                       // 上一条算完、留到现在的结果（只塞一次）
        if (said.isBlank()) return Result(pend, "空消息")
        if (p.profile.isEmpty()) return Result(pend, "无档案")

        val task = submit(p.id, p.name, said) ?: return Result(pend, "上一次还在算")
        return try {
            val r = task.get(WAIT_MS, TimeUnit.MILLISECONDS)
            // 抢占结果：若恰好在超时一瞬间被 done() 抢先留给下一条了，本条就不带（仍只塞一次）
            if (!task.claim()) return Result(pend, "刚好算完，留给下一条")
            if (r == null) return Result(pend, "异常")
            Result(join(pend, r.first), r.second)
        } catch (e: TimeoutException) {
            Logx.i(" 记忆读取「${p.name}」：${WAIT_MS}ms 内没算完，转后台，结果塞下一条")
            Result(pend, "超时转后台")
        } catch (e: Exception) {
            Logx.err("记忆读取异常：${e.message}")
            Result(pend, "异常")
        }
    }

    /** 提交检索任务；这个人已有任务在跑则返回 null（刷屏不叠加） */
    private fun submit(pid: String, name: String, said: String): RecallTask? {
        synchronized(inFlight) {
            if (pid in inFlight) return null
            inFlight.add(pid)
        }
        val task = RecallTask(pid, name, said)
        io.execute(task)
        return task
    }

    /**
     * 后台检索任务。
     *
     * **谁用结果——原子抢占 [claimed]**（保证"只塞一次"）：
     *  · 调用方 300ms 内 get 到 → [claim] 成功 → 本条回复带上；
     *  · 调用方超时没等到 → done() 里抢占成功 → 存 pending 给下一条；
     *  · 两边同时到 → 只有一边能抢到，另一边什么都不做。
     */
    private class RecallTask(val pid: String, val name: String, val said: String) :
        FutureTask<Pair<String?, String>?>({ calc(pid, said) }) {

        private val claimed = java.util.concurrent.atomic.AtomicBoolean(false)

        /** @return true = 调用方拿到了结果的使用权 */
        fun claim(): Boolean = claimed.compareAndSet(false, true)

        override fun done() {
            synchronized(inFlight) { inFlight.remove(pid) }
            val r = try { get() } catch (e: Exception) { null } ?: return
            val text = r.first ?: return
            if (!claimed.compareAndSet(false, true)) return      // 调用方已经拿走
            // 调用方超时了 → 结果留给下一条
            setPending(pid, text)
            Logx.i(" 记忆读取「$name」：后台算完（${r.second}），将塞进下一条回复")
        }
    }

    /** 真正的检索计算——在后台线程跑；索引没建好就**当场建**（这里不在回复线程上，可以慢） */
    private fun calc(pid: String, said: String): Pair<String?, String> {
        val p = PersonaMemory.get(pid) ?: return null to "人已删除"
        val an = anchors ?: return null to "锚点未就绪"
        val docs = docsFor(p, allowSync = true) ?: return null to "无索引"
        val qv = LocalJudge.embedText(said) ?: return null to "向量失败"

        val scored = ArrayList<Scored>(docs.size)
        for (d in docs) {
            val si = cos(qv, d.vec)
            val sa = an[d.cat]?.maxOf { cos(qv, it) } ?: -1f
            scored.add(Scored(max(si, sa * ALPHA), si, sa, d))
        }
        scored.sortByDescending { it.s }
        val top = scored[0]
        val second = scored.getOrNull(1)?.s ?: 0f
        if (top.s < TAU) {
            Logx.i(" 记忆读取「${p.name}」：不相关（最高 ${fmt(top.s)} ${top.d.cat}:${top.d.item}）→ 不塞")
            return null to "不相关"
        }
        if (top.s - second < MARGIN) {
            Logx.i(" 记忆读取「${p.name}」：区分度不够（${fmt(top.s)} vs ${fmt(second)}）→ 不塞")
            return null to "区分度不够"
        }
        val near = scored.takeWhile { it.s >= top.s - NEAR }.map { it.d }.take(MAX_ITEMS)
        val via = if (top.sa * ALPHA > top.si) "锚点" else "条目"
        Logx.i(" 记忆读取「${p.name}」：命中 ${near.size} 条（$via ${fmt(top.s)}，领先 ${fmt(top.s - second)}）→ " +
            near.joinToString("/") { it.item })
        return buildHint(near) to "命中 ${near.size} 条"
    }

    // ---------------------------------------------------------------- 索引（按人）

    /**
     * 取这个人的档案向量（缓存命中直接用）。档案内容变了（版本号变）就重建。
     * [allowSync]=false（回复线程）且条目多时转后台建、本次返回 null——避免在回复路径上等太久。
     */
    private fun docsFor(p: PersonaMemory.Person, allowSync: Boolean): List<Doc>? {
        if (p.profile.isEmpty()) return null
        val ver = p.profile.hashCode()            // LinkedHashMap 的 hashCode 随内容变化
        synchronized(index) { index[p.id]?.let { if (it.first == ver) return it.second } }

        val n = p.profile.values.sumOf { it.size }
        if (!allowSync && n > SYNC_BUILD_MAX) {
            synchronized(building) {
                if (p.id in building) return null
                building.add(p.id)
            }
            val pid = p.id
            Thread({
                try {
                    PersonaMemory.get(pid)?.let { docsFor(it, allowSync = true) }
                } finally {
                    synchronized(building) { building.remove(pid) }
                }
            }, "MemoryRecallBuild").apply { isDaemon = true }.start()
            return null
        }

        val docs = ArrayList<Doc>(n)
        for ((c, items) in p.profile) {
            items.forEach { it ->
                LocalJudge.embedText(desc(c, it))?.let { v -> docs.add(Doc(c, it, v)) }
            }
        }
        synchronized(index) { index[p.id] = ver to docs }
        return docs
    }

    /** 设备端自检：对齐 PC 评测值（分词 / 推理是否一致一目了然） */
    private fun selfCheck() {
        try {
            val q = LocalJudge.embedText("你知道我喜欢吃什么吗") ?: return
            val d = LocalJudge.embedText("他喜欢吃的东西：麻辣兔头") ?: return
            val a = ANCHORS["爱吃的"]!!.maxOf { cos(q, LocalJudge.embedText(it)!!) }
            Logx.i("记忆读取自检：你知道我喜欢吃什么吗 ↔ 麻辣兔头 条目分 ${fmt(cos(q, d))}（PC 0.513）｜锚点分 ${fmt(a)}（PC 0.861）")
        } catch (_: Throwable) {}
    }

    // ---------------------------------------------------------------- pending（只塞一次）

    private fun setPending(pid: String, text: String) {
        synchronized(pending) { pending[pid] = Pending(text, System.currentTimeMillis() + PENDING_TTL_MS) }
    }

    private fun consumePending(pid: String): String? {
        synchronized(pending) {
            val pd = pending.remove(pid) ?: return null
            return if (System.currentTimeMillis() > pd.expireAt) null else pd.text
        }
    }

    // ---------------------------------------------------------------- 文案

    /** 条目 → 完整描述句（检索用的"文档"侧） */
    private fun desc(cat: String, item: String): String = when (cat) {
        "爱吃的" -> "他喜欢吃的东西：$item"
        "爱好" -> "他的爱好是$item"
        "性格" -> "他的性格$item"
        "不喜欢" -> "他不喜欢$item"
        "口癖" -> "他的口头禅是$item"
        "身份" -> "他的身份信息：$item"
        "我们的约定" -> "你们约好了$item"
        "生日" -> "他的生日：$item"
        else -> "$cat：$item"
    }

    /** 一条 (分类, 条目) → 塞进提示词的自然一句话 */
    private fun phrase(cat: String, item: String): String = when (cat) {
        "爱吃的" -> if (item.startsWith("喜欢") || item.startsWith("爱吃")) "TA$item" else "TA喜欢吃$item"
        "爱好" -> if (item.startsWith("喜欢") || item.startsWith("爱")) "TA$item" else "TA喜欢$item"
        "性格" -> "TA性格$item"
        "不喜欢" -> if (item.startsWith("不") || item.startsWith("讨厌")) "TA$item" else "TA不喜欢$item"
        "口癖" -> "TA的口头禅是「$item」"
        "身份" -> "TA是$item"
        "我们的约定" -> "你们约好$item"
        "生日" -> "TA的生日是$item"
        else -> "TA的$cat：$item"
    }

    private fun buildHint(docs: List<Doc>): String =
        "；你记得关于TA的这些事（自然地带进回复，像你本来就知道，别提「档案」「记录」这类词）：" +
            docs.joinToString("；") { phrase(it.cat, it.item) }

    private fun join(a: String?, b: String?): String? = when {
        a == null -> b
        b == null -> a
        else -> a + b
    }

    private fun cos(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private fun fmt(f: Float) = String.format(java.util.Locale.US, "%.3f", f)
}
