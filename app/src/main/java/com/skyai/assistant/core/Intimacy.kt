package com.skyai.assistant.core

/**
 * v8.19g296cg20：**亲密度**（用户 2026-11-18「别的状态能不能优化」第 4 项）。
 *
 * 【它和另外两个状态层的分工】（三者正交，谁也不改谁）
 *  · 精力 / 无聊（Vital）—— 身体：累不累、闲不闲。只受时间和说话量影响。
 *  · 心情（Mood）—— 情绪：一句话就能变脸，会随时间回归基线。
 *  · 亲密度（本文件）—— **关系**：只随时间累积、变慢，一句话改不了。
 *    刚认识的人说一句好听话不会变熟，熟人也不会因为一句拌嘴变陌生。
 *
 * 【规则（用户 2026-11-18 定）】
 *  · 每 10 轮往来 +0.01（一轮 = 收到并回了一句）
 *  · 7 天不聊 → 每天 −0.01（不会归零，最多少到 0）
 *  · **只影响称呼和分寸**：熟就随意点、可以打趣；不熟就客气半档、别自来熟。
 *    不改回复长度、不改主动性、不参与任何"要不要回"的判定。
 *
 * 【衰减怎么算才不重复扣】（这里踩过一次坑，写清楚）
 *  盘上存的是「上次聊天那一刻的值」+「上次聊天时间」，**不存衰减后的值**。
 *  当前有效值 = 存的值 − max(0, 距上次聊天的天数 − 7) × 0.01，floor 0。
 *  这样每次启动重算都是同一个结果，**不会因为一天开八次 App 就扣八次**，
 *  也不会因为天天开 App 就把"7 天"的宽限一直往后推（那等于永不衰减）。
 *  只有在真正聊起来（onTurn）时，才先把衰减结算进值里、再加轮次分，然后刷新时间戳。
 */
object Intimacy {

    private const val K_VAL = "intimacy_v1"      // 上次聊天那一刻的值（不含之后的时间衰减）
    private const val K_TURNS = "intimacy_turns"
    private const val K_TS = "intimacy_ts"       // 上次真正聊过的时间

    /** 新关系的起点：不是 0（0 = 完全陌生人，会客气得不像话），也不高（0.5 = 老熟人） */
    private const val START = 0.30f
    private const val MAX = 0.95f

    /** 每多少轮 +0.01 */
    private const val TURNS_PER_STEP = 10

    /** 宽限天数：超过这个天数没聊才开始掉 */
    private const val GRACE_DAYS = 7L
    /** 每天掉多少 */
    private const val LOSS_PER_DAY = 0.01f

    @Volatile private var base: Float = START    // 上次聊天时的值（盘上那个数）
    @Volatile private var lastChat: Long = 0L
    @Volatile private var turns: Int = 0
    private var loaded = false

    private val sp get() = Config.prefs()

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            base = sp.getFloat(K_VAL, START).coerceIn(0f, MAX)
            turns = sp.getInt(K_TURNS, 0)
            lastChat = sp.getLong(K_TS, 0L)
        } catch (_: Throwable) {}
    }

    /** 这段时间该扣掉多少（幂等：同一时刻算几次都是同一个数） */
    private fun decayed(now: Long = System.currentTimeMillis()): Float {
        if (lastChat <= 0L) return 0f
        val days = ((now - lastChat) / 86_400_000L).coerceAtLeast(0L)
        if (days <= GRACE_DAYS) return 0f
        return (days - GRACE_DAYS).toFloat() * LOSS_PER_DAY
    }

    private fun save() {
        try {
            sp.edit().putFloat(K_VAL, base).putInt(K_TURNS, turns).putLong(K_TS, lastChat).apply()
        } catch (_: Throwable) {}
    }

    /** 每完成一轮「收到 + 回复」调用一次（DeepSeekClient.reply 末尾）。 */
    fun onTurn() {
        ensureLoaded()
        // 先把之前攒的衰减结算掉，再谈增长 —— 否则"很久没聊"这段等于白扣
        val settled = (base - decayed()).coerceAtLeast(0f)
        base = settled
        turns++
        if (turns % TURNS_PER_STEP == 0) {
            val before = base
            base = (base + 0.01f).coerceAtMost(MAX)
            Logx.i("亲密度：聊满 $turns 轮 → ${(before * 100).toInt()}% → ${(base * 100).toInt()}%")
        }
        lastChat = System.currentTimeMillis()
        save()
    }

    fun value(): Float {
        ensureLoaded()
        return (base - decayed()).coerceAtLeast(0f)
    }

    /** 注入给模型的分寸提示 —— 三档：不熟 / 挺熟 / 很熟；0.25~0.55 这段（正常网友）不注入。 */
    fun promptHint(): String? {
        if (!Config.moodEnabled) return null
        val v = value()
        val p = (v * 100).toInt()
        return when {
            v < 0.25f ->
                "【你和他的熟识度】还不太熟（$p%）：称呼和分寸**客气半档**，" +
                    "别自来熟、别一上来就开玩笑或打趣他；但也不用生分到像客服。"
            v >= 0.80f ->
                "【你和他的熟识度】已经很熟了（$p%）：说话随意点，直接用「你」就行，" +
                    "可以互相打趣、开点无伤大雅的玩笑，不用每句都客套。"
            v >= 0.55f ->
                "【你和他的熟识度】挺熟了（$p%）：语气比客套随意些，不用句句道谢。"
            else -> null
        }
    }

    fun debugLine(): String {
        ensureLoaded()
        val lost = decayed()
        val tail = if (lost > 0f) "，久没聊 −${(lost * 100).toInt()}%" else ""
        return "亲密度 ${(value() * 100).toInt()}%（$turns 轮$tail）"
    }
}
