package com.skyai.assistant.brain

import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.vision.VisionLocal

/**
 * 「回遇境」技能（2026-12-15 真机实测沉淀，一次跑通）：
 *
 * 实测流程（test-device-a 2340×1080）：
 *   ① 已在遇境 → 设置里点「遇境」会提示「在当前场景无法使用」（不会弹确认框）
 *   ② 在别的图 → 设置→遇境 弹出「传送回遇境？从那可以快速重返此地」→ 点 ✓（屏幕 60.1%,69.3%）
 *      → 等 8~9 秒 → 回到遇境
 *   ③ 是否在遇境：YOLO 数 `gate_*`（八扇门只在遇境出现，≥2 扇=遇境）
 *
 * 所以这个技能**不猜**：先数门；不在遇境就走 设置→遇境→(OCR 看有没有确认框)→✓→等→再数门验证。
 * OCR 只用来判“确认框/提示有没有出现”，不进回复链。
 */
object HomeSkill {

    private const val GEAR_X = 0.93f
    private const val GEAR_Y = 0.08f
    private const val HOME_X = 0.177f
    private const val HOME_Y = 0.35f
    private const val OK_X = 0.601f
    private const val OK_Y = 0.693f
    private const val WAIT_HOME_MS = 9_000L

    @Volatile private var busy = false

    fun isBusy(): Boolean = busy

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    private fun grabFrame(): VisionLocal.LocalFrame? {
        val cap = CaptureService.instance ?: return null
        val bmp = cap.grab() ?: return null
        return VisionLocal.detectUi(bmp)
    }

    private fun gates(f: VisionLocal.LocalFrame?): Int =
        f?.targets?.count { it.name.startsWith("gate_") } ?: 0

    private fun hasConfirm(f: VisionLocal.LocalFrame?): Boolean =
        f != null && f.texts.any { it.contains("传送回遇境") || it.contains("重返此地") }

    private fun hasBlockedToast(f: VisionLocal.LocalFrame?): Boolean =
        f != null && f.texts.any { it.contains("无法使用") }

    /** 同步执行（AgentLoop 的 home 工具用；会阻塞直到回遇境成功/失败） */
    fun runSync(): String {
        if (busy) return "回遇境正在执行中"
        busy = true
        return try { doRun() } catch (e: Throwable) { "异常：${e.message}" } finally { busy = false }
    }

    /** 异步执行（回调在调用线程，调用方自己切 UI 线程） */
    fun run(onDone: (String) -> Unit) {
        if (busy) { onDone("回遇境：还在执行中…"); return }
        busy = true
        Thread {
            val msg = try { doRun() } catch (e: Throwable) {
                Logx.err("回遇境异常：${e.message}")
                "异常：${e.message?.take(30)}"
            } finally { busy = false }
            Logx.ai("回遇境：$msg")
            onDone(msg)
        }.start()
    }

    private fun doRun(): String {
        val svc = SkyAccessibilityService.instance ?: return "无障碍未开启"
        val w = Screen.gameWidth
        val h = Screen.gameHeight

        // ① 已在遇境？（≥2 扇门只会在遇境）
        val f0 = grabFrame()
        if (gates(f0) >= 2) return "已在遇境（检出 ${gates(f0)} 扇门，不用动）"

        // ② 设置 → 遇境
        svc.tap(w * GEAR_X, h * GEAR_Y, 60); sleep(800)
        svc.tap(w * HOME_X, h * HOME_Y, 60); sleep(700)
        val f1 = grabFrame()

        // 已经确实在遇境（可能背对门数不到）→ 会提示“当前场景无法使用”，直接算成功，省 9 秒
        if (hasBlockedToast(f1)) return "已在遇境（提示场景无法使用，不用等传送）"

        if (hasConfirm(f1)) {
            svc.tap(w * OK_X, h * OK_Y, 60)     // ✓ 确认
            sleep(WAIT_HOME_MS)
            val f2 = grabFrame()
            if (gates(f2) >= 2) return "已回到遇境（自我验证通过，${gates(f2)} 扇门）"
            // 再等一会儿（加载慢）再验一次
            sleep(4000)
            val f3 = grabFrame()
            return if (gates(f3) >= 2) "已回到遇境（延迟验证通过，${gates(f3)} 扇门）"
            else "传送后没验证到遇境（${gates(f3)} 扇门）"
        }

        // 没看到确认框也没看到提示 → 菜单可能没开/被挡 → 重试一次
        svc.tap(w * 0.915f, h * 0.19f, 60); sleep(400)          // 关掉可能开着的菜单
        svc.tap(w * GEAR_X, h * GEAR_Y, 60); sleep(900)
        svc.tap(w * HOME_X, h * HOME_Y, 60); sleep(700)
        val f4 = grabFrame()
        if (hasBlockedToast(f4)) return "已在遇境（重试确认）"
        if (hasConfirm(f4)) {
            svc.tap(w * OK_X, h * OK_Y, 60); sleep(WAIT_HOME_MS)
            val f5 = grabFrame()
            return if (gates(f5) >= 2) "已回到遇境（重试后验证通过，${gates(f5)} 扇门）"
            else "传送后没验证到遇境（${gates(f5)} 扇门）"
        }
        return "没看到确认框（可能已在遇境但背对门 / 菜单没打开）"
    }
}
