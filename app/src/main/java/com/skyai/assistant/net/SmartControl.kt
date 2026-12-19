package com.skyai.assistant.net

import com.skyai.assistant.brain.ClassCatalog
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * 「智能操控」—— 让当前选中的 AI 一直在做选择题，决定鲸宝动不动。
 *
 * 用户 2026-12-06 的要求：
 *   人设界面那个「响应跟人」改名「智能操控」；里面原来两套死规则
 *   （听到"跟我来"就跟过去 / 看见人远就主动靠近）删掉。
 *   改成：**用当前在用的那个 AI**（DeepSeek 就 DeepSeek，智谱就智谱，自定义就自定义）
 *   看着对话层的内容做选择：不动 / 跟过去 / 暂停。选"跟过去"才真正激活走路。
 *
 * 为什么不用规则：规则只能认出"已知的说法"，而"你过来啊""来这儿""站那别动"
 * 这类说法是无穷的；判断本身需要语言理解，正是 LLM 的活。
 *
 * 设计：完全照 ChatJudge 的成熟做法
 *   · 复用 DeepSeekClient 的厂商路由（同一个 base/key/model，换厂商不用改一行）
 *   · 输出只要一个词，**宽松解析**（弱模型最容易在 JSON 上崩）
 *   · temperature 0、max_tokens 24、超时 3.5s —— 这是每秒都要跑的判断，必须快
 *   · 连续 3 次超时/异常 → 熔断 5 分钟（宁可不判，也不能把主循环拖垮）
 *   · 决策通过**队列**交给主循环，绝不在回调线程里改引擎状态
 */
object SmartControl {

    enum class Action { STAY, FOLLOW, PAUSE, CLICK }

    data class Decision(
        val action: Action,
        val reason: String,      // 一句话理由（日志/悬浮窗用）
        val raw: String,         // 模型原始输出
        val ms: Long,
        val atMs: Long = System.currentTimeMillis(),
        val kind: String = "",   // YOLO 类名（如 gate_wasteland）—— 能对上就直接用检测结果
        val hint: String = ""    // 类目表里没有时的自由描述（如"左边那棵大树"）→ 交给视觉定位器
    )

    /**
     * 决策有效期。
     * 用户 12-07 实测：手机上主循环一圈 2~3 秒，2 秒的期限会把**正确判断**全扔了
     * （日志：「判断来晚了 2633ms，作废（FOLLOW）」——就是他喊"你可以过来吗"那次）。
     * 所以分档：点击讲究时机 → 2 秒；走动/暂停是"答应一件事"，5 秒内都算数。
     */
    private const val STALE_CLICK_MS = 2000L
    private const val STALE_MOVE_MS = 5000L

    /** 单次判断最多等多久 —— 用户 12-06：不要思考很久 */
    private const val READ_TIMEOUT_MS = 3000

    /** 一次「跟过去」最多走多久 —— 用户要求"跟随也要有个时间上限" */
    const val FOLLOW_BUDGET_MS = 20_000L

    /** 两次判断的最小间隔：太平繁会把 API 打爆，也拖慢主循环 */
    private const val MIN_GAP_MS = 1200L

    /** 连续失败多少次熔断、熔断多久 */
    private const val FAIL_LIMIT = 5
    private const val COOLDOWN_MS = 60_000L

    @Volatile private var lastAsk = 0L
    /** 自适应间隔：模型慢就少问（避免"一直在等"），快就恢复正常节奏 */
    @Volatile private var gapMs = MIN_GAP_MS
    @Volatile private var lastSig = ""
    @Volatile private var fails = 0
    @Volatile private var disabledUntil = 0L
    @Volatile private var inFlight = false
    @Volatile private var lastNudge = 0L
    /** 最近一次喂进来的对话：走路中回问时复用（现场不一定有新对话） */
    @Volatile private var lastChat: List<Pair<String, String>> = emptyList()
    /** 最近一次喂进去的对话纯文本（供外部按地名/物品名兜底推断目标） */
    @Volatile private var lastChatJoined = ""

    fun lastChatText(): String = lastChatJoined

    /** 2026-12-15：只把聊天文本存下来给 AgentLoop 读（**不发请求、不出决定**，不碰选择题逻辑） */
    fun noteChat(chat: List<Pair<String, String>>) {
        if (chat.isEmpty()) return
        lastChat = chat
        lastChatJoined = chat.joinToString(" ") { it.second }
    }

    /** 最近一次提问的时刻：引擎据此提速轮询（判断刚回来时 3~4 秒一轮太慢） */
    fun lastAskTs(): Long = lastAsk

    /** 决策结果放这儿，主循环 poll 取走 —— 不在回调线程碰引擎 */
    private val pending = AtomicReference<Decision?>(null)

    @Volatile var lastDecision: Decision? = null
        private set

    /** 主开关；子开关（走路/移动…）由执行层各自判断 */
    fun enabled(): Boolean = Config.smartControlEnabled

    fun poll(): Decision? {
        val d = pending.getAndSet(null) ?: return null
        val age = System.currentTimeMillis() - d.atMs
        val limit = if (d.action == Action.CLICK) STALE_CLICK_MS else STALE_MOVE_MS
        if (age > limit) {
            Logx.i(" 智能操控：判断来晚了 ${age}ms（超 ${limit}ms），作废（${d.action}）")
            return null
        }
        return d
    }

    fun reset() {
        pending.set(null)
        lastSig = ""
        lastDecision = null
    }

    /**
     * 是否值得问一次。返回 false 就不调用（省 API、省时间）。
     * 触发条件：开关开着 + 不在熔断 + 不在飞行中 + 间隔够 + 对话内容变了。
     */
    fun shouldAsk(chat: List<Pair<String, String>>): Boolean {
        if (!enabled()) return false
        if (inFlight) return false
        if (System.currentTimeMillis() < disabledUntil) return false
        if (chat.isEmpty()) return false
        val now = System.currentTimeMillis()
        if (now - lastAsk < gapMs) return false
        val sig = chat.takeLast(4).joinToString("|") { "${it.first}>${it.second}" }
        if (sig == lastSig) return false
        lastSig = sig
        lastAsk = now
        return true
    }

    /**
     * 问一次。**在后台线程调用**（Http.postJson 是阻塞的）。
     */
    fun ask(
        chat: List<Pair<String, String>>,
        selfState: String,
        recentActions: String
    ) {
        if (inFlight) return
        lastChat = chat
        lastChatJoined = chat.joinToString(" ") { it.second }
        inFlight = true
        try {
            val url = DeepSeekClient.llmBase().trimEnd('/') + "/chat/completions"
            val model = DeepSeekClient.llmModel(false)
            val body = JSONObject()
                .put("model", model)
                .put("messages", messages(chat, selfState, recentActions))
                .put("max_tokens", 24)
                .put("temperature", 0.0)
                .put("stream", false)
            DeepSeekClient.applyOpenAIReasoningCompat(body, DeepSeekClient.llmBase(), model)
            when (Config.thinkingMode(DeepSeekClient.llmBase(), model)) {
                Config.ThinkingMode.THINKING_OBJ ->
                    body.put("thinking", JSONObject().put("type", "disabled"))
                Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
                Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "low")
                Config.ThinkingMode.NONE -> {}
            }
            val t0 = System.currentTimeMillis()
            // 用户 12-06：**不要思考很久** —— 2 秒拿不到就当没判（宁可不动，也不拖住主循环）
            val resp = Http.postJson(url, body.toString(), DeepSeekClient.llmKey(),
                readTimeout = READ_TIMEOUT_MS)
            val ms = System.currentTimeMillis() - t0
            val out = JSONObject(resp).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message")
                .optString("content").trim()
            val d = parse(out, ms)
            Logx.i(" 智能操控输入：${chat.takeLast(2).joinToString("／") { it.second.take(12) }}｜状态=${
                selfState.take(24)}")
            pending.set(d)
            lastDecision = d
            fails = 0
            // 慢 → 拉长间隔（最多 4 秒）；快 → 回到 1.2 秒
            gapMs = if (ms > 1500) (gapMs + 500).coerceAtMost(3000) else MIN_GAP_MS
            Logx.ai(" 智能操控：${d.action}｜${d.reason}｜${ms}ms" + if (ms > 1500) "（慢）" else "")
        } catch (e: Throwable) {
            fails += 1
            val to = e.message?.contains("timeout", true) == true ||
                e.message?.contains("Timed out", true) == true
            if (to || fails >= FAIL_LIMIT) {
                if (fails >= FAIL_LIMIT) {
                    disabledUntil = System.currentTimeMillis() + COOLDOWN_MS
                    fails = 0
                    Logx.err("智能操控：连续失败，暂停判断 60 秒（不影响其它功能）")
                }
            }
            Logx.i(" 智能操控：本次未判断（${e.message?.take(40)}）")
        } finally {
            inFlight = false
        }
    }

    /**
     * 走路途中"叫醒"AI —— 只在三种异常时用：走不动了 / 目标丢了 / 对方又说话了。
     * 和 ask 的区别：没有新对话也能问（复用上一次的对话内容），2.5 秒内最多一次。
     */
    fun nudge(state: String, reason: String) {
        if (!enabled() || inFlight) return
        val now = System.currentTimeMillis()
        if (now - lastNudge < 2500) return
        lastNudge = now
        val chat = lastChat
        Thread { ask(chat, state, reason) }.start()
    }

    private fun messages(
        chat: List<Pair<String, String>>,
        selfState: String,
        recentActions: String
    ): JSONArray {
        val sys = """
            你是鲸宝，一个在《光遇》里陪人玩的操作者。你在看对话，决定**此刻要不要移动、去什么目标**。

            【输出格式】只输出一行，用竖线分隔三段，不要解释、不要标点：
                动作|目标key|自由描述
            例：
                跟过去|gate_wasteland|
                跟过去||左边那棵大树底下
                点击|jump|
                点击||那个发红光的石头
                不动||
                暂停||

            【动作】四选一
                不动   继续做现在的事（闲聊、对方就在身边、没明确叫你去）
                跟过去 朝目标走过去
                点击   点一下目标（对方说"点一下这个/按一下那个/戳它"时用）
                暂停   正在走，但现在该停（对方改口、你已经在身边、被挡住多次走不动）

            【目标key】从下面的类目表里选；**表里有就用 key（精确、快），没有就留空**
            ${ClassCatalog.promptBlock()}

            【判断依据】
              - **邀请/催促你来** → 跟过去。包括问句形式：
                "你可以过来吗"、"你能来一下吗"、"过来一下嘛"、"来我这儿"、"你人呢"、"怎么还不来"
                这些**都算明确叫你去**，不要因为带问号就保守判不动
              - 只有纯闲聊/感叹/对别人说的话才不算
              - 对话里提到具体目标（"去墓土""点蜡烛""找小黑"）→ 必须填 key
              - 提到表里没有的东西（"大树""那个高台"）→ key 留空，自由描述里写清是哪个
              - 同时有好几个同类目标时（比如四扇门），自由描述里要写清**哪一个**（颜色/左右/远近）
              - **看不到人也要跟**：状态写"周围有 0 个玩家"只是检测器没看到（人可能太远/被挡），
                不代表没人叫你。对话里有人叫你过去 → 照样选跟过去，后面用气泡/文字定位
              - **你嘴上答应过 ≠ 已经走过去**：回复只是说话。状态写"你站着没动"时就必须选跟过去
              - **「点击」只在对方明确说"点/按/戳/摸一下"时用**；其余要去某个地方的，
                不管说的是门、蜡烛还是人，一律用「跟过去」（先走到那，再交互）
              - 宁可不动，也不要乱走
        """.trimIndent()
        val usr = buildString {
            append("【你现在的状态】").append(selfState).append('\n')
            if (recentActions.isNotBlank()) append("【你最近的动作】").append(recentActions).append('\n')
            append("【最近的对话】\n")
            chat.takeLast(6).forEach { (who, text) ->
                append(who).append("：").append(text).append('\n')
            }
            append("只输出：不动 / 跟过去 / 暂停")
        }
        return JSONArray()
            .put(JSONObject().put("role", "system").put("content", sys))
            .put(JSONObject().put("role", "user").put("content", usr))
    }

    private fun parse(raw: String, ms: Long): Decision {
        val parts = raw.split('|', '｜').map { it.trim() }
        val head = (parts.getOrNull(0) ?: raw).replace("\\s".toRegex(), "")

        val act = when {
            head.contains("点击") || head.contains("点一下") || head.contains("CLICK") -> Action.CLICK
            head.contains("跟过去") || head.contains("过去") || head.contains("FOLLOW") -> Action.FOLLOW
            head.contains("暂停") || head.contains("停") || head.contains("PAUSE") -> Action.PAUSE
            else -> Action.STAY
        }

        // key：先认类目表的原名，再把中文名兜底翻译
        val rawKind = parts.getOrNull(1)?.trim().orEmpty()
        val kind = when {
            rawKind.isBlank() -> ""
            ClassCatalog.isValid(rawKind) -> rawKind
            else -> ClassCatalog.keyOfCn(rawKind) ?: ""
        }
        val hint = parts.getOrNull(2)?.trim().orEmpty()

        val why = buildString {
            append(when (act) {
                Action.FOLLOW -> "对话里有人叫过去"
                Action.CLICK -> "对方要求点一下"
                Action.PAUSE -> "当前该停下"
                Action.STAY -> "不需要移动"
            })
            if (kind.isNotBlank()) append("，目标=").append(kind)
            if (hint.isNotBlank()) append("，描述=").append(hint.take(20))
        }
        return Decision(act, why, raw.take(60), ms, System.currentTimeMillis(), kind, hint)
    }
}
