package com.skyai.assistant.net

import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * v8.18g65 传话层（ChatJudge）——OCR 与「回复 AI」之间的语义质检层。
 *
 * 背景：规则层（词典/子串/LCS/长度/置信度/连拍投票）只能拦"已知的错"，
 * OCR 会不断读错成新的、看起来合法的词（暴十→暮土、上刀→上号、麻辣→麻辣烫），
 * 规则永远追不上。传话层用 LLM 做语义级判断，解决三件事：
 *   1) 垃圾识别：残影/半截/乱序碎片 → 不回（规则层靠相似度猜，经常漏）
 *   2) 错字补全：结合【光遇常用词表】+ 上下文，最多改 1~2 字（补尾字也算）
 *   3) 说话人推断：光遇聊天没有昵称，靠语气/话题连续性判断是谁说的
 *
 * 设计要点（模型无关，弱模型/自定义厂商也能用）：
 *   - 复用 DeepSeekClient 的厂商路由（同一套 base/key/model + 兼容参数）
 *   - 输出用**宽松行格式**而非严格 JSON（弱模型最容易在 JSON 上崩），解析失败一律放行
 *   - max_tokens 400（给弱模型冗余）、temperature 0（确定性）、超时 4s
 *   - 任何异常/超时/解析失败 → 返回"正常+不补全"，绝不阻断回复
 *   - 判断结果**只在本地消费**，不喂给回复 AI（减少回复 AI 的输入噪声）
 */
object ChatJudge {

    data class Verdict(
        val garbage: Boolean,      // 是否垃圾（残影/碎片/无逻辑）
        val speaker: String,       // 玩家A / 玩家B / 未知
        val fixed: String,         // 纠错后文本（无则空串）
        val raw: String,           // 模型原始输出（日志排查用）
        val pronounBroken: Boolean = false,  // v8.19g265：补全被人称保险丝作废（原文人称可疑）
        // v8.19g283：**AI 从多帧候选里挑中的那条**（用户 2026-10-23 要求"让传话层也做判断"）——
        // 空串 = AI 认为"待判断"那条就是对的（或没给候选）。
        // 用它替代"本地择众"选主体：本地规则再多也不如一次语言理解准确。
        val selected: String = ""
    )

    /** 同一文本被判垃圾的次数——第 2 次起放行（对方真在催，不能一直装死） */
    private val garbageCount = ConcurrentHashMap<String, Int>()

    /** v8.18g83：传话层熔断——连续超时/异常 ≥3 次就停用 10 分钟。
     *  防止慢供应商（中转/未适配思考的厂商）让**每条消息都白等 4 秒**：
     *  熔断期间传话层直接跳过（消息不过筛直接进回复 AI），恢复后自动重试 */
    @Volatile private var consecutiveTimeouts = 0
    @Volatile private var judgeDisabledUntil = 0L

    private fun judgeEnabled(): Boolean {
        if (System.currentTimeMillis() < judgeDisabledUntil) return false
        return true
    }

    private fun onJudgeResult(timedOut: Boolean) {
        if (timedOut) {
            val n = consecutiveTimeouts + 1
            consecutiveTimeouts = n
            if (n >= 3) {
                judgeDisabledUntil = System.currentTimeMillis() + 10 * 60_000L
                consecutiveTimeouts = 0
                Logx.i(" 传话层连续 $n 次超时，熔断停用 10 分钟（期间消息直接进回复 AI）")
            }
        } else {
            consecutiveTimeouts = 0
        }
    }

    /** 光遇名词表——**知识基础**（不是错字映射表）：让 AI 知道光遇里有哪些真实存在的地名/生物/物品/玩法，
     *  好在遇到错字时自己推理"这句最像名词表里的哪一个"（形近/音近）。 */
    private val SKY_TERMS = listOf(
        // 地图（全）
        "晨岛", "云野", "雨林", "霞谷", "暮土", "禁阁", "暴风眼", "伊甸", "遇境", "云巢",
        "圆梦村", "办公室", "圣岛", "方舟", "千鸟城", "密林", "遗迹", "云野大厅", "暮土大厅",
        "雨林神殿", "霞谷滑冰场", "禁阁图书馆", "暴风眼入口", "云野圣岛",
        // 生物/怪物
        "冥龙", "螃蟹", "皮皮虾", "白鸟", "蝴蝶", "水母", "光之子",
        // 物品/资源
        "蜡烛", "白蜡烛", "季节蜡烛", "爱心", "光翼", "先祖", "魔法", "斗篷", "季卡", "礼包",
        // 玩法/术语
        "献祭", "复刻", "跑图", "串线", "养老", "挂机", "点火", "牵手", "坐下", "背背", "磕头",
        "打卡", "传送", "季节任务", "每日任务", "升华", "烧蜡烛", "牵手飞行",
        // 称呼
        "大佬", "萌新", "崽崽", "监护人",
        // 日常聊天高频词
        "睡不着", "失眠", "外卖", "夜宵", "麻辣烫", "黄焖鸡", "吃饭", "几点", "早上好", "晚上好",
        "喜欢你", "爱你", "想你", "名字", "几岁", "多大", "干嘛", "在吗", "上班", "上学", "视频", "照片",
        "手机", "微信", "睡觉", "困了", "醒了", "回来", "等等", "再见", "晚安", "早安",
        "游戏", "到家", "洗澡", "电影", "衣服", "开心", "好吃", "打游戏", "羽毛球", "打电话", "上线"
    )

    /**
     * @param text        OCR 读到的待判断文本
     * @param recentLines 最近若干条对话（"对方: xxx" / "我: xxx"）
     * @param scene       当前场景一句话描述
     * @param otherReads  同一句气泡的其它连拍读法（多帧识别结果，供模型参照共识——最有价值的证据）
     */
    fun judge(
        text: String,
        recentLines: List<String>,
        scene: String,
        otherReads: List<String> = emptyList(),
        ownRecent: List<String> = emptyList()   // v8.19g283：AI 自己刚说过的话（判断候选里哪条是自己说的）
    ): Verdict? {
        // v8.18g83：熔断期间直接跳过（不调用、不计时，消息原样进回复 AI）
        if (!judgeEnabled()) return null
        return try {
            val url = DeepSeekClient.llmBase().trimEnd('/') + "/chat/completions"
            val model = DeepSeekClient.llmModel(false)   // 传话层用非思考档，快
            val body = JSONObject()
                .put("model", model)
                .put("messages", buildMessages(text, recentLines, scene, otherReads, ownRecent))
                // v8.19g284：400 → **160**（用户 2026-10-23：会话场景必须高速，只许比原来慢一点点）——
                // 四行输出实际只需 40~60 token；max_tokens 是**硬上限**，模型啰嗦时会在 400 内
                // 多写（含解释/多余行），输出 token 逐个生成 ⇒ 直接拖长延迟。
                // 160 足够四行 + 一句较长补全，又能强制它"说完就停"。
                .put("max_tokens", 160)
                .put("stream", false)
            // v8.18g80：seed 仅在已知支持的服务商注入——第三方中转常校验参数集合，多一个未知参数就 400
            val base = DeepSeekClient.llmBase()
            if (listOf("deepseek", "openai", "dashscope", "bigmodel", "volces", "moonshot", "siliconflow")
                    .any { base.contains(it) }) {
                body.put("seed", 42)         // 固定种子提升判定稳定性（实测同 prompt 连跑 2 次结果一致）
            }
            DeepSeekClient.applyOpenAIReasoningCompat(body, base, model)   // v8.19g278：GPT-5.6 系参数兼容
            // v8.18g88：传话层判断任务永远关思考（要快）——按厂商能力表统一注入，
            // 替换此前逐家硬编码（deepseek/volces/dashscope）；NONE 家不发参数（可能慢→熔断兜底）
            when (Config.thinkingMode(base, model)) {
                Config.ThinkingMode.THINKING_OBJ ->
                    body.put("thinking", JSONObject().put("type", "disabled"))
                Config.ThinkingMode.ENABLE_THINKING ->
                    body.put("enable_thinking", false)
                Config.ThinkingMode.REASONING_EFFORT ->
                    body.put("reasoning_effort", "low")   // v8.19g277：K3 系传话层要快 → 最低档
                Config.ThinkingMode.NONE -> {}
            }
            // v8.18g75：超时 4s（用户拍板——8s 让偶发慢请求拖长回复延迟；
            // 超时走兜底放行，代价只是这一条不过滤，可接受）
            // v8.19g284：**加耗时日志**（用户 2026-10-23 要求"只许比原来慢一点点"）——
            // 没有实测就没法证明"没变慢"，以前全靠我估。同时打出请求体大小与候选数。
            val t0 = System.currentTimeMillis()
            val reqBody = body.toString()
            val resp = Http.postJson(url, reqBody, DeepSeekClient.llmKey(), readTimeout = 4000)
            Logx.i(" 传话层耗时 ${System.currentTimeMillis() - t0}ms｜请求 ${reqBody.length} 字节｜候选 ${otherReads.size} 条")
            val out = JSONObject(resp)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .optString("content")
                .trim()
            onJudgeResult(false)
            parse(out, text, model)
        } catch (e: Throwable) {
            // v8.18g83：超时/异常计数——连续 3 次触发熔断（停用 10 分钟，防止每条消息白等 4s）
            onJudgeResult(e.message?.contains("timeout", true) == true ||
                e.message?.contains("Timed out", true) == true)
            Logx.i(" 传话层异常，放行：$text（${e.message}）")
            Verdict(garbage = false, speaker = "未知", fixed = "", raw = "")
        }
    }

    private fun buildMessages(
        text: String,
        recentLines: List<String>,
        scene: String,
        otherReads: List<String>,
        ownRecent: List<String> = emptyList()
    ): JSONArray {
        val sys = buildString {
            append("你是《光·遇》聊天文字的语义还原器。游戏内聊天由 OCR 识别，每个识别版本往往都带错字（形近字、丢笔画）。")
            append("你的核心职责是：用中文语感和上下文，推断出对方真正想说的那句话——不是照抄错字、不是比对版本，")
            append("而是自己思考出正确原句。")
            append("\n\n【推断依据（优先级）】")
            append("\n1. 中文语感——哪句在中文里成立、像聊天口气，就是它（例：聊天里没人用\"尔\"当主语→必是\"你\"）。")
            append("\n2. 光遇名词表——这句里的可疑字最像名词表里的哪个（形近/音近），见下方【纠错方法】。")
            append("\n3. 上下文——对方在聊什么话题。")
            // v8.19g284：**只在有多个候选时才拼"帧数/选主体"这两段**（用户 2026-10-23：会话必须高速）——
            // 读法一致时（候选只有 1 条）这两段完全用不上，白占约 200 字 ≈ 80~100ms ✗
            // 拆开后：一致场景走短 prompt（更快），分歧场景才带全量信息（更准）
            if (otherReads.size > 1) {
                append("\n4. **OCR 多帧读法的帧数**——同一句被读到越多帧越可信（写作「X×3」= 3 帧都读成 X）。")
                append("**帧数比\"谁排第一\"更硬**：首读只代表最早抓到那帧。若待判断只 1 帧、别的读法 ≥2 帧")
                append("且中文通顺贴上下文 ⇒ **补全写多帧那条**。各读法都 1 帧或拿不准 ⇒ 按原文还原，别凭空换句。")
                append(" 但帧数不绝对：多帧那条明显不通、与上下文无关时，仍以语感为准。")
            }
            append("\n\n【光遇名词表（你的知识储备，用来推理错字）】").append(SKY_TERMS.joinToString("、"))
            append("\n\n【纠错方法（自己推理，不要等对照表）】")
            append("\n先把名词表在心里过一遍，再看这句话里的可疑字最像名词表里的哪一个（形近/音近），给出还原。")
            append("\n例：\"云山\"——光遇没有云山，但有\"云野\"（形近）→ 云野；")
            append("\"莫龙多\"——光遇没有莫龙，但有\"冥龙\"（冥/莫形近）→ 冥龙多；")
            append("\"暮十\"——形近\"暮土\"（十/土）→ 暮土；\"聊大\"→聊天。")
            append("\n下面的对照表只是**已确认过的常见例子，不是完整清单**——名词表里任何词都可能被读错，你要自己判断。")
            append("\n【常见误读举例】暮土←暴十/暴士/暮十、暴风眼←暴、云野←云山、冥龙←莫龙、遇境←偶境、")
            append("聊天←聊夫/聊关/聊大、上号←上刀、睡不着←睡不看、你喜欢←尔喜欢、爱心←受心、先祖←先袓、")
            append("蜡烛←蜡独、外卖←外买、牵手←半手、霞谷←霞古")
            append("\n\n【系统消息（直接判垃圾）】")
            append("好友上线提示是游戏系统消息，不是真人说的话，**一律判垃圾**：")
            append("\"金上线了！\"\"抖音随机，上线了！\"\"XX上线了！\"（第三人称名字+上线了）。")
            append("注意区分：真人自己说\"我也上线了\"\"我刚上线\"是正常消息，不要判垃圾。")
            append("\n\n【输出规则】")
            append("\n1. 判断（唯一标准：能否还原成一句**正常聊天会说的话**）：")
            append("\n   - 正常 = 能还原出通顺人话，无论错多少个字——OCR 可能连续多个字都读错")
            append("（\"我们天暴木吧\"=「我们去暮土吧」，去→天、暮→暴、土→木 三个字全形近——还原后是正常的聊天句子）。")
            append("\n   - 垃圾 = 还原之后**仍然不像真人聊天会说的话**：\"三步道\"\"哦米西哦\"\"你达儿入定\"")
            append("（就算勉强猜出个别字，整句也不是聊天口气）、纯碎片（\"，我嗯\"）、乱码（\"鑫囊囊囊\"）、")
            append("拼音残留（\"啊士大夫撒\"）、读回的屏幕残影、系统消息（\"XX上线了！\"）。")
            append("\n   - **承接上文优先（最重要）**：消息只要与最近对话的话题连贯——哪怕省略主语、")
            append("是短句、问句、感叹——就是正常接话，不是垃圾。例：上文聊「串线了吧」，对方回「串线了吗」")
            append("或「下雨」都是正常接话；上文报 bug「椅子放下不显示」，对方补一句「不显示」也是接话。")
            append("判垃圾必须同时满足：还原不出通顺人话 **且** 与上文话题完全无关。")
            append("\n     ①还原后的句子，是正常人聊天会说的吗？（像「我们去暮土吧」就是；")
            append("「你那儿入定」「三步道」就算勉强猜出字，也不是聊天口气）")
            append("\n     ②**意图测试**：说话人想表达什么？能说出明确意图（打招呼/提问/邀约/陈述/回应）")
            append("才是正常；说不出意图、或只是声响/重复/无信息量的串（\"嗯啊的\"\"那个那个那个\"\"啊吧啊吧\"\"地天上\"）")
            append("就是垃圾——**对方正在正常聊天时突然蹦出与话题完全无关的声响串，几乎都是 OCR 误读**。")
            append("\n   - 两问都过 → 正常；②不过 → 垃圾；①拿不准 → 倾向正常（错了对方会纠正，静默会让对方干等）。")
            append("\n2. 补全：给出还原后的完整原话。每个改动都要有依据（形近/音近/名词表/上下文），")
            append("还原结果必须在中文里通顺；不确定时给出最可能的还原（错了对方会纠正，比不回好）。")
            append("\n   - **忠实原文**：还原只修错字和补缺字，保持原文的语序和结构——不要把原文改写成上文出现过的句子")
            append("（上文只是参考，不是答案）。例：上文有\"谁想你了\"时，\"为什么是想\"也不能还原成\"谁想你了\"——")
            append("按原文的字序和结构还原（可能是\"为什么是想我了\"或其他，挑最像聊天口气的一个）。")
            append("\n   例：\"尔喜欢我吗\"→\"你喜欢我吗\"；\"我们天暴木吧\"→\"我们去暮土吧\"；")
            append("\"我吃了麻辣\"→\"我吃了麻辣烫\"；\"睡增了吧\"→\"睡懵了吧\"")
            append("\n   - **人称代词绝对不许改**：原文的「我/你/他/她/咱/您」必须原样保留，一个都不能换。")
            append("\n     反例：原文「我穿的什么颜色」→ 补全「你穿的什么颜色」是**错的**（把说话人视角反转了，")
            append("会让回复 AI 以为在问它自己）；正例：原文「我穿的什么颜色」→ 补全仍是「我穿的什么颜色」。")
            append("\n3. 说话人：玩家A/玩家B/未知，没线索写未知。")
            if (otherReads.size > 1) {
                append("\n\n【选主体（先做这一步）】")
                append("\n多个读法里只有一条是对方刚说的，其余可能是：自己的话（见【我刚说过的话】）、1 字碎片、旧残影。")
            append("\n从候选+待判断里挑最像完整一句的写进 选中=；1 字不选、与自己话相似的不选、帧数多优先；")
            append("待判断就是最好的 ⇒ 写 选中=无。补全= 是对选中那条的纠错（选中=无 时对待判断纠错）。")
            append("\n 帧数多的也可能是**挂屏的旧气泡**（说过的话会留在屏上被反复读到）——")
            append("若某条出现在【最近对话】里（说明已回复过），或待判断与【我刚说过的话】只差 1 个字，")
            append("⇒ 那是读回残影，不是新消息：待判断判垃圾、选中=无。")
                append("\n\n【输出格式】严格四行：")
                append("\n判断=正常")
                append("\n说话人=玩家A")
                append("\n选中=无")
                append("\n补全=无")
            } else {
                append("\n\n【输出格式】严格三行：")
                append("\n判断=正常")
                append("\n说话人=玩家A")
                append("\n补全=无")
            }
        }
        val user = buildString {
            append("【场景】").append(scene.ifBlank { "光遇游戏内" })
            if (otherReads.size > 1) {
                append("\n【OCR 多帧读法（×N = 被 N 帧读成这个样子，帧数越多越可信）】")
                    .append(otherReads.joinToString(" / "))
            }
            // v8.19g283：把 AI 自己刚发过的话给它看 —— 它才能排掉"候选里那句是自己说的"
            // v8.19g284：**只在有多个候选时传**（没有候选就不用挑主体，省 60 字 ≈ 省 30~40ms）；
            //             5 句 → 3 句（挑主体只需最近的，"我刚说过的话"越新越相关）
            if (otherReads.size > 1 && ownRecent.isNotEmpty()) {
                append("\n【我刚说过的话（AI 自己发的，绝不能当对方消息）】")
                    .append(ownRecent.takeLast(3).joinToString(" / "))
            }
            // v8.19g284：8 → 6 条（上下文够用即可，输入减约 50 字）
            append("\n【最近对话】\n").append(recentLines.takeLast(6).joinToString("\n").ifBlank { "（无）" })
            append("\n【待判断（本地首选，不一定是最好的一条）】").append(text)
        }
        return JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", sys))
            put(JSONObject().put("role", "user").put("content", user))
        }
    }

    /** v8.19g253：人称代词集合（用于保险丝：补全不得改动人称） */
    private val PRONOUNS = listOf("我", "你", "您", "他", "她", "咱", "俺")

    private fun samePronouns(a: String, b: String): Boolean {
        fun setOf(s: String) = PRONOUNS.filter { s.contains(it) }.toSet()
        return setOf(a) == setOf(b)
    }

    /** 宽松解析：行首关键字匹配，格式不合规一律按"正常+不补全"放行 */
    private fun parse(out: String, original: String, model: String): Verdict {
        var garbage = false
        var speaker = "未知"
        var fixed = ""
        var pronounBroken = false
        var selected = ""      // v8.19g283：AI 从候选里挑中的那条
        for (line in out.lines()) {
            val t = line.trim()
            if (t.startsWith("判断")) {
                garbage = t.contains("垃圾")
            } else if (t.startsWith("选中")) {
                // v8.19g283：AI 挑的主体。**必须 ≥2 字**（单字碎片当不了消息，与本地 g277 同一条铁律），
                // 且不能是"无"。解析不出就留空 ⇒ 下游回退到本地择众结果 ✓
                // v8.19g285：**剥掉「×N」帧数后缀** —— 实弹 02:40:04：AI 选中「你怎么这么聪明？×3」，
                // 若照抄会把"×3"带进消息文本 ✗（×N 是给 AI 看的元信息，不是消息内容）
                val v = t.substringAfter("=").trim().removeSuffix("。").trim()
                    .replace(Regex("×\\d+$"), "").trim()
                if (v.length >= 2 && v != "无" && !v.contains("无")) selected = v
            } else if (t.startsWith("说话人")) {
                val v = t.substringAfter("=").trim()
                speaker = when {
                    v.startsWith("玩家A") -> "玩家A"
                    v.startsWith("玩家B") -> "玩家B"
                    else -> "未知"
                }
            } else if (t.startsWith("补全")) {
                val v = t.substringAfter("=").trim()
                    .removeSuffix("。").trim()
                if (v.isNotBlank() && v != "无" && v != original) {
                    // v8.19g253：**人称代词保险丝** —— 补全只要动了代词就整条作废（用原文）。
                    // 实弹 2026-10-09：原文「我穿的什么颜色的衣服」被补成「你穿的什么颜色的衣服」
                    // → 回复 AI 当作在问它自己 → 答成它自己的颜色（黑）✗
                    if (samePronouns(v, original)) {
                        fixed = v
                    } else {
                        // v8.19g265：作废的同时**标记可疑** —— 补全会改人称，通常意味着原文本身
                        // 已经读乱（实弹 22:32：原文「尔目他看你是什么颜色呀」补全「你自己看…」），
                        // 这时拿未纠错的原文硬回会答出"他看我？这我哪知道"这种莫名其妙的话 ✗
                        pronounBroken = true
                        Logx.i(" 传话层：补全改动了人称代词 → 作废并标记可疑｜原文：$original｜补全：$v")
                    }
                }
            }
        }
        // 同一文本第 2 次被判垃圾 → 放行（对方可能真在催，不能一直装死）
        var repeated = false
        if (garbage) {
            val n = garbageCount.merge(normKey(original), 1) { a, b -> a + b } ?: 1
            repeated = n >= 2
            if (repeated) {
                garbage = false
                Logx.i(" 传话层：同一内容第 $n 次判垃圾 → 放行（对方可能在催）")
            }
        }
        Logx.i(" 传话层[$model]：${if (garbage) "垃圾" else "正常"}｜说话人=$speaker" +
            "｜选中=${selected.ifBlank { "（用本地首选）" }}｜补全=${fixed.ifBlank { "无" }}｜原文：$original")
        return Verdict(garbage, speaker, fixed, out, pronounBroken, selected)
    }

    private fun normKey(t: String) = t.filter { it.isLetterOrDigit() }.take(24)
}
