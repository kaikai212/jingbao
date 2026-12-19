package com.skyai.assistant.acc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.skyai.assistant.core.Logx
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 无障碍服务：本应用唯一能"动手"的模块。
 *
 * 能力：
 *  - dispatchGesture 手势注入：点击 / 长按 / 滑动（不依赖 root）
 *  - 节点树操作：查找输入框、写入文本、点击按钮
 *
 * 注意：《光遇》是 Unity 渲染的游戏，节点树通常是空的，
 * 所以坐标手势是主力，节点操作只作为输入法/系统弹窗场景的补充。
 */
class SkyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SkyAccessibilityService? = null
            private set

        /** 最近一次窗口事件的包名（用于判断当前前台应用） */
        @Volatile
        var currentFrontPackage: String? = null

        val isRunning: Boolean get() = instance != null

        /** v8.19g296cc8：光遇**全渠道包名白名单**（唯一判断入口，所有包名判断必须走这里）——
         *  官方/渠道服 com.netease.sky.*（网易/B站/九游/OPPO/4399/小米/vivo/华为…）、
         *  国际服 com.tgc.sky.*（含测试服）、应用宝独立包名 com.tencent.tmgp.eyou.eygy。
         *  禁止在别处再写包名字面量——渠道表再扩只改这里（g296cc7 血案：readPanelTexts
         *  曾硬编码精确匹配，渠道服树全瞎）。 */
        fun isSkyPackage(p: String?): Boolean =
            p != null && (p.startsWith("com.netease.sky") ||
                p.startsWith("com.tgc.sky") ||
                p == "com.tencent.tmgp.eyou.eygy")

        /** 从设置项判断服务是否已被用户勾选（未启动时也能判断） */
        fun isEnabledInSettings(ctx: Context): Boolean {
            val expected = ComponentName(ctx, SkyAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            for (s in splitter) {
                if (s.equals(expected, ignoreCase = true)) return true
                // 部分 ROM 会用短包名格式
                if (s.equals(
                        "${ctx.packageName}/${SkyAccessibilityService::class.java.name}",
                        ignoreCase = true
                    )
                ) return true
            }
            return false
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // v8.18g8：开全窗口检索——键盘弹出后 rootInActiveWindow 常是输入法窗口，
        // 游戏窗口里的聊天输入框节点搜不到（0907 一加/Android16 与他人设备实锤）
        serviceInfo = serviceInfo?.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        Logx.ok("无障碍服务已连接，可执行屏幕操作")
        // v8.19g296cg23：**开机自查模型清单的第二入口**。
        //  MainActivity 是常路径，但无障碍服务可能先于任何 Activity 被系统拉起（开机自启/被绑定），
        //  那条路径下原来的自查根本不会跑 —— 用户要求"开机就要把有 key 的都跑一遍"。
        //  ModelCatalog 内部有 startedAll 幂等标记，两边都调也只会跑一次；全程静默，不影响无障碍。
        try {
            com.skyai.assistant.core.Config.init(this)
            Logx.bindFile(this)   // 服务先于界面起来时，自查日志也要能落到 skyai.log
            com.skyai.assistant.net.ModelCatalog.refreshAllAsync()
        } catch (_: Throwable) {}
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 记录最近的前台窗口包名，供校准焦点保持判断
        event?.packageName?.let { currentFrontPackage = it.toString() }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        Logx.i("无障碍服务已断开")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 手势

    /** 点击屏幕坐标，阻塞等待手势完成 */
    fun tap(x: Float, y: Float, durationMs: Long = 60): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchBlocking(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build(),
            "点击(${x.toInt()},${y.toInt()})"
        )
    }

    /** 非阻塞点击：fire-and-forget，不等待手势完成（用于校准注入等主线程场景，避免 ANR） */
    fun tapNoWait(x: Float, y: Float, durationMs: Long = 60): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            dispatchGesture(
                GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build(),
                null, null
            )
        } catch (_: Exception) {
            false
        }
    }

    /** 长按 */
    fun longPress(x: Float, y: Float, durationMs: Long = 700): Boolean = tap(x, y, durationMs)

    /** 滑动 */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 350): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return dispatchBlocking(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build(),
            "滑动"
        )
    }

    /**
     * 拖到目标位置后**保持按住**再松手（摇杆专用）。
     *
     * 为什么不能用 swipe：swipe 是"边划边松"，手指到达偏移位置的瞬间手势就结束了，
     * 摇杆只在一刹那有偏转量，角色几乎不动（真机表现：一点一点往前挪）。
     * 摇杆必须划到位后持续按住一段时间，角色才会真的走起来。
     */
    fun dragHold(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        moveMs: Long = 120,
        holdMs: Long = 800
    ): Boolean {
        return try {

            // 2026-12-15 回退（v668 改 continueStroke 后实测推杆失效：大脑发 walk 但画面变化仅 0.4~3%，
            //   v667 的双 stroke 写法每推一次 13~20%）。"死按住"不是这个函数造成的 —— 回退到实测有效的写法。
            // 2026-12-15（v674）：单触点手势 —— 与真机实测跑通的 `input swipe` 同形态：
            //   一个 StrokeDescription：先划到目标点，再原地停 holdMs（1px 尾巴占时长），总时长到点自动抬手。
            //   旧的写法（willContinue=true 未续接 + 第二个独立触点）可能不抬手 → 摇杆一直保持到下一个手势
            //   （= "连着推很多秒/不转向"）；continueStroke 写法本机推不动（v668 实测）。单触点最稳。
            val holdPath = Path().apply {
                moveTo(x1, y1); lineTo(x2, y2); lineTo(x2 + 1f, y2)
            }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(holdPath, 0, moveMs + holdMs))
                .build()
            dispatchBlocking(g, "拖住摇杆(${x2.toInt()},${y2.toInt()})")
        } catch (e: Exception) {
            Logx.err("拖住摇杆失败：${e.message}")
            false
        }
    }

    /** 按系统返回键（用于从误入的界面里退出来） */
    fun pressBack(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_BACK)
    } catch (e: Exception) {
        Logx.err("返回键失败：${e.message}")
        false
    }

    private fun dispatchBlocking(gesture: GestureDescription, tag: String): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val posted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                ok = true; latch.countDown()
            }

            override fun onCancelled(g: GestureDescription?) {
                ok = false; latch.countDown()
            }
        }, null)
        if (!posted) {
            Logx.err("$tag 派发失败（无障碍未获得手势权限？）")
            return false
        }
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    // ---------------------------------------------------------------- 文本注入

    /**
     * 把文本写入当前聚焦的输入框。
     * 优先级：ACTION_SET_TEXT → 剪贴板 ACTION_PASTE → 返回 false 交由调用方走坐标粘贴方案。
     */
    /** v8.18g114：找 bounds 覆盖目标点（±260px 容差）的可编辑节点。
     *  坐标比包名可靠——改包名/换渠道/官方改包，视觉输入框位置不变。区域不沾边则整棵子树剪枝。 */
    private fun findEditableAt(n: AccessibilityNodeInfo, tx: Int, ty: Int): AccessibilityNodeInfo? {
        val b = android.graphics.Rect()
        n.getBoundsInScreen(b)
        val near = b.contains(tx, ty) ||
            (kotlin.math.abs(b.exactCenterX() - tx) <= 260 && kotlin.math.abs(b.exactCenterY() - ty) <= 260)
        if (!near) return null
        if (n.isEditable) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            findEditableAt(c, tx, ty)?.let { return it }
        }
        return null
    }

    /**
     * 把文本写入游戏聊天输入框。
     * 优先级：ACTION_SET_TEXT → 剪贴板 ACTION_PASTE → 返回 false 交由调用方走坐标粘贴方案。
     *
     * v8.18g114：检索改**三级制 + 8 轮轮询**（每轮 250ms，约 2 秒窗口）：
     *  ① 坐标匹配（最可信）：bounds 覆盖 YOLO 检测到的输入框像素点——不依赖包名，
     *     改包名/换渠道/官方改包都不影响；
     *  ② 包名白名单：光遇官服/渠道（com.netease.sky*）与国际服（com.tgc.sky*）；
     *  ③ 宽松回退：排除自身窗口（打一次警告）。
     *  轮询原因：EditText 挂上节点树的时机随机（0911 实弹：点击后立即成功与 400ms 后失败
     *  都出现过）——死等固定时长两头堵不中，轮询到出现即写。
     */
    fun inputText(
        text: String,
        targetX: Int = Int.MIN_VALUE,
        targetY: Int = Int.MIN_VALUE,
        maxTries: Int = 4
    ): Boolean {
        val self = packageName
        val useTarget = targetX != Int.MIN_VALUE && targetY != Int.MIN_VALUE
        // 包名白名单：官服/渠道（netease.sky*）与国际服（tgc.sky*）
        val isGame = { p: String? -> isSkyPackage(p) }   // v8.19g296cc8：统一入口
        var node: AccessibilityNodeInfo? = null
        var tries = 0
        var warnedFallback = false
        while (node == null && tries < maxTries) {   // v8.19g296ba：次数可传（开关开=1 次，关=4 次）
            tries++
            // ① 坐标匹配（最可信）：排除自身，全窗口找 bounds 覆盖 YOLO 检测点的 EditText
            if (useTarget) {
                rootInActiveWindow?.let { root ->
                    if (root.packageName?.toString() != self) node = findEditableAt(root, targetX, targetY)
                }
                if (node == null) {
                    for (w in windows) {
                        if (node != null) break
                        try {
                            val r = w.root ?: continue
                            if (r.packageName?.toString() == self) continue
                            node = findEditableAt(r, targetX, targetY)
                        } catch (_: Exception) {}
                    }
                }
            }
            // ② 包名白名单：光遇官服/渠道/国际服
            if (node == null) {
                rootInActiveWindow?.let { root ->
                    if (isGame(root.packageName?.toString())) node = findEditable(root)
                }
                if (node == null) {
                    for (w in windows) {
                        if (node != null) break
                        try {
                            val r = w.root ?: continue
                            if (!isGame(r.packageName?.toString())) continue
                            node = findEditable(r)
                        } catch (_: Exception) {}
                    }
                }
            }
            // ③ 宽松回退（仅排除自身），打一次警告——包名规则未覆盖时的最后手段
            if (node == null) {
                if (!warnedFallback) {
                    warnedFallback = true
                    val pkgs = try {
                        windows.mapNotNull { w -> try { w.root?.packageName?.toString() } catch (_: Exception) { null } }
                    } catch (_: Exception) { emptyList() }
                    Logx.i("v8.18g114 坐标与白名单均未命中($pkgs)，回退宽松检索（仅排除自身）")
                }
                rootInActiveWindow?.let { root ->
                    if (root.packageName?.toString() != self) node = findEditable(root)
                }
                if (node == null) {
                    for (w in windows) {
                        if (node != null) break
                        try {
                            val r = w.root ?: continue
                            if (r.packageName?.toString() == self) continue
                            node = findEditable(r)
                        } catch (_: Exception) {}
                    }
                }
            }
            if (node == null && tries < 8) {
                try { Thread.sleep(250) } catch (_: InterruptedException) {}   // v8.19g296bv2：500 → 250
            }
        }
        val n = node ?: run {
            copyToClipboard(text)
            // v8.18g111：打印窗口实况——用于定位"为什么遍历了所有窗口仍找不到 EditText"。
            // 判读：若列表里看不到游戏包名 → 窗口被整个顶掉；若同时出现输入法包名 → 键盘窗口占了节点树。
            val pkgs = try {
                windows.mapNotNull { w -> try { w.root?.packageName?.toString() } catch (_: Exception) { null } }
            } catch (_: Exception) { emptyList() }
            val active = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
            // v8.19g130：原文案是"文本已复制到剪贴板（将尝试长按粘贴）"——**这是句空话**：
            // 本函数把文本放进剪贴板后直接 return false，调用方收到 false 就中止发送，
            // 从来没有任何一方去长按粘贴（ActionExecutor.sendChat 里那套长按粘贴是**死代码**，
            // 零调用点）。日志承诺了不存在的兜底，反而把排查方向带偏。改为如实描述。
            Logx.i("未找到可编辑节点（已全窗口检索×3，已排除自身），已复制到剪贴板但**不会**长按粘贴（本路径无此兜底）｜" +
                "windows=${windows.size} 窗口包名=$pkgs active=$active")
            // v8.19g130 诊断增强：一次把"为什么找不到"打全，避免反复猜——
            // · 各窗口的 节点总数/可编辑节点数 → 区分「窗口没进树」还是「进了树但里面没有 EditText」
            // · 输入焦点落在哪 → 区分「焦点在游戏」还是「焦点在输入法（我们够不到）」
            // · 当前输入法包名 → 确认是否第三方输入法(搜狗/百度)把输入框放进了自己的窗口
            val detail = try {
                windows.joinToString(" ; ") { w ->
                    val r = try { w.root } catch (_: Exception) { null }
                    val p = try { r?.packageName?.toString() } catch (_: Exception) { null } ?: "?"
                    var total = 0
                    var edit = 0
                    val sample = StringBuilder()
                    try {
                        val stack = java.util.ArrayDeque<AccessibilityNodeInfo>()
                        if (r != null) stack.addLast(r)
                        while (stack.isNotEmpty() && total < 400) {
                            val cur = stack.removeLast()
                            total++
                            if (cur.isEditable) edit++
                            // v8.19g296cc5：游戏窗口节点内容抽样（前 12 个非空节点）——定位 MIUI 裁剪/副窗口内容
                            if (isSkyPackage(p) && sample.length < 900) {   // v8.19g296cc8：统一入口
                                val tx = cur.text?.toString()?.trim() ?: ""
                                val cd = cur.contentDescription?.toString()?.trim() ?: ""
                                if (tx.isNotEmpty() || cd.isNotEmpty()) {
                                    sample.append(" <").append(cur.className).append('>').append(if (tx.isNotEmpty()) tx.take(30) else "[desc]$cd".take(30))
                                }
                            }
                            for (i in 0 until cur.childCount) cur.getChild(i)?.let { stack.addLast(it) }
                        }
                    } catch (_: Exception) {}
                    val sampleTag = if (sample.isNotEmpty()) " 内容[$sample]" else ""
                    "$p(root=${r != null},节点=$total,可编辑=$edit)$sampleTag"
                }
            } catch (_: Exception) { "?" }
            val focus = try {
                findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
                    "${it.packageName}/${it.className}(edit=${it.isEditable})"
                }
            } catch (_: Exception) { null }
            val ime = try {
                android.provider.Settings.Secure.getString(
                    contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
                )
            } catch (_: Exception) { null }
            Logx.i(" 找不到输入框诊断｜窗口明细[$detail]｜焦点输入=$focus｜当前输入法=$ime")
            return false
        }
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            // v8.18g113：写入目标身份——一眼验证没写进自己家
            Logx.ok("已通过节点写入文本｜pkg=${n.packageName} class=${n.className}")
            return true
        }
        copyToClipboard(text)
        if (n.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
            // v8.19g131 日志整改：原文是 `✓ 已通过剪贴板粘贴文本`——**名不副实**。
            // ACTION_PASTE 返回 true 只代表"粘贴请求被系统接受"，**不代表内容真的进了输入框**
            // （节点不可聚焦、输入框未聚焦、剪贴板权限受限，都可能让它返回 true 却没粘上）。
            // 原来这句话会让人以为"已经写好了"，从而忽略后面"发送后游戏里什么都没有"的现象。
            Logx.ok("已提交粘贴请求（ACTION_PASTE 被接受；内容是否真进输入框未经校验）")
            return true
        }
        copyToClipboard(text)
        // v8.19g131 日志整改：原文 `（将尝试长按粘贴）` 是**空头支票**——本函数复制完就 return false，
        // 调用方收到 false 直接中止，从来没有任何一方去长按粘贴（那套实现在 ActionExecutor 里，是死代码）。
        Logx.i("节点写入与粘贴均未成功，文本已留在剪贴板（本函数无长按粘贴兜底，到此为止）")
        return false
    }

    fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("skyai", text))
    }

    /**
     * 直接向当前聚焦输入框填入文本（无需长按、无需可编辑节点）。
     * 走系统 `input text` 命令（UTF-8，空格用 %s 转义）。
     * 注：部分 ROM 会限制 shell 权限，失败返回 false。
     */
    fun inputTextViaShell(text: String): Boolean {
        if (text.isEmpty()) return false
        // v8.18g81：input text 命令底层走 KeyCharacterMap，**只支持 ASCII**——中文会被静默丢弃
        // 但命令仍返回成功（exit 0）→ 日志假报"填入成功"，实际输入框是空的（模拟器实锤：
        // 日志"✓ 直接填入成功（input text）"+"✓ 消息已发送"，游戏里什么都没有）。
        // 含非 ASCII（中文等）时直接跳过，交给节点写入（ACTION_SET_TEXT 完整支持 Unicode）。
        if (text.any { it.code > 127 }) {
            Logx.i("含中文/非 ASCII，跳过 shell 填入（input text 不支持），走节点写入")
            return false
        }
        return try {
            // shell 安全转义：双引号包裹 + 转义特殊字符
            val escaped = text
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("$", "\\$")
                .replace("`", "\\`")
                .replace(" ", "%s") // input text 用 %s 表示空格
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "input text \"$escaped\""))
            p.waitFor()
            val ok = p.exitValue() == 0
            // v8.19g131 日志整改：原文 `…转入长按粘贴方案` 是空头支票——调用方并不会去长按粘贴。
            // 而且 exit 非 0 只是"命令没跑成"，具体原因（权限/命令不存在）这里判不出来，不要编。
            if (!ok) Logx.i("input text 命令执行失败（退出码非 0，shell 权限可能受限）")
            ok
        } catch (e: Exception) {
            Logx.i("input text 命令执行异常：${e.message?.take(40)}")
            false
        }
    }

    /** 在节点树中查找文字包含指定关键词的节点并点击（用于系统的"粘贴"气泡菜单等） */
    fun clickNodeByTexts(keywords: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        for (k in keywords) {
            val list = root.findAccessibilityNodeInfosByText(k) ?: continue
            for (n in list) {
                var cur: AccessibilityNodeInfo? = n
                var depth = 0
                while (cur != null && depth < 5) {
                    if (cur.isClickable) {
                        if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            Logx.ok("已点击节点「$k」")
                            return true
                        }
                    }
                    cur = cur.parent
                    depth++
                }
            }
        }
        return false
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable || node.className?.contains("EditText") == true) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val r = findEditable(c)
            if (r != null) return r
        }
        return null
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

    /**
     * v8.19g295c：**读光遇窗口里的全部文字节点（带 y 千分比坐标）**。
     * 背景：剪贴板路线实测全空（Android 10+ 后台限制）；面板文字在节点树里可读。
     * v8.19g295d：不再自作主张取"最靠底部"（01:36 实测 3 次里 2 次拿到鲸宝自己的
     * 消息读回/名字行 → 答非所问）——改为**全量返回**，由调用方按相似度挑条目。
     */
    /**
     * v8.19g296cei：**诊断版读树** —— 同时收 text / contentDescription / className，
     * 用来查"名字到底在哪一层"（用户 2026-11-13 00:00「找找看能不能找到名字」）。
     * 返回 (内容, y千分比, 来源标记)。**只用于诊断日志，不参与业务判定。**
     */
    /** 节点树的一行：文本 + 屏幕矩形（千分位）+ 来源 */
    data class PanelRow(val text: String, val x: Int, val y: Int, val w: Int, val h: Int, val src: String)

    /**
     * 读节点树全部可见文本（含坐标）。
     * 用户 2026-12-07：名字要能对上人 —— 只有 y 不够，必须带 x/w/h。
     */
    fun readPanelRows(): List<PanelRow> {
        return try {
            val out = mutableListOf<PanelRow>()
            val hh = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            val ww = com.skyai.assistant.core.Screen.gameWidth.coerceAtLeast(1)
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo) {
                val tx = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                val use = when {
                    tx.isNotEmpty() -> tx
                    cd.isNotEmpty() -> cd
                    else -> ""
                }
                if (use.isNotEmpty() && use.length in 1..60) {
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (r.height() > 0 && r.width() > 0) {
                        val src = if (tx.isNotEmpty()) "T" else "D"
                        out.add(
                            PanelRow(
                                use,
                                (r.centerX() * 1000 / ww),
                                (r.centerY() * 1000 / hh),
                                (r.width() * 1000 / ww),
                                (r.height() * 1000 / hh),
                                src
                            )
                        )
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
            }
            for (w in windows) {
                val r = try { w.root } catch (_: Exception) { null } ?: continue
                val wp = r.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue
                walk(r)
            }
            out.distinctBy { it.text to (it.y / 10) }
        } catch (_: Exception) { emptyList() }
    }

    fun readPanelTextsDiag(): List<Triple<String, Int, String>> {
        return try {
            val out = mutableListOf<Triple<String, Int, String>>()
            val h = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo) {
                val tx = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                val use = when {
                    tx.isNotEmpty() -> tx
                    cd.isNotEmpty() -> cd
                    else -> ""
                }
                if (use.isNotEmpty() && use.length in 1..60) {
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (r.height() > 0 && r.width() > 0) {
                        val src = if (tx.isNotEmpty()) "T" else "D"
                        val cls = (n.className?.toString() ?: "").substringAfterLast('.')
                        out.add(Triple(use, r.centerY() * 1000 / h, "$src:${cls.take(10)}"))
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
            }
            for (w in windows) {
                val r = try { w.root } catch (_: Exception) { null } ?: continue
                val wp = r.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue
                walk(r)
            }
            out.distinctBy { it.first to (it.second / 10) }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * v8.19g296cg156（用户 12-01「要 100%，不是靠规则接近 100%」）：**节点树结构采样**。
     *
     * 打：DFS 序号 / **父节点序号** / 层级深度 / 文本 / y / x / h / w / class / viewId。
     * 用途：确定「头顶气泡」和「名字标签」在树里**是不是同一个父容器的兄弟节点**。
     *  · 如果是 → 配对可以做到 100%（不依赖屏幕坐标，玩家跑动也不影响）
     *  · 如果不是 → 才能确认"某些帧根本拿不到说话人"，只能未知
     *
     * 老日志只能看到按 DFS 排的文本，看不到父子层级；这一条补上这个信息。
     */
    fun panelTreeDiag(max: Int = 50): String {
        return try {
            val sb = StringBuilder()
            val hh = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            val ww = com.skyai.assistant.core.Screen.gameWidth.coerceAtLeast(1)
            var idx = 0
            fun walk(n: AccessibilityNodeInfo, depth: Int, parent: Int) {
                if (idx >= max) return
                val tx = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                val r = android.graphics.Rect()
                n.getBoundsInScreen(r)
                var mySeq = parent
                if ((tx.isNotEmpty() || cd.isNotEmpty()) && r.height() > 0 && r.width() > 0) {
                    idx++
                    mySeq = idx
                    sb.append("#").append(idx).append(" p").append(parent).append(" d").append(depth)
                        .append(" h").append(r.height()).append(" w").append(r.width())
                        .append(" y").append(r.centerY() * 1000 / hh)
                        .append(" x").append(r.left * 1000 / ww)
                        .append(" cls=").append((n.className?.toString() ?: "?").substringAfterLast('.'))
                        .append(" vid=").append(n.viewIdResourceName ?: "-")
                        .append(" kids=").append(n.childCount)
                        .append(" 「").append((if (tx.isNotEmpty()) tx else cd).take(20)).append("」\n")
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1, mySeq) }
            }
            for (w in windows) {
                val r = try { w.root } catch (_: Exception) { null } ?: continue
                val wp = r.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue
                walk(r, 0, 0)
            }
            sb.toString()
        } catch (_: Exception) { "" }
    }

    /**
     * v8.19g296cel：**全节点 dump**（诊断专用）——把游戏窗口里每个节点打成
     * `class|text|desc|bounds`，用来定位「玩家名字」到底在哪个控件/哪一层。
     * 用户 2026-11-13 00:05：名字和说话应该同时出现，那它必然在某一层节点里。
     * 只在树行变化时打一次（限流 30s），最多 60 条。
     */
    fun dumpAllNodes(): List<String> {
        return try {
            val out = mutableListOf<String>()
            val h = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
                if (out.size >= 60) return
                val cls = (n.className?.toString() ?: "?").substringAfterLast('.')
                val tx = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                val r = android.graphics.Rect()
                n.getBoundsInScreen(r)
                out.add("$cls|${tx.take(18)}|${cd.take(18)}|${r.left},${r.top},${r.right},${r.bottom}@${r.centerY() * 1000 / h}")
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
            }
            for (w in windows) {
                val r = try { w.root } catch (_: Exception) { null } ?: continue
                val wp = r.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue
                out.add("--- windows:${w.id} type=${w.type} ---")
                walk(r, 0)
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    /**
     * v8.19g296cf4：**带 x 的树行**（text, y‰, x起点‰）——名字推导需要"同列"判据。
     *  readPanelTexts() 只有 y，speakerOfRow3 的 x 对齐永远不成立 → 名字恒回落"在场玩家"。
     *  与 readPanelTexts 同一套 walk，只是多记一个 r.left。
     */
    fun readPanelTexts3(): List<Triple<String, Int, Int>> {
        return try {
            val out = mutableListOf<Triple<String, Int, Int>>()
            val h = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            val w = com.skyai.assistant.core.Screen.gameWidth.coerceAtLeast(1)
            fun walk3(n: AccessibilityNodeInfo) {
                val txt = n.text?.toString()?.trim()
                if (!txt.isNullOrEmpty() && txt.length in 1..80 &&
                    n.className?.toString()?.contains("TextView") == true) {
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (r.height() > 0 && r.width() > 0) {
                        out.add(Triple(txt, r.centerY() * 1000 / h, r.left * 1000 / w))
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { walk3(it) }
                }
            }
            for (win in windows) {
                val root = try { win.root } catch (_: Exception) { null } ?: continue
                val wp = root.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue
                walk3(root)
            }
            out.distinctBy { it.first to (it.second / 10) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * v8.19g296cg44（用户 2026-11-21 10:08：「名字在另一个图层！我们本身就可以在树里拿到真实的名字」）：
     * **带 bounds 高度的树行** —— 光遇聊天面板里每条消息上方有一行"名字"TextView（字体明显更小），
     * 名字和消息是两个不同的节点。原 readPanelTexts3 只取 text/y/x，把"字体高度"这个最硬的
     * 区分信号丢了 → 名字行被当普通消息吃掉。
     * 现在返回 text/y/x 以及节点高度像素，由 LocalJudge 按"高度小 + 紧贴消息上方"配对。
     */
    data class RowX(val text: String, val y: Int, val x: Int, val h: Int,
                    val viewId: String = "", val desc: String = "", val kids: Int = 0,
                    /** v8.19g296cg53：节点**像素宽度**——名字行=名字自然宽度，内容行=文字宽度。
                     *  字号不同时"每字宽度"不同，是除高度外第二个不靠猜的判据。 */
                    val w: Int = 0)

    fun readPanelRowsX(): List<RowX> {
        return try {
            val out = mutableListOf<RowX>()
            val hh = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            val ww = com.skyai.assistant.core.Screen.gameWidth.coerceAtLeast(1)
            fun walkX(n: AccessibilityNodeInfo) {
                val txt = n.text?.toString()?.trim()
                if (!txt.isNullOrEmpty() && txt.length in 1..80 &&
                    n.className?.toString()?.contains("TextView") == true) {
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (r.height() > 0 && r.width() > 0) {
                        out.add(RowX(txt, r.centerY() * 1000 / hh, r.left * 1000 / ww, r.height(),
                            n.viewIdResourceName ?: "", n.contentDescription?.toString()?.take(24) ?: "",
                            n.childCount, r.width()))
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { walkX(it) }
                }
            }
            for (win in windows) {
                val root = try { win.root } catch (_: Exception) { null } ?: continue
                val wp = root.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue
                walkX(root)
            }
            out.distinctBy { it.text to (it.y / 10) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun readPanelTexts(): List<Pair<String, Int>> {        return try {
            val out = mutableListOf<Pair<String, Int>>()
            val h = com.skyai.assistant.core.Screen.gameHeight.coerceAtLeast(1)
            fun walk(n: AccessibilityNodeInfo) {
                val t = n.text?.toString()?.trim()
                if (!t.isNullOrEmpty() && t.length in 1..80 &&
                    n.className?.toString()?.contains("TextView") == true) {
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (r.height() > 0 && r.width() > 0) {
                        out.add(t to (r.centerY() * 1000 / h))
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { walk(it) }
                }
            }
            for (w in windows) {
                val r = try { w.root } catch (_: Exception) { null } ?: continue
                // v8.19g296cc7：**致命 bug 修复**——原来是 != "com.netease.sky" 精确匹配，
                //   渠道服包（com.netease.sky.vivo / .huawei / .bilibili ...）全部被扔掉 →
                //   树永远读 0 条（小米机 21:31 实弹：写入能成功（宽松检索）、读树永远空，
                //   根因就是这一行）。改前缀匹配，官方包+全部渠道服通吃。
                val wp = r.packageName?.toString() ?: continue
                if (!isSkyPackage(wp)) continue   // v8.19g296cc8：统一入口
                walk(r)
            }
            out.distinctBy { it.first to (it.second / 10) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * v8.19g291：**让输入法自己执行「发送/回车」动作**（API 30+，**零触摸**）。
     *
     * 为什么必须有这条路：部分机型把输入法的发送键画在**系统手势区**上（屏幕最底部），
     * 任何"点那里"的动作都会被系统判成上滑 → HOME → 发完消息游戏被顶回桌面（进程都还活着）。
     * 改阈值救不了——那本来就是发送键的真实位置。唯一出路是**不碰屏幕**：
     * 对输入框节点执行 ACTION_IME_ENTER，等于让输入法按了发送键，不产生任何触摸事件。
     *
     * 注意：返回 true 只代表"系统接受了这个动作"，**不代表消息真发出去了**——
     * 调用方必须用 editTextCleared() 复核（见 TemplateCoordinator 发送③）。
     */
    fun imeEnter(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            Logx.i("IME 发送动作：API ${android.os.Build.VERSION.SDK_INT} < 30，不支持，跳过")
            return false
        }
        return try {
            var node: AccessibilityNodeInfo? = rootInActiveWindow?.let { findEditable(it) }
            if (node == null) {
                // 和 inputText 同款兜底：遍历其它窗口（游戏窗口不一定在 active window）
                for (w in windows) {
                    if (node != null) break
                    try {
                        val r = w.root ?: continue
                        if (r.packageName?.toString() == packageName) continue
                        node = findEditable(r)
                    } catch (_: Exception) {}
                }
            }
            val n = node ?: run {
                Logx.i("IME 发送动作：没找到可编辑节点，跳过")
                return false
            }
            val ok = n.performAction(0x01020085)   // AccessibilityAction.ACTION_IME_ENTER
            // v8.19g292：**false 必须留日志** —— 22:43 实测教训：返回 false 时静默返回，
            // 导致"开关开着却走了坐标点击"完全无迹可查（输入框节点不支持 IME 动作是常见情况）
            if (ok) Logx.i("IME 发送动作已被系统接受（零触摸，不经过系统手势区）")
            else {
                val acts = n.actionList?.joinToString(",") { it.id.toString().substringAfterLast('.') } ?: ""
                Logx.i("IME 发送动作被节点拒绝（可用动作: $acts）→ 继续走下一条通道")
            }
            ok
        } catch (e: Exception) {
            Logx.err("IME 发送动作异常：${e.message}")
            false
        }
    }

    /**
     * v8.19g291：复核「输入框是否已经空了」——用来验证 IME 发送动作是否真的把消息发出去了。
     * 光遇发送成功后输入框会被清空；若仍有文字说明没发出去（或输入法忽略了 IME 动作）。
     */
    fun editTextCleared(): Boolean {
        return try {
            val n = rootInActiveWindow?.let { findEditable(it) } ?: return false
            val t = n.text?.toString()?.trim() ?: ""
            t.isEmpty()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * v8.19g296z：**点击输入法窗口的发送键节点**（零触摸）——18:35 实弹结论：
     *   IME 动作被节点拒绝、keyevent 66 从应用进程静默失败（无注入权限），
     *   唯一可行的零触摸 = 输入法窗口本身在无障碍树里，对它的发送键 ACTION_CLICK。
     *   搜狗发送键多半是图标+content-desc（clickNodeByTexts 按 text 找不到它），
     *   这里按 text+desc 模糊匹配（发送/send/↵/回车/换行），找到就 ACTION_CLICK。
     */
    fun clickImeSendNode(): Boolean {
        val kws = listOf("发送", "send", "↵", "回车", "换行", "enter")
        return try {
            // 诊断：列出无障碍服务当前能看到的全部窗口（查输入法窗口为何缺席）
            Logx.i(" 窗口清单：" + windows.mapNotNull { w ->
                try { (w.root?.packageName?.toString() ?: "?") + "(act=" + w.isActive + ",foc=" + w.isFocused + ")" } catch (_: Exception) { null }
            }.joinToString(" ; "))
            var clicked: String? = null
            outer@ for (w in windows) {
                val r = try { w.root } catch (_: Exception) { continue } ?: continue
                val pkg = r.packageName?.toString() ?: continue
                // 输入法窗口：既不是自己也不是游戏
                if (pkg == packageName || isSkyPackage(pkg)) continue   // v8.19g296cc8：统一入口
                val st = ArrayDeque<AccessibilityNodeInfo>()
                st.add(r)
                while (st.isNotEmpty()) {
                    val c = st.removeFirst()
                    val txt = (c.text?.toString() ?: "") + "|" + (c.contentDescription?.toString() ?: "")
                    val low = txt.lowercase()
                    if (c.isClickable && kws.any { low.contains(it) }) {
                        if (c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            clicked = txt.take(40)
                            break@outer
                        }
                    }
                    for (i in 0 until c.childCount) c.getChild(i)?.let { st.add(it) }
                }
            }
            // v8.19g296z5：诊断——清点输入法窗口的全部可点击节点（坐标/文字/desc），
            //   锁定发送键到底是哪个节点（18:53 窗口清单证实 sogou 窗口可见）
            try {
                val inv = mutableListOf<String>()
                for (w in windows) {
                    val r = try { w.root } catch (_: Exception) { continue } ?: continue
                    val pkg = r.packageName?.toString() ?: continue
                    if (pkg == packageName || isSkyPackage(pkg)) continue   // v8.19g296cc8：统一入口
                    val st = ArrayDeque<AccessibilityNodeInfo>()
                    st.add(r)
                    var guardN = 0
                    while (st.isNotEmpty() && inv.size < 12 && guardN < 400) {
                        guardN++
                        val c = st.removeFirst()
                        if (c.isClickable) {
                            val cr = android.graphics.Rect()
                            c.getBoundsInScreen(cr)
                            inv.add("(${cr.exactCenterX().toInt()},${cr.exactCenterY().toInt()})${cr.width()}x${cr.height()}" +
                                "[t=${c.text?.toString()?.take(8) ?: ""}][d=${c.contentDescription?.toString()?.take(8) ?: ""}]")
                        }
                        for (i in 0 until c.childCount) c.getChild(i)?.let { st.add(it) }
                    }
                }
                if (inv.isNotEmpty()) Logx.i(" 键盘可点击节点：${inv.joinToString(" ")}")
            } catch (_: Exception) {}
            // v8.19g296z3：**位置兜底**——纯图标皮肤（无 text 也无 desc）用右下角定则：
            //   任何输入法在发送状态下，右下角那个可点击节点就是发送键。
            if (clicked == null) {
                var best: AccessibilityNodeInfo? = null
                var bestScore = -1f
                for (w in windows) {
                    val r = try { w.root } catch (_: Exception) { continue } ?: continue
                    val pkg = r.packageName?.toString() ?: continue
                    if (pkg == packageName || isSkyPackage(pkg)) continue   // v8.19g296cc8：统一入口
                    val wr = android.graphics.Rect()
                    r.getBoundsInScreen(wr)
                    if (wr.height() < 100) continue   // 不是键盘窗口
                    val st = ArrayDeque<AccessibilityNodeInfo>()
                    st.add(r)
                    while (st.isNotEmpty()) {
                        val c = st.removeFirst()
                        if (c.isClickable) {
                            val cr = android.graphics.Rect()
                            c.getBoundsInScreen(cr)
                            val cx = cr.exactCenterX()
                            val cy = cr.exactCenterY()
                            // 右下半区（x > 键盘中线，y > 键盘上沿 55%）
                            if (cx > wr.left + wr.width() * 0.5f && cy > wr.top + wr.height() * 0.55f) {
                                val score = cx + cy
                                if (score > bestScore) { bestScore = score; best = c }
                            }
                        }
                        for (i in 0 until c.childCount) c.getChild(i)?.let { st.add(it) }
                    }
                }
                if (best != null && best.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    val br = android.graphics.Rect()
                    best.getBoundsInScreen(br)
                    Logx.i(" 位置兜底：点击输入法右下角节点 (${br.exactCenterX().toInt()},${br.exactCenterY().toInt()})")
                    clicked = "位置兜底"
                }
            }
            if (clicked != null) Logx.i(" 找到输入法发送键并点击：[$clicked]")
            else Logx.i(" 输入法窗口里没找到可点击的发送键（desc/文本/位置三路全空）")
            clicked != null
        } catch (e: Exception) {
            Logx.err(" 输入法发送键点击异常：${e.message}")
            false
        }
    }

    /**
     * v8.19g296w：**零输入法发送**——「发送消息时闪退」开关打开时的首发通道。
     * 前提：聊天输入框已出现在屏（调用方已点过聊天按钮），但**不点输入框、不唤出键盘**。
     * 流程：找到 EditText → ACTION_SET_TEXT 写入（无需焦点/键盘）→ ACTION_FOCUS 聚焦
     *   → pressEnter()（KEYCODE_ENTER 注入，全程零触摸）→ 校验输入框已清空 = 已发出。
     * 任何一步失败返回 false，由调用方收面板回退原流程。
     */
    fun trySendNoIme(text: String): Boolean {
        return try {
            var node: AccessibilityNodeInfo? = rootInActiveWindow?.let { findEditable(it) }
            if (node == null) {
                for (w in windows) {
                    if (node != null) break
                    try {
                        val r = w.root ?: continue
                        if (r.packageName?.toString() == packageName) continue
                        node = findEditable(r)
                    } catch (_: Exception) {}
                }
            }
            val n = node ?: run { Logx.i(" 零输入法：没找到输入框节点"); return false }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                Logx.i(" 零输入法：SET_TEXT 被节点拒绝")
                return false
            }
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            Thread.sleep(150)
            if (!pressEnter()) { Logx.i(" 零输入法：回车注入失败"); return false }
            Thread.sleep(900)
            val cleared = try {
                val n2 = rootInActiveWindow?.let { findEditable(it) }
                n2?.text?.toString()?.trim()?.isEmpty() ?: false
            } catch (_: Exception) { false }
            if (cleared) {
                Logx.i(" 零输入法：输入框已清空 = 消息已发出")
                return true
            }
            // bug复查修正：输入框读不到 ≠ 没发出——若回车注入其实成功而复检找不到节点，
            //   会误报失败 → 回退重发 = 消息重复。二次确认：窗口树里找刚发的文本，
            //   找到 = 已发出（消息进了聊天记录）。
            var echo = false
            for (w in windows) {
                try {
                    val r = w.root ?: continue
                    if (r.packageName?.toString() == packageName) continue
                    val st = ArrayDeque<AccessibilityNodeInfo>()
                    st.add(r)
                    while (st.isNotEmpty() && !echo) {
                        val c = st.removeFirst()
                        if (c.text?.toString()?.trim() == text) { echo = true; break }
                        for (i in 0 until c.childCount) c.getChild(i)?.let { st.add(it) }
                    }
                } catch (_: Exception) {}
            }
            if (echo) {
                Logx.i(" 零输入法：输入框读不到，但窗口树出现已发文本 = 已发出")
                return true
            }
            Logx.i(" 零输入法：输入框仍有文字且无已发回显 → 判定未发出")
            false
        } catch (e: Exception) {
            Logx.err(" 零输入法异常：${e.message}")
            false
        }
    }

    /** 模拟回车键发送（优先点节点找到「发送」按钮，回退走 shell keyevent） */
    fun pressEnter(): Boolean {
        if (clickNodeByTexts(listOf("发送", "Send", "確定", "送信", "OK"))) return true
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("input", "keyevent", "66"))
            p.waitFor()
            p.exitValue() == 0
        } catch (e: Exception) {
            Logx.err("模拟回车键失败：${e.message}")
            false
        }
    }
}
