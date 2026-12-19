package com.skyai.assistant.brain

import com.skyai.assistant.core.Config
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 「我的技能 · 移动」—— 模块化的寻路移动。
 *
 * 用户 2026-12-06：把这个功能做成模块，界面上「我的技能」里有开关，叫「移动」。
 * 默认关（move_skill_enabled=false）；关着的时候完全不参与，现有行为一个字节都不变。
 *
 * 它只负责**怎么推摇杆**这一层，不管感知：
 *   · 摇杆按「真实偏差」分级 —— 不是按限幅后的角度判。
 *     旧逻辑拿限幅到 10° 的角度去比 25°，条件恒成立，等于永远满速走，
 *     目标是偏 10° 也全速冲，实战里会从旁边冲过去。
 *   · 目标被短暂挡住时按速度外推（实测 0.3 秒内误差约半个身位），
 *     用紧窗口继续找，而不是停在原地。
 *
 * 纯函数，不持状态 —— 单测可以直接喂数。
 */
object MoveSkill {

    /** 死区：偏差小于这个角度算「正对着」 */
    const val DEADZONE = 5.0

    /**
     * 摇杆力度分级（0~1）。
     * ≤5°全速；≤15°六成；≤40°三成；再大就停下先转视野，别边走边瞎。
     */
    fun stickFor(azimuthDeg: Double): Double {
        val a = abs(azimuthDeg)
        return when {
            a <= DEADZONE -> 1.0
            a <= 15.0 -> 0.6
            a <= 40.0 -> 0.30
            else -> 0.0
        }
    }

    /**
     * 按距离映射按住时长（毫秒）。
     * 远 → 走大步（800ms）；近了 → 小步收油，否则惯性会冲过门/蜡烛。
     * 这里的档位沿用原来实机调好的值，只是多了一层「按力度缩放」。
     */
    fun holdMsFor(distNorm: Float, stick: Double = 1.0): Long {
        val base = when {
            distNorm < 0.08f -> 220L
            distNorm < 0.18f -> 420L
            else -> 800L
        }
        return (base * stick.coerceIn(0.0, 1.0)).toLong().coerceAtLeast(120L)
    }

    /**
     * 短遮挡外推：目标最后几帧的屏幕位置 + 丢失帧数 → 预测位置。
     * 与 Python 端实测一致：只用最近几帧的平均位移，0.85 衰减，丢了 30 帧以上就不外推。
     */
    fun predict(
        lastX: List<Float>,
        lastY: List<Float>,
        gap: Int,
        maxGap: Int = 30,
        damping: Float = 0.85f
    ): Pair<Float, Float> {
        if (lastX.isEmpty() || lastY.isEmpty() || gap <= 0) {
            return Pair(lastX.lastOrNull() ?: 0f, lastY.lastOrNull() ?: 0f)
        }
        val n = minOf(5, lastX.size, lastY.size)
        var vx = 0f
        var vy = 0f
        for (k in lastX.size - n + 1 until lastX.size) {
            vx += lastX[k] - lastX[k - 1]
            vy += lastY[k] - lastY[k - 1]
        }
        vx /= (n - 1).coerceAtLeast(1)
        vy /= (n - 1).coerceAtLeast(1)
        val g = minOf(gap, maxGap)
        return Pair(lastX.last() + vx * g * damping, lastY.last() + vy * g * damping)
    }

    /**
     * 到位判定：两个框够近就停（贴脸），并且目标框明显小于自己才可能是别人。
     */
    fun arrived(iou: Float, gapPx: Float, selfH: Float, targetH: Float): Boolean {
        if (selfH <= 1f || targetH <= 1f) return false
        if (targetH < 0.30f * selfH || targetH > 1.05f * selfH) return false
        return iou >= 0.25f || gapPx <= 0.55f * selfH
    }

    /** 给日志用：把这次决策讲清楚，方便回看为什么这么走 */
    fun describe(azimuthDeg: Double): String {
        val s = stickFor(azimuthDeg)
        return "偏差%+.1f° → 摇杆%.2f".format(azimuthDeg, s)
    }

    /** 总开关：关着的时候调用方不该走这条路 */
    fun enabled(): Boolean = Config.moveSkillEnabled
}
