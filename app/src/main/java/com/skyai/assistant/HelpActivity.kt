package com.skyai.assistant

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 鲸宝使用指南：5 步流程（按用户要求：DS key → 3 权限 → 截图校准 → 悬浮窗 → 启动游戏）
 */
class HelpActivity : AppCompatActivity() {

    data class Step(
        val num: String,                  // "①"
        val title: String,                 // 简短标题
        val desc: String,                  // 描述
        val imgRes: Int? = null,           // 配图（可空）
        val actionText: String? = null,   // 按钮文案（可空）
        val action: (() -> Unit)? = null
    )

    private val steps = listOf(
        Step(
            num = "①",
            title = "获取 DeepSeek Key（对话用）",
            desc = "DeepSeek 用来生成对话回复。注意：DeepSeek API 不是免费的，需要充值一点余额。\n1. 打开 deepseek 官网 → 登录\n2. 左侧「API keys」→「创建 API key」，复制 sk- 开头的密钥（只显示一次）\n3. 充值 1~2 元确保有余额——鲸宝消费很低，1~2 元可以用很久",
            imgRes = R.drawable.tut_deepseek_home,
            actionText = "打开 DeepSeek 官网 →",
            action = { openUrl("https://platform.deepseek.com/") }
        ),
        Step(
            num = "②",
            title = "授权 3 个权限",
            desc = "无障碍（自动操作屏幕）· 悬浮窗（显示鲸宝）· 画面采集（看游戏画面）\n全部开启才能正常使用。",
            imgRes = R.drawable.tut_permission,
            actionText = "去开启无障碍/悬浮窗 →",
            action = {
                try {
                    startActivity(Intent("android.settings.ACCESSIBILITY_SETTINGS"))
                } catch (_: Exception) { toast("无法打开，请手动到系统设置→无障碍") }
            }
        ),
        Step(
            num = "③",
            title = "截图校准（让鲸宝认识游戏）",
            desc = "在鲸宝「我的→截图校准」里上传 2 张截图并标点：\n• 第 1 张：游戏里「唤出聊天按钮」的画面，标左下角聊天按钮\n• 第 2 张：键盘弹出后的画面，标中/英右下角「发送」键\n保存后到悬浮窗点「启用截图校准方案」即可。",
            imgRes = R.drawable.tut_calib,
            actionText = "去截图校准 →",
            action = { startActivity(Intent(this, ScreenshotCalibActivity::class.java)) }
        ),
        Step(
            num = "④",
            title = "开启悬浮窗",
            desc = "回鲸宝主界面，看到「全部就绪 · 可以显示悬浮窗了」后，点底部大按钮「▶ 显示悬浮窗」。\n屏幕上会出现鲸宝悬浮球，点小球可展开/收起控制面板。",
            imgRes = R.drawable.tut_float,
            actionText = "回鲸宝主界面 →",
            action = {
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        ),
        Step(
            num = "⑤",
            title = "启动光遇，开玩！",
            desc = "打开光遇进入游戏，鲸宝会：\n• 自动识别地图（暮土大厅/遇境/雨林…）\n• 听到别人说话自动回复（点聊天按钮→粘贴→发送）\n• 检测到点火/坐下/牵手键主动点\n• 听到「过来/跟我来」走过去；已点火朋友走远会靠近\n\n所有功能都可以在「我的→技能」里逐项开关。",
            imgRes = null,
            actionText = "去「技能」页配置 →",
            action = { startActivity(Intent(this, SkillActivity::class.java)) }
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        render()
    }

    private fun render() {
        val container = findViewById<LinearLayout>(R.id.container)
        val inflater = LayoutInflater.from(this)
        steps.forEach { s ->
            val card = inflater.inflate(R.layout.item_help_provider, container, false)
            card.findViewById<TextView>(R.id.tvStep).text = "第 ${s.num.replace("①","1").replace("②","2").replace("③","3").replace("④","4").replace("⑤","5")} 步"
            card.findViewById<TextView>(R.id.tvTitle).text = s.title
            card.findViewById<TextView>(R.id.tvDesc).text = s.desc
            val img = card.findViewById<ImageView>(R.id.imgTut)
            if (s.imgRes != null) {
                img.setImageResource(s.imgRes)
                img.visibility = View.VISIBLE
            } else {
                img.visibility = View.GONE
            }
            val btn = card.findViewById<Button>(R.id.btnAction)
            if (s.actionText != null && s.action != null) {
                btn.text = s.actionText
                btn.setOnClickListener { s.action.invoke() }
                btn.visibility = View.VISIBLE
            } else {
                btn.visibility = View.GONE
            }
            container.addView(card)
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("无法打开：${e.message}")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
