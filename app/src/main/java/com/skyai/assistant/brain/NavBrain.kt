package com.skyai.assistant.brain

import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.core.Logx
import com.skyai.assistant.vision.Target
import org.json.JSONObject
import java.io.File

/**
 * 「像 agent 一样玩」的四件底座（2026-12-15 加，**不碰聊天代码**）：
 *   ① 意外 UI 自恢复：聊天面板等非预期界面 → 点空白 → 还不行按返回 → 还不行放弃任务
 *   ② 动作级验证：每步看目标真的变大没；连着没变 → 判定被挡/没生效，走脱困而非继续
 *   ③ 落盘记忆：门经验（哪扇门成/败）、到图次数 → external filesDir/nav_memory.json
 *   ④ 任务级计划：子目标（找门→走到→进门→验证）逐项打勾，日志能看到第几步
 */
object NavBrain {

    // ---------------------------------------------------------------- ③ 落盘记忆
    private const val FILE = "nav_memory.json"
    private val mem = JSONObject()
    @Volatile private var loaded = false

    private fun file(): File? {
        val c = SkyAccessibilityService.instance ?: return null
        return File((try { c.getExternalFilesDir(null) } catch (_: Throwable) { null }) ?: c.filesDir, FILE)
    }

    fun load() {
        if (loaded) return
        loaded = true
        try {
            val f = file()
            if (f != null && f.exists()) {
                val j = JSONObject(f.readText())
                for (k in j.keys()) mem.put(k, j.get(k))
            }
            Logx.i("记忆：载入 ${mem.length()} 类（门 ${mem.optJSONObject("gates")?.length() ?: 0} 条）")
        } catch (e: Throwable) { Logx.i("记忆：载入失败 ${e.message}") }
    }

    fun save() { try { file()?.writeText(mem.toString()) } catch (_: Throwable) {} }

    /** 门经验：成功/失败次数 + 上次情况（下次遇到同类先看这个） */
    fun noteGate(cls: String, ok: Boolean, note: String) {
        load()
        try {
            val g = mem.optJSONObject("gates") ?: JSONObject().also { mem.put("gates", it) }
            val e = g.optJSONObject(cls) ?: JSONObject().also { g.put(cls, it) }
            val k = if (ok) "ok" else "fail"
            e.put(k, e.optInt(k, 0) + 1)
            e.put("last", note.take(40)); e.put("ts", System.currentTimeMillis())
            save()
        } catch (_: Throwable) {}
    }

    fun gateStat(cls: String): String {
        load()
        val e = mem.optJSONObject("gates")?.optJSONObject(cls) ?: return ""
        return "成${e.optInt("ok")}/败${e.optInt("fail")}"
    }

    fun noteMap(name: String, ok: Boolean) {
        load()
        try {
            val m = mem.optJSONObject("maps") ?: JSONObject().also { mem.put("maps", it) }
            val e = m.optJSONObject(name) ?: JSONObject().also { m.put(name, it) }
            val k = if (ok) "ok" else "fail"
            e.put(k, e.optInt(k, 0) + 1); save()
        } catch (_: Throwable) {}
    }

    // ---------------------------------------------------------------- ④ 任务级计划
    private var planName = ""
    private val steps = ArrayList<String>()
    private var stepIdx = -1

    fun planStart(name: String, s: List<String>) {
        planName = name; steps.clear(); steps.addAll(s); stepIdx = 0
        Logx.ai("计划：$name → [${s.joinToString(" → ")}]（第 1 步：${s.firstOrNull() ?: ""}）")
    }

    fun planStep(i: Int, note: String = "") {
        if (i < 0 || i >= steps.size || i == stepIdx) return
        stepIdx = i
        Logx.ai("计划：第 ${i + 1}/${steps.size} 步 ${steps[i]}$note")
    }

    fun planEnd(ok: Boolean, why: String) {
        if (planName.isBlank()) return
        Logx.ai("计划：$planName ${if (ok) "✓ 完成" else "✗ 结束"}（${why.take(24)}）")
        planName = ""
        steps.clear(); stepIdx = -1
    }

    // ---------------------------------------------------------------- ① 意外 UI 自恢复
    private const val REC_NONE = 0
    private const val REC_BLANK = 1
    private const val REC_BACK = 2
    private const val REC_FAIL = 3
    @Volatile private var recPhase = REC_NONE
    @Volatile private var recTs = 0L
    @Volatile private var recTries = 0

    /** 非预期界面判定（只读 YOLO 目标，不碰聊天逻辑）：input/send 检出 = 聊天面板/输入界面开着 */
    private fun panelOpen(targets: List<Target>): Boolean =
        targets.any { it.name == "input" || it.name == "send" }

    /**
     * 意外界面恢复：面板开着 → ① 点空白 → 1.6s 后还开着 → ② 按返回 → 还开着 → ③ 标记失败（上层放弃任务）
     * @return true=本拍已被恢复流程接管（调用方不要再做任何操作）；false=无异常可继续
     */
    fun recover(targets: List<Target>, now: Long, blankTap: () -> Unit, back: () -> Boolean): Boolean {
        if (!panelOpen(targets)) {
            if (recPhase != REC_NONE) {
                Logx.ok("恢复：意外界面已关闭 ✓（第 ${recTries} 次尝试）")
                noteGate("_recover", true, "closed")
            }
            recPhase = REC_NONE; recTries = 0
            return false
        }
        when (recPhase) {
            REC_NONE -> {
                recPhase = REC_BLANK; recTs = now; recTries += 1
                blankTap()
                Logx.i("恢复①：非预期界面开着 → 点天空空白关（第 ${recTries} 次）")
            }
            REC_BLANK -> if (now - recTs > 1600L) {
                recPhase = REC_BACK; recTs = now
                back()
                Logx.i("恢复②：点空白没关掉 → 按返回键")
            }
            REC_BACK -> if (now - recTs > 1600L) {
                recPhase = REC_FAIL
                Logx.err("恢复③：空白+返回都关不掉 → 放弃本次任务")
                noteGate("_recover", false, "stuck")
            }
        }
        return true
    }

    /** 恢复流程已判定关不掉 → 上层应 endTask */
    fun recoverFailed(): Boolean = recPhase == REC_FAIL

    fun resetRecover() { recPhase = REC_NONE; recTries = 0 }

    // ---------------------------------------------------------------- ② 动作级验证
    @Volatile private var lastH = -1f
    @Volatile private var noGrow = 0

    /** 每次推杆后调用：返回 true=这一步没生效（目标没变大），连续 ≥2 次 → 上层应脱困/换策略 */
    fun verifyStep(h: Float): Boolean {
        val stall = lastH > 0.02f && h <= lastH * 1.01f
        noGrow = if (stall) noGrow + 1 else 0
        lastH = h
        return noGrow >= 2
    }

    fun resetVerify() { lastH = -1f; noGrow = 0 }

    /** 进门后验证：还看得到 ≥2 扇门 = 还在遇境（没进去） */
    fun verifyEntered(gateCount: Int): Boolean = gateCount < 2
}
