package com.skyai.assistant.brain

import android.os.Handler
import android.os.Looper
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.PersonaMemory
import com.skyai.assistant.net.DeepSeekClient
import java.util.concurrent.Executors

/**
 * v8.19g296cg139（用户 11-30）：**人像聊天记录定时总结**。
 *
 * 用户定的规则：
 *  - **每小时总结一次**；每次启动 App 都要算一下"距上次记录是否满一小时"；
 *  - 先看这个人**有没有新的聊天记录**，没有就不去麻烦 AI；
 *  - 用当前联通的模型（DeepSeek / 智谱 / 自定义）总结，填进档案分类里；
 *  - 每次总结算一次好感度涨幅（默认 80 起）；
 *  - 信息是累积的：整理出"喜欢苹果"，几个月后整理出"喜欢橘子"，两个都要留；
 *  - 总结时界面显示「总结中 + 转圈」；
 *  - **不能影响回复**。
 *
 * 实现：
 *  - 独立单线程（daemon）串行跑，一次只总结一个人，人与人之间歇 1.5s 防限流；
 *  - 模型请求是一次性调用（[DeepSeekClient.summarizePerson]），不读写对话历史；
 *  - 筛选逻辑在 [PersonaMemory.dueForSummary]：`now - lastSumAt ≥ 1h && 新消息 ≥ 2 条`，
 *    所以任何时刻 kick() 都安全——没到期的人不会被打扰；
 *  - 失败也记时间（一小时后再试），已处理条数不动 → 这批消息下次还会被总结；
 *  - 首次启动（lastSumAt = 0）会把**低版本已有的聊天记录**一次性整理进档案。
 */
object ChatSummarizer {

    private const val INTERVAL_MS = 3600_000L      // 定时/启动触发：每小时一次
    /**
     * v8.19g296cg143（用户 11-30）：**每次点开人像记忆也总结一次**，但这条路径有 **3 分钟冷切**——
     * 上次总结（不论是定时还是点开触发的）距今不满 3 分钟就不再总结。
     */
    const val OPEN_CD_MS = 180_000L
    private const val MIN_NEW = 1                  // 只要**有新消息**就值得总结；没更新的人在筛选阶段就被跳过
    private const val MAX_LINES = 200              // 一次最多喂 200 条（控制 token）
    private const val LINE_CHARS = 200             // 单条聊天截断
    private const val MAX_ITEM_LEN = 20            // 单条档案最长
    private const val GAP_MS = 1500L               // 两个人之间的间隔

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ChatSummarizer").apply { isDaemon = true }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { tick() }
    }
    @Volatile private var started = false
    @Volatile private var running = false

    /** 启动时调一次：**立刻检查** + 之后每小时检查（幂等，多处调用无副作用） */
    fun start() {
        if (started) return
        started = true
        handler.post(ticker)
    }
    /** v8.19g296cg172：档案 dump 只做一次（首次 kick 时人像一定已加载） */
    private var dumpedProfiles = false

    private fun dumpProfilesOnce() {
        if (dumpedProfiles) return
        dumpedProfiles = true
        try {
            for (p in PersonaMemory.list()) {
                val prof = p.profile.entries.filter { it.value.isNotEmpty() }
                    .joinToString("｜") { (c, l) -> c + "=" + l.joinToString("/") }
                Logx.i("人像档案：${p.name}｜$prof｜${p.msgs.size} 条聊天")
            }
        } catch (_: Throwable) {}
    }

    private fun tick() {
        kick()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, INTERVAL_MS)
    }

    /** 立刻检查一次有没有到期的人（可指定最小间隔：定时 1 小时 / 点开人像页 3 分钟） */
    fun kick(minIntervalMs: Long = INTERVAL_MS) {
        dumpProfilesOnce()
        if (running) return
        running = true
        io.execute {
            try {
                runDue(minIntervalMs)
            } catch (e: Exception) {
                Logx.err("人像总结异常：${e.message}")
            } finally {
                running = false
            }
        }
    }

    private fun runDue(minIntervalMs: Long) {
        val now = System.currentTimeMillis()
        val all = PersonaMemory.list()
        // v8.19g296cg143：先按"有没有完全没更新的聊天记录"筛一遍——
        //  没有新消息的人**根本不进模型**（用户明确要求），只在日志里体现跳过了多少人。
        val withNew = all.count { it.msgs.size > it.sumCount }
        val due = PersonaMemory.dueForSummary(now, minIntervalMs, MIN_NEW)
        if (due.isEmpty()) {
            if (withNew > 0) {
                Logx.i("人像总结：跳过（$withNew 人有新消息，但距上次总结不足 ${minIntervalMs / 60000} 分钟）")
            }
            return
        }
        Logx.i("人像总结：${due.size} 人有新聊天待整理（另有 ${withNew - due.size} 人未到冷却时间）")
        for ((k, snap) in due.withIndex()) {
            // 重新取一次：排队期间这个人可能被删除 / 合并
            val p = PersonaMemory.get(snap.id) ?: continue
            summarizeOne(p)
            if (k < due.size - 1) {
                try {
                    Thread.sleep(GAP_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun summarizeOne(p: PersonaMemory.Person) {
        val fresh = PersonaMemory.newMsgsSince(p)
        if (fresh.isEmpty()) return
        val pid = p.id
        val upto = p.sumCount + fresh.size          // 本次覆盖到第几条
        val pname = p.name                          // 期间可能被改名，用快照
        val existing = p.profile.entries.map { (c, l) -> "$c：" + l.joinToString("、") }
        // v8.19g296cg173（用户 12-01 15:56「DeepSeek 问生日还是答 12月3」）：
        //  **只拿对方说的话当证据**。旧写法把"我："（鲸宝的回复）也喂进去，鲸宝答错的那句
        //  「12月3号」就被总结成「生日是12月3号」→ 档案自相矛盾
        //  （实弹：生日=生日是11月10号/生日不是11月10号/生日是12月3号）。
        val lines = fresh.filter { !it.self }.takeLast(MAX_LINES).map { m ->
            "$pname：" + m.text.take(LINE_CHARS)
        }
        if (lines.isEmpty()) return
        val own = Config.ownName.ifBlank { "鲸宝" }

        PersonaMemory.setSummarizing(pid, true)
        try {
            val res = DeepSeekClient.summarizePerson(pname, own, existing, lines)
            if (res == null) {
                // 失败：记一下时间（一小时后再试）；已处理条数不动，这批消息下次还会被总结
                PersonaMemory.markSummaryAttempt(pid, System.currentTimeMillis())
                return
            }
            // 只认白名单里的分类；过滤空串 / 超长（模型偶发把解释写进来）
            val tags = LinkedHashMap<String, List<String>>()
            for (ct in PersonaMemory.CATEGORIES) {
                val arr = res.optJSONArray(ct.name) ?: continue
                val items = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty() && s.length <= MAX_ITEM_LEN) items.add(s)
                }
                if (items.isNotEmpty()) tags[ct.name] = items
            }
            val delta = res.optInt("好感", 0).coerceIn(-10, 10)
            val added = PersonaMemory.applySummary(pid, tags, delta, upto, System.currentTimeMillis())
            // 档案变了 → 这个人的检索索引作废（下次检索按新档案重建）
            if (added > 0) MemoryRetriever.invalidate(pid)
            Logx.ok("人像总结「$pname」：${fresh.size} 条聊天 → 新增 $added 条档案，好感 ${if (delta >= 0) "+" else ""}$delta")
        } finally {
            PersonaMemory.setSummarizing(pid, false)
        }
    }
}
