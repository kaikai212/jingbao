package com.skyai.assistant.acc

import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.vision.P
import com.skyai.assistant.vision.Scene

/**
 * 动作执行器：把「视觉识别结果（归一化坐标）」翻译成「屏幕上的真实操作」。
 * 这一层负责坐标换算、步骤编排与失败回退，无障碍服务只负责最底层的手势派发。
 */
object ActionExecutor {

    private val acc: SkyAccessibilityService? get() = SkyAccessibilityService.instance

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    /**
     * v8.19g296ab：**发送键安全偏移点击**——「发送消息时闪退」开关专用。
     * 问题机型：发送键与底部系统手势区重叠，点中心≈手势区内 → 注入触摸被系统判成上滑 HOME。
     * 两刀：
     *   ① 贴键上沿点：从检测中心向上扫描到键边界（像素颜色突变），点边界下方 14px——
     *      触摸点比中心高几十像素，通常已在手势区之上，而仍落在按键范围内。
     *   ② 250ms 长按式点击：静止长按是明确的"按压"，手势层不会判成滑动。
     * 只负责"点下去"；消息是否发出由调用方校验输入框清空。
     */
    fun tapSendKeySafe(p: P): Boolean {
        val s = acc ?: return false
        val px = Screen.toPxX(p.x).toInt()
        val py = Screen.toPxY(p.y).toInt()
        var tapY = py
        // v8.19g296ac：扫描上限 140 → **45**——19:18 实弹：键背景与按键同色，140px 都无色变，
        //   "上沿"顶到扫描上限 1001 → 点击点跑到按键上方 126px（点空）。键高本身 ≈90-110px，
        //   中心上方 45px 必在键内或已达键沿。
        // 无色变时固定上移 38px（键内上部）；最终夹到手势区（屏高-142）之上。
        val bmp = try { com.skyai.assistant.capture.CaptureService.instance?.grab() } catch (_: Throwable) { null }
        if (bmp != null && px in 0 until bmp.width && py in 0 until bmp.height) {
            try {
                val c0 = bmp.getPixel(px, py)
                var top = py
                var colorChange = false
                for (dy in 1..45) {
                    val y = py - dy
                    if (y < 0) break
                    val c = bmp.getPixel(px, y)
                    val diff = kotlin.math.abs((c shr 16 and 255) - (c0 shr 16 and 255)) +
                        kotlin.math.abs((c shr 8 and 255) - (c0 shr 8 and 255)) +
                        kotlin.math.abs((c and 255) - (c0 and 255))
                    if (diff > 120) { colorChange = true; top = y; break }
                    top = y
                }
                tapY = if (colorChange) (top + 14).coerceAtMost(py - 8) else (py - 38)
                val gestureTop = bmp.height - 142
                if (tapY > gestureTop) tapY = gestureTop
                Logx.i(" 安全偏移：键中心 y=$py → 扫描沿 $top(色变=$colorChange) → 点击 y=$tapY")
            } catch (_: Throwable) {}
        } else {
            Logx.i(" 安全偏移：无可用帧 → 按中心点")
        }
        return try { s.tap(px.toFloat(), tapY.toFloat(), 250L) } catch (e: Exception) { false }
    }

    /** 点击一个归一化坐标点 */
    fun tap(p: P, tag: String = "", durationMs: Long = 60L): Boolean {
        val s = acc ?: run { Logx.err("无障碍服务未开启，无法点击"); return false }
        val x = Screen.toPxX(p.x)
        val y = Screen.toPxY(p.y)
        // v8.18c 落点保护：点击落在悬浮窗（球/面板）区域 → 校准大概率偏移，跳过防误点悬浮球
        for (r in com.skyai.assistant.overlay.OverlayService.overlayRects) {
            if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                Logx.err("点击落点(${x.toInt()},${y.toInt()})在悬浮窗区域内，已跳过（校准可能偏移）：$tag")
                return false
            }
        }
        // v8.19g289：**系统手势区护栏**——只在「发送消息时闪退」开关打开时生效（默认关=行为零变化）。
        // 根因假设：注入的触摸落进系统手势区会被判成"上滑"→ HOME（发完消息游戏被顶回桌面，进程还活着）。
        //  2026-10-29 22:03 实测教训：初版把护栏设在 90%（1137px），**把本机正常的聊天输入框
        //   (y=1165) 和发送键 (y=1141) 全拦了 → 连续 3 次发送失败**。光遇的聊天 UI 本来就在 90~92%，
        //   所以危险区只可能是更贴底的 ≥96%（实测本机常年点 92% 从未跳桌面）。
        if (com.skyai.assistant.core.Config.sendFlashGuard) {
            val guardLine = Screen.toPxY(960)   // 纵向 96%（1264 屏 → 1213px，距底 51px）
            if (y > guardLine) {
                Logx.err("点击落点在系统手势区（y=${y.toInt()} > 安全线${guardLine.toInt()}，屏高 96%）→ 已拒绝：$tag")
                return false
            }
        }
        val ok = s.tap(x, y, durationMs)   // v8.19g296ah：时长可传（发送键防闪退长按）
        Logx.i("${if (ok) "已点击" else "点击失败"} $tag (${p.x},${p.y}) → 像素(${x.toInt()},${y.toInt()})")
        return ok
    }

    /**
     * 完整的「发送聊天」流程：
     * 打开输入 → 写入文本 → 点击发送。任一步失败都会记录原因并尝试回退方案。
     */
    fun sendChat(text: String, scene: Scene): Boolean {
        val s = acc ?: run { Logx.err("无障碍服务未开启，无法发送"); return false }
        if (text.isBlank()) return false

        // 步骤 1：确保输入框处于激活状态
        val entry = scene.inputBox ?: scene.chatEntry
        if (entry == null) {
            Logx.err("画面中没有识别到输入框或聊天入口，本轮放弃发送")
            return false
        }
        tap(entry, "输入入口")
        sleep(900)

        // 步骤 2：写入文本（v8.17c 修复乱码：光遇对无障碍文本注入会乱码，
        // 改为「剪贴板 + 长按粘贴」为主路径；节点写入只作最后兜底）
        var written = false
        try {
            val cm = SkyAccessibilityService.instance?.getSystemService(
                android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(
                android.content.ClipData.newPlainText("skyai_reply", text)
            )
            if (cm != null) {
                val box = scene.inputBox ?: entry
                s.longPress(Screen.toPxX(box.x), Screen.toPxY(box.y), 700)
                sleep(700)
                written = s.clickNodeByTexts(listOf("粘贴", "Paste", "貼上"))
                if (written) sleep(400)
            }
        } catch (_: Exception) {
            written = false
        }
        if (!written) {
            // 兜底：无障碍节点写入（部分设备/输入法可能乱码，但比不写强）
            written = s.inputText(text)
        }
        if (!written) {
            Logx.err("文本写入失败：粘贴菜单未出现，节点写入也不可用")
            return false
        }

        // 步骤 3：发送
        sleep(400)
        val send = scene.sendButton
        val sent = when {
            send != null -> tap(send, "发送键")
            else -> s.clickNodeByTexts(listOf("发送", "Send", "确定"))
        }
        if (sent) Logx.ok("已发送：$text") else Logx.err("未找到发送按钮，文本已写入但未发出")
        return sent
    }

    /** 自动点击模式：按置信度点击视觉模型给出的目标。
     *  v8.18g8：allow 白名单——0907 他人日志实锤旧版无类别过滤，谁置信度高点谁：
     *  连点 joystick（乱走路）/player_lit（点人）/wing_count/chat_text（误开聊天面板）/
     *  emote_bar（误开动作轮盘）。自动点击只应点可收集物与交互键。 */
    fun clickTargets(scene: Scene, minConf: Double = 0.6, max: Int = 1,
                     allow: Set<String>? = null): Int {
        var n = 0
        scene.targets
            .filter { it.conf >= minConf && (allow == null || it.name in allow) }
            .sortedByDescending { it.conf }
            .take(max)
            .forEach {
                if (tap(it.p, "目标「${it.name}」")) n++
                sleep(500)
            }
        return n
    }
}
