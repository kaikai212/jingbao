package com.skyai.assistant

import android.os.Bundle
import android.graphics.BitmapFactory
import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import androidx.core.content.FileProvider
import java.io.File

/**
 * 分界面⑤ 运行日志：回复日志 + 思考日志两个独立区域，均可复制。
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var tvLog: TextView
    private lateinit var scLog: ScrollView
    private lateinit var tvLogAI: TextView
    private lateinit var scLogAI: ScrollView
    private lateinit var shotGallery: LinearLayout

    private val logListener: (String) -> Unit = { line ->
        if (line.contains("识别效果图")) loadShots()
        when {
            line.isEmpty() -> {
                tvLog.text = ""
                tvLogAI.text = ""
            }
            Logx.isAI(line) -> {
                tvLogAI.append(if (tvLogAI.text.isEmpty()) line else "\n$line")
                scLogAI.post { scLogAI.fullScroll(View.FOCUS_DOWN) }
            }
            else -> {
                tvLog.append(if (tvLog.text.isEmpty()) line else "\n$line")
                scLog.post { scLog.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        setContentView(R.layout.activity_logs)
        tvLog = findViewById(R.id.tvLog)
        scLog = findViewById(R.id.scLog)
        tvLogAI = findViewById(R.id.tvLogAI)
        scLogAI = findViewById(R.id.scLogAI)
        shotGallery = findViewById(R.id.shotGallery)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<Button>(R.id.btnClearLog).setOnClickListener { Logx.clear() }

        findViewById<Button>(R.id.btnCopyLog).setOnClickListener {
            val dump = Logx.dump()
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("skyai_log", dump))
            toast("已复制日志（${dump.length} 字符）")
        }

        findViewById<Button>(R.id.btnCopyLogAI).setOnClickListener {
            val dump = Logx.dump()
            val ai = dump.split("\n").filter { Logx.isAI(it) }.joinToString("\n")
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("skyai_ai_log", ai))
            toast("已复制思考日志（${ai.length} 字符）")
        }

        // v8.19：手动清理语义效果图（照顾老版本用户——升级前的旧版无自动清理，
        // semantic_*.jpg 会无限堆积吃空间，0912 实测 11 天 1304 张 ≈ 580MB）。
        // 这些是带检测框的调试图，删除不影响任何功能与训练数据。
        findViewById<Button>(R.id.btnClearShots).setOnClickListener {
            val dir = File(filesDir, "logs")
            val shots = dir.listFiles { _, n -> n.startsWith("semantic_") && n.endsWith(".jpg") }
            if (shots.isNullOrEmpty()) {
                toast("没有可清理的效果图")
                return@setOnClickListener
            }
            val sizeMB = shots.sumOf { it.length() } / (1024.0 * 1024.0)
            androidx.appcompat.app.AlertDialog.Builder(this, R.style.Theme_SkyAI_Dialog)
                .setTitle("清理语义效果图")
                .setMessage(
                    "共 ${shots.size} 张，约 ${String.format("%.1f", sizeMB)}MB。\n" +
                        "这些是带检测框的调试图，删除不影响任何功能与训练数据。\n确定全部清理？"
                )
                .setPositiveButton("全部清理") { _, _ ->
                    var n = 0
                    for (f in shots) if (f.delete()) n++
                    loadShots()
                    Logx.i("手动清理语义效果图：删除 $n 张，释放约 ${String.format("%.1f", sizeMB)}MB")
                    toast("已清理 $n 张，释放约 ${String.format("%.1f", sizeMB)}MB")
                }
                .setNegativeButton("取消", null)
                .show()
        }

        Logx.addListener(logListener)
        val dump = Logx.dump()
        tvLog.text = dump.split("\n").filterNot { Logx.isAI(it) }.joinToString("\n")
        tvLogAI.text = dump.split("\n").filter { Logx.isAI(it) }.joinToString("\n")
        loadShots()
    }

    /** 展示最新一张语义识别效果图（点击可查看原图）。 */
    private fun loadShots() {
        shotGallery.removeAllViews()
        val dir = File(filesDir, "logs")
        if (!dir.exists()) return
        val files = dir.listFiles { _, n -> n.startsWith("semantic_") && n.endsWith(".jpg") }
            ?.sortedByDescending { it.lastModified() }
            ?.take(1)
            ?: return
        val density = resources.displayMetrics.density
        val w = (150 * density).toInt()
        val h = (200 * density).toInt()
        for (f in files) {
            val opts = BitmapFactory.Options().apply { inSampleSize = 3 }
            val bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: continue
            val iv = ImageView(this)
            iv.setImageBitmap(bmp)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.layoutParams = LinearLayout.LayoutParams(w, h)
            iv.setOnClickListener {
                try {
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
                    startActivity(
                        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    )
                } catch (e: Exception) {
                    Toast.makeText(this, "无法打开图片：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            shotGallery.addView(iv)
        }
    }

    override fun onDestroy() {
        Logx.removeListener(logListener)
        super.onDestroy()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
