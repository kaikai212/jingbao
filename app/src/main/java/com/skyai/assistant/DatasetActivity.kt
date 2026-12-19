package com.skyai.assistant

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 截图采集页：手机只负责自动/手动截图，不做标注。
 * 标注与识别测试统一在电脑端（新版工程 pc/ 目录）完成。
 */
class DatasetActivity : AppCompatActivity() {

    private var currentBitmap: Bitmap? = null
    private var autoCapture = false

    private lateinit var ivFrame: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var tvCount: TextView
    private lateinit var tvPath: TextView
    private lateinit var btnAuto: Button

    private val handler = Handler(Looper.getMainLooper())
    private var previewLooping = false
    private val previewRunnable = object : Runnable {
        override fun run() {
            if (!previewLooping) return
            refreshPreview()
            handler.postDelayed(this, 800)
        }
    }

    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!autoCapture) return
            captureRaw()
            handler.postDelayed(this, 4000)
        }
    }

    private fun datasetDir(): File {
        val base = getExternalFilesDir(null) ?: filesDir
        return File(base, "dataset")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        setContentView(R.layout.activity_dataset)

        ivFrame = findViewById(R.id.ivFrame)
        tvStatus = findViewById(R.id.tvFrameStatus)
        tvCount = findViewById(R.id.tvCount)
        tvPath = findViewById(R.id.tvSavePath)
        btnAuto = findViewById(R.id.btnAuto)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnGrab).setOnClickListener { grabFrame() }
        findViewById<Button>(R.id.btnPerm).setOnClickListener {
            startActivity(Intent(this, PermissionsActivity::class.java))
        }
        findViewById<Button>(R.id.btnExport).setOnClickListener { exportZip() }
        btnAuto.setOnClickListener {
            autoCapture = !autoCapture
            btnAuto.text = if (autoCapture) "自动采集：开" else "自动采集：关"
            if (autoCapture) {
                toast("自动采集已开：每 4 秒存一帧原始截图")
                handler.post(autoRunnable)
            } else {
                handler.removeCallbacks(autoRunnable)
            }
        }

        refreshCount()
        tvPath.text = "保存路径：${datasetDir().absolutePath}"
    }

    override fun onResume() {
        super.onResume()
        previewLooping = true
        handler.post(previewRunnable)
    }

    override fun onPause() {
        super.onPause()
        previewLooping = false
        handler.removeCallbacks(previewRunnable)
        handler.removeCallbacks(autoRunnable)
    }

    private fun refreshPreview() {
        val bmp = CaptureService.instance?.grab() ?: run {
            tvStatus.text = "未采集：录屏未就绪 → 点「去授权录屏」，并在权限页授权画面采集"
            return
        }
        val old = currentBitmap
        currentBitmap = bmp
        ivFrame.setImageBitmap(bmp)
        tvStatus.text = "已连接录屏 ${bmp.width}×${bmp.height} · 手动采集或开自动采集"
        old?.recycle()
    }

    private fun grabFrame() {
        val bmp = CaptureService.instance?.grab()
        if (bmp == null) {
            toast("取帧失败：请先授权录屏并回到游戏画面")
            return
        }
        val old = currentBitmap
        currentBitmap = bmp
        ivFrame.setImageBitmap(bmp)
        old?.recycle()
        captureRaw()
    }

    private fun captureRaw() {
        val bmp = CaptureService.instance?.grab() ?: return
        try {
            val ts = stamp()
            val imgDir = File(datasetDir(), "images").apply { mkdirs() }
            File(imgDir, "${ts}.jpg").outputStream().use {
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, it)
            }
            refreshCount()
        } catch (e: Exception) {
            Logx.err("截图保存失败：${e.message}")
        } finally {
            if (bmp !== currentBitmap) bmp.recycle()
        }
    }

    /** 打包 dataset/images 为 ZIP 并调起分享（QQ/微信/网盘 → 电脑） */
    private fun exportZip() {
        val images = File(datasetDir(), "images")
        if (!images.exists() || (images.listFiles()?.size ?: 0) == 0) {
            toast("还没有截图：先采集几帧或开「自动采集」")
            return
        }
        try {
            val outDir = File(getExternalFilesDir("Documents"), "skyai_export").apply { mkdirs() }
            val zip = File(outDir, "skyai_frames_${stamp()}.zip")
            ZipOutputStream(FileOutputStream(zip)).use { zos ->
                images.listFiles()?.sortedBy { it.name }?.forEach { img ->
                    zos.putNextEntry(ZipEntry("images/${img.name}"))
                    FileInputStream(img).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", zip)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "导出截图包"))
            toast("已生成 ${zip.length() / 1024} KB 截图包")
        } catch (e: Exception) {
            toast("导出失败：${e.message}")
            Logx.err("截图导出失败：${e.message}")
        }
    }

    private fun refreshCount() {
        val n = File(datasetDir(), "images").listFiles()?.size ?: 0
        tvCount.text = "已截图 $n 张"
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
