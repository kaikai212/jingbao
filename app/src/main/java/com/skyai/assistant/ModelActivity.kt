package com.skyai.assistant

import android.content.Context
import android.graphics.Color
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.core.LlmVendor
import com.skyai.assistant.net.DeepSeekClient
import com.skyai.assistant.net.ModelCatalog
import com.skyai.assistant.net.VisionClient
import java.io.File

/**
 * 二级页：模型接入 · v8.18g16
 * g16：DeepSeek 模型改下拉（Flash-0731 / Pro-0813 / 限时内测 v4.1-flash-0910）；
 *      其它模型厂商、模型全部改下拉；Base URL 仅自定义厂商可改；
 *      各厂商 API Key 独立记忆（切换厂商自动带出）；DeepSeek 栏加「使用此模型」。
 */
class ModelActivity : AppCompatActivity() {

    companion object {
        /** 其它模型展开状态（进程内记忆，跨页面保持） */
        private var visionExpanded = false
    }

    private lateinit var layoutVisionBody: LinearLayout
    private lateinit var tvVisionChevron: TextView
    private lateinit var spVendor: Spinner
    private lateinit var spVendorModel: Spinner
    private lateinit var etVBase: EditText
    private lateinit var etVKey: EditText
    private lateinit var etVModel: EditText
    private lateinit var tvVisionTestResult: TextView
    private lateinit var etDsKey: EditText
    private lateinit var tvCurrentModel: TextView
    /** v8.18g29：提升为字段——思考开关与画质要在 onPause 自动保存里取值 */
    private lateinit var swThinking: androidx.appcompat.widget.SwitchCompat
    private lateinit var etJpeg: EditText
    /** v8.19g286：发送闪退保护开关（要在 onPause/saveAll 里取值） */
    private lateinit var swSendFlashGuard: androidx.appcompat.widget.SwitchCompat

    /** v8.19g296ccp：退出键校准点 ④ —— 标点区内嵌在本页，不跳三级界面 */
    private lateinit var boxExitCalib: LinearLayout
    private lateinit var frameExitInline: FrameLayout
    private lateinit var ivExitInline: ImageView
    private lateinit var tvExitStatus: TextView
    private var exitPctX = 0f
    private var exitPctY = 0f
    private var exitMarked = false
    private var exitMarker: TextView? = null
    /** v8.19g296ccr：图片原始尺寸——等比缩放后按「实际显示矩形」换算百分比，任意比例不变形 */
    private var exitImgW = 0
    private var exitImgH = 0
    private val pickExitShot = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { loadExitShot(it) }
    }

    /** 程序化 setSelection 期间屏蔽 Spinner 回调 */
    private var silent = false
    /** 上次已应用的厂商下标（防 Spinner 初次布局回调覆盖已还原状态） */
    private var lastVendorPos = -1
    /** DeepSeek 下拉中待生效的模型 id（按「使用此模型」才写入配置） */
    private var pendingDsModel = ""
    /** 其它模型下拉中当前选中的模型 id */
    private var pendingVendorModel = ""
    /** v8.19g296cg21：用户动过厂商模型下拉 → 后台清单回来时不再覆盖他的选择 */
    private var userPickedModel = false
    /** v8.19g296cg21：同上，DeepSeek 那栏（他没按「使用此模型」前也别被重建冲掉） */
    private var userPickedDs = false
    /** v8.19g296cg21：DeepSeek 模型下拉（自查刷新要重建，故提为字段） */
    private lateinit var spDsModel: Spinner

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        Screen.refresh(this)
        setContentView(R.layout.activity_model)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }

        // ---------------- DeepSeek 对话模型 ----------------
        etDsKey = findViewById(R.id.etDsKey)
        tvCurrentModel = findViewById(R.id.tvCurrentModel)
        spDsModel = findViewById(R.id.spDsModel)
        val btnUseDs = findViewById<Button>(R.id.btnUseDs)
        val btnTest = findViewById<Button>(R.id.btnTestDs)
        val tvResult = findViewById<TextView>(R.id.tvDsTestResult)
        swThinking = findViewById(R.id.swThinking)

        etDsKey.setText(Config.dsKey)
        // v8.18g93：**只有当前正在使用的供应商**的思考开关可用；未使用的家置灰+强制关
        //（用户语义："没在用的开关不该能动"——从源头避免两个都开/拨了不生效的混乱）
        val swOtherThinking = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.swOtherThinking)
        fun refreshThinkingSwitch() {
            val dsActive = Config.llmProvider != "other"           // 当前在用 DeepSeek
            val oActive = Config.llmProvider == "other"            // 当前在用其它模型
            val oSupported = Config.thinkingMode(Config.oBase, Config.oModel) != Config.ThinkingMode.NONE
            // DeepSeek 开关：仅 DeepSeek 为当前供应商时可用
            swThinking.isEnabled = dsActive
            swThinking.alpha = if (dsActive) 1f else 0.4f
            // 其它模型开关：仅 other 为当前供应商 且 该模型支持参数化关思考 时可用
            val oUsable = oActive && oSupported
            swOtherThinking.isEnabled = oUsable
            swOtherThinking.alpha = if (oUsable) 1f else 0.4f
            // 未使用的家：强制关（思考状态全局唯一，跟随当前供应商）
            if (!dsActive && Config.dsThinking) {
                Config.dsThinking = false
                swThinking.isChecked = false
            }
            if (!oActive && Config.oThinking) {
                Config.oThinking = false
                swOtherThinking.isChecked = false
            }
        }
        refreshThinkingSwitch()
        swThinking.isChecked = Config.dsThinking
        swOtherThinking.isChecked = Config.oThinking
        swOtherThinking.setOnCheckedChangeListener { _, on ->
            Config.oThinking = on
            Logx.i("其它模型深度思考开关 → ${if (on) "开启" else "关闭"}")
            // v8.18g91：互斥——开其它模型思考则自动关 DeepSeek 思考
            if (on && Config.dsThinking) {
                Config.dsThinking = false
                swThinking.isChecked = false
            }
        }
        // v8.18g29：拨动即存——旧版只在点「保存」按钮时写盘，拨完直接返回就会被吃掉
        // （放在 isChecked 赋值之后注册，避免初始化触发一次伪变更）
        swThinking.setOnCheckedChangeListener { _, on ->
            Config.dsThinking = on
            Logx.i("DeepSeek 深度思考开关 → ${if (on) "开启" else "关闭"}")
            // v8.18g91：两开关互斥——开 DeepSeek 思考则自动关其它模型思考（同一时刻只有一个供应商在回复）
            if (on && Config.oThinking) {
                Config.oThinking = false
                swOtherThinking.isChecked = false
            }
        }

        // v8.18g16：DeepSeek 模型下拉（显示名见 Config.DS_MODELS）
        // v8.19g296cg21：清单优先用**盘里自查到的**（厂商真给了才算数），没有才回落到内置两个
        bindDsModels(dsIdList())

        btnTest.setOnClickListener {
            val key = etDsKey.text.toString().trim()
            Config.dsKey = key
            Logx.i("v8.18g109 测试连通：仅 DeepSeek 配置（不跟随当前供应商）")
            tvResult.text = "正在测试…"
            tvResult.setTextColor(Color.parseColor("#8A95B0"))
            Thread {
                try {
                    // v8.18g109：改用 pingDs()——只测 DeepSeek 自己的配置。
                    // 原先调 ping() 会跟随 effectiveProvider()，当前启用"其它模型"时
                    // 这里打的其实是自定义地址，导致"DeepSeek 没填却显示连通"的误报。
                    val r = DeepSeekClient.pingDs()
                    runOnUiThread {
                        tvResult.text = "✓ 连通：$r"
                        tvResult.setTextColor(Color.parseColor("#34D399"))
                        Config.dsConnected = true
                        toast("DeepSeek 已连接 ✓")
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        tvResult.text = "✗ 失败：${e.message}"
                        tvResult.setTextColor(Color.parseColor("#FF7A85"))
                        Config.dsConnected = false
                    }
                }
            }.start()
        }

        // ---------------- 其它模型（可展开） ----------------
        val headerVision = findViewById<View>(R.id.headerVision)
        layoutVisionBody = findViewById(R.id.layoutVisionBody)
        tvVisionChevron = findViewById(R.id.tvVisionChevron)
        spVendor = findViewById(R.id.spVendor)
        spVendorModel = findViewById(R.id.spVendorModel)
        etVBase = findViewById(R.id.etVBase)
        etVKey = findViewById(R.id.etVKey)
        etVModel = findViewById(R.id.etVModel)
        tvVisionTestResult = findViewById(R.id.tvVisionTestResult)

        // v8.18g30：自定义 Base URL 输入即存。
        // 旧版只在「保存」/onPause 时写盘，而 applyVendor 切换厂商会整格覆盖输入框——
        // 用户填完一切换就白填了。改为边输边存到 oBaseCustom（与 oBase 分开，不被厂商切换冲掉）
        etVBase.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                // 双保险：程序化赋值（applyVendor，silent=true）不记；仅自定义厂商（可编辑）才记忆
                if (!silent && etVBase.isEnabled) {
                    val v = e?.toString()?.trim().orEmpty()
                    if (v.isNotBlank()) Config.oBaseCustom = v
                }
            }
        })

        // v8.18g16：厂商下拉（选择即带出该厂商 Base/模型表/上次用的 Key）
        spVendor.adapter = spinnerAdapter(LlmVendor.PRESETS.map { it.name })
        spVendor.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>, v: View?, pos: Int, id: Long) {
                if (silent || pos == lastVendorPos) return
                // v8.18g31：切换前先按「旧厂商」归档当前输入——
                // 旧版直接 applyVendor 重写三格输入框，用户填的 Key / Base / 模型名全被冲掉
                archiveVendorInputs(lastVendorPos)
                lastVendorPos = pos
                applyVendor(pos)
            }
            override fun onNothingSelected(p: AdapterView<*>) {}
        }
        val initPos = findPresetIndex(Config.oBase, Config.oModel)
        lastVendorPos = initPos
        silent = true
        spVendor.setSelection(initPos)
        silent = false
        applyVendor(initPos)

        // v8.19g296cg21：进页面补查一次（后台线程 / 静默 / 成功失败都不提示）——
        //  App 启动那次自查若还在路上或被 10 分钟节流挡掉，这里兜一次；
        //  回来就按盘里的清单重建下拉（内容没变则什么都不做）。
        Thread {
            try {
                val v = LlmVendor.PRESETS.getOrNull(initPos)
                val custom = v?.name == "自定义"
                val base = if (custom) Config.oBaseCustom else v?.base
                // Key 由 ModelCatalog 内部取（含"老单格 o_key"兜底），页面这层不用管
                ModelCatalog.refreshPage(v?.name, base)
            } catch (_: Throwable) {
            }
            runOnUiThread {
                reloadFromCatalog()
                // 兜底：App 启动那次自查可能就在这次之后才落盘 —— 3 秒 / 9 秒各对一次
                val h = android.os.Handler(mainLooper)
                h.postDelayed({ reloadFromCatalog() }, 3000)
                h.postDelayed({ reloadFromCatalog() }, 9000)
            }
        }.start()

        // 展开/收起（点击标题行切换内容体 + 箭头旋转）
        headerVision.setOnClickListener {
            setVisionExpanded(!layoutVisionBody.isShown)
        }
        setVisionExpanded(visionExpanded)

        findViewById<Button>(R.id.btnTestVision).setOnClickListener {
            applyVisionInputs()
            // v8.18g15：同步到 v 字段供 VisionClient.ping() 复用（ping 读 v 字段）
            Config.vBase = Config.oBase
            Config.vKey = Config.oKey
            Config.vModel = Config.oModel
            tvVisionTestResult.text = "正在测试…"
            tvVisionTestResult.setTextColor(Color.parseColor("#8A95B0"))
            Thread {
                try {
                    val r = VisionClient.ping()
                    runOnUiThread {
                        tvVisionTestResult.text = "✓ 连通：$r"
                        tvVisionTestResult.setTextColor(Color.parseColor("#34D399"))
                        // v8.18g33：其它模型连通也计数——主页第一步「模型连接」= dsConnected || oConnected
                        Config.oConnected = true
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        tvVisionTestResult.text = "✗ 失败：${e.message}"
                        tvVisionTestResult.setTextColor(Color.parseColor("#FF7A85"))
                        Config.oConnected = false
                    }
                }
            }.start()
        }

        // ---------------- v8.18g16：当前使用显示 + 使用此模型 ----------------
        val btnUseOther = findViewById<Button>(R.id.btnUseOther)
        // btnUseDs 在 L76 已声明，此处复用（勿重复 findViewById 声明）

        fun refreshCurrent() = refreshCurrentUi()

        // DeepSeek 栏「使用此模型」：下拉选中的模型生效并切回 DeepSeek 供应商
        btnUseDs.setOnClickListener {
            Config.dsModel = pendingDsModel
            // v8.19g122：立即落盘，不依赖后续是否按「保存」（writeProviderNow 内部会写 llmProvider）
            writeProviderNow("deepseek")
            // v8.18g92：使用 DeepSeek → 其它模型的思考自动关（只有当前供应商的思考状态有效）
            Config.oThinking = false
            refreshThinkingSwitch()
            swThinking.isChecked = Config.dsThinking
            swOtherThinking.isChecked = false
            refreshCurrent()
            toast("已使用 DeepSeek · ${Config.dsDisplayName(pendingDsModel)}")
        }

        btnUseOther.setOnClickListener {
            applyVisionInputs()
            when {
                Config.oKey.isBlank() -> {
                    tvVisionTestResult.text = "✗ 请先填写该厂商的 API Key"
                    tvVisionTestResult.setTextColor(Color.parseColor("#FF7A85"))
                }
                Config.oBase.isBlank() || Config.oModel.isBlank() -> {
                    tvVisionTestResult.text = "✗ Base URL 与模型名不能为空"
                    tvVisionTestResult.setTextColor(Color.parseColor("#FF7A85"))
                }
                else -> {
                    Config.llmProvider = "other"
                    // v8.19g122【关键修复】点「使用此模型」立即落盘。
                    // 旧版只改内存里的 llmProvider，若用户没再按「保存」就直接返回/切后台，
                    // 某些路径（如进程被杀）会丢掉这个选择，下次启动读到的还是旧的 deepseek
                    // —— 用户表现就是"切了千问还是显示 deepseek"。这里立刻写盘，消除时序依赖。
                    writeProviderNow("other")
                    // v8.18g92：使用其它模型 → DeepSeek 的思考自动关（对称；只有当前供应商的思考状态有效）
                    Config.dsThinking = false
                    refreshThinkingSwitch()
                    swOtherThinking.isChecked = Config.oThinking
                    swThinking.isChecked = false
                    refreshCurrent()
                    Toast.makeText(
                        this, "已切换：其它模型 · ${Config.oModel}", Toast.LENGTH_SHORT).show()
                    Logx.ok("v8.19g122 已切到其它模型：${Config.oModel}（已立即落盘）")
                }
            }
        }
        refreshCurrent()

        // ---------------- 画面参数 + 校准导出/导入 ----------------
        val etCapW = findViewById<EditText>(R.id.etCapW)
        etJpeg = findViewById(R.id.etJpeg)
        // v8.18g59：显示本机实际原生采集分辨率（跟随各设备 Screen.gameWidth），锁定不可调
        etCapW.setText("${Config.captureWidth}（跟随本机原生，不可调）")
        etCapW.isEnabled = false
        etJpeg.setText(Config.jpegQuality.toString())
        // v8.17y：显示本机分辨率最大宽度，提示超出会被截断
        val capMax = com.skyai.assistant.core.Screen.gameWidth
        // v8.18：OCR 引擎尺寸自适应，1280 为质量/速度平衡点；低于 1000 识别精度下降
        findViewById<TextView>(R.id.tvCapWMax).text =
            "最大可填：${capMax}px（本机分辨率）｜推荐 1280px（识别最佳平衡，勿低于 1000）"

        // v8.17z6：OCR 引擎同图对比（后台线程，结果写 filesDir/ocr_test/compare_results.json）
        if (intent.getBooleanExtra("run_ocr_compare", false)) {
            val tvBench = TextView(this)
            tvBench.setPadding(24, 12, 24, 12)
            tvBench.textSize = 13f
            (findViewById<View>(R.id.tvCapWMax).parent as? android.view.ViewGroup)?.addView(tvBench)
            Thread {
                try {
                    val dir = File(filesDir, "ocr_test").apply { mkdirs() }
                    // 图从 /data/local/tmp/ocr_bench/ 注入（adb push 后 run-as cp）
                    val src = File("/data/local/tmp/ocr_bench")
                    val imgs = src.listFiles { f -> f.extension == "jpg" }?.sortedBy { it.name } ?: emptyList()
                    val rec = com.skyai.assistant.vision.RapidRec
                    com.skyai.assistant.vision.RapidFull.init(applicationContext)
                    val recognizer = com.google.mlkit.vision.text.TextRecognition.getClient(
                        com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build())
                    val entries = mutableListOf<String>()
                    runOnUiThread { tvBench.text = "找到 ${imgs.size} 张图，开始对比…" }
                    for (f in imgs) {
                        val bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath) ?: continue
                        val t0 = System.currentTimeMillis()
                        val ml = com.google.android.gms.tasks.Tasks.await(
                            recognizer.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0)))
                            .textBlocks.flatMap { b -> b.lines.map { it.text.trim() } }
                            .filter { it.length >= 2 }.distinct()
                        val mlMs = System.currentTimeMillis() - t0
                        val t1 = System.currentTimeMillis()
                        val rp = com.skyai.assistant.vision.RapidFull.recognizeFull(bmp)
                        val rpMs = System.currentTimeMillis() - t1
                        val mlJson = ml.joinToString(",", "[", "]") { "\"" + it.replace("\"", "'") + "\"" }
                        val rpJson = rp.joinToString(",", "[", "]") {
                            "{\"text\":\"" + it.text.replace("\"", "'") + "\",\"conf\":" +
                                "%.2f".format(it.conf) + "}"
                        }
                        entries.add("{\"file\":\"${f.name}\",\"mlkit_ms\":$mlMs,\"mlkit\":$mlJson," +
                            "\"rapid_ms\":$rpMs,\"rapid\":$rpJson}")
                        runOnUiThread { tvBench.text = "已识别 ${entries.size}/${imgs.size}：${f.name}（ML ${mlMs}ms / Rapid ${rpMs}ms）" }
                        bmp.recycle()
                    }
                    File(dir, "compare_results.json")
                        .writeText("[" + entries.joinToString(",\n") + "]", Charsets.UTF_8)
                    runOnUiThread { tvBench.text = "✅ 完成 ${entries.size} 张，结果已写 compare_results.json" }
                } catch (e: Throwable) {
                    android.util.Log.e("OcrBench", "对比异常", e)
                    runOnUiThread { tvBench.text = "✗ ${e.javaClass.simpleName}: ${e.message}" }
                }
            }.start()
        }

        // v8.19g286：发送闪退保护开关（替代原「导出校准 / 从剪贴板导入校准」两按钮）
        // 先 isChecked 再挂 listener，避免初始化触发一次伪变更
        swSendFlashGuard = findViewById(R.id.swSendFlashGuard)
        swSendFlashGuard.isChecked = Config.sendFlashGuard
        // v8.19g296ccp：「退出键校准点 ④」整行只在开关打开时出现，标点区就在本页内嵌展开
        val rowExitCalib = findViewById<LinearLayout>(R.id.rowExitCalib)
        boxExitCalib = findViewById(R.id.boxExitCalib)
        frameExitInline = findViewById(R.id.frameExitInline)
        ivExitInline = findViewById(R.id.ivExitInline)
        tvExitStatus = findViewById(R.id.tvExitStatus)
        if (Config.shotExitX > 0f) {
            exitPctX = Config.shotExitX
            exitPctY = Config.shotExitY
            exitMarked = true
            tvExitStatus.text = "已标：${"%.1f".format(exitPctX)}% , ${"%.1f".format(exitPctY)}%（重新标点会覆盖）"
        }
        // v8.19g296ccs：**图片落盘恢复**——开关一开一关/页面重进后内存 Bitmap 会丢，
        //  坐标还在但标记画不出来（用户 21:26 实弹）。选图时另存到私有目录，这里自动读回。
        restoreExitCalibImage()
        rowExitCalib.visibility = if (Config.sendFlashGuard) View.VISIBLE else View.GONE
        boxExitCalib.visibility = View.VISIBLE   // 开关打开 = 标点区直接可见（不再有展开按钮）
        swSendFlashGuard.setOnCheckedChangeListener { _, on ->
            Config.sendFlashGuard = on
            rowExitCalib.visibility = if (on) View.VISIBLE else View.GONE
            if (on) {
                boxExitCalib.visibility = View.VISIBLE
                // 重开后按当前显示矩形把标记放回（frame 尺寸可能变过）
                frameExitInline.post { refreshExitMarkerFromPct() }
            }
            Logx.i("发送异常保护 → ${if (on) "开启（发送键避让系统手势区 + 退出键校准点可见）" else "关闭（默认行为）"}")
        }
        findViewById<Button>(R.id.btnSelExitShot).setOnClickListener {
            pickExitShot.launch("image/*")
        }
        findViewById<Button>(R.id.btnSaveExitKey).setOnClickListener { saveExitKeyCalib() }
        frameExitInline.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
                // v8.19g296ccr：只在「图片实际显示矩形」内换算百分比——fitCenter 等比缩放后
                //  上下/左右可能留白，按整个框算会把坐标压歪（用户 21:24 实弹：图被拉变形）。
                val r = exitImageRect()
                if (r != null) {
                    val left = r[0]; val top = r[1]; val dw = r[2]; val dh = r[3]
                    if (e.x >= left && e.x <= left + dw && e.y >= top && e.y <= top + dh) {
                        exitPctX = ((e.x - left) / dw * 100f).coerceIn(0f, 100f)
                        exitPctY = ((e.y - top) / dh * 100f).coerceIn(0f, 100f)
                        exitMarked = true
                        placeExitMarker(e.x, e.y)
                        tvExitStatus.text = "已标：${"%.1f".format(exitPctX)}% , ${"%.1f".format(exitPctY)}%"
                    }
                }
            }
            true
        }

        findViewById<Button>(R.id.btnSaveModel).setOnClickListener {
            saveAll()
            Logx.ok("模型设置已保存")
            toast("已保存")
        }
    }

    /** v8.19g296ccp：把选中的截图铺进内嵌标点区（inSampleSize 防大图 OOM） */
    private fun loadExitShot(uri: Uri) {
        try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            val bmp = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            if (bmp == null) {
                toast("图片读取失败，换一张试试")
                return
            }
            ivExitInline.setImageBitmap(bmp)
            exitImgW = bmp.width
            exitImgH = bmp.height
            // v8.19g296ccs：落盘到私有目录（URI 权限会过期，复制文件最稳），供重进页面恢复
            try {
                java.io.FileOutputStream(exitCalibFile()).use {
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
                }
            } catch (_: Throwable) {}
            // 图片换了新的（比例可能不同）→ 按新显示矩形把已有标记放回原百分比位置
            frameExitInline.post { refreshExitMarkerFromPct() }
        } catch (e: Throwable) {
            toast("图片读取失败：${e.message?.take(40)}")
        }
    }

    private fun exitCalibFile() = java.io.File(filesDir, "exit_calib.jpg")

    private fun restoreExitCalibImage() {
        val f = exitCalibFile()
        if (!f.exists()) return
        try {
            val bmp = BitmapFactory.decodeFile(f.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return
            ivExitInline.setImageBitmap(bmp)
            exitImgW = bmp.width
            exitImgH = bmp.height
            frameExitInline.post { refreshExitMarkerFromPct() }
        } catch (_: Throwable) {}
    }

    /** fitCenter 下图片实际显示矩形 [left, top, drawW, drawH]——任意比例不变形 */
    private fun exitImageRect(): FloatArray? {
        val w = frameExitInline.width.toFloat()
        val h = frameExitInline.height.toFloat()
        if (w <= 0f || h <= 0f || exitImgW <= 0 || exitImgH <= 0) return null
        val scale = minOf(w / exitImgW, h / exitImgH)
        val dw = exitImgW * scale
        val dh = exitImgH * scale
        return floatArrayOf((w - dw) / 2f, (h - dh) / 2f, dw, dh)
    }

    private fun refreshExitMarkerFromPct() {
        if (!exitMarked) return
        val r = exitImageRect() ?: return
        placeExitMarker(r[0] + exitPctX / 100f * r[2], r[1] + exitPctY / 100f * r[3])
    }

    private fun placeExitMarker(x: Float, y: Float) {
        if (exitMarker == null) {
            val m = TextView(this).apply {
                text = "4"
                textSize = 12f
                setTextColor(0xFFFFFFFF.toInt())
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_marker_green)
            }
            frameExitInline.addView(m, FrameLayout.LayoutParams(52, 52))
            exitMarker = m
        }
        val lp = exitMarker!!.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = (x - 26).toInt().coerceAtLeast(0)
        lp.topMargin = (y - 26).toInt().coerceAtLeast(0)
        exitMarker!!.layoutParams = lp
    }

    private fun saveExitKeyCalib() {
        if (!exitMarked) {
            toast("请先在截图上点一下键盘的返回/收起键")
            return
        }
        Config.shotExitX = exitPctX
        Config.shotExitY = exitPctY
        tvExitStatus.text = "已保存：${"%.1f".format(exitPctX)}% , ${"%.1f".format(exitPctY)}%"
        toast("退出键校准完成：${"%.1f".format(exitPctX)}% , ${"%.1f".format(exitPctY)}%")
    }

    /**
     * v8.18g29：离开页面自动保存。
     * 旧版只有点「保存」按钮才写盘，用户填完 Base URL / 模型名直接返回就被清零——现在返回即存。
     */
    override fun onPause() {
        super.onPause()
        try {
            saveAll()
        } catch (_: Throwable) {
        }
    }

    /** 收集本页输入写入配置（保存按钮与 onPause 共用） */
    private fun saveAll() {
        Config.dsKey = etDsKey.text.toString().trim()
        Config.dsThinking = swThinking.isChecked
        if (Config.dsThinking) Config.oThinking = false   // v8.18g92：保险互斥（onPause 保存路径）
        applyVisionInputs()
        // v8.19g122：这里**不再**做"按 Key 有无推断供应商"（见 alignProviderOnSave 删除说明）。
        // 供应商切换只有「使用此模型」按钮一条路径，它自己会落盘（writeProviderNow）。
        // alignProvider() 仅作兜底：处理"某一家根本没填 Key"的历史残缺配置。
        Config.alignProvider()
        // v8.18：captureWidth 固定 1920（Config 内锁定），无需保存
        Config.jpegQuality = etJpeg.text.toString().toIntOrNull() ?: 62
        // v8.19g286：闪退保护开关（listener 已即时写，这里兜底 onPause 路径）
        Config.sendFlashGuard = swSendFlashGuard.isChecked
        // v8.19g228：模型保存/选中的瞬间自动探测视觉能力（并行色块测试，快供应商 1-3s 出结果，
        // 节流 30s）。结果写 Config.visionCapable → 技能页「视觉理解」开关即时亮/灰
        VisionClient.verifyVisionAuto()
    }

    // ---------------------------------------------------------------- 下拉与厂商

    // ------------------------------------------------ v8.19g296cg21：模型清单自查
    //
    // 用户要求（2026-11-19 00:22）：「只要有 key 连着的，开启 app 自己自动全查一遍入盘；
    // 不在册就自动改；列表也改一次到尾；注意要保存；不要弹提示」。
    // 实现在 net/ModelCatalog.kt：抓 /models → 存 SharedPreferences → 当前模型不在册就换同族。
    // 这里只负责**把盘里的清单画到下拉里**，以及进页面时补查一次（后台线程，静默）。

    /** DeepSeek 下拉要显示的 id 清单：盘里有就用盘里的，没有回落内置两个 */
    private fun dsIdList(): List<String> =
        ModelCatalog.modelsFor(ModelCatalog.SCOPE_DS, Config.dsBase)?.takeIf { it.isNotEmpty() }
            ?: Config.DS_MODELS.map { it.first }

    /** 重建 DeepSeek 模型下拉（显示名走 dsDisplayName，未知 id 原样显示） */
    private fun bindDsModels(ids: List<String>) {
        userPickedDs = false
        val list = if (ids.isEmpty()) Config.DS_MODELS.map { it.first } else ids
        val cur = Config.dsModel
        pendingDsModel = if (cur in list) cur else (list.firstOrNull() ?: cur)
        spDsModel.adapter = spinnerAdapter(list.map { Config.dsDisplayName(it) })
        spDsModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>, v: View?, pos: Int, id: Long) {
                if (silent) return
                if (pos in list.indices) {
                    pendingDsModel = list[pos]
                    userPickedDs = true
                }
            }
            override fun onNothingSelected(p: AdapterView<*>) {}
        }
        silent = true
        spDsModel.setSelection(list.indexOf(pendingDsModel).coerceAtLeast(0))
        silent = false
    }

    /** 切换厂商 / 后台清单回来时，按盘里的清单重建两个下拉（内容没变就什么都不做，避免闪烁） */
    private fun reloadFromCatalog() {
        if (isFinishing) return
        try {
            val ids = dsIdList()
            if (!userPickedDs && ids.map { Config.dsDisplayName(it) } != adapterItems(spDsModel)) {
                bindDsModels(ids)
            }
            val v = LlmVendor.PRESETS.getOrNull(spVendor.selectedItemPosition)
            if (v != null && v.name != "自定义" && !userPickedModel) {
                val fetched = ModelCatalog.modelsFor(v.name, v.base)
                if (!fetched.isNullOrEmpty() && fetched != adapterItems(spVendorModel)) fillVendorModels(v)
            }
            refreshCurrentUi()
        } catch (_: Throwable) {}
    }

    private fun adapterItems(sp: Spinner): List<String> {
        val a = sp.adapter ?: return emptyList()
        return (0 until a.count).map { a.getItem(it)?.toString() ?: "" }
    }

    /** 顶部「当前使用」——v8.18g109 起用 effectiveProvider()，避免"选的那家没 Key 自动回退"时显示错 */
    private fun refreshCurrentUi() {
        val other = DeepSeekClient.effectiveProvider() == "other"
        tvCurrentModel.text = if (other) {
            val vendorName = LlmVendor.PRESETS.getOrNull(
                findPresetIndex(Config.oBase, Config.oModel))?.name ?: "自定义"
            "其它模型 · $vendorName · ${Config.oModel.ifBlank { "未设置" }}"
        } else "DeepSeek · ${Config.dsDisplayName(Config.dsModel)}"
    }

    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> {
        val a = ArrayAdapter(this, R.layout.item_spinner_model, items)
        a.setDropDownViewResource(R.layout.item_spinner_dropdown)
        return a
    }

    /** base+模型都命中才算该厂商；否则一律视为自定义（保住用户手填的模型名不被静默改掉）
     *  v8.19g296cg21：自查清单里有的也算命中 —— 否则"智谱抓回来的新模型"会被误判成自定义，
     *  页面直接跳到自定义那栏，Base/Key 全错位。 */
    private fun findPresetIndex(base: String, model: String): Int {
        LlmVendor.PRESETS.forEachIndexed { i, p ->
            if (p.base != base) return@forEachIndexed
            if (p.models.any { it.first == model }) return i
            if (model.isNotBlank() && ModelCatalog.contains(p.name, base, model)) return i
            // 2026-12-19：当前模型是已退役型号（如 kimi-k2.7-code，下拉已移除）→ 仍归到它自己那家厂商，
            // 不能被当成「自定义」把 Base/Key 错位
            if (model.isNotBlank() && ModelCatalog.isRetiredModel(model)) return i
        }
        return LlmVendor.PRESETS.size - 1 // 自定义
    }

    /** 选中某厂商：填 Base（锁定，仅自定义可编辑）、挂模型下拉、带出该厂商的 Key */
    private fun applyVendor(pos: Int) {
        val vendor = LlmVendor.PRESETS.getOrNull(pos) ?: return
        val custom = vendor.name == "自定义"
        // v8.18g32：程序化赋值期间屏蔽 TextWatcher——
        // 否则预置厂商 setText(base) 那一刻 isEnabled 尚未翻转，监听器会把厂商 base
        // 当成用户输入写进 oBaseCustom，把自定义地址污染掉（19:18 实测翻车）
        silent = true
        try {
            if (custom) {
                etVBase.isEnabled = true
                etVBase.setTextColor(ContextCompat.getColor(this, R.color.text))
                spVendorModel.visibility = View.GONE
                etVModel.visibility = View.VISIBLE
                // v8.18g31：模型名也用自定义专用存储（oModel 是全局的，会被预置厂商改写）
                val modelFallback = if (LlmVendor.PRESETS.none { p -> p.models.any { m -> m.first == Config.oModel } }) Config.oModel else ""
                etVModel.setText(Config.oModelCustom.ifBlank { modelFallback })
                // v8.18g30：切回自定义时把上次填的 Base URL 填回来。
                // 老用户兼容：oBaseCustom 为空、且当前 oBase 不属于任何预置厂商 → 它本身就是自定义地址
                val fallback = if (LlmVendor.PRESETS.none { it.base == Config.oBase }) Config.oBase else ""
                etVBase.setText(Config.oBaseCustom.ifBlank { fallback })
            } else {
                etVBase.setText(vendor.base)
                etVBase.isEnabled = false
                etVBase.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
                spVendorModel.visibility = View.VISIBLE
                etVModel.visibility = View.GONE
                fillVendorModels(vendor)
            }
            // 该厂商上次用的 Key 自动带出（o_key_book）
            etVKey.setText(Config.oKeyGet(vendor.name))
        } finally {
            silent = false
        }
    }

    /**
     * v8.18g31：切换厂商前，把界面上当前的输入按「旧厂商」归档。
     * applyVendor 会整格重写 Base / 模型 / Key，不先归档的话用户填的自定义内容全被冲掉。
     */
    private fun archiveVendorInputs(vendorPos: Int) {
        val vendor = LlmVendor.PRESETS.getOrNull(vendorPos) ?: return
        val key = etVKey.text.toString().trim()
        if (key.isNotBlank()) Config.oKeyPut(vendor.name, key)
        if (vendor.name == "自定义") {
            val base = etVBase.text.toString().trim()
            val model = etVModel.text.toString().trim()
            if (base.isNotBlank()) Config.oBaseCustom = base
            if (model.isNotBlank()) Config.oModelCustom = model
        }
    }

    /** 挂载厂商的模型下拉；当前 oModel 在表内则选中它，否则选第一个 */
    private fun fillVendorModels(vendor: LlmVendor) {
        // v8.19g296cg21：**盘里自查到的清单优先**（"列表也改一次到尾"），没有才用内置预设
        userPickedModel = false          // 换厂商 = 重新开始，别拿上一家的"用户动过"当理由
        val fetched = ModelCatalog.modelsFor(vendor.name, vendor.base)
        val models = if (!fetched.isNullOrEmpty()) fetched.map { it to it } else vendor.models
        spVendorModel.adapter = spinnerAdapter(models.map { it.second })
        spVendorModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>, v: View?, pos: Int, id: Long) {
                if (silent) return
                if (pos in models.indices) {
                    pendingVendorModel = models[pos].first
                    userPickedModel = true
                }
            }
            override fun onNothingSelected(p: AdapterView<*>) {}
        }
        val idx = models.indexOfFirst { it.first == Config.oModel }
        pendingVendorModel = models[idx.coerceAtLeast(0)].first
        silent = true
        spVendorModel.setSelection(idx.coerceAtLeast(0))
        silent = false
    }

    /** 把当前厂商栏的输入写入 Config（Key 顺带记到该厂商名下） */
    private fun applyVisionInputs() {
        val vendor = LlmVendor.PRESETS.getOrNull(spVendor.selectedItemPosition) ?: return
        val custom = vendor.name == "自定义"
        Config.oBase = etVBase.text.toString().trim()
        // v8.18g30：自定义厂商时同步留底一份，供切走再切回时恢复
        if (custom) Config.oBaseCustom = Config.oBase
        val key = etVKey.text.toString().trim()
        Config.oKey = key
        Config.oKeyPut(vendor.name, key)
        Config.oModel = if (custom) etVModel.text.toString().trim()
        else pendingVendorModel.ifBlank { vendor.models.firstOrNull()?.first ?: "" }
        // v8.18g31：自定义厂商时模型名同步留底
        if (custom) Config.oModelCustom = Config.oModel
    }

    /**
     * v8.19g122：把「用户显式选择供应商」立即写盘。
     *
     * 修 2026-09-14 实测 bug：点「使用此模型」旧版只改内存里的 llmProvider 不落盘，
     * 且会被 Config.alignProvider() 的兜底判断推回 —— 用户选择随时可能丢失。
     * 这里写盘 + 打标记（providerUserLocked），让兜底逻辑不得推翻用户的选择。
     */
    private fun writeProviderNow(want: String) {
        Config.llmProvider = want
        Config.markProviderUserLocked()
        Logx.ok("v8.19g122 供应商显式选择已落盘：llmProvider=$want")
    }

    private fun setVisionExpanded(expanded: Boolean) {
        visionExpanded = expanded
        layoutVisionBody.visibility = if (expanded) View.VISIBLE else View.GONE
        tvVisionChevron.text = if (expanded) "▾" else "▸"
        tvVisionChevron.animate().rotation(if (expanded) 0f else -90f).setDuration(180).start()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
