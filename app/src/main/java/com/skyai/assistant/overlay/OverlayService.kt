package com.skyai.assistant.overlay

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import com.skyai.assistant.R
import com.skyai.assistant.CaptureAuthActivity
import com.skyai.assistant.brain.AutoEngine
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.coord.CalibrationEngine
import com.skyai.assistant.coord.CalibPoint
import com.skyai.assistant.coord.ManualCalibration
import com.skyai.assistant.coord.TemplateCoordinator
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Mood
import com.skyai.assistant.core.PersonaMemory
import com.skyai.assistant.core.Screen
import com.skyai.assistant.ScreenshotCalibActivity
import com.skyai.assistant.core.StatusHub
import android.widget.Toast
import kotlin.math.abs

/**
 * 悬浮窗控制台：游戏里不用切回 App 就能启停引擎、看实时日志。
 * 由一个可拖动的悬浮球 + 一个展开面板组成。
 */
class OverlayService : Service() {

    companion object {
        @Volatile
        var isShowing = false
            private set

        /** 面板画面预览是否处于折叠状态（持久化跨面板重建） */
        @Volatile
        var previewFolded = false

        // v8.18c：悬浮窗（球+面板）当前屏幕像素区域——供识别输入帧涂改、点击落点保护
        @Volatile
        var overlayRects: List<android.graphics.Rect> = emptyList()

        fun canDraw(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

        fun start(ctx: Context) {
            ctx.startService(Intent(ctx, OverlayService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private var ball: View? = null
    private var panel: View? = null
    private var tvLog: TextView? = null
    private var tvState: TextView? = null
    private var tvActivity: TextView? = null
    /** v8.19g158：当前情绪（挂在「当前行为」右侧同一行，情绪波动关闭时 GONE） */
    private var tvMood: TextView? = null
    private var tvPreviewInfo: TextView? = null
    private var ivPreview: ImageView? = null
    private var scLog: ScrollView? = null
    private var btnToggle: Button? = null
    private var tvCalibStatus: TextView? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var previewPolling = false
    /** v8.19g158：情绪轮询开关（情绪 15~45 分钟才换一次，5s 刷一遍足够） */
    private var moodPolling = false
    /** 上次显示的情绪文本，用于去重（没变就不 setText） */
    private var moodShown = ""

    private val previewRunnable = object : Runnable {
        override fun run() {
            refreshPreview()
            if (previewPolling) uiHandler.postDelayed(this, 1200)
        }
    }

    private val moodRunnable = object : Runnable {
        override fun run() {
            refreshMood()
            if (moodPolling) uiHandler.postDelayed(this, 5000)
        }
    }

    private val logListener: (String) -> Unit = { line ->
        val tv = tvLog
        // 悬浮窗只显示回复相关日志，过滤行为分析/深度思考日志（避免刷屏）
        if (tv != null && (line.isEmpty() || !Logx.isAI(line))) {
            if (line.isEmpty()) tv.text = "" else tv.append(if (tv.text.isEmpty()) line else "\n$line")
            scLog?.post { scLog?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Config.init(this) // 进程冷启动时确保配置已初始化（否则校准保存会崩溃导致校准丢失）
        PersonaMemory.init(this)
        // v8.19g296cg139：服务自启（没经过 MainActivity）时也要拉起人像定时总结（幂等）
        try { com.skyai.assistant.brain.ChatSummarizer.start() } catch (_: Throwable) {}
        // v8.19g292：**升级为前台服务** —— 根因（2026-10-29 logcat 实锤）：
        //   OplusHansManager（OPPO/一加后台冻结管理器）每 5 秒评估一次，
        //   鲸宝只有悬浮窗+无障碍、没有前台服务 → importance=floatWindow → 被反复冻结/解冻。
        //   冻结瞬间无障碍服务 onInterrupt（日志里的"服务已断开"每 10~70 秒一次），
        //   正在派发的 dispatchGesture 被系统取消 → 用户看到"发完消息画面上滑回桌面"。
        //   前台服务把 importance 提到 foregroundService，Hans 不再动它。
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(android.app.NotificationChannel(
                    "skyai_foreground", "鲸宝常驻", android.app.NotificationManager.IMPORTANCE_MIN))
            }
            val pi = android.app.PendingIntent.getActivity(
                this, 0,
                android.content.Intent(this, com.skyai.assistant.MainActivity::class.java),
                if (android.os.Build.VERSION.SDK_INT >= 31)
                    android.app.PendingIntent.FLAG_IMMUTABLE else 0)
            val noti = android.app.Notification.Builder(this, "skyai_foreground")
                .setContentTitle("鲸宝运行中")
                .setContentText("点按返回鲸宝")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setOngoing(true)
            val type = if (android.os.Build.VERSION.SDK_INT >= 34)
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            if (android.os.Build.VERSION.SDK_INT >= 29 && type != 0)
                startForeground(2001, noti.build(), type)
            else
                startForeground(2001, noti.build())
            Logx.i("悬浮窗服务已升级前台（防后台冻结）")
        } catch (e: Exception) {
            Logx.err("前台服务升级失败：${e.message}（不影响悬浮窗，但可能被系统冻结）")
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (!canDraw(this)) {
            Logx.err("悬浮窗权限未授予，控制台无法显示")
            stopSelf()
            return
        }
        TemplateCoordinator.load(this)
        showBall()
        isShowing = true
        Logx.addListener(logListener)
        AutoEngine.onStateChanged = { r -> tvState?.post { refreshState(r) } }
        // 画面深度分析结论 → 悬浮球"当前行为"展示
        AutoEngine.onActivityChanged = { act ->
            tvActivity?.post { tvActivity?.text = "当前行为：$act" }
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun refreshOverlayRects() {
        val list = mutableListOf<android.graphics.Rect>()
        (ball?.layoutParams as? WindowManager.LayoutParams)?.let {
            list.add(android.graphics.Rect(it.x - dp(6), it.y - dp(6), it.x + dp(53), it.y + dp(53)))
        }
        val p = panel
        (p?.layoutParams as? WindowManager.LayoutParams)?.let {
            // v8.19g163：**改用面板的真实测量尺寸**，不再写死 dp(244) × dp(460)。
            // 面板是 wrap_content 高，实测内容合计 ≈534dp > 460dp → **底部那 ~74dp 从来没被涂掉**，
            // 而底部正是 scLog 日志区，里面滚动的日志文本形如「引擎：已停止」——
            // 命中 NameLearner 的冒号前缀硬信号 `^(汉字{1,4})[：:]`（**一次就学**，不走 AI 验证）
            // → 「引擎」被直接收编进人名表。这就是"高频自己加人名"的根因。
            val w = if (p.width > 0) p.width else dp(244)
            val h = if (p.height > 0) p.height else dp(460)
            list.add(android.graphics.Rect(it.x - dp(4), it.y - dp(4), it.x + w + dp(4), it.y + h + dp(4)))
        }
        overlayRects = list
        // v8.19g163：面板刚 addView 时 width/height 还是 0 → 下一帧再量一次；
        // 否则会退回写死的 dp(244)×dp(460)，底部又漏出日志区。
        val pv = panel
        if (pv != null && (pv.width <= 0 || pv.height <= 0)) {
            pv.post { refreshOverlayRects() }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showBall() {
        val v = View.inflate(this, R.layout.view_float_ball, null)
        val lp = WindowManager.LayoutParams(
            dp(47), dp(47), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 12
            y = 320
        }

        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        var moved = false

        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    lp.x = startX + dx.toInt()
                    lp.y = startY + dy.toInt()
                    wm.updateViewLayout(v, lp)
                    refreshOverlayRects()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) togglePanel(lp.x, lp.y)
                    true
                }
                else -> false
            }
        }

        wm.addView(v, lp)
        ball = v
        refreshOverlayRects()
    }

    @SuppressLint("InflateParams")
    private fun togglePanel(bx: Int, by: Int) {
        if (panel != null) {
            removePanel()
            return
        }
        val v = LayoutInflater.from(this).inflate(R.layout.view_float_panel, null)
        val lp = WindowManager.LayoutParams(
            dp(240), WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bx + dp(56)
            y = by
        }

        tvLog = v.findViewById(R.id.tvLog)
        tvState = v.findViewById(R.id.tvState)
        tvActivity = v.findViewById(R.id.tvActivity)
        tvMood = v.findViewById(R.id.tvMood)
        tvCalibStatus = v.findViewById(R.id.tvCalibStatus)
        tvPreviewInfo = v.findViewById(R.id.tvPreviewInfo)
        ivPreview = v.findViewById(R.id.ivPreview)
        scLog = v.findViewById(R.id.scLog)
        btnToggle = v.findViewById(R.id.btnToggle)

        tvLog?.text = Logx.dump()
        refreshState(AutoEngine.running)
        refreshCalibStatus()
        refreshPreview()
        if (!previewPolling) {
            previewPolling = true
            uiHandler.post(previewRunnable)
        }
        refreshMood()
        if (!moodPolling) {
            moodPolling = true
            uiHandler.post(moodRunnable)
        }
        // 恢复折叠状态
        if (previewFolded) togglePreview()

        btnToggle?.setOnClickListener { onToggleEngine() }
        val btnTest = v.findViewById<Button>(R.id.btnTest)
        btnTest.text = if (Config.shotCalibEnabled && Config.shotCalibDone)
            "截图校准已启用 ✓" else "启用截图校准方案"
        btnTest.setOnClickListener {
            if (Config.shotCalibDone) {
                Config.shotCalibEnabled = true
                btnTest.text = "截图校准已启用 ✓"
                Logx.ok("截图校准方案已启用：点击优先使用截图坐标")
                refreshCalibStatus()
            } else {
                Logx.err("截图校准未完成，请先在“我的 → 截图校准”上传截图标点")
                try {
                    val i = Intent(this, ScreenshotCalibActivity::class.java)
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                } catch (e: Exception) {
                    Logx.err("无法打开截图校准：${e.message}")
                }
            }
        }
        v.findViewById<Button>(R.id.btnClear).setOnClickListener {
            AutoEngine.resetMemory()
            Logx.clear()
        }
        // 「折叠预览」按钮：折叠/展开画面预览区，避免遮挡下方日志（收起整个面板请点悬浮球）
        v.findViewById<Button>(R.id.btnHide).setOnClickListener { togglePreview() }
        // 「测试发送」按钮：收起悬浮窗 → 自动发测试文本验证聊天步骤功能
        v.findViewById<Button>(R.id.btnTestSend).setOnClickListener {
            removePanel()
            TemplateCoordinator.sendChat("你好呀~", this)
            // v8.19g296ccj：**测试发送也要登记"自己说过"**——没登记的话，之后朋友发同文
            //  「你好呀~」会被判定链当回声吞掉（12:16 主手机实弹：朋友你好呀~ 没被回）。
            com.skyai.assistant.brain.AutoEngine.markTestSent("你好呀~")
        }
        // v1.2：「一键校准 / 手动校准」按钮已从悬浮窗移除（平日基本不用），
        // 校准统一走「我的 → 截图校准」+ 上方「启用截图校准方案」；runCalibration /
        // ManualCalibration 逻辑保留备用，仅不再提供面板入口。
        // 「行为测验」按钮：开/关训练好的行为策略模型预测（预览与效果图画靶心）
        // v8.17i：功能移入 设置→技能库（默认开启），悬浮窗不再放
        val btnBehavior = v.findViewById<Button>(R.id.btnBehavior)
        btnBehavior.visibility = View.GONE
        btnBehavior.text = if (Config.behaviorTest) " 行为测验：开" else " 行为测验：关"
        btnBehavior.setOnClickListener {
            Config.behaviorTest = !Config.behaviorTest
            btnBehavior.text = if (Config.behaviorTest) " 行为测验：开" else " 行为测验：关"
            Logx.ok(if (Config.behaviorTest)
                "行为测验已开启：每轮巡检预测点击点，预览/效果图显示红色靶心"
            else "行为测验已关闭")
        }
        // 「行为执行」按钮：判断层选意图后，行为模型点位可做真实点击
        // v8.17i：功能移入 设置→技能库（默认开启），悬浮窗不再放
        // v8.18g35：「自动跑图」按钮已随功能移除（原 btnAutoDrive）
        val btnBehaviorExec = v.findViewById<Button>(R.id.btnBehaviorExec)
        btnBehaviorExec.visibility = View.GONE
        btnBehaviorExec.text = if (Config.behaviorExecute) " 行为执行：开" else " 行为执行：关"
        btnBehaviorExec.setOnClickListener {
            Config.behaviorExecute = !Config.behaviorExecute
            if (Config.behaviorExecute) Config.behaviorTest = true
            btnBehaviorExec.text = if (Config.behaviorExecute) " 行为执行：开" else " 行为执行：关"
            btnBehavior.text = if (Config.behaviorTest) " 行为测验：开" else " 行为测验：关"
            Logx.ok(if (Config.behaviorExecute)
                "行为执行已开启：只有判断层行动意图、高置信度且点位接近目标时才点击"
            else "行为执行已关闭：只预测，不再点击")
        }
        // 「保存校准」按钮：确认拖动调整后的各点位置
        v.findViewById<Button>(R.id.btnSaveCalib).setOnClickListener {
            ManualCalibration.confirm()
        }

        wm.addView(v, lp)
        panel = v
        refreshOverlayRects()
        scLog?.post { scLog?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshState(running: Boolean) {
        tvState?.text = if (running) "引擎：运行中 ✓" else "引擎：已停止"
        tvState?.setTextColor(
            android.graphics.Color.rgb(
                if (running) 0x4A else 0xFF,
                if (running) 0xDE else 0xC6,
                if (running) 0x80 else 0x5C
            )
        )
        btnToggle?.text = if (running) "停止引擎" else "启动引擎"
    }

    /** 启动/停止引擎。启动失败时给出具体原因，并自动拉起录屏授权（无需回主界面）。 */
    private fun onToggleEngine() {
        val wasRunning = AutoEngine.running
        if (wasRunning) {
            AutoEngine.stop()
            refreshState(AutoEngine.running)
            return
        }
        val started = AutoEngine.start(this)
        refreshState(AutoEngine.running)
        if (started) {
            Logx.ok("引擎已启动，自动收起悬浮面板（点悬浮球可再次打开）")
            removePanel()
            return
        }
        // 启动失败：定位原因并给反馈
        val capOk = CaptureService.isReady
        val accOk = com.skyai.assistant.acc.SkyAccessibilityService.isRunning ||
            com.skyai.assistant.acc.SkyAccessibilityService.isEnabledInSettings(this)
        when {
            !capOk -> {
                Logx.err("启动失败：录屏会话未在运行（Android 14 起每次授权只生效一次）。正在自动弹出授权窗口，请点「允许」")
                Toast.makeText(this, "请先授权录屏（弹窗点允许）", Toast.LENGTH_LONG).show()
                requestCaptureAuth()
            }
            !accOk -> {
                Logx.err("启动失败：无障碍服务未开启，请到系统设置开启「鲸宝」无障碍")
                Toast.makeText(this, "请到系统设置开启无障碍服务", Toast.LENGTH_LONG).show()
            }
            // v8.18g79：两家 Key 都空才拦——填任一家即可启动（运行时自动选用已填的那家）
            Config.autoChat && Config.dsKey.isBlank() && Config.oKey.isBlank() -> {
                Logx.err("启动失败：DeepSeek 与其它模型的 Key 都未填写（可在「我的 → 模型接入」填写）")
                Toast.makeText(this, "请先填写 DeepSeek 或其它模型的 Key", Toast.LENGTH_LONG).show()
            }
            else -> Logx.err("启动失败：请查看悬浮窗日志了解具体原因")
        }
    }

    /** 自动拉起《光遇》画面采集授权（MediaProjection 系统弹窗）。 */
    private fun requestCaptureAuth() {
        try {
            val i = Intent(this, CaptureAuthActivity::class.java)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) {
            Logx.err("无法打开录屏授权页：${e.message}，请回主界面「① 权限设置」手动授权")
        }
    }

    /** 悬浮球面板校准状态行：手动校准正确保存后显示"已完成" */
    private fun refreshCalibStatus() {
        val tv = tvCalibStatus ?: return
        if (Config.shotCalibEnabled && Config.shotCalibDone) {
            tv.text = "校准：截图校准已启用 ✓（气泡/输入/发送）"
            tv.setTextColor(android.graphics.Color.rgb(0x34, 0xD3, 0x99))
        } else if (Config.isCalibDone) {
            tv.text = "校准：已完成 ✓（气泡/输入/发送 三点就绪）"
            tv.setTextColor(android.graphics.Color.rgb(0x34, 0xD3, 0x99))
        } else {
            tv.text = "校准：未校准（我的 → 截图校准）"
            tv.setTextColor(android.graphics.Color.rgb(0x8A, 0x95, 0xB0))
        }
    }

    /** 悬浮窗小窗预览：强制手机横屏比例 + CENTER_CROP，无黑边 */
    private fun refreshPreview() {
        val iv = ivPreview ?: return
        val info = tvPreviewInfo
        val orig = CaptureService.instance?.preview
        if (orig != null && !orig.isRecycled) {
            // 行为测验开启时，在预览图上画预测靶心（复制一份，不影响共享预览）
            val pred = if (Config.behaviorTest) AutoEngine.lastBehaviorPred else null
            var shown = orig
            if (pred != null) {
                try {
                    val copy = orig.copy(Bitmap.Config.ARGB_8888, true)
                    if (copy != null) {
                        val c = android.graphics.Canvas(copy)
                        val w = copy.width.toFloat()
                        val h = copy.height.toFloat()
                        val mark = android.graphics.Paint().apply {
                            style = android.graphics.Paint.Style.STROKE
                            strokeWidth = maxOf(6f, w / 90f)
                            color = android.graphics.Color.rgb(255, 60, 60)
                        }
                        val fill = android.graphics.Paint().apply {
                            style = android.graphics.Paint.Style.FILL
                            color = android.graphics.Color.argb(120, 255, 60, 60)
                        }
                        val cx = pred[0] * w
                        val cy = pred[1] * h
                        val r = maxOf(14f, w / 50f)
                        c.drawCircle(cx, cy, r, fill)
                        c.drawCircle(cx, cy, r, mark)
                        c.drawLine(cx - r * 1.6f, cy, cx + r * 1.6f, cy, mark)
                        c.drawLine(cx, cy - r * 1.6f, cx, cy + r * 1.6f, mark)
                        shown = copy
                    }
                } catch (_: Exception) {
                }
            }
            iv.setImageBitmap(shown)
            iv.post {
                if (iv.width <= 0) return@post
                // 强制横屏比例：用手机横屏分辨率（宽>高）的宽高比，不随截图方向变
                val sw = maxOf(Screen.widthPx, Screen.heightPx).toFloat()
                val sh = minOf(Screen.widthPx, Screen.heightPx).toFloat()
                val targetH = (iv.width / (sw / sh)).toInt()
                val lp = iv.layoutParams
                if (lp.height != targetH) {
                    lp.height = targetH
                    iv.layoutParams = lp
                }
                // 铺满裁剪：任何比例的截图都填满横屏预览框，无黑边
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
            }
            info?.text = "预览 ${orig.width}x${orig.height}（横屏）· " +
                if (AutoEngine.lastInGame == false) "非光遇✗" else "光遇✓"
        } else {
            iv.setImageDrawable(null)
            info?.text = "画面预览：无（未授权录屏）"
        }
    }


    /** 折叠/展开画面预览区 */
    private fun togglePreview() {
        val iv = ivPreview ?: return
        val show = iv.visibility != View.VISIBLE
        iv.visibility = if (show) View.VISIBLE else View.GONE
        tvPreviewInfo?.visibility = if (show) View.VISIBLE else View.GONE
        (panel?.findViewById<Button>(R.id.btnHide))?.text = if (show) "折叠预览" else "展开预览"
        previewFolded = !show
    }

    /**
     * v8.19g158：在「当前行为」右侧显示当前情绪（同一行，不换行）。
     *  - 「情绪波动」关闭时 → 控件 GONE，**完全不留"情绪"字样**（用户明确要求）；
     *    连布局里的默认文案也不会露脸，因为默认就是 gone，且这里每次都会兜底置 GONE。
     *  - 文本没变就不 setText（5s 一轮，避免无谓重绘）。
     */
    private fun refreshMood() {
        val tv = tvMood ?: return
        val txt = try {
            // v8.19g296cdt：**C 方案**（用户 2026-11-12 21:44 定）：只显示一句自然语言，
            //  由生理状态（精力/无聊）合成，不带数值、不显示"情绪：X"。
            //  档位不变时句子固定（statusLine 内部管），避免每 5 秒闪一句。
            com.skyai.assistant.core.Vital.statusLine()
        } catch (_: Throwable) { null }
        if (txt == null) {
            if (moodShown.isNotEmpty() || tv.visibility == View.VISIBLE) {
                moodShown = ""
                tv.post {
                    tv.text = ""
                    tv.visibility = View.GONE
                }
            }
            return
        }
        if (txt == moodShown) return
        moodShown = txt
        tv.post {
            tv.text = txt
            tv.visibility = View.VISIBLE
        }
    }

    private fun removePanel() {
        previewPolling = false
        uiHandler.removeCallbacks(previewRunnable)
        moodPolling = false
        uiHandler.removeCallbacks(moodRunnable)
        moodShown = ""
        panel?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panel = null
        tvLog = null
        refreshOverlayRects()
        tvState = null
        tvActivity = null
        tvMood = null
        tvPreviewInfo = null
        ivPreview = null
        scLog = null
        btnToggle = null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 校准期间折叠预览区，压缩面板高度，保证底部按钮不被触摸层遮挡 */
    private fun collapsePreviewForCalib() {
        if (ivPreview?.visibility == View.VISIBLE) togglePreview()
    }

    /** 校准期间把悬浮球面板移到屏幕顶部，避免被校准触摸层（170dp 以下）覆盖 */
    private fun movePanelToTop() {
        val p = panel ?: return
        val lp = p.layoutParams as? WindowManager.LayoutParams ?: return
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.x = 0
        lp.y = dp(24)
        try { wm.updateViewLayout(p, lp) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        Logx.removeListener(logListener)
        AutoEngine.onStateChanged = null
        AutoEngine.onActivityChanged = null
        removePanel()
        ball?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        ball = null
        isShowing = false
        super.onDestroy()
    }

    /** 手动校准完成回调：把五个校准点存到 Config，并回读验证 */
    private fun onManualCalibDone(points: List<CalibPoint>) {
        for (p in points) {
            when (p.label) {
                "reveal" -> { Config.calibRevealX = p.cx; Config.calibRevealY = p.cy }
                "bubble" -> { Config.calibBubbleX = p.cx; Config.calibBubbleY = p.cy }
                "input" -> { Config.calibInputX = p.cx; Config.calibInputY = p.cy }
                "send" -> { Config.calibSendX = p.cx; Config.calibSendY = p.cy }
                "exit" -> { Config.calibExitX = p.cx; Config.calibExitY = p.cy }
                "move" -> {
                    Config.calibMoveCx = p.cx; Config.calibMoveCy = p.cy
                    Config.calibMoveL = p.left; Config.calibMoveT = p.top
                    Config.calibMoveR = p.right; Config.calibMoveB = p.bottom
                }
                "swipe" -> {
                    Config.calibSwipeL = p.left; Config.calibSwipeT = p.top
                    Config.calibSwipeR = p.right; Config.calibSwipeB = p.bottom
                }
            }
        }
        // 回读验证：确认已持久化，并明确后续发送会使用这些坐标
        Logx.ok("手动校准数据已保存：唤出(${Config.calibRevealX}%,${Config.calibRevealY}%) " +
            "气泡(${Config.calibBubbleX}%,${Config.calibBubbleY}%) " +
            "输入(${Config.calibInputX}%,${Config.calibInputY}%) " +
            "发送(${Config.calibSendX}%,${Config.calibSendY}%) " +
            "退出(${Config.calibExitX}%,${Config.calibExitY}%) " +
            "方向键区域(${Config.calibMoveL}~${Config.calibMoveR}%,${Config.calibMoveT}~${Config.calibMoveB}%) " +
            "滑动范围(${Config.calibSwipeL}~${Config.calibSwipeR}%,${Config.calibSwipeT}~${Config.calibSwipeB}%)")
        Logx.ok("后续「测试发送」将严格按 气泡→输入→粘贴→发送→退出 的顺序执行")
        // 全局通知：主页"运行状态 ③ 手动校准完成"实时变"完成"（无需切回 App）
        refreshCalibStatus()
        StatusHub.notifyUpdate()
    }
    /**
     * 一键自动校准（模板优先 + AI 识别 + 每步验证闭环，萌新友好）：
     *  ① 聊天气泡：光遇 UI 固定，直接用模板百分比坐标（比 AI 识别可靠），点击后验证聊天界面是否真的弹出；
     *     模板没弹出 → AI 语义识别再点 → 还不行 → 请用户手动点开后再重试。
     *  ② 输入框：AI 识别（聊天界面里输入框特征明显）。
     *  ③ 发送键：AI 识别，识别不到发送时用回车。
     *  每步都"点击→验证"，不盲目相信单次识别。
     */
    private fun runCalibration() {
        Thread {
            try {
                if (!CaptureService.isReady) {
                    Logx.err("一键校准需要先授权录屏")
                    return@Thread
                }
                Thread.sleep(300)

                // ① 唤出聊天按钮（可选）：默认关闭，保持原有流程；开启后才先点左下角
                val reveal = if (Config.calibRevealFirst) TemplateCoordinator.chatRevealPos() else null
                if (reveal != null) {
                    Logx.i("校准①：点左下角唤出聊天按钮 (${reveal.x},${reveal.y})")
                    com.skyai.assistant.acc.ActionExecutor.tap(reveal, "聊天唤出点")
                    Thread.sleep(1000)
                }

                // ② 聊天按钮：多候选逐个试 + 像素变化验证（不依赖 AI 坐标精度）
                val candidates = listOfNotNull(
                    TemplateCoordinator.autoBubblePos(),          // 内置模板（真机校准均值 6.7%,94.7%）
                    analyze()?.chatEntry,                          // AI 语义识别
                    CalibrationEngine.detectChatBubble()           // 图像扫描兜底
                )
                var bubble: com.skyai.assistant.vision.P? = null
                for (c in candidates) {
                    Logx.i("校准②：尝试候选聊天按钮 (${c.x},${c.y})")
                    val before = shot()
                    com.skyai.assistant.acc.ActionExecutor.tap(c, "聊天气泡(候选)")
                    Thread.sleep(1000)
                    val after = shot()
                    if (screenChanged(before, after)) {
                        bubble = c
                        Logx.ok("校准②：候选生效 → 聊天按钮 (${c.x},${c.y})")
                        break
                    }
                }
                if (bubble == null) {
                    Logx.err("校准②：所有候选都没打开聊天界面。请确认已先点左下角唤出聊天按钮，或用手动校准")
                    return@Thread
                }

                // ③ 输入入口：聊天按钮点击后出现的文字输入位置
                val input = analyze()?.inputBox ?: TemplateCoordinator.autoInputPos()
                    ?: com.skyai.assistant.vision.P(bubble.x, (bubble.y - 32).coerceIn(10, 990))
                Logx.ok("校准③：聊天输入 → (${input.x}, ${input.y})")
                com.skyai.assistant.acc.ActionExecutor.tap(input, "聊天按键(校准)")
                Thread.sleep(1200)

                // ④ 发送键：这是唯一会因输入法而变的位置。优先读取键盘右下的实时图像，
                // 再用视觉坐标兜底；没有高置信结果时不保存错误点，发送流程会安全地按回车。
                val enter = CalibrationEngine.detectEnterKey() ?: analyze()?.sendButton
                if (enter == null) {
                    Logx.i("校准④：没找到发送键，发送时将用回车键")
                } else {
                    Logx.ok("校准④：发送键 → (${enter.x}, ${enter.y})")
                }

                TemplateCoordinator.saveCalib(reveal, bubble, input, enter)
                Logx.ok(" 一键校准完成！唤出点/聊天按钮/输入框/发送键已保存")
            } catch (e: Exception) {
                Logx.err("一键自动校准异常：${e.message}")
            }
        }.start()
    }

    /** 截取一帧（用完需 recycle） */
    private fun shot(): android.graphics.Bitmap? = CaptureService.instance?.grab()

    /** 像素变化验证：比较两张截图的左下角区域差异，判断点击后界面是否真的变化了 */
    private fun screenChanged(a: android.graphics.Bitmap?, b: android.graphics.Bitmap?): Boolean {
        if (a == null || b == null) {
            try { a?.recycle() } catch (_: Exception) {}
            try { b?.recycle() } catch (_: Exception) {}
            return false
        }
        return try {
            val sw = 40; val sh = 20
            val sa = android.graphics.Bitmap.createScaledBitmap(a, sw, sh, true)
            val sb = android.graphics.Bitmap.createScaledBitmap(b, sw, sh, true)
            var diff = 0L; var cnt = 0
            // 只比较左下角 1/4 区域（聊天气泡/聊天按键所在区域）
            for (y in sh / 2 until sh) {
                for (x in 0 until sw / 2) {
                    val pa = sa.getPixel(x, y); val pb = sb.getPixel(x, y)
                    diff += (Math.abs(android.graphics.Color.red(pa) - android.graphics.Color.red(pb)) +
                        Math.abs(android.graphics.Color.green(pa) - android.graphics.Color.green(pb)) +
                        Math.abs(android.graphics.Color.blue(pa) - android.graphics.Color.blue(pb))).toLong()
                    cnt++
                }
            }
            sa.recycle(); sb.recycle()
            try { a.recycle() } catch (_: Exception) {}
            try { b.recycle() } catch (_: Exception) {}
            val avg = diff.toFloat() / cnt
            Logx.i("界面变化检测：平均差异 $avg（>8 视为已变化）")
            avg > 8f
        } catch (e: Exception) {
            try { a.recycle() } catch (_: Exception) {}
            try { b.recycle() } catch (_: Exception) {}
            false
        }
    }

    /** 截屏做本地语义识别（YOLO，归一化 0-1000 坐标） */
    private fun analyze(): com.skyai.assistant.vision.Scene? {
        return try {
            val bmp = CaptureService.instance?.grab() ?: return null
            try {
                val local = com.skyai.assistant.vision.VisionLocal.analyze(bmp)
                com.skyai.assistant.vision.Scene(
                    scene = "语义识别", inGame = true, replySafe = false,
                    messages = local.texts.map { com.skyai.assistant.vision.Msg("未知", it) },
                    chatEntry = local.bubble, inputBox = local.input, sendButton = local.send,
                    targets = local.targets, raw = ""
                )
            } finally {
                bmp.recycle()
            }
        } catch (e: Exception) {
            Logx.err("画面识别失败：${e.message}")
            null
        }
    }
}
