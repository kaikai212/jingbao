package com.skyai.assistant.brain

/**
 * 「类目表」—— 把 YOLO 的 35 个类翻译成"人话 + 长相"，喂给做选择题的 AI。
 *
 * 用户 2026-12-07：
 *   "yolo 里的门本身就是分类的，有墓土的。能否让 AI 跟随时知道是去跟墓土门，
 *    就是让 AI 了解 yolo 各种类目大致特征"
 *
 * 为什么这一步很关键：
 *   YOLO 已经把门分成了 8 种（晨岛/云野/雨林/霞谷/墓土/禁阁/伊甸/遇境），
 *   如果 AI 不知道这件事，它只能说"去门那儿"，然后我们再去问视觉模型"门在哪"——
 *   又慢又会挑错扇。**知道类目，就能直接给 key，用检测结果，0.3ms 出框、且每帧都有。**
 *
 * 颜色标注来源：从用户 2026-12-07 的实拍视频里读出来的（不是猜的）——
 *   gate_valley 红、gate_wasteland 绿、gate_vault 蓝（用户 12-07 口述修正）。
 */
object ClassCatalog {

    data class Entry(val key: String, val cn: String, val look: String, val use: String)

    /** 喂给 AI 的条目：只放"能当目标走过去/点一下"的东西，UI 杂项不放（省 token） */
    val TARGETS: List<Entry> = listOf(
        // ===== 八扇门：颜色是最好用的判别依据（2026-12-07 实拍七门图 + 网络资料核对）=====
        // 七扇门在遇境**固定从左到右**：晨岛·云野·雨林·云巢·霞谷·墓土·禁阁
        Entry("gate_isle", "晨岛门", "最左那扇，门内光偏白/淡紫，最朴素", "去晨岛"),
        Entry("gate_prairie", "云野门", "左二，门内黄绿/浅蓝，像春天原野的光", "去云野"),
        Entry("gate_forest", "雨林门", "左三，门内青绿，能隐约看到树影", "去雨林"),
        Entry("gate_valley", "霞谷门", "右三，门内粉红/红色光（最鲜艳那扇）", "去霞谷"),
        Entry("gate_wasteland", "暮土门", "右二，门内沉闷的绿色光", "去暮土"),
        Entry("gate_vault", "禁阁门", "最右，门内深蓝光，最暗的一扇", "去禁阁"),
        Entry("gate_eden", "伊甸门", "暗红/灰红，门口气氛压抑、常有红黑", "去伊甸/暴风眼"),
        Entry("gate_aviary", "遇境门", "云巢/花鸟乡方向的拱门，蓝白偏亮", "回遇境/云巢"),

        // ===== 玩家 =====
        Entry("player_dark", "小黑", "没点火的玩家：通体灰黑、看不清斗篷花纹，头顶有名字，能说话但看不见对方聊天", "去点亮/靠近"),
        Entry("player_lit", "点亮的人", "已点火玩家：彩色斗篷、有光晕，头顶可能有名字和聊天气泡", "跟随/陪伴"),

        // ===== 可收集/可交互 =====
        Entry("candle", "蜡烛", "地面上或台座上的单支烛火，暖黄光晕，靠近有火光", "去点蜡烛"),
        Entry("white_candle", "白蜡烛", "白色柱状蜡烛，顶端火光，成排插在地上", "去点"),
        Entry("season_candle", "季节蜡烛", "带季节标记（彩带/符号）的蜡烛，通常几支成堆", "去点"),
        Entry("winged_light", "光之翼", "漂浮的发光小人形，蓝白色，在暗处或被挡时也发光", "去收集"),
        Entry("spirit", "先祖", "半透明的人形影子（蓝或橙），有光点跟随，通常跪坐或站立不动", "去对话/换装"),
        Entry("dragon", "冥龙", "暮土的黑红色巨型飞行生物，眼睛发红光，会撞人", "避开"),

        // ===== 坐处 =====
        Entry("bench_stone", "石长椅", "灰色石制长凳，常在洞窟/广场边", "坐下"),
        Entry("bench_wood", "木长椅", "木制带靠背的长椅/椅子，深棕色", "坐下"),
        Entry("bench_other", "其它座椅", "不属于石/木的坐处（草堆、石块等）", "坐下"),

        // ===== 屏幕按键（"点一下这个按键"用）=====
        Entry("interact", "交互键", "屏幕右下角/目标旁出现的白色小手或圆钮，靠近可交互物才出现", "点它"),
        Entry("hold_interact", "长按交互", "需要按住不放的圆环按钮（牵手、抱起）", "按住"),
        Entry("sit_interact", "坐下键", "坐下的小人图标按钮", "点它"),
        Entry("jump", "跳跃键", "右下角大按钮（菱形/圆形，中间一个星），飞行时长按", "点它"),
        Entry("camera", "拍照键", "相机图标按钮", "点它"),

        // ===== 只用来判断"有人在说话"，不是走路目标 =====
        Entry("bubble", "聊天气泡", "玩家头顶冒出的对话气泡；**只有玩家才有，门/蜡烛没有**", "说明有人在说话")
    )

    private val byKey = TARGETS.associateBy { it.key }

    fun get(key: String): Entry? = byKey[key]

    fun isValid(key: String): Boolean = byKey.containsKey(key)

    /** 拼成喂给提示词的一段文本（紧凑，约 700 字） */
    fun promptBlock(): String = buildString {
        appendLine("【门的位置顺序】七扇门固定从左到右：晨岛·云野·雨林·云巢·霞谷·墓土·禁阁")
        appendLine("（用户说「右边那个」「最左边」时，按这个顺序数）")
        appendLine("【你能识别的目标类型】（每行：key=中文名，长相，用途）")
        TARGETS.forEach { appendLine("${it.key}=${it.cn}：${it.look}；${it.use}") }
    }

    /**
     * 地名/物品别名 → key。
     * 用户 12-07：「来墓土里」这种话 AI 有时不给类名，但我们**不该猜成"跟人"**——
     * 直接按对话里的词查表即可（确定性、0 延迟）。
     * 注意用户常写「墓土」，游戏里是「暮土」，两个字都要认。
     */
    private val ALIASES: List<Pair<List<String>, String>> = listOf(
        listOf("墓土", "暮土", "wasteland") to "gate_wasteland",
        listOf("云野", "prairie") to "gate_prairie",
        listOf("雨林", "forest") to "gate_forest",
        listOf("霞谷", "valley") to "gate_valley",
        listOf("禁阁", "vault") to "gate_vault",
        listOf("伊甸", "暴风眼", "eden") to "gate_eden",
        listOf("晨岛", "海岛", "isle") to "gate_isle",
        listOf("遇境", "花鸟乡", "aviary") to "gate_aviary",
        listOf("蜡烛", "烛火") to "candle",
        listOf("小黑", "没点火") to "player_dark",
        listOf("长椅", "椅子", "凳子") to "bench_wood",
        listOf("光之翼", "小金人", "先祖") to "winged_light",
        listOf("冥龙", "龙") to "dragon"
    )

    /** 从一句对话里认出目标 key（"来墓土里" → gate_wasteland） */
    fun matchText(text: String): String? {
        if (text.isBlank()) return null
        val t = text.lowercase()
        return ALIASES.firstOrNull { (words, _) -> words.any { t.contains(it.lowercase()) } }?.second
    }

    /** 中文名 → key（AI 给了中文而不是 key 时兜底） */
    fun keyOfCn(cn: String): String? =
        TARGETS.firstOrNull { cn.contains(it.cn) || it.cn.contains(cn) }?.key
}
