package com.skyai.assistant

import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.skyai.assistant.brain.AutoEngine
import com.skyai.assistant.capture.CaptureService
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen

/**
 * 无界面录屏授权 Activity：一打开就弹出系统"屏幕录制"授权弹窗，允许后启动 CaptureService 并自动关闭。
 * 用于悬浮窗「启动引擎」时发现录屏会话未运行 → 自动拉起授权，避免用户还要回主界面找"授权录屏"按钮。
 */
class CaptureAuthActivity : AppCompatActivity() {

    private val launcher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                CaptureService.start(this, result.resultCode, result.data!!)
                Logx.ok("录屏授权成功，采集服务启动中")
                // 傻瓜式：授权完成后等采集服务起来，自动启动引擎（无需再点一次「启动引擎」）
                Thread {
                    try { Thread.sleep(1600) } catch (_: InterruptedException) {}
                    if (AutoEngine.start(this)) {
                        Logx.ok("录屏已就绪，引擎已自动启动（切回游戏即可）")
                    } else {
                        Logx.err("引擎未能自动启动：请切回游戏点悬浮球「启动引擎」")
                    }
                }.start()
            } else {
                Logx.err("用户取消了录屏授权，引擎仍无法启动（可再点一次启动引擎）")
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        Screen.refresh(this)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            launcher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            Logx.err("发起录屏授权失败：${e.message}")
            finish()
        }
    }
}
