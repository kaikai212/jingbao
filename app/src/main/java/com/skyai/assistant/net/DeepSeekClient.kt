package com.skyai.assistant.net

import com.skyai.assistant.core.Config
import com.skyai.assistant.core.LlmVendor
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Mood
import com.skyai.assistant.core.Vital
import com.skyai.assistant.core.SkyKnowledge
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * DeepSeek 对话客户端（/chat/completions，OpenAI 兼容协议）。
 * 内部维护一个短对话历史，保证多轮聊天的连贯性。
 */
object DeepSeekClient {

    private const val HISTORY_MAX = 200         // v8.18g47：取消冷热分层，保留最近 100 轮（完整双向上下文）
    private val history = ArrayList<Pair<String, String>>() // role to content
    private val historyTs = ArrayList<Long>()   // v8.17z：与 history 一一对应的时间戳
    private var historyLoaded = false

    /** v8.19g218：对方档案摘要 —— 人像记忆回喂（AutoEngine 在归属成功时写入，陌生人清空）。
     *  根因："缺自我逻辑"= 人像记忆只记录从不回喂，模型只知道最近几轮、不知道在跟谁聊/聊过什么。 */
    @Volatile
    var peerDigest: String = ""

    // ===== v8.19g218：对话摘要（长期记忆）=====
    /** 当前摘要（注入 system prompt 的【此前对话｜摘要】段；空=还没有） */
    @Volatile
    var chatDigest: String = ""
    @Volatile private var lastDigestCount = 0      // 上次总结时的 history 大小
    @Volatile private var digestRunning = false

    /** v8.19g218：增量滚动总结 —— history 每 +12 条（约 6 轮）触发一次后台 deepseek-flash 摘要（g220：20→12，噪声密度考虑）。
     *  设计（用户 2026-10-05 定）：
     * · 谁写：flash 后台线程异步写，**绝不占回复路径**（延迟 0）
     * · 不污染三道保险：①只进 sys 独立段【此前对话｜摘要】不混对话流水 ②提示词只许记事实、
     *    乱码碎片明确忽略 ③质量门（<20 字不采纳，沿用旧摘要）
     * · 内容：滚动更新"当前在聊什么"，保证逻辑主线正确 */
    fun maybeSummarizeAsync() {
        val total: Int
        val fresh: List<String>
        val oldDigest: String
        synchronized(history) {
            total = history.size
            if (total - lastDigestCount < 12 || digestRunning) return   // v8.19g220：20 → 12（约 6 轮；噪声密度考虑，摘要更频繁更短）
            if (total - lastDigestCount > 200) lastDigestCount = total - 200   // 防落后过多
            fresh = (maxOf(lastDigestCount, 0) until total).map { i ->
                "${history[i].first}：${history[i].second.take(80)}"
            }
            oldDigest = chatDigest
            lastDigestCount = total
            digestRunning = true
        }
        Thread {
            try {
                val url = llmBase().trimEnd('/') + "/chat/completions"
                val model = llmModel(false)   // 非思考档，快
                val body = org.json.JSONObject()
                    .put("model", model)
                    .put("messages", org.json.JSONArray()
                        .put(org.json.JSONObject().put("role", "system").put("content",
                            "你是对话记录员。根据已有摘要和新增对话，输出更新后的一段摘要（不超过120字），" +
                                "记录：当前在聊什么话题、双方各自的关键信息/观点/约定过的事。" +
                                "重要：已有摘要里长期有效的要求和约定（如语气要求、称呼、承诺过的事）必须继续保留，" +
                                "除非对方明确收回或更改。" +
                                "只记录事实，不要编造；新增对话里明显的乱码或碎片直接忽略。只输出摘要正文，不要解释。"))
                        .put(org.json.JSONObject().put("role", "user").put("content",
                            "【已有摘要】${if (oldDigest.isBlank()) "（无）" else oldDigest}\n" +
                                "【新增对话】\n${fresh.joinToString("\n")}")))
                    .put("max_tokens", 300)
                    .put("stream", false)
                // v8.19g219：供应商兼容 —— 与传话层（ChatJudge）同款处理：
                // ① seed 只对已知支持的服务商注入（第三方中转多一个未知参数就 400）
                // ② 按厂商能力表关思考（弱模型/自定义端点不认思考参数）
                val base0 = llmBase()
                if (listOf("deepseek", "openai", "dashscope", "bigmodel", "volces", "moonshot", "siliconflow")
                        .any { base0.contains(it) }) {
                    body.put("seed", 42)
                }
                when (Config.thinkingMode(base0, model)) {
                    Config.ThinkingMode.THINKING_OBJ ->
                        body.put("thinking", org.json.JSONObject().put("type", "disabled"))
                    Config.ThinkingMode.ENABLE_THINKING ->
                        body.put("enable_thinking", false)
                    Config.ThinkingMode.REASONING_EFFORT ->
                        body.put("reasoning_effort", "low")   // v8.19g277：K3 系摘要任务降档加速
                    Config.ThinkingMode.NONE -> {}
                }
                applyOpenAIReasoningCompat(body, base0, model)   // v8.19g278：GPT-5.6 系参数兼容
                val resp = Http.postJson(url, body.toString(), llmKey(), readTimeout = 15000)
                val out = org.json.JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").optString("content").trim()
                if (out.length >= 20) {          // 质量门：太短=失败，沿用旧摘要
                    chatDigest = out
                    Logx.i(" 对话摘要更新：${out.take(50)}")
                } else {
                    Logx.i("对话摘要过短，沿用旧摘要")
                }
            } catch (e: Throwable) {
                Logx.i("对话摘要生成失败（沿用旧摘要）：${e.message?.take(60)}")
            } finally {
                digestRunning = false
            }
        }.start()
    }

    /** 从磁盘加载持久化的对话历史（进程重启后恢复记忆） */
    fun loadHistory() {
        if (historyLoaded) return
        historyLoaded = true
        synchronized(history) {
            history.clear()
            historyTs.clear()
            val saved = Config.dsHistory
            val now = System.currentTimeMillis()
            // v8.19g296cg59：**成对清理**——UI 噪声的 user 行连同它引出的一条 assistant 回复一起丢，
            //  否则历史里会剩下两条孤立的 assistant（"刚过十一点，怎么啦"「不急，再待会儿」）。
            var skipNextAssistant = false
            for ((role, content, ts) in saved) {
                if (role == "user" && isUiNoiseForHistory(content)) {
                    skipNextAssistant = true
                    continue
                }
                if (role == "assistant" && skipNextAssistant) {
                    skipNextAssistant = false
                    continue
                }
                skipNextAssistant = false
                history.add(role to content)
                // v8.18g70：带真实时间戳恢复——历史时间标注（≥30 分钟插分隔）才能正确触发；
                // 旧格式记录（无 ts，升级前存的）按"6 小时前"计（它们确实是重启前的旧对话），
                // 优于旧的"全部按刚刚计"（会把半天前的旧事当刚刚发生）
                historyTs.add(if (ts > 0L) ts else now - 6 * 3600_000L)
            }
        }
    }

    fun resetHistory() {
        synchronized(history) { history.clear(); historyTs.clear() }
        Config.dsHistory = emptyList()
    }

    private fun persistHistory() {
        try {
            Config.dsHistory = synchronized(history) {
                history.mapIndexed { i, p -> Triple(p.first, p.second, historyTs.getOrElse(i) { 0L }) }
            }
        } catch (_: Exception) {}
    }

    /** v8.18g65：v8.18g65 最近 N 条历史的文本快照（供传话层 ChatJudge 判断上下文，不用于回复） */
    fun recentHistoryTexts(n: Int = 8): List<String> = synchronized(history) {
        history.takeLast(n).map { "${if (it.first == "user") "对方" else "我"}: ${it.second}" }
    }

    /** 入档时剥离的括号注解（全角/半角括号都覆盖）—— v8.19g181 */
    private val NOTE_ANNOTATION_RE = Regex("[（(]严格禁止[^）)]*[）)]")

    /** v8.17z：记一条带时间戳的对话（不管鲸宝有没有回，都记——保证对话流完整不丢句）。
     *
     *  v8.19g181：**入档策略**（用户 2026-09-22：「要学会什么信息该总结、什么信息该舍弃」）——
     *  实测 78 条请求的 history 里：空回复 1 条、同文本 assistant 连发 3 条、带注解 user 消息 8 条，
     *  有效信息密度被稀释过半，是"聊了 20 轮就忘事"的元凶之一：
     *  ① **空内容不入档** —— 空回复对上下文只有害处；
     *  ② **assistant 同文本去重** —— 跟随旁白（"好，跟着呢，这次又是什么呀"）被原样记 3 条；
     *     90 秒内同文本的 assistant 只记第一条；
     *  ③ **user 消息入档前剥离括号注解** —— `你在干嘛呀（严格禁止提到"暮土"…）` 里那段是
     *     发给模型的**当轮行为指令**，不该永久躺在 history 里（v8.18g58 只修了"用原始消息"，
     *     没修"剥注解"，今天实测仍有 8 处漏网）。剥离后为空（用户只发了注解）则存原文兜底。 */
    /**
     * v8.19g296cf0：**把最后一条 assistant 记录换成「实际发出去」的文本**。
     *
     *  reply() 入档的是主模型原文；润色层改完之后真正发出去的是另一句。
     *  不改历史会出现两个后果（00:44 实弹）：
     *   ① 模型下一轮以为自己说的是原文，跟实际聊天记录对不上 → 接话错位；
     *   ② 润色版在历史里根本不存在 → 树读回它时更容易被判成"对方的新消息"。
     */
    fun replaceLastAssistant(actual: String) {
        val s = actual.replace(Regex("\\[SMG\\d+]"), " ").replace(Regex("\\s+"), " ").trim()
        if (s.isEmpty()) return
        try {
            synchronized(history) {
                for (i in history.indices.reversed()) {
                    if (history[i].first == "assistant") {
                        history[i] = "assistant" to s
                        return
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    /**
     * v8.19g296cg170（用户 12-01 15:47「deepseek 问生日，还是答成示例玩家的」）：
     * **归属后补**——这条 user 消息进历史时还不知道是谁说的（没有「X说:」前缀），
     * 后来面板/几何确定了，就把前缀补回去。否则模型永远只看到无名文本，
     * 只能按上一句（示例玩家的 12月3日）去答 DeepSeek 的问题。
     */
    fun retagUserMessage(rawText: String, name: String): Boolean {
        val nm = name.trim()
        if (nm.isEmpty() || nm == "未知" || nm == "玩家" || nm == "在场玩家") return false
        val key = normForDedup(rawText)
        if (key.length < 2) return false
        synchronized(history) {
            for (i in history.indices.reversed()) {
                if (history[i].first != "user") continue
                val c = history[i].second
                if (c.contains("说:") || c.contains("说：")) continue      // 已经有名字
                if (normForDedup(c) != key) continue
                history[i] = "user" to (nm + "说:" + c)
                historyTs[i] = historyTs.getOrElse(i) { System.currentTimeMillis() }
                persistHistory()
                Logx.i(" 历史归属补名：$nm ← 「${c.take(14)}」")
                return true
            }
        }
        return false
    }

    fun noteTurn(role: String, content: String, ts: Long = System.currentTimeMillis()) {
        // v8.19g296cdt：每句对话消耗精力 + 清空无聊（不分谁说的）——
        //  生理层的唯一入口：聊天越久越累、有人说话就不无聊。
        try { Vital.onChat() } catch (_: Throwable) {}
        // v8.19g296bh：**自发言回声防污染**——00:28 实弹：[user]DeepSeek大王，已经成功启动啦！
        //   （启动播报的回声被误记成用户发言）→ 模型以为用户叫"DeepSeek大王" → 回「你这称呼
        //   还挺中二」。user 轮内容若与鲸宝自己发过的文本（selfSent 是全历史）一致 → 改记
        //   assistant（那是鲸宝自己说的）。
        // v8.19g296bs：入档前剥离兜底注解（「（对方可能卡了…）」）——注解是给模型的临时
        // 提示，进了历史就变成"用户说的话"的一部分 → 回复"你那边是不是卡了"（01:49 实弹）
        val content1 = if (role == "user")
            content.replace(Regex("（对方可能[^）]*）"), "").replace(Regex("（对方可能[^）]*$"), "").trim()
        else
            // v8.19g296cea：assistant 内容剥离分段标记（[SMG1]xxx[SMG2]yyy → xxx yyy），
            //  否则历史会长出"[SMG1]"，模型下一轮会学着把标记当正文。
            content.replace(Regex("\\[SMG\\d+]"), " ").replace(Regex("\\s+"), " ").trim()
        if (role == "user") {
            // v8.19g296cdw：**印象卡**——从对方的话里抓「我叫X / 我喜欢讨厌X / 我在X上班」，
            //  规则抽取（不是模型总结），抓不到就不记。
            try { com.skyai.assistant.core.Impression.observe(content1) } catch (_: Throwable) {}
            val n = normForDedup(content1)
            if (n.length >= 4 && Config.selfSent.any { normForDedup(it) == n }) {
                synchronized(history) {
                    history.add("assistant" to content1)
                    historyTs.add(ts)
                    while (history.size > HISTORY_MAX) { history.removeAt(0); historyTs.removeAt(0) }
                }
                return
            }
        }
        val c = content.trim()
        if (c.isEmpty()) return
        val stripped = c.replace(NOTE_ANNOTATION_RE, "").trim()
        val toStore = if (stripped.isNotEmpty()) stripped else c
        synchronized(history) {
            if (role == "assistant" && history.isNotEmpty()) {
                val lastIdx = history.size - 1
                val (lr, lc) = history[lastIdx]
                if (lr == "assistant" && lc == toStore &&
                    ts - historyTs.getOrElse(lastIdx) { 0L } in 0..90_000L) {
                    return                       // ② 90s 内同文本 assistant 旁白：只留第一条
                }
            }
            // v8.19g211：user 消息近窗去重（2026-10-05 真机实证）—— 同一句话以"归属双份"或
            // OCR 变体重复入档（"玩家B说:那正常"+"那正常"、"你知道1+3等于几吗"+"1+3等于几吗"），
            // LLM 把重复当对方强调 → 回复发散、对话显得无逻辑。
            // 判据：120s 内**任意**一条 user（g213 修正：原只看最近一条，中间隔了别的对话就漏——
            // 实弹"早上好呀"无归属+有归属双份相隔 3 条未拦）norm 后互相包含且较短方 ≥3 字。
            if (role == "user" && history.isNotEmpty()) {
                val nn = normForDedup(toStore)
                // v8.19g296cg70（自查）：**1~2 字短句也要去重**。
                //  实弹 12:00：对方只回「是」，这一句被处理了两次（先没认出名字入档一次，
                //  后又带"陌生人说:"入档一次）→ 模型看到 [user]是.. 和 [user]陌生人说:是 两条，
                //  当成对方在强调，于是往"是不是有心事"发散。
                //  长句靠下面的包含判据（≥3 字）；短句只做**完全相等**判断（60s 内、只看最近一条 user），
                //  误杀风险很低（同一个字 60 秒内说两遍本来就少见）。
                if (nn.isNotEmpty()) {
                    for (i in history.indices.reversed()) {
                        if (history[i].first != "user") continue
                        val dt = ts - historyTs.getOrElse(i) { 0L }
                        if (dt < 0 || dt > 60_000L) break
                        val prev = normForDedup(
                            history[i].second.replace(Regex("^[^:：]{1,10}说[:：]"), "")
                        )
                        if (prev == nn) {
                            historyTs[i] = ts
                            Logx.i(" 上下文去重：60s 内同句（含短句）跳过入档：${toStore.take(12)}")
                            return
                        }
                        break      // 只看最近一条 user
                    }
                }
                if (nn.length >= 3) {
                    var dupIdx = -1
                    for (i in history.indices) {
                        if (history[i].first != "user") continue
                        val dt = ts - historyTs.getOrElse(i) { 0L }
                        if (dt < 0 || dt > 120_000L) continue
                        val prev = normForDedup(history[i].second)
                        if (prev.length < 3) continue
                        if ((prev.contains(nn) && nn.length >= 3) || (nn.contains(prev) && prev.length >= 3)) {
                            dupIdx = i; break
                        }
                    }
                    if (dupIdx >= 0) {
                        historyTs[dupIdx] = ts      // 刷新时间戳保活，不重复入档
                        Logx.i(" 上下文去重：120s 内已有同句 user 消息，跳过入档：${toStore.take(20)}")
                        return
                    }
                }
            }
            // v8.19g296cg59（用户 11-21 11:39「还有回复也是」）：**UI 噪声不许进对话历史**。
            //  实弹 11:13:25 的 LLM 请求里赫然是：
            //    [user]上午11:05 | [assistant]刚过十一点，怎么啦 | [user]确定要退出游戏吗？ | [assistant]不急，再待会儿
            //  聊天面板时间戳行 + 退出游戏确认框被当成"对方说的话"入档，之后每一轮都喂给模型
            //  → 语境全程是脏的，回复自然驴唇不对马嘴。写入和加载两处都要拦。
            if (role == "user" && isUiNoiseForHistory(toStore)) {
                Logx.i(" 上下文拒收 UI 噪声：${toStore.take(20)}")
                return
            }
            history.add(role to toStore)
            historyTs.add(ts)
            while (history.size > HISTORY_MAX) { history.removeAt(0); historyTs.removeAt(0) }
        }
        persistHistory()
        maybeSummarizeAsync()   // v8.19g218：每轮入档后检查是否该触发后台总结
    }

    /** v8.19g211：上下文去重用的归一化（去标点/符号/空白、小写） */
    private fun normForDedup(t: String): String =
        t.replace(Regex("[\\s\\p{P}\\p{S}]"), "").lowercase(Locale.ROOT)

    /** v8.19g296cg65：聊天面板时间戳行（「上午11:05」「下午7:34」）——不是人说的话 */
    private val HISTORY_TIME_RE =
        Regex("^(上午|下午|凌晨|晚上|中午|早上)?\\s*\\d{1,2}\\s*[:：]\\s*\\d{2}$")

    /**
     * v8.19g296cg65（用户 12:04「严查对话逻辑，不能牛头不对马嘴」）：
     * **剥掉消息尾部的「 - 名字」**。光遇把说话人写在消息尾部，归属靠它，
     * 但**正文里必须剥掉**。实弹 12:00:24 喂给模型的原文：
     *     [user]陌生人说:是 - 陌生人
     * 模型看到「是 - 陌生人」，理解成一个陌生的短语，接出「那是怎么了」这种莫名句子。
     */
    private val MSG_SUFFIX_RE = Regex("\\s+[-－—]{1,2}\\s*([\\u4e00-\\u9fa5A-Za-z0-9_]{2,8})\\s*$")

    private fun stripNameSuffix(t: String): String {
        val s = t.trim()
        val m = MSG_SUFFIX_RE.find(s) ?: return s
        val body = s.substring(0, m.range.first).trim()
        return if (body.isNotEmpty()) body else s
    }

    /** v8.19g296cg66：从「内容 - 名字」后缀里取说话人（"陌生人"是未点亮占位，不算名字） */
    private fun extractSuffixName(t: String): String? {
        val m = MSG_SUFFIX_RE.find(t.trim()) ?: return null
        val n = m.groupValues.getOrNull(1)?.trim() ?: return null
        if (n.isEmpty() || n == "陌生" || n == "陌生人" || n == "陌生的") return null
        return n
    }

    /**
     * v8.19g296cg59：**不该进对话历史的 UI 噪声**。
     *  ① 聊天面板时间戳行  ② 退出游戏确认框  ③ 弹窗按钮文本
     *  这些一旦入档会永久污染语境（模型会以为对方在问"确定要退出游戏吗"）。
     */
    private fun isUiNoiseForHistory(t: String): Boolean {
        val s = t.trim()
        if (s.isEmpty()) return true
        if (HISTORY_TIME_RE.matches(s)) return true
        if (s.contains("确定要退出") || s.contains("退出游戏") || s.contains("确认退出")) return true
        if (s == "取消" || s == "确认" || s == "确定") return true
        return false
    }

    /** v8.18g47：直接返回全部历史快照（最近 100 轮双向），不再做时间冷热分层。
     *  冷热分层是省 token 时代的产物，会切断长上下文连贯性，已废弃。 */
    private fun fullHistory(): List<Pair<String, String>> = synchronized(history) { history.toList() }

    /** v8.18g63：带时间戳的历史（供时间跨度标注——12 小时前的旧事不该被当"刚刚聊到的话题"） */
    private fun fullHistoryWithTs(): List<Triple<String, String, Long>> = synchronized(history) {
        history.mapIndexed { i, p -> Triple(p.first, p.second, historyTs.getOrElse(i) { 0L }) }
    }

    /** v8.18g63：相对时间描述 */
    private fun relTimeText(ts: Long, now: Long): String {
        val d = now - ts
        return when {
            d < 60 * 60_000L -> "${(d / 60_000L).coerceAtLeast(1)} 分钟前"
            d < 24 * 3600_000L -> "${d / 3600_000L} 小时前"
            else -> "${d / (24 * 3600_000L)} 天前"
        }
    }

    /**
     * @param incoming 游戏里别人说的话（或主动搭话的系统观察）
     * @param sceneHint 视觉模型分析出的完整画面描述（含场景/听到的对话/画面元素）
     * @param personHint 当前聊天对象的人像记忆（名字/好感度/爱好/历史聊天），用于个性化回复
     * @return AI 生成的回复文本（已按配置截断）
     */
    /** v8.18g79：实际生效的供应商——当前选择优先；若当前供应商没填 Key 而另一家填了，
     *  自动用另一家（解决"只填了一家的 Key 却因为供应商没手动切换而无法使用"） */
    internal fun effectiveProvider(): String {
        val curKey = if (Config.llmProvider == "other") Config.oKey else Config.dsKey
        if (curKey.isNotBlank()) return Config.llmProvider
        val otherKey = if (Config.llmProvider == "other") Config.dsKey else Config.oKey
        return if (otherKey.isNotBlank()) (if (Config.llmProvider == "other") "deepseek" else "other")
        else Config.llmProvider
    }

    // v8.18g15：多厂商路由——effectiveProvider()=="other" 时用"其它模型"栏配置（全部 OpenAI 兼容）
    internal fun llmKey() = if (effectiveProvider() == "other") Config.oKey else Config.dsKey
    internal fun llmBase() = if (effectiveProvider() == "other") Config.oBase else Config.dsBase
    internal fun llmModel(thinking: Boolean) = when {
        effectiveProvider() == "other" -> Config.oModel
        thinking -> "deepseek-reasoner"   // 深度思考保持不动（用户要求，走官方兼容路由）
        else -> Config.dsModel
    }

    /**
     * v8.19g278：**OpenAI GPT-5.6 系 reasoning 模型参数兼容**（官方+Azure 文档核对 2026-10-26）。
     * 该系模型对以下参数**硬 400**（不是静默忽略）：temperature / max_tokens / top_p / penalties。
     *  - temperature：移除（reasoning 模型不接受采样参数）
     *  - max_tokens → max_completion_tokens（字段改名，且预算含思考 token）
     *  - seed：一并移除（reasoning 模型无采样稳定性需求）
     * 非 openai 端点、或模型名不以 gpt-5 / gpt-6 / o1 / o3 开头的，一律原样返回。
     */
    internal fun applyOpenAIReasoningCompat(body: org.json.JSONObject, base: String, model: String) {
        if (!base.contains("openai")) return
        val m = model.lowercase()
        // v8.19g285：加 gpt-6 —— GPT-6 系（astra/6.1-sol/luna）同为 reasoning 模型，
        //   与 5.6 同款参数限制（temperature/seed/max_tokens 硬 400），实测前先按同族兼容。
        if (!(m.startsWith("gpt-5") || m.startsWith("gpt-6") || m.startsWith("o1") || m.startsWith("o3"))) return
        body.remove("temperature")
        body.remove("seed")
        val mt = body.optInt("max_tokens", -1)
        if (mt > 0) {
            body.remove("max_tokens")
            body.put("max_completion_tokens", mt)
        }
    }

    /**
     * v8.19g121：人设页「对话设定」旁胶囊的显示文案——**单一真源**。
     *
     * 修掉的三个毛病（2026-09-14 用户反馈）：
     *  1. **切了厂商仍显示 DeepSeek**：原来直接读 llmModel(false)，而 llmProvider 因保存链路
     *     漏写而停在 deepseek（见 Config.alignProvider 注释）。现在先对齐再取。
     *  2. **"deepseek deepseek" 双重前缀**：原来 MainActivity 手拼"厂商名 + 模型名"，
     *     而 DeepSeek 的模型名本身就叫 deepseek-xxx，于是叠成两个。现在统一在这里判断：
     *     模型名已含厂商字样就只显示模型名。
     *  3. **自定义厂商要显示"自定义"**：自定义那家不该暴露用户自己编的模型名到胶囊上，
     *     统一显示"自定义 · <模型名>"，与模型页 refreshCurrent() 的口径一致。
     */
    internal fun llmChipText(): String {
        if (effectiveProvider() == "other") {
            val model = Config.oModel.ifBlank { return "未设置模型" }
            val vendor = LlmVendor.PRESETS.firstOrNull { it.base == Config.oBase && it.models.any { m -> m.first == model } }
            // 不在预置表内 = 自定义厂商
            val custom = vendor == null
            return if (custom) "自定义 · $model" else "${vendor!!.name} · $model"
        }
        // DeepSeek：模型名本身以 deepseek 开头，直接显示，不再叠厂商前缀
        val m = Config.dsModel.ifBlank { return "未设置模型" }
        return m
    }

    /** v8.18g66：思考类模型判定——DeepSeek 走开关；其它厂商看模型名特征
     *  （reasoner/thinking/seed-2/qwq/r1 等自带思考链的模型，思考链吃 token 必须给足预算） */
    internal fun isThinkingModel(dsThinking: Boolean = Config.dsThinking): Boolean {
        if (effectiveProvider() != "other") return dsThinking
        val m = Config.oModel.lowercase()
        // v8.18g109：加 contains("-r1")——原写法只有 endsWith("-r1") / contains("-r1-")，
        // 漏掉了 Ollama 的「模型名:tag」格式（如 deepseek-r1:14b 结尾是 ":14b"），
        // 导致本地 R1 被判成非思考模型、token 预算给不足。
        // v8.18g112：加 glm-5——GLM 5.x 始终思考（官方文档），思考链同样吃 token 预算，
        // 且官方推荐不传自定义 temperature（默认 1）。
        // v8.19g277/280：Kimi K3 系（始终思考，官方 fixed temperature=1.0，发自定义 temperature 直接
        //   400 "invalid temperature: only 1 is allowed"——kimi-k2.7-code 实测）与 K2.7 同判。
        //   K2.6 支持自定义 temperature，不在此列。
        return m.contains("reasoner") || m.contains("thinking") || m.contains("seed-2") ||
            m.contains("evolving") ||   // v8.18g90：doubao-seed-evolving 是深度思考模型（实测 16s 思考链）
            m.contains("qwq") || m.contains("-r1") || m.contains("r1:") || m.contains("reason") ||
            m.contains("glm-5") ||
            m.startsWith("kimi-k2.7") || m.startsWith("kimi-k3") ||
            m.startsWith("gpt-5") || m.startsWith("gpt-6")
            // v8.19g278/285：OpenAI GPT-5.6/6 系 reasoning 模型（temperature/max_tokens 硬 400；
            //   不判思考模型则 token 预算按非思考给，思考链吃光正文为空——g234 同款教训）
    }

    fun reply(incoming: String, sceneHint: String? = null, personHint: String? = null, from: String = "", rawText: String? = null): String {
        loadHistory()
        val key = llmKey()
        require(key.isNotBlank()) {
            "API Key 未填写（当前供应商：${if (Config.llmProvider == "other") "其它模型" else "DeepSeek"}）"
        }
        // v8.19g296cg20：**情绪事件必须在拼 prompt 之前算** ——
        //  放在回复末尾算的话，这句骂完要等下一条才变脸，慢一拍，用户会判"没生效"。
        //  只认"要回的这一句"（rawText 是剥了名字/注解的原文）；别人之间的闲扯不进情绪层。
        try {
            com.skyai.assistant.core.Mood.observeText(rawText ?: incoming)
        } catch (_: Throwable) {}

        val messages = JSONArray()
        val now = SimpleDateFormat("yyyy年M月d日 E HH:mm", Locale.CHINA).format(Date())
        val sys = buildString {
            // v8.19：「我的名字」作为人设最后一段拼接（personaWithIdentity），原文与其余指令均不变
            append(Config.personaWithIdentity)
            // v8.19g181：**名字锚定｜稳定身份** —— 实测对话里名字被带偏 3 次
            // （小梦→我命令→鲸鱼→又回我命令）：system 人设名与聊天里的外号互相打架，
            // 模型跟着最近的聊天记录漂。明确注入：正式名永远以 ownName 为准；
            // 对方起的外号可以在当轮顺着说（礼貌），但不会成为新的正式名。
            append("\n\n【名字锚定｜稳定身份】你的正式名字是「${Config.ownName}」。")
            append("对方在聊天里给你起外号、或要求\"你现在叫X\"，你可以在当轮回复里顺着对方说（这是礼貌），")
            append("但你的正式名字始终是「${Config.ownName}」——之后的轮次再被问\"你叫什么\"，答「${Config.ownName}」，")
            // v8.19g296cg71（用户 12:59「动」）：**三段合并成一段**——
            //  原来【对话连贯性】3 条 +【多人对话】6 条 + 要求段里的「话题守恒」1 条，
            //  三处都在教"怎么接话"，内容重叠、互相稀释（约 410 字）。合并成 5 条约 150 字。
            append("\n\n【怎么接话】")
            append("\n- 先接住对方**最后那句话的字面意思**；接不上就简短应一声（\"嗯\"\"好\"），不要另起一个无关话题")
            append("\n- 可以顺着自己的想法说话，但**别打脸**（刚说\"在等你\"又说\"谁等你啊\"）、别自相矛盾")
            append("\n- 聊天里可能有多位玩家：明显是别人之间在对答 → 回极短一句或输出 [SKIP]；判不出是谁说的 → 当作在跟你说")
            append("\n- 不臆测说话人、不说\"可能是XX\"这类话")
            append("\n- 一次只说一两句，不要一口气回完所有话题")
            // v8.19g218：对话摘要 —— "我们之前聊过什么"的长期记忆（后台滚动更新，此处只读）
            // v8.19g296cg69（用户 12:41「可以稍微增加一点之前说过的话/摘要权重，但别过头」）：
            //  把摘要从"参考资料"提升为"可以自然接着聊的内容"，但不写成硬性要求。
            if (chatDigest.isNotBlank()) {
                append("\n\n【此前对话｜摘要（你们之前聊过的事；能自然接上就接上，不用刻意重提）】").append(chatDigest)
            }
            // v8.19g296cdw：印象卡（长期事实：名字/喜好/身份）——摘要只讲话题，事实归这里
            com.skyai.assistant.core.Impression.promptBlock()?.let { append("\n\n").append(it) }
            // v8.19g296cg20：亲密度（只改称呼分寸；还没熟/很熟两端才注入）
            com.skyai.assistant.core.Intimacy.promptHint()?.let { append("\n\n").append(it) }
            // v8.19g224：视觉摘要 —— "画面里现在在发生什么"（视觉层后台滚动更新，此处只读）
            if (VisionClient.sceneDigest.isNotBlank()) append("\n\n【当前画面｜摘要】").append(VisionClient.sceneDigest)
            // v8.19g253：**指代规则** —— 实弹 2026-10-09：对方问「我穿的什么颜色」，AI 答成自己的颜色（黑），
            // 根因是①传话层把「我」改成「你」②没有"我=对方"的硬规则
            append("\n\n【指代规则｜重要】")
            append("\n- 玩家说的「我」永远指**他自己**（不是指你）：对方问\"我穿什么颜色/我长什么样\"，问的是他的角色")
            append("\n- 回答时从【当前画面｜摘要】的「其他人」里挑出属于他的那个（self 是你自己，不要拿来答他）")
            append("\n- 若画面里有多人、你无法确定哪个是说话人 → **不要猜、不要编**，直接用一句反问或列举")
            append("（例：\"你们一个黑一个橙红，你问的是哪个？\"）")
            // v8.19g255：位置/门 类问题的依据规则 —— 实弹 2026-10-09：玩家问"先祖是在暴风眼旁边还是禁阁旁边"，
            // 摘要里只有"暮土场景+人物外观" → 答不出来只能错位/编
            append("\n- 对方问\"在哪 / 旁边有什么门 / 哪个门\"这类位置问题时，依据【当前画面｜摘要】的「地标」字段回答；")
            append("那里没写到的细节，就说\"我这看不太清\"或用一句反问，**不要凭想象编门和地点**")
            append("不要把外号升级成你的正式名字。")
            // v8.19g181：**内部词汇保密** —— 实测回复里泄漏了"跑图"（内部能力词）。
            append("\n\n【内部词汇保密】\"跑图\"\"挂机\"\"巡检\"\"行为测验\"\"截屏校准\"\"气泡连拍\"这类词")
            append("是你的内部工作词汇，**对话里不要主动说出口**；被问\"你会什么/在干嘛\"时，")
            append("用生活化的说法回答（比如散步、看风景、在等人），不要罗列功能清单。")
            append("\n\n【光遇世界知识】\n").append(SkyKnowledge.contextFor(sceneHint))
            append("\n\n【当前现实时间】").append(now).append("（游戏无昼夜，烛火与任务每日0点刷新）")
            // v8.19g133：注入「当前状态」（心情/精神）—— 让回复的语气跟着状态走，
            // 而不是无论白天黑夜、无论什么场合都用同一个温和调子（这是"人机感"的一大来源）。
            // 状态只改"怎么说话"，不改"对谁什么态度"：各状态的行为提示里都写死了
            // "不许冷淡/不许阴阳/不许拒人"，人设里"不过度热情不过度冷淡"照旧。
            // v8.19g296cdt：**生理状态先注入**（精力/无聊是身体事实，优先于情绪语气）
            Vital.promptHint()?.let { append("\n\n").append(it) }
            Mood.promptHint()?.let { append("\n\n").append(it) }

            if (!sceneHint.isNullOrBlank()) append("\n\n【你看到的画面】").append(sceneHint)
            if (!personHint.isNullOrBlank()) append("\n\n").append(personHint)
            append("\n\n要求：回复不超过 ").append(Config.maxReplyChars).append(" 个字（这是**硬上限**，超了就是错的；")
            append("在这个上限之内，越短越好，能一句话说完绝不分两句）；只输出要说的那句话本身（不加引号、不加解释、不加动作括号）；")
            // v8.18g47：松绑"严格只围绕这句"——改为记住并延续上文话题，保证长上下文连贯
            // v8.19g296cg69（用户 12:41）：**适当提高历史/摘要权重**——对方提到之前聊过的内容要立刻接上；
            //  同时保留"别机械复述"，避免变成复读机。
            append("上面聊天记录和摘要里提到过的话题（地图、活动、人物、对方说过的事），**能接上就主动接上**——")
            append("对方提到之前聊过的事，你要立刻想起来并顺着说；但别机械复述原句、也别硬扯回来；")
            // v8.18g144：治「复读自己的旧话」（g142 实锤：一句「在这发呆呢，有点无聊」进了历史后
            // 被反复当模板，同一行在上下文里出现 9 次）。这才是"莫名来一句我还在发呆"的病根——
            // **不是状态词本身**（真人也会说困了累了；g143 一刀切禁掉是负优化，已回滚），是复读。
            // v8.19g296cg69：**软化"绝对不要重复自己"**——原措辞和"能接上就接上"直接冲突，
            //  模型为了不重复干脆不接自己说过的话题。现在只禁止"复读原句"，不禁止"接着聊"。
            append("**别复读你自己的原句**——同一个意思换新说法；尤其别反复念叨以前提过的状态（每次都说\"在发呆\"\"有点无聊\"）；")
            append("但话题可以接着聊，不用刻意回避自己说过的事；")
            append("对方问“你在干嘛/你在做什么”时，像真人一样自然答就行（累了、在发呆、随便待着都可以），只要别跟你以前说过的重复；")
            append("但别人没问、话题也没到的时候，不要主动念叨自己此刻的状态；")
            // v8.19g296cg71（用户 12:59「动」）：**三条"不要编造"合并成一条**——
            //  原来分散在 3 处（编场景 / 编人数 / 编对方位置），各说一遍约 145 字，合并后约 85 字。
            //  （"聊天里的话可能来自不止一个人"那条已并入【怎么接话】，此处不重复）
            append("**不要编造没发生的事**：不脑补对方在跑图/献祭/收蜡烛，不描述对方的位置（\"你走丢了\"\"我咋没瞅见我\"都是编的——你看不到他在哪），")
            append("不主动评论画面人数——对方没提的场景细节一律不说；")
            // v8.19g296cg67（用户 12:10「2 人对话都不连贯？」）：**禁止无中生有地找情绪**。
            //  实弹 12:00：对方只回了一个「是」，鲸宝回「那是不是有什么心事」，
            //  下一句又问「那是怎么了」——对方从没表露任何情绪，是模型自己编的。
            //  规则：只有对方**明确说了**烦/累/难受/委屈/唉/哭，才接情绪；否则只接字面内容。
            append("对方**明确说出**负面情绪（烦/累/难受/委屈/想哭/唉声叹气）时，先顺着接住他的情绪，别解释、别硬找新话题；")
            append("对方没有表露情绪时（只回「是」「嗯」「好」「对」这类），**绝对不要替他编情绪**——")
            append("不要问\"怎么了\"\"是不是有心事\"\"不开心吗\"\"出什么事了\"这类问题，就正常接他的话或自然结束这一轮；")
            // v8.19g296cg71：「话题守恒」已并入上面的【怎么接话】第一条，此处不重复
            // v8.18g55：推翻指令收窄——原版"必须立刻推翻原判断"被滥用（0326 实弹：模型把自己刚猜的
            // 失眠原因也推翻收回，还反问"你说是因为啥"把球踢回去，对方气疯）
            append("对方明确指出你说错了事实时，先从上面的聊天里核对你自己的原话，确实错了才承认修正，没错就坚持；")
            // v8.18g63：时间感知——标注了时间的内容是更早之前聊的，别当刚刚发生
            append("聊天记录里【时间标注】标出的内容是更早之前聊的，不要当成刚刚发生的事、也不要主动延续当时的话题（对方没先提就重开话题）；可以提\"你昨晚/之前说过…\"，但别接着当时的情绪继续；")
            append("对方说「你说过/你自己说的/你刚刚说/说出来/你知道…吗」这类话时，先把上面的聊天记录从头到尾翻一遍，找你说过的或你们都确认过的内容，找到就大方复述；哪怕说法可能不准（可能被误读），也把你记得的最接近的那个说法先提出来跟对方对（如\"你之前是不是说没有睡意来着？\"）；绝不许装傻、绝不许说\"你说说\"把问题踢回给对方；")
            append("不确定的信息（位置/地图）顺嘴带过去，别说\"不知道\"\"不清楚\"。")
            // v8.18：治"行吧行吧"式敷衍 + 防编造对方位置（实锤：回复"你走丢啦""我咋没瞅见你"全是编的）
            // v8.19g296cg69：去掉"看不懂的碎片"（OCR 时代遗留，树文本精确无碎片）；
            //  纯语气词是真实短消息，保留轻接规则。
            append("对方只回纯语气词（哈哈/嗯/哦/？）时，简短自然接一句就行（如\"哈哈咋了\"），不要用\"行啊/行吧行吧/好吧\"这类敷衍开头，也不要强行展开话题；")
            // v8.19g296cg71：「不要猜对方位置」已并入上面那条「不要编造没发生的事」，此处删掉
            // v8.18g69：治"嘲讽对方打字"——原指令只列了几个词，模型改说"字打对/打不利索"照样嘲讽
            append("绝对不要评论对方的错别字、打字方式、输入法、手滑（\"字打对\"\"打不利索\"\"错字\"\"你打串了\"\"看懵了\"这些全算）——按你猜到的意思自然回应就行；完全看不懂时最多轻轻问一句；")
            // v8.19g296cg76（用户 11-21 13:34「怎么我问名字答不上来」）：**名字要能答、能称呼**。
            //  原文「只用于区分是谁在说话——绝对不要…提及任何玩家的名字」= 把名字锁成不可用的标签，
            //  模型被问"我叫什么"只能答"我不知道"（实弹 13:33:41）。名字是游戏内备注名，本来就该认识。
            //  保留的禁令只有"不评论名字本身"（中二/奇怪/你这称呼）。
            append("聊天记录里『XX说:』的XX是这个玩家的游戏内备注名：**被问\"我叫什么/你知道我叫啥吗\"时直接答出这个名字**（例如\"你不是大号吗\"），日常也可以自然称呼他；")
            append("但不要评论、调侃名字本身（\"名字中二/名字奇怪/你这称呼\"这类话不说）；")
            // v8.19g296cg71（用户 12:59「动」）：**语言三条合并成一条**（原约 290 字 → 约 95 字）。
            //  动态的 langInstruction（贴着 user 那条）**保留不动**——它是贴脸提醒，不是重复。
            append("**语言**：对方用什么语言说，你就用**整句同一种语言**回（禁中文夹日文/英文单词）；")
            append("对方混用时以他最后一条消息的主要语言为准；专有名词和游戏地名保持原样；")
            append("看不懂时简短问一句（\"你说啥？\"/\"Sorry what?\"），绝对不要用描述画面的方式搪塞——画面不是聊天内容；")
        }
        // v8.19g296cg11：**风格段放 system 最末尾**（用户 00:00「感觉完全没有」）——
        //  原来插在 Vital/Mood 之后（system 中段），后面还有 40 行「绝对不要…」的强指令，
        //  few-shot 例句被淹没。搬到所有指令之后，模型最后看到的就是"你平时这么说话"。
        val styleHint = try { com.skyai.assistant.core.StylePack.hintForCurrent() } catch (_: Throwable) { null }
        if (styleHint != null) {
            val n = styleHint.lines().count { it.trimStart().startsWith("- ") }
            Logx.i("风格注入：${com.skyai.assistant.core.StylePack.byId(com.skyai.assistant.core.Config.styleId).name}" +
                "｜浓度 ${com.skyai.assistant.core.Config.styleIntensity}%｜例句 $n 条｜${styleHint.length} 字")
        } else if (!com.skyai.assistant.core.Config.styleEnabled) {
            Logx.i("风格注入：开关关（不注入）")
        }
        // v8.19g296cg167（用户 12-01 15:22「让回复层也能拿到每句话是谁说的，注意不要让名字影响到回复」）：
        //  **这句是谁说的**单独一小段，明确"只是标签、不要因此改变说话方式"。
        //  之前 from 只用于历史前缀；当前这句模型不知道是谁 → 会把甲的事答给乙。
        val who = from.trim()
        val speakerLine = if (who.isNotBlank() && who != "未知" && who != "玩家" &&
            who != "在场玩家" && who != "陌生" && who != "陌生人"
        ) "【这句是谁说的】$who（只是标记：不要因为知道名字就改口吻、不要直呼他名字、不要提\"档案/记录\"）" else null
        val sysFull = buildString {
            append(sys)
            if (speakerLine != null) append("\n\n").append(speakerLine)
            if (!styleHint.isNullOrBlank()) append("\n\n").append(styleHint)
        }
        messages.put(JSONObject().put("role", "system").put("content", sysFull))

        // v8.18g47：全部历史（最近 100 轮双向）完整进 messages，长上下文连贯有记忆
        // v8.18g63：时间跨度标注——距上一条 ≥30 分钟插入分隔标记，模型才不会把半天前的
        // 旧事（甚至 OCR 误读闹剧）当成"刚刚聊到的话题"来延续
        // v8.19g296bf：**上下文窗口（用户 23:58 定稿规则）**——
        //   ① 只喂最近 10 分钟内的原话（自己的发言也算一条）
        //   ② 上限 100 条：不满 100 有多少喂多少，超 100 只喂最新的 100 条
        //   ③ messages 末尾附「最新对话」标注（列最后 ≤3 条原文），让模型分得清
        //      哪些是最新的几条、回复必须衔接最新话题（此前「圆梦村」不接茬的解法）
        //   注：HISTORY_MAX=200 的存储上限不变，本处只决定"喂给模型的窗口"。
        val nowMs = System.currentTimeMillis()
        // v8.19g296bs：喂模型前统一剥注解——持久化历史里的旧污染条目在此治愈
        val windowed = fullHistoryWithTs()
            .filter { it.third >= nowMs - 600_000L }
            .map { Triple(it.first,
                it.second.replace(Regex("（对方可能[^）]*）"), "").replace(Regex("（对方可能[^）]*$"), "").trim(),
                it.third) }
        val picked = windowed.takeLast(100)
        var prevTs = 0L
        for ((role, content, ts) in picked) {
            if (prevTs > 0 && ts - prevTs >= 30 * 60_000L) {
                messages.put(JSONObject().put("role", "system").put("content",
                    "【时间标注】以下是 ${relTimeText(ts, nowMs)}的对话"))
            }
            messages.put(JSONObject().put("role", role).put("content", content))
            prevTs = ts
        }
        // v8.19g296bg：**不做单独标注**（用户 00:09 定稿：100 条每句都要分得清是谁说的）——
        //   user 历史条目在 noteTurn 时已带「名字说:」前缀（v8.17z + g296bd 补名），
        //   assistant 条目本身就是鲸宝。当前这条 user 消息同样带上说话人前缀，
        //   全程每一句（含最新这句）模型都知道是谁说的。名字未知时记「在场玩家」。
        // v8.19g296bx：当前消息剥注解——effPrompt 的「（对方可能卡了…）」是给模型的提示，
        // 粘在 user 内容里模型会当真去问"你卡了吗"（02:27 实弹）
        val incomingClean = incoming
            .replace(Regex("（对方可能[^）]*）"), "").replace(Regex("（对方可能[^）]*$"), "").trim()
        // v8.19g296cg66（用户 12:07「你应该标注成这句话是 xxx 说的」）：
        //  光遇把说话人写在消息尾部（`是 - 大号`），这是**游戏原生格式**，本身没问题；
        //  问题是我们之前既没把它转成标注、又留在正文里。
        //  现在：**后缀 = 说话人的兜底来源**。上层没认出名字时，从后缀提取，
        //  统一输出成「名字说:正文」（正文里不再残留后缀）。
        val suffixName = extractSuffixName(incomingClean)
        val speaker = when {
            from.isNotBlank() && from != "未知" -> from
            suffixName != null -> suffixName
            else -> "在场玩家"
        }
        // v8.19g296bp：**逐条语言指令**——检测对方消息语言，非中文时在当前消息前插
        // 最高优先级语言指令（贴着消息放，模型不可能漏看）。此前"语言跟随"埋在长
        // system 提示里被全中文语境淹没（00:59 实弹：こんにちは 被回中文）。
        // 中文/无法判定 → 不插，国服大头零变化。检测是纯字符区间判断，0ms。
        val incomingLang = detectLang(incoming)
        if (incomingLang != null) {
            messages.put(JSONObject().put("role", "system").put("content", langInstruction(incomingLang)))
        }
        // v8.19g296cg12：**风格贴脸提醒**（用户 00:03「确保风格能很影响会话，加点豁免」）——
        //  作为最后一条 system 紧贴 user（和上一条语言指令同一手法）。LLM 对"最后一条 system"
        //  的服从度远高于埋在几千字 prompt 中段的 few-shot。
        //  内容 = 覆盖声明（风格类要求优先）+ 3~4 条例句 + 不豁免清单（行为约束不受风格影响）。
        try {
            val near = com.skyai.assistant.core.StylePack.nearUserHint()
            if (!near.isNullOrBlank()) {
                messages.put(JSONObject().put("role", "system").put("content", near))
            }
        } catch (_: Throwable) {}
        // v8.19g296cg65（用户 12:04「严查对话逻辑」）：**当前消息与历史最后一条重复时不再插一条**。
        //  实弹 12:00:24 模型收到的：
        //    [user]是..                    ← history（上一轮已入档）
        //    [user]陌生人说:是 - 陌生人     ← 当前这条（同一条消息，这次认出了名字）
        //  模型看到"是"说了两遍 → 当成对方强调 → 往"是不是有心事"上发散。
        val curNorm = normForDedup(stripNameSuffix(incomingClean))
        val lastUserNorm = synchronized(history) {
            history.lastOrNull { it.first == "user" }?.second?.let { prev ->
                normForDedup(prev.replace(Regex("^[^:：]{1,10}说[:：]"), ""))
            }
        }
        if (curNorm.length >= 2 && curNorm == lastUserNorm) {
            Logx.i(" 上下文去重：当前消息与历史最后一条相同（${curNorm.take(12)}）→ 不重复插入")
            messages.put(JSONObject().put("role", "system").put("content",
                "【注意】这一句和聊天记录里最后一条完全相同（可能是面板重复显示），不要当成新话题、也不要当成对方强调。"))
        } else {
            messages.put(JSONObject().put("role", "user")
                .put("content", "${speaker}说:${stripNameSuffix(incomingClean)}"))
        }

        val thinking = Config.currentThinking()   // v8.18g90：按当前供应商取独立开关（DeepSeek/其它模型各一套）
        val thinkModel = isThinkingModel(thinking)
        val body = JSONObject()
            .put("model", llmModel(thinking))
            .put("messages", messages)
            // deepseek-reasoner 不支持 temperature；思考链会吃大量 token，必须给足（实测 800 时思考链占 2693 导致答案为空）
            // v8.18g68：max_tokens 统一 8000——2026 全厂商输出上限实测（DeepSeek V4 384K、
            // 豆包 seed-2.x 128K~256K、通义/GLM/Kimi 128K），8000 对任何档位都无压力；
            // max_tokens 只是"允许生成上限"，模型回 30 字就 stop，不影响回复时长与费用
            .put("max_tokens", 8000)
            .put("stream", false)
        if (!thinkModel) body.put("temperature", 0.8)
        // v8.18g88：思考参数统一按厂商能力表注入——开关关=显式关闭（快速模式），开=不干预（各家默认）。
        // 参数格式按厂商不同（thinking 对象 / enable_thinking），只对当前 base 生效，切换模型互不影响；
        // 不支持的厂商（NONE）不发参数（UI 已置灰，防止误发 400）
        val curModel = if (effectiveProvider() == "other") Config.oModel else Config.dsModel
        if (!Config.currentThinking()) {
            when (Config.thinkingMode(llmBase(), curModel)) {
                Config.ThinkingMode.THINKING_OBJ ->
                    body.put("thinking", JSONObject().put("type", "disabled"))
                Config.ThinkingMode.ENABLE_THINKING ->
                    body.put("enable_thinking", false)
                // v8.19g277：Kimi K3 系思考关不掉 → 关=reasoning_effort low（官方推荐降档省延迟）
                Config.ThinkingMode.REASONING_EFFORT ->
                    body.put("reasoning_effort", "low")
                Config.ThinkingMode.NONE -> {}
            }
        }
        applyOpenAIReasoningCompat(body, llmBase(), curModel)   // v8.19g278：GPT-5.6 系参数兼容
        val bodyStr = body.toString()

        // v8.18g52：请求体 dump——"模型实际收到了什么"的决定性证据。
        // 排查"上下文混乱/没记忆"时看这里：每条消息的 role + 前 150 字，与预期比对。
        run {
            // v8.19g296be：改单行摘要——多行 dump 被日志系统截到只剩第一行，历史内容根本看不见。
            //   摘要 = 条数 + 最近 6 条（角色:内容前40字），一眼验证"历史真的传了"。
            val digest = StringBuilder()
            val nMsg = messages.length()
            for (i in (nMsg - 6).coerceAtLeast(1) until nMsg) {
                val m = messages.getJSONObject(i)
                digest.append('[').append(m.optString("role")).append(']')
                    .append(m.optString("content").take(40)).append(" | ")
            }
            Logx.i("【LLM请求】共${nMsg}条｜最近6条：$digest")
            // v8.19g296cg68（用户 12:12「分析回复层拿到的内容」）：**量化信噪比**——
            //  system 指令几千字、真实对话几十字时，模型的注意力会被指令吃掉，
            //  表现就是"照着指令造句"而不是"接对方的话"。这行日志用来盯这个比值。
            Logx.i("【LLM输入构成】system ${sysFull.length} 字（其中风格段 ${styleHint?.length ?: 0} 字）" +
                "｜历史 ${picked.size} 条 ${picked.sumOf { it.second.length }} 字｜当前 ${incomingClean.length} 字")
        }

        val url = llmBase().trimEnd('/') + "/chat/completions"
        // v8.18g18：非思考聊天回复 readTimeout 降到 30s——正常回复 1~3s，90s 会让网络首连卡顿
        // 拖满 90 秒才触发引擎重试（实锤：19:20:28 首句 timeout 90s，重试 <1s 成功）
        // 思考模式 reasoner 生成慢，保留 90s 不动
        val resp = Http.postJson(url, bodyStr, key,
            readTimeout = if (thinking && effectiveProvider() != "other") 90000 else 30000)
        val msg = JSONObject(resp)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
        val content = (if (msg.isNull("content")) "" else msg.optString("content"))
            .trim().let { if (it == "null") "" else it }

        val clean = sanitize(content)
        // v8.17z：带时间戳入档（user 消息带说话人名字——多人聊天时模型才知道历史里"谁说了什么"）
        // v8.18g58：history 防注解污染——incoming 可能是 effPrompt（含"（严格禁止…）"系统括号注解，
        // 0356 实弹 #17"。说真（严格禁止提到跑图…）"混进 history），入档必须用对方原始消息
        val rawIncoming = stripNameSuffix(rawText ?: incoming)
        // v8.19g296cg157（用户 12-01 13:45「为什么聊这么久人像记忆里上面都没有加」）：
        //  **占位名不许进历史**。今天日志里是 `[user]在场玩家说:哈喽啊 ..`——
        //  「在场玩家」不是名字，是"没认出是谁"的占位符。它进了历史，模型就会把
        //  屏幕上的所有人当成同一个叫"在场玩家"的人（A 说生日、B 问生日 → 答成 A 的）。
        //  没名字就写裸文本，让模型看到"这是一个人说的话但不知道是谁"。
        val placeholderFrom = from.isBlank() || from == "未知" || from == "玩家" ||
            from == "在场玩家" || from == "在场玩家说" || from == "陌生" || from == "陌生人"
        val tagged = if (placeholderFrom) rawIncoming else from + "说:" + rawIncoming
        val ts = System.currentTimeMillis()
        // v8.19g296cg20：情绪事件已在函数开头算过（要影响这一条回复的语气），这里不再重复。
        noteTurn("user", tagged, ts)
        noteTurn("assistant", clean, ts)
        // v8.19g296cg20：一轮完整往来 → 亲密度 +1 轮（每 10 轮 +0.01，慢变量）
        try { com.skyai.assistant.core.Intimacy.onTurn() } catch (_: Throwable) {}
        Logx.i("DeepSeek 回复：$clean")
        return clean
    }

    /**
     * 名字验证（v8.17i）：让 DeepSeek 判断候选词哪些像光遇玩家昵称。
     * 光遇昵称通常 1~3 个汉字（如：示例玩家、金、小鹿）；聊天短语（在吗/哈哈/我不叫/我叫金）不是。
     * @return 判定为昵称的子集
     */
    fun verifyNames(candidates: List<String>): List<String> {
        if (candidates.isEmpty()) return emptyList()
        val key = llmKey()
        require(key.isNotBlank()) { "DeepSeek API Key 未填写" }
        try {
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content",
                "你是游戏昵称判断器。光遇玩家昵称通常是1~3个汉字（如：示例玩家、金、小鹿）。" +
                    "聊天内容短语（如：在吗、哈哈、我不叫、我叫金、好的）不是昵称。" +
                    "判断下面候选词哪些是玩家昵称。"))
            messages.put(JSONObject().put("role", "user").put("content",
                "候选词：" + candidates.joinToString("、") +
                    "\n只输出你判定为昵称的**词本身**（纯汉字，不要带标点、符号、空格、解释），用顿号分隔；一个都不是就只输出：无"))
            val body = JSONObject()
                .put("model", llmModel(false))
                .put("messages", messages)
                .put("max_tokens", if (effectiveProvider() == "other") 200 else 60)
                .put("temperature", 0)
                .put("stream", false)
            if (effectiveProvider() == "other" &&
            Config.oBase.contains("dashscope")) {   // v8.18g80：仅百炼官方认此参数
                body.put("enable_thinking", false)
            }
            applyOpenAIReasoningCompat(body, llmBase(), llmModel(false))   // v8.19g285：GPT-5/6 系参数兼容（g278 漏网点补齐）
            val resp = Http.postJson(llmBase().trimEnd('/') + "/chat/completions", body.toString(), key)
            val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "").trim()
            if (content.isBlank() || content == "无") return emptyList()
            val ok = candidates.filter { content.contains(it) }
            if (ok.isNotEmpty()) Logx.i("AI 名字判定：${ok.joinToString("/")}")
            return ok
        } catch (e: Exception) {
            Logx.err("名字AI验证失败：${e.message}")
            return emptyList()
        }
    }

    /**
     * v8.19g296cg139（用户 11-30「用现在联通的模型…来总结聊天记录填写爱好那些」）：
     * **人像档案总结**——走与回复**同一条供应商路由**（DeepSeek / 智谱 / 自定义自动跟随）。
     * 这是一次性的独立请求：不读不写对话历史（history），所以**不影响回复链**。
     *
     * @param existing 已有档案（"分类：条目1、条目2"）——让模型别重复输出，也暗示"信息是累积的"
     * @param lines    本次要总结的聊天行（"我：xxx" / "对方名：xxx"）
     * @return 解析后的 JSON：键 = 分类名，值 = 字符串数组；外加整数「好感」（-5~5）。失败返回 null
     */
    fun summarizePerson(
        name: String, ownName: String, existing: List<String>, lines: List<String>
    ): JSONObject? {
        val key = llmKey()
        if (key.isBlank()) {
            Logx.err("人像总结跳过：没有可用的模型 Key")
            return null
        }
        if (lines.isEmpty()) return null
        return try {
            val cats = com.skyai.assistant.core.PersonaMemory.CATEGORIES.joinToString("、") { it.name }
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content",
                "你是「$ownName」的记忆整理助手。根据聊天记录，提取关于对方「$name」的长期有效信息，" +
                    "用于以后更好地和TA聊天。\n" +
                    "规则：\n" +
                    "1. 只提取记录里明确体现的信息，不要推测、不要编造。\n" +
                    "2. 每条 2~14 个字，完整陈述（如「喜欢苹果」「性格开朗」「讨厌被催」），不要写人名。\n" +
                    "3. 信息是累积的：喜欢的东西可以同时有很多，不要只留最新的一个。\n" +
                    // v8.19g296cg173：**只认对方自己说的话**（助手回复不是证据）+ 单值分类只留一条
                    "3.1 聊天记录里只有「对方名字：…」的行是他说的话，才能作为依据；任何助手/自己的话都不算。\n" +
                    "3.2 **否定句不要记**：\"不是11月10号\" \"不喜欢被催\" 这类否定/纠正，不要写成条目（除非分类本身就是'不喜欢'）。\n" +
                    "3.3 **「生日」只有一个值**：只输出对方**最近一次明确说的**那个日期；与已有档案冲突时以这次说的为准。\n" +
                    "4. 「已有档案」里已有的条目不要再输出。\n" +
                    "5. 某个分类没有新内容就给空数组。\n" +
                    "6. 好感：对方对「$ownName」的态度，-5 到 5 的整数（友好/热情为正，冷淡/不耐烦为负，看不出为 0）。\n" +
                    // v8.19g296cg153（用户 12-01「口癖我正常聊天全都给当口癖？我说一句芝麻开门，就成口癖了」）
                    "7. 「口癖」**只收反复出现的说话习惯**——同一种说法在这段聊天里出现至少 3 次才算；" +
                    "只说过一次的句子（比如一句「芝麻开门」）绝不算口癖，宁可不写。\n" +
                    "8. 「性格」「爱好」「不喜欢」只收本人**明确说出来**或**多次体现**的；" +
                    "一次性的客套、玩笑、反问、感叹一律不算。\n" +
                    "9. 只输出一个 JSON 对象，键为：$cats、好感。不要任何解释，不要 markdown 代码块。"))
            val sb = StringBuilder()
            sb.append("已有档案：\n").append(if (existing.isEmpty()) "（空）" else existing.joinToString("\n"))
            sb.append("\n\n聊天记录：\n").append(lines.joinToString("\n"))
            sb.append("\n\n输出 JSON：")
            messages.put(JSONObject().put("role", "user").put("content", sb.toString()))

            val body = JSONObject()
                .put("model", llmModel(false))
                .put("messages", messages)
                .put("max_tokens", 700)
                .put("temperature", 0)
                .put("stream", false)
            if (effectiveProvider() == "other" && Config.oBase.contains("dashscope")) {
                body.put("enable_thinking", false)
            }
            applyOpenAIReasoningCompat(body, llmBase(), llmModel(false))
            val resp = Http.postJson(llmBase().trimEnd('/') + "/chat/completions", body.toString(), key)
            val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "").trim()
            extractJsonObject(content)
        } catch (e: Exception) {
            Logx.err("人像总结失败：${e.message}")
            null
        }
    }

    /** 从模型输出里抠出第一个 JSON 对象（容忍 ```json 包裹 / 前后废话） */
    private fun extractJsonObject(s: String): JSONObject? {
        var t = s.replace("```json", "").replace("```", "").trim()
        val a = t.indexOf('{')
        val b = t.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        t = t.substring(a, b + 1)
        return try {
            JSONObject(t)
        } catch (e: Exception) {
            Logx.err("人像总结：模型输出不是合法 JSON（${t.take(40)}…）")
            null
        }
    }

    /**
     * 第二套搭话逻辑：让 DeepSeek 分析历史语言与画面，自行判断此刻是否适合空闲搭话。
     * @return 适合搭话则返回搭话内容（已按配置截断）；不适合返回 null
     */
    fun proactive(sceneHint: String?): String? {
        val key = llmKey()
        require(key.isNotBlank()) { "DeepSeek API Key 未填写" }

        val messages = JSONArray()
        val sys = buildString {
            // v8.19：同上——主动搭话也需知道自己叫什么
            append(Config.personaWithIdentity)
            // v8.19g218：主动搭话也带上长期记忆摘要（知道之前聊过什么，搭话才接得上）
            if (chatDigest.isNotBlank()) append("\n\n【此前对话｜摘要】").append(chatDigest)
            // v8.19g296cdw：印象卡（长期事实：名字/喜好/身份）——摘要只讲话题，事实归这里
            com.skyai.assistant.core.Impression.promptBlock()?.let { append("\n\n").append(it) }
            // v8.19g296cg20：亲密度（只改称呼分寸）——搭话也要按熟不熟来称呼
            com.skyai.assistant.core.Intimacy.promptHint()?.let { append("\n\n").append(it) }
            append("\n\n现在画面里没有人在和你说话，你和身边的人一起待着，有点安静。")
            if (!sceneHint.isNullOrBlank()) append("\n\n【你看到的画面】").append(sceneHint)
            // v8.19g133：带上当前状态（心情/精神）——搭话的语气要跟着状态走
            // v8.19g296cdt：**生理状态先注入**（精力/无聊是身体事实，优先于情绪语气）
            Vital.promptHint()?.let { append("\n\n").append(it) }
            Mood.promptHint()?.let { append("\n\n").append(it) }

            // v8.18g144：防复读（同 reply()）。状态词本身不禁——真开口时自然带一句也行，只是别重复旧话
            append("开口时不要重复你以前说过的话，也不要没头没脑地念叨自己的状态（“在发呆”“有点无聊”这类）；")
            append("\n\n判断并输出：如果此刻开口说一句很自然、不突兀，就只输出那句话（口语化、简短、不超过 ")
                .append(Config.maxReplyChars).append(" 个字，不要引号不要解释）；")
            append("如果现在不适合说话（画面里没人、正在加载、氛围不适合开口），只输出两个字：无")
        }
        // v8.19g296cg11：**风格段放 system 最末尾**（用户 00:00「感觉完全没有」）——
        //  原来插在 Vital/Mood 之后（system 中段），后面还有 40 行「绝对不要…」的强指令，
        //  few-shot 例句被淹没。搬到所有指令之后，模型最后看到的就是"你平时这么说话"。
        val styleHint = try { com.skyai.assistant.core.StylePack.hintForCurrent() } catch (_: Throwable) { null }
        if (styleHint != null) {
            val n = styleHint.lines().count { it.trimStart().startsWith("- ") }
            Logx.i("风格注入：${com.skyai.assistant.core.StylePack.byId(com.skyai.assistant.core.Config.styleId).name}" +
                "｜浓度 ${com.skyai.assistant.core.Config.styleIntensity}%｜例句 $n 条｜${styleHint.length} 字")
        } else if (!com.skyai.assistant.core.Config.styleEnabled) {
            Logx.i("风格注入：开关关（不注入）")
        }
        val sysFull = if (styleHint.isNullOrBlank()) sys else sys + "\n\n" + styleHint
        messages.put(JSONObject().put("role", "system").put("content", sysFull))

        // v8.19g133：**补上聊天历史** —— 本次修复的重点。
        // 原来 messages 里只有一条 system（人设+画面），模型**不知道刚才聊了什么**：
        //   ① 判"此刻适不适合开口"信息不足；
        //   ② 搭出来的话接不上刚才的话题 → 突兀（"这人怎么突然说这个"）。
        // 而调用方 proactiveAnswer 又卡着"必须有过对话"的门槛 —— **卡了上下文却不传给模型**，自相矛盾。
        // 现在把最近 12 条真实往来喂进去，它才判得准、搭得自然。
        val nowMs = System.currentTimeMillis()
        var prevTs = 0L
        for ((role, content, ts) in fullHistoryWithTs().takeLast(12)) {
            if (prevTs > 0 && ts - prevTs >= 30 * 60_000L) {
                messages.put(JSONObject().put("role", "system").put("content",
                    "【时间标注】以下是 ${relTimeText(ts, nowMs)}的对话"))
            }
            messages.put(JSONObject().put("role", role).put("content", content))
            prevTs = ts
        }

        val body = JSONObject()
            .put("model", llmModel(false))
            .put("messages", messages)
            .put("max_tokens", if (effectiveProvider() == "other") 500 else 120)
            .put("stream", false)
            .put("temperature", 1.1)
        if (effectiveProvider() == "other" &&
            Config.oBase.contains("dashscope")) {   // v8.18g80：仅百炼官方认此参数
            body.put("enable_thinking", false)
        }
        applyOpenAIReasoningCompat(body, llmBase(), llmModel(false))   // v8.19g285：GPT-5/6 系参数兼容（g278 漏网点补齐）

        val resp = Http.postJson(llmBase().trimEnd('/') + "/chat/completions", body.toString(), key)
        val msg = JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val content = (if (msg.isNull("content")) "" else msg.optString("content")).trim()

        // v8.19g133 修两个判定 bug：
        //  ① 原 `content.contains("不适合")` 无条件生效 → **会误伤**：搭话内容里出现"不适合"
        //     （如"这地方不适合发呆"）会被当成"拒绝搭话"整句丢掉。改为只在极短回复里才认这个词
        //     （真正的拒绝就是很短的一句）。
        //  ② 原 `content == "无"` 太死：模型输出「无。」「无 」（带句号/空格）判不出来，
        //     会把"无。"当搭话内容发到游戏里。改为去空白去标点后再比。
        val head = content.trim().trim('。', '.', '！', '!', '，', ',', '、').trim()
        val refuse = content.isBlank() ||
            head == "无" ||
            (content.length <= 6 && content.contains("不适合"))
        if (refuse) {
            Logx.i("搭话判断：此刻不适合开口")
            return null
        }
        val clean = sanitize(content)
        if (clean.isBlank()) return null
        // v8.19g133：把自己主动说的话记进 history —— 否则下一轮模型不记得自己说过什么，
        // 会出现"自己重复自己"或"对话接不上"。
        try { noteTurn("assistant", clean, System.currentTimeMillis()) } catch (_: Throwable) {}
        Logx.i("搭话判断：可以开口 → $clean")
        return clean
    }

    /**
     * 画面深度分析（第二个 DeepSeek 专门用途）：
     *  - 深度思考(reasoner)模式开启时：只做推理不输出游戏内发言，分析画面里有哪些人、正在做什么、应回复哪方面内容；
     *  - 思考过程通过 onThinking 实时回调（流式输出 reasoning_content），供主界面展示；
     *  - 结合历史/人像上下文整理有效信息，content 只返回 ≤60 字分析结论（也是"当前行为"状态）。
     */
    fun analyzeScene(sceneHint: String, personHint: String, onThinking: (String) -> Unit): SceneAnalysis {
        val key = llmKey()
        if (key.isBlank()) return SceneAnalysis("", "")
        val sys = buildString {
            append("你是《光遇》画面的深度分析器，任务：用一句口语化的话描述玩家当前正在做什么（例如\"被老玩家带着跑霞谷，挺热闹的\"\"在遇境挂机等朋友\"）。你绝不输出游戏内发言。")
            append("分析要点：1)画面场景；2)画面里有哪些人、在做什么；3)结合历史推断当前状态。")
            append("【画面】").append(sceneHint)
            if (personHint.isNotBlank()) append("【人像记忆】").append(personHint)
            append(" 输出：content 只输出那一句状态描述本身（20 字以内、口语化自然），" +
                "不要输出\"思考：\"\"content：\"等任何前缀，不要用\"分析/结论/建议\"这类词。")
        }
        // v8.18g16：其它厂商走非流式（reasoning 流式展示是 DeepSeek 专属特性，深度思考不受影响）
        // v8.18g109：判据必须用 effectiveProvider()（实际生效的供应商）而非 Config.llmProvider（用户手选的）。
        // 反例：用户选 DeepSeek 但没填 dsKey、只填了自定义 —— effectiveProvider() 回退到 "other"，
        // 而 llmKey() 返回的是自定义 Key；若此处仍按 llmProvider 判断，会走下面的流式分支去打
        // Config.dsBase（DeepSeek 官方地址）+ 携带自定义 Key → 必然 401，用户表现为"能启动但一聊就失败"。
        if (effectiveProvider() == "other") {
            val body = JSONObject()
                .put("model", Config.oModel)
                .put("messages", JSONArray().put(JSONObject().put("role", "system").put("content", sys)))
                .put("max_tokens", 500)
                .put("stream", false)
                .put("temperature", 0.4)
            if (Config.oBase.contains("dashscope")) body.put("enable_thinking", false)   // v8.18g80：按域名而非模型名
            applyOpenAIReasoningCompat(body, Config.oBase, Config.oModel)   // v8.19g285：GPT-5/6 系参数兼容（g278 漏网点补齐）
            val summary = try {
                val msg = JSONObject(
                    Http.postJson(llmBase().trimEnd('/') + "/chat/completions", body.toString(), key))
                    .getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                (if (msg.isNull("content")) "" else msg.optString("content")).trim()
            } catch (e: Exception) {
                Logx.ai("画面分析失败：${e.message}")
                ""
            }
            return SceneAnalysis("", summary)
        }
        val useReasoner = Config.dsThinking
        val model = if (useReasoner) "deepseek-reasoner" else Config.dsModel
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().put(JSONObject().put("role", "system").put("content", sys)))
            .put("max_tokens", 800)
            .put("stream", true)
            .put("temperature", if (useReasoner) 0.6 else 0.4)
        Logx.ai(if (useReasoner) "深度思考生效：reasoner 正在分析画面"
            else "深度思考未开启：使用 $model 分析画面")
        val summary = try {
            postJsonStream(Config.dsBase.trimEnd('/') + "/chat/completions", body.toString(), key, onThinking)
        } catch (e: Exception) {
            Logx.ai("画面分析失败：${e.message}（请检查 DeepSeek Key 与网络）")
            ""
        }
        return SceneAnalysis("", summary.trim())
    }

    /** 流式请求：逐行解析 SSE，reasoning_content 增量回调，返回完整 content */
    private fun postJsonStream(
        url: String, body: String, key: String, onReasoning: (String) -> Unit
    ): String {
        val u = URL(url)
        val conn = u.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.connectTimeout = 20000
        conn.readTimeout = 90000
        // g106：私有地址（本地模型）放行自签证书，官方域名不受影响
        Http.applyTls(conn, u)
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val sb = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    try {
                        val o = JSONObject(data)
                        val delta = o.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                            ?: continue
                        // optString 对 JSON null 会返回 "null" 字符串，必须显式判空过滤
                        val rc = if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content")
                        val ct = if (delta.isNull("content")) "" else delta.optString("content")
                        rc.takeIf { it.isNotEmpty() && it != "null" }?.let { onReasoning(it) }
                        ct.takeIf { it.isNotEmpty() && it != "null" }?.let { sb.append(it) }
                    } catch (_: Exception) {}
                }
            }
            return sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 连通性自检/预热：走当前厂商的快速路径（强制非思考模型，秒回）。
     * v8.18g18：改走 llmBase()/llmKey()/llmModel(false)——测的就是正在用的厂商；
     * 引擎启动时后台调一次可预热 DNS+TLS 连接，首句对话不再吃冷启动超时
     */
    fun ping(): String = pingWith(effectiveProvider(), llmBase(), llmKey(), llmModel(false))

    /**
     * v8.18g109：DeepSeek 栏「测试连通」专用 —— **只测 DeepSeek 自己的配置**。
     *
     * 此前该按钮调 ping()（跟随 effectiveProvider()），于是当用户当前启用的是"其它模型"时，
     * 打的其实是自定义地址，出现"DeepSeek 什么都没填却显示 ✓ 连通"的误报（2026-09-11 用户实测）。
     */
    fun pingDs(): String = pingWith("deepseek", Config.dsBase, Config.dsKey, Config.dsModel)

    /** v8.18g109：其它模型栏「测试连通」专用 —— 只测「其它模型」栏的配置。 */
    fun pingOther(): String = pingWith("other", Config.oBase, Config.oKey, Config.oModel)

    /** 按**显式指定**的配置发一次最短探活，不跟随当前供应商。 */
    private fun pingWith(provider: String, base: String, key: String, model: String): String {
        require(key.isNotBlank()) {
            "API Key 未填写（${if (provider == "other") "其它模型" else "DeepSeek"}）"
        }
        val body = JSONObject()
            .put("model", model)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", "只回复两个字：在的"))
            )
            .put("max_tokens", 32)
            .put("temperature", 0.5)
        if (provider == "other" && base.contains("dashscope")) {   // v8.18g80：仅百炼官方认此参数
            body.put("enable_thinking", false)
        }
        applyOpenAIReasoningCompat(body, base, model)   // v8.19g285：GPT-5/6 系参数兼容（g278 漏网点补齐——测试连通也走此函数）
        val resp = Http.postJson(
            base.trimEnd('/') + "/chat/completions", body.toString(), key
        )
        return JSONObject(resp).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").optString("content").trim()
    }

    /** v8.19g296bp：粗语言检测——假名→日、谚文→韩、西里尔→俄、纯拉丁→英（国际服最常见）。
     *  纯汉字→null（中文，不插指令）；中英混合→null（交给模型）；返回 null = 不插语言指令。 */
    private fun detectLang(t: String): String? {
        var kana = 0; var hangul = 0; var cyr = 0; var latin = 0; var han = 0
        for (ch in t) {
            val c = ch.code
            when {
                c in 0x3040..0x30FF -> kana++
                c in 0xAC00..0xD7AF -> hangul++
                c in 0x0400..0x04FF -> cyr++
                (c in 0x0041..0x005A) || (c in 0x0061..0x007A) -> latin++
                c in 0x4E00..0x9FFF -> han++
            }
        }
        return when {
            kana > 0 -> "ja"
            hangul > 0 -> "ko"
            cyr > 0 -> "ru"
            latin > 0 && han == 0 -> "en"
            else -> null
        }
    }

    /** v8.19g296bp：逐条语言指令文案——贴在当前 user 消息前，最高优先级 */
    private fun langInstruction(lang: String): String {
        val name = when (lang) { "ja" -> "日语"; "ko" -> "韩语"; "ru" -> "俄语"; else -> "英语" }
        return "【语言指令｜最高优先级】对方刚发的这条消息是$name。你的回复必须整句用$name，" +
            "一句中文都不能出现（人名等专有名词保持原样）。本指令覆盖系统提示里所有一般性语言规则。"
    }

    private fun sanitize(raw: String): String {
        var t = raw.replace("\n", " ").replace("\r", " ").trim()
        t = t.trim('"', '“', '”', '\'', '「', '」')
        // 去掉「（微笑）」这类动作描写
        t = t.replace(Regex("[（(\\[【][^）)\\]】]{0,12}[）)\\]】]"), "").trim()
        if (t.length > Config.maxReplyChars) t = t.substring(0, Config.maxReplyChars)
        return t
    }
}

/** 画面深度分析结果：thinking=思考过程（已实时推送，此处可留空），summary=分析结论（当前行为状态） */
data class SceneAnalysis(val thinking: String, val summary: String)
