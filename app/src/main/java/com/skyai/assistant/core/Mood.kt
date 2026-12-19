package com.skyai.assistant.core

import java.util.Calendar

/**
 * v8.19g136 鲸宝的「当前状态」（心情/精神）—— 活人感的一部分。
 *
 * 【为什么要有它】
 * 之前无论白天黑夜、无论聊了什么，回复永远是同一个温和调子 —— 这是"人机感"的一大来源。
 * 真人是有状态的：有时精神、有时困、有时懒得说话、有时特别想聊。
 * 人设里早就写了"可以开心、可以无奈、可以害羞、可以犯困"，缺的只是"现在具体是哪一种"。
 *
 * 【时段权重依据：真实作息数据，不是拍的】
 * 来源：《2025中国睡眠健康研究白皮书》（中国睡眠研究会，15 万+ 志愿者可穿戴设备数据）
 *  · 平均**上床**时间 22:04；平均**入睡** 23:15~00:18，**零点后入睡人群已超半数**
 *  · 平均**起床** 6:38~6:40；大学生 32% 早上 9 点后才醒
 *  · **72% 的人午睡超 30 分钟**（较去年 +9%）
 * 据此刻画六段：凌晨最困（入睡高峰刚过）、上午精神（起床后）、
 * 午间犯困（饭后+午睡习惯）、**下午恢复（工作学习时段，不是困倦高峰）**、
 * 傍晚活跃（下班后）、晚上准备睡。
 *
 * 【核心原则：有倾向，但不锁死】
 *   ① "凌晨困的概率得高一点"（用户要求 60%）
 *   ② "不要固定凌晨就一定会是困"（所以仍有 40% 是别的）
 * 标志状态占 12%~60%，**每个时段 30 个状态全部可达**。
 *
 * 【五版演进记录（别重蹈）】
 *   v1：凌晨低能量类 56%      → 被否：换个方式做"凌晨=低能量"
 *   v2：压到"困只剩 1/6"      → 被否：倾向没了，随机退化成均匀
 *   v3：标志状态 ~25%         → 被否：要 60% 这种强倾向
 *   v4：凌晨 60%/上午<15%     → 被否：下午也变成 43% 困，与真实作息不符
 *   v5（本版）：按真实作息数据重划时段并重算权重
 *
 * 【关键边界：只改语气，不改态度】
 * 状态再差也不能冷暴力、不能不搭理人 —— 每个状态的 hint 都写死了这条底线。
 * 人设里"不过度热情、不过度冷淡"照旧守着。
 */
object Mood {

    /** 一个状态：名字 + 「这个状态下该怎么说话」的提示 + 在本类里的权重。
     *  @param canSay **真人会不会这么说自己**（用户 2026-09-18 定的判断标准）。
     *  true（如"有点困""有点累"）→ 注入状态名，允许自然说出来；
     *  false（如"发呆""心不在焉"——没人这么介绍自己）→ **连名字都不注入**，只给行为化语气。 */
    data class S(val name: String, val hint: String, val wInCat: Int, val canSay: Boolean = true)

    /** 状态类别：名称 + 成员。 */
    private data class Cat(val name: String, val members: List<S>)

    /**
     * 六个时段 × 五类的权重表。
     * 时段顺序（按真实作息划分）：
     *   0=凌晨(0-5) 1=上午(6-11) 2=午间(12-14) 3=下午(15-17) 4=傍晚(18-21) 5=晚上(22-23)
     *
     * 读法（凌晨为例）：低能量 84、高能量 5、中性 7、涣散 2、其它 2
     * → 凌晨约 84% 落在低能量类，但仍有约 16% 是别的（可能精神、可能发呆、可能想聊天）。
     * 每列的 5 个数合计都是 100，**权重直接就是百分比**。
     *
     * v8.18g147 重新配平（用户 2026-09-18：**积极要明显多于消极**）：
     * 旧表全天实测 积极 44.0% ／ 消极 46.6%（消极略胜），且「有点困」独占 **26.1%** 的时间。
     * 用户原话：「晚上犯困是正常的概率，但是想静静这种感觉明显高于正常、心情不错，
     * 我觉得大多数情况下这种积极的应该远高于负面的」。
     * 新表：**积极 55.9% ／ 消极 33.8% ／ 中性 10.3%**。
     * 原则：① **凌晨不动**（84，仍是用户当初要的"凌晨 60% 困"；它是 6 小时，独占全天 15 个百分点，
     * 要再压困只能动这里）② 午间 50→14（原来一半时间犯困太夸张）
     * ③ 上午/下午/傍晚 高能量拉到 76~82 ④ 涣散（发呆/走神类）整体压到 3.5%。
     */
    private val CAT_W: List<Pair<String, IntArray>> = listOf(
        "低能量" to intArrayOf(84,  4, 14,  4,  4, 22),
        "高能量" to intArrayOf( 5, 82, 40, 78, 76, 50),
        "中性"   to intArrayOf( 7, 12, 28, 12, 12, 18),
        "涣散"   to intArrayOf( 2,  1, 10,  3,  4,  6),
        "其它"   to intArrayOf( 2,  1,  8,  3,  4,  4)
    )

    /**
     * 30 个状态，分 5 类。类内权重决定"同类里谁更容易出现"。
     * 全部不涉及现实生活 —— 人设【十九】明令"不要主动编造自己的生活"
     * （不能说"我刚吃完饭""我在加班"这类）。
     *
     * v8.18g145：**状态按「真人会不会这么说自己」分两类**（用户 2026-09-18 定的标准，
     * 原话：「有点困说出来确实没问题，但是发呆说出来不是很奇怪吗，其它类似」）：
     *  · canSay=true（18 个）——真人会这么说 → 注入状态名，允许自然说出来：
     *     有点困/很困/刚睡醒/有点累/懒得说话/提不起劲/精神/兴致高/心情不错/有点小得意/
     *     想聊天/好奇/认真/想安静待着/有点无聊/有点低落/不好意思/有点在意
     *  · canSay=false（12 个）——说出来很怪（没人会说"我在发呆""我心不在焉""我很正常"）→
     *     **连状态名都不注入**，只注入行为化的语气 hint，且 hint 里也不留状态词：
     *     发呆/昏昏欲睡/懒洋洋/放空/热情/平静/随和/正常/走神/心不在焉/若有所思/想逗对方
     *     （走神/若有所思 的 hint 里保留了真人真会说的口头语“刚没注意”“在想点事”作为出口）
     * 沿革：g143 把状态词一刀切删光 → 用户判负优化（「困的确可以说出来」）；
     *      g144 全部回滚；g145 = 按可说性分类，两头都要。
     */
    private val CATS: List<Cat> = listOf(
        // 类内合计 46 →「有点困」占 71.7%：凌晨 84% × 71.7% ≈ 60%（用户要求的目标值）
        Cat("低能量", listOf(
            S("有点困", "回话比平时短一点、慢一点，别太热情，可以有点懒懒的", 33),
            S("很困", "困得厉害，回复更短、更慢，可以带点迷糊；但对方问话还是要答", 2),
            S("昏昏欲睡", "回复很简短，反应慢半拍，可以带点迷糊；对方问话还是要答", 2, canSay = false),
            S("刚睡醒", "刚醒，还有点迷糊，回复慢一点、短一点，可以带点没睡醒的感觉", 2),
            S("有点累", "有点累（不一定是困），回话短一些、别太起劲，但别显得不理人", 2),
            S("懒洋洋", "回复很短，不主动找话题（但不等于不理人）", 2, canSay = false),
            S("放空", "回话很随性、很短，别想太多、别主动展开", 1, canSay = false),
            S("懒得说话", "不想多说话，回复尽量短；但对方问你话，要正常答，不能晾着", 1),
            S("提不起劲", "情绪有点平，话少一点；但不要冷淡、不要阴阳，别人逗你就顺着", 1)
        )),
        // 类内合计 21 →「精神」占 33.3%
        Cat("高能量", listOf(
            S("精神", "比平时有活力，接话快，可以多用短句和语气词", 7),
            S("兴致高", "兴致不错，愿意多说两句，可以顺着话题展开一点点", 2),
            S("心情不错", "心情好，语气轻松，可以开玩笑、可以多接一句", 3),
            S("有点小得意", "有点小得意，可以稍微俏皮一下，但别过头", 2),
            S("想聊天", "比平时主动一点，接话时多问半句，别让话头掉地上", 2),
            S("好奇", "对对方说的话感兴趣，可以多问一句细节", 2),
            S("热情", "回应比平时热络一些，积极一点，但别过头", 1, canSay = false),
            S("认真", "认真听对方说，回复稍微走心一点，别敷衍", 2)
        )),
        Cat("中性", listOf(
            S("平静", "平常状态，自然聊天就好", 3, canSay = false),
            S("随和", "顺着对方接话就行，什么都行", 2, canSay = false),
            S("正常", "就照平常那样聊", 2, canSay = false),
            S("想安静待着", "想安静待着，回话简短温和；对方找你也要正常接，只是别主动扩话题", 2)
        )),
        Cat("涣散", listOf(
            S("发呆", "回应慢半拍、句子短，别主动展开新话题", 2, canSay = false),
            S("走神", "回复简短；必要时可以说一句“刚没注意”", 2, canSay = false),
            S("心不在焉", "回复短，别强行展开话题", 2, canSay = false),
            S("若有所思", "回复可能慢半拍、简短；被问到可以照实说“在想点事”", 2, canSay = false)
        )),
        Cat("其它", listOf(
            // v8.19g296cg20：去掉"可以问问对方在干嘛"——主动起话头归搭话层管，状态层只改语气
            S("有点无聊", "闲着没事，乐意多聊几句，顺着对方的话可以多接一句", 3),
            S("有点低落", "话少一点、情绪淡一点；但**不要冷淡、不要阴阳、不要拒人**，别人逗你就顺着", 2),
            S("不好意思", "有点不好意思，回应可以稍微软一点、扭捏一点，但别刻意卖萌", 2),
            S("有点在意", "对对方说的事有点在意，可以多回应一句、偶尔追问；但别追太紧显得黏人", 2),
            S("想逗对方", "可以开玩笑、轻微调侃，但保持善意，别阴阳", 2, canSay = false)
        ))
    )

    // v8.19g296cdv：**情绪值**（0..1，基线 0.6）——情绪不再是纯随机抽取，
    //  而是一个会随时间回归的连续量（用户 2026-11-12 21:51：
    //  「睡一觉心情缓解很多，要慢慢恢复，软件会关闭运行，启动时候算好」）。
    @Volatile private var value: Float = 0.6f
    @Volatile private var loaded = false
    @Volatile private var lastRegTs = 0L
    @Volatile private var lastSaveTs = 0L
    private val BASELINE = 0.6f

    /** 启动/首次访问时补算：把「软件关闭期间」流逝的时间也算进去。
     *  gap 分段（越久回归越狠，但不会瞬间跳变）：
     *   <0.5h 不动（连续会话）｜0.5~3h 每小时 20%｜3~8h 每小时 40%｜>8h 直接回基线。
     *  ≥5h 额外 +0.08（睡醒心情好一点，上限 0.85）。 */
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val sp = Config.prefs()
            value = sp.getFloat("mood_value", BASELINE).coerceIn(0f, 1f)
            val last = sp.getLong("mood_ts", 0L)
            if (last > 0L) {
                val gapH = (System.currentTimeMillis() - last) / 3_600_000.0
                val factor = when {
                    gapH < 0.5 -> 0.0
                    gapH < 3.0 -> 0.2 * gapH
                    gapH < 8.0 -> 0.4 * gapH
                    else -> 1.0
                }
                val before = value
                value += ((BASELINE - value) * factor.toFloat().coerceAtMost(1f))
                if (gapH >= 5.0) value = (value + 0.08f).coerceAtMost(0.85f)
                Logx.i("情绪补算：距上次 ${"%.1f".format(gapH)} 小时 → 心情 ${(before * 100).toInt()}% → ${(value * 100).toInt()}%")
            }
            lastRegTs = System.currentTimeMillis()
            saveTs(force = true)
        } catch (_: Throwable) {}
    }

    /** 运行中慢回归：每分钟向基线靠 2%（一小时内明显缓解，但不突跳） */
    private fun regress() {
        val now = System.currentTimeMillis()
        if (lastRegTs <= 0L) { lastRegTs = now; return }
        val dtMin = ((now - lastRegTs) / 60_000.0).coerceAtMost(60.0)
        if (dtMin < 1.0) return
        lastRegTs = now
        val step = (0.02 * dtMin).toFloat().coerceAtMost(0.5f)
        value += (BASELINE - value) * step
        value = value.coerceIn(0f, 1f)
        saveTs()
    }

    private fun saveTs(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveTs < 300_000) return   // 5 分钟节流
        lastSaveTs = now
        try {
            Config.prefs().edit().putFloat("mood_value", value)
                .putLong("mood_ts", now).apply()
        } catch (_: Throwable) {}
    }

    // ── v8.19g296cg20：**情绪事件接线**（用户 2026-11-18「别的状态能不能优化」）──────────
    // 【为什么加】onPraise/onScold/onComfort 三个方法自 g296cdv 写下后**全项目零调用** ——
    //  情绪值只靠时间回归，聊得再热也不会被一句话推高、被骂也不会掉，等于半个死系统。
    //  现在按关键词在回复链上触发（DeepSeekClient.reply 收到对方原话时调 observeText）。
    //
    // 【为什么用关键词而不是让模型打分】模型打分要多一次请求 + 多 1~2 秒，且会漂；
    //  情绪本来就是"一句话就变脸"的东西，规则足够。
    //
    // 【数值】被夸 +0.08 ｜ 被骂 −0.15（重）/ −0.06（轻）｜ 被安慰 −0.10
    //  安慰是减不是加：真人被安慰时**不会立刻开心起来**，是心里软一下、话变少 ——
    //  这才有情绪弧线，而不是"你一说好话我就满血"。
    // 【CD】同类事件 60 秒内只算一次 —— 防止连发三句「笨蛋」把情绪瞬间砸到底。
    private val RE_PRAISE = Regex("(好厉害|太厉害|真厉害|你好棒|好棒|真棒|太强了|好强|牛啊|牛哇|牛逼|好聪明|真聪明|好可爱|太可爱|厉害了)")
    /** 重骂：情绪 −0.15 */
    private val RE_SCOLD_HARD = Regex("(傻逼|煞笔|沙比|白痴|弱智|智障|蠢货|蠢死|废物|滚开|闭嘴|烦死了|讨厌你|恶心|别说话了|有病|神经病|去死|垃圾|狗东西)")
    /** 轻骂：情绪 −0.06（「笨」「傻」「离谱」这类日常互怼，掉不了多少，但也不是没反应）；
     *  前面带「不/没/别」的不算（"你不笨""别傻了"不是骂）。 */
    private val RE_SCOLD_SOFT = Regex("(?<![不没别])(笨|傻|蠢|烦人|无语|离谱|太菜|菜死)")
    /** 被安慰：情绪 −0.10（只认明确的安慰话——"没事的""辛苦了"这种日常客套不算，否则太容易误触） */
    private val RE_COMFORT = Regex("(别难过|别伤心|别生气|抱抱|摸摸头|别理他|别自责|不怪你|心疼你|我懂你|想开点|别放心上)")

    private const val EVENT_CD_MS = 60_000L
    @Volatile private var lastPraiseTs = 0L
    @Volatile private var lastScoldTs = 0L
    @Volatile private var lastComfortTs = 0L

    /** 抽取该状态时的情绪值 —— 用于「情绪大变就重抽状态」（第 2 项优化）。 */
    @Volatile private var pickedAtVal = -1f

    /** 旧接口保留（外部若还有引用不至于编译不过）——走统一入口，带 CD。 */
    fun onPraise() = event(+0.08f, "被夸", 0)
    fun onScold() = event(-0.15f, "被骂", 1)
    fun onComfort() = event(-0.10f, "被安慰", 2)

    /**
     * v8.19g296cg20：**看一句对方说的话，判断要不要动情绪**。
     * 只在「这句话是要回的那句」上调用（DeepSeekClient.reply 里），
     * 不参与的对话（别人之间的闲扯）不动情绪 —— 免得被路人的话牵着走。
     *
     * 一条消息最多触发**一种**事件，优先级：重骂 > 轻骂 > 安慰 > 夸。
     */
    fun observeText(text: String) {
        val s = text.trim()
        if (s.isEmpty()) return
        when {
            RE_SCOLD_HARD.containsMatchIn(s) -> event(-0.15f, "被骂(重)", 1)
            RE_SCOLD_SOFT.containsMatchIn(s) -> event(-0.06f, "被怼", 1)
            RE_COMFORT.containsMatchIn(s) -> event(-0.10f, "被安慰", 2)
            RE_PRAISE.containsMatchIn(s) -> event(+0.08f, "被夸", 0)
        }
    }

    /** 统一改值入口：CD 判定 + 夹紧 + 落盘 + 日志 */
    private fun event(delta: Float, why: String, kind: Int) {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val last = when (kind) { 0 -> lastPraiseTs; 1 -> lastScoldTs; else -> lastComfortTs }
        if (now - last < EVENT_CD_MS) return
        when (kind) { 0 -> lastPraiseTs = now; 1 -> lastScoldTs = now; else -> lastComfortTs = now }
        val before = value
        value = (value + delta).coerceIn(0f, 1f)
        lastRegTs = now
        saveTs(force = true)
        Logx.i("情绪事件：$why → 心情 ${(before * 100).toInt()}% → ${(value * 100).toInt()}%")
    }

    /** 当前情绪值（0..1），供调试/日志 */
    fun value(): Float { ensureLoaded(); return value }

    /** 当前状态名（调试用，不触发额外逻辑） */
    fun currentName(): String = try { current().name } catch (_: Throwable) { "-" }

    /** 一行摘要（贴在生理状态心跳日志后，方便肉眼核对两个状态层是否都在动） */
    fun debugLine(): String {
        ensureLoaded()
        val left = ((expireAt - System.currentTimeMillis()) / 60000L).coerceAtLeast(0L)
        return "心情 ${(value * 100).toInt()}%/${currentName()}（剩 ${left} 分）"
    }

    @Volatile private var cur: S? = null
    @Volatile private var expireAt = 0L
    /** 上次抽取时所在的时段（仅用于日志判断；时段切换不会强制重抽，见 current 注释）。 */
    @Volatile private var lastSlot = -1

    init {
        // v8.19g136 防御：CAT_W 的类别名必须与 CATS 完全对应。
        // 对不上时 pick() 会走 `?: CATS.first()` 兜底 —— **静默退化成"永远只用第一类"**，
        // 而且不报错、不崩溃，只在表现上变得古怪（比如各时段都困）。加一道自检把问题暴露出来。
        val wNames = CAT_W.map { it.first }.toSet()
        val cNames = CATS.map { it.name }.toSet()
        if (wNames != cNames) {
            Logx.err("Mood 配置错误：CAT_W 类别名 $wNames 与 CATS 的 $cNames 不一致 → 抽取会退化为只用第一类")
        }
        // 类内权重必须为正，否则 pickIndex 里该成员永远抽不到
        CATS.forEach { c ->
            if (c.members.any { it.wInCat <= 0 }) {
                Logx.err("Mood 配置错误：类别「${c.name}」存在非正权重成员 → 该状态永远抽不到")
            }
        }
    }

    /**
     * 时段索引（6 段，按真实作息划分）：
     * 0=凌晨1=上午2=午间3=下午4=傍晚5=晚上
     */
    private fun slot(): Int = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
        in 0..5 -> 0
        in 6..11 -> 1
        in 12..14 -> 2
        in 15..17 -> 3
        in 18..21 -> 4
        else -> 5
    }

    /** 按权重抽索引（weights 非负；全 0 时退化为第一个）。 */
    private fun pickIndex(weights: IntArray): Int {
        val total = weights.sum()
        if (total <= 0) return 0
        var r = (Math.random() * total).toInt()
        for (i in weights.indices) {
            r -= weights[i]
            if (r < 0) return i
        }
        return weights.lastIndex
    }

    /**
     * 两层抽取：先按当前时段抽「类别」，再按类内权重抽「状态」。
     * 两层都加权，所以同一时段每次抽到的都可能不同。
     */
    private fun pick(@Suppress("UNUSED_PARAMETER") slotIdx: Int): S {
        // v8.19g296cdv：**按情绪值选类别**（不再按时段权重随机）——
        //  低能量类（困/累）已交给 Vital 的精力层，Mood 只管「心情」这一件事。
        ensureLoaded()
        val v = value
        val catNames: List<Pair<String, Int>> = when {
            v < 0.25f -> listOf("其它" to 50, "涣散" to 30, "中性" to 20)
            v < 0.45f -> listOf("中性" to 40, "其它" to 25, "涣散" to 25, "高能量" to 10)
            v < 0.70f -> listOf("中性" to 45, "高能量" to 30, "其它" to 25)
            v < 0.88f -> listOf("高能量" to 65, "中性" to 20, "其它" to 15)
            else -> listOf("高能量" to 80, "其它" to 20)
        }
        val w = IntArray(catNames.size) { catNames[it].second }
        val catName = catNames[pickIndex(w)].first
        val cat = CATS.firstOrNull { it.name == catName } ?: CATS.first()
        val inW = IntArray(cat.members.size) { cat.members[it].wInCat }
        return cat.members[pickIndex(inW)]
    }

    /** 状态持续时长：15~45 分钟随机（真人的心情不会每隔几秒变一次）。 */
    private fun nextDurMs(): Long = (15 + (Math.random() * 31).toLong()) * 60_000L

    /**
     * 取当前状态（到点自动换）。多处在读，用同步块保护换状态的动作。
     *
     * v8.19g296cg20（第 2 项优化）：**情绪一变，状态立刻跟上**。
     * 原来状态锁 15~45 分钟，跟情绪值完全脱钩：刚被骂完情绪从 60% 掉到 45%，
     * 语气还要按 40 分钟前抽的「心情不错」走 —— 情绪层等于不生效。
     * 现在加一条：当前状态抽取时的情绪值与现在相差 **≥0.12** → 不管还没到期，直接重抽。
     * 为什么是 0.12 而不是更大：一条重骂 −0.15 就够跨档（**被骂当场变脸**）；
     * 一句夸 +0.08 不够，要连夸两句才翻篇 —— 这个不对称正好是真人反应。
     */
    fun current(): S {
        ensureLoaded()
        regress()
        val now = System.currentTimeMillis()
        val c = cur
        val bigShift = pickedAtVal >= 0f && Math.abs(value - pickedAtVal) >= 0.12f
        if (c == null || now >= expireAt || bigShift) {
            synchronized(this) {
                val shift = pickedAtVal >= 0f && Math.abs(value - pickedAtVal) >= 0.12f
                if (cur == null || System.currentTimeMillis() >= expireAt || shift) {
                    val old = cur?.name
                    // 抽到与旧状态同名就重抽（最多 3 次），避免"换了个寂寞"
                    var s = pick(slot())
                    var guard = 0
                    while (s.name == old && guard++ < 3) s = pick(slot())
                    cur = s
                    pickedAtVal = value
                    expireAt = System.currentTimeMillis() + nextDurMs()
                    Logx.i(" 状态切换：${old ?: "(初始)"} → ${s.name}" +
                        "（${if (shift) "情绪突变 ${(value * 100).toInt()}% 触发" else "到期"}，" +
                        "持续 ${(expireAt - System.currentTimeMillis()) / 60000} 分钟）")
                }
            }
        }
        return cur!!
    }

    /** 注入给模型的「状态」段落；返回 null 表示「不注入」（开关关闭，或极端异常）。
     *
     *  v8.18g145：**按 canSay 分两种注入方式**（用户标准：真人会不会这么说自己）：
     *  · canSay=true  → 注入 `【你现在的状态】<名字>。<hint>`，允许自然说出来
     *     （“有点困”“有点无聊”这种真人都说）—— 只要求别在没人问时主动念叨、别每次同一个说法。
     *  · canSay=false → **不注入状态名**（“发呆”“心不在焉”“正常”没人会这么说自己），
     *     只注入 `【语气设定】<hint>`。名字不出现在提示词里，模型就没法把它当"我在干嘛"说出口 ——
     *     这才是真正堵住 g140 那个「在这发呆呢，有点无聊」的漏点，且不损失人味。 */
    fun promptHint(): String? {
        // v8.19g138：人设页「情绪波动」开关关闭 → 不注入状态，AI 回到改造前的恒定温和调子。
        // 这是本开关唯一的实现影响面 —— 不碰任何行为/发送逻辑。
        if (!Config.moodEnabled) return null
        val s = try { current() } catch (_: Throwable) { return null }
        return if (s.canSay) {
            "【你现在的状态】${s.name}。${s.hint}。" +
                "（这是你此刻的心情，可以自然说出来——" +
                "但别人没问、话题也没到的时候，不要主动念叨自己的状态，" +
                "更不要每次都用同一个说法）"
        } else {
            "【语气设定】${s.hint}。" +
                "（这只决定你**怎么说话**，不是你正在做什么；" +
                "不要把这个状态说出口、也不要拿它当“你在干嘛”的答案——" +
                "真人不这么介绍自己；更不要复述这段设定）"
        }
    }
}
