/*
 * ═══════════════════════════════════════════════════════════════
 *  v8.19g296 系列（2026-10-31）正式架构速查（详情见工程根「架构说明.md」）
 *  ─────────────────────────────────────────────────────────────
 *  触发三层：实时(OCR候选+YOLO气泡) / 每秒巡检残留树 / 气泡挂≥3s兜底
 *  文本来源：节点树 100%（零错字），OCR 只当触发+位置信号
 *  点击规则：树活着一律不点；树死了点气泡恢复（唯一点击目的）
 *  噪声不点击：名字变体/回声/乱读/短串 → 只读树
 *  树原文标已回复：发送成功后 markReplied(target.text)
 *  上下文：10 分钟窗口 / 100 条 / 每句带说话人 / 非中文插语言指令
 *  发送链：写入 1 次即弃 → 重试 → 4x250ms；③60ms 点击（250ms=防闪退专属）
 *  ═══════════════════════════════════════════════════════════════
 */
package com.skyai.assistant.brain

/* ============================================================================
 * 【铁律·2026-11-13 00:24 用户死命令】**OCR 文本一律不进回复链**
 *
 * 光遇的节点树是精确文本（一个错字都不会有）；OCR 会错字、乱序、把多行
 * 拼成碎片（实弹：「整开整！\n家伙，大十终兕丷线了\n刘家大，…」——树里根本没有）。
 *
 * 所以：
 *   ① 任何候选消息，进判定链前必须过 `isTextInTree()` —— 找不到对应树行 = 丢弃；
 *   ② **不要用「碎片拦截 / 长度过滤 / 拼接防护」这类补丁去绕** —— 那是治症状，
 *      根因是 OCR 文本参与了判定，直接掐断来源；
 *   ③ OCR 只允许用在：视觉定位、气泡点击坐标、画面元素识别。**不读文字内容。**
 * ============================================================================ */


import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.skyai.assistant.acc.ActionExecutor
import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.coord.TemplateCoordinator
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.PersonaMemory
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.net.DeepSeekClient
import com.skyai.assistant.net.VisionClient
import com.skyai.assistant.net.SmartControl
import com.skyai.assistant.net.VisionLocator
import com.skyai.assistant.net.SceneIndex
import com.skyai.assistant.vision.P
import com.skyai.assistant.vision.Msg
import com.skyai.assistant.vision.Scene
import com.skyai.assistant.vision.ScreenClassifier
import com.skyai.assistant.vision.MapClassifier
import com.skyai.assistant.vision.ColorTracker
import com.skyai.assistant.vision.Target
import com.skyai.assistant.vision.VisionLocal
import com.skyai.assistant.vision.VlmNavigator
import com.skyai.assistant.vision.YoloDetector
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * 决策引擎：整个系统的大脑，串起「看 → 想 → 说 / 做」的闭环。
 *
 * 一个 tick 的完整流程：
 *   1. 取帧      CaptureService.grab()
 *   2. 识别      VisionLocal 语义识别（YOLO）→ Scene（归一化坐标 + 聊天文本）
 *   3. 去重      过滤掉已经回复过的消息，避免同一句话反复回应
 *   4. 生成      DeepSeekClient.reply()  → 一句人话
 *   5. 执行      ActionExecutor.sendChat() → 点输入框 / 写文本 / 点发送
 *   6. 补充      若开启自动点击，再按置信度点击视觉模型给出的目标
 */
object AutoEngine {

    /** v8.18g35：自动跑图功能已整体移除——本常量恒 false，规则驱动与 VLM 领航取指两处
     *  门卫保留结构但永不触发；未来若要恢复跑图，改回真实开关即可。 */
    private const val AUTO_DRIVE_REMOVED = false

    @Volatile
    var running = false
    /** v8.19g296cdz：引擎启动时间戳——个性聊天冷启动保护用 */
    @Volatile private var engineStartTs = 0L
    /** v8.19g296ceh：树行诊断签名（变化才打日志） */
    private var lastRowsSig = ""
    /** v8.19g296cel：全节点 dump 限流 */
    private var lastNodeDumpTs = 0L
    /** v8.19g296cg156：树结构采样节流 */
    private var lastTreeStructTs = 0L
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var appCtx: Context? = null

    /** 已回复过的消息指纹，避免复读 */
    private val replied = LinkedHashSet<String>()

    /** 上轮是否检测到聊天信号（强制下轮 OCR，抓一闪而过的聊天气泡） */
    private var lastFrameHadChat = false

    /** 被带跑图状态：自己没推摇杆、画面却在动，且刚点过牵手键 → 被好友带跑 */
    @Volatile private var ledSince = 0L
    @Volatile private var ledActive = false
    private var ledNoMoveCount = 0

    /** 帧间运动检测（画面是否在动） */
    private var sceneMoving = false
    private var lastFrameMini = IntArray(0)

    /** 刚点过牵手键的时间（用于被带跑判定） */
    private var lastHoldTapMs = 0L

    /** 误弹"确认退出"框自动取消的时间戳 */
    private var lastExitCancelTs = 0L

    /** 挂机环视时间戳 */
    private var lastIdleLookTs = 0L

    /** 自己刚发过的回复（用于阻止"回复被读回→再回复"的高频自问自答） */
    private var lastReplyText = ""
    private var lastReplyTextTs = 0L

    /** v8.19g207：本轮识别到的、**位于"自己气泡"（米白底）里**的文本。
     *  每轮由 `markSelfBubbleLines()` 刷新；过滤链据此判"这是我说的"。
     *  **空集 = 本轮一个都没判定出来（弃权）** ⇒ 过滤链自动落回原有文本比对，
     *  行为与改动前完全一致 —— 保证"最差不变差"。*/
    private var bubbleSelfTexts: Set<String> = emptySet()
    // v8.18：输入区幻觉词黑名单（输入法候选词等，反复出现即拉黑）
    private val noReplySet = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val panelSeenCount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    // v8.18c 常驻文字追踪：y桶 -> 首见时间（同位置 >8s = 引导/UI 文字，非消息）
    private val staticTextSeen = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // v8.18c 碎片轰炸节流：30s 内 ≥2 次"看不懂"类回复 → 静默 60s（对方刷碎片时不跟着刷屏）
    @Volatile private var gibberishReplyCount = 0
    @Volatile private var gibberishReplyTs = 0L
    @Volatile private var gibberishMuteUntil = 0L

    // v8.18g6 光遇高频词 OCR 误读矫正：只收实锤形近对（官方译名为准，不编造）。
    // 0907 实锤：暮土→暴十/暴士（暮→暴 土→十）、遇境→偶境（遇→偶 同"禺"旁）。
    // 新误读实锤往这里加即可（日志里看到读错→正确名）。
    private val SKY_OCR_FIXES = linkedMapOf(
        "暴十" to "暮土",
        "暴士" to "暮土",
        "暮十" to "暮土",   // v8.18g74：2010 实弹"暮十啊"（十/土 形近）被乱读门拦 2 击
        "偶境" to "遇境",
        "莫龙" to "冥龙",   // v8.18g74：2010 实弹"莫龙多"（冥→莫）
        "云山" to "云野"    // v8.18g74：2011 实弹"你觉得云山好还是暴"
    )

    /** v8.18g6：入站文本的光遇专有名词矫正（只用于读入方向，不改自己发出的回复） */
    private fun fixSkyTerms(raw: String): String {
        var s = raw
        for ((bad, good) in SKY_OCR_FIXES) if (bad in s) s = s.replace(bad, good)
        return s
    }

    /** v8.18g6：系统公告/活动广播（"……新任务现已开启！"）不是聊天消息，不进队不回复 */
    private fun isAnnouncement(t: String): Boolean = t.contains("现已开启")

    /** v8.19g296av：退出确认弹窗（「确定要退出游戏吗？」）是系统对话框，不是聊天消息，
     *  21:14 用户实弹：弹窗文字触发回复流程。两种模式一律硬拦。 */
    private fun isExitConfirm(t: String): Boolean =
        t.contains("确定要退出") || t.contains("退出游戏") || t.contains("确认退出")

    /** v8.18g74：好友上线系统提示（"金上线了！""抖音随机，上线了！"）——游戏系统消息不是人话，
     *  既不进队也不回复（此前被判正常 → 鲸宝回"来都来了，进来吧"在回系统提示）。
     *  真人自己说"我刚上线/我也上线了"（含"我"）不算。 */
    private fun isFriendOnlineNotice(t: String): Boolean {
        val s = t.trim()
        if (s.contains("我")) return false
        val bare = s.removeSuffix("！").removeSuffix("!").removeSuffix("。").trim()
        return bare.endsWith("上线了")
    }
    // v8.18d 短消息重看计数：回显窗/可疑短串拦的短消息，出现 ≥2 次（对方真在催）→ 放行评估
    private val shortRewatchCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // v8.18g 纯中文疑似乱读计数：同文本 3 分钟窗 ≥3 次 → 升级真消息放行（防误杀失联，不永拒）
    private val garbledSeen = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    // v8.18g2 兜底放行的疑似乱读：60s 内回复走固定话术，不进 DeepSeek（防"错字"吐槽伤人）
    private val rescuedGarbled = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // v8.18g21 一次性救回标记：同文本只走一次固定话术救回，第 4 击起仍放弃，防"卡送"式循环刷屏
    private val rescuedGarbledOnce =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    // v8.18g50 乱读救回话术：随机池 + 30s 节流（0909 实弹：连发两条"没看懂，可以再说一遍吗？"
    // 对方一脸懵又回"没看懂"，陷入怪圈）——30s 内再次触发救回直接静默不发
    private val RESCUE_REPLY_TEXTS = listOf("没看懂诶？", "？", "啥？", "啊？", "啥意思", "等等我没看懂")
    private const val RESCUE_REPLY_GAP_MS = 30_000L
    private var lastRescueReplyTs = 0L

    /** v8.18g111：上一轮巡检的时间戳——用于检测"主循环被阻塞"（间隔远超巡检间隔即异常） */
    private var lastTickAt = 0L

    /** v8.19g131：上一轮「语义识别」摘要的指纹——内容相同就不再重复打日志（降噪，见 tick 内注释）。 */
    private var lastSceneSig = ""

    /** v8.19g131：卡顿提示的节流时间戳（10 秒一次）。 */
    private var lastSlowLogAt = 0L

    /**
     * v8.19g133：最近一次**收到**消息的时间戳 —— 主动搭话"安静计时"的一半。
     *
     * 安静计时起点 = `maxOf(lastSendTs, lastMsgRecvTs)`：
     *  · 我说话了 → `lastSendTs` 刷新 → 计时重来
     *  · 别人说话了 → 本变量刷新 → 计时重来
     * 两边任一有动静都算"还在聊"。距起点超过 `Config.proactiveIntervalMs`
     * （界面上那个「空闲搭话 N 秒」）才算安静下来。
     *
     * 【为什么不用单独一个变量】最初我写了个 `lastChatActivityTs` 靠三处手工更新，
     * 自查时发现**漏了"我回复对方"那一处** —— 会导致刚回完话就允许搭话。
     * 改成 max 计算后，`lastSendTs` 本来就在所有发送路径上刷新，**不可能漏**。
     */
    @Volatile private var lastMsgRecvTs = 0L

    /**
     * v8.19g133：主动搭话的退避截止时间。
     * 模型判断"此刻不适合开口"时设成 now+3min —— 否则每轮（1 秒一次）都会重新调一次 LLM，
     * 白烧 token 且毫无意义（画面没变，判断也不会变）。
     */
    @Volatile private var nextProactiveTryTs = 0L
    private const val PROACTIVE_BACKOFF_MS = 3 * 60_000L

    // v8.18e 多帧择优候选池：同位置多次读取的原始行（保留精确 y），8 秒窗口
    private class MFCand(val text: String, val conf: Float, val y: Int, val ts: Long)
    private val multiFrameCand = java.util.concurrent.ConcurrentHashMap<Int, MutableList<MFCand>>()

    /**
     * 多帧择优 v2（OcrBench 定案版）：跨帧行聚类 → 簇内投票。
     * 聚类条件：|y差|≤18 且 与簇内任一文本 editDistance ≤ 0.45×maxLen（同一条消息的多个读法聚成一簇，
     * 不同消息绝不互挤）；簇内择优：出现次数 → 长度 → conf。
     * —— 替换旧"y/30 分桶 + conf 优先"版：旧版两缺陷 OcrBench 实测（错字 2→4，漏行 3→6，负收益）：
     *    ① conf 陷阱：错读版本经常 conf 更高（"楼号"0.94 > 正确"小号"0.66），conf 优先系统性选错；
     *    ② 桶碰撞：yNorm 只差 3 的两条消息同桶互挤，整条被吞。
     * v2 修复两缺陷，bench 成绩与单帧持平（真机帧间随机摇摆 bench 无法模拟，开启前需真机 A/B）。
     * 开关 Config.multiFrameEnabled 默认关。
     */
    private fun pickBestLines(lines: List<com.skyai.assistant.vision.VisionLocal.OcrLine>): List<com.skyai.assistant.vision.VisionLocal.OcrLine> {
        val now = System.currentTimeMillis()
        // 1) 入池（保留精确 y）
        for (l in lines) {
            val t = l.text.trim()
            if (t.length < 2) continue
            multiFrameCand.getOrPut(l.y / 30) { mutableListOf() }.add(MFCand(t, l.conf, l.y, now))
        }
        // 2) 清理过期（8 秒未更新）
        val candIt = multiFrameCand.iterator()
        while (candIt.hasNext()) {
            val e = candIt.next()
            // v8.18g12：窗口 8s→20s——气泡存续 30~60s，8s 样本太少（移动/渲染延迟场景
            // 单帧常读不全）。mf_consensus 实测跨帧共识 95%、多帧投票可找回移动中漏掉的行
            e.value.removeAll { c -> now - c.ts > 20_000 }
            if (e.value.isEmpty()) candIt.remove()
        }
        // 3) 展开为扁平列表，按 y 排序后聚类
        val flat = ArrayList<MFCand>()
        for ((_, list) in multiFrameCand) for (c in list) flat.add(c)
        flat.sortBy { it.y }
        val clYs = ArrayList<MutableList<Int>>()          // 每簇的 y 集合
        val clTexts = ArrayList<MutableList<Pair<String, Float>>>()  // 每簇的 (文本, conf) 集合
        for (m in flat) {
            var hit = -1
            for (ci in clYs.indices) {
                val cy = clYs[ci].average()
                if (kotlin.math.abs(m.y - cy) > 18) continue
                val similar = clTexts[ci].any { editDistance(m.text, it.first) <= 0.45f * maxOf(m.text.length, it.first.length) }
                if (similar) { hit = ci; break }
            }
            if (hit >= 0) { clYs[hit].add(m.y); clTexts[hit].add(m.text to m.conf) }
            else { clYs.add(mutableListOf(m.y)); clTexts.add(mutableListOf(m.text to m.conf)) }
        }
        // 4) 簇内择优：出现次数 → 长度 → conf
        val out = ArrayList<com.skyai.assistant.vision.VisionLocal.OcrLine>()
        for (ci in clYs.indices) {
            val cnt = HashMap<String, Int>()
            for ((t, _) in clTexts[ci]) cnt[t] = (cnt[t] ?: 0) + 1
            val best = clTexts[ci].sortedWith(compareByDescending<Pair<String, Float>> { cnt[it.first] ?: 0 }
                .thenByDescending { it.first.length }
                .thenByDescending { it.second }).first()
            val yMean = (clYs[ci].average().toInt() / 30) * 30
            out.add(com.skyai.assistant.vision.VisionLocal.OcrLine(best.first, yMean, best.second))
        }
        return out.sortedBy { it.y }
    }

    // v8.18b 待回队列：确认值得回的消息进队，气泡消失后仍可从队列恢复评估，
    // 直到真正回复（markReplied 出队）或 60 秒过期——根治"气泡消失=消息冻死"
    private val pendingQueue = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
    /** v8.19g287：本轮"队列合并"吞掉的 older 条目 key —— **先不出队**，等回复真正发出后再清。
     *  原逻辑（older 立即出队）的坑：合并文本若是成文本，后续屏幕确认链找不到对应行会被丢，
     *  而它已经出队 ⇒ 消息永久丢失（实弹 03:04:59：「那你要不就天睡觉吧」就这样消失 ✗）。
     *  留队方案：本轮丢失 → 下轮还能兜底合并（不丢）；回复发出 → 清队（不重复）；
     *  堆积由队列上限 3 条 + 60s 过期兜底 ✓ */
    private val pendingMergedKeys = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /**
     * v8.18b 碎片判定器：毫无逻辑的词 = OCR 对着输入区/面板残影硬认出的碎片。
     * 特征（满足任一）：
     *  1. 含非常用符号 ×※†‡（正常聊天不会出现）
     *  2. 短文本同时混有拉丁字母和汉字（"At拆""At折×"——正常中文消息不混 1~2 个字母，
     *     纯英文由 isGarbled 管）
     */
    private fun isFragment(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.any { it == '×' || it == '※' || it == '†' || it == '‡' ||
                    it == '【' || it == '】' || it == '〖' || it == '〗' }) return true
        if (t.length <= 4) {
            val hasHan = t.any { it.code in 0x4E00..0x9FFF }
            val hasLat = t.any { it in 'a'..'z' || it in 'A'..'Z' }
            if (hasHan && hasLat) return true
        }
        return false
    }

    /**
     * v8.19g132：**单字符噪声读法**判定——气泡连拍择众前的最后一道过滤。
     *
     * 实弹（2026-09-15 20:09:51）：`有点无聊 / e / 你那边呢V / 恩， / 你那边呢闪 / 嗯， → 择众「e」`
     * 六条读法里选出了**单字母 e** 当消息。OCR 常把气泡边缘/光标读成 "e"、"x"、"." 这类单字符。
     *
     * 【判据为什么不能简单按"长度≥2"剔】
     * 玩家**真的会只发一个字** —— GREETING_WHITELIST 里就有「好」「嗯」「行」「6」「ok」，
     * 按长度剔会把真实单字回复一起误伤（回都不回）。
     * 所以只剔「**单个字符 且 既非汉字也非数字**」：
     *   "e" / "x" / "v" / 残留符号 → 剔；  「嗯」「哦」「6」 → 保留。
     * norm() 已去空白与标点，所以纯符号读法的 norm 为空串，天然不会被长度 1 命中。
     */
    /** v8.19g261：连拍「读法散乱」结论按文本留存（120s 窗口）——队列兜底条目也据此判噪声。
     *  3 字消息不参与词表判定（g260），噪声防御全靠连拍相似度，所以结论必须留存。 */
    private val scatterSeen = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun isScatterNoise(text: String): Boolean {
        val k = norm(text)
        if (k.isEmpty()) return false
        val ts = scatterSeen[k] ?: return false
        if (System.currentTimeMillis() - ts > 120_000L) {
            scatterSeen.remove(k)
            return false
        }
        return true
    }

    /** v8.19g264：残片读法 —— 数字串/字母串/短符号串/已知名字，不该进投票池也不该被回复。
     *  实测（2026-10-09）择众选中噪声 12 次：40/IVO/一/5/96/VIVO/号/正/皮/8/？/8 */
    private fun isResidualRead(s: String): Boolean {
        val n = norm(s)
        if (n.isEmpty()) return true
        if (n.all { it.isDigit() }) return true
        // v8.19g267：**必须排除汉字** —— Kotlin 的 Char.isLetter() 对汉字也为 true，
        // 原写法会把整串汉字判成"纯字母"剔除 → 实测每轮连拍都报"噪声/残片 4~6"、投票池恒空 ✗
        if (n.all { it.isLetter() && it.code < 0x4E00 }) return true
        if (n.length <= 2 && n.none { it.code in 0x4E00..0x9FFF }) return true
        return false
    }

    /** v8.19g264：「不回」日志去重 —— 同一 reason+文本 60s 内只打一次（此前「VIVO」每轮刷屏十余次） */
    private val noReplyLogTs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun logNoReply(reason: String, text: String) {
        val k = "$reason|${norm(text)}"
        val now = System.currentTimeMillis()
        val prev = noReplyLogTs[k]
        if (prev != null && now - prev < 60_000L) return
        noReplyLogTs[k] = now
        Logx.i(" 不回（$reason）：$text")
    }

    private fun isNoiseRead(r: String): Boolean {
        val n = norm(r)
        if (n.length != 1) return false
        val c = n[0]
        return !(c.code in 0x4E00..0x9FFF || c.isDigit())
    }
    @Volatile private var lastPanelCloseTs: Long = 0L

    /** 上次自动发言的时间戳，用于发言冷却 */
    private var lastSendTs = 0L

    /** v8.19g296ch1：本地判定层的沉默计数——连续多少条没说话（防哑巴）；时间用 lastSendTs */
    @Volatile private var silentStreak = 0
    /** v8.19g296ch3：主循环判定去重——同一句每 tick 都判会让沉默计数虚高
     *  （实弹 21:05：同一句 can=0.50 被判 4 次，silentStreak 从 1 推到 3 → 提前插话） */
    @Volatile private var lastLocalJudgeKey = ""
    @Volatile private var lastLocalJudgeTs = 0L
    // v8.18g58：发送结束沿检测——结束后 1s 内评估缓冲（面板刚收起残影/动画未稳）
    private var sendBusyPrev = false
    private var sendEndedAt = 0L
    private var lastChatPanelOpenTs = 0L   // 最近一次主动打开聊天面板的时间（判断聊天流程占用）

    /** 两帧确认：同一条消息连续两帧出现才回复（防自发言回环 + 抗 OCR 抖动） */
    private var pendingMsg: Msg? = null
    private var pendingTs = 0L

    /** v8.17x(E)：最近收到的对方消息（norm 文本→时间），用于检测"对方重复同一句=卡了/异常" */
    private val recentIncoming = ArrayDeque<Pair<String, Long>>()

    /** 启动播报：引擎启动后第 4 秒自动向游戏内发一句启动确认 */
    private const val STARTUP_ANNOUNCE_MS = 4000L

    /** v8.18g20：本次运行实际发出的启动播报（启动时按当前厂商计算写入），
     *  自发言识别（isSelfSent）和上下文过滤统一用它比对，厂商中途切换也不影响回显识别 */
    @Volatile
    private var lastStartupAnnounce = "DeepSeek大王，已经成功启动啦！"
    // v8.18g25：启动语发出时刻——防读特征匹配的时间窗（只拦启动后短时间的回声，防误杀正常聊天）
    @Volatile
    private var lastStartupAnnounceTs = 0L

    /** v8.18g20：启动播报按当前厂商适配——选谁说谁，自定义兜底鲸宝大王
     *  v8.18g109：判据改用 effectiveProvider()——用户选 DeepSeek 但没填 dsKey 时会自动回退到
     *  "其它模型"，若仍按 llmProvider 判断，会播报"DeepSeek大王"而实际在用自定义模型。 */
    private fun startupAnnounceText(): String {
        if (com.skyai.assistant.net.DeepSeekClient.effectiveProvider() != "other") {
            return "DeepSeek大王，已经成功启动啦！"
        }
        return when {
            Config.oBase.contains("bigmodel.cn") -> "智谱大王，已经成功启动啦！"
            Config.oBase.contains("moonshot") -> "Kimi大王，已经成功启动啦！"
            Config.oBase.contains("dashscope") -> "千问大王，已经成功启动啦！"
            Config.oBase.contains("openai.com") -> "GPT大王，已经成功启动啦！"
            Config.oBase.contains("siliconflow") -> "硅基大王，已经成功启动啦！"
            // v8.18g25：豆包特殊启动语（用户钦定文案，非"豆包大王"模板）
            Config.oBase.contains("volces") -> "我豆包将用最不绕弯的方式和你说话"
            else -> "鲸宝大王，已经成功启动啦！"
        }
    }

    /** 画面深度分析是否正在后台运行（避免 reasoner 流式分析阻塞巡检循环导致漏掉短暂气泡） */
    @Volatile
    private var activityAnalysisRunning = false

    /** 最近一次识别的画面是否处于《光遇》中，供 UI 预览显示 */
    @Volatile
    var lastInGame: Boolean? = null

    /** 行为模型最近一次预测 [x, y, downProb]（悬浮窗预览画标记用） */
    @Volatile
    var lastBehaviorPred: FloatArray? = null
        private set

    /** 行为执行节流，避免一轮识别后连续乱点 */
    private var lastBehaviorExecuteTs = 0L

    /** 本轮是否已由行为模型完成点击；用于避免规则自动点击重复触发 */
    @Volatile
    private var behaviorExecutedThisTick = false
    // 2026-12-19 用户：好友树(YOLO friend_tree)开着时 → 行为执行自动点击里 牵手/拥抱/公主抱/背背 暂停
    //   （面板里的按钮会被误当作场景按钮狂点）；friend_tree 消失瞬间恢复。纯本地 YOLO 状态，不经过 AI。
    //   只掐 auto-click 那两条路径，AI（AgentLoop）自己调的 svc.tap/tap_target 完全不受影响。
    @Volatile private var friendTreeOpen = false
    private val SOCIAL_AUTO_KEYS = setOf("hold_interact", "hug", "piggyback", "princess_carry")

    /** 判断层：当前意图（悬浮窗展示 + 门控发言/移动） */
    @Volatile
    var currentIntent: Intent = Intent.IDLE
        private set
    /** 判断层当前要面向/去靠近的目标元素 */
    @Volatile
    private var intentTarget: Target? = null

    /** 识别效果图保存节流 */
    private var lastShotTs = 0L

    /** 本地 OCR 节流：至少间隔这么久才全屏 OCR 一次（几何检测每轮都跑） */
    private var lastOcrTs = 0L
    /** v8.19g296e：实验模式面板最近一次使用时间戳（0=面板已关）。自适应面板续命用 */
    @Volatile private var freshYoloTargets: List<com.skyai.assistant.vision.Target>? = null   // v8.19g296t：重定位帧的 YOLO 结果（关面板避人复用）
    @Volatile private var lastPanelUseTs = 0L
    // v8.19g296bk：气泡挂起兜底上次触发时间（30s 冷却）
    private var lastBubbleForceTs = 0L
    /** v8.19g296cg163：占位符「气泡挂起待查」最后一次被判定层拒绝的时间（8 秒冷却） */
    private var lastPlaceholderRejectTs = 0L
    // v8.19g296cg37：残留树"连续查树无果"计数——死锁窄例外的门槛（≥3 且气泡挂起≥30s → 放行点气泡）
    private var stuckNoResultCount = 0
    // v8.19g296cg41（用户 11-21 反馈"聊天时几十次点气泡卡输入"）：窄例外硬冷却 60s
    private var lastForceTapTs = 0L
    // v8.19g296cg46（用户 11-21 10:18：日志实测"树死点气泡"75 次，19:28~19:31 每 3~4 秒一次）：
    //  **树空恢复点击冷却 15s**——原逻辑树一读空就每轮去点，完全没节流。
    private var lastTreeDeadTapTs = 0L
    // v8.19g296cg50：节点全属性 dump 只打一次
    // v8.19g296cg53：节点属性 dump 从"只打一次"改成**限频 8s**——
    //  只打一次时抓到的那帧全是坏节点（width 负），没有"名字+内容"配对样本，
    //  等于没拿到任何可用数据。现在每次带 w/h（像素宽高 + 每字宽度）落盘。
    private var lastTreeDumpTs = 0L
    // v8.19g296bx：已知玩家名字集合（树后缀行持续收集）——OCR 名字变体过滤用
    private val knownPlayerNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /**
     * v8.19g296cg151（用户 12-01）：**头顶名字标签高度标尺**（像素，最近 40 次观测取众数）。
     * 名字标签（实测 h84）与单行头顶气泡（h75）只差 9px，"≥门槛"分不开；
     * "和已确认的名字标签一样高"才是物理事实。见 classifyPanelRows 开头的校准。
     */
    private val nameTagHist = ArrayList<Int>()
    @Volatile private var nameTagH = 0

    /** v8.19g296ch6：系统消息里的名字提取（"皮蛋小号 上线了！" → 皮蛋小号） */
    private val SYS_NAME_RE = Regex("^(.{1,12}?)\\s*(上线了|进入了你的世界|点亮了您的星星|送了你一颗心)")

    /**
     * v8.19g296ch8：**归一化用于"这条是否见过"**——去掉尾部标点/空白并转小写。
     *  实弹：树里同一条消息在闪（`why...` → `why ..` → `why`），旧写法当成 3 条不同消息
     *  反复重判，一条消息要 4 秒才通过（发现延迟均值 4.2s 的主因之一）。
     */
    private fun normFreshText(s: String): String {
        var t = s.trim()
        var i = t.length
        while (i > 0 && t[i - 1] in " .。,，!！?？~～…·-—、;；:：") i--
        return t.substring(0, i).lowercase()
    }

    /**
     * v8.19g296ch6：**静态元素检测**（文本 → (y, 连续出现次数)）。
     *  实弹 21:21：玩家名牌「皮蛋小号」常驻 y≈320，位置几乎不动，却每轮都被当成候选，
     *  最后被"连发合并"选成主消息 → 回了句「嗯，小号也来啦」。
     *  真消息会滚动（y 大变）或在几秒内被回复，不会连续 5 次同位置出现。
     */
    private val staticRows = HashMap<String, Pair<Int, Int>>()

    // v8.19g296cg85（用户 11-21 20:59「原话是蝴蝶门上面可以穿墙进去吗，模型只收到穿墙进去」）：
    //  **光遇聊天消息是逐字浮现动画**——无障碍节点的 text = 当前已显示的字符。
    //  铁证：鲸宝自己发的「哦，你是让我开挂体验啊，那我不敢。」（15 字），树里读回
    //  「哦，你是让我开挂体验」（9 字，正好停在第一行末）；同一折行消息 9 字 → 13 字
    //  跨帧变化。判定抢在浮现完成前 → 模型拿到半句话。
    //  修法：**长度稳定才放行**——第一次见到该文本先记长度，下一帧（巡检周期 500~750ms）
    //  长度没变才当新消息。浮现中的消息每帧变长 → 自动等动画完成。
    private val msgLenSeen = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /**
     * v8.19g296cg87（用户 11-21 21:08「只要2帧确定没变就立马放」）：**内联快速确认**。
     *  旧写法第一帧记长度、等下一个巡检周期（500~750ms）才确认——太慢。
     *  现在：第一次见 → 当场 sleep 160ms → 重读同一行（y±12/x±30 定位）→
     *  长度相同 → 立即放行（总延迟 160ms）；还在变 → 更新长度等下帧。
     */
    private fun msgLenStable(s: String, y: Int, x: Int): Boolean {
        if (msgLenSeen.size > 300) msgLenSeen.clear()
        val k = normFreshText(s)
        if (k.isEmpty()) return true
        // v8.19g296cg156（用户 12-01 13:20「一句话等了我十几秒」）：**比归一化后的长度**。
        //  游戏气泡后面跟打字动画（`.` → `..` → `...`，日志里 18% 的树行都有），
        //  旧写法比原始长度 → 第一帧永远"不稳定" → 快通道不接；而这条又已经被写进
        //  lastTreeTexts（见过），**之后再也不会被认为新** → 只能等兜底，实测拖了 24.6 秒
        //  （「我的生日马上要到了」13:19:15 进树 → 13:19:40 才发出）。
        //  归一化会去掉尾部标点/省略号，逐字显示（真的在长）仍然判得出来。
        val len = k.length
        val prev = msgLenSeen.put(k, len)
        if (prev != null && prev == len) return true   // 帧间已确认稳定 → 立即放
        // 内联快速二次确认（不等下一个巡检周期）
        try { Thread.sleep(160) } catch (_: Throwable) {}
        val re = try { SkyAccessibilityService.instance?.readPanelRowsX() } catch (_: Throwable) { null }
        if (re != null) {
            val same = re.firstOrNull {
                kotlin.math.abs(it.y - y) <= 12 && kotlin.math.abs(it.x - x) <= 30
            }
            if (same != null) {
                val nl = normFreshText(same.text).length
                msgLenSeen[k] = nl
                return nl == len                     // 160ms 后正文没变（动画点不算）→ 立即放
            }
        }
        return prev != null                              // 重读失败 → 沿用帧计数结果
    }

    /** v8.19g296ch15：**坏点黑名单**——点过之后面板没打开的位置。
     *  实弹 23:09：坐下后玩家头顶的聊天图标被 YOLO 判成 bubble(331,473,84%)，
     *  每 4 秒点它一次 → 面板不开 → 树仍空 → 再点 → 用户看到"频繁点开聊天又秒关"。
     *  规则：点完 300ms 后树仍 0 条 → 该坐标加入黑名单 120 秒，不再作为气泡候选。 */
    private val badTapCells = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastBubbleTapX = -1
    @Volatile private var lastBubbleTapY = -1
    private fun tapCellKey(x: Int, y: Int) = "${x / 60}_${y / 60}"
    private fun isBadTap(x: Int, y: Int): Boolean {
        val ts = badTapCells[tapCellKey(x, y)] ?: return false
        return System.currentTimeMillis() - ts < 120_000L
    }
    private fun markBadTap(x: Int, y: Int) {
        if (x <= 0 || y <= 0) return
        try {
            if (badTapCells.size > 60) badTapCells.clear()
            badTapCells[tapCellKey(x, y)] = System.currentTimeMillis()
        } catch (_: Throwable) {}
    }
    // v8.19g296cb2：队列条目连续评估无果计数（≥5 次放弃，治"空树上死锁空转"）
    private val pendingEvalCount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    // v8.19g296cc6：**全局**评估无果计数——合并候选的文本 key 每轮都变（滚雪球），
    // per-key 计数永远到不了 5（小米机 21:15 实弹：同一批垃圾合并 4+ 轮仍循环）。
    // 改为全局：连续 8 次「查树无果」→ 整队清空（树读不到时，队列里等再久也没用）。
    @Volatile private var globalNoResultCount = 0
    // v8.19g296cb4：节点树不可用保险丝——连续 3 次「点恢复后仍 0 条」= 系统限制无障碍
    // 读取（vivo/OriginOS 隐私管控实弹），停止恢复点击，提示用户去系统设置授权
    @Volatile private var reviveFailCount = 0
    @Volatile private var treeUnavailableLogTs = 0L
    // v8.19g296ca2：残留树巡检间隔 = 1000~1200ms 随机（每次巡检后重摇，去机械节拍）
    @Volatile private var residualNextGapMs = 1000L
    // v8.19g296ccd：搭话无回应退避——上次主动搭话时间 + 当前退避时长
    //（搭话后对方没回 → 5 分钟起 ×2 递增上限 30 分钟；对方一回应立刻清零）
    @Volatile private var lastProactiveTs = 0L
    @Volatile private var proactiveNoReplyBackoffMs = 0L
    // v8.19g296ccg：链式查树时间点（发送成功后 4.5s 强制巡检一次，清剩余未回）
    @Volatile private var chainCheckAtTs = 0L
    // v8.19g296bu：气泡连续可见起始时间（本 tick scene.targets 直接判定，0=当前无气泡）
    @Volatile private var bubbleSeenSinceTs = 0L
    // v8.19g296bs：最近一次「查树无新消息」时间——之后 8s 内的候选只入队不再点面板
    //（治乱码变体洪水：残留树死后每条乱码候选都点一次气泡，8s 内点了 4 次）
    @Volatile private var lastNullFetchTs = 0L
    // v8.19g296bo：残留树存活追踪（用户 01:22：自测能活多久 + 失效瞬间精准捕捉）
    @Volatile private var residualHadRows = false
    @Volatile private var residualFirstRowsTs = 0L
    @Volatile private var lastResidualCheckTs = 0L

    /** v8.18g155 **消息识别抑制窗**：发送流程期间键盘/输入法会盖住屏幕，
     *  此时识别读到的都是键盘 UI 文字（实测「Ai拆X」「大送」就是这么来的，连续半个月每次发送都读到）。
     *  由 TemplateCoordinator 在两个时间点设置：点输入框时开启（带自释放兜底），点发送键后 0.3s 恢复。 */
    @Volatile private var recogSuppressUntil = 0L
    private var lastSuppressLogTs = 0L

    /** 抑制消息识别 ms 毫秒（到点自动恢复；每次调用覆盖旧期限） */
    fun suppressRecognize(ms: Long) {
        recogSuppressUntil = SystemClock.elapsedRealtime() + ms
    }

    /** 状态变化回调，UI 用来刷新按钮 */
    var onStateChanged: ((Boolean) -> Unit)? = null

    // ---------- v8.18g150 动态巡检：4 档状态驱动 + 设备门限 + 跟随快速通道 + 分阶段计时 ----------
    /** 最近一次「对话事件」（收到可回复消息）——对话档 500 的依据（90s 衰减窗） */
    @Volatile private var lastConvTs = 0L
    /** 最近一次「画面有活动」（看到玩家/聊天UI）——半活跃档 750 的依据（45s 衰减窗） */
    @Volatile private var lastSeenActTs = 0L
    /** 下一轮巡检延迟（tick() 顶部按当前状态算好，调度器读它） */
    @Volatile private var nextDelayMs = Config.intervalMs.toLong()
    /** 设备推理能力采样：含 OCR 轮的（抓帧+视觉）耗时 —— 真吃 CPU 的部分，网络等待不算 */
    private val inferSamples = ArrayDeque<Long>()
    /** 跟随快速轮计数（每 3 轮放行一次完整轮，保留聊天耳朵） */
    // 分阶段计时（累计 + 次数，每 10 轮汇总一次，用数据找优化点）
    private var statGrab = 0L; private var statVis = 0L; private var statVisOcrMs = 0L
    private var statVisOcrN = 0; private var statRound = 0L; private var statN = 0
    @Volatile private var lastGrabMs = 0L
    @Volatile private var lastVisMs = 0L
    @Volatile private var lastVisOcr = false

    /** 设备门限：按「含 OCR 轮的推理耗时**低分位数**」给出当前允许的最快档延迟。
     *  慢设备不允许快档 —— 否则持续满载发热降频，反而更慢。样本不足时先按快设备处理。
     *
     *  v8.19g162：**中位数 → 25% 分位**（用户 2026-09-21 口径：样本里"大量 1000 多、但也有不少
     *  500 左右"时应当按 **500 给档**）。理由：慢样本大多是被阻塞/网络/调度抖动污染的，
     *  不代表 CPU 真实能力；取低分位 = 对设备能力做**乐观估计**，正好回答"它到底能做到多快"。
     *   不是取 min：全样本都慢时低分位同样慢，不会误判成快档。 */
    private fun fastestAllowedDelay(): Long {
        if (inferSamples.size < 8) return 250L
        val s = inferSamples.sorted()
        val p25 = s[(s.size / 4).coerceIn(0, s.size - 1)]
        return when {
            p25 <= 500L -> 250L
            p25 <= 900L -> 500L
            p25 <= 1400L -> 750L
            else -> 1000L
        }
    }

    /** 跟随期的固定巡检延迟：**实时控制回路，不受设备门限压制**（窗口 ≤40s，高频采样是刚需） */
    private val FOLLOW_TICK_DELAY = 250L
    /** v8.19g162：档位最少保持时长 —— 用户口径「一个档起码稳 30 秒」，防频繁换档 */
    private val TIER_HOLD_MS = 30_000L
    /** 当前生效档位 / 档位生效时刻 / "连续算出更快档"的计数 */
    private var pollHoldTier = 0L
    private var tierSetTs = 0L
    private var pollFastCnt = 0

    /** 按当前状态算下一轮巡检延迟（4 档，**快进慢出**）：
     *  进快档 = 事件驱动（立即生效）；退档 = 窗口过期（90s/45s 渐进）。
     *  依据全部是「距最后事件多久」的衰减窗，**不用瞬时 UI 状态**（气泡在不在屏会闪，才是误变档来源）。
     *
     *  v8.19g161 两处修正（用户 2026-09-21 实测反馈）：
     *  ① **跟随期不再套设备门限** —— 原来走 `maxOf(250, floor)`，被顶回 500~750，
     *     实测跟随期间隔确实是 750。一步 = 推摇杆400 + 观察450 + 等待750 ≈ 1.6s（日志实测 2~6s），
     *     反馈严重滞后 → **冲过头**。门限是"慢设备别满载"用的，不该在控制回路里生效。
     *  ② **降档加迟滞** —— 实测 31 条统计里换档 12 次（39%）。改成变快需连续 3 轮确认。
     *  v8.19g162：**再加 30 秒稳定期**（用户口径「一个档起码稳 30 秒」）—— 单靠迟滞削不平，
     *     实测仍会两分钟内换 4 次；现在**任何档位变更**都要求距上次变更 ≥ `TIER_HOLD_MS`，
     *     变快还要**额外**连续 3 轮确认（双重防抖）。跟随期不受此约束（窗口 ≤40s，且结束要能立刻回档）。 */
    private fun pollDelay(): Long {
        val now = SystemClock.elapsedRealtime()
        // 用户 12-07：说「去霞谷」后要等很久才开走 —— 引擎一轮 3.7~4s，
        // 判断回来了也要等下一轮。判断刚发出去的 3 秒内提速到 250ms，尽快落地。
        if (now - SmartControl.lastAskTs() < 3000L) {
            pollFastCnt = 0
            tierSetTs = 0L
            return FOLLOW_TICK_DELAY
        }
        if (taskName.isNotEmpty()) {
            pollFastCnt = 0
            tierSetTs = 0L      // 任务结束后立刻回常规档
            return FOLLOW_TICK_DELAY
        }
        val floor = fastestAllowedDelay()
        val tier = when {
            System.currentTimeMillis() - lastConvTs < 90_000L -> 500L   // 对话中（含我方回复后的窗口）
            System.currentTimeMillis() - lastSeenActTs < 45_000L -> 750L // 半活跃：附近有聊天痕迹
            else -> Config.intervalMs.toLong()                   // 纯挂机：人设页那个数 = 最慢档
        }
        val want = maxOf(tier, floor)
        // 首次：直接落档
        if (pollHoldTier == 0L) {
            pollHoldTier = want
            tierSetTs = now
            return want
        }
        if (want == pollHoldTier) {
            pollFastCnt = 0
            return pollHoldTier
        }
        // v8.19g162：**稳定期内一律不换档**（用户口径：一个档起码稳 30 秒）
        if (now - tierSetTs < TIER_HOLD_MS) return pollHoldTier
        return if (want < pollHoldTier) {
            // 变快：即使已过稳定期，也要连续 3 轮确认（双重防抖）
            pollFastCnt++
            if (pollFastCnt >= 3) {
                pollHoldTier = want
                tierSetTs = now
                pollFastCnt = 0
                want
            } else pollHoldTier
        } else {
            // 变慢：稳定期已过 → 立即生效（真卡了要马上降频）
            pollHoldTier = want
            tierSetTs = now
            pollFastCnt = 0
            want
        }
    }


    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val t0 = SystemClock.elapsedRealtime()
            try {
                tick()
            } catch (e: Http4xx) {
                Logx.err(e.message ?: "请求异常")
            } catch (e: Exception) {
                Logx.err("本轮异常：${e.javaClass.simpleName} ${e.message}")
            }
            // v8.18g150：每 10 轮汇总一次分阶段耗时（数据说话，找下一个该砍的地方）
            statN++; statRound += SystemClock.elapsedRealtime() - t0
            statGrab += lastGrabMs; statVis += lastVisMs
            if (lastVisOcr) { statVisOcrN++; statVisOcrMs += lastVisMs }
            if (statN >= 10) {
                val ocrAvg = if (statVisOcrN > 0) statVisOcrMs / statVisOcrN else 0L
                Logx.i(
                    " 巡检统计（近${statN}轮均）：整轮 ${statRound / statN}ms = 抓帧 ${statGrab / statN} + " +
                        "视觉 ${statVis / statN}（含OCR ${ocrAvg}ms×$statVisOcrN）+ 其余 " +
                        "${(statRound - statGrab - statVis) / statN}ms｜下一轮间隔 ${nextDelayMs}ms｜最快允许档 ${fastestAllowedDelay()}"
                )
                statGrab = 0; statVis = 0; statVisOcrMs = 0; statVisOcrN = 0; statRound = 0; statN = 0
            }
            if (running) handler?.postDelayed(this, nextDelayMs)
        }
    }

    class Http4xx(msg: String) : RuntimeException(msg)

    // ---------------------------------------------------------------- 生命周期

    fun start(ctx: Context): Boolean {
        // 用户 12-07：启动后先静 10 秒，别一开就自己转圈
        exploreCooldownTs = SystemClock.elapsedRealtime() + 10_000L
        turnNextTs = SystemClock.elapsedRealtime() + 10_000L
        if (running) return true
        appCtx = ctx.applicationContext
        Logx.bindFile(ctx.applicationContext)   // v8.18：日志落盘（logcat 被冲也能回溯）
        // 后台预加载 YOLO 语义模型（不阻塞启动；加载失败自动退回启发式识别）
        Thread { YoloDetector.init(ctx.applicationContext) }.start()
        TemplateCoordinator.load(ctx) // 确保模板/校准数据可用（AI 回复也走校准流程）
        PersonaMemory.init(ctx)      // 人像记忆
        NameLearner.loadPersisted()  // 载入已学会的玩家名字（重启后直接认得）
        // v8.17p：清理误录的地图名人像（"禁阁/晨岛"等聊天高频词曾被当成玩家名）
        PersonaMemory.purgeNames(
            setOf("禁阁", "晨岛", "云野", "雨林", "暮土", "霞谷", "遇境", "云巢", "伊甸", "暴风眼",
                "禁阁塔内", "禁阁大厅", "暮土大厅", "暮土一图", "云野大厅", "霞谷大厅", "雨林神庙", "季节地图")
        )
        ScreenClassifier.init(ctx)   // 界面分类器（补 YOLO 闭集检测认不出菜单的盲区）
        MapClassifier.init(ctx)      // 地图分类器（13 地点，认"现在在哪个图"）
        // v8.19g296ch1：**本地分人判定层**（bge-small-zh + MLP，离线 0 费用）后台加载
        com.skyai.assistant.core.LocalJudge.initAsync(ctx.applicationContext)
        // v8.19g296cg145（用户 11-30）：**记忆读取**——复用上面这个同一个 BGE 做本地向量检索，
        //  后台等它就绪后预热锚点 + 给所有人的档案建索引（不阻塞引擎启动）。
        try { MemoryRetriever.warmupAsync() } catch (_: Throwable) {}
        // v8.18：PP-OCRv4 完整链路（det+rec）为唯一文字识别引擎，后台加载
        Thread {
            com.skyai.assistant.vision.RapidRec.init(ctx.applicationContext)
            com.skyai.assistant.vision.RapidFull.init(ctx.applicationContext)
        }.start()
        // v8.18g：后台预热乱读判定词典（23,630 条 2 字词，避免首次聊天评估时同步 IO 卡帧）
        Thread {
            ensureHanWords()
            NameLearner.purgeGarbled()   // v8.18g2：词典就绪后清洗历史污染的名字库（妈鸣/呜鸣）
            // v8.19g296cg106（用户 11-30「一大堆破烂读成一个人」）：启动清洗口语短句误录——
            //  实测「身体重要」「我想找姐姐」「你们搜就知道了」「宝宝你会遇到的啦」「真的假的」
            //  都被当名字登记进了名字库/人像记忆。用与入库同源的判据全库重跑一遍。
            purgeSentenceNames()
            // v8.19g272：启动时全库归并一次人像记忆变体 —— consolidate 只在 identify 新建时
            // 触发有漏洞：OCR 读法若与某变体条目精确命中会提前 return，存量可能长期不清理 ✗
            try { com.skyai.assistant.core.PersonaMemory.consolidate() } catch (_: Exception) {}
        }.start()
        // v8.19g166：**不再启动 VLM 领航** —— 它已是三重死路的纯遗留（用户 2026-09-22：「我们根本没领航吧」）：
        //   ① 唯一消费方在下面 `val nav = if (Config.navEnabled && AUTO_DRIVE_REMOVED) ...`，
        //      而 `AUTO_DRIVE_REMOVED` **恒 false**（跑图 v8.18g35 已整体移除）⇒ 产出也没人用
        //   ② 喂图那块也已删除（见下方「原 VLM 领航喂图块同删」）⇒ `nav_latest.jpg` 永不更新
        //      ⇒ step() 每次都 sleep(800) 后 return，**从未调用过智谱**（日志可证：` 领航` 0 次、
        //      `领航请求失败` 0 次、`领航缩图失败` 0 次）
        //   ③ 副作用：每 2.5s 空转一次；且 stop() 的 thread.interrupt() 打到 step() 里的
        //      Thread.sleep → 抛 InterruptedException（message 天生为 null）→ 打出 `领航异常：null` 假告警
        // ⇒ 启动它只有副作用没有收益。**保留 VlmNavigator.kt 本体**（将来若恢复跑图可直接接线）。
        // if (Config.navEnabled) VlmNavigator.start(ctx)

        if (!SkyAccessibilityService.isRunning) {
            Logx.err("无法启动：无障碍服务未开启")
            return false
        }
        if (!CaptureService.isReady) {
            Logx.err("无法启动：录屏权限未授权，请回到主界面点「授权录屏」")
            return false
        }
        // v8.18g24：视觉 Key 不检查不提示，静默放行——主循环语义识别是本地 YOLO+OCR，
        // 聊天走 DeepSeek；vKey 运行时只有 VLM 领航消费（navEnabled 且已自带空键优雅降级），
        // VisionClient 仅设置页测连通用。纯聊天用户没填视觉 Key 完全无感，连警告都不打。

        // v8.18g79：两家的 Key 都空才拦启动——填了任一家（哪怕供应商没手动切换）都能启动，
        // 运行时由 DeepSeekClient.effectiveProvider() 自动选择已填 Key 的那家
        if (Config.autoChat && Config.dsKey.isBlank() && Config.oKey.isBlank()) {
            Logx.err("无法启动：DeepSeek 与其它模型的 Key 都未填写（或关闭自动聊天）")
            return false
        }

        thread = HandlerThread("engine").also { it.start() }
        handler = Handler(thread!!.looper)
        running = true
        engineStartTs = System.currentTimeMillis()
        lastSendTs = 0L
        onStateChanged?.invoke(true)
        // v8.19g263：**启动不再转视角**（用户 2026-10-09 拍板）——
        // 原来启动后 1.2s 自动转一圈建立感知，用户认为没必要：点击启动后应**直接进入发开始语**。
        // 保留 lookAroundOnce() 函数本身（寻人/寻路仍会用到），仅去掉启动时的这次调用。
        // handler?.postDelayed({ lookAroundOnce() }, 1200)   // 旧行为，如需恢复取消本行注释
        Logx.ok("引擎已启动，巡检间隔 ${Config.intervalMs}ms，发言冷却 ${Config.cooldownMs}ms")
        // v8.18g18：预热 LLM 连接——DNS+TLS 首连在后台异步完成，
        // 第一句真实对话直接复用热连接，不再吃首连卡顿（19:20:28 首句 timeout 90s 实锤）
        Thread {
            try {
                val t0 = System.currentTimeMillis()
                DeepSeekClient.ping()
                Logx.i("LLM 连接预热完成（${System.currentTimeMillis() - t0}ms）")
            } catch (e: Exception) {
                Logx.i("LLM 连接预热未通过：${e.message}（不影响启动，首次回复时再连）")
            }
        }.start()
        handler?.post(loop)
        startTreePoll()   // v8.19g296ccv：树巡检独立线程（与上面的主循环互不阻塞）
        // 启动播报：第 4 秒自动发一句启动确认（覆盖主页与悬浮球两种启动入口）
        handler?.postDelayed({
            if (!running) return@postDelayed
            val engineCtx = appCtx ?: return@postDelayed
            // v8.18g20：按当前厂商计算启动播报文案（DeepSeek大王/智谱大王/千问大王/GPT大王/Kimi大王/硅基大王/鲸宝大王）
            val announce = startupAnnounceText()
            lastStartupAnnounce = announce
            lastStartupAnnounceTs = System.currentTimeMillis()   // v8.18g25：防读特征窗起点
            Logx.ok("启动播报（厂商适配）：$announce")
            if (TemplateCoordinator.sendChat(announce, engineCtx)) {
                // v8.19g185：**启动公告也进残影库** —— 实测它（"DeepSeek大王，已经成功启动啦！"）
                // 的屏幕残影被连拍读到 2 次、票数压过对方的真消息（回放 109 条里变差的 5 条之一）。
                recordSelfReply(TemplateCoordinator.lastActualSent.ifBlank { announce })
                markSelfSent(TemplateCoordinator.lastActualSent.ifBlank { announce })
                markReplied(announce)
                lastSendTs = System.currentTimeMillis()
                // v8.18c 修复：启动播报也要登记回显窗——否则播报被 OCR 读回时回显窗拿不到
                // 上次发的话，读回变体（"大士，已经成功启动"）全部穿透 → 自己回自己（实锤）
                lastReplyText = announce
                lastReplyTextTs = System.currentTimeMillis()
                IntentEngine.noteReplySent()   // 供陪聊空闲判定：这算一次真实发言
            } else {
                Logx.err("启动播报发送失败（聊天坐标未校准或无障碍服务未开启）")
            }
        }, STARTUP_ANNOUNCE_MS)
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        handler?.removeCallbacksAndMessages(null)
        stopTreePoll()   // v8.19g296ccv
        thread?.quitSafely()
        thread = null
        handler = null
        VlmNavigator.stop()
        onStateChanged?.invoke(false)
        Logx.i("引擎已停止")
    }

    /** 单次执行，用于调试：只识别 + 打印，不做任何点击 */
    fun testOnce() {
        Thread {
            try {
                val bmp = grabFrame()
                if (bmp == null) {
                    Logx.err("取帧失败：录屏未授权或画面无变化")
                    return@Thread
                }
                val t0 = System.currentTimeMillis()
                // 语义识别：YOLO 检测 + 全屏 OCR
                val local = VisionLocal.analyze(bmp, withOcr = true)
                if (local.bubble != null) Logx.i("本地气泡：(${local.bubble.x},${local.bubble.y})")
                if (local.input != null) Logx.i("本地输入：(${local.input.x},${local.input.y})")
                if (local.send != null) Logx.i("本地发送：(${local.send.x},${local.send.y})")
                local.texts.take(6).forEach { Logx.i("本地OCR：$it") }
                val scene = Scene(
                    scene = "语义识别", inGame = true, replySafe = false,
                    messages = local.lines.map { Msg("未知", it.text, yNorm = it.y) },
                    chatEntry = local.bubble, inputBox = local.input, sendButton = local.send,
                    targets = local.targets, raw = ""
                )
                // v8.19g225：视觉理解 —— 世界画面可见（无聊天面板遮挡）时抓 JPEG 快照，
                // 发给**生效模型**（多模态）生成画面摘要；内部自带 5s CD + 能力门，
                // 模型无视觉时自动降级（visionCapable=false → 开关置灰），主流程零阻塞
                if (local.bubble == null && local.input == null && local.send == null) {
                    try {
                        val w = 480
                        val scaled = Bitmap.createScaledBitmap(bmp, w, bmp.height * w / bmp.width, true)
                        val bos = java.io.ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 60, bos)
                        if (scaled !== bmp) scaled.recycle()
                        VisionClient.maybeSummarizeScene(bos.toByteArray())
                    } catch (_: Throwable) {}
                }
                bmp.recycle()
                lastInGame = scene.inGame
                Logx.ok("语义识别耗时 ${System.currentTimeMillis() - t0}ms → ${scene.summary()}")
                scene.messages.forEach { Logx.i("  听到：${it.from}: ${it.text}") }
                scene.targets.forEach { Logx.i("  目标：${it.name} (${it.p.x},${it.p.y}) conf=${it.conf}") }
                if (scene.messages.isEmpty() && scene.targets.isEmpty()) {
                    Logx.i("  原始输出：${scene.raw.take(200)}")
                }
            } catch (e: Exception) {
                Logx.err("测试识别失败：${e.message}")
            }
        }.start()
    }

    /** 保存带框识别效果图到应用日志目录（30 秒最多一张），并把路径写进日志。 */
    private fun saveSemanticShot(bmp: Bitmap, scene: Scene) {
        val now = System.currentTimeMillis()
        if (now - lastShotTs < 30000) return
        lastShotTs = now
        val ctx = appCtx ?: return
        try {
            val shot = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: return
            val c = Canvas(shot)
            val w = shot.width.toFloat()
            val h = shot.height.toFloat()
            val box = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = maxOf(8f, w / 120f)
                color = Color.rgb(0, 180, 255)
            }
            val label = Paint().apply {
                color = Color.YELLOW
                textSize = maxOf(28f, w / 30f)
                isAntiAlias = true
                style = Paint.Style.FILL
            }
            for (t in scene.targets) {
                val cx = t.p.x / 1000f * w
                val cy = t.p.y / 1000f * h
                if (t.w > 0 && t.h > 0) {
                    val bw = t.w / 1000f * w
                    val bh = t.h / 1000f * h
                    c.drawRect(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2, box)
                } else {
                    c.drawCircle(cx, cy, 18f, box)
                }
                c.drawText("${t.name} ${(t.conf * 100).toInt()}%", cx + 8f, cy - 12f, label)
            }
            // 行为模型预测点：红色靶心标记
            val pred = if (Config.behaviorTest) lastBehaviorPred else null
            if (pred != null) {
                val mark = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(8f, w / 80f)
                    color = Color.rgb(255, 60, 60)
                }
                val fill = Paint().apply {
                    style = Paint.Style.FILL
                    color = Color.argb(120, 255, 60, 60)
                }
                val cx = pred[0] * w
                val cy = pred[1] * h
                val r = maxOf(16f, w / 45f)
                c.drawCircle(cx, cy, r, fill)
                c.drawCircle(cx, cy, r, mark)
                c.drawLine(cx - r * 1.6f, cy, cx + r * 1.6f, cy, mark)
                c.drawLine(cx, cy - r * 1.6f, cx, cy + r * 1.6f, mark)
                c.drawText("行为预测", cx + r, cy - r, label)
            }
            val dir = File(ctx.filesDir, "logs")
            dir.mkdirs()
            val f = File(dir, "semantic_${System.currentTimeMillis()}.jpg")
            FileOutputStream(f).use { out -> shot.compress(Bitmap.CompressFormat.JPEG, 85, out) }
            shot.recycle()
            Logx.i(" 识别效果图：${f.absolutePath}")
            // v8.19：识别效果图超过 150 张时，一口气删到 50 张（约 23MB）。
            // 天然节流：删完后要再攒 100 张（≈50 分钟）才再次触发，无需计数器；
            // 平时只做一次 listFiles 判断（<5ms / 30s），开销可忽略。
            runCatching {
                val all = dir.listFiles { file -> file.name.startsWith("semantic_") }
                    ?.sortedBy { it.name } ?: emptyList()
                if (all.size > 150) {
                    val keep = 50
                    for (old in all.take(all.size - keep)) old.delete()
                    Logx.i("识别效果图清理：${all.size} → 保留 $keep 张（删 ${all.size - keep}）")
                }
            }
        } catch (e: Exception) {
            Logx.err("保存识别效果图失败：${e.message}")
        }
    }

    // ---------------------------------------------------------------- 单轮逻辑

    /**
     * v8.19g252：画面摘要统一入口 —— 世界画面可见（无聊天面板/输入框/发送键遮挡）时，
     * 抓 JPEG 快照交给 VisionClient（内部自带 5s CD + 能力门，失败不影响主流程）。
     * 主路径与跟随快速通道都调用（g249 只挂主路径 → 跟随模式下完全没有画面摘要）。
     */
    @Volatile private var lastDigestCallLogAt = 0L

    private fun maybeSceneDigest(bmp: android.graphics.Bitmap, local: com.skyai.assistant.vision.VisionLocal.LocalFrame) {
        if (local.bubble != null || local.input != null || local.send != null) return
        val now = System.currentTimeMillis()
        val loud = now - lastDigestCallLogAt > 30_000
        try {
            // v8.19g296cg25（用户 01:34 定案 C 方案）：**上整帧 + 下人物裁剪**拼成一张。
            // 【为什么】实测 A/B（5 个手标样本）：
            //   现行（整帧 + 多字段提示词）斗篷颜色只对 1/5 —— 错误模式全是
            //   **把头发/帽子/面具光效当成斗篷**（"左侧白斗篷"其实是黑斗篷白头发）。
            //   改成"每个角色单独裁出来问"后 4/5；拼成一张问 5 个也是 3.5/5，且仍是 1 次请求。
            // 【成本】实测合成图 480x444 → prompt 483 tokens（整帧单图是 473），基本不涨。
            val players = local.targets
                .filter { (it.name == "player_lit" || it.name == "player_dark") && it.w > 0 && it.h > 0 }
                // 按"框面积"排：屏幕上越大 = 越近，优先给它特写（按 conf 排会让远处小人挤掉近处主角）
                .sortedByDescending { it.w.toLong() * it.h }
                .take(4)
            val jpeg = buildDigestComposite(bmp, players)
            val hint = buildString {
                if (players.isEmpty()) {
                    // 没有人物时下半部分不存在 —— 不说明的话模型会硬编出"#1 黑斗篷"
                    append("【注意】画面里没检测到其他玩家，**下半部分不存在**：只按上半部分描述场景与地标，players 输出空数组。")
                } else {
                    // 谁是"自己"：按旧规则（最靠近画面中心偏下）先算出来，直接告诉模型编号，
                    // 不让它猜 —— 旧实现只给坐标，模型经常写"看不到"。
                    // ⚠ v8.19g296cg25 顺手修正：p.x/p.y 是 0..1000 归一化，旧代码却除以像素宽高
                    //   （1080/2340），比例被拉歪 → "谁最靠近中心"的判断本身就是错的。这里除以 1000。
                    var bestIdx = 1
                    var bestD = Float.MAX_VALUE
                    players.forEachIndexed { i, t ->
                        val dx = t.p.x / 1000f - 0.5f
                        val dy = t.p.y / 1000f - 0.58f
                        val d = dx * dx + dy * dy
                        if (d < bestD) { bestD = d; bestIdx = i + 1 }
                    }
                    append("【已判定】下半部分 #$bestIdx 最靠近画面中心偏下、背对镜头 = 你自己（第三人称）。")
                    append("其余编号是别的玩家。")
                }
            }
            if (loud) {
                lastDigestCallLogAt = now
                Logx.i("画面摘要调用点：进图（面板关）｜人物裁剪 ${players.size} 个")
            }
            Thread {
                try {
                    VisionClient.maybeSummarizeScene(jpeg, hint)
                } catch (e: Throwable) {
                    Logx.i("画面摘要后台异常：${e.message?.take(70)}")
                }
            }.start()
        } catch (e: Throwable) {
            if (loud) {
                lastDigestCallLogAt = now
                Logx.i("画面摘要调用点异常：${e.message?.take(70)}")
            }
        }
    }

    /**
     * v8.19g296cg25：生成"整帧 + 人物裁剪"合成图（JPEG 字节）。
     *
     * 布局：上半 = 整帧缩到 480 宽（判场景/地标）；下半 = 人物瓦片，从左到右 #1 #2 …
     *
     * ⚠ 第一版按"高度 180 等比缩放"排，实测竖屏下人物框是 102x678（又高又窄），
     *   每块只有 27px 宽，480 的条里 400 多像素全空着 —— 等于没放大。
     *   第二版想"居中裁剪不掉比例"，结果裁掉的是身体只剩头（人物 0.15 宽高比 vs 瓦片 0.73）。
     *   **终版**：每个裁剪只取「头 + 斗篷」这一段（上 78%，腿不要），然后**铺满瓦片**
     *   （允许横向拉伸 —— 这是判颜色的任务，形变不影响判色，实测模型照样答对
     *   "黑斗篷白头发" / "蓝斗篷橙帽子"）。480 宽 ÷ 人数 = 瓦片宽，高 = 宽×2 封顶 320。
     */
    private fun buildDigestComposite(
        bmp: android.graphics.Bitmap,
        players: List<com.skyai.assistant.vision.Target>
    ): ByteArray {
        val W = 480
        val topH = (bmp.height.toFloat() * W / bmp.width).toInt().coerceAtLeast(1)
        val gap = 6
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()

        // 裁剪区：左右各留 25% 余量，纵向从框顶上方 15% 起，只取到框内 78% 处（头 + 斗篷，砍掉腿）
        val srcs = ArrayList<android.graphics.Rect>(players.size)
        players.forEach { t ->
            val cx = t.p.x / 1000f * bw
            val cy = t.p.y / 1000f * bh
            val hw = (t.w / 1000f * bw) / 2f
            val hh = (t.h / 1000f * bh) / 2f
            val x1 = (cx - hw - hw * 0.25f).coerceAtLeast(0f).toInt()
            val x2 = (cx + hw + hw * 0.25f).coerceAtMost(bw).toInt()
            val y1 = (cy - hh - hh * 0.15f).coerceAtLeast(0f).toInt()
            val yBottom = (cy + hh).coerceAtMost(bh)
            val y2 = (y1 + (yBottom - y1) * 0.78f).toInt().coerceAtMost(bmp.height - 1)
            if (x2 - x1 >= 8 && y2 - y1 >= 8) srcs.add(android.graphics.Rect(x1, y1, x2, y2))
        }

        val n = srcs.size
        // 瓦片宽 = 480/人数，但**封顶 240**：1 个人时若铺满 474 宽，横向要拉 4.6 倍，
        // 人会被拉成"胖方"，颜色还在但模型认轮廓会吃力。封顶后整排居中。
        val tileW = if (n > 0) Math.min(W / n - gap, 240) else 0
        val tileH = if (n > 0) Math.min(320, tileW * 2) else 0
        val canvH = topH + if (n == 0) 0 else tileH + 10
        val canv = android.graphics.Bitmap.createBitmap(W, canvH, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(canv)
        c.drawColor(android.graphics.Color.BLACK)
        val top = android.graphics.Bitmap.createScaledBitmap(bmp, W, topH, true)
        c.drawBitmap(top, 0f, 0f, null)
        if (top !== bmp) top.recycle()

        if (n > 0) {
            val paint = android.graphics.Paint().apply {
                isFilterBitmap = true
                isAntiAlias = true
            }
            val txt = android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(0, 235, 255)
                textSize = 22f
                isAntiAlias = true
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            var x = ((W - (n * tileW + (n - 1) * gap)) / 2).coerceAtLeast(0)
            val y0 = topH + 8
            srcs.forEachIndexed { i, r ->
                val dst = android.graphics.Rect(x, y0, x + tileW, y0 + tileH)
                c.drawBitmap(bmp, r, dst, paint)
                c.drawText("#${i + 1}", x + 5f, y0 + 24f, txt)
                x += tileW + gap
            }
        }

        val bos = java.io.ByteArrayOutputStream()
        canv.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, bos)
        canv.recycle()
        return bos.toByteArray()
    }

    private fun tick() {
        phaseStart()   // v8.19g296ccu：分段计时起点
        // v8.19g296cdt：生理状态推进（精力按在线时长掉、无聊随时间涨、超 20 分钟没消息回精力）
        try { com.skyai.assistant.core.Vital.tick() } catch (_: Throwable) {}
        // ⓪ v8.18g150：先按当前状态算好下一轮的巡检延迟（4 档快进慢出 + 设备门限）
        nextDelayMs = pollDelay()
        // ⓪.1 v8.18g155 发送流程抑制窗：键盘/输入法弹出期间整轮跳过（不抓帧、不识别、不回复）
        //      实测危害：键盘弹出那 1~2 秒会读出「Ai拆X」「大送」（输入法/发送键的 UI 文字），
        //      传话层拦得住的判垃圾、拦不住的进待回队列挂几十轮。发送期间本来也不该干别的。
        val nowSup = SystemClock.elapsedRealtime()
        if (nowSup < recogSuppressUntil) {
            if (nowSup - lastSuppressLogTs > 3000) {
                lastSuppressLogTs = nowSup
            }
            return
        }
        // ① 取帧
        if (!CaptureService.isReady) {
            if (!capDownNotified) {
                capDownNotified = true
                Logx.err("录屏会话不在运行，AI 无法识别画面——请回主界面点「授权录屏」重新授权（勿划掉采集通知）")
            }
            return
        }
        capDownNotified = false
        val tGrab0 = SystemClock.elapsedRealtime()
        val bmp = grabFrame() ?: run {
            lastFrameBmp = null
            // v8.19g296cch：**取帧连续失败 ≠ 正常空转**——isReady 标志活着但 MediaProjection
            //  可能已被系统静默回收（切换应用/省电），一帧都抓不到 → 每轮"无新画面"静默空转
            //  （11:46 实弹：用户看到引擎在跑但什么都没发生，完全不知道哪坏了）。
            //  连续 5 次 null → 明确报错提示重新授权，别让人猜。
            grabNullStreak++
            if (grabNullStreak == 5) {
                Logx.err("连续 5 轮抓不到画面（录屏可能已被系统回收）——请回主界面点「授权录屏」重新授权")
            }
            if (grabNullStreak == 30 || grabNullStreak % 120 == 0) {
                Logx.err("抓帧持续失败（第 $grabNullStreak 轮）——录屏已失效，引擎空转中，请重新授权录屏")
            }
            return
        }
        grabNullStreak = 0
        lastFrameBmp = bmp
        lastGrabMs = SystemClock.elapsedRealtime() - tGrab0
        // 帧间运动检测：挂机环视 / 被带跑图 用（便宜：缩到 32x18 比像素）
        sceneMoving = isSceneMoving(bmp)
        markPhase("抓帧")

        // v1.36（用户 12-07）：**旧「跟随快速通道」整块删除**。
        // 它只为旧 followMove 服务（跟随窗口 → 跳过 OCR/LLM → 调 followMove）。
        // 现在跟人也走 walkToTarget，这条捷径没有存在意义。
        // ①.5 语义识别：每轮 YOLO 检测（快），OCR 节流执行（慢）
        //    OCR 节流修复：聊天气泡只存在 2~4 秒，固定 4s 节流会错过一半气泡（"收到消息却不回"）。
        //    上轮只要有聊天信号（气泡/输入框/文本）→ 本轮强制 OCR；否则 2.5s 一次。
        val nowMs = System.currentTimeMillis()
        // v8.19g296e：**面板空闲自动关改 7 秒对齐**（用户 03:58：残留试读窗口 = 7 秒；
        //   超过 7 秒面板树失效，下一轮重新点击弹面板）——空闲自动关同步为 7 秒。
        // v8.19g296cg54：**回滚返回键**（用户 11-21 11:07「发完消息多一层是否退出游戏」）——
        //  面板被游戏自己收起时按 Back 会弹「是否退出游戏」，且 pressBack 成功只代表按键发出去了。
        //  恢复 v495 行为：7 秒后点固定靠边位关面板，不按任何返回键。
        if (Config.copyExperiment && lastPanelUseTs > 0 && nowMs - lastPanelUseTs > 7000) {
            // v8.19g296v：空闲自动关同样用固定靠边位 P(930,450) + 避人（上轮 targets）
            var c = P(930, 450)
            var g2 = 0
            while (g2 < 3 && lastTargets.any {
                    (it.name == "player_lit" || it.name == "player_dark") && it.conf >= 0.35 &&
                        kotlin.math.abs(it.p.x - c.x) <= 110 && kotlin.math.abs(it.p.y - c.y) <= 130
                }) {
                c = P(c.x, (c.y - 100).coerceAtLeast(120)); g2++
            }
            ActionExecutor.tap(c, "面板空闲 7s 自动关")
            lastPanelUseTs = 0
        }
        // v8.19g296cci：**视觉异步化**——视觉（YOLO+OCR）在这台机器一轮 4-5 秒，同步跑会把
        //  整个消息链路拖死（12:03 实弹：单轮 19 秒）。正确架构：视觉在后台线程自己慢慢跑，
        //  **主循环永远不等它**——每秒照常读树、判定候选、回复、发送；视觉跑完自动更新结果槽。
        //  消息发现主源是节点树（每秒巡检 30ms），视觉只是触发/位置信号，晚几秒无碍。
        val local: VisionLocal.LocalFrame = lastLocalCache ?: VisionLocal.LocalFrame()
        if (visionBusy.compareAndSet(false, true)) {
            // 上一次视觉已跑完 → 用本帧发起新一轮后台分析（跑完写回结果槽）
            val bmpForVision = bmp
            val withOcrNow = (nowMs - lastOcrTs >= 2500) || lastFrameHadChat
            if (withOcrNow) lastOcrTs = nowMs
            Thread {
                try {
                    val t0 = SystemClock.elapsedRealtime()
                    val l = try {
                        VisionLocal.analyze(bmpForVision, withOcrNow)
                    } catch (e: Throwable) {
                        Logx.err("本地感知失败：${e.message}")
                        VisionLocal.LocalFrame()
                    }
                    lastVisMs = SystemClock.elapsedRealtime() - t0
                    lastVisOcr = withOcrNow
                    if (withOcrNow) {
                        synchronized(inferSamples) {
                            inferSamples.add(lastGrabMs + lastVisMs)
                            if (inferSamples.size > 12) inferSamples.removeFirst()
                        }
                    }
                    if (l.targets.any {
                            it.name == "player_lit" || it.name == "player_dark" ||
                                it.name == "chat_text" || it.name == "bubble"
                        }) {
                        lastSeenActTs = System.currentTimeMillis()
                    }
                    lastFrameHadChat = l.texts.isNotEmpty() || l.targets.any {
                        it.name == "bubble" || it.name == "chat_text" || it.name == "input" || it.name == "send"
                    }
                    lastLocalCache = l
                } catch (_: Throwable) {
                } finally {
                    // v8.19g296cci：跑完等 3 秒再跑下一轮（用户 12:09 指定，不全速连转）
                    try { Thread.sleep(3000) } catch (_: InterruptedException) {}
                    visionBusy.set(false)
                }
            }.start()
        }
        // v8.19g296cg29：**画面人数 → CrowdState**（判定层只用它回答"是否超过 2 人"）
        //  YOLO 帧间会跳，CrowdState 内部按坐标去重 + 2 分钟滞回，抖动不会传到判定层。
        try {
            com.skyai.assistant.core.CrowdState.noteTargets(local.targets)
        } catch (_: Throwable) {}
        if (local.targets.any {
                it.name == "player_lit" || it.name == "player_dark" ||
                    it.name == "chat_text" || it.name == "bubble"
            }) {
            lastSeenActTs = System.currentTimeMillis()
        }
        lastFrameHadChat = local.texts.isNotEmpty() || local.targets.any {
            it.name == "bubble" || it.name == "chat_text" || it.name == "input" || it.name == "send"
        }

        markPhase("视觉")
        // v8.19g249/g252：视觉理解 —— 主巡检循环抓 JPEG 快照生成画面摘要（统一入口）
        maybeSceneDigest(bmp, local)

        // 人名学习
        // v8.19g296cg72（用户 13:20「我们现在有准确的名字获取途径，就节点树，统一改成这个，
        //   还有之前那个 xxx 上线了的也保留」）：**停掉画面文本学习**。
        //  observe 的来源是 local.texts（YOLO/OCR/悬浮昵称），不是节点树 ——
        //  频率高的词会被收编成"名字"，之后玩家说这个词就永不回复（比漏学严重得多）。
        //  名字现在只有两个来源：
        //    ① 节点树解析（后缀「内容 - 名字」/ 名字行，经 cleanNameForMemory 清洗）
        //    ② 系统消息「XX 上线了」（下面 6128 行那条）
        // NameLearner.observe(local.texts, local.lines.map { it.text to it.y }, System.currentTimeMillis())  ← 已停用
        // 名字 AI 验证（60s 一次，后台）：频率够但未收编的候选交给当前供应商判断是不是昵称
        // v8.18g79：只要任一家填了 Key 就跑（实际用哪家由 effectiveProvider 决定）
        // v8.19g198：**停用「AI 猜名字」**（用户 2026-09-25 定夺）——
        // 用户原话：「自动学的名字收编错词不靠谱吧，你可能识别出上千种错词组合」。
        // 致命处：AI 猜错 ⇒ 该词被永久当"人名"忽略 ⇒ **对方真说这个词就不回话**（比漏学严重得多）；
        // 而错词组合无穷，靠黑名单/长度/纯汉字这些补丁永远追不上。
        // ⇒ 只保留**有客观证据**的路径：
        //    ① 手动登记（人像页）② 「我叫X / 我是X」自报家门 ③ 夹花检测（isLikelyGarbledChinese）
        //    ④ 「X：」前缀在聊天里反复出现（名字的天然证据）
        //   `hasLlmKey`/节流位保留，日后要恢复只需把下面的 false 去掉。
        val hasLlmKey = Config.dsKey.isNotBlank() || Config.oKey.isNotBlank()
        if (false && System.currentTimeMillis() - lastNameAiTs > 60_000 && hasLlmKey) {
            lastNameAiTs = System.currentTimeMillis()
            Thread {
                try {
                    val cands = NameLearner.aiCandidates()
                    if (cands.isNotEmpty()) {
                        NameLearner.adoptVerified(DeepSeekClient.verifyNames(cands))
                    }
                } catch (_: Throwable) {}
            }.start()
        }

        // 误弹"确认退出吗"确认框 → 点"返回/取消"关闭，别一直卡在退出界面
        // （用户反馈：误点到退出确认框后不会自己取消，直接卡死）
        if (local.texts.any { it.contains("确认退出") || (it.contains("退出") && it.contains("确定")) }) {
            if (System.currentTimeMillis() - lastExitCancelTs > 3000) {
                ActionExecutor.tap(P(680, 550), "取消退出确认框")
                lastExitCancelTs = System.currentTimeMillis()
            }
        }

        // ② 语义识别：只用本地 YOLO 模型，无云端、无启发式兜底
        // "..." 或 "。。。" = 对方正在打字的提示，不是消息，直接过滤掉（v8.17）
        // 乱码/输入法残渣（如 |。((。(。(-(,C6(,）也不是消息，过滤掉（v8.17c）
        // v8.18c 常驻文字过滤：同位置文字连续出现 >8s = 游戏引导/UI（"迷路时，长按角色呼唤…"实锤），
        // 聊天气泡只存在 2~4s。面板在屏时整轮已拦截，轮不到此判据，无连坐。
        val nowTick = System.currentTimeMillis()
        val seenBuckets = HashSet<String>()
        val guideWords = listOf("长按角色", "引导你前往", "迷路时，长按", "神殿将引导")
        val chatTexts = local.lines.filter { line ->
            val tt = line.text.trim()
            val base = tt.isNotEmpty() &&
                !(tt.length <= 6 && tt.all { it == '.' || it == '。' }) &&
                !isGarbled(tt) && !isChatResidue(tt)
            if (!base) return@filter false
            if (guideWords.any { tt.contains(it) }) return@filter false
            // v8.19g182：光遇系统通知不是聊天消息 —— 「小g上线了！」这类提示曾和真实提问
            // 同屏共存，且**先于**真问题被检出成为 fresh ⇒ 气泡连拍锁框锁的是它的框 ⇒
            // 择众选出系统提示 → 传话层判垃圾 → **真问题整个被丢**（实测 11:48:57：
            // 「小g上线了！ / 你的名字是什么呀？」同屏，择众选了前者，用户的问题没有进入回复链）。
            if (tt.contains("上线了") || tt.contains("下线了")) return@filter false
            val bucket = "y${line.y / 40}"
            seenBuckets.add(bucket)
            val first = staticTextSeen.getOrPut(bucket) { nowTick }
            nowTick - first <= 8000
        }.map { it.text }
        staticTextSeen.keys.retainAll(seenBuckets)
        // v8.17q：误入聊天面板自动退出（左侧一整列聊天记录 + 没在输入 = 手滑点进去了）
        // v8.19g296e：实验模式禁用——面板是"自适应续命"有意保持打开的，不能被它关掉
        if (!Config.copyExperiment) tryDismissStrayChatPanel(local.targets, chatTexts)

        // v8.19g214：本轮读到的行快照（text, y, x）—— 供"名字关联"用
        //（聊天面板里说话人名字在消息正上方：消息 from=未知时，向上找最近的已知名字行回填）
        lastReadRows = local.lines.map { Triple(it.text.trim(), it.y, it.x) }
        // v8.19g296ceh：**树行原文诊断**（用户 2026-11-12 23:52「树难道看不到人名」）——
        //  行内容变化时打一次全部行（文本@y），一眼看出名字行在不在、格式是
        //  「名字单独一行」还是「在场玩家说：内容」。
        try {
            // v8.19g296cei：诊断升级——把 contentDescription 也打出来（名字很可能在 desc 里），
            //  每条带来源标记 T=text / D=contentDescription + 控件类名
            val rows = try {
                com.skyai.assistant.acc.SkyAccessibilityService.instance?.readPanelRows() ?: emptyList()
            } catch (_: Throwable) { emptyList() }
            lastPanelRows = rows
            // "像消息"= 4~40 字、含中文、不是纯名字（名字通常 2~9 字且被 NameLearner 收录）
            if (rows.any { r ->
                    val t0 = r.text.trim()
                    t0.length in 4..40 && t0.any { it.code in 0x4E00..0x9FFF } &&
                        !NameLearner.names.contains(t0)
                }) lastTreeMsgTs = System.currentTimeMillis()
            // 树行形如「内容 - 名字」/「内容：名字」→ 记下说话人
            rows.forEach { r ->
                val t0 = r.text.trim()
                val nm = when {
                    t0.contains(" - ") -> t0.substringAfterLast(" - ").trim()
                    t0.contains("：") && t0.indexOf("：") < t0.length - 2 -> t0.substringAfterLast("：").trim()
                    else -> ""
                }
                if (nm.length in 2..12 && nm.all { c -> c.code in 0x4E00..0x9FFF || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' } &&
                    nm != selfName && !NameLearner.names.contains(nm)
                ) {
                    partnerName = nm
                    partnerTs = System.currentTimeMillis()
                }
            }
            val diag = rows.map { Triple(it.text, it.y, it.src) }
            lastTreeRows = diag.map { it.first.trim() to it.second }
            val sig = diag.take(12).joinToString("|") { it.first }
            if (sig != lastRowsSig) {
                lastRowsSig = sig
                Logx.i("树行(${diag.size})：" + diag.take(12).joinToString(" ／ ") {
                    "${it.first.take(14)}@${it.second}"
                })
                // v8.19g296cel：全节点 dump（30 秒最多一次）——定位名字在哪一层
                val nowD = System.currentTimeMillis()
                // v8.19g296cen：**dump 只打一次**（名字已经找到：DeepSeek@205 同列即名字行），
                //  之后不再刷全节点；名字读取本来就跟着每轮读树走（同频率）。
                if (lastNodeDumpTs == 0L && nowD - lastNodeDumpTs > 0) {
                    lastNodeDumpTs = nowD
                    try {
                        val dump = com.skyai.assistant.acc.SkyAccessibilityService.instance?.dumpAllNodes()
                            ?: emptyList()
                        if (dump.isNotEmpty()) {
                            Logx.i("全节点 dump（${dump.size}）：")
                            dump.forEach { Logx.i("  · $it") }
                        }
                    } catch (_: Throwable) {}
                }
                // v8.19g296cg156（用户 12-01「要 100%，不是靠规则接近」）：**树结构采样**
                //  每 45 秒一次，打 DFS 序号 + **父节点序号** + 层级 —— 用来确定
                //  「气泡」和「名字标签」是否同一个父容器的兄弟节点。
                //  是 → 配对能做成查表（100%，玩家跑动不影响）；不是 → 才能确认"某些帧拿不到说话人"。
                if (nowD - lastTreeStructTs > 45_000) {
                    lastTreeStructTs = nowD
                    try {
                        val st = com.skyai.assistant.acc.SkyAccessibilityService.instance?.panelTreeDiag() ?: ""
                        if (st.isNotBlank()) Logx.i("树结构采样（p=父节点#，d=层级）：\n$st")
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}

        // v1.38（用户 12-06）：**旧「响应跟我来」跟随算法整段删除**。
        // 原逻辑靠关键词命中就锁人、25 秒无限续期、还会被 OCR 抖动重复触发。
        // 现在改由「智能操控」（net/SmartControl.kt）用当前所选 AI 做选择题，
        // 选择"跟过去"才由它设置目标与截止时间；这里不再有任何关键词规则。
        // 消息归属：已知人名的"下方"紧挨着的文本 = 那个人说的
        // （光遇昵称浮在头顶，说话气泡在名字下方）
        // v8.17g：距离 150→250 放宽，并取"最近的上方名字"（原来 firstOrNull 会抓到老远的名字块）。
        // 归属成功 = 有真实昵称 → PersonaMemory.identify 才能建人，人像记忆才有内容。
        val nameBlocks = local.lines.filter { NameLearner.isName(it.text) }
        val msgs = local.lines
            .filter { line ->
                val tt = line.text.trim()
                tt in chatTexts && !NameLearner.isName(tt)
            }
            .map { line ->
                val owner = nameBlocks
                    .filter { nb -> nb.text != line.text && nb.y < line.y && (line.y - nb.y) < 250 }
                    .minByOrNull { line.y - it.y }
                    ?.text
                Msg(owner ?: "未知", line.text)
            }
        // 有新对话就投喂给「智能操控」问一次（异步；节流 + 熔断在 SmartControl 里）
        if (msgs.isNotEmpty()) {
            val pairs = msgs.map { it.from to it.text }
            // 2026-12-15：思考操控（AgentLoop）读聊天靠 lastChatText()，而它只在 SmartControl.ask() 里写；
            //   loop 开着 ask 不执行 → 文本一直是空 → 模型永远"没人叫我"。所以这里只存一下（noteChat 不发请求）。
            SmartControl.noteChat(pairs)
            if (!Config.agentLoopEnabled && SmartControl.shouldAsk(pairs)) {
                val nNear = local.targets.count { it.name == "player_lit" || it.name == "player_dark" }
                val hasBubble = local.targets.any { it.name == "bubble" || it.name == "chat_text" }
                val state = (if (nNear > 0) "检测到 $nNear 个玩家"
                             else if (hasBubble) "玩家没检出但画面有气泡（说明有人在说话，可能太远）"
                             else "没检出玩家") + "；" +
                        if (taskName == "walk") "你正在走过去" else "你站着没动"
                val recent = if (taskName.isEmpty()) "" else "正在做：$taskName"
                Thread {
                    SmartControl.ask(pairs, state, recent)
                }.start()
            }
        }

        // v8.17s：消息新鲜度——只把"本帧首次出现"的文本当作"刚说出口的话"
        // （聊天面板里整列历史记录每帧都被 OCR 读到，以前会挑一条旧话来回答 → 牛头不对马嘴）
        // v8.18d：多帧择优（同位置多次读取取最优）→ 基础过滤 → 帧间差分
        // v8.18d 回滚：默认关闭——多帧择优未在 OcrBench 验证（用户流程：先测后上），验证达标后开启
        val bestLines = (if (Config.multiFrameEnabled) pickBestLines(local.lines) else local.lines).filter { line ->
            val tt = line.text.trim()
            tt.length >= 2 && !isGarbled(tt) && !isChatResidue(tt) &&
                !guideWords.any { tt.contains(it) } && !NameLearner.isName(tt)
        }
        val freshTexts = noteFreshMessages(bestLines, bestLines.map { it.text.trim() }.toSet())
        // v8.19g207：**刷新"自己的气泡"文本集**（用户 2026-09-26 定夺，治"自己回自己"）。
        // 用本轮同一张 bmp + OCR 行位置做底色采样，三重判据全过才判定；
        // 判不出（弃权）就是空集 ⇒ 过滤链自动落回文本比对，行为与改动前完全一致。
        bubbleSelfTexts = try { markSelfBubbleLines(bmp, bestLines) } catch (_: Throwable) { emptySet() }
        // v8.17s：记录"画面里有聊天 UI"的时间，用于挂机环视避让（有人在聊天就别转视角）
        if (local.targets.any { it.name == "chat_text" || it.name == "bubble" || it.name == "input" }) {
            lastChatUiTs = System.currentTimeMillis()
        }
        // v8.19g276：**"真聊天面板"时间戳** —— 只认 bubble / input（聊天面板独有；
        // 光遇活动页/大厅只有一堆 chat_text，没有气泡也没有输入框）
        // 用途：给"点空白关闭跑偏的聊天面板"设硬门槛，防在大厅上乱点（用户 2026-10-22 报"乱点"）
        if (local.targets.any { it.name == "bubble" || it.name == "input" }) {
            lastRealChatUiTs = System.currentTimeMillis()
        }
        // 地图分类（~3s 节流，受技能页「地图判断」开关控制）：认"现在在哪个图"，喂给 DeepSeek
        if (Config.mapEnabled && System.currentTimeMillis() - lastMapClsTs > 3000) {
            lastMapClsTs = System.currentTimeMillis()
            try {
                val m = MapClassifier.classify(bmp)
                if (m != null) {
                    mapClsHistory.addLast(m)
                    while (mapClsHistory.size > 3) mapClsHistory.removeFirst()
                    // v8.18 修复：防抖真正实装——最近 3 次分类一致才承认换图
                    //（暮土大厅场景分类器疯狂跳动：霞谷↔雨林神庙↔暮土一图，旧代码只维护 history 没使用，
                    //  导致 DeepSeek prompt 注入了错误地图 → 回复"还在霞谷呢"实锤）
                    val stable = mapClsHistory.size == 3 && mapClsHistory.all { it == mapClsHistory.first() }
                    if (stable && m != lastMapName) {
                        lastMapName = m
                        Logx.i(" 地图分类（稳定）：$m")
                    } else if (!stable) {
                        Logx.ai(" 地图分类抖动：$m（等待稳定）")
                    }
                    // v8.17s2：换地图不再清空新鲜度表——2 个人一起去新地图是延续对话，
                    // 且转录抖动合并(≥0.7 相似)已防"同句话反复新消息"，60s TTL 足够清旧话
                    // 15s 心跳：让用户随时看得到地图判断在跑 + 当前结果（v8.17k）
                    if (System.currentTimeMillis() - lastMapHeartbeatTs > 15_000) {
                        lastMapHeartbeatTs = System.currentTimeMillis()
                        Logx.i(" 心跳：仍在 $m")
                    }
                }
            } catch (_: Throwable) {}
        }
        // 地图/位置提示：优先用真实地图分类，没有才用 YOLO 大门反推（v8.17d 修"不知道"）
        val scene = Scene(
            scene = buildMapHint(local.targets), inGame = true,
            // v8.17s：只有"刚冒出来的新消息"才算可回复（不再是有文本就 replySafe）
            replySafe = freshTexts.isNotEmpty(),
            messages = msgs,
            chatEntry = local.bubble, inputBox = local.input, sendButton = local.send,
            targets = local.targets, raw = ""
        )
        lastFreshTexts = freshTexts
        // v8.19g133：收到新消息 → 刷新"安静计时"起点（有人说话时绝不允许搭话，这是铁律）
        if (freshTexts.isNotEmpty()) lastMsgRecvTs = System.currentTimeMillis()
        // v8.19g296cf8：**OCR→队列 入队链整段删除**（用户 2026-11-13 01:47 死命令：
        //  「把『是没自呢』那条 OCR 残留入队路径彻底删掉」）。
        //  原来 freshTexts（OCR 帧差分）过滤后直接 pendingQueue[k] = t0 —— 428 只删了
        //  判定链的 OCR 分支，这条入队链还在偷偷把 OCR 乱读（是没自呢/可到遇境）送进
        //  队列 → 队列兜底把它当候选 → 闯进「确认可回复消息」。
        //  现在队列只剩两个干净来源：发送中树新行保活（offerQuickReply）+ 气泡占位串。
        //  freshTexts 保留三处只读用途：replySafe 门 / lastFreshTexts / lastMsgRecvTs。
        val queueMs = System.currentTimeMillis()
        if (false) for (raw0 in freshTexts) {
            val t0 = fixSkyTerms(raw0)   // v8.18g6 光遇词矫正（暴十→暮土等，读入方向）
            val k = norm(t0)
            // v8.18c 修复：isLikelyUiText 要求 from=="未知"——入队时必须用 "未知"（用 "" 会导致
            // UI 词/弹窗文字漏进队列堆积，把鲸宝锁死在陪聊意图 + 逐个回复幻觉词）
            val isUi = isLikelyUiText(com.skyai.assistant.vision.Msg(from = "未知", text = t0))
            // v8.18c：入队前置回显过滤——自己刚发的话被 OCR 读回（含子串/短碎片）不进队列不进对话流
            val isEcho = (queueMs - lastReplyTextTs < 20_000 && lastReplyText.length >= 3 &&
                lastReplyText.windowed(3).any { t0.contains(it) }) ||
                // v8.18g6 读回残影迟到窗：≤6 字候选逐字包含于自己 45s 内的回复 → 读回不进队
                //（0907 实锤"风眼吧？"在自己回复发出 30s 后才被读到，20s 窗漏进待回队列污染上下文）
                // v8.19g211：门槛 4..6 → 3..6 —— 实弹"你说呗"（3字，自己回复的碎片）45s 内读回
                // 被当新消息（真机 19:11:25）。风险可控：真玩家 45s 内逐字复读我回复里的 3 字串极少见
                (queueMs - lastReplyTextTs < 45_000 && t0.length in 3..6 && lastReplyText.contains(t0)) ||
                // v8.18g55 长片段残影：与最近回复有 ≥10 字连续相同片段、且 t0 ≤20 字
                // = 自己话的屏幕截取残影（0326 实弹："礼的"嘛，在这之前你说的是"没"——14 字残影
                // 进 history 被当成对方说的话，模型拿自己说过的话当对方说的，对话彻底绕晕）
                // 60s 窗（残影迟到常见）；真实引用对方的话会带新增内容、连续片段短，不会误伤
                (queueMs - lastReplyTextTs < 60_000 && t0.length in 10..20 &&
                    longestCommonSubstring(t0, lastReplyText) >= 10)
            val blockedStatic = isEcho || isReplied(t0) || isSelfSent(t0) || isGarbled(t0) ||
                NameLearner.isName(t0) || isFragment(t0) || k in noReplySet ||
                panelSeenCount.getOrDefault(k, 0) >= 3 || isUi || isAnnouncement(t0) ||
                isFriendOnlineNotice(t0)
            if (blockedStatic) {
                pendingQueue.remove(k)   // 被过滤的条目同时清出队列（清掉之前误入的）
                if (isEcho) Logx.ai(" 入队回显过滤：$t0")
                continue
            }
            // v8.18f 变体合并：同一气泡的先后读法（"什么呀"→"任么呀"、"聊夫"→"聊关"）不再作为
            // 两条独立消息堆队列污染 DeepSeek 上下文。近似判定：lcsRatio≥0.6，或双方≤4字且编辑距离≤1。
            // 命中 → 只刷新已有条目时间戳（保活），保留先读文本（首读在气泡最新鲜时取得，最可信）。
            val dup = pendingQueue.entries.firstOrNull { (k2, _) ->
                k2 != k && (lcsRatio(k2, k) >= 0.6f ||
                    (k2.length <= 4 && k.length <= 4 && editDistance(k2, k) <= 1))
            }
            if (dup != null) {
                pendingQueue[dup.key] = queueMs to dup.value.second
                continue
            }
            pendingQueue[k] = queueMs to t0
        }
        // 队列上限 3 条（只留最新），防堆积锁死陪聊
        while (pendingQueue.size > 6) {
            val oldest = pendingQueue.entries.minByOrNull { it.value.first } ?: break
            pendingQueue.remove(oldest.key)
        }
        pendingQueue.entries.removeIf { queueMs - it.value.first > 60_000 }
        // v8.18b：未回复的待回消息 → 抑制陪聊空闲退出/意图抢占（防消息冻死）
        IntentEngine.notePendingFresh(pendingQueue.values.map { it.second })
        // ①.6 界面分类：判断"现在在哪个界面"，补上 YOLO 闭集检测的盲区
        //    （没标注过的菜单 YOLO 一个框都检不出，判断层会误以为"没情况"）
        //    必须放在 bmp.recycle() 之前。
        lastTargets = local.targets
        val scr = ScreenClassifier.classify(bmp)
        if (scr != null) {
            if (scr.first != lastScreen) {
                Logx.i(" 界面分类：${scr.first}（置信 ${(scr.second * 100).toInt()}%）")
            }
            lastScreen = scr.first
            lastScreenConf = scr.second
        } else {
            lastScreen = null
            lastScreenConf = 0f
        }

        // v8.18g35：自动跑图功能已移除——原「卡死自检」（仅 autoDrive 开启时运行）随之删除；
        // 原「VLM 领航喂图」块同删（v8.17l 起领航绑定 autoDrive，跑图移除后领航无触发时机）。

        saveSemanticShot(bmp, scene)
        markPhase("收尾")
        bmp.recycle()
        lastInGame = scene.inGame
        // v8.18g111：巡检轮次间隔检测——定位"引擎被阻塞"。
        // 0911 实弹出现 12s / 26s 的完全空档（期间零日志），说明主循环某处卡住，
        // 直接导致"消息检测慢 + 端到端 29s"。正常间隔 ≈ 巡检间隔(1000ms) + 本帧处理耗时。
        val tickNow = System.currentTimeMillis()
        val tickGap = if (lastTickAt > 0) tickNow - lastTickAt else 0
        lastTickAt = tickNow
        // v8.19g131 日志整改：卡顿提示加 10 秒节流——原来只要超标(>1500ms)就每轮打，
        // 而真机常态就是 1754~2798ms，等于每轮一条，一分钟 60 行，反而把"卡在哪一步"淹了。
        // 10 秒报一次：信号保留，重复去掉。
        if (tickGap > 1500 && tickNow - lastSlowLogAt > 10_000) {
            lastSlowLogAt = tickNow
            val tail = SystemClock.elapsedRealtime() - phaseLast
            Logx.i(" 上一轮耗时 ${tickGap}ms｜分段：$phaseBuf｜尾段=${tail}ms(含delay)")
        }
        // v8.19g131 日志整改：下面这两条原来**每轮无条件打**（1 秒一轮 → 一小时 3600 行），
        // 把真正有用的（发送流程/意图切换/出队）全淹了——用户 18:26 那段 100 行日志里，
        // 光「语义识别+语义目标」就占了 30 行。改为「内容变了才打」：连续帧读到相同摘要不再重复刷屏。
        // 注意：内容一变立刻打，所以排查时不会丢信息，只是不再无脑重复。
        val targetStr = local.targets.take(8).joinToString("、") {
            "${it.name}(${it.p.x},${it.p.y},${(it.conf * 100).toInt()}%)"
        }
        // v8.19g132：**指纹不能含坐标和置信度**——这是 g131 去重失效的根因。
        // 实测（2026-09-15 20:08 真机日志）：104 秒里这两条仍打了 118 行，占全文 39%。
        // 因为坐标/置信度每帧都在微变（player_lit(328,569,87%) → (327,570,87%)），
        // 指纹每次都不同 → 等于没去重。
        // 改成只比「目标名集合（去重排序）+ 目标总数 + OCR 条数 + 气泡/输入/发送三状态」：
        // 画面上出现的元素种类没变就不打（位置怎么抖都不管），种类一变立刻打——不丢信息。
        val nameSet = local.targets.map { it.name }.distinct().sorted().joinToString(",")
        val sceneSig = "${local.bubble}|${local.input}|${local.send}|" +
            "${local.targets.size}|${local.texts.size}|$nameSet"
        if (sceneSig != lastSceneSig) {
            lastSceneSig = sceneSig
            Logx.i("语义识别：气泡=${local.bubble} 输入=${local.input} 发送=${local.send} 目标${local.targets.size}个 OCR=${local.texts.size}条")
            if (local.targets.isNotEmpty()) Logx.i("语义目标：$targetStr")
        }

        // ②.5 场景门控：不在《光遇》画面里就不做任何操作（防在桌面/其它应用里乱点乱发）
        if (!scene.inGame) {
            Logx.i("当前不是光遇游戏画面，跳过本轮")
            return
        }

        // ②.7 状态判定：放到后台执行，不阻塞巡检循环（reasoner 流式分析可耗时数秒，循环被卡会漏掉只出现几秒的气泡）
        runActivityAnalysis(scene)

        // ②.8 行为模型测验：跑训练好的策略模型，预测“下一步该点哪里”
        if (Config.behaviorTest || Config.behaviorExecute) {
            try {
                BehaviorModel.init(appCtx ?: return@tick)
                if (BehaviorModel.ready) {
                    val f = buildBehaviorFeatures(local.targets)
                    val pred = BehaviorModel.predict(f)
                    lastBehaviorPred = pred
                    Logx.ai(" 行为预测：点击(${(pred[0] * 100).toInt()}%,${(pred[1] * 100).toInt()}%) " +
                        "按下${(pred[2] * 100).toInt()}%")
                }
            } catch (e: Exception) {
                Logx.err("行为模型预测异常：${e.message}")
            }
        }

        markPhase("②.9判断层")
        // v8.19g296cdh：**每轮无条件刷新场景提示缓存**——不依赖判定链/意图。
        //  地图分类、视觉、画面摘要在各自刷新点更新后，这里立刻算进缓存；快通道回复
        //  随时取最新一份（用户 23:48：结果一直在刷新，就让它一直留着给回复调用，
        //  直到新的来接替）。原来只在判定链里更新 → 非陪聊意图/主循环卡时缓存是旧的。
        try {
            lastCachedHint = buildSceneHint(scene, includeScene = false, askMap = false)
            lastCachedHintDetail = buildSceneHint(scene, includeScene = true, askMap = false)
        } catch (_: Throwable) {}
        // ②.9 判断层：把感知翻译成「现在该干嘛」，并据此门控发言/移动。
        //      行为执行开启时，行为模型点位经安全门控后会真实点击。
        try {
            behaviorExecutedThisTick = settleIntent(scene, local.targets, lastBehaviorPred)
        } catch (e: Exception) {
            Logx.err("判断层异常：${e.message}")
            behaviorExecutedThisTick = false
        }

        // v8.18g58：sendBusy 下降沿记录（发送结束时刻）——结束后 1s 内评估缓冲
        if (sendBusyPrev && !TemplateCoordinator.sendBusy) {
            sendEndedAt = System.currentTimeMillis()
        }
        sendBusyPrev = TemplateCoordinator.sendBusy

        // ③ 自动聊天：判断层门控——只有「陪聊」意图才回话（有人在说话/聊天面板开着），
        //    若非陪聊（跑图/挂机/陪伴等），不主动插话，避免自言自语、答非所问。
        // v8.18g54：消息聚合已回退（g52/g53）——一问一答才是绝对主流场景，为极少数连发
        // 给所有消息强加 2s 延迟是负优化。单条消息立即评估立即回复，上下文靠 history 随行。
        markPhase("③判定链")
        if (Config.autoChat && currentIntent == Intent.CHAT) {
            val now = System.currentTimeMillis()
            // v8.18g70：连拍多读法快照——供传话层参照共识（最有价值的纠错证据）
            var judgeReads: List<String> = emptyList()
            // v8.18g51：兜底消息 bypass 面板拦截——兜底触发的场景就是"OCR 已读不到原文"（气泡淡出），
            // 文本是之前确认过的真实消息，不是本帧输入法幻觉，不该再被"面板在屏"反复拦成死信
            //（0104 实弹："去哪了"被放行后恰逢"没看懂诶？"发送流程占面板，再拦 → 挂队列 1 分钟成死信）
                // v8.18g58：发送期间/刚结束 1s 内只入队不评估——面板在屏时读到的多为输入法
                // 候选词幻觉+粘贴内容读回，面板刚收起时还有残影/收起动画（消息已在队列保活不丢，
                // 缓冲期过后统一评估）；发送中对方新消息仍会被读到入队，不会丢
                val inSendCooldown = now - sendEndedAt < 1000
                if (inSendCooldown) Logx.i(" 求值跳过：发送结束 1s 冷却内")
                var fromQueueFallback = false
                // v8.19g296bk：气泡挂起判定（≥10s 且 2s 窗口外且队列空）
                var syntheticBubbleCand = false
                var candidateWasBlocked = false   // v8.19g296bt：候选是否被闸门拦过（噪声→不点击）
                // v8.19g296bv：**每秒残留树巡检**（用户 01:59 定稿）——
                //   ① 树死了（空）→ 点气泡恢复树（YOLO 重定位点击）
                //   ② 树活着且有未回内容 → 免点击直接回复（parseAndPick 命中）
                //   ③ 树活着没新货 → 什么都不做
                var residualForceCandidate = false
                var residualForceTap = false
                // v8.19g296ccv：**主循环不再读树**——只读独立线程的结果槽。
                //  树巡检按自己的节奏（0.9~1.2s）在 SkyTreePoll 线程转，主循环卡多久都与它无关；
                //  主循环恢复后第一帧就能消费到最新快照，消息不丢。链式查树等补丁全部删除。
                if (treeNewFlag.getAndSet(false)) {
                    val rowsM = treeRowsSnapshot
                    if (rowsM.isNotEmpty()) {
                        try {
                            val pickM = parseAndPick(rowsM)
                            if (pickM != null && isMyOwnLine(pickM.first)) {
                                Logx.i(" 树巡检：跳过自己说的话「${pickM.first.take(12)}」")
                            } else if (pickM != null) {
                                residualForceCandidate = true
                                Logx.i(" 树巡检(独立)结果：发现未回内容「${pickM.first.take(14)}」→ 免点击回复")
                            }
                        } catch (_: Throwable) {}
                    }
                }
                if (treeTapFlag.getAndSet(false)) {
                    residualForceCandidate = true
                    residualForceTap = true
                }
                markPhase("树巡检")
        // v8.19g296bu：气泡持续计时改用本 tick 的 scene.targets 直接判定——
                // IntentEngine.chatBlockTs 会被 panelOpen/陪聊退出等多处清零，persist 永远
                // 凑不满 3s（02:08 实弹：chat_text 挂 18s 兜底一次没触发）。
                val hasBubbleNow = scene.targets.any { it.name == "chat_text" || it.name == "bubble" }
                bubbleSeenSinceTs = if (hasBubbleNow) {
                    if (bubbleSeenSinceTs == 0L) now else bubbleSeenSinceTs
                } else 0L
                val bubblePersistNow = if (bubbleSeenSinceTs == 0L) 0L else now - bubbleSeenSinceTs
                // v8.19g296cb2：队列非空但全部条目 >60s 无进展 = 卡死 → 兜底照常出手
                // v8.19g296ces：60s → **12s**——队列卡 12 秒就说明这轮堵死了（实弹 30+ 轮空白转）
                val queueStale = pendingQueue.isNotEmpty() &&
                    pendingQueue.values.all { now - it.first > 12_000L }
                // v8.19g296ces：**卡死即清空**——过期且当前没在发送 → 整体丢弃，
                //  否则残留会无限"合并 N 条并本轮一起回复"（实弹 30+ 轮刷屏且不回）。
                if (queueStale && !TemplateCoordinator.sendBusy) {
                    Logx.i(" 队列卡死 ${pendingQueue.size} 条 >12s → 清空，等下一条树消息")
                    pendingQueue.clear()
                    pendingEvalCount.clear()
                    globalNoResultCount = 0
                }
                val bubbleForceChat = Config.copyExperiment && !inSendCooldown && bubblePersistNow >= 3_000L &&
                    (pendingQueue.isEmpty() || queueStale) && now - lastPanelUseTs > 2000 &&
                    // v8.19g296cg163：占位符刚被判定层拒过 → 8 秒内不再造（防每 1.5 秒空转一轮）
                    now - lastPlaceholderRejectTs > 8_000L
                // v8.19g296cet：**OCR 候选源彻底删除**（用户 2026-11-13 00:39 死命令：
                //  「OCR 完完全全进不了任何地方」）——
                //  原来这里是 `scene.messages.lastOrNull { it.text in lastFreshTexts }`，
                //  把 OCR 文本直接当候选，再靠 isTextInTree 事后校验 = 仍然让 OCR 参与。
                //  现在删除该分支：候选只来自「树行入队的队列」+「气泡兜底的树查询」。
                val freshCand = if (inSendCooldown) {
                    null
                } else run {
                        fromQueueFallback = true
                        // v8.19g216：队列合并 —— 对面连发多条时不再逐条各跑 4s 全流程
                        //（连发 5 条回复延迟 ~20s 的元凶）：取最新一条为主体，30s 内更早的
                        // 未回消息按时间顺序并入同一轮文本（不丢弃，模型本轮一并看到、
                        // 一句回复自然覆盖）。旧条目随即出队。单条消息时行为与旧版完全一致。
                        val win = pendingQueue.entries.filter { queueMs - it.value.first <= 60_000 }
                        val newest = win.maxByOrNull { it.value.first }
                        if (newest == null) {
                            // v8.19g296bk：**气泡挂起兜底**——气泡持续 ≥3s（用户 01:02 指定）、队列空（正常触发链
                            // 不会启动，00:44 实弹：气泡挂 1 分钟没人理）→ 合成候选强制查一次树
                            //（FIFO 对不上就走边界FIFO，树里有没有该回的由树决定）。30s 冷却防刷。
                            // v8.19g296cg156（用户 12-01 13:20「分人识别都关了，为什么还有个占位符影响时间」）：
                            //  **树里已经捞到真消息时不许再造占位符**。实弹 13:19:35：
                            //   边界FIFO 刚读到「我的生日马上要到了」，同一毫秒兜底又把候选换成
                            //   「气泡挂起待查」→ 判定层判"占位符→不插" → 白跑一轮（+1.5s），
                            //   连着两轮，最后靠"免点击残留树"才回。占位符只该在**树里真没货**时用。
                            if (bubbleForceChat && !residualForceCandidate) {
                                lastBubbleForceTs = System.currentTimeMillis()
                                fromQueueFallback = true
                                syntheticBubbleCand = true
                                Logx.i(" 气泡挂起兜底：气泡持续 ${bubblePersistNow / 1000}s 无触发 → 强制查树")
                                com.skyai.assistant.vision.Msg(from = "在场玩家", text = "气泡挂起待查")
                            } else null
                        } else {
                            val older = win.filter { it.key != newest.key && newest.value.first - it.value.first <= 30_000 }
                                .sortedBy { it.value.first }
                        // v8.19g287：older **留在队列**，只记录 key —— 回复发出后才清（防"合并文本被
                        // 屏幕确认链丢弃 = 消息永久丢失"）；本轮丢失时下轮还能再合并 ✓
                        older.forEach { if (!pendingMergedKeys.contains(it.key)) pendingMergedKeys.add(it.key) }
                            // v8.19g296bm：剥离兜底提示注解——「（对方可能卡了或状态异常，简短问
                            // 一句…）」会粘在队列文本里喂给模型（01:09 实弹：指令碎片进 user 内容
                            // → 回复全被"别继续接话"带偏）。只剥这句已知注解，不碰正常括号。
                            val stripAnn: (String) -> String = { s ->
                                s.replace(Regex("（对方可能[^）]*）"), "").replace(Regex("（对方可能[^）]*$"), "").trim()
                            }
                            // v8.19g296cc4：合并文本限长 200 字符——垃圾/长文本在队列里滚雪球
                            //  （小米机实弹：合并条目膨胀到 300+ 字，每轮越滚越大），超限时从最新往回取
                            val parts = if (older.isEmpty()) listOf(stripAnn(newest.value.second))
                            else (older.map { stripAnn(it.value.second) } + stripAnn(newest.value.second))
                            val mergedParts = ArrayList<String>()
                            var acc = 0
                            for (s in parts.reversed()) {
                                if (acc + s.length > 200 && mergedParts.isNotEmpty()) break
                                mergedParts.add(0, s); acc += s.length
                            }
                            val mergedText = mergedParts.joinToString("\n")
                            if (older.isNotEmpty()) Logx.i(" 队列合并：${older.size} 条未回消息并入本轮一起回复")
                            com.skyai.assistant.vision.Msg(from = "未知", text = mergedText)
                        }
                    } ?: run {
                        // v8.19g296bv：每秒巡检的合成候选（树死恢复/树活未回内容）
                        if (residualForceCandidate) {
                            fromQueueFallback = true
                            syntheticBubbleCand = true
                            com.skyai.assistant.vision.Msg(from = "在场玩家", text = "气泡挂起待查")
                        } else null
                    }
            val observed = if (freshCand == null) null else {
                // v8.19g296bn：探针——候选进入判定链（配合各跳过点日志，定位静默消失）
                Logx.i(" 候选进入判定链：「${freshCand.text.take(14)}」来源=${if (fromQueueFallback) "队列兜底" else "节点树"}")
                var t = fixSkyTerms(freshCand.text)   // v8.18g6 光遇词矫正
                // v8.19g257：读法散乱标记（多帧读法互不相似 = OCR 噪声）——在判定链里用，
                // 必须声明在外层（连拍块是嵌套作用域）
                var readScatter = false
                if (t != freshCand.text) Logx.i(" 光遇词矫正：${freshCand.text} → $t")
                // v8.18g56 气泡定向连拍投票：单帧读法受动态背景/切行漂移影响
                //（0326 实弹：同句四帧读出 卡送/聊夫/聊关/聊天 四种；"睡不着"→"睡不看"）——
                // 对仍在屏上的气泡立即连读 3 帧（间隔 250ms，仅裁剪气泡区 rec），择众合成稳定文本再评估。
                // 仅 fresh 在屏消息做（队列兜底消息气泡已消失，连不了）；总阻塞约 0.8s，聊天场景可接受
                if (!fromQueueFallback && !Config.copyExperiment) {
                    // v8.19g296b：**实验模式跳过连拍**（用户 2026-10-30 03:35：有节点树了还要
                    // 连拍干嘛）——连拍的职责是给 OCR 多帧投票纠错，而实验模式文本来自节点树
                    //（零错字），连拍纯属浪费：白等 0.6~0.8s，产物 yNorm=-1 还会造成点击点
                    // 定位失败。正常模式（开关关）连拍照旧。
                    // v8.19g189：**看到新消息的瞬间先抓帧**（只抓帧不识别，约 40ms/张）——
                    // 趁气泡还挂在屏幕上，先把"多帧投票"的素材拿到手；识别挪到后面慢慢做。
                    // 这是"让每条消息都有多帧可比"的落点（此前只有少数消息能走到连拍）。
                    try {
                        frameBag.set(captureFrames(freshCand.text, captureFrameCount()))
                    } catch (_: Throwable) {}
                    // v8.18g58：面板在屏时不连拍——读的是输入法候选词/粘贴内容，纯垃圾
                    val panelBusy = scene.inputBox != null || scene.sendButton != null
                    // v8.18g59：连拍锁框——锁定 fresh 消息所在气泡（yNorm 最近的 chat_text/bubble 框），
                    // 三帧固定同一气泡；此前取 conf 最高第一框，多气泡场景每帧框到不同气泡导致混采
                    val box = if (panelBusy) null else
                        scene.targets
                            .filter { (it.name == "chat_text" || it.name == "bubble") && it.conf > 0.5f }
                            .filter { freshCand.yNorm >= 0 || it.conf > 0 }
                            .let { cands ->
                                if (freshCand.yNorm < 0) cands.firstOrNull()
                                else cands.minByOrNull { kotlin.math.abs(it.p.y - freshCand.yNorm) }
                            }
                    // v8.19g189：**优先用"看到消息那一刻预抓的帧"** —— 那些帧是在气泡最新鲜时
                    //（≤1 秒前）拍的，命中率远高于现在现场再抓；没有预抓帧才退回现场抓（老路）。
                    val bag = frameBag.getAndSet(null)?.takeIf { it.jpegs.isNotEmpty() }
                    val preFrames = bag?.jpegs ?: emptyList()
                    val boxNN = box                       // 局部快照：lambda 内 smart-cast 才不会失效
                    if (box != null || preFrames.isNotEmpty()) {
                        val nowMs = System.currentTimeMillis()
                        // v8.19g191：**首读不再给满分（原来给 1.0f）** ——
                        // 实测 16:15:27：(你在一嘛呀 1.00) / (你在干嘛呀 0.98 ×3) → 竟选了首读的误读：
                        // 三帧都读对，却输给了一个"我人为打满分"的首读。
                        // 首读只是"帧间差分检出时的单次读取"，**恰恰是最没被验证过的那个**；
                        // 而后面几帧是真正的"多看几遍"。给 0.85：帧的正常置信度（0.9+）能压过它，
                        // 而帧质量差（<0.85，如「呀 0.71」）时它仍能兜底 —— 两头都合理。
                        // v8.19g257：**锁框可疑检测** —— YOLO 锁框经常不准（用户实拍）。
                        // 锁框 y 与 fresh 检出 y 相差 >120（归一化≈334px）时认定锁错框，
                        // 改用 fresh 的 y 当锚点，并且**不再约束 x**（x 未知时乱约束会误杀真读法）。
                        // 这样即使锁框错了，接受带也不会把正确读法挡在带外。
                        val lockSuspect = box != null && freshCand.yNorm >= 0 &&
                            kotlin.math.abs(box.p.y - freshCand.yNorm) > 120
                        val aX = if (lockSuspect || box == null) -1 else box.p.x
                        val aY = if (lockSuspect || box == null) freshCand.yNorm else box.p.y
                        if (lockSuspect) Logx.i(" 锁框可疑（框y=${box?.p?.y} 与检出y=${freshCand.yNorm} 差>120）→ 改用检出位置当锚点")
                        val reads = mutableListOf(freshCand.text to 0.85f)
                        if (preFrames.isNotEmpty()) {
                            // **预抓帧路径（并行识别）**：单帧识别约 0.8s，串行 3 帧 = 2.4s，
                            // 超过用户定的 2 秒上限 ⇒ 必须并行。ONNX 的 `OrtSession.run()` 是
                            // 线程安全的（官方保证可并发调用），所以多个线程同时识别不同帧没问题。
                            // 并行度取 min(核数/2, 3) 且至少 2 —— 低端机不硬扛。
                            val par = run {
                                val cores = Runtime.getRuntime().availableProcessors()
                                (cores / 2).coerceIn(2, 3)
                            }
                            val pool = java.util.concurrent.Executors.newFixedThreadPool(par)
                            val parts = preFrames.map { jpg ->
                                pool.submit<MutableList<Pair<String, Float>>> {
                                    val out = mutableListOf<Pair<String, Float>>()
                                    var bmp: Bitmap? = null
                                    try {
                                        bmp = android.graphics.BitmapFactory
                                            .decodeByteArray(jpg, 0, jpg.size)
                                        if (bmp != null) {
                                            val t0 = System.currentTimeMillis()
                                            // 用 let 拿非空引用（直接 if 判断在 lambda 内 smart-cast 会失效）
                                            val rows = boxNN?.let { b ->
                                                com.skyai.assistant.vision.RapidFull
                                                    .recognizeFullBubbles(bmp, listOf(b))
                                            } ?: com.skyai.assistant.vision.RapidFull.recognizeFull(bmp)
                                            val cost = System.currentTimeMillis() - t0
                                            if (cost > 0) lastRecognizeMs =
                                                if (lastRecognizeMs <= 0) cost
                                                else (lastRecognizeMs * 2 + cost) / 3
                                            // v8.19g264：**每帧只取"最靠近锚点的那一行"** ——
                                            // 实测池子里混进大量另一条消息（池中位 5、最大 32），
                                            // 根因就是"带内所有行全收"。一帧就该只贡献本气泡这一行。
                                            var bestRow: com.skyai.assistant.vision.RapidFull.OcrRow? = null
                                            var bestD = Int.MAX_VALUE
                                            rows?.forEach { row ->
                                                if (row.text.isNotBlank() &&
                                                    inBubbleBand(row, aX, aY, aX < 0)
                                                ) {
                                                    val d = kotlin.math.abs(row.y - aY)
                                                    if (d < bestD) { bestD = d; bestRow = row }
                                                }
                                            }
                                            bestRow?.let { out.add(it.text to it.conf) }
                                        }
                                    } catch (_: Throwable) {
                                    } finally {
                                        try { bmp?.recycle() } catch (_: Throwable) {}
                                    }
                                    out
                                }
                            }
                            parts.forEach { f ->
                                try {
                                    reads.addAll(f.get(4, java.util.concurrent.TimeUnit.SECONDS))
                                } catch (_: Throwable) {}
                            }
                            pool.shutdown()
                        } else {
                            repeat(2) {
                                // v8.19g184：**删掉 250ms 间隔**（用户拍板）—— 每次识别本身要
                                // 0.7~0.9s，两次抓屏的真实间隔已超 1 秒，"防止抓到同一帧"由识别
                                // 耗时天然保证；保留只会把连拍拖长（实测中位 2s → 删后 ≈1.5s），
                                // 提高第三帧在气泡存续期内完成的概率，也减少等待期画面漂移的框偏。
                                try {
                                    CaptureService.instance?.grab()?.let { bmp ->
                                        // 该分支 preFrames 为空 ⇒ 外层条件保证 box 非空
                                        com.skyai.assistant.vision.RapidFull
                                            .recognizeFullBubbles(bmp, listOf(box!!))
                                            // v8.19g264：同样只取最靠近锚点的那一行
                                            ?.let { rows ->
                                                var bestRow: com.skyai.assistant.vision.RapidFull.OcrRow? = null
                                                var bestD = Int.MAX_VALUE
                                                rows.forEach { row ->
                                                    if (row.text.isNotBlank() &&
                                                        inBubbleBand(row, aX, aY, aX < 0)
                                                    ) {
                                                        val d = kotlin.math.abs(row.y - aY)
                                                        if (d < bestD) { bestD = d; bestRow = row }
                                                    }
                                                }
                                                bestRow?.let { reads.add(it.text to it.conf) }
                                            }
                                    }
                                } catch (_: Throwable) {}
                            }
                        }
                        // v8.18g57：残影读法先过滤再择众——残影稳定出现 2 次，频次规则会优先选中它
                        val clean = reads.filter { !isMyReplyEcho(it.first, nowMs) }
                        // v8.19g132：再剔一层「单字符噪声」——只剔单个非汉字非数字字符（"e"/"x"），
                        // 保留「嗯」「6」这类真实单字回复（判据见 isNoiseRead 注释）。
                        // viable 为空时**完全退回原逻辑**，不改变旧行为。
                        // v8.19g262：**投票前剔除「已回复过」的读法**（实弹 2026-10-09 22:20:59）——
                        // 新消息刚出现时，上一条气泡还挂在屏上，连拍 5 帧全采到旧气泡，
                        // 票数压过新消息 → 择众选中旧消息 → 已回复过 → 新消息被丢 ✗
                        // 旧气泡（已回过/自己刚回的）没有资格参与投票。
                        // v8.19g266：先判断首读与旧消息是不是同一条 ——
                        // · 不同（新消息刚出现、池里全是上一条）→ 剔旧气泡 ✓（g262 场景）
                        // · 相同（首读只是旧消息的截断/变体）→ **不能剔**，否则 4 票正确读法被扔、
                        //    留下截断的首读（实弹 22:49:59：4 票「我穿的什么颜色」被当旧消息剔除，
                        //    选了「我穿的什」✗）→ 这种交给投票修正
                        val staleReads = clean.filter {
                            isReplied(it.first) || isJustRepliedBySelf(it.first) ||
                                isRecentRepliedVariant(it.first)
                        }
                        val freshLikeStale = staleReads.any {
                            lcsRatio(norm(it.first), norm(freshCand.text)) >= 0.5f
                        }
                        val noStale = if (freshLikeStale) clean else clean.filterNot { it in staleReads }
                        if (noStale.size < clean.size) {
                            Logx.i(" 投票前剔除已回复读法 ${clean.size - noStale.size} 条（旧气泡挂屏）")
                        }
                        // v8.19g264：再剔"数字/字母/短符号串/已知名字"残片（实测择众选中噪声 12 次）
                        val viable = noStale.filter {
                            !isNoiseRead(it.first) && !isResidualRead(it.first) &&
                                !NameLearner.isName(it.first)
                        }
                        // v8.19g208：**同时说话不再丢句**（用户 2026-09-26 选方案 A：逐条独立回）——
                        // 旧写法 `pickBestRead` 只留票数最高的一组，其余组被丢弃 ⇒ 两人同时
                        // 说两件事时只会回一件。现在取"全部组"：第一条走原有链路（语义不变），
                        // 其余条补进 pendingQueue，由后续轮次逐条独立评估回复。
                        // v8.19g262：池空时退回「首读」而不是 clean —— clean 里可能全是旧气泡。
                        // v8.19g267：**但首读若自己就被过滤掉了（残影/噪声/已回复）就不能再捡回来** ——
                        // 实弹 23:03:33：AI 自己那句「…也没人理我。」的尾巴被 OCR 读成"新消息"，
                        // 连拍 4 条全被残影过滤 → 池空 → 退回被过滤的首读 → AI 在自己的话上接话（自问自答）✗
                        val freshFiltered = clean.none { norm(it.first) == norm(freshCand.text) }
                        if (freshFiltered && viable.isEmpty()) {
                            Logx.i(" 首读即残影/已过滤（池空）→ 不回复：${freshCand.text}")
                        }
                        val grps = pickReadGroups(
                            viable.ifEmpty { if (freshFiltered) emptyList() else listOf(freshCand.text to 0.85f) }
                        )
                        t = grps.firstOrNull() ?: freshCand.text
                        if (grps.size > 1) {
                            val mainN = norm(t)
                            var added = 0
                            grps.drop(1).forEach { extra ->
                                val en = norm(extra)
                                // 不补：与主消息同一句 / 空 / 太短太长 / 单字符噪声 / 疑似乱读 / 已在队列
                                //  `en !in pendingQueue` 会走 ConcurrentHashMap.contains（= containsValue！）
                                //   语义不对，必须显式 containsKey（编译期就报了 KT-18053）。
                                if (en.isNotEmpty() && en != mainN && !pendingQueue.containsKey(en) &&
                                    extra.length in 2..40 &&
                                    !isNoiseRead(extra) && !isLikelyGarbledChinese(extra)
                                ) {
                                    pendingQueue[en] = nowMs to extra
                                    added++
                                }
                            }
                            if (added > 0) {
                                Logx.i(" 同轮多条消息：主「$t」＋补 $added 条进待回队列（后续轮次逐条回）")
                            }
                        }
                        // v8.19g281（用户 2026-10-22 方案）：**传给传话层时带上帧数**——
                        // 原来只给 4 个裸文本，模型看不出「3 帧读成 A、1 帧读成 B」的强弱关系；
                        // 实测 20:29:07 传的是 [你没心过 / 你怎么知道？ / 你怎公知道？ / 你怎久知道？]，
                        // 传话层仍把"你没心过"补全成"你没想过" → LLM 答「想过什么？」✗
                        // （prompt 里多帧读法排第 4 位且标"仅辅助"，等于让它别信）
                        judgeReads = buildReadsWithVotes(reads.map { it.first })
                        // v8.19g257：**读法相似度判据**（用户 2026-10-09 拍板方案）——
                        // 真消息的 OCR 误差是"各版只错一个字"（彼此高度相似），传话层能从多帧变体还原；
                        // OCR 噪声是"每版都不一样且毫不相似"（文电/文生/文虫）。
                        // 判据：判读法两两相似率 < 30% 且条数≥3 → 判噪声。
                        //  不能用"≥2 票完全一致"（用户否决）：各错一个字的真消息没有两版完全相同，会被误杀。
                        if (viable.size >= 3) {
                            var pairs = 0
                            var sim = 0
                            for (i in viable.indices) for (j in i + 1 until viable.size) {
                                pairs++
                                if (lcsRatio(norm(viable[i].first), norm(viable[j].first)) >= 0.5f) sim++
                            }
                            if (pairs > 0 && sim.toFloat() / pairs < 0.3f) {
                                readScatter = true
                                Logx.i(" 读法散乱（相似率 ${(sim * 100 / pairs)}%）→ 判 OCR 噪声：" +
                                    viable.joinToString(" / ") { it.first })
                                // v8.19g261：把"在散乱读法里只拿到 1 票"的文本记下来（队列条目也据此判噪声）
                                val voteCnt = HashMap<String, Int>()
                                viable.forEach { voteCnt[norm(it.first)] = (voteCnt[norm(it.first)] ?: 0) + 1 }
                                val now2 = System.currentTimeMillis()
                                voteCnt.forEach { (k, c) -> if (c <= 1) scatterSeen[k] = now2 }
                            }
                        }
                        // v8.19g264：分项如实报（此前一律叫"单字符噪声"，把整句旧消息也这么标 ✗）
                        if (reads.size > 1) Logx.i(" 气泡连拍：${reads.joinToString(" / ")} → 择众「$t」" +
                            (if (clean.size < reads.size) "（残影 ${reads.size - clean.size}）" else "") +
                            (if (noStale.size < clean.size) "（旧消息 ${clean.size - noStale.size}）" else "") +
                            (if (viable.size < noStale.size) "（噪声/残片 ${noStale.size - viable.size}）" else ""))
                    }
                }
                val inMute = System.currentTimeMillis() < gibberishMuteUntil
                // v8.18g6 节流豁免：静默只哑短碎片——≥6 字且非碎片的长真消息照常走判定链
                //（0907 实锤：两条"没看懂"触发 60s 静默，把真消息"猜猜我们现在在哪里？"误哑到关机）
                val muteExempt = inMute && t.length >= 6 && !isFragment(t)
                if (muteExempt) {
                    Logx.i("↻ 节流豁免（长真消息，走判定链）：$t")
                }
                if (inMute && !muteExempt) {
                    Logx.i(" 不回（碎片轰炸节流中）：$t")
                    msgSeen.remove(norm(t))
                    null
                } else if (norm(t) in noReplySet) {
                    Logx.i(" 不回（输入区黑名单）：$t")
                    null
                } else if (isFragment(t)) {
                    // v8.18b：毫无逻辑的碎片 → 立马重看（不判定不消费，下一帧重看；
                    // 反复出现的碎片进黑名单永拒）
                    val k = norm(t)
                    panelSeenCount[k] = (panelSeenCount[k] ?: 0) + 1
                    if ((panelSeenCount[k] ?: 0) >= 3) noReplySet.add(k)
                    if (k !in noReplySet) msgSeen.remove(k)
                    Logx.i(" 不回（碎片，下一帧重看）：$t")
                    null
                } else {
                val blocked = when {
                    // v8.19g296bk：气泡挂起合成候选 → 免文字关卡直进查树
                    syntheticBubbleCand -> null
                    // v8.19g267：t 为空 = 首读被判残影/已过滤（见连拍处）→ 直接不回，别让空串走回复
                    t.isBlank() -> "首读即残影/已过滤"
                    // v8.18 防幻觉：聊天面板/输入法还在屏上时，OCR 读到的文字
                    // 包含输入法候选词/自己刚打的内容——全部延迟确认不回复
                    //（实锤："不挺像。""聊大"都是输入法区域的幻觉词）
                    // v8.18g51：队列兜底消息 bypass（见 fromQueueFallback 注释）
                    !fromQueueFallback && (scene.inputBox != null || scene.sendButton != null) -> {
                        // v8.18b 立即重看机制：面板/输入法在屏时——不判定、不消费，下一帧重看。
                        // v8.18c 修复：去掉 panelSeenCount 拉黑——面板在屏时真消息也会每帧出现，
                        // 计数≥3 就拉黑会把面板打开期间的所有真消息永拒（"什么都不说"实锤）。
                        // 拉黑只保留给碎片判定器的反复碎片。
                        msgSeen.remove(norm(t))   // 保活重看
                        Logx.i(" 不回（输入区在屏，下一帧重看）：$t")
                        "面板在屏"
                    }
                    // v8.18：发送后 8 秒回显窗——自己刚发的话在屏幕上显示几秒，
                    // OCR 会把它再读一遍（完整变体或 2~3 字残影碎片），
                    // 碎片穿透旧过滤 → DeepSeek 对着碎片硬编 → "行行行"刷屏循环（实锤修复）
                    // v8.18g51：重叠门槛 1 字→2 字——"哪/了"是最高频字，对方紧跟着的新短消息
                    // （"去哪了"实锤：鲸宝刚回的话含"哪"）任意 1 字重叠必中，误拦成回声碎片死信
                    // v8.19g207：**气泡底色判定"这是我说的"**（用户 2026-09-26 定夺）——
                    // 放在文本比对之前：OCR 把读回的字认变形了也不要紧，底色与文本无关。
                    // 该集合为空（本轮弃权）或不含此句时，自动落回下面的文本比对 ⇒ 不劣于改动前。
                    t in bubbleSelfTexts -> "气泡底色判定为自己说的"
                    now - lastReplyTextTs < 20_000 && t.length <= 3 &&
                        t.count { lastReplyText.contains(it) } >= 2 -> {
                        // v8.18f 修复：旧版无差别拦窗口内所有 ≤3 字——对方真消息"什么呀"（与刚发的
                        // "…逗我呢吧"零字符重叠）被拦，13 秒后同气泡误读"任么呀"反而过期放行，
                        // 回复全追着错字跑（0906 22:52 实锤）。现在只拦与自己回复有字符重叠的读回残影；
                        // 无重叠的短消息放行到下方精确过滤（isEchoOfSelfReply 兜底真正的读回变体）。
                        // v8.18d：同一条短消息出现 ≥2 次 = 对方真在催（"记任?"实锤）→ 放行评估
                        val k2 = norm(t)
                        shortRewatchCount[k2] = (shortRewatchCount[k2] ?: 0) + 1
                        if ((shortRewatchCount[k2] ?: 0) >= 2) {
                            Logx.i("↻ 短消息第 ${shortRewatchCount[k2]} 次，强制评估：$t")
                            null
                        } else "发送后回显窗短碎片"
                    }
                    now - lastReplyTextTs < 20_000 && lastReplyText.length >= 3 &&
                        lastReplyText.windowed(3).any { t.contains(it) } -> {
                        Logx.ai(" 读回变体命中：t=$t last尾=${lastReplyText.takeLast(12)} 差=${now - lastReplyTextTs}ms")
                        "自己消息的读回变体"
                    }
                    // v8.19g257：读法散乱（多帧互不相似）= OCR 噪声，直接丢（不调模型）
                    readScatter -> "读法散乱·OCR噪声"
                    // v8.19g261：队列兜底条目（无当场连拍）→ 查连拍时刻留下的散乱结论
                    isScatterNoise(t) -> "读法散乱·OCR噪声（连拍留存）"
                    isExitConfirm(t) -> "退出确认弹窗"
                    isAnnouncement(t) -> "系统公告"
                    isSystemPresence(t) -> "系统公告"   // v8.19g296cdj：xxx 上线了/下线了/进入你的世界
                    isReplied(t) -> "已回复过"
                    // v8.18f：60 秒内已回复消息的同气泡变体（"什么呀"已回 → 误读"任么呀"不再回）
                    isRecentRepliedVariant(t) -> "已回复消息的同气泡变体"
                    isLikelyUiText(freshCand) -> "UI 文字"
                    isSelfSent(t) -> "自己发的"
                    NameLearner.isName(t) -> "判定为名字"
                    isJustRepliedBySelf(t) -> "自己刚回的"
                    isGarbled(t) -> "乱码"
                    // v8.18g：纯中文疑似乱读（2~6 字纯汉字且相邻二字全非通用词典词）——
                    // 0906 实锤"球立/斑垃/聊夫/任么呀"类乱读绕过 isFragment 首见即确认 → DeepSeek 收垃圾。
                    // 帧间抖动下乱读文本各现 1~2 次（同条消息三帧读出聊夫/聊关/聊天），真词会以正确
                    // 形态反复出现且命中词典；同文本 3 分钟 ≥3 次升级放行（词表外真消息不误杀失联）
                    isLikelyGarbledChinese(t) -> {
                        val c = garbledCountAndBump(norm(t))
                        // v8.19g278：**2 字碎片只有在「确实像自己近期说过的话」时才不给第 3 击放行**
                        // （用户 2026-10-22 实锤"又开始自言自语"）——
                        // 鲸宝自己发的「正小号啊，那你是想两个号一起玩？」被 OCR 读成「不号，」（2 字碎片），
                        // 连读 3 次后被放行 → LLM 回「哦原来是这样，那大号在这边做什么呢」= 又一轮自言自语 ✗
                        // v8.19g280 修正：**不能一刀切封死 2 字** —— 对方真发"晚安/等我/快来"会被永久吞掉 ✗
                        //   判据改为：2 字时只有「与 60s 内自己某句话有 ≥0.5 字符覆盖」才算碎片；
                        //   无覆盖 ⇒ 照旧第 3 击放行（对方真消息能进来）。
                        //   实测："不号" vs 自己那句 → 覆盖 1/2 = 0.50 ⇒ 判碎片 ✓
                        //         "晚安" vs 池里任何一句 → 0 ⇒ 放行 ✓（不会被吞）
                        val twoCharLooksLikeSelf = norm(t).length < 3 && coverAnyRecentSelf(t, 0.5f)
                        if (c >= 3 && (norm(t).length >= 3 || twoCharLooksLikeSelf)) {
                            // v8.18g21：第 3 击一次性放行走固定话术（0907 实弹"林示例玩家"人名被词典
                            // 误判 3 击直接吞掉）。rescuedGarbledOnce 保证同文本只救一次，救回后走
                            // rescuedGarbled → 固定话术"没看懂，可以再说一遍吗？"（不进模型）；
                            // 第 4 击起仍按稳定重复放弃，防 g3 时代"卡送"式固定话术循环刷屏。
                            if (rescuedGarbledOnce.add(norm(t))) {
                                rescuedGarbled[norm(t)] = System.currentTimeMillis()
                                Logx.i("↻ 疑似乱读第 3 击，一次性放行走固定话术：$t")
                                null
                            } else {
                                // v8.18g3：稳定重复出现的乱读 = 淡出气泡的缝合误读（0907 实弹"卡送"
                                // 刷到第 7 次"放行但走固定话术"），从待回池消费掉放弃回复，终止循环。
                                // 真消息误判代价：被吞不回复（对方会重发/换说法），远好于回"错字"
                                dequeueReplied(t)
                                Logx.i(" 疑似乱读稳定重复（第 $c 次），放弃回复：$t")
                                "疑似乱读稳定重复"
                            }
                        } else {
                            // v8.18g2 修复：不再 msgSeen.remove 保活——0907 实弹实锤"米啦米啦正/妈鸣"
                            // 是旧气泡淡出期的 det 缝合误读，持续在屏每帧重读，保活导致计数疯涨
                            // 强制评估死循环刷屏（13 次）。抖动真消息的正确读法是不同 norm，不受去重影响
                            if (c >= 4) "疑似乱读超限丢弃" else "疑似乱读($c/3)"
                        }
                    }
                    // v8.19g296bx：**玩家名字变体**——OCR 把玩家名读成「狐正小号」「VIVOIF/N号」
                    // 之类的变体，每条都当新消息点一次面板（02:28 实弹点击洪水元凶）。
                    // 模糊匹配已知玩家名（lcs≥0.6 或精确）→ 拦下
                    knownPlayerNames.any { n3 ->
                        val nn = norm(n3)
                        nn.length >= 3 && (norm(t) == nn || lcsRatio(norm(t), nn) >= 0.6f)
                    } -> "玩家名字变体"
                    isEchoOfSelfReply(t) -> "自己回复的回声"
                    isSuspiciousShort(t) -> {
                        val k2 = norm(t)
                        shortRewatchCount[k2] = (shortRewatchCount[k2] ?: 0) + 1
                        if ((shortRewatchCount[k2] ?: 0) >= 2) {
                            Logx.i("↻ 可疑短串第 ${shortRewatchCount[k2]} 次，强制评估：$t")
                            null
                        } else "可疑短串"
                    }
                    else -> null
                }
                // v8.19g296c：**实验模式只保留四类硬拦截**（系统公告/UI/已回复过/面板在屏重看）——
                //   其余全是"防 OCR 错字"的机制（乱读计数/读回变体/回显碎片/短串/名字/乱码/散乱），
                //   节点树模式下这些职责由面板原文承担，放行进节点树流程。
                //   03:43 实测误杀：「过来」被"回显窗短碎片"拦 → 漏回；「你喜欢我吗」类被读回变体拦。
                //   旧机制本体未删（关 copy_experiment 全部恢复）。
                val keepBlocked = if (com.skyai.assistant.core.Config.ocrGatesOff)
                    // v8.19g296as：新架构（默认）——OCR 文字只当定位，仅非文字刹车
                    (blocked != null && (blocked == "系统公告" || blocked == "UI 文字" ||
                        blocked == "面板在屏" || blocked == "疑似乱读超限丢弃" ||
                        blocked == "退出确认弹窗" || blocked == "玩家名字变体"))
                else
                    // 旧版文字关卡（开关关=恢复）：乱读/变体/回显/读回/同气泡变体全硬拦
                    (blocked != null && (blocked == "系统公告" || blocked == "UI 文字" ||
                        blocked.startsWith("已回复") || blocked == "面板在屏" ||
                        blocked.startsWith("自己") || blocked.contains("回显") ||
                        blocked.contains("读回") || blocked == "退出确认弹窗" ||
                        blocked == "玩家名字变体"))
                val experimentBypass = blocked != null && Config.copyExperiment && !keepBlocked
                if (blocked != null) candidateWasBlocked = true   // v8.19g296bt
                if (blocked != null && !experimentBypass) {
                    logNoReply(blocked, t)   // v8.19g264：60s 去重，防同文本刷屏
                    null
                } else {
                    if (experimentBypass) Logx.i(" 树源放行（$blocked）：$t → 节点树纠错")
                    // v8.18g69：把连拍择众/词矫正后的 t 交给下游——此前返回 freshCand（原始首读），
                    // 择众算对的读法被整条丢弃（1921 实弹：连拍择众"你喜欢我吗"正确，
                    // 下游仍用首读"尔喜欢我吗" → 模型照着错字嘲讽"你这字都打不利索"）
                    if (t != freshCand.text) {
                        Logx.i(" 用择众/矫正后文本：${freshCand.text} → $t")
                        freshCand.copy(text = t)
                    } else freshCand
                }
                }
            }
            if (observed != null) {
                // v8.18d 根治"错字风格"话题污染：删除"其他新消息也记档"逻辑——
                // 该逻辑会把 OCR 误读碎片（"化性妮。""比样呢。"）灌进 DeepSeek 对话记忆，
                // 模型上下文被碎片污染 → 把用户问候理解成"在学我打字" → 粘着错字话题。
                // 现在：noteTurn 只记确认回复的 observed（见下方确认流程）；真消息防丢由待回队列负责。
                // 删除后 DeepSeek 上下文干净，只包含确认过的真实对话。
                // v8.17 修复：第一帧就直接回复，去掉"两帧确认"。
                // 原因：默认巡检 6s 一轮，聊天气泡只存在 2~4s，第二帧到来时气泡已消失，
                // 确认永远完不成 → "收到 hi（待确认）"后永远不回。
                // 防自问自答靠 isSelfSent / markReplied，不靠两帧。
                val remainMs = 2500 - (now - lastSendTs)
                if (remainMs >= 1200) {   // v8.18：5s→2.5s（回读防护由 isEchoOfSelfReply 精确承担）
                    Logx.i("发送冷却中（${remainMs / 1000}s）：${observed.text}（保留，稍后继续回）")
                    // v8.18 关键修复：冷却期间**不消费**这条消息——
                    // 从"已见"表移除，下轮重新识别为新消息。
                    // 旧逻辑：登记为已见后遇冷却 → 气泡消失 → 该消息永久丢失（鲸宝装死）。
                    msgSeen.remove(norm(observed.text))
                } else {
                    // v8.18g26：冷却剩 <1.2s 不再保留——0909 实弹"铪面铪紀娇吓呵"在剩 0.9s 时
                    // 被保留，等冷却结束气泡已淡出，OCR 永远读不到 → 挂队列 50s 被超时清理。
                    // 放行走完整流程，等真正点击发送时冷却早已自然结束
                    if (remainMs > 0) Logx.i("冷却将尽（剩${remainMs}ms）直接放行：${observed.text}")
                    pendingMsg = null
                    var target = confirmIncoming(scene, observed, exemptReplySafe = Config.copyExperiment && fromQueueFallback)
                    val tgtJudge = target
                    val jKey0 = tgtJudge?.text?.trim()?.take(40) ?: ""
                    val dupJudge = jKey0.isNotEmpty() && jKey0 == lastLocalJudgeKey &&
                        System.currentTimeMillis() - lastLocalJudgeTs < 8_000L
                    if (tgtJudge != null && !dupJudge && com.skyai.assistant.core.Config.personaChatEnabled) {
                        try {
                            // v8.19g296cg50（用户 11-21 10:30：「节点树的东西你还能认错？」）：
                            //  一次性 dump 节点全属性（text|y|x|h|viewId|desc|子节点数）——
                            //  确认"名字行"在树里有没有可判定的真实标记（viewId/desc/层级），
                            //  有的话就不用靠位置猜；没有则高度+位置是唯一可靠信号。
                            if (System.currentTimeMillis() - lastTreeDumpTs > 8_000L) {
                                lastTreeDumpTs = System.currentTimeMillis()
                                try {
                                    val rx = com.skyai.assistant.acc.SkyAccessibilityService.instance?.readPanelRowsX()
                                    if (!rx.isNullOrEmpty()) {
                                        Logx.i("节点属性DUMP：" + rx.joinToString("；") { r ->
                                            // v8.19g296cg85（用户 11-21 20:59「原话是蝴蝶门上面可以穿墙进去吗」）：
                                            //  DUMP 原来只显示前 10 字，折行消息（h>100）的 text 截断问题
                                            //  无法从日志定位。改成全文输出（不截断），才能看到树节点
                                            //  到底给了多少字、折行第二行在哪个节点里。
                                            "${r.text}|y${r.y}|x${r.x}|h${r.h}|w${r.w}|k${r.kids}"
                                        })
                                    }
                                } catch (_: Throwable) {}
                            }
                            val rowsJ = treeRowsSnapshot3.ifEmpty {
                                treeRowsSnapshot.map { Triple(it.first, it.second, -1) }
                            }
                            // v8.19g296cg51（审计 P1-1）：**节点高度同源传入**——readPanelRowsX 一次树读
                            //  同时给出 rows 和 heights，激活 LocalJudge 的"名字行=字体小"高度配对
                            //  （cg44 之前是死代码，rowHeights 从未传入）。
                            var hsJ: IntArray? = null
                            val rxJ = try {
                                com.skyai.assistant.acc.SkyAccessibilityService.instance?.readPanelRowsX()
                            } catch (_: Throwable) { null }
                            val rowsJ2 = if (!rxJ.isNullOrEmpty()) {
                                hsJ = rxJ.map { it.h }.toIntArray()
                                rxJ.map { Triple(it.text, it.y, it.x) }
                            } else rowsJ
                            // v8.19g296cg53：**统一分类层**——"哪行是名字/哪行是消息"全工程只判一次。
                            //  旧写法各入口各判一遍，11-21 10:44 快通道漏判 → 把「江临」当消息回。
                            //  约定：""=名字行（判定层跳过）；"我"=自己；"系统"；其余=真实名字。
                            val spkJ = classifyPanelRows(rowsJ2, hsJ)
                            val vd = com.skyai.assistant.core.LocalJudge.judge(
                                rowsJ2, tgtJudge.text, tgtJudge.from, spkJ, hsJ)
                            lastLocalJudgeKey = jKey0
                            lastLocalJudgeTs = System.currentTimeMillis()
                            if (vd != null) {
                                com.skyai.assistant.core.LayerStats.record("分人", vd.ms)
                                val tn = when (vd.tier) {
                                    com.skyai.assistant.core.LocalJudge.TIER_MUST -> "必回"
                                    com.skyai.assistant.core.LocalJudge.TIER_CAN -> "可插话"
                                    else -> "不插"
                                }
                                Logx.i("本地判定(主循环)：$tn｜must=" +
                                    String.format("%.2f", vd.pMust) + " can=" +
                                    String.format("%.2f", vd.pCan) + "｜${vd.ms}ms｜${vd.why}")
                                if (vd.tier == com.skyai.assistant.core.LocalJudge.TIER_SKIP) {
                                    // v8.19g296cg62（运行时自查）：**噪声不计沉默**——
                                    //  占位符「气泡挂起待查」每 8 秒刷一次，日志实弹：
                                    //    11:13:11 不插｜占位符 → 已沉默 4 条
                                    //  把 silentStreak 刷到 4~7 后，真消息一来立刻满足"沉默≥5"
                                    //  → 冷场插话门槛形同虚设（不管该不该接都插）。
                                    val isNoise = vd.why.contains("占位符") || vd.why.contains("碎片") ||
                                        vd.why.contains("名字残片")
                                    if (isNoise) {
                                        // v8.19g296cg163：占位符被拒 → 8 秒内别再造。
                                        //  今天日志：兜底 69 次、占位候选 74 次、判定"不插"42 次，
                                        //  每轮白跑 1.5 秒（气泡一直挂着就一直空转）。
                                        if (vd.why.contains("占位符")) lastPlaceholderRejectTs = System.currentTimeMillis()
                                        Logx.i("→ 不计沉默（${vd.why}）")
                                        target = null
                                    } else {
                                        silentStreak++
                                        // v8.19g296cg56（用户 11-16 11:15 实弹「好无语」must=0.07 被判死）：
                                        // **冷场插话**——can 档实机恒 0.00（训练 can 900 道 vs must 2703，
                                        //  线性头学不出分布），吐槽/感叹/接话茬这类全靠 can 档，
                                        //  can 死 = 一桌子人聊天它全程哑巴（用户原话"那不就成哑巴了"）。
                                        //  规则：已沉默 ≥5 条 + 模型没明确拒绝（must ≥0.03）→ 插一句短的。
                                        if (silentStreak >= 5 && vd.pMust >= 0.03f) {
                                            Logx.i("→ 主循环冷场插话（沉默 $silentStreak 条，must=" +
                                                String.format("%.2f", vd.pMust) + "）")
                                            silentStreak = 0
                                        } else {
                                            Logx.i("→ 主循环不接（已沉默 $silentStreak 条）")
                                            target = null
                                        }
                                    }
                                } else if (vd.tier == com.skyai.assistant.core.LocalJudge.TIER_CAN) {
                                    // v8.19g296cg90（用户 11-21 21:36 怒令）：8秒/90秒冷却全是脑残设计，删！
                                    // 判定只有一条规则：≥2 人走模型，模型说插就插——不加任何时间冷却分支。
                                    silentStreak = 0
                                    Logx.i("→ 主循环插一句（模型判定，当场回）")
                                } else {
                                    silentStreak = 0
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                    var skipJudgeForCopy = false
                    if (target != null && Config.copyExperiment) {
                        // v8.19g295d：**实验模式——聊天文本只取节点树**（用户 2026-10-30 01:42：
                        //   "ocr 暂时关闭，两条链冲突"）。OCR 行只当触发器（定位气泡点击点），
                        //   回复文本一律来自面板节点树解析；面板无新消息 → 本条丢弃不回。
                        val ocrText0 = target.text
                        // v8.19g296b：点击点四级定位——03:32 实测「叭单呱啦」来自连拍择众
                        //   （yNorm=-1 且行匹配失败）→ 无点击点 → 跳过不回。
                        //   第 4 级兜底 = YOLO chat_text/bubble 框（气泡位置，conf≥0.5）。
                        // v8.19g296c：**点击点用 YOLO 实时框优先**（用户 2026-10-30 03:43：
                        //   "我喜欢你呀"气泡在移动，OCR 读到坐标 → 处理链 1~2s 延迟 → 点空了）。
                        //   YOLO 框每轮刷新 = 当前真实位置；OCR 行坐标只是 YOLO 没检出时的备用。
                        val yoloBubble = scene.targets.firstOrNull {
                            (it.name == "chat_text" || it.name == "bubble") && it.conf >= 0.5
                        }
                        val exactRow = lastReadRows.firstOrNull { norm(it.first) == norm(ocrText0) }
                        val containRow = lastReadRows.firstOrNull {
                            val nr = norm(it.first)
                            nr.isNotEmpty() && (nr.contains(norm(ocrText0)) || norm(ocrText0).contains(nr))
                        }
                        val nearRow = target.yNorm.takeIf { it > 0 }?.let { yn ->
                            lastReadRows.filter { kotlin.math.abs(it.second - yn) <= 80 }
                                .minByOrNull { kotlin.math.abs(it.second - yn) }
                        }
                        val tapX: Int
                        val tapY: Int
                        when {
                            exactRow != null -> { tapX = exactRow.third; tapY = exactRow.second }
                            containRow != null -> { tapX = containRow.third; tapY = containRow.second }
                            nearRow != null -> { tapX = nearRow.third; tapY = nearRow.second }
                            yoloBubble != null -> { tapX = yoloBubble.p.x; tapY = yoloBubble.p.y }
                            else -> { tapX = -1; tapY = -1 }
                        }
                        // v8.19g296cf4：占位串查树失败节流——「气泡挂起待查」点不到时
                        //  每 2~3s 刷一次日志（01:08:40~59 实弹 9 次），降为 10s 一次。
                        val _phNow = System.currentTimeMillis()
                        val _phQuiet = _phNow - placeholderQueryLogTs < 10_000
                        if (tapX <= 0 && !_phQuiet) placeholderQueryLogTs = _phNow
                        // v8.19g296ccn：8s 查树抑制删除（巡检 0.2s 后纯多余）——点击节流
                        //  靠「2s 面板窗口 + 3 次无果门槛」≈2.6s 一次，天然限速。
                        val panelMsg = if (tapX > 0)
                            fetchPanelNewMessage(scene, tapX, tapY, ocrText0,
                                tapAllowed = (!candidateWasBlocked || syntheticBubbleCand || residualForceTap),
                                bubblePersistMs = bubblePersistNow)
                        else {
                            if (!_phQuiet) Logx.i(" 树源：找不到「${ocrText0.take(8)}」的点击点 → 挂起（10s 后再试）")
                            null
                        }
                        if (panelMsg != null) {
                            stuckNoResultCount = 0   // v8.19g296cg37：查树成功 → 无果计数清零
                            skipJudgeForCopy = true
                            Logx.ok(" 节点树消息：${panelMsg.from}: ${panelMsg.text}（跳过传话层）")
                            target = panelMsg
                        } else {
                            // v8.19g296：**面板无未回复条目 → 不回**（用户 2026-10-30 03:22 拍板：
                            //   实验模式文本 100% 来自节点树，不用 OCR 文本、不跑传话层）。
                            //   注意这与 g295e 的"丢弃"不同：isReplied 修正后，走到这里 = 面板里
                            //   的条目全部回复过 = 确实没有要回的，丢弃是正确行为。
                            Logx.i(" 面板无未回复条目 → 本条不回（文本只来自节点树）")
                            // v8.19g296ccn：**已回过/自己发的变体不保活**——它们查树无果是因为
                            //  "已经回过了"，入队保活只会每 16 秒循环空转刷「面板无未回复条目」
                            //  （12:26/19:34 实弹：已回变体循环 8 次才被全局清空兜走）。
                            //  真正没回过的新消息（isReplied=false）照旧入队保活不丢。
                            val alreadyHandled = isReplied(ocrText0) || isSelfSent(ocrText0) ||
                                isRecentRepliedVariant(ocrText0)
                            if (alreadyHandled) {
                                Logx.i(" 已回过/自己发的变体 → 查树无果直接丢弃（不保活）")
                                msgSeen[norm(ocrText0)] = System.currentTimeMillis()
                                target = null
                            } else if (!fromQueueFallback) {
                                // v8.19g296cef：**树源直回**（用户 2026-11-12 23:43 实测「好多话不回」）——
                                //  面板没打开时 fetchPanelNewMessage 恒为 null，原逻辑把每条树消息
                                //  都判成"不用回"（日志满屏"面板无未回复条目"）。
                                //  树已是文本主源 → 有新文本且没回过，直接走快通道，不依赖点气泡。
                                Logx.ok(" 🌲 树源直回（面板无条目）：${ocrText0.take(20)}")
                                val fromQ = try { speakerOfRow3(lastReadRows, ocrText0) } catch (_: Throwable) { "" }
                                msgSeen[norm(ocrText0)] = System.currentTimeMillis()
                                Thread { doQuickReply(ocrText0, fromQ.ifBlank { "未知" }) }.start()
                                target = null
                            } else {
                                if (true) {
                                    // v8.19g296ces：**OCR 垃圾不入队**（OCR 不参与回复的铁律）——
                                    //  实弹 00:33：4 条 OCR 乱码（L是焑D好電k 等）卡住队列 30+ 轮，
                                    //  树里正确的「早上好呀」一直发不出去。入队前必须能在树里找到。
                                    if (isTextInTree(ocrText0) && pendingQueue.putIfAbsent(norm(ocrText0),
                                            System.currentTimeMillis() to ocrText0) == null) {
                                        Logx.i(" 已入队保活：「${ocrText0.take(14)}」（等下次面板读取补答）")
                                    }
                                }
                                // v8.19g296cb2：**评估无果计数**——同一候选连续 5 轮查树都没回成
                                //（树一直空/一直没它的行）→ 放弃，防"队列卡死→兜底被锁→死循环"
                                val ec = (pendingEvalCount[norm(ocrText0)] ?: 0) + 1
                                pendingEvalCount[norm(ocrText0)] = ec
                                if (ec >= 5) {
                                    pendingQueue.remove(norm(ocrText0))
                                    pendingEvalCount.remove(norm(ocrText0))
                                    Logx.i(" 队列放弃：「${ocrText0.take(14)}」连续 $ec 次评估无果（树里始终没有）")
                                }
                                // v8.19g296cc6：全局无果计数——合并 key 不稳定，per-key 到不了 5。
                                //  连续 8 次查树无果且队列非空 → 整队清空（树读不到，等再久也没用）。
                                //  已回过/自己发的变体（alreadyHandled）不计入——它们不是"没回成"。
                                globalNoResultCount += 1
                                if (globalNoResultCount >= 8 && pendingQueue.isNotEmpty()) {
                                    Logx.i(" 队列整体放弃：连续 $globalNoResultCount 次评估无果（树里始终没有）→ 清空 ${pendingQueue.size} 条")
                                    pendingQueue.clear()
                                    pendingEvalCount.clear()
                                    globalNoResultCount = 0
                                }
                            }
                            msgSeen[norm(ocrText0)] = System.currentTimeMillis()
                            target = null
                        }
                    }
                    if (target != null && shouldSkipAsThirdParty(target.from, target.text)) {
                        // v8.19g296cdm：分析人判定不该接（自己说过的/玩家间对话）→ 丢弃不回
                        markReplied(target.text)
                        target = null
                    }
                    // v8.19g296cg14：**同文本互斥**——快通道已接手就不再重复回
                    //  （实弹 00:13:20：主循环+快通道各发一次 LLM，两条回复都出去了）
                    if (target != null && !claimText(norm(target.text))) {
                        Logx.i(" 主循环让位：同一句已在处理中（${target.text.take(12)}）")
                        target = null
                    }
                    if (target != null) {
                        globalNoResultCount = 0   // v8.19g296cc6：查树命中 → 全局无果计数清零
                        // v8.19g296cg155（用户 12-01「我的名字很多时候会自己变」）：
                        //  **删除"学会自己的名字"**。它把对方消息里「你」前面的 2~3 个字当成我的名字
                        //  自动写进设置（实弹：「都怪你非得跟我聊天」→ 名字变成「都怪」，
                        //  然后星图中心节点、人设界面全变成「都怪」）。
                        //  名字现在只由用户在人设界面手填决定。
                        // v8.19g129：改用 dequeueReplied —— 原 remove(norm(target.text)) 会因
                        // "入队是本帧读法、target 是上一帧读法"的 OCR 抖动而删不掉（见函数注释）
                        dequeueReplied(target.text)
                        Logx.i("收到消息 → ${target.from}: ${target.text}")
                        // v8.19g296cep：树里读到的名字一律进人像记忆
                        rememberName(target.from)
                        // v8.19g214 的「名字关联」（from 缺失时找消息上方 ≤120‰ 的已知名字回填）
                        // v8.19g296cg151（用户 12-01「彻底解决不能有聊天混乱」）：**整段删除**。
                        //  它又是一处按位置猜：头顶元素的位置是滞后的，上方 120‰ 内"最近的已知名字"
                        //  经常是另一个玩家——「芝麻开门」被归给小鱼、「中午好」被归给小号都是这类。
                        //  from 没有确定证据（面板「内容 - 名字」后缀）就是未知：不建档、不落盘。
                        val effFrom = target.from
                        Logx.i("人像归属输入: from=$effFrom outfit=${target.outfit.ifBlank { "(空)" }}")
                        // v8.19g296cg72：**统一清洗**——原来只有 isLikelyNotName 一道闸，
                        //  拦不住「啥 - 陌生人」（整条带后缀）、「唉」（1 字）、emoji、「玩家账号：对，行」（UI 文本）。
                        // v8.19g296cg107（用户 11-30）：**只认已登记名字**——
                        //  effFrom 是推导值，可能退化成整句聊天；只有名字图层/上线提示学到的
                        //  （knownPlayerNames / NameLearner）才算真名字，否则按"未知"不建人像。
                        // v8.19g296cg151（用户 12-01「关闭分人识别不影响人像记忆的记录吧」）：
                        //  **归属不再受"分人识别"开关控制**——开关管的是"要不要插话"的推测；
                        //  面板「内容 - 名字」是系统写的事实，关着开关照样记。
                        //  同时名字还要**不像句子**：旧版本已经把「你好像有那个人格分裂」建成了卡，
                        //  它在 NameLearner.isName 里永远为真，这道闸保证它不再认领任何话。
                        val cleanFrom = run {
                            val cf = cleanNameForMemory(effFrom)
                            if (cf == null || looksLikeSentence(cf) || !isPlausibleName(cf) ||
                                (cf !in knownPlayerNames && !NameLearner.isName(cf))
                            ) "未知" else cf
                        }
                        // v8.19g296cg160（用户 12-01「为什么聊这么久人像记忆上面都没有加」）：
                        //  诊断实锤：这版游戏面板**不渲染「内容 - 名字」**（树里 3 行、0 条带名字），
                        //  100% 的名字来源根本不存在 → 人像永远空白（示例玩家全空就是这个）。
                        //  唯一还能保证不出错的推断是**排除法**：场上只有"我 + 1 个人"时，
                        //  不是我说的话就只能是那个人说的（CrowdState.confidentTwo）。
                        //  多人（≥3）排除法不成立 → 仍然记"未知"，宁可空着也不认错。
                        val resolvedFrom = if (cleanFrom != "未知") cleanFrom else {
                            try {
                                // ① v8.19g296cg167：几何归属（气泡在名字标签下方 ~90‰、水平对齐）
                                val geo = nameByGeometry(target.text)
                                if (geo.isNotEmpty()) {
                                    Logx.i(" 归属几何：气泡↔名字标签 → 「$geo」")
                                    geo
                                } else {
                                    // ② 兜底：场上只有我 + 1 人时，排除法
                                    val only = singleOtherName()
                                    if (only != null && com.skyai.assistant.core.CrowdState.confidentTwo()) {
                                        Logx.i(" 归属排除法：场上仅 1 人 → 「$only」")
                                        only
                                    } else "未知"
                                }
                            } catch (_: Throwable) { "未知" }
                        }
                        lastMsgFrom = resolvedFrom
                        val person = PersonaMemory.identify(target.outfit, resolvedFrom)
                        if (person != null) {
                            currentPersonId = person.id
                            PersonaMemory.recordChat(person.id, false, target.text)
                            // v8.19g296cg145（用户 11-30「记忆读取」）：**对方说话时**用本地 BGE 向量
                            //  在TA自己的档案里找相关的几条，只把这几条塞进提示词。
                            //  这里处理的一定是对方的消息——鲸宝自己发的话不走这条路径，不会触发检索。
                            recallHint = try {
                                if (com.skyai.assistant.core.Config.memoryRecall) {
                                    MemoryRetriever.retrieve(person, target.text).text
                                } else null
                            } catch (t: Throwable) {
                                Logx.err("记忆读取异常：${t.message}")
                                null
                            }
                        } else {
                            currentPersonId = null
                            recallHint = null
                            Logx.i("该消息无法识别归属（无昵称且无衣服特征），不关联人像记忆")
                        }
                        markReplied(target.text)

                        val repeatN = repeatRequestCount(target.text)
                        val ctx = appCtx ?: return
                        if (repeatN > 1) Logx.ok("检测到重复指令：连续输出 $repeatN 条")
                        for (i in 0 until repeatN) {
                            var baseText = if (repeatN > 1)
                                "${target.text}（这是第 ${i + 1}/${repeatN} 条，内容与之前的不同）"
                            else target.text
                            var cleanText = target.text   // 纠错后的纯净文本（入 history 用，不带括号注解）
                            // v8.18g83：judge() 返回可空——熔断期间返回 null（跳过传话层，原样进回复 AI）
                            // v8.19g295：复制实验拿到原文时同样跳过传话层（原文已确定性）
                            var speakerFrom = target.from
                            // v8.19g296cg160：人像归属用排除法算出名字时，**回复/历史也用同一个名字**
                            //  （否则历史里仍是裸文本，模型分不清 A/B，A 的生日就答给了 B）
                            if (resolvedFrom != "未知" && (speakerFrom.isBlank() || speakerFrom == "未知" ||
                                    speakerFrom == "玩家" || speakerFrom == "在场玩家")
                            ) speakerFrom = resolvedFrom
                            val verdict = if (Config.judgeEnabled && !skipJudgeForCopy)
                                com.skyai.assistant.net.ChatJudge.judge(
                                    target.text,
                                    DeepSeekClient.recentHistoryTexts(8),
                                    scene.scene,
                                    judgeReads,
                                    // v8.19g283：把我自己刚说过的话也给它 —— AI 才能从候选里排掉
                                    // "其实是我说的那句"（用户 2026-10-23 的四联拍场景）
                                    Config.selfSent.takeLast(5)
                                ) else null
                            if (verdict == null) {
                                Logx.i(if (skipJudgeForCopy) " 复制原文可信，跳过传话层：${target.text}"
                                       else " 传话层熔断中，跳过：${target.text}")
                            } else {
                                val v = verdict
                                // v8.19g265：人称保险丝作废 = 原文人称可疑（很可能读乱）→
                                // 不拿未纠错的原文硬回，改成"不回"（答错话比不回更伤）
                                if (v.pronounBroken && !isGreetingText(target.text)) {
                                    rescuedGarbled[norm(target.text)] = System.currentTimeMillis()
                                    Logx.i(" 不回（人称可疑·保险丝作废）：${target.text}")
                                    continue
                                }
                                if (v.garbage && !isGreetingText(target.text)) {
                                    Logx.i(" 不回（传话层判垃圾）：${target.text}")
                                    continue
                                }
                                if (v.garbage) {
                                    // v8.18g114：寒暄白名单命中——正常寒暄被传话层误判垃圾
                                    //（0112 实弹：玩家B回「好哦」被判垃圾漏回），强制放行走回复流程
                                    Logx.i(" 寒暄白名单命中（传话层误判垃圾，强制回复）：${target.text}")
                                }
                                if (v.fixed.isNotBlank()) {
                                    cleanText = v.fixed
                                    baseText = if (repeatN > 1)
                                        "${v.fixed}（这是第 ${i + 1}/${repeatN} 条，内容与之前的不同）"
                                    else v.fixed
                                }
                                if (v.speaker != "未知") speakerFrom = v.speaker
                            }
                            val prompt = baseText
                            // 场景元素只在对方问位置/旁边这类问题时才注入回复，避免莫名其妙提“云野大门”
                            val askWhere = Regex("(哪|哪里|在哪|哪儿|旁边|周围|附近|边上|什么图|什么地图|位置|门口|大门|地方|有什么|看到什么|看见了什么|什么东西|什么人|有谁|有人吗|危险|蜡烛|先祖|冥龙|皮皮虾|石凳|光翼|玩家)")
                                .containsMatchIn(target.text)
                            // v8.17z2：地图名只在"问位置/问路线"时注入（收窄触发 + 防抖 mapStable）
                            val askMap = Regex("(在哪|什么图|这是哪|哪儿|什么地图|位置|我们在哪|怎么去|怎么走|传送|怎么回)")
                                .containsMatchIn(target.text)
                            var hint = buildSceneHint(scene, includeScene = askWhere, askMap = askMap)
                            lastCachedHint = hint   // v8.19g296ccz：供独立快通道取用
                            // v8.19g296cdo：客观原文一并交给 AI（谁在跟谁说由它判断）
                            val panelCtx0 = panelContextForAi()
                            if (panelCtx0.isNotBlank()) {
                                // v8.19g296cg65：**明确这是旁证不是对话记录**——
                                //  真时间线在聊天记录里；这里只帮模型确认"屏幕上这几句是谁说的"。
                                hint += "\n\n【屏幕上最后几句（只作说话人对照；对话顺序以聊天记录为准）】\n" + panelCtx0
                            }
                            // v8.17u：泛问候（你好/在吗）不注入人像——否则模型会拿着"当前对象=豆豆"
                            // 主动猜"是豆豆吧"，把普通打招呼搞成乱认人
                            val isGreeting = Regex("^(你好|你好呀|你好啊|嗨|哈喽|哈啰|hello|hi|在吗|在么|有人吗|在不在|嗨喽)[~!！。.？?]*$")
                                .containsMatchIn(target.text.trim())
                            // v8.17x(E)：对方重复同一句≥3次或发乱码 = 卡了/异常，简短问一句确认，别继续接话题（否则陷入死循环）
                            val abnormal = isSpamLoop(prompt) || isGarbled(prompt)
                            // v8.19g296bx：实验模式不粘注解——树文本零错字，"乱码"是 OCR 侧
                            // 读到的变体，粘了注解模型会反复问"你卡了吗"（02:27 实弹）
                            var effPrompt = if (abnormal && !Config.copyExperiment) "$prompt（对方可能卡了或状态异常，简短问一句确认即可，别继续接话题）" else prompt
                            // v8.17y(OCR纠错)：形近字读错时生成"疑似原意"候选，交给模型按最通顺的理解回（"爬上来了"不被当成"采了东西"）
                            val fixCands = ocrFixCandidates(prompt)
                            if (fixCands.isNotEmpty()) {
                                effPrompt = "$effPrompt（注意：OCR 可能读错字，疑似原意是【${fixCands.joinToString("、")}】，你按最通顺的那个理解再回）"
                            }
                            // v8.17y(否定检测)：对方说"不是哦/不对/错了"= 在纠正你，必须跳出原逻辑重新确认
                            if (isNegation(prompt)) {
                                effPrompt = "$effPrompt（对方在否定/纠正你，你上一句肯定理解错了，立刻承认并重新确认，别坚持原判断）"
                            }
                            // v8.18g2：兜底放行的疑似乱读不进模型——随机短回引导重发，防"错字"吐槽
                            // v8.18g49：话术池随机（没看懂诶？/？）+ 30s 节流——30s 内再次触发乱读救回则静默不发
                            val wasRescued = rescuedGarbled.remove(norm(target.text))?.let {
                                System.currentTimeMillis() - it < 60_000L
                            } == true
                            var answer: String? = null
                            if (wasRescued) {
                                // v8.18g86：乱读救回时复用正常路径的传话层结果（verdict 在本轮已调用过，
                                // 不重复调用）——语义层判正常（已还原）→ 进模型正常回复，不再固定话术
                                //（0110 实锤："天不天暮土"3 击走了固定话术"等等我没看懂"，
                                // 传话层明明补全了"去不去暮土"）
                                var rescuedFallback = true
                                val v = verdict
                                // v8.19g283：**AI 挑的主体优先**（用户 2026-10-23：让传话层也做判断）——
                                // 传话层同时看到「多帧候选 ×帧数 + 最近对话 + 我刚说过的话」，让它挑
                                // "对方真正刚说的那一句"，能一次性排掉：自己的话、单字碎片、旧残影。
                                // 本地择众仍保留（快 + 确定性）→ 这里是**第二道**，AI 挂了自动回退 ✓
                                // 多重保障：AI 万一选了自己说过的话，下面 isSelfSent 还会再拦一次。
                                val chosen = v?.selected
                                    ?.takeIf { it.isNotBlank() && !isSelfSent(it) }
                                    ?: target.text
                                if (chosen != target.text) {
                                    Logx.i(" AI 改选主体：「${target.text}」→「$chosen」")
                                }
                                // v8.19g193：**还原结果必须与原文"字面像"才允许当消息用**（用户 2026-09-22 定夺）——
                                // 实测 16:32「力卫不」（3 字乱码）被传话层猜成「你为什么不」（5 字），
                                // AI 于是认真回了"为什么不啥？你话说一半" —— 用户看到的是
                                // **在回一句根本不存在的话**（他压根没说过）。
                                // 判据：`lcsRatio(原文, 还原结果) >= 0.4`（至少四成字符对得上）。
                                // · 像的：`你叫什么名学呀 → 你叫什么名字呀`（≈0.85）⇒ 正常救回 ✓
                                // · 不像的：`力卫不 → 你为什么不`（≈0.2）⇒ **直接沉默** ✗
                                // **沉默的含义**：既不进模型、也不回"没看懂"（用户原话：这本就是句垃圾，
                                // 别再用一句话去制造噪音）—— 因为它很可能只是屏幕残影，对方根本没说过。
                                // v8.19g281：**多帧票选得到的补全，豁免下面这条"字面像"检查** ——
                                // 该检查的本意是防"从垃圾凭空编话"（力卫不 → 你为什么不，相似 0.2）；
                                // 但「你没心过 → 你怎么知道？」相似也只有 0.2，却恰恰是**正确还原**
                                // （另 3 帧读的就是"你怎么知道"）。不放行的话，改 prompt 等于白改 ✗
                                val vFixed = v?.fixed.orEmpty()
                                val fixedFromVotes = vFixed.isNotBlank() && judgeReads.any { r ->
                                    val bare = r.substringBefore("×")
                                    val cnt = r.substringAfter("×", "1").toIntOrNull() ?: 1
                                    cnt >= 2 && lcsRatio(norm(bare), norm(vFixed)) >= 0.7f
                                }
                                // v8.19g283：基准改用 chosen —— AI 改选主体后，原文就不再是 target.text 了
                                if (v != null && !v.garbage && v.fixed.isNotBlank() &&
                                    !fixedFromVotes && lcsRatio(norm(chosen), norm(v.fixed)) < 0.4f) {
                                    Logx.i(" 沉默（还原与原文字面差太远，判垃圾不回）：$chosen → 猜测=${v.fixed}")
                                    continue
                                }
                                if (v != null && !v.garbage && v.fixed.isNotBlank()) {
                                    rescuedFallback = false
                                    cleanText = v.fixed
                                    speakerFrom = v.speaker
                                    effPrompt = v.fixed   // 基于还原文本回复，不带 abnormal 注解
                                    Logx.i(" 乱读救回但传话层还原成功 → 进模型正常回复：${v.fixed}")
                                } else if (v != null && !v.garbage && v.selected.isNotBlank() && chosen != target.text) {
                                    // v8.19g283：AI 改选了主体但没给补全（说明它认为别的那条原文就通顺）
                                    rescuedFallback = false
                                    cleanText = chosen
                                    speakerFrom = v.speaker
                                    effPrompt = chosen
                                    Logx.i(" AI 选定主体（无补全）→ 直接使用：$chosen")
                                }
                                if (rescuedFallback) {
                                    val nowMs = System.currentTimeMillis()
                                    if (nowMs - lastRescueReplyTs < RESCUE_REPLY_GAP_MS) {
                                        Logx.i(" 乱读救回 30s 内再次触发，静默不发：${target.text}")
                                        continue
                                    }
                                    lastRescueReplyTs = nowMs
                                    answer = RESCUE_REPLY_TEXTS.random()
                                    Logx.i("疑似乱读兜底放行 → 随机短回「$answer」（不进模型）：${target.text}")
                                }
                            }
                            if (answer == null) {
                                answer = try {
                                    DeepSeekClient.reply(effPrompt, hint, if (isGreeting) null else buildPersonHint(), speakerFrom, rawText = cleanText)
                                } catch (e: Exception) {
                                    Logx.err("DeepSeek 回复失败：${e.message}（请检查设置里的 DeepSeek Key、Base URL 与网络）")
                                    ""
                                }
                            }
                            if (answer.isNullOrBlank()) {
                                answer = try {
                                    DeepSeekClient.reply(prompt, hint, null, target.from)
                                } catch (e: Exception) {
                                    Logx.err("DeepSeek 重试失败：${e.message}（请检查设置里的 DeepSeek Key、Base URL 与网络）")
                                    ""
                                }
                            }
                            if (answer != null && answer.contains("[SKIP]", ignoreCase = true)) {
                                Logx.i(" AI 判断这次不接（[SKIP]）：${target.text.take(12)}")
                                markReplied(target.text)
                                return
                            }
                            if (answer.isNullOrBlank()) {
                                Logx.err("回复为空，放弃本次")
                                if (repeatN > 1) continue else return
                            }
                            // v8.17x(G+H)：回复后处理——若回复里冒出对方没提过的动作词/其他地图名，重生成一次
                            val bad = answerViolates(answer, prompt)
                            if (bad != null) {
                                Logx.i(" 检测到编造/地图漂移「$bad」，重生成")
                                val retry = try {
                                    DeepSeekClient.reply(
                                        "$prompt（严格禁止提到“$bad”，只围绕对方刚说的这句回）",
                                        hint, null, target.from
                                    )
                                } catch (e: Exception) { "" }
                                if (retry.isNotBlank() && answerViolates(retry, prompt) == null) answer = retry
                            }
                            // v8.18g3 错字字眼防线（最后一道）：输入是 OCR 缝合乱读时 DeepSeek 爱吐槽
                            // "打错字/自创错字/说胡话"（0907 实弹 2 次），伤人且无意义——重生成一次要求
                            // 换成礼貌请对方重说；仍含刺激词则直接用固定话术
                            if (listOf("错字", "胡话", "乱码", "自创", "看不懂", "啥玩意").any { answer?.contains(it) == true }) {
                                Logx.i(" 回复含错字类字眼，重生成：$answer")
                                val retry2 = try {
                                    DeepSeekClient.reply(
                                        "$prompt（不要评价对方打字/错字，如果没看懂就礼貌请对方再说一遍，否则正常友好回应）",
                                        hint, null, target.from
                                    )
                                } catch (e: Exception) { "" }
                                answer = if (retry2.isNotBlank() &&
                                    !listOf("错字", "胡话", "乱码", "自创", "看不懂", "啥玩意").any { retry2.contains(it) }
                                ) retry2 else "没看懂，可以再说一遍吗？"
                            }
                            // 发送前先起冷却：发送失败/乱码回读也能挡住高频自答（v8.17c）
                            val finalAnswer = answer ?: ""
                            // v8.19g296cf3：**这一轮实际发出去的文本**——润色后可能和
                            //  finalAnswer 不同；下面每一处「自己说过什么」的登记都必须用它，
                            //  否则树里读到润色版认不出是自己（00:44 已出过一次事故）。
                            var actualOut = finalAnswer
                            lastSendTs = System.currentTimeMillis()
                            // v8.19g188：**同内容 120s 内不重复发送**（用户拍板修重复）——
                            // 实测「子吧」14:50:46/14:51:00、「就是随便玩玩的号啦，没那么讲究」
                            // 15:05:38/15:07:17（隔 99 秒原样重发）。发送前的状态登记照旧，
                            // 只把"真正发出去"这一步挡住。
                            if (alreadySentRecently(finalAnswer)) {
                                // v8.19g296cf3：跳过发送时**不能读 lastActualSent**——那还是上一轮
                                //  的文本，会把毫不相干的话登记成"我刚说过的"（→ 对方真说这句时被吞）。
                                Logx.i(" 跳过重复发送（120s 内已发过同内容）：$finalAnswer")
                            } else {
                                TemplateCoordinator.sendChat(finalAnswer, ctx)
                                actualOut = TemplateCoordinator.lastActualSent.ifBlank { finalAnswer }
                                markSent(actualOut)
                            }
                            markSelfSent(actualOut)
                            try { DeepSeekClient.replaceLastAssistant(actualOut) } catch (_: Throwable) {}
                            markReplied(actualOut)
                            recordSelfReply(actualOut)   // v8.18g62：残影判定数据源（自己发的回复，润色后）
                            // v8.19g129：**删除**了原 `pendingQueue.remove(norm(finalAnswer))`。
                            // 那行拿"自己回复的内容"去删"对方消息"的队列 key，永远删不掉（写错对象）。
                            // 正确的出队已在收到消息时由 dequeueReplied(target.text) 完成，此处不再需要。
                            markOwnMessageSeen(actualOut)   // v8.17s：登记自己发的（润色后）→ 读回不算新消息
                            // v8.19g296bw：**树原文也要标已回复**——此前只标 finalAnswer（鲸宝的
                            // 回答），树里的原文行永远"未回"→ 边界FIFO 每轮把同一行重新捞出
                            // 反复回答（02:27 实弹：こんにちは 被答了 3 遍）。发送失败时本行
                            // 不会执行（sendChat 内部自己处理），保住重试语义。
                            markReplied(target.text)
                            // v8.19g296ccg：**链式查树调度**——发送链 ~4s 走完后强制巡检一次，
                            //  队列/树里还有未回消息就立刻接着答，不再等 30s 兜底冷却。
                            chainCheckAtTs = System.currentTimeMillis() + 1_300L   // v8.19g296ccg：4.5s → 1.3s（用户 00:56 指定）
                            // v8.19g287：回复已发出 ⇒ 本轮合并吞掉的 older 语义已被覆盖 → 现在才出队。
                            //（不能在合并时就出队：合并文本可能被屏幕确认链丢弃，出队=消息永久丢失）
                            if (pendingMergedKeys.isNotEmpty()) {
                                val n = pendingMergedKeys.size
                                pendingMergedKeys.forEach { pendingQueue.remove(it) }
                                pendingMergedKeys.clear()
                                Logx.i(" 合并条目已随回复出队：$n 条")
                            }
                            lastReplyText = actualOut
                            lastReplyTextTs = System.currentTimeMillis()
                            // v8.18c 碎片轰炸节流计数：回复内容是"看不懂"类 → 累计；30s 内 ≥2 次静默 60s
                            if (listOf("乱码", "看不懂", "没看懂", "啥玩意", "啥啊").any { answer.contains(it) }) {
                                val nowG = System.currentTimeMillis()
                                gibberishReplyCount = if (nowG - gibberishReplyTs < 30_000) gibberishReplyCount + 1 else 1
                                gibberishReplyTs = nowG
                                if (gibberishReplyCount >= 2) {
                                    gibberishMuteUntil = nowG + 60_000
                                    gibberishReplyCount = 0
                                    Logx.ai(" 碎片轰炸节流：连续看不懂类回复，静默 60s")
                                }
                            }
                            currentPersonId?.let { PersonaMemory.recordChat(it, true, answer) }
                            IntentEngine.noteReplySent()   // 供陪聊空闲判定：这算一次真实发言
                            if (i < repeatN - 1) sleep(6000)
                        }
                        // 发送后画面已变化，本轮不再做点击
                        return
                    }
                }
            } else {
                pendingMsg = null
            }
        }

        markPhase("判定链")
        // ③.5 v8.19g133 主动搭话：没人说话 + 旁边有人 + 安静够久 → 主动开口（活人感）
        // 位置有意放在 ③ 之后：③ 里若有消息要回会直接 return，走不到这里，
        // 所以"对方正在等我回"的情况天然不会搭话 —— **绝不打断正在进行的对话**。
        // v8.19g296ccl：**搭话判断挪后台线程**——proactiveAnswer 内部是同步 LLM 调用
        //  （DeepSeek 15 秒级网络），同步跑每 60s 把主循环卡死一次（12:26 主手机实弹：
        //  「上一轮耗时 16294ms」×4，节奏与陪聊空闲 60s 完全同步）。判断+搭话整体后台跑。
        if (Config.autoChat && !proactiveBusy.compareAndSet(false, true)) {
            // 上一次搭话判断还在后台跑，跳过本轮
        } else if (Config.autoChat) {
            val sceneSnap = scene
            Thread {
                try {
                    val talk = try { proactiveAnswer(sceneSnap) } catch (_: Throwable) { null }
                    if (talk.isNullOrBlank()) return@Thread
                    val c = appCtx ?: return@Thread
                    val started = TemplateCoordinator.sendChat(talk, c)
                    // v8.19g185：**主动搭话也进残影库** —— 此前只有"被动回复"记录残影，
                    // 主动说的话（含跟随旁白"好，跟着呢"）在屏幕上滞留被连拍重复读到时，
                    // 残影判定认不出来 ⇒ 票数压过对方真消息。
                    if (started) {
                        recordSelfReply(talk)
                        // v8.19g296cc9：**主动搭话必须进 recentSentNorms**——isSelfSent 的片段
                        // 识别源是 markSent 填充的最近 3 句；只调 recordSelfReply（60s 残影库，
                        // 且边界FIFO 不查它）导致树里自己刚说的话认不出 → 自己回复自己
                        //（小米机 21:37 实弹：主动搭话「看啥呀，6464是什么」→ 气泡挂兜底查树
                        //  → 边界FIFO 捞到这句 → 回「啊？我没懂」→ 死循环）。
                        markSent(TemplateCoordinator.lastActualSent.ifBlank { talk })
                        markSelfSent(TemplateCoordinator.lastActualSent.ifBlank { talk })
                        // v8.19g296ccd：搭话无回应退避记账——先判"这轮搭话前对方回过没"，
                        // 再记本次搭话时间。回应过 → 冷却清零；没回应 → 5 分钟起、×2 递增。
                        val gotReplyBefore = lastProactiveTs > 0 && lastMsgRecvTs >= lastProactiveTs
                        proactiveNoReplyBackoffMs = if (gotReplyBefore) 0L
                            else minOf(if (proactiveNoReplyBackoffMs <= 0L) 300_000L
                                       else proactiveNoReplyBackoffMs * 2L, 1_800_000L)
                        lastProactiveTs = nowMs
                    }
                    // 如实记：sendChat 是异步的，started=true 只代表"流程已启动"，真正的成败由
                    // TemplateCoordinator 的结论行（✅ 发送成功 / ❌ 发送失败）给出。
                    Logx.i(" 主动搭话${if (started) "（已发起）" else "（发起失败）"}：$talk")
                    if (started) {
                        val nowMs2 = System.currentTimeMillis()
                        lastSendTs = nowMs2            // 我说话了 → 安静计时起点自动刷新（见 maxOf 注释）
                        markSelfSent(talk)
                        markOwnMessageSeen(talk)        // 自己的话被 OCR 读回时不算新消息
                        lastReplyText = talk
                        lastReplyTextTs = nowMs2
                        IntentEngine.noteReplySent()
                    }
                } finally {
                    proactiveBusy.set(false)
                }
            }.start()
        }

        markPhase("④行为执行")
        // ④ 行为执行（v8.18g58：白名单回归 点火/坐下/牵手 三按键——蜡烛三类整体移出，
        //    用户拍板蜡烛不自动点；sendBusy 时冻结，防自动点击挤掉发送流程的输入框焦点）
        // v8.18g58：发送流程占用时冻结行为执行——自动点击会把输入框键盘/焦点挤掉，
        // 导致正在进行的回复"文本填入失败"发不出去（0356 实弹："你爱我吗"回复已生成却因
        // 03:56:57 点 white_candle 抢焦点而中止发送）
        if (Config.behaviorExecute && !behaviorExecutedThisTick && scene.targets.isNotEmpty() && !TemplateCoordinator.sendBusy) {
            val cb = scene.targets
                // v8.18b：hold_interact/sit_interact 统一 0.30——牵手低频高价值、置信整体偏低（实测 30% 级）
                // v8.18g13：移除 interact（互动键）——误点触发 unintended 交互（开机关/对话/献祭），代价太高
                // v8.18g22：light 阈值 0.30→0.55——0908 实弹实锤遇境把大门光效/亮身玩家误检成
                // light：17 次检出 76% ≤52% 且每帧乱跳（4 帧点了 4 个不同位置乱点火）；
                // 真点火键检出 0.73+（73/80/83%），0.55 正好卡在 52%~61% 误检空档
                // v8.18g34：三类交互键各自独立开关——关掉哪类就不再主动点哪类
                // v8.19：新增背背/抱抱/公主抱三个社交动作键，同一执行路径同一套开关模式；
                //       置信度规则统一保持现状（light 0.55，其余全部 0.30）
                // v8.19g276（用户 2026-10-22 报"乱点"）：**其余键 0.30 → 0.45**。
                // 铁证：换 30 轮模型后实测 10 次自动点击里 4 次是低分误点
                //   （hold_interact 30% / hug 40% / hug 50% / piggyback 40%），
                //   而这三个图标都是白色线稿小人、互相串（互动类平均置信只有 0.42~0.56）⇒
                //   30% 等于"把误检直接变成点击"。真按钮实测多在 0.6+，0.45 只砍掉误检空档。
                .filter {
                    it.conf > (if (it.name == "light") 0.55 else 0.45) &&
                        it.name in setOf(
                            "hold_interact", "sit_interact", "light",
                            "hug", "piggyback", "princess_carry"
                        ) &&
                        // 2026-12-19：好友树面板开着 → 牵手/拥抱/公主抱/背背 的自动点击暂停（防把面板按钮当场景键狂点）
                        !(friendTreeOpen && it.name in SOCIAL_AUTO_KEYS) &&
                        when (it.name) {
                            "light" -> Config.execLight
                            "sit_interact" -> Config.execSit
                            "hold_interact" -> Config.execHold
                            "hug" -> Config.execHug
                            "piggyback" -> Config.execPiggyback
                            "princess_carry" -> Config.execCarry
                            else -> false
                        }
                }
                .maxByOrNull { it.conf.toFloat() }
            if (cb != null) {
                ActionExecutor.tap(cb.p, "自动点击(${cb.name},conf=${(cb.conf * 100).toInt()}%)")
                if (cb.name == "hold_interact") lastHoldTapMs = System.currentTimeMillis()
                behaviorExecutedThisTick = true
                Logx.ok("本轮自动点击 ${cb.name} conf=${(cb.conf * 100).toInt()}%")
            }
        }
    }

    /** 从 YOLO 大门检出反推位置描述（喂给 DeepSeek，避免"不知道自己在哪"） */
    private fun buildMapHint(targets: List<Target>): String {
        // 优先：地图分类器真实结果（13 地点，手机端本地跑）
        val real = lastMapName
        if (!real.isNullOrBlank() && real != "未知") {
            return "当前在：$real"
        }
        val gates = targets.mapNotNull { t ->
            when (t.name) {
                "gate_isle" -> "晨岛门"; "gate_prairie" -> "云野门"; "gate_forest" -> "雨林门"
                "gate_valley" -> "霞谷门"; "gate_wasteland" -> "暮土门"; "gate_vault" -> "禁阁门"
                "gate_eden" -> "伊甸门"; "gate_aviary" -> "云巢门"; else -> null
            }
        }
        return if (gates.isNotEmpty())
            "在遇境大门区（能看到：${gates.take(4).joinToString("、")}）"
        else "在某个地图里（地图分类器未就绪）"
    }

    /** 把视觉分析的完整结果拼成一段给 DeepSeek 的画面描述（场景+本人历史发言+可选画面元素/地图） */
    private fun buildSceneHint(scene: Scene, includeScene: Boolean = false, askMap: Boolean = false): String = buildString {
        // 位置/场景信息始终给出（v8.17d：有大门就说在遇境，别让模型答"不知道"）
        append("【当前场景】").append(scene.scene.ifBlank { "未知场景" })
        // v8.17z2：地图名只在"对方问位置/路线"且分类稳定时注入——
        // 之前每次都注入"以此为准"，分类器误判时直接污染回复（雨林/黑水/圣岛乱跳的元凶），
        // 且地图名会诱导模型往地图话题扯。闲聊/情绪/行动类对话根本不需要图名。
        val mapName = lastMapName
        // v8.18：恒定注入（mapStable 才注入）——位置信息永远在场
        if (Config.mapEnabled && !mapName.isNullOrBlank() && mapStable()) {
            append("。【当前地图】").append(mapName)
        }
        // v8.17z2：去掉"最近有人说话"注入——history 已有完整对话流，重复注入是污染源
        // v7.3 修复：不再注入“你当前正在…”状态描述——该状态是分析器推测的，不是事实，
        // 注入后会让回复粘着虚构情节答非所问。回复仅以对方刚说的话为依据。
        // 区分本人历史发言与对方发言：明确告诉模型哪些是自己说过的，避免自问自答
        // v8.19g296cg66（用户 12:07「严查污染回复层的」）：**删除"你之前说过的 5 句"注入**。
        //  自己的话原来被喂三遍：① history 的 [assistant] ② panelCtx 的「我:」
        //  ③ 这里又列一遍。而且 takeLast(5) 取的是**全历史**最后 5 句，可能是几小时前的
        //  无关内容 → 模型被诱导复读，且与当轮对话毫无关系。
        //  防"回复自己"已经由判定层 isSelfSent 拦住，prompt 里不需要再列一份。
        // v8.17z3：YOLO 环境信息改为"素材式"注入——默认零注入（防污染），只在对方问周围时
        // 把 targets 翻译成中文、去重、限量，作为"回答素材"给模型（据实播报，没有发挥空间）
        if (includeScene && scene.targets.isNotEmpty()) {
            val desc = describeTargets(scene.targets)
            if (desc.isNotBlank()) {
                append("。对方在问你周围的情况，你画面里看到：").append(desc)
                // v8.18g51：YOLO 检出的 player_lit 含鲸宝自己的角色（第三人称画面），
                // 不声明的话模型会把"自己+对方"报成"俩人"（0100 实锤"我这一眼就看到俩亮着的"）
                append("（注意：检测到的玩家数可能包含你自己的角色，说人数时要留有余地，别报死）")
                append("。据实简短回答，没看到的说没看到，不要编造。")
            }
        }
    }

    /** v8.17z3：YOLO 类名 → 中文（答"周围有什么"用） */
    private val TARGET_CN = mapOf(
        "white_candle" to "白蜡烛", "season_candle" to "季节蜡烛", "candle" to "蜡烛",
        "spirit" to "先祖", "dragon" to "冥龙", "winged_light" to "光翼", "light" to "光点",
        "bench" to "石凳", "player_lit" to "亮着的玩家", "player_dark" to "暗着的玩家",
        "other" to "其他玩家", "bubble" to "聊天气泡", "chat_text" to "聊天文字"
    )
    /** UI 操作元素不算"周围的东西"，从环境描述里排除 */
    private val TARGET_UI = setOf(
        "input", "send", "reveal", "joystick", "jump", "camera", "emote_bar",
        "wing_count", "settings", "interact", "hold_interact"
    )
    /** 把 targets 汇总成中文环境描述："两根蜡烛、一个先祖、一个亮着的玩家" */
    private fun describeTargets(targets: List<Target>): String {
        val counts = HashMap<String, Int>()
        targets.forEach { t ->
            if (t.name in TARGET_UI) return@forEach
            val cn = TARGET_CN[t.name] ?: return@forEach
            counts[cn] = (counts[cn] ?: 0) + 1
        }
        if (counts.isEmpty()) return ""
        return counts.entries.take(5).joinToString("、") { (name, n) ->
            if (n > 1) "${n}个$name" else name
        }
    }

    // ---------------------------------------------------------------- 行为模型特征

    private val behaviorIntents = listOf("跑图", "找蜡烛", "点火", "牵手", "陪人", "聊天", "挂机", "其他")

    /** 与 PC 端 auto_intent 一致：根据画面元素初标意图，返回 one-hot 下标。 */
    private fun behaviorIntentIndex(names: Set<String>): Int = when {
        names.any { it == "chat_text" || it == "input" } -> 6
        names.contains("player_dark") && names.contains("light") -> 2
        names.contains("hold_interact") -> 3
        names.any { it.startsWith("gate_") } -> 0
        names.any { it == "candle" || it == "white_candle" || it == "season_candle" } -> 1
        names.contains("player_lit") || names.contains("player_dark") -> 4
        else -> 7
    }

    /** 36 维特征：锚点矩形(4) + 上一预测点(3) + 意图 one-hot(8) + 7 组目标(21)。坐标 0..1。 */
    private fun buildBehaviorFeatures(targets: List<Target>): FloatArray {
        val anchors = targets.filter { it.name in setOf("white_candle", "settings", "jump", "bubble") }
        val x0: Float; val y0: Float; val x1: Float; val y1: Float
        if (anchors.size >= 3) {
            x0 = anchors.minOf { it.p.x } / 1000f
            y0 = anchors.minOf { it.p.y } / 1000f
            x1 = anchors.maxOf { it.p.x } / 1000f
            y1 = anchors.maxOf { it.p.y } / 1000f
        } else {
            x0 = 0f; y0 = 0f; x1 = 1f; y1 = 1f
        }
        val prev = lastBehaviorPred
        val px = prev?.get(0) ?: 0.5f
        val py = prev?.get(1) ?: 0.5f
        val pd = if (prev != null && prev[2] > 0.5f) 1f else 0f
        val idx = behaviorIntentIndex(targets.map { it.name }.toSet())
        val f = FloatArray(36)
        f[0] = x0; f[1] = y0; f[2] = x1; f[3] = y1
        f[4] = px; f[5] = py; f[6] = pd
        f[7 + idx] = 1f

        // 扩展目标特征：让策略模型真正知道门/小黑/交互键在哪里，
        // 否则它只能从少量锚点猜中心点，永远学不到“朝目标走/靠近后才点”。
        val norm: (Target) -> Triple<Float, Float, Float> = {
            Triple(it.p.x / 1000f, it.p.y / 1000f, it.conf.toFloat())
        }
        fun first(vararg names: String): Target? =
            targets.firstOrNull { it.name in names }

        val selected = when (currentIntent) {
            Intent.RUN -> targets.firstOrNull { it.name == Config.targetGate }
                ?: targets.firstOrNull { it.name.startsWith("gate_") }
            Intent.LIGHT -> first("light") ?: first("player_dark")
            Intent.HOLD -> first("hold_interact") ?: first("interact") ?: first("player_lit")
            Intent.COLLECT -> first("candle", "white_candle", "season_candle")
            Intent.ACCOMPANY -> first("player_lit")
            Intent.REST -> first("sit_interact", "bench_stone", "bench_wood", "bench_other")
            else -> first("bubble", "input", "send")
        }
        val groups = listOf(
            selected,
            first("gate_isle", "gate_prairie", "gate_forest", "gate_valley",
                "gate_wasteland", "gate_vault", "gate_eden", "gate_aviary"),
            first("player_dark"),
            first("light"),
            first("hold_interact"),
            first("candle", "white_candle", "season_candle"),
            first("player_lit")
        )
        var base = 15
        for (t in groups) {
            if (t == null) {
                f[base] = 0.5f; f[base + 1] = 0.5f; f[base + 2] = 0f
            } else {
                val (x, y, c) = norm(t)
                f[base] = x; f[base + 1] = y; f[base + 2] = c
            }
            base += 3
        }
        return f
    }

    // ---------------------------------------------------------------- 判断层（意图决策）

    private var lastIntentLogTs = 0L

    // ---- 卡界面自救 ----
    private var lastHudTs = 0L
    private var lastBackPressTs = 0L
    private val STUCK_TIMEOUT_MS = 9000L
    private val BACK_RETRY_MS = 5000L
    /** 分类器连续判为菜单多久后按返回键退出 */
    private val MENU_ESCAPE_MS = 4000L

    @Volatile private var lastNavFrameTs = 0L

    /** 开局转一圈：在右侧"视角区"缓慢横向拖动，看清周围环境再决定往哪走 */
    private fun lookAroundOnce() {
        if (!running) return
        val svc = SkyAccessibilityService.instance ?: run {
            Logx.err("开局环视失败：无障碍服务未开启")
            return
        }
        try {
            Logx.ai(" 开局环视：先转一圈看清楚周围")
            val cx = Screen.gameWidth * 0.72f
            val cy = Screen.gameHeight * 0.42f
            val dx = Screen.gameWidth * 0.16f
            // 先向左看，再向右看，回正
            svc.dragHold(cx, cy, cx - dx, cy, 200, 500)
            svc.dragHold(cx - dx, cy, cx + dx, cy, 200, 700)
            svc.dragHold(cx + dx, cy, cx, cy, 150, 400)
        } catch (e: Exception) {
            Logx.err("开局环视失败：${e.message}")
        }
    }

    // ---- 卡死检测 ----
    // 之前只看"离目标还有多远"，从不看"自己到底动没动"，
    // 结果是顶着墙/卡在石头缝里还一直按住摇杆往前走（用户反馈"卡死在那个位置"）。
    // 这里改成看画面：连续几帧画面几乎没变、而我们又在操作 → 判定卡住 → 做脱困动作。
    private var lastFrameSig = ""
    @Volatile private var stuckSinceTs = 0L
    @Volatile private var lastEscapeTs = 0L
    private val STUCK_MIN_MS = 5000L
    private val ESCAPE_COOLDOWN_MS = 8000L

    /** 画面指纹：8x8 灰度均值量化，够用来判断"画面变了没有" */
    private fun frameSignature(bmp: android.graphics.Bitmap): String {
        val n = 8
        val small = android.graphics.Bitmap.createScaledBitmap(bmp, n, n, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)
        if (small !== bmp) small.recycle()
        return buildString {
            for (c in px) {
                val lum = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                append((lum / 24).toChar())
            }
        }
    }

    private fun sigDistance(a: String, b: String): Int {
        if (a.length != b.length) return Int.MAX_VALUE
        var d = 0
        for (i in a.indices) if (a[i] != b[i]) d++
        return d
    }

    /** 卡死自检。bmp 必须还没 recycle。 */
    private fun checkStuck(bmp: android.graphics.Bitmap, now: Long) {
        val sig = frameSignature(bmp)
        val changed = lastFrameSig.isEmpty() || sigDistance(sig, lastFrameSig) >= 3
        lastFrameSig = sig
        if (changed) {
            if (stuckSinceTs != 0L) Logx.i(" 画面恢复变化，解除卡死计时")
            stuckSinceTs = 0L
            return
        }
        if (stuckSinceTs == 0L) {
            stuckSinceTs = now
            return
        }
        if (now - stuckSinceTs < STUCK_MIN_MS) return
        if (now - lastEscapeTs < ESCAPE_COOLDOWN_MS) return
        lastEscapeTs = now
        stuckSinceTs = 0L
        val svc = SkyAccessibilityService.instance
        if (svc == null) {
            Logx.err(" 疑似卡住，但无障碍服务不可用，无法脱困")
            return
        }
        // 脱困：先跳一下（能翻过矮障碍），再把摇杆拉向侧后方绕开
        Logx.err(" 疑似卡住（画面 ${(STUCK_MIN_MS / 1000)}s 没变化）→ 跳跃 + 侧后方脱困")
        try {
            val jx = Screen.gameWidth * 0.86f
            val jy = Screen.gameHeight * 0.74f
            svc.tap(jx, jy, 100)
        } catch (e: Exception) {
            Logx.err("脱困跳跃失败：${e.message}")
        }
        try {
            val joy = pickJoystick(lastTargets)
            val sx = Screen.toPxX(joy.p.x)
            val sy = Screen.toPxY(joy.p.y)
            val R = Screen.gameWidth * 0.12f
            // 往「左后方」拉：后退并转向，最普适的脱困方向
            svc.dragHold(sx, sy, sx - 0.75f * R, sy + 0.65f * R, 120, 900)
        } catch (e: Exception) {
            Logx.err("脱困移动失败：${e.message}")
        }
    }

    /** 界面分类器本轮判定结果（类名 + 置信度）；null = 模型不可用/置信不足 */
    @Volatile private var lastScreen: String? = null

    /** 地图分类器结果（13 地点：暮土大厅/遇境/雨林神庙…），~3s 节流更新 */
    @Volatile private var lastMapName: String? = null
    /** v8.17z2：最近 3 次地图分类结果（防抖——跳变时不可信，不注入 prompt） */
    private val mapClsHistory = ArrayDeque<String>()
    /** 分类结果稳定（最近 3 次一致）才可信；错地图比没地图毒十倍 */
    private fun mapStable(): Boolean =
        mapClsHistory.size >= 3 && mapClsHistory.toSet().size == 1
    private var lastMapClsTs = 0L
    private var lastMapHeartbeatTs = 0L       // 15s 一次心跳日志（让用户看见在跑）

    // ---------- v8.17s：消息新鲜度（根治"翻旧账/自言自语"）----------
    /** 归一化文本 → 首次出现时间戳。用于判断"这句话是刚冒出来的，还是聊天记录里的旧话" */
    private val msgSeen = LinkedHashMap<String, Long>()

    /** v8.19g214：本轮 OCR 行快照（text, y, x）—— 名字关联用（每轮覆盖） */
    private var lastReadRows: List<Triple<String, Int, Int>> = emptyList()
    private val MSG_FRESH_WINDOW = 5000L      // 首次出现 5 秒内 = 新消息（可以回）
    private val MSG_SEEN_TTL = 60_000L        // 60 秒没再见到就忘掉（避免"见过就永远不回"）
    private var lastMsgSeenClearTs = 0L
    /** 最近一次画面里出现聊天 UI（气泡/聊天文本/输入框）的时间 */
    private var lastChatUiTs = 0L
    /** v8.19g276：最近一次看到**真聊天面板**（bubble 或 input）的时刻——用于"点空白关闭"的硬门槛 */
    private var lastRealChatUiTs = 0L

    /** 名字 AI 验证节流（60s 一次，后台线程问 DeepSeek 哪些候选像昵称） */
    private var lastNameAiTs = 0L

    // ---- 通用「任务」系统（v1.36，用户 12-07：「不止走路，未来还有很多别的任务」）----
    // 一个任务 = 名字 + 参数 + 截止时间。用它统一处理「说话时挂起、说完续上」：
    //   任何任务都不用各自写暂停逻辑，只要实现 tickTask() 里的一个分支。
    // 现在只有 "walk"（走向目标）；以后点火/收集/坐下/跟人 都加在这里。
    @Volatile private var taskName = ""          // "" = 没有任务在跑
    @Volatile private var taskArg1 = ""          // walk: YOLO 类名（可空）
    @Volatile private var taskArg2 = ""          // walk: 自由描述（可空）
    @Volatile private var taskUntil = 0L          // 截止时刻（暂停时长不计入）
    @Volatile private var taskPausedSince = 0L    // 因说话暂停的起点（0=没暂停）
    // walk 专用小状态
    @Volatile private var walkAskTs = 0L
    @Volatile private var walkLostTs = 0L
    @Volatile private var walkLastH = 0f
    /** 下一次允许推摇杆的时刻 —— 推完必须停一下看结果（用户 12-07：死拽不停=叠加惯性，必然冲过头） */
    @Volatile private var walkNextTs = 0L
    /** 框高增长率 k（每毫秒，指数模型 h2 = h1·e^{k·t}）—— 每次推完在线更新，不写死 */
    @Volatile private var walkRateK = 0.0
    @Volatile private var walkPrevH = 0f
    @Volatile private var walkLastHold = 0L
    /** 本任务的到位阈值：人 38%、气泡 30%（气泡比人小） */
    @Volatile private var walkArriveH = 0.36f
    /** 转视角方向：光遇里"往哪滑=视角往哪转"没有文档，用实测自纠（没改善就翻符号） */
    @Volatile private var walkTurnSign = 1
    @Volatile private var walkLastOff = 0f
    /** 步幅自适应倍数：推了没反应就放大，有进展就回 1 */
    @Volatile private var walkHoldBoost = 1.0f
    /**
     * 连续"推了但框高没涨"的次数。
     * 2026-12-14 模拟器实测：连续推杆框高不变，99% 是撞墙/进水/被地形挡住，
     * 这时把这一杆推得更长只会更糟（原来 walkHoldBoost 就是这么干的）。
     * 连两次不动 → 判定卡住，先后退+侧移脱困，再继续走。
     */
    @Volatile private var walkStuckCount = 0
    /** 本任务已经推过几次（没推过就别刹车，否则看起来像无故倒退） */
    @Volatile private var walkPushed = 0
    /** 上次点跳跃键脱困的时刻（2026-12-15：推不动且没有互动键时点 jump，防抖 1.5 秒） */
    @Volatile private var walkJumpTs = 0L
    private val JUMP_CD_MS = 1500L
    /** 目标锁定（用户 12-07：每帧挑 conf 最高会不停换人，走两步就换 → 必须锁住） */
    @Volatile private var lockX = -1f
    @Volatile private var lockY = -1f
    @Volatile private var lockSeenTs = 0L
    /** 换人确认计数（新目标离旧位置太远时要连续 2 帧才算，防一帧跳人） */
    @Volatile private var walkSwapCnt = 0
    /** 玩家轨迹（id → 上次位置/时间）。多人一左一右时靠**轨迹 id** 稳定锁定，不靠每帧重挑 */
    private val tracks = HashMap<Int, Triple<Float, Float, Long>>()
    @Volatile private var nextTrackId = 1
    @Volatile private var targetTrackId = -1

    // ---- 「点击」：对方说"点一下这个"时用（v1.36）----
    // 取框顺序：YOLO 类名 → 空闲索引 SceneIndex → 现场问视觉定位器
    @Volatile private var clickKind = ""
    @Volatile private var clickHint = ""
    @Volatile private var clickUntil = 0L
    @Volatile private var clickLastTs = 0L

    // ---- 智能转向 + 主动探索（v1.36，用户 12-07）----
    /** 下一步转向允许的时刻（小步转，逐帧判断，不一口气转一大截） */
    @Volatile private var turnNextTs = 0L
    @Volatile private var turnDir = 1
    /** 「转视角对准」连续没效果的次数（≥3 → 不再原地转，防死循环） */
    @Volatile private var walkAlignFail = 0
    /** 门牌校验：上次因站错门而右转找下一扇的时刻（防抖 0.9s） */
    @Volatile private var walkGateTurnTs = 0L
    /** 极简环：看不到目标的起点时刻 */
    @Volatile private var walkSimpleLostTs = 0L
    /** 门任务：进门直推次数 / 开始等模型的时刻 */
    @Volatile private var walkVlmPush = 0
    @Volatile private var walkFirstWaitTs = 0L
    @Volatile private var walkVlmStreak = 0
    /** 门任务：模型框（VisionLocator 给的归一化框）+ 时刻 */
    @Volatile private var walkVlmL = 0f; @Volatile private var walkVlmT = 0f
    @Volatile private var walkVlmR = 0f; @Volatile private var walkVlmB = 0f
    @Volatile private var walkVlmTs = 0L
    /** 最近一次画面上出现聊天（气泡/文字）的时刻 —— 超过 12s 说明没人讲话，可以自己找人 */
    @Volatile private var lastChatSeenTs = 0L
    /** 主动探索的冷却（避免刚停就开始转） */
    @Volatile private var exploreCooldownTs = 0L
    /** 最近一次节点树读到的行（文本, y）—— 名字优先从这里取（用户 12-07：名字在树里，不在 OCR） */
    @Volatile private var lastTreeRows: List<Pair<String, Int>> = emptyList()
    /** 带坐标的树行（名字能对上人） */
    @Volatile private var lastPanelRows: List<com.skyai.assistant.acc.SkyAccessibilityService.PanelRow> = emptyList()
    /** 我自己的名字（点自己"叫一下"读出来的；用户 12-07 反复要求） */
    @Volatile private var selfName = ""
    @Volatile private var selfNameTs = 0L
    /** 节点树最后一次出现"像消息的文本"的时刻（用户 12-07：树里有消息说明方向对了 / 20 秒内别转圈） */
    @Volatile private var lastTreeMsgTs = 0L
    /** 最近一帧截图（判"气泡是谁发的"要取像素） */
    @Volatile private var lastFrameBmp: android.graphics.Bitmap? = null
    /** 正在跟我说话的人的名字（从树行「内容 - 名字」里取）；主动探索只认这个人 */
    @Volatile private var partnerName = ""
    @Volatile private var partnerTs = 0L
    /** 最近一次"被指派"走路（去某地/去某人）的时刻 —— 执行期间主动探索一律让路（用户 12-07） */
    @Volatile private var lastWalkCmdTs = 0L
    @Volatile private var lastScreenConf = 0f
    private var menuSinceTs = 0L

    /** 本轮检测到的目标，供其它模块（如脱困取摇杆位置）使用 */
    @Volatile private var lastTargets: List<Target> = emptyList()

    /**
     * 卡界面自救。优先用界面分类器（能分清"菜单"和"黑屏过场"），
     * 模型不可用时回退到 HUD 启发式。
     * 只在自动跑图开启时兜底，避免打扰用户自己开的界面。
     */
    private fun rescueIfStuck(now: Long, targets: List<Target>): Boolean {
        when (lastScreen) {
            "menu" -> {
                // 确认被菜单盖住：先按住不动，持续一段时间后按返回键退出
                if (menuSinceTs == 0L) menuSinceTs = now
                if (now - menuSinceTs < MENU_ESCAPE_MS) return true
                if (now - lastBackPressTs < BACK_RETRY_MS) return true
                lastBackPressTs = now
                menuSinceTs = 0L
                val ok = SkyAccessibilityService.instance?.pressBack() ?: false
                Logx.err(
                    " 界面分类器：卡在功能菜单（置信 ${(lastScreenConf * 100).toInt()}%），" +
                        "按返回键退出 → ${if (ok) "已按" else "失败"}"
                )
                return true
            }
            "black" -> {
                // 过场黑屏是正常现象：安静等待，既不要操作也不要按返回
                menuSinceTs = 0L
                return true
            }
            else -> menuSinceTs = 0L   // game/chat 或模型不可用 → 走下面的 HUD 启发式
        }

        val hud = targets.any {
            it.name == "joystick" || it.name == "settings" ||
                it.name == "jump" || it.name == "wing_count"
        }
        if (hud) {
            lastHudTs = now
            return false
        }
        if (lastHudTs == 0L) lastHudTs = now
        if (now - lastHudTs < STUCK_TIMEOUT_MS) return false
        if (now - lastBackPressTs < BACK_RETRY_MS) return false
        lastBackPressTs = now
        val ok = SkyAccessibilityService.instance?.pressBack() ?: false
        Logx.err(
            " 疑似卡在二级界面（${(now - lastHudTs) / 1000}s 未见游戏 HUD），" +
                "按返回键退出 → ${if (ok) "已按" else "失败"}"
        )
        lastHudTs = now
        return true
    }

    /** 用 IntentEngine 判当前意图，记录变化；行为执行通过时优先于规则移动，返回是否已真实点击。 */
    /** 帧间运动检测：画面缩到 32x18 比像素差。被带跑/环视的依据。 */
    private fun isSceneMoving(bmp: Bitmap): Boolean {
        return try {
            val w = 32; val h = 18
            val mini = Bitmap.createScaledBitmap(bmp, w, h, true)
            val px = IntArray(w * h)
            mini.getPixels(px, 0, w, 0, 0, w, h)
            if (!mini.isRecycled) mini.recycle()
            if (lastFrameMini.size != px.size) {
                lastFrameMini = px
                false
            } else {
                var diff = 0L
                for (i in px.indices) {
                    val a = px[i]; val b = lastFrameMini[i]
                    diff += kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
                        kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
                        kotlin.math.abs((a and 255) - (b and 255))
                }
                lastFrameMini = px
                diff > 15000L   // 32x18 整帧差异：被带跑时全画面流动，远高于环境细微变化
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 挂机环视：不推摇杆，只轻转视角观察周围（v8.17n：30s 一次；
     *  转视角 swipe 改到右侧空白区——原位置在摇杆附近，滑动会拖动摇杆导致走路） */
    /** 智能转视角（v8.17s）：
     *  ① 最短间隔 40 秒（不管什么状态，40 秒内绝不转第二次）
     *  ② 最近 3 秒画面里有对话框（聊天气泡/聊天文本/输入框）→ 有人在聊天，不转 */
    private fun idleLookAround(targets: List<Target>? = null) {
        val now = System.currentTimeMillis()
        if (now - lastIdleLookTs < 40_000) return
        if (now - lastChatUiTs < 3_000) {
            // 正在聊天：别转视角打扰，重置计时等下一轮
            Logx.i(" 跳过环视：画面有对话框（聊天中）")
            lastIdleLookTs = now
            return
        }
        lastIdleLookTs = now
        try {
            val s = SkyAccessibilityService.instance ?: return
            // 摇杆在左下、跳跃在右下 → 用右侧中上部空白区转视角（0.62w~0.80w, 0.42h）
            s.swipe(
                Screen.gameWidth * 0.62f, Screen.gameHeight * 0.42f,
                Screen.gameWidth * 0.80f, Screen.gameHeight * 0.42f, 450
            )
            Logx.i(" 挂机环视（40s 一次，无对话框）")
        } catch (_: Exception) {}
    }

    // ---------- 走路技能（v8.17k）：跟随指令 / 靠近已点火的朋友 ----------

    /** 强跟随词（包含即触发）；中英混合（联网核名：Follow me/Come with me/This way 是光遇常用） */
    private val FOLLOW_STRONG = listOf(
        "跟我来", "跟着我", "跟我走", "跟上来", "跟我过来", "跟来", "跟上去",
        "跑过来", "走过来", "快过来", "过来", "到这里来", "来我这里",
        // v8.18g146：删掉「带路」——好友说「**你**带路」= 让你带路，语义是反的，
        // 实测 18:30 好友说「你带路」触发了跟随（还把 44% 框高判成"已在身边"→ 人物完全不动）。
        "来这里", "到我这边", "来这边", "带我去",
        "follow me", "come with me", "come here", "come on", "this way",
        "over here", "follow me please", "come"
    )

    /** 弱跟随词：仅当整句很短（≤4 字）且不含"了"时触发，防"来了/我来了"误触 */
    private val FOLLOW_WEAK = listOf("来", "这里", "这边", "走", "快来", "走啊", "过来呀", "去那边")
    /** 指令文本下方的玩家（光遇里名字/气泡浮在头顶，角色在下方）→ 说话者
     *  v8.17m：说话者一般是已点火的（player_lit），优先锁定；没点亮的小黑只在找不到时兜底
     *  v8.18g：加横向判据 —— 原来只比 y，两个人 y 相近（并排）时会锁到旁边那个人。
     *  横向锚点取"纵向覆盖 textY 的那个气泡框"的 x：OCR 只识别气泡框内的文字，
     *  所以指令文字的 y 必然落在某个 bubble/chat_text 框的纵向范围内，该框 x ≈ 说话者 x。
     *  综合代价 = |Δy| + |Δx| × 0.8，取最小。 */
    private fun playerBelow(targets: List<Target>, textY: Int): Target? {
        // 横向锚点：**取离文字 y 最近的那个气泡框**的 x（v8.19g172：去掉了原来的
        // `|p.y - textY| <= h/2 + 20` 死距离限制 —— 那个限制经常拿不到锚点（实测「跟我来」
        // 的文字 y 与画面里的 bubble 框 y 能差好几百），于是 cost() 退化成"只比纵向" → 选错人。
        // 用户的说法最直白：「文字正下方就是说话者」—— 所以锚点要尽量拿到，而不是拿不到就放弃。
        val bubbleX: Float? = targets
            .filter {
                (it.name == "bubble" || it.name == "chat_text") && it.conf >= 0.4 &&
                    it.w > 0 && it.h > 0
            }
            .minByOrNull { kotlin.math.abs(it.p.y - textY) }?.p?.x?.toFloat()

        fun cost(t: Target): Float {
            val dy = kotlin.math.abs(t.p.y - textY).toFloat()
            val dx = if (bubbleX != null) kotlin.math.abs(t.p.x - bubbleX.toInt()).toFloat() else 0f
            return dy + dx * 0.8f
        }

        // v8.19g172（用户 2026-09-22 指正）：「跟我来」这些文字的**正下方就是说话者**
        // —— 气泡浮在说话者头顶，文字正下方那个必然是他，**根本不需要另外判断"谁是自己"**。
        // ⇒ g169/g170 在这里加的 `detectSelf` 排除**已撤销**（那是我自己发明的一层，
        //   且建在"自己在 y≈某值"的错误判据上，三次翻车：58%→68%→83%）。
        val players = targets.filter { it.name == "player_lit" || it.name == "player_dark" }
            // v8.18g152：**说话人必须有置信度下限 0.50** —— 实测 11:15:55 锁了个 34% 的幻影
            // player_lit(418,375)，下一帧就消失 → 6s 后判「跟随卡住」→ 只转视角不走 = 「动都不动」；
            // 而真好友 player_lit(660,581,88%) 一直在场却被 cost() 比下去。
            .filter { it.conf >= 0.50 }
            .filter { it.p.y > textY - 15 }
        if (players.isNotEmpty()) {
            val lit = players.filter { it.name == "player_lit" }
            return (if (lit.isNotEmpty()) lit else players).minByOrNull { cost(it) }
        }
        // 文字下方没有玩家 ⇒ **说话者不在视野里** ⇒ 返回 null，让调用方走"转视角找"分支。
        // v8.19g173：原兜底「取画面里置信度最高的 player_lit」**是错的** ——
        // 画面里只剩自己时，那个"最高置信度"必然是自己（离相机最近、框最大最清晰）
        // ⇒ 锁自己 ⇒ 框高恒定 49% ≥ followArriveBoxH(0.45) ⇒ 判「已在身边」⇒ **完全不动**。
        // 实测 2026-09-22 09:11:57：锁定 (327,680) 与同帧**唯一**的 player_lit(323~328,671~691)
        // 是同一个，而那一整段画面里根本没有第二个玩家 —— 好友压根不在视野。
        return null
    }

    /** 已点火/聊了很久的对象走远 → 跟过去靠近。
     *  v8.17m：近大远小——玩家在画面上框变小 = 走远；只盯已点火的(player_lit)，小黑不管 */
    /** v8.19g276：上次自动靠近的时刻（用户 2026-10-22 报"莫名其妙往前冲"） */
    private var lastApproachTs = 0L
    // ---------------------------------------------------------------- 自己的角色识别（v8.18g157）
    //
    // 问题：YOLO 的 player_lit 里**同时有「自己」和「好友」**（第三人称画面里自己也被检出），
    // 而 pickFollowTarget 从未区分 → 未锁定时取 maxByOrNull{conf}，自己框最大最清晰、conf
    // 往往最高 → **一上来就锁到自己**。锁到自己的后果：自己离相机的距离是常量（第三人称
    // offset）→ 框高恒定 → 要么判"已在身边"一步不走，要么判"永远没到位"朝一个方向走不停。
    //
    // 实测依据（2026-09-21 从设备日志统计，脚本 _analyze_lock.py）：
    //   自己：11:17 (667,584)(667,580)(664,587)… 11:34 (331,586)(328,579)…
    //         11:41 (334,590)(333,589)…
    //   → **y 稳定在 58%±2**（第三人称相机俯角固定），x 随相机转动从 331 漂到 667，
    //     且**局内位置几乎不动**（±0.5%）；同帧好友的 y 散布在 17%~68% 全域。
    //
    // 所以判据 = y 落在下方窄带（冷启动）+ 空间连续性跟踪（稳态）。
    /** 自己角色的屏幕位置（归一化）；-1 = 尚未识别 */
    private var selfPosX = -1f
    private var selfPosY = -1f
    private var lastSelfLogTs = 0L
    /** v8.19g171：**彻底放弃"固定的 y 带"** —— 实测自己的 y 三次都不一样：
     *  58%（昨天）→ 68%（今早）→ **81%~83%**（09:07 那次，`(761,812)/(764,813)/(767,832)`），
     *  每次都掉出我上一版划的带子。修补区间上下界是错的方向。
     *  改用**几何事实**：第三人称相机在自己身后上方 ⇒
     *  **自己永远是画面里 y 最大（最靠下）的那个玩家角色**，好友只可能更远/更靠上。
     *  ⇒ 冷启动直接 `maxBy { p.y }`，不带任何经验区间。 */
    @Suppress("unused")
    private val SELF_BAND_LO = 0.50f
    @Suppress("unused")
    private val SELF_BAND_HI = 0.75f
    /** 与上次判定位置的最大关联距离（超过说明自己那条丢了，回退冷启动重认） */
    private val SELF_TRACK_MAX = 0.12f

    /**
     * 识别画面里的「自己」（第三人称锁定的那个角色），返回它的 Target；识别不到返回 null。
     * 冷启动用 y 带，稳态用空间连续性 —— 都只认已点火的 player_lit（自己一定是亮的）。
     */
    private fun detectSelf(targets: List<Target>): Target? {
        // 评测台实测（2026-12-07）：**自己经常被识别成 player_dark**（相机在身后，剪影偏暗），
        // 原来只认 player_lit → 会把朋友当成自己 → 永远锁错人。两种都要认。
        val cands = targets.filter {
            (it.name == "player_lit" || it.name == "player_dark") && it.conf >= 0.35
        }
        // 注意（用户 12-07 + 视频实测）：**不能因为"只有一个人"就当自己**——
        // 2026-12-07 18-19 那段视频里大部分帧只有 1 个 player_lit，而那是朋友
        //（自己贴屏幕底边、被识别成 player_dark 或根本没检出）。
        // 统一用位置判据：贴底边 / 框最大且靠下 / 与上次位置连续。
        if (cands.isEmpty()) {
            selfPosX = -1f
            selfPosY = -1f
            return null
        }
        // 稳态：取离上次位置最近的那个（相机会转，但相邻两轮位移不会太大）
        if (selfPosX >= 0f) {
            val near = cands.minByOrNull {
                val dx = it.p.x / 1000f - selfPosX
                val dy = it.p.y / 1000f - selfPosY
                dx * dx + dy * dy
            }
            if (near != null) {
                val dx = near.p.x / 1000f - selfPosX
                val dy = near.p.y / 1000f - selfPosY
                if (dx * dx + dy * dy <= SELF_TRACK_MAX * SELF_TRACK_MAX) {
                    selfPosX = near.p.x / 1000f
                    selfPosY = near.p.y / 1000f
                    return near
                }
            }
            // 关联断了 → 落到冷启动重认（比如自己那条被遮挡/换场景）
        }
        // 冷启动：**直接取画面里 y 最大（最靠下）的那个，不做任何区间过滤**
        // v8.19g171：几何依据 —— 第三人称相机在自己身后上方，自己永远是最靠下的玩家角色。
        // 实测支撑：09:07 那帧 自己(761,812) vs 好友(651,780)，自己 y 更大。
        // 优先贴屏幕底边的（评测台验证：18-19 那段自己就是贴底边的 player_dark）
        val hgt = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
        val bottomCut = cands.filter { it.p.y / 1000f * hgt + it.h / 2000f * hgt >= hgt - 30 }
        val cold = bottomCut.maxByOrNull { it.p.y } ?: cands.maxByOrNull { it.p.y }
        if (cold != null) {
            selfPosX = cold.p.x / 1000f
            selfPosY = cold.p.y / 1000f
        }
        return cold
    }
    /** 朝玩家方向靠近（v8.17m 走走停停 + v8.17r 被地形挡不盲走）
     *  v8.18g147 **先对准、再直走**（用户 2026-09-18 提出的方案，替换旧"屏幕偏移→斜向"）：
     *   ① 目标 = 指令文字正下方的 player_lit（playerBelow），锁定后按空间连续性跟住
     *   ② 目标框不在水平中央（|dx|>8%）→ 先转相机把它拨回中间，本轮不走路
     *   ③ 已在中央 → 推"上"直线前进，步幅按框高（近短远长）
     *   ④ 到位 = 框高连续 2 次不再增大（且 ≥0.45 直接判已在身边但不关窗口）
     *   ⑤ 预算 = 累积推摇杆 2s；墙钟 25s 只做防死循环兜底 */
    /**
     * 到位时校验门的**光焰颜色**（用户 12-07：墓土绿、禁阁蓝、霞谷红）。
     *
     * 目的不是精确定位，是**防止 YOLO 把别的门认成这扇**——颜色不对就记一笔，
     * 只打日志、不改行为（宁可误报也不误杀，颜色受光照影响）。
     */
    private fun verifyGate(targets: List<Target>) {
        val expect = when (taskArg1) {
            "gate_wasteland" -> "绿"
            "gate_vault" -> "蓝"
            "gate_valley" -> "红"
            else -> return
        }
        val d = targets.firstOrNull { it.name == taskArg1 } ?: return
        val bmp = try { grabFrame() } catch (_: Throwable) { null } ?: return
        try {
            val w = bmp.width; val hh = bmp.height
            val cx = d.p.x / 1000f * w
            val cy = d.p.y / 1000f * hh
            val rw = (d.w / 1000f * w * 0.16f).toInt().coerceAtLeast(3)
            val rh = (d.h / 1000f * hh * 0.16f).toInt().coerceAtLeast(3)
            var sh = 0f; var ss = 0f; var n = 0
            for (i in -2..2) for (j in -2..2) {
                val px = (cx + i * rw / 2f).toInt().coerceIn(0, w - 1)
                val py = (cy + j * rh / 2f).toInt().coerceIn(0, hh - 1)
                val c = bmp.getPixel(px, py)
                val r = ((c shr 16) and 0xFF) / 255f
                val g = ((c shr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                val v = mx; val s0 = if (mx <= 0f) 0f else (mx - mn) / mx
                var hue = 0f
                if (mx != mn) {
                    hue = when (mx) {
                        r -> 60f * (((g - b) / (mx - mn)) % 6f)
                        g -> 60f * (((b - r) / (mx - mn)) + 2f)
                        else -> 60f * (((r - g) / (mx - mn)) + 4f)
                    }
                }
                if (hue < 0) hue += 360f
                if (s0 > 0.25f && v > 0.25f) { sh += hue; ss += s0; n++ }
            }
            if (n < 3) return
            val hue = sh / n
            val got = when {
                hue < 20f || hue > 330f -> "红"
                hue in 20f..45f -> "橙"
                hue in 46f..75f -> "黄"
                hue in 76f..160f -> "绿"
                hue in 161f..200f -> "青"
                hue in 201f..290f -> "蓝"
                else -> "紫"
            }
            val ok = got == expect || (expect == "红" && got == "橙")
            Logx.ai(" 颜色校验：${taskArg1} 应是${expect}，实测${got}（h=${hue.toInt()}°）${if (ok) "✓" else " ✗ 可能认错门"}")
        } catch (_: Throwable) {}
    }

    /**
     * 「移动」技能：朝一个**目标框**走过去（v1.43）。
     *
     * 两条取框路径：
     *   · kind 非空 → 直接取 YOLO 该类名的框（每帧都有，0 额外延迟）
     *   · kind 为空 → 用 hint 问 VisionLocator（~1s 一次，前后两轮）
     *
     * 控制：目标中心的横向偏移 → 摇杆往哪边推；框高（=距离）→ 步幅；框高 ≥45% → 到位。
     * 返回 true 表示这一帧已被它接管（调用方 return true，不再跑别的行为）。
     */
    /**
     * 「叫一下自己」——点自己的角色，头顶冒出名字，从节点树里读出来（用户 12-07）。
     *
     * 为什么必须做：不知道"我"叫什么，就没法从一堆名字里认出哪个是跟我说话的人。
     * 做法：后台线程点一下自己 → 等 400ms → 再读一次树 → **找出比点之前多出来的短文本行**。
     */
    private fun tapSelfReadName(targets: List<Target>, now: Long) {
        if (now - selfNameTs < 12_000L) return          // 12 秒内只叫一次
        selfNameTs = now
        val self = detectSelf(targets) ?: return
        val svc = SkyAccessibilityService.instance ?: return
        val before = lastPanelRows.map { it.text }.toSet()
        val px = Screen.toPxX(self.p.x)
        val py = Screen.toPxY((self.p.y - (self.h / 4)).coerceIn(0, 1000))   // 点头部稍上
        Logx.ai(" 叫一下自己：点 (${px.toInt()},${py.toInt()}) 看名字")
        Thread {
            try {
                svc.tap(px, py, 60)
                Thread.sleep(420)
                val rows = svc.readPanelRows()
                val selfX = self.p.x
                val selfY = self.p.y
                val fresh = rows.filter {
                    val t0 = it.text
                    t0 !in before && t0.length in 2..9 &&
                        t0.all { c -> c.code in 0x4E00..0x9FFF || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' } &&
                        // **必须在自己头顶附近**（用户 12-07 实测：不加这条会读到对面那个人的名字）
                        kotlin.math.abs(it.x - selfX) < 90 &&
                        it.y < selfY + 30 && selfY - it.y < 200
                }
                val pick = fresh.minByOrNull { kotlin.math.abs(it.y - selfY) }?.text
                if (pick != null) {
                    selfName = pick
                    Logx.ok(" 我的名字：$pick")
                } else {
                    Logx.i(" 叫一下自己：没读到新名字")
                }
            } catch (_: Throwable) {}
        }.start()
    }

    /**
     * 关聊天面板：**点空白处**（用户 12-07：按返回没用）。
     * 选点规则：屏幕上方 15%、右侧 85% 附近常是空白；若那儿有目标就往下挪。
     */
    private fun closePanelByBlankTap(targets: List<Target>) {
        val svc = SkyAccessibilityService.instance ?: return
        try {
            val w = Screen.gameWidth
            val h = Screen.gameHeight
            // 2026-12-15：0.85w/0.15h 实测是地图按钮 → 一律用顶部空白天空
            val cands = listOf(w * 0.58f to h * 0.10f, w * 0.52f to h * 0.10f, w * 0.70f to h * 0.06f)
            for ((px, py) in cands) {
                val nx = px / w * 1000f
                val ny = py / h * 1000f
                val hit = targets.any {
                    kotlin.math.abs(it.p.x - nx) < it.w / 2 + 40 && kotlin.math.abs(it.p.y - ny) < it.h / 2 + 40
                }
                if (!hit) { svc.tap(px, py, 60); return }
            }
            svc.tap(w * 0.85f, h * 0.12f, 60)
        } catch (_: Throwable) {}
    }

    /**
     * 靠名字判断"是不是我"——**软判据**（用户 12-07：不能一看到名字像就排除，会误杀朋友）。
     *
     * 规则：
     *   ① 名字**完全相同** → 是我（直接排除）
     *   ② 名字只是"像"（错字/一字相同）→ 必须**位置也像自己**（贴底边 / 框最大 / 离上次自己位置近）
     *   ③ 名字读不到 → 不排除，交给位置判据
     */
    private fun isMeByName(t: Target, selfBox: Target?): Boolean {
        if (selfName.isBlank()) return false
        val nm = nameAbove(t) ?: return false
        if (nm == selfName) return true
        if (!namesLookSame(nm, selfName)) return false
        // 只是"像" → 要位置佐证
        val hgt = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
        val bottom = t.p.y / 1000f * hgt + t.h / 2000f * hgt >= hgt - 30
        val big = t.h > 260
        val nearSelf = selfBox != null &&
            ((t.p.x / 1000f - selfBox.p.x / 1000f).let { it * it } +
             (t.p.y / 1000f - selfBox.p.y / 1000f).let { it * it }) < 0.02
        return bottom || big || nearSelf
    }

    /**
     * 这个文字框是不是**我们自己发的气泡 / 坐椅三点图标**（2026-12-07 视频实测标定）：
     *
     *   别人的气泡      亮度 12~46   底色平整（标准差低）
     *   我们的气泡/图标 亮度 107~145 底色平整
     *   名字标签（谁的都是白字）      底色**不平整**（字压在场景上，标准差 60~90）
     *
     * 所以判据是「亮 + 平整」，只看亮度会把朋友的名字标签误判成自己的。
     */
    private fun isOwnPanel(t: Target): Boolean {
        val bmp = lastFrameBmp ?: return false
        return try {
            val w = bmp.width; val h = bmp.height
            val x1 = (t.p.x / 1000f - t.w / 2000f) * w
            val y1 = (t.p.y / 1000f - t.h / 2000f) * h
            val bw = t.w / 1000f * w
            val bh = t.h / 1000f * h
            if (bw < 20 || bh < 10) return false
            val sx = x1.toInt().coerceIn(0, w - 1)
            val sy = (y1 + 2).toInt().coerceIn(0, h - 1)
            val sw = maxOf(6, (bw / 12).toInt())
            val sh = (bh - 4).toInt().coerceAtLeast(2)
            var sum = 0.0; var sum2 = 0.0; var n = 0
            for (yy in sy until (sy + sh).coerceAtMost(h)) {
                for (xx in sx until (sx + sw).coerceAtMost(w)) {
                    val c = bmp.getPixel(xx, yy)
                    val g = 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
                    sum += g; sum2 += g * g; n++
                }
            }
            if (n < 8) return false
            val mean = sum / n
            val std = Math.sqrt((sum2 / n - mean * mean).coerceAtLeast(0.0))
            mean > 80.0 && std < 30.0
        } catch (_: Throwable) { false }
    }

    /** 头顶有没有"我们自己的气泡/图标" */
    private fun hasOwnPanelAbove(t: Target, targets: List<Target>): Boolean {
        val tx = t.p.x / 1000f; val ty = t.p.y / 1000f
        return targets.any { b ->
            (b.name == "bubble" || b.name == "chat_text") &&
                kotlin.math.abs(b.p.x / 1000f - tx) < 0.14f &&
                b.p.y / 1000f < ty && isOwnPanel(b)
        }
    }

    /** 两个名字"像不像同一个人"——用户 12-07：OCR/树都会错字，**有一个字对就算** */
    private fun namesLookSame(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        if (a == b || a.contains(b) || b.contains(a)) return true
        val common = a.toSet().intersect(b.toSet()).count { it.code in 0x4E00..0x9FFF }
        return common >= 1
    }

    /**
     * 这条树行是不是**我自己说的话**（用户 12-07：点开聊天详情后自己回复自己）。
     *
     * 原因：面板一开，树里会出现我们刚发出的那行；而"自己说的话不进队列"那段过滤
     * 是 `if (false)` 的死代码（OCR 通路早关了），所以树巡检把自己的话当成"别人新说的"。
     * 判据（保守，宁可漏判也不误杀别人）：
     *   ① 行首是「我的名字：」/「我的名字 」
     *   ② 与最近 90 秒内发过的回复文本高度重合
     */
    private fun isMyOwnLine(t: String): Boolean {
        val s0 = t.trim()
        if (s0.isEmpty()) return false
        if (selfName.isNotBlank()) {
            if (s0.startsWith("$selfName：") || s0.startsWith("$selfName:") ||
                s0.startsWith("$selfName ") || s0 == selfName) return true
        }
        val q = System.currentTimeMillis()
        if (lastReplyText.isNotBlank() && q - lastReplyTextTs < 90_000L) {
            val a = s0.take(8)
            val b = lastReplyText.take(8)
            if (a == b || (a.length >= 4 && lastReplyText.contains(a)) ||
                (b.length >= 4 && s0.contains(b))) return true
        }
        return false
    }

    /** 聊天面板是不是被误点开了（输入框/发送键在 → 说明开了） */
    private fun chatPanelOpen(targets: List<Target>): Boolean =
        targets.any { it.name == "input" || it.name == "send" }

    /**
     * 「智能转向」——**小步、逐帧判断**（用户 12-07）。
     *
     * 现有 idleLookAround 是固定时长转一大截，找物品时根本不好用。
     * 这里每帧只转一小步（≈16% 屏宽、220ms），转完就返回让上层重新判断：
     * 目标进画面/接近中心就停，没进就下一帧再转一小步。
     */
    private fun turnStep(now: Long, magRatio: Float = 0.16f, targets: List<Target> = emptyList()): Boolean {
        if (now < turnNextTs) return true
        val svc = SkyAccessibilityService.instance ?: return false
        // 用户 12-07：转屏老是误点到聊天气泡，把聊天详情点开 → 先关掉、这一轮不转
        if (chatPanelOpen(targets)) {
            closePanelByBlankTap(targets)
            turnNextTs = now + 900L
            Logx.i(" 转向：聊天面板被点开了，点空白关掉")
            return true
        }
        val w = Screen.gameWidth
        val h = Screen.gameHeight
        val m = (w * magRatio).coerceIn(w * 0.08f, w * 0.28f)
        // 起点固定落在**右侧空白区**（0.66~0.74），避开左侧气泡列和底部按键
        val cx = w * 0.70f
        // 扫一遍候选高度，挑一个**整条线都不压气泡/文字/按键**的 y（用户 12-07：转屏误点气泡）
        val hazards = targets.filter {
            it.name == "bubble" || it.name == "chat_text" || it.name == "input" ||
                it.name == "send" || it.name == "jump" || it.name == "interact"
        }
        val dir = if (turnDir > 0) 1f else -1f
        val x1 = (cx - dir * m / 2f).coerceIn(w * 0.35f, w * 0.90f)
        val x2 = (cx + dir * m / 2f).coerceIn(w * 0.35f, w * 0.90f)
        val lo = minOf(x1, x2); val hi = maxOf(x1, x2)
        fun clearAt(yPx: Float): Boolean = hazards.none { t ->
            val ty = t.p.y / 1000f * h
            val th = t.h / 1000f * h * 0.6f
            val tx = t.p.x / 1000f * w
            val tw = t.w / 1000f * w * 0.6f
            kotlin.math.abs(ty - yPx) < th / 2 + h * 0.02f && (tx > lo - tw && tx < hi + tw)
        }
        val cands = listOf(h * 0.34f, h * 0.28f, h * 0.42f, h * 0.22f, h * 0.50f)
        val cy = cands.firstOrNull { clearAt(it) } ?: (h * 0.30f)
        if (!clearAt(cy)) Logx.i(" 转向：附近全是气泡/按键，没找到完全干净的路径")
        svc.swipe(x1, cy, x2, cy, 220)
        turnNextTs = now + 240
        return true
    }

    /**
     * 取**头顶名字**（用户 12-07：名字在节点树里，我们聊天就是这么确认名字的）。
     *
     * 树里每行都有 (文本, y, x)；名字标签就在玩家头顶上方一点。
     * 判据（按可靠度从高到低）：
     *   ① 文本已在 NameLearner 学过的名字库里 → 直接认
     *   ② 2~8 个字、全是名字允许的字符、不在 UI 黑名单 → 当候选
     * 位置：横向差 <70（千分位）、纵向在玩家上方 10~140 之间，取最近的。
     */
    private fun nameAbove(t: Target): String? {
        val cy = t.p.y
        val cx = t.p.x
        // ① 节点树（名字就是树的文本行，且**带坐标**，能横向对齐）
        val tree = lastPanelRows.filter { r ->
            val s0 = r.text.trim()
            s0.length in 2..9 && r.y < cy - 4 && cy - r.y < 150 &&
                kotlin.math.abs(r.x - cx) < 80 &&
                s0.all { it.code in 0x4E00..0x9FFF || it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
        }
        if (tree.isNotEmpty()) {
            val known = tree.filter { NameLearner.names.contains(it.text) }
            return (known.minByOrNull { it.y } ?: tree.minByOrNull { it.y })?.text
        }
        // ② 退回 OCR 行
        val rows = lastReadRows
        if (rows.isEmpty()) return null
        val cands = rows.filter { (txt, y, x) ->
            val s0 = txt.trim()
            s0.length in 2..8 && kotlin.math.abs(x - cx) < 70 &&
                y < cy - 8 && cy - y < 140 &&
                s0.all { it.code in 0x4E00..0x9FFF || it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
        }
        val known = cands.filter { NameLearner.names.contains(it.first.trim()) }
        return (known.minByOrNull { it.second }?.first ?: cands.minByOrNull { it.second }?.first)?.trim()
    }

    /**
     * 是不是**坐在椅子上**（用户 12-07 提供判据）：
     * 坐下时**自己头顶会出现"三点"聊天气泡图标**（桌子聊天用的那个），
     * 比识别椅子本身可靠得多——光遇椅子千奇百怪，YOLO 标不全。
     */
    private fun isSitting(targets: List<Target>, self: Target): Boolean {
        val sx = self.p.x / 1000f
        val sy = self.p.y / 1000f
        return targets.any {
            if (it.name != "bubble" || it.conf < 0.20f) return@any false   // 只判"在不在坐"，置信度可以低
            val bx = it.p.x / 1000f
            val by = it.p.y / 1000f
            // 排除左下角的 UI 聊天按键（触发聊天时会短暂出现，用户 12-07 提醒）
            if (bx < 0.28f && by > 0.72f) return@any false
            kotlin.math.abs(bx - sx) < 0.12f && by < sy && (sy - by) < 0.45f
        }
    }

    /**
     * 气泡是不是"挂在某个玩家头上"（用户 12-07：陌生人只说「……」，内容是看不见的，
     * 所以不能靠文字内容判断是跟谁在说话；要看气泡有没有对应的玩家）。
     * 返回气泡正下方最近的那个玩家。
     */
    private fun playerUnderBubble(bubble: Target, targets: List<Target>): Target? {
        val bx = bubble.p.x / 1000f
        val by = bubble.p.y / 1000f
        val selfT = detectSelf(targets)
        return targets.filter { (it.name == "player_lit" || it.name == "player_dark") }
            .filter { it !== selfT }                                // **不能是自己**（自己的气泡主人是自己）
            .filter { it.p.y / 1000f > by }                         // 在气泡下方
            .filter { kotlin.math.abs(it.p.x / 1000f - bx) < 0.14f } // 横向对得上
            .minByOrNull { it.p.y / 1000f - by }                    // 最近的那个
    }

    /**
     * 认自己：周围一堆陌生人挤在一起时分不清谁是"我"（用户 12-07 的建议）。
     * 做法：**轻推一下摇杆**，比较推前/推后两帧玩家位置——**位移最大的那个就是自己**。
     * 代价：一次 2 帧 + 一次 200ms 推杆；只在自认不确定时调用。
     */
    private fun identifySelfByMove(targets: List<Target>): Target? {
        val players = targets.filter { it.name == "player_lit" || it.name == "player_dark" }
        if (players.size < 2) return players.maxByOrNull { it.conf }
        val svc = SkyAccessibilityService.instance ?: return players.maxByOrNull { it.p.y }
        val joy = pickJoystick(targets) ?: return players.maxByOrNull { it.p.y }
        val before = players.associate { it to (it.p.x to it.p.y) }
        try {
            val sx = Screen.toPxX(joy.p.x); val sy = Screen.toPxY(joy.p.y)
            val R = Screen.gameWidth * 0.10f
            svc.dragHold(sx, sy, sx, sy - R * 0.8f, 80, 200)
            val bmp2 = grabFrame() ?: return players.maxByOrNull { it.p.y }
            val l2 = VisionLocal.analyze(bmp2, withOcr = false)
            var bestD = -1f; var best: Target? = null
            for (t in before.keys) {
                val now2 = l2.targets.filter { it.name == t.name }
                    .minByOrNull { p -> val dx = p.p.x / 1000f - t.p.x / 1000f; val dy = p.p.y / 1000f - t.p.y / 1000f; dx * dx + dy * dy }
                    ?: continue
                val dx = now2.p.x / 1000f - t.p.x / 1000f
                val dy = now2.p.y / 1000f - t.p.y / 1000f
                val dist = dx * dx + dy * dy
                if (dist > bestD) { bestD = dist; best = now2 }
            }
            if (best != null && bestD > 0.0004f) {
                Logx.i(" 认自己：推动后位移最大的是 (${best.p.x},${best.p.y})，位移 ${"%.3f".format(Math.sqrt(bestD.toDouble()))}")
                selfPosX = best.p.x / 1000f
                selfPosY = best.p.y / 1000f
                return best
            }
        } catch (_: Throwable) {}
        return players.maxByOrNull { it.p.y }
    }

    /**
     * 刹车：往**反方向**短促拉一下（用户 12-07：光遇有惯性，该停时要反拉）。
     * 摇杆往下 = 后退，160ms 足够压强，长了会倒退过头。
     */
    private fun brake(targets: List<Target>) {
        if (walkPushed <= 0) return          // 还没走过，不需要刹车
        val svc = SkyAccessibilityService.instance ?: return
        val joy = pickJoystick(targets) ?: return
        try {
            val sx = Screen.toPxX(joy.p.x)
            val sy = Screen.toPxY(joy.p.y)
            val R = Screen.gameWidth * 0.10f
            // 用户 12-07：反方向拉 300ms 以内就够停住（原来 160ms 偏轻）
            svc.dragHold(sx, sy, sx, sy + R * 0.9f, 60, 220)
        } catch (_: Throwable) {}
    }

    /** 起一个任务（暂停逻辑由通用调度负责，任务本身不用管） */
    private fun startTask(name: String, arg1: String, arg2: String, budgetMs: Long, now: Long) {
        // 2026-12-15：思考操控（AgentLoop）接管时，旧的 walk/seek 任务一律不启动（单方向盘，防互抢）
        if ((name == "walk" || name == "seek") && Config.smartControlEnabled && Config.agentLoopEnabled) {
            Logx.i("大脑接管中：忽略旧任务 $name（${if (arg1.isNotBlank()) arg1 else arg2}）")
            return
        }
        taskName = name
        if (name == "walk") lastWalkCmdTs = now
        taskArg1 = arg1
        taskArg2 = arg2
        // 2026-12-15 用户：每个任务都要有执行时间上限 —— 走到人 6.5s 足够（原来 20s 会一直按着摇杆走过头）
        val capped = if (name == "walk") {
            val isPerson = arg1.startsWith("player") || (arg1.isBlank() && arg2.isBlank())
            if (isPerson) kotlin.math.min(budgetMs, 6_500L)
            else if (arg1.startsWith("gate_")) kotlin.math.min(budgetMs, 18_000L)   // 问模型+走+推+验证
            else kotlin.math.min(budgetMs, 12_000L)
        } else budgetMs
        if (capped != budgetMs) Logx.i(" 时间上限：$name $arg1/${arg2.take(12)} ${budgetMs / 1000}s → ${capped / 1000}s")
        taskUntil = now + capped
        taskPausedSince = 0L
        walkAskTs = 0L
        walkLostTs = 0L
        walkLastH = 0f
        walkNextTs = 0L
        walkRateK = 0.0
        walkPrevH = 0f
        walkLastHold = 0L
        walkArriveH = 0.36f
        lockX = -1f; lockY = -1f; lockSeenTs = 0L; walkSwapCnt = 0
        tracks.clear(); targetTrackId = -1
        walkTurnSign = 1
        walkLastOff = 0f
        walkHoldBoost = 1.0f
        walkPushed = 0
        walkStuckCount = 0
        VisionLocator.reset()
        ColorTracker.reset()
        // 门任务模型框清空（每次都重新问模型）
        walkVlmL = 0f; walkVlmT = 0f; walkVlmR = 0f; walkVlmB = 0f; walkVlmTs = 0L
        walkVlmPush = 0; walkFirstWaitTs = 0L
        // 2026-12-15：agent 底座 —— 读落盘记忆、清恢复/验证状态、给门任务起计划
        NavBrain.load()
        NavBrain.resetRecover()
        NavBrain.resetVerify()
        if (name == "walk" && arg1.startsWith("gate_")) {
            NavBrain.planStart("去门 $arg1（${NavBrain.gateStat(arg1)}）", listOf("模型定位门", "走到门", "进门", "验证进图"))
        }
        Logx.ai(" 任务开始：$name（${if (arg1.isNotBlank()) arg1 else arg2}，预算 ${budgetMs / 1000}s）")
    }

    /** 结束任务（完成/超时/被叫停都走这里，保证状态干净） */
    private fun endTask(why: String) {
        if (taskName.isNotEmpty()) Logx.ai(" 任务结束：$taskName（$why）")
        // 2026-12-15：计划收尾 + 门任务失败记账（成功已在 simpleWalk 记过，别重复记）
        if (taskName == "walk" && taskArg1.startsWith("gate_") &&
            why != "进门" && why != "进门未验证") {
            NavBrain.noteGate(taskArg1, false, why)
        }
        NavBrain.planEnd(why == "进门", why)
        // 2026-12-15：任务一结束就收尾 —— 不然聊天气泡/动作栏占着半屏，下一拍又在面板上划屏+推杆
        try {
            val svc = SkyAccessibilityService.instance
            if (svc != null && taskName == "walk") {
                svc.tap(Screen.gameWidth * 0.30f, Screen.gameHeight * 0.10f, 60)   // 左上天空空白：收面板（0.85,0.15 实测会点到地图按钮）
            }
        } catch (_: Throwable) {}
        walkPushed = 0
        walkStuckCount = 0
        walkPrevH = 0f
        walkLastHold = 0L
        walkNextTs = 0L
        walkAlignFail = 0
        walkLastOff = 0f
        walkTurnSign = 1
        exploreCooldownTs = SystemClock.elapsedRealtime() + 2500L
        taskName = ""
        taskArg1 = ""
        taskArg2 = ""
        taskUntil = 0L
        taskPausedSince = 0L
    }

    /** 任务分发：以后加点火/收集/坐下，就在这里加一个分支 */
    private fun tickTask(targets: List<Target>, now: Long): Boolean = when (taskName) {
        "walk" -> walkToTarget(targets, now)
        "seek" -> seekTarget(targets, now)
        else -> false
    }

    /**
     * 「找人」任务（用户 12-07：开了自主探索 → 转到目标就顺手转过去走）。
     * 每帧：小步转 → 一旦画面里有人且偏得不多 → **立刻切成走路任务**。
     */
    private fun seekTarget(targets: List<Target>, now: Long): Boolean {
        val self = detectSelf(targets)
        if (selfName.isBlank()) tapSelfReadName(targets, now)   // 用户 12-07：先叫一下再找

        // ① **只要画面里出现了另一个人，立刻转成"走过去"**
        //    之前要求"偏差<30% 才走"，而偏差是相对自己算的（自己在 66% 位置），
        //    人站正中间时算出来 32% → 永远不满足 → 一直在转（用户 12-07 实测）。
        //    偏差交给 walk 任务自己修（它偏 >28% 会先转视角对准）。
        val selfKey = self?.let { it.p.x to it.p.y }
        val others = targets.filter {
            (it.name == "player_lit" || it.name == "player_dark") &&
                (it.p.x to it.p.y) != selfKey && it.h < 550
        }
        if (others.isNotEmpty()) {
            // **只认叫我的人**（用户 12-07：陌生人也是 player_lit，不能见人就冲）
            val freshPartner = partnerName.isNotBlank() &&
                System.currentTimeMillis() - partnerTs < 60_000L
            val mate = if (freshPartner) others.firstOrNull { t ->
                val nm = nameAbove(t) ?: return@firstOrNull false
                namesLookSame(nm, partnerName)
            } else null
            // 没有伙伴线索、且画面里只有一个别人 → 那多半就是要找的人
            val onlyOne = !freshPartner && others.size == 1
            val pick = mate ?: if (onlyOne) others[0] else null
            if (pick != null) {
                Logx.ai(" 找人：锁定「${nameAbove(pick) ?: if (onlyOne) "唯一的人" else partnerName}」→ 走过去")
                lockX = pick.p.x / 1000f; lockY = pick.p.y / 1000f; lockSeenTs = now
                startTask("walk", "player_lit", "", SmartControl.FOLLOW_BUDGET_MS, now)
                return true
            }
            Logx.i(" 找人：画面里有 ${others.size} 个陌生人，没有叫我的人 → 不盲目过去")
        }

        // ② 树里 20 秒内有消息 = 方向对了（辅助判据），停转但**没有目标就先不走**
        if (System.currentTimeMillis() - lastTreeMsgTs < 20_000L) {
            Logx.ai(" 找人：树里 20 秒内有消息，方向应该对了 → 停止转圈")
            endTask("树里有消息")
            exploreCooldownTs = now + 8_000L      // 别 2 秒后又开始转
            return true
        }

        // ③ 都没看到 → 继续小步转
        turnStep(now, 0.14f, targets)
        return true
    }

    /** 目标文字里的物品/地名词 → YOLO 类（用户 12-15：门按地名精确对应，八门从左到右） */
    private fun hintClassList(hintTxt: String): List<String> = when {
        hintTxt.contains("蜡烛") || hintTxt.contains("烛火") ->
            listOf("candle", "white_candle", "season_candle")
        hintTxt.contains("云野") -> listOf("gate_prairie")
        hintTxt.contains("雨林") -> listOf("gate_forest")
        hintTxt.contains("霞谷") -> listOf("gate_valley")
        hintTxt.contains("墓土") || hintTxt.contains("暮土") -> listOf("gate_wasteland")
        hintTxt.contains("禁阁") -> listOf("gate_vault")
        hintTxt.contains("晨岛") -> listOf("gate_isle")
        hintTxt.contains("伊甸") || hintTxt.contains("暴风眼") -> listOf("gate_eden")
        hintTxt.contains("云巢") || hintTxt.contains("遇境") -> listOf("gate_aviary")
        hintTxt.contains("门") ->
            listOf("gate_prairie", "gate_forest", "gate_valley", "gate_isle",
                   "gate_wasteland", "gate_aviary", "gate_vault", "gate_eden")
        hintTxt.contains("桌") || hintTxt.contains("台") || hintTxt.contains("石凳") ->
            listOf("bench_stone", "bench_wood", "bench_other")
        hintTxt.contains("先祖") || hintTxt.contains("灵") -> listOf("spirit")
        hintTxt.contains("光翼") -> listOf("winged_light")
        hintTxt.contains("龙") -> listOf("dragon")
        else -> emptyList()
    }

    /**
     * 门牌校验（2026-12-15 真机）：站到门口时屏幕底部会显示地名（"雨林"…）。
     * 实测 YOLO 会把晨岛门认成 gate_forest → 必须用 OCR 门牌兜底。
     * @return 站的是别的门时返回其地名；相符 / 读不到门牌 → null
     */
    private val ORD = listOf("晨岛", "云野", "雨林", "云巢", "霞谷", "墓土", "禁阁")

    private fun gateWantName(cls: String): String? = when (cls) {
        "gate_isle" -> "晨岛"; "gate_prairie" -> "云野"; "gate_forest" -> "雨林"
        "gate_aviary" -> "云巢"; "gate_valley" -> "霞谷"; "gate_wasteland" -> "墓土"
        "gate_vault" -> "禁阁"; "gate_eden" -> "伊甸"; else -> null
    }

    /** OCR 读屏底门牌地名（站到门口才显示）；读不到 null */
    private fun gateLabelShown(): String? {
        val bmp = try { grabFrame() } catch (_: Throwable) { null } ?: return null
        val texts = try { VisionLocal.detectUi(bmp).texts } catch (_: Throwable) { emptyList() }
        return ORD.firstOrNull { nm -> texts.any { it.contains(nm) } }
    }

    private fun gateLabelMismatch(gateCls: String): String? {
        val want = when (gateCls) {
            "gate_isle" -> "晨岛"; "gate_prairie" -> "云野"; "gate_forest" -> "雨林"
            "gate_aviary" -> "云巢"; "gate_valley" -> "霞谷"; "gate_wasteland" -> "墓土"
            "gate_vault" -> "禁阁"; "gate_eden" -> "伊甸"; else -> return null
        }
        val bmp = try { grabFrame() } catch (_: Throwable) { null } ?: return null
        val texts = try { VisionLocal.detectUi(bmp).texts } catch (_: Throwable) { emptyList() }
        val names = listOf("晨岛", "云野", "雨林", "云巢", "霞谷", "墓土", "禁阁")
        val shown = names.firstOrNull { nm -> texts.any { it.contains(nm) } } ?: return null
        return if (shown == want) null else shown
    }

    /**
     * 极简走路环（2026-12-15，照真机 pw.py 成功方案搬进来，类目标专用）：
     *   截图(YOLO targets) → 自己 x + 目标 x → dx → |dx|<=0.10 直推，否则斜推 → 够近就到位
     * 不转相机、不做对准分支、不猜涨跌；看不到才小步转。
     */
    private fun simpleWalk(targets: List<Target>, now: Long): Boolean {
        val svc = SkyAccessibilityService.instance ?: return false
        // 2026-12-15：意外 UI 自恢复（空白→返回→放弃）；聊天面板/输入框开着时一切操作都会被面板吃掉
        if (NavBrain.recover(targets, now, { closePanelByBlankTap(targets) }, { svc.pressBack() })) {
            if (NavBrain.recoverFailed()) { endTask("意外界面关不掉"); return true }
            walkNextTs = now + 350
            return true
        }
        val isGate = taskArg1.startsWith("gate_")
        val self = detectSelf(targets)
        val selfX = self?.let { it.p.x / 1000f } ?: 0.40f
        // 门任务（2026-12-15 用户）：**不靠 YOLO 门类（实测错认）也不靠 OCR 门牌** ——
        //   让模型思考：带门的描述问当前生效视觉模型「这扇门在哪」→ 拿模型给的框走 → 贴近就进。
        //   模型框每 6 秒刷一次（避免走偏后还盯着旧框）。
        if (isGate) {
            val hitNow = VisionLocator.poll()
            if (hitNow != null) {
                walkVlmL = hitNow.l; walkVlmT = hitNow.t; walkVlmR = hitNow.r; walkVlmB = hitNow.b
                walkVlmTs = now
                walkVlmPush = 0
                walkVlmStreak = 0
                walkFirstWaitTs = 0L
                Logx.i(" 移动：模型框 ${taskArg1} (${((hitNow.l + hitNow.r) / 2 * 100).toInt()}%,${((hitNow.t + hitNow.b) / 2 * 100).toInt()}%) 高 ${((hitNow.b - hitNow.t) * 100).toInt()}%")
                NavBrain.planStep(1, "（模型框 ${((hitNow.b - hitNow.t) * 100).toInt()}%）")
            }
            // 没框 / 框过了 6 秒 → 问模型；等不到要有兜底（修 #3：不再原地干等 12 秒）
            if (walkVlmTs == 0L || now - walkVlmTs > 6000L) {
                if (!VisionLocator.available()) {
                    if (walkFirstWaitTs == 0L) {
                        walkFirstWaitTs = now
                        Logx.i(" 移动：视觉定位器不可用（未开视觉/冷却中）→ 600ms 后再看")
                        return true
                    }
                    if (now - walkFirstWaitTs > 800L) {
                        Logx.i(" 移动：模型不可用 → 结束本任务（不瞎走）")
                        NavBrain.planEnd(false, "视觉不可用")
                        endTask("视觉不可用"); return true
                    }
                    return true
                }
                if (walkFirstWaitTs == 0L) walkFirstWaitTs = now
                if (now - walkAskTs > 1500L) {
                    walkAskTs = now
                    val e = ClassCatalog.get(taskArg1)
                    val desc = if (e != null) "${e.cn}（${e.look}）" else taskArg1
                    val bmp = try { grabFrame() } catch (_: Throwable) { null }
                    if (bmp != null) Thread { VisionLocator.locate(bmp, desc) }.start()
                    Logx.i(" 移动：问模型 ${taskArg1} 在哪（${if (e != null) e.cn else "?"}）")
                }
                // 等 3.5 秒仍无框 → 换视角再问（门可能不在当前朝向里）
                if (walkVlmTs == 0L && now - walkFirstWaitTs > 3500L) {
                    walkFirstWaitTs = now
                    turnDir = 1
                    turnStep(now, 0.10f, targets)
                    Logx.i(" 移动：等模型 3.5s 没框 → 小步转视角再问")
                }
                if (walkVlmTs == 0L || now - walkVlmTs > 15000L) return true
            }
            val cxM = (walkVlmL + walkVlmR) / 2f
            val hM = walkVlmB - walkVlmT
            val dxM = (cxM - selfX) * 2f
            // 够大且对准（|dx|≤0.16）才进门直推；够大但偏一侧 → 继续斜走先对准（不能偏着直推）
            if (hM >= 0.42f && (kotlin.math.abs(dxM) <= 0.16f || walkVlmPush > 0)) {
                // 修 #1：不是推 1 拍就收 — 直推 2 拍（各 900ms、隔 1.1s 观察）后再验证
                if (walkVlmPush < 2) {
                    if (now >= walkNextTs) {
                        val joyM = pickJoystick(targets)
                        if (joyM != null) {
                            val sxM = Screen.toPxX(joyM.p.x); val syM = Screen.toPxY(joyM.p.y)
                            val RM = Screen.gameWidth * 0.10f
                            svc.dragHold(sxM, syM, sxM, syM - RM * 0.95f, 80, 900)
                            walkNextTs = now + 1100
                            walkVlmPush += 1
                            if (walkVlmPush == 1) {
                                Logx.ok("✅ 到位：${taskArg1}（模型框高 ${(hM * 100).toInt()}%）→ 进门直推 2 拍")
                                NavBrain.planStep(2, "（框高 ${(hM * 100).toInt()}% → 进门）")
                            }
                        }
                    }
                    return true
                }
                if (now < walkNextTs) return true
                // 修 #2：重新抓一帧 YOLO 验证（不能用推之前的 targets）；残留遇境门 <2 = 真进去了
                val fresh = try { grabFrame()?.let { YoloDetector.detect(it) } } catch (_: Throwable) { null }
                val gAfter = fresh?.count { it.name.startsWith("gate_") } ?: -1
                val entered = gAfter in 0..1
                NavBrain.planStep(3, "（进门后残留门 ${if (gAfter < 0) "?" else gAfter} 扇）")
                NavBrain.noteGate(taskArg1, entered, if (entered) "模型框进门+验证" else "推完仍见遇境门")
                NavBrain.planEnd(entered, if (entered) "进门成功" else "推完未进图")
                endTask(if (entered) "进门" else "进门未验证"); return true
            }
            if (now < walkNextTs) return true
            val joy = pickJoystick(targets) ?: return false
            val sx = Screen.toPxX(joy.p.x); val sy = Screen.toPxY(joy.p.y)
            val R = Screen.gameWidth * 0.10f
            val lat = dxM.coerceIn(-1f, 1f)
            val ex = sx + lat * R * 0.9f
            val ey = sy - R * (0.95f - 0.30f * kotlin.math.abs(lat))
            val hold = if (kotlin.math.abs(lat) <= 0.10f) 700L else 550L
            svc.dragHold(sx, sy, ex, ey, 90, hold)
            walkNextTs = now + hold + 130
            walkPushed += 1
            walkVlmStreak += 1
            Logx.ai(" 移动：模型框 dx=${(dxM * 100).toInt()}% 高 ${(hM * 100).toInt()}% → ${if (kotlin.math.abs(lat) <= 0.10f) "直推" else "斜推"} ${hold}ms（连推 ${walkVlmStreak}）")
            // 2026-12-15 用户：同方向连推 ≥4 次还没进展 → 别一直按住不松！停 1.3s + 小转视角 + 清框重问模型
            if (walkVlmStreak >= 4) {
                walkVlmStreak = 0
                walkVlmTs = 0L; walkFirstWaitTs = 0L
                walkNextTs = now + 1300
                turnDir = 1
                turnStep(now, 0.10f, targets)
                Logx.i(" 移动：同向连推 4 次无进展 → 停 1.3s + 转视角 + 重问模型")
                return true
            }
            // ② 动作级验证：连着 2 拍框高不涨 → 没生效 → 跳一下脱困 + 重问模型
            if (NavBrain.verifyStep(hM)) {
                Logx.i("验证：连推 2 拍模型框高不涨（${(hM * 100).toInt()}%）→ 没生效，跳一下脱困并重问模型")
                val jj = targets.firstOrNull { it.name == "jump" }
                if (jj != null) svc.tap(Screen.toPxX(jj.p.x), Screen.toPxY(jj.p.y), 80)
                NavBrain.resetVerify()
                walkVlmTs = 0L
                walkFirstWaitTs = 0L
                walkNextTs = now + 900
            }
            return true
        }
        // 跟人（taskArg1 空）：对方 = 除自己外的 player_lit/dark；
        //   自己 = detectSelf（贴底/最大靠下）→ 排除"和它 x 相近且高度相近"的框
        val personGoal = taskArg1.isBlank() || taskArg1.startsWith("player")
        val t0 = targets.filter {
            val nameOk = if (personGoal) (it.name == "player_lit" || it.name == "player_dark")
                         else it.name == taskArg1
            nameOk && (self == null || !(kotlin.math.abs(it.p.x / 1000f - selfX) <= 0.04f &&
                kotlin.math.abs(it.h - self.h) <= 100))
        }.maxByOrNull { it.conf }
        val t = t0
        if (t == null) {
            if (walkSimpleLostTs == 0L) walkSimpleLostTs = now
            if (now - walkSimpleLostTs > 6000L) {
                walkSimpleLostTs = 0L
                endTask("找不到 ${taskArg1.ifBlank { "人" }}"); return true
            }
            if (now >= walkNextTs) {
                turnDir = 1
                turnStep(now, 0.12f, targets)
                walkNextTs = now + 450
                Logx.i(" 移动：看不到 ${taskArg1} → 小步转找")
            }
            return true
        }
        walkSimpleLostTs = 0L
        val cx = t.p.x / 1000f
        val hh = t.h / 1000f
        val dx = (cx - selfX) * 2f

        // 门到位 → 门牌 OCR 校验（目标名 vs 站着的门名）
        if (isGate && hh >= 0.45f) {
            val want = gateWantName(taskArg1)
            val shown = gateLabelShown()
            if (want != null && shown != null && shown != want) {
                if (now - walkGateTurnTs > 900L) {
                    walkGateTurnTs = now
                    val d = ORD.indexOf(want) - ORD.indexOf(shown)
                    turnDir = if (d > 0) 1 else -1
                    Logx.ai(" 门牌校验：站的是【${shown}门】，要【${want}门】→ 朝${if (d > 0) "右" else "左"}转找")
                    turnStep(now, 0.24f, targets)
                    walkNextTs = now + 500
                    return true
                }
                return true
            }
            Logx.ok("✅ 到位：${taskArg1}（门牌=${shown ?: "未读清"}）高 ${(hh * 100).toInt()}%")
            brake(targets)
            endTask("到位")
            return true
        }
        if (!isGate && hh >= 0.38f) {
            Logx.ok("✅ 到位：${taskArg1.ifBlank { t.name }} 高 ${(hh * 100).toInt()}% 偏 ${(dx * 100).toInt()}%")
            brake(targets)
            endTask("到位")
            return true
        }
        if (now < walkNextTs) return true
        val joy = pickJoystick(targets) ?: return false
        val sx = Screen.toPxX(joy.p.x); val sy = Screen.toPxY(joy.p.y)
        val R = Screen.gameWidth * 0.10f
        val lat = dx.coerceIn(-1f, 1f)
        val ex = sx + lat * R * 0.9f
        val ey = sy - R * (0.95f - 0.30f * kotlin.math.abs(lat))
        val hold = if (kotlin.math.abs(lat) <= 0.10f) 700L else 550L
        svc.dragHold(sx, sy, ex, ey, 90, hold)
        walkNextTs = now + hold + 130
        walkPushed += 1
        Logx.ai(" 移动：${t.name}${if (taskArg1.isNotBlank()) "(目标$taskArg1)" else "（跟人）"} 高 ${(hh * 100).toInt()}% dx=${(dx * 100).toInt()}% → ${if (kotlin.math.abs(lat) <= 0.10f) "直推" else "斜推"} ${hold}ms")
        return true
    }

    private fun walkToTarget(targets: List<Target>, now: Long): Boolean {
        val svc = SkyAccessibilityService.instance ?: return false
        // 2026-12-15 用户：**所有 walk 都走极简环**（类目标 + 跟人），旧的一堆分支（含 200ms 推不动就后退）彻底弃用
        return simpleWalk(targets, now)
        // 2026-12-15：聊天面板占半屏时走路 = 划屏落在面板上（转不动+点气泡）。
        // 实测：回话流程刚发完（16:36:59 发送④）→ 16:37:05 就开 walk，面板还在 → 偏 -109% 换向死循环。
        if (chatPanelOpen(targets)) {
            closePanelByBlankTap(targets)
            walkNextTs = now + 700
            Logx.i(" 移动：聊天面板开着 → 先点空白关掉，这一拍不动")
            return true
        }

        var boxL = -1f; var boxT = 0f; var boxR = 0f; var boxB = 0f
        var got = false

        // 三条取框路径（用户 12-07 的 bug：AI 给了"跟过去"但类名留空 → 原来直接去等气泡，
        // 明明"检测到 2 个玩家"却不看，1.5 秒就放弃。现在空类名 = 跟人，先找人）
        // 用户 12-15：文字没命中任何物品词（"示例玩家那边""来我这里"）→ 也走跟人这套
        //   （原来只有两个参数都空才走 → "示例玩家那边"漏到自由分支去问 VLM，必败）
        val hintCls0 = if (taskArg1.isBlank()) hintClassList(taskArg2) else emptyList()
        val isPersonIntent = taskArg1.isBlank() && (taskArg2.isBlank() || hintCls0.isEmpty())
        if (isPersonIntent || taskArg1.startsWith("player")) {
            val selfBox = detectSelf(targets)
            val pool = targets.filter { it.name == "player_lit" || it.name == "player_dark" }
                .filter { t ->
                    // **头顶名字是我的名字 → 就是我自己**（用户 12-07 视频实锤：
                    // 660 帧之后锁的就是头顶写着 DeepSeek 的自己，位置判据全失效）
                    if (selfName.isNotBlank() && isMeByName(t, selfBox)) return@filter false
                    // **头顶有我们自己发的气泡/坐椅图标 → 那是我们自己**（亮度+平整度，2026-12-07 标定）
                    if (hasOwnPanelAbove(t, targets)) return@filter false
                    if (t.h > 550) return@filter false      // 框高 >55%：那是自己（别人不可能这么近）
                    if (selfBox == null) true else {
                        val dx = t.p.x / 1000f - selfBox.p.x / 1000f
                        val dy = t.p.y / 1000f - selfBox.p.y / 1000f
                        dx * dx + dy * dy > 0.004f          // 离自己 6% 以内 = 自己，排除
                    }
                }
            // ---- 轨迹关联：每个人一个 id，靠"离上次位置近"续上，**不靠 conf 重挑** ----
            val idOf = HashMap<Target, Int>()
            val used = HashSet<Int>()
            pool.forEach { t ->
                val tx = t.p.x / 1000f; val ty = t.p.y / 1000f
                val hit = tracks.entries
                    .filter { it.key !in used && now - it.value.third < 8000L }
                    .minByOrNull { e ->
                        val dx = tx - e.value.first; val dy = ty - e.value.second
                        dx * dx + dy * dy
                    }
                val ok = hit != null &&
                    ((tx - hit.value.first).let { it * it } + (ty - hit.value.second).let { it * it }) < 0.02
                if (ok) { idOf[t] = hit!!.key; used.add(hit.key) }
            }
            pool.forEach { t ->
                if (t !in idOf) { idOf[t] = nextTrackId; nextTrackId += 1 }
                tracks[idOf[t]!!] = Triple(t.p.x / 1000f, t.p.y / 1000f, now)
            }
            tracks.entries.removeAll { now - it.value.third > 8000L }

            // ---- 目标：已有轨迹就认死它；没有才新挑 ----
            var d: Target? = if (targetTrackId >= 0) pool.firstOrNull { idOf[it] == targetTrackId } else null
            if (d == null) {
                // 已经锁过人、现在暂时看不到 → **保持等待，不换人**（用户 12-07：换人就会往回走）
                if (targetTrackId >= 0 && now - lockSeenTs < 8000L) {
                    if (walkLostTs == 0L) walkLostTs = now
                    return true          // 交给"丢失→转视角找"那段
                }
                // 新挑：优先"正在跟我说话的人"（气泡主人 / 名字对得上），其次离屏幕中间近
                val byBubble = pool.firstOrNull { t ->
                    val nm = nameAbove(t)
                    (nm != null && partnerName.isNotBlank() && namesLookSame(nm, partnerName)) ||
                        targets.any { b ->
                            (b.name == "bubble" || b.name == "chat_text") &&
                                kotlin.math.abs(b.p.x / 1000f - t.p.x / 1000f) < 0.14f &&
                                b.p.y / 1000f < t.p.y / 1000f
                        }
                }
                d = byBubble ?: pool.minByOrNull { kotlin.math.abs(it.p.x / 1000f - 0.5f) }
                if (d != null) {
                    targetTrackId = idOf[d] ?: -1
                    val side = if (d.p.x / 1000f < 0.5f) "左" else "右"
                    Logx.i(" 移动：选目标 → ${side}侧 (${d.p.x},${d.p.y}) 轨迹#$targetTrackId" +
                        (nameAbove(d)?.let { " 名字=$it" } ?: ""))
                }
            }
            if (d != null && selfName.isNotBlank() && isMeByName(d, selfBox)) {
                val nm = nameAbove(d)
                Logx.i(" 移动：锁到的「$nm」确认是我自己 → 放掉")
                lockX = -1f; lockY = -1f
                d = null
            }
            if (d != null) {
                // 换人保护：新目标离旧锁定位置太远（>25%）→ 需要连续 2 帧确认，避免一帧跳过去
                val jump = if (lockX >= 0f) {
                    val dx = d.p.x / 1000f - lockX
                    val dy = d.p.y / 1000f - lockY
                    Math.sqrt((dx * dx + dy * dy).toDouble()) > 0.25
                } else false
                if (jump) {
                    if (walkSwapCnt < 2) { walkSwapCnt++; return true }
                }
                walkSwapCnt = 0
                targetTrackId = idOf[d] ?: targetTrackId
                lockX = d.p.x / 1000f; lockY = d.p.y / 1000f; lockSeenTs = now
            }
            if (d == null) {
                // 人没检出 → 锁**最靠下**的气泡（聊天自下往上堆，最下面=最新一句）
                d = targets.filter { (it.name == "bubble" || it.name == "chat_text") && it.conf > 0.30f }
                    .filter { b -> val bx = b.p.x / 1000f; val by = b.p.y / 1000f
                                  !(bx < 0.28f && by > 0.72f) }          // 排除左下角聊天按键
                    .filter { b -> !isOwnPanel(b) }                     // 排除我们自己发的气泡
                    // **排除自己的气泡**（用户 12-07：我们回了"我过来了"，那个气泡也是气泡，
                    //  之前会锁到它 → 以为目标在身后 → 走一半往回走）
                    .filter { b ->
                        if (selfBox != null) {
                            val dx = b.p.x / 1000f - selfBox.p.x / 1000f
                            val dy = b.p.y / 1000f - selfBox.p.y / 1000f
                            if (dx * dx + dy * dy < 0.02f) return@filter false   // 就贴在自己头顶
                        }
                        // 该气泡位置上对应的树行文字，是不是我刚发的？
                        val treeTxt = lastPanelRows.filter {
                            kotlin.math.abs(it.y - b.p.y) < 45 && kotlin.math.abs(it.x - b.p.x) < 140
                        }.joinToString("") { it.text }
                        if (treeTxt.isNotBlank() && lastReplyText.isNotBlank() &&
                            (treeTxt.contains(lastReplyText.take(4)) || lastReplyText.contains(treeTxt.take(4)))
                        ) return@filter false
                        true
                    }
                    .maxByOrNull { it.p.y }
                if (d != null) {
                    // 气泡若挂在某个玩家头上 → 直接锁那个玩家（比锁气泡准）
                    val owner = playerUnderBubble(d, targets)
                    val src = owner ?: d
                    boxL = src.p.x / 1000f - src.w / 2000f; boxR = src.p.x / 1000f + src.w / 2000f
                    boxT = src.p.y / 1000f - src.h / 2000f
                    boxB = src.p.y / 1000f + src.h / 1000f + src.h / 2000f
                    got = true
                    walkArriveH = if (owner != null) 0.38f else 0.30f
                    Logx.i(" 移动：改锁气泡 (${d.p.x},${d.p.y})" + if (owner != null) " → 通到它下面的人" else "")
                }
            }
            if (d != null && !got) {
                boxL = d.p.x / 1000f - d.w / 2000f; boxR = d.p.x / 1000f + d.w / 2000f
                boxT = d.p.y / 1000f - d.h / 2000f; boxB = d.p.y / 1000f + d.h / 2000f
                got = true
                walkArriveH = 0.38f
                val nm = nameAbove(d)
                Logx.i(" 移动：锁人 ${d.name} (${d.p.x},${d.p.y}) conf=${(d.conf * 100).toInt()}%${if (nm != null) " 名字=$nm" else ""}")
            }
        } else if (taskArg1.isNotBlank()) {
            // 有类名：YOLO 直接给框（门/蜡烛/长椅/交互键…）
            val d = targets.filter { it.name == taskArg1 }.maxByOrNull { it.conf }
            if (d != null) {
                boxL = d.p.x / 1000f - d.w / 2000f; boxR = d.p.x / 1000f + d.w / 2000f
                boxT = d.p.y / 1000f - d.h / 2000f; boxB = d.p.y / 1000f + d.h / 2000f
                got = true
                walkArriveH = 0.38f
            }
        } else {
            // 用户 12-15 定的顺序：**先 YOLO 看有没有 → 没有才问 VLM**。
            // 自由描述里含已知名词（蜡烛/门/长椅/先祖/光翼/龙）→ 直接用 YOLO 框，不花模型调用。
            val wantCls: List<String> = hintCls0
            if (wantCls.isNotEmpty()) {
                val d = targets.filter { it.name in wantCls }.maxByOrNull { it.conf }
                if (d != null) {
                    boxL = d.p.x / 1000f - d.w / 2000f; boxR = d.p.x / 1000f + d.w / 2000f
                    boxT = d.p.y / 1000f - d.h / 2000f; boxB = d.p.y / 1000f + d.h / 2000f
                    got = true
                    walkArriveH = if (wantCls.first().startsWith("gate")) 0.45f else 0.30f
                    Logx.i(" 移动：YOLO 直接命中 ${d.name}（${d.p.x},${d.p.y}）→ 不用问模型")
                }
            }
            // YOLO 没有 → 老色块继续跟（本地、每帧免费）；再没有才问模型
            if (!got && ColorTracker.isSeeded()) {
                val bf = try { grabFrame() } catch (_: Throwable) { null }
                val tr = bf?.let { ColorTracker.update(it) }
                if (tr != null) {
                    // 到位判据用"面积相对种子"，不用绝对像素（小目标永远到不了绝对阈值）
                    if (tr.areaRatio >= 3.5f) {
                        Logx.ok("✅ 到位：${taskArg2} 面积 ${"%.1f".format(tr.areaRatio)}×（色块跟踪）")
                        ColorTracker.reset()
                        brake(targets)
                        endTask("到位")
                        return true
                    }
                    boxL = tr.l; boxT = tr.t; boxR = tr.r; boxB = tr.b
                    got = true
                    walkLastH = tr.h
                }
            }
            val hit = VisionLocator.poll()
            if (hit != null) {
                if (hit.h >= walkArriveH) {
                    Logx.ok("✅ 到位：${taskArg2} 占画面 ${(hit.h * 100).toInt()}%，刹车停")
                    brake(targets)
                    endTask("到位")
                    return true
                }
                // 2026-12-15：拿到模型的框就**取色**，之后靠色块每帧跟（实测省 3~4 倍模型调用）
                try {
                    grabFrame()?.let { bf ->
                        ColorTracker.seed(bf, ColorTracker.Track(hit.l, hit.t, hit.r, hit.b, 1f))
                    }
                } catch (_: Throwable) { }
                boxL = hit.l; boxT = hit.t; boxR = hit.r; boxB = hit.b
                got = true
                walkLastH = hit.h
            }
            if (SmartControl.enabled() && VisionLocator.available() &&
                now - walkAskTs > 1600L && !got) {
                walkAskTs = now
                val bmp = try { grabFrame() } catch (_: Throwable) { null }
                if (bmp != null) {
                    val hint = taskArg2
                    Thread { VisionLocator.locate(bmp, hint) }.start()
                }
            }
        }

        if (!got) {
            if (walkLostTs == 0L) {
                walkLostTs = now
                // 刚看不到 → 先刹住（用户 12-07：光遇有惯性，不刹就冲出去）
                brake(targets)
                Logx.ai(" 移动：目标消失，先刹住，转身找")
            }
            val lostMs = now - walkLostTs
            if (lostMs < 6000L) {
                // **走过头了**：转视角找（大概率走过去了，180° 往往就在背后）
                if (lostMs > 900L) {
                    // 门序（用户 12-15，遇境从左到右）：晨岛→云野→雨林→云巢→霞谷→墓土→禁阁
                    // 云巢只在遇境才有；这里只用来判"目标在所见门的左/右"，所以带不带云巢不影响方向
                    if (taskArg1.startsWith("gate_")) {
                        val ord = mapOf("gate_isle" to 0, "gate_prairie" to 1, "gate_forest" to 2,
                            "gate_aviary" to 3, "gate_valley" to 4, "gate_wasteland" to 5, "gate_vault" to 6)
                        val want = ord[taskArg1]
                        val seen = targets.filter { it.name in ord }.maxByOrNull { it.conf }
                        if (want != null && seen != null && want != ord[seen.name]) {
                            // turnDir>0 = 向右转（滑屏从左到右）
                            turnDir = if (want > ord[seen.name]!!) 1 else -1
                            Logx.i(" 转向：看到 ${seen.name}，目标 $taskArg1 在其${if (turnDir > 0) "右" else "左"}侧 → 朝${if (turnDir > 0) "右" else "左"}转")
                        }
                    }
                    turnStep(now, 0.18f, targets)      // 小步转，逐帧判断
                    Logx.ai(" 移动：${(lostMs / 1000).toInt()}s 没看到，小步转视角找（可能走过头了）")
                }
                return true
            }
            Logx.ai(" 移动：${if (taskArg1.isNotBlank()) taskArg1 else taskArg2} 6 秒找不到，放弃")
            endTask("目标丢失")
            walkLostTs = 0L
            return true
        }
        walkLostTs = 0L

        val h = (boxB - boxT).coerceAtLeast(0.001f)
        val selfT0 = detectSelf(targets)
        val refX0 = selfT0?.let { it.p.x / 1000f } ?: 0.5f
        val offNow = kotlin.math.abs(((boxL + boxR) / 2f - refX0) * 2f)
        // 到位判据：够近 **且** 在中间（用户 12-07：接近时该停下来调位置，别一头冲过去）
        // 用户 12-07 + 视频实测：**人已经贴在旁边时，不该因为"不够居中"继续原地转**。
        // 实测数据：框高 39~44% 而偏 32~36% → 旧判据(偏<=15%)永远不满足，一直转。
        // 新判据：够近(h>=阈值) 就停；偏太大(>60%) 说明框错了，不算。
        val neverMoved = walkPushed == 0 && h < 0.60f
        val gateTask = taskArg1.startsWith("gate_")
        val closeEnough = h >= walkArriveH && offNow <= (if (gateTask) 0.30f else 0.60f)
        // 或者：已经比较近、也大致居中、而且连推 2 次框高不再变大
        // 2026-12-15 模拟器实测：推不动有两种 —— ① 已经贴到可交互物（此时必亮"手"键）
        // ② 撞墙/走到地图边缘。旧代码把两种都当"到位"，于是撞墙时会停在原地，看起来像"半天不动"。
        val stuckByTarget = walkPushed >= 2 && h >= walkArriveH * 0.65f && offNow <= 0.30f &&
            walkPrevH > 0f && h <= walkPrevH * 1.02f
        val hasInteract = targets.any {
            it.name == "interact" || it.name == "hold_interact" || it.name == "sit_interact"
        }
        val stuck = stuckByTarget && hasInteract
        // 推不动 + 没有互动键 = 撞墙/边缘 → 点跳跃键脱困（用户 12-15：边缘要跳一下）
        if (stuckByTarget && !hasInteract && now - walkJumpTs > JUMP_CD_MS) {
            val j = targets.firstOrNull { it.name == "jump" }
            if (j != null) {
                svc.tap(Screen.toPxX(j.p.x), Screen.toPxY(j.p.y), 90)
                walkJumpTs = now
                walkPrevH = 0f                       // 跳完重新测距离
                walkNextTs = now + 700
                Logx.ai(" 移动：推不动且无互动键 → 点跳跃键脱困（多半在地图边缘）")
                return true
            }
        }
        // 2026-12-15：门任务到位前先核对门牌（OCR 读屏底地名）—— 实测 YOLO 把晨岛门认成 gate_forest，
        //   按类名走过去就进错图（"来雨林却进了晨岛"）。门牌不符 → 不算到位 → 右转找下一扇。
        //   八门从左到右：晨岛 云野 雨林 云巢 霞谷 墓土 禁阁
        if (gateTask && closeEnough) {
            val wrong = gateLabelMismatch(taskArg1)
            if (wrong != null && now - walkGateTurnTs > 900L) {
                walkGateTurnTs = now
                turnDir = 1
                val eWant = ClassCatalog.get(taskArg1)?.cn ?: taskArg1
                Logx.ai(" 门牌校验：站的是【${wrong}门】，目标是【${eWant}】→ 不算到位，向右找下一扇")
                turnStep(now, 0.30f, targets)
                walkNextTs = now + 500
                return true
            }
        }
        if ((closeEnough || stuck) && !neverMoved) {
            Logx.ok("✅ 到位：${taskArg1} 占画面 ${(h * 100).toInt()}%，偏 ${(offNow * 100).toInt()}%，已推 ${walkPushed} 次，刹车停")
            brake(targets)
            verifyGate(targets)
            endTask("到位")
            return true
        }
        // 已经够近但没居中 → **只调位置不前进**（小步横移）
        if (h >= walkArriveH * 0.85f && offNow > 0.15f && offNow < 0.55f) {
            if (now < walkNextTs) return true
            val joy0 = pickJoystick(targets) ?: return false
            val sx0 = Screen.toPxX(joy0.p.x); val sy0 = Screen.toPxY(joy0.p.y)
            val R0 = Screen.gameWidth * 0.10f
            val lat0 = ((boxL + boxR) / 2f - 0.5f) * 2f
            svc.dragHold(sx0, sy0, sx0 + lat0.coerceIn(-1f, 1f) * R0, sy0 - R0 * 0.15f, 80, 180)
            walkNextTs = now + 180 + 160
            Logx.ai(" 移动：已接近，横向对齐中（偏 ${(lat0 * 100).toInt()}%）")
            return true
        }

        // **观察期**：上一次推完必须等惯性走完再看（否则每帧叠加，速度越滚越快 → 冲过头）
        if (now < walkNextTs) return true

        val joy = pickJoystick(targets) ?: return false
        val sx = Screen.toPxX(joy.p.x)
        val sy = Screen.toPxY(joy.p.y)
        val R = Screen.gameWidth * 0.10f
        // **每帧重新对准**：参考点是"自己在画面上的位置"，不是屏幕正中。
        // 用户 12-07：第三人称相机在自己身后上方，人并不在正中；拿 0.5 当自己会越走越偏。
        val selfT = detectSelf(targets)
        val refX = selfT?.let { it.p.x / 1000f } ?: 0.5f
        val dxN = ((boxL + boxR) / 2f - refX) * 2f          // 目标相对于「自己」的横向偏差
        val turn = dxN.coerceIn(-1f, 1f)
        // 斜推：横向分量=偏差，纵向分量随"已经对准的程度"给 —— 不指望转镜头（实测无效）
        // 2026-12-15 真机（test-device-a）实测：只要目标在画面里，**全程斜推、不转视角**就能稳稳走到门里
        //   （12/15 16:53 实跑：h 0.40→0.60 六步步，再推 3 步进禁阁）。
        //   之前这里有一段「偏>0.28 且 h<0.30 → 转视角对准」：门这类目标几乎一直满足 →
        //   根本走不到下面的斜推，全卡在转视角（划屏无效/翻方向/点气泡）。已整段删除。
        val lat = turn.coerceIn(-1f, 1f)
        val fwd = (1f - kotlin.math.abs(lat) * 0.75f).coerceIn(0.25f, 1f)
        val ex = sx + lat * R
        val ey = sy - R * fwd
        // ---- 连续比例控制（用户 12-07：不要分档，要智能灵活）----
        // 模型：推摇杆时目标框高按 h2 = h1·e^{k·t} 增长，k 由实测在线学习。
        // 走完这段需要的时间 t_max = ln(h目标 / h) / k；只推它的 55%，余量留给惯性。
        // 这样近就推得短、远就推得长，且换角色/换速度都不用改代码。
        val arriveH = walkArriveH
        if (walkPrevH > 0.01f && walkLastHold > 0 && h > walkPrevH * 1.02f) {
            val kObs = kotlin.math.ln((h / walkPrevH).toDouble()) / walkLastHold.toDouble()
            walkRateK = if (walkRateK <= 0.0) kObs else walkRateK * 0.6 + kObs * 0.4
            walkRateK = walkRateK.coerceIn(1e-5, 0.02)
        }
        val k = if (walkRateK > 0.0) walkRateK else 0.0035      // 还没测过就先用一个中性值
        val tMax = kotlin.math.ln((arriveH / h).toDouble().coerceAtLeast(1.01)) / k
        var holdMs = (tMax * 0.55)
            .toLong().coerceIn(200L, 600L)
        // 推了框高没涨 → 分两种情况（2026-12-14 模拟器实测）
        //   ① 只是步子小：放大重试（原有逻辑）
        //   ② 连续两次都没涨：撞墙/进水/被挡 → 放大只会更顶，必须先脱困
        if (walkPrevH > 0.01f && h <= walkPrevH * 1.01f && walkLastHold >= 200L) {
            walkStuckCount += 1
            if (walkStuckCount >= 2) {
                walkStuckCount = 0
                walkHoldBoost = 1.0f
                // 脱困：先后退一步，再侧移半步，把角色从墙边/水里挪开
                svc.dragHold(sx, sy, sx, sy + R * 0.9f, 90, 420)
                svc.dragHold(sx, sy, sx + R * 0.8f, sy, 90, 300)
                walkPrevH = 0f
                walkNextTs = now + 900
                Logx.ai(" 移动：连续推不动（撞墙/进水）→ 后退脱困")
                return true
            }
            walkHoldBoost = (walkHoldBoost * 1.35f).coerceAtMost(2.5f)
        } else {
            walkStuckCount = 0
            if (h > walkPrevH * 1.05f) {
                walkHoldBoost = 1.0f
            }
        }
        holdMs = (holdMs * walkHoldBoost).toLong().coerceIn(200L, 700L)
        walkPrevH = h
        walkLastHold = holdMs
        svc.dragHold(sx, sy, ex, ey, 100, holdMs)
        walkPushed += 1
        // 推完强制观察：惯性的滑行时间 ≈ holdMs×0.9 + 180ms
        walkNextTs = now + holdMs + 180L
        Logx.ai(" 移动：偏 ${(dxN * 100).toInt()}%（自己x=${(refX * 100).toInt()}%）高 ${(h * 100).toInt()}% → 推 ${holdMs}ms（看 ${holdMs + 180}ms，k=${"%.4f".format(walkRateK)}）")
        return true
    }
    private fun settleIntent(scene: Scene, targets: List<Target>, behaviorPred: FloatArray?): Boolean {
        // 2026-12-19 用户：YOLO 一检出 friend_tree（好友树面板）→ 当拍起暂停行为执行的牵手/拥抱/公主抱/背背自动点击；
        //   friend_tree 从画面消失的那一拍自动恢复。纯本地判定，不劳烦 AI，也不拦 AI 自己的点击。
        val ftNow = targets.any { it.name == "friend_tree" }
        if (ftNow != friendTreeOpen) {
            friendTreeOpen = ftNow
            Logx.i(if (ftNow) "行为执行：检测到好友树(friend_tree) → 牵手/拥抱/公主抱/背背 自动点击已暂停（AI 自己点不受影响）"
                  else "行为执行：好友树已关闭(friend_tree 消失) → 牵手/拥抱/公主抱/背背 自动点击恢复")
        }
        // v8.18g35：自动跑图已移除，autoRun 恒 false——判断层不再产生跑图驱动意图
        val (intent, target) = IntentEngine.decide(scene, false)
        currentIntent = intent
        intentTarget = target
        val now = SystemClock.elapsedRealtime()

        // 被带跑图判定：刚点过牵手键 + 画面在动（世界在流动）→ 被好友带跑，交出控制权
        // 用户需求：自己没动但画面一直动，且确认点过牵手键 → 判定被带跑；画面静止 → 退出
        val holdAge = System.currentTimeMillis() - lastHoldTapMs
        if (!ledActive && sceneMoving && holdAge < 8000) {
            ledActive = true
            ledNoMoveCount = 0
            Logx.ai(" 刚点过牵手键且画面在动 → 判定被好友带跑，交出控制")
        }
        if (ledActive) {
            if (!sceneMoving) {
                ledNoMoveCount++
                if (ledNoMoveCount >= 2) {
                    ledActive = false
                    Logx.ai(" 画面静止，退出被带跑状态，恢复自主")
                }
            } else {
                ledNoMoveCount = 0
            }
            if (ledActive) {
                // v8.19g131 日志整改：**删掉了这句每轮无条件打印的 ` 被带跑中（跟随好友），不抢方向`**。
                // 它有两个毛病：①被带跑几十秒就刷几十行（用户 18:26 那段日志里它出现 22 次，占五分之一）
                // ②信息与进入点 L1894「刚点过牵手键且画面在动 → 判定被好友带跑」**完全重复**。
                // 进入/退出各有一条日志已经足够，中间过程不需要每轮播报。
                return false
            }
        }

        // 意图变化或每 10s 刷一次日志
        if (now - lastIntentLogTs > 10000) {
            lastIntentLogTs = now
            val tname = target?.let { "${it.name}(${it.p.x},${it.p.y})" } ?: "—"
            Logx.ai(" 当前意图：${intent.label}（${intent.desc}）目标=${tname}")
        }
        onActivityChanged?.invoke(intent.label)

        // 行为模型执行优先：判断层已选定意图，模型只在高置信度、点位与目标一致时真正点击
        val behaviorExecuted = if (Config.behaviorExecute) {
            try {
                executeBehavior(behaviorPred, intent, target, targets)
            } catch (e: Exception) {
                Logx.err("行为执行异常：${e.message}")
                false
            }
        } else false

        // ---------------- 智能操控：AI 选择题的落地
        // 结果从队列里取（判断在后台线程做，绝不在那儿改引擎状态）。
        // 2026-12-15 推翻旧选择题（用户）：新闭环「思考—行动—看结果—改主意」——模型看截图当驾驶者。
        //   闭环开着时旧 SmartControl 选择题完全不消费（不是并存，是替换）。
        AgentLoop.tick(targets, now)
        if (!Config.agentLoopEnabled) SmartControl.poll()?.let { d ->
            when (d.action) {
                SmartControl.Action.FOLLOW -> {
                    // v1.36：**一律走 walk 任务**（用户 12-07：跟人时落到旧 followMove，
                    // 它用"手指滑屏对准"——滑屏不生效 → 一直走偏。旧的这套只剩这条入口，直接断掉）
                    // 类名空时**先按对话里的地名/物品名查表**（"来墓土里"→gate_wasteland），
                    // 查不到才当"跟人"——门/蜡烛没有气泡，绝不能一律当人处理（用户 12-07）
                    var k = d.kind
                    if (k.isBlank()) {
                        val inferred = ClassCatalog.matchText(SmartControl.lastChatText())
                        if (inferred != null) {
                            k = inferred
                            Logx.i(" 目标推断：对话里出现「${inferred}」")
                        }
                    }
                    startTask("walk", k, d.hint, SmartControl.FOLLOW_BUDGET_MS, now)
                    return@let
                }
                SmartControl.Action.PAUSE -> {
                    endTask("暂停")
                }
                SmartControl.Action.CLICK -> {
                    clickKind = d.kind
                    clickHint = d.hint
                    clickUntil = now + 5000L
                    Logx.ai(" 智能操控 → 点击：${if (d.kind.isNotBlank()) d.kind else d.hint}")
                }
                SmartControl.Action.STAY -> {}
            }
        }

        // ---- 记录"最近有人说话"（主动探索用）----
        if (targets.any { it.name == "bubble" || it.name == "chat_text" }) lastChatSeenTs = now

        // 主动探索整块已删除（用户 12-15：每 8/16 秒没动静就转视角找人，和找东西时转视角冲突，
        //   且「伙伴在远处→主动跟过去」会在任务空档擅自起 walk，表现为满屏乱跑）

        // ---- 空闲时持续建"画面索引"（用户 12-07：空的时候就一直分析画面）----
        if (Config.smartControlEnabled && taskName.isEmpty() && now >= clickUntil &&
            SceneIndex.shouldScan(now, idle = !TemplateCoordinator.sendBusy)) {
            val bmp = try { grabFrame() } catch (_: Throwable) { null }
            if (bmp != null) Thread { SceneIndex.scan(bmp) }.start()
        }

        // ---- 点击执行 ----
        if (Config.smartControlEnabled && now < clickUntil && now - clickLastTs > 1200L) {
            val svcTap = SkyAccessibilityService.instance
            if (svcTap != null) {
                var box: FloatArray? = null
                if (clickKind.isNotBlank()) {
                    val d = targets.filter { it.name == clickKind }.maxByOrNull { it.conf }
                    if (d != null) box = floatArrayOf(
                        d.p.x / 1000f - d.w / 2000f, d.p.y / 1000f - d.h / 2000f,
                        d.p.x / 1000f + d.w / 2000f, d.p.y / 1000f + d.h / 2000f
                    )
                } else if (clickHint.isNotBlank()) {
                    var idx = SceneIndex.match(clickHint)
                    // 指代不明（"点一下这个/眼前这个/它"）→ 挑画面最中间的那个可点物
                    val vague = clickHint.isBlank() ||
                        listOf("这个", "这", "它", "眼前", "那儿", "这里").any { clickHint.contains(it) }
                    if (idx == null && vague) {
                        idx = SceneIndex.items().minByOrNull {
                            kotlin.math.abs(it.cx - 0.5f) + kotlin.math.abs(it.cy - 0.5f)
                        }
                    }
                    if (idx != null) box = floatArrayOf(idx.l, idx.t, idx.r, idx.b)
                    if (box == null) {
                        val hit = VisionLocator.poll()
                        if (hit != null) box = floatArrayOf(hit.l, hit.t, hit.r, hit.b)
                        else if (VisionLocator.available()) {
                            val bmp = try { grabFrame() } catch (_: Throwable) { null }
                            if (bmp != null) {
                                val h = clickHint
                                Thread { VisionLocator.locate(bmp, h) }.start()
                            }
                        }
                    }
                }
                if (box != null) {
                    val cx = Screen.toPxX((((box[0] + box[2]) / 2f) * 1000f).toInt())
                    val cy = Screen.toPxY((((box[1] + box[3]) / 2f) * 1000f).toInt())
                    val ok = svcTap.tap(cx, cy, 90)
                    clickLastTs = now
                    clickUntil = 0L
                    clickKind = ""
                    clickHint = ""
                    Logx.ai(" 点击：${if (ok) "已点" else "点了没成功"} (${cx.toInt()},${cy.toInt()})")
                    return true
                }
                if (now >= clickUntil - 800L) {
                    Logx.ai(" 点击：没找到目标，放弃")
                    clickUntil = 0L
                }
                return true
            }
        }

        // ---- 通用任务调度：说话优先，任务让路 ----
        // 用户 12-07 拍板：正在说话 → 立刻停住；说完 → 自动接着做完（不重新决策、不丢任务）。
        // 暂停时长不计入任务预算（任务自己 addTime 补偿）。
        if (Config.smartControlEnabled && taskName.isNotEmpty()) {
            val talking = try {
                TemplateCoordinator.sendBusy || replyBusy.get()
            } catch (_: Throwable) { TemplateCoordinator.sendBusy }
            if (talking) {
                if (taskPausedSince == 0L) {
                    taskPausedSince = now
                    Logx.ai(" $taskName：正在说话，先停住（说完继续）")
                }
                return true                     // 接管但不做事
            }
            if (taskPausedSince != 0L) {
                taskUntil += (now - taskPausedSince)
                taskPausedSince = 0L
                Logx.ai(" $taskName：说完了，接着做（剩 ${(taskUntil - now) / 1000}s）")
            }
            if (now >= taskUntil) {
                endTask("超时")
            } else {
                val alive = try { tickTask(targets, now) } catch (e: Throwable) {
                    Logx.err("任务 $taskName 异常：${e.message}")
                    false
                }
                if (alive) return true else endTask("完成")
            }
        }

        // 行为模型没执行时，判断层继续驱动规则移动：只有「跑图/点火/牵手/找蜡烛」才朝目标走
        if (!behaviorExecuted && IntentEngine.isDriving(intent) && AUTO_DRIVE_REMOVED) {
            if (target != null) {
                try {
                    driveToward(target, intent, targets)
                } catch (e: Exception) {
                    Logx.err("自动移动异常：${e.message}")
                }
            } else {
                try {
                    exploreWhenLost(now, targets, intent)
                } catch (e: Exception) {
                    Logx.err("探路异常：${e.message}")
                }
            }
        }

        // 挂机也要观察：只要最近 12s 没发过消息就轻转视角观察（用户需求：没对话不能死站）
        // v8.17k：不再依赖 IDLE 意图——OCR 残留文本会把意图卡在"陪聊"，永远进不了 IDLE
        if (System.currentTimeMillis() - lastSendTs > 12_000) {
            idleLookAround()
        }
        return behaviorExecuted
    }

    /** 最近一次看到的跑图目标，用于目标短暂消失后继续方向。 */
    private var lastRunTarget: Target? = null
    private var lastRunTargetTs = 0L
    private var lostPhase = 0
    private var lostPhaseTs = 0L

    private fun exploreWhenLost(now: Long, targets: List<Target>, intent: Intent) {
        if (now - lastDriveTs < 900) return
        lastDriveTs = now
        val svc = SkyAccessibilityService.instance ?: return
        val joy = pickJoystick(targets)
        val remembered = if (intent == Intent.RUN) lastRunTarget else null
        val rememberedAge = now - lastRunTargetTs

        val ux: Float
        val uy: Float
        val reason: String
        if (remembered != null && rememberedAge < 7000L) {
            val dx = remembered.p.x / 1000f - 0.50f
            val dy = remembered.p.y / 1000f - 0.62f
            val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(0.001f)
            ux = dx / len
            uy = dy / len
            reason = "沿最后门方向"
            } else {
                // 优先 VLM 领航：它看着画面判断"往哪走"，比固定扇形聪明
                // （智谱视觉免费，384px+关思考链实测 0.6s 一次，见 bench_vlm_speed.py）
                // v8.17l：绑定自动跑图开关——关掉自动跑图后领航不产生任何移动指令
                val nav = if (Config.navEnabled && AUTO_DRIVE_REMOVED) VlmNavigator.current() else null
                if (nav != null) {
                    when (nav) {
                        "L" -> { ux = -0.55f; uy = -0.83f }
                        "R" -> { ux = 0.55f; uy = -0.83f }
                        "B" -> { ux = 0.00f; uy = 0.90f }
                        "J" -> { ux = 0.00f; uy = -1.00f }
                        "A" -> { ux = 0.00f; uy = 0.00f }   // 到达热点：停下，交给社交意图
                        else -> { ux = 0.00f; uy = -1.00f }
                    }
                    reason = "VLM领航 → $nav"
                    if (nav == "A") {
                        Logx.ai(" 领航判定已到达热点，原地待命（交给陪聊/点火/坐椅子）")
                        // 到达就不拖摇杆了，但保留 autolog 记录
                        val joy0 = joy
                        recordAutolog(
                            lastRunTarget ?: Target("nav_arrive", P(500, 300), 1.0),
                            joy0, 0f, 0f, entering = false, "领航到达"
                        )
                        return
                    }
                    if (nav == "J") {
                        // 前方要跳：先跳一下再走
                        try {
                            svc.tap(Screen.gameWidth * 0.86f, Screen.gameHeight * 0.74f, 80)
                        } catch (_: Exception) {}
                    }
                } else {
                    // 没有领航方向 = 没有明确去哪的把握：保持不动，绝不无脑乱走。
                    // （用户反馈"莫名其妙乱跑"：无目标扇形探路就是元凶，直接砍掉。）
                    Logx.ai(" ${intent.label}：无目标，保持不动（确认要跑才跑）")
                    return
                }
            }

        val sx = Screen.toPxX(joy.p.x)
        val sy = Screen.toPxY(joy.p.y)
        val r = Screen.gameWidth * 0.10f
        val ex = sx + ux * r
        val ey = sy + uy * r
        svc.dragHold(sx, sy, ex, ey, 120, 600)
        Logx.ai(" ${intent.label}：目标暂失，$reason → 拖住摇杆(${(ux * 100).toInt()}%,${(uy * 100).toInt()}%)")
        val ghost = if (intent == Intent.COLLECT)
            Target("candle_lost", P(500, 300), 1.0)
        else
            lastRunTarget ?: Target("gate_lost", P(500, 300), 1.0)
        recordAutolog(ghost, joy, ux, uy, entering = false, "${intent.label}探路")
    }

    /**
     * 安全行为执行：模型给点位，但必须同时满足意图、置信度、目标一致三道门。
     * 这样 v1 模型还不太准时，只会“放过机会”，不会在主界面或无关位置乱点。
     */
    private fun executeBehavior(
        pred: FloatArray?,
        intent: Intent,
        target: Target?,
        targets: List<Target>
    ): Boolean {
        if (pred == null || pred.size < 3 || target == null) return false
        if (intent == Intent.CHAT || intent == Intent.IDLE || intent == Intent.ACCOMPANY) return false
        // 2026-12-19：好友树开着 → 行为模型不许自动点社交键（牵手/拥抱/公主抱/背背）
        if (friendTreeOpen && (intent == Intent.HOLD || target.name in SOCIAL_AUTO_KEYS)) return false
        // 小黑只是接近目标；没有识别到点火键时，绝不能把“人”当成按钮点。
        if (intent == Intent.LIGHT && target.name == "player_dark") {
            Logx.i(" 行为执行等待：已锁定小黑，但点火键未确认")
            return false
        }
        // 椅子也只是接近目标；必须等坐下交互键确认。
        if (intent == Intent.REST && target.name.startsWith("bench_")) {
            Logx.i(" 行为执行等待：已锁定椅子，但坐下键未确认")
            return false
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastBehaviorExecuteTs < 1200) return false

        val px = pred[0]
        val py = pred[1]
        val downProb = pred[2]
        val tx = target.p.x / 1000f
        val ty = target.p.y / 1000f
        val predTargetDist = kotlin.math.sqrt((px - tx) * (px - tx) + (py - ty) * (py - ty))

        // v1 模型主要学的是跑图；交互类要求更严格的点位一致性。
        val minDown = when (intent) {
            Intent.RUN -> 0.62f
            else -> 0.55f
        }
        val maxPredTargetDist = when (intent) {
            Intent.RUN -> 0.24f
            else -> 0.18f
        }
        if (downProb < minDown || predTargetDist > maxPredTargetDist || target.conf < 0.45) {
            Logx.i(
                " 行为执行未通过门控：意图=${intent.label} 按下=${(downProb * 100).toInt()}% " +
                    "点距=${(predTargetDist * 1000).toInt()}‰ 目标置信=${(target.conf * 100).toInt()}%"
            )
            recordAutolog(
                target, pickJoystick(targets), 0f, 0f, entering = false, intent.label,
                behaviorPoint = pred, executed = false, executeReason = "gate"
            )
            return false
        }

        val point = P(
            Math.round(px * 1000f).toInt().coerceIn(0, 1000),
            Math.round(py * 1000f).toInt().coerceIn(0, 1000)
        )
        val svc = SkyAccessibilityService.instance ?: run {
            Logx.err("行为执行失败：无障碍服务未开启")
            return false
        }
        val ok = svc.tap(Screen.toPxX(point.x), Screen.toPxY(point.y), 90)
        lastBehaviorExecuteTs = SystemClock.elapsedRealtime()
        if (ok) {
            Logx.ok(
                " 行为模型点击：${intent.label} → (${point.x},${point.y}) " +
                    "按下${(downProb * 100).toInt()}%，目标=${target.name}(${target.p.x},${target.p.y})"
            )
        } else {
            Logx.err(" 行为模型点击失败：${intent.label} → (${point.x},${point.y})")
        }
        recordAutolog(
            target, pickJoystick(targets), 0f, 0f, entering = false, intent.label,
            behaviorPoint = pred, executed = ok, executeReason = if (ok) "tap" else "tap_failed"
        )
        return ok
    }

    // ---------------------------------------------------------------- 自动跑图（目标驱动 + 自我采集）

    private var lastDriveTs = 0L
    private var lastInteractionTapTs = 0L

    // 点火两段式状态：0=未开始 1=已举蜡烛等待对方回应
    private var lightStage = 0
    private var lightStageTs = 0L

    // 牵手：头顶倒三角循环切换计数
    private var holdCycleCount = 0
    private var holdCycleTs = 0L

    private val LIGHT_OFFER_WAIT_MS = 2500L
    private val HOLD_CYCLE_GAP_MS = 900L
    private val HOLD_CYCLE_MAX = 5

    /**
     * 目标驱动移动（判断层驱动）：朝「目标元素」推摇杆；到位后按意图执行动作。
     *   RUN→门在中央尝试进入；LIGHT→点目标点火；HOLD→点交互键牵手；COLLECT→点蜡烛。
     * 边走边记录 autolog.jsonl（供 PC 端自我采集重训）。
     */
    private fun driveToward(target: Target, intent: Intent, targets: List<Target>) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDriveTs < 650) return
        val joy0 = pickJoystick(targets)

        // 点火第二步兜底：第一步点完蜡烛图标举烛后，light 图标通常会消失，
        // 而第二步要点的是「对方人物模型」，所以不能依赖 light 图标还在。
        // 必须放在这里（每帧都会经过的入口）兜住，否则状态会永远卡在“等待回应”。
        if (lightStage == 1 && now - lightStageTs >= LIGHT_OFFER_WAIT_MS) {
            val second = targets.firstOrNull { it.name == "player_dark" }
                ?: targets.firstOrNull { it.name == "light" }
            if (second == null) {
                Logx.i(" 点火：等待回应期间目标消失了，重置点火状态")
                lightStage = 0
            } else {
                lastDriveTs = now
                lastInteractionTapTs = now
                val ok = ActionExecutor.tap(second.p, "点火·第二步点对方模型")
                if (ok) {
                    Logx.ok(
                        " 点火：第二个点击 ${second.name}(${second.p.x},${second.p.y})，等火焰交融"
                    )
                }
                lightStage = 0
                recordAutolog(second, joy0, 0f, 0f, entering = false, "点火第二步")
                return
            }
        }

        // 交互按钮类目标：识别到就点按钮本体，不要先把它当成“远处地点”去移动。
        // 光遇真实机制（联网核对，待真机验证）：
        //   点火 = 两段式：点蜡烛图标举烛 → 等对方也举烛 → 再点一次才点亮
        //   牵手 = 头顶倒三角循环切换（跟随→牵手），需连点直到出现牵手键
        //   坐下 = 单击即可
        val isActionButton = target.name == "light" || target.name == "hold_interact" ||
            target.name == "sit_interact"
        if (isActionButton) {
            val minConf = when (target.name) {
                "light" -> 0.32
                else -> 0.42
            }
            if (target.conf < minConf) {
                Logx.i(" ${intent.label}：按钮置信度低(${(target.conf * 100).toInt()}%)，暂不点击")
                lastDriveTs = now
                return
            }

            if (target.name == "light") {
                // —— 点火两段式 ——
                if (lightStage == 0) {
                    lastDriveTs = now
                    lastInteractionTapTs = now
                    val ok = ActionExecutor.tap(target.p, "点火·第一步举蜡烛")
                    if (ok) {
                        lightStage = 1
                        lightStageTs = now
                        Logx.ok(" 点火：已点蜡烛图标（第一步），举烛等对方回应")
                    }
                    recordAutolog(target, joy0, 0f, 0f, entering = false, "点火第一步")
                    return
                }
                val waited = now - lightStageTs
                if (waited < LIGHT_OFFER_WAIT_MS) {
                    Logx.i(" 点火：举烛等待对方回应 ${waited}ms，保持不动")
                    lastDriveTs = now
                    return
                }
                // 第二步：对方举蜡烛回应后，点对方人物模型完成点亮（不是再点图标）
                val second = targets.firstOrNull { it.name == "player_dark" } ?: target
                lastDriveTs = now
                lastInteractionTapTs = now
                val ok = ActionExecutor.tap(second.p, "点火·第二步点对方模型")
                if (ok) Logx.ok(" 点火：对方已回应，第二次点击 ${second.name}(${second.p.x},${second.p.y}) 完成点亮")
                lightStage = 0
                recordAutolog(second, joy0, 0f, 0f, entering = false, "点火第二步")
                return
            }

            if (target.name == "hold_interact") {
                // —— 牵手键本体出现，直接点 ——
                lastDriveTs = now
                lastInteractionTapTs = now
                holdCycleCount = 0
                val ok = ActionExecutor.tap(target.p, "牵手键")
                if (ok) Logx.ok(" 牵手：已点击牵手键")
                recordAutolog(target, joy0, 0f, 0f, entering = false, "牵手点击")
                return
            }

            // —— 坐下等其他交互键：单击 + 冷却（原有逻辑） ——
            if (now - lastInteractionTapTs < 3000) {
                Logx.i(" ${intent.label}：交互冷却中，防止重复点击")
                lastDriveTs = now
                return
            }
            lastDriveTs = now
            lastInteractionTapTs = now
            val ok = ActionExecutor.tap(target.p, "${intent.label}按钮「${target.name}」")
            if (ok) Logx.ok(" ${intent.label}：已点击按钮 ${target.name}(${target.p.x},${target.p.y})")
            recordAutolog(target, joy0, 0f, 0f, entering = false, intent.label)
            return
        }

        lastDriveTs = now
        if (intent == Intent.RUN) {
            lastRunTarget = target
            lastRunTargetTs = now
        }
        val joy = pickJoystick(targets)
        val svc = SkyAccessibilityService.instance ?: return
        val tx = target.p.x / 1000f
        val ty = target.p.y / 1000f
        // 角色近似位置：横屏游戏角色通常在画面中下（归一化 0.5, 0.62）
        val charXn = 0.5f
        val charYn = 0.62f
        val dx = tx - charXn
        val dy = ty - charYn
        val dist2 = dx * dx + dy * dy

        // 到达“目标物”附近后：
        //   小黑必须等待/继续对准点火键；
        //   椅子必须等待坐下键；
        //   蜡烛和门才能执行到位动作。
        if (intent == Intent.LIGHT && target.name == "player_dark" && dist2 < 0.0025f) {
            Logx.i(" 自动点火：已靠近小黑，等待点火键(light)出现")
            recordAutolog(target, joy, 0f, 0f, entering = false, "${intent.label}等待按钮")
            return
        }
        if (intent == Intent.REST && target.name.startsWith("bench_") && dist2 < 0.0025f) {
            Logx.i(" 自动休息：已靠近椅子，等待坐下键(sit_interact)出现")
            recordAutolog(target, joy, 0f, 0f, entering = false, "${intent.label}等待按钮")
            return
        }

        if (dist2 < 0.0025f) {
            // 已到目标附近：按意图执行到位动作
            when (intent) {
                Intent.RUN -> {
                    Logx.ok("自动跑图：目标门已在中央，尝试前进进入")
                    svc.tap(Screen.toPxX(500), Screen.toPxY(620), 120)
                    recordAutolog(target, joy, 0f, 0f, entering = true, intent.label)
                }
                Intent.LIGHT -> {
                    // 正常不会到这里：LIGHT 的 target 要么是 light 按钮，要么是等待中的小黑。
                    Logx.i("自动点火：点火键未确认，不点击小黑")
                    recordAutolog(target, joy, 0f, 0f, entering = false, intent.label)
                }
                Intent.HOLD -> {
                    // 目标可能是牵手键，也可能是好友本体（需连点头顶倒三角切换出牵手键）
                    if (target.name == "hold_interact" || target.name == "interact") {
                        Logx.ok("自动牵手：点击交互键")
                        ActionExecutor.tap(target.p, "牵手/交互键")
                        holdCycleCount = 0
                    } else if (holdCycleCount < HOLD_CYCLE_MAX) {
                        if (now - holdCycleTs >= HOLD_CYCLE_GAP_MS) {
                            ActionExecutor.tap(target.p, "好友本体·第${holdCycleCount + 1}次切换")
                            holdCycleCount++
                            holdCycleTs = now
                            Logx.i(" 牵手：连点倒三角切换 ${holdCycleCount}/${HOLD_CYCLE_MAX}，等牵手键出现")
                        }
                    } else {
                        if (now - holdCycleTs > 5000) {
                            Logx.i(" 牵手：连点${HOLD_CYCLE_MAX}次未出牵手键，重置再试")
                            holdCycleCount = 0
                        }
                    }
                    recordAutolog(target, joy, 0f, 0f, entering = false, intent.label)
                }
                Intent.COLLECT -> {
                    Logx.ok("自动找蜡烛：点击目标蜡烛")
                    ActionExecutor.tap(target.p, "蜡烛")
                    recordAutolog(target, joy, 0f, 0f, entering = false, intent.label)
                }
                else -> {}
            }
            return
        }
        val len = kotlin.math.sqrt(dist2)
        val ux = dx / len
        val uy = dy / len
        val sx = Screen.toPxX(joy.p.x)
        val sy = Screen.toPxY(joy.p.y)
        val R = Screen.gameWidth * 0.10f
        val ex = sx + ux * R
        val ey = sy + uy * R
        // 快到目标时收油：距离远就大步走，近了改用小步进，
        // 否则按住 800ms 的惯性会冲过门/蜡烛，表现为"一直往前走走过了"。
        val holdMs = when {
            len < 0.08f -> 220L
            len < 0.18f -> 420L
            else -> 800L
        }
        svc.dragHold(sx, sy, ex, ey, 120, holdMs)
        Logx.ai(" ${intent.label}：朝目标(${target.p.x},${target.p.y}) 拖住摇杆→(${ux},${uy}) 步幅${holdMs}ms")
        recordAutolog(target, joy, ux, uy, entering = false, intent.label)
    }

    private fun pickJoystick(targets: List<Target>): Target =
        targets.firstOrNull { it.name == "joystick" }
            ?: run {
                // v8.19g296cg180：没有 YOLO 摇杆框时，用**按 dp 边距算出来的**位置（不再是写死 130,800）
                val (jx, jy) = com.skyai.assistant.core.UILayout.joystick()
                com.skyai.assistant.vision.Target("joystick", P(jx, jy), 1.0)
            }

    /** 自我采集：记录"目标位置 + 摇杆位置 + 打算拖的方向 + 意图"，PC 端可据此自动重训。 */
    private fun recordAutolog(
        target: com.skyai.assistant.vision.Target,
        joy: com.skyai.assistant.vision.Target,
        ux: Float,
        uy: Float,
        entering: Boolean,
        intentLabel: String,
        behaviorPoint: FloatArray? = null,
        executed: Boolean = false,
        executeReason: String = ""
    ) {
        try {
            val ctx = appCtx ?: return
            val line = org.json.JSONObject().apply {
                put("t", SystemClock.elapsedRealtime())
                put("target", "${target.p.x},${target.p.y}")
                put("gate", "${target.p.x},${target.p.y}")
                put("target_name", target.name)
                put("joy", "${joy.p.x},${joy.p.y}")
                put("dir", "$ux,$uy")
                put("entering", entering)
                put("intent", intentLabel)
                put("behavior_x", (behaviorPoint?.get(0) ?: -1f).toDouble())
                put("behavior_y", (behaviorPoint?.get(1) ?: -1f).toDouble())
                put("behavior_down", (behaviorPoint?.get(2) ?: -1f).toDouble())
                put("behavior_executed", executed)
                put("execute_reason", executeReason)
            }.toString()
            // v8.19g296cg101：落盘改外部私有目录（release 包 adb pull 直接可取）
            val f = java.io.File(com.skyai.assistant.core.Logx.logDirOf(ctx), "autolog.jsonl")
            synchronized(this) { f.appendText(line + "\n") }
        } catch (_: Exception) {
        }
    }

    /** 同一条消息判定：归一化相等 / 互相包含 / LCS 覆盖 ≥ 60% */
    private fun sameMsg(a: String, b: String): Boolean {
        val na = norm(a)
        val nb = norm(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.length < 3 || nb.length < 3) return false
        return na.contains(nb) || nb.contains(na) || lcsRatio(na, nb) >= 0.6f
    }

    /** 第二套搭话判断的调用冷却：避免每轮巡检都问 DeepSeek（费时费钱），隔一段时间才判断一次 */
    private var lastJudgeTs = 0L

    /** 当前正在做什么的状态（语义识别定期刷新，仅用于悬浮窗展示） */
    private var currentActivity = ""
    private var lastStateTs = 0L

    /** 语义识别结论变化回调（悬浮球面板展示当前行为） */
    var onActivityChanged: ((String) -> Unit)? = null

    /** 后台刷新语义状态日志：不阻塞巡检循环 */
    private fun runActivityAnalysis(scene: Scene) {
        if (activityAnalysisRunning) return
        activityAnalysisRunning = true
        Thread {
            try {
                refreshActivity(scene)
            } finally {
                activityAnalysisRunning = false
            }
        }.start()
    }

    private fun refreshActivity(scene: Scene) {
        val now = System.currentTimeMillis()
        if (now - lastStateTs < 15000) return
        lastStateTs = now
        // 语义状态：直接来自 YOLO 识别结果，不经过云端分析
        val semantic = buildSemanticLog(scene)
        if (semantic != currentActivity) {
            currentActivity = semantic
            Logx.ai(" 语义识别：$semantic")
            onActivityChanged?.invoke(semantic)
        }
    }

    /** 把语义识别结果拼成一句话（画面元素 + 聊天状态），替代原“行为判断”日志。 */
    private fun buildSemanticLog(scene: Scene): String = buildString {
        val elems = scene.targets.take(4).joinToString("、") {
            "${it.name}(${(it.conf * 100).toInt()}%)"
        }
        if (elems.isNotBlank()) append("画面元素：$elems")
        if (scene.messages.isNotEmpty()) {
            if (isNotBlank()) append("；")
            append("有 ${scene.messages.size} 条聊天文字")
        }
        if (scene.inputBox != null || scene.sendButton != null) {
            if (isNotBlank()) append("；")
            append("聊天面板已打开")
        }
        if (isBlank()) append("无识别结果")
    }

    /** 数字指令检测："讲10个笑话/唱5首歌" → 连续输出 N 条（2~20 有效） */
    private val repeatReq = Regex("(\\d{1,2})\\s*(个|条|遍|首|次|段)")
    private fun repeatRequestCount(text: String): Int =
        repeatReq.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 2..20 } ?: 1

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    /** 当前正在对话的人物 id（人像记忆），用于记录聊天与个性化回复 */
    private var currentPersonId: String? = null
    /** v8.19g296cg171：**当前这句**的说话人（可能是"未知"）。与 currentPersonId 分开——
     *  currentPersonId 是"最近一次认出来的人"（用于落盘配对），它可能是上一条的残留；
     *  用它去选人设会把甲的档案塞给乙（实弹 15:46：DeepSeek 问生日，模型拿示例玩家的档案答）。 */
    @Volatile private var lastMsgFrom: String = ""
    /**
     * v8.19g296cg144（用户 11-30「记忆读取」）：这条对方消息触发检索到的、要塞进提示词的记忆文字。
     * **只在识别出说话人的那一刻算一次**（[MemoryRetriever.retrieve]，最多等 300ms），
     * 之后分人分析、生成回复都直接读它——不再重复等待，也不会把同一条记忆用两次。
     */
    private var recallHint: String? = null

    /** v8.19g296ccv：**树巡检独立线程**——用户红线：树巡检不受限于任何影响，
     *  哪怕主循环被视觉/摘要/LLM/发送链卡死，树巡检也必须按 0.9~1.2s 自己转。
     *  分工：独立线程只【读树 + 存快照 + 置标志 + 维护树存活状态】（不碰 parseAndPick
     *  等共享判定）；主循环每轮只读结果槽消费，恢复后第一帧就能拿到最新快照，消息不丢。 */
    private var treeThread: android.os.HandlerThread? = null
    private var treeHandler: android.os.Handler? = null
    @Volatile private var treeRowsSnapshot: List<Pair<String, Int>> = emptyList()
    /** v8.19g296ch1：带 x 的树行快照（本地判定层判"哪句是我"必须靠 x 右对齐） */
    @Volatile private var treeRowsSnapshot3: List<Triple<String, Int, Int>> = emptyList()
    @Volatile private var placeholderQueryLogTs = 0L   // v8.19g296cf4：占位串查树失败的日志节流

    /**
     * v8.19g296cg14：**同文本短窗互斥**（用户 00:17）——实弹 00:13:20：
     *  主循环和快通道同时处理「夏小雪」，各发了一次 LLM，两条回复都发出去了
     *  （「夏小雪喊我干嘛」+「谁啊」）。任何一方先占位，另一方 2.5 秒内放弃。
     */
    private val inflightTexts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun claimText(normText: String, windowMs: Long = 2500): Boolean {
        if (normText.isEmpty()) return true
        val now = System.currentTimeMillis()
        try {
            if (inflightTexts.size > 64) inflightTexts.entries.removeIf { now - it.value > 20_000 }
        } catch (_: Throwable) {}
        val prev = inflightTexts.putIfAbsent(normText, now)
        return prev == null || now - prev > windowMs
    }
    /** v8.19g296cg159：最近 5 句自己发出的原文（归一化）。自说判定只认这个池子 */
    private val recentSelf5 = java.util.ArrayDeque<String>()

    private val treeNewFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val treeTapFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** v8.19g296cg156：面板落盘去重（名字|内容 → 时间），同一条 10 分钟内不重复写 */
    private val panelHarvestSeen = java.util.HashMap<String, Long>()

    /**
     * v8.19g296cg156（用户 12-01 13:36「聊天半天我的人像记忆里什么都没有，示例玩家那完全空白」）：
     * **聊天面板里的「内容 - 名字」= 系统自己渲染的说话人**，是全工程唯一不需要推测的归属。
     *
     * 以前的落盘只发生在"回复成功 + 说得出名字"时，而头顶气泡没有名字 →
     * 归属恒为"未知" → 一句都不进人像记忆（今天 4 轮聊天，示例玩家档案全空）。
     * 这里改成：**只要面板里出现带名字的行，就按名字落盘**——不看分人识别开关
     * （它不是推测，是读系统写在面板里的名字），不建重复卡（identify 同名复用）。
     */
    private fun harvestPanelChat(rows: List<Triple<String, Int, Int>>) {
        if (rows.isEmpty()) return
        val now = System.currentTimeMillis()
        if (panelHarvestSeen.size > 400) panelHarvestSeen.clear()
        var withName = 0
        var corrected = 0
        for (r in rows) {
            val t = r.first.trim()
            val sep = t.lastIndexOf(" - ")
            if (sep <= 0) continue
            val content = t.substring(0, sep).trim()
            val name = t.substring(sep + 3).trim()
            if (content.isEmpty() || name.isEmpty()) continue
            if (name == "陌生" || name == "陌生人" || name == "陌生的") continue
            if (!isPlausibleName(name) || looksLikeSentence(name)) continue
            withName++
            val key = name + "|" + normFreshText(content)
            val last = panelHarvestSeen[key]
            if (last != null && now - last < 10 * 60_000L) continue
            // v8.19g296cg164：**自己说的话按"最近 5 句"精确识别**（不靠名字比对——
            //  人设里的"我的名字"和游戏账号名可能不一致，靠名字会把我们自己的话
            //  建成一个叫 DeepSeek 的"别人"）。认出来就记到当前对话对象名下（isSelf）。
            val nf = normFreshText(content)
            val looksSelf = synchronized(recentSelf5) { recentSelf5.any { it == nf } }
            if (looksSelf) {
                val pid = currentPersonId
                if (!pid.isNullOrBlank() && com.skyai.assistant.core.PersonaMemory.get(pid) != null) {
                    try { com.skyai.assistant.core.PersonaMemory.recordChat(pid, true, content) } catch (_: Throwable) {}
                    panelHarvestSeen[key] = now
                    Logx.i(" 人像落盘（我方·面板）：${com.skyai.assistant.core.PersonaMemory.get(pid)?.name}「${content.take(16)}」")
                }
                continue
            }
            val isSelf = name == com.skyai.assistant.core.Config.ownName.trim()
            val p = try { com.skyai.assistant.core.PersonaMemory.identify("", name) } catch (_: Throwable) { null }
                ?: continue
            // v8.19g296cg168（用户 12-01 15:27）：**面板是裁判**——如果这句话之前被几何归属
            //  记到了别人名下，这里立刻纠正（挪过去），并打一行日志。
            try {
                val own = com.skyai.assistant.core.PersonaMemory.findTextOwner(content)
                if (own != null && !own.second) {
                    // 已经记在正确的人名下 → 不重复写
                    if (own.first == p.id) {
                        panelHarvestSeen[key] = now
                        continue
                    }
                    val oldName = com.skyai.assistant.core.PersonaMemory.get(own.first)?.name ?: "?"
                    if (com.skyai.assistant.core.PersonaMemory.moveChat(own.first, p.id, content)) {
                        panelHarvestSeen[key] = now
                        corrected++
                        Logx.ok(" 归属校正（面板为准）：「${content.take(14)}」$oldName → $name")
                        continue
                    }
                }
            } catch (_: Throwable) {}
            try { com.skyai.assistant.core.PersonaMemory.recordChat(p.id, isSelf, content) } catch (_: Throwable) { continue }
            // v8.19g296cg170：历史里这条当时是无名的 → 补上说话人，下一轮模型才分得清
            if (!isSelf) try {
                com.skyai.assistant.net.DeepSeekClient.retagUserMessage(content, name)
            } catch (_: Throwable) {}
            panelHarvestSeen[key] = now
            Logx.i(" 人像落盘（面板确定名字）：$name${if (isSelf) "（自己）" else ""}「${content.take(16)}」")
        }
        // v8.19g296cg157：**诊断**——树里有货但一条带名字的都没有，说明这版面板不渲染
        //  「内容 - 名字」（或树读的是头顶气泡），人像记忆就永远落不了盘。60 秒最多报一次。
        if (withName > 0) {
            Logx.i(" 面板校准：$withName 条带名字，纠正 $corrected 条归属")
        } else if (rows.size >= 3 && now - lastHarvestMissTs > 60_000L) {
            lastHarvestMissTs = now
            Logx.i(" 人像落盘：树里 ${rows.size} 行、0 条带名字 → 这版面板没有「内容 - 名字」")
        }
    }

    private var lastHarvestMissTs = 0L

    /** v8.19g296cg160：树里"像名字标签"的名字，**去掉自己**；不唯一返回 null */
    private fun singleOtherName(): String? {
        val own = com.skyai.assistant.core.Config.ownName.trim()
        val set = HashSet<String>()
        for (r in treeRowsSnapshot3) {
            val t = r.first.trim()
            if (t.isEmpty() || t.length > 16) continue
            if (r.second >= 800) continue                     // 底部名牌区不算在场
            if (own.isNotEmpty() && t == own) continue
            if (t.contains(" - ")) continue
            if (!isPlausibleName(t) || looksLikeSentence(t)) continue
            if (t !in knownPlayerNames && !NameLearner.isName(t)) continue
            set.add(t)
        }
        return if (set.size == 1) set.first() else null
    }

    /**
     * v8.19g296cg167（用户 12-01 15:18「A/B 全部驳回，必须无感，继续找新方案」）：
     * **不开面板的归属**——利用游戏渲染关系：消息气泡出现在说话人名字标签**下方约 90‰**、
     * 水平方向对齐同一列。实测（今天 3/3、昨天 1 错）：
     *   「你在干嘛呢」→示例玩家 ✓、「我喜欢吃烩饭！」→DeepSeek ✓、「我不喜欢吃烩饭」→示例玩家 ✓；
     *   「不太好」→ 曾把气泡「哈喽」误当名字 ✗ ⇒ **候选只认已学到的名字库**，句子永远不当名字。
     *
     * 判据：dy = 气泡y - 名字y ∈ [45,145]、dx ≤ 260；score = dx + 2·|dy-90|；
     *      按名字去重取最优；第一名 ≤170 且领先第二名 ≥60 才算，否则返回 ""（未知）。
     */
    private fun nameByGeometry(msgText: String): String {
        if (msgText.isBlank()) return ""
        if (treeRowsSnapshot3.isEmpty()) return ""
        // 先在这帧树里找到这句消息自己的那一行（拿它真实的 y/x）
        val key = normFreshText(msgText)
        val self = treeRowsSnapshot3.lastOrNull { normFreshText(it.first) == key } ?: return ""
        val msgY = self.second
        val msgX = self.third
        val best = HashMap<String, Int>()
        for (r in treeRowsSnapshot3) {
            val t = r.first.trim()
            if (t.isEmpty() || t.length > 16) continue
            if (t.contains(" - ")) continue
            if (r.second >= 800) continue
            if (!isPlausibleName(t) || looksLikeSentence(t)) continue
            // 名字必须是"学过的"——否则会把屏幕上另一句聊天（如「哈喽」）当名字
            if (t !in knownPlayerNames && !NameLearner.isName(t)) continue
            val dy = msgY - r.second
            val dx = if (msgX > 0) kotlin.math.abs(r.third - msgX) else 0
            if (dy < 45 || dy > 145) continue
            if (dx > 260) continue
            val sc = dx + kotlin.math.abs(dy - 90) * 2
            val prev = best[t]
            if (prev == null || sc < prev) best[t] = sc
        }
        if (best.isEmpty()) return ""
        val rank = best.entries.sortedBy { it.value }
        if (rank.size == 1) return rank[0].key
        return if (rank[0].value <= 170 && rank[1].value - rank[0].value >= 60) rank[0].key else ""
    }

    private val treePoll = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                // v8.19g296cg58：**改用带像素高度的读取**（字号判名字：名字 h=65 / 内容 h=59）；
                //  读不到（服务未连）再退回老接口（无 h，走位置推断兜底）。
                val rx3 = try { SkyAccessibilityService.instance?.readPanelRowsX() } catch (_: Throwable) { null }
                val rows3: List<Triple<String, Int, Int>>
                val hs3: IntArray?
                if (!rx3.isNullOrEmpty()) {
                    rows3 = rx3.map { Triple(it.text, it.y, it.x) }
                    hs3 = rx3.map { it.h }.toIntArray()
                } else {
                    rows3 = SkyAccessibilityService.instance?.readPanelTexts3() ?: emptyList()
                    hs3 = null
                }
                val rows = rows3.map { it.first to it.second }
                // v8.19g296cg156：**面板带名字的行 → 直接落人像记忆**（唯一确定归属，不猜）
                try { harvestPanelChat(rows3) } catch (_: Throwable) {}
                treeRowsSnapshot = rows
                treeRowsSnapshot3 = rows3
                val has = rows.any { it.first.isNotBlank() && it.first != "聊天……" }
                if (has != residualHadRows) {
                    residualHadRows = has
                    if (has) {
                        residualFirstRowsTs = System.currentTimeMillis()
                        Logx.i(" 树巡检(独立)：残留树有内容（${rows.size} 条）→ 免点击期开始")
                    } else {
                        Logx.i(" 树巡检(独立)：残留树失效 → 点气泡恢复")
                    }
                }
                if (!has) treeTapFlag.set(true)
                treeNewFlag.set(true)
                // v8.19g296ccy：**新进树的行 = 新消息** → 直接走独立快通道回复，
                //  不等主循环消费槽（主循环卡 15 秒也照样回）。旧行（名字/历史/自己发的）
                //  不触发；专用单线程 replyExecutor + replyBusy 防重入。
                val nowTexts = rows.map { normFreshText(it.first) }.filter { it.isNotEmpty() }.toSet()
                // v8.19g296ch6：①系统消息里的名字必须进库（否则名牌文本被当消息回）
                //              ②静态元素计数（名牌/UI 常驻同一位置 → 不是消息）
                for ((tt0, y0) in rows) {
                    val tt = tt0.trim()
                    if (tt.isEmpty()) continue
                    val m = SYS_NAME_RE.find(tt)
                    if (m != null) {
                        val nm = m.groupValues[1].trim()
                        if (nm.length in 2..12) {
                            val k = norm(nm)
                            if (k.isNotEmpty()) knownPlayerNames.add(k)
                        }
                    }
                    val prev = staticRows[tt]
                    if (prev != null && kotlin.math.abs(prev.first - y0) <= 12) {
                        staticRows[tt] = y0 to (prev.second + 1)
                    } else {
                        staticRows[tt] = y0 to 1
                    }
                }
                staticRows.keys.retainAll(nowTexts)
                // v8.19g296cda：**首轮只建基线**——引擎刚启动时树里全是历史行，
                //  不当成新消息回（防把旧话/自己说过的话再答一遍）。
                val baseline = !treeBaselineDone
                // v8.19g296cg14：**底部名牌区不算消息**——实弹 00:13:20：
                //  树行「坦诚的彩虹@906 ／ 夏小雪@906」是玩家名牌/好友区（y=90.6% 屏高），
                //  被当成聊天消息 → 回了「夏小雪喊我干嘛」，对方一脸问号。
                //  规则：y > 800‰ 且文本 ≤6 字（聊天内容实测都在 y=100~560）。
                // v8.19g296ch5：**两个致命 bug 修掉**（实弹 21:16:48「我也是」不回）：
                //  ① 旧写法 firstOrNull → 取的是"树遍历顺序的第一行"，通常是**最上面的旧消息**
                //     （日志：选了「你在干嘛@52」→ 已回复过被拒 → 真正的「我也是@241」永远轮不到）
                //     → 改成按 y 升序后取 lastOrNull（最新的那条）
                //  ② 旧写法每轮都用 nowTexts 覆盖 lastTreeTexts，面板一关（读到空）基线就被清空，
                //     重开时历史全被当"新消息" → 改成**只在树有内容时更新**
                // v8.19g296ch12：**用带 x 的 rows3 选候选**（旧写法丢掉 x，归属只能靠文字猜）
                // v8.19g296cg53：**名字行在这一层就剥掉**（classifyPanelRows 是唯一分类点）——
                //  11-21 10:44「江临」事件就是这条路漏判：名字行被当新消息 → 快通道回「嗯，我在呢」。
                val kinds3 = classifyPanelRows(rows3, hs3)
                // v8.19g296cg156：**被判"长度不稳"的那条不能算见过**——否则下一帧它就成了
                //  "旧消息"，快通道永远不再接，只能等兜底（实测 24.6 秒）。收进 unstableNow，
                //  写 lastTreeTexts 时排除掉，下一轮（500ms 后）重新判。
                val unstableNow = HashSet<String>()
                val fresh = if (baseline) null else rows3.indices
                    .filter { it < kinds3.size && kinds3[it].isNotEmpty() }   // "" = 名字行，永不参与
                    .sortedBy { rows3[it].second }
                    .lastOrNull { i ->
                        val r = rows3[i]
                        val s0 = r.first.trim()
                        val nf = normFreshText(s0)
                        if (nf in lastTreeTexts) return@lastOrNull false
                        if (!looksLikeFreshMsg(s0, r.second, r.third)) return@lastOrNull false
                        // v8.19g296cg162（用户 12-01 14:14「我不喜欢吃烩饭又不回复」实弹）：
                        //  **静态判据只对牌位区生效**。示例玩家那句在屏幕上停了 14 秒（玩家没动），
                        //  staticRows 计到 ≥5 → 被判"常驻 UI 元素" → 永远不算新消息 → 完全不回。
                        //  聊天气泡停多久都还是消息；只有 y>700 的牌位/底部列表才可能是常驻元素。
                        if (r.second > 700 && (staticRows[s0]?.second ?: 0) >= 5) return@lastOrNull false
                        if (r.second > 800 && s0.length <= 6) return@lastOrNull false
                        val stable = msgLenStable(s0, r.second, r.third)
                        if (!stable) unstableNow.add(nf)
                        stable
                    }
                    ?.let { rows3[it] }
                if (nowTexts.isNotEmpty()) lastTreeTexts = nowTexts - unstableNow
                treeBaselineDone = true
                // v8.19g296cda：主循环正在发送时别再起一条发送链（两条链点击交错）
                // v8.19g296cf4：**名字推导换 speakerOfRow3**（需要 x 同列判据）——
                //  旧 speakerOfRow 不看列，向上抓到的短行就是"名字"（实弹 01:08:14：
                //  「我好无聊啊」的说话人恒为"在场玩家"）。fresh 触发是低频事件，
                //  重新读一次带 x 的树（几 ms）完全可接受。
                if (fresh != null) {
                    val rows3 = try { SkyAccessibilityService.instance?.readPanelTexts3() } catch (_: Throwable) { null }
                    var from3 = if (rows3.isNullOrEmpty()) "" else speakerOfRow3(rows3, fresh.first.trim())
                    // v8.19g296cg167：面板没名字时用几何归属（气泡在名字标签下方 ~90‰）
                    if (from3.isBlank()) {
                        try { from3 = nameByGeometry(fresh.first.trim()) } catch (_: Throwable) {}
                        if (from3.isNotBlank()) Logx.i(" 归属几何（快通道）：「${fresh.first.take(12)}」→ $from3")
                    }
                    offerQuickReply(fresh.first, from3, fresh.second, fresh.third)
                }
            } catch (e: Throwable) {
                Logx.err("树巡检(独立)读树异常：${e.message}")
            }
            // v8.19g296ch8：**巡检周期 900+rand(300) → 500+rand(250)**——
            //  实测「发现延迟」均值 4.2s，是端到端 8.8s 里最大的一段；
            //  树巡检本身只要 76ms（日志"整轮 76ms"），周期是纯等待，可以砍半。
            // v8.19g296cg165（用户 12-01 14:40「每一条回复都多停一秒代价太大；轮询真的需要一秒吗？
            //   最多 100ms」）：**发送窗口内 100ms 轮询**。
            //  面板只开 1.6 秒，旧 500~750ms 只能采到 2 次 → 漏掉大半聊天（小鱼/知道了都没落盘）。
            //  不做"多停一秒"，改成这 1.6 秒里密集读：发送中、或刚用过面板 3 秒内 → 100~150ms；
            //  平时仍是 500~750ms（无障碍读树很吃 CPU，不能一直高频）。
            val fastPoll = try { TemplateCoordinator.sendBusy } catch (_: Throwable) { false } ||
                System.currentTimeMillis() - lastPanelUseTs < 3000L
            treeHandler?.postDelayed(
                this,
                if (fastPoll) 100L + kotlin.random.Random.nextLong(50L)
                else 500L + kotlin.random.Random.nextLong(250L)
            )
        }
    }
    /** v8.19g296ccz：主循环最近一次算好的场景提示（含画面摘要/地图分类/玩家框），
     *  异步任务跑完会在下一 tick 自动带上 → 独立快通道直接取用（好了就进，绝不等）。 */
    @Volatile private var lastCachedHint = ""
    /** v8.19g296cdi：含画面元素/地标的详细版（对方问周围时用）——快通道按问句自动选 */
    @Volatile private var lastCachedHintDetail = ""

    /** v8.19g296ccy：独立快通道——与 tick 主循环完全无关的消息回复链 */
    private val replyBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val replyExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var lastTreeTexts: Set<String> = emptySet()
    @Volatile private var treeBaselineDone = false

    /** 树里「新出现的行」是否像一条真消息（轻量判定，不碰主循环的共享判定链） */
    @Volatile private var freshRejectLogTs = 0L
    /** v8.19g296ch11：**每条消息的每个拒绝原因只打一次**。
     *  旧写法是全局 5 秒限频——实弹 21:56「笨蛋~」、22:03「你回复好慢」被拒时
     *  正好落在限频窗口里，**连原因都看不到**，只能靠猜。现在按「原因+文本」去重：
     *  同一条消息只打一行（不会刷屏），新消息一定看得到原因。 */
    private val freshRejectSeen = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun noFresh(why: String, s: String): Boolean {
        try {
            val k = why + "|" + normFreshText(s)
            if (k.isNotEmpty() && freshRejectSeen.size < 500 && freshRejectSeen.add(k)) {
                Logx.i("快通道拒（$why）：${s.take(12)}")
            }
        } catch (_: Throwable) {}
        return false
    }

    /** v8.19g296ch11：**位置判据判名字行**——树里下面还有同列、更长的一行，这行才是名字。
     *  只认几何关系，不看文本形状（名字可以是「笨蛋」，消息也可以是「DeepSeek」）。 */
    /**
     * v8.19g296cg53（用户 11-21 10:56「能完整看到名字为什么还犯这种错」）：
     * **全工程唯一的「名字行 / 消息行」分类点。**
     *
     * 为什么需要它：光遇节点是扁平 TextView 串，名字和聊天内容**长得完全一样**
     * （都是 text + bounds，没有 type/desc 标记），"哪行是名字"只能靠位置推断
     * （同列 + 在上方 + 间距 ≤180‰ + 下方那行更长，见 isNameRowByPosition）。
     * 这个推断原来散落在 5 个入口（判定层 / AI 上下文 / 树巡检 / 快通道 / 名字库），
     * 每处都要自己记得调一次 —— 11-21 10:44 就漏了「树巡检 → 快通道」，
     * 把玩家名字「江临」当新消息回了「嗯，我在呢」。
     *
     * 返回数组与 rows **一一对应**：
     *   ""      = 名字行（不是消息，任何入口都不许拿去回复）
     *   "我"    = 鲸宝自己发的
     *   "系统"  = 系统公告
     *   其他     = 真实说话人名（认不出时 "玩家"）
     */
    private fun classifyPanelRows(
        rows: List<Triple<String, Int, Int>>,
        heights: IntArray? = null
    ): Array<String> {
        if (rows.isEmpty()) return emptyArray()
        // ① 同一行被拆成两个 TextView（y 差 ≤3‰）→ 合并，并记录它来自哪些原始索引
        val gText = ArrayList<String>(rows.size)
        val gY = ArrayList<Int>(rows.size)
        val gX = ArrayList<Int>(rows.size)
        val gIdx = ArrayList<MutableList<Int>>(rows.size)
        for (i in rows.indices.sortedBy { rows[it].second }) {
            val tx = rows[i].first.trim()
            if (tx.isEmpty()) continue
            val lastY = gY.lastOrNull()
            if (lastY != null && kotlin.math.abs(lastY - rows[i].second) <= 3) {
                val n = gText.size - 1
                gText[n] = (gText[n] + " " + tx).trim()
                gIdx[n].add(i)
            } else {
                gText.add(tx); gY.add(rows[i].second); gX.add(rows[i].third)
                gIdx.add(mutableListOf(i))
            }
        }
        // ② 判据源一律用合并后的整帧（不跨快照，避免 snapshot 不一致导致误判）
        val merged = ArrayList<Triple<String, Int, Int>>(gText.size)
        for (n in gText.indices) merged.add(Triple(gText[n], gY[n], gX[n]))
        val out = arrayOfNulls<String>(rows.size)
        // v8.19g296cg60（用户 11-21 11:44：「别的可能不是 6px，但应该有差距」）：
        // **字号门槛按本帧自适应，不写死像素**。
        //   基准 = 本帧最常见的高度（众数；并列时取较小值 = 更保守，宁可多认内容行）；
        //   门槛 = 基准 + max(3px, 基准×5%)。
        //   1080p 实测：内容 59 / 名字 65 → 基准 59、门槛 62 → 65 判名字 ✓。
        //   换机型/换字号后 59/65 会一起变，但"名字比内容大"这个关系不变，门槛跟着基准走。
        val hs = heights
        val hBase: Int = if (hs == null) 0 else {
            val hsList = ArrayList<Int>(gIdx.size)
            for (n in gIdx.indices) {
                if (gY[n] > 700) continue          // 名牌/状态区不参与字号基准（cg62）
                val i0 = gIdx[n].firstOrNull() ?: -1
                if (i0 >= 0 && i0 < hs.size) hsList.add(hs[i0])
            }
            if (hsList.isEmpty()) 0 else {
                // 基准取**最小字号档**（内容行字号），但不是无脑取 min：
                //  sorted[1] 与 sorted[0] 差距过大（>max(8px,15%)）说明最小那档是异常小元素
                //  （UI 图标/边距框）→ 用第二档做基准，防止门槛被拉低导致全部判名字。
                val sorted = hsList.distinct().sorted()
                if (sorted.size >= 2 &&
                    sorted[1] - sorted[0] > maxOf(8, (sorted[1] * 0.15f).toInt())
                ) sorted[1] else sorted[0]
            }
        }
        val nameH: Int = if (hBase <= 0) Int.MAX_VALUE else hBase + maxOf(3, (hBase * 0.05f).toInt())
        // 安全阀：只有"这一帧确实存在低于名字字号的行"时才敢用（否则整帧都是名牌/UI → 全吞）
        val hasContentRow = try {
            hs != null && gIdx.indices.any { n ->
                if (gY[n] > 700) return@any false     // 名牌区不算（cg62）
                val i0 = gIdx[n].firstOrNull() ?: -1
                i0 >= 0 && i0 < hs.size && hs[i0] < nameH
            }
        } catch (_: Throwable) { false }
        // v8.19g296cg151：**头顶名字标签高度标尺**——名字标签（实测 h84）和单行头顶气泡（h75）
        //  只差 9px，靠"≥门槛"分不开；但"和已知名字标签一样高"是物理事实。
        //  本帧里文本 ∈ 已知名 且比面板字号大 且像名字 的节点 = 已确认的名字标签 → 记录其高度当标尺。
        //  （"像名字"也要查：防已经污染过的 isName 把气泡节点拿来当标尺）
        if (hs != null && hBase > 0) {
            for (n in gText.indices) {
                if (gY[n] > 700) continue
                val t = gText[n]
                if (t.contains(" - ") || !looksLikeName(t)) continue
                val i0 = gIdx[n].firstOrNull() ?: continue
                if (i0 >= hs.size) continue
                val h = hs[i0]
                if (h <= hBase || h < 40) continue                       // 必须是"头顶"字号（比面板大）
                if (knownPlayerNames.contains(norm(t)) || NameLearner.isName(t)) {
                    synchronized(nameTagHist) {
                        nameTagHist.add(h)
                        while (nameTagHist.size > 40) nameTagHist.removeAt(0)
                        nameTagH = nameTagHist.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: h
                    }
                }
            }
        }
        for (n in gText.indices) {
            val tx = gText[n]
            // v8.19g296cg58：**字号判据**——实测两次 DUMP 完全一致：
            //   名字行「大号」h=65；内容行「。。。」「好无语」h=59。
            //   名字和内容是不同字号渲染的（游戏 UI 决定），是物理差异不是猜。
            //   只用于"确认名字"（h≥NAME_ROW_MIN_H），不用于否定——
            //   没有 h 或 h 偏小时退回位置推断，绝不会比原来更差。
            val hpx = try {
                val idx0 = gIdx[n].firstOrNull() ?: -1
                if (heights != null && idx0 >= 0 && idx0 < heights.size) heights[idx0] else 0
            } catch (_: Throwable) { 0 }
            val who: String = try {
                when {
                    // v8.19g296cg62（运行时自查）：**名牌/状态区不是聊天**——
                    //  DUMP 实弹：底部名牌「"🦋Sileus」y=748 h=57，字号比内容行还小，
                    //  会把 base 拉到 57，导致所有内容行都"像名字"，或反过来被当消息回。
                    //  聊天内容实测都在 y=100~560，700 以下一律不是聊天。
                    gY[n] > 700 -> ""
                    // v8.19g296cg54：**UI 噪声行**（时间戳「上午11:05」/ 退出确认弹窗 / 系统提示）
                    //  ——11-21 11:05 实弹：鲸宝回了「上午11:05」→「刚过十一点，怎么啦」，
                    //  又回了「确定要退出游戏吗？」→「不急，再待会儿」（退出框是它自己按返回键弹的）。
                    //  这类行不是人说的话：返回空串 → 树巡检/快通道/连发合并/AI 上下文全部跳过。
                    isUiNoiseRow(tx) -> ""
                    // 2026-12-15：整帧只剩名字行（没有低于名字字号的内容行 → hasContentRow=false）时，
                    //   字号判据停用 → 名字「示例玩家」被当成消息（触发回复 / 智能操控判"有人叫"→自己走）。
                    //   兜底：没有内容行 + 整行像名字 + 长度≤8 → 名字行（判定层跳过）。
                    //   改用已知名字/人像库判定（用户 12-15 18:38）：库里没有就不动，别再猜"像名字"
                    !hasContentRow && (knownPlayerNames.contains(norm(tx)) || NameLearner.isName(tx)) -> ""
                    // v8.19g296cg61（自查）：**字号证据优先于名字库**。
                    //  原来名字库判断排在字号判据前面 —— 只要某文本被误入库一次，
                    //  之后哪怕这一帧字号明确它是内容行，也会被永久吞掉（宁可错杀）。
                    //  现在：本帧能分清字号时，一切以字号为准；只有读不到 h / 整帧同字号时，
                    //  才退回"名字库 + 位置推断"兜底。
                    hasContentRow -> {
                        val k = norm(tx)
                        // v8.19g296cg151（用户 12-01 12:04「为什么聊天半天还会记录错误名字，
                        //  名字不是纯看节点树名字图层，到底怎么会把聊天读成名字」）——**污染源头修掉**。
                        //  实弹 DUMP 证实树里混着三种完全不同的 UI：
                        //      面板行「不太好 - 小鱼」h37 ／ 头顶气泡「不太好」h75 ／ 头顶名字标签「小鱼」h84
                        //  旧判据 `hpx >= nameH`（nameH = 最小高度+5%）是为"面板名字 65 > 内容 59"设计的，
                        //  一旦面板行(37)和头顶气泡(75)同帧，门槛被拉到 40 → **整句聊天被判成名字写进库**
                        //  （"不太好""芝麻开门""你好像有那个人格分裂"全是这么进去的，之后 isName 永真、
                        //  后面的话全归给它、还建了人像卡）。
                        //  现在：面板名字行只在**面板字号范围**内判（头顶元素不参与）；
                        //        头顶名字标签另用"与已知名字标签同高 + 文本像名字"判；
                        //        **入库一律还要过 looksLikeName**（含虚词/标点/空格的句子永远不入库）。
                        val inPanelRange = hpx < (hBase * 1.8f + 2f)      // 面板字号范围（排除头顶气泡/标签）
                        // 面板名字行：在面板字号范围、且只比内容行高一档（折成两行的内容行高度≈2倍，不算）
                        val panelName = inPanelRange && hpx >= nameH && hpx < nameH * 1.3f &&
                            (looksLikeName(tx) || knownPlayerNames.contains(norm(tx)))
                        val headTag = nameTagH > 0 && kotlin.math.abs(hpx - nameTagH) <= 3 &&
                            looksLikeName(tx)                                        // 头顶名字标签（标尺见 classifyPanelRows 开头）
                        if (panelName || headTag) {
                            // v8.19g296cg152（用户 12-01「名字要 100%」）：**只有面板名字行才入库**
                            //  （系统渲染的名字，事实）；头顶标签只用于"这行不是消息"，不再入库——
                            //  少一个入口，就少一类污染（「芝麻开门」这类 4 字气泡一旦高度碰上就进去了）。
                            if (panelName && isPlausibleName(tx) && k.length in 1..20 && k != "陌生" &&
                                k != "陌生人" && k != "陌生的" &&
                                !isSelfSent(tx) && !isReplied(tx) &&
                                knownPlayerNames.size < 300
                            ) knownPlayerNames.add(k)
                            ""
                        } else if (com.skyai.assistant.core.Config.speakerDetectEnabled) messageWho(tx, rows)
                        else "玩家"
                    }
                    // 无字号证据 → 名字库兜底（面板只剩一行名字时靠它）
                    knownPlayerNames.contains(norm(tx)) && tx.length <= 12 && !isLikelyNotName(tx) -> ""
                    isNameRowByPosition(tx, gY[n], merged) -> {
                        // 位置判据只做"本帧不回"，**不写名字库**——
                        //  位置是推断，推断错误一旦入库就永久封杀该文本（宁可漏回变哑巴）。
                        //  写库只允许有物理证据的路径（上面的字号判据）。
                        ""
                    }
                    else -> if (com.skyai.assistant.core.Config.speakerDetectEnabled) messageWho(tx, rows) else "玩家"
                }
            } catch (_: Throwable) { "玩家" }
            for (i in gIdx[n]) out[i] = who
        }
        return Array(rows.size) { out[it] ?: "" }
    }

    /**
     * v8.19g296cg64（用户 11-21 12:02「这个就是一个人」+ 12:00 实弹）：
     * **剥掉消息尾部的「 - 名字」**。光遇把说话人写在消息尾部，这是归属线索，
     * 但**正文里不该留着它**。实弹 12:00:24 喂给模型的原文：
     *     [user]陌生人说:是 - 陌生人
     * 模型看到的是「是 - 陌生人」，可能理解成"是，陌生人"，接出「那是怎么了」这种莫名句子。
     */
    private val MSG_SUFFIX_RE = Regex("\\s+[-－—]{1,2}\\s*([\\u4e00-\\u9fa5A-Za-z0-9_]{2,8})\\s*$")

    private fun stripNameSuffix(t: String): String {
        val s = t.trim()
        val m = MSG_SUFFIX_RE.find(s) ?: return s
        val body = s.substring(0, m.range.first).trim()
        return if (body.isNotEmpty()) body else s
    }

    /** v8.19g296cg61：消息行的说话人归属（"我"/"系统"/真实名字/"玩家"） */
    private fun messageWho(tx: String, rows: List<Triple<String, Int, Int>>): String {
        return when {
            isSelfSent(tx) -> "我"
            isSysLine(tx) -> "系统"
            else -> {
                val s = speakerOfRow3(rows, tx)
                // v8.19g296cg63：「陌生人」不是名字，是**未点亮**的占位 —— 多个陌生人
                //  若共用这一个身份，模型会以为同一个人自言自语（12:00 实弹逻辑断裂）。
                if (s.isBlank() || s == "玩家" || s == "陌生" || s == "陌生人" || s == "陌生的") "玩家" else s
            }
        }
    }

    /** 系统消息（上线/点亮/送心）——不是人说的话 */
    private fun isSysLine(s: String): Boolean =
        s.contains("进入了你的世界") || s.contains("点亮了您的星星") ||
            s.contains("上线了") || s.contains("送了你一颗心")

    /** v8.19g296cg54：聊天面板时间戳行（「上午11:05」「下午7:34」）——不是人说的话 */
    private val TIME_ROW_RE = Regex("^(上午|下午|凌晨|晚上|中午|早上)?\\s*\\d{1,2}\\s*[:：]\\s*\\d{2}$")

    /**
     * v8.19g296cg54：**UI 噪声行**——不是任何玩家说的话，任何入口都不许回复/当上下文。
     *  ① 聊天面板时间戳（占聊天行 12%，实弹 11:05:36 回了「上午11:05」）
     *  ② 退出游戏确认框（实弹 11:05:44 回了「确定要退出游戏吗？」→「不急，再待会儿」）
     *  ③ 举报/取消/确认这类弹窗按钮文本
     */
    private fun isUiNoiseRow(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return true
        if (TIME_ROW_RE.matches(t)) return true
        if (isExitConfirm(t)) return true
        if (isAnnouncement(t)) return true
        if (t == "取消" || t == "确认" || t == "确定") return true
        if (t.length <= 6 && (t.contains("举报") || t.contains("发送给客服"))) return true
        return false
    }

    /** v8.19g296cg60：**已废弃**——字号门槛改为按帧自适应（基准=众数 + max(3px,5%)），
     *  见 classifyPanelRows。写死像素在别的机型/字号下会失效。 */

    private fun isNameRowByPosition(
        s: String,
        y: Int,
        rows: List<Triple<String, Int, Int>> = treeRowsSnapshot3
    ): Boolean {
        return try {
            if (rows.size < 2) return false
            // v8.19g296ch13：**带语气词/助词/代词的短句不是名字**（实弹：「听懂了」3 字，
            //  下方同列有更长一行就被当名字行丢掉 → 永不回复）。
            //  真名极少含这些字，宁可把某个名字行当消息多回一句，也不能漏消息。
            if (s.length > 8) return false
            if (s.any { it in "的了啊吗呢吧呀哦嗯是我你他她它咱俺不没在就要会能想去看说谁咋啥很太都也还" }) return false
            val me = rows.filter { it.first.trim() == s }
                .minByOrNull { kotlin.math.abs(it.second - y) } ?: return false
            rows.any { r ->
                val tt = r.first.trim()
                // 名字和它的消息是**紧挨着的两行**：实弹间距 43~96‰；收到 180‰（原 300 太松）
                // v8.19g296cg52（用户 11-21 10:45「怎么啦」事件）：**长度差放宽到 ≥**——
                //  实弹：名字「江临」(2字) + 消息「怎么啦」(3字)，旧判据 3 > 2+1 不成立 →
                //  名字行判不出来 → 树巡检把「江临」当未回消息 → 快通道回了「嗯，我在呢」。
                //  代价：极短消息（如「哈哈」）下方有更长行时会被当名字丢弃，可接受。
                r.second > y && r.second - y <= 180 && tt.length >= s.length &&
                    kotlin.math.abs(r.third - me.third) < 140
            }
        } catch (_: Throwable) { false }
    }

    private fun looksLikeFreshMsg(text: String, y: Int = -1, x: Int = -1): Boolean {
        val s = text.trim()
        if (s.length < 2 || s == "聊天……") return noFresh("过短", s)
        if (selfUiMarkers.any { s.contains(it) }) return noFresh("自身UI标记", s)
        // v8.19g296ch14：**x 只能"确认是别人"，绝不能"确认是我"**
        //  实弹 23:08:03：对方发的「听懂了」x>=380（暮土大厅面板），被上一版判成
        //  "自己发的行"直接丢掉 —— 而鲸宝那段时间只发过「怎么啦，没听懂吗」。
        //  readPanelTexts3 的 x 语义在不同面板/分辨率下不一致，不能用来判归属。
        //  现在：左对齐（x in 1..379）→ 确认是别人，跳过所有自回判定；
        //        x 缺失或 >=380 → 一律退回文本判定（宁可多回一句，绝不漏消息）。
        val confirmedOther = x in 1..379
        val ambiguous = !confirmedOther
        if (ambiguous && isSelfSent(s)) return noFresh("自己发过", s)
        if (isReplied(s) || isRecentRepliedVariant(s)) return noFresh("已回复过", s)
        // v8.19g296ch5：**含第一/二人称的短句是"话"不是名字**——
        //  实弹 21:16:48「我也是」3 字无标点，被 NameLearner 当玩家名吃掉 → 永不回复。
        //  玩家名极少带"我/你/咱"，宁可误当消息多回一句，也不能装死。
        val hasPronoun = s.length <= 6 && s.any { it == '我' || it == '你' || it == '咱' || it == '俺' }
        // v8.19g296ch7：**纯英文单词也不当名字**——实弹「why」「ok」「Cuz you asked」
        //  都是正常对话，3 个字母无标点会被 NameLearner 当成玩家名吃掉。
        //  判据：全 ASCII + 至少 2 个字母 + ≤24 字符。
        val isAsciiWord = s.length <= 24 && s.none { it.code > 127 } &&
            s.count { it.isLetter() } >= 2
        // v8.19g296ch10：**这里原来写反了，是「很多话不回」的头号原因**
        //  旧：NameLearner.isName(s) || isLikelyNotName(s) → 只要含"干嘛/怎么/什么/
        //      说话/在吗/哈哈"就被判"疑似名字"直接丢。实弹：
        //      「干嘛不回我啊  .」被拒（日志明写 快通道拒（疑似名字））→ 永不回复；
        //      「笨蛋~」同样被吞（日志还被 5s 限频吃掉，连原因都看不到）。
        //  新：① isLikelyNotName 是"像聊天"的意思，只在**否定**时用（像聊天 → 绝不当名字）；
        //      ② 带标点/波浪号的一律是"话"（名字不会有 ~ ！ ？ …）。
        // v8.19g296cg53：**名字行判断已上移到 classifyPanelRows（唯一分类点）**。
        //  这里原来自己判一次，导致"每个入口各判一遍、漏一个就出事故"
        //  （11-21 10:44「江临」被快通道当消息回）。上游已把名字行过滤掉，
        //  本函数只管"这是不是一条值得回的新消息"，不再碰身份判定。
        if (knownPlayerNames.contains(norm(s)) && !isLikelyNotName(s)) return noFresh("已知玩家名", s)
        // v8.19g296cg161：`looksLikeRecentSelf`（60s 内相似度）删除——
        //  isSelfSent 已经用"最近 5 句精确/连续子串"判过，那才是事实；相似度只会误吞对方的话。
        // v8.19g296cda：自查补漏——系统公告/退出确认/乱码/散乱 OCR 也别触发快回复
        if (isAnnouncement(s)) return noFresh("系统公告", s)
        if (isExitConfirm(s)) return noFresh("退出确认", s)
        if (isGarbled(s)) return noFresh("乱码", s)
        if (isSystemPresence(s)) return noFresh("在场提示", s)
        // v8.19g296ch11：**jieba 碎片判定不再参与**（v8.18 为 OCR 乱读写的）。
        //  文本现在只来自节点树、一个字都不会错，这条规则只剩误杀正常句子的作用
        //  （「你回复好慢」「说话啊」就是被它连原因都吞掉）。删源，不加白名单。
        // v8.19g296cg161：`isEchoOfSelfReply` / `isJustRepliedBySelf`（LCS 0.55~0.6）删除，同上。
        // v8.19g296ceo：**自回加强**（用户 2026-11-13 00:15「为什么自己回复自己」）——
        //  自己发的话被树切成碎片读回来时（"整开整！" 是"…开整开整！"的尾巴），
        //  整句匹配拦不住 → 这里做「包含/被包含」判据（归一化后 ≥3 字重合即视为自己说过）。
        try {
            val b = normSelfChk(s)
            if (ambiguous && b.length >= 4) {
                for (self in Config.selfSent) {
                    val a = normSelfChk(self)
                    if (a.length < 3) continue
                    if (a.contains(b) || b.contains(a)) {
                        return noFresh("与我说过的话重合", s)   // v8.19g296cer：静默（高频，不刷日志）
                    }
                }
            }
        } catch (_: Throwable) {}
        return true
    }

    /** v8.19g296cdb：快通道统一入口——树新行与 OCR 现场候选共用（过滤/互斥/防双发一套） */
    private fun offerQuickReply(text: String, from: String = "未知", yHint: Int = -1, xHint: Int = -1) {
        // v8.19g296cep：**树里读到的名字一律进人像记忆**（用户 2026-11-13 00:20）——
        //  之前只在"回复成功 + 有装扮特征"时才 identify，导致名字学到了却不进记忆页。
        rememberName(from)
        val s = text.trim()
        if (!running) return
        // v8.19g296cg52（用户 11-21 10:45「怎么啦」事件实锤）：**这里原来没传 y/x**——
        //  looksLikeFreshMsg(s) 的 y=-1 → 内部"名字行"判据（要求 y>=0）被整条跳过 →
        //  名字行「江临」一路过闸 → 快通道回「嗯，我在呢」。现在把树里的 y/x 透传进来。
        if (!looksLikeFreshMsg(s, yHint, xHint)) return
        // v8.19g296cg14：同文本互斥（防主循环+快通道并发双发）
        if (!claimText(norm(s))) {
            Logx.i(" 快通道让位：同一句已在处理中（${s.take(12)}）")
            return
        }
        if (TemplateCoordinator.sendBusy || replyBusy.get()) {
            // v8.19g296cf6：**发送中来的消息不丢**——实弹 01:23:31：发「来啦来啦」的 4 秒里
            //  对方发「你在干嘛」，旧逻辑直接 return 且不入队 → 永久丢失（用户实弹抱怨）。
            //  入队保活，等发送链跑完由队列消费。
            try {
                val qn = norm(s)
                if (pendingQueue.putIfAbsent(qn, System.currentTimeMillis() to s) == null) {
                    Logx.i(" 发送中入队保活：「${s.take(14)}」")
                }
            } catch (_: Throwable) {}
            return
        }
        if (replyBusy.compareAndSet(false, true)) {
            replyExecutor.execute {
                try { doQuickReply(s, from) } finally { replyBusy.set(false) }
            }
        }
    }

    /** v8.19g296cdm：上一条消息的说话人（判断"这句是不是在跟第三方说"） */
    @Volatile private var lastIncomingSpeaker = ""
    @Volatile private var lastIncomingText = ""
    @Volatile private var lastIncomingTs = 0L

    /** v8.19g296cdm：从树行里推「这句话是谁说的」——按 y 序：带后缀名直接点名，
     *  裸名字行更新当前说话人，裸消息行归给最近的说话人。纯本地、只读、毫秒级。 */
    private fun speakerOfRow(rows: List<Pair<String, Int>>, text: String): String =
        speakerOfRow3(rows.map { Triple(it.first, it.second, -1) }, text)

    /**
     * v8.19g296cg151（用户 12-01 12:04「名字不是纯看节点树名字图层，到底怎么会把聊天读成名字」）
     * ——**说话人只用确定证据**：聊天面板把说话人写在消息尾部「内容 - 名字」（系统渲染）。
     *
     * 其余一律"未知"，**不再按位置猜**（取代 v8.19g296cem 的位置推断）：
     *  · 头顶气泡 / 名字标签的位置是滞后的（玩家在动，节点 y 是最后一次被看到的位置）——
     *    实弹「芝麻开门@383」上方最近的名字是「小鱼@276」，实际是 DeepSeek 说的；
     *    「不是呀大号是鲸宝」被归给上一句聊天的文字。猜错比不知道严重得多（会写进人像记忆）。
     *  · 旧写法"取 y 最大的匹配行"也是错的：「中午好 - DeepSeek」@595 之外，鲸宝自己回的
     *    「中午好呀」@704 也包含「中午好」→ 选中了没有后缀的那行 → 退到按位置猜 → 猜成「小号」。
     *
     * 这条路径**不受"分人识别"开关影响**（用户 12-01：「关闭分人识别不影响人像记忆的记录吧」）
     * —— 它不是推测，是读系统写在面板里的名字。
     *
     * @return 名字；拿不到返回 ""（调用方按"未知"处理，不建档、不落盘）
     */
    private fun speakerOfRow3(rows: List<Triple<String, Int, Int>>, text: String): String {
        if (rows.isEmpty() || text.isBlank()) return ""
        val tn = normFreshText(text)
        if (tn.isBlank()) return ""

        // 「内容 - 名字」→ (内容, 名字)；占位符不是身份
        fun suffixName(row: String): Pair<String, String>? {
            val sep = row.lastIndexOf(" - ")
            if (sep <= 0) return null
            val n = row.substring(sep + 3).trim()
            if (n.isEmpty() || n == "陌生" || n == "陌生人" || n == "陌生的") return null
            if (isTruncatedName(n)) return null      // v8.19g296cg154："D"/"De" 是截断，不是名字
            val c = row.substring(0, sep).trim()
            if (c.isEmpty()) return null
            return c to n
        }
        val named = ArrayList<Triple<Int, String, String>>()      // (y, 内容, 名字)
        for (r in rows.sortedBy { it.second }) {
            suffixName(r.first)?.let { named.add(Triple(r.second, it.first, it.second)) }
        }
        if (named.isEmpty()) return ""

        // ① 内容完全相等（树里同一句在闪，尾巴每帧不同 → 两端都过 normFreshText）
        named.lastOrNull { normFreshText(it.second) == tn }?.let { return it.third }
        // ② 内容前缀互相包含（≥4 字才敢用）。只比带名字的行——自己回的裸行（「中午好呀」）不在 named 里，天然排除
        named.lastOrNull {
            val s2 = normFreshText(it.second)
            tn.length >= 4 && s2.isNotEmpty() && (s2.contains(tn.take(6)) || tn.contains(s2.take(6)))
        }?.let { return it.third }
        return ""
    }

    /** v8.19g296cdm：**分析人**——这句该不该接。
     *  ① 自己说过的（鲸宝自己记得）→ 不接
     *  ② 换了另一个具体玩家在说、既非问句也没点我名字 → 玩家间对话，不插话
     *  纯本地字符串判定，不影响回复速度。 */
    private fun shouldSkipAsThirdParty(from: String, text: String): Boolean {
        // v8.19g296cdo：**本地不再判断"该不该接"**（用户 00:11：不准有不说话，交给后台 AI）。
        //  这里只拦一件客观事实：这句就是鲸宝自己刚发过的（防自回/防复读自己）。
        //  至于"谁说的、对谁说、要不要接"——全部由 AI 依据客观原文自己判断。
        if (isSelfSent(text)) {
            Logx.i(" 分析人：这句是自己说过的（鲸宝自己记得）→ 不接")
            return true
        }
        return false
    }

    /** v8.19g296cdo：**客观树原文**（按屏幕顺序，名字行就是发言人）——原样交给 AI，
     *  不做任何解读、不加"可能是XX"这类倾向性提示。 */
    private fun panelContextForAi(): String {
        // v8.19g296ch16：**改成「名字: 内容」配对格式**（治"逻辑不对马嘴"）
        //  旧写法把原始树行 flat 拼起来：`哇塞 / 欧尼 / 怎么了 / 怎么啦 / 想要当监护…`
        //  —— 名字行和消息行混在一起、顺序还是 y 序（不是时间序），模型根本分不清
        //  谁在跟谁说话。实弹 23:16：「你打算找监护吗？」被答成「你要是想找，我陪你看看」
        //  （主客颠倒），就是因为它不知道这句是谁问的。
        // v8.19g296cg58：改用带像素高度的读取（字号判名字）；读不到退回老接口
        val rxP = try { SkyAccessibilityService.instance?.readPanelRowsX() } catch (_: Throwable) { null }
        val rows3: List<Triple<String, Int, Int>>
        val hsP: IntArray?
        if (!rxP.isNullOrEmpty()) {
            rows3 = rxP.map { Triple(it.text, it.y, it.x) }
            hsP = rxP.map { it.h }.toIntArray()
        } else {
            rows3 = try { SkyAccessibilityService.instance?.readPanelTexts3() } catch (_: Throwable) { null }
                ?: return ""
            hsP = null
        }
        if (rows3.isEmpty()) return ""
        // ① v8.19g296cg53：**统一分类层**——"哪行是名字 / 这句谁说的"只在这里判一次。
        //  旧写法本函数自己调 isNameRowByPosition + speakerOfRow3，与判定层/树巡检/快通道
        //  各判一遍，漏一处就出「江临被当消息」这类事故。
        val kinds = classifyPanelRows(rows3, hsP)
        // ② 同一行被拆成两个 TextView（y 差 ≤3‰）→ 合并（合并段沿用首段身份）
        val merged = ArrayList<Triple<String, Int, Int>>()
        val mergedWho = ArrayList<String>()
        for (i in rows3.indices.sortedBy { rows3[it].second }) {
            val tx = rows3[i].first.trim()
            if (tx.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null && kotlin.math.abs(last.second - rows3[i].second) <= 3) {
                merged[merged.size - 1] = Triple((last.first + " " + tx).trim(), last.second, last.third)
            } else {
                merged.add(Triple(tx, rows3[i].second, rows3[i].third))
                mergedWho.add(kinds.getOrElse(i) { "" })
            }
        }
        // ③ 输出「名字: 内容」——空身份 = 名字行，绝不进正文
        // v8.19g296cg65（用户 12:04「严查对话逻辑」）：**这里只做"说话人对照表"，不是对话记录**。
        //  ① 跳过"我"的行——自己的话 history 里已有 [assistant]，再列一遍模型会以为对方也说了
        //  ② 只取最后 4 行——history 才是时间线，这里只是"屏幕上还显示着谁说了什么"的旁证；
        //     原来取 14 行，与 history 大面积重叠，同一段对话两份内容、顺序还不一样 → 逻辑错乱
        val sb = StringBuilder()
        var n = 0
        val seenBodies = HashSet<String>()
        val start = (merged.size - 6).coerceAtLeast(0)
        for (i in start until merged.size) {
            val tx = merged[i].first.trim()
            if (tx.isEmpty()) continue
            val who = mergedWho.getOrElse(i) { "" }
            if (who.isEmpty()) continue
            if (who == "我") continue          // 自己的话在 history 的 assistant 里，不重复列
            // v8.19g296cg64：正文去掉「 - 名字」后缀（后缀只用于归属，不该出现在对话正文里）
            val body = stripNameSuffix(tx)
            if (body.isEmpty()) continue
            // v8.19g296cg64：**同帧重复行只留一条**——实弹 12:00 面板里
            //  「那是不是有什么心事」同时出现在 @173（历史区）和 @725（最新区），
            //  上下文里同一句喂两遍 → 模型以为对方重复强调。
            val key = norm(body)
            if (key.length >= 2 && !seenBodies.add(key)) continue
            if (n >= 4) break                  // 只留最后 4 条（旁证，不是对话记录）
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(who).append(": ").append(body.take(60))
            n++
        }
        return if (n == 0) "" else sb.toString()
    }

    /** 字符二元组重合度（判断"这句是不是在接上一条"）——纯本地、O(n) */
    private fun bigramOverlap(a: String, b: String): Float {
        val na = norm(a); val nb = norm(b)
        if (na.length < 2 || nb.length < 2) return 0f
        val sa = HashSet<String>()
        for (i in 0 until na.length - 1) sa.add(na.substring(i, i + 2))
        var hit = 0
        var total = 0
        for (i in 0 until nb.length - 1) {
            total++
            if (sa.contains(nb.substring(i, i + 2))) hit++
        }
        return if (total == 0) 0f else hit.toFloat() / total
    }

    // v8.19g296cg90（用户 11-21 21:36 怒令）：canChimeAllowed（8 秒/90 秒冷却/让位分支）整体删除。
    //  判定链回归唯一规则：≥2 人（crowded）→ 全走模型，must→必回 / can→当场插 / skip→不插；
    //  一对一（confidentTwo）→ 规则层 0ms 必回。不再有任何时间冷却、让位、节流分支。
    //  冷场不哑巴由 skip 路径的「冷场插话」（沉默 ≥5 条 + must ≥0.03）负责。

    private fun doQuickReply(text: String, from: String = "未知") {
        // v8.19g296cei/cej：**连发合并**（用户 2026-11-13 00:01 纠正）——
        //  「谁都不是完美的…」+「。。」这种连发，**主消息永远是"有实质文字"的那条**，
        //  纯标点/表情只算补充（上下文由 panelCtx 全带），绝不顶替原话、更不丢弃。
        //  只有在原消息之后出现"更新的、且有实质文字的"消息时才切换主消息。
        var effText = text
        var effFrom = from
        try {
            // v8.19g296ch9：1200 → 600ms。这个 sleep 在**每条消息**的回复路径上，
            //  固定 1.2 秒等于给所有回复加了 1.2 秒；600ms 仍能接住绝大多数连发。
            Thread.sleep(600)
            val rowsRaw = treeRowsSnapshot.sortedBy { it.second }
            // v8.19g296cg53：**名字行在这里也剥掉**（统一分类层）——
            //  否则名字会被当成"更新的消息"顶替主消息（第 6 个入口，同款隐患）
            val kindsQ = try {
                classifyPanelRows(rowsRaw.map { Triple(it.first, it.second, -1) })
            } catch (_: Throwable) { emptyArray() }
            val rowsQ = rowsRaw.mapIndexedNotNull { i, r ->
                val t = r.first.trim()
                when {
                    t.isEmpty() -> null
                    i < kindsQ.size && kindsQ[i].isEmpty() -> null   // 名字行
                    else -> t
                }
            }
            val afterIdx = rowsQ.indexOfLast { it == text }
            val newer = if (afterIdx >= 0) rowsQ.drop(afterIdx + 1) else rowsQ
            // v8.19g296ch9：**不能选自己发过的/已回复过的/已知玩家名**——
            //  实弹 21:41:47 把鲸宝自己的「你才笨」当成更新的消息选走，导致真正的
            //  「就是你笨」被晾在未回区 4 秒（21:41:45 进树 → 21:41:51 才回）。
            val selfNames = knownPlayerNames
            val pick = newer.lastOrNull { s ->
                isMeaningfulText(s) &&
                    !isSelfSent(s) &&
                    !isReplied(s) &&
                    !isRecentRepliedVariant(s) &&
                    !selfNames.contains(norm(s))
            }
            if (pick != null && pick != text) {
                Logx.i("连发合并：「$text」→ 主消息改用「$pick」")
                effText = pick
                try {
                    val sp2 = speakerOfRow3(treeRowsSnapshot.sortedBy { it.second }.map { Triple(it.first, it.second, -1) }, pick)
                    if (sp2.isNotBlank()) effFrom = sp2
                } catch (_: Throwable) {}
            } else if (newer.isNotEmpty()) {
                Logx.i("连发合并：新行无实质文字（${newer.joinToString("/") { it.take(6) }}）→ 仍回原消息")
            }
        } catch (_: Throwable) {}
        _doQuickReplyInner(effText, effFrom)
    }

    /** v8.19g296cej：有实质文字？（≥2 个字母/数字/汉字；纯标点、纯表情不算） */
    /**
     * v8.19g296cep：**把名字塞进人像记忆**（用户 2026-11-13 00:20「节点里读到的名字都要塞进人像记忆里」）。
     * 过滤掉占位符（未知/在场玩家/自己/空）；identify("", name) 会在记忆页创建或更新该人。
     */
    /** v8.19g296cf6：**像聊天的串不是名字**——实弹 01:23:31「你在干嘛」被当名字登记进
     *  人像记忆 + knownPlayerNames → looksLikeFreshMsg 把它判成名字 → 对方再说这句话永不回复。 */
    /**
     * v8.19g296cg151（用户 12-01 12:04「名字不是纯看节点树名字图层，到底怎么会把聊天读成名字」）：
     * **文本像不像名字**——把一个文本**首次写进名字库**前的最后一道闸。
     *
     * 名字：短（≤16）、无标点、无空格、无虚词/代词/语气字、不是时钟、不带「内容 - 名字」后缀。
     * 只管"首次入库"；已知名的匹配不受此限——「坦诚的彩虹」这类含"的"的真名
     * 从面板「内容 - 名字」后缀 / 上线提示入库后照样认得。
     *
     * 实弹里被当成名字写进库的句子，这里全部拦下：
     *   「不太好」(不/太)、「中午好」(靠高度拦)、「你好像有那个人格分裂」(你/有/个)、
     *   「大号是鲸宝」(是)、「这是deepseek」(这/是)、「芝麻开门」(靠高度拦)。
     */
    private val NAME_PUNCT_CHARS = "，。！？…,.!?、；：~～（）()【】[]「」“”\"'《》<>—－=+/\\|@#￥%&*；"
    private val CLOCK_TXT_RE = Regex("^\\d{1,2}:\\d{2}$")
    /** 「明显是句子」的强特征字：代词/疑问/否定/判断/语气——真名里几乎不会出现 */
    private val SENTENCE_CHARS = "了你我他她它吗呢吧啊呀嘛啥怎哪是不没在就想要会有个好像觉得其实然后因为所以如果但是" +
        "谁哪里什为什跟和与把被让给这那太都也很最再说看去来做过没"

    /** 最基本的"能当名字"：长度 1~16、无空格、无标点。面板「内容 - 名字」后缀用这个（系统渲染，最可信） */
    private fun isPlausibleName(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 16) return false
        if (t.any { it.isWhitespace() }) return false
        if (t.any { it in NAME_PUNCT_CHARS }) return false
        return true
    }

    /** 明显是一句话而不是名字：长、有标点/空格、或含代词/疑问/否定/判断/语气字 */
    private fun looksLikeSentence(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        if (t.length > 16) return true
        if (t.any { it.isWhitespace() || it in NAME_PUNCT_CHARS }) return true
        return t.any { it in SENTENCE_CHARS }
    }

    /** 严格版：头顶名字标签要**首次**进名字库，除了基本合理，还不能像句子 */
    fun looksLikeName(raw: String): Boolean {
        if (!isPlausibleName(raw)) return false
        val t = raw.trim()
        if (t.contains(" - ") || t.endsWith(" -")) return false          // 面板「内容 - 名字」行
        if (looksLikeSentence(t)) return false                            // 虚词/代词/语气字
        if (CLOCK_TXT_RE.matches(t)) return false
        if (t == com.skyai.assistant.core.Config.ownName.trim()) return false
        return true
    }

    /**
     * v8.19g296cg154（回归实测抓到）：**明显被截断的名字**——全部拉丁字母且 ≤2 个。
     * 实弹日志 `12:35:27` 三条消息的后缀是 "D" / "De"：树里名字节点被拆成碎片，
     * 「内容 - DeepSeek」的后缀只拼到前几个字母。这种后缀会把聊天记到一张叫「D」的卡上 = 记错人。
     * 判据：中文单字名（"月"）是真实存在的，只拦**拉丁字母**的 1~2 字符。
     */
    private fun isTruncatedName(n: String): Boolean =
        n.length <= 2 && n.all { it.code < 128 && it.isLetter() }

    private fun isLikelyNotName(s: String): Boolean {
        if (s.contains("干嘛") || s.contains("怎么") || s.contains("什么") ||
            s.contains("说话") || s.contains("请问") || s.contains("在吗") ||
            s.contains("哈哈") || s.contains("出来") || s.contains("上线") ||
            s.contains("回复") || s.contains("哑巴") || s.contains("你好") ||
            s.contains("看看") || s.contains("聊聊") || s.contains("不理")) return true
        return false
    }

    /**
     * v8.19g296cg72（用户 13:18「人像记忆为什么有 啥-陌生人 / 唉 / 表情 / 玩家账号：对，行」）：
     * **人像记忆的名字清洗 —— 唯一入口**。返回 null = 不是名字，禁止建档。
     *
     * 实测脏数据来源：
     *   ① `啥 - 陌生人`：整条「内容 - 名字」被当名字（后缀没剥）
     *   ② `唉`：语气词被 speakerOfRow3 当名字候选
     *   ③ emoji：同上
     *   ④ `玩家账号：对，行`：UI 文本（含冒号）
     * 危害不只是人像页脏——这些会进 knownPlayerNames，玩家再说这个词就永远不回。
     */
    private fun cleanNameForMemory(raw: String): String? {
        var n = raw.trim()
        if (n.isEmpty()) return null
        // ① 「内容 - 名字」→ 取后缀那段（那才是名字）
        try {
            val m = MSG_SUFFIX_RE.find(n)
            if (m != null) {
                val suf = m.groupValues.getOrNull(1)?.trim() ?: ""
                if (suf.isNotEmpty()) n = suf
            }
        } catch (_: Throwable) {}
        // ② v8.19g296cg108（用户 11-30「名字可以是单字或者英文的，那 2 个地方无脑信」）：
        //  长度放宽到 **1..20**——单字昵称（「月/喵」）和长英文名（DeepSeekPlayer01）都要收。
        if (n.length !in 1..20) return null
        // ③ **只允许汉字/字母/数字**（与 PersonaMemory.isCleanName 同源）——
        //  含空格/标点/冒号/emoji/符号的一律不是名字：
        //  「啥 - 陌生人」「玩家账号：对，行」「🤔」「唉」全部在这里被拦。
        if (n.any { c -> !(c.code in 0x4E00..0x9FFF || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9') }) return null
        // ⑤ 占位符 / 代词 / 泛指（v8.19g296cg72：**含"陌生人"的一律不要**，用户 13:24 定的）
        //  注意：「大号」不能排除——那是真实玩家名，日志里就是它。
        if (n.contains("陌生人")) return null
        if (n in setOf(
                "陌生", "玩家", "在场玩家", "在场玩家说", "未知",
                "我", "自己", "对方", "有人", "某人", "路人", "路人甲", "路人乙"
            )
        ) return null
        // ⑥ v8.19g296cg108：**删掉 isLikelyNotName 的语义判断**——名字图层/上线提示是
        //   物理证据来源，"无脑信"；玩家叫什么就是什么（哪怕名字起成一句话）。
        return n
    }

    /**
     * v8.19g296cg107（用户 11-30「我人像记忆列表为什么把一大堆破烂读成一个人」）：
     * **一次性清洗历史脏数据** —— 名字入库已经改成"只认名字图层/上线提示"（删源），
     * 但过去从聊天内容推导进库的整句（「身体重要」「我想找姐姐」「你们搜就知道了」
     * 「宝宝你会遇到的啦」）还留在名字库和人像记忆里，这里用**清洗专用判据**扫一遍删掉。
     *
     * ⚠ 这套判据**不是入库规则**（入库不走它，走物理来源）；只用于清历史。
     * 真名很少 ≥6 个汉字，出现 2 个以上虚词/代词的短串基本是口语。
     */
    private fun purgeSentenceNames() {
        val sentenceChars = "的了着过吗吧啊呢呀哦嗯嘛都还就也又再很太更最是我你他她它们这那些个去来会要想能得把被跟和与对从才刚已经正将别没无"
        fun looksLikeSentence(n: String): Boolean {
            if (n.length >= 6 && n.any { it.code in 0x4E00..0x9FFF }) return true
            var hits = 0
            for (c in n) if (c in sentenceChars) hits++
            return hits >= 2
        }
        try {
            val bad = HashSet<String>()
            // ① 名字库（NameLearner）
            NameLearner.names.filter { looksLikeSentence(it) }.forEach {
                if (NameLearner.remove(it)) bad.add(it)
            }
            // ② 人像记忆（PersonaMemory）
            val dirtyPersona = com.skyai.assistant.core.PersonaMemory.list()
                .filter { looksLikeSentence(it.name) }
            if (dirtyPersona.isNotEmpty()) {
                com.skyai.assistant.core.PersonaMemory.purgeNames(dirtyPersona.map { it.name }.toSet())
                dirtyPersona.forEach { bad.add(it.name) }
            }
            if (bad.isNotEmpty()) Logx.ok("清洗历史脏名字：${bad.joinToString("/")}")
        } catch (_: Throwable) {}
    }

    private fun rememberName(name: String, msg: String = "") {
        // v8.19g296cg151（用户 12-01「关闭分人识别不影响人像记忆的记录吧」）：登记不再受
        //  "分人识别"开关控制（开关只管"要不要插话"）；"未知"进 identify 本来就不会建卡。
        //  同时名字必须**不像句子**——"你好像有那个人格分裂"这类绝不能再从这里建成卡。
        // v8.19g296cg72：统一走清洗（原来自带的几条判断拦不住"啥 - 陌生人"/"唉"/emoji/UI 文本）
        val n = cleanNameForMemory(name) ?: return
        if (looksLikeSentence(n) || !isPlausibleName(n)) return
        // 名字推导失败时 from 会等于消息文本本身 → 不登记（01:23 实弹）
        if (msg.isNotBlank() && norm(n) == norm(msg.trim())) return
        // 已经在库里就不重复打日志
        if (knownPlayerNames.contains(norm(n))) return
        try {
            com.skyai.assistant.core.PersonaMemory.identify("", n)
            Logx.i("人像记忆：已登记名字「$n」")
        } catch (_: Throwable) {}
    }

    /**
     * v8.19g296ceq：**这段文本是否真的来自节点树**（用户铁律：OCR 不参与回复）。
     * 树行是精确文本；OCR 会有错字/乱序/碎片拼接 → 归一化后与任一行相等或互相包含才算命中。
     * 树为空时返回 false（宁可这次不回，也不用 OCR 猜）。
     */
    private fun isTextInTree(s: String): Boolean {
        val n = normSelfChk(s)
        if (n.length < 2) return false
        val rows = treeRowsSnapshot
        if (rows.isEmpty()) return false
        return rows.any { r ->
            val a = normSelfChk(r.first)
            a.length >= 2 && (a == n || a.contains(n) || n.contains(a))
        }
    }

    /** v8.19g296ceo：自回比对用的归一化（只留字母/数字/汉字，转小写） */
    private fun normSelfChk(x: String): String {
        val sb = StringBuilder()
        for (c in x.lowercase()) if (c.isLetterOrDigit() || c.code in 0x4E00..0x9FA5) sb.append(c)
        return sb.toString()
    }

    private fun isMeaningfulText(s: String): Boolean {
        if (s.length !in 2..60) return false
        var n = 0
        for (c in s) if (c.isLetterOrDigit() || c.code in 0x4E00..0x9FA5) n++
        return n >= 2
    }

    private fun _doQuickReplyInner(rawTextIn: String, from: String) {
        // v8.19g296cg170（用户 12-01 15:47）：**面板行尾巴「 - 名字」必须剥掉**。
        //  实弹 15:46：快通道拿到的文本是「那我的生日是几号呀 - De」——名字被面板宽度截成
        //  "De"，这句被当成原文写进历史和人像 → 模型读到一个叫"De"的人。
        val text = rawTextIn.replace(Regex("\\s+-\\s+[^\\s-]{1,16}$"), "").trim()
        lastMsgFrom = from
        if (text.isEmpty()) return
        // v8.19g296cei：**纯标点/纯符号不回复**（「。。」「...」「？」这类）——
        //  实弹 23:57 回复"嗯？就两个点？"，既没人味也浪费一次 LLM。
        if (!isMeaningfulText(text)) return   // v8.19g296cer：静默
        try {
            val c = appCtx ?: return
            markReplied(text)          // 先登记：主循环 parseAndPick 不会再捞（防双发）
            if (shouldSkipAsThirdParty(from, text)) return
            // v8.19g296cg169（用户 12-01 15:40「都能判定我的回答了，对面的还能丢了」）：
            //  **快通道以前只回不记**——对方的话只有主循环那条路会写进人像，
            //  所以人像里只剩我们自己的回复。这里补上：认出是谁就落盘（isSelf=false），
            //  并把 currentPersonId 设成他，紧接着我们的回复会记到同一个人名下。
            try {
                val nm = from.trim()
                val okName = nm.isNotEmpty() && nm != "未知" && nm != "玩家" && nm != "在场玩家" &&
                    nm != "陌生" && nm != "陌生人" && nm != com.skyai.assistant.core.Config.ownName.trim()
                if (okName) {
                    val p = com.skyai.assistant.core.PersonaMemory.identify("", nm)
                    if (p != null) {
                        currentPersonId = p.id
                        com.skyai.assistant.core.PersonaMemory.recordChat(p.id, false, text)
                        Logx.i(" 人像落盘（快通道·对方）：$nm「${text.take(14)}」")
                        // v8.19g296cg174（用户 12-01 16:10「档案不是给了吗」）：**快通道也要查档案**。
                        //  之前 recallHint 只在主循环算，快通道直接跳过 → 模型只有"谁是当前对象"，
                        //  一条档案都拿不到（实弹：DeepSeek 问生日，答「这我哪知道」）。
                        //  BGE 本地推理，手机上几毫秒，不影响回复速度。
                        recallHint = try {
                            if (com.skyai.assistant.core.Config.memoryRecall)
                                MemoryRetriever.retrieve(p, text).text
                            else null
                        } catch (_: Throwable) { null }
                    }
                }
            } catch (_: Throwable) {}
            // v8.19g296ccz：**与主循环同款上下文**——场景提示（画面摘要/地图/玩家框，
            //  异步跑完下一 tick 自动更新到缓存）、人像记忆、问候语判断全部照常参与；
            //  只是取当前已有值，绝不为等它们而延迟回复。
            val isGreeting = Regex("^(你好|你好呀|你好啊|嗨|哈喽|哈啰|hello|hi|在吗|在么|有人吗|在不在|嗨喽)[~!！。.？?]*$")
                .containsMatchIn(text.trim())
            // v8.19g296cdi：问"周围/旁边/有什么"这类 → 用含画面元素的详细版缓存，
            //  和主循环 includeScene 的行为对齐（视觉理解不因走快通道而缩水）
            val askWhere = Regex("(哪|哪里|在哪|哪儿|旁边|周围|附近|边上|什么图|什么地图|位置|门口|大门|地方|有什么|看到什么|看见了什么|什么东西|什么人|有谁|有人吗|危险|蜡烛|先祖|冥龙|皮皮虾|石凳|光翼|玩家)")
                .containsMatchIn(text)
            val baseHint = if (askWhere && lastCachedHintDetail.isNotBlank())
                lastCachedHintDetail else lastCachedHint
            // v8.19g296cdo：客观原文（谁在跟谁说由 AI 自己看）
            val panelCtx = panelContextForAi()
            val hintFor = if (panelCtx.isNotBlank())
                baseHint + "\n\n【最近的聊天记录（已按屏幕位置把名字配给每句话；「我」=鲸宝自己，\"玩家\"=没认出名字的人）】\n" + panelCtx
            else baseHint
            // v8.19g296cdx：**个性聊天**——先用 flash 判断「谁在跟谁说、要不要回」，
            //  硬上限 900ms，失败/超时直接跳过（不影响回复）。开关关时零开销。
            var sceneNote = ""
            if (com.skyai.assistant.core.Config.personaChatEnabled) {
                try {
                    // v8.19g296ch1：**本地判定层**（bge-small-zh + MLP，离线 0 费用 30~60ms）
                    //  替代原来每次调 deepseek-flash 的 API 分人（慢且花钱）。
                    //  开关关 = 完全不跑，行为与原来一致。
                    val rowsA = treeRowsSnapshot3.ifEmpty {
                        treeRowsSnapshot.map { Triple(it.first, it.second, -1) }
                    }
                    // v8.19g296cg51（审计 P1-1）：节点高度同源传入，激活名字行高度配对
                    var hsA: IntArray? = null
                    val rxA = try {
                        SkyAccessibilityService.instance?.readPanelRowsX()
                    } catch (_: Throwable) { null }
                    val rowsA2 = if (!rxA.isNullOrEmpty()) {
                        hsA = rxA.map { it.h }.toIntArray()
                        rxA.map { Triple(it.text, it.y, it.x) }
                    } else rowsA
                    // v8.19g296cg53：统一分类层（"哪行是名字"只在这里判一次）
                    val spkA = classifyPanelRows(rowsA2, hsA)
                    val vd = com.skyai.assistant.core.LocalJudge.judge(rowsA2, text, from, spkA, hsA)
                    if (vd != null) {
                        com.skyai.assistant.core.LayerStats.record("分人", vd.ms)
                        val tierName = when (vd.tier) {
                            com.skyai.assistant.core.LocalJudge.TIER_MUST -> "必回"
                            com.skyai.assistant.core.LocalJudge.TIER_CAN -> "可插话"
                            else -> "不插"
                        }
                        Logx.i("本地判定：$tierName（must=" +
                               String.format("%.2f", vd.pMust) + " can=" +
                               String.format("%.2f", vd.pCan) + "）｜${vd.ms}ms｜${vd.why}")
                        when (vd.tier) {
                            com.skyai.assistant.core.LocalJudge.TIER_SKIP -> {
                                // v8.19g296cg62（运行时自查）：噪声（占位符/碎片）不计沉默，
                                //  否则占位符每 8 秒刷一次就够"沉默≥5"，冷场插话门槛失效。
                                val isNoise = vd.why.contains("占位符") || vd.why.contains("碎片") ||
                                    vd.why.contains("名字残片")
                                if (isNoise) {
                                    if (vd.why.contains("占位符")) lastPlaceholderRejectTs = System.currentTimeMillis()
                                    Logx.i("→ 不计沉默（${vd.why}）")
                                    return
                                }
                                silentStreak++
                                // v8.19g296cg56：**冷场插话**（同主循环）——「好无语」must=0.07
                                //  被判死 → 全程哑巴。沉默 ≥5 条且没明确拒绝就插一句短的。
                                if (silentStreak >= 5 && vd.pMust >= 0.03f) {
                                    sceneNote = "\n\n【聊天场景】玩家们在随便聊，你顺着气氛插一句短的，" +
                                        "一句话说完，不要追问、不要长篇。"
                                    Logx.i("→ 冷场插话（沉默 $silentStreak 条，must=" +
                                        String.format("%.2f", vd.pMust) + "）")
                                } else {
                                    Logx.i("→ 这句不接（已沉默 $silentStreak 条）")
                                    return
                                }
                            }
                            com.skyai.assistant.core.LocalJudge.TIER_CAN -> {
                                // v8.19g296cg90（用户 11-21 21:36 怒令）：8秒/90秒冷却全是脑残设计，删！
                                // 判定只有一条规则：≥2 人走模型，模型说插就插——不加任何时间冷却分支。
                                sceneNote = "\n\n【聊天场景】玩家们在互相聊，你插一句短的就行，" +
                                    "一句话说完，不要长篇、不要追问。"
                                Logx.i("→ 插一句（模型判定，当场回）")
                            }
                            else -> {
                                sceneNote = "\n\n【聊天场景】这句是在跟你说话，直接自然回应。"
                            }
                        }
                        silentStreak = 0
                    }
                } catch (_: Throwable) {}
            }
            val answer = try {
                DeepSeekClient.reply(
                    // v8.19g296cdp：**传裸文本**——reply 内部统一加「在场玩家说：」前缀，
                    //  这里再加一次会写出「在场玩家说:在场玩家说：xxx」污染历史（00:18 实弹）。
                    text,
                    hintFor + sceneNote,
                    if (isGreeting) null else buildPersonHint(),
                    // v8.19g296cdz：**真实说话人**（之前硬编码"未知"，节点树推出来的 from 白拿了）
                    from,
                    rawText = text
                )
            } catch (e: Throwable) {
                Logx.err("独立快通道 LLM 失败：${e.message}")
                ""
            }
            if (answer.isNullOrBlank()) return
            // v8.19g296cdo：AI 自己判断这次不接（输出 [SKIP]）→ 不发；这是 AI 的决定，本地不预设
            if (answer.contains("[SKIP]", ignoreCase = true)) {
                Logx.i(" AI 判断这次不接（[SKIP]）：${text.take(12)}")
                return
            }
            lastSendTs = System.currentTimeMillis()
            val started = TemplateCoordinator.sendChat(answer, c)
            if (!started) return
            // 与主动搭话同款全套登记（防自回/读回/上下文）
            // v8.19g296cf0：**用实际发出的文本登记**（润色后），不是主模型原文——
            //  之前用 answer（原文）登记，润色版没进任何「自己发过」的库 ⇒ 树里读到
            //  润色版认不出是自己 ⇒ 又回一遍（00:44 实弹「两条回复」）。
            val actual = TemplateCoordinator.lastActualSent.ifBlank { answer }
            recordSelfReply(actual)
            markSent(actual)
            markSelfSent(actual)
            markOwnMessageSeen(actual)
            try { DeepSeekClient.replaceLastAssistant(actual) } catch (_: Throwable) {}
            lastReplyText = actual
            lastReplyTextTs = System.currentTimeMillis()
            IntentEngine.noteReplySent()
            Logx.i("⚡ 独立快通道回复：「${text.take(16)}」→「${answer.take(20)}」（主循环未参与）")
        } catch (e: Throwable) {
            Logx.err("独立快通道异常：${e.message}")
        }
    }

    private fun startTreePoll() {
        if (treeThread != null) return
        lastTreeTexts = emptySet()
        treeBaselineDone = false
        try {
            treeThread = android.os.HandlerThread("SkyTreePoll").apply { start() }
            treeHandler = android.os.Handler(treeThread!!.looper)
            treeHandler?.post(treePoll)
            Logx.i(" 树巡检独立线程已启动（0.9~1.2s，不受主循环影响）")
        } catch (e: Throwable) {
            Logx.err("树巡检独立线程启动失败：${e.message}")
        }
    }
    private fun stopTreePoll() {
        try {
            treeHandler?.removeCallbacks(treePoll)
            treeThread?.quitSafely()
        } catch (_: Throwable) {}
        treeThread = null
        treeHandler = null
    }

    /** v8.19g296ccu：**tick 分段计时**——15 秒停摆定位。每段 >2s 立即打点名日志，
     *  慢轮（上一轮耗时 >1500ms）附全段明细；phaseStart 每轮开头重置，避免 delay 混入。 */
    private var phaseLast = 0L
    private var phaseName = "起"
    private val phaseBuf = StringBuilder()
    private var phaseRoundStart = 0L
    private fun phaseStart() {
        val n = SystemClock.elapsedRealtime()
        val round = if (phaseRoundStart > 0) n - phaseRoundStart else 0L
        // v8.19g296ccx：上轮总览（含最后一个打点到本轮开头 = 尾段+delay）——
        //  15 秒停摆到底落在哪一段，一条日志说清（仅慢轮输出，不刷屏）
        if (round > 1500 && phaseLast > 0) {
            val tail = n - phaseLast
            phaseBuf.append(phaseName).append("=").append(tail).append("ms(尾+delay)")
            Logx.i("⏱ 上轮分段总览 ${round}ms：$phaseBuf")
        }
        phaseRoundStart = n
        phaseBuf.setLength(0)
        phaseLast = n
        phaseName = "起"
    }
    private fun markPhase(name: String) {
        val n = SystemClock.elapsedRealtime()
        if (phaseLast > 0) {
            val dt = n - phaseLast
            phaseBuf.append(phaseName).append("=").append(dt).append("ms ")
            if (dt > 2000) Logx.i("⏱ 段耗时 ${dt}ms：$phaseName → $name")
        }
        phaseLast = n
        phaseName = name
    }

    /** 录屏失效提示限频 */
    private var capDownNotified = false

    /** v8.19g296cch：取帧连续失败计数——连续 5 次报"录屏可能被系统回收"，
     *  之后每 120 轮提醒一次（isReady 活着但 MediaProjection 被静默回收的显性化） */
    private var grabNullStreak = 0

    /** v8.19g296cci：视觉异步化——结果槽 + 忙标志。主循环永远不等视觉，
     *  后台线程跑完自动写回；inferSamples 改为同步访问 */
    private var lastLocalCache: VisionLocal.LocalFrame? = null
    private val visionBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** v8.19g296ccl：搭话判断后台化——同一时刻只跑一个判断（LLM 15 秒级，防叠加） */
    private val proactiveBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 组装当前聊天对象的人像记忆提示（名字/好感度/爱好/最近聊天） */
    private fun buildPersonHint(): String? {
        val id = currentPersonId
        val p0 = if (id != null) PersonaMemory.get(id) else null
        // v8.19g296cg171：**这句的说话人必须和这个人对得上**，否则用"在场全部档案"，
        //  不能拿上一条残留的人去套这一句（15:46 实弹：把示例玩家的生日答给 DeepSeek）。
        val speakerOk = p0 != null && lastMsgFrom.isNotBlank() &&
            lastMsgFrom != "未知" && lastMsgFrom == p0.name.trim()
        val p = if (speakerOk) p0 else null
        // v8.19g296cg166（用户 12-01 15:05「只有这个场景里有人是档案里的，就把这个场景里所有人的
        //   信息喂给模型，并告诉模型这只是档案资料」）：
        //  归属认不出来时（头顶气泡没有名字）以前什么都不给 → 模型只能瞎接，
        //  把 DeepSeek 的"喜欢吃烩饭"答成示例玩家的。现在改成**在场所有人档案一起给**。
        if (p == null) return if (com.skyai.assistant.core.Config.memoryRecall) buildSceneProfilesHint() else null
        return buildString {
            append("【当前聊天对象】").append(p.name)
            append("，好感度 ").append(p.affinity).append("/100（").append(PersonaMemory.affinityTone(p.affinity))
            append("——按这个态度对待他，好感度高就热情，低就冷淡）")
            // v8.17u：不要主动猜/叫对方名字，除非对方自己说了名字——避免"你好"→"是豆豆吧"
            append("；注意：不要主动猜对方是谁、不要叫出对方名字，除非对方明确自报名字。")
            // v8.19g296cg175（用户 12-01 16:14「不是说了这个人的档案直接全喂吗，哪里需要 BGE」）：
            //  **整份档案直接给**，不再做 BGE 筛选。BGE 那套只在该不该塞之间摇摆，
            //  实测把「生日=11月10号」以 0.567 判成"不相关"→ 模型只能答"这我哪知道"。
            //  现在：当前说话人确定 → 他的全部档案原样喂；没档案就不喂。
            if (com.skyai.assistant.core.Config.memoryRecall) {
                val prof = p.profile.entries.filter { it.value.isNotEmpty() }
                if (prof.isNotEmpty()) {
                    append("【他的档案·只是资料，不要提\"档案/记录\"，也不要直呼他名字】")
                    prof.forEach { (c, l) ->
                        append("；").append(c).append("=").append(l.takeLast(8).joinToString("/"))
                    }
                }
            }
            if (p.chatLog.isNotEmpty()) {
                append("；你们最近的聊天记录：").append(p.chatLog.takeLast(6).joinToString("；"))
            }
        }
    }

    /**
     * v8.19g296cg166：**在场玩家档案**（多人/归属未知时的兜底）。
     * 只取"名字出现在当前节点树里 + 有档案"的人，最多 4 个，每人最多 4 条/分类。
     * 明确标注是参考资料——要求模型不要提"档案/记录"，也不要把某人说成别人。
     */
    private fun buildSceneProfilesHint(): String? {
        val names = HashSet<String>()
        for (r in treeRowsSnapshot3) {
            val t = r.first.trim()
            if (t.isEmpty() || t.length > 16) continue
            if (r.second >= 800) continue                 // 底部名牌区不算在场
            if (t.contains(" - ")) continue
            if (!isPlausibleName(t) || looksLikeSentence(t)) continue
            names.add(t)
        }
        if (names.isEmpty()) return null
        val hits = PersonaMemory.list().filter {
            it.profile.isNotEmpty() && names.contains(it.name.trim())
        }
        if (hits.isEmpty()) return null
        return buildString {
            append("【在场玩家档案·只是参考资料，不是对话内容】")
            append("不要提\"档案/记录/资料\"这些词，也不要把甲的事说成乙的；是谁说的分不清时，不要替对方编事实。")
            hits.take(4).forEach { p ->
                append("\n· ").append(p.name).append("：")
                append(
                    p.profile.entries.filter { it.value.isNotEmpty() }
                        .joinToString("；") { (c, l) -> c + "=" + l.takeLast(8).joinToString("/") }
                )
            }
        }
    }

    /** 关闭聊天面板（左侧聊天条 ≥4 且无输入框时）。
     *  v8.18g10 定论：这就是聊天面板，点旁边空白就会消失（用户确认）；
     *  g7/g9 关不掉的真因＝候选点贴顶角落（y≈25→物理 30px）落在系统边缘手势/刘海安全区，
     *  点击被系统层吃掉到不了游戏（0907 实测 10 连击无效果）。
     *  现改点"面板旁边的空白"＝右缘中段：x≥930 避开中间光翼键与 jump(830,728)，
     *  y 250~500 避开顶部 HUD 与底栏；保留 ≥80 距离门槛；每次轮换候选，轮流试到有效点。 */
    private var lastChatPanelDismissTs = 0L
    private var dismissRound = 0

    // v8.18g11 静态禁区：已知 UI 热点，即使 YOLO 没检出（conf<0.3）也绝不能点过去。
    // 0907 实锤：旧候选 (930,30)/(970,60)/(950,25) 距设置键(912,78) 仅 51~65 归一化单位，
    // 高分屏(2712×1220)换算约 140px 勉强擦过 → 本机不复现；低分辨率/异形屏只有几十像素，
    // 直接命中设置键热区 → 别人手机上频繁点开设置面板（用户反馈"非常多"）。
    private val UI_HOTSPOTS = listOf(
        com.skyai.assistant.vision.P(912, 78),   // settings 设置键（右上角）
        com.skyai.assistant.vision.P(496, 76)    // wing_count 光翼计数（顶部中央）
    )
    private val HOTSPOT_SAFE = 130               // 归一化距离阈值，覆盖按钮热区 + 余量

    private fun tryDismissStrayChatPanel(targets: List<Target>, chatTexts: List<String>) {
        if (!Config.smartDismissChat) return
        val now = System.currentTimeMillis()
        if (now - lastChatPanelDismissTs < 10000) return
        if (chatFlowActive()) return                     // 正在走聊天发送流程，别打扰
        // v8.19g276：**硬门槛 —— 必须最近 60s 真的见过聊天面板（bubble/input）才允许关**
        // 铁证（用户 2026-10-22 报"乱点"）：19:53~19:55 在光遇活动页/大厅连打 4 次
        //   " 聊天面板：点空白(950,400)关闭"，而那时屏上只有「社区/赛事/组队招募/礼包/仓库」，
        //   旧判据 leftCol>=4 && !hasInput 把这些 UI 文字当成"跑偏的聊天面板" → 在大厅上乱点 ✗
        if (now - lastRealChatUiTs > 60_000) return
        val leftCol = targets.count { it.name == "chat_text" && it.p.x < 260 }
        val hasInput = targets.any { it.name == "input" }
        val hasBubble = targets.any { it.name == "bubble" }
        // 有气泡 = 还在正常聊天（面板本来就在），不该关
        if (leftCol >= 4 && !hasInput && !hasBubble) {
            val svc = SkyAccessibilityService.instance ?: return
            val occupied = targets.filter { it.conf >= 0.3f && it.name != "chat_text" }
                .map { it.p }
            val cands = listOf(
                com.skyai.assistant.vision.P(950, 400),  // 右缘中段
                com.skyai.assistant.vision.P(930, 300),  // 右缘中上
                com.skyai.assistant.vision.P(940, 500),  // 右缘中下
                com.skyai.assistant.vision.P(930, 250),  // 右缘偏上
            )
            fun minDist2(c: com.skyai.assistant.vision.P): Long =
                if (occupied.isEmpty()) Long.MAX_VALUE
                else occupied.minOfOrNull {
                    val dx = (it.x - c.x).toLong(); val dy = (it.y - c.y).toLong()
                    dx * dx + dy * dy
                } ?: Long.MAX_VALUE
            // v8.18g11：双重保险——①动态：离本帧已检出 UI ≥80；②静态：离已知热点 ≥130
            //（热点可能 conf<0.3 没被检出，只靠动态距离会漏，静态禁区兜底）
            fun hotspotDist2(c: com.skyai.assistant.vision.P): Long =
                UI_HOTSPOTS.minOfOrNull {
                    val dx = (it.x - c.x).toLong(); val dy = (it.y - c.y).toLong()
                    dx * dx + dy * dy
                } ?: Long.MAX_VALUE
            val ok = cands.filter {
                minDist2(it) >= 80 * 80 && hotspotDist2(it) >= HOTSPOT_SAFE * HOTSPOT_SAFE
            }
            val blockedByHotspot = cands.any { hotspotDist2(it) < HOTSPOT_SAFE * HOTSPOT_SAFE }
            if (ok.isEmpty()) {
                Logx.i(" 聊天面板：候选点被占住或落在 UI 热点禁区(设置/光翼)，本轮跳过（10s 后重试）" +
                    if (blockedByHotspot) " ← 禁区拦截生效" else "")
                lastChatPanelDismissTs = now
                return
            }
            val pick = ok[dismissRound % ok.size]
            dismissRound++
            svc.tap(Screen.toPxX(pick.x), Screen.toPxY(pick.y), 100)
            lastChatPanelDismissTs = now
            Logx.i(" 聊天面板：点空白(${pick.x},${pick.y})关闭（最近UI距离 ${Math.sqrt(minDist2(pick).toDouble()).toInt()}，左聊天条 $leftCol 条）")
        }
    }

    /** v8.17s：消息新鲜度——只把"本帧首次出现"的文本当作"刚说出口的话" */
    private var lastFreshTexts: List<String> = emptyList()

    /** 登记本帧文本，返回其中"首次出现"的那些（= 刚冒出来的新话）。
     *  已见过的（聊天记录残留 / 自己刚发的话被读回）不返回 → 永不回复，彻底根治翻旧账。 */
    // v8.18d 帧间差分快照：上一帧的行（y桶, 规范化文本）——同位置+相似文本 = 屏幕常显旧文字
    private var lastFrameLines: List<Pair<Int, String>> = emptyList()

    /**
     * v8.18d 根治版：帧间差分一级过滤 + msgSeen 二级去重。
     * 一级（根治自激振荡）：与上一帧同位置(y桶±1)且文本相似(lcs≥0.5/包含)的行 = 屏幕常显旧文字
     *   （自己刚发的回复/对方已读过的消息/引导UI）——跳过。不管 OCR 怎么误读变体，位置固定就是旧文字。
     *   ——替代回显窗/常驻过滤/轰炸节流的大部分职责（那些补丁全是"阻止振荡传播"，这是断源头）。
     * 二级（保留）：msgSeen 文本级去重（同文本 60s 不重复、转录变体合并、TTL 过期）。
     */
    private fun noteFreshMessages(lines: List<com.skyai.assistant.vision.VisionLocal.OcrLine>, allowed: Set<String>): List<String> {
        val now = System.currentTimeMillis()
        if (now - lastMsgSeenClearTs > 300_000) {   // 5 分钟全清一次，防"见过就永远不回"
            msgSeen.clear()
            lastMsgSeenClearTs = now
        }
        // 本帧快照
        val curSnaps = ArrayList<Triple<Int, String, String>>()
        lines.forEach { line ->
            val t = line.text.trim()
            if (t.length < 2 || t !in allowed) return@forEach
            val k = norm(t)
            if (k.length < 2) return@forEach
            curSnaps.add(Triple(line.y / 30, k, t))
        }
        // 字符集 Jaccard：同句 OCR 误读变体共享大部分字符（0.6+），不同句子通常 <0.5
        fun charJaccard(a: String, b: String): Float {
            val sa = a.toSet(); val sb = b.toSet()
            if (sa.isEmpty() || sb.isEmpty()) return 0f
            return (sa intersect sb).size.toFloat() / (sa union sb).size
        }
        // 一级：帧间差分——OCR 帧间隔 2.5~4s，文字跟人移动距离更大：y 窗口 ±8 桶（约 24% 屏，
        // 覆盖跑动场景）；不同消息靠 Jaccard 内容锚区分（窗口宽不增加误配）
        fun isOld(sn: Triple<Int, String, String>): Boolean = lastFrameLines.any { p ->
            kotlin.math.abs(p.first - sn.first) <= 8 && charJaccard(p.second, sn.second) >= 0.35f
        }
        val fresh = ArrayList<String>()
        for (sn in curSnaps) {
            if (isOld(sn)) continue
            // 二级：msgSeen 文本去重（转录变体合并保留）
            var isFresh = true
            if (sn.second.length >= 4) {
                val similar = msgSeen.keys.firstOrNull { sn.second != it && lcsRatio(sn.second, it) >= 0.7f }
                if (similar != null) {
                    msgSeen[similar] = now
                    isFresh = false
                }
            }
            if (isFresh && !msgSeen.containsKey(sn.second)) {
                msgSeen[sn.second] = now
                fresh.add(sn.third)
            } else {
                // 旧文本（msgSeen 命中）→ 更新快照让帧间差分下次也认得
                //（已处理过，不 fresh）
            }
        }
        lastFrameLines = curSnaps.map { Pair(it.first, it.second) }
        // 忘掉 60 秒没再出现的（聊天记录滚走后，同样的话再来还能回）
        val it2 = msgSeen.iterator()
        while (it2.hasNext()) if (now - it2.next().value > MSG_SEEN_TTL) it2.remove()
        // v8.19g296cde：**OCR 与回复链彻底无关**（用户红线：OCR 只用来定位）——
        //  这里只打日志，不再触发树刷新/点气泡/任何回复动作。
        // v8.19g296cet：「新消息 N 条」是 OCR 帧差分产物，日志一并删除（OCR 不参与）
        if (false) Logx.i("")
        return fresh
    }

    /** 主动把自己的发言登记为"已见过"，避免 OCR 读回时被当成新消息 */
    private fun markOwnMessageSeen(text: String) {
        msgSeen[norm(text)] = System.currentTimeMillis()
    }

    /** 是否正在走"唤出→输入→发送"流程（此时不要乱点） */
    private fun chatFlowActive(): Boolean =
        System.currentTimeMillis() - lastSendTs < 6000 ||
            System.currentTimeMillis() - lastChatPanelOpenTs < 6000

    /**
     * v8.19g133 主动搭话：**八道门全过**才开口。
     *
     * 【修复背景】本函数此前在全工程**零调用点**（死代码）——界面上那个「空闲搭话」设置
     * 从来没生效过。用户 2026-09-15 实测 104 秒内主动开口 0 次，不是效果差，是**没通电**。
     *
     * 【判断链】任一条不满足即闭嘴：
     *  ① 自动聊天开着（调用方判断）
     *  ② 不在发送流程中 —— 用 `sendBusy` **精确**判断。
     *     不再用 `chatFlowActive()` 的 6 秒窗：发送流程本身就要 ~7 秒，6 秒盖不住整个流程。
     *  ③ 待回队列为空 —— 有人等我回 → 闭嘴
     *  ④ 这一帧没有未回的真消息 —— 对方刚说话 → 闭嘴
     *  ⑤ 距「最近一次消息往来」超过「空闲搭话 N 秒」—— **唯一的时间参数，界面可调**
     *  ⑥ 曾经聊过天 —— 防"从没聊过就凭画面瞎编"
     *  ⑦ 旁边有人（画面里有玩家）—— 对着空气说话很怪
     *  ⑧ 让模型自己判断此刻适不适合（**带上聊天历史**，否则它不知道刚才聊了什么）
     *
     * 【铁律】只要有人说话、有消息没回 → **一律不搭话**。绝不打断正在进行的对话。
     */
    private fun proactiveAnswer(scene: Scene): String? {
        val now = System.currentTimeMillis()
        // 模型判过"不适合"→ 退避期，避免每轮都白烧一次 LLM 调用
        if (now < nextProactiveTryTs) return null
        // ② 发送流程占用中（精确，不用时间窗）
        if (TemplateCoordinator.sendBusy) return null
        // ③ 有人等我回 → 闭嘴
        if (pendingQueue.isNotEmpty()) return null
        // ④ 这一帧有未回的真消息 → 闭嘴（对方刚说话，不该插嘴）
        if (scene.messages.any { !isSelfSent(it.text) && !isReplied(it.text) && !isLikelyUiText(it) }) return null
        // ⑤ 安静够久了吗（唯一时间参数，界面上的「空闲搭话 N 秒」）
        //    起点 = max(我上次发言, 我上次收到消息) —— 两边任一有动静都算"还在聊"
        val lastActivity = maxOf(lastSendTs, lastMsgRecvTs)
        if (lastActivity <= 0L || now - lastActivity < Config.proactiveIntervalMs) return null
        // ⑤b v8.19g296ccd：**搭话无回应退避**——上一条搭话后对方一直没回，就别再叫了。
        //    （小米机 00:27/00:28 实弹：对方没回，63 秒后对同一人重复搭话「又美女…」，
        //    观感=自己回复自己。真人行为：叫两声没人理，就隔很久再说或干脆不叫。）
        //    规则：搭话后没得到回应 → 冷却 5 分钟；再搭再没回应 → ×2 递增（上限 30 分钟）。
        //    只要对方回过一次话（lastMsgRecvTs ≥ lastProactiveTs），冷却立刻清零恢复正常。
        if (lastProactiveTs > 0 && now - lastProactiveTs < proactiveNoReplyBackoffMs &&
            lastMsgRecvTs < lastProactiveTs) return null
        // ⑥ 有过对话才允许开口（防瞎编，但不再要求"当前帧必须有别人未回的话"——那样只能接话、永远不能开口）
        if (replied.isEmpty() && msgSeen.isEmpty()) return null
        // ⑦ 旁边得有人
        if (scene.targets.none { it.name == "player_lit" || it.name == "player_dark" }) return null

        return try {
            val t = DeepSeekClient.proactive(buildSceneHint(scene))
            // 判"不适合" → 退避 3 分钟再问（不然每轮都要调一次 LLM，纯烧 token）
            nextProactiveTryTs = if (t == null) now + PROACTIVE_BACKOFF_MS else 0L
            t
        } catch (e: Exception) {
            Logx.err("搭话判断失败：${e.message}")
            nextProactiveTryTs = now + PROACTIVE_BACKOFF_MS
            null
        }
    }

    /** 疑似把 UI 按钮/提示文字误识别成聊天消息：未知来源 + 单字或常见按钮词 */
    private val uiWords = setOf(
        "设置", "返回", "确定", "取消", "关闭", "发送", "确认", "添加", "分享", "截图",
        "输入", "消息", "聊天", "好友", "任务", "商城", "动作", "表情", "冥想", "星盘",
        "邀请", "举报", "屏蔽", "牵手", "拥抱", "交流", "点火", "重生", "下一页", "我知道了",
        "跳过", "开始", "继续", "完成", "升级", "兑换", "购买", "出售", "退出", "接受",
        "确认退出吗？", "确认退出吗", "确定要退出吗？", "是否退出", "提示",
        // v8.18g64：稳定出现的游戏 UI 文字误读——每次启动/收面板必被 OCR 读到，
        // 此前会走乱读门 3 击触发救回话术（对着空气回"没看懂诶？"）
        // "大送"（遇境界面固定文字，气泡=null 时仍被读到）、"仅有单选？"（设置项文案）
        "大送", "仅有单选", "仅有单选？"
    )

    /** v8.19g296cc4：鲸宝**自己悬浮窗/日志层**的固定文案——OCR 会连自己的 UI 一起扫进候选
     *  （小米机 20:53 实弹：「画面预览：无（未授权录屏）」「截图校准已启用√」「三步完成：
     *  气泡·输人·发送」「新建对话」「情绪：精神」「测试发送」全部入队滚雪球，把真消息
     *  「你好」埋死）。这些词是自家 UI，常驻屏幕、内容固定；玩家真发这些词的概率远低于
     *  垃圾入队的危害，contains 硬拦。 */
    private val selfUiMarkers = listOf(
        "画面预览", "截图校准", "三步完成", "新建对话", "情绪：", "测试发送",
        "未授权录屏", "含中文/非", "跳过 shell", "走节点写入", "节点写入", "引擎已启动",
        "截图校准已启用", "剪贴板",
        // v8.19g296cct：21:36 实弹「新消息 18 条」——用户开关操作/模型页日志文字被
        //  OCR 扫进队列滚雪球，把真消息「晚上好啊！」埋了 15 秒。补齐新出现的自家文案。
        "发送异常保护", "退出键校准点", "手势区", "避让系统", "视觉能力探测",
        "当前模型支持", "地图分类", "启动引擎", "折叠预览", "引擎已停止", "擎：已停止",
        "待回消息", "陪聊保持", "巡检统计", "残留节点", "面板无未回复", "队列合并"
    )

    /** v8.19g296cdj：光遇**系统在线/离线提示**——「大号 上线了」「xxx 进入了你的世界」等，
     *  不是玩家说的话，不回复。玩家名在后面，按关键词判定（真实发言几乎不会以这些词结尾）。 */
    private fun isSystemPresence(text: String): Boolean {
        val s = norm(text)
        if (s.isEmpty()) return false
        val tails = listOf("上线了", "下线了", "上线啦", "下线啦", "进入了你的世界",
            "离开了你的世界", "加入了你", "退出了你的世界", "已上线", "已下线")
        if (tails.any { s.endsWith(it) }) return true
        return s.contains("进入你的世界") || s.contains("离开你的世界")
    }

    private fun isLikelyUiText(m: Msg): Boolean {
        if (m.from != "未知") return false
        val t = m.text.trim()
        if (t.length <= 1 || uiWords.contains(t)) return true
        if (selfUiMarkers.any { t.contains(it) }) return true
        // v8.18g60：运营弹窗文字（0357 实弹"奇妙礼遇卡/创始人礼包/绘彩面具礼包"混进读法集）
        val bare = t.removeSuffix("！").removeSuffix("。").removeSuffix("？").removeSuffix("?").removeSuffix("!")
        if (bare != t && (bare.endsWith("礼包") || bare.endsWith("礼遇卡"))) return true
        return bare.endsWith("礼包") || bare.endsWith("礼遇卡") || bare.contains("限时礼遇")
    }

    /**
     * v8.19g296f：**纯节点树消息获取（7 秒残留试读 + 点面板 + 处理完关面板）**。
     * 用户规则（2026-10-30 02:23/03:58 口述定稿）：
     *  ① 「内容 - 名字」解析：name 与名字库对比，没有 → addManual 入库；AI 文本屏蔽名字
     *  ② 自发判定：内容命中自己发过 → 屏蔽；带名字后缀 = 别人复述 → 放行
     *  ③ 纯名字行/「聊天……」/纯符号行/相邻重复 → 跳过
     *  ④ **7 秒残留试读**：关面板后节点树残留仍可读 ~7 秒，先免点击试读；
     *     无新条目或超 7 秒 → 点气泡弹面板（实时重定位）再读；**处理完关面板恢复画面**
     *  ⑤ 增量：已回复（isReplied）的条目不重复回；只看最新一条（02:39 定稿，不回溯）
     */
    private fun fetchPanelNewMessage(scene: Scene, fallbackX: Int, fallbackY: Int, origText: String, tapAllowed: Boolean = true, bubblePersistMs: Long = 0L): Msg? {
        val acc = SkyAccessibilityService.instance ?: return null
        return try {
            // v8.19g296cdh：**15s → 3s**——原值把主循环整体暂停 15 秒（23:46 实弹：
            //  「上一轮耗时 15788ms｜起=26 抓帧=0 视觉=111 尾段=1」——所有段都毫秒级，
            //  15 秒全在这里自堵）。树读+关面板实际 ~1 秒，3 秒足够。
            suppressRecognize(3000)
            val now0 = System.currentTimeMillis()
            // ① 免点击试读——**不再限时间窗**（用户 01:22：残留树活着就一直免点击）。
            //   纯读树无副作用（~30ms），有货就零点击回复；没货再按 2s 规则决定点不点。
            // v8.19g296bo：残留树存活追踪——从有货变空 = 失效瞬间，精准记录存活时长。
            val rows0 = acc.readPanelTexts()
            // v8.19g296cg152：带高度的行只读这一次——判断"名字标签行"和说话人都用它
            //  （名字标签要认出来，否则"坦诚的彩虹"这种纯名字行会被当消息回复）
            val rx0 = try { acc.readPanelRowsX() } catch (_: Throwable) { emptyList() }
            // v8.19g296cb4：保险丝——已判定不可用时直接短路（不再点恢复），30s 提示一次
            if (rows0.isEmpty() && reviveFailCount >= 3) {
                if (now0 - treeUnavailableLogTs > 30_000L) {
                    treeUnavailableLogTs = now0
                    Logx.i("残留树不可用（连续 3 次恢复后仍 0 条）→ 疑似系统限制无障碍读取（vivo/OriginOS 管控）→ 请到 系统设置-无障碍-鲸宝 授权读取应用界面；期间节点树回复暂不可用")
                }
                return null
            }
            if (rows0.isNotEmpty()) reviveFailCount = 0
            if (rows0.any { it.first.isNotBlank() && it.first != "聊天……" }) {
                if (!residualHadRows) {
                    residualHadRows = true
                    residualFirstRowsTs = now0
                    Logx.i(" 残留树出现内容（${rows0.size} 条）→ 免点击期开始")
                }
            } else if (residualHadRows) {
                residualHadRows = false
                Logx.i(" 残留树失效：存活 ${(now0 - residualFirstRowsTs) / 1000}s（自首次读到内容起）→ 新消息需开面板刷新")
            }
            Logx.i(" 试读：距上次用面板 ${now0 - lastPanelUseTs}ms，残留节点 ${rows0.size} 条${if (residualHadRows) "（存活）" else "（空）"}")
            val hmap0 = HashMap<String, Int>()
            for (r in rx0) {
                val k = r.text.trim() + "|" + (r.y / 10)
                hmap0[k] = maxOf(hmap0[k] ?: 0, r.h)
            }
            val pick0 = parseAndPick(rows0) { t, y -> hmap0[t.trim() + "|" + (y / 10)] ?: 0 }
            if (pick0 != null) {
                markReplied(pick0.first)
                lastPanelUseTs = now0
                suppressRecognize(300)
                Logx.ok(" 免点击：残留节点树读到「${pick0.first.take(16)}」")
                // v8.19g296cf8：**名字推导换 speakerOfRow3**（需要 x 同列判据）——
                //  实弹 01:36：快通道有名字（DeepSeek: 想吃宵夜），这条免点击路径
                //  还是 parseAndPick 的旧推导 → 恒「在场玩家」。
                val rows3 = rx0.map { Triple(it.text, it.y, it.x) }
                val nm3 = if (rows3.isEmpty()) "" else speakerOfRow3(rows3, pick0.first)
                val from3 = nm3.ifBlank { pick0.second.ifBlank { "未知" } }
                return Msg(from = from3, text = pick0.first)
            }
            val inWindow = now0 - lastPanelUseTs < 2000
            if (inWindow) {
                // v8.19g296m/bf：**2 秒窗口内绝对不点面板**（用户明令）。残留树没新货 → 本条
                //   入队保活（不丢），等窗口过了点面板查新消息。
                Logx.i(" 2s 窗口内：残留树无新消息 → 本条入队保活，绝不开面板")
                lastNullFetchTs = now0
                return null
            }
            // v8.19g296bt：**疑似噪声候选不点击**——残留树死后 OCR 把动态气泡读成乱码
            // 变体，每条变体都点一次面板（01:49 实弹 8s 点 4 次）。噪声候选（回声/乱读/
            // 短串等被闸门拦过又放行的）只允许读树（FIFO/边界FIFO），树里没货就入队保活；
            // 点气泡刷新只允许「干净候选」或「气泡挂起兜底」触发。
            // v8.19g296cb3：**点击决策看树的状态**——
            //   树活着：噪声候选不点（变体洪水防护）、干净候选不点（新消息入队等树失效后
            //   随巡检刷新进来，实测残留树会自动更新）；树里有未回内容 → 免点击回复。
            //   树死了（空=失明）：**任何候选都允许点击恢复**——恢复是唯一要务，
            //   否则空树+噪声不点+兜底被队列锁 = 三方死锁（vivo 机 19:32 实弹）。
            if (residualHadRows) {
                // v8.19g296cck：**树活但连续查树无果 → 允许点击刷新**——「残留树会自动更新」
                //  并非所有设备/场景成立（12:26 主手机实弹：树 2 条旧内容 90 秒不更新，朋友的
                //  日语新消息永远进不了树 → 队列候选每 16 秒循环一遍永不回）。连续 3 次评估
                //  无果（globalNoResultCount，g296cc6 的全局计数）= 树不会自动更新的实证 →
                //  点气泡刷新树是唯一出路。噪声候选仍不点（变体洪水防护不变）。
                if (!tapAllowed) {
                    Logx.i(" 噪声候选：只读树不点击（残留节点 ${rows0.size} 条）")
                    lastNullFetchTs = now0   // cb2：噪声空查也计入 8s 抑制
                    return null
                }
                // v8.19g296cdj：**恢复铁律**——树只要有内容就绝不点气泡（用户 23:57 定案：
                //  能读到树就不需要 YOLO 点气泡；新消息本来就会自己进树）。
                // v8.19g296cg48（用户 2026-11-21 10:25「什么60s」）：**死锁窄例外整条禁用**——
                //  cg37 加的这个"树活也能点"的例外，加上 cg41 的 60s 冷却后仍然在半夜点了十几次，
                //  用户拍板：任何情况下都不自动点气泡。恢复铁律恢复为绝对规则。
                stuckNoResultCount++
                Logx.i(" 残留树存活 → 不点击（树有内容时一律不点，等消息自己进树）[${stuckNoResultCount}]")
                lastNullFetchTs = now0
                return null
            }
            // v8.19g296cg47（用户 2026-11-21 10:19 明令：「直接给这个点气泡恢复树的禁了！」）：
            //  **树空恢复点击整条禁用**——原逻辑树一读空就每轮（3~4s）尝试点气泡，
            //  日志实测 75 次（19:28~19:31 每 3~4 秒一次），点中面板输入框→键盘弹起→卡聊天输入。
            //  用户拍板：宁可等树自己回来（面板自然开关 + 树巡检会刷新），也不再自动点气泡。
            //  下方点气泡代码保留但不可达（将来要恢复只需删掉这个 return）。
            Logx.i(" 残留树为空 → 已禁点气泡恢复（cg47），只读树不点")
            lastNullFetchTs = now0
            return null
            Logx.i(" 残留树为空（失明）→ 点气泡恢复树（候选=${
                if (!tapAllowed) "噪声" else "正常"}，恢复优先）")
            // ② 点**玩家说话的聊天气泡**弹面板（v8.19g296cdg：恢复点气泡，但只点真气泡）
            //  v8.19g296cdf 我错改成点左下角「聊天按键」（那是打字键，打开的不是对话记录）——
            //  已撤回。真正的问题是 YOLO 把游戏内公告/弹幕/标题也认成 chat_text（23:26 实弹：
            //  点到屏幕顶 (336,37)）→ 面板没开 → 树还是空 → 反复点。现在加三道过滤：
            //  ① 位置：气泡只会出现在玩家说话处（y 250~950 千分比），屏幕顶部一律不认；
            //  ② 置信：conf ≥ 0.6；
            //  ③ 附近必须有玩家框（距离 ≤220 千分比）——"有人在那儿说话"才是气泡。
            //  一个合格气泡都没有 → **不点**（瞎点只会点空/误触），等气泡或树自己出现。
            var tapX = -1
            var tapY = -1
            try {
                val freshBmp = CaptureService.instance?.grab()
                if (freshBmp != null) {
                    val yt = try { VisionLocal.analyze(freshBmp, false).targets } catch (_: Throwable) { null }
                    freshYoloTargets = yt
                    val players = yt?.filter {
                        (it.name == "player_lit" || it.name == "player_dark") && it.conf >= 0.35
                    } ?: emptyList()
                    val yb = yt?.filter {
                        (it.name == "chat_text" || it.name == "bubble") && it.conf >= 0.6f &&
                            it.p.y in 250..950 &&
                            !isBadTap(it.p.x, it.p.y) &&      // v8.19g296ch15：点过没开面板的坏点跳过
                            
                            (players.isEmpty() || players.any { pl ->
                                kotlin.math.abs(pl.p.x - it.p.x) <= 220 &&
                                    kotlin.math.abs(pl.p.y - it.p.y) <= 260
                            })
                    }?.minByOrNull {
                        kotlin.math.abs(it.p.x - fallbackX) + kotlin.math.abs(it.p.y - fallbackY)
                    }
                    if (yb != null) {
                        tapX = yb.p.x
                        tapY = yb.p.y
                        Logx.i(" 点真气泡：($tapX,$tapY) conf=${(yb.conf * 100).toInt()}%（位置/玩家双过滤）")
                    } else {
                        Logx.i(" 没找到合格气泡（顶部文字/无玩家陪伴的都排除）→ 不点，等气泡出现")
                    }
                }
            } catch (_: Throwable) {}
            if (tapX > 0 && tapY > 0) {
                lastBubbleTapX = tapX.coerceIn(20, 980)
                lastBubbleTapY = tapY.coerceIn(20, 940)
                lastTreeDeadTapTs = System.currentTimeMillis()   // v8.19g296cg46：树空点击冷却记账
                ActionExecutor.tap(P(lastBubbleTapX, lastBubbleTapY), "节点树·点聊天气泡")
            } else {
                return null
            }
            sleep(300)
            val rows = acc.readPanelTexts()
            // v8.19g296cb4：恢复后仍 0 条 → 计数（≥3 次触发保险丝）
            if (rows.none { it.first.isNotBlank() && it.first != "聊天……" }) {
                reviveFailCount++
                markBadTap(lastBubbleTapX, lastBubbleTapY)
                Logx.i("恢复后仍 0 条（第 $reviveFailCount 次）｜该点拉黑 120s：($lastBubbleTapX,$lastBubbleTapY)")
            } else reviveFailCount = 0
            Logx.i(" 节点树全部文字（${rows.size} 条，y 千分比）：${
                rows.joinToString(" ｜ ") { "(${it.second})${it.first.take(16)}" }.take(700)
            }")
            val hmap1 = HashMap<String, Int>()
            for (r in rx0) {
                val k = r.text.trim() + "|" + (r.y / 10)
                hmap1[k] = maxOf(hmap1[k] ?: 0, r.h)
            }
            val pick = parseAndPick(rows) { t, y -> hmap1[t.trim() + "|" + (y / 10)] ?: 0 }
            // ③ 关面板（**v8.19g296cg54 回滚返回键**——用户 11-21 11:07：「发完消息多一层是否退出游戏」。
            //  面板被游戏自己收起时按 Back = 触发光遇「是否退出游戏」确认框，且 pressBack 返回 true
            //  只代表按键发出去了，不代表面板关了 → 一律恢复点屏幕，绝不按返回键。）
            var closeP = P(930, 450)
            val avoidTargets = freshYoloTargets ?: scene.targets
            var guard = 0
            while (guard < 3 && avoidTargets.any {
                    (it.name == "player_lit" || it.name == "player_dark") && it.conf >= 0.35 &&
                        kotlin.math.abs(it.p.x - closeP.x) <= 110 &&
                        kotlin.math.abs(it.p.y - closeP.y) <= 130
                }) {
                closeP = P(closeP.x, (closeP.y - 100).coerceAtLeast(120))
                guard++
            }
            if (guard > 0) Logx.i(" 关面板避人：落点有人 → 上移 $guard 次到 (${closeP.x},${closeP.y})")
            ActionExecutor.tap(closeP, "节点树·关面板")
            lastPanelUseTs = System.currentTimeMillis()
            suppressRecognize(300)
            val p = pick ?: run {
                // v8.19g296ch15：点开了面板却没有任何消息 → 这个点不是真气泡（头顶图标/静态UI）
                markBadTap(lastBubbleTapX, lastBubbleTapY)
                Logx.i(" 节点树：无新消息｜该点拉黑 120s：($lastBubbleTapX,$lastBubbleTapY)")
                return null
            }
            markReplied(p.first)
            // v8.19g296cg72：名字入库前统一清洗（节点树来源也要过闸）
            // v8.19g296cg107（用户 11-30「不是说了名字只按已上线和真实名字图层来吗？你在做什么狗屁闸门」）：
            //  **删源**——这里原来把 speakerOfRow3 推导出的 p.second 当名字入库，
            //  推导失败时 p.second 会退化成整句聊天（「身体重要」「我想找姐姐」就是从这条路进去的）。
            //  名字只认两个物理来源：① 聊天面板真实名字图层（字号判据，classifyPanelRows 内）
            //  ② 「XX上线了/下线了」系统提示。这里不再采集。
            Msg(from = p.second.ifBlank { "未知" }, text = p.first)
        } catch (e: Exception) {
            Logx.err("节点树消息异常：${e.message}")
            suppressRecognize(300)
            null
        }
    }

    /** v8.19g296f：解析节点树行 → 只看最新一条（02:39 定稿），通过过滤则返回 (content, name, y)
     *  v8.19g296cg152（用户 12-01「名字要 100%」）：归属只认「内容 - 名字」后缀，见下方注释。 */
    private fun parseAndPick(
        rows: List<Pair<String, Int>>,
        hOf: ((String, Int) -> Int)? = null
    ): Triple<String, String, Int>? {
        val msgs = mutableListOf<Triple<String, String, Int>>()
        var prevNorm: String? = null
        // v8.19g296cdl：**按 y 顺序推进「当前说话人」**——树里消息行有两种：
        //  ① 带后缀「内容 - 名字」（能直接点名）
        //  ② 裸行（面板里名字标签单独一行、消息在它下面）——原来的实现把裸行一律当「未知」，
        //     导致喂给模型的上下文是「好哦」「谁等你啊」这种不知道谁说的句子，
        //     多人聊天时自然接不像（用户 00:02：这就是「没承接上下文」的真因）。
        //  现在：遇到名字行（已知名/名字库）→ 记为当前说话人；后续裸消息行归给他。
        //  名字标签滚出屏幕的情况仍为「未知」（树里没这个信息，不编）。
        // v8.19g296bc：**纯名字行过滤**——面板里发送者名字会单独成一行（23:24 实弹：
        //   「坦诚的彩虹」裸名字行被当消息回了一句）。先扫一遍收集所有带后缀行的名字，
        //   再跳过「内容=已知名字」的无后缀行（那不是消息，是名字标签）。
        val knownNames = HashSet<String>()
        // v8.19g296cg154（用户 12-01「绝对不能出错，A 说话不能记成 B」）：
        // **同帧一致性校验**——同一句内容在本帧里的后缀必须唯一。
        //  · 正常面板：同一句话只出现一次，后缀 = 说话人（系统写的）
        //  · 两个人都说过同一句（「哈喽」）：本帧会有两个不同后缀 → 集合 size=2 → **不归属**
        //  · 自己说的话里恰好含 " - "（"哈哈 - 你好"）：会造出一个假后缀，
        //    但它只出现在这一行、且多半不过名字闸 → 被下面过滤掉
        val suffixOf = HashMap<String, MutableSet<String>>()
        for ((raw0, _) in rows) {
            val t0 = raw0.trim()
            val s0 = t0.lastIndexOf(" - ").takeIf { it > 0 } ?: continue
            val body0 = t0.substring(0, s0).trim()
            val n0 = t0.substring(s0 + 3).trim()
            if (body0.isEmpty() || n0.isEmpty()) continue
            if (n0.isNotEmpty()) {
                knownNames.add(n0)
                // v8.19g296cg151：面板后缀是系统渲染的说话人 = **最可信的名字来源**。
                //  入库只做最基本的合理性检查（长度/空格/标点），"坦诚的彩虹"这种含"的"的真名照收。
                if (isPlausibleName(n0) && !isTruncatedName(n0) &&
                    n0 != "陌生" && n0 != "陌生人" && n0 != "陌生的"
                ) knownPlayerNames.add(norm(n0))
            }
            // 只有"像名字"的后缀才参与一致性校验（否则内容里的 " - 你好" 会拉低置信度）
            if (isPlausibleName(n0) && !looksLikeSentence(n0) && !isTruncatedName(n0)) {
                suffixOf.getOrPut(norm(body0)) { HashSet() }.add(n0)
            }
        }
        for ((raw, y) in rows.sortedBy { it.second }) {
            val t = raw.trim()
            if (t.isEmpty() || t == "聊天……" || t == "聊天") continue
            val sep = t.lastIndexOf(" - ").takeIf { it > 0 } ?: -1
            val content: String
            val name: String
            if (sep > 0) {
                content = t.substring(0, sep).trim()
                val nm = t.substring(sep + 3).trim()
                // v8.19g296cg154：后缀名必须是"本帧唯一且像名字"的那个，否则**这一行不归属**；
                //  明显被截断的（"D"/"De"）也不归属——宁可不知道，不能记错人。
                val cand = suffixOf[norm(content)]
                name = if (cand != null && cand.size == 1 && cand.first() == nm &&
                    isPlausibleName(nm) && !looksLikeSentence(nm) && !isTruncatedName(nm)
                ) nm else ""
                if (name.isEmpty() && nm.isNotEmpty()) {
                    Logx.i(" 归属存疑：「${content.take(12)}」后缀「$nm」不唯一或不像名字（$cand）→ 不归属")
                }
            } else {
                content = t
                // v8.19g296cg151（用户 12-01「到底怎么会把聊天读成名字」/「名字要 100%」）：
                //  裸行的两种身份：
                //   ① 名字标签（**已知名**：面板后缀 / 上线提示入库的）→ 不是消息，跳过
                //   ② 其余裸行 → **未知归属**（name 留空）
                //  旧写法把裸行"归给上一个说话人"（currentSpeaker），这是在赌位置/顺序：
                //  头顶元素的位置是滞后的（玩家在动）→ 实弹「芝麻开门」被归给小鱼、
                //  「不是呀大号是鲸宝」被归给上一句聊天的文字。名字要 100% 就只有一条路：
                //  **没有「内容 - 名字」后缀就不归属**。
                // v8.19g296cg154（对抗用例抓到）：树里只有一行**陌生**的头顶名字标签（"小鱼"）时，
                //  它既不在本帧后缀里、也可能还没进过库 → 会被当成消息回一句"小鱼"。
                //  用名字标签高度标尺（[nameTagH]）兜底：与本帧已知名字标签同高 + 像名字 = 标签。
                val h = try { hOf?.invoke(t, y) ?: 0 } catch (_: Throwable) { 0 }
                val isTag = content in knownNames || knownPlayerNames.contains(norm(content)) ||
                    (nameTagH > 0 && h > 0 && kotlin.math.abs(h - nameTagH) <= 3 && looksLikeName(content))
                if (isTag) continue
                name = ""
            }
            if (content.isEmpty()) continue
            if (name.isEmpty() && content in knownNames) continue   // v8.19g296bc：纯名字行跳过
            // v8.19g296bm：时钟行过滤——系统时钟（01:10 这种 HH:mm）偶尔混进树，不是消息
            if (name.isEmpty() && Regex("^\\d{1,2}:\\d{2}$").matches(content)) continue
            // 纯符号行（.......... 等）→ 屏蔽（用户 02:47 规则）
            if (content.all { it == '.' || it == '。' || it == '·' || it == '…' || it == '~' }) continue
            // v8.19g296s：norm 为空的行（纯 emoji  等，符号被 norm 剥光）→ 跳过。
            //   05:30 实弹： norm 为空 → 已回复登记记不住 → 边界FIFO 每轮挑中
            //   → 连回两次「是不是卡了」。空 norm 无法去重、无法匹配，只会死循环。
            if (norm(content).isEmpty()) continue
            // v8.19g296av：退出确认弹窗文字若出现在面板树里 → 跳过不答
            if (content.contains("确定要退出") || content.contains("退出游戏") ||
                content.contains("确认退出")) continue
            // v8.19g296p：光遇**系统提示**在节点树里也是文本节点 → 05:13 实弹：
            //   「vivo正小号 上线了！」被当聊天消息回了「嗯，看到你上线了」。
            //   按结尾特征滤掉（真人类似发言极少，代价只是漏一条寒暄）。
            // v8.19g296q：滤之前把「上线了！」前面的名字查人像记忆库（用户 05:19 要求）——
            //   不在库里就 addManual 入库；这样上下线通知顺带变成名字采集源。
            if (content.endsWith("上线了") || content.endsWith("上线了！") ||
                content.endsWith("下线了") || content.endsWith("下线了！") ||
                content.endsWith("回归了") || content.endsWith("回归了！") ||
                content.endsWith("离开了") || content.endsWith("离开了！")) {
                var nm = content
                for (sfx in listOf("！", "!", "上线了", "下线了", "回归了", "离开了")) nm = nm.removeSuffix(sfx)
                nm = nm.trim()
                // bug检查修正：nm 至少 2 字——「我上线了」这类真人发言会提取出「我」，
                //   单字入库会污染名字库（模拟验证 05:19）
                // v8.19g296cg72：这是名字的**第二个许可来源**（用户 13:20 明确保留）；
                //  同样过 cleanNameForMemory 的闸（纯汉字/字母/数字、2~12 字、非占位符）。
                // v8.19g296cg97+（用户纠正）：名字采集不跟分人识别绑定，始终开
                val cleanNm = cleanNameForMemory(nm)
                if (cleanNm != null && !NameLearner.isName(cleanNm)) {
                    NameLearner.addManual(cleanNm)?.let { Logx.ok(" 上线提示名字入库：$it") }
                }
                continue
            }
            // 纯名字行 → 跳过
            if (name.isEmpty() && content.length <= 12 && NameLearner.isName(content)) continue
            val nn = norm(content)
            if (prevNorm == nn) continue   // 相邻重复（面板重复渲染）
            prevNorm = nn
            msgs.add(Triple(content, name, y))
        }
        // v8.19g296h：**队列优先 FIFO**——04:24 实弹：5+6/2+3/4+6 连发，"从最新挑"
        //   只回了 2+3 和 4+6，5+6 被"已回复边界"挡死永远轮不到。
        //   待回队列里的都是刚见过、没答过的 → 按入队时间从老到新，在树里找对应
        //   未回复行先答（FIFO 才是正常对话顺序）。没有队列对应才走"从最新挑"。
                // v8.19g296r：**触发时间 FIFO**（用户 05:21 定稿：按消息发送顺序回）——
        //   05:21 实弹否决锚点：树是双列交错渲染且会滚动，y 顺序≠时间顺序
        //   （7+6 一次读 y=645、下次读 y=292；怎么不回我 重复渲染 4 处）→
        //   锚点按文本定位撞重复就乱套，7+6/658+6 被插队、怎么不回我 被反复回。
        //   唯一可靠的时间顺序 = OCR 触发时刻（pendingQueue 带入队时间戳）。
        //   队列只当"顺序表"：最老的先在树里找对应行 → 用树零错字原文答 → 出队。
        //   回答用的文字仍然 100% 来自节点树。
        // v8.19g296bb：**同文按份数判定**——朋友可能发和鲸宝一模一样的文字（互发「你好呀~」，
        //   23:04 实弹：树里两行「你好呀~」全被 isSelfSent 吃掉 → 不回）。
        //   树里同文行数 > 自己已发份数 → 多出的份数是别人的 → 该行可回（只数份数，不看文字）。
        val treeCnt = HashMap<String, Int>()
        for (m in msgs) {
            val k = norm(m.first)
            if (k.isNotEmpty()) treeCnt[k] = (treeCnt[k] ?: 0) + 1
        }
        val ownCnt = HashMap<String, Int>()
        synchronized(recentSentTexts) {
            for ((_, sn) in recentSentTexts) ownCnt[sn] = (ownCnt[sn] ?: 0) + 1
        }
        fun selfSkippable(text: String): Boolean {
            if (!isSelfSent(text)) return false
            val k = norm(text)
            return (treeCnt[k] ?: 0) <= (ownCnt[k] ?: 0)
        }
        // v8.19g296cb3：**时间感知版**——FIFO 用。同文相撞时看时间：
        // 自己最近一次发该文本之后 ≥15s 才入队的 → 是对方的（自己发言的回声几秒内就回来，
        // 对方的同文消息不会那么巧）。19:32 实弹：朋友发「你好」恰好撞上鲸宝发过的「你好」，
        // 旧逻辑按份数 1≤1 全吞 → 永不回复。
        fun selfSkippableVs(text: String, queueTs: Long): Boolean {
            if (!isSelfSent(text)) return false
            val k = norm(text)
            if ((treeCnt[k] ?: 0) > (ownCnt[k] ?: 0)) return false   // 树里份数多于自己发的 → 有别人的份
            val ownLastTs = synchronized(recentSentTexts) {
                recentSentTexts.lastOrNull { it.second == k }?.first ?: 0L
            }
            if (ownLastTs == 0L) return true
            return queueTs - ownLastTs < 15_000L   // 入队距自己发言 <15s = 自己的回声
        }
        // v8.19g296bd：**裸行补名字**——游戏面板同人说的话只有第一条挂名字，后面全是裸行。
        //   命中裸行时从同树里找同文（精确或 lcs≥0.6）的带名行，把名字抄过来 →
        //   from 进入历史「小鱼说:原文」→ 多人分人 + 结合上下文（DeepSeekClient v8.17z 已支持）。
        fun attachName(hit: Triple<String, String, Int>): Triple<String, String, Int> {
            if (hit.second.isNotBlank()) return hit
            val hn = norm(hit.first)
            // v8.19g296cg152（用户 12-01「名字要 100%」）：**只认精确同文**
            //  旧写法 `lcsRatio >= 0.6` 是模糊匹配——「你给我站住」vs「你给我站好」LCS 0.8，
            //  会把别人的名字抄过来。同一句话在面板里有名字后缀 = 事实；相似 ≠ 同一句。
            // v8.19g296cg154：同文带名行**必须唯一**——两个人都说过「哈喽」时
            //  第一行是 A、第二行是 B，抄第一个就错了 → 多个候选一律不归属。
            val cands = msgs.filter { it.second.isNotBlank() && norm(it.first) == hn }
                .map { it.second }.distinct()
            val bestName = if (cands.size == 1) cands.first() else ""
            if (cands.size > 1) {
                Logx.i(" 名字补全跳过：「${hit.first.take(12)}」同文带名行有 ${cands.size} 个（$cands）→ 无法确定")
            }
            if (bestName.isNotBlank()) {
                Logx.i(" 名字补全：「${hit.first.take(12)}」← 同文带名行「$bestName」")
                return Triple(hit.first, bestName, hit.third)
            }
            return hit
        }
        val qSorted = pendingQueue.entries
            .filter { it.value.second.isNotBlank() }
            .sortedBy { it.value.first }
        for (q in qSorted) {
            val qn = norm(q.value.second)
            if (qn.isEmpty()) continue
            val hit = msgs.firstOrNull { m ->
                !isReplied(m.first) && !(selfSkippableVs(m.first, q.value.first) && m.second.isBlank()) &&
                    // v8.19g296ccf：**纯名字行过滤补进 FIFO**——g296bc 只加了实时路径，FIFO 漏了
                    //（小米机 00:29 实弹：新玩家「乐观的雪花」的名字行被 FIFO 命中 → 回 3 次
                    //  「嗯？咋啦」「你在说我名字吗」「哦哦原来你是说这个」）。
                    !(knownPlayerNames.contains(norm(m.first)) && m.second.isBlank()) &&
                    (norm(m.first) == qn || lcsRatio(norm(m.first), qn) >= 0.5f)
            }
            if (hit != null) {
                Logx.i(" FIFO：队列「${q.value.second.take(14)}」↔ 树「${hit.first.take(14)}」")
                return attachName(hit)
            }
        }
        // 队列全对不上树（OCR 没触发过的消息，如 7+6/658+6 这种短气泡）→
        //   在"最新已回复边界"内的未回区取最老（FIFO 兜底）。边界 = 从最新往前
        //   第一条 40s 内回过的消息，更早的不碰（防挖清朝历史）。
        //   仅在 2 分钟内有对话时启用（重启后 lastConvTs=0 → 禁用，防翻旧账）。
        if (System.currentTimeMillis() - lastConvTs < 120_000) {
            val zone = ArrayDeque<Triple<String, String, Int>>()
            for (m in msgs.reversed()) {
                // v8.19g296cce：**兜底强过滤**——isSelfSent 命中一律跳过（不限名字/份数）。
                //  边界FIFO 是挖历史的兜底路径，同文相撞的精细判定在 FIFO 主路径（队列匹配）
                //  做；兜底宁可少回，绝不能把自己的启动播报/历史回复当消息再答一遍
                //  （00:30 实弹：树里启动播报行被捞 → 回「啊？什么大王」）。
                if (isSelfSent(m.first)) continue
                if (selfSkippable(m.first) && m.second.isBlank()) continue
                if (isReplied(m.first)) break
                zone.addFirst(m)
            }
            zone.firstOrNull()?.let {
                Logx.i(" 边界FIFO：未回区最老「${it.first.take(14)}」")
                return attachName(it)
            }
        }
        return null
    }





    /**
     * 可回复消息确认（v7.3 修复）：游戏聊天气泡通常只出现几秒，
     * 要求两帧确认会错过大部分问候。只要视觉模型确认 reply_safe
     * （画面里存在其他玩家的可见气泡）且消息通过 UI/自言自语过滤，第一帧就直接回复。
     */
    private fun confirmIncoming(scene: Scene, candidate: Msg?, exemptReplySafe: Boolean = false): Msg? {
        if (candidate == null) return null
        // v8.18g23：乱读救回豁免 replySafe——0908 实弹"吃了-示例玩家"实锤救回断链：
        // 第 3 击放行（rescuedGarbled 已登记）后，VLM 气泡检测漏检（气泡=null → reply_safe=false）
        // 在这里把救回消息掐死，固定话术永远发不出去。OCR 读到文本本身就证明气泡在屏，
        // 且救回走固定话术不进模型，风险可控 → 60s 窗口内的救回文本豁免 replySafe。
        val isRescue = rescuedGarbled[norm(candidate.text)]?.let {
            System.currentTimeMillis() - it < 60_000L
        } == true
        // v8.19g296aq：队列恢复候选免 replySafe——气泡消失后靠树拿原文，
            //   7s 窗口外由队列触发补开面板（20:48 实弹：消息卡队列永远等不到面板打开）
            if (!scene.replySafe && !isRescue && !exemptReplySafe) return null
        // v8.18g21：无昵称的世界气泡消息（from 空白）不再整条静默拒绝——0907 实弹"是呀"
        // 五帧全因 from 空白被这里吞掉。兜底标"未知"继续走（未知来源回复已被"你怎么还在线"
        // 实弹验证可正常回复；纯 UI 短词仍由 isLikelyUiText 前置拦截，不受影响）。
        val fixed = if (candidate.from.isBlank()) {
            Logx.i("v8.18g21 空名兜底→未知继续回复：${candidate.text}")
            candidate.copy(from = "未知")
        } else candidate
        // v8.19g296n：实验模式放行单字（用户实弹「对」没回）——树给零错字原文，
        //   OCR 读出单字也值得查一次树；非实验模式保持 <2 枪毙（防 OCR 单字噪声）
        if (fixed.text.trim().length < 2 && !Config.copyExperiment) return null
        if (isRescue && !scene.replySafe) Logx.i("v8.18g23 救回豁免 replySafe，继续走固定话术：${fixed.text}")
        Logx.ok("确认可回复消息：${fixed.from}: ${fixed.text}")
        lastConvTs = System.currentTimeMillis()   // v8.18g150：对话档(500)的 90s 窗从这里起算
        return fixed
    }

    // ---------------------------------------------------------------- 自发言识别

    /** 自己最近发送过的文本（持久化记忆，重启不丢）。光遇聊天会把发言显示在屏幕上，
     *  视觉转录可能与原文有细微差异（空格/标点/截断），必须做相似匹配才能可靠识别"哪些话是自己发的"。 */

    private fun norm(t: String): String =
        t.replace(Regex("[\\s\\p{P}\\p{S}]"), "").lowercase(Locale.ROOT)

    // v8.18g114：寒暄白名单（norm 后精确匹配，不做包含——防误伤）。
    // 背景：0112 实弹玩家B回「好哦」被传话层误判垃圾 → 漏回正常交流。
    // 命中即强制放行走回复；防刷兜底：msgSeen 去重 + 发言冷却本就存在，无刷屏风险。
    private val GREETING_WHITELIST = setOf(
        "好", "好哦", "好呀", "好的", "好嘞", "好滴", "好吧", "好耶", "好的呢",
        "嗯", "嗯嗯", "嗯呢", "哦哦", "噢噢", "啊这", "这样啊", "这样呀", "是的",
        "哈哈", "哈哈哈", "哈哈哈哈", "哈哈哈哈哈", "嘿嘿", "嘻嘻", "笑死",
        "666", "6", "yyds", "ok", "行", "行吧", "行呀", "可以", "可以呀",
        "晚上好", "早上好", "下午好", "晚安", "早安", "午安",
        "你好", "您好", "嗨", "嗨嗨", "哈喽", "hello", "hi"
    )

    private fun isGreetingText(text: String): Boolean = norm(text) in GREETING_WHITELIST

    /**
     * v8.19g296cg54：**已废弃**——曾用于「面板空闲自动关」的返回键优先判断。
     *  用户 11-21 11:07 实弹：发完消息后多出一层「是否退出游戏」确认框。
     *  原因：pressBack 返回 true 只代表按键事件发出，不代表面板真的关着；
     *  面板已被游戏自己收起时按 Back = 退出游戏确认。**全工程禁止用返回键关面板。**
     */
    @Deprecated("禁止用返回键关面板（会弹退出游戏确认）")
    private fun panelIdleCloseNeedsTap(): Boolean = false

    /**
     * v8.19g296cg159（用户 12-01 14:01「自己发过的自己记下来不就好了！只记最近的 5 句！
     *   只要是 100% 一样的不就是自己发的」）：
     * **自说判定 = 事实比对**。鲸宝发出的每一句都来自回复层（sendChat 的 actualSent），
     * 发出时就记进 [recentSelf5]；"这句是不是我说的"只有一种答案：
     * 和最近 5 句**归一化后完全相同**。
     *
     * 删掉的旧判据（全是猜，已经造成事故）：
     *  · 包含（n.contains(sn)）→ 你「你记住我的生日是12月3日了吗」因为历史里有
     *    「…生日是12月3日…」被判成"自己发过" → 完全不回（13:57:55 实弹）；
     *  · 滑动窗口 / 编辑距离 / LCS 45% → 同理，任何"话题相同"的句子都会被吞。
     * 文字现在只来自节点树（不是 OCR），读回就是原文，根本不需要容错比对。
     */
    private fun isSelfSent(text: String): Boolean {
        val n = norm(text)
        if (n.isEmpty()) return false
        val pool = synchronized(recentSelf5) { recentSelf5.toList() }
        if (pool.any { it == n }) return true
        // 碎片：自己发的长句被树拆成几段读回 → 这段是某句的**连续子串**（确定性判断，不是相似度）。
        //  ≥4 字才算，避免"哈哈/好吧"这种谁都会说的短词被吞。
        if (n.length >= 4 && pool.any { it.length > n.length && it.contains(n) }) return true
        // 启动播报：发出时也进了池子；这里兜住"池子还没建立"的冷启动那一瞬
        if (lastStartupAnnounce.isNotBlank() && n == norm(lastStartupAnnounce)) return true
        return false
    }


    private var lastSelfBlockLogTs = 0L

    /** 最长公共子序列覆盖度：lcs / 较长串长度，0~1 */
    private fun lcsRatio(a: String, b: String): Float {
        var m = a.length; var n = b.length
        if (m == 0 || n == 0) return 0f
        // v8.19g296ccm：**长度护栏 + 滚动数组**——原实现完整 DP 矩阵 Array(m+1){IntArray(n+1)}，
        //  两个 1600 字文本 = 10MB 单次分配 → OutOfMemoryError（10-31 20:54 崩溃实弹：
        //  lcsRatio ← isSelfSent ← tick，进程被杀引擎自关）。相似度判定不需要全长度：
        //  先截断到 300 字（矩阵 ≤362KB），再换滚动数组（两行 IntArray ~2.4KB）——内存降 4000 倍。
        val aa = if (m > 300) a.substring(0, 300) else a
        val bb = if (n > 300) b.substring(0, 300) else b
        m = aa.length; n = bb.length
        var prev = IntArray(n + 1)
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            val ai = aa[i - 1]
            for (j in 1..n) {
                cur[j] = if (ai == bb[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], cur[j - 1])
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[n].toFloat() / maxOf(m, n)
    }

    /** v8.19g281：把多帧读法聚成「读法×帧数」，供传话层一眼看出哪句被读到几次。
     *  输出形如 `["你怎么知道？×3", "你没心过×1"]`，按帧数降序，最多 4 组（控 token）。
     *  聚类用 lcsRatio ≥0.5（与择众同源），组代表取该组第一条（组内互为本句的抖动变体）。 */
    private fun buildReadsWithVotes(reads: List<String>): List<String> {
        if (reads.isEmpty()) return emptyList()
        // v8.19g286：**已回复过的旧读法先剔除**（实弹 02:40:03：旧气泡「你怎么这么聪明？」
        // 挂屏 15 秒没消失 → 被连拍读到 3 帧 → AI 按"帧数多优先"选了它 ✗
        // 本地明明知道它是旧的（isReplied），不告诉 AI 就是坑它）
        val fresh = reads.filter { !isReplied(it) }
        val src = if (fresh.isNotEmpty()) fresh else reads
        val groups = ArrayList<MutableList<String>>()
        for (t in src) {
            if (t.isBlank()) continue
            val g = groups.firstOrNull { grp -> lcsRatio(grp.first(), t) >= 0.5f }
            if (g != null) g.add(t) else groups.add(mutableListOf(t))
        }
        // v8.19g281：**单字组不进候选** —— 那是气泡末字被单独框出来的碎片（"国"/"图"），
        // 给它带上 ×2 反而会让传话层误以为有 2 帧支持 ⇒ 更信垃圾 ✗
        // （和择众里 g277 的"多数票 ≥2 字"门槛同一条道理）
        val usable = groups.filter { it.first().trim().length >= 2 }
        val finalGroups = if (usable.isEmpty()) groups.take(1) else usable
        return finalGroups.sortedByDescending { it.size }.take(4)
            .map { grp -> if (grp.size > 1) "${grp.first()}×${grp.size}" else grp.first() }
    }

    /** v8.19g280：与**最近 60 秒自己说过的话**做读回变体匹配（自适应阈值，见 coverLooksLikeSelf）。
     *  用它替代"全历史 Config.selfSent 比对"做变体判断——读回必然发生在发出后几十秒内，
     *  而全历史比对会让"几小时前说过的话被对方重复"直接不回 ✗ */
    private fun looksLikeRecentSelf(n: String): Boolean {
        if (n.length < 2) return false
        val now = System.currentTimeMillis()
        val pool = synchronized(replied) { recentSelfReplies.toList() }
        return pool.any { (ts, sn) ->
            now - ts <= 60_000 && sn.length >= 2 && coverLooksLikeSelf(n, sn)
        }
    }

    /** v8.19g286：**滑动窗口读回判定** —— 短串（2~4 字）是否是自己某句长话的片段变体。
     *  实弹 02:40:00：自己「哪有，你自己刚说过，**我记着呢**」被读成「**我记看呢**」（差 1 字），旧判据全漏：
     * · coverLooksLikeSelf = 3/4 = 0.75 < 0.9 ✗（阈值防误杀"你小号啊"，不能降）
     * · 编辑距离分支要求首字相同，但长句首字是「哪」≠「我」✗
     *  ⇒ 滑动窗口：在长句上取等长窗口逐个比，任一窗口「首字同 + 编辑距离 ≤1」即命中 ✓
     *  误杀检查（8 例单测全过）：对方真消息要满足"长句里存在一个等长窗口与自己几乎逐字相同"，
     *  概率极低——"你小号啊"/"我面前有个门"/"你在哪个图"/"这是哪个图"全部放行 ✓ */
    private fun slideWindowMatch(n: String, sn: String): Boolean {
        if (n.length < 2 || n.length > 4) return false
        if (sn.length < n.length) return false
        for (i in 0..sn.length - n.length) {
            val win = sn.substring(i, i + n.length)
            if (win.isNotEmpty() && win[0] == n[0] && editDistance(win, n) <= 1) return true
        }
        return false
    }

    /** v8.19g280：文本是否与**最近 60 秒自己说过的话**有 ≥need 的字符覆盖（LCS / 短串）。
     *  用途：2 字碎片判定——只在自己近期确实说过相似内容时才判为"自己的残片"，
     *  避免把对方的真 2 字消息（"晚安/等我/快来"）永久吞掉。 */
    private fun coverAnyRecentSelf(text: String, need: Float): Boolean {
        val n = norm(text)
        if (n.length < 2) return false
        val now = System.currentTimeMillis()
        val pool = synchronized(replied) { recentSelfReplies.toList() }
        return pool.any { (ts, sn) ->
            now - ts <= 60_000 && sn.length >= 2 && lcsCoverShort(n, sn) >= need
        }
    }

    /** v8.19g276：判 a 是否像 b 的读回变体（**含 OCR 短残片**）。
     *  阈值实测选定（2026-10-22，拿日志里 15 条真实样本回放）：
     *   短串 ≤4 字 → 0.90；长串 → 0.85  ⇒ 7 个历史漏判拦住 6 个、**零误杀**
     *  为什么不更松：0.70 时会把"你在哪个图"(0.80)、"你小号啊"(0.75) 这类**对方真消息**判成
     *  自己的话 —— 装死漏回比偶尔回错更糟，所以宁紧不松（这是用户 0906 定下的原则）。 */
    private fun coverLooksLikeSelf(a: String, b: String): Boolean {
        if (a.length < 2 || b.length < 2) return false
        if (a == b) return true
        val k = minOf(a.length, b.length)
        val need = if (k <= 4) 0.90f else 0.85f
        return lcsCoverShort(a, b) >= need
    }

    /** v8.19g276：LCS 覆盖度，**分母用短串长度**——治 OCR 读回的短残片。
     *  lcsRatio 用 maxOf 做分母，短残片（"你面前" vs 18 字原句）只有 0.17，永远判不出
     *  "这是我自己说的话" ⇒ 用户看到的高频自我乱回复。 */
    private fun lcsCoverShort(a: String, b: String): Float {
        val m = a.length; val n = b.length
        if (m == 0 || n == 0) return 0f
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 1..m) {
            val ai = a[i - 1]
            for (j in 1..n) {
                dp[i][j] = if (ai == b[j - 1]) dp[i - 1][j - 1] + 1
                else maxOf(dp[i - 1][j], dp[i][j - 1])
            }
        }
        return dp[m][n].toFloat() / minOf(m, n)
    }

    /** v8.18g55：最长公共子串（连续），用于读回残影判定——残影是自己回复的连续截取片段 */
    private fun longestCommonSubstring(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        val dp = IntArray(b.length + 1)
        for (i in 1..a.length) {
            var prev = 0
            for (j in 1..b.length) {
                val cur = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev + 1 else 0
                if (dp[j] > best) best = dp[j]
                prev = cur
            }
        }
        return best
    }

    /** v8.19g186：**首读锚定 + 池内按置信度决胜**（用户 2026-09-22 定案）。
     *
     *   **回滚 g184/g185 的"分组投票"** —— 那个改法把判据搞反了：
     *  首读 = 帧间差分检出「刚新出现」的文本，是真消息的唯一可靠来源；
     *  而**残影 / AI 自己说过的话一直挂在屏幕上、不会"新出现"** ⇒ 永远当不上首读。
     *  改成"哪组条数多选哪组"之后，**残影因被反复读到而票多**，直接压过真消息
     *  （实测 14:47~14:53：AI 连续 4 次对着自己刚说的话"回复"，画面里其实没有新消息）。
     *  ⇒ **首读锚定天然免疫残影，必须保留**。
     *
     *  保留的唯一改进：**池内选 conf 最高的那条**（不再"回组首"或"取平均相似度最高者"）——
     *  修实测 #6「尔现在状态怎 / 你现在状态怎么样」、#11「大.号 / 大号」这类
     *  "与首读相似的池子里挑中了误读变体"的问题。首读带 1.0 的 conf ⇒ 池内它仍最高优先
     *  （保留 g62「首读最可信」的精神；只有它不在池里时才会被替换）。 */
    /** v8.19g208：**取出所有"不同的消息组"**（用户 2026-09-26 选方案 A）——
     *  场景：**两个人同时跟你说两件不同的事**。`pickBestRead` 只返回票数/置信度最高的那一组，
     *  **其余组直接丢弃** ⇒ 同时说话必丢一句（用户原话点出的缺陷）。
     *
     *  这里用与"首读锚定"同源的相似度（`lcsRatio ≥ 0.5`）把读法**聚类**，
     *  每组只出一条（组内取 conf 最高者），组间按「票数 → conf」降序：
     *  **返回的第一条 == `pickBestRead` 会选的那条**（主链路语义完全不变），
     *  其余组由调用方补进待回队列，后续轮次逐条独立回复。
     */
    private fun pickReadGroups(reads: List<Pair<String, Float>>): List<String> {
        if (reads.isEmpty()) return emptyList()
        if (reads.size == 1) return listOf(reads.first().first)
        val groups = ArrayList<MutableList<Pair<String, Float>>>()
        for (r in reads) {
            val g = groups.firstOrNull { grp ->
                grp.any { lcsRatio(it.first, r.first) >= 0.5f }
            }
            if (g != null) g.add(r) else groups.add(mutableListOf(r))
        }
        val reps = groups
            .sortedWith(
                compareByDescending<MutableList<Pair<String, Float>>> { it.size }
                    .thenByDescending { grp -> grp.maxOf { it.second } }
            )
            .map { grp -> grp.maxByOrNull { it.second }?.first ?: grp.first().first }
            .filter { it.isNotBlank() }
        //  关键：**第一条必须等于 pickBestRead() 的结果**。
        // 否则首读锚定/孤立改票这些既有语义会被"按票数排序"顶掉 —— 那就是改变现有回复行为
        // （用户要求"不降低现在的回复质量"）。把主选提到第一位，其余保持聚类顺序。
        val main = pickBestRead(reads)
        if (main.isBlank()) return reps
        return listOf(main) + reps.filter { it != main }
    }

    private fun pickBestRead(reads: List<Pair<String, Float>>): String {
        if (reads.isEmpty()) return ""
        if (reads.size == 1) return reads.first().first
        val first = reads.first().first
        // v8.19g282：**首读是单字碎片时，改选候选里最长的合格读法当首读**
        // （用户 2026-10-22 场景：四联拍「国/你好呀/国/你怎公在这」→ 首读"国"，
        //   其他三条互不相似各 1 票 ⇒ 凑不够 2 票 ⇒ 保留"国" ⇒ 传话层判垃圾 ⇒ 整条丢 ✗）
        // 依据："1 个字永远不可能是完整消息"（与 g277 多数票门槛 / g281 单字组过滤同一条铁律）。
        // 只在首读确实 ≤1 字时触发，且候选里必须有 ≥3 字的读法；否则行为完全不变。
        if (norm(first).length <= 1) {
            val better = reads.drop(1)
                .filter { norm(it.first).length >= 3 }
                .maxByOrNull { norm(it.first).length }
            if (better != null) {
                Logx.i(" 首读是单字碎片「$first」⇒ 改用最长合格读法「${better.first}」")
                return pickBestRead(listOf(better) + reads.filter { it !== better })
            }
        }
        // —— 首读锚定：只保留与首读相似的读法（残影/其它气泡与首读不像 ⇒ 进不了池）
        val pool = reads.filter { it.first == first || lcsRatio(it.first, first) >= 0.5f }
            .ifEmpty { listOf(reads.first()) }
        // v8.19g194：**首读孤立时改听「多数票」**（用户 2026-09-22 批；首读锚定的固有缺陷）——
        // 实测 17:20:28：(先摆看吧 0.85)/(力 0.64)/(去哪里 0.99)/(去哪里 0.88)/(去哪 0.99)
        //   → 首读「先摆看吧」其实是 **AI 自己刚说过的话的残影**（"要不换个地方待着…先摆着吧"），
        //     而三帧读出的「去哪里」才是对方说的 ⇒ 却因"与首读不像被排除在池外"而落选。
        // 判据：**池里只剩首读自己（孤立）＋ 池外存在被读到 ≥2 次的读法** ⇒ 改用后者。
        //   "被读了两遍"是比"只读一遍"更强的证据；垃圾很难被反复读成同一个样子。
        if (pool.size == 1 && reads.size >= 3) {
            val others = reads.filter { it.first != first }
            // v8.19g279：**先按相似度聚类、再数票**（用户 2026-10-22 实锤"想过什么？"逻辑错乱）——
            // 实测 20:29:07：(你没心过 0.85) / (你怎么知道？ 0.883) / (你怎公知道？ 0.884) / (你怎久知道？ 0.906)
            //   三个**正确**读法字面各不相同（OCR 每帧抖一个字）→ 旧版 groupingBy 精确分组各得 1 票 →
            //   "票数 ≥2"永远不满足 ⇒ 首读「你没心过」（恰恰是唯一读错的）胜出 ✗
            //   → 传话层把"你没心过"补全成"你没想过" → LLM 只能答「想过什么？」→ 用户看到的"逻辑对不上" ✗✗
            //   ⇒ 聚成一类后 3 票 + conf 更高 ⇒ 正确改判「你怎久知道？」→ 传话层补成"你怎么知道" ✓
            val groups = ArrayList<MutableList<Pair<String, Float>>>()
            for (r in others) {
                // v8.19g280：**只跟组代表比**（组内 conf 最高那条）——
                // 原先跟组内任意成员比会造成链式串味（A≈B、B≈C 就把 A/C 并进同一组，票数虚高）
                val g = groups.firstOrNull { grp ->
                    val gref = grp.maxByOrNull { it.second }?.first ?: grp.first().first
                    lcsRatio(gref, r.first) >= 0.5f
                }
                if (g != null) g.add(r) else groups.add(mutableListOf(r))
            }
            // 平票时**比置信度**（原来 maxByOrNull{size} 平票取先出现的 → 结果依赖读取顺序）
            val big = groups.maxWithOrNull(
                compareByDescending<MutableList<Pair<String, Float>>> { it.size }
                    .thenByDescending { grp -> grp.maxOf { it.second } }
            )
            val votes = big?.size ?: 0
            val rep = big?.maxByOrNull { it.second }?.first ?: ""
            if (votes >= 2 && rep.isNotBlank()) {
                // v8.19g277 的两道门槛保留：单字碎片不算证据、置信度不能明显低于首读
                //  注意：首读的 conf 是**硬编码 0.85f**（见 reads 构造处），所以下面这条
                //   `topConf >= firstConf - 0.15` 实际等价于**绝对门槛 topConf >= 0.70**。
                //   写相对形式是为了将来首读改用真实 OCR 分数时能自动适应。
                val topConf = big!!.maxOf { it.second }
                val firstConf = reads.first().second
                if (rep.trim().length >= 2 && topConf >= firstConf - 0.15f) {
                    Logx.i(" 首读孤立、池外同类 $votes 票（「$rep」conf=$topConf）⇒ 改用之（首读「$first」conf=$firstConf 疑残影/误读）")
                    return rep
                } else {
                    Logx.i(" 首读孤立但多数票不可信（「$rep」${rep.trim().length}字 conf=$topConf / 首读 $firstConf）→ 保留首读")
                }
            }
        }
        // —— 池内选 conf 最高者；并列再比"与池内其它成员更相似"
        val best = pool.maxWithOrNull(
            compareBy<Pair<String, Float>> { it.second }
                .thenBy { p ->
                    pool.filter { it.first != p.first }
                        .sumOf { lcsRatio(p.first, it.first).toDouble() }
                }
        )
        return best?.first ?: first
    }

    /** v8.18g57：读法残影判定——与 60s 内自己回复重叠（≥6 字连续片段，或 ≤4 字被包含）
     *  = 自己话的屏幕残影。连拍读法必须先过此关再择众，否则残影频次 ≥2 反而优先选中
     *  （0402 实弹："好好好，我这""像迷惑""打成这样了，算！"混进读法集，模型以为对方学它说话 → 失控）
     *
     *  v8.19g185：**长串阈值 6 → 3**（回放 109 条连拍数据后定的）——
     *  分组择众把"自己的话"和"你的话"拉平投票后，残影票多就压过真人，实测变差的 5 条全是这类：
     *    「我叫鲸宝」×2（AI 说的）、「啥意思」×2、「DeepSeek大+.」×2、「你现在改名叫1号」×2
     *    （AI 那句是「那我今天就叫1号」，与它只重叠「叫1号」3 个字 ⇒ 旧阈值 6 完全漏过）。
     *  代价：你如果复述 AI 的话超过 3 个字，可能被当残影而不回（漏回，不是回错）——可接受。 */
    private fun isMyReplyEcho(read: String, nowMs: Long): Boolean {
        val nr = norm(read)
        if (nr.isEmpty()) return false
        synchronized(replied) {
            for ((ts, r) in recentSelfReplies) {
                if (nowMs - ts > 60_000) continue
                if (nr.length <= 4 && r.contains(nr)) return true
                if (nr.length >= 5 && longestCommonSubstring(nr, r) >= 3) return true
            }
        }
        return false
    }

    /** 编辑距离（Levenshtein），用于短文本自己话变体判定（只对 ≤3 字串调用，开销可忽略） */
    private fun editDistance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1]
                else 1 + minOf(dp[i - 1][j], dp[i][j - 1], dp[i - 1][j - 1])
            }
        }
        return dp[a.length][b.length]
    }

    /** v8.17t：刚发出去的话（及其 OCR 变体）在 15 秒内被读回 → 判为"自己的话回读"，不回 */
    private fun isEchoOfSelfReply(text: String): Boolean {
        val now = System.currentTimeMillis()
        val a = norm(text)
        if (a.length < 2) return false
        // v8.19g276：**从"只比最后一句"扩到"比最近 60s 自己说过的所有话"**
        // 旧版只比 lastReplyText 单句 + 15s 窗 ⇒ 上一句的读回残片必然漏（用户 2026-10-22 报"高频自我乱回复"：
        // 19:55:29 已发"那你面前那个是啥样的…"，19:55:41 读回"你面前" → 旧判据返回 false → 又回了一遍）
        val pool = synchronized(replied) { recentSelfReplies.toList() }
        for ((ts, sn) in pool) {
            if (now - ts > 60_000 || sn.length < 2) continue
            if (coverLooksLikeSelf(a, sn)) return true
            if (lcsRatio(sn, a) >= 0.6f) return true
        }
        // 最后一句兜底：进程重启后 recentSelfReplies 为空，但 lastReplyText 有值
        if (now - lastReplyTextTs <= 15000) {
            val b = norm(lastReplyText)
            if (b.length >= 2 && (coverLooksLikeSelf(a, b) || lcsRatio(a, b) >= 0.6f)) return true
        }
        return false
    }

    /** v8.17u：可疑短文本——只挡"含数字/字母/标点的短串"（明显不是正常中文对话，如".co"、数字串）。
     *  纯中文短句一律放行（"什么/咋了/说话啊/者你"都回）——宁可偶尔回错，绝不装死漏回。
     *  （上一版白名单太窄，把"什么/说话啊"全误杀，导致鲸宝彻底不回，用户反馈"史上最糟"） */
    private fun isSuspiciousShort(text: String): Boolean {
        val t = text.trim()
        if (t.length !in 2..3) return false
        // v8.19g296bt：**只限中文**（用户 01:54 指定）——原逻辑"含任意非中文字符就可疑"
        // 会把英文短回复（no/ok/hi）全扣死。改为：必须含至少一个中文字符才算可疑
        //（如"6啊""嗯？"混了数字/标点的中文短串），纯英文/纯数字直接放行。
        return t.any { it.code in 0x4E00..0x9FFF }
    }

    /** v8.17x(G+H)：回复违规检测——编造动作词 / 地图漂移。返回违规词；无违规返回 null。 */
    private val FAB_WORDS = listOf(
        "跑图", "收蜡烛", "献祭", "打卡", "带飞", "光翼", "攒蜡烛",
        "皮皮虾", "冥龙", "螃蟹", "黑水", "滑冰", "掉翼", "捡烛火", "蹭光翼", "小金人"
    )
    private val MAP_WORDS = listOf(
        "云野", "雨林", "圣岛", "暮土", "霞谷", "晨岛", "禁阁", "遇境", "伊甸", "墓园", "沉船", "四龙"
    )
    private fun answerViolates(answer: String, incoming: String): String? {
        // 编造：回复提了动作词，但对方这句话根本没提
        FAB_WORDS.firstOrNull { answer.contains(it) && !incoming.contains(it) }?.let { return it }
        // 地图漂移：对方没问位置，回复却提了别的图（且不是当前地图）
        val askingMap = Regex("哪|图|地图|位置|什么地方").containsMatchIn(incoming)
        val cur = lastMapName
        if (!askingMap && !cur.isNullOrBlank()) {
            MAP_WORDS.firstOrNull {
                answer.contains(it) && !incoming.contains(it) && it != cur
            }?.let { return it }
        }
        return null
    }

    /** v8.17x(E)：对方是否在重复同一句（≥3 次/60 秒内）= 卡了/异常。
     *  返回 true 表示"当前这条是第 3+ 次重复" */
    private fun isSpamLoop(text: String): Boolean {
        val n = norm(text)
        if (n.length < 2) return false
        val now = System.currentTimeMillis()
        while (recentIncoming.isNotEmpty() && now - recentIncoming.first().second > 60_000) {
            recentIncoming.removeFirst()
        }
        val cnt = recentIncoming.count { it.first == n }
        recentIncoming.addLast(n to now)
        while (recentIncoming.size > 30) recentIncoming.removeFirst()
        return cnt >= 2
    }

    /** v8.17y(OCR纠错)：形近字错误词 → 正确词（从真实日志收集）。
     *  只做词级映射，避免字级误伤正常用字（如"采花""休息"） */
    private val OCR_FIX_PAIRS = listOf(
        "采了" to "来了",   // "爬上来了" 的 "了" 被读成 "采"
        "千嘛" to "干嘛",
        "设在" to "没在",
        "奸累" to "好累",
        "奸烦" to "好烦",
        "那郡" to "那咱",
        "者你" to "说你",
        "著你" to "说你",
        "信不" to "是不"
    )
    /** 生成"疑似原意"候选列表（原话里命中错误词就替换成正确词） */
    private fun ocrFixCandidates(text: String): List<String> {
        val out = mutableListOf<String>()
        for ((wrong, right) in OCR_FIX_PAIRS) {
            if (text.contains(wrong)) out.add(text.replace(wrong, right))
        }
        return out.distinct().take(2)
    }

    /** v8.17y：对方否定/纠正词——说明鲸宝上句理解错了，必须跳出原逻辑 */
    private fun isNegation(text: String): Boolean =
        Regex("不是哦|不是啦|不对|不是|错了|搞错|你说错|哪有|才不是|不是这个|别瞎说|认错|听错|看错")
            .containsMatchIn(text)

    /** v8.19g207：**按气泡底色判断"这句是不是我自己发的"**（用户 2026-09-26 定夺）。
     *
     *  背景：现有判据全靠"文本比对"（selfSent 逐字比 / 3 字窗口 / 20s 回显窗），
     *  **OCR 读回一变就漏** ⇒ "自己回自己"的问题一直存在。而光遇里
     *  **自己的气泡是米白色、别人的是深黑底** —— 这是引擎给的硬信号，与文本无关。
     *
     *  用户提的两个风险，都在这处理掉：
     *  · **「YOLO 识别范围会错」** ⇒ 本函数**不依赖 chat_text 框**，直接从文字自身的
     *     归一化坐标向上下采样 —— 框偏了也不影响。
     *  · **「白天/亮场景会不会影响」** ⇒ **不能只看"亮"**，必须**同时满足"有边界"**：
     *     晨岛那种白天空会和气泡连成一片，第 ② 步直接否掉。
     *
     *  三重判据，**任何一步不满足就弃权**（交回文本比对兜底 ⇒ 最差不劣于现状）：
     *    ① 内圈一致性：文字上下各 14px、横向三点共 6 个采样点颜色高度一致（同一实心色块）
     *    ② 有边界：再外 12px 处的颜色与内圈有明确差异（是"贴片"不是整片天空/地面）
     *    ③ 内圈够亮：亮度 > 165 ⇒ 米白 ⇒ 自己的气泡
     *
     *  @return 位于"自己的气泡"内的文本集合（trim 后）
     */
    private fun markSelfBubbleLines(
        bmp: Bitmap,
        lines: List<com.skyai.assistant.vision.VisionLocal.OcrLine>
    ): Set<String> {
        val out = HashSet<String>()
        val W = bmp.width
        val H = bmp.height
        fun px(nx: Int) = (nx / 1000f * W).toInt().coerceIn(0, W - 1)
        fun py(ny: Int) = (ny / 1000f * H).toInt().coerceIn(0, H - 1)
        fun lumOf(c: Int): Float =
            0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        fun near(a: Int, b: Int, tol: Int): Boolean =
            kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= tol &&
                kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= tol &&
                kotlin.math.abs((a and 0xFF) - (b and 0xFF)) <= tol

        for (ln in lines) {
            val txt = ln.text.trim()
            if (txt.length < 2) continue
            val cx = px(ln.x)
            val cy = py(ln.y)
            // ① 内圈：文字上下各 14px × 横向三点
            val inner = ArrayList<Int>(6)
            for (dy in intArrayOf(-14, 14)) {
                for (dx in intArrayOf(-24, 0, 24)) {
                    inner.add(bmp.getPixel((cx + dx).coerceIn(0, W - 1), (cy + dy).coerceIn(0, H - 1)))
                }
            }
            val seed = inner[0]
            if (!inner.all { near(it, seed, 14) }) continue          // ① 非同一色块 ⇒ 弃权
            // ② 外圈：更外 26px 处应与内圈不同（有边界才是气泡）
            val outer = ArrayList<Int>(4)
            for (dy in intArrayOf(-26, 26)) {
                for (dx in intArrayOf(-36, 36)) {
                    outer.add(bmp.getPixel((cx + dx).coerceIn(0, W - 1), (cy + dy).coerceIn(0, H - 1)))
                }
            }
            if (outer.all { near(it, seed, 18) }) continue           // ② 内外一样 ⇒ 弃权
            // ③ 够亮 ⇒ 自己的米白气泡
            if (lumOf(seed) > 165f) out.add(txt)
        }
        return out
    }

    private fun markSelfSent(text: String) {
        val n = norm(text)
        if (n.isEmpty()) return
        // v8.19g296cg159：**只记最近 5 句**（用户指定）——自说判定的唯一依据
        synchronized(recentSelf5) {
            recentSelf5.remove(n)
            recentSelf5.addLast(n)
            while (recentSelf5.size > 5) recentSelf5.removeFirst()
        }
        // v8.19g296cg164（用户 12-01 14:25「聊天记忆里只有对方的话没有我们的」）：
        //  **鲸宝自己说的话也要进人像记忆**——这句话是发送层交给我的实际发出文本，
        //  100% 确定，不需要查树、不需要推断。记到"当前正在对话的那个人"名下（isSelf=true）。
        //  启动播报不算对话，排除。
        try {
            val pid = currentPersonId
            val announce = norm(lastStartupAnnounce)
            if (!pid.isNullOrBlank() && (announce.isEmpty() || n != announce) &&
                com.skyai.assistant.core.PersonaMemory.get(pid) != null
            ) {
                com.skyai.assistant.core.PersonaMemory.recordChat(pid, true, text)
            }
        } catch (_: Throwable) {}
        val list = Config.selfSent.toMutableList()
        if (list.any { norm(it) == n }) return
        list.add(text)
        Config.selfSent = list
        // v8.17s：顺带登记为"已见过"，读回自己发的消息时不会被当成新消息
        markOwnMessageSeen(text)
    }

    /** v8.19g296ccj：**测试发送的登记入口**（OverlayService 调用）——markSent（片段识别源）+
     *  markSelfSent（持久化"自己发过"）+ markReplied。测试文本和真消息同文相撞时，
     *  没登记会导致朋友的同文消息被吞（12:16 主手机实弹：朋友「你好呀~」没被回）。 */
    fun markTestSent(text: String) {
        markSent(text)
        markSelfSent(text)
        markReplied(text)
    }

    /** 连续尝试取帧，给 VirtualDisplay 一点产帧时间 */
    private fun grabFrame(): Bitmap? {
        val svc = CaptureService.instance ?: return null
        repeat(6) {
            val b = svc.grab()
            if (b != null) return b
            try { Thread.sleep(120) } catch (_: InterruptedException) {}
        }
        return null
    }

    // ---------------------------------------------------------------- 去重

    private fun key(text: String) = text.replace(Regex("\\s+"), "").take(40)

    /** 已处理判定：精确 key 或字符级相似（同一气泡多帧转录略变不重复回复） */
    // v8.18f 近期回复（带时间戳）：同气泡误读重读判定
    private val recentReplied = java.util.ArrayDeque<Pair<Long, String>>()
    /** v8.18g62：鲸宝自己最近发送过的回复（60s 滑窗）——残影判定专用数据源。
     *  此前误用 recentReplied（里面混合了对方消息），导致"刚回复过的对方真消息"被判成残影过滤，
     *  clean 为空 → 回退首读（残影）→ 垃圾进对话 → 模型连回"输入法抽风/学人精"并反复锚定该话题 */
    private val recentSelfReplies = java.util.ArrayDeque<Pair<Long, String>>()

    /** v8.19g189：**消息多帧缓存**（提高读准率的根基）——
     *  背景：连拍只在"气泡框被检出 + 当场处理"时才工作；实测 15:01~15:09 的 13 条消息里
     *  只有 5 条走到连拍，其余全走"队列兜底 / 单帧读取"⇒ 读出来就是「你士嘛拍回号呀」这类误读。
     *  做法：**在"新消息"判定成功后立刻连抓 N 帧**（抓帧约 40ms/张，只抓不识别 ⇒ 几乎不卡引擎），
     *  以 **JPEG 字节**暂存 —— 1264×2780 的 Bitmap 单帧约 14MB，存 5 帧必然 OOM，
     *  压成 JPEG 后约 100KB/帧，内存可忽略。
     *  之后处理这条消息时解码 → 并行识别 → 多帧投票。
     *  帧数按设备能力自适应：识别越快抓得越多（见 captureFrameCount()）。 */
    private class FrameBag(val text: String, val ts: Long) {
        val jpegs = ArrayList<ByteArray>()
    }

    private val frameBag = java.util.concurrent.atomic.AtomicReference<FrameBag?>(null)

    /** 帧数自适应：**按"抓帧 + 识别 ≤ 2 秒"反推**（用户 2026-09-22 定的硬上限：
     *  「一张图到确定文字整体超过 2 秒我就受不了」）——
     *  识别耗时 ≈ T × ceil(n/并行度)，抓帧 ≈ n × 150ms；
     *  取满足该式 ≤ 2000ms 的**最大 n**（下限 3，保证至少有多数票可用）。
     *  实测：T=800ms（本机）⇒ 只能给 3 帧（0.8×1 + 0.45 = 1.25s）；
     *        T=400ms（更快的机器）⇒ 可给 5 帧（0.4×2 + 0.75 = 1.55s）。*/
    private fun captureFrameCount(): Int {
        val t = if (lastRecognizeMs <= 0) 800L else lastRecognizeMs
        val p = 3L
        for (n in 5 downTo 3) {
            val rounds = (n + p - 1) / p
            if (t * rounds + n * 150L <= 2000L) return n
        }
        return 3
    }

    /** 单帧识别耗时（毫秒，滑动平均）—— 供帧数自适应 */
    @Volatile private var lastRecognizeMs = 0L

    /** 连抓 [n] 帧（**只抓帧、不识别**）。间隔 150ms，理由是两头都被卡过：
     * · 40ms 太短 —— 画面几乎没变化，三张图读出来一样，投票等于白投（用户指出）；
     * · 250ms 太长 —— 5 帧就要 1000ms，加上抓帧本身约 1.2 秒，**引擎在"看到消息那一刻"
     *    会被卡 1.2 秒**，期间对方再发一条就可能漏检（用户算的这笔账）。
     *  150ms 的依据：气泡淡入约 250ms 完成 ⇒ 150ms 时画面已有可辨认的变化，够用且总时长可控
     *  （5 帧 = 600ms + 抓帧 200ms = 800ms）。*/
    /** v8.19g256：连拍读法接受带（归一化 0~1000 坐标）——
     *  气泡在 800ms 内会上下/左右移动，且同一气泡内换行的两行也会被读到，
     *  所以带要放宽；但屏幕别处的其它消息/名字行/UI 文字必须挡在投票外。
     *  上下 60（≈167px ≈ 3 行）、左右 95（≈120px）—— 用户要求"范围再大一点"。
     *  逐帧独立判定 → 气泡整体漂移不影响（行间相对关系不变）。 */
    // v8.19g264：上下由 80 收到 33（≈1.5 行）—— 实测（299 次连拍样本）池子里混进大量"另一条消息"，
    // 根因是容差 ±3 行 > 消息间距（1.5~2 行）。收严后只认"本气泡 + 紧邻换行"。
    // 左右保持 130（≈164px）容忍横向漂移；配合"每帧只取最近一行"，多余行自然被排除。
    private val BAND_DY = 33
    private val BAND_DX = 130

    private fun inBubbleBand(
        row: com.skyai.assistant.vision.RapidFull.OcrRow,
        x0: Int, y0: Int, yOnly: Boolean
    ): Boolean {
        if (y0 < 0) return true                        // 无锚点：不过滤（退回旧行为）
        if (kotlin.math.abs(row.y - y0) > BAND_DY) return false
        if (yOnly) return true
        return kotlin.math.abs(row.x - x0) <= BAND_DX
    }

    private fun captureFrames(text: String, n: Int, gapMs: Long = 150L): FrameBag {
        val bag = FrameBag(text, System.currentTimeMillis())
        repeat(n) { i ->
            if (i > 0) try { Thread.sleep(gapMs) } catch (_: InterruptedException) {}
            try {
                CaptureService.instance?.grab()?.let { bmp ->
                    val bos = java.io.ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos)
                    bmp.recycle()
                    bag.jpegs.add(bos.toByteArray())
                }
            } catch (_: Throwable) {}
        }
        return bag
    }

    /** v8.19g188：**相同内容短时间内不重复发送**（用户拍板修重复发送）——
     *  今天 3 次实锤：「子吧」14:50:46 / 14:51:00；「就是随便玩玩的号啦，没那么讲究」
     *  15:05:38 / 15:07:17（隔 99 秒原样重发）。根因：同一条消息被重复触发回复
     *  （残影 / 重复检出 / 队列兜底各触发一次），而**发送前没有"这句我刚说过"的检查**。
     *  窗口 120 秒 —— 正常聊天里同一句话重发的合理间隔远大于此，不误伤。 */
    private val recentSentTexts = java.util.ArrayDeque<Pair<Long, String>>()
    // v8.19g296au：最近 3 句已发文本的 norm（片段识别用，用户指定边界=最近几句）
    private val recentSentNorms = java.util.ArrayDeque<String>()

    private fun alreadySentRecently(text: String): Boolean = synchronized(recentSentTexts) {
        val n = norm(text)
        if (n.isEmpty()) return false
        val cut = System.currentTimeMillis() - 120_000
        while (recentSentTexts.isNotEmpty() && recentSentTexts.first().first < cut) {
            recentSentTexts.removeFirst()
        }
        recentSentTexts.any { it.second == n }
    }

    private fun markSent(text: String) = synchronized(recentSentTexts) {
        val n = norm(text)
        recentSentTexts.addLast(System.currentTimeMillis() to n)
        synchronized(recentSentNorms) {
            recentSentNorms.addLast(n)
            while (recentSentNorms.size > 3) recentSentNorms.removeFirst()
        }
    }

    private fun recordSelfReply(answer: String) = synchronized(replied) {        recentSelfReplies.addLast(System.currentTimeMillis() to norm(answer))
        val cut = System.currentTimeMillis() - 60_000
        while (recentSelfReplies.isNotEmpty() && recentSelfReplies.first().first < cut) {
            recentSelfReplies.removeFirst()
        }
    }

    // v8.18g27：isReplied 收窄为 40s 时间窗（用户拍板 40s）——旧版对比最近 40 条无时限，
    // 聊天越久历史回复积累越多、新消息撞相似被"已回复过"吞掉的概率单调上升
    //（0909"你喜欢我们"实锤 + 用户推演"聊 1 小时越来越沉默"）。收窄后：
    // 自答回环（读回都在发送后几秒内）/ 同气泡变体 / 对方短时重复催 仍全覆盖；
    // 窗外放行——隔几分钟重发同一句 = 正常社交，照回。g26 长度比门槛原样保留
    private fun isReplied(text: String): Boolean {
        val n = norm(text)
        if (n.isEmpty()) return false
        // v8.19g296ccf：40s → 180s——树里的行永远在（残留树+免点击反复读），40 秒后
        //  markReplied 的记录过期 → 同一行被边界FIFO 反复捞出重复回（小米机 00:29-00:31
        //  实弹：「乐观的雪花」90 秒内被回 3 次）。180s 覆盖树残留期 × 兜底周期，
        //  对方合理重发同文的间隔（>3 分钟）不受影响。
        val cut = System.currentTimeMillis() - 180_000
        return synchronized(replied) {
            // v8.19g296cg161（用户 12-01 14:10「那些多余的字符相似 45% 没用的有删了吧」）：
            //  **精确匹配**。旧写法 0.72 相似度是给 OCR 抖动用的；文字现在只来自节点树
            //  （逐字精确），相似度只会误判——对方说一句"有点像"的话就被当成已回复 → 不回。
            recentReplied.any { (ts, k) -> ts >= cut && k == n }
        }
    }

    private fun markReplied(text: String) = synchronized(replied) {
        replied.add(key(text))
        while (replied.size > 40) replied.remove(replied.first())
        // v8.18f：带时间戳的近期回复表（**180s 滑窗，≤20 条**，g296ccf 配合 isReplied 拉长）——同气泡误读重读判定用
        recentReplied.addLast(System.currentTimeMillis() to norm(text))
        val cut = System.currentTimeMillis() - 180_000
        while (recentReplied.isNotEmpty() && recentReplied.first().first < cut) recentReplied.removeFirst()
        while (recentReplied.size > 20) recentReplied.removeFirst()
    }

    /**
     * v8.19g129：**把一条已处理的待回消息真正从队列里删掉**（核心修复）。
     *
     * 【原来错在哪】
     *  出队有两处，都用"文本"当 key，但两处文本都跟入队 key 对不上：
     *   ① `pendingQueue.remove(norm(target.text))` —— target 来自"两帧确认"缓存（上一帧的读法），
     *      而入队 key 用的是**本帧**读法。气泡只存在 2~4 秒，OCR 每帧读数会抖
     *      （"直的假的" ↔ "直的很的"），两个 key 对不上 → 删不掉。
     *   ② `pendingQueue.remove(norm(finalAnswer))` —— 拿**自己回复的内容**（"你好呀~"）
     *      去删**对方消息**的 key，纯粹是写错了对象，100% 删不掉。
     *
     * 【后果】队列永不清空 → `IntentEngine.notePendingFresh` 恒收到非空集合 →
     *  `IntentEngine.decide()` 第一行 `if (pendingFreshTexts.isNotEmpty()) return Intent.CHAT to null`
     *  → **永久锁死陪聊意图**，点火/牵手/跑图全被压死，只能干等 60 秒超时清理。
     *  2026-09-15 日志实证：`待回消息 1 条（陪聊保持）：[直的假的]` 连刷 13 轮不消，
     *  同时 `被带跑中（跟随好友），不抢方向` 一路刷 —— 机器人整段时间什么都做不了。
     *
     * 【新逻辑】不再依赖文本精确相等，三级保证"处理一条 = 队列少一条"：
     *  ① 精确 key 命中 → 直接删；
     *  ② OCR 抖动：按字符相似度在队列里找出"同一条气泡的另一帧读法"，删掉**它的真实 key**，
     *     并把入队原文登记为已回复（否则下一帧换个读法又会被 isReplied 放行而重新入队）；
     *  ③ 兜底：一问一答是绝对主流场景，正在处理的就该是队列里最老的那条 → 删最老。
     *  即使 ② 的相似度判歪了，③ 也保证队列会排空，不会再把意图锁死。
     */
    private fun dequeueReplied(processedText: String) {
        val n = norm(processedText)
        if (n.isEmpty()) return
        // ① 精确命中（入队 key 与处理文本完全一致）
        if (pendingQueue.remove(n) != null) return
        // ② OCR 抖动：同一气泡的另一帧读法
        val hit = pendingQueue.entries.firstOrNull { (k, v) ->
            val t = norm(v.second)
            if (t.isEmpty()) false
            else (k.length >= 2 && n.length >= 2 &&
                minOf(k.length, n.length) >= 0.5f * maxOf(k.length, n.length) &&
                lcsRatio(k, n) >= 0.6f) ||
                (k.length <= 5 && n.length <= 5 && editDistance(k, n) <= 1)
        }
        if (hit != null) {
            pendingQueue.remove(hit.key)
            markReplied(hit.value.second)   // 入队原文也标已回复，防下帧换读法重新入队
            Logx.i(" 待回出队（OCR抖动匹配）：队列<${hit.value.second}> ← 处理文本<$processedText>")
            return
        }
        // ③ 兜底：删最老 —— 保证排空，杜绝"队列永不清空→意图锁死"
        //   v8.19g296h：**实验模式不 markReplied**——04:24 实弹：回「还有2+3」时
        //   兜底把队列里最老的「那5+6呢」删了还标成"已回复"，实际它没被答过 →
        //   树挑选/OCR 确认从此全把它当已回复，永久哑掉。实验模式只出队、不毒标记，
        //   没答过的由节点树队列FIFO（parseAndPick）在下一次触发时补答。
        val oldest = pendingQueue.entries.minByOrNull { it.value.first }
        if (oldest != null) {
            pendingQueue.remove(oldest.key)
            if (!Config.copyExperiment) markReplied(oldest.value.second)
            Logx.i(" 待回出队（兜底删最老）：<${oldest.value.second}> ← 处理文本<$processedText>" +
                if (Config.copyExperiment) "（树源模式：不标已回复，等FIFO补答）" else "")
        }
    }

    /** v8.18f 同气泡变体判定：与 60 秒内已回复消息近似（≤4字且编辑距离≤1，或 lcsRatio≥0.6）。
     *  场景实锤：已回复"什么呀"→ 同气泡误读"任么呀"作为新消息再触发一条"错字"回复。
     *  只看 60 秒内 → 不影响对方隔一阵发来的相似短句（"在吗"/"在嘛"）。 */
    private fun isRecentRepliedVariant(text: String): Boolean {
        val n = norm(text)
        if (n.isEmpty() || n.length > 4) return false
        synchronized(replied) {
            // v8.19g296cg161：编辑距离/LCS 全删——只认完全相同（同一条被读回）
            for ((_, k) in recentReplied) if (k == n) return true
        }
        return false
    }

    /** 20s 内是否刚回复过几乎相同的话（防"自己回复被读回→再回复"的自问自答循环） */
    private fun isJustRepliedBySelf(text: String): Boolean {
        val now = System.currentTimeMillis()
        val n = norm(text)
        if (n.length < 2) return false
        // v8.19g276：与 isEchoOfSelfReply 同源 —— 从"只比最后一句 + max 分母"扩到
        // "60s 内自己说过的所有话 + 短残片覆盖"（原来读回残片一律漏，见 isSelfSent 注释）
        val pool = synchronized(replied) { recentSelfReplies.toList() }
        for ((ts, sn) in pool) {
            if (now - ts > 60_000 || sn.length < 2) continue
            if (coverLooksLikeSelf(n, sn) || lcsRatio(sn, n) >= 0.55f) return true
        }
        if (now - lastReplyTextTs > 20000) return false
        val l = norm(lastReplyText)
        return l.isNotEmpty() && (coverLooksLikeSelf(n, l) || lcsRatio(l, n) >= 0.55f)
    }

    /** 乱码/噪声过滤：中英数字占比 < 40% → 输入法残渣或乱码，不是正常聊天消息 */
    private fun isGarbled(text: String): Boolean {
        var han = 0
        var digit = 0
        var meaningful = 0
        // v8.19g296bw：**日韩文放行**——假名/谚文是真实外语，判乱码会粘"对方可能卡了"
        // 注解（02:27 实弹：こんにちは 被标注 → 回复被带偏）
        for (c in text) {
            if (c.code in 0x3040..0x30FF || c.code in 0xAC00..0xD7AF) return false
            if (c.code in 0x4E00..0x9FFF) han++
            if (c in '0'..'9') digit++
            if (c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' ||
                c.code in 0x4E00..0x9FFF) meaningful++
        }
        val len = text.length
        if (len < 2) return false
        // v8.17u：无汉字且 >2 字（纯字母/数字/符号）= 光遇特殊字符名/颜文字被读成乱码
        // （"CCCC。CC。"、"。co"）；2 字内的英文问候（hi/ok）保留
        // v8.19g296ch7：**纯英文放行**——文本现在只来自节点树（准确），isGarbled 本是
        //  OCR 时代防"特殊字符名被读乱"的过滤器，如今只剩误杀正常英文这一种作用。
        //  实弹 21:25:58「why...」判乱码 → 快通道拒 → 拖 7 秒才被主循环捞起回复。
        if (han == 0) {
            val letters = text.count { it.isLetter() }
            if (letters >= 2 && text.length <= 24) return false    // why / ok / Cuz you asked
        }
        if (han == 0 && len > 2) return true
        // 数字占比 ≥50% = 数字串（"54616+6796465-多少"）
        if (digit * 10 >= len * 5) return true
        // 原规则：有意义字符占比 < 40% → 乱码
        return meaningful * 10 < len * 4
    }

    // ===== v8.18g 纯中文碎片判定器 =====
    // 通用词典：jieba 词频≥100 的 2 字词（23,630 条，assets/han_words.txt）。
    // 零手工词——手工词表永远补不完、看测试集补词是过拟合；通用词典+通用语法规则可持续。
    @Volatile private var hanWords: Set<String>? = null
    private val hanWordsLock = Any()

    private fun ensureHanWords(): Set<String> {
        hanWords?.let { return it }
        synchronized(hanWordsLock) {
            hanWords?.let { return it }
            val s = HashSet<String>(24000)
            try {
                appCtx?.assets?.open("han_words.txt")?.bufferedReader()?.useLines { lines ->
                    lines.forEach { if (it.length >= 2) s.add(it.trim()) }
                }
            } catch (e: Exception) {
                Logx.err("han_words 词典加载失败（判定器退化为仅语法规则）: ${e.message}")
            }
            Logx.i("han_words 词典加载完成 ${s.size} 条")
            hanWords = s
            return s
        }
    }

    private const val HAN_TONE = "吗呀吧啊呢啦嘛哦嘿哈么呐哟诶哇呗咧安"
    private const val HAN_TOP = "的了吗呢吧啊呀哦嗯嘿哈好是很我去你你我他她它个在有不没就都也人说要会能行来看想玩去走对错上下中大小多少点位这那什哪谁"
    /** v8.18g4 游戏地名白名单：0907 实弹"暮土"被拦实锤 jieba 不收游戏专有名词（集合精确匹配，避免拼接串接缝词误放行） */
    private val HAN_MAP_SET = setOf(
        "晨岛", "云野", "雨林", "霞谷", "暮土", "禁阁", "暴风眼", "伊甸", "遇境",
        "圆梦村", "办公室", "圣岛", "方舟", "千鸟城", "密林", "遗迹"
    )

    /** v8.18g 疑似乱读判定：2~6 字纯汉字依次过通用语法规则（R1~R6）→ 词典 bigram（D）→
     *  高频功能字兜底（F），全未命中 → 疑似乱读。非纯汉字/超长返回 false（由其他过滤管）。
     *  规则全部为通用汉语语法/通用资源，零测试集针对性：
     *  R1 末字"了"≤3字（V了/我来了——分词词典不收语法组合）
     *  R2 两字语气词结尾（在吗/啥呀）
     *  R3 好/太/真+X+啊（好难啊——程度句式）
     *  R4 含"在哪"（龙在哪——介词+疑问代词句式）
     *  R5 首字"别"≤3字（别乱跑——否定祈使句式）
     *  R6 ABAB 叠词（晚安晚安）
     *  R7b AAA 三连叠词（嘻嘻嘻/哈哈哈——0907 实弹"嘻嘻嘻"被拦，缝合乱读几乎不可能恰好三同字）
     *  R8 游戏地名白名单（暮土/遇境——0907 实弹"暮土"被拦实锤词典缺口）
     *  D  词典相邻二字命中（什么/聊天/蜡烛——jieba freq≥100）
     *  F  ≥3 字含 ≥2 高频功能字（这图好黑/太晚了吧——功能字结构） */
    // v8.18g60：口语拟声/语气词白名单——这些是真实回应，不参与乱读判定
    private val ONOMATOPOEIA = setOf(
        "恩哼", "嗯哼", "哼唧", "哼哼", "嗯呢", "嗯呐", "哦豁", "嚯嚯", "诶嘿",
        "呜哇", "安啦", "呐呢", "好叭", "昂", "噢", "哦", "噢噢", "哦哦"
    )

    internal fun isLikelyGarbledChinese(raw: String): Boolean {
        // v8.19g198：**夹花检测**（用户 2026-09-25 提的规则，用在剥标点之前）——
        // 汉字被 1~2 个非汉字（符号/字母）夹在中间，是 OCR 误读的典型形状：
        //   洁a洁 / 大.号 / 力.卫 —— 正常中文不会这样写。
        // **只看"夹在中间"**：末尾的符号/英文一律不判（「我玩GG」「你好！」「OK」都是正常话）。
        // 长度限 ≤4：更长的句子可能出现"我玩GG然后"这类正常夹用，不误伤。
        val rawT = raw.trim()
        if (rawT.length <= 4 &&
            Regex("[\\u4e00-\\u9fff][^\\u4e00-\\u9fff]{1,2}[\\u4e00-\\u9fff]").containsMatchIn(rawT)
        ) return true
        // v8.18g3：先剥标点再判——0907 实弹"我风月日的."（缝合乱读带英文句点）此前因
        // 非纯汉字直接放行 → DeepSeek 回"错字胡话"。汉字子串 2~6 字即参与判定
        val t = raw.trim().filter { it in '\u4e00'..'\u9fff' }
        if (t.length < 2 || t.length > 6) return false
        // v8.18g60：口语拟声/语气词白名单——"恩哼/嗯哼"（0444 实弹被乱读门计数 3 击，
        // 对方问"怎么不回复我"被同气泡混采淹没后，连"嗯哼"都回救回话术）是真实口语回应
        if (t in ONOMATOPOEIA) return false
        if (t.last() == '了' && t.length <= 3) return false                              // R1
        // v8.19g187：**「我叫X / 我是X」= 标准自我介绍句式，直接放行** ——
        // 实测（2026-09-22 15:04:20）「我叫示例玩家乙」三帧识别 100% 一致（conf 0.97~1.00）、
        // 名字学习已认出"示例玩家乙"、传话层判"正常"，**却被本判定拦了 2 次** → 第 3 击走兜底
        // 话术 → 只回了一个「？」（对方在报自己名字，AI 回一个问号）。
        // 原因：相邻二字「我叫 / 叫楷 / 示例玩家乙」全不在通用词典 ⇒ 旧逻辑直接判乱读。
        // 这条句式不该参与乱读判定：中文里"我叫+名字"是最常见的自报家门。
        if (t.length <= 5 && (t.startsWith("我叫") || t.startsWith("我是"))) return false
        if (t.length == 2 && t[0] == t[1]) return false                                 // R7 叠词（呜呜/哈哈/嗯嗯——0907 实弹"呜呜"被拦 2 次实锤词典缺口）
        if (t.length == 3 && t[0] == t[1] && t[1] == t[2]) return false                 // R7b 三连叠词（嘻嘻嘻——0907 实弹"嘻嘻嘻"被拦 3 次放弃回复）
        if (t.length == 2 && HAN_TONE.indexOf(t.last()) >= 0) return false              // R2
        if (t.length == 3 && t.last() == '啊' && "好太真".indexOf(t.first()) >= 0) return false  // R3
        if (t.contains("在哪")) return false                                            // R4
        if (t.first() == '别' && t.length <= 3) return false                            // R5
        if (t.length == 4 && t.substring(0, 2) == t.substring(2)) return false          // R6
        if (t in HAN_MAP_SET) return false                                              // R8 地名（暮土——0907 实弹被拦 3 次放弃回复）
        // v8.19g260：**3 字不参与词表乱读判定**（用户拍板）——
        // 离线验算（2026-10-09）证明 3 字串里真话极多（你在吗/干嘛呢/打游戏/吃饭没/等一下），
        // 词表无论如何调阈值都会误杀；而噪声（文生出）与真话在词表层面无法区分。
        // ⇒ 3 字直接放行，交给传话层判定（LLM 能识别"不像人话的串"，比词表可靠）。
        if (t.length == 3) return false

        val w = ensureHanWords()
        if (w.isNotEmpty()) {
            // v8.19g259：**撤回 g257/g258 的收紧** —— 离线验算（2026-10-09）证明净亏损：
            //   收紧后误杀真话 6 条（打游戏/吃饭没/在不在/你先走/看这边/等一下），
            //   只多拦 2 条噪声（文生出/皮漫干嘛蛋），且 2 字的「文电」「你什机谁说话」照样漏。
            //   **词表路线分不开真话与噪声（两边都含常见词）** ⇒ 回到宽松规则，
            //   噪声交给「读法相似度判据 + 传话层」处理（那两条才有客观依据）。
            for (i in 0 until t.length - 1) {
                if (t.substring(i, i + 2) in w) return false                            // D
            }
        }
        if (t.length >= 3 && t.count { HAN_TOP.indexOf(it) >= 0 } >= 2) return false    // F
        return true
    }

    /** v8.18g 疑似乱读计数：3 分钟窗内同文本累计次数（compute 原子）；超 300 条惰性清理超期项 */
    private fun garbledCountAndBump(k: String): Int {
        val now = System.currentTimeMillis()
        if (garbledSeen.size > 300) {
            garbledSeen.entries.removeIf { now - it.value.second > 180_000L }
        }
        var c = 1
        garbledSeen.compute(k) { _, prev ->
            c = if (prev != null && now - prev.second <= 180_000L) prev.first + 1 else 1
            c to now
        }
        return c
    }

    /** 聊天残渣过滤：≤2 字且含非中文字符（如"么,"）= 名字/气泡残影，不是消息（v8.17h） */
    private fun isChatResidue(t: String): Boolean {
        if (t.length > 2) return false
        return t.any { it.code !in 0x4E00..0x9FFF }
    }

    fun resetMemory() {
        synchronized(replied) { replied.clear() }
        Config.selfSent = emptyList()
        DeepSeekClient.resetHistory()
        PersonaMemory.clearChats() // 清人像聊天记录，避免回复引用旧记忆
        currentPersonId = null
        IntentEngine.reset()
        Logx.ok("已新建对话：清空对话记忆/自发言记录/人像聊天记录")
    }
}
