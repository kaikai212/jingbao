package com.skyai.assistant

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.skyai.assistant.acc.SkyAccessibilityService
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen

/**
 * 分界面① 权限设置：三项权限逐项引导，每项有说明与醒目按钮。
 */
class PermissionsActivity : AppCompatActivity() {

    private lateinit var tvAcc: TextView
    private lateinit var tvOverlay: TextView
    private lateinit var tvCap: TextView
    private lateinit var tvProgress: TextView

    /** 录屏授权回调 */
    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                CaptureService.start(this, result.resultCode, result.data!!)
                Logx.ok("录屏授权成功，采集服务启动中")
                tvCap.postDelayed({ refresh() }, 800)
            } else {
                Logx.err("用户取消了录屏授权")
                toast("已取消授权")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        Screen.refresh(this)
        setContentView(R.layout.activity_permissions)
        tvAcc = findViewById(R.id.tvAccState)
        tvOverlay = findViewById(R.id.tvOverlayState)
        tvCap = findViewById(R.id.tvCapState)
        tvProgress = findViewById(R.id.tvPermProgress)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<Button>(R.id.btnAcc).setOnClickListener {
            toast("请在列表中找到「鲸宝」并开启")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }

        findViewById<Button>(R.id.btnCap).setOnClickListener {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }

        refresh()
    }

    private fun refresh() {
        val accOn = SkyAccessibilityService.isRunning || SkyAccessibilityService.isEnabledInSettings(this)
        tvAcc.text = if (accOn) "已开启 ✓" else "未开启"
        tvAcc.setTextColor(ContextCompat.getColor(this, if (accOn) R.color.ok else R.color.bad))

        val ov = Settings.canDrawOverlays(this)
        tvOverlay.text = if (ov) "已授予 ✓" else "未授予"
        tvOverlay.setTextColor(ContextCompat.getColor(this, if (ov) R.color.ok else R.color.bad))

        // 画面采集三态：采集中 / 已授权过但会话未运行 / 未授权
        // 修复：授权过（captureGrantedOnce）就不再显示"未授权"，避免"明明好了还显示未授权"
        val capActive = CaptureService.isReady
        val capGranted = capActive || Config.captureGrantedOnce
        when {
            capActive -> {
                tvCap.text = "已就绪 ✓"
                tvCap.setTextColor(ContextCompat.getColor(this, R.color.ok))
            }
            capGranted -> {
                tvCap.text = "已授权 · 待连接"
                tvCap.setTextColor(ContextCompat.getColor(this, R.color.warn))
            }
            else -> {
                tvCap.text = "未授权"
                tvCap.setTextColor(ContextCompat.getColor(this, R.color.bad))
            }
        }

        val done = listOf(accOn, ov, capGranted).count { it }
        tvProgress.text = if (done == 3)
            "✅ 三项权限全部就绪，可以启动引擎了！"
        else "进度：$done/3 已开启（${if (done == 0) "从第 1 项开始" else "继续完成剩余项"}）"
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // 录屏会话终止检测
        if (!CaptureService.isReady && Config.captureGrantedOnce) {
            toast("录屏会话已停止，请重新点「授权画面采集」（勿划掉采集通知）")
            Logx.err("检测到录屏会话不在运行（此前授权过），请重新授权录屏")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
