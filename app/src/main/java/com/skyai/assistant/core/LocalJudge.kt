package com.skyai.assistant.core

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * v8.19g296ch1：**本地分人判定层**（离线、零费用、不调任何 API）
 *
 * 输入：节点树的聊天行 (文本, y‰, x‰)
 * 输出：三档判定 must(必须回) / can(可以插话) / skip(不插) + 概率 + 理由
 *
 * 结构：
 *   ① 「哪行是我」——靠 x 右对齐（实测别人 x≈150~210‰，自己 x≈480~610‰），
 *      再加"自己发过的文本"兜底比对；
 *   ② 说话人推导——名字行（短、无标点、同列、在消息上方）配给下面那条消息；
 *   ③ 文本编码——bge-small-zh-v1.5（INT8，24MB）出 512 维句向量；
 *   ④ 27 个结构特征（谁说的/上一句是不是我/有没有"你"/是不是问句/人数…）拼上向量；
 *   ⑤ 两层 MLP（539→64→3）出三档概率；
 *   ⑥ 策略：**2 人场景对方发言一律回**（代码硬规则，不走模型）；
 *      多人场景 must≥0.40 就回，can≥0.40 进插话池（v8.19g296cg27：must 0.30→0.40）。
 *
 * 所有资源在 assets/localjudge/，训练侧见 <workspace>\localjudge\。
 */
object LocalJudge {

    // ---------------- 常量（与训练脚本严格对应） ----------------
    private const val MAXLEN = 128
    private const val EMB_DIM = 512
    private const val FEAT_DIM = 27
    private const val HIDDEN = 64

    /** x 千分比 >= 此值 → 这行是我发的（右对齐）。实测：别人 150~210，自己 480~610 */
    private const val SELF_X = 380

    /** 名牌区：y 超过此值不是聊天内容（实测聊天区 y=100~560，名牌 y≈906） */
    private const val NAME_TAG_Y = 800

    /** 顶部 UI 区：y 小于此值不是聊天内容（实弹 21:05：y=42 的状态栏/logo 被当成我的发言） */
    private const val TOP_UI_Y = 80

    /**
     * v8.19g296cg29：**纯点号行 = 名字层的残影，不是消息**。
     * 实测（2026-11-19 08:00，8 小时日志 1063 行点号）：游戏把名字渲染成等长点号，
     * 旧代码 `looksLikeName` 因为"点号不是字母数字"判 false → 全部落进消息分支，
     * 上下文被 `玩家: .....` 灌满（94% 的点号行都这样），模型的输入一半是垃圾。
     */
    private val DOTS_RE = Regex("^[.．·…]{1,20}$")
    // v8.19g296cg38：独立残片词（名字残影整行）——见 buildLines 内注释
    private val FRAG_ROWS = setOf("大号", "小号", "路人", "某人", "陌生人", "路人甲", "路人乙")
    // v8.19g296cg39：**被叫 AI 规则**（用户 2026-11-19 20:18："大部分都能回的呀"漏判主因）——
    //  大家实际不叫它鲸宝，叫"人机/豆包/AI/DeepSeek"。当面称呼（第二人称/是不是X疑问）→ 必回。
    //  为什么不走模型：端到端补训三连崩（40%，与"含人机的闲聊=不回"样本分布冲突，线性头解不开），
    //  warm start 也塌（第一步就毁掉 v4 决策面）。规则管明确称呼，模型管其余语义。
    // v8.19g296cg86（用户 11-21 21:05 权重表实测）：**\b 词边界在中文语境失效**——
    //  「你是ai吗」里 ai 两侧是汉字，Java 正则汉字算 word char → \bai\b 不命中 →
    //  被叫规则漏触发 → 模型 0.37 漏。改成 lookaround：ai/AI 前后不能是英文字母
    //  （防英文单词 wait/said 误伤），汉字紧邻算命中。
    private val AI_CALL_RE = Regex("(人机|豆包|机器人|[Dd]eep[Ss]eek|(?<![A-Za-z])[Aa][Ii](?![A-Za-z]))")
    /** v8.19g296cg86：**打招呼规则**——模型对「哈喽」「晚上好呀」只给 0.32/0.34，
     *  两人场景必回兜得住，多人场景走模型就漏。短打招呼句 → 必回。 */
    private val GREET_RE = Regex(
        "^(你们?好|大家好|哈喽+[哈喽~～ ]*|晚上好|早上好|中午好|下午好|在吗[在吗]*|有人吗|你好呀?|早[呀啊]?|初来乍到.*|萌新报到|好久不见|又见面啦)[。.!！~～ ]{0,6}$")
    private fun isGreetRow(tx: String): Boolean = tx.length <= 12 && GREET_RE.matches(tx.trim())
    private fun isAiCall(tx: String): Boolean {
        if (tx.length > 30) return false
        if (!AI_CALL_RE.containsMatchIn(tx)) return false
        // 第二人称直呼（"人机你长什么样"）或疑问（"你是真的人机吗""这个是不是豆包啊"）
        return tx.contains("你") || tx.contains("是不是") ||
               tx.endsWith("吗") || tx.endsWith("吗？") || tx.endsWith("？")
    }

    /**
     * v8.19g296cg29：**后缀式说话人** —— 光遇把名字写在消息尾部：`消息内容 - 名字`。
     * 实弹（03:59:35）：`我就说觉着不对 - 陌生人`、`干扰对话太过头了 - 大号`。
     * 旧代码整条当消息、说话人落"玩家"占位 → 分人永远失效。
     * 要求破折号前有空格（避免把 `A-B` 这种正文误拆）。
     */
    private val SUFFIX_NAME = Regex("\\s+[-－—]{1,2}\\s*([\\u4e00-\\u9fa5A-Za-z0-9_]{2,8})\\s*$")

    /**
     * 未点亮玩家的名字占位归一：`陌生人` / `陌生` / `陌生的` 是同一种东西 —— 都是**没有名字**。
     *
     * v8.19g296cg63（用户 11-21 12:00 实弹「逻辑十分对不上聊天」）：
     *  原来归一成「陌生人」这个**统一身份**，等于把一个聊天室里 4~5 个未点亮玩家
     *  合并成同一个人。日志实锤：面板里
     *     陌生人: 吾乃雇佣盾卫 / 陌生人: 需要盾卫吗 / 陌生人: 是
     *  模型以为同一个"陌生人"在自言自语 → `namedSpeakers=1` 判成「一对一必回」
     *  → 对着一句「是。」强行回「那是怎么了」，逻辑彻底断裂。
     *  现在：无名玩家统一落到「玩家」= **匿名但彼此可能不同**，绝不假装是同一身份。
     */
    private fun normSpeaker(s: String): String =
        if (s == "陌生" || s == "陌生人" || s == "陌生的") "玩家" else s

    /**
     * v8.19g296cg32：**碎片规则拦截**（用户 2026-11-19 09:50 提出"碎片直接规则拦截"）
     *
     * 【为什么要它】实测真实日志 1068 条，碎片 109 条（10%），但模型对**纯标点**给了很高的 can：
     *   `..........` can=0.84 ／ `..........` can=0.80 ／ `啊啊啊啊啊啊啊啊啊` can=0.73 ／ `nb。` can=0.67
     * 这些是**确定不该接**的，规则拦掉零误判，比任何阈值都干净。
     *
     * 【为什么只拦"纯标点/表情"和"纯语气词"，不拦"≤2 字"】
     * 实测长度≤2 的 84 条里混着点名和问候：`鲸宝`（can=0.00）、`晚安`、`哈喽`、`早`。
     * 一刀切会**把叫鲸宝的那句拦掉**，那是漏回里最不该漏的一种。
     * 所以只拦"去掉标点后什么都不剩"和"只剩语气词"的。
     */
    private val CORE_RE = Regex("[^\\p{L}\\p{Nd}]")
    private val MOOD_CHARS = "嗯啊哦噢喔哈嘿呀吧啦呢咯哇嘶唉诶欸额呃"

    private fun isJunk(text: String): Boolean {
        val core = CORE_RE.replace(text, "")
        if (core.isEmpty()) return true                                     // 纯标点/表情
        if (core.length <= 3 && core.all { it in MOOD_CHARS }) return true   // 纯语气词（嗯/啊/哦哦/哈哈哈哈）
        return false
    }

    /**
     * v8.19g296cg80：**客套闭环词**——这轮对话的句号，不回。
     *  实弹 19:49：「谢谢你」→「不客气」被判一对一必回 → 硬接一句，机械感拉满。
     *  ⚠ 只拦**整句就是它**（去标点后完全相等）：
     *   · 「谢谢你」不拦 —— 它有信息量（该回「不客气/没事」）
     *   · 「不用了」不拦 —— 带了语气信息
     *   · 任何含 ？/?/吗/嘛/呢 的不拦 —— 问句永远要回
     *   · 单字「好/行/是/对」不拦 —— 同意确认，语境依赖强，保持必回
     */
    private val ACK_CLOSE = setOf(
        "不客气", "不用谢", "不用不用", "不用", "不谢", "客气啥", "客气啦", "客气了",
        "没事", "没事儿", "没事啦",
        "好的", "好滴", "好嘞", "好哒", "好哦", "哦了", "OK", "ok",
        "行吧", "行的", "是呢", "是的呢", "对的", "对滴", "可以", "可以的", "可以呀",
        "嗯呢", "嗯呐", "哦哦", "噢噢", "嗯嗯", "哈哈", "哈哈哈", "哈哈哈哈", "呵呵"
    )

    private fun isAckClose(tx: String): Boolean {
        val t = tx.trim()
        if (t.contains("？") || t.contains("?") || t.endsWith("吗") ||
            t.endsWith("嘛") || t.endsWith("呢")
        ) return false
        val core = CORE_RE.replace(t, "")
        return core in ACK_CLOSE
    }

    const val TIER_SKIP = 0
    const val TIER_MUST = 1
    const val TIER_CAN = 2

    // must 阈值：**0.30 → 0.40**（用户 2026-11-19 07:38 拍板，v8.19g296cg27）
    //  【为什么回抬】ch2 为了少漏判把它压到 0.30，代价是实弹 8 小时里
    //  必回 104 次 / 可插话 53 / 不插 22 —— 其中大量是 must=0.35~0.45 的"有点像是对我说的"，
    //  用户体感就是"句句都回、像机器人"。0.40 让模棱两可的落到 can（等沉默够了再插）。
    //  【代价】漏回率会升一点（ch2 的阈值扫描：0.30 时漏判 23 条 / 0.35 时 33 条量级），
    //  用户明确接受这个取舍。
    /**
     * v8.19g296cg34：**MUST_TH 0.40 → 0.65**（200 道标注题网格扫描的最优组合）
     *
     * 全量 200 题网格（判定 = must>=MT or can>=CT）：
     *   MT=0.40/CT=0.40 → 59%（原始，假阳 81）
     *   MT=0.40/CT=0.60 → 71%（v487~v489）
     *   MT=0.65/CT=0.60 → **73%**（最优：精确 69 / 召回 82 / 通过率 59%）
     *   MT=0.65/CT=0.40 → 60%（can_scan 当时报的 79% 是在"多人 53 条"上扫的，题库全量不是这个数）
     *
     * 【行为变化】must 0.40~0.65 的消息从"立即回"变成"等沉默插话"（落入 can 通道），
     * 通过率只降 3 个点（62% → 59%），但那批"半确定"的消息本来就不该抢话。
     */
    /**
     * v8.19g296cg35：**MUST_TH 0.65 → 0.50**（配合线性头）
     *
     * 线性头（400 题标注训练，5 折 95.5%）输出两极分化明显，T=0.50 是 5 折实测最优；
     * CAN 通道在线性头下恒为 0（训练时 can 类无样本），判定实际只看 p_must。
     * 旧 MLP 头的 0.65/0.60 组合对线性头无意义。
     */
    private const val MUST_TH = 0.45f
    /**
     * v8.19g296cg91（用户 21:36/21:39 怒令）：删掉 crowded 双门槛分支（MUST_TH_CROWD/CAN_TH_CROWD），
     *  判定规则只有一条：**大于 2 人走模型**，门槛全库一套，插话频率由模型分数决定，
     *  不加任何时间冷却、不加任何场景分支。
     *  v8.19g296cg92（用户 21:47）：MUST_TH 0.30→0.35、CAN_TH 0.90→0.95。
     *  v8.19g296cg93（用户 22:03「就你过生日怎么会必回？v539 连插话都没有了」）：
     *   0.35 必回线放进玩家互怼（「就你过生日是吧」0.396 贴线误必回）；0.95 插话线全灭
     *   （「老伴，我们这样子不会被人打死吧」0.915 是半对着鲸宝说的也被拦）。
     *   回调：MUST_TH 0.35→0.45（杀贴线误必回）、CAN_TH 0.95→0.90（恢复极高分插话）。
     *  v8.19g296cg94（用户 22:13「降到0.83」）：CAN_TH 0.90 → 0.83。
     *  今晚 23 条复算：插话 4→11 条（新增 0.844~0.878 段：低调低调/他们要抢着当我老伴/用你的
     *  血汗钱/挑个吉日/那是我的ai×2/海誓山盟算什么），必回 3 不变，发言 15/23。
     */
    private const val CAN_TH = 0.83f
    // （旧 CAN_TH 注释见 git 历史：cg30 0.40→0.65 → cg40 0.45 → cg88 0.35 → cg91 0.90）

    data class Line(val sp: String, val tx: String, val y: Int, val x: Int, val clr: Int = 0)

    // v8.19g296cg43（用户 11-21：「能达到哪句话是谁发的吗」）：**颜色 → 说话人代号**映射。
    // 光遇给每个玩家固定颜色（名字/气泡文字渲染同色）→ 同色必同人、异色必异人。
    // 代号 P1/P2… 按首次出现分配，窗口 12（一桌最多 8 人）。名字只能靠后缀（覆盖 2%），
    // 颜色不需要名字也能分人——判定要的是"这几句同一人"，不是"他叫什么"。
    private val colorSpeakers = ArrayList<Pair<Int, String>>(12)
    private fun colorSpeaker(clr: Int): String {
        synchronized(colorSpeakers) {
            for ((c, s) in colorSpeakers) if (TextColor.sameColor(c, clr)) return s
            val s = "P${colorSpeakers.size + 1}"
            colorSpeakers.add(clr to s)
            if (colorSpeakers.size > 12) colorSpeakers.removeAt(0)
            return s
        }
    }
    // ---------------- v8.19g296cg33：滚动对话缓存 ----------------
    //
    // 【为什么必须加】判定层的上下文原本只来自**单帧**树行快照（readPanelTexts3）：
    //   实测 1674 帧树行，中位 4 行；拦掉点号（占 18%）后剩 2~3 行；
    //   面板关闭 / 消息滚出屏幕时快照直接变空 —— 03:49:59 实弹整帧只有 1 行。
    //   结果就是模型经常在「没有上文」的情况下判断一句话，这也是分人不准的主因之一
    //   （题库每题有 4~6 条完整上下文，实测 78%；真实场景上下文一空就退化成猜）。
    //
    // 【方案】跨帧累积：每帧把 buildLines 的结果并进环形缓存，判定时优先用缓存的最近 N 条。
    // 【边界】只留 3 分钟（更旧的对话已经偏离话题）、最多 32 条、同文本永久去重（面板重绘会反复给同一句）
    private data class Cached(val sp: String, val tx: String, val ts: Long)

    private const val CACHE_KEEP_MS = 180_000L
    private const val CACHE_MAX = 32
    private val cacheLock = Any()
    private val dialogCache = ArrayList<Cached>(CACHE_MAX)

    /** 每帧调用：把这一帧解析出的聊天行并进缓存 */
    private fun rememberLines(lines: List<Line>) {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            for (l in lines) {
                if (l.tx.isBlank() || l.tx.length < 2) continue
                if (l.sp == "系统") continue                    // 系统消息不是对话内容
                if (isJunk(l.tx)) continue                      // 碎片不进缓存（否则会反复当上文）
                if (dialogCache.any { it.tx == l.tx }) continue  // 同文本永久去重
                dialogCache.add(Cached(l.sp, l.tx, now))
            }
            dialogCache.removeAll { now - it.ts > CACHE_KEEP_MS }
            while (dialogCache.size > CACHE_MAX) dialogCache.removeAt(0)
        }
    }

    /** 取缓存里的最近 n 条（排除当前这条本身） */
    private fun cachedCtx(n: Int, excludeTx: String): List<Line> {
        val now = System.currentTimeMillis()
        val ex = normText(excludeTx)
        synchronized(cacheLock) {
            val pool = dialogCache.filter { now - it.ts <= CACHE_KEEP_MS && (ex.isEmpty() || normText(it.tx) != ex) }
            return pool.takeLast(n).mapIndexed { i, c -> Line(c.sp, c.tx, 100 + i * 10, 0) }
        }
    }

    /** 缓存条数（心跳日志用） */
    fun cacheSize(): Int = synchronized(cacheLock) { dialogCache.size }


    data class Verdict(
        val tier: Int,
        val pMust: Float,
        val pCan: Float,
        val pSkip: Float,
        val ms: Long,
        val why: String
    ) {
        val needReply: Boolean get() = tier == TIER_MUST
        val canChime: Boolean get() = tier == TIER_CAN
    }

    // ---------------- 状态 ----------------
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inIds: String = "input_ids"
    private var inMask: String = "attention_mask"
    private var inType: String = "token_type_ids"
    private var vocab: HashMap<String, Int> = HashMap()
    private var W1: FloatArray = FloatArray(0)
    private var b1: FloatArray = FloatArray(0)
    private var W2: FloatArray = FloatArray(0)
    private var b2: FloatArray = FloatArray(0)
    // v8.19g296cg35：**双架构支持** —— 按头文件长度自动识别：
    //   139020 字节 = 旧两层 MLP（539→64→3，微博语料训的，400 题实测 69%）
    //    6480 字节 = 线性头（539→3，400 题标注训的，5 折交叉验证 95.5%）
    //  320 个训练样本只养得动 1620 参数的线性头；64 隐层的 MLP 两档容量都过拟合到 44~53%。
    private var headLinear = false
    private var WL: FloatArray = FloatArray(0)
    private var BL: FloatArray = FloatArray(0)
    @Volatile private var ready = false
    /** v8.19g296cg76：上次打印的说话人签名（只在变化时打日志） */
    @Volatile private var lastSpeakerSig = ""
    @Volatile private var loadState = "未加载"
    @Volatile private var appCtx: android.content.Context? = null
    private var xDumped = false

    fun isReady(): Boolean = ready
    fun state(): String = loadState

    /** 异步加载（24MB 模型读盘 + 建 session 要 1~3 秒，不能卡主线程） */
    fun initAsync(ctx: Context) {
        if (ready || loadState == "加载中") return
        loadState = "加载中"
        Thread {
            try {
                init(ctx)
            } catch (e: Throwable) {
                loadState = "失败：${e.message?.take(60)}"
                Logx.err("本地判定层加载失败：${e.message}")
            }
        }.start()
    }

    @Synchronized
    fun init(ctx: Context) {
        if (ready) return
        appCtx = ctx.applicationContext
        val t0 = System.currentTimeMillis()
        // 词表
        val v = HashMap<String, Int>(24000)
        ctx.assets.open("localjudge/vocab.txt").bufferedReader(Charsets.UTF_8).useLines { seq ->
            var i = 0
            seq.forEach { line ->
                v[line.trimEnd('\n', '\r')] = i
                i++
            }
        }
        if (v.size < 10000) {
            loadState = "词表异常(${v.size})"
            return
        }
        // 分类头（W1[539,64] b1[64] W2[64,3] b2[3]，row-major float32）
        val headBytes = ctx.assets.open("localjudge/head.bin").readBytes()
        val inDim = EMB_DIM + FEAT_DIM
        val fb = ByteBuffer.wrap(headBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        headLinear = headBytes.size == (inDim * 3 + 3) * 4
        val w1: FloatArray
        val bias1: FloatArray
        val w2: FloatArray
        val bias2: FloatArray
        if (headLinear) {
            // v8.19g296cg35：线性头 —— logits = x·W + b（W 行主序 inDim×3）
            WL = FloatArray(inDim * 3); fb.get(WL)
            BL = FloatArray(3); fb.get(BL)
            w1 = FloatArray(0); bias1 = FloatArray(0); w2 = FloatArray(0); bias2 = FloatArray(0)
        } else {
            w1 = FloatArray(inDim * HIDDEN); fb.get(w1)
            bias1 = FloatArray(HIDDEN); fb.get(bias1)
            w2 = FloatArray(HIDDEN * 3); fb.get(w2)
            bias2 = FloatArray(3); fb.get(bias2)
        }

        // ONNX 编码器
        val e = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(2)
        val modelBytes = ctx.assets.open("localjudge/bge.onnx").readBytes()
        val s = e.createSession(modelBytes, opts)

        // 输入名按模型实际声明取（不同导出版本可能变）
        s.inputNames.forEach { n ->
            when {
                n.contains("input_ids") -> inIds = n
                n.contains("attention_mask") -> inMask = n
                n.contains("token_type_ids") -> inType = n
            }
        }

        vocab = v
        W1 = w1; b1 = bias1; W2 = w2; b2 = bias2
        env = e; session = s
        ready = true
        loadState = "就绪"
        Logx.i("本地判定层就绪：词表 ${v.size}｜模型 ${modelBytes.size / 1048576}MB｜" +
               "分类头 ${headBytes.size / 1024}KB｜${System.currentTimeMillis() - t0}ms")
        // 分词自检：与训练端 bert_tok.py 输出逐 id 比对（不一致 = 模型全错，必须暴露）
        try {
            val probe = "小明: 你在干嘛\n我: 在跑图\n小明: 我也来了\n判断：最后一句 小明 说的「我也来了」需要我接话吗"
            val ids = IntArray(MAXLEN); val mask = IntArray(MAXLEN)
            tokenize(probe, ids, mask)
            val n = mask.sum()
            Logx.i("分词自检(${n}): " + ids.take(n).joinToString(","))
        } catch (_: Throwable) {}
    }

    // ---------------- 对外主入口 ----------------

    /**
     * 判定最近一段聊天该怎么处理。
     * @param rows    readPanelTexts3() 的结果（文本, y‰, x‰）
     * @param curText 当前要回复的这条消息（树可能滞后，判定必须以它为准）
     * @param curFrom 当前这条的说话人
     * @return null 表示"判不了"（未加载/没内容），上层应退回原逻辑
     */
    fun judge(
        rows: List<Triple<String, Int, Int>>,
        curText: String = "",
        curFrom: String = "",
        rowSpeakers: Array<String>? = null,
        rowHeights: IntArray? = null
    ): Verdict? {
        if (!ready) return null
        // v8.19g296cg41（用户 11-21「一直在点气泡卡输入」）：占位符**不进模型**——
        //  实机 91 条 trace 里 66 条在给「气泡挂起待查」打分（must 恒 0.26/不插），
        //  它没有语义、唯一职责是触发查树；打分只烧 CPU 还污染 trace。
        if (curText.trim() == "气泡挂起待查") {
            return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "占位符（触发查树）")
        }
        // v8.19g296cg38：候选本身是残片词 → 直接不回（buildLines 拦不到这条路：
        //  curText 经 reorderWithCurrent 会被追加进 lines 绕过树行过滤）
        if (curText.isNotBlank() && curText.trim() in FRAG_ROWS) {
            return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "碎片（名字残片）")
        }
        // v8.19g296cg39：被叫 AI/人机/豆包 → 直接必回（规则层，见 isAiCall 注释）
        if (curText.isNotBlank() && isAiCall(curText.trim())) {
            return Verdict(TIER_MUST, 1f, 0f, 0f, 0L, "被叫 AI/人机（规则）")
        }
        // v8.19g296cg86：打招呼短句 → 直接必回（模型对「哈喽」只给 0.32，多人场景漏）
        if (curText.isNotBlank() && isGreetRow(curText.trim())) {
            return Verdict(TIER_MUST, 1f, 0f, 0f, 0L, "打招呼（规则）")
        }
        val raw = buildLines(rows, rowHeights = rowHeights, rowSpeakers = rowSpeakers)
        if (raw.isEmpty() && curText.isBlank()) return null
        val lines = reorderWithCurrent(raw, curText, curFrom)
        if (lines.isEmpty()) return null
        if (lines.size == 1 && lines[0].tx.length <= 1) return null

        val last = lines.last()
        // v8.19g296cg33：**先记忆再拦截**——即使 last 是碎片（要被 SKIP），同帧树行里的
        //  正常消息也必须进滚动缓存，否则那一帧的上下文就白白丢了。
        rememberLines(lines)
        // v8.19g296cg32：**碎片规则拦截**——纯标点/表情/语气词直接判不插，不进模型。
        //  实测这些碎片里 can 最高到 0.84（`..........`），模型会误插；规则拦是零误判的。
        if (isJunk(last.tx)) {
            return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "碎片（纯标点/表情/语气词）")
        }
        // 用缓存补上下文：**只在单帧太少时才用**。
        //  实测（200 题）：单帧 ≥3 条时用缓存反而掉分（78% → 71%）——缓存会把上一轮
        //  话题的无关消息混进来；单帧 <3 条时（真实场景 51%）缓存才有正收益。
        val frameCtx = lines.dropLast(1).takeLast(6)
        // v8.19g296cg41（用户 11-21「分人识别完全 0 作用」实锤）：**ctx 里"我"最多留 2 条**——
        //  实机 trace 统计：说话人标注「我」440 条 vs「玩家」74 条，ctx 常被自己连发塞满
        //  （6 条里 5~6 条是我的独白，别人的话一条没有）→ 模型看不出最后一句在对谁说 → 全判不插。
        //  另：说话人唯一来源是消息后缀（覆盖 2%），所以"玩家"是所有别人共用标签，
        //  真正的分人要靠聊天文字颜色聚类（待做）。
        val ctx = limitSelfInCtx(if (frameCtx.size >= 3) frameCtx else cachedCtx(6, last.tx), 2)
        val speakers = LinkedHashSet<String>()
        ctx.forEach { if (it.sp.isNotBlank()) speakers.add(it.sp) }
        if (last.sp.isNotBlank()) speakers.add(last.sp)
        val nPeople = speakers.size.coerceAtLeast(2)

        if (!xDumped) {
            xDumped = true
            Logx.i("本地判定·行解析：" + lines.takeLast(6).joinToString(" ／ ") {
                "${it.sp}@${it.y}(x${it.x})"
            } + " ｜ 说话人=${speakers.joinToString("/")}")
        }

        // 【硬规则】2 人场景 = 除我之外只有 1 个说话人：对方说什么都回
        //  ⚠ 判据两路取"或"，兼顾两种失败：
        //    ① otherLineCount<=1（非我行只有 1 行）→ 即使名字推导失败也是 2 人（实弹：我+玩家）
        //    ② 已知名字去重后只有 1 个（且没有未知占位）→ 名字可读的 2 人场景
        //    反例必须挡住："小明和阿澈互聊（没我）"、"两个都是玩家"（人数不明）
        // v8.19g296cg29：**只判「这场是不是超过 2 个人」**（用户 2026-11-19 08:13 定）
        //  ① 后缀分出 ≥2 个不同说话人 → 确定「多人」（实测 23/1627 帧，虽少但零误判）
        //  ② 画面兜底：YOLO 2 分钟内出现过 ≥3 人 → 算多人（滞回吸收帧间抖动，用户指定）
        //  ③ 两者都说"没有多人"、且视觉确实在跑（30 秒内数到过 1~2 人）→ 一对一，直接回
        //  ④ 视觉没跑（模型没加载/抓帧失败）→ 不敢断言一对一 → 交给模型
        //  旧写法按"行数"推人数，实弹 23:19 把 3 人以上判成 2 人、于是 0ms 全回 —— 那条已废。
        val others = speakers.filter { it != "我" && it != "系统" && it != "玩家" }
        // v8.19g296cg57（用户 11-21 11:20：「这不是只有 2 人在聊天？为什么没触发 2 人必回」）：
        //  **树优先于画面**——聊天里有几个人说话，才是"多人聊天"；
        //  画面里有几个**路人不说话**的，不该影响判断。
        //  实弹：遇境里只有「大号」在跟鲸宝聊，YOLO 数到 3 个玩家框（含自己+路过的人）→
        //  锁「多人」并每帧续期 → 一对一必回从未生效 → 全程靠模型 → must 0.07 → 哑巴。
        val namedSpeakers = others.size     // 仅用于日志展示
        // v8.19g296cg82（用户 11-21 20:16「只要 2 人以上，不要管在场有什么人！听懂没！」）：
        //  **人数唯一决定快慢路**——画面连续 ≥3 个框（含自己 = 在场 ≥2 个其他人）→
        //  多人场景，**所有人说的都走本地判定模型打分**，大号/陌生人一视同仁，
        //  不看说话人认没认出名字；画面没数到 3 人且视觉在跑 → 一对一 → 必回。
        //  树说话人从此只做两件事：日志展示 + 模型输入里的说话人标注。
        //  （cg57 的"树优先"、cg81 的"配到真名才必回"全部废弃——四人场景里
        //   只要大号一个人有真名，旧逻辑就把 3 个陌生人的话全当一对一放行了。）
        val crowded = CrowdState.crowded()
        val sureOneOnOne = CrowdState.confidentTwo()
        // v8.19g296cg80（用户 11-21 20:03「为什么每句话都在回复？那种不客气都回复？」）：
        //  **客套闭环词是一对一必回的唯一例外**。树优先必回（cg57）治好了哑巴，
        //  但把对话收尾的客套话也全接了——19:49 实弹「谢谢你蒙古人..」→「不客气」
        //  被判一对一必回，硬接了一句「嗯，那先这样吧」。
        //  「不客气/不用谢/没事」是这轮对话的**句号**，接它必然牛头不对马嘴。
        //  判据：去标点后**完全相等**才拦——长句、问句、一切其他文本不拦（宁可多回不漏真话）。
        //  多人场景不在此拦（模型自己会判），这里只治"0ms 必回"绕过模型的那条路。
        if (sureOneOnOne && last.sp != "我" && last.sp != "系统" && isAckClose(last.tx)) {
            return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "客套闭环（不回）")
        }
        // v8.19g296cg105（用户 11-29 12:22「分人识别关闭着，不插什么！」）：
        //  **分人识别关闭 = 放弃「谁在跟谁说」**——判定层不再做插话/归属打分，
        //  除 自己发的 / 系统 / 客套句 / 垃圾（上面已拦）外，一律必回。
        //  病根：分人关闭后模型只能看到匿名「玩家」，拿不到归属信息却仍被要求判
        //  "该不该插"——实测「zn？哪个啊」(must 0.145/can 0.650) 是追问鲸宝刚说完的话，
        //  被判不插 → 对话直接断链。放弃归属判断就该放弃"不插"这个结论。
        //  代价（用户已确认）：多人场景里别人互聊也会回——想要精准请打开分人识别。
        if (!com.skyai.assistant.core.Config.speakerDetectEnabled) {
            if (last.sp == "我" || last.sp == "系统") {
                return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "自己/系统消息（不回）")
            }
            if (isSelfSentText(last.tx)) {
                return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "自己发过的（不回）")
            }
            if (isAckClose(last.tx)) {
                return Verdict(TIER_SKIP, 0f, 0f, 1f, 0L, "客套闭环（不回）")
            }
            return Verdict(TIER_MUST, 1f, 0f, 0f, 0L, "分人识别关闭→必回")
        }
        if (!crowded && sureOneOnOne && last.sp != "我" && last.sp != "系统") {
            // v8.19g296cg76（用户 11-21 13:34「分人识别有判定出是2人吗」）：
            //  **日志带上认出来的说话人**，不用再翻 trace 猜——判一对一直接写「一对一必回(大号)」。
            val who = if (namedSpeakers == 1) others.firstOrNull() ?: "" else ""
            return Verdict(TIER_MUST, 1f, 0f, 0f, 0L,
                if (who.isNotEmpty()) "一对一必回($who)" else "一对一必回")
        }
        // 每帧说话人变化才打一行（避免刷屏）——这是"分人到底认没认出来"的唯一直接证据
        run {
            val sig = speakers.joinToString("/")
            if (sig != lastSpeakerSig) {
                lastSpeakerSig = sig
                Logx.i("分人：本帧说话人=[$sig]｜真实名字 $namedSpeakers 人｜" +
                    when {
                        crowded -> "在场≥2 其他人 → 多人 → 全走模型"
                        sureOneOnOne -> "画面就我们俩 → 一对一必回"
                        else -> "视觉未跑 → 走模型"
                    })
            }
        }

        val t0 = System.currentTimeMillis()
        return try {
            val text = render(ctx, last, nPeople)
            val ids = IntArray(MAXLEN); val mask = IntArray(MAXLEN)
            tokenize(text, ids, mask)
            val emb = encode(ids, mask) ?: return null
            val f = feats(ctx, last, nPeople, speakers)
            val probs = mlp(emb, f) ?: return null
            val ms = System.currentTimeMillis() - t0
            // v8.19g296cg91（用户 21:39「只动分人，不要分支」）：全库单一门槛，
            //  crowded 只决定"走不走模型"，不影响门槛数字。
            val tier = when {
                probs[TIER_MUST] >= MUST_TH -> TIER_MUST
                probs[TIER_CAN] >= CAN_TH -> TIER_CAN
                else -> TIER_SKIP
            }
            trace(text, probs, tier, ms)                        // v8.19g296cg36：判定输入落盘
            Verdict(tier, probs[TIER_MUST], probs[TIER_CAN], probs[TIER_SKIP], ms, "模型")
        } catch (e: Throwable) {
            Logx.err("本地判定失败：${e.message?.take(60)}")
            null
        }
    }

    // ---------------- 行解析 ----------------

    private fun normText(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s.lowercase()) {
            if (c.isLetterOrDigit() || c.code in 0x4E00..0x9FA5) sb.append(c)
        }
        return sb.toString()
    }

    /**
     * 把「当前要回的这条」放到序列最后。
     * 树快照可能滞后或被截断，直接拿树末行当"最后一句"会判错对象。
     *
     * v8.19g296ch3：**最后一句的说话人以调用方传入的 curFrom 为准**——
     *  AutoEngine 的 speakerOfRow3 有「排除已回复/自己发过/名字库」等一整套校验，
     *  比这里的粗略推导准。两套推导各说各话会让 sameSpk/pairChat 特征抖动。
     */
    private fun reorderWithCurrent(lines: List<Line>, curText: String, curFrom: String): List<Line> {
        if (curText.isBlank()) return lines
        val n = normText(curText)
        if (n.isEmpty()) return lines
        val goodFrom = curFrom.isNotBlank() &&
            curFrom != "未知" && curFrom != "在场玩家" && curFrom != "对方"
        val idx = lines.indexOfLast {
            val t = normText(it.tx)
            t == n || (n.length >= 4 && t.length >= 4 && (t.contains(n.take(6)) || n.contains(t.take(6))))
        }
        if (idx >= 0) {
            val hit = lines[idx]
            val fixed = if (goodFrom) hit.copy(sp = curFrom) else hit
            if (idx == lines.size - 1) {
                return lines.dropLast(1) + fixed
            }
            val rest = lines.filterIndexed { i, _ -> i != idx }
            return rest + fixed
        }
        val sp = if (goodFrom) curFrom else "玩家"
        return lines + Line(sp, curText, (lines.lastOrNull()?.y ?: 0) + 1, 0)
    }

    private fun buildLines(rows: List<Triple<String, Int, Int>>, rowColors: IntArray? = null, rowHeights: IntArray? = null, rowSpeakers: Array<String>? = null): List<Line> {
        // v8.19g296ch16：**同一行被拆成两个 TextView 时先合并**（y 差 ≤3‰）。
        //  实弹 23:19：`怎么了 ..@136 ／ 欧尼@137`、`怎么啦@231 ／ 我17@232`
        //  —— 是同一条消息的两段；不合并会把后半段当"名字行"，把下一句配错人。
        val merged = ArrayList<Triple<String, Int, Int>>(rows.size)
        for (r in rows.sortedBy { it.second }) {
            val tx = r.first.trim()
            if (tx.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null && kotlin.math.abs(last.second - r.second) <= 3) {
                merged[merged.size - 1] = Triple((last.first + " " + tx).trim(), last.second, last.third)
            } else merged.add(Triple(tx, r.second, r.third))
        }
        val sorted = merged
        val out = ArrayList<Line>(16)
        // v8.19g296cg43：颜色数组与原始 rows 一一对应；合并行取第一行（合并 key 就是第一行 y）的颜色
        val clrByY = HashMap<Int, Int>(rows.size)
        if (rowColors != null) {
            for (i in rows.indices) {
                if (i < rowColors.size && rowColors[i] != 0) clrByY[rows[i].second] = rowColors[i]
            }
        }
        // v8.19g296cg45：说话人结果（与 rows 一一对应；来自 AutoEngine speakerOfRow3）
        val spkByY = HashMap<Int, String>(rows.size)
        if (rowSpeakers != null) {
            for (i in rows.indices) {
                if (i < rowSpeakers.size) spkByY[rows[i].second] = rowSpeakers[i]
            }
        }
        // v8.19g296cg44（用户 11-21：「名字在另一个图层，树里本来就能拿到真实名字」）：
        //  **名字图层配对**——光遇面板每条消息上方有一行名字 TextView（字体更小）。
        //  判据：节点高度 ≤ 全行中位数×0.8 + 2~8 字 + 无标点 + 非残片词。
        //  配对：绑到它下方 0~70‰ 内最近的消息行。配上的行说话人 = 真实名字（零猜测）；
        //  名字行本身不再当消息吃进去。颜色（cg43）作为无名字时的后备。
        val nameRowYs = HashSet<Int>(8)
        val nameOfMsgY = HashMap<Int, String>(8)
        if (rowHeights != null && rowHeights.isNotEmpty()) {
            val hs = ArrayList<Int>(rows.size)
            for (i in rows.indices) if (i < rowHeights.size && rowHeights[i] > 0) hs.add(rowHeights[i])
            hs.sort()
            val med = if (hs.isNotEmpty()) hs[hs.size / 2] else 0
            if (med > 0) {
                for (i in rows.indices) {
                    if (i >= rowHeights.size) break
                    val hgt = rowHeights[i]
                    if (hgt <= 0 || hgt > med * 8 / 10) continue
                    val tx = rows[i].first.trim()
                    if (tx.length !in 2..8) continue
                    if (tx.any { it in "，。！？、,.!?…—～~：:;；\"“”" }) continue
                    if (tx in FRAG_ROWS || DOTS_RE.matches(tx)) continue
                    if (tx.all { ch -> ch.isDigit() }) continue
                    val ny = rows[i].second
                    if (ny < TOP_UI_Y) continue
                    nameRowYs.add(ny)
                    val target = sorted.firstOrNull { it.second in (ny + 1)..(ny + 70) } ?: continue
                    nameOfMsgY[target.second] = tx
                }
            }
        }

        for (r in sorted) {
            val tx = r.first.trim()
            if (tx.isEmpty()) continue
            val y = r.second
            val x = r.third
            val clr = clrByY[y] ?: 0
            if (y > NAME_TAG_Y) continue                      // 名牌区，不是聊天
            if (y < TOP_UI_Y) continue                        // 顶部状态栏/logo，不是聊天
            // v8.19g296cg44：名字图层行本身不是消息（它的名字已配给下方消息）
            if (y in nameRowYs) continue
            // v8.19g296cg29：纯点号 = 名字层残影，不是消息（旧代码把它当消息，污染 94%）
            if (DOTS_RE.matches(tx)) continue
            // v8.19g296cg38：**独立残片词拦截**（用户 2026-11-19 20:18 拍板）——整行恰好是
            //  "大号/小号/路人/某人/陌生人"这类名字残影（树 y 差≤3 合并的产物），不是消息。
            //  盲测 200 道 fragment 场景 43%（8 道误回全在此），规则从源头拦 = 100%。
            //  只拦整行精确命中（"我大号来了"等真实消息不受影响）。
            if (tx in FRAG_ROWS) continue
            if (isSystemText(tx)) { out.add(Line("系统", tx, y, x)); continue }
            // v8.19g296cg45（用户 11-21 10:10：「AI 回复层就是可以拿到真实名字」）：
            //  **直接用 AutoEngine 的说话人结果**（speakerOfRow3 + isNameRowByPosition，
            //  AI 回复层 panelContextForAi 早就配好了"名字: 内容"）。判定层自己另搞一套
            //  "只认后缀/全标玩家"的解析，才是分人 0 作用的根。"" = 名字行本身（跳过）。
            val spkHint = spkByY[y]
            if (spkHint != null && spkHint.isEmpty()) continue
            // v8.19g296cg42（用户 11-21 实锤：「是你把别人说话也标记成我了」）：
            //  **自己消息判据从"x≥380 右对齐"改为"文本命中 Config.selfSent"**——
            //  实机 judge_trace 里被标「我」的 109 条文本有 77 条鲸宝从没发过
            //  （"老子。好困""那我先走了""你是ai吗"…全是别人/大号说的，x 稍长就过 380）。
            //  Config.selfSent 是 markSelfSent 持久化的真实发送记录（跨重启保留）→ 零误标。
            //  代价：别人碰巧说同一句会标成我（可忽略）；重启前的自己旧消息会显示"玩家"（可接受）。
            if (isSelfSentText(tx)) {
                out.add(Line("我", tx, y, x))
                continue
            }
            // cg45：AI 回复层已认出的真实名字 → 直接用（优先于后缀/名字图层/颜色）
            if (!spkHint.isNullOrBlank() && spkHint != "玩家") {
                out.add(Line(spkHint, tx, y, x, clr))
                continue
            }
            // v8.19g296cg29：**后缀式名字**「正文 - 名字」→ 拆出真正的说话人
            val sfx = SUFFIX_NAME.find(tx)
            if (sfx != null) {
                val nm = normSpeaker(sfx.groupValues[1].trim())
                val body = tx.substring(0, sfx.range.first).trim()
                if (nm.isNotEmpty()) {
                    // 整行只有「- 名字」没有正文 → 这是名字残片，不是消息，丢弃
                    if (body.isEmpty()) continue
                    out.add(Line(nm, body, y, x))
                    continue
                }
            }
            // v8.19g296cg44：**名字图层配对**（优先于颜色/玩家兜底）
            val nmLyr = nameOfMsgY[y]
            if (nmLyr != null) {
                out.add(Line(nmLyr, tx, y, x, clr))
                continue
            }
            // v8.19g296cg43：颜色指纹兜底（无名字时按"同色=同人"分给 P1/P2…）
            if (clr != 0) {
                out.add(Line(colorSpeaker(clr), tx, y, x, clr))
                continue
            }
            // v8.19g296cg29：**独立文字名字行已被证伪，这里不再猜说话人**。
            //  实测（1627 帧真实树行）：旧「名字行」启发式（短、无标点、无语气词）认出来的
            //  全是消息 —— 「吃块电池歇歇」「评价一下我们」「很好」「帅气」都被当成人名，
            //  下一句就配给了它：说话人整段串号，还凭空造出"多人"（612 帧误判）。
            //  真名字只有两个来源：① 消息后缀（上面已解析）② 系统消息（"XX 上线了"）。
            //  cg44 新增第三个来源：名字图层（高度+位置配对，见函数开头）。
            out.add(Line("玩家", tx, y, x))
        }
        return out
    }

    private fun isSelfRow(x: Int): Boolean = x >= SELF_X

    /** v8.19g296cg42：这句话是不是鲸宝真正发过的（Config.selfSent 持久化真值） */
    private fun isSelfSentText(tx: String): Boolean {
        val n = normText(tx)
        if (n.isEmpty()) return false
        return try {
            Config.selfSent.any { normText(it) == n }
        } catch (_: Throwable) { false }
    }

    private fun isSystemText(s: String): Boolean =
        s.contains("进入了你的世界") || s.contains("点亮了您的星星") ||
        s.contains("上线了") || s.contains("送了你一颗心")

    /** v8.19g296cg41：ctx 里保留最多 maxSelf 条"我"的行（从最近往前数），其余剔除 */
    private fun limitSelfInCtx(ctx: List<Line>, maxSelf: Int): List<Line> {
        if (ctx.isEmpty()) return ctx
        var selfSeen = 0
        val out = ArrayList<Line>(ctx.size)
        for (l in ctx.asReversed()) {
            if (l.sp == "我") {
                selfSeen++
                if (selfSeen > maxSelf) continue
            }
            out.add(l)
        }
        out.reverse()
        return out
    }

    // v8.19g296cg29：`looksLikeName` 已删除 —— 它把「吃块电池歇歇」「评价一下我们」
    //  这类短消息认成人名（1627 帧里 612 帧误判），是分人串号的直接原因。
    //  说话人现在只有两个来源：消息后缀（SUFFIX_NAME）、系统消息（isSystemText）。

    // ---------------- 文本拼装（与训练端 render() 一致） ----------------

    private fun render(ctx: List<Line>, last: Line, nPeople: Int): String {
        val sb = StringBuilder()
        sb.append("多人游戏聊天记录（").append(nPeople).append("人在场，我是其中一员）：\n")
        for (l in ctx) sb.append(l.sp).append(": ").append(l.tx).append('\n')
        sb.append(last.sp).append(": ").append(last.tx)
        sb.append("\n判断：最后一句 ").append(last.sp).append(" 说的「").append(last.tx).append("」需要我接话吗")
        return sb.toString()
    }

    // ---------------- 27 个结构特征（顺序必须与训练端 feats() 一致） ----------------

    private val QWORDS = arrayOf("？", "?", "吗", "呢", "什么", "怎么", "哪", "谁", "几", "多少", "要不要", "是不是", "有没有")
    private val GREET = arrayOf("早", "晚安", "拜拜", "哈喽", "你好", "吃了吗", "下线", "先撤", "明天见", "睡吧", "我下了")
    private val BROAD = arrayOf("大家", "各位", "都来", "一起", "来的", "集合", "跟上", "出发", "有人", "谁要", "缺人", "扣1", "都谁", "咱们")
    private val HELPW = arrayOf("谁能", "有人会", "帮我", "怎么过", "怎么开", "求带", "教我", "卡住", "求助", "带带我")
    private val NAME_POOL = arrayOf(
        "小明", "阿澈", "夏小雪", "DeepSeek", "小鱼", "老张", "橙子", "阿七",
        "沐沐", "大白", "可乐", "十七", "花卷", "阿凉", "阿柚", "小满"
    )

    private fun feats(
        ctx: List<Line>, last: Line, nPeople: Int, speakers: Set<String>
    ): FloatArray {
        val f = FloatArray(FEAT_DIM)
        val tx = last.tx
        val prev = if (ctx.isNotEmpty()) ctx.last() else null
        val prevSp = prev?.sp ?: ""
        val prevIsMe = prevSp == "我"
        val hasYou = tx.contains("你")
        val hasMeName = tx.contains("鲸宝")
        val isQ = QWORDS.any { tx.contains(it) }
        val isGreet = GREET.any { tx.contains(it) }
        val isSys = isSystemText(tx)
        val isBroad = BROAD.any { tx.contains(it) }
        val isHelp = HELPW.any { tx.contains(it) }
        val sameSpk = prevSp.isNotEmpty() && prevSp == last.sp
        // 【BUGFIX】名字命中必须去重：同一个人名会同时被 NAME_POOL 和 speakers 命中，
        //  旧写法算两次 → namesInLast 偏大 → 特征分布与训练端不一致
        val nameHits = HashSet<String>(4)
        for (n in NAME_POOL) if (tx.contains(n)) nameHits.add(n)
        for (s in speakers) {
            if (s.length >= 2 && s != "我" && s != "玩家" && s != "系统" && tx.contains(s)) {
                nameHits.add(s)
            }
        }
        val namesInLast = nameHits.size.coerceAtMost(3)
        val meInCtx = ctx.any { it.sp == "我" }
        val tail4 = (ctx.takeLast(3).map { it.sp } + last.sp).filter { it.isNotBlank() }
        val pairChat = tail4.toSet().size <= 2 && !tail4.contains("我")
        var lastMePos = -1
        val all = ctx.map { it.sp } + last.sp
        for (i in all.indices.reversed()) {
            if (all[i] == "我") { lastMePos = i; break }
        }
        val meRecent = if (lastMePos >= 0 && (all.size - 1 - lastMePos) <= 3) 1f else 0f
        val onlyTwo = if (speakers.size <= 2 && meInCtx) 1f else 0f

        f[0] = if (hasYou) 1f else 0f
        f[1] = if (hasMeName) 1f else 0f
        f[2] = if (isQ) 1f else 0f
        f[3] = if (isGreet) 1f else 0f
        f[4] = if (isSys) 1f else 0f
        f[5] = if (isBroad) 1f else 0f
        f[6] = if (isHelp) 1f else 0f
        f[7] = if (prevIsMe) 1f else 0f
        f[8] = if (sameSpk) 1f else 0f
        f[9] = if (hasYou && prevIsMe) 1f else 0f
        f[10] = if (isQ && namesInLast == 0) 1f else 0f
        f[11] = if (pairChat) 1f else 0f
        f[12] = if (isQ && prevIsMe) 1f else 0f
        f[13] = if (meInCtx) 1f else 0f
        f[14] = if (isBroad && !pairChat) 1f else 0f
        f[15] = if (isHelp && !pairChat) 1f else 0f
        f[16] = meRecent
        f[17] = if (meRecent > 0 && hasYou) 1f else 0f
        f[18] = onlyTwo
        f[19] = if (onlyTwo > 0 && isQ) 1f else 0f
        f[20] = if (onlyTwo > 0 && !isSys) 1f else 0f
        f[21] = nPeople.coerceAtMost(8) / 8f
        f[22] = speakers.size.coerceAtMost(8) / 8f
        f[23] = tx.length.coerceAtMost(40) / 40f
        f[24] = ctx.size.coerceAtMost(8) / 8f
        var sw = 0
        for (i in 1 until all.size) if (all[i] != all[i - 1]) sw++
        f[25] = sw.coerceAtMost(8) / 8f
        f[26] = namesInLast / 3f
        return f
    }

    // ---------------- 分词（BERT 中文，与训练端 bert_tok.py 1:1） ----------------

    private fun isCjk(c: Char): Boolean {
        val v = c.code
        return (v in 0x4E00..0x9FFF) || (v in 0x3400..0x4DBF) || (v in 0xF900..0xFAFF)
    }

    private fun basicSplit(text: String): MutableList<String> {
        val out = ArrayList<String>(32)
        val buf = StringBuilder()
        for (ch in text) {
            if (isCjk(ch)) {
                if (buf.isNotEmpty()) { out.add(buf.toString()); buf.setLength(0) }
                out.add(ch.toString())
            } else if (ch.isLetterOrDigit() || ch == '-' || ch == '_') {
                buf.append(ch)
            } else {
                if (buf.isNotEmpty()) { out.add(buf.toString()); buf.setLength(0) }
                if (!ch.isWhitespace()) out.add(ch.toString())
            }
        }
        if (buf.isNotEmpty()) out.add(buf.toString())
        return out
    }

    private fun wordpiece(word: String): List<String> {
        if (word.length > 100) return listOf("[UNK]")
        vocab[word]?.let { return listOf(word) }
        val pieces = ArrayList<String>(4)
        var start = 0
        val n = word.length
        while (start < n) {
            var end = n
            var cur: String? = null
            while (start < end) {
                var sub = word.substring(start, end)
                if (start > 0) sub = "##$sub"
                if (vocab.containsKey(sub)) { cur = sub; break }
                end--
            }
            if (cur == null) return listOf("[UNK]")
            pieces.add(cur)
            start = end
        }
        return pieces
    }

    private fun tokenize(text: String, ids: IntArray, mask: IntArray) {
        val lower = text.lowercase().trim()
        var n = 0
        ids[n++] = vocab["[CLS]"] ?: 101
        var stop = false
        for (w in basicSplit(lower)) {
            for (p in wordpiece(w)) {
                ids[n++] = vocab[p] ?: vocab["[UNK]"] ?: 100
                if (n >= MAXLEN - 1) { stop = true; break }
            }
            if (stop) break
        }
        ids[n++] = vocab["[SEP]"] ?: 102
        for (i in 0 until n) mask[i] = 1
        while (n < MAXLEN) { ids[n] = 0; mask[n] = 0; n++ }
    }

    // ---------------- 推理 ----------------

    /**
     * v8.19g296cg145（用户 11-30「不要本地规则，要 BGE 这种更智能的」）：**文本向量**——给「记忆读取」用。
     *
     * 复用分人识别这**同一个 BGE 编码器**（同一模型文件、同一个 session），不另外加载模型
     * （用户 22:03：「我们不是有现成的分人识别 bge 吗」——已核对 MD5 与 HuggingFace 的
     * bge-small-zh-v1.5 int8 完全一致，向量余弦 1.000000）。
     *
     * - **动态长度**：句子多长算多长（长度对齐到 8 的倍数，减少 ORT 的形状特化次数），
     *   不 pad 到 128 → 短句只有十几~二十几个 token，比判定路径快数倍。
     * - 分词与判定路径同一套（[tokenize]）；线程安全（buffer / tensor 每次新建）。
     *
     * @return [CLS] 的 L2 归一化向量（512 维）；未就绪 / 空串 / 失败返回 null
     */
    fun embedText(text: String): FloatArray? {
        val s = session ?: return null
        val e = env ?: return null
        if (text.isBlank()) return null
        val idsBuf = IntArray(MAXLEN)
        val maskBuf = IntArray(MAXLEN)
        tokenize(text, idsBuf, maskBuf)
        var n = 0
        while (n < MAXLEN && maskBuf[n] == 1) n++
        if (n <= 2) return null
        val len = ((n + 7) / 8) * 8                      // 对齐到 8
        val idsL = LongArray(len); val maskL = LongArray(len); val typeL = LongArray(len)
        for (i in 0 until n) { idsL[i] = idsBuf[i].toLong(); maskL[i] = 1L }
        var tIds: OnnxTensor? = null
        var tMask: OnnxTensor? = null
        var tType: OnnxTensor? = null
        try {
            tIds = OnnxTensor.createTensor(e, LongBuffer.wrap(idsL), longArrayOf(1, len.toLong()))
            tMask = OnnxTensor.createTensor(e, LongBuffer.wrap(maskL), longArrayOf(1, len.toLong()))
            tType = OnnxTensor.createTensor(e, LongBuffer.wrap(typeL), longArrayOf(1, len.toLong()))
            val feeds = HashMap<String, OnnxTensor>(3)
            feeds[inIds] = tIds
            feeds[inMask] = tMask
            feeds[inType] = tType
            val out = s.run(feeds)
            try {
                val arr = (out[0].value as Array<Array<FloatArray>>)[0][0]   // [CLS]
                var sum = 0.0
                for (v in arr) sum += v.toDouble() * v
                val norm = Math.sqrt(sum).toFloat().coerceAtLeast(1e-9f)
                val res = FloatArray(arr.size)
                for (i in arr.indices) res[i] = arr[i] / norm
                return res
            } finally {
                try { out.close() } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            Logx.err("BGE 文本向量失败：${t.message}")
            return null
        } finally {
            try { tIds?.close() } catch (_: Throwable) {}
            try { tMask?.close() } catch (_: Throwable) {}
            try { tType?.close() } catch (_: Throwable) {}
        }
    }

    private fun encode(ids: IntArray, mask: IntArray): FloatArray? {
        val s = session ?: return null
        val e = env ?: return null
        val idsL = LongArray(MAXLEN); val maskL = LongArray(MAXLEN); val typeL = LongArray(MAXLEN)
        for (i in 0 until MAXLEN) {
            idsL[i] = ids[i].toLong()
            maskL[i] = mask[i].toLong()
        }
        var tIds: OnnxTensor? = null
        var tMask: OnnxTensor? = null
        var tType: OnnxTensor? = null
        try {
            tIds = OnnxTensor.createTensor(e, LongBuffer.wrap(idsL), longArrayOf(1, MAXLEN.toLong()))
            tMask = OnnxTensor.createTensor(e, LongBuffer.wrap(maskL), longArrayOf(1, MAXLEN.toLong()))
            tType = OnnxTensor.createTensor(e, LongBuffer.wrap(typeL), longArrayOf(1, MAXLEN.toLong()))
            val feeds = HashMap<String, OnnxTensor>(3)
            feeds[inIds] = tIds
            feeds[inMask] = tMask
            feeds[inType] = tType
            val out = s.run(feeds)
            // 【BUGFIX】out 必须在 finally 里关：cast 失败时旧写法不会 close，native 内存泄漏
            try {
                val arr = (out[0].value as Array<Array<FloatArray>>)[0][0]   // [CLS] 向量
                // L2 归一化（训练端同样处理）
                var sum = 0.0
                for (v in arr) sum += v.toDouble() * v
                val norm = Math.sqrt(sum).toFloat().coerceAtLeast(1e-9f)
                val res = FloatArray(arr.size)
                for (i in arr.indices) res[i] = arr[i] / norm
                return res
            } finally {
                try { out.close() } catch (_: Throwable) {}
            }
        } finally {
            tIds?.close(); tMask?.close(); tType?.close()
        }
    }

    private fun mlp(emb: FloatArray, f: FloatArray): FloatArray? {
        // v8.19g296cg35：线性头分支（logits = x·W + b，无隐层）
        if (headLinear) {
            if (WL.isEmpty()) return null
            val logits = FloatArray(3)
            var mx = -1e9f
            for (c in 0 until 3) {
                var acc = BL[c]
                for (i in 0 until EMB_DIM) acc += emb[i] * WL[i * 3 + c]
                for (i in 0 until FEAT_DIM) acc += f[i] * WL[(EMB_DIM + i) * 3 + c]
                logits[c] = acc
                if (acc > mx) mx = acc
            }
            var sum = 0f
            for (c in 0 until 3) { logits[c] = Math.exp((logits[c] - mx).toDouble()).toFloat(); sum += logits[c] }
            for (c in 0 until 3) logits[c] /= sum
            // v8.19g296cg37（2026-11-19 19:55 实锤修复）：训练类别序 = [0=must,1=can,2=skip]，
            //  TIER 常量序 = [0=SKIP,1=MUST,2=CAN]。旧代码直接 return 导致三档全错位：
            //  probs[TIER_MUST] 实读 can 维（训练无监督恒 0 → 必回通道永不触发）；
            //  probs[TIER_CAN] 实读 skip 维（不回概率高反而触发"可插话"乱回，19:37"你们好"skip=0.77 即此）；
            //  真 must（该回概率）被当 skip 扔掉 → "正常聊天全部不回"（19:39"我是来测试ai的"真 must=0.61 被扔）。
            return floatArrayOf(logits[2], logits[0], logits[1])
        }
        if (W1.isEmpty()) return null
        val inDim = EMB_DIM + FEAT_DIM
        val hid = FloatArray(HIDDEN)
        for (j in 0 until HIDDEN) {
            var acc = b1[j]
            var k = 0
            for (i in 0 until EMB_DIM) { acc += emb[i] * W1[k * HIDDEN + j]; k++ }
            for (i in 0 until FEAT_DIM) { acc += f[i] * W1[k * HIDDEN + j]; k++ }
            hid[j] = if (acc > 0f) acc else 0f
        }
        val logits = FloatArray(3)
        var mx = -1e9f
        for (c in 0 until 3) {
            var acc = b2[c]
            for (j in 0 until HIDDEN) acc += hid[j] * W2[j * 3 + c]
            logits[c] = acc
            if (acc > mx) mx = acc
        }
        var sum = 0f
        for (c in 0 until 3) { logits[c] = Math.exp((logits[c] - mx).toDouble()).toFloat(); sum += logits[c] }
        if (sum <= 0f) return null
        for (c in 0 until 3) logits[c] /= sum
        // v8.19g296cg37：旧 MLP 头训练同样用 [0=must,1=can,2=skip] 编码，同款重排（注释见线性分支）
        return floatArrayOf(logits[2], logits[0], logits[1])
    }

    // ---------------- v8.19g296cg36：判定输入落盘 ----------------
    // 喂给模型的模板全文+三档概率写进 judge_trace.jsonl（>400KB 清空轮转）。
    // 用途：以后"为什么这句没回/分数怪"直接 adb 拉 judge_trace.jsonl 看真实输入，不再靠猜。
    // v8.19g296cg101：落盘目录改 Logx.logDirOf（外部私有目录，release 包 adb pull 直接可取）。
    private fun trace(text: String, probs: FloatArray, tier: Int, ms: Long) {
        val ctx = appCtx ?: return
        try {
            val f = java.io.File(Logx.logDirOf(ctx), "judge_trace.jsonl")
            if (f.length() > 400_000L) f.writeText("")
            val o = org.json.JSONObject()
            o.put("ts", java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
            o.put("must", String.format(java.util.Locale.US, "%.3f", probs[TIER_MUST]))
            o.put("can", String.format(java.util.Locale.US, "%.3f", probs[TIER_CAN]))
            o.put("skip", String.format(java.util.Locale.US, "%.3f", probs[TIER_SKIP]))
            o.put("tier", tier)
            o.put("ms", ms)
            o.put("text", text)
            f.appendText(o.toString() + "\n")
        } catch (_: Throwable) {}
    }
}
