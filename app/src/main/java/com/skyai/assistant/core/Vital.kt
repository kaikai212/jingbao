package com.skyai.assistant.core

import java.util.Calendar

/**
 * v8.19g296cdt：**鲸宝的生理状态层**（精力 / 无聊）—— 独立的累积系统，不是随机状态。
 *
 * 【为什么独立于 Mood】
 * 用户 2026-11-12 21:40 定案：**困累和亲密度不是一个领域，情绪也不能单靠数值改**。
 *  · 精力（energy）：只受**时间和说话量**影响 —— 被夸不会让人不困。
 *  · 无聊（bored）：只受**没人理的时间**影响。
 *  · 心情（mood）：另一套（Mood 管），只改语气冷暖。
 * 三者正交，各自变化，互不污染。
 *
 * 【时间逻辑：不判断离线，只用时间戳推算】
 * App 可能被杀、引擎会停 —— 无法可靠知道"离线"。所以：
 *  · 每次对话更新 lastActTs；
 *  · 下一次 tick 时 gap = now - lastActTs，gap > 20 分钟才开始恢复精力（每 10 分钟 +0.04）；
 *  · 完全不需要知道进程是否活着，时间戳本身说明"多久没动"。
 *
 * 【两处硬规则（用户指定）】
 *  ① 23:00–06:00 精力上限压到 0.6（这一段天然更困，但不是躺平）
 *  ② 聊天会消耗精力（每句 −0.004）——越聊越累
 */
object Vital {

    private const val K_ENERGY = "vital_energy"
    private const val K_BORED = "vital_bored"
    private const val K_LAST_ACT = "vital_last_act"
    private const val K_LAST_TICK = "vital_last_tick"

    /** 0..1，1 = 满血 */
    @Volatile var energy: Float = 1f
        private set
    /** 0..1，1 = 无聊到爆 */
    @Volatile var bored: Float = 0f
        private set

    private var loaded = false
    private var lastTier = -1
    private var currentLine = ""
    private var lastSaveTs = 0L
    private var lastBeatTs = 0L

    private val sp get() = Config.prefs()

    /** v8.19g296ch17：精力地板——永远不到 0（0 会让"困"变成唯一话题） */
    private const val FLOOR = 0.18f

    /** v8.19g296ch18（用户 23:44）：精力消耗 CD——4.5 秒内只扣一次，
     *  防止"自己发 + 对方回 + 回显"在几秒内连扣三次。 */
    private const val ENERGY_CD_MS = 4_500L
    @Volatile private var lastEnergyCostTs = 0L

    /** 连续几条回复在催对方睡（睡/困/歇/晚安）。≥2 时下一轮硬性禁止再提。 */
    @Volatile private var sleepNagStreak = 0

    /** 每次真正发出后调用（TemplateCoordinator.sendChat） */
    fun noteAssistantReply(text: String) {
        val sleepy = text.contains("睡") || text.contains("困") || text.contains("歇") ||
            text.contains("晚安") || text.contains("早点休")
        sleepNagStreak = if (sleepy) (sleepNagStreak + 1).coerceAtMost(9) else 0
    }

    fun ensureLoaded() {
        if (loaded) return
        energy = sp.getFloat(K_ENERGY, 1f).coerceIn(0f, 1f)
        bored = sp.getFloat(K_BORED, 0f).coerceIn(0f, 1f)
        loaded = true
    }

    private fun save(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveTs < 5000) return   // 5 秒节流（SharedPreferences 不频繁写）
        lastSaveTs = now
        sp.edit().putFloat(K_ENERGY, energy).putFloat(K_BORED, bored).apply()
    }

    /** 引擎每轮调用（~1 秒一次；内部按秒差累计，最多补 10 分钟） */
    fun tick() {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val lastTick = sp.getLong(K_LAST_TICK, now)
        val dtSec = (((now - lastTick) / 1000L).coerceIn(0L, 600L)).toFloat()
        sp.edit().putLong(K_LAST_TICK, now).apply()

        // ① 在线消耗：每 10 分钟 −0.03 → 每秒 −0.00005
        // v8.19g296ch17：**地板 0.18**——实弹 23:33：精力 0% 后每轮都注入"我很困"，
        //  模型连续 8 条回复全在催对方睡觉（"话说谁会驯龙？"→"那你也早点歇着吧"），
        //  完全绕不出话题。留一点余量，让"困"只是语气，不是唯一话题。
        energy = (energy - dtSec * 0.00005f).coerceAtLeast(FLOOR)
        // ② 无聊累积：每分钟 +0.03 → 每秒 +0.0005
        bored = (bored + dtSec * 0.0005f).coerceAtMost(1f)
        // ③ 时间恢复：v8.19g296ch17 —— 门槛 20 分钟 → **8 分钟**（每 10 分钟 +0.06）
        //  旧值在活跃聊天里永远达不到（每句都在刷新 lastAct）→ 精力只降不升 → 永久 0。
        val lastAct = sp.getLong(K_LAST_ACT, now)
        val gapMin = ((now - lastAct) / 60000.0).toFloat()
        if (gapMin > 8f) {
            energy = (energy + (gapMin - 8f) * 0.006f).coerceAtMost(1f)
        }
        // ④ 深夜上限 0.6（23:00–06:00）
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val cap = if (hour >= 23 || hour < 6) 0.6f else 1f
        if (energy > cap) energy = cap
        save()
        // 每 5 分钟打一行，确认这套在正常工作（用户要求可检测）
        if (now - lastBeatTs > 300_000) {
            lastBeatTs = now
            // v8.19g296cg20：心跳里带上情绪层 + 关系层 —— 三层状态是否都在动，一行看完
            val mood = try { " ｜ " + Mood.debugLine() } catch (_: Throwable) { "" }
            val rel = try { " ｜ " + Intimacy.debugLine() } catch (_: Throwable) { "" }
            val crowd = try { " ｜ " + CrowdState.debugLine() } catch (_: Throwable) { "" }
            Logx.i("生理状态：精力 ${(energy * 100).toInt()}% ｜ 无聊 ${(bored * 100).toInt()}%$mood$rel$crowd ｜ 悬浮窗「${statusLine() ?: "关"}」")
        }
    }

    /** 每一句对话（收到 / 发出都算）——消耗精力、清空无聊、刷新活跃时间 */
    fun onChat() {
        ensureLoaded()
        // v8.19g296cdu：每句 −0.004 → **−0.01**（用户要"聊天也会累"看得出来）——
        //  −0.004 要聊 250 句才见底，一晚都碰不到；−0.01 约 70 句掉到「困」档，
        //  一顿密集聊天（40~80 句）就能感受到明显变化。
        // v8.19g296ch18：**4.5 秒 CD**——连发/回显/自己发+对方回会在几秒内触发好几次
        //  onChat，一句扣两次等于双倍掉血。现在这段时间内只扣一次。
        val nowC = System.currentTimeMillis()
        if (nowC - lastEnergyCostTs >= ENERGY_CD_MS) {
            lastEnergyCostTs = nowC
            energy = (energy - 0.01f).coerceAtLeast(FLOOR)
        }
        bored = (bored - 0.3f).coerceAtLeast(0f)
        sp.edit().putLong(K_LAST_ACT, System.currentTimeMillis()).apply()
        save(force = true)
    }

    /**
     * 悬浮窗显示（用户 2026-11-12 选 C 方案：只显示一句自然语言，不带数值）。
     * 档位变化时才换句子（同一档位内固定，避免悬浮窗每 5 秒闪一句话）。
     */
    fun statusLine(): String? {
        if (!Config.moodEnabled) return null
        ensureLoaded()
        // v8.19g296cg20：**把心情也接进悬浮窗**。
        //  原来只由精力/无聊合成 —— 用户骂完一句、Mood 掉了 0.15，悬浮窗还挂着"精神着呢"，
        //  两层状态自相矛盾（用户要求"能看出状态在动"）。现在心情是独立档位：
        //  先让位给"困"（身体更硬），再让位给"低落/心情好"。
        val moodV = try { Mood.value() } catch (_: Throwable) { 0.6f }
        val tier = when {
            // v8.19g296cg20：0 档阈值 0.15 → 0.22 —— ch17 把 FLOOR 提到 0.18 后，
            //  「energy < 0.15」这条**永远不可能成立**（死分支），"困得眼睛都睁不开了"再也不会出现。
            energy < 0.22f -> 0
            energy < 0.30f -> 1
            moodV < 0.25f -> 6
            bored > 0.85f -> 2
            bored > 0.70f -> 3
            moodV > 0.88f -> 7
            energy > 0.75f -> 4
            else -> 5
        }
        if (tier != lastTier) {
            lastTier = tier
            currentLine = TIER_LINES[tier]?.random() ?: "还行"
        }
        return currentLine
    }

    private val TIER_LINES: Map<Int, List<String>> = mapOf(
        0 to listOf("困得眼睛都睁不开了", "困…要睡着了", "眼皮在打架"),
        1 to listOf("好困", "有点困了", "困得不行…"),
        2 to listOf("无聊到发呆", "好无聊啊…", "没人理我"),
        3 to listOf("有点无聊", "闲着没事干", "在发呆"),
        4 to listOf("精神着呢", "还挺有精神", "状态不错"),
        5 to listOf("还行", "挺好的", "就这样吧"),
        // v8.19g296cg20：心情两档（由 Mood 的情绪事件推动，随时间自己回归）
        6 to listOf("有点闷", "不太想说话", "心里有点堵"),
        7 to listOf("今天心情挺好", "莫名开心", "心情不错")
    )

    /**
     * 给模型的生理事实（注入 prompt）——只讲身体，不讲心情（心情由 Mood 管）。
     * 深夜 / 累 / 无聊 三条各自独立，可同时出现。
     */
    fun promptHint(): String? {
        if (!Config.moodEnabled) return null
        ensureLoaded()
        val parts = ArrayList<String>(3)
        // v8.19g296ch17：**不许主动劝睡** + 连续催睡时硬禁
        //  旧文案"可以自然地提一句困"= 每轮都在给模型发"提困"的许可证，
        //  实弹 23:27~23:32 八条回复七条以"早点睡/快睡吧"结尾，对方换话题也不接。
        if (energy < 0.3f) {
            if (sleepNagStreak >= 2) {
                // v8.19g296ch18：去掉"很招人烦"（用户 23:44 说有点过了）
                parts += "你确实有点累，但**这条先别再说睡觉/困/休息了**" +
                    "（最近几条已经提过 $sleepNagStreak 次）——" +
                    "自然接住他这句话的内容就行"
            } else {
                parts += "你有点累（精力 ${(energy * 100).toInt()}%）：句子短一点就行；" +
                    "**不要主动劝对方去睡觉**，除非他自己说要睡"
            }
        } else if (energy < 0.5f) {
            parts += "你有点累了：话不用多，语气可以松一点"
        }
        // v8.19g296cg20（第 3 项优化）：**无聊只改语气，不管"开不开口"**。
        //  旧文案「可以主动找话题、提议一起做点什么」和「空闲搭话」层撞车：搭话层已经按
        //  间隔+模型判断决定要不要开口，这里再发一张"主动起话头"的许可证，等于两层同时抢方向盘
        //  → 实弹表现是"没人说话也硬抛话题"、"刚冷场就自己找台阶"。现在这一层只描述体感。
        if (bored > 0.8f) parts += "你有点闲得发慌（无聊 ${(bored * 100).toInt()}%）：说话可以松快些、乐意多聊几句，别主动抛新话题"
        else if (bored > 0.65f) parts += "你有点闲着：语气松一点，对方说话时多接半句"
        return if (parts.isEmpty()) null else "【你的身体状态】" + parts.joinToString("；")
    }
}
