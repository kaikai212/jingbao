package com.skyai.assistant

import android.app.AlertDialog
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
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.PersonaMemory

/**
 * v8.19g296cg138（用户 11-30）：**人像三级页 · 角色档案**。
 *
 * 一级人像页只留「头像 + 名字 + 好感 + 标签预览」，点卡片进到这里：
 *  - 头部：大头像 + 名字（点改名）+ 好感（只展示，±10 按钮已按用户要求删除）
 *  - 档案区：按 [PersonaMemory.CATEGORIES] 每类一张白卡，条目是自动换行的标签墙
 *      · 「＋ 添加」弹鲸宝白卡输入框
 *      · 点条目 → 修改 / 删除
 *      · 每个分类一种颜色（小圆点），这组颜色也是星图二级节点的颜色
 *  - 最近聊天（只读，从一级卡挪过来；「衣服」一行已按用户要求删除）
 *  - 底部：删除这个人
 *
 * 数据直接读写 `PersonaMemory.profile`（分类 → 条目），facts 是它的扁平镜像，
 * 所以 AI 提示词里会自动带成「性格：开朗、爱好：打歌」这种带分类的形式。
 */
class PersonDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PID = "pid"
        /** 鲸宝在聊天里的头像色（与星图中心节点同色） */
        const val ME_COLOR = 0xFF7FE7FF.toInt()
        /** 聊天记录每页条数 */
        const val PAGE = 30

        /** 头像底色色板（与一级人像页同一套、同一 hash 规则，两级页头像颜色一致） */
        private val AVATAR_COLORS = intArrayOf(
            0xFF4D8BFF.toInt(), 0xFF7C5CFF.toInt(), 0xFF00B8A9.toInt(),
            0xFFFF8A5C.toInt(), 0xFFFF5C8A.toInt(), 0xFF2FBF71.toInt(),
            0xFFFFB84D.toInt(), 0xFF5C8AFF.toInt(), 0xFF9B59B6.toInt(), 0xFF1ABC9C.toInt()
        )

        fun avatarColorOf(name: String): Int =
            AVATAR_COLORS[Math.floorMod(name.hashCode(), AVATAR_COLORS.size)]
    }

    private var pid = ""
    private lateinit var tvAvatar: TextView
    private lateinit var tvName: TextView
    private lateinit var tvAff: TextView
    private lateinit var sumBox: View
    private lateinit var tvSumAt: TextView
    private lateinit var catContainer: LinearLayout
    private lateinit var chatScroll: android.widget.ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var btnChatMore: TextView
    private lateinit var tvChatCount: TextView

    /** v8.19g296cg139：聊天记录分页——默认显示最近 [PAGE] 条，点「看更早的」每次再加载一页 */
    private var chatShown = PAGE
    /** v8.19g296cg153：某个分类「展开全部标签」（同一时刻只展开一个） */
    private var expandedCat: String? = null
    /** 最近一次渲染时的档案条数 / 好感：后台总结写回后靠它发现变化并刷新 */
    private var lastTagN = -1
    private var lastAff = -1
    private var lastMsgN = -1
    private var sumWasOn = false

    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val uiTick = object : Runnable {
        override fun run() {
            // ① 「总结中」小转圈：只在后台正在整理这个人时显示
            val on = PersonaMemory.isSummarizing(pid)
            if (on != sumWasOn) {
                sumWasOn = on
                sumBox.visibility = if (on) View.VISIBLE else View.GONE
                if (!on) render()          // 刚总结完 → 立刻刷新档案和好感
            }
            // ② 平时也盯一下数据有没有变（例如正在聊天，新消息落盘）
            person()?.let { p ->
                val tn = PersonaMemory.tagCount(p)
                if (tn != lastTagN || p.affinity != lastAff || p.msgs.size != lastMsgN) render()
            }
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PersonaMemory.init(this)
        setContentView(R.layout.activity_person_detail)
        pid = intent.getStringExtra(EXTRA_PID) ?: ""

        tvAvatar = findViewById(R.id.tvAvatar)
        tvName = findViewById(R.id.tvName)
        tvAff = findViewById(R.id.tvAff)
        sumBox = findViewById(R.id.sumBox)
        tvSumAt = findViewById(R.id.tvSumAt)
        catContainer = findViewById(R.id.catContainer)
        chatScroll = findViewById(R.id.chatScroll)
        chatList = findViewById(R.id.chatList)
        btnChatMore = findViewById(R.id.btnChatMore)
        tvChatCount = findViewById(R.id.tvChatCount)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnRename).setOnClickListener { person()?.let { showRename(it) } }
        tvName.setOnClickListener { person()?.let { showRename(it) } }
        findViewById<Button>(R.id.btnDelete).setOnClickListener { confirmDelete() }
        btnChatMore.setOnClickListener {
            chatShown += PAGE
            person()?.let { renderChat(it) }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        // 打开档案页也检查一次（同样 3 分钟冷却；没有新消息的人不会传给模型）
        try { com.skyai.assistant.brain.ChatSummarizer.kick(com.skyai.assistant.brain.ChatSummarizer.OPEN_CD_MS) } catch (_: Throwable) {}
        uiHandler.removeCallbacks(uiTick)
        uiHandler.post(uiTick)
        render()
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiTick)
    }

    private fun person(): PersonaMemory.Person? = PersonaMemory.get(pid)

    // ---------------------------------------------------------------- 渲染

    private fun render() {
        val p = person()
        if (p == null) {           // 这个人已被删除（例如在别处合并/清空）
            finish()
            return
        }
        tvAvatar.text = p.name.take(1)
        tvAvatar.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(avatarColorOf(p.name))
        }
        tvName.text = p.name
        val n = PersonaMemory.tagCount(p)
        // v8.19g296cg142（用户 11-30「好感度和评级要换行」）：三级页同样分两行
        tvAff.text = "好感 ${p.affinity}/100\n" + PersonaMemory.affinityTone(p.affinity) +
            if (n > 0) " · $n 条档案" else ""

        fillCategories(p)

        // v8.19g296cg139：「总结中」小转圈 + 聊天气泡
        val on = PersonaMemory.isSummarizing(pid)
        sumWasOn = on
        sumBox.visibility = if (on) View.VISIBLE else View.GONE
        tvSumAt.text = if (p.lastSumAt > 0L) "上次总结 " + timeText(p.lastSumAt) else "还没总结过"
        renderChat(p)
        lastTagN = n
        lastAff = p.affinity
        lastMsgN = p.msgs.size
    }

    // ---------------------------------------------------------------- 聊天记录

    /**
     * 聊天记录：默认显示最近 [PAGE] 条，点「看更早的」每次再加载一页
     * （一个人最多保留 400 条，分页渲染整页不会一下塞进几百个 View）。
     */
    private fun renderChat(p: PersonaMemory.Person) {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()
        chatList.removeAllViews()
        val all = p.msgs
        val total = all.size
        tvChatCount.text = if (total == 0) "" else "共 $total 条"
        if (total == 0) {
            chatList.addView(TextView(this).apply {
                text = "暂无聊天记录"        // 用户：没有聊天就显示「暂无」
                textSize = 12f
                setTextColor(0xFFB4BCCB.toInt())
                setPadding(D(2), D(6), D(2), D(6))
            })
            btnChatMore.visibility = View.GONE
            chatScroll.layoutParams = chatScroll.layoutParams.apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            return
        }
        val shown = chatShown.coerceAtMost(total)
        val from = total - shown
        val me = Config.ownName.ifBlank { "鲸宝" }.take(1)
        // v8.19g296cg152（用户 12-01「有的聊天记录远超 1 天以上那就要额外显示到哪一天」）：
        //  每跨一天插一条日期分隔（今天 / 昨天 / 11月28日 / 2025年12月3日），
        //  条内只留时分——跨天的记录一眼能看出是哪天说的。
        var lastDay = ""
        for (i in from until total) {
            val m = all[i]
            val day = dayLabel(m.at)
            if (day != lastDay) {
                chatList.addView(dayDivider(day))
                lastDay = day
            }
            chatList.addView(chatRow(p, m, me))
        }
        if (from > 0) {
            btnChatMore.visibility = View.VISIBLE
            btnChatMore.text = "看更早的（还有 $from 条）"
        } else {
            btnChatMore.visibility = View.GONE
        }
        // v8.19g296cg141/152（用户 11-30 + 12-01）：内容超过约 300dp 就固定高度，
        //  框内自己上下滑（[InnerScrollView] 已阻止外层抢手势）；内容少时自适应不占空。
        chatScroll.post {
            val maxPx = (300 * resources.displayMetrics.density).toInt()
            val want = if (chatList.height > maxPx) maxPx else ViewGroup.LayoutParams.WRAP_CONTENT
            val lp = chatScroll.layoutParams
            if (lp.height != want) {
                lp.height = want
                chatScroll.layoutParams = lp
            }
        }
    }

    /** 日期分组标签：今天 / 昨天 / 11月28日 / 2025年12月3日 / 更早 */
    private fun dayLabel(at: Long): String {
        if (at <= 0L) return "更早的记录"
        val now = java.util.Calendar.getInstance()
        val c = java.util.Calendar.getInstance().apply { timeInMillis = at }
        val sameYear = c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
        val sameDay = sameYear && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
        val yesterday = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = sameYear && c.get(java.util.Calendar.DAY_OF_YEAR) == yesterday.get(java.util.Calendar.DAY_OF_YEAR)
        val md = "${c.get(java.util.Calendar.MONTH) + 1}月${c.get(java.util.Calendar.DAY_OF_MONTH)}日"
        return when {
            sameDay -> "今天"
            isYesterday -> "昨天"
            sameYear -> md
            else -> "${c.get(java.util.Calendar.YEAR)}年$md"
        }
    }

    /** 居中的小灰条：日期分隔 */
    private fun dayDivider(label: String): View {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, D(8), 0, D(4))
            addView(TextView(this@PersonDetailActivity).apply {
                text = label
                textSize = 10.5f
                setTextColor(0xFF8B97AB.toInt())
                setBackgroundResource(R.drawable.bg_chip)
                setPadding(D(10), D(3), D(10), D(3))
            })
        }
    }

    /** 一条消息：对方在左（头像 + 浅色气泡），鲸宝在右（蓝色气泡 + 头像），下面带记录时间 */
    private fun chatRow(p: PersonaMemory.Person, m: PersonaMemory.Msg, me: String): View {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()

        val avatar = TextView(this).apply {
            text = if (m.self) me else p.name.take(1)
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (m.self) ME_COLOR else avatarColorOf(p.name))
            }
        }
        val avLp = LinearLayout.LayoutParams(D(24), D(24)).apply { topMargin = D(2) }

        val bubble = TextView(this).apply {
            text = m.text
            textSize = 13.5f
            setTextColor(if (m.self) Color.WHITE else 0xFF1A2540.toInt())
            setBackgroundResource(if (m.self) R.drawable.bg_bubble_me else R.drawable.bg_bubble_other)
            setPadding(D(12), D(8), D(12), D(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val stamp = TextView(this).apply {
            text = timeText(m.at)
            textSize = 10f
            setTextColor(0xFF9AA6BA.toInt())
            setPadding(D(4), D(2), D(4), 0)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (m.self) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = if (m.self) D(28) else D(8)
                marginEnd = if (m.self) D(8) else D(28)
            }
            addView(bubble)
            addView(stamp)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, D(3), 0, D(3))
            if (m.self) { addView(col); addView(avatar, avLp) } else { addView(avatar, avLp); addView(col) }
        }
    }

    /** 记录时间（给自己看的）：日期由上方分隔条负责，这里只留时分；旧版迁移来的没时间 → 「更早」 */
    private fun timeText(at: Long): String {
        if (at <= 0L) return "更早"
        return java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(at))
    }

    /**
     * v8.19g296cg141（用户 11-30「性格和爱好一个在一行里左右分布 2 个格子」）：
     * 分类格子**半宽**——表情 + 名称 + 「＋」，说明压成一行小字，下面是标签墙。
     * 两列由 [fillCategories] 拼行，格子自己不设 layoutParams（宽度由行给）。
     */
    private fun categoryCell(p: PersonaMemory.Person, ct: PersonaMemory.CTag): View {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()
        val items = p.profile[ct.name] ?: emptyList()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(D(13), D(12), D(11), D(13))
            minimumHeight = D(96)
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply { text = ct.emoji; textSize = 14f })
        head.addView(TextView(this).apply {
            text = ct.name
            textSize = 13.5f
            setTextColor(0xFF1A2540.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(D(5), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(TextView(this).apply {
            text = "＋"
            textSize = 18f
            setTextColor(0xFF4D8BFF.toInt())
            setPadding(D(8), 0, D(2), 0)
            setOnClickListener { showAdd(ct, null, -1) }
        })
        card.addView(head)

        card.addView(TextView(this).apply {
            text = ct.hint
            textSize = 10.5f
            setTextColor(0xFF9AA6BA.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, D(2), 0, 0)
        })

        // v8.19g296cg176（用户 12-04「性格数量多了会超出范围显示不全，希望能横着滑动」）：
        //  **一行横向滚动**——所有标签都摆在一行里，手指可以在这一行上左右滑。
        //  不再限制 3 个、不用「+N/展开」，卡片高度恒定，标签再多也不会被裁掉。
        val D0 = dp
        if (items.isEmpty()) {
            card.addView(TextView(this).apply {
                text = "暂无"
                textSize = 11f
                setTextColor(0xFFB4BCCB.toInt())
                setPadding(0, (9 * D0).toInt(), 0, 0)
            })
        } else {
            val hsv = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = false
                clipToPadding = false
                setPadding(0, (9 * D0).toInt(), 0, 0)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            items.forEachIndexed { idx, it ->
                row.addView(chip(ct, it) { showAdd(ct, it, idx) },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (5 * D0).toInt() })
            }
            hsv.addView(row)
            card.addView(hsv)
        }
        return card
    }

    /** 分类格子按 2 个一行拼（7 个分类 → 4 行，最后一行单格） */
    private fun fillCategories(p: PersonaMemory.Person) {
        catContainer.removeAllViews()
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()
        val cells = PersonaMemory.CATEGORIES.map { categoryCell(p, it) }
        var i = 0
        while (i < cells.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            row.addView(cells[i], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = D(5) })
            if (i + 1 < cells.size) {
                row.addView(cells[i + 1], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = D(5) })
            } else {
                row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            catContainer.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = D(10) })
            i += 2
        }
    }

    /** 标签胶囊（半宽格子里用的紧凑版）：分类色小圆点 + 文字 */
    private fun chip(ct: PersonaMemory.CTag, text: String, click: () -> Unit): View {
        val dp = resources.displayMetrics.density
        fun D(v: Int) = (v * dp).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(D(8), D(5), D(10), D(5))
            isClickable = true
            isFocusable = true
            setOnClickListener { click() }
            addView(View(context).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ct.color) }
            }, LinearLayout.LayoutParams(D(5), D(5)))
            addView(TextView(context).apply {
                this.text = text
                textSize = 11.5f
                setTextColor(0xFF2A3B5C.toInt())
                setPadding(D(5), 0, 0, 0)
                // v8.19g296cg153（用户 12-01「不要因为标签过长挤变形」）：单行 + 限宽截断
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = D(88)
            })
        }
    }

    // ---------------------------------------------------------------- 操作

    /** 添加 / 修改一条档案。old != null 且 oldIdx >= 0 表示修改 */
    private fun showAdd(ct: PersonaMemory.CTag, old: String?, oldIdx: Int) {
        val dv = layoutInflater.inflate(R.layout.dialog_persona_tag, null)
        dv.findViewById<TextView>(R.id.tvTagTitle).text =
            if (old == null) "添加「${ct.name}」" else "修改「${ct.name}」"
        dv.findViewById<TextView>(R.id.tvTagSub).text = ct.hint
        val et = dv.findViewById<EditText>(R.id.etTag)
        if (old != null) {
            et.setText(old)
            et.setSelection(et.text.length)
        }
        val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
            .setView(dv).setCancelable(true).create()
        styleDialog(dlg, dv)
        dv.findViewById<View>(R.id.btnTagGhost).setOnClickListener { dlg.dismiss() }
        // 修改模式才有「删除」：删掉这条并关弹框
        val delBtn = dv.findViewById<View>(R.id.btnTagDelete)
        if (old != null && oldIdx >= 0) {
            delBtn.visibility = View.VISIBLE
            delBtn.setOnClickListener {
                PersonaMemory.removeTag(pid, ct.name, oldIdx)
                render()
                toast("已删除")
                dlg.dismiss()
            }
        } else {
            delBtn.visibility = View.GONE
        }
        dv.findViewById<View>(R.id.btnTagOk).setOnClickListener {
            val t = et.text.toString().trim()
            if (t.isNotEmpty()) {
                val editing = old != null && oldIdx >= 0
                if (editing) PersonaMemory.removeTag(pid, ct.name, oldIdx)
                val ok = PersonaMemory.addTag(pid, ct.name, t)
                if (!ok) {
                    // 改成了一个同分类里已有的值：把被删掉的旧条目加回去，保持原样
                    if (editing) {
                        PersonaMemory.addTag(pid, ct.name, old!!)
                        toast("「${ct.name}」里已经有「$t」了，保持原样")
                    } else {
                        toast("「$t」已经有了")
                    }
                }
                render()
            }
            dlg.dismiss()
        }
        dlg.show()
    }

    private fun showRename(p: PersonaMemory.Person) {
        val dv = layoutInflater.inflate(R.layout.dialog_v819_rename_person, null)
        dv.findViewById<TextView>(R.id.tvV819RenameSub).text = "当前：${p.name}"
        val et = dv.findViewById<EditText>(R.id.etV819Rename)
        et.setText(p.name)
        et.setSelection(et.text.length)
        val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
            .setView(dv).setCancelable(true).create()
        styleDialog(dlg, dv)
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

    private fun confirmDelete() {
        val p = person() ?: return
        val dv = layoutInflater.inflate(R.layout.dialog_v819_uncancel_name, null)
        dv.findViewById<TextView>(R.id.tvV819UncancelTitle).text = "删除「${p.name}」"
        dv.findViewById<TextView>(R.id.tvV819UncancelSub).text = "这个人的全部记录将被移除"
        dv.findViewById<TextView>(R.id.tvV819UncancelBody).text = "聊天记录、好感度、档案都会丢失，且不可恢复。"
        dv.findViewById<TextView>(R.id.btnV819UncancelGhost).text = "取消"
        dv.findViewById<TextView>(R.id.btnV819UncancelOk).text = "删除"
        val dlg = AlertDialog.Builder(this, R.style.Theme_SkyAI_DialogFlat)
            .setView(dv).setCancelable(true).create()
        styleDialog(dlg, dv)
        dv.findViewById<View>(R.id.btnV819UncancelGhost).setOnClickListener { dlg.dismiss() }
        dv.findViewById<View>(R.id.btnV819UncancelOk).setOnClickListener {
            PersonaMemory.remove(p.id)
            dlg.dismiss()
            toast("已删除「${p.name}」")
            finish()
        }
        dlg.show()
    }

    /** 统一对话框外观（与 PersonaActivity.styleV819Dialog 同一套：三重透明 + show 前定宽） */
    private fun styleDialog(dlg: AlertDialog, content: View) {
        val w = dlg.window ?: return
        w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        w.decorView.setBackgroundColor(Color.TRANSPARENT)
        (content.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
        w.setDimAmount(0.45f)
        w.setGravity(Gravity.CENTER)
        val lp = w.attributes
        if (lp != null) {
            lp.width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            w.attributes = lp
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
