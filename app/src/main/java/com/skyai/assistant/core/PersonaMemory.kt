package com.skyai.assistant.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 人像记忆系统：在光遇中识别"谁是谁"并持久化。
 *
 *  - 靠**衣服外观特征**分辨玩家：视觉模型输出发言者的 outfit，特征相同/高度相似 = 同一个人；
 *  - 没有昵称的陌生人命名为 陌生人a / 陌生人b …（衣服变了也能认出是同一个）；
 *  - 自动记录与每个人的聊天记录（对方说/我说），下次回复可引用；
 *  - 每人可记录爱好等专属信息（没记录到就是没有）；
 *  - 好感度 0~100，默认 80，影响回复态度（由提示词体现）。
 */
object PersonaMemory {

    /**
     * v8.19g296cg139（用户 11-30）：一条带时间的聊天消息。
     * `at` = 记录时间（给自己看的）；旧版本迁移来的消息没有时间 → at = 0。
     */
    class Msg(val at: Long, val self: Boolean, val text: String)

    data class Person(
        val id: String,
        var name: String,
        var outfit: String,
        var affinity: Int,
        val chatLog: MutableList<String>,
        val facts: MutableList<String>,
        var lastSeen: Long,
        /**
         * v8.19g296cg138（用户 11-30「每个角色卡能点进三级界面，里面分类：爱好/爱吃的/性格…」）：
         * **结构化档案**（分类名 → 条目列表）。
         * `facts` 保留为它的**扁平镜像**（"分类：条目"），提示词注入 / 星图 / 计数继续读 facts，
         * 这样分类信息会自动带进 AI 上下文，别处零改动。
         */
        val profile: LinkedHashMap<String, MutableList<String>> = LinkedHashMap(),
        /**
         * v8.19g296cg139：结构化聊天记录（带时间）。`chatLog` 保留为它的扁平镜像
         * （"我说：xxx" / "对方说：xxx"），提示词注入那边零改动。
         */
        val msgs: MutableList<Msg> = mutableListOf(),
        /** 上次 AI 总结的时间（0 = 从没总结过） */
        var lastSumAt: Long = 0L,
        /** 上次总结时已处理的 msgs 条数（之后的是"新消息"） */
        var sumCount: Int = 0
    )

    /** v8.19g296cg138：档案分类（顺序即三级页的展示顺序）。 */
    /**
     * v8.19g296cg153（用户 12-01「有些可以遗忘，有些没必要遗忘，如喜欢讨厌爱好；
     * 这些东西未来多了会不会过长」）：
     * [keep] = 该分类最多保留几条，**超出时丢最旧的**（用户：长期有效的不遗忘，会过期的才换代）。
     *  · 爱好 / 爱吃的 / 不喜欢 / 生日 = 40（本质上不遗忘：一个人喜欢吃的东西不会因为多了就失效）
     *  · 性格 20 / 我们的约定 20（会变，但变化慢）
     *  · 口癖 12（说话习惯会改，"芝麻开门"只会传染一阵子）
     *  · 身份 8（年龄/地区/职业会被新信息替代）
     */
    data class CTag(val name: String, val emoji: String, val hint: String, val color: Int,
                    val keep: Int = 20)

    val CATEGORIES: List<CTag> = listOf(
        CTag("性格", "😊", "TA 是个什么样的人", 0xFFFFB347.toInt(), keep = 20),
        CTag("爱好", "🎮", "喜欢做的事", 0xFF4DFFB8.toInt(), keep = 40),
        CTag("爱吃的", "🍜", "喜欢的食物、东西", 0xFFFF8A5C.toInt(), keep = 40),
        CTag("不喜欢", "🚫", "雷点、讨厌的东西", 0xFFFF6FB5.toInt(), keep = 40),
        CTag("口癖", "💬", "口头禅、说话习惯", 0xFF9C7CFF.toInt(), keep = 12),
        CTag("身份", "🪪", "年龄 / 地区 / 职业", 0xFF4D8BFF.toInt(), keep = 8),
        CTag("我们的约定", "🤝", "一起经历过、约好的事", 0xFF5EF0D0.toInt(), keep = 20),
        // v8.19g296cg152（用户 12-01「档案里还留了个空，加个什么合适」）：
        //  选 **生日**——长期有效、不会被"后来的信息"顶掉、有明确使用场景
        //  （"你生日几号"能查到；到那天鲸宝能主动说生日快乐）。
        //  加完正好 8 格 = 两列 × 四行，三级页不留空。
        CTag("生日", "🎂", "生日 / 重要日子", 0xFFF06292.toInt(), keep = 40)
    )

    private fun catOf(name: String): CTag? = CATEGORIES.firstOrNull { it.name == name }

    private const val KEY = "persona_memory"
    /**
     * v8.19g296cg139（用户 11-30）：聊天记录上限用**滞回**——
     * "比如一个人只保留最近的几百条…300 超过了该删了，到了 400 条才开始删最久远的 100 条恢复到 300 条"，
     * 这样不会一直在后台频繁删。
     */
    private const val LOG_LO = 300
    private const val LOG_HI = 400
    private lateinit var sp: SharedPreferences
    private val persons = LinkedHashMap<String, Person>()
    private var strangerIdx = 0

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences("skyai_config", Context.MODE_PRIVATE)
            load()
            try { purgeSentenceNamedCards() } catch (t: Throwable) { Logx.err("人像清洗异常：${t.message}") }
            try { purgeSelfCard() } catch (t: Throwable) { Logx.err("人像清洗异常：${t.message}") }
            try { purgeBirthdayConflict() } catch (t: Throwable) { Logx.err("人像清洗异常：${t.message}") }
        }
    }

    /**
     * v8.19g296cg151（用户 12-01「你好像有那个人格分裂」被当成了一个人）：
     * 旧版本把整句聊天写进名字库、还建了人像卡。加载后自动清掉**名字明显是句子**的卡。
     *
     * 判据（求稳，宁可留错也不删真名）：长度 > 16、含空格/标点、或含代词/疑问/判断/语气字。
     * "坦诚的彩虹""vivo正小号""DeepSeek"这类真名不受影响。
     * 删前整张卡备份到 SP（`persona_purged_backup`），万一误删可找回。
     */
    /**
     * v8.19g296cg164（用户 12-01 14:25「聊天记忆里只有对方的话没有我们的」）：
     * **我自己不是"人像"**。旧逻辑按名字判断自己，而"人设里的我的名字"和游戏账号名
     * 未必一致（鲸宝发出去的话显示在账号名下）→ 把自己的话建成了"别人"的卡。
     * 这里把同名卡清掉；以后自己的话由 markSelfSent（发送层原文）直接落盘，不再靠名字猜。
     */
    private fun purgeSelfCard() {
        val own = try { com.skyai.assistant.core.Config.ownName.trim() } catch (_: Throwable) { "" }
        if (own.isEmpty()) return
        synchronized(persons) {
            val hit = persons.values.filter { it.name.trim() == own }
            if (hit.isEmpty()) return
            hit.forEach {
                Logx.ok("人像清洗：删除「${it.name}」——这是我自己的名字，不是别人（${it.msgs.size} 条聊天、${tagCount(it)} 条档案）")
                persons.remove(it.id)
            }
            save()
        }
    }

    /**
     * v8.19g296cg173（用户 12-01 15:56）：**生日是单值 + 否定句不作数**。
     * 实测 DeepSeek 的档案被写成了「生日是11月10号 / 生日不是11月10号 / 生日是12月3号」——
     * 后两条是鲸宝自己答错后被总结进去的。这里：先丢掉"不是/并非"这类否定条目，
     * 仍有多个就只留**最早**那条（第一次说出自己生日的那句最可信）。
     */
    private fun purgeBirthdayConflict() {
        var changed = false
        synchronized(persons) {
            for (p in persons.values) {
                val list = p.profile["生日"] ?: continue
                if (list.isEmpty()) continue
                val positive = list.filterNot { it.contains("不是") || it.contains("并非") || it.contains("不对") }
                val keep = positive.take(1)
                if (keep == list) continue
                Logx.ok("人像清洗：「${p.name}」生日 ${list.joinToString("/")} → ${keep.joinToString("/").ifEmpty { "（空）" }}")
                if (keep.isEmpty()) p.profile.remove("生日") else p.profile["生日"] = keep.toMutableList()
                syncFacts(p)
                changed = true
            }
            if (changed) save()
        }
    }

    private fun purgeSentenceNamedCards() {
        val sentenceChars = "了你我他她它吗呢吧啊呀嘛啥怎哪是不没在就想要会有个好像觉得其实然后因为所以如果但是" +
            "谁哪里什为什跟和与把被让给这那太都也很最再说看去来"
        fun isSentenceName(name: String): Boolean {
            val t = name.trim()
            if (t.isEmpty() || t == "未知") return true
            if (t.length > 16) return true
            if (t.any { it.isWhitespace() }) return true
            if (t.any { it in "，。！？…,.!?、；：~～（）()【】[]「」“”\"'《》" }) return true
            return t.any { it in sentenceChars }
        }
        synchronized(persons) {
            val bad = persons.values.filter { isSentenceName(it.name) }
            if (bad.isEmpty()) return
            val backup = StringBuilder()
            for (p in bad) {
                Logx.ok("人像清洗：删除误当人名的「${p.name}」（${p.msgs.size} 条聊天、${tagCount(p)} 条档案）")
                backup.append(JSONObject().put("name", p.name).put("msgs", p.msgs.size)
                    .put("tags", tagCount(p)).put("affinity", p.affinity).toString()).append('\n')
                persons.remove(p.id)
            }
            try {
                val old = sp.getString("persona_purged_backup", "") ?: ""
                sp.edit().putString("persona_purged_backup", (old + backup).takeLast(20000)).apply()
            } catch (_: Throwable) {}
            save()
        }
    }

    // ---------------------------------------------------------------- 识别

    /** 归一化衣服特征：去空格/标点/小写，便于匹配 */
    private fun normOutfit(s: String): String =
        s.replace(Regex("[\\s\\p{P}\\p{S}]"), "").lowercase()

    /** 衣服相似度判断：完全相等、或一方包含另一方（长词）、或词元 Jaccard 相似 */
    private fun outfitSimilar(a: String, b: String): Boolean {
        val na = normOutfit(a); val nb = normOutfit(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.length >= 4 && nb.length >= 4 && (na.contains(nb) || nb.contains(na))) return true
        // 词元重叠：按颜色/部件词切分
        val ta = na.chunked(2).toSet()
        val tb = nb.chunked(2).toSet()
        val inter = ta.intersect(tb).size
        val union = ta.union(tb).size
        return union > 0 && inter.toFloat() / union > 0.45f
    }

    /**
     * 严谨识别玩家（昵称优先 > 衣服特征 > 都不给就不建人）：
     *  - 有昵称：先用昵称精确匹配；匹配不到再看衣服；
     *  - 无昵称但有衣服特征：按衣服匹配已有或新建"陌生人X"；
     *  - 昵称和衣服都没有：返回 null（不猜测、不乱建人）。
     * 识别到的昵称会回填给衣服匹配到的对象（陌生人 → 真实昵称）。
     */
    fun identify(outfit: String, nameHint: String): Person? {
        synchronized(persons) {
            val now = System.currentTimeMillis()
            val hint = nameHint.trim().take(20)
            val hasName = hint.isNotBlank() && hint != "未知"

            // ① 有昵称 → 昵称匹配（先精确，再相似；相似命中自动合并重复项）
            if (hasName) {
                persons.values.firstOrNull { it.name == hint }?.let { hit ->
                    hit.outfit = outfit.ifBlank { hit.outfit }
                    hit.lastSeen = now
                    save()
                    return hit
                }
                // 昵称相似匹配（视觉转录可能有错字/后缀差异），命中后自动合并同名重复项
                val similar = persons.values.filter {
                    nameSimilar(it.name, hint, outfitA = it.outfit, outfitB = outfit)
                }
                if (similar.isNotEmpty()) {
                    // v8.19g273：keep 取「质量键最高」（干净度 > 汉字数 > 长度）——
                    //   实弹：-VIVOI正/小号(310) 曾险胜 vivo正小号(307) 抢走枢纽 ✗
                    val keep = similar.maxByOrNull { nameQualityKey(it) } ?: similar.first()
                    keep.outfit = outfit.ifBlank { keep.outfit }
                    keep.lastSeen = now
                    // v8.19g272：**治「变体漂移」** —— 名字只在更完整时升级；其余保留现名。
                    // v8.19g273：**干净读法纠正脏名字** —— 现名含杂符号（-VIVOI正/小号）而 hint 干净
                    //   （vivo正小号）且 Dice 相似 ⇒ 用 hint 纠正（好友真名最终自动回来 ✓）
                    val nk = normName(keep.name); val nh = normName(hint)
                    val nkDirty = !isCleanName(keep.name)
                    if (nh.length > nk.length && nh.contains(nk)) keep.name = hint
                    else if (nkDirty && isCleanName(hint) && nameDice(keep.name, hint)) {
                        keep.name = hint
                        Logx.i("人像记忆：名字纠正「${keep.name}」←「$hint」（原名为带杂符号的读法）")
                    }
                    // 合并其余重复项到 keep（聊天记录/爱好/好感度）
                    similar.filter { it !== keep }.forEach { mergeInto(keep, it) }
                    Logx.i("人像记忆：昵称相似「${similar.joinToString("/") { it.name }}」归并为「${keep.name}」")
                    save()
                    return keep
                }
            }
            // ② 衣服特征匹配（昵称未匹配到时）
            if (outfit.isNotBlank()) {
                for (p in persons.values) {
                    if (outfitSimilar(p.outfit, outfit)) {
                        p.outfit = outfit // 用最新描述
                        p.lastSeen = now
                        // 补上真实昵称（之前靠衣服记为陌生人时）
                        if (hasName && isStrangerName(p.name)) p.name = hint
                        save()
                        return p
                    }
                }
            }
            // ③ 新建：**只建有名有姓的**（用户 13:24「陌生人不登记」）——
            //   原来没昵称但有衣服时会造一个「陌生人a/b/c」，人像页里全是这种东西，
            //   而且这些名字会进 knownPlayerNames → 玩家说"陌生人"三个字永远不回。
            //   现在：没有节点树/上线提示给的真名 → 不建档（返回 null），
            //   宁可这次不关联人像，也不造假身份。
            val p = if (hasName) create(hint, outfit) else null
            if (p != null) {
                Logx.i("人像记忆：识别到新玩家「${p.name}」（${outfit.ifBlank { "无衣服信息" }}）")
                consolidate()   // v8.19g272：新建是变体产生/收敛的时机，顺手全库归并一次
            }
            return p
        }
    }

    private fun isStrangerName(n: String) = n.startsWith("陌生人")

    /** v8.19g272：汉字计数 —— 真实昵称汉字多、OCR 乱码读法拉丁多（VIVOIFIN号 只有 1 个汉字），
     *  归并选 keep 时按「汉字数优先、再取长度」，防止乱码条目抢枢纽位 ✗ */
    private fun hanziCount(s: String): Int = s.count { it.code in 0x4E00..0x9FFF }

    /** v8.19g273：**名字质量键**（归并/识别选 keep 用）——
     *  **干净度最高优先**：只含 汉字/字母/数字 = 干净读法（实弹「vivo正小号」）；
     *  含杂符号（-VIVOI正/小号 的 - 和 /）= OCR 拼接产物，长度再长也不能当规范名 ✗
     *  实测教训：旧键「汉字数*100+长度」下 -VIVOI正/小号(310) 险胜 vivo正小号(307) 抢走枢纽，
     *  好友真名被当变体吞掉 ✗ —— 干净 +10000 后稳赢。 */
    private fun isCleanName(s: String): Boolean =
        s.isNotEmpty() && s.all {
            it.code in 0x4E00..0x9FFF || it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9'
        }

    private fun nameQualityKey(p: Person): Int =
        (if (isCleanName(p.name)) 10000 else 0) + hanziCount(p.name) * 100 + p.name.length

    /** LCS 长度（昵称变体归并用） */
    private fun lcsLen(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1] + 1
            else maxOf(dp[i - 1][j], dp[i][j - 1])
        }
        return dp[a.length][b.length]
    }

    /** v8.19g272：**强信号**——包含关系（ivo正小号 ⊂ vivo正小号）：直接算同一人的读法 */
    private fun nameContains(a: String, b: String): Boolean {
        val na = normName(a); val nb = normName(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        return na == nb || (na.length >= 2 && nb.length >= 2 && (na.contains(nb) || nb.contains(na)))
    }

    /** v8.19g272：**弱信号**——LCS Dice ≥0.6（双方 ≥4 字、长度差 ≤4）：
     *  治 VIVOIFIN号 vs vivo正小号（0.62）这类乱码插入读法。
     *   它分不清「同一人的乱码变体」和「只差 1 字的两个人」（vivo正小号 vs vivo大小号 0.857）
     *  ⇒ 调用方必须用衣服特征交叉验证（outfitOK），不能单独当合并依据。 */
    private fun nameDice(a: String, b: String): Boolean {
        val na = normName(a); val nb = normName(b)
        if (na.length >= 4 && nb.length >= 4 && kotlin.math.abs(na.length - nb.length) <= 4) {
            val l = lcsLen(na, nb)
            if (2f * l / (na.length + nb.length) >= 0.6f) return true
        }
        return false
    }

    /** v8.19g272：**颜色词冲突**（比 outfitSimilar 更适合当「明确不同」的门禁）——
     *  outfitSimilar 的 bigram Jaccard 对转录粒度波动太敏感：
     *  「粉紫色长斗篷」vs「粉色斗篷」（同一个人）只有 0.14 <0.45 被判"不同" → 会把该合并的变体挡住 ✗
     *  改判：提取颜色词（白黑红蓝绿黄紫粉灰棕金银橙青），双方都提了颜色且**集合完全不相交**才算明确不同：
     *  {粉,紫}∩{粉} 非空 → 同人 ✓；{白}∩{蓝} 空 → 两个人 ✓ */
    private fun colorConflict(a: String, b: String): Boolean {
        val colors = "白黑红蓝绿黄紫粉灰棕金银橙青"
        val ca = colors.filter { it in a }
        val cb = colors.filter { it in b }
        if (ca.isEmpty() || cb.isEmpty()) return false   // 没提颜色 = 无从冲突
        return ca.none { it in cb }
    }

    /** v8.19g272：合并判据 = 强信号直接算；弱信号（仅 Dice）要求衣服佐证 */
    private fun nameSimilar(a: String, b: String, outfitA: String = "", outfitB: String = ""): Boolean {
        if (a == b) return true
        if (a.isBlank() || b.isBlank()) return false
        if (nameContains(a, b)) return true
        if (nameDice(a, b)) {
            // 衣服交叉验证：双方都有描述且**颜色明确冲突** → 是两个人（苹果小号 vs 苹果大号 同屏）
            if (outfitA.isNotBlank() && outfitB.isNotBlank() && colorConflict(outfitA, outfitB))
                return false
            return true
        }
        return false
    }

    private fun normName(s: String): String = s.replace(Regex("[\\s\\p{P}\\p{S}]"), "").lowercase()

    /** 把 drop 的聊天记录/档案合并进 keep，好感度取平均，然后删除 drop */
    private fun mergeInto(keep: Person, drop: Person) {
        synchronized(persons) {
            mergeMsgs(keep, drop)
            mergeProfile(keep, drop)
            keep.affinity = ((keep.affinity + drop.affinity) / 2).coerceIn(0, 100)
            keep.lastSeen = maxOf(keep.lastSeen, drop.lastSeen)
            persons.remove(drop.id)
        }
    }

    /** v8.19g296cg139：两人合并时聊天记录按时间归并（旧版本迁移来的无时间消息排在最前） */
    private fun mergeMsgs(keep: Person, drop: Person) {
        if (drop.msgs.isEmpty()) return
        keep.msgs.addAll(drop.msgs)
        keep.msgs.sortBy { it.at }
        // 已总结条数只能沿用 keep 的（drop 那部分重新当作新消息，下次总结会覆盖到）
        keep.sumCount = keep.sumCount.coerceAtMost(keep.msgs.size)
        trimLog(keep)
        syncChatLog(keep)
    }

    /** v8.19g296cg138：档案合并（按分类去重并入），合并后刷新 facts 镜像 */
    private fun mergeProfile(keep: Person, drop: Person) {
        drop.profile.forEach { (c, items) ->
            val list = keep.profile.getOrPut(c) { mutableListOf() }
            items.filter { it !in list }.forEach { list.add(it) }
        }
        syncFacts(keep)
    }

    /**
     * v8.19g296cg137（用户 11-30「我在人像记忆界面登记了个人，神经元界面里找不到」）：
     * **手动新增一个人像**。
     *  背景：人像页的「登记」只调 NameLearner.addManual（意思是"这串字是名字"），
     *  从来不创建 PersonaMemory 人像；而星图读的是 PersonaMemory.list()
     *  → 登记完的人在星图里根本不存在。这里补上建人像这一步。
     *  同名已存在 → 直接返回它（不重复建）。
     */
    @Synchronized
    fun addManual(name: String): Person? {
        val n = name.trim()
        if (n.isBlank()) return null
        persons.values.firstOrNull { it.name == n }?.let { return it }
        return create(n, "manual:$n")
    }

    private fun create(name: String, outfit: String): Person {
        val p = Person(
            id = "p${System.currentTimeMillis()}_${strangerIdx}",
            name = name,
            outfit = outfit,
            affinity = 80,
            chatLog = mutableListOf(),
            facts = mutableListOf(),
            lastSeen = System.currentTimeMillis()
        )
        persons[p.id] = p
        save()
        return p
    }

    /**
     * 记录一条聊天（isSelf=true 表示鲸宝自己说的话）。
     *
     * v8.19g296cg139（用户 11-30）：
     *  - 每条带**记录时间**（Msg.at）；
     *  - **滞回删除**：到了 [LOG_HI]=400 条才删最久远的、一次删回 [LOG_LO]=300 条——
     *    平时不动，不会"一直在后台频繁删"；
     *  - `chatLog` 同步为扁平镜像（AutoEngine 提示词注入继续读它，零改动）。
     *    调用方已经保证：分不清是谁的消息不会调到这里。
     */
    fun recordChat(personId: String, isSelf: Boolean, text: String) {
        if (text.isBlank()) return
        synchronized(persons) {
            val p = persons[personId] ?: return
            val t = text.trim()
            // v8.19g296cg169：**同一句 60 秒内不重复写**——快通道和主循环可能都记一次
            val last = p.msgs.lastOrNull()
            if (last != null && last.self == isSelf && last.text == t &&
                System.currentTimeMillis() - last.at < 60_000L
            ) return
            p.msgs.add(Msg(System.currentTimeMillis(), isSelf, t))
            trimLog(p)
            syncChatLog(p)
            save()
        }
    }

    /** v8.19g296cg168：校正用的归一化（去标点/空白、小写） */
    private fun cnorm(s: String): String {
        val sb = StringBuilder()
        for (c in s.lowercase()) if (c.isLetterOrDigit()) sb.append(c)
        return sb.toString()
    }

    /**
     * v8.19g296cg168（用户 12-01 15:27「C 也可以作辅助校准：玩家主动打开聊天记录就立刻查一遍，
     *   有错的改正」）：**按内容反查这句话现在记在谁名下**。
     * @return (personId, isSelf)；同一句话被多人说过/找不到 → null（不校正）
     */
    fun findTextOwner(text: String): Pair<String, Boolean>? {
        val n = cnorm(text)
        if (n.length < 2) return null
        synchronized(persons) {
            var hitPid: String? = null
            var hitSelf = false
            var ambiguous = false
            for (p in persons.values) {
                for (m in p.msgs) {
                    if (cnorm(m.text) != n) continue
                    if (hitPid != null && hitPid != p.id) { ambiguous = true; break }
                    hitPid = p.id; hitSelf = m.self
                }
                if (ambiguous) break
            }
            return if (!ambiguous && hitPid != null) hitPid to hitSelf else null
        }
    }

    /**
     * 把一句记错人的话从 oldPid 名下挪到 newPid（面板给了确定名字 → 以面板为准）。
     * @return 是否真的移动了
     */
    fun moveChat(oldPid: String, newPid: String, text: String): Boolean {
        if (oldPid == newPid) return false
        val n = cnorm(text)
        synchronized(persons) {
            val from = persons[oldPid] ?: return false
            val to = persons[newPid] ?: return false
            val idx = from.msgs.indexOfLast { cnorm(it.text) == n }
            if (idx < 0) return false
            val m = from.msgs.removeAt(idx)
            to.msgs.add(Msg(m.at, m.self, m.text))
            syncChatLog(from); syncChatLog(to)
            save()
            return true
        }
    }

    /** 聊天记录滞回删除：≥400 条时删到 300 条 */
    private fun trimLog(p: Person) {
        if (p.msgs.size < LOG_HI) return
        val drop = p.msgs.size - LOG_LO
        // 被删的那一段里还没总结过的条数（正常情况下每小时会总结一次，很少出现）
        val lostUnsummarized = (drop - p.sumCount).coerceAtLeast(0)
        if (lostUnsummarized > 0) {
            Logx.i("人像记忆：「${p.name}」聊天记录 ${p.msgs.size}→$LOG_LO 条，其中 $lostUnsummarized 条未总结即被裁掉")
        }
        repeat(drop) { p.msgs.removeAt(0) }
        p.sumCount = (p.sumCount - drop).coerceAtLeast(0)
    }

    /** chatLog = msgs 的扁平镜像 */
    private fun syncChatLog(p: Person) {
        p.chatLog.clear()
        p.msgs.forEach { p.chatLog.add((if (it.self) "我说：" else "对方说：") + it.text) }
    }

    // ---------------------------------------------------------------- AI 总结

    private val summarizing = HashSet<String>()

    fun isSummarizing(id: String): Boolean = synchronized(summarizing) { id in summarizing }
    fun anySummarizing(): Boolean = synchronized(summarizing) { summarizing.isNotEmpty() }
    internal fun setSummarizing(id: String, on: Boolean) {
        synchronized(summarizing) { if (on) summarizing.add(id) else summarizing.remove(id) }
    }

    /**
     * 需要总结的人：距上次总结 ≥ [minIntervalMs]，**且有未总结的新消息**（≥ [minNew] 条）。
     * 没有新聊天的人直接跳过——"不用去麻烦 AI 总结这个人"。
     */
    fun dueForSummary(now: Long, minIntervalMs: Long, minNew: Int): List<Person> {
        synchronized(persons) {
            return persons.values.filter {
                it.msgs.size > it.sumCount && (it.msgs.size - it.sumCount) >= minNew &&
                    now - it.lastSumAt >= minIntervalMs
            }.sortedByDescending { it.msgs.size - it.sumCount }
        }
    }

    /** 上次总结之后的新消息 */
    fun newMsgsSince(p: Person): List<Msg> {
        synchronized(persons) {
            if (p.sumCount >= p.msgs.size) return emptyList()
            return p.msgs.subList(p.sumCount, p.msgs.size).toList()
        }
    }

    /**
     * 把一次总结结果写回：
     *  - 档案**追加**（同分类已有相同的条目跳过；已有的绝不删改）→ "苹果"不会被后来的"橘子"顶掉；
     *  - 好感 += delta（0~100）；
     *  - 记录本次时间与已处理条数。
     * @return 实际新增的档案条数
     */
    fun applySummary(personId: String, tags: Map<String, List<String>>, affinityDelta: Int,
                     processedCount: Int, now: Long): Int {
        synchronized(persons) {
            val p = persons[personId] ?: return 0
            var added = 0
            tags.forEach { (c, items) -> items.forEach { if (addTagLocked(p, c, it)) added++ } }
            if (affinityDelta != 0) {
                p.affinity = (p.affinity + affinityDelta).coerceIn(0, 100)
            }
            p.lastSumAt = now
            p.sumCount = processedCount.coerceIn(0, p.msgs.size)
            syncFacts(p)
            save()
            return added
        }
    }

    /** 总结失败也要记一下时间（一小时后再试），已处理条数不动 → 这些消息下次还会被总结 */
    fun markSummaryAttempt(personId: String, now: Long) {
        synchronized(persons) {
            val p = persons[personId] ?: return
            p.lastSumAt = now
            save()
        }
    }

    /** addTag 的内部版（调用方已持有 persons 锁） */
    private fun addTagLocked(p: Person, category: String, item: String): Boolean {
        val s = item.trim()
        if (s.isEmpty()) return false
        val ct = catOf(category) ?: CATEGORIES.first { it.name == "爱好" }
        val list = p.profile.getOrPut(ct.name) { mutableListOf() }
        if (list.contains(s)) return false
        list.add(s)
        // v8.19g296cg153（用户 12-01「有些可以遗忘，有些没必要」）：超过该分类保留上限 → **丢最旧的**。
        // 爱好/爱吃的/不喜欢/生日 keep=40（相当于不遗忘）；口癖 12、身份 8（会换代）。
        while (list.size > ct.keep) list.removeAt(0)
        return true
    }

    /** 手动调整好感度（-100~+100 增量，夹在 0~100） */
    fun adjustAffinity(personId: String, delta: Int): Int {
        synchronized(persons) {
            val p = persons[personId] ?: return 0
            p.affinity = (p.affinity + delta).coerceIn(0, 100)
            save()
            return p.affinity
        }
    }

    /** 手动设置好感度 */
    fun setAffinity(personId: String, v: Int) {
        synchronized(persons) {
            val p = persons[personId] ?: return
            p.affinity = v.coerceIn(0, 100)
            save()
        }
    }

    /**
     * v8.19g296cg138：**按分类添加一条档案**（三级页「+」）。
     * 同分类下重复的条目不重复加；空串忽略。@return 是否真的加进去了。
     */
    fun addTag(personId: String, category: String, item: String): Boolean {
        synchronized(persons) {
            val p = persons[personId] ?: return false
            if (!addTagLocked(p, category, item)) return false
            syncFacts(p)
            save()
            return true
        }
    }

    /** v8.19g296cg138：删除某分类下第 index 条 */
    fun removeTag(personId: String, category: String, index: Int) {
        synchronized(persons) {
            val p = persons[personId] ?: return
            val list = p.profile[category] ?: return
            if (index in list.indices) {
                list.removeAt(index)
                if (list.isEmpty()) p.profile.remove(category)
                syncFacts(p)
                save()
            }
        }
    }

    /** 档案条目总数 */
    fun tagCount(p: Person): Int = p.profile.values.sumOf { it.size }

    /** facts = profile 的扁平镜像（"分类：条目"） */
    private fun syncFacts(p: Person) {
        p.facts.clear()
        p.profile.forEach { (c, items) -> items.forEach { p.facts.add("$c：$it") } }
    }

    /** 兼容旧入口：原「加特点/爱好」→ 归到「爱好」分类 */
    fun setFact(personId: String, fact: String) {
        addTag(personId, "爱好", fact)
    }

    /** 兼容旧入口：按 facts 扁平下标删（映射回 profile） */
    fun removeFact(personId: String, index: Int) {
        synchronized(persons) {
            val p = persons[personId] ?: return
            if (index !in p.facts.indices) return
            var k = 0
            for ((c, items) in p.profile) {
                for (j in items.indices) {
                    if (k == index) {
                        items.removeAt(j)
                        if (items.isEmpty()) p.profile.remove(c)
                        syncFacts(p)
                        save()
                        return
                    }
                    k++
                }
            }
        }
    }

    fun rename(personId: String, newName: String) {
        if (newName.isBlank()) return
        synchronized(persons) {
            val p = persons[personId] ?: return
            p.name = newName.trim()
            save()
        }
    }

    /**
     * 合并两个人（v8.17i）：keep 保留、drop 并入。
     *  - 聊天记录合并、爱好去重合并
     *  - 好感度取**高**的
     *  - 最后出现时间取新的；衣服特征 keep 为空才用 drop 的
     *  - 名字默认保留 keep 的（由 UI 按选中顺序决定谁当 keep）
     * @return 合并后保留的那个人
     */
    fun mergePersons(keepId: String, dropId: String): Person? {
        synchronized(persons) {
            val keep = persons[keepId] ?: return null
            if (keepId == dropId) return keep
            val drop = persons[dropId] ?: return null
            mergeMsgs(keep, drop)
            mergeProfile(keep, drop)
            keep.affinity = maxOf(keep.affinity, drop.affinity)
            keep.lastSeen = maxOf(keep.lastSeen, drop.lastSeen)
            if (keep.outfit.isBlank()) keep.outfit = drop.outfit
            persons.remove(dropId)
            save()
            Logx.i("人像记忆：已合并「${drop.name}」→「${keep.name}」（好感度取高 ${keep.affinity}）")
            return keep
        }
    }

    /** v8.19g272：全库自动归并变体（治「学出大量变体且不会自己合并」）——
     *  两两 nameSimilar 的条目合并为一条，**保留名字最长的**（最接近玩家真实全名）。
     *  调用时机：identify() 新建玩家后（变体产生/收敛的时机）；@return 合并条数。 */
    fun consolidate(): Int {
        var merged = 0
        synchronized(persons) {
            // 排序：质量键（干净度 > 汉字数 > 长度），防乱码/杂符号读法抢枢纽位
            val vals = persons.values
                .sortedWith(compareByDescending { nameQualityKey(it) })
                .toMutableList()
            var i = 0
            while (i < vals.size) {
                val a = vals[i]
                if (persons[a.id] == null || isStrangerName(a.name)) { i++; continue }
                var j = i + 1
                var acted = false
                while (j < vals.size) {
                    val b = vals[j]
                    if (persons[b.id] != null && !isStrangerName(b.name) &&
                        nameSimilar(a.name, b.name, outfitA = a.outfit, outfitB = b.outfit)) {
                        // a 已是「汉字数最多/最长」的（排序保证）→ b 并入 a
                        mergePersons(a.id, b.id)
                        merged++
                        vals.removeAt(j)   // b 已删，新元素补位，不 j++
                        acted = true
                    } else j++
                }
                if (!acted) i++
            }
        }
        if (merged > 0) Logx.i("人像记忆：自动归并变体 $merged 条（保留最完整名字）")
        return merged
    }

    fun get(id: String): Person? = synchronized(persons) { persons[id] }

    /** 清空所有人的聊天记录（保留人物身份/好感度/档案）——"新建对话"用 */
    fun clearChats() {
        synchronized(persons) {
            persons.values.forEach {
                it.msgs.clear()
                it.chatLog.clear()
                it.sumCount = 0
            }
            save()
        }
        Logx.i("已清空全部人物聊天记录")
    }

    fun list(): List<Person> = synchronized(persons) { persons.values.toList() }

    fun clear() {
        synchronized(persons) {
            persons.clear()
            strangerIdx = 0
            save()
        }
        Logx.i("人像记忆已清空")
    }

    /** 删除单个玩家（v8.17i） */
    fun remove(id: String) {
        synchronized(persons) {
            if (persons.remove(id) != null) {
                save()
                Logx.i("已删除玩家：$id")
            }
        }
    }

    /** 按名字清理误录的人像（v8.17p：把"禁阁/晨岛"等地图名当成玩家的脏数据） */
    fun purgeNames(badNames: Set<String>) {
        synchronized(persons) {
            val bad = persons.values.filter { it.name in badNames }.map { it.id }
            if (bad.isEmpty()) return
            bad.forEach { persons.remove(it) }
            save()
            Logx.i("清理误录人像（地图名）：${bad.size} 条")
        }
    }

    /** 好感度档位描述（用于提示词） */
    fun affinityTone(a: Int): String = when {
        a >= 85 -> "非常亲密热情"
        a >= 70 -> "友好亲切"
        a >= 55 -> "普通客气"
        a >= 40 -> "有点疏远"
        else -> "冷淡敷衍"
    }

    // ---------------------------------------------------------------- 持久化

    fun save() {
        if (!::sp.isInitialized) return
        try {
            val arr = JSONArray()
            persons.values.forEach { p ->
                // v8.19g296cg138：结构化档案（分类 → 条目）；facts 仍写，旧版本回滚也能读到
                val pj = JSONObject()
                p.profile.forEach { (c, items) ->
                    pj.put(c, JSONArray().apply { items.forEach { put(it) } })
                }
                // v8.19g296cg139：带时间的结构化聊天记录；log（扁平字符串）仍写，旧版本回滚也能读
                val mj = JSONArray()
                p.msgs.forEach { m ->
                    mj.put(JSONObject().put("t", m.at).put("s", if (m.self) 1 else 0).put("x", m.text))
                }
                arr.put(JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("outfit", p.outfit)
                    .put("affinity", p.affinity)
                    .put("log", JSONArray().apply { p.chatLog.forEach { put(it) } })
                    .put("msgs", mj)
                    .put("facts", JSONArray().apply { p.facts.forEach { put(it) } })
                    .put("profile", pj)
                    .put("sumAt", p.lastSumAt)
                    .put("sumN", p.sumCount)
                    .put("last", p.lastSeen))
            }
            sp.edit().putString(KEY, arr.toString()).apply()
        } catch (e: Exception) { Logx.err("人像记忆保存失败：${e.message}") }
    }

    /** v8.19g296cg72（用户 13:18 / 13:20「我们有准确的名字获取途径，就节点树，统一改成这个」）：
     *  **建档用的名字是否有效**——只接受节点树/系统消息给的、纯汉字/字母/数字的名字。
     *  复用已有的 isCleanName（更严：只含汉字/字母/数字，含空格/符号/emoji 一律 false），
     *  再加长度与占位符判断。 */
    private fun isValidPersonName(n: String): Boolean {
        val s = n.trim()
        if (s.length !in 2..12) return false
        if (!isCleanName(s)) return false
        // v8.19g296cg72（用户 13:24「陌生人不登记」）：**含"陌生人"的一律不是名字**
        if (s.contains("陌生人")) return false
        if (s in setOf(
                "陌生", "玩家", "在场玩家", "未知",
                "我", "自己", "对方", "有人", "某人", "路人"
            )
        ) return false
        return true
    }

    private fun load() {
        try {
            val s = sp.getString(KEY, "[]") ?: "[]"
            val arr = JSONArray(s)
            var maxIdx = 0
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val log = ArrayList<String>()
                o.optJSONArray("log")?.let { la -> for (j in 0 until la.length()) log.add(la.optString(j)) }
                val facts = ArrayList<String>()
                o.optJSONArray("facts")?.let { fa -> for (j in 0 until fa.length()) facts.add(fa.optString(j)) }
                // v8.19g296cg139：读带时间的聊天记录；没有就由低版本的 log（"我说：/对方说：" 字符串）迁移
                //   ——**覆盖安装后已有的聊天记录同步进三级界面**（用户要求），没有时间的记 at=0。
                val msgs = ArrayList<Msg>()
                o.optJSONArray("msgs")?.let { ma ->
                    for (j in 0 until ma.length()) {
                        val mo = ma.optJSONObject(j) ?: continue
                        val t = mo.optString("x", "").trim()
                        if (t.isNotEmpty()) msgs.add(Msg(mo.optLong("t", 0L), mo.optInt("s", 0) == 1, t))
                    }
                }
                if (msgs.isEmpty() && log.isNotEmpty()) {
                    log.forEach { raw ->
                        val self = raw.startsWith("我说：")
                        val body = raw.substringAfter("：", raw).trim()
                        if (body.isNotEmpty()) msgs.add(Msg(0L, self, body))
                    }
                }
                // v8.19g296cg138：读结构化档案；没有就用旧 facts 迁移（"分类：条目" 还原分类，其余归「爱好」）
                val profile = LinkedHashMap<String, MutableList<String>>()
                o.optJSONObject("profile")?.let { pj ->
                    pj.keys().forEach { k ->
                        val items = ArrayList<String>()
                        pj.optJSONArray(k)?.let { a -> for (j in 0 until a.length()) items.add(a.optString(j)) }
                        if (items.isNotEmpty()) profile[k] = items
                    }
                }
                if (profile.isEmpty() && facts.isNotEmpty()) {
                    facts.forEach { f ->
                        val idx = f.indexOf("：")
                        val cat = if (idx > 0) f.substring(0, idx) else ""
                        val body = if (idx > 0) f.substring(idx + 1) else f
                        if (catOf(cat) != null) {
                            profile.getOrPut(cat) { mutableListOf() }.add(body)
                        } else {
                            profile.getOrPut("爱好") { mutableListOf() }.add(f)
                        }
                    }
                }
                // v8.19g296cg72（用户 13:24「陌生人不登记」）：**非法名字直接不加载**——
                //  原来会改成「陌生人a」保留，但人像页里一堆陌生人，而且这些名字会进
                //  knownPlayerNames → 玩家说"陌生人"永不回复。宁可不显示这条。
                val nm = o.optString("name", "陌生人")
                if (!isValidPersonName(nm)) {
                    Logx.i("人像记忆：跳过非法名字「${nm.take(14)}」")
                    continue
                }
                val m = Regex("陌生人([a-z])").find(nm)
                if (m != null) maxIdx = maxOf(maxIdx, m.groupValues[1][0] - 'a' + 1)
                val p = Person(
                    id = o.optString("id", "p$i"),
                    name = nm,
                    outfit = o.optString("outfit", ""),
                    affinity = o.optInt("affinity", 80),
                    chatLog = log,
                    facts = facts,
                    lastSeen = o.optLong("last", 0L),
                    profile = profile,
                    msgs = msgs,
                    lastSumAt = o.optLong("sumAt", 0L),
                    sumCount = o.optInt("sumN", 0)
                )
                syncFacts(p)      // facts 以 profile 为准重算
                syncChatLog(p)    // chatLog 以 msgs 为准重算（刚迁移完的旧记录也在这里同步）
                p.sumCount = p.sumCount.coerceIn(0, p.msgs.size)
                persons[p.id] = p
            }
            strangerIdx = maxIdx
        } catch (e: Exception) { Logx.err("人像记忆读取失败：${e.message}") }
    }
}
