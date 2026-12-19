package com.skyai.assistant.core

import com.skyai.assistant.vision.Target

/**
 * v8.19g296cg29：**「这场是不是超过 2 个人」** —— 只做二值判断（用户 2026-11-19 08:13 定）
 *
 * 为什么需要：分人判定只在"多人"时才有意义。一对一（我 + 1 人）应该直接回，
 * 不用跑模型 —— 实测 2 人场景里模型的准确率 74%，还不如"永远回"的 84%。
 *
 * 为什么不能直接数名字：
 *   ① 光遇里**未点亮的玩家名字标签就是「陌生人」**，所有人都一样，区分不了；
 *   ② 名字后缀（`消息 - 名字`）覆盖率只有 2%（151/6107 行）；
 *   ③ 独立名字行读出来是等长点号（`.....`），不含文字。
 *   所以名字只能证明"至少有几个人"，证明不了"到底几个人"。
 *
 * 判定顺序（用户指定）：
 *   ① 后缀分出 **≥2 个不同说话人** → 直接判「多人」
 *   ② 只有「我 + 一个陌生人」→ 名字判不出来 → 看画面（YOLO 兜底）
 *   ③ 画面兜底：**任意一帧画面里 ≥3 个玩家** → 锁定「多人」2 分钟；
 *      2 分钟内不再重新判定（YOLO 帧间会跳，滞回吸收抖动），到期重新判一次
 *
 * 注：画面里的人数**包含自己**（光遇第三人称，自己在画面里），
 *     所以"≥3 个框"正好对应"我 + 至少 2 个别人" = 超过 2 人。
 */
object CrowdState {

    /** 锁定窗口：2 分钟（用户指定） */
    private const val LOCK_MS = 120_000L

    /** 两个玩家框中心距离（0~1000 归一化）小于此值 → 视为同一个人（抗 YOLO 重复框） */
    private const val DUP_X = 90
    private const val DUP_Y = 120

    /** 低于此置信度的框不参与计数（实测 29% 的框是误检） */
    private const val MIN_CONF = 0.30

    @Volatile private var crowdedUntil = 0L
    @Volatile private var lastCount = 0
    @Volatile private var lastCountTs = 0L
    @Volatile private var lastLogTs = 0L
    /** v8.19g296cg57：连续数到 ≥3 的帧数——单帧抖动不锁，要求连续 2 帧 */
    @Volatile private var crowdStreak = 0

    /**
     * 主循环每轮喂一次（YOLO 结果）。任意一帧 ≥3 人就锁 2 分钟。
     * 只在"从未锁定 → 锁定"这一次打日志，避免每轮刷屏。
     *
     * v8.19g296cg57（用户 11-21 11:20 实弹：「这不是只有 2 人在聊天？为什么没触发 2 人必回」）：
     *  **原实现有致命续期 bug**——每帧只要 n≥3 就 `crowdedUntil = now + 120s`，
     *  画面里只要有 3 个框（含自己 + 路过的陌生人 + YOLO 重复框）就**永久**锁「多人」，
     *  「一对一必回」从上线以来一次都没生效过。日志实锤：
     *    11:12:29 画面 3 人 → 锁 2 分钟；之后每帧继续数到 3 → 一路续期到 11:15 之后。
     *  现在：① 锁定期内**不续期**（用户的规则本来就是"2 分钟窗口"，到期重判）；
     *       ② 必须**连续 2 帧**都 ≥3 才锁（YOLO 抖一帧不算，用户："yolo 不靠谱会一直跳"）。
     */
    fun noteTargets(targets: List<Target>) {
        val n = countPlayers(targets)
        val now = System.currentTimeMillis()
        lastCount = n
        lastCountTs = now
        crowdStreak = if (n >= 3) crowdStreak + 1 else 0
        if (crowdStreak >= 2 && now >= crowdedUntil) {
            crowdedUntil = now + LOCK_MS
            crowdStreak = 0
            if (now - lastLogTs > 10_000) {
                lastLogTs = now
                Logx.i("人数：画面连续 $n 人（≥3）→ 判定「多人」，锁定 ${LOCK_MS / 1000} 秒（到期重判，不续期）")
            }
        }
    }

    /**
     * 数画面里的玩家：按中心点去重后计数。
     * YOLO 对同一个人偶尔出两个框（位置抖 60~100），靠距离聚类合并。
     */
    fun countPlayers(targets: List<Target>): Int {
        if (targets.isEmpty()) return 0
        val pts = ArrayList<IntArray>(8)
        for (t in targets) {
            if (t.name != "player_lit" && t.name != "player_dark") continue
            if (t.conf < MIN_CONF) continue
            val x = t.p.x
            val y = t.p.y
            var dup = false
            for (p in pts) {
                if (Math.abs(p[0] - x) <= DUP_X && Math.abs(p[1] - y) <= DUP_Y) {
                    dup = true
                    break
                }
            }
            if (!dup) pts.add(intArrayOf(x, y))
        }
        return pts.size
    }

    /** 当前是否处于"多人"状态（2 分钟锁定内） */
    fun crowded(): Boolean = System.currentTimeMillis() < crowdedUntil

    /**
     * 画面侧在最近 30 秒内确实跑过。
     * 视觉没跑（模型没加载/抓帧失败）时 `crowded=false` 只能说明"没看到 3 人"，
     * **不能**反推"只有 2 人" —— 这种情况下不许拿它当"一对一"的证据。
     */
    fun visionFresh(): Boolean =
        lastCountTs > 0 && System.currentTimeMillis() - lastCountTs < 30_000L

    /**
     * 可以确信是「一对一」：视觉在跑 + 没锁多人。
     * ⚠ 不要求"画面正好 2 人"—— 光遇聊天时对方常在镜头外（实测 59% 的帧只框到 1 人），
     *   要求 2 人会导致一对一漏回。用户的规则是"没数到 3 人就按一对一"。
     * 唯一门槛是 [visionFresh]：视觉压根没跑时，不许拿"没锁多人"当一对一的证据。
     */
    fun confidentTwo(): Boolean = visionFresh() && !crowded()

    /** 日志用：`画面 4 人｜多人（锁 96s）` */
    fun debugLine(): String {
        val now = System.currentTimeMillis()
        val left = ((crowdedUntil - now) / 1000).coerceAtLeast(0)
        val state = if (now < crowdedUntil) "多人（锁 ${left}s）" else "非多人"
        val age = if (lastCountTs > 0) " ${(now - lastCountTs) / 1000}s前" else ""
        return "画面 ${lastCount} 人$age｜$state"
    }

    /** 测试/调试用：直接重置 */
    fun reset() {
        crowdedUntil = 0L
        lastCount = 0
        lastCountTs = 0L
        crowdStreak = 0            // v8.19g296cg61 自查：原来漏了，残留连续计数会让下次一秒再锁
    }
}
