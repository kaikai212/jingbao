package com.skyai.assistant

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.StylePack

/**
 * v8.19g296cg9：**个性聊天**（二级页面）
 *  · 分人识别开关
 *  · 语气风格：开关 + 9 套风格（**横向标签条**，不用 Spinner —— 系统下拉在深色主题下黑底黑字看不清）
 *    + 浓度（权重） + 自动轮换 + 自定义补充例句
 *  · v8.19g296cg77：界面上的「耗时检测」卡片已删除（用户 11-21 13:46 要求）
 */
class PersonaChatActivity : AppCompatActivity() {

    private val chipViews = HashMap<String, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_persona_chat)

        findViewById<ImageButton>(R.id.btnPersonaBack)?.setOnClickListener { finish() }

        // ① 分人识别（v8.19g296cg97：用户 11-28「默认关闭」——
        //   卡片从 personaChatEnabled（判定层总闸）解耦，专管说话人识别；
        //   判定层总闸已改默认常开，避免用户误关导致"每句都回"）
        // v8.19g296cg98（用户 11-29）：**打开时弹白卡说明**——多人聊天才建议开，
        //   一对一可能被误判成"不该插话"导致该回不回。
        findViewById<SwitchCompat>(R.id.swPersonaChat)?.let { sw ->
            sw.isChecked = Config.speakerDetectEnabled
            sw.setOnCheckedChangeListener { _, v ->
                Config.speakerDetectEnabled = v
                if (v) showSpeakerHint()
            }
        }

        // ①½ v8.19g296cg144（用户 11-30）：**记忆读取**——对方说话时判断要不要查TA的档案，
        //   只把相关的那几条塞进回复提示词（不再每次全塞）。依赖分人识别（认不出人就没有档案可查）。
        findViewById<SwitchCompat>(R.id.swMemoryRecall)?.let { sw ->
            sw.isChecked = Config.memoryRecall
            sw.setOnCheckedChangeListener { _, v -> Config.memoryRecall = v }
        }

        // ② 语气风格总开关
        findViewById<SwitchCompat>(R.id.swStyle)?.let { sw ->
            sw.isChecked = Config.styleEnabled
            sw.setOnCheckedChangeListener { _, v -> Config.styleEnabled = v }
        }

        // ③ 风格标签条
        val tvDesc = findViewById<TextView>(R.id.tvStyleDesc)
        val llChips = findViewById<LinearLayout>(R.id.llStyleChips)
        tvDesc?.text = styleSampleText(StylePack.byId(Config.styleId))
        buildChips(llChips, tvDesc)

        // ④ v8.19g296cg83（用户 11-21 20:20「风格浓度那个条完全不需要！定死在100%」）：
        //  浓度滑条已删，Config.styleIntensity 定死 100，界面不再出现。

        // ⑤ 自动换风格
        findViewById<SwitchCompat>(R.id.swStyleRotate)?.let { sw ->
            sw.isChecked = Config.styleRotate
            sw.setOnCheckedChangeListener { _, v -> Config.styleRotate = v }
        }

        // ⑥ 自定义补充例句
        val etCustom = findViewById<EditText>(R.id.etStyleCustom)
        if (etCustom != null) {
            etCustom.setText(Config.styleCustom)
            etCustom.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    Config.styleCustom = e?.toString().orEmpty()
                }
            })
        }

        // ⑦ v8.19g296cg77（用户 11-21 13:46「个性聊天界面里有个耗时检查删了」）：
        //  「耗时检测」卡片 + 分人层耗时刷新已删除。分人耗时仍在后台记（LayerStats.record），
        //  需要排查时看日志，不再占界面一块。
    }

    /**
     * v8.19g296cg98（用户 11-29）：「分人识别」**打开时**弹鲸宝白卡说明——
     * 多人聊天才建议开启；一对一聊天可能被误判成「不该插话」导致该回不回。
     * 单个「确定」按钮，视觉复用 v819_dialog_bg + 主色按钮（与鲸宝确认框体系一致）。
     */
    private fun showSpeakerHint() {
        val dv = layoutInflater.inflate(R.layout.dialog_v819_speaker_hint, null)
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
            .setView(dv)
            .setCancelable(true)
            .create()
        // 三重透明（同 PersonaActivity.styleV819Dialog，防部分 ROM 白卡周围露暗底）
        val w = dlg.window
        if (w != null) {
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            w.decorView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            (dv.parent as? View)?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            w.setDimAmount(0.45f)
            w.setGravity(Gravity.CENTER)
            // 宽度必须在 show() 之前设，否则 window 已定型不重算
            val lp = w.attributes
            if (lp != null) {
                lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                w.attributes = lp
            }
        }
        dv.findViewById<View>(R.id.btnV819SpeakerOk)?.setOnClickListener { dlg.dismiss() }
        dlg.show()
    }

    /**
     * v8.19g296cg147/148（用户 22:26「选风格展示几个例句就行了，还有 * 号」+ 22:31「孙吧例句对不上」）：
     * 界面上显示**代表例句**（每套单独挑的最招牌的几条，见 [StylePack.showcase]），
     * 不显示 desc（那是写给模型的指令，带 `**` 强调，摆到界面上就是一串星号）。
     */
    private fun styleSampleText(st: StylePack.Style): String =
        StylePack.showcase(st.id).joinToString(" · ")

    /**
     * v8.19g296cg10：**3 行 × 3 列网格**（用户 23:51：不要滑动，一屏显示完）
     * 每行 3 个，各占 1/3 宽；选中=主色蓝白字，未选中=浅底深字。
     */
    private fun buildChips(container: LinearLayout?, tvDesc: TextView?) {
        if (container == null) return
        container.removeAllViews()
        chipViews.clear()
        val dp = resources.displayMetrics.density
        val cols = 3
        var row: LinearLayout? = null
        StylePack.ALL.forEachIndexed { idx, st ->
            if (idx % cols == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = if (idx == 0) 0 else (8 * dp).toInt()
                    }
                }
                container.addView(row)
            }
            val tv = TextView(this).apply {
                text = st.name
                textSize = 12.5f
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding((2 * dp).toInt(), (9 * dp).toInt(), (2 * dp).toInt(), (9 * dp).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = if (idx % cols == cols - 1) 0 else (8 * dp).toInt()
                }
                setOnClickListener {
                    Config.styleId = st.id
                    Config.styleTurn = 0
                    tvDesc?.text = styleSampleText(st)
                    paintChips()
                }
            }
            chipViews[st.id] = tv
            row?.addView(tv)
        }
        paintChips()
    }

    private fun paintChips() {
        val dp = resources.displayMetrics.density
        for ((id, tv) in chipViews) {
            val on = id == Config.styleId
            tv.setTextColor(if (on) Color.WHITE else Color.parseColor("#1A2540"))
            tv.background = if (on) {
                GradientDrawable().apply {
                    cornerRadius = 18 * dp
                    setColor(Color.parseColor("#4D8BFF"))
                }
            } else {
                GradientDrawable().apply {
                    cornerRadius = 18 * dp
                    setColor(Color.parseColor("#F0F6FF"))
                    setStroke((1 * dp).toInt(), Color.parseColor("#E2ECFB"))
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
