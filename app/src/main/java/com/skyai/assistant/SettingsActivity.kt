package com.skyai.assistant

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.FileProvider
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen
import com.skyai.assistant.core.VisionPreset
import com.skyai.assistant.net.DeepSeekClient
import com.skyai.assistant.net.VisionClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 设置界面：模型接入（DeepSeek 对话 / 视觉识别）、画面参数。
 * 与「主界面」解耦——模型配置较重，独立一页更好维护。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var etDsBase: EditText
    private lateinit var etDsKey: EditText
    private lateinit var etDsModel: EditText
    private lateinit var etVBase: EditText
    private lateinit var etVKey: EditText
    private lateinit var etVModel: EditText
    private lateinit var etCapW: EditText
    private lateinit var etJpeg: EditText
    private lateinit var spVision: Spinner
    private lateinit var swThinking: SwitchCompat
    private lateinit var swBehaviorTest: SwitchCompat
    private lateinit var swBehaviorExec: SwitchCompat
    private var visionBody: android.view.View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        setContentView(R.layout.activity_settings)
        bindViews()
        loadConfig()
        setupListeners()
    }

    private fun bindViews() {
        etDsBase = findViewById(R.id.etDsBase)
        etDsKey = findViewById(R.id.etDsKey)
        etDsModel = findViewById(R.id.etDsModel)
        etVBase = findViewById(R.id.etVBase)
        etVKey = findViewById(R.id.etVKey)
        etVModel = findViewById(R.id.etVModel)
        etCapW = findViewById(R.id.etCapW)
        etJpeg = findViewById(R.id.etJpeg)
        spVision = findViewById(R.id.spVision)
        swThinking = findViewById(R.id.swThinking)
        swBehaviorTest = findViewById(R.id.swBehaviorTest)
        swBehaviorExec = findViewById(R.id.swBehaviorExec)
        visionBody = findViewById(R.id.visionBody)

        // 视觉模型高级设置默认折叠隐藏（默认用内置智谱 Key，萌新无需理会）
        findViewById<android.widget.TextView>(R.id.visionTitle).setOnClickListener {
            val v = visionBody ?: return@setOnClickListener
            v.visibility = if (v.visibility == android.view.View.VISIBLE) android.view.View.GONE
            else android.view.View.VISIBLE
        }

        val names = VisionPreset.PRESETS.map { it.name }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spVision.adapter = adapter
    }

    private fun loadConfig() {
        etDsBase.setText(Config.dsBase)
        etDsKey.setText(Config.dsKey)
        etDsModel.setText(Config.dsModel)
        etVBase.setText(Config.vBase)
        etVKey.setText(Config.vKey)
        etVModel.setText(Config.vModel)
        etCapW.setText(Config.captureWidth.toString())
        // v8.18g58：采集分辨率跟随设备原生，锁定不可编辑（仅展示）
        etCapW.isEnabled = false
        etCapW.isFocusable = false
        etJpeg.setText(Config.jpegQuality.toString())

        val idx = VisionPreset.PRESETS.indexOfFirst { it.base == Config.vBase && it.model == Config.vModel }
        spVision.setSelection(if (idx >= 0) idx else VisionPreset.PRESETS.lastIndex)
        // v8.18g93：只有当前正在使用的供应商的思考开关可用；未使用 → 置灰+强制关
        val dsActive2 = Config.llmProvider != "other"
        swThinking.isEnabled = dsActive2
        swThinking.alpha = if (dsActive2) 1f else 0.4f
        if (!dsActive2 && Config.dsThinking) Config.dsThinking = false
        swThinking.isChecked = Config.dsThinking
        swThinking.setOnCheckedChangeListener { _, on ->
            Config.dsThinking = on
            if (on) Config.oThinking = false   // 互斥：开 DeepSeek 思考 → 关其它模型思考
        }
        // 设置页无"其它模型深度思考"开关（该开关在模型接入页），此处仅做能力联动兜底
        swBehaviorTest.isChecked = Config.behaviorTest
        swBehaviorExec.isChecked = Config.behaviorExecute
    }

    private fun saveConfig(): Boolean {
        val vBase = etVBase.text.toString().trim()
        val vModel = etVModel.text.toString().trim()
        if (vBase.isBlank() || vModel.isBlank()) {
            toast("请填写视觉模型 Base URL 与模型名（可用上方预设）")
            return false
        }
        Config.dsBase = etDsBase.text.toString().ifBlank { "https://api.deepseek.com/v1" }
        Config.dsKey = etDsKey.text.toString().trim()
        Config.dsModel = etDsModel.text.toString().ifBlank { "deepseek-v4-flash" }
        Config.vBase = vBase
        Config.vKey = etVKey.text.toString().trim()
        Config.vModel = vModel
        Config.captureWidth = (etCapW.text.toString().toIntOrNull() ?: 1280).coerceIn(360, com.skyai.assistant.core.Screen.gameWidth)
        Config.jpegQuality = etJpeg.text.toString().toIntOrNull() ?: 62
        Config.dsThinking = swThinking.isChecked
        if (Config.dsThinking) Config.oThinking = false   // v8.18g92：保存时同步互斥
        Config.behaviorTest = swBehaviorTest.isChecked
        Config.behaviorExecute = swBehaviorExec.isChecked
        etCapW.setText(Config.captureWidth.toString())
        etJpeg.setText(Config.jpegQuality.toString())
        Logx.ok("模型设置已保存")
        return true
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<Button>(R.id.btnHelp).setOnClickListener {
            startActivity(Intent(this, HelpActivity::class.java))
        }

        // 「导出校准信息」：输出各校准点的百分比位置与换算像素坐标
        findViewById<Button>(R.id.btnExportCalib).setOnClickListener { exportCalib() }
        // 「导入校准信息」：从剪贴板恢复（重装/换机后一键找回）
        findViewById<Button>(R.id.btnImportCalib).setOnClickListener { importCalib() }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            if (saveConfig()) {
                toast("已保存")
                finish()
            }
        }

        findViewById<Button>(R.id.btnTestDs).setOnClickListener {
            saveConfig()
            toast("正在测试 DeepSeek…（约几秒）")
            Thread {
                try {
                    val r = DeepSeekClient.ping()
                    Logx.ok("DeepSeek 连通：$r")
                    runOnUiThread { toast("DeepSeek 连通 ✓：$r") }
                } catch (e: Exception) {
                    Logx.err("DeepSeek 失败：${e.message}")
                    runOnUiThread { toast("DeepSeek 失败：${e.message}") }
                }
            }.start()
        }

        findViewById<Button>(R.id.btnTestV).setOnClickListener {
            saveConfig()
            toast("正在测试视觉模型…（约几秒）")
            Thread {
                try {
                    VisionClient.ping()
                    Logx.ok("视觉模型连通")
                    runOnUiThread { toast("视觉模型连通 ✓") }
                } catch (e: Exception) {
                    Logx.err("视觉模型失败：${e.message}")
                    runOnUiThread { toast("视觉模型失败：${e.message}") }
                }
            }.start()
        }

        spVision.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long
            ) {
                val p = VisionPreset.PRESETS[position]
                if (p.base.isNotBlank()) {
                    etVBase.setText(p.base)
                    etVModel.setText(p.model)
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** 导入校准信息：优先解析 JSON（机器可读段），兼容旧文本格式 */
    private fun importCalib() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.text?.toString()
        if (text.isNullOrBlank()) {
            toast("剪贴板为空，请先复制导出的校准信息")
            return
        }
        var count = 0
        // 方案一：JSON 可恢复数据段（JSON:{...}）
        val jm = Regex("JSON:(\\{.*?\\})", RegexOption.DOT_MATCHES_ALL).find(text)
        if (jm != null) {
            try {
                val o = JSONObject(jm.groupValues[1])
                fun putPair(key: String, setter: (Float, Float) -> Unit) {
                    o.optJSONArray(key)?.let { arr ->
                        val x = arr.optDouble(0); val y = arr.optDouble(1)
                        if (!x.isNaN() && !y.isNaN()) { setter(x.toFloat(), y.toFloat()); count++ }
                    }
                }
                putPair("bubble") { x, y -> Config.calibBubbleX = x; Config.calibBubbleY = y }
                putPair("input") { x, y -> Config.calibInputX = x; Config.calibInputY = y }
                putPair("send") { x, y -> Config.calibSendX = x; Config.calibSendY = y }
                putPair("exit") { x, y -> Config.calibExitX = x; Config.calibExitY = y }
                putPair("move") { x, y ->
                    Config.calibMoveCx = x; Config.calibMoveCy = y
                    Config.calibMoveL = (x - 12).coerceIn(0f, 100f)
                    Config.calibMoveT = (y - 12).coerceIn(0f, 100f)
                    Config.calibMoveR = (x + 12).coerceIn(0f, 100f)
                    Config.calibMoveB = (y + 12).coerceIn(0f, 100f)
                }
                o.optJSONArray("swipe")?.let { arr ->
                    if (arr.length() >= 4) {
                        Config.calibSwipeL = arr.optDouble(0).toFloat()
                        Config.calibSwipeT = arr.optDouble(1).toFloat()
                        Config.calibSwipeR = arr.optDouble(2).toFloat()
                        Config.calibSwipeB = arr.optDouble(3).toFloat()
                        count++
                    }
                }
            } catch (_: Exception) {}
            if (count > 0) {
                Logx.ok("已从 JSON 导入 $count 组校准点")
                toast("已导入 $count 组校准点")
                return
            }
        }
        // 方案二：旧文本格式（百分比行）
        fun set(label: String, setter: (Float, Float) -> Unit) {
            val m = Regex("""$label：\(([\d.]+)%, ([\d.]+)%\)""").find(text) ?: return
            val x = m.groupValues[1].toFloatOrNull() ?: return
            val y = m.groupValues[2].toFloatOrNull() ?: return
            setter(x, y)
            count++
        }
        set("① 聊天气泡") { x, y -> Config.calibBubbleX = x; Config.calibBubbleY = y }
        set("② 聊天输入框") { x, y -> Config.calibInputX = x; Config.calibInputY = y }
        set("③ 发送/回车键") { x, y -> Config.calibSendX = x; Config.calibSendY = y }
        set("④ 退出聊天框") { x, y -> Config.calibExitX = x; Config.calibExitY = y }
        set("⑤ 方向键") { x, y ->
            Config.calibMoveCx = x; Config.calibMoveCy = y
            Config.calibMoveL = (x - 12).coerceIn(0f, 100f)
            Config.calibMoveT = (y - 12).coerceIn(0f, 100f)
            Config.calibMoveR = (x + 12).coerceIn(0f, 100f)
            Config.calibMoveB = (y + 12).coerceIn(0f, 100f)
        }
        if (count > 0) {
            Logx.ok("已从剪贴板导入 $count 个校准点")
            toast("已导入 $count 个校准点")
        } else {
            toast("未识别到校准信息，请复制导出的完整文本")
        }
    }

    /** 导出校准信息：百分比位置 + 横屏游戏分辨率下的实际像素坐标 */
    private fun exportCalib() {
        // 光遇是横屏游戏：导出像素按横屏语义（x=长边，y=短边）
        val w = Screen.gameWidth
        val h = Screen.gameHeight
        fun px(x: Float, y: Float) = "${(x / 100 * w).toInt()},${(y / 100 * h).toInt()}"

        val sb = StringBuilder()
        sb.append("【光遇AI助手·手动校准信息导出】\n")
        sb.append("屏幕分辨率：").append(w).append(" × ").append(h).append(" 像素\n")
        sb.append("（坐标 = 屏幕百分比位置，以及换算成该分辨率下的像素坐标）\n\n")

        sb.append("① 聊天气泡：").append(pct(Config.calibBubbleX, Config.calibBubbleY))
        if (Config.calibBubbleX > 0) sb.append(" → 像素(").append(px(Config.calibBubbleX, Config.calibBubbleY)).append(")")
        sb.append("\n")
        sb.append("② 聊天输入框：").append(pct(Config.calibInputX, Config.calibInputY))
        if (Config.calibInputX > 0) sb.append(" → 像素(").append(px(Config.calibInputX, Config.calibInputY)).append(")")
        sb.append("\n")
        sb.append("③ 发送/回车键：").append(pct(Config.calibSendX, Config.calibSendY))
        if (Config.calibSendX > 0) sb.append(" → 像素(").append(px(Config.calibSendX, Config.calibSendY)).append(")")
        sb.append("\n")
        sb.append("④ 退出聊天框：").append(pct(Config.calibExitX, Config.calibExitY))
        if (Config.calibExitX > 0) sb.append(" → 像素(").append(px(Config.calibExitX, Config.calibExitY)).append(")")
        sb.append("\n")
        sb.append("⑤ 方向键：中心").append(pct(Config.calibMoveCx, Config.calibMoveCy))
        if (Config.calibMoveL > 0) {
            sb.append(" → 像素(").append(px(Config.calibMoveCx, Config.calibMoveCy)).append(")")
            sb.append(" 区域 L").append(Config.calibMoveL).append("%~R").append(Config.calibMoveR)
                .append("% T").append(Config.calibMoveT).append("%~B").append(Config.calibMoveB).append("%")
        }
        sb.append("\n")
        sb.append("⑥ 视角滑动：范围 L").append(Config.calibSwipeL).append("%~R").append(Config.calibSwipeR)
            .append("% T").append(Config.calibSwipeT).append("%~B").append(Config.calibSwipeB).append("%")
        if (Config.calibSwipeL > 0) {
            sb.append(" → 像素(L").append((Config.calibSwipeL / 100 * w).toInt()).append(",T")
                .append((Config.calibSwipeT / 100 * h).toInt()).append(" ~ R")
                .append((Config.calibSwipeR / 100 * w).toInt()).append(",B")
                .append((Config.calibSwipeB / 100 * h).toInt()).append(")")
        }
        sb.append("\n")
        sb.append("\n【可恢复数据】（复制整段，设置里点「导入」即可恢复）\n")
        sb.append("JSON:{")
        sb.append("\"bubble\":[").append(Config.calibBubbleX).append(",").append(Config.calibBubbleY).append("],")
        sb.append("\"input\":[").append(Config.calibInputX).append(",").append(Config.calibInputY).append("],")
        sb.append("\"send\":[").append(Config.calibSendX).append(",").append(Config.calibSendY).append("],")
        sb.append("\"exit\":[").append(Config.calibExitX).append(",").append(Config.calibExitY).append("],")
        sb.append("\"move\":[").append(Config.calibMoveCx).append(",").append(Config.calibMoveCy).append("],")
        sb.append("\"swipe\":[").append(Config.calibSwipeL).append(",").append(Config.calibSwipeT)
            .append(",").append(Config.calibSwipeR).append(",").append(Config.calibSwipeB).append("]}")
        val text = sb.toString()

        // 写入剪贴板
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("校准导出", text))

        // 保存到 App 外部目录
        try {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "skyai_export")
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "校准信息_${System.currentTimeMillis()}.txt")
            FileOutputStream(f).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            Logx.ok("校准导出已保存：${f.absolutePath}")
            // 分享
            try {
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, text)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, "分享校准信息"))
            } catch (_: Exception) {}
        } catch (e: Exception) {
            Logx.err("校准导出失败：${e.message}")
        }
        toast("校准信息已复制到剪贴板")
        Logx.i(text)
    }

    private fun pct(x: Float, y: Float) = if (x <= 0) "未校准" else "(${x}%, ${y}%)"
}
