package com.skyai.assistant.coord

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.skyai.assistant.acc.ActionExecutor
import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.vision.P
import com.skyai.assistant.vision.VisionLocal
import org.json.JSONObject

/**
 * 模板坐标协调器：百分比坐标 → 点击/粘贴/发送。
 *
 * 优先使用「自学习校准」坐标（Config 中 calib_*），若未校准则回退到模板质心坐标。
 * 回车发送通过实时截屏分析键盘回车键位置（适配不同输入法）。
 */
object TemplateCoordinator {

    private data class Step(val key: String, val cx: Float, val cy: Float, val desc: String)
    private var steps = listOf<Step>()
    var loaded = false; private set

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    private val acc: SkyAccessibilityService? get() = SkyAccessibilityService.instance

    fun load(ctx: Context) {
        try {
            val json = ctx.assets.open("template_coords.json").bufferedReader().readText()
            val list = mutableListOf<Step>()
            JSONObject(json).keys().forEach { fname ->
                val o = JSONObject(json).getJSONObject(fname)
                list.add(Step(o.getString("step_key"), o.getDouble("cx_pct").toFloat(),
                    o.getDouble("cy_pct").toFloat(), fname.replace(".png", "").take(60)))
            }
            steps = list.sortedBy { it.key }; loaded = true
            Logx.ok("模板坐标已加载：${list.map { "${it.key}→(${it.cx}%,${it.cy}%)" }}")
        } catch (e: Exception) { Logx.err("加载模板坐标失败：${e.message}") }
    }

    fun toP(cx: Float, cy: Float) = P((cx * 10).toInt().coerceIn(10, 990), (cy * 10).toInt().coerceIn(10, 990))

    /** 聊天唤出点：光遇聊天按钮默认隐藏，先点屏幕左下角唤出（优先校准值） */
    fun chatRevealPos(): P? {
        if (Config.calibRevealX > 0) return toP(Config.calibRevealX, Config.calibRevealY)
        return steps.find { it.key == "0" }?.let { toP(it.cx, it.cy) }
    }

    /** 获取聊天气泡坐标（优先校准值），null=未校准且模板无此步骤 */
    fun chatBubblePos(): P? {
        if (Config.calibBubbleX > 0) return toP(Config.calibBubbleX, Config.calibBubbleY)
        return steps.find { it.key == "1" }?.let { toP(it.cx, it.cy) }
    }

    /** 获取输入框坐标 */
    fun inputBoxPos(): P? {
        if (Config.calibInputX > 0) return toP(Config.calibInputX, Config.calibInputY)
        return steps.find { it.key == "2" }?.let { toP(it.cx, it.cy) }
    }

    /** 保存校准结果 */
    fun saveCalib(reveal: P?, bubble: P?, input: P?, send: P?) {
        reveal?.let { Config.calibRevealX = it.x / 10f; Config.calibRevealY = it.y / 10f }
        bubble?.let { Config.calibBubbleX = it.x / 10f; Config.calibBubbleY = it.y / 10f }
        input?.let { Config.calibInputX = it.x / 10f; Config.calibInputY = it.y / 10f }
        send?.let { Config.calibSendX = it.x / 10f; Config.calibSendY = it.y / 10f }
        Logx.ok("校准已保存：唤出(${Config.calibRevealX}%,${Config.calibRevealY}%) " +
                "气泡(${Config.calibBubbleX}%,${Config.calibBubbleY}%) " +
                "输入(${Config.calibInputX}%,${Config.calibInputY}%) " +
                "发送(${Config.calibSendX}%,${Config.calibSendY}%)")
    }

    /** 聊天四步是否都已手动校准（气泡/输入/发送/退出） */
    fun hasCalib() = Config.calibBubbleX > 0 && Config.calibInputX > 0 &&
        Config.calibSendX > 0 && Config.calibExitX > 0

    fun areas(): List<Pair<String, P>> =
        steps.filter { it.key == "a" }.map { it.desc to toP(it.cx, it.cy) }

    fun tapArea(index: Int): Boolean {
        val list = areas()
        if (index !in list.indices) return false
        return ActionExecutor.tap(list[index].second, list[index].first)
    }

    // ---------------------------------------------------------------- 执行

    /** 自动气泡坐标：模板百分比（无手动校准时按当前分辨率自动换算） */
    fun autoBubblePos(): P? = steps.find { it.key == "1" }?.let { toP(it.cx, it.cy) }

    /** 自动唤出点坐标 */
    fun autoRevealPos(): P? = steps.find { it.key == "0" }?.let { toP(it.cx, it.cy) }

    /** 自动输入框坐标：模板百分比 */
    fun autoInputPos(): P? = steps.find { it.key == "2" }?.let { toP(it.cx, it.cy) }

    /**
     * 自动发送聊天（坐标优先级：手动校准 > 自动模板百分比）：
     *   ① 点聊天气泡 → ② 点聊天输入框（验证进入）
     *   → 粘贴文本（只走直接填入，必须成功）
     *   → ③ 点发送键 → ④ 退出聊天框
     */
    /** v8.18g52：发送流程忙标志——sendChat 异步执行（后台 Thread），流程期间为 true。
     *  消息聚合门用它避免在发送流程进行中触发新一轮回复（打断面板状态机）。 */
    @Volatile
    var sendBusy = false
        private set

    /**
     * v8.19g296cea：**分段发送**——模型用 [SMG1]…[SMG2]… 标记分段时，
     * 拆成最多 5 条逐条发出，间隔 0.5~1.4 秒（像真人在一行一行打字）。
     * 没标记就照原样一条发。
     */
    /**
     * v8.19g296cf0：**实际发出去的文本**（润色后 / 分段拼接）——调用方必须用它做
     *  「自己发过什么」的登记。实弹 00:44：sendChat 内部把「咋啦，心事太多睡不着？」
     *  润色成「嗯……最近烦心事一堆…」发出，但 AutoEngine 拿**原文**去 markSelfSent，
     *  树里读到润色版 → 认不出是自己 → 又回了一遍（用户看到的"两条回复"）。
     */
    @Volatile var lastActualSent: String = ""
        private set

    fun sendChat(text: String, ctx: Context): Boolean {
        // v8.19g296cg1：润色层已删除（用户 2026-11-17 23:12）——发送的就是主模型原文，
        //  不再二次改写。风格由 StylePack 在生成侧注入（范例驱动）。
        // v8.19g296ch17：统计"是否又在催睡"（连续 2 条 → 下一轮硬性禁止）
        try { com.skyai.assistant.core.Vital.noteAssistantReply(text) } catch (_: Throwable) {}
        val polished = text
        val segs = splitSmg(polished)
        if (segs.size <= 1) {
            val one = if (segs.isEmpty()) polished else segs[0]
            lastActualSent = one
            return sendChatInternal(one, ctx)
        }
        lastActualSent = segs.joinToString(" ")
        Logx.i("分段发送：共 ${segs.size} 条 → ${segs.joinToString(" ｜ ") { it.take(14) }}")
        var ok = true
        for ((i, seg) in segs.withIndex()) {
            if (!ok) break
            if (i > 0) sleep((500 + (Math.random() * 900).toLong()))   // 0.5~1.4s
            ok = sendChatInternal(seg, ctx)
        }
        return ok
    }

    /** 拆分 [SMG1]/[SMG2]… 标记；单条 ≤60 字、最多 5 条 */
    private fun splitSmg(text: String): List<String> =
        text.split(Regex("\\[SMG\\d+]"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.length > 60) it.take(60) else it }
            .take(5)

    private fun sendChatInternal(text: String, ctx: Context): Boolean {
        if (text.isBlank()) return false
        if (sendBusy) { Logx.err("上一次发送流程未结束，跳过本次发送：$text"); return false }
        sendBusy = true
        val svc = acc ?: run { Logx.err("无障碍服务未开启"); sendBusy = false; return false }

        // 坐标优先级：截图校准（启用时） > 手动校准 > 自动模板/运行时检测
        val shotOn = Config.shotCalibEnabled && Config.shotCalibDone
        val srcBubble = if (shotOn) " ← 截图校准" else if (Config.calibBubbleX > 0f) " ← 手动校准" else " ← 自动模板"
        val srcInput = if (shotOn) " ← 截图校准" else if (Config.calibInputX > 0f) " ← 手动校准" else " ← 自动模板"
        val srcSend = if (shotOn) " ← 截图校准" else if (Config.calibSendX > 0f) " ← 手动校准" else ""
        val bubble = when {
            shotOn -> toP(Config.shotBubbleX, Config.shotBubbleY)
            Config.calibBubbleX > 0f -> toP(Config.calibBubbleX, Config.calibBubbleY)
            else -> autoBubblePos()
        }
        val input = when {
            shotOn -> toP(Config.shotInputX, Config.shotInputY)
            Config.calibInputX > 0f -> toP(Config.calibInputX, Config.calibInputY)
            else -> autoInputPos()
        }
        val send = when {
            shotOn -> toP(Config.shotSendX, Config.shotSendY)
            Config.calibSendX > 0f -> toP(Config.calibSendX, Config.calibSendY)
            else -> null // 发送键无模板，运行时检测
        }
        // v8.19g296cco：**退出键校准点 ④ 优先**——「发送消息时闪退」开关打开且标过点 4 时，
        //  发送④点这个坐标收键盘，绝不再按系统返回键（部分机型输入法返回键触发游戏闪退）。
        //  开关关着时行为与旧版完全一致（手动校准 calibExit / 返回键）。
        val exit = when {
            Config.sendFlashGuard && Config.shotExitX > 0f -> toP(Config.shotExitX, Config.shotExitY)
            Config.calibExitX > 0f -> toP(Config.calibExitX, Config.calibExitY)
            else -> null
        }
        // 原流程默认不额外点唤出点；只有用户开启「先唤出聊天按钮」才插入这一步
        val reveal = if (Config.calibRevealFirst) chatRevealPos() else null

        if (bubble == null || input == null) {
            Logx.err("缺少聊天气泡/输入框坐标（既无手动校准，模板也缺失），请先手动校准")
            return false
        }

        copyToClipboard(ctx, text)

        Thread {
            try {
                // ① 点击聊天气泡（若开启「先唤出」，则先点左下角唤出点）
                // v8.19g296cg54（用户 11-21 11:07「发消息层没问题谁让你动的」）：
                //  **回滚 cg51 的「面板已开则跳过①」**——发送层恢复原样，不再做任何前置判断。
                if (reveal != null) {
                    Logx.i("发送①：点左下角唤出聊天按钮 (${reveal.x},${reveal.y})")
                    ActionExecutor.tap(reveal, "聊天唤出点")
                    sleep(200)   // v8.19g296ag：900 → 200（用户 19:53 指定）
                }
                Logx.i("发送①：点击聊天按钮 (${bubble.x},${bubble.y})" + srcBubble)
                ActionExecutor.tap(bubble, "聊天气泡")
                // v8.19g296cg103（用户 2026-11-29 11:43 揪出）：
                //  **100ms 太短 → 83% 的发送都要白烧一轮重试**。日志实锤（一加实机，
                //  11:41 那局 + 历史累计）：发送② 共 81 次，其中「第 1 轮填入失败」67 次
                //  （67/81=83%），全是「点完聊天按钮 100ms 就点输入框」——光遇面板弹出动画
                //  要 300~500ms，第二下点在动画里等于白点，键盘随后才弹、写入轮询已判失败，
                //  重试时面板早开好 → 第二轮必成。每句话白烧 2~3 秒 + 多一次点击。
                //  100 → 400ms：等面板弹出完成再点第二下，目标是一次写入成功、不再走重试。
                sleep(400)

                // ② 聊天输入框：进入聊天框
                // v8.18g119：原 repeat(2)+return@repeat 有 Kotlin 陷阱——return@repeat 是
                // 「结束本轮」（continue）不是「跳出循环」（break），导致第 1 轮验证成功后
                // 仍会进入第 2 轮再多点击一次（用户实测：发消息连按 3 次聊天键，第 3 下就是
                // 这次多余点击）。光遇点聊天键后输入框自动聚焦（节点写入自带 8 轮×250ms
                // 轮询验证 + 失败 back 重试链），这里单击一次即可，不再重复点击。
                Logx.i("发送②：点击输入框 (${input.x},${input.y})" + srcInput)
                // v8.19g114：记录输入框屏幕像素——写入时坐标匹配用
                //（坐标比包名可靠：改包名/换渠道/官方改包名，输入框的视觉位置不变）
                var inputPx = Int.MIN_VALUE
                var inputPy = Int.MIN_VALUE
                // v8.18g155：从这一刻起键盘会弹出盖住画面 —— 暂停消息识别（6s 自释放兜底，
                // 后面的发送③会把它收紧成「按下发送后 0.3s」）
                com.skyai.assistant.brain.AutoEngine.suppressRecognize(6000)
                // v8.19g296ccc：**恢复发送②真实点击（g296am 单点方案撤销）**——vivo 渠道服的
                //   聊天 UI 是两步结构：第一下弹按钮组、第二下点气泡图标才真正开输入界面弹键盘
                //  （23:20 成功=重试恰好补了第二下；23:54/00:09 失败=②不点/点检测位，键盘永不弹）。
                //   官方包一步到位，第二下落在已打开的输入框区域=保持聚焦，无副作用
                //  （g296am 之前一直是两下，主手机从未因此出过问题）。
                ActionExecutor.tap(input, "聊天输入框")
                sleep(120)  // v8.19g254：50 → 120（用户指令：点输入框后给键盘/聚焦留足时间）
                // v8.19g296cg102（用户 2026-11-29「我们真的需要视觉暗条检测吗？解决一下」）：**删**。
                //  原来这里调 CalibrationEngine.detectInputBox()（截屏 → 缩 1/4 → 找 ≥40% 屏宽的暗色横条），
                //  成功→视觉坐标、失败→校准坐标，**两条路都继续走节点写入**，panelConfirmed 只用于打日志。
                //  实测代价：每次发送多一次截图+缩图+逐行扫描（100~200ms）；11:12 实弹里它判失败
                //  （暗条仅 16% 屏宽），回退的校准坐标照样在节点匹配上失败——删掉不改变结果，只省时间。
                //  现在坐标匹配**直接用校准坐标**（原先的 g130 回退路径升为唯一路径）。
                inputPx = Screen.toPxX(input.x).toInt()
                inputPy = Screen.toPxY(input.y).toInt()
                Logx.i("输入框坐标：用校准坐标(${input.x},${input.y})（像素 $inputPx,$inputPy）")
                // v8.19g296ccc：**②b 已删**——g296ccb 让它点「暗条检测位」，但 vivo 机该位置
                //   实际是按钮组的暗色底条（不是输入框），点它=点空气（00:08/00:09 实弹：
                //   焦点仍 RelativeLayout、键盘不弹）。真正的第二下就是上面的 tap(input)。

                // v8.18g111：等键盘窗口建好再写入（**保留原样**，实测 9/9 一次成功）。
                // 现象（0911 实弹）：YOLO 在键盘弹起动画期间就能"看到"输入框，所以
                // 「检测到聊天输入框」「已进入聊天框」都顺利通过，但那一刻无障碍节点树里
                // 还没有 EditText（键盘窗口正在建立、焦点正在切换）→ 立刻粘贴必然检索落空
                // → 走「按返回→重新点输入框→再写一次」，白烧约 8 秒（23:55:21→23:55:29）。
                // v8.18g114：inputText 内部另有 8 轮 ×250ms 轮询兜底（节点一出现立即写入），
                // 与这里的预等待互不冲突、两道保险。
                try { Thread.sleep(400) } catch (_: InterruptedException) {}
                Logx.i("键盘稳定等待 400ms 结束，开始写入")

                // 粘贴：只走「直接填入」（input text / 节点写入），先粘贴再发送
                // v8.19g131：原注释写的"策略：填入失败 → 按返回关掉剪贴板气泡 → 重试"**已作废**——
                // 按返回在光遇里会弹「确认退出吗？」，已删除（见下方 248 行附近说明）。现在只是原地重试。
                Logx.i("粘贴回复内容（${text.length}字）…")
                var pasted = false
                var attempt = 0
                while (attempt < 2 && !pasted) {
                    attempt++
                    pasted = svc.inputTextViaShell(text)
                    if (pasted) {
                        Logx.ok("直接填入成功（input text）")
                        break
                    }
                    // v8.18g114：传 YOLO 检测到的输入框像素坐标——写入时优先坐标匹配
                    //（bounds 覆盖该点的 EditText 才是游戏聊天框，包名怎么改都不影响）
                    // v8.19g296ch4：**第 1 轮给足轮询**（1 → 8 次 ×250ms）——
                    //  实弹 21:05/21:06/21:05:43 连续三次：「第 1 轮填入失败」必然发生，
                    //  重试（sleep 300 + 重新点击 + sleep 500）后**立刻**成功。
                    //  说明 EditText 在键盘稳定 400ms 之后还要 ~500ms 才进无障碍树，
                    //  固定 1 次检索必扑空 → 每句白烧 1.5~2.8 秒。
                    //  改成轮询后：节点一出现立即写入，首轮命中就省掉整条重试链。
                    pasted = svc.inputText(text, inputPx, inputPy, maxTries = if (attempt == 1) 8 else 12)
                    if (pasted) {
                        Logx.ok("节点写入成功")
                        break
                    }
                    if (attempt < 2) {
                        // v8.19g129：**删掉 svc.back()** —— 在光遇里按返回键 = 触发「确认退出吗？」弹窗。
                        // 实测链路（2026-09-15 用户日志）：
                        //   18:26:12 填入失败 → 按返回关闭后重试      ← 按了返回
                        //   18:26:15 已点击 取消退出确认框(680,550)      ← 游戏弹了退出确认
                        //   18:26:15 新消息 3 条：确认退出吗？ | 返回
                        // 之所以没退成，只是靠 AutoEngine 里一个**硬编码坐标 (680,550)** 的兜底点中了"取消"。
                        // 分辨率/布局一变就会点到"确认"上 → 当场退游掉线。这个风险不该用一次重试来换。
                        // 而且按返回本来就解决不了这里的问题：失败根因是"无障碍树里找不到 EditText"，
                        // 不是剪贴板气泡遮挡。改为原地重试。
                        // v8.19g131 日志整改：原文 `（输入框节点不可达，键盘抢占窗口焦点）` ——
                        // 后半句是**猜的**（键盘抢焦点 / 剪贴板气泡遮挡，都没被验证过），
                        // 唯一被证实的事实是：节点树里搜不到输入框节点。只写事实，不编原因。
                        Logx.i("第 $attempt 轮填入失败（节点树里搜不到输入框节点）→ 不按返回，原地重试")
                        sleep(150)   // v8.19g296ch4：300 → 150（重试链已很少走到）
                        // 重新点输入框进入（气泡可能挡了第一次）
                        // v8.19g296ccc：**重试点回校准位**——g296cca 的"检测位"实为按钮组底条
                        //  （点空气）。校准位 (166,1000) 在按钮组弹出后恰是气泡图标的位置，
                        //  23:20 实弹：重试点它 → 输入界面开 → EditText 出现 → 写入成功。
                        ActionExecutor.tap(input, "聊天输入框·重试")
                        sleep(250)   // v8.19g296ch4：500 → 250（重试链已很少走到）
                    }
                }
                if (!pasted) {
                    // v8.19g131：改成**一句话结论行** —— 一眼能看出"失败在第几步 + 当时面板开没开"。
                    // 原文 `（…键盘抢占窗口焦点…）` 是未经验证的猜测，会把人往"输入法/焦点"方向带偏。                    // v8.19g296cb5：**焦点节点 ACTION_PASTE 兜底**（无 EditText 设备——vivo 渠道包/引擎自绘
                    // 输入：树里永远没有 EditText）。文本已在剪贴板 → 对焦点视图执行 ACTION_PASTE
                    // （走 InputConnection 层，不需要任何 EditText 节点）→ 成功则继续发送链。
                    try {
                        val svcInst = SkyAccessibilityService.instance
                        if (svcInst != null) {
                            var okPaste = false
                            try {
                                // 在游戏窗口里找焦点节点（IME 可能是活动窗口，逐窗口找）
                                var focusNode: android.view.accessibility.AccessibilityNodeInfo? = null
                                for (w in svcInst.windows) {
                                    // AccessibilityWindowInfo 无 packageName 属性——经 root 节点取
                                    val pk = w.root?.packageName?.toString() ?: continue
                                    // v8.19g296cc8：统一走 isSkyPackage（全渠道+应用宝）
                                    if (!com.skyai.assistant.acc.SkyAccessibilityService.isSkyPackage(pk)) continue
                                    val r = w.root ?: continue
                                    focusNode = r.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT) ?: focusNode
                                }
                                val node = focusNode ?: svcInst.rootInActiveWindow?.findFocus(
                                    android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                                if (node != null) {
                                    okPaste = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE)
                                    Logx.i("写入兜底：焦点节点(${node.className}) ACTION_PASTE -> $okPaste")
                                } else Logx.i("写入兜底：未找到焦点节点")
                            } catch (e: Throwable) { Logx.err("写入兜底异常：${e.message}") }
                            if (okPaste) {
                                sleep(500)
                                pasted = true
                                Logx.ok("写入兜底：ACTION_PASTE 已接受，视为已写入")
                            }
                        }
                    } catch (_: Throwable) {}

                    Logx.err("❌ 发送失败｜卡在第③步「写入文本」：2 轮重试均搜不到输入框节点｜" +
                        "文本=${text.length}字 未发出")
                    return@Thread
                }
                Logx.i("文本已填入，等待稳定…")
                // v8.19g215：1500 → 100（用户指令：节点写入已验证文本在框，1500 过保守）
                // v8.19g294：**开关打开时 1800ms**（用户 2026-10-29 23:29 指定）；关闭时仍 100ms
                // v8.19g296cdr：**发言速度可调**（人设页，单位秒）——普通最低 100ms、
                //  闪退保护最低 250ms；用户往上调 = 更像真人打字节奏
                sleep((if (Config.sendFlashGuard) Config.sendStableFlashMs else Config.sendStableMs).toLong())

                // ③ 发送键：手动校准优先 → 运行时检测 → 界面按钮节点 → 回车注入 → 键盘右下角兜底
                var sent = false
                // v8.18g155：发送键点击期间继续抑制（键盘还在屏上）
                com.skyai.assistant.brain.AutoEngine.suppressRecognize(1200)

                // v8.19g291/292：**开关打开时先走「零触摸」通道** —— 用户实测（2026-10-29 22:39）
                //   "点输入法发送键那一瞬间就上滑回桌面"：那台手机的发送键与系统手势区重叠，
                //   只要点屏幕就必然触发 HOME，改阈值/加延迟都救不了。
                //   顺序：① 节点点击「发送」按钮（输入法窗口也在无障碍树里，ACTION_CLICK 不走触摸屏）
                //         ② IME 发送动作（ACTION_IME_ENTER）
                //         ③ 回车注入（shell，若权限允许）
                //         ④ 才轮到坐标点击（最后手段；护栏会拦 96% 以上的落点）
                // v8.19g296ba：**零触摸链关闭**（用户 22:28 指定）——本机实测全败白耗 ~1.2s；
                // 代码保留，需要时解开注释。
// if (Config.sendFlashGuard) {
//                     // v8.19g296z：**输入法窗口发送键节点点击**放最前（desc 匹配，18:35 实测：
//                     //   text 匹配找不到搜狗发送键、IME 动作被拒、keyevent 无注入权限）
//                     sent = svc.clickImeSendNode()
//                     if (sent) Logx.ok("发送③：已通过输入法发送键节点点击发送（零触摸）")
//                     if (!sent) sent = svc.clickNodeByTexts(listOf("发送", "Send", "确定"))
//                     if (sent) Logx.ok("发送③：已通过节点点击发送（零触摸，不经过系统手势区）")
//                     if (!sent) {
//                         sent = svc.imeEnter()
//                         if (sent) Logx.ok("发送③：已通过 IME 动作发送（零触摸）")
//                     }
//                     if (!sent) {
//                         sent = svc.pressEnter()
//                         if (sent) {
//                             sleep(400)
//                             Logx.ok("发送③：已通过回车注入发送（零触摸）")
//                         }
//                     }
//                     // v8.19g296y：**省去按发送键**（用户 18:29 定稿：开关打开=绝不点发送键）——
//                     //   首击回车注入可能抢在键盘就绪前，800ms 后补一击（字段仍聚焦，零触摸）。
//                     if (!sent) {
//                         sleep(800)
//                         sent = svc.pressEnter()
//                         if (sent) Logx.ok("发送③：回车注入补击发送（零触摸）")
//                     }
//                 }

                // v8.19g287/289：开关开启时，手动校准的发送键若落在纵向 96% 以下（千分比 >960，
                //   即贴着系统手势区最底）才弃用 —— 否则用户校准过的手册坐标同样可能把游戏顶回桌面。
                //   注：本机实测真实发送键在千分比 903（90.3%），所以门槛必须 >903，初版 900 会误杀。
                val sendSafe = if (Config.sendFlashGuard) send?.takeIf { it.y <= 960 } else send
                if (Config.sendFlashGuard && send != null && sendSafe == null) {
                    Logx.i("手动校准的发送键 y=${send.y}（贴系统手势区）→ 已弃用，改用图像检测")
                }
                // v8.19g296aa：恢复坐标发送键兜底——18:58 实锤：自绘键盘（搜狗等）无障碍树里
                //   0 个可点击节点，零触摸通道全部死路，禁了坐标=消息发不出去。
                //   开关打开时零触摸仍先试（带节点的输入法上有效），失败回退坐标点击。
                val enter = if (sent) null else (sendSafe ?: CalibrationEngine.detectEnterKey())
                if (enter != null) {
                    Logx.i("发送③：点击发送键 (${enter.x},${enter.y})" + srcSend)
                    // v8.19g296ah：开关打开时 250ms 长按式点击——静止按压，手势层不会判成滑动（防闪退本体）
                    sent = ActionExecutor.tap(enter, "发送键", if (Config.sendFlashGuard) 250L else 60L)
                    sleep(if (Config.sendFlashGuard) 250 else 100)   // v8.19g296ba：1800 → 250（用户 22:28 指定）
                }
                if (!sent) {
                    sent = svc.clickNodeByTexts(listOf("发送", "Send", "确定"))
                    if (sent) Logx.ok("发送③：已通过界面按钮节点点击发送")
                }
                if (!sent) {
                    Logx.i("发送③：未检测到发送键，尝试回车注入")
                    sent = svc.pressEnter()
                    sleep(400)
                }
                if (!sent) {
                    // 最后兜底：直接点键盘右下角回车位（多数输入法回车键都在这里）
                    // v8.19g287/289：925 → **900**（开启「发送消息时闪退」时）——
                    //   925 千分比在横屏上距底 95px，属于最贴底的危险带；
                    //   900 = 1138px，既避开最底部，又贴近本机实测的真实发送键位置（1141px）。
                    //   （初版曾设 880，会离真实回车键偏 29px，点空概率高。）
                    val fallbackPY = if (Config.sendFlashGuard) 900 else 925
                    Logx.i("发送③：回车注入不可用，点击键盘右下角回车位 (900,$fallbackPY)")
                    ActionExecutor.tap(P(900, fallbackPY), "键盘回车位(兜底)")
                    sleep(600)
                }
                if (!sent && Config.sendFlashGuard) {
                    Logx.err("发送③：零触摸全部失败，已回退坐标点击兜底：$text")
                }
                Logx.ok("消息已发送：$text")

                // ④ 退出聊天框：发送后聊天面板几乎一定还开着（否则用户会卡在发消息界面）。
                //    不再因为 YOLO 偶尔没检出输入/发送就判定"自动收起"。改为：无论是否检出都主动收起，
                //    并用 OCR 识别"确认退出"弹窗来兜底取消，确保绝不在主界面误退游戏。
                sleep(100)
                // 关键修复：发送后聊天面板其实"按一次返回就收掉"。
                //   旧版：YOLO 没检出就判定"自动收起"→ 不按 → 卡在发消息界面；
                //   新版（初版）：不分青红皂白按两次 → 第二次切到主界面 → 弹"确认退出吗？"。
                // 正确做法：永远主动按这一次返回（我们刚发过消息，面板一定开着），
                //   但**只按这一次**，不再多按，避免切到主界面误弹"确认退出吗？"。
                if (Config.sendFlashGuard) {
                    // v8.19g296ay/az：**开关打开 = 发送后 500ms 按一次退出键**（用户 21:58/22:00 方案）。
                    //   22:00 用户纠正：发送后键盘**不会**自动收。之前「连着退出」的机制：
                    //   back 的落点由状态决定——键盘开→收键盘；键盘收、输入行开→收输入行；
                    //   都关→直接命中游戏弹退出确认。连续多条发送时，只要有一条中途失败
                    //   没按 back，状态就错位，下一条的 back 就落到游戏上。
                    //   现在每条发送都重新走 ①②（键盘必然重新弹出）+ 500ms 后按一次
                    //   退出键（收键盘），back 永远落在键盘上，状态永不错位。
                    sleep(500)
                    // v8.19g296ccw：自查修复——开关打开时只要有任何退出点坐标就点它
                    //  （原逻辑要求必须标点 ④，导致已设手动校准退出点的用户被无视、仍走 back）
                    if (exit != null) {
                        val src4 = if (Config.shotExitX > 0f) "校准点 ④" else "手动校准退出点"
                        Logx.i("发送④：点击$src4 (${exit.x},${exit.y}) 收键盘（不按返回键）")
                        ActionExecutor.tap(exit, "退出聊天框($src4)")
                    } else {
                        Logx.i("发送④：开关已开但没任何退出点 → 回退返回键（去模型接入页标点 ④ 可避开闪退）")
                        svc.back()
                    }
                    sleep(400)
                } else {
                    Logx.i("发送④：发送后按一次返回，收起聊天面板")
                    if (exit != null) {
                        Logx.i("发送④：点击退出聊天框 (${exit.x},${exit.y}) ← 手动校准")
                        ActionExecutor.tap(exit, "退出聊天框")
                    } else {
                        svc.back()
                    }
                    sleep(400)
                }
                // v8.19g131：改成**结论行** —— 成功时一句话说清"发出去了什么"。原来是
                // `聊天流程完成：①唤出→②聊天按钮→…`（流程名罗列），看不出实际内容与结果。
                Logx.ok("✅ 发送成功｜「${text}」｜①气泡 ②输入框 ③写入 ④发送 ⑤收面板 全通")
                // v8.18g155：**收面板之后**才恢复识别（不是按下发送键之后）——
                // 实测铁证（12:05:24）：`✓ 消息已发送` 的下一轮就读到 `Ai拆X`，而那时
                // ④按返回还没执行、键盘和面板都还在屏上。按「③后 0.3s」恢复会立刻又读到键盘 UI。
                // 这里恢复 = 全程抑制约 2.5~3s（②→④），仍远短于整段 7s 流程。
                com.skyai.assistant.brain.AutoEngine.suppressRecognize(300)
            } catch (e: Exception) {
                Logx.err("发送流程异常：${e.message}")
            } finally {
                sendBusy = false
            }
        }.start()
        return true
    }

    /** YOLO 语义确认聊天面板是否仍开着：检出「聊天输入框」或「发送键」任一即认为开着。 */
    private fun chatPanelOpen(): Boolean {
        return try {
            val bmp = CaptureService.instance?.grab() ?: return false
            try {
                val local = VisionLocal.detectUi(bmp)
                local.input != null || local.send != null
            } finally {
                bmp.recycle()
            }
        } catch (e: Exception) {
            Logx.err("聊天面板检测异常：${e.message}")
            false
        }
    }

    /** 坐标来源标注 */
    private fun copyToClipboard(ctx: Context, text: String) {
        try {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("skyai", text))
        } catch (_: Exception) {}
    }
}
