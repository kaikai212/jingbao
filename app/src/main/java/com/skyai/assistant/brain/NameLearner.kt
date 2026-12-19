package com.skyai.assistant.brain

import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import java.util.Collections

/**
 * 人名学习器 v3：光遇玩家头顶常驻昵称（如"示例玩家"），OCR 每帧都能读到，
 * 会被误当成"别人说话"而触发回复。
 *
 * 规则（用户提供，2026-10-05 更新）：
 *  - v8.19g213：昵称**不再限纯汉字 1~4 字** —— 实弹"vivo正小号"（中英混合 7 字符）被旧规则
 *    全线拒收 → 登记不了、学不了。新规则：中英文/数字混合，2~12 字符。
 *  - 自动学习路径额外要求**至少含 1 个汉字**（防纯拉丁 OCR 乱码 TVUVL/VOL 学成人名）；
 *    **手动登记**不受此限（用户亲手输入的信任）。
 *  - 90s 内出现 **≥2 次** 即判定为人名候选（走 AI 验证）。
 *  - 学习到的名字**持久化**，下次启动直接认得，不用重新积累。
 *  - 人像记忆（PersonaMemory）里已记录的名字 = 直接认定为已知人名。
 *  - 自己的名字（Config.ownName）**永远不算**陌生昵称，避免把"别人叫我"当成噪音。
 */
object NameLearner {

    /** v8.19g213：名字合法字符 = 汉字 / 英文字母 / 数字 */
    private fun isNameChar(c: Char): Boolean =
        c.code in 0x4E00..0x9FFF || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9'

    /** 含至少一个汉字（自动学习防纯拉丁乱码） */
    private fun hasCJK(s: String): Boolean = s.any { it.code in 0x4E00..0x9FFF }

    /** text -> 最近出现的时间戳列表 */
    private val seen = HashMap<String, MutableList<Long>>()

    /** 已学会的名字（含持久化历史 + 本轮新学的） */
    @Volatile
    var names: Set<String> = Collections.emptySet()
        private set

    private var lastPersist = 0L

    /** v8.19g198：**前缀证据表** —— 「X：内容」里每个 X 后面跟过哪些不同的内容。
     *  同一个 X 跟过 ≥3 条**不同**内容 ⇒ 铁证是名字（垃圾词做不到：它要么不在前缀位、
     *  要么后面永远跟同一句）。这是替代「AI 猜名字」的客观证据路径。 */
    private val colonSuffix = HashMap<String, MutableSet<String>>()

    /** 常用短句/语气词/UI 词黑名单：出现再多次也不当人名（不然"在吗""嗯嗯"会被当名字永久过滤，导致不回话） */
    private val BLOCKLIST = setOf(
        "在吗", "嗯嗯", "嗯呢", "哈哈", "嘿嘿", "呵呵", "呜呜", "啊啊", "哦哦", "嗯哼",
        "你好", "您好", "再见", "拜拜", "晚安", "早上", "早安", "好的", "是的", "好吧",
        "谢谢", "谢谢啦", "真的", "没错", "可以", "不行", "等等", "喂喂", "咋了", "咋啦",
        "干嘛", "什么", "怎么", "为啥", "为什么", "去哪", "去哪了", "过来", "快来", "救命",
        "来了", "到了", "等我", "走啦", "走了", "没了", "有了", "是吗", "对呀", "好呀",
        "是呀", "嗯呢", "哦哦", "么么", "哈哈", "好吧", "是的呢", "进来", "出去", "开门",
        "别走", "来呀", "走吧", "快走", "小心", "注意", "危险", "等等我", "你看", "看哪",
        "干嘛呢", "干啥", "在干嘛", "忙吗", "有空", "困了", "睡了", "醒了", "回来", "在哪",
        "这里", "那里", "这边", "那边", "我来了", "我走了", "你来了", "你走了",
    ) + setOf(
        "设置", "返回", "确定", "取消", "关闭", "发送", "确认", "添加", "分享", "截图",
        "输入", "消息", "聊天", "好友", "任务", "商城", "动作", "表情", "冥想", "星盘",
        "邀请", "举报", "屏蔽", "牵手", "拥抱", "交流", "点火", "重生", "下一页", "我知道了",
        "跳过", "开始", "继续", "完成", "升级", "兑换", "购买", "出售", "退出", "接受",
    ) + setOf(
        // 光遇地图名（v8.17p：聊天里常说"去禁阁/晨岛见"，高频被误学成人名）
        "禁阁", "晨岛", "云野", "雨林", "暮土", "霞谷", "遇境", "云巢", "伊甸",
        "暴风眼", "方舟", "圣岛", "预言", "追光", "归属", "音韵", "魔法季",
        "禁阁塔内", "禁阁大厅", "暮土大厅", "暮土一图", "云野大厅", "霞谷大厅",
        "雨林神庙", "季节地图", "四龙图", "蟹田", "边陲", "荒漠", "神庙", "蜡庄园",
        "办公室", "共享空间", "八人门", "双人门", "四人门", "先祖", "光翼", "小金人",
    ) + setOf(
        // v8.17z4：用户点名的高频对话词（曾被误学成名字 → 永久过滤不回话，"跳不出/装死"元凶）
        "不是哦", "不是啦", "好无聊", "都不想", "啥啊", "我没", "说话啊", "没有",
        "你是", "你是谁", "我叫啥", "打错了", "好好玩", "行的", "对的呀",
        "可恶", "靠谱", "真聪明", "嗯嗯对", "欧克", "哪部", "个话题", "个话題",
        "这活", "陌生人", "聊天", "你好呀", "下午好", "你好啊", "嗨咯", "咋样",
        "哈哈哈", "嘻嘻", "干啥", "啥", "呗", "哦", "呀", "啊",
    ) + setOf(
        // v8.17z4：设置页/系统 UI 词（截图误读进聊天区）
        "分辨率", "控制", "渐暗", "音频", "商店", "树权子", "视察下", "通用", "显示",
    ) + setOf(
        // v8.19g163：**悬浮窗与 App 自身 UI 的词**。
        // 根因：悬浮窗面板是 wrap_content 高，而"涂掉自己"的矩形写死 dp(244)×dp(460) →
        // 底部 ~74dp（正是 scLog 日志区）从来没被涂掉 → OCR 读到日志文本「引擎：已停止」→
        // 命中冒号前缀硬信号 `^(汉字{1,4})[：:]`（**一次就学**，不走 AI 验证）→ 「引擎」被收编。
        // 涂抹已改用真实测量尺寸修掉，但**这层黑名单要留着兜底**（面板内容再变多时还可能漏）。
        "引擎", "校准", "已停止", "运行中", "未校准", "已校准", "当前行为", "情绪",
        "画面预览", "预览", "折叠", "展开", "登记", "合并", "清空", "测验", "行为",
        "新建对话", "测试发送", "三点坐标", "截图校准", "悬浮窗", "日志", "面板",
        "换行", "回车", "空格", "删除", "长按", "点击", "输入框", "键盘", "光标",
    )

    /** v8.19g272：**单字功能词黑名单**（仅约束手动登记的 1 字名）——
     *  光遇单字昵称（月/喵/光）允许登记；但语气词/代词/数词/方位词这类高频功能字，
     *  登记后对方真说这个字就永久不回话（比漏学严重）→ 直接拒。 */
    private val SINGLE_CHAR_BLOCK = setOf(
        "我", "你", "他", "她", "它", "您", "咱", "谁",
        "的", "了", "是", "不", "没", "在", "这", "那", "有", "个", "来", "去", "说", "要", "想",
        "好", "嗯", "哦", "啊", "呀", "呗", "啥", "吗", "呢", "吧", "啦", "咯", "么", "嘛",
        "哈", "嘿", "喂", "嗨", "哎", "唉", "诶", "喔", "噢", "哇", "呐", "唔", "哼", "嗷",
        "走", "玩", "吃", "睡", "飞", "跑", "跳", "坐", "站", "看", "听", "笑", "哭",
        "一", "二", "三", "四", "五", "六", "七", "八", "九", "十",
        "上", "下", "左", "右", "前", "后", "大", "小", "多", "少", "中", "高", "低",
        "也", "都", "就", "还", "又", "再", "才", "刚", "很", "太", "最", "挺", "真", "别",
        "对", "错", "行", "请", "谢", "拜", "和", "跟", "与", "或", "但", "而", "被", "把",
    )

    /** v8.19g272：单字名变体允许的「尾巴字」（语气词）——"月呀/月月" 认变体，"月亮/月光" 放行 */
    private val SINGLE_TAIL_OK = setOf(
        "呀", "哦", "啊", "呢", "嘛", "吧", "啦", "咯", "哟", "嘿", "哈", "嗷", "呜", "咪", "嗯", "喔",
    )

    /**
     * 每轮巡检调用一次：统计短文本出现频率，更新人名集合。
     *
     * **v8.19g164 —— 根治"乱学人名"**（用户 2026-09-22：「不是打补丁吧，那正常聊天不会也是高频加名字」）
     *
     * 原缺陷：硬信号①「冒号前缀」**只看文本形状、一次就学、完全不看来源**。后果：
     *  · 对方聊天自带冒号 →「我跟你说：…」学成 "我跟你说"、「提醒你：…」学成 "提醒你"
     *  · 悬浮窗日志「引擎：已停止」 → 学成 "引擎"；输入法键盘 → 学成 "换行"
     * 而学错的代价是**永久忽略**（对方真说这个词就不回话）——比漏学严重得多。
     *
     * 两层修正（**刻意不引入"位置约束"**：实测每帧都有 `chat_text` 前景框（如 (226,247)），
     *  真按"必须落在框的 y 带内"过滤会把真聊天文字也拦掉 —— 漏学风险大于收益；
     *  而噪声源头那 74dp 已由"涂掉自己"的尺寸修复堵住，不需要在学名这层再拦一道）：
     *  ① **冒号前缀降级为候选**（不再一次就学）：并入 `seen` 计数，与频率路径共用
     *     「90s 内 ≥2 次 → AI 验证 → 收编」。真名字（悬浮昵称/聊天前缀）会反复出现，
     *     偶发噪声只会出现一次 —— 靠"重复出现"这个客观证据过滤，而不是靠猜文本形状。
     *  ② BLOCKLIST 兜底（悬浮窗/UI 词）+ `loadPersisted()` 启动时清洗存量。
     * 保留：「我叫X / 我是X」仍**一次就学** —— 整行匹配 + 自我声明，误判率极低。
     */
    @Synchronized
    fun observe(texts: List<String>, lines: List<Pair<String, Int>>? = null, now: Long) {
        val cutoff = now - 90_000
        val uniq = texts.map { it.trim() }.distinct()

        // ① 冒号前缀 "名字：内容"（聊天记录面板格式）—— 只**记候选**，不再直接收编
        // （v8.18g154：1~3 → 1~4 字 —— 光遇昵称极限 4 字）
        val colonHit = ArrayList<String>()
        // v8.19g198：**前缀证据制**（替代被停用的「AI 猜名字」，见 AutoEngine 里那段注释）——
        // 「X：内容」中，同一个 X 若跟过 **≥3 条不同内容** ⇒ 铁证是名字，直接收编。
        // 垃圾词做不到这一点：要么根本不在前缀位置，要么后面永远跟同一句内容。
        lines?.forEach { (txt, _) ->
            val m = Regex("^([A-Za-z0-9\\u4e00-\\u9fff]{2,12})[：:]\\s*(\\S.*)$").find(txt.trim())
            if (m != null) {
                val nm = m.groupValues[1]
                val body = m.groupValues[2].trim()
                if (nm !in BLOCKLIST && nm != Config.ownName.trim() && body.isNotEmpty()) {
                    colonHit.add(nm)
                    val set = colonSuffix.getOrPut(nm) { HashSet() }
                    set.add(body.take(24))          // 后缀去重（截断防超长）
                    if (set.size >= 3 && nm !in names) {
                        names = (names + nm).toSet()
                        Config.learnedNames = names.toList()
                        Logx.i("名字证据收编：「$nm」已在 ${set.size} 条不同消息前作前缀 ⇒ 判为人名")
                    }
                }
            }
        }
        // 硬信号②："我叫X / 我是X" → 一次就学（整行匹配 + 自我声明，误判率极低）
        val hard = ArrayList<String>()
        uniq.forEach { t ->
            val m2 = Regex("^我(?:叫|是)([A-Za-z0-9\\u4e00-\\u9fff]{2,12})[，,。!！?？\\s]*$").find(t)
            if (m2 != null && hasCJK(m2.groupValues[1])) hard.add(m2.groupValues[1])
        }
        // （v8.18g149 曾加过「悬浮昵称一次就学」的硬信号③ —— 用户否决：一次就学完全不行，
        //  分不清句子和名字，会学进大量垃圾词。悬浮昵称走下面的频率统计 + AI 验证稳路径。）

        // 频率统计（2~12 字符中英数字、须含汉字，90s ≥2 次）—— 仅作 AI 验证候选，不直接生效。
        // v8.19g213：放宽纯汉字 1~4 → 中英数字混合 2~12（"vivo正小号"类昵称）；
        // 自动学习仍须 hasCJK（纯拉丁读数 TVUVL/VOL 是乱码，不进候选）
        for (t in (uniq + colonHit).distinct()) {
            if (t.length < 2 || t.length > 12) continue
            if (!t.all { isNameChar(it) }) continue
            if (!hasCJK(t)) continue
            if (t in BLOCKLIST) continue                 // 常用短语/UI 词不是名字
            if (t == Config.ownName.trim()) continue   // 自己的名字不算
            val list = seen.getOrPut(t) { ArrayList() }
            list.add(now)
            val iter = list.iterator()
            while (iter.hasNext()) if (iter.next() < cutoff) iter.remove()
        }
        seen.entries.removeIf { it.value.isEmpty() }
        // v8.17z4：纯频率信号不再直接学成名字（同一条短消息会被 OCR 重复读到多次，"不是哦/好无聊"
        // 都能凑满 2 次）。**直接生效的只剩"我叫X"这一条硬信号**；其余一律走 AI 验证。
        val merged = (Config.learnedNames + hard)
            .filter { it !in BLOCKLIST && it != Config.ownName.trim() && it.isNotEmpty() }
            .toSet()
        names = merged
        if (hard.isNotEmpty()) Logx.i("名字硬信号（自报家门）：${hard.joinToString("/")}")
        if (now - lastPersist > 30_000) {
            lastPersist = now
            Config.learnedNames = merged.toList()
        }
    }

    /** 该文本是否被判定为已知人名（含历史/人像记忆/本轮新学） */
    /** v8.19g265：两串的 LCS 覆盖率 = 2*LCS/(len_a+len_b)（0~1） */
    private fun lcsCoverage(a: String, b: String): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1] + 1
            else maxOf(dp[i - 1][j], dp[i][j - 1])
        }
        return 2f * dp[a.length][b.length] / (a.length + b.length)
    }

    fun isName(text: String): Boolean {
        val t = text.trim()
        // v8.19g213：4 → 12（"vivo正小号"类中英混合昵称）；isName 只在已学名字集合 ±编辑距离里匹配
        // v8.19g296cg108（用户 11-30）：12 → 20（长英文昵称，与 addManual/cleanNameForMemory 同口径）
        if (t.isBlank() || t.length > 20) return false
        if (t in BLOCKLIST) return false
        if (t == Config.ownName.trim()) return false
        if (t in names || isPersonaName(t)) return true
        // v8.19g215b：已知名字的 ±2 字符变体 —— 悬浮名字标签常带尾巴或被截断
        //（实弹：已知"皮蛋"，标签读成"皮蛋小号/皮蛋小"→ 被当新名字学成误读卡/当新消息回复）
        // 以已知名字开头/结尾、差异 1~2 字符的文本 = 同一名字的变体
        if (knownNamesAny { n ->
                // v8.19g272：单字名（手动登记「月」）走**严判据**，多字名保持既有规则：
                //   单字只认「语气词尾巴 / 叠字」两种 2 字变体（"月呀/月月"）——
                //   若放开到任意 diff1~2，对方真说「月亮/月光」会被当名字过滤不回 ✗
                when {
                    n == t -> false
                    n.length == 1 -> singleNameVariant(n, t)
                    else -> (t.startsWith(n) && t.length - n.length in 1..2) ||
                        (n.startsWith(t) && n.length - t.length in 1..2)
                }
            }) return true
        // v8.19g265：**内部字符差异的变体**（OCR 把名字中间读错）——
        // 实弹：「VIVO正小号」被读成 VIVOIFIN号 / ivo正小号 / VO正小号，前缀/后缀规则全漏 ✗
        //  → 模型拿到"VIVOIFIN号"自行脑补成"VIVO 是小号" → 答「嗯，小号啊」（莫名其妙）✗
        //  判据：去掉空白标点后与已知名字的 LCS 覆盖率 ≥0.6 且长度差 ≤3
        if (knownNamesAny { n ->
                n.length >= 3 && t.length >= 3 &&
                    kotlin.math.abs(n.length - t.length) <= 3 &&
                    lcsCoverage(n.lowercase(), t.lowercase()) >= 0.55f   // 大小写不敏感（VIVO vs ivo）
            }) return true
        // v8.19g278：**厂商前缀被 OCR 吃掉**（"正小号" ← "vivo正小号"）—— 用户 2026-10-22 实锤：
        //   20:20:00 屏上只有玩家名字标签"vivo正小号"，OCR 读成"正小号"：
        //    · g215b 的 startsWith 规则要求差异 1~2 字 → 差 5 字，排除 ✗
        //    · g265 的 LCS 规则要求长度差 ≤3 且 Dice ≥0.55 → 2*3/(8+3)=0.545，**差 0.005** 排除 ✗
        //   ⇒ isName 返回 false → 名字标签被当消息 → 鲸宝主动回「正小号啊，那你是想两个号一起玩？」
        //     而用户一句话都没说（纯自言自语）✗
        // 判据：已知名字里**包含**这段文本（**≥3 字**）= 同一名字的截断读法。
        //   vivo/OPPO/HUAWEI/iPhone 前缀常有 4~6 字符，所以长度差不设上限。
        // v8.19g280：**门槛 2 → 3 字** —— 2 字太容易被常见词命中：
        //   名字「晚安小号」+ 对方说「晚安」→ contains 命中 → 直接不回对方真话 ✗
        //   （3 字如「正小号」不会撞常见短句，本次实锤的就是 3 字）
        if (knownNamesAny { n ->
                val nl = n.lowercase().replace(" ", "")
                val tl = t.lowercase().replace(" ", "")
                n.length >= 3 && tl.length >= 3 && nl.contains(tl)
            }) return true
        // v8.17z4：名字 OCR 变体——聊天面板里"示例玩家："每条消息都带名字前缀，OCR 读出
        // 笔洁/結洁/造洁/年洁/洁清…十种变体，逐条被当成新消息回复。与已知名字同长度
        // 且编辑距离 ≤1 的，一律当变体忽略。
        // v8.18g154：变体还可能「多读了符号/标点」（实测「苹果！下号」vs 已知名字「苹果小号」）
        // —— 先把非汉字剥掉再比编辑距离，多几个符号也能认出是同一个名字的误读
        val hanzi = t.filter { it.code in 0x4E00..0x9FFF }
        // v8.19g272：**单字名不参与等长"编辑距离"变体**（实为汉明距离：单字名「月」与
        //   任何异形单字「6/日/目」diff=1 全命中 → 对方发 6 被当名字过滤不回 ✗）
        //   单字名的变体只走上面的 singleNameVariant（语气尾巴/叠字）
        return names.any {
            it.length >= 2 && (
                (it.length == t.length && editDistance(it, t) <= 1) ||
                    (it.length == hanzi.length && editDistance(it, hanzi) <= 1))
        }
    }

    /** v8.19g272：单字名 n 与 2 字文本 t 的变体判据（严）——
     *  只认「语气词尾巴」（"月呀"）和「叠字」（"月月"）两种；
     *  "月亮/月光/月半" 这类真词放行（对方真说就要正常回）。 */
    private fun singleNameVariant(n: String, t: String): Boolean {
        if (t.length != 2) return false
        val tail = if (t.startsWith(n)) t[1].toString()
        else if (t.endsWith(n)) t[0].toString()
        else return false
        return tail == n || tail in SINGLE_TAIL_OK
    }

    /** v8.19g215b：全部已知名字（名字表 + 人像记忆），供变体匹配用 */
    private fun knownNamesAny(pred: (String) -> Boolean): Boolean {
        if (names.any(pred)) return true
        return try {
            com.skyai.assistant.core.PersonaMemory.list().any { pred(it.name) }
        } catch (_: Exception) { false }
    }

    /** v8.19g215b：文本 → 规范名字（变体映射回已知名原文："皮蛋小号/皮蛋小"→"皮蛋"）。
     *  非 isName 文本返回 null；无变体匹配时返回原文。 */
    fun canonical(text: String): String? {
        val t = text.trim()
        if (!isName(t)) return null
        val personaNames = try {
            com.skyai.assistant.core.PersonaMemory.list().map { it.name }
        } catch (_: Exception) { emptyList() }
        val known = (names + personaNames).filter { it.isNotEmpty() }
        known.firstOrNull { it == t }?.let { return it }
        // 变体 → 规范名：优先最长匹配（"皮蛋小号"→"皮蛋"）
        return known.filter { n ->
            // v8.19g272：单字名走严判据（与 isName 同步），多字名保持既有规则
            when {
                n == t -> true
                n.length == 1 -> singleNameVariant(n, t)
                else -> (t.startsWith(n) && t.length - n.length in 1..2) ||
                    (n.startsWith(t) && n.length - t.length in 1..2)
            }
        }.maxByOrNull { it.length } ?: t
    }

    /** 手动登记的名字：直接进名字表并持久化（人像记忆页「登记」按钮）。
     *  登记后 isName() 返回 true → 消息管线把这个名字从"别人说的话"里剔掉。
     *  @return null = 成功；非 null = 拒绝原因（给 UI toast） */
    @Synchronized
    fun addManual(name: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return "名字为空"
        if (n.length > 20) return "昵称最多 20 个字符"
        // v8.19g272：**1 字放开（仅手动登记）** —— 光遇有大量单字昵称（「月/喵」）；
        //   自动学习路径（observe/aiCandidates/adoptVerified/两处正则）**保持 2 字下限不动**
        //   （用户 2026-10-23 拍板：单字只影响登记、不主动学，防把「嗯/哦」这类高频字学成人名）。
        //   单字高频功能词（语气词/代词/数词）登记了也会被忽略 → 直接拒掉。
        if (n.length == 1 && n[0].toString() in SINGLE_CHAR_BLOCK)
            return "「$n」是常用字，登记了也会被忽略"
        if (!n.all { isNameChar(it) }) return "只能包含中英文、数字"
        if (n in BLOCKLIST) return "这是常用词，登记了也会被忽略"
        if (n == Config.ownName.trim()) return "这是自己的名字"
        if (n in names) return null     // 已存在：静默成功
        val merged = (names + n).toSet()
        names = merged
        Config.learnedNames = merged.toList()
        Logx.i("手动登记名字：$n")
        return null
    }

    /** v8.19g156：取消登记（人像记忆页「取消登记」按钮）—— 从名字表剔除并持久化。
     *  @return true = 确实删掉了一个 */
    @Synchronized
    fun remove(name: String): Boolean {
        val n = name.trim()
        if (n !in names) return false
        val merged = names - n
        names = merged
        Config.learnedNames = merged.toList()
        Logx.i("取消登记名字：$n")
        return true
    }

    /** 编辑距离（≤3 字串，开销可忽略） */
    private fun editDistance(a: String, b: String): Int {
        var diff = 0
        for (i in a.indices) if (a[i] != b[i]) diff++
        return diff
    }

    /** 人像记忆里的名字也直接当已知人名 */
    private fun isPersonaName(t: String): Boolean {
        return try {
            com.skyai.assistant.core.PersonaMemory.list().any { it.name == t }
        } catch (_: Exception) { false }
    }

    /** 启动时把持久化名字载入（names 由 observe 自动合并，这里确保首次就有）。
     *  v8.19g163：**同时清洗存量污染** —— 黑名单扩充后，把此前已经学错的词从表里剔掉并持久化。
     *  否则「引擎」这类词会一直躺在名字表里，继续被当成"人名"忽略（对方真说这些词就不回话）。 */
    fun loadPersisted() {
        val all = (Config.learnedNames + names).toSet()
        val merged = all
            .filter { it !in BLOCKLIST && it != Config.ownName.trim() && it.isNotEmpty() }
            .toSet()
        names = merged
        val dropped = all - merged
        if (dropped.isNotEmpty()) {
            Config.learnedNames = merged.toList()
            Logx.i("名字表清洗：剔除 ${dropped.joinToString("/")}（命中黑名单/自己的名字）")
        }
    }

    /** v8.18g2：清洗已收编的疑似乱读名字（词典就绪后由引擎启动线程调用） */
    @Synchronized
    fun purgeGarbled() {
        val dirty = names.filter { AutoEngine.isLikelyGarbledChinese(it) }.toSet()
        if (dirty.isEmpty()) return
        names = names - dirty
        Config.learnedNames = Config.learnedNames.filter { it !in dirty }
        Logx.i("清洗疑似乱读名字：${dirty.joinToString("/")}")
    }

    /** 待 AI 验证的候选：频率≥2 的 2~3 字纯汉字，还没被收编的（v8.17i）
     *  v8.18g2：排除疑似乱读——0907 实弹"妈鸣/呜鸣"（"我分手了"的 det 缝合误读）
     *  频率≥2 被当昵称学进名字库，污染 isName 判定 */
    @Synchronized
    fun aiCandidates(): List<String> {
        return seen.filterValues { it.size >= 2 }.keys
            .filter { it !in names && it !in BLOCKLIST && it != Config.ownName.trim() }
            .filter { !AutoEngine.isLikelyGarbledChinese(it) }
            .take(6)
    }

    /** AI 验证通过的名字直接收编并持久化（v8.17i）；v8.18g2 收编前再滤一次疑似乱读 */
    @Synchronized
    fun adoptVerified(verified: List<String>) {
        if (verified.isEmpty()) return
        // v8.19g197：**收编前补齐全部校验**（用户反馈：自动学习会登记进错名，如「啦！」）。
        // 原实现只滤了一次 `isLikelyGarbledChinese`，**不查长度/是否纯汉字/黑名单** ⇒
        // AI 若返回带标点的碎片（「啦！」「嗯…」）或常用词，就原样进名字表；
        // 而一旦进表，**对方真说这个词就永久不回话**（比漏学严重得多）。
        // 这里把 addManual 用的那套门槛原样搬过来，两条路径口径一致。
        val clean = verified
            .map { it.trim() }
            .filter { it.length in 2..12 }                      // v8.19g213：2~12 字符（原 2~4 纯汉字）
            .filter { s -> s.all { isNameChar(it) } }           // 中英文/数字
            .filter { s -> hasCJK(s) }                          // 自动学习仍须含汉字（挡纯拉丁乱码）
            .filter { it !in BLOCKLIST }                        // 常用词/UI 词/地图名
            .filter { it != Config.ownName.trim() }             // 自己的名字
            .filter { !AutoEngine.isLikelyGarbledChinese(it) }  // 疑似乱读
        val dropped = verified - clean.toSet()
        if (dropped.isNotEmpty()) {
            Logx.i("AI 名字收编拦截：剔除 ${dropped.joinToString("/")}（非纯汉字/长度不符/命中黑名单）")
        }
        if (clean.isEmpty()) return
        val merged = (names + clean).toSet()
        names = merged
        Config.learnedNames = merged.toList()
        Logx.i("AI 确认名字：${clean.joinToString("/")}")
    }
}
