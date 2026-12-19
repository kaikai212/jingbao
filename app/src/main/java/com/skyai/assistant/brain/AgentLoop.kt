package com.skyai.assistant.brain

import android.graphics.Bitmap
import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.net.DeepSeekClient
import com.skyai.assistant.net.Http
import com.skyai.assistant.net.SmartControl
import com.skyai.assistant.net.VisionClient
import com.skyai.assistant.vision.ScreenClassifier
import com.skyai.assistant.vision.Target
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL

/**
 * 思考—行动—看结果—改主意的闭环（2026-12-15 第二次重写，v655）。
 *
 * 旧 SmartControl 选择题（FOLLOW/PAUSE/CLICK/STAY）在本闭环开启时**完全不执行**；
 * AutoEngine.startTask 在闭环接管时也拒绝启动旧 walk/seek（单方向盘）。
 *
 * 每轮（有动静时 1.5s、闲置 6s）：
 *   ① 截图 + 指纹（32x18 灰度）→ 与上一轮比，得到「画面变化」客观值
 *   ② 上下文：最近 8 步历史（说/做/变化）+ YOLO 目标摘要 + 最近聊天（只读）+ 失败提示
 *   ③ 问当前选择的模型（多模态）：只输出 JSON {say, action, ...}
 *   ④ 执行工具：walk / turn_l / turn_r / tap / interact / enter / home / close_ui / stop / wait
 *   ⑤ 下一轮用客观「画面变化」+ 模型自述判断是否生效 → 连续 2 次没效就在提示里逼它换做法
 *
 * 失败降级：JSON 解析失败重问一次（更严格提示）；仍失败 → 跳过 + 3s 冷却；连败 3 次退回慢速。
 * 历史落盘：external filesDir/agent_history.jsonl（一行一轮，方便复盘）。
 */
object AgentLoop {

    private const val PERIOD_ACTIVE_MS = 1_500L   // 2026-12-18 用户：2.2s→1.5s（完成得快就少等；30次/分限流不动）
    private const val PERIOD_IDLE_MS = 6_000L
    private const val ACTIVE_WINDOW_MS = 25_000L
    private const val TIMEOUT_MS = 20_000
    private const val ASK_W = 512          // 对齐 VisionLocator（实测可用的图宽/体积）
    private const val STALL_DIFF = 0.018f      // 画面变化 < 1.8% 视为"几乎没动"
    private const val MAX_TOKENS = 1000          // 2026-12-19 用户：800→1000（思考+JSON 一起算，防顶满无输出）；早掐阈值另设
    private const val THINK_CUT_CHUNKS = 550     // 2026-12-19 用户：早掐阈值 550（思考增量≈tok 达 550 且正文未开始 → 掐断，带续想收尾）
    private const val THINK_CUT_RETRY = 700      // 重问（续想·low）阈值 700；再超就认输
    private const val HIST_MAX = 8

    private data class Hist(val step: Int, val say: String, val action: String, val diff: Float)
    private val hist = ArrayDeque<Hist>()

    @Volatile private var busy = false
    @Volatile private var lastTurnTs = 0L
    @Volatile private var activeUntil = 0L
    @Volatile private var lastChatSeen = ""
    @Volatile private var lastThumb: ByteArray? = null
    @Volatile private var stallCount = 0
    @Volatile private var failStreak = 0
    @Volatile private var cooldownUntil = 0L
    @Volatile private var pausedByStop = false
    @Volatile private var histLoaded = false
    private var stepNo = 0
    private var lastActionKey = ""
    private var overrideDir = 1
    // 2026-12-15 继续补全：目标态、长期便签、成本/忙碌上限、冷却
    @Volatile private var goal = ""
    @Volatile private var activeSince = 0L
    @Volatile private var lastHomeTs = 0L
    @Volatile private var visionWarned = false
    @Volatile private var lastVisionProbe = 0L
    @Volatile private var lastVisionLog = 0L
    @Volatile private var lastGrabWarnTs = 0L
    private val notes = ArrayDeque<String>()
    private val callTimes = ArrayDeque<Long>()
    private const val MAX_CALLS_PER_MIN = 30
    private const val MAX_BUSY_MS = 120_000L       // 一次忙碌超过 2 分钟 → 强制休息
    private const val MAX_BUSY_RUN_MS = 600_000L   // 2026-12-19 跑图（长流程）上限放宽到 10 分钟；其它任务仍 2 分钟
    private const val HOME_CD_MS = 20_000L
    // 2026-12-15 第三轮：显式计划 / 硬判据 / 面板识别 / 执行回执
    @Volatile private var planIdx = 0
    @Volatile private var lastAck = "（还没有动作）"
    @Volatile private var pendingHard = ""      // 待客观验证的动作："enter" / "home"
    @Volatile private var pendingHardTs = 0L
    private val planSteps = ArrayList<String>()
    @Volatile private var screenState = "?"
    @Volatile private var motionStreak = 0      // 连续"只转/只等、不实质动作"的轮数
    @Volatile private var manualNote = ""       // 最近一次 manual 查到的说明书摘录（短，只进下一轮上下文）
    @Volatile private var routeNote = ""        // 2026-12-19 跑图联动：流程本体常驻（直到 stop / home / 放弃 / 重置）
    @Volatile private var noProgress = 0        // 连续"做了实质动作但画面没变"的轮数（失败上限）

    fun reset() {
        busy = false; lastTurnTs = 0L; activeUntil = 0L; lastChatSeen = ""
        lastThumb = null; stallCount = 0; failStreak = 0; cooldownUntil = 0L
        pausedByStop = false; histLoaded = true; overrideDir = 1   // 修：reset 后不再从文件重载旧历史
        goal = ""; activeSince = 0L; lastHomeTs = 0L; callTimes.clear()
        planSteps.clear(); planIdx = 0; lastAck = "（还没有动作）"; pendingHard = ""; screenState = "?"; motionStreak = 0; noProgress = 0; manualNote = ""; routeNote = ""
        savePlan()
        hist.clear(); stepNo = 0; lastActionKey = ""
        saveGoal()                     // 重置同时清掉落盘目标（否则重启又把旧目标读回来）
        Logx.i("大脑：已重置")
    }

    /** 主循环每帧调用（节流 + 起线程都在这里） */
    fun tick(targets: List<Target>, now: Long) {
        if (!Config.smartControlEnabled || !Config.agentLoopEnabled) return
        if (busy || now < cooldownUntil) return

        // 首帧（2026-12-15 修）：**只恢复长期便签**；不恢复旧目标/计划/8 步历史，并默认休眠。
        //   原因：21:34 重启后把旧的 goal「指给同伴看：往左边的森林门走」读回来 → 静默期模型"接着干" →
        //   没人叫也自己穿门进图一直推摇杆。新会话就该从"等新对话"开始。
        if (!histLoaded) {
            histLoaded = true
            loadNotesOnly()
            goal = ""; planSteps.clear(); planIdx = 0; saveGoal(); savePlan()
            pausedByStop = true
            Logx.i("大脑：新会话（不恢复旧目标/历史；便签 ${notes.size} 条）→ 休眠等新对话")
        }
        // 视觉护栏：当前模型没验证过视觉时别硬发图（白费请求）；但先**自动探测一次**（同 VisionClient 的 30s 节流）
        if (!Config.visionCapable) {
            val msNow = System.currentTimeMillis()
            if (VisionClient.visionState != VisionClient.VS_CHECKING && msNow - lastVisionProbe > 15_000L) {
                lastVisionProbe = msNow
                try { VisionClient.verifyVisionAuto() } catch (_: Throwable) {}
            }
            if (!visionWarned || msNow - lastVisionLog > 30_000L) {
                visionWarned = true; lastVisionLog = msNow
                Logx.i("大脑：当前模型视觉未确认（visionState=${VisionClient.visionState}）→ 自动探测中，本轮暂停；若确认无视觉请去设置换视觉模型/验证")
            }
            return
        }
        visionWarned = false
        val nowMs = System.currentTimeMillis()
        while (callTimes.isNotEmpty() && nowMs - callTimes.first() > 60_000L) callTimes.removeFirst()
        if (callTimes.size >= MAX_CALLS_PER_MIN) {
            Logx.i("大脑：一分钟内已调用 ${callTimes.size} 次 → 限流，跳过本轮（省费用）")
            return
        }

        // 有人说话 → 进入"活跃窗口"（1.5s 细想）；没人说话 → 6s 看一次（省请求）
        // 2026-12-15：lastChatText 混进了 UI 提示（"点击进行潜水"/"是否离开家园…"/"任务现已开启"/门名标签）
        //   → 每 2 秒"新对话"唤醒大脑 → 没人叫也在走。这里先过滤噪声，只留像"人说话"的。
        val chat = cleanChat(try { SmartControl.lastChatText() } catch (_: Throwable) { "" })
        if (chat != lastChatSeen) {
            lastChatSeen = chat
            activeUntil = now + ACTIVE_WINDOW_MS
            pausedByStop = false          // 新对话 → 从 stop 休眠里唤醒
            Logx.i("大脑：听到新对话 → 活跃 ${ACTIVE_WINDOW_MS / 1000}s｜文本=「${chat.take(70)}」")
            // 2026-12-15 用户："触发这些规则的词 → 强制塞说明给模型"（不等模型自己 manual）
            val forced = SkyManual.forceFor(chat)
            if (forced != null) {
                manualNote = forced
                if (SkyManual.isRunMapChat(chat)) {
                    // 2026-12-19 用户：跑图联动 —— 流程本体单独锁存在 routeNote（不会被中途 manual/"牵我" 覆盖）
                    routeNote = SkyManual.lookup("跑图") ?: ""
                    Logx.i("大脑：命中「跑图」联动 → 流程已锁存（附《认门》《进门》《点亮》《牵手》说明书）")
                }
                Logx.i("大脑：命中触发词 → 强制注入说明书（${forced.take(30).replace("\n", " ")}…）")
            }
        }
        if (pausedByStop) return           // stop 之后：没人再说话就一直等，不自己瞎动
        val busyLimit = if (routeNote.isNotBlank()) MAX_BUSY_RUN_MS else MAX_BUSY_MS   // 跑图长流程放宽
        if (activeSince > 0L && now - activeSince > busyLimit) {   // 修 bug：activeSince=0（闲置/刚醒）不能拿来比
            Logx.i("大脑：连续忙了 ${(now - activeSince) / 1000}s 还没结束 → 强制休息（等新对话）")
            activeUntil = 0L; activeSince = 0L; pausedByStop = true; return
        }
        if (now <= activeUntil && activeSince == 0L) activeSince = now
        if (now > activeUntil) activeSince = 0L
        val wasIdle = now > activeUntil
        val period = if (!wasIdle) PERIOD_ACTIVE_MS else PERIOD_IDLE_MS
        if (now - lastTurnTs < period) return

        val cap = CaptureService.instance ?: return
        val svc = SkyAccessibilityService.instance ?: return
        val bmp = try { cap.grab() } catch (_: Throwable) { null }
        if (bmp == null) {
            // 2026-12-15：录屏授权被系统回收（如开了系统录屏）时抓不到画面 → 明确报出来（15s 一次）
            val msN = System.currentTimeMillis()
            if (msN - lastGrabWarnTs > 15_000L) {
                lastGrabWarnTs = msN
                Logx.i("大脑：抓不到画面（录屏授权失效/被系统录屏顶掉）→ 本轮跳过，无法行动；请回鲸宝主界面点「授权录屏」")
            }
            return
        }
        lastTurnTs = now
        busy = true

        // 客观"看结果"：与上一轮画面比相似度
        val th = thumb(bmp)
        val diff = if (lastThumb == null) -1f else diff(lastThumb!!, th)
        lastThumb = th
        // 非聊天界面识别（game/chat/menu/black）：菜单等面板开着 → 提示模型先关
        screenState = try { ScreenClassifier.classify(bmp)?.first ?: "?" } catch (_: Throwable) { "?" }

        val tsum = summarizeTargets(targets)
        val gateCnt = targets.count { it.name.startsWith("gate_") }
        // ---- 硬成功判据（客观，不靠模型说 stop）----
        //   enter：执行后遇境门数 <2 = 真进图；home 回到遇境 → 门数 ≥2
        if (pendingHard.isNotEmpty() && now - pendingHardTs > 8000L) {
            Logx.i("硬判据：等 8s 未满足（$pendingHard）→ 作废"); pendingHard = ""
        }
        if (pendingHard == "enter" && gateCnt < 2) { pendingHard = ""; hardAdvance("进门（遇境门数<2）") }
        else if (pendingHard == "home" && gateCnt >= 2) { pendingHard = ""; hardAdvance("回遇境（门数≥2）") }
        if (pausedByStop) return               // 2026-12-19：计划全部完成 → hardAdvance 已置停，本轮不再问模型（修"到了云野还一直走"）
        val chatNow = chat
        val hlist = synchronized(hist) { hist.toList() }
        val stalls = stallCount
        val idleNow = wasIdle
        stepNo += 1
        val step = stepNo

        callTimes.addLast(System.currentTimeMillis())
        val interactNow = targets.any { it.name == "interact" || it.name == "hold_interact" || it.name == "sit_interact" }
        Thread {
            try {
                var raw = askModel(bmp, step, tsum, gateCnt, interactNow, chatNow, hlist, diff, stalls, idleNow, strict = false)
                var c = raw?.let { parse(it) }
                if (c == null && raw != null) {
                    // 失败降级：解析不出 → 严格提示重问一次（这次用高档）
                    Logx.i("大脑#$step：解析失败，严格重问一次（${raw.take(50)}）")
                    raw = askModel(bmp, step, tsum, gateCnt, interactNow, chatNow, hlist, diff, stalls, idleNow, strict = true)
                    c = raw?.let { parse(it) }
                }
                if (c == null) {
                    failStreak += 1
                    cooldownUntil = android.os.SystemClock.elapsedRealtime() + 500   // 2026-12-19 用户：失败冷却 3s→0.5s（从失败时刻算，不从头算）
                    Logx.i("大脑#$step：没得到可执行指令（连续失败 $failStreak）→ 冷却 0.5s")
                    if (failStreak >= 3) activeUntil = 0L        // 连败三次：退回慢速，别烧钱
                    return@Thread
                }
                failStreak = 0
                // 显式多步计划：模型可带 "plan":[..]；变了就重置到第 1 步
                if (c.plan.isNotEmpty()) {
                    val same = c.plan.size == planSteps.size && c.plan.indices.all { planSteps[it] == c.plan[it] }
                    if (!same) {
                        planSteps.clear(); planSteps.addAll(c.plan.take(8)); planIdx = 0; savePlan()
                        Logx.ai("大脑：计划更新 → [${planSteps.joinToString(" → ")}]（第 1 步）")
                    }
                }
                // 目标态（跨轮记忆）：模型可带 goal 字段；stop 清空；持久化到文件
                val gNew = c.goal.trim().take(60)
                if (gNew.isNotBlank() && gNew != goal) { goal = gNew; Logx.i("大脑：当前目标 → 「$gNew」"); saveGoal() }
                if (c.action == "stop" && goal.isNotBlank()) { Logx.i("大脑：目标完成/停止 「$goal」"); goal = ""; saveGoal() }

                // 停滞检测（客观）：上一动作后画面几乎没变 且 这次还要做同一类事
                var cc = c
                val key = actionKey(cc)
                val stalledPrev = diff >= 0f && diff < STALL_DIFF
                stallCount = if (stalledPrev && key == lastActionKey) stallCount + 1 else 0
                lastActionKey = key
                // 停滞兜底：连续 3 次同向动作画面都没变 → 不指望模型，强制换方向转
                if (stallCount >= 3) {
                    val alt = if (overrideDir > 0) "turn_r" else "turn_l"
                    overrideDir = -overrideDir
                    stallCount = 0
                    lastActionKey = alt
                    cc = cc.copy(action = alt, say = cc.say.take(60) + "（连续无效→强制转向）")
                    Logx.i("大脑#$step：连续 3 次同向无效 → 强制改为 $alt")
                }

                Logx.ai("大脑#$step：说「${cc.say.take(40)}」 画面变化=${if (diff < 0) "首帧" else "%.1f%%".format(diff * 100)} → 动作=${cc.desc()}")
                appendHist(step, cc.say, cc.desc(), diff)
                var ack = execute(svc, targets, cc, now)
                if (cc.action == "tap" || cc.action == "interact" || cc.action == "tap_target") {
                    try { val b2 = cap.grab(); if (b2 != null) ack += "（点后画面变化 ${"%.1f%%".format(diff(th, thumb(b2)) * 100)}）" } catch (_: Throwable) {}
                }
                lastAck = ack
                // 2026-12-15 用户："失败就失败了哇" —— 连续 8 轮实质动作画面都没变化（≈20-30s 没进展）→ 放弃、清目标、休眠等新指令
                if (coreActNow(cc.action)) {
                    if (diff >= 0f && diff < STALL_DIFF) {
                        noProgress += 1
                        if (noProgress >= 8) {
                            noProgress = 0
                            Logx.i("大脑：连续 8 轮实质动作都没进展（失败上限）→ 放弃这件事，清目标，等新指令")
                            goal = ""; planSteps.clear(); planIdx = 0; saveGoal(); savePlan()
                            routeNote = ""; manualNote = ""
                            pausedByStop = true; activeUntil = 0L; activeSince = 0L
                        }
                    } else noProgress = 0
                }
                // 2026-12-15：只有"实质动作"才续期活跃窗口；连续 5 次只转不做事 → 强制静默（防原地转圈几十轮）
                val coreAct = coreActNow(cc.action)
                if (coreAct) {
                    motionStreak = 0
                    activeUntil = now + ACTIVE_WINDOW_MS
                } else if (cc.action == "turn_l" || cc.action == "turn_r") {
                    if (routeNote.isNotBlank()) {
                        motionStreak = 0
                        activeUntil = now + ACTIVE_WINDOW_MS   // 2026-12-19 跑图：第 3 步「转视角扫烛火」允许连续 turn，且不因只转视角掉回闲置
                    } else {
                        motionStreak += 1
                        if (motionStreak >= 5) {
                            motionStreak = 0
                            activeUntil = 0L; activeSince = 0L
                            Logx.i("大脑：连续 5 次只转视角、没有实质动作 → 回静默观察（等新对话）")
                        }
                    }
                }
            } catch (e: Throwable) {
                Logx.err("大脑#$step 异常：${e.message}")
            } finally {
                busy = false
            }
        }.start()
    }

    // ---------------------------------------------------------------- 工具定义 / 提示

    data class Cmd(
        val say: String, val action: String,
        val side: Float = 0f, val fwdMs: Int = 600,
        val tx: Float = -1f, val ty: Float = -1f, val ms: Int = 300,
        val goal: String = "", val text: String = "",
        val target: String = "", val plan: List<String> = emptyList()
    ) {
        fun desc(): String = when (action) {
            "walk" -> "walk side=${"%.2f".format(side)} fwd=${fwdMs}ms"
            "tap" -> "tap(${"%.2f".format(tx)},${"%.2f".format(ty)})"
            "tap_target" -> "tap_target($target)"
            "remember" -> "remember(${text.take(20)})"
            "manual" -> "manual(${text.take(16)})"
            else -> action
        }
    }

    private fun coreActNow(a: String): Boolean = a == "walk" || a == "enter" || a == "interact" ||
        a == "tap" || a == "tap_target" || a == "home" || a == "close_ui"

    private fun actionKey(c: Cmd): String = when (c.action) {
        "walk" -> "walk:${if (c.side >= 0) "+" else "-"}"
        "tap" -> "tap:${(c.tx * 10).toInt()}:${(c.ty * 10).toInt()}"
        else -> c.action
    }

    private val SYS = """
你是《光·遇》里这个角色的“大脑/驾驶者”。每一轮你会看到一张游戏截图 + 目标/计划/最近历史/上一步执行回执/画面状态。
你要做的：看懂画面 → 判断上一步有没有效果 → 输出**这一步**做的一件事（只一个动作）。

【输出格式】只输出一行 JSON（不要 markdown、不要代码块、不要解释、不要注释）：
{"say":"一句中文：你在哪/看到什么/上一步效果","action":"walk","side":0.0,"fwd_ms":600}
按动作选用字段：side(-1..1), fwd_ms(200..1200), tx/ty(0..1 屏幕比例), target(类名), text(便签), goal(当前目标一句话), plan(字符串数组)
goal=你正在做的事（一句话）；plan=把事拆成步骤，如 ["回遇境","找门","进门","到位"]；有新指令换了计划就重新带上 plan。

【可选动作 action 只能填这 11 个英文词之一】
walk —— 推摇杆向前走：side -1偏左 0正前 1偏右；fwd_ms 200~700 推多久（默认500；小步多走几轮，靠近后 300~500）
turn_l / turn_r —— 原地向左/向右转一下视角（目标偏得厉害、不在画面中间时先转）
tap —— 点屏幕上任意位置：tx、ty 是整图比例 0..1（0=最左/最上，1=最右/最下），用来点按钮或空白处
tap_target —— 点 YOLO 检测到的物体框中心：target=类名（interact / candle / bench_stone / gate_valley …），比 tap 准
interact —— 点“手”交互键（画面中有 interact）：点亮、开门、牵手等
enter —— 已站在门洞里时向前直推 2 拍（穿门进图）
home —— 一键回遇境（设置→遇境→确认→等传送，约10秒；20秒冷却）
close_ui —— 关掉挡着的意外界面（点两处空白，不按返回）
manual —— 查操作说明书：text=主题（可查：${SkyManual.catalog()}）；不确定某个操作怎么做（如牵手）先 manual 查，别猜
remember —— 记一条长期便签：text=你的发现（哪扇门长啥样、上次哪儿没走通、某人常在哪）
wait —— 原地不动只看（等加载/等对方过来）
stop —— 这件事做完了/不要动了：停住并清空目标（等有新对话才醒）

【判断规则】
0. 【什么时候用 YOLO】表里有框的：gate_*（门，类名=图名）、interact（手键）、player_*（玩家）、candle*/bench*（蜡烛/椅子）→
   **直接用它的 cx/h 定方向距离**（cx<自己→偏左，cx>自己→偏右；h 大=近）；tap_target(类名) 点框中心最准（YOLO 已排除自己）。
   表里没有/认不准的（门名牌文字、好友树图标、牵手按钮、确认框按钮、是否牵手成功）→ 用画面看/VLM，别硬用 YOLO 类名。
1. 先说清你在哪：遇境有八扇石门（最左晨岛…最右深蓝禁阁）；别的图看色调/地标。
   ❗去某张图：按 YOLO 的 gate_* 类名 + 走到门口的门牌文字 认门（见 manual 认门）；**门牌≠目标图（写着雨林你要云野）→ 立刻停、退开换门，禁止 enter**。
2. 看到要去的目标（门/人/蜡烛/椅子/先祖）在画面里 → 先靠近：用 walk 的 side 偏过去，偏得多先 turn_l/r。
3. 已经很近（目标占画面很大 / 出现“手”键）→ interact / tap_target / enter，然后说清结果。
4. 上一步回执说画面变化很小(<2%)/没生效 → 绝不重复同一动作：换 side 反向 / 先 turn / 换工具。
5. 每轮都会重新看画面 → 宁可小步多轮，也别一次推太久走过头。
   · 卡边缘/推不动：walk 连续 3 次画面变化<1.8% 还没动 → 别再推，点一下跳跃键跳下去：YOLO 有 jump 就 tap_target(jump)；没看到 jump 就 tap tx=0.83, ty=0.72；跳完再看画面继续。
6. 画面状态是 menu/chat（面板挡着）→ 先 close_ui 或 tap 空白处关掉。
7. "最近聊天"里的话大概率就是对你说的：出现"到我这里来 / 过来 / 来我这边 / 跟着我 / 来X"等 → 就是叫你走过去：
   立刻朝那个玩家/方向走——用 walk 的 side 调方向（玩家在右用正 side、在左用负 side），偏得厉害最多先 turn 一次，然后 walk 靠近；
   走到画面里他占很大/出现互动 → stop。不要只 turn 观察，也不要"等待新指令"。确实没人叫你时，没有新话就 wait。
   · 别人只是应了一声（"好哦/嗯/好的/收到"）或没叫你做事 → **不要自设"往前走找建筑/探索"之类的目标乱走**：
     原地 wait（或 stop）。只有明确指令（去X图/到我这来/牵手/点亮…）才行动。
9. 聊天出现「牵我/牵手/拉我/牵上」→ **先 manual 查一次（text=牵手）再动作**，不许凭自己猜步骤乱点；
   而且对方就在你身边/画面里 = 目标就在眼前，**不要到处走找**。
10. 底部弹「是否离开家园…/退出游戏…」确认框 = 踩进传送门了 → 别用 close_ui，用 tap 点它的「取消/✕」，再退开门口。
【指令触发词 → 先按对应说明做（命中时说明书会自动塞在本段上方）】
· 跑图 / 刷图 / 带跑 / 跑全图 / 牵我跑图 →《跑图》联动（已附《认门》《进门》《点亮》《牵手》）：有人喊牵我先按《牵手》牵上 → 找门进图 → YOLO **candle**(烛火) 走过去、有 **light**(点火键) 就 tap_target(light)、没 light=已点着 → 原地转视角扫一圈，整圈没 candle 就 stop
· 牵我 / 牵手 / 拉我 / 牵上 / 牵你 →《牵手》：对方就在身边/画面里，别走；先点他（YOLO 出 friend_tree=好友树已开；弹「举报」面板=点错成小黑了→点面板右上角 ✕ 关掉重新找对人）→ 好友树最下行最左牵手 → 点空白关好友树
· 收季蜡 / 季蜡 / 季节蜡烛 / 黄蜡烛 →《收季蜡》：**只点左上角区域的黄色蜡烛图标**（UI；YOLO 类 season_candle=季蜡数量 → 有框就 tap_target(season_candle)），其它地方都不是，不要走过去
· 收蜡烛 / 收白蜡 / 白蜡 / 烛火 / 收烛火 →《收蜡烛》：**只点左上角区域的白色蜡烛图标**（UI；YOLO 类 white_candle=白蜡数量 → 有框就 tap_target(white_candle)；candle 是场景蜡烛别点），其它地方都不是
· 收红蜡 / 红蜡 / 红蜡烛 / 红烛 →《收红蜡》：**只点左上角区域的红色蜡烛图标**（黄=季蜡 白=白蜡 红=红蜡，别点错色），其它地方都不是
· 收爱心 / 爱心 / 收心 / 心火 / 心形 →《收爱心》：**只点左上角区域的爱心（心形）图标**，其它地方都不是，不要走
· 点亮 / 点火 / 点蜡烛（场景里地上/烛台的蜡烛）→《点亮/点火》：走近蜡烛出现"手"键再 interact——这跟"收蜡烛(左上角UI图标)"是两回事，别混！
· 回遇境 / 回家 / 回大厅 → 直接用 home
· 去X / 进X（云野·雨林·霞谷·墓土·禁阁·晨岛·云巢）→《认门》+《进门》：按 YOLO gate_* 类名 + 门牌文字认门 → enter → 硬判据门数<2
· 收 UI 图标类（收季蜡/收白蜡）一律是 tap 屏幕 UI，不是 walk 去追场景里的蜡烛；YOLO 有 season_candle/white_candle 框就直接 tap_target 点框中心（最准），不确定点多少次就点一下看变化。
8. action 必须严格用上面 11 个英文词（写错/写中文会被当成 wait，这一步就白费了）。
9. 不要原地转圈：连续两轮 turn 后目标还在同侧/画面没变 → 别继续转，改成 walk 用 side 靠过去；
   没有明确指令、也没目标可做时 → 直接 stop（不要为了"观察"连发 turn_l/turn_r）。
""".trimIndent()

    private fun buildCtx(step: Int, tsum: String, gateCnt: Int, interact: Boolean, chat: String,
                         hist: List<Hist>, diff: Float, stalls: Int, idle: Boolean): String = buildString {
        append("第 ${step} 步。")
        append("当前目标：「${goal.ifBlank { "（无，按对话自行判断）" }}」\n")
        if (planSteps.isNotEmpty()) {
            append("计划：")
            for (i in planSteps.indices) append("${if (i < planIdx) "✓" else if (i == planIdx) "→" else "○"}${planSteps[i]}${if (i < planSteps.size - 1) " → " else ""}")
            append("（当前第 ${minOf(planIdx + 1, planSteps.size)}/${planSteps.size} 步）\n")
        }
        append("上一步执行回执：$lastAck\n")
        if (routeNote.isNotBlank()) append("【跑图进行中｜流程｜按它做】\n$routeNote\n")
        if (manualNote.isNotBlank()) append("【说明书摘录｜按它做】\n$manualNote\n")
        append("画面状态（分类器）：$screenState${if (screenState == "menu" || screenState == "chat") "｜面板/菜单开着 → 先 close_ui 或 tap 点空白关掉再做事" else ""}\n")
        if (notes.isNotEmpty()) {
            append("长期便签（你以前记的）：\n")
            for (n in notes.takeLast(6)) append("  · $n\n")
        }
        append("客观结果：遇境门数=$gateCnt，交互手键=${if (interact) "有" else "无"}\n")
        if (idle) append("【当前没有新对话 → 静默观察模式：除非画面里明显有该做的事（有人对你说话/目标就在眼前/界面挡着），否则 action 用 wait，别自己乱走】")
        append("\n")
        append("YOLO 检测（**能定位就信它**：类名 / cx=0最左..100最右 / h=占画面高越大越近 / conf%）：${tsum.ifBlank { "无" }}\n")
        append("最近聊天（别人刚对你说的话，大概率就是在叫你——请认真读并照它行动）：${chat.ifBlank { "（没有）" }.take(200)}\n")
        if (hist.isNotEmpty()) {
            append("最近历史：\n")
            for (h in hist.takeLast(HIST_MAX)) {
                append("  #${h.step} 说「${h.say.take(30)}」 做=${h.action} 画面变化=${if (h.diff < 0) "首帧" else "%.1f%%".format(h.diff * 100)}\n")
            }
        }
        if (diff >= 0f) append("上一轮之后画面变化=${"%.1f%%".format(diff * 100)}${if (diff < STALL_DIFF) "（几乎没变=上一步很可能没生效，禁止重复同一动作；若是在往前走卡住 → 点跳跃键跳：tap_target(jump)，没 jump 就 tap 0.83,0.72）" else ""}\n")
        if (stalls >= 2) append("!! 已连续 ${stalls} 次同方向动作无效：往前走卡住/在边缘 → 先点跳跃键（tap_target(jump)；没 jump 就 tap 0.83,0.72）跳下去；否则换 turn 或反方向 side\n")
        append("只输出 JSON。")
    }

    private class StreamRes(val content: String, val rcChunks: Int, val rcChars: Int, val earlyCut: Boolean, val usage: String, val rTok: Int, val rcText: String = "")

    /** 2026-12-19 流式 + 早掐：SSE 逐块收 reasoning_content/content；思考增量（≈tok）达 cutoff 且正文还没开始 → 主动断开 */
    private fun askModelStream(url: String, bodyStr: String, key: String, cutoff: Int): StreamRes {
        val u = URL(url)
        val conn = u.openConnection() as java.net.HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $key")
        try { Http.applyTls(conn, u) } catch (_: Throwable) {}
        val sb = StringBuilder()
        val rcSb = StringBuilder()
        var rcChunks = 0
        var rcChars = 0
        var earlyCut = false
        var usage: JSONObject? = null
        try {
            conn.outputStream.use { it.write(bodyStr.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code != 200) {
                val err = try { conn.errorStream?.bufferedReader()?.use { it.readText().take(160) } } catch (_: Throwable) { null }
                Logx.i("大脑：流式请求 HTTP $code ${err ?: ""}")
                return StreamRes("", 0, 0, false, "HTTP$code", -1)
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val o = try { JSONObject(data) } catch (_: Throwable) { continue }
                    o.optJSONObject("usage")?.let { usage = it }
                    val delta = o.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    if (delta != null) {
                        val rc = if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content")
                        if (rc.isNotEmpty() && rc != "null") { rcChunks++; rcChars += rc.length; if (rcSb.length < 6000) rcSb.append(rc) }
                        val ct = if (delta.isNull("content")) "" else delta.optString("content")
                        if (ct.isNotEmpty() && ct != "null") sb.append(ct)
                    }
                    if (sb.isEmpty() && rcChunks >= cutoff) { earlyCut = true; break }
                }
            }
        } finally { try { conn.disconnect() } catch (_: Throwable) {} }
        val rTok = usage?.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens", -1) ?: -1
        return StreamRes(sb.toString(), rcChunks, rcChars, earlyCut, usage?.toString()?.take(200) ?: "-", rTok, rcSb.toString())
    }

    private fun askModel(bmp: Bitmap, step: Int, tsum: String, gateCnt: Int, interact: Boolean, chat: String,
                         hist: List<Hist>, diff: Float, stalls: Int, idle: Boolean, strict: Boolean): String? {
        val base = DeepSeekClient.llmBase()
        val url = base.trimEnd('/') + "/chat/completions"
        val model = DeepSeekClient.llmModel(false)
        val baseCtx = buildCtx(step, tsum, gateCnt, interact, chat, hist, diff, stalls, idle) +
                "\n【注意】不要纠结：你一共只有 ${MAX_TOKENS} token（思考+JSON 一起算）。犹豫超过两三句就直接按最可能的一个做，做错下一步还能改；想太久=JSON 没输出=这步白做。" +
                if (strict) "\n（上一次回复无法解析。这次只能输出纯 JSON，一个字符都不要多。）" else ""
        val imgB64 = encodeJpeg(bmp)
        fun makeBody(ctxText: String, lowEffort: Boolean): JSONObject {
            val content = JSONArray()
                .put(JSONObject().put("type", "text").put("text", ctxText))
                .put(JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$imgB64")))
            val body = JSONObject()
                .put("model", model)
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYS))
                    .put(JSONObject().put("role", "user").put("content", content)))
                .put("max_tokens", MAX_TOKENS).put("temperature", 0.2).put("stream", true)
            // 2026-12-19 兼容加固：stream_options.include_usage 只给 DeepSeek/OpenAI 发（仅日志取 usage 用）；
            //   其他厂商/自定义中转可能不认这个字段而直接 400。没有它也不影响早掐（按 reasoning 增量块计数）。
            if (base.contains("deepseek") || base.contains("openai")) {
                body.put("stream_options", JSONObject().put("include_usage", true))
            }
            try {
                DeepSeekClient.applyOpenAIReasoningCompat(body, base, model)
                // 2026-12-15 用户：之前把思考关了（沿用视觉定位器"找框要快"的省时配置）+ 320 token →
                //   等于不让它想，做出来都是"等待新指令"这种笨决策。
                //   现在：默认**让模型带思考**（Config.agentThinkEnabled），只有用户关掉才发关闭参数。
                // 2026-12-19 兼容加固：各家用各自的参数（thinking对象 / enable_thinking / reasoning_effort）；
                //   不认识的路由(NONE)一个参数都不发，宁可少想不了也不能 400；早掐重问的“降思考”同此映射。
                if (!Config.agentThinkEnabled) {
                    // 用户关了「让模型思考」→ 各家关思考参数（DeepSeek 等 thinking 对象；千问 enable_thinking；K3/GPT reasoning_effort low；未知不发）
                    when (Config.thinkingMode(base, model)) {
                        Config.ThinkingMode.THINKING_OBJ -> body.put("thinking", JSONObject().put("type", "disabled"))
                        Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
                        Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "low")
                        Config.ThinkingMode.NONE -> { /* 不支持/未知：不发参数，保证能请求成功 */ }
                    }
                } else if (lowEffort) {
                    // 早掐续想重问的“降思考”：DeepSeek 用官方 reasoning_effort low（实测）；其它家发它自己认识的低思考/关思考参数
                    when (Config.thinkingMode(base, model)) {
                        Config.ThinkingMode.THINKING_OBJ -> {
                            if (base.contains("deepseek")) body.put("reasoning_effort", "low")
                            else body.put("thinking", JSONObject().put("type", "disabled"))
                        }
                        Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
                        Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "low")
                        Config.ThinkingMode.NONE -> { /* 未知：不发参数，保持正常请求 */ }
                    }
                }
            } catch (_: Throwable) {}
            return body
        }
        return try {
            val t0 = android.os.SystemClock.elapsedRealtime()
            var r = askModelStream(url, makeBody(baseCtx, false).toString(), DeepSeekClient.llmKey(), THINK_CUT_CHUNKS)
            Logx.i("大脑：VLM 返回${if (strict) "·重问" else ""} 耗时=${android.os.SystemClock.elapsedRealtime() - t0}ms 思考=${if (r.rTok >= 0) "${r.rTok}tok" else "≈${r.rcChunks}tok"}/${r.rcChars}字${if (r.earlyCut) " →早掐" else ""} usage=${r.usage}")
            if (r.earlyCut) {
                // 2026-12-19 用户：早掐 = 让它快点收尾，不是丢掉重想 → 把它已想到的续想带进重问，叫它接着收尾
                val partial = r.rcText.takeLast(3000)
                Logx.i("大脑#$step：思考超 ${THINK_CUT_CHUNKS} 还没出正文 → 掐断，带续想(${partial.length}字)催它直接收尾")
                val t1 = android.os.SystemClock.elapsedRealtime()
                val retryCtx = baseCtx + "\n【续想｜接着上面已经想到的，别再展开】\n" + partial +
                        "\n【立刻收尾】上面是你刚才的思考（被截断了）。接着它直接给结论：不要重新推理、不要复盘，直接输出一行 JSON 动作。"
                r = askModelStream(url, makeBody(retryCtx, true).toString(), DeepSeekClient.llmKey(), THINK_CUT_RETRY)
                Logx.i("大脑：VLM 重问(续想·low) 耗时=${android.os.SystemClock.elapsedRealtime() - t1}ms 思考=${if (r.rTok >= 0) "${r.rTok}tok" else "≈${r.rcChunks}tok"}/${r.rcChars}字${if (r.earlyCut) " →又掐" else ""} usage=${r.usage}")
            }
            r.content.trim().ifBlank { null }
        } catch (e: Throwable) {
            Logx.i("大脑：模型请求失败 ${e.message?.take(40)}"); null
        }
    }

    private fun parse(raw: String): Cmd? {
        val a = raw.indexOf('{'); val b = raw.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return try {
            val j = JSONObject(raw.substring(a, b + 1))
            val rawAct = j.optString("action").lowercase().trim()
            // 动作名归一化（用户 12-15：保证模型"想用的工具"真能落到执行）：中文/别名/大小写 → 标准 11 词
            val normAct = when (rawAct) {
                "move", "go", "forward", "走", "前进", "走路", "向前" -> "walk"
                "turn_left", "left", "左转", "向左转" -> "turn_l"
                "turn_right", "right", "右转", "向右转" -> "turn_r"
                "click", "点", "点击" -> "tap"
                "tap_target", "点目标", "点框", "框选点" -> "tap_target"
                "互动", "交互", "牵手" -> "interact"
                "进门", "进图", "穿门" -> "enter"
                "回遇境", "回家", "home_skill" -> "home"
                "关面板", "关闭界面", "关闭面板" -> "close_ui"
                "记住", "记", "便签" -> "remember"
                "等", "等待", "观察", "不动" -> "wait"
                "停", "停止", "完成", "done", "finish" -> "stop"
                else -> rawAct
            }
            val act = if (normAct in setOf("walk", "turn_l", "turn_r", "tap", "tap_target", "interact", "enter", "home", "close_ui", "manual", "remember", "wait", "stop")) normAct
                      else { Logx.i("大脑：模型给了未知动作「$rawAct」→ 当 wait"); "wait" }
            Cmd(j.optString("say").take(80), act,
                j.optDouble("side", 0.0).toFloat().coerceIn(-1f, 1f),
                j.optInt("fwd_ms", 500).coerceIn(200, 700),     // 单次推 ≤0.7s：小步多轮，防"看着像一直按着"、防走过头
                j.optDouble("tx", -1.0).toFloat(), j.optDouble("ty", -1.0).toFloat(),
                j.optInt("ms", 300).coerceIn(50, 800),
                j.optString("goal"), j.optString("text"),
                j.optString("target").trim(),
                (j.optJSONArray("plan")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotBlank() } } ?: emptyList()))
        } catch (_: Throwable) { null }
    }

    // ---------------------------------------------------------------- 执行

    private fun execute(svc: SkyAccessibilityService, targets: List<Target>, c: Cmd, now: Long): String {
        val w = Screen.gameWidth; val h = Screen.gameHeight; val R = w * 0.10f
        val ax = w * 0.18f; val ay = h * 0.72f
        return when (c.action) {
            "walk" -> {
                svc.dragHold(ax, ay, ax + c.side * R * 0.9f, ay - R * (0.95f - 0.30f * kotlin.math.abs(c.side)), 90, c.fwdMs.toLong())
                "walk side=${"%.2f".format(c.side)} ${c.fwdMs}ms 已推"
            }
            "turn_l" -> { svc.dragHold(w * 0.55f, h * 0.12f, w * 0.55f - w * 0.06f, h * 0.12f, 80, 260); "turn_l 已转" }
            "turn_r" -> { svc.dragHold(w * 0.55f, h * 0.12f, w * 0.55f + w * 0.06f, h * 0.12f, 80, 260); "turn_r 已转" }
            "tap" -> if (c.tx in 0.02f..0.98f && c.ty in 0.02f..0.98f) {
                svc.tap(w * c.tx, h * c.ty, c.ms.toLong()); "tap(${"%.2f".format(c.tx)},${"%.2f".format(c.ty)}) 已点"
            } else { Logx.i("大脑：tap 坐标越界 (${c.tx},${c.ty}) → 不点"); "tap 越界未点" }
            "tap_target" -> {
                if (c.target.isBlank()) { Logx.i("大脑：tap_target 没给 target"); "tap_target 没给 target" }
                else {
                    val tt = targets.filter { it.name == c.target || it.name.startsWith(c.target) }.maxByOrNull { it.conf }
                    if (tt != null) {
                        svc.tap(w * tt.p.x / 1000f, h * tt.p.y / 1000f, 90)
                        Logx.i("大脑：按检测框点 ${tt.name} (${tt.p.x},${tt.p.y}) conf=${"%.0f".format(tt.conf * 100)}%")
                        "按框点 ${tt.name} 已点"
                    } else { Logx.i("大脑：tap_target 画面里没有 ${c.target}"); "tap_target 没找到 ${c.target}" }
                }
            }
            "interact" -> {
                val t = targets.filter { it.name == "interact" || it.name == "hold_interact" || it.name == "sit_interact" }.maxByOrNull { it.conf }
                if (t != null) { svc.tap(w * t.p.x / 1000f, h * t.p.y / 1000f, 90); "interact 手键已点" }
                else { Logx.i("大脑：想 interact 但画面里没有手的交互键 → 这次没点到"); "interact 没看到手键" }
            }
            "enter" -> {
                // 只在"站在遇境门前（门数≥2）"才挂硬判据；别的图里 enter 没有意义，不挂
                val gc = targets.count { it.name.startsWith("gate_") }
                if (gc >= 2) { pendingHard = "enter"; pendingHardTs = now } else Logx.i("大脑：enter 时门数=$gc（不在遇境门前）→ 不挂硬判据")
                for (k in 0 until 2) {
                    svc.dragHold(ax, ay, ax, ay - R * 0.95f, 80, 900)
                    try { Thread.sleep(650) } catch (_: InterruptedException) {}
                }
                "enter 直推 2 拍（待硬判据：门数<2）"
            }
            "home" -> {
                if (now - lastHomeTs < HOME_CD_MS) { Logx.i("大脑：home 冷却中 → 本轮不动"); "home 冷却中未执行" }
                else {
                    lastHomeTs = now
                    try {
                        val m = HomeSkill.runSync(); Logx.i("大脑：home → $m"); addNote("回遇境结果：$m"); routeNote = ""; manualNote = ""
                        if (m.startsWith("已回")) { pendingHard = "home"; pendingHardTs = now }
                        else if (m.startsWith("已在")) Logx.i("大脑：home 确认已在遇境 → 无需判据")
                        "home：$m"
                    } catch (e: Throwable) { Logx.i("大脑：home 失败 ${e.message}"); "home 失败" }
                }
            }
            "remember" -> if (c.text.isNotBlank()) { addNote(c.text.take(80)); "remember 已记" } else "remember 没给文字"
            "manual" -> {
                val r = SkyManual.lookup(c.text)
                manualNote = r ?: ""
                if (r != null) "manual 已查「${c.text}」→ 说明书摘录已放进下轮上下文（按它做）"
                else "manual 没查到「${c.text}」→ 可查：${SkyManual.catalog()}"
            }
            "close_ui" -> {
                svc.tap(w * 0.58f, h * 0.10f, 60)
                try { Thread.sleep(450) } catch (_: InterruptedException) {}
                svc.tap(w * 0.30f, h * 0.10f, 60)
                "close_ui 点了两处空白"
            }
            "stop" -> { pausedByStop = true; activeUntil = 0L; activeSince = 0L; routeNote = ""; manualNote = ""; "stop 已停" }
            else -> "wait"
        }
    }

    // ---------------------------------------------------------------- 小工具

    private val CHAT_NOISE = listOf("点击", "是否离开", "继续您在", "任务现已开启", "已成功启动", "启动啦",
        "DeepSeek", "上线了", "下线了", "长按角色", "引导你前往", "迷路时", "神殿将引导",
        "每日任务", "已完成", "点燃20", "燃20根", "领取", "奖励")
    private val GATE_LABELS = listOf("晨岛", "云野", "雨林", "云巢", "霞谷", "墓土", "禁阁", "伊甸", "遇境")
    private val ACK_WORDS = setOf("好哦","好的","好呀","好","哦","哦哦","嗯","嗯嗯","收到","知道了","行","可以","对","是的",
        "ok","OK","Ok","哈哈","呵呵","嗯呐","好嘛","行吧","好吧","没问题")
    private fun cleanChat(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.split(" ").map { it.trim() }.filter { s ->
            val bare = s.trim { it in "，。！？!?,.;；…~～ " }
            s.length >= 2 &&
                bare !in ACK_WORDS &&                        // 2026-12-15：纯应答（"好哦"）曾唤醒模型自设"探索"目标乱走
                CHAT_NOISE.none { s.contains(it) } &&
                GATE_LABELS.none { s == it || s == it + "门" }
        }.joinToString(" ")
    }

    /** 32x18 灰度指纹 */
    private fun thumb(bmp: Bitmap): ByteArray {
        val s = Bitmap.createScaledBitmap(bmp, 32, 18, true)
        val px = IntArray(32 * 18)
        s.getPixels(px, 0, 32, 0, 0, 32, 18)
        if (s !== bmp) s.recycle()
        val out = ByteArray(px.size)
        for (i in px.indices) {
            val p = px[i]
            val g = (((p shr 16) and 0xff) + ((p shr 8) and 0xff) + (p and 0xff)) / 3
            out[i] = (g / 16).toByte()
        }
        return out
    }

    /** 画面变化率（0..1）：平均绝对差 / 16 */
    private fun diff(a: ByteArray, b: ByteArray): Float {
        if (a.size != b.size) return 1f
        var s = 0
        for (i in a.indices) s += kotlin.math.abs(a[i].toInt() - b[i].toInt())
        return (s.toFloat() / a.size / 16f).coerceIn(0f, 1f)
    }

    private fun summarizeTargets(ts: List<Target>): String = buildString {
        val skip = setOf("joystick", "settings", "wing_count")   // 2026-12-19：jump 不再隐藏——卡边缘时要靠它定位跳跃键
        val ord = listOf("gate_", "interact", "hold_interact", "sit_interact", "light", "jump", "player_", "candle", "white_candle", "season_candle", "bench", "stone")   // 跑图：light=点火键 优先露出（以前排 99 会被 take(10) 截掉）
        val list = ts.filter { it.name !in skip }
            .sortedBy { t -> ord.indexOfFirst { t.name.startsWith(it) }.let { if (it < 0) 99 else it } }
        for ((i, t) in list.take(10).withIndex()) {
            if (i > 0) append("，")
            append(t.name).append("(cx").append(String.format("%.0f", t.p.x / 10f)).append(" h").append(t.h / 10)
                .append(" ").append(String.format("%.0f", t.conf * 100)).append("%)")
        }
    }

    private fun loadHistory() {
        try {
            val ctx = SkyAccessibilityService.instance ?: return
            val dir = (try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null }) ?: ctx.filesDir
            val f = java.io.File(dir, "agent_history.jsonl")
            if (!f.exists()) return
            val lines = f.readLines().filter { it.isNotBlank() }.takeLast(HIST_MAX)
            for (ln in lines) {
                try {
                    val j = JSONObject(ln)
                    hist.addLast(Hist(j.optInt("step"), j.optString("say"), j.optString("act"), j.optDouble("diff", -1.0).toFloat()))
                } catch (_: Throwable) {}
            }
            stepNo = hist.maxOfOrNull { it.step } ?: 0
            Logx.i("大脑：恢复历史 ${hist.size} 步（上次到 #$stepNo）")
        } catch (_: Throwable) {}
    }

    private fun stateDir(): java.io.File? {
        val ctx = SkyAccessibilityService.instance ?: return null
        return (try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null }) ?: ctx.filesDir
    }
    private fun saveGoal() { try { stateDir()?.let { java.io.File(it, "agent_goal.txt").writeText(goal) } } catch (_: Throwable) {} }
    private fun savePlan() {
        try { stateDir()?.let { d -> java.io.File(d, "agent_plan.json").writeText(
            JSONObject().put("goal", goal).put("idx", planIdx).put("steps", JSONArray(planSteps)).toString()) } } catch (_: Throwable) {}
    }
    /** 硬判据过关 → 找到对应的那一步（"进门"找含 进/穿/enter 的步；"回遇境"找含 遇境/回/home 的步）打勾；全部完成 → 清目标 */
    private fun hardAdvance(what: String) {
        Logx.ok("硬判据：$what 成功（客观条件满足）")
        if (planIdx >= planSteps.size) return
        val keys = when {
            what.startsWith("进门") -> listOf("进", "穿", "enter")
            what.startsWith("回遇境") -> listOf("遇境", "回", "home")
            else -> emptyList()
        }
        // 从当前步往后找到第一个匹配含义的步（修：enter 硬判据曾打在"第1步 朝门走过去"上，应为"进门"那步）
        var idx = planIdx
        for (i in planIdx until planSteps.size) if (keys.any { planSteps[i].contains(it) }) { idx = i; break }
        Logx.ok("计划：✓ 第 ${idx + 1}/${planSteps.size} 步 ${planSteps[idx]}（硬判据）")
        planIdx = idx + 1; savePlan()
        if (planIdx >= planSteps.size) {
            if (Config.agentFreeExplore || routeNote.isNotBlank()) {
                // 「自由探索」开（2026-12-19 用户）：完成不停，像 v690 之前那样由模型自己定下一步
                // 2026-12-19 跑图联动：进图阶段计划走完也不算整件事结束（后面还要找烛火逐片扫），由模型自己 stop
                Logx.ok("计划：全部步骤完成（硬判据）→ ${if (routeNote.isNotBlank()) "跑图流程中：不停，继续下一步" else "自由探索开：不停，继续自己走"}")
                goal = ""; saveGoal()
            } else {
                Logx.ok("计划：全部步骤完成（硬判据）→ 自动停，等新对话")
                goal = ""; planSteps.clear(); planIdx = 0; saveGoal(); savePlan()
                pausedByStop = true; activeUntil = 0L; activeSince = 0L   // 完成即停，不再自己编新目标接着走
            }
        }
    }
    private fun loadNotesOnly() {
        try {
            val n = stateDir()?.let { java.io.File(it, "agent_notes.jsonl") } ?: return
            if (n.exists()) for (ln in n.readLines().filter { it.isNotBlank() }.takeLast(10)) notes.addLast(ln)
        } catch (_: Throwable) {}
    }
    private fun addNote(text: String) {
        val t = text.replace("\n", " ").replace("\"", "'").take(80)
        synchronized(notes) { notes.addLast(t); while (notes.size > 12) notes.removeFirst() }
        try { stateDir()?.let { java.io.File(it, "agent_notes.jsonl").appendText(t + "\n") } } catch (_: Throwable) {}
        Logx.i("大脑：记住「$t」")
    }

    private fun appendHist(step: Int, say: String, act: String, diff: Float) {
        synchronized(hist) {
            hist.addLast(Hist(step, say, act, diff))
            while (hist.size > HIST_MAX) hist.removeFirst()
        }
        try {                                              // 落盘一行（可复盘）
            val ctx = SkyAccessibilityService.instance ?: return
            val dir = (try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null }) ?: ctx.filesDir
            java.io.File(dir, "agent_history.jsonl").appendText(
                "{\"ts\":${System.currentTimeMillis()},\"step\":$step,\"say\":\"${say.replace("\"", "'").take(60)}\",\"act\":\"$act\",\"diff\":$diff}\n")
        } catch (_: Throwable) {}
    }

    private fun encodeJpeg(bmp: Bitmap): String {
        val scaled = if (bmp.width > ASK_W) {
            val h = (bmp.height.toFloat() * ASK_W / bmp.width).toInt().coerceAtLeast(8)
            Bitmap.createScaledBitmap(bmp, ASK_W, h, true)
        } else bmp
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos)
        if (scaled !== bmp) scaled.recycle()
        return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
    }
}
