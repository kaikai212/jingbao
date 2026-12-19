package com.skyai.assistant.galaxy

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.skyai.assistant.R
import com.skyai.assistant.core.MemoryGraph

/**
 * v8.19g296cg110（用户 2026-11-30）：**我的记忆 · 记忆星图**（全屏 3D 神经元视图）。
 *
 * · 中心=鲸宝，一级=每个人，二级=该人的记忆点（facts）
 * · 节点亮度=记忆保留度（遗忘曲线），点亮的连线=关系强度
 * · 拖动旋转、双指缩放、点击节点看详情
 */
class MemoryGalaxyActivity : AppCompatActivity() {

    private lateinit var galaxy: MemoryGalaxyView
    private lateinit var cardDetail: LinearLayout
    private lateinit var tvName: TextView
    private lateinit var tvContent: TextView
    private lateinit var tvRet: TextView
    private lateinit var vDot: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        //  窗底刷黑 + EdgeToEdge + 隐藏系统栏（状态栏/导航栏）——星图铺满整屏。
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF03050C.toInt()))
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(R.layout.activity_memory_galaxy)

        // v8.19g296cg113（用户 11-30「我的记忆没在顶部，注意刘海屏挖孔屏适配」）：
        //  顶部栏 paddingTop 由 WindowInsets 动态给（状态栏高度 + 6dp），不再写死——
        //  刘海/挖孔/导航栏各机型高度不同，写死会顶到挖孔里或被裁。
        val topBar = findViewById<View>(R.id.topBarGalaxy)
        val baseTop = topBar.paddingTop
        val extra = (6 * resources.displayMetrics.density).toInt()
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
            val sb = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + sb.top + extra, v.paddingRight, v.paddingBottom)
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(topBar)

        galaxy = findViewById(R.id.galaxyView)
        cardDetail = findViewById(R.id.cardGalaxyDetail)
        tvName = findViewById(R.id.tvGalaxyName)
        tvContent = findViewById(R.id.tvGalaxyContent)
        tvRet = findViewById(R.id.tvGalaxyRet)
        vDot = findViewById(R.id.vGalaxyDot)

        findViewById<ImageButton>(R.id.btnGalaxyBack)?.setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnGalaxyClose)?.setOnClickListener {
            cardDetail.visibility = View.GONE
            galaxy.clearSelection()
        }
        // 缩放按钮（手势之外的兜底）
        findViewById<TextView>(R.id.btnZoomIn)?.setOnClickListener { galaxy.zoomBy(0.78f) }
        findViewById<TextView>(R.id.btnZoomOut)?.setOnClickListener { galaxy.zoomBy(1.28f) }
        findViewById<TextView>(R.id.btnZoomReset)?.setOnClickListener { galaxy.zoomReset() }

        // 构建图谱（人像记忆 → 节点/边）
        rebuild(animate = true)
    }

    /** 当前人数 / 记忆点数（用于 onResume 判断是否需要热更新） */
    private var curPersons = -1
    private var curMems = -1
    private var statsBase = ""

    /**
     * v8.19g296cg137（用户 11-30「我人像记忆界面登记了个人，神经元界面找不到」）：
     *  ① 登记现在会真的建人像（PersonaMemory.addManual，见 PersonaActivity）；
     *  ② 这里把构建逻辑抽出来，**每次回到星图都检查**，变了就重建（不重播入场）。
     * v8.19g296cg139：二级节点 = 档案条目（同一个人的分节点统一用这个人的颜色）。
     */
    private fun rebuild(animate: Boolean) {
        val (nodes, edges) = MemoryGraph.build()
        galaxy.setGraph(nodes, edges, animate)
        curPersons = nodes.count { it.kind == MemoryGraph.KIND_PERSON }
        curMems = nodes.count { it.kind == MemoryGraph.KIND_MEMORY }
        statsBase = if (curPersons == 0) "" else "$curPersons 个人 · $curMems 条记忆"
        applyStats()

        galaxy.onSelect = { idx ->
            val n = nodes.getOrNull(idx)
            if (n == null) {
                cardDetail.visibility = View.GONE
            } else {
                cardDetail.visibility = View.VISIBLE
                tvName.text = n.label
                tvContent.text = when (n.kind) {
                    MemoryGraph.KIND_CENTER -> "记忆星图的中心是我。\n每个人、每条记忆都从这里连出去。"
                    MemoryGraph.KIND_PERSON -> "${n.sub}\n亮度代表记忆保留度：越久没聊越暗，聊得多就重新亮起来。"
                    else -> n.sub
                }
                tvRet.text = "保留 ${(n.retention * 100).toInt()}%"
                // 色点跟随节点颜色
                (vDot.background as? GradientDrawable)?.let { g ->
                    g.setColor(n.color)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (curPersons < 0) return          // 首次由 onCreate 的 rebuild 负责
        // v8.19g296cg139：人数 **或** 记忆点数变了都重建（在三级页手动加了档案也算）
        val nodes = MemoryGraph.build().first
        val pc = nodes.count { it.kind == MemoryGraph.KIND_PERSON }
        val mc = nodes.count { it.kind == MemoryGraph.KIND_MEMORY }
        if (pc != curPersons || mc != curMems) {
            rebuild(animate = false)
        }
        uiHandler.removeCallbacks(uiTick)
        uiHandler.post(uiTick)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiTick)
    }

    // ---- v8.19g296cg139：底栏「总结中」提示 + 总结完成后刷新节点 -------------------

    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var sumWasOn = false
    private val uiTick = object : Runnable {
        override fun run() {
            val on = com.skyai.assistant.core.PersonaMemory.anySummarizing()
            applyStats(if (on) "  ·  总结中…" else "")
            // 刚总结完 → 这个人的分节点（档案条目）变了 → 重建；正开着详情卡时不打断
            if (sumWasOn && !on && cardDetail.visibility != View.VISIBLE) {
                rebuild(animate = false)
            }
            sumWasOn = on
            uiHandler.postDelayed(this, 1000)
        }
    }

    private fun applyStats(suffix: String = if (sumWasOn) "  ·  总结中…" else "") {
        findViewById<TextView>(R.id.tvGalaxyStats).text = statsBase + suffix
    }

    // v8.19g296cg131：退出时淡出（返回主页不硬切）
    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, R.anim.galaxy_exit)
    }
}
