package com.skyai.assistant

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.skyai.assistant.brain.AgentLoop
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx

/**
 * 「我的技能」页（2026-12-19 美化重做，给用户看）：
 *   · 顶部：返回 + 标题
 *   · 行为开关卡（3 个）：思考操控 / 让模型思考 / 自由探索（开启前确认）
 *   · 已学会的本事卡：分组（走路·认路 / 相遇·互动 / 点亮·收集）+ 小图标 + 一句话人话说明
 *     —— 不再摆 walk/tap/YOLO/gate_* 这种技术词
 */
class SkillActivity : AppCompatActivity() {

    private data class Skill(val title: String, val desc: String, val bgRes: Int, val iconRes: Int)

    private val skillGroups: List<Pair<String, List<Skill>>> = listOf(
        "走路 · 认路" to listOf(
            Skill("走路", "看准方向，一小步一小步朝目标走，不撞墙不踩空", R.drawable.bg_icon_blue, R.drawable.ic_v819_flight),
            Skill("点击", "按钮、图标、人影，看见就能点一下", R.drawable.bg_icon_orange, R.drawable.ic_v819_play),
            Skill("交互手键", "画面冒出「手」时，会开门、牵人、坐下或点亮", R.drawable.bg_icon_green, R.drawable.ic_v819_hand),
            Skill("认门 · 进门", "认得出遇境的八扇石门，看清门牌再进门", R.drawable.bg_icon_purple, R.drawable.ic_v819_meeting_room),
            Skill("回遇境", "一键回到遇境；已经在的话会告诉你不用回", R.drawable.bg_icon_blue, R.drawable.ic_v819_restart)
        ),
        "相遇 · 互动" to listOf(
            Skill("牵手", "找到叫你的人，点开好友树把手牵上", R.drawable.bg_icon_red, R.drawable.ic_v819_hug),
            Skill("点人 · 好友树", "点一下身边的玩家，再挑想做的动作", R.drawable.bg_icon_blue, R.drawable.ic_v819_people),
            Skill("确认框", "弹出「要离开家园吗」时，会稳稳点取消", R.drawable.bg_icon_orange, R.drawable.ic_v819_edit_note)
        ),
        "点亮 · 收集" to listOf(
            Skill("点亮蜡烛", "走近没点亮的蜡烛，等「手」出现再点火", R.drawable.bg_icon_orange, R.drawable.ic_v819_fire),
            Skill("收蜡烛", "只点左上角蜡烛：黄=季蜡，白=白蜡，红=红蜡", R.drawable.bg_icon_green, R.drawable.ic_v819_story),
            Skill("收爱心", "点左上角的爱心图标，把心意收好", R.drawable.bg_icon_red, R.drawable.ic_v819_heart)
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        setContentView(R.layout.activity_skill)

        val master = Config.smartControlEnabled
        findViewById<TextView>(R.id.tvSkillMasterHint)?.let { tv ->
            tv.visibility = if (master) View.GONE else View.VISIBLE
        }

        // 功能开关 1：思考操控
        val swAgent = findViewById<SwitchCompat>(R.id.swSkillAgent)
        swAgent.isChecked = Config.agentLoopEnabled
        swAgent.isEnabled = master
        swAgent.setOnCheckedChangeListener { _, on ->
            Config.agentLoopEnabled = on
            if (on) AgentLoop.reset()
            Logx.i(if (on) "「思考操控」已开启（模型看屏→想→做→看效果）" else "「思考操控」已关闭（回到旧选择题）")
        }

        // 功能开关 2：让模型思考
        val swThink = findViewById<SwitchCompat>(R.id.swSkillAgentThink)
        swThink.isChecked = Config.agentThinkEnabled
        swThink.isEnabled = master
        swThink.setOnCheckedChangeListener { _, on ->
            Config.agentThinkEnabled = on
            Logx.i(if (on) "「让模型思考」已开启（决策带思考链）" else "「让模型思考」已关闭（快答）")
        }

        // 功能开关 3：自由探索（默认关；开=计划完成后不停；开启前弹鲸宝白卡确认框）
        val swFree = findViewById<SwitchCompat>(R.id.swSkillFreeExplore)
        swFree.isChecked = Config.agentFreeExplore
        swFree.isEnabled = master
        var reverting = false
        val freeListener = android.widget.CompoundButton.OnCheckedChangeListener { sw, on ->
            if (reverting) return@OnCheckedChangeListener
            if (!on) {
                Config.agentFreeExplore = false
                Logx.i("「自由探索」已关闭（任务完成即停，等新对话）")
            } else {
                val dv = layoutInflater.inflate(R.layout.dialog_skill_free_explore, null)
                val dlg = androidx.appcompat.app.AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
                    .setView(dv)
                    .setCancelable(true)
                    .create()
                dlg.window?.let { w ->
                    w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                    w.decorView.setBackgroundColor(Color.TRANSPARENT)
                    (dv.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
                    w.setDimAmount(0.45f)
                    w.setGravity(Gravity.CENTER)
                    val lp = w.attributes
                    if (lp != null) {
                        lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        w.attributes = lp
                    }
                }
                dlg.setOnCancelListener { reverting = true; sw.isChecked = false; reverting = false }
                dv.findViewById<View>(R.id.btnSkillFreeCancel).setOnClickListener {
                    reverting = true; sw.isChecked = false; reverting = false
                    dlg.dismiss()
                }
                dv.findViewById<View>(R.id.btnSkillFreeOk).setOnClickListener {
                    Config.agentFreeExplore = true
                    Logx.i("「自由探索」已开启（任务完成后不停，模型自己决定下一步）")
                    dlg.dismiss()
                }
                dlg.show()
            }
        }
        swFree.setOnCheckedChangeListener(freeListener)

        findViewById<TextView>(R.id.btnSkillBack).setOnClickListener { finish() }

        // ---------------- 已学会的本事：分组 + 小图标 + 一句话说明 ----------------
        val cards = findViewById<LinearLayout>(R.id.llSkillCards)
        val den = resources.displayMetrics.density
        fun dp(v: Int) = (v * den + 0.5f).toInt()
        val cText = ContextCompat.getColor(this, R.color.text)
        val cDim = ContextCompat.getColor(this, R.color.text_dim)
        val cFaint = ContextCompat.getColor(this, R.color.text_faint)

        fun addDivider() {
            cards.addView(View(this).apply { setBackgroundColor(0xFFF0F4FB.toInt()) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    marginStart = dp(61); marginEnd = dp(14)
                })
        }

        fun addSkillRow(s: Skill) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
            }
            val icon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                setBackgroundResource(s.bgRes)
                setImageResource(s.iconRes)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            row.addView(icon)
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = s.title
                textSize = 14f
                setTextColor(cText)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            col.addView(TextView(this).apply {
                text = s.desc
                textSize = 11.5f
                setTextColor(cDim)
                setLineSpacing(dp(2).toFloat(), 1.1f)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(11) })
            cards.addView(row)
        }

        var firstGroup = true
        for ((groupName, list) in skillGroups) {
            if (!firstGroup) addDivider()
            firstGroup = false
            cards.addView(TextView(this).apply {
                text = groupName
                textSize = 11f
                setTextColor(cFaint)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                letterSpacing = 0.08f
                setPadding(dp(14), dp(12), dp(14), dp(2))
            })
            for ((i, s) in list.withIndex()) {
                if (i > 0) addDivider()
                addSkillRow(s)
            }
        }
    }
}
