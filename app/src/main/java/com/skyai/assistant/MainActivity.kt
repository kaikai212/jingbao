package com.skyai.assistant

import android.animation.ObjectAnimator
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.skyai.assistant.net.VisionClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.brain.AutoEngine
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.PersonaMemory
import com.skyai.assistant.core.Screen
import com.skyai.assistant.core.StatusHub
import com.skyai.assistant.core.UpdateChecker
import com.skyai.assistant.overlay.OverlayService

/**
 * 主入口：4 Tab 底部导航（主页 / 权限 / 运行 / 我的）+ 中央 FAB 启动引擎。
 * 设计稿：光遇 AI助手 全新界面设计 v2（8 张 PNG + README 规范）
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tabContainer: FrameLayout
    private val tabViews = mutableListOf<View>()
    private val tabIds = intArrayOf(R.id.tabHome, R.id.tabPerms, R.id.tabControl, R.id.tabProfile)
    private val tabBgIds = intArrayOf(R.id.tabHomeBg, R.id.tabPermsBg, R.id.tabControlBg, R.id.tabProfileBg)
    private val tabLabelIds = intArrayOf(R.id.tabHomeLabel, R.id.tabPermsLabel, R.id.tabControlLabel, R.id.tabProfileLabel)
    private val tabIconIds = intArrayOf(R.id.tabHomeIcon, R.id.tabPermsIcon, R.id.tabControlIcon, R.id.tabProfileIcon)
    private val tabLayouts = intArrayOf(
        R.layout.view_tab_home,
        R.layout.view_tab_perms,
        R.layout.view_tab_control,
        R.layout.view_tab_profile
    )
    private var currentTab = 0

    /** v8.19g244：视觉理解开关的 UI 刷新函数（进人设页/返回时调用，见 onResume/switchTab） */
    private var refreshVisionUi: (() -> Unit)? = null

    /** 主页 DeepSeek 娘漂浮动画，切离主页时停止 */
    private var mascotAnim: ObjectAnimator? = null

    /** v8.18g28：蒲公英新版本信息（非空=有新版，设置页状态与启动弹窗共用） */
    private var updateInfo: UpdateChecker.UpdateInfo? = null
    /** 本次启动是否已弹过更新窗（防重复弹） */
    private var updateDialogShown = false

    /** 程序化回填人设输入框期间置 true —— 否则 TextWatcher 会把系统回填误判成"用户编辑过" */
    private var personaProgrammatic = false

    /** 录屏授权回调（权限 Tab 用） */
    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                CaptureService.start(this, result.resultCode, result.data!!)
                Logx.ok("录屏授权成功，采集服务启动中")
                tabContainer.postDelayed({
                    refreshHomeStatus()
                    refreshPermsStatus()
                }, 1200)
            } else {
                Logx.err("用户取消了录屏授权")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        PersonaMemory.init(this)
        // v8.19g296cg139（用户 11-30）：**每次启动 App 都算一下**「距上次总结满一小时了吗」——
        //  立刻检查一次 + 之后每小时检查；只处理"到期且有新聊天"的人，独立后台线程，不影响回复。
        try { com.skyai.assistant.brain.ChatSummarizer.start() } catch (_: Throwable) {}
        // v8.19g296cg145（用户 11-30）：记忆读取开着 → 开 App 就预热 BGE 向量索引
        //  （与分人识别共用同一个模型，[LocalJudge.initAsync] 幂等；引擎启动时再调也是同一个 session）
        if (Config.memoryRecall) {
            try {
                com.skyai.assistant.core.LocalJudge.initAsync(this)
                com.skyai.assistant.brain.MemoryRetriever.warmupAsync()
            } catch (_: Throwable) {}
        }
        Screen.refresh(this)
        Logx.bindFile(this)   // v8.19g232：App 打开即绑定日志文件（原只在引擎启动时绑定，UI 层日志全丢）
        // v8.19g296cg21：**开 App 自查一遍模型清单**（用户 2026-11-19 00:22：「只要有 key 连着的，
        //  开启 app 自己自动全查一遍入盘」）。后台线程、全程静默，成功失败都不弹提示；
        //  DeepSeek + 每个填过 Key 的预置厂商 + 自定义，抓到就落盘并自动纠正不在册的模型名。
        try { com.skyai.assistant.net.ModelCatalog.refreshAllAsync() } catch (_: Throwable) {}

        // 崩溃自报告：上次崩溃原因在此显示，便于反馈定位
        val sp = getSharedPreferences("skyai_crash", MODE_PRIVATE)
        val lastCrash = sp.getString("last_crash", null)
        val reported = sp.getString("last_crash_reported", null)
        if (!lastCrash.isNullOrBlank() && lastCrash != reported) {
            // v8.19g296br：每次崩溃只弹一次（同一份记录不重复弹）——记录仍保留供反馈取回
            Toast.makeText(this, "上次崩溃：${lastCrash.take(220)}", Toast.LENGTH_LONG).show()
            sp.edit().putString("last_crash_reported", lastCrash).apply()
        }
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val sb = StringBuilder()
                sb.append(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                    .format(java.util.Date())).append(" ").append(e.toString()).append("\n")
                for (el in e.stackTrace.take(12)) sb.append(el.toString()).append("\n")
                sp.edit().putString("last_crash", sb.toString().take(500)).apply()
            } catch (_: Exception) {}
        }

        try {
            setContentView(R.layout.activity_main)
            tabContainer = findViewById(R.id.tabContainer)
            setupTabs()
            switchTab(0)
            requestNotificationPermission()
            requestIgnoreBatteryOptimizations()
            Logx.i("屏幕分辨率 ${Screen.widthPx}x${Screen.heightPx}")
            // v8.18g28：启动后静默检查一次更新——仅当发现新版本才弹窗，失败静默不打扰
            tabContainer.post { silentCheckUpdate() }
        } catch (e: Throwable) {
            try {
                sp.edit().putString("last_crash", e.toString() + " @ " + (e.stackTrace.firstOrNull()?.toString() ?: "")).apply()
            } catch (_: Exception) {}
            Toast.makeText(this, "启动失败：${e}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun setupTabs() {
        val inflater = LayoutInflater.from(this)
        tabLayouts.forEachIndexed { i, layout ->
            val v: View? = try { inflater.inflate(layout, tabContainer, false) } catch (e: Throwable) {
                Logx.err("inflate 失败[$layout]：${e}")
                null
            }
            val vv = v ?: TextView(this)
            tabContainer.addView(vv)
            tabViews.add(vv)
        }

        // 主页 Tab 内部控件（空安全，缺失 id 不崩）
        tabViews[0]?.let { home ->
            safeBtn(home, R.id.btnHelp) { startActivity(Intent(this, HelpActivity::class.java)) }
            safeBtn(home, R.id.btnStartEngine) { toggleBallFromHome() }
            addPressScale(home, R.id.btnHelp)
            addPressScale(home, R.id.btnStartEngine)
            safeView(home, R.id.cardPerm) { switchTab(1) }
            safeView(home, R.id.cardControl) { switchTab(2) }
            safeView(home, R.id.cardBehavior) { switchTab(2) }
            // v8.19g296cg78（用户 11-21 13:55）：第四格「画面预览」→「个性聊天」，
            //  直接进 PersonaChatActivity（分人识别 + 语气风格）。原 PreviewActivity 已删。
            safeView(home, R.id.cardPersona) { startActivity(Intent(this, PersonaChatActivity::class.java)) }
            // v8.19g296cg110（用户 11-30）：第四格「运行日志」→「我的记忆」，
            //  进 3D 记忆星图；运行日志入口保留在「我的」菜单（menuLogs）。
            // v8.19g296cg131（用户「点开的进入那个界面的动画也要有高级感」）：
            //  加淡入 + 0.93→1.0 缩放的转场（galaxy_enter），下层主页保持不动（galaxy_hold）。
            safeView(home, R.id.cardLogs) {
                startActivity(Intent(this, com.skyai.assistant.galaxy.MemoryGalaxyActivity::class.java))
                @Suppress("DEPRECATION")
                overridePendingTransition(R.anim.galaxy_enter, R.anim.galaxy_hold)
            }
        }

        // 权限 Tab 内部控件
        tabViews[1]?.let { perms ->
            safeTv(perms, R.id.btnBack) { switchTab(0) }
            safeBtn(perms, R.id.btnCapPerm) {
                // v8.18g46：B 方案——「暂停」= 彻底销毁采集会话（系统录屏指示与前台通知随之消失），
                //「恢复」= 重新走授权弹框（Android 不允许录屏授权静默恢复）
                if (CaptureService.isReady) {
                    CaptureService.stop(this)
                    toast("画面采集已暂停")
                    refreshPermsStatus()
                } else {
                    requestProjection()
                }
            }
            safeBtn(perms, R.id.btnAcc) {
                toast("请在列表中找到「鲸宝」并开启")
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            safeBtn(perms, R.id.btnOverlay) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            }
        }

        // 人设 Tab 内部控件（v8.18g34：原"运行"页重构——悬浮球/校准板块删除，
        // 迁入对话设定（原行为设定页）与行为执行（原技能页）两个板块）
        tabViews[2]?.let { persona ->
            safeView(persona, R.id.btnPersona) { startActivity(Intent(this, PersonaActivity::class.java)) }
            bindBehaviorSection(persona)
            bindSkillSection(persona)
        }

        // 我的 Tab 内部控件
        tabViews[3]?.let { profile ->
            // v8.19g296cdy：个性聊天——独立二级页面（开关在页内）
            safeView(profile, R.id.menuPersonaChat) { startActivity(Intent(this, PersonaChatActivity::class.java)) }
            safeView(profile, R.id.menuSkills) { startActivity(Intent(this, SkillActivity::class.java)) }
            safeView(profile, R.id.menuModel) { startActivity(Intent(this, ModelActivity::class.java)) }
            safeView(profile, R.id.menuShotCalib) { startActivity(Intent(this, ScreenshotCalibActivity::class.java)) }
            safeView(profile, R.id.menuLogs) { startActivity(Intent(this, LogsActivity::class.java)) }
            safeView(profile, R.id.menuUpdate) { onMenuUpdateClick() }
        }

        // 4 Tab 点击切换（空安全）
        tabIds.forEachIndexed { idx, id ->
            findViewById<View>(id)?.setOnClickListener { switchTab(idx) }
        }
    }

    /** 空安全：Button click */
    private fun safeBtn(parent: View, id: Int, action: () -> Unit) {
        try { parent.findViewById<View>(id)?.setOnClickListener { action() } } catch (e: Throwable) { Logx.err("safeBtn 失败[$id]：${e}") }
    }

    /** 空安全：任意 View click（卡片等） */
    private fun safeView(parent: View, id: Int, action: () -> Unit) {
        try { parent.findViewById<View>(id)?.setOnClickListener { action() } } catch (e: Throwable) { Logx.err("safeView 失败[$id]：${e}") }
    }

    /** 空安全：TextView click（返回按钮是 TextView） */
    private fun safeTv(parent: View, id: Int, action: () -> Unit) {
        try { parent.findViewById<TextView>(id)?.setOnClickListener { action() } } catch (e: Throwable) { Logx.err("safeTv 失败[$id]：${e}") }
    }

    /** 切换 Tab + 更新视觉状态 */
    private fun switchTab(idx: Int) {
        if (idx !in 0 until tabViews.size) return
        currentTab = idx
        try {
            tabViews.forEachIndexed { i, v -> v?.visibility = if (i == idx) View.VISIBLE else View.GONE }
            // 动效：切换 Tab 淡入 + 上滑
            tabViews.getOrNull(idx)?.let { v ->
                v.alpha = 0f
                v.translationY = dp(14).toFloat()
                v.animate().alpha(1f).translationY(0f).setDuration(260).start()
            }
            if (idx != 0) {
                mascotAnim?.cancel()
                mascotAnim = null
            }
            for (i in tabIds.indices) {
                val bg = findViewById<View>(tabBgIds[i])
                val label = try { findViewById<TextView>(tabLabelIds[i]) } catch (e: Throwable) { null }
                val icon = try { findViewById<ImageView>(tabIconIds[i]) } catch (e: Throwable) { null }
                if (i == idx) {
                    bg?.setBackgroundResource(R.drawable.bg_tab_active)
                    label?.setTextColor(android.graphics.Color.WHITE)
                    label?.alpha = 1f
                    icon?.alpha = 1f
                    // v8.18g96：人设/我的为单色图标 → 选中态 tint 白色（深色胶囊上清晰）
                    if (i >= 2) icon?.setColorFilter(android.graphics.Color.WHITE)
                } else {
                    bg?.setBackgroundResource(android.R.color.transparent)
                    label?.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
                    label?.alpha = 0.85f
                    icon?.alpha = 0.65f
                    // v8.18g96：未选中 → tint 蓝色（白 tabbar 上完整可见）
                    if (i >= 2) icon?.setColorFilter(android.graphics.Color.parseColor("#4D8BFF"))
                }
            }
            when (idx) {
                0 -> { refreshHomeStatus(); animateHome() }
                1 -> refreshPermsStatus()
                // v8.19g126：切到人设页时刷新胶囊与人像计数——
                // 用户可能在悬浮窗/别处换了模型或识别到新朋友，切回来必须是最新值
                2 -> { refreshPersonaChip(); refreshPersonaCount(); refreshVisionUi?.invoke()
                        VisionClient.verifyVisionAuto { runOnUiThread { autoEnableVisionIfUsable(); refreshVisionUi?.invoke() } } }
            }
        } catch (e: Throwable) {
            Logx.err("switchTab 异常：${e}")
        }
    }

    /** 启动/停止引擎（主页 + 运行 Tab + FAB 共用） */
    /** 主页「显示悬浮窗」按钮：未授悬浮窗权限则跳「权限」Tab，否则显示/隐藏悬浮球（引擎在悬浮窗里启动） */
    private fun toggleBallFromHome() {
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            switchTab(1)
            return
        }
        if (OverlayService.isShowing) {
            OverlayService.stop(this)
            toast("悬浮窗已隐藏")
        } else {
            OverlayService.start(this)
            toast("悬浮窗已显示")
        }
        refreshHomeStatus()
    }

    private fun toggleBall() {
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            return
        }
        if (OverlayService.isShowing) {
            OverlayService.stop(this)
            toast("悬浮窗已隐藏")
        } else {
            OverlayService.start(this)
            toast("悬浮窗已显示")
        }
    }

    private fun deleteCalibration() {
        Config.clearCalib()
        Logx.ok("已删除全部手动校准点，请重新校准")
        toast("已删除全部手动校准点")
        refreshHomeStatus()
    }

    /** 主页动效：Hero 卡片入场 + DeepSeek 娘轻微漂浮 */
    private fun animateHome() {
        val home = tabViews.getOrNull(0) ?: return
        val hero = home.findViewById<View>(R.id.heroCard) ?: return
        hero.alpha = 0f
        hero.translationY = dp(18).toFloat()
        hero.animate().alpha(1f).translationY(0f).setDuration(420).start()
        // 功能中心区域错峰入场：标题 → 权限卡 → 两行凑拼卡
        staggerIn(home, R.id.tvSectionTitle, 160)
        staggerIn(home, R.id.cardPerm, 230)
        staggerIn(home, R.id.bentoRow1, 300)
        staggerIn(home, R.id.bentoRow2, 370)
        val mascot = home.findViewById<View>(R.id.mascotHome) ?: return
        if (mascotAnim == null) {
            mascotAnim = ObjectAnimator.ofFloat(mascot, "translationY", 0f, -dp(6).toFloat(), 0f).apply {
                duration = 2400
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        }
    }

    /** 从下方淡入上滑的入场动效（带错峰延迟） */
    private fun staggerIn(home: View, id: Int, delay: Long) {
        val v = home.findViewById<View>(id) ?: return
        v.alpha = 0f
        v.translationY = dp(14).toFloat()
        v.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(340).start()
    }

    /** 按压时轻微缩放的反馈 */
    private fun addPressScale(parent: View, id: Int) {
        try {
            parent.findViewById<View>(id)?.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
                false
            }
        } catch (_: Throwable) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun requestProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    /**
     * 主页运行状态刷新（v7.0 三步检查清单）：
     *  ① 模型连接（DeepSeek 或其它聊天模型，任意一个连通即算；v8.18g33 放宽）
     *  ② 开权限（无障碍 + 悬浮窗 + 画面采集授权）
     *  ③ 截图校准完成（「我的 → 截图校准」保存过三个核心点）
     * 录屏授权是一次性会话：只有采集服务实际运行时才算可启动，避免“3/3”但引擎启动失败。
     */
    private fun refreshHomeStatus() {
        try {
            val home = tabViews.getOrNull(0) ?: return
            val tvBall = home.findViewById<TextView>(R.id.tvBallStatus)
            val tvBadge = home.findViewById<TextView>(R.id.tvEngineBadge)
            val btnStart = home.findViewById<Button>(R.id.btnStartEngine)
            val tvPerm = home.findViewById<TextView>(R.id.tvPermBig)
            val showing = OverlayService.isShowing
            val running = AutoEngine.running
            tvBall?.text = if (showing) "● 悬浮球 已显示" else "● 悬浮球 待启动"
            tvBall?.setTextColor(ContextCompat.getColor(this, if (showing) R.color.ok else R.color.text_dim))
            tvBadge?.text = if (running) "● 引擎运行中" else "● 引擎未启动"
            tvBadge?.setBackgroundResource(if (running) R.drawable.bg_chip_ok else R.drawable.bg_chip_bad)
            tvBadge?.setTextColor(ContextCompat.getColor(this, if (running) R.color.ok else R.color.bad))
            btnStart?.text = if (showing) "  隐藏悬浮窗" else "▶  显示悬浮窗"

            // ---- ① 模型连接（v8.18g33：改名并放宽判定——
            //      DeepSeek 与其它聊天模型任意一个测试连通即算完成） ----
            val dsOk = Config.dsConnected || Config.oConnected
            val anyModelKey = Config.dsKey.isNotBlank() || Config.oKey.isNotBlank()
            val chip1 = home.findViewById<TextView>(R.id.tvStep1Chip)
            val step1Done = dsOk
            when {
                dsOk -> {
                    chip1?.text = "已连接"
                    chip1?.setBackgroundResource(R.drawable.bg_chip_ok)
                    chip1?.setTextColor(ContextCompat.getColor(this, R.color.ok))
                }
                anyModelKey -> {
                    chip1?.text = "待测试"
                    chip1?.setBackgroundResource(R.drawable.bg_chip_warn)
                    chip1?.setTextColor(ContextCompat.getColor(this, R.color.warn))
                }
                else -> {
                    chip1?.text = "未配置"
                    chip1?.setBackgroundResource(R.drawable.bg_chip_neutral)
                    chip1?.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
                }
            }

            // ---- ② 开权限（录屏必须是正在运行的实时会话） ----
            val accOn = SkyAccessibilityService.isRunning || SkyAccessibilityService.isEnabledInSettings(this)
            val ov = Settings.canDrawOverlays(this)
            val capActive = CaptureService.isReady
            val done = listOf(accOn, ov, capActive).count { it }
            val chip2 = home.findViewById<TextView>(R.id.tvStep2Chip)
            val step2Done = done == 3
            chip2?.text = "$done/3"
            if (step2Done) {
                chip2?.setBackgroundResource(R.drawable.bg_chip_ok)
                chip2?.setTextColor(ContextCompat.getColor(this, R.color.ok))
            } else {
                chip2?.setBackgroundResource(R.drawable.bg_chip_warn)
                chip2?.setTextColor(ContextCompat.getColor(this, R.color.warn))
            }
            tvPerm?.text = "$done/3"
            tvPerm?.setTextColor(ContextCompat.getColor(this, if (step2Done) R.color.ok else R.color.accent))
            setFillWidth(home, R.id.viewPermFill, done / 3f)

            // ---- ③ 截图校准完成（v1.2：「我的 → 截图校准」保存过三个点即显示"完成"，
            //      真实判断 Config.shotCalibDone，不再看手动校准） ----
            val calibOk = Config.shotCalibDone
            val chip3 = home.findViewById<TextView>(R.id.tvStep3Chip)
            if (calibOk) {
                chip3?.text = "完成"
                chip3?.setBackgroundResource(R.drawable.bg_chip_ok)
                chip3?.setTextColor(ContextCompat.getColor(this, R.color.ok))
            } else {
                chip3?.text = "待校准"
                chip3?.setBackgroundResource(R.drawable.bg_chip_neutral)
                chip3?.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
            }

            // ---- v8.18g33：「我的」页截图校准行的状态徽章，与主页第③步同步 ----
            val calibChip = tabViews.getOrNull(3)?.findViewById<TextView>(R.id.tvShotCalibState)
            calibChip?.text = if (calibOk) "已校准" else "待校准"
            calibChip?.setBackgroundResource(if (calibOk) R.drawable.bg_chip_ok else R.drawable.bg_chip_neutral)
            calibChip?.setTextColor(ContextCompat.getColor(this, if (calibOk) R.color.ok else R.color.text_dim))

            // ---- 步骤徽章与进度 ----
            val steps = listOf(step1Done, step2Done, calibOk)
            val ready = steps.count { it }
            setStepBadge(home, R.id.ivStep1, step1Done, active = false)
            setStepBadge(home, R.id.ivStep2, step2Done, active = !step2Done)
            setStepBadge(home, R.id.ivStep3, calibOk, active = !calibOk)
            setFillWidth(home, R.id.heroProgressFill, ready / 3f)
            val tvReady = home.findViewById<TextView>(R.id.tvReadyText)
            tvReady?.text = if (ready == 3) "全部就绪 · 可以显示悬浮窗了"
            else "就绪度 $ready/3 · 完成三步即可显示悬浮窗"
            tvReady?.setTextColor(ContextCompat.getColor(this, if (ready == 3) R.color.ok else R.color.text_faint))
        } catch (e: Throwable) {
            Logx.err("refreshHomeStatus：${e}")
        }
    }

    /** 步骤徽章：完成=绿圆，进行中=橙圆，待办=灰圆 */
    private fun setStepBadge(home: View, id: Int, done: Boolean, active: Boolean) {
        try {
            val tv = home.findViewById<TextView>(id) ?: return
            tv.text = if (done) "✓" else tv.text
            when {
                done -> {
                    tv.setBackgroundResource(R.drawable.bg_step_done)
                    tv.setTextColor(ContextCompat.getColor(this, R.color.ok))
                }
                active -> {
                    tv.setBackgroundResource(R.drawable.bg_step_active)
                    tv.setTextColor(ContextCompat.getColor(this, R.color.warn))
                }
                else -> {
                    tv.setBackgroundResource(R.drawable.bg_step_pending)
                    tv.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
                }
            }
        } catch (_: Throwable) {}
    }

    /** 按比例设置进度条填充宽度 */
    private fun setFillWidth(home: View, id: Int, fraction: Float) {
        try {
            val fill = home.findViewById<View>(id) ?: return
            val track = fill.parent as? View ?: return
            val w = (track.width * fraction.coerceIn(0f, 1f)).toInt().coerceAtLeast(if (fraction > 0f) 2 else 0)
            val lp = fill.layoutParams
            if (lp.width != w) {
                lp.width = w
                fill.layoutParams = lp
            }
        } catch (_: Throwable) {}
    }

    /**
     * 权限 Tab 状态刷新：录屏会话停止后明确显示“需重新连接”，不会把过期授权计为就绪。
     */
    private fun refreshPermsStatus() {
        try {
            val perms = tabViews.getOrNull(1) ?: return
            val accOn = SkyAccessibilityService.isRunning || SkyAccessibilityService.isEnabledInSettings(this)
            val ov = Settings.canDrawOverlays(this)
            val capActive = CaptureService.isReady
            val capGrantedOnce = Config.captureGrantedOnce
            val done = listOf(accOn, ov, capActive).count { it }

            fun chip(id: Int, text: String, bg: Int, color: Int) {
                val tv = perms.findViewById<TextView>(id) ?: return
                tv.text = text
                tv.setBackgroundResource(bg)
                tv.setTextColor(ContextCompat.getColor(this, color))
            }

            if (accOn) chip(R.id.tvAccChip, "已开启", R.drawable.bg_chip_ok, R.color.ok)
            else chip(R.id.tvAccChip, "未开启", R.drawable.bg_chip_bad, R.color.bad)

            if (ov) chip(R.id.tvOverlayChip, "已授予", R.drawable.bg_chip_ok, R.color.ok)
            else chip(R.id.tvOverlayChip, "未授予", R.drawable.bg_chip_bad, R.color.bad)

            when {
                capActive -> chip(R.id.tvCapChip, "采集中", R.drawable.bg_chip_ok, R.color.ok)
                capGrantedOnce -> chip(R.id.tvCapChip, "已暂停", R.drawable.bg_chip_warn, R.color.warn)
                else -> chip(R.id.tvCapChip, "未授权", R.drawable.bg_chip_bad, R.color.bad)
            }

            // v8.18g46：采集按钮三态（B 方案）——授权 / 暂停（销毁会话）/ 恢复（重新授权）
            val capBtn = perms.findViewById<Button>(R.id.btnCapPerm)
            capBtn?.text = when {
                CaptureService.isReady -> "暂停画面采集"
                capGrantedOnce -> "恢复画面采集"
                else -> "授权画面采集"
            }

            val badge = perms.findViewById<TextView>(R.id.tvPermBadge)
            badge?.text = "$done/3"
            badge?.setTextColor(ContextCompat.getColor(this, if (done == 3) R.color.ok else R.color.warn))
            val title = perms.findViewById<TextView>(R.id.tvRemainTitle)
            title?.text = if (done == 3) "✅ 三项权限全部就绪"
            else "继续完成剩余 ${3 - done} 项"
            title?.setTextColor(ContextCompat.getColor(this, if (done == 3) R.color.ok else R.color.accent))
            val sub = perms.findViewById<TextView>(R.id.tvRemainSub)
            sub?.text = when {
                done == 3 -> "可以回「主页」启动悬浮窗了"
                !capActive -> "第 3 项需要重新连接画面采集"
                else -> "权限不足将导致引擎无法启动"
            }
            val warn = perms.findViewById<View>(R.id.layoutCapWarn)
            val warnText = perms.findViewById<TextView>(R.id.tvCapWarnText)
            when {
                CaptureService.isReady -> {
                    warn?.visibility = View.VISIBLE
                    warnText?.text = "授权后请勿划掉通知栏的「正在采集」"
                }
                capGrantedOnce -> {
                    warn?.visibility = View.VISIBLE
                    warnText?.text = "画面采集已暂停 —— 点下方按钮恢复（会弹一次系统授权，点「立即开始」即可）"
                }
                else -> {
                    warn?.visibility = View.VISIBLE
                    warnText?.text = "尚未授权画面采集 —— 点下方按钮开始"
                }
            }
        } catch (e: Throwable) {
            Logx.err("refreshPermsStatus：${e}")
        }
    }

    // ==================== v8.18g34 人设页板块（迁自 BehaviorActivity / SkillActivity） ====================

    /**
     * 对话设定板块：人设提示词 + 巡检/字数/冷却/搭话参数 + 自动聊天/自动点击开关。
     * v8.18g35：保存按钮已移除——开关拨动即存、文本输入即存（TextWatcher），进程被杀也不丢；
     * 「新建对话」入口删除（悬浮窗已有同功能）；「空闲时主动搭话」开关删除（死配置，引擎从未读取）。
     */
    /** v8.19g296cdr：发言速度显示值（按当前闪退开关模式取对应档：普通默认 300ms / 闪退默认 250ms） */
    private fun fmtSendSpeedSec(): String =
        fmtSec(if (Config.sendFlashGuard) Config.sendStableFlashMs else Config.sendStableMs)

    /** 毫秒 → 秒字符串：1000→"1"，100→"0.1"，250→"0.25"（去掉多余 0） */
    private fun fmtSec(ms: Int): String {
        val s = ms / 1000.0
        return if (s == s.toLong().toDouble()) s.toLong().toString()
        else String.format(java.util.Locale.US, "%.2f", s).trimEnd('0').trimEnd('.')
    }

    private fun bindBehaviorSection(page: View) {
        val etPersona = page.findViewById<EditText>(R.id.etPersona)
        val etInterval = page.findViewById<EditText>(R.id.etInterval)
        val etMaxChars = page.findViewById<EditText>(R.id.etMaxChars)
        val etCooldown = page.findViewById<EditText>(R.id.etCooldown)
        val etProactive = page.findViewById<EditText>(R.id.etProactive)
        val swChat = page.findViewById<SwitchCompat>(R.id.swChat)

        // v8.19g197：**输入框自己接管纵向滑动**（用户反馈：字数四五千时显示不下、却滑不动）。
        // 根因：etPersona 被包在页面级 ScrollView 内（view_tab_control.xml L39~L1300），
        // 手指在输入框上竖向滑动时事件被外层 ScrollView 拦截 ⇒ 框内文本滚不动。
        // 标准解法：按下时禁止父容器拦截，抬手/取消时恢复。
        etPersona.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        personaProgrammatic = true
        etPersona.setText(Config.persona)
        personaProgrammatic = false
        etInterval.setText(Config.intervalMs.toString())
        etMaxChars.setText(Config.maxReplyChars.toString())
        etCooldown.setText(fmtSendSpeedSec())
        etProactive.setText((Config.proactiveIntervalMs / 1000).toString())
        swChat.isChecked = Config.autoChat
        // 开关拨动即存
        swChat.setOnCheckedChangeListener { _, on ->
            Config.autoChat = on
            Logx.i(if (on) "自动聊天已开启" else "自动聊天已关闭")
        }

        // 文本输入即存：初始载入的 setText 回写同值无副作用；数字解析失败用原默认，
        // 最终落盘仍由 Config setter 的 coerce 兜底，不会存进非法值
        fun watchInt(edit: EditText, commit: (Int) -> Unit, fallback: Int) {
            edit.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    commit(e?.toString()?.toIntOrNull() ?: fallback)
                }
            })
        }
        etPersona.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                Config.persona = e?.toString() ?: ""
                // 用户真手改过人设 → 打标记，此后默认人设升级不再覆盖他
                if (!personaProgrammatic) Config.personaCustom = true
            }
        })
        watchInt(etInterval, { Config.intervalMs = it }, 6000)
        watchInt(etMaxChars, { Config.maxReplyChars = it }, 30)
        // v8.19g296cdr：**发言速度**（秒，支持小数 0.1/0.25）——
        //  写入「填入文本后稳定等待」的时长；按当前闪退开关模式存各自字段。
        //  v8.19g296cds：**输入过程中不回填**（原来一删就变回 0.1，用户删不掉/输不了 1 秒）：
        //   输入时只在"值合法且 ≥ 档位最低"时写入；空/中间态/低于最低都不动，
        //   等失焦（键盘收起/点别处）时再夹回最低并回填显示。
        var cooldownGuard = false
        etCooldown.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                if (cooldownGuard) return
                val sec = e?.toString()?.trim()?.toDoubleOrNull() ?: return
                if (sec <= 0) return                      // 空 / "0." / "0" 等中间态 → 不动
                val ms = (sec * 1000).toInt()
                val min = if (Config.sendFlashGuard) 250 else 100
                if (ms >= min) {
                    if (Config.sendFlashGuard) Config.sendStableFlashMs = ms else Config.sendStableMs = ms
                }
                // 低于最低 → 不写也不回填，交给失焦时统一夹回
            }
        })
        etCooldown.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) return@setOnFocusChangeListener
            val sec = etCooldown.text.toString().trim().toDoubleOrNull() ?: 0.0
            val ms = (sec * 1000).toInt()
            val min = if (Config.sendFlashGuard) 250 else 100
            val clamped = ms.coerceIn(min, 5000)
            if (Config.sendFlashGuard) Config.sendStableFlashMs = clamped else Config.sendStableMs = clamped
            if (clamped != ms || sec <= 0) {
                cooldownGuard = true
                etCooldown.setText(fmtSec(clamped))
                etCooldown.setSelection(etCooldown.text.length)
                cooldownGuard = false
            }
        }
        // 第三参是**兜底值**（输入框被清空/非数字时提交）：同样必须与默认值同源，
        // 否则用户清空输入框会得到一个既非默认、也非他输入的值。
        watchInt(etProactive, { Config.proactiveIntervalMs = it * 1000 }, Config.DEFAULT_PROACTIVE_MS / 1000)

        // ---------------- v8.19 新增：我的名字 + 复制 + 重置 ----------------

        // 我的名字：直接读写 Config.ownName。**唯一来源就是这里**（v8.19g296cg155 已删除
        // "从聊天里自动学名字"那套——它把「都怪你…」的「都怪」写成了我的名字）。
        // 清空 = 回到默认「鲸宝」；填了 = 以用户为准，并作为人设最后一段注入提示词。
        // 注意：不要打 personaCustom 标记——名字是独立字段，不算"用户改过人设正文"。
        val etOwnName = page.findViewById<EditText>(R.id.v819_etOwnName)
        if (etOwnName != null) {
            // 回填与监听解耦：监听器里用「与当前存储值相同则忽略」挡掉初始化回写，
            // 避免 Config.ownName 的 setter 做 trim 时把显示值/存储值搞不一致。
            etOwnName.setText(Config.ownName)
            etOwnName.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    val v = e?.toString() ?: ""
                    if (v.trim() == Config.ownName) return   // 回填本身 / 无实质变化 → 不写
                    Config.ownName = v
                    // v8.19g296cg155（用户 12-01「我的名字很多时候会自己变」）：
                    //  **只有这里**（人设界面手填）才算"用户明确了名字"。
                    //  自动学习那套（"都怪你…"→名字"都怪"）已删除，名字从此只由用户决定。
                    if (v.trim().isNotBlank()) Config.ownNameTypedByUser = true
                }
            })
        }

        // v8.19g121：模型胶囊——显示"实际生效的"供应商+模型，统一走 Config.providerChipText()
        // 单一真源。修掉三个毛病：①切了厂商仍显示 DeepSeek（llm_provider 保存链路漏写，
        // 现由 Config.alignProvider() 在模型页保存时对齐，这里再兜一次）②"deepseek deepseek"
        // 双重前缀（模型名自带厂商字样）③自定义厂商要显示"自定义"。
        // v8.19g126：抽成 refreshPersonaChip()，并在 onResume 再调一次——
        // 原来只在这里填一次，从模型页切完模型返回后胶囊不刷新，必须重启才更新（用户反馈）。
        refreshPersonaChip()

        // 复制人设提示词（交给用户粘到别处备份/分享）
        page.findViewById<View>(R.id.v819_btnCopyPersona)?.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AI 人设提示词", Config.persona))
            toast("人设提示词已复制")
        }

        // 重置本页（仅本界面：人设正文 + 4 参数 + 自动聊天开关 + 我的名字）
        // 不动行为执行/技能区的开关，避免"只想恢复提示词却把跑图设置清了"
        // v8.19g121：系统 AlertDialog 太丑（用户反馈），换成自定义白色大圆角对话框，
        // 并把「影响哪 7 项」「哪些不受影响」用胶囊标签 + 绿条可视化，一眼看清边界
        page.findViewById<View>(R.id.v819_btnResetPersona)?.setOnClickListener {
            val dlgView = layoutInflater.inflate(R.layout.dialog_v819_reset_persona, null)
            val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
                .setView(dlgView)
                .setCancelable(true)
                .create()
            dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
            dlg.window?.setDimAmount(0.45f)
            // v8.19g126：用户反馈确认框不在屏幕中间（默认 gravity 偏上）。
            // 设为 CENTER 真正居中；宽度按屏幕 86% 而非 match_parent，避免卡片顶满屏宽。
            dlg.window?.setGravity(android.view.Gravity.CENTER)
            val lp = dlg.window?.attributes
            if (lp != null) {
                val w = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                lp.width = w
                lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                dlg.window?.attributes = lp
            }
            dlgView.findViewById<View>(R.id.v819_dlgCancel)?.setOnClickListener { dlg.dismiss() }
            dlgView.findViewById<View>(R.id.v819_dlgConfirm)?.setOnClickListener {
                dlg.dismiss()
                // 先落盘，再回填界面。
                // personaProgrammatic 必须在**所有** setText 之前置 true、之后置 false：
                // setText 会同步回调 TextWatcher.afterTextChanged，若标志未覆盖到，
                // 回填动作会被误判成"用户手改人设"而重新打上 personaCustom 标记。
                Config.persona = Config.PERSONA_DEFAULT
                Config.personaCustom = false          // 内容即默认值，撤掉"用户改过"保护
                Config.intervalMs = 1000
                Config.maxReplyChars = 30
                // v8.19g296cdr：发言速度重置回各自档位默认（普通 300ms / 闪退 250ms）
                // v8.19g296cg99（用户 11-29）：普通档默认 100 → 300
                Config.sendStableMs = 300
                Config.sendStableFlashMs = 250
                Config.proactiveIntervalMs = Config.DEFAULT_PROACTIVE_MS
                Config.autoChat = true
                Config.ownName = ""                   // 清空 → 走新默认「鲸宝」

                personaProgrammatic = true
                etPersona.setText(Config.PERSONA_DEFAULT)
                etInterval.setText("1000")
                etMaxChars.setText("30")
                etCooldown.setText(fmtSendSpeedSec())
                // v8.19g139：**必须与 Config.DEFAULT_PROACTIVE_MS 同源**——
                // 输入框挂着 TextWatcher，这里 setText 会同步触发 commit，
                // 回填值若和上面刚设的配置不一致，就会把配置改回去（这就是"重置没用"的真因）。
                etProactive.setText((Config.DEFAULT_PROACTIVE_MS / 1000).toString())
                personaProgrammatic = false

                swChat.isChecked = true
                // v8.19g121：清空名字 → 回填默认「鲸宝」（原来 setText("") 会让框空着，
                // 而 Config.ownName 的 getter 默认值已是"鲸宝"，界面与配置不一致）
                etOwnName?.setText(Config.ownName)
                toast("已恢复本页默认")
                Logx.ok("人设页：已恢复本页默认（人设/参数/开关/名字→鲸宝）")
            }
            dlg.show()
        }
    }

    /**
     * 行为执行板块：总开关 + 点火/坐下/牵手三类细分开关 + 地图/跑图/跟随/测验。
     * 绑定逻辑与原 SkillActivity 一致（物品识别常开项不再展示）。
     */
    private fun bindSkillSection(page: View) {
        val swTest = page.findViewById<SwitchCompat>(R.id.swSkillTest)
        val swExec = page.findViewById<SwitchCompat>(R.id.swSkillExec)
        val swMap = page.findViewById<SwitchCompat>(R.id.swSkillMap)
        val swFollow = page.findViewById<SwitchCompat>(R.id.swSkillFollow)
        val tvFollowSub = page.findViewById<TextView?>(R.id.tvSkillFollowSub)
        var suppressFollowCb = false   // 2026-12-19：代码改开关状态时不当成用户操作
        val swLight = page.findViewById<SwitchCompat>(R.id.swExecLight)
        val swSit = page.findViewById<SwitchCompat>(R.id.swExecSit)
        val swHold = page.findViewById<SwitchCompat>(R.id.swExecHold)
        val swHug = page.findViewById<SwitchCompat>(R.id.swExecHug)
        val swPiggyback = page.findViewById<SwitchCompat>(R.id.swExecPiggyback)
        val swCarry = page.findViewById<SwitchCompat>(R.id.swExecCarry)

        swTest.isChecked = Config.behaviorTest
        swExec.isChecked = Config.behaviorExecute
        swMap.isChecked = Config.mapEnabled
        swFollow.isChecked = Config.smartControlEnabled
        // 2026-12-19 用户：「智能操控」依赖「视觉理解」——
        //   · 视觉理解没开（关掉/模型无视觉/未就绪）→ 智能操控强制关闭、置灰不可开，小字提示「请先开启视觉理解」；
        //   · 视觉理解开着时用户自己关掉智能操控 → 不显示提示，恢复原小字「AI 自己判断该不该动」。
        //  注意：启动初期 visionState 还没验证出结果（UNKNOWN/CHECKING）只置灰提示，不写 Config，
        //        免得冷启动还没验完就把用户原来开着的智能操控清掉。
        fun refreshFollowGate() {
            val vState = VisionClient.visionState
            val visionOn = vState == VisionClient.VS_YES && Config.sceneDigestEnabled
            val definitiveOff = (vState == VisionClient.VS_YES && !Config.sceneDigestEnabled) || vState == VisionClient.VS_NO
            if (!visionOn && definitiveOff && Config.smartControlEnabled) {
                suppressFollowCb = true
                try { swFollow.isChecked = false } finally { suppressFollowCb = false }
                Config.smartControlEnabled = false
                Logx.i("智能操控已随「视觉理解」关闭而自动关闭（需先开启视觉理解才能用）")
            }
            swFollow.isEnabled = visionOn
            swFollow.alpha = if (visionOn) 1f else 0.45f
            tvFollowSub?.text = if (visionOn) "AI 自己判断该不该动" else "请先开启视觉理解"
        }
        swLight.isChecked = Config.execLight
        swSit.isChecked = Config.execSit
        swHold.isChecked = Config.execHold
        swHug.isChecked = Config.execHug
        swPiggyback.isChecked = Config.execPiggyback
        swCarry.isChecked = Config.execCarry

        // v8.19g138：情绪波动开关（AI 说话语气随心情/时间变化）。
        // 注意：**不受「行为执行」总开关影响** —— 语义上它属于对话（语气），不属于行为，
        // 所以故意不放进 syncSubEnabled() 的置灰列表里。
        page.findViewById<SwitchCompat>(R.id.v819_swMood)?.let { sw ->
            sw.isChecked = Config.moodEnabled
            sw.setOnCheckedChangeListener { _, on ->
                Config.moodEnabled = on
                Logx.i(if (on) "情绪波动已开启：说话语气会随心情和时间变化" else "情绪波动已关闭：回复保持固定语气")
            }
        }

        // v8.19g226：视觉理解开关 —— 三态显示（验证中/有/无），未验证不再误报"无视觉"（用户抓的误导点）
        page.findViewById<SwitchCompat>(R.id.v819_swVision)?.let { sw ->
            val sub = page.findViewById<TextView>(R.id.v819_tvVisionSub)
            // v8.19g247：防抖标记 —— sw.isChecked=... 代码设置也会触发监听器，
            // 之前被当成"用户手动关"写下了 userOff 标记 → 一退出就变关闭（用户反馈）
            var suppressVisionCb = false
            fun refreshVision() {
                suppressVisionCb = true
                try {
                    // v8.19g277：keyOk 与探测层（VisionClient.verifyVision 用 llmKey=当前聊天通道）
                    // 对齐 —— 旧判定只认 vKey/oKey，把只填 DeepSeek 区（dsKey）的用户拦在 UI 层，
                    // 弹「未配置模型」但探测根本没机会跑 ✗（实锤：有人接 DeepSeek 弹、有人接通用不弹，
                    // 分歧就是填的框不同）。现在：任意通道有 key 就放行，模型支不支持看图
                    // 交给色块探测去判断（支持=有视觉；不支持=显示"无"，诚实）。
                    val keyOk = Config.vKey.isNotBlank() ||
                        com.skyai.assistant.net.DeepSeekClient.llmKey().isNotBlank()
                    when {
                        !keyOk -> {
                            sw.isEnabled = false
                            sw.isChecked = false
                            sub?.text = "未配置模型"
                            sub?.setTextColor(0xFF8494AE.toInt())
                        }
                        VisionClient.visionState == VisionClient.VS_CHECKING -> {
                            sw.isEnabled = false
                            sw.isChecked = false
                            sub?.text = "验证中…"
                            sub?.setTextColor(0xFF8494AE.toInt())
                        }
                        VisionClient.visionState == VisionClient.VS_YES -> {
                            sw.isEnabled = true
                            sw.isChecked = Config.sceneDigestEnabled
                            sub?.text = if (Config.sceneDigestEnabled) "识别画面喂给对话" else "已关闭"
                            // v8.19g246：用户要求不用绿色——和其它卡小字一样正常灰色
                            sub?.setTextColor(0xFF8494AE.toInt())
                        }
                        VisionClient.visionState == VisionClient.VS_NO -> {
                            sw.isEnabled = false
                            sw.isChecked = false
                            // v8.19g234：用户指定文案（中性灰，不标红）
                            sub?.text = "当前模型无法使用视觉能力"
                            sub?.setTextColor(0xFF8494AE.toInt())
                        }
                        else -> {   // VS_UNKNOWN：还没探测到结果
                            sw.isEnabled = false
                            sw.isChecked = false
                            sub?.text = "验证中…"
                            sub?.setTextColor(0xFF8494AE.toInt())
                        }
                    }
                } finally {
                    suppressVisionCb = false
                }
                refreshFollowGate()   // 2026-12-19：视觉理解状态/开关变了 → 同步「智能操控」可不可开、小字提示
            }
            refreshVision()
            // v8.19g244：把刷新函数暴露给 onResume/switchTab —— 进人设页自动刷新（用户反馈
            // 原来必须手动点一下开关状态才刷新；且换了有视觉的模型返回后仍显示旧状态）
            refreshVisionUi = { refreshVision() }
            sw.setOnCheckedChangeListener { _, on ->
                if (suppressVisionCb) return@setOnCheckedChangeListener   // 代码设置不算用户操作
                Config.sceneDigestEnabled = on
                Config.sceneDigestUserOff = !on   // v8.19g244：记录用户意愿（关过就不自动打开）
                Logx.i(if (on) "视觉理解已开启：回复会参考画面内容（15s 节流）" else "视觉理解已关闭")
                refreshVision()
            }
            // 异步探测当前模型视觉能力（结果回 UI 线程刷新开关状态；能用则自动打开）
            VisionClient.verifyVision { ok ->
                runOnUiThread {
                    if (ok) autoEnableVisionIfUsable()
                    refreshVision()
                }
            }
        }

        // 总开关关闭时六个细分开关置灰（点也点不动）
        fun syncSubEnabled() {
            listOf(swLight, swSit, swHold, swHug, swPiggyback, swCarry).forEach {
                it.isEnabled = Config.behaviorExecute
                it.alpha = if (Config.behaviorExecute) 1f else 0.45f
            }
        }
        syncSubEnabled()

        swTest.setOnCheckedChangeListener { _, on ->
            Config.behaviorTest = on
            Logx.i(if (on) "行为测验已开启" else "行为测验已关闭")
        }
        swExec.setOnCheckedChangeListener { _, on ->
            Config.behaviorExecute = on
            if (on) Config.behaviorTest = true   // 执行必须依赖测验（预测点）
            swTest.isChecked = Config.behaviorTest
            syncSubEnabled()
            Logx.i(if (on) "行为执行已开启：识别到点火/落座/牵手等互动按钮会点击" else "行为执行已关闭")
        }
        swMap.setOnCheckedChangeListener { _, on ->
            Config.mapEnabled = on
            Logx.i(if (on) "地图判断已开启：本地识别当前在哪个图" else "地图判断已关闭")
        }
        swFollow.setOnCheckedChangeListener { _, on ->
            if (suppressFollowCb) return@setOnCheckedChangeListener   // 代码设置不算用户操作
            val visionOn = VisionClient.visionState == VisionClient.VS_YES && Config.sceneDigestEnabled
            if (on && !visionOn) {
                // 2026-12-19 用户：视觉理解的按钮没开 → 智能操控不让开，拨回去并提示
                suppressFollowCb = true
                try { swFollow.isChecked = false } finally { suppressFollowCb = false }
                Config.smartControlEnabled = false
                Logx.i("智能操控：需先开启「视觉理解」才能开启")
                refreshFollowGate()
                return@setOnCheckedChangeListener
            }
            if (!on) {
                Config.smartControlEnabled = false
                Logx.i("智能操控已关闭：技能页里所有技能都不可用")
                refreshFollowGate()   // 视觉开着时用户主动关 → 不显示提示，恢复原小字
                return@setOnCheckedChangeListener
            }
            // 2026-12-19 用户：开「智能操控」前先弹鲸宝风格确认框（每步都调 AI，token 消耗高）
            //   取消/返回 → 开关拨回关、不写配置；点「开启」才真正生效
            val dv = layoutInflater.inflate(R.layout.dialog_skill_smart_control, null)
            val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
                .setView(dv)
                .setCancelable(true)
                .create()
            dlg.window?.let { w ->
                w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                w.decorView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                (dv.parent as? android.view.View)?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                w.setDimAmount(0.45f)
                w.setGravity(android.view.Gravity.CENTER)
                val lp = w.attributes
                if (lp != null) {
                    lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                    lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    w.attributes = lp
                }
            }
            var reverted = false
            fun revertFollow() {
                if (reverted) return
                reverted = true
                suppressFollowCb = true
                try { swFollow.isChecked = false } finally { suppressFollowCb = false }
                Config.smartControlEnabled = false
                refreshFollowGate()
            }
            dlg.setOnCancelListener { revertFollow() }
            dv.findViewById<android.view.View>(R.id.btnSkillSmartCancel).setOnClickListener {
                revertFollow()
                dlg.dismiss()
            }
            dv.findViewById<android.view.View>(R.id.btnSkillSmartOk).setOnClickListener {
                reverted = true   // 已确认，dismiss 后不再拨回
                Config.smartControlEnabled = true
                Logx.i("智能操控已开启：由当前 AI 看对话决定 不动/跟过去/暂停")
                dlg.dismiss()
                refreshFollowGate()
            }
            dlg.show()
        }
        // v8.18g34：三类交互键细分开关——关哪类，行为执行路径就不再主动点哪类
        // v8.19：UI 与日志统一改为「响应式」措辞（这类动作是对方发起、己方响应，不是主动技能）
        swLight.setOnCheckedChangeListener { _, on ->
            Config.execLight = on
            Logx.i(if (on) "主动点火已开启" else "主动点火已关闭（看到火苗不再点击）")
        }
        swSit.setOnCheckedChangeListener { _, on ->
            Config.execSit = on
            Logx.i(if (on) "主动落座已开启" else "主动落座已关闭（看到长凳不再点击）")
        }
        swHold.setOnCheckedChangeListener { _, on ->
            Config.execHold = on
            Logx.i(if (on) "响应牵手已开启" else "响应牵手已关闭（对方伸手不再响应）")
        }
        swHug.setOnCheckedChangeListener { _, on ->
            Config.execHug = on
            Logx.i(if (on) "响应拥抱已开启" else "响应拥抱已关闭（对方张开手臂不再响应）")
        }
        swPiggyback.setOnCheckedChangeListener { _, on ->
            Config.execPiggyback = on
            Logx.i(if (on) "响应背人已开启" else "响应背人已关闭（对方求背不再响应）")
        }
        swCarry.setOnCheckedChangeListener { _, on ->
            Config.execCarry = on
            Logx.i(if (on) "响应抱人已开启" else "响应抱人已关闭（看到抱人键不再点击）")
        }

        // v8.19：伴侣档案计数——取真实记录数（Stitch 稿的「18 位旅人」是占位假数，不采用）
        // PersonaMemory.init(this) 已在 onCreate 调用，此处可直接 list()
        // v8.19g126：抽成 refreshPersonaCount()，onResume 也调一次——
        // 原来只填一次，识别到新朋友后计数不刷新（用户反馈）。
        refreshPersonaCount()
    }

    /**
     * v8.19g126：刷新人设页「对话设定」旁的模型胶囊。
     * 修 bug：原来只在页面构建时填一次，用户切完模型返回后胶囊不刷新，
     * 必须重启软件才显示新模型。现在 onResume（从模型页返回必触发）也刷新一次。
     */
    private fun refreshPersonaChip() {
        try {
            val tv = tabViews.getOrNull(2)?.findViewById<TextView>(R.id.v819_tvModel) ?: return
            Config.alignProvider()
            tv.text = Config.providerChipText()
        } catch (_: Throwable) {}
    }

    /**
     * v8.19g126：刷新人像记忆计数「N 位」。
     * 修 bug：原来只在页面构建时填一次，识别到新朋友后计数不刷新（用户反馈）。
     */
    /**
     * v8.19g244：探测到模型有视觉且用户没手动关过 → 自动打开「视觉理解」（默认开）。
     * 用户主动关过（sceneDigestUserOff）时不覆盖其意愿。
     */
    private fun autoEnableVisionIfUsable() {
        try {
            if (VisionClient.visionState == VisionClient.VS_YES &&
                !Config.sceneDigestEnabled && !Config.sceneDigestUserOff) {
                Config.sceneDigestEnabled = true
                Logx.i("视觉理解自动开启：当前模型支持图片（默认开）")
            }
        } catch (_: Throwable) {}
    }

    private fun refreshPersonaCount() {
        try {
            val tv = tabViews.getOrNull(2)?.findViewById<TextView>(R.id.v819_tvPersonaCount) ?: return
            val n = try { PersonaMemory.list().size } catch (_: Throwable) { 0 }
            tv.text = if (n > 0) "$n 位" else "暂无"
        } catch (_: Throwable) {}
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 订阅引擎状态变化：启动/停止后主页状态实时刷新
        AutoEngine.onStateChanged = { runOnUiThread {
            try {
                refreshHomeStatus()
            } catch (_: Throwable) {}
        } }
        // 订阅全局状态（悬浮窗里手动校准保存 → 主页③校准状态实时变"完成"）
        StatusHub.onUpdate = { runOnUiThread {
            try { refreshHomeStatus() } catch (_: Throwable) {}
        } }
        if (tabViews.isEmpty()) return
        refreshHomeStatus()
        refreshPermsStatus()
        // v8.19g126：从模型页返回后刷新模型胶囊（否则换模型要重启才生效，用户反馈）
        refreshPersonaChip()
        // v8.19g126：人像记忆计数也要刷新（识别到新朋友后不刷新，用户反馈）
        refreshPersonaCount()
        // v8.19g244：视觉理解开关状态也要刷新 + 重新探测当前模型（用户反馈：换模型回来
        // 仍显示旧状态、"无法使用视觉"要手点一下才变）
        refreshVisionUi?.invoke()
        VisionClient.verifyVisionAuto { runOnUiThread { autoEnableVisionIfUsable(); refreshVisionUi?.invoke() } }
        if (currentTab == 0) animateHome()
    }

    override fun onPause() {
        super.onPause()
        AutoEngine.onStateChanged = null
        StatusHub.onUpdate = null
    }

    // ==================== v8.18g28 检查更新 ====================

    /** 启动时的静默检查：有新版本才弹窗，无新版/失败都不打扰用户 */
    private fun silentCheckUpdate() {
        UpdateChecker.check(this) { hasNew, info ->
            updateInfo = info
            refreshUpdateRow()
            if (hasNew && info != null && !updateDialogShown) {
                updateDialogShown = true
                showUpdateDialog(info)
            }
        }
    }

    /** 「我的」页点击「检查更新」：已知有新版→直接跳下载页；否则重新查一次 */
    private fun onMenuUpdateClick() {
        val known = updateInfo
        if (known != null) {
            openDownloadPage(known)
            return
        }
        setUpdateState("检查中…", R.color.text_dim)
        UpdateChecker.check(this) { hasNew, info ->
            updateInfo = info
            refreshUpdateRow()
            if (hasNew && info != null && !updateDialogShown) {
                updateDialogShown = true
                showUpdateDialog(info)
            }
        }
    }

    private fun refreshUpdateRow() {
        if (!UpdateChecker.isConfigured()) setUpdateState("未配置", R.color.text_dim)
        else if (updateInfo != null) setUpdateState("有新版本", R.color.accent)
        else setUpdateState("当前已是最新版本", R.color.text_dim)
    }

    private fun setUpdateState(text: String, colorRes: Int) {
        try {
            val tv = tabViews.getOrNull(3)?.findViewById<TextView>(R.id.tvUpdateState) ?: return
            tv.text = text
            tv.setTextColor(ContextCompat.getColor(this, colorRes))
        } catch (_: Throwable) {
        }
    }

    /** 发现新版本弹窗：右上角  / 点外部空白 / 「下次更新」都能关，不强制更新 */
    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo) {
        try {
            val view = LayoutInflater.from(this).inflate(R.layout.dialog_update, null)
            view.findViewById<TextView>(R.id.tvUpdVersion).text = info.versionText
            view.findViewById<TextView>(R.id.tvUpdLog).text =
                info.changelog.ifBlank { "本次更新未填写说明" }
            val sizeText = info.sizeText
            view.findViewById<TextView>(R.id.tvUpdSize).text =
                if (sizeText.isBlank()) "建议在 Wi-Fi 环境下更新"
                else "安装包 $sizeText · 建议在 Wi-Fi 环境下更新"

            val dialog = AlertDialog.Builder(this)
                .setView(view)
                .setCancelable(true)
                .create()
            dialog.setCanceledOnTouchOutside(true)
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            view.findViewById<View>(R.id.btnUpdClose).setOnClickListener { dialog.dismiss() }
            view.findViewById<View>(R.id.btnUpdLater).setOnClickListener { dialog.dismiss() }
            view.findViewById<View>(R.id.btnUpdGo).setOnClickListener {
                dialog.dismiss()
                // v8.18g108：不再在点击时抬高检测基线。
                // 原实现在此处调 markHandled(info.build)，只要用户点了却没真正装上
                // （下载失败 / 装的是旧包 / 中途放弃），基线就永久停在最新 build 号，
                // 判定 remoteBuild > knownBuild 永远为 false → 此后**再也不提示更新**
                // （2026-09-11 实锤：某台 201 版手机 last_known_build=3 但 last_seen_code=201）。
                // 「装完不重复弹同一版本」改由 UpdateChecker 的 localCode != seenCode 分支负责：
                // 装成功 → 本地 versionCode 变化 → 自动静默同步；没装成 → 基线不动 → 下次照常提示。
                Logx.i("v8.18g108 点击立即更新：不抬检测基线（装成功后再由版本变化自动静默）")
                openDownloadPage(info)
            }
            if (!isFinishing && !isDestroyed) dialog.show()
        } catch (e: Throwable) {
            Logx.err("v8.18g28 更新弹窗失败：${e}")
        }
    }

    /**
     * v8.18g106：跳转夸克下载页——①先复制链接到剪贴板 → ②弹气泡 → ③才跳转。
     * 顺序有意为之：用户跳出去之后若又返回，链接仍在剪贴板，不会白跑一趟。
     * 链接来源见 UpdateChecker.quarkUrl()：蒲公英远程下发优先，内置兜底保命。
     */
    private fun openDownloadPage(info: UpdateChecker.UpdateInfo) {
        val url = UpdateChecker.quarkUrl(this)

        // ① 复制到剪贴板
        val copied = try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("夸克下载链接", url))
            true
        } catch (e: Throwable) {
            Logx.err("v8.18g106 复制下载链接失败：${e}")
            false
        }

        // ② 气泡提示（Android 13+ 系统自带"已复制"，故文案补足"下一步做什么"）
        toast(if (copied) "下载链接已复制，去夸克粘贴即可" else "正在打开下载页")

        // ③ 跳转夸克
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            Logx.i("v8.18g106 已复制并跳转夸克：$url（复制=$copied）")
        } catch (e: Throwable) {
            Logx.err("v8.18g106 跳转夸克失败：${e}")
            toast(if (copied) "打开失败，链接已复制，可粘贴到浏览器" else "无法打开下载页")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** 申请电池白名单，避免切到游戏后后台采集服务被省电策略杀掉。 */
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            }
        } catch (_: Exception) {
        }
    }
}
