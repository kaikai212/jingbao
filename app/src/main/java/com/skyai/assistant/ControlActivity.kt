package com.skyai.assistant

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.skyai.assistant.core.Config
import com.skyai.assistant.overlay.OverlayService

/**
 * 分界面② 运行控制：启动/隐藏悬浮窗（引擎在悬浮窗中启动）、人像记忆、删除校准。
 */
class ControlActivity : AppCompatActivity() {

    private lateinit var btnEngine: Button
    private lateinit var btnBall: Button
    private lateinit var tvState: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        setContentView(R.layout.activity_control)
        btnEngine = findViewById(R.id.btnEngine)
        btnBall = findViewById(R.id.btnBall)
        tvState = findViewById(R.id.tvEngineState)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        // 「启动悬浮窗」：只显示悬浮球，引擎在悬浮窗里启动
        btnEngine.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast("请先到「① 权限设置」授予悬浮窗权限")
                return@setOnClickListener
            }
            if (OverlayService.isShowing) {
                toast("悬浮窗已显示，切到游戏点悬浮球 →「启动引擎」")
            } else {
                OverlayService.start(this)
                toast("悬浮窗已启动，切到游戏点悬浮球 →「启动引擎」")
            }
            refresh()
        }

        // 「隐藏悬浮窗」
        btnBall.setOnClickListener {
            if (OverlayService.isShowing) {
                OverlayService.stop(this)
                toast("已隐藏悬浮窗")
            } else {
                toast("悬浮窗当前未显示")
            }
            refresh()
        }

        findViewById<Button>(R.id.btnPersona).setOnClickListener {
            startActivity(Intent(this, PersonaActivity::class.java))
        }

        findViewById<Button>(R.id.btnOnce).setOnClickListener {
            // 「删除」：清空全部手动校准点（气泡/输入/发送/退出/方向/滑动）
            Config.calibBubbleX = 0f; Config.calibBubbleY = 0f
            Config.calibInputX = 0f; Config.calibInputY = 0f
            Config.calibSendX = 0f; Config.calibSendY = 0f
            Config.calibExitX = 0f; Config.calibExitY = 0f
            Config.calibMoveCx = 0f; Config.calibMoveCy = 0f
            Config.calibMoveL = 0f; Config.calibMoveT = 0f
            Config.calibMoveR = 0f; Config.calibMoveB = 0f
            Config.calibSwipeL = 0f; Config.calibSwipeT = 0f
            Config.calibSwipeR = 0f; Config.calibSwipeB = 0f
            com.skyai.assistant.core.Logx.ok("已删除全部手动校准点，请重新校准")
            toast("已删除全部手动校准点")
        }

        refresh()
    }

    private fun refresh() {
        val showing = OverlayService.isShowing
        tvState.text = if (showing) "悬浮窗：已显示 ✓" else "悬浮窗：未显示"
        tvState.setTextColor(
            ContextCompat.getColor(this, if (showing) R.color.ok else R.color.text_dim)
        )
        btnEngine.text = if (showing) "悬浮窗已显示" else "启动悬浮窗"
        btnBall.text = if (showing) "隐藏悬浮窗" else "悬浮窗未显示"
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
