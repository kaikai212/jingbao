package com.skyai.assistant

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.skyai.assistant.brain.NameLearner
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.PersonaMemory

/**
 * 人像记忆界面（v8.17i 重做）：
 *  - 深色文字（修复原版白字看不见）
 *  - 圆形头像 + 卡片化
 *  - 点名字 = 手动改名
 *  - 「合并」模式：选两个人合并成一个人（聊天合并、好感度取高，名字默认按选中顺序第一个）
 */
class PersonaActivity : AppCompatActivity() {

    private lateinit var container: LinearLayout
    private lateinit var btnMerge: Button
    private lateinit var sumBanner: View
    private lateinit var hint: TextView

    private var mergeMode = false
    private val selected = LinkedHashSet<String>()
    // 头像底色：统一走 PersonDetailActivity.avatarColorOf（两级页共用一套色板）

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PersonaMemory.init(this)
        // v8.19g197：**进页面就把已登记的名字载入**（用户反馈：重启后人像页看不到登记过的名字）。
        // 根因：`NameLearner.names` 只由 `loadPersisted()` 填充，而它此前**只在引擎启动时调用一次**
        // （AutoEngine.kt L518）。用户开机先进人像页、引擎尚未启动 ⇒ 内存集合为空 ⇒
        // 页面显示"什么都没登记"。**名字其实一直存在 Config.learnedNames（SP）里，只是没人去读。**
        // 这里补一次加载（loadPersisted 内部还会顺带用黑名单清洗存量污染）。
        NameLearner.loadPersisted()
        setContentView(R.layout.activity_persona)
        container = findViewById(R.id.personaList)
        btnMerge = findViewById(R.id.btnPersonaMerge)
        hint = findViewById(R.id.txtPersonaHint)
        sumBanner = findViewById(R.id.sumBanner)   // v8.19g296cg156：合并键左边的「总结中」胶囊

        // v8.18g154：手动登记名字 —— 登记后引擎见到这个名字一律当作人名，不再当成消息回复
        // v8.19g156：登记后直接重渲染（名字以卡片形式出现在下方列表），不再输出「已登记名字」长串
        val etAddName = findViewById<EditText>(R.id.etPersonaAddName)
        findViewById<Button>(R.id.btnPersonaAddName).setOnClickListener {
            val typed = etAddName.text.toString()
            val err = NameLearner.addManual(typed)
            if (err != null) {
                toast(err)
            } else {
                // v8.19g296cg137（用户 11-30「登记了人在星图里找不到」）：
                //  登记同时**建一个真的 人像记忆**——文案说的"人像记忆"就是这个，
                //  星图也只读 PersonaMemory，不建就永远不出现在星图里。
                com.skyai.assistant.core.PersonaMemory.addManual(typed)
                etAddName.setText("")
                toast("已登记：这个人会出现在「我的记忆」星图里")
                render()
            }
        }
        findViewById<Button>(R.id.btnPersonaClear).setOnClickListener {
            // v8.19g201：统一换成鲸宝白卡确认框（复用 dialog_v819_uncancel_name，代码里改文案）
            val dv = layoutInflater.inflate(R.layout.dialog_v819_uncancel_name, null)
            dv.findViewById<TextView>(R.id.tvV819UncancelTitle).text = "清空人像记忆"
            dv.findViewById<TextView>(R.id.tvV819UncancelSub).text = "所有玩家记录都会被移除"
            dv.findViewById<TextView>(R.id.tvV819UncancelBody).text = "聊天记录、好感度、档案都会一并清空，且不可恢复。"
            dv.findViewById<TextView>(R.id.btnV819UncancelGhost).text = "取消"
            dv.findViewById<TextView>(R.id.btnV819UncancelOk).text = "清空"
            val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
                .setView(dv).setCancelable(true).create()
            styleV819Dialog(dlg, dv)   // v8.19g204：统一外观（window/decorView/父容器三重透明）
            dlg.window?.setDimAmount(0.45f)
            dlg.window?.setGravity(android.view.Gravity.CENTER)
            val lp = dlg.window?.attributes
            if (lp != null) {
                lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                dlg.window?.attributes = lp
            }
            dv.findViewById<View>(R.id.btnV819UncancelGhost).setOnClickListener { dlg.dismiss() }
            dv.findViewById<View>(R.id.btnV819UncancelOk).setOnClickListener {
                PersonaMemory.clear()
                selected.clear()
                render()
                toast("已清空")
                dlg.dismiss()
            }
            dlg.show()
        }
        btnMerge.setOnClickListener {
            mergeMode = !mergeMode
            if (!mergeMode) selected.clear()
            render()
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        // v8.19g296cg143（用户 11-30）：**点开人像记忆就总结一次**，3 分钟冷却；
        //  没有新消息的人在这一步就被跳过，不会喂给模型。
        try { com.skyai.assistant.brain.ChatSummarizer.kick(com.skyai.assistant.brain.ChatSummarizer.OPEN_CD_MS) } catch (_: Throwable) {}
        uiHandler.removeCallbacks(uiTick)
        uiHandler.post(uiTick)
        render()
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiTick)
    }

    /** v8.19g296cg139：卡片上的「箭头 / 总结中转圈」槽位，每秒轮询时按人切换 */
    private class SumSlot(val pid: String, val arrow: View, val spin: View)

    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var sumWasAny = false
    /** v8.19g296cg156：总结胶囊最早什么时候可以隐藏——保证至少显示 1.5 秒，不会一闪就没 */
    private var sumBannerShownAt = 0L
    private val uiTick = object : Runnable {
        override fun run() {
            var any = false
            for (i in 0 until container.childCount) {
                val s = container.getChildAt(i).tag as? SumSlot ?: continue
                val on = PersonaMemory.isSummarizing(s.pid)
                if (on) any = true
                val wantSpin = if (on) View.VISIBLE else View.GONE
                if (s.spin.visibility != wantSpin) {
                    s.spin.visibility = wantSpin
                    s.arrow.visibility = if (on) View.GONE else View.VISIBLE
                }
            }
            // v8.19g296cg156：「总结中」胶囊 = 合并键左边那个，**任何一个人在被总结就显示**。
            //  上一版只有 XML、Kotlin 里从没 setVisibility → 永远看不见（用户 13:36 骂的就是这个）。
            //  最短显示 1.5 秒：总结本身只要 2~3 秒，不能让它在两次轮询之间闪没。
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (::sumBanner.isInitialized) {
                if (any) {
                    if (sumBannerShownAt == 0L) sumBannerShownAt = nowMs
                    if (sumBanner.visibility != View.VISIBLE) sumBanner.visibility = View.VISIBLE
                } else if (sumBannerShownAt != 0L && nowMs - sumBannerShownAt >= 1500L) {
                    sumBanner.visibility = View.GONE
                    sumBannerShownAt = 0L
                }
            }
            // 从「有人在总结」变成「没人总结」= 刚写回档案 → 刷新卡片的档案预览
            if (sumWasAny && !any) render()
            sumWasAny = any
            uiHandler.postDelayed(this, if (any) 400 else 1000)
        }
    }

    private fun render() {
        container.removeAllViews()
        val list = PersonaMemory.list()
        btnMerge.text = if (mergeMode) "✓ 完成" else "合并"
        btnMerge.setTextColor(if (mergeMode) 0xFF2FBF71.toInt() else 0xFF4D8BFF.toInt())
        hint.visibility = if (mergeMode) View.VISIBLE else View.GONE
        hint.text = if (mergeMode)
            "合并模式：点卡片选中（已选 ${selected.size}/2），选满 2 个自动合并，名字按选中顺序取第一个"
        else "点卡片进角色档案；点名字可改名；点「合并」把两个人合成一个"

        // v8.19g156：空状态判据要把「只登记过名字」的一起算上，否则有名字却什么都渲染不出来
        val learnedOnly = NameLearner.names.filter { n -> list.none { it.name == n } }.sorted()
        if (list.isEmpty() && learnedOnly.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "还没有识别到任何玩家。\n在游戏里和陌生人聊天后，会自动记录。"
                textSize = 14f
                setTextColor(0xFF6B7A99.toInt())
                gravity = Gravity.CENTER
                setPadding(32, 64, 32, 64)
            })
            return
        }
        // v8.19g296cg141（用户 11-30「人像记忆也可以一行 2 个左右」）：卡片两个一行
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()
        val cards = ArrayList<View>(list.size + learnedOnly.size)
        list.sortedByDescending { it.lastSeen }.forEach { cards.add(personCard(it)) }
        learnedOnly.forEach { cards.add(learnedCard(it)) }
        var ci = 0
        while (ci < cards.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            row.addView(cards[ci], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = D(5) })
            if (ci + 1 < cards.size) {
                row.addView(cards[ci + 1], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = D(5) })
            } else {
                row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f))   // 占位，保持半宽
            }
            container.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = D(10) })
            ci += 2
        }
        // 合并模式选满 2 个 → 自动弹确认合并
        if (mergeMode && selected.size == 2) {
            val ids = selected.toList()
            val keep = PersonaMemory.get(ids[0])
            val drop = PersonaMemory.get(ids[1])
            if (keep != null && drop != null) {
                val kName = keep.name
                val dName = drop.name
                // v8.19g201：统一白卡确认框（复用 dialog_v819_uncancel_name，代码里改文案）
                val dv = layoutInflater.inflate(R.layout.dialog_v819_uncancel_name, null)
                dv.findViewById<TextView>(R.id.tvV819UncancelTitle).text = "合并两个人"
                dv.findViewById<TextView>(R.id.tvV819UncancelSub).text = "「$dName」并入「$kName」"
                dv.findViewById<TextView>(R.id.tvV819UncancelBody).text = "聊天记录会合并，好感度取高的那个，「$dName」这个人会被删除。"
                dv.findViewById<TextView>(R.id.btnV819UncancelGhost).text = "取消"
                dv.findViewById<TextView>(R.id.btnV819UncancelOk).text = "合并"
                val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
                    .setView(dv).setCancelable(true).create()
                styleV819Dialog(dlg, dv)   // v8.19g204：统一外观（window/decorView/父容器三重透明）
                dlg.window?.setDimAmount(0.45f)
                dlg.window?.setGravity(android.view.Gravity.CENTER)
                val lp2 = dlg.window?.attributes
                if (lp2 != null) {
                    lp2.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                    lp2.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    dlg.window?.attributes = lp2
                }
                dv.findViewById<View>(R.id.btnV819UncancelGhost).setOnClickListener {
                    selected.clear(); render(); dlg.dismiss()
                }
                dv.findViewById<View>(R.id.btnV819UncancelOk).setOnClickListener {
                    PersonaMemory.mergePersons(ids[0], ids[1])
                    selected.clear()
                    mergeMode = false
                    render()
                    toast("已合并：$kName")
                    dlg.dismiss()
                }
                dlg.show()
            }
        }
    }

    private fun personCard(p: PersonaMemory.Person): View {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(D(11), D(11), D(11), D(11))
            // 只留"名字两行 + 好感一行 + 评级一行 + 标签一行"的高度，同行两卡整齐、又不留大片白
            minimumHeight = D(96)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (mergeMode) {
                    if (!selected.remove(p.id)) {
                        if (selected.size < 2) selected.add(p.id)
                        else { toast("最多选 2 个"); return@setOnClickListener }
                    }
                    render()
                } else {
                    // v8.19g296cg138（用户 11-30「每个角色卡都能单独点进三级界面」）：进角色档案
                    startActivity(
                        Intent(this@PersonaActivity, PersonDetailActivity::class.java)
                            .putExtra(PersonDetailActivity.EXTRA_PID, p.id)
                    )
                }
            }
        }
        // 半宽卡片：layoutParams 由外层「两列」行给（这里不设，否则会盖掉权重）

        // 合并模式：选中高亮边框
        if (mergeMode) {
            card.background = GradientDrawable().apply {
                cornerRadius = D(12).toFloat()
                setColor(Color.WHITE)
                setStroke(D(2), if (p.id in selected) 0xFF2FBF71.toInt() else 0x224D8BFF)
            }
        }

        // 顶行：头像 + 名字 + 好感度
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 圆形头像（名字首字）
        val avatar = TextView(this).apply {
            text = p.name.take(1)
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        avatar.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            // 与三级页同一套色板/hash，两级头像颜色一致
            setColor(PersonDetailActivity.avatarColorOf(p.name))
        }
        top.addView(avatar, LinearLayout.LayoutParams(D(38), D(38)))

        val nameCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(D(8), 0, 0, 0)
        }
        // 名字：点击改名（半宽卡里换行不截断太狠，最多两行）
        val nameTv = TextView(this).apply {
            text = p.name
            textSize = 14f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(0xFF1A2540.toInt())   // @color/text 深色（原版白字看不见）
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        nameTv.setOnClickListener { showRenameDialog(p) }
        nameCol.addView(nameTv)
        // v8.19g296cg142（用户 11-30「好感度和评级如友好亲切进行换行」）：拆成两行
        val affColor = if (p.affinity >= 70) 0xFF2FBF71.toInt()
                       else if (p.affinity >= 40) 0xFFFF9F43.toInt()
                       else 0xFFFF5C5C.toInt()
        nameCol.addView(TextView(this).apply {
            text = "好感 ${p.affinity}"
            textSize = 11f
            setTextColor(affColor)
            setPadding(0, D(2), 0, 0)
        })
        nameCol.addView(TextView(this).apply {
            val n = PersonaMemory.tagCount(p)
            text = PersonaMemory.affinityTone(p.affinity) + if (n > 0) " · $n 条档案" else ""
            textSize = 10.5f
            setTextColor(0xFF8B97AB.toInt())
            setPadding(0, D(1), 0, 0)
        })
        top.addView(nameCol)
        // 右侧：平时是箭头「›」；这个人正在被 AI 总结时换成小转圈
        val sumOn = PersonaMemory.isSummarizing(p.id)
        val right = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val arrow = TextView(this).apply {
            text = "›"
            textSize = 20f
            setTextColor(0xFFB4BCCB.toInt())
            setPadding(D(4), 0, 0, 0)
            visibility = if (sumOn) View.GONE else View.VISIBLE
        }
        val spin = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleSmall)
        spin.isIndeterminate = true
        // 给转圈上主色（走 Drawable.setTint；ProgressBar 的 tint setter 在本项目工具链下解析不到）
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            spin.indeterminateDrawable?.setTint(0xFF4D8BFF.toInt())
        }
        spin.visibility = if (sumOn) View.VISIBLE else View.GONE
        right.addView(arrow)
        right.addView(spin)
        top.addView(right)
        card.addView(top)
        card.tag = SumSlot(p.id, arrow, spin)      // 给每秒轮询用：切换箭头/转圈

        // 标签预览：**只占一行高度**（用户 11-30「留白那么长干嘛，留个一行放标签不就行了」），
        //  取 3 个优先爱好；半宽卡里一行放不下就裁掉（卡片高度立刻收紧）
        val preview = previewTags(p)
        if (preview.isNotEmpty()) {
            val flow = FlowLayout(this).apply {
                hGap = D(5)
                vGap = D(5)
            }
            preview.forEach { t ->
                flow.addView(TextView(this).apply {
                    text = t
                    textSize = 10.5f
                    setTextColor(0xFF3A4A66.toInt())
                    setBackgroundResource(R.drawable.bg_chip)
                    setPadding(D(7), D(4), D(7), D(4))
                    // v8.19g296cg153：单行 + 限宽，超长标签不把卡片挤变形
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = D(92)
                })
            }
            card.addView(flow, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, D(24)
            ).apply { topMargin = D(8) })
        }

        return card
    }

    /** v8.19g296cg141（用户 11-30）：卡片上只显示 3 个标签，**优先爱好** */
    private fun previewTags(p: PersonaMemory.Person): List<String> {
        val order = listOf("爱好", "性格", "爱吃的", "生日", "不喜欢", "口癖", "身份", "我们的约定")
        val out = ArrayList<String>(3)
        for (c in order) {
            val l = p.profile[c] ?: continue
            for (it in l) {
                if (out.size >= 3) return out
                out.add(it)
            }
        }
        return out
    }

    /**
     * v8.19g156：只登记过名字、还没有互动记录的人。
     * 视觉与 personCard 完全同构（头像 + 名字 + 状态行 + 操作行），只是没有好感度数据 →
     * 状态行显示「好感 —（只认了名字，还没聊过）」，头像用灰色区分。
     */
    private fun learnedCard(name: String): View {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(D(11), D(11), D(11), D(11))
            isClickable = true
            isFocusable = true
            // v8.19g296cg138：点一下就把"只登记过名字"的人**补建成真正的人像**，
            // 之后会出现在星图里、也能进三级页填档案。
            setOnClickListener {
                val p = PersonaMemory.addManual(name)
                if (p != null) {
                    toast("已为「$name」建档")
                    render()
                }
            }
        }
        // 半宽卡片：layoutParams 由外层「两列」行给

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = TextView(this).apply {
            text = name.take(1)
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        avatar.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF9AA3B2.toInt())   // 灰色：只认了名字，还没互动
        }
        top.addView(avatar, LinearLayout.LayoutParams(D(38), D(38)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(D(8), 0, 0, 0)
        }
        col.addView(TextView(this).apply {
            text = name
            textSize = 14f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(0xFF1A2540.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        col.addView(TextView(this).apply {
            text = "只登记了名字"
            textSize = 11f
            setTextColor(0xFF9AA3B2.toInt())
            setPadding(0, D(2), 0, 0)
        })
        top.addView(col)
        card.addView(top)

        val ops = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, D(8), 0, 0)
        }
        ops.addView(ghostBtn("取消登记", 0xFFFF5C5C.toInt()) {
            // v8.19g198/200：鲸宝白色风格确认框（用户反馈：原来的系统 AlertDialog 太原始）
            //  必须**在 show() 之前**设 window.attributes（宽度/高度）——照 dialog_v819_reset_persona 的写法。
            // 若在 show() 之后再 setLayout，window 已定型，透明背景不生效 ⇒ 白卡四周会露出默认暗底
            // （用户实测："周围有个很夸张的黑边"）。
            val dv = layoutInflater.inflate(R.layout.dialog_v819_uncancel_name, null)
            dv.findViewById<TextView>(R.id.tvV819UncancelTitle).text = "取消登记「$name」"
            val dlg = AlertDialog.Builder(this@PersonaActivity, R.style.Theme_SkyAI_DialogFlat)
                .setView(dv)
                .setCancelable(true)
                .create()
            styleV819Dialog(dlg, dv)   // v8.19g204：统一外观（window/decorView/父容器三重透明）
            dlg.window?.setDimAmount(0.45f)
            dlg.window?.setGravity(android.view.Gravity.CENTER)
            val lp = dlg.window?.attributes
            if (lp != null) {
                lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                dlg.window?.attributes = lp
            }
            dv.findViewById<View>(R.id.btnV819UncancelGhost).setOnClickListener { dlg.dismiss() }
            dv.findViewById<View>(R.id.btnV819UncancelOk).setOnClickListener {
                NameLearner.remove(name)
                render()
                dlg.dismiss()
            }
            dlg.show()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(ops)

        return card
    }

    private fun showRenameDialog(p: PersonaMemory.Person) {
        // v8.19g201：换成鲸宝白卡 + 输入框（原来用系统 AlertDialog 套裸 EditText，观感太原始，
        // 且输入框没有样式）。视觉与其余确认框统一。
        val dv = layoutInflater.inflate(R.layout.dialog_v819_rename_person, null)
        dv.findViewById<TextView>(R.id.tvV819RenameSub).text = "当前：${p.name}"
        val et = dv.findViewById<EditText>(R.id.etV819Rename)
        et.setText(p.name)
        et.setSelection(et.text.length)
        val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
            .setView(dv).setCancelable(true).create()
        styleV819Dialog(dlg, dv)   // v8.19g204：统一外观（window/decorView/父容器三重透明）
        dlg.window?.setDimAmount(0.45f)
        dlg.window?.setGravity(android.view.Gravity.CENTER)
        val lp = dlg.window?.attributes
        if (lp != null) {
            lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            dlg.window?.attributes = lp
        }
        dv.findViewById<View>(R.id.btnV819RenameGhost).setOnClickListener { dlg.dismiss() }
        dv.findViewById<View>(R.id.btnV819RenameOk).setOnClickListener {
            val n = et.text.toString().trim()
            if (n.isNotEmpty()) {
                PersonaMemory.rename(p.id, n)
                render()
                toast("已改名：$n")
            }
            dlg.dismiss()
        }
        dlg.show()
    }

    /** v8.19g204：**统一对话框外观**（四处弹窗共用，避免各写一遍漏项）。
     *  用户反馈"白卡周围有很夸张的黑边"，查过两层：
     *   ① `v819_dialog_bg` 的 layer-list 负 inset 假投影 —— 已去掉（g203），但黑边仍在；
     *   ② ⇒ 真凶是 **主题自带的 window 底色**：`Theme_Translucent_NoTitleBar` 的
     *      `windowBackground` 在部分 ROM（实测一加/ColorOS）上是暗色，而
     *      `setBackgroundDrawableResource(android.R.color.transparent)` 在部分 ROM 上**不生效**
     *      ⇒ 白卡外面就露出那层暗底。
     *  这里三重保险（缺一处都可能被 ROM 绕过）：
     *   · window 背景 = **ColorDrawable(TRANSPARENT)** 对象（不是资源引用）
     *   · decorView 背景强制透明
     *   · AlertDialog 自动包的父 FrameLayout 背景也清掉
     */
    private fun styleV819Dialog(dlg: AlertDialog, content: View) {
        val w = dlg.window ?: return
        w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        w.decorView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        (content.parent as? View)?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        w.setDimAmount(0.45f)
        w.setGravity(android.view.Gravity.CENTER)
        // 宽度必须在 show() 之前设，否则 window 已定型不重算
        val lp = w.attributes
        if (lp != null) {
            lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            w.attributes = lp
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** 鲸宝风格幽灵按钮（透明底 + 主色文字，与全局统一） */
    private fun ghostBtn(text: String, color: Int = 0xFF4D8BFF.toInt(), click: (View) -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(color)
            setBackgroundResource(R.drawable.bg_btn_ghost)
            setOnClickListener(click)
        }
    }
}
