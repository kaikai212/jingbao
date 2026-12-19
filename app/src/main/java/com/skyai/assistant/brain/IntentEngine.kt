package com.skyai.assistant.brain

import android.os.SystemClock
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.vision.Scene
import com.skyai.assistant.vision.Target

/**
 * 判断层：把「画面感知」翻译成「现在该干嘛」的意图。
 *
 * 用一套带优先级的规则引擎来判光遇的有效情境（可看清、可调、可扩展），
 * 尽量贴近真人的分寸感：不确定时安静挂机、不胡乱发言、不瞎走。
 *
 * 判断顺序（谁高谁先，越低越靠后）：
 *   陪聊 > 点火 > 牵手 > 坐下休息 > 跑图 > 陪伴 > 找蜡烛 > 挂机
 *
 * 光遇机制要点（写规则的依据）：
 *  - 地图门(YOLO 类名)：gate_isle=晨岛 gate_prairie=云野 gate_forest=雨林 gate_valley=霞谷
 *    gate_wasteland=墓土 gate_vault=禁阁 gate_eden=伊甸/暴风眼 gate_aviary=遇境(花鸟乡)
 *  - 小黑=未点火的玩家黑影(player_dark)，点火后=已点亮(player_lit)；
 *    没点火的小黑看不见聊天，所以只有出现"别人刚说话"或聊天面板开着时才算可聊。
 *  - 牵手交互=hold_interact；坐下= sit_interact / bench_stone / bench_wood / bench_other
 *  - 蜡烛=白蜡/季节蜡烛/烛火；聊天入口=左下角聊天气泡（点屏幕左下角才会显示）
 */
enum class Intent(val label: String, val desc: String) {
    CHAT("陪聊", "对方刚说话/聊天面板开着 → 回复"),
    LIGHT("点火", "附近有小黑(未点火玩家) → 去点亮"),
    HOLD("牵手", "出现牵手交互 → 接受/牵手"),
    REST("休息", "有椅子/坐下 → 坐下陪伴"),
    RUN("跑图", "正朝目标地图门 → 走向门"),
    ACCOMPANY("陪伴", "有已点亮玩家在附近 → 安静陪着"),
    COLLECT("找蜡烛", "附近有蜡烛 → 去点"),
    IDLE("挂机", "没情况 → 不动不说话")
}

object IntentEngine {

    // ---- 上下文状态：意图粘滞（防止识别抖动，避免"一帧跑图一帧挂机"） ----
    @Volatile private var lastIntent: Intent = Intent.IDLE
    @Volatile private var lastTarget: Target? = null
    @Volatile private var lastTs = 0L

    /** 玩家在画面中的近似位置（归一化 0..1）。光遇角色通常在画面中下。 */
    private const val PLAYER_X = 0.50f
    private const val PLAYER_Y = 0.62f

    /** 别人的对话气泡最多压住其他意图多久（毫秒），超时后让位给点火/跑图。 */
    private const val CHAT_GRACE_MS = 12_000L

    /** 对话气泡开始常驻的时刻；0=当前没有气泡。 */
    @Volatile private var chatBlockTs = 0L
    @Volatile private var chatGraceLogTs = 0L

    /** v8.19g296bk：气泡（或真人发言）已持续时长——供 AutoEngine「气泡挂起兜底」判定 */
    fun bubblePersistMs(): Long {
        // v8.19g296bm：脏值防护——chatBlockTs 残留旧值时会算出天文数字（01:08 实弹 56 年），
        // 直接误触发兜底。持续时长 >5 分钟视为残留，归零。
        if (chatBlockTs == 0L) return 0L
        val d = System.currentTimeMillis() - chatBlockTs
        return if (d in 0..300_000L) d else 0L
    }

    /** 地图门类名 → 中文地图名（判断层日志用） */
    private val GATE_NAMES = mapOf(
        "gate_isle" to "晨岛", "gate_prairie" to "云野", "gate_forest" to "雨林",
        "gate_valley" to "霞谷", "gate_wasteland" to "墓土", "gate_vault" to "禁阁",
        "gate_eden" to "伊甸(暴风眼)", "gate_aviary" to "遇境(花鸟乡)"
    )

    // ---- 跑图阶段状态：门可见=去门；门消失且超过缓冲=已进入新区域，转找新目标 ----
    @Volatile private var gateSeenTs = 0L
    @Volatile private var gateLostTs = 0L
    @Volatile private var enteredThroughGate = false

    // 陪聊空闲上限：进了陪聊后既没有新消息、自己也没真正发言，超过这个时间就退出。
    private const val CHAT_IDLE_MAX_MS = 25_000L

    /** 由 AutoEngine 在真正发出一条回复时调用，用于陪聊空闲判定 */
    fun noteReplySent() {
        lastReplyTs = SystemClock.elapsedRealtime()
    }

    @Volatile private var lastReplyTs = 0L
    @Volatile private var chatIdleStartTs = 0L
    @Volatile private var chatIdleLogTs = 0L

    // v8.18：有"新消息但还没回复"时禁止陪聊空闲退出——
    // 否则消息到达 → 空闲超时退出陪聊 → 聊天分支的门关上 → 消息永久吞掉（"早上好"实锤）
    @Volatile private var pendingFreshTexts: Set<String> = emptySet()

    /** AutoEngine 每轮把未回复的新消息传进来（用于抑制陪聊空闲退出） */
    fun notePendingFresh(texts: List<String>) {
        val set = texts.toSet()
        val changed = set != pendingFreshTexts
        pendingFreshTexts = set
        // v8.19g131 日志整改：原来只要队列非空就**每轮**打一遍——用户日志里
        // 「待回消息 1 条（陪聊保持）：[直的假的]」连刷 13 轮，把真正的失败原因淹了。
        // 改为「内容变化才打」：条数或内容一变立刻打（不丢信息），重复的不再刷屏。
        if (texts.isNotEmpty() && changed) Logx.ai(" 待回消息 ${texts.size} 条（陪聊保持）：${texts.take(2)}")
    }

    // 陪伴是"站着不动"的意图，必须有上限：陪太久就转去做别的事。
    // 否则机器人会一直杵在原地（真机实测：陪伴持续 25 秒以上仍在原地，用户反馈"进门后站着不动"）。
    @Volatile private var accompanyStartTs = 0L
    private val ACCOMPANY_MAX_MS = 20000L

    /** 采纳陪伴前的统一入口：超时就让位（返回 null 由调用方继续判别的意图）。 */
    private fun accompany(t: Target, now: Long): Pair<Intent, Target?>? {
        if (accompanyStartTs == 0L) accompanyStartTs = now
        val over = now - accompanyStartTs >= ACCOMPANY_MAX_MS
        if (over) {
            Logx.ai(" 陪伴已 ${(now - accompanyStartTs) / 1000}s，让位给其它意图")
            return null
        }
        return Intent.ACCOMPANY to t
    }

    /** 判断当前意图，返回 (意图, 要面向/去靠近的目标元素)。带粘滞。 */
    fun decide(scene: Scene, autoRun: Boolean): Pair<Intent, Target?> {
        // v8.18b：有待回消息时强制保持陪聊——气泡消失后其他意图（点火/跑图）不得抢占，
        // 否则聊天分支门关上，待回消息冻死（"你好"被点火抢走实锤）
        if (pendingFreshTexts.isNotEmpty()) return Intent.CHAT to null
        val now = SystemClock.elapsedRealtime()
        val (raw, rawTarget) = rawDecide(scene, autoRun)
        val rawPri = priority(raw)
        val curPri = priority(lastIntent)

        // 粘滞规则：
        //  - 陪聊/点火/牵手属于"即时强意图"，一旦出现立即切换（可打断跑图）；
        //  - 跑图/找蜡烛/陪伴这类"任务意图"刚切过去不到 2.5s 时不往下跳，
        //    避免某帧目标没检出就瞬间退回挂机，造成"一走一停"；
        //  - 新意图优先级更低且刚切换过 → 先稳住当前意图。
        val accepted = when {
            raw == Intent.CHAT || raw == Intent.LIGHT || raw == Intent.HOLD -> true
            rawPri > curPri -> true
            now - lastTs < 2500 -> false
            else -> true
        }
        val intent = if (accepted) raw else lastIntent
        val target = if (accepted) rawTarget else lastTarget
        // 陪伴计时只在真正处于陪伴时累计；切走就清零，下次再遇到人重新计时
        if (intent != Intent.ACCOMPANY) accompanyStartTs = 0L
        lastIntent = intent
        lastTarget = target
        lastTs = now
        return intent to target
    }

    private fun priority(i: Intent): Int = when (i) {
        Intent.CHAT -> 8
        Intent.LIGHT -> 7
        Intent.HOLD -> 6
        Intent.REST -> 5
        Intent.RUN -> 4
        Intent.ACCOMPANY -> 3
        Intent.COLLECT -> 2
        Intent.IDLE -> 1
    }

    /** 不带粘滞的逐帧判定。 */
    private fun rawDecide(scene: Scene, autoRun: Boolean): Pair<Intent, Target?> {
        val targets = scene.targets
        val now = SystemClock.elapsedRealtime()
        val gate = pickGate(targets)

        // 维护“是否已经穿过/进入新区域”的阶段。
        // 不能永远以“看到门”为目标：穿过门后门自然消失，目标必须切换到新地图里的蜡烛/交互/玩家。
        if (gate != null) {
            gateSeenTs = now
            gateLostTs = 0L
            enteredThroughGate = false
        } else if (gateSeenTs != 0L && gateLostTs == 0L) {
            gateLostTs = now
        }

        // ① 陪聊（最高优先），分两档：
        //    - 强信号：聊天面板真的开着（输入框/发送键）→ 一直陪聊，不打断
        //    - 弱信号：只是画面里有别人的对话气泡 → 只在前 CHAT_GRACE_MS 内尝试陪聊
        //    为什么要给弱信号加超时：别人在旁边持续聊天时气泡常驻，
        //    若无限期判陪聊，机器人会一直站着不动，点火/牵手/跑图全被压住
        //    （真机实测踩到：小黑就在旁边 95% 置信，却因为旁边有人聊天而完全不动）。
        val panelOpen = scene.inputBox != null || scene.sendButton != null ||
            targets.any { it.name == "input" || it.name == "send" }
        // 有人说话 = OCR 抓到非 UI 文本。这是最硬的陪聊信号，不能只依赖 YOLO 是否检出气泡
        // （修"别人明明在说话，机器人却因为没检出气泡图标而一直不回"）。
        // 常驻人名（玩家头顶昵称）不算"有人说话"。
        val hasRealText = scene.messages.any {
            it.text.trim().length >= 2 && !isOwnOrUi(it.text) && !NameLearner.isName(it.text)
        }
        // 陪聊空闲超时：不管气泡/面板是真是假，只要「自己没说话、也没有新消息」太久，
        // 就退出陪聊。否则一次误检（把石像/建筑认成输入框）就能让它一直杵着陪聊。
        val chatEvidence = panelOpen || hasRealText ||
            targets.any { it.name == "bubble" || it.name == "chat_text" }
        if (!chatEvidence) {
            chatBlockTs = 0L
            chatIdleStartTs = 0L
        } else {
            if (chatIdleStartTs == 0L) chatIdleStartTs = now
            val idleFor = now - chatIdleStartTs
            // replyTs 由 AutoEngine 在真正发出回复时刷新；迟迟没有实际交流就退出
            val sinceReply = if (lastReplyTs == 0L) idleFor else now - lastReplyTs
            val idle = minOf(idleFor, sinceReply)
            if (idle > CHAT_IDLE_MAX_MS && pendingFreshTexts.isEmpty()) {
                android.util.Log.d("OcrBench", "[陪聊退出] 空闲=${idle / 1000}s pending=${pendingFreshTexts.size}")
                // v8.18：有未回复的新消息时不退出陪聊——退出=门关上=消息冻死
                if (now - chatIdleLogTs > 5000) {
                    chatIdleLogTs = now
                    Logx.ai(" 陪聊空闲 ${idle / 1000}s（没人说话、自己也没发言），退出陪聊让位")
                }
                chatBlockTs = 0L
                // 落到后面的意图判定，不再返回 CHAT
            } else if (panelOpen) {
                chatBlockTs = 0L
                return Intent.CHAT to null
            }
        }
        val hasBubble = targets.any { it.name == "bubble" || it.name == "chat_text" }
        // OCR 抓到真人说话 = 立即陪聊（不等待气泡图标，气泡往往一闪而过 YOLO 抓不住）
        if (hasRealText) {
            if (chatBlockTs == 0L) chatBlockTs = now
            if (now - chatBlockTs < CHAT_GRACE_MS) {
                return Intent.CHAT to null
            }
        } else if (hasBubble) {
            if (chatBlockTs == 0L) chatBlockTs = now
            if (now - chatBlockTs < CHAT_GRACE_MS) {
                return Intent.CHAT to null
            }
            if (now - chatGraceLogTs > 5000) {
                chatGraceLogTs = now
                Logx.i(
                    " 别人的对话气泡已持续 ${(now - chatBlockTs) / 1000}s，" +
                        "不再压住点火/跑图（想让它陪聊请打开聊天面板）"
                )
            }
        } else {
            chatBlockTs = 0L
        }

        // ② 点火：只点「light 点火键」——小黑在附近但没出键 = 不主动走过去点亮
        //    （v8.17n：用户明确"没聊天/没指令就不该乱走"，主动走向小黑点亮是乱走来源）
        val lightButton = targets.asSequence().filter { it.name == "light" }
            .minByOrNull { distFromPlayer(it) }
        if (lightButton != null) return Intent.LIGHT to lightButton

        // ③ 牵手：出现牵手交互键 → 接受/牵手
        targets.asSequence().filter { it.name == "hold_interact" }
            .minByOrNull { distFromPlayer(it) }
            ?.let { return Intent.HOLD to it }

        // ④ 坐下/椅子：sit_interact 是真正按钮；椅子是靠近目标。
        targets.firstOrNull { it.name == "sit_interact" }?.let { return Intent.REST to it }
        targets.asSequence().filter {
            it.name == "sit_interact" || it.name == "bench_stone" ||
                it.name == "bench_wood" || it.name == "bench_other"
        }.minByOrNull { distFromPlayer(it) }?.let { return Intent.REST to it }

        // ⑤ 跑图/探索阶段：
        //    还没进门：走向可见门。
        //    门消失短暂缓冲：保持跑图，用探路兜底穿过过场。
        //    缓冲结束：宣布已进入新区域，优先找蜡烛/交互目标，不要继续找旧门。
        if (autoRun) {
            if (gate != null) {
                Logx.ai(" 判断层：地图门=${GATE_NAMES[gate.name] ?: gate.name}（${gate.name}），出发去跑图")
                return Intent.RUN to gate
            }

            val lostMs = if (gateLostTs == 0L) 0L else now - gateLostTs
            if (!enteredThroughGate && gateSeenTs != 0L && lostMs < 6000L) {
                // 门只是被过场/镜头挡住，短暂保持跑图。
                return Intent.RUN to null
            }
            if (gateSeenTs != 0L) {
                if (!enteredThroughGate) {
                    enteredThroughGate = true
                    Logx.ai(" 阶段切换：旧门已通过，进入新目标搜索（蜡烛/交互/玩家）")
                }

                // 新区域里，交互任务优先于普通收集。这里同样必须优先点火键。
                val areaDark = targets.asSequence().filter { it.name == "player_dark" }
                    .minByOrNull { distFromPlayer(it) }
                val areaLight = targets.asSequence().filter { it.name == "light" }
                    .minByOrNull { distFromPlayer(it) }
                if (areaDark != null) {
                    if (areaLight != null) return Intent.LIGHT to areaLight
                    if (distFromPlayer(areaDark) < 0.55f) return Intent.LIGHT to areaDark
                }
                targets.asSequence().filter { it.name == "hold_interact" }
                    .minByOrNull { distFromPlayer(it) }?.let { return Intent.HOLD to it }
                targets.asSequence().filter {
                    it.name == "sit_interact" || it.name == "bench_stone" ||
                        it.name == "bench_wood" || it.name == "bench_other"
                }.minByOrNull { distFromPlayer(it) }?.let { return Intent.REST to it }

                // 找蜡烛/烛火；当前没有可见蜡烛时，COLLECT 也允许 null，
                // 由行动层执行“探索找新目标”。
                targets.asSequence().filter {
                    it.name == "candle" || it.name == "white_candle" || it.name == "season_candle"
                }.minByOrNull { distFromPlayer(it) }?.let { return Intent.COLLECT to it }

                // 没有蜡烛但有已点亮玩家：安静陪着（有超时上限）。
                // 否则 COLLECT+null 会让行动层开始扇形探路，在人群里绕圈乱走。
                targets.asSequence().filter { it.name == "player_lit" }
                    .minByOrNull { distFromPlayer(it) }
                    ?.let { accompany(it, now)?.let { pair -> return pair } }

                return Intent.COLLECT to null
            }

            // 还没见过任何门：附近有值得停留的目标时不要乱走。
            // 否则扇形探路会不停拖摇杆，把小黑/蜡烛/同伴全走丢，看起来像无头乱窜
            // （真机实测：旁边两个 player_lit 91%/87% 也不陪，只顾绕圈探路）。
            val stay = targets.firstOrNull { it.name == "player_lit" || it.name == "player_dark" }
                ?: targets.firstOrNull { it.name == "light" || it.name.endsWith("candle") }
                ?: targets.firstOrNull {
                    it.name == "hold_interact" || it.name == "sit_interact" ||
                        it.name.startsWith("bench_")
                }
            if (stay != null) {
                when (stay.name) {
                    // 小黑(未点亮)不能聊天，陪着没意义 → 靠近去点火
                    "player_dark" -> {
                        Logx.ai(" 附近有小黑，停止探路：靠近去点火")
                        return Intent.LIGHT to stay
                    }
                    "player_lit" -> {
                        accompany(stay, now)?.let { pair ->
                            Logx.ai(" 附近有已点亮玩家，停止探路：陪伴")
                            return pair
                        }
                    }
                    else -> {
                        Logx.ai(" 附近有 ${stay.name}，停止探路：收集")
                        return Intent.COLLECT to stay
                    }
                }
            }
            // 确实什么都没有：保持找门。
            return Intent.RUN to null
        }

        // ⑥ 陪伴：有已点亮玩家在附近 → 安静陪着（不主动打扰、不主动贴近）
        targets.firstOrNull { it.name == "player_lit" }
            ?.let { accompany(it, now)?.let { pair -> return pair } }

        // ⑦ 找蜡烛：附近有白蜡/季节蜡烛/烛火 → 去收
        targets.asSequence().filter { it.name.endsWith("candle") }
            .minByOrNull { distFromPlayer(it) }?.let { return Intent.COLLECT to it }

        // ⑧ 兜底：挂机
        return Intent.IDLE to null
    }

    /** 该意图是否驱动角色移动（朝目标元素走）。 */
    fun isDriving(intent: Intent): Boolean =
        intent == Intent.RUN || intent == Intent.LIGHT ||
            intent == Intent.HOLD || intent == Intent.COLLECT ||
            intent == Intent.REST

    /** 该意图是否允许聊天发言（只有明确陪聊才回话）。 */
    fun canChat(intent: Intent): Boolean = intent == Intent.CHAT

    /**
     * 选目标门：优先用户设定的目标门；否则选**离角色最近**的那个。
     * 之前取列表里第一个（顺序随机）→ 会朝远处的门跑、跑偏。
     */
    private fun pickGate(targets: List<Target>): Target? =
        targets.firstOrNull { it.name == Config.targetGate }
            ?: targets.filter { it.name.startsWith("gate_") }
                .minByOrNull { distFromPlayer(it) }

    /** 玩家到目标的归一化屏幕距离（0..1 量级）。 */
    private fun distFromPlayer(t: Target): Float {
        val dx = t.p.x / 1000f - PLAYER_X
        val dy = t.p.y / 1000f - PLAYER_Y
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /** 是否是 UI 按钮词 / 单字残响（避免把按钮文字当成别人说话）。 */
    private fun isOwnOrUi(text: String): Boolean {
        val n = text.trim()
        if (n.isBlank() || n.length <= 1) return true
        if (UI_WORDS.contains(n)) return true
        return false
    }

    private val UI_WORDS = setOf(
        "设置", "返回", "确定", "取消", "关闭", "发送", "确认", "添加", "分享", "截图",
        "输入", "消息", "聊天", "好友", "任务", "商城", "动作", "表情", "冥想", "星盘",
        "邀请", "举报", "屏蔽", "牵手", "拥抱", "交流", "点火", "重生", "下一页", "我知道了",
        "跳过", "开始", "继续", "完成", "升级", "兑换", "购买", "出售", "退出", "接受"
    )

    /** 重置判断层状态（新建对话/停止引擎时调用）。 */
    fun reset() {
        lastIntent = Intent.IDLE
        lastTarget = null
        lastTs = 0L
        gateSeenTs = 0L
        gateLostTs = 0L
        enteredThroughGate = false
    }
}
