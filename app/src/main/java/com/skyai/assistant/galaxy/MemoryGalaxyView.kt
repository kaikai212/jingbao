package com.skyai.assistant.galaxy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.skyai.assistant.core.MemoryGraph
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * v8.19g296cg116（用户 11-30「要神经元的样子；线条也是神经元线条；做放电动画；
 *  上下还空，按分辨率智能利用」）：**星图第六版 —— 神经元化**。
 *
 * 结构参考神经元：胞体（soma）+ 树突（dendrites，递归二分叉的树枝）+ 轴突（axon，带节的纤维）。
 *  · 节点 = 胞体亮点 + 5~7 条主树突 + 递归 2 层分叉（世界坐标预生成约 700 条线段，每帧只做投影）
 *  · 连线 = 轴突：弯曲纤维 + 沿线神经节小点
 *  · 放电：信号沿轴突流动，到站时该节点整簇树突一起亮（快升慢落）
 *  · 投影 = **各向异性 focal**（x 用屏宽、y 用屏高）—— 长屏手机上下也铺满，按分辨率自适应
 */
class MemoryGalaxyView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    var onSelect: ((Int) -> Unit)? = null

    private var nodes: List<MemoryGraph.Node> = emptyList()
    private var edges: List<MemoryGraph.Edge> = emptyList()

    private var yaw = 0.6f
    private var pitch = 0.34f
    private var dist = 4.6f
    private var selected = -1
    private var userTouched = false

    private var tgtX = 0f; private var tgtY = 0f; private var tgtZ = 0f

    private var px = FloatArray(0); private var py = FloatArray(0)
    private var pz = FloatArray(0); private var pd = FloatArray(0)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val dustPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fiberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val linePath = Path()
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        setShadowLayer(7f, 0f, 0f, Color.argb(235, 0, 0, 0))
    }
    private val centerLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(13f, 0f, 0f, Color.argb(240, 80, 170, 255))
    }

    /**
     * v8.19g296cg135（用户 11-30 反复反馈「点开界面有名字能明显看出是纯黑的」）：
     * **根因是 textShadow**——labelPaint 挂着 alpha 235 的黑色阴影层，
     * 淡入早期白字还很透明，但那层黑影几乎全黑、在深色背景上反而先显形
     * → 看到的就是"一个纯黑的名字"。
     * 入场期间改用**无阴影画笔**（纯白 + alpha 淡入），入场结束再切回带阴影的常态画笔。
     */
    private val labelFadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val centerLabelFadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private class Dust(val x: Float, val y: Float, val z: Float, val phase: Float, val size: Float)
    private class Fib(val i: Int, val j: Int, val bend: Float)
    private class Tip(val owner: Int, val ox: Float, val oy: Float, val oz: Float, val phase: Float, val size: Float)
    private class CrossLink(val i: Int, val j: Int, val bend: Float)
    private class Dendrite(
        val owner: Int,
        val ax: Float, val ay: Float, val az: Float,
        val bx: Float, val by: Float, val bz: Float,
        val wid: Float, val dep: Int
    )

    private val dust = ArrayList<Dust>(1000).apply {
        val r = java.util.Random(20261130L)
        var guard = 0
        while (size < 1000 && guard < 26000) {
            guard++
            val x = r.nextFloat() * 2f - 1f
            val y = r.nextFloat() * 2f - 1f
            val z = r.nextFloat() * 2f - 1f
            if (x * x + y * y + z * z > 1f) continue
            // v8.19g296cg123（用户「整体有种被拉长的难受感」）：星尘也从纵长椭圆
            //  （1.40 / 1.70）收回近球（1.34 / 1.22）——背景星空被拉长同样是"变形感"来源。
            add(Dust(x * 1.34f, y * 1.22f, z * 1.34f, r.nextFloat() * 6.28f, 0.45f + r.nextFloat() * 1.15f))
        }
    }
    private val fibers = ArrayList<Fib>(80).apply {
        val r = java.util.Random(77L)
        for (k in 0 until 72) {
            val i = r.nextInt(1000)
            var j = r.nextInt(1000)
            if (j == i) j = (i + 1) % 1000
            add(Fib(i, j, r.nextFloat() * 2f - 1f))
        }
    }
    private val tips = ArrayList<Tip>(700)
    private val dendrites = ArrayList<Dendrite>(900)
    /** v8.19g296cg127：树突按所属节点分组——渲染时每个节点合批成 ≤3 条 path（性能） */
    private var dendByOwner: Array<IntArray> = emptyArray()
    /** 复用的三层树突 path（dep=2/1/0） */
    private val branchPaths = arrayOf(Path(), Path(), Path())
    /** v8.19g296cg120（用户 11-30「不同玩家神经元相邻也可以做一点链接，随机的，不用太密集」） */
    private val crossLinks = ArrayList<CrossLink>(20)

    private val stars = FloatArray(420).also { a ->
        val r = java.util.Random(88L)
        for (i in a.indices) a[i] = r.nextFloat()
    }

    private var bgShader: Shader? = null
    private var nebulaShader: Shader? = null
    private val startAt = SystemClock.uptimeMillis()

    /** 入场动画进度 0→1（ValueAnimator 驱动；onDraw 里直接读，不靠时间差） */
    private var entryP = 1f
    private var dbgFrames = 0
    /** 默认观看距离（用户 11-30「还可以再大一点」→ 3.15 收进到 2.85，名字出屏无妨） */
    private val BASE_DIST = 2.85f

    /** 玩家间神经纤维折线段数 */
    private val CROSS_SEGS = 6

    /** v8.19g296cg124（用户 11-30 截图「大号小易」两个名字叠一起）：标签避让后的绘制 y */
    private val labelY = HashMap<Int, Float>(24)

    /**
     * v8.19g296cg126（用户 11-30「背景老是突然变纯黑一下」）：
     * 每帧给 15 个节点各建一个 RadialGradient（+ 每帧 dust 缓冲、若干 FloatArray）
     * 会持续制造垃圾 → GC 抖动掉帧，表现就是画面闪一下黑。改成**按颜色预渲染辉光位图**缓存，
     * 之后每帧只是 drawBitmap 缩放（零分配）。
     */
    private val glowCache = HashMap<Int, Bitmap>(16)
    private val glowRect = RectF()
    private var dustBuf = FloatArray(0)
    /** v8.19g296cg132：星尘/背景星点合批缓冲（每帧 1000+ 次 drawCircle 是 GPU 掉帧主因之一） */
    private var dustBufA = FloatArray(0)
    private var dustBufB = FloatArray(0)
    private var tipsBuf = FloatArray(0)
    private var bgStarBuf = FloatArray(0)

    private fun glowFor(color: Int): Bitmap {
        glowCache[color]?.let { return it }
        val s = 96
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = RadialGradient(s / 2f, s / 2f, s / 2f,
            intArrayOf(
                Color.argb(255, Color.red(color), Color.green(color), Color.blue(color)),
                Color.argb(88, Color.red(color), Color.green(color), Color.blue(color)),
                0x00000000),
            floatArrayOf(0f, 0.38f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(s / 2f, s / 2f, s / 2f, p)
        glowCache[color] = bmp
        return bmp
    }

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            userTouched = true
            dist = (dist / d.scaleFactor).coerceIn(1.2f, 16f)
            invalidate()
            return true
        }
    })

    /**
     * @param animate v8.19g296cg137：**人像数据变了要能热更新**——从人像页登记完返回时，
     *   人数变了就重建图谱，但不要再播一遍入场动画（animate=false）。
     */
    fun setGraph(n: List<MemoryGraph.Node>, e: List<MemoryGraph.Edge>, animate: Boolean = true) {
        nodes = n
        edges = e
        px = FloatArray(n.size); py = FloatArray(n.size); pz = FloatArray(n.size); pd = FloatArray(n.size)

        tips.clear()
        val r = java.util.Random(31L)
        for (i in n.indices) {
            if (n[i].kind == MemoryGraph.KIND_MEMORY) continue
            for (k in 0 until 8) {
                val a = r.nextFloat() * 6.28f
                val b = (r.nextFloat() - 0.5f) * 2.4f
                val rr = 0.10f + r.nextFloat() * 0.14f
                tips.add(Tip(i, n[i].x + rr * cos(a), n[i].y + b * 0.10f, n[i].z + rr * sin(a),
                    r.nextFloat() * 6.28f, 0.6f + r.nextFloat() * 1.2f))
            }
        }

        // 树突：世界坐标预生成，主枝 5~7 条 + 递归 2 层二分叉
        dendrites.clear()
        val rr = java.util.Random(515L)
        fun grow(owner: Int, cx: Float, cy: Float, cz: Float, len0: Float,
                 ang: Float, dep: Int, wid: Float, seed: Int) {
            if (dep <= 0 || len0 < 0.015f) return
            val branches = 2 + (seed % 2)
            for (k in 0 until branches) {
                val a2 = ang + (k - (branches - 1) / 2f) * (0.55f + (seed % 5) * 0.07f)
                val len = len0 * (0.62f + ((seed + k * 13) % 7) * 0.05f)
                val ex = cx + cos(a2) * len
                val ey = cy + sin(a2) * len * 0.92f
                val ez = cz + sin(a2 * 0.7f) * len * 0.55f
                dendrites.add(Dendrite(owner, cx, cy, cz, ex, ey, ez, wid, dep))
                grow(owner, ex, ey, ez, len * 0.68f, a2, dep - 1, wid * 0.62f, seed + k * 31 + 7)
            }
        }
        for (i in n.indices) {
            if (n[i].kind == MemoryGraph.KIND_MEMORY) continue
            // v8.19g296cg118：中心（鲸宝）树突加大加强，不再是"圆点 + 靶心环"
            val baseR = if (n[i].kind == MemoryGraph.KIND_CENTER) 0.23f else 0.11f
            val branches = if (n[i].kind == MemoryGraph.KIND_CENTER) 8 else 5 + rr.nextInt(3)
            for (k in 0 until branches) {
                val a = k * 6.2832f / branches + (rr.nextFloat() - 0.5f) * 0.55f
                val len = baseR * (0.85f + rr.nextFloat() * 0.5f)
                val ex = n[i].x + cos(a) * len
                val ey = n[i].y + sin(a) * len * 0.92f
                val ez = n[i].z + sin(a * 0.8f) * len * 0.5f
                dendrites.add(Dendrite(i, n[i].x, n[i].y, n[i].z, ex, ey, ez, 1.0f, 2))
                grow(i, ex, ey, ez, len * 0.75f, a, 2, 0.72f, k * 17 + i)
            }
        }

        // v8.19g296cg120（用户 11-30「不同玩家神经元相邻也可以做一点链接，随机的，不用太密集」）：
        //  玩家之间随机弱连接——每个玩家约 70% 概率参与，只连"最近的 3 个里随机一个"，
        //  总数控制在人数 × 0.7 左右（13 人 ≈ 8 条），避免织成蛛网。
        crossLinks.clear()
        val cr2 = java.util.Random(9091L)
        val persons = n.indices.filter { n[it].kind == MemoryGraph.KIND_PERSON }
        val seenPair = HashSet<Long>()
        for (a in persons) {
            if (cr2.nextFloat() > 0.85f) continue
            // 只在"最近的 4 个邻居"里随机挑，避免跨整个星云的长线（那是蛛网不是神经元）
            val cands = persons.asSequence()
                .filter { it != a }
                .sortedBy {
                    val ddx = n[it].x - n[a].x
                    val ddy = n[it].y - n[a].y
                    val ddz = n[it].z - n[a].z
                    ddx * ddx + ddy * ddy + ddz * ddz
                }
                .take(4).toList()
            if (cands.isEmpty()) continue
            var b = -1
            for (tryIdx in 0 until 4) {
                val c = cands[cr2.nextInt(cands.size)]
                val key = if (a < c) a * 1000L + c else c * 1000L + a
                if (seenPair.add(key)) { b = c; break }
            }
            if (b < 0) continue
            crossLinks.add(CrossLink(a, b, cr2.nextFloat() * 2f - 1f))
        }

        tgtX = 0f; tgtY = 0f; tgtZ = 0f
        // 树突按 owner 分组（渲染合批用）
        val byOwner = Array(n.size) { ArrayList<Int>(32) }
        for (k in dendrites.indices) {
            val o = dendrites[k].owner
            if (o in byOwner.indices) byOwner[o].add(k)
        }
        dendByOwner = Array(n.size) { byOwner[it].toIntArray() }
        // v8.19g296cg127（用户 11-30「默认就要放大一点」「做个进入界面的高级感动画」）：
        //  不再用 animIn 单纯拉近，改由 onDraw 的 entry 进度统一驱动
        //  （远距→冲近 + 大角度旋转俯冲 + 节点依次点亮 + 标签最后浮现）。
        entryP = 1f
        dist = BASE_DIST
        if (animate) {
            playEntry()
        } else {
            entryP = 1f
            invalidate()
        }
    }

    /**
     * v8.19g296cg127（用户 11-30「做个进入这个界面的高级感特效动画」）：
     * 入场 2.6s，ValueAnimator 驱动 entryP（0→1）。
     * （上一版用「时间差」在 onDraw 里算，实机没生效，改成显式动画驱动。）
     */
    private fun playEntry() {
        entryP = 0f
        dbgFrames = 0
        android.util.Log.i("GalaxyEntry", "playEntry start")
        val va = android.animation.ValueAnimator.ofFloat(0f, 1f)
        va.duration = 2600
        va.interpolator = android.view.animation.DecelerateInterpolator(1.6f)
        va.addUpdateListener {
            entryP = it.animatedValue as Float
            invalidate()
        }
        va.start()
        // v8.19g296cg132：**保险**——入场有黑幕遮罩，万一动画被打断（切后台/系统回收），
        //  entryP 卡在 0 会让画面一直黑。3 秒后无条件置 1。
        postDelayed({
            if (entryP < 1f) {
                entryP = 1f
                invalidate()
            }
        }, 3000)
    }

    fun selectedNode(): MemoryGraph.Node? = nodes.getOrNull(selected)

    fun clearSelection() {
        selected = -1
        flyTo(0f, 0f, 0f, BASE_DIST)
        invalidate()
    }

    fun zoomBy(factor: Float) {
        dist = (dist * factor).coerceIn(1.2f, 16f)
        invalidate()
    }

    fun zoomReset() {
        flyTo(tgtX, tgtY, tgtZ, BASE_DIST)
    }

    fun flyTo(x: Float, y: Float, z: Float, toDist: Float) {
        val fromX = tgtX; val fromY = tgtY; val fromZ = tgtZ
        val fromD = dist
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900
            interpolator = android.view.animation.DecelerateInterpolator(1.7f)
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                tgtX = fromX + (x - fromX) * t
                tgtY = fromY + (y - fromY) * t
                tgtZ = fromZ + (z - fromZ) * t
                dist = fromD + (toDist - fromD) * t
                invalidate()
            }
            start()
        }
    }

    /**
     * v8.19g296cg119（用户 11-30「放电也可以做点特效，不是单纯闪一下；
     *  中间那个鲸宝一个个圆点过去可以适配成电流过去」）：
     *  **放电窗口进度**——周期 5.2s，窗口 0~0.09（约 470ms）。
     *  窗口内返回 0..1 的进度，窗口外返回 -1。
     */
    /**
     * 放电窗口进度——周期 5.2s。
     * v8.19g296cg127（用户 11-30「神经元末端放电时间可以适当加长，现在实在太短」）：
     *  窗口 0.09（约 470ms）→ **0.17（约 880ms）**，放电的扩散环/电弧能看清楚。
     */
    private fun dischargeT(i: Int, now: Long): Float {
        val ph = ((now % 5200L + i * 1637L) % 5200L) / 5200f
        if (ph > 0.17f) return -1f
        return ph / 0.17f
    }

    /** 放电包络：快升（前 16%）→ 慢落，用于节点/树突亮度 */
    private fun dischargeWin(i: Int, now: Long): Float {
        val t = dischargeT(i, now)
        if (t < 0f) return 0f
        return if (t < 0.16f) t / 0.16f else (1f - (t - 0.16f) / 0.84f)
    }

    /**
     * 电弧抖动：同一 (seed,k) 在 quant 毫秒内形状固定，之后跳变——"噼啪"感但不闪成噪声。
     * 返回 -1..1。
     */
    private fun jitter(seed: Int, k: Int, tq: Long, quant: Int = 70): Float {
        val tm = (tq / quant).toInt()
        var h = seed * 73856093 + k * 19349663 + tm * 83492791
        h = h xor (h ushr 13)
        h *= 1274126177
        h = h xor (h ushr 16)
        return ((h and 0x7fffffff) % 2000) / 1000f - 1f
    }

    /**
     * **锯齿电弧**：在屏幕空间两点之间画一条 6 段折线（中段抖得最大、两端收到 0），
     * 三层描边（外辉光 / 中层 / 白核）—— 真正的放电形态，不是"闪一下"。
     */
    private fun drawBolt(
        c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float,
        amp: Float, seed: Int, tq: Long, alpha: Float,
        cr: Int, cg: Int, cb: Int, wid: Float
    ) {
        if (alpha <= 0.02f || wid <= 0.05f) return
        val dx = x1 - x0; val dy = y1 - y0
        val len = hypot(dx, dy).coerceAtLeast(0.001f)
        val nx = -dy / len; val ny = dx / len
        val segs = 6
        val pts = FloatArray((segs + 1) * 2)
        pts[0] = x0; pts[1] = y0
        for (k in 1 until segs) {
            val u = k / segs.toFloat()
            val env = sin(u * Math.PI.toFloat())          // 两端 0，中段抖
            val r = jitter(seed, k, tq) * amp * env
            pts[k * 2] = x0 + dx * u + nx * r
            pts[k * 2 + 1] = y0 + dy * u + ny * r
        }
        pts[segs * 2] = x1; pts[segs * 2 + 1] = y1
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = wid * 2.4f
        paint.color = Color.argb((alpha * 0.10f * 255).toInt().coerceIn(0, 255), cr, cg, cb)
        drawPolyline(c, pts, 0, segs)
        paint.strokeWidth = wid * 1.10f
        paint.color = Color.argb((alpha * 0.36f * 255).toInt().coerceIn(0, 255), cr, cg, cb)
        drawPolyline(c, pts, 0, segs)
        paint.strokeWidth = wid * 0.50f
        paint.color = Color.argb((alpha * 0.72f * 255).toInt().coerceIn(0, 255), 246, 250, 255)
        drawPolyline(c, pts, 0, segs)
    }

    /** 折线段 from..to 画成一条 path（复用 linePath，避免每次分配） */
    private fun drawPolyline(c: Canvas, pts: FloatArray, from: Int, to: Int) {
        if (to - from < 1) return
        linePath.reset()
        linePath.moveTo(pts[from * 2], pts[from * 2 + 1])
        for (k in from + 1..to) linePath.lineTo(pts[k * 2], pts[k * 2 + 1])
        c.drawPath(linePath, paint)
    }

    /** 一段电流带（沿采样点 from..to，同色三层由调用者分别调用） */
    private fun strokeBand(
        c: Canvas, pts: FloatArray, from: Int, to: Int,
        wid: Float, alpha: Float, cr: Int, cg: Int, cb: Int
    ) {
        if (to - from < 1 || alpha <= 0.005f) return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = wid
        paint.color = Color.argb((alpha * 255).toInt().coerceIn(0, 255), cr, cg, cb)
        drawPolyline(c, pts, from, to)
    }

    /**
     * v8.19g296cg123（用户 11-30「貌似现在电流没有按照神经元线路走」）：
     * **轴突几何的唯一来源**——主线和电流脉冲都从这份点算，保证电流严格贴着纤维走。
     * （之前主线是"4 段折线 + 抖动"，电流却沿平滑 quadTo 采样，两条路径不重合 → 电流在飘。）
     * 输出 (4+1)*2 个屏幕坐标。
     */
    private fun axonPts(a: Int, b: Int, out: FloatArray, dens: Float) {
        if (a >= px.size || b >= px.size) return
        val ax = px[a]; val ay = py[a]; val bx = px[b]; val by = py[b]
        val mx = (ax + bx) / 2f; val my = (ay + by) / 2f
        val dx = bx - ax; val dy = by - ay
        val len = hypot(dx, dy).coerceAtLeast(1f)
        val bend = ((a * 131 + b * 17) % 100 - 50) / 50f
        val off = bend * len * 0.34f
        val nx = -dy / len; val ny = dx / len
        val segs = 4
        out[0] = ax; out[1] = ay
        for (sj in 1..segs) {
            val t = sj / segs.toFloat()
            val qx = (1 - t) * (1 - t) * ax + 2 * (1 - t) * t * (mx + nx * off) + t * t * bx
            val qy = (1 - t) * (1 - t) * ay + 2 * (1 - t) * t * (my + ny * off) + t * t * by
            var jit = 0f
            if (sj < segs) {
                // 中间段抖得多、两端收 0（固定 hash，不闪）
                var hsh = (a * 73856093) xor (b * 19349663) xor (sj * 83492791)
                hsh = hsh and 0x7fffffff
                val rnd = (hsh % 1000) / 1000f - 0.5f
                jit = rnd * 12f * dens * (1f - kotlin.math.abs(t - 0.5f) * 2f)
            }
            out[sj * 2] = qx + nx * jit
            out[sj * 2 + 1] = qy + ny * jit
        }
    }

    /**
     * v8.19g296cg132（用户 11-30「黑屏问题还是存在」）：
     *  - 尺寸变化（隐藏系统栏/旋转/分屏）时**必须重建渐变**，否则 LinearGradient 还按旧高度建，
     *    CLAMP 模式下超出部分延伸到 #010309（近纯黑）→ 下半屏"变黑"的观感。
     *  - 同时清空辉光缓存尺寸无关（bitmap 与尺寸无关，不用清）。
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bgShader = null
        nebulaShader = null
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val now = SystemClock.uptimeMillis()
        val d = resources.displayMetrics.density

        // v8.19g296cg132：**背景兜底**——先用纯色铺满整屏（深蓝黑，不是纯黑）。
        // 这样即使后面任何一步（shader/渐变）出问题，屏幕也不会是"纯黑"。
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = 0xFF05070F.toInt()
        canvas.drawRect(0f, 0f, w, h, paint)

        if (bgShader == null) {
            bgShader = LinearGradient(0f, 0f, 0f, h,
                intArrayOf(0xFF03050B.toInt(), 0xFF04081A.toInt(), 0xFF010309.toInt()),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            nebulaShader = RadialGradient(w * 0.5f, h * 0.47f, h * 0.72f,
                intArrayOf(0x45295AA0, 0x1A123055, 0x00000000),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }
        paint.shader = bgShader
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = nebulaShader
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // 远景星点：合批成两次 drawPoints（原来 210 次 drawPoint）
        val parallax = (yaw * 30f) % w
        if (bgStarBuf.size != stars.size) bgStarBuf = FloatArray(stars.size)
        var bgN = 0
        for (i in 0 until stars.size / 2) {
            bgStarBuf[bgN++] = (stars[i * 2] * w + parallax) % w
            bgStarBuf[bgN++] = stars[i * 2 + 1] * h
        }
        dustPaint.style = Paint.Style.STROKE
        dustPaint.strokeCap = Paint.Cap.ROUND
        dustPaint.color = Color.argb(26, 255, 255, 255)
        dustPaint.strokeWidth = 1.3f
        canvas.drawPoints(bgStarBuf, 0, bgN, dustPaint)
        dustPaint.color = Color.argb(70, 255, 255, 255)
        dustPaint.strokeWidth = 2.2f
        // 每 13 颗里挑一颗亮一点的（用后半段缓冲复用）
        var bgN2 = 0
        for (i in 0 until stars.size / 2 step 13) {
            bgStarBuf[bgN2++] = (stars[i * 2] * w + parallax) % w
            bgStarBuf[bgN2++] = stars[i * 2 + 1] * h
        }
        canvas.drawPoints(bgStarBuf, 0, bgN2, dustPaint)

        // v8.19g296cg130（用户 11-30「希望转动时能有惯性」）：
        //  松手后按松手速度继续转，指数衰减；停下来才回到缓慢自转。
        if (!userTouched) {
            if (abs(flingVX) > 0.0003f || abs(flingVY) > 0.0003f) {
                yaw += flingVX
                // 惯性的俯仰也要跟触摸同向（见 ACTION_MOVE 处的注释）
                pitch = (pitch - flingVY).coerceIn(-1.2f, 1.2f)
                flingVX *= 0.92f
                flingVY *= 0.92f
            } else {
                yaw += 0.0015f
            }
        }

        // v8.19g296cg127/130（用户 11-30「做个进入界面的高级感特效动画」「不要转圈，可以就是放大」）：
        //  **入场序列 2.6s**：
        //   0.00~1.00 相机从极远（12）**直冲到 BASE_DIST**（纯放大，不旋转）
        //   0.00~0.55 画面从全黑淡入（见 onDraw 末尾遮罩）
        //   0.18~0.90 节点按索引依次点亮
        //   0.70~1.00 名字标签浮现
        //   0.00~0.45 中心开场冲击波
        val et = entryP
        // 入场动画调试探针（前 8 帧）
        if (dbgFrames < 8) {
            dbgFrames++
            android.util.Log.i("GalaxyEntry", "onDraw#$dbgFrames et=$et dist=$dist")
        }
        val ee = 1f - (1f - et) * (1f - et) * (1f - et)          // easeOutCubic
        if (et < 1f && !userTouched) {
            dist = BASE_DIST + (12.0f - BASE_DIST) * (1f - ee)
        }

        val cyw = cos(yaw); val syw = sin(yaw)
        val cp = cos(pitch); val sp = sin(pitch)
        val cx = w * 0.5f; val cyv = h * 0.48f
        // v8.19g296cg118（用户 11-30「比例不对，像单纯拉长了」）：
        //  **恢复等比投影**（focalX=focalY）——节点/树突保持正圆，不再被拉成椭圆。
        //  "上下铺满"改由两件事负责：① MemoryGraph 把节点分布纵向拉长（y×1.35，分布椭圆但形状不变形）
        //  ② 星尘/纤维网纵向覆盖到 ±1.7（纯氛围）。
        // v8.19g296cg125：横向放大到 1.02 后边缘节点会出屏 → focal 0.46 → 0.435，
        //  整体缩一圈，保证最外侧的节点和树突完整留在屏幕内。
        val focal = min(w, h) * 0.435f

        fun proj(x0: Float, y0: Float, z0: Float): FloatArray {
            val rx = x0 - tgtX; val ry = y0 - tgtY; val rz = z0 - tgtZ
            val x1 = rx * cyw - rz * syw
            val z1 = rx * syw + rz * cyw
            val y1 = ry * cp - z1 * sp
            val z2 = ry * sp + z1 * cp
            var persp = dist / (dist + z2).coerceAtLeast(0.2f)
            persp = Math.pow(persp.toDouble(), 1.18).toFloat()
            return floatArrayOf(
                cx + x1 * persp * focal,
                cyv - y1 * persp * focal,
                z2,
                ((z2 + 1.5f) / 3.0f).coerceIn(0f, 1f)
            )
        }

        for (i in nodes.indices) {
            val pr = proj(nodes[i].x, nodes[i].y, nodes[i].z)
            px[i] = pr[0]; py[i] = pr[1]; pz[i] = pr[2]; pd[i] = pr[3]
        }

        val centerP = proj(0f, 0f, 0f)
        val cBreath = 1f + 0.05f * sin(now / 1500f) + 0.025f * sin(now / 2900f)
        val nebR = min(w, h) * 0.95f * cBreath * (4.6f / dist).coerceIn(0.6f, 1.8f)
        paint.shader = RadialGradient(centerP[0], centerP[1], nebR,
            intArrayOf(0x5C86E4FF, 0x2C4FA8F0, 0x101A4A8A, 0x00000000),
            floatArrayOf(0f, 0.24f, 0.56f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(centerP[0], centerP[1], nebR, paint)
        paint.shader = null

        dustPaint.style = Paint.Style.FILL
        if (dustBuf.size != dust.size * 3) dustBuf = FloatArray(dust.size * 3)
        val dustP = dustBuf
        for ((k, u) in dust.withIndex()) {
            val pr = proj(u.x, u.y, u.z)
            dustP[k * 3] = pr[0]; dustP[k * 3 + 1] = pr[1]; dustP[k * 3 + 2] = pr[3]
        }
        // v8.19g296cg132（用户 11-30「黑屏问题还是存在」）：
        //  **星尘合批**——原来是 1000 次 drawCircle（每颗星一个绘制调用），
        //  改成按远近分两组、各一次 drawPoints，调用数 1000 → 2。
        //  闪烁感改由整片星尘的缓慢呼吸（sin 调制 alpha）承担，视觉上更高级也不会"死板"。
        if (dustBufA.size != dust.size * 2) {
            dustBufA = FloatArray(dust.size * 2)
            dustBufB = FloatArray(dust.size * 2)
        }
        var nA = 0; var nB = 0
        for (k in dust.indices) {
            val depth = dustP[k * 3 + 2]
            if (depth < 0.5f) {
                dustBufA[nA++] = dustP[k * 3]; dustBufA[nA++] = dustP[k * 3 + 1]
            } else {
                dustBufB[nB++] = dustP[k * 3]; dustBufB[nB++] = dustP[k * 3 + 1]
            }
        }
        val dustBreath = 0.72f + 0.28f * sin(now / 1450f)
        dustPaint.style = Paint.Style.STROKE
        dustPaint.strokeCap = Paint.Cap.ROUND
        dustPaint.color = Color.argb((118 * dustBreath).toInt().coerceIn(0, 130), 150, 205, 255)
        dustPaint.strokeWidth = 2.1f * d
        canvas.drawPoints(dustBufA, 0, nA, dustPaint)
        dustPaint.color = Color.argb((56 * dustBreath).toInt().coerceIn(0, 80), 138, 192, 248)
        dustPaint.strokeWidth = 1.5f * d
        canvas.drawPoints(dustBufB, 0, nB, dustPaint)

        // 神经末梢微粒：同样合批（原来 ~100 次 drawCircle → 1 次 drawPoints）
        if (tipsBuf.size != tips.size * 2) tipsBuf = FloatArray(tips.size * 2)
        var nT = 0
        for (tp in tips) {
            if (tp.owner >= px.size) continue
            val pr = proj(tp.ox, tp.oy, tp.oz)
            tipsBuf[nT++] = pr[0]; tipsBuf[nT++] = pr[1]
        }
        dustPaint.color = Color.argb((105 * dustBreath).toInt().coerceIn(0, 120), 198, 234, 255)
        dustPaint.strokeWidth = 1.6f * d
        canvas.drawPoints(tipsBuf, 0, nT, dustPaint)

        fiberPaint.strokeWidth = 0.85f * d
        for (f in fibers) {
            if (f.i >= dust.size || f.j >= dust.size) continue
            val ax = dustP[f.i * 3]; val ay = dustP[f.i * 3 + 1]
            val bx = dustP[f.j * 3]; val by = dustP[f.j * 3 + 1]
            val mx = (ax + bx) / 2f; val my = (ay + by) / 2f
            val dx = bx - ax; val dy = by - ay
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val off = f.bend * len * 0.22f
            linePath.reset()
            linePath.moveTo(ax, ay)
            linePath.quadTo(mx - dy / len * off, my + dx / len * off, bx, by)
            fiberPaint.color = Color.argb(7 + (f.j % 6), 130, 180, 235)
            canvas.drawPath(linePath, fiberPaint)
        }

        // 树突（胞体下层）——放电时整簇变亮；部分枝条**通电打电弧**
        //
        // v8.19g296cg127（用户 11-30「背景老是突然变纯黑一下」）：
        //  原来 900+ 条枝条每帧逐条 drawLine（全帧近 2000 次绘制调用），GPU 一超时就丢帧黑屏。
        //  改成**按节点合批**：每个节点的树突按层级合成 ≤3 条 path，drawPath 一次画完
        //  —— 绘制调用 900 → 约 45，这是闪黑最可能的主因。
        rayPaint.style = Paint.Style.STROKE
        val dischargeCycle = (now / 5200L).toInt()
        for (own in nodes.indices) {
            val idxs = dendByOwner.getOrNull(own) ?: continue
            if (idxs.isEmpty()) continue
            val appear = ((et - 0.18f - own * 0.022f) / 0.22f).coerceIn(0f, 1f)
            if (appear <= 0.01f) continue
            val col = nodes[own].color
            val win = dischargeWin(own, now)
            val nodeNear = 1f - pd[own]
            val ret = nodes[own].retention
            for (gi in 0..2) {
                val depVal = 2 - gi
                val pth = branchPaths[gi]
                pth.reset()
                var cnt = 0
                for (k in idxs) {
                    val dn = dendrites[k]
                    if (dn.dep != depVal) continue
                    val a = proj(dn.ax, dn.ay, dn.az)
                    val b = proj(dn.bx, dn.by, dn.bz)
                    pth.moveTo(a[0], a[1])
                    pth.lineTo(b[0], b[1])
                    cnt++
                }
                if (cnt == 0) continue
                val baseA = when (depVal) { 2 -> 0.55f; 1 -> 0.36f; else -> 0.22f }
                val wid = when (depVal) { 2 -> 1.0f; 1 -> 0.72f; else -> 0.62f }
                rayPaint.strokeWidth = wid * (0.55f + 0.75f * nodeNear) * d
                rayPaint.color = Color.argb(
                    ((baseA * nodeNear * (0.55f + 0.45f * ret) + win * 0.24f) * 255 * appear)
                        .toInt().coerceIn(0, 240),
                    if (win > 0.2f) min(255, Color.red(col) + 120) else Color.red(col),
                    if (win > 0.2f) min(255, Color.green(col) + 120) else Color.green(col),
                    if (win > 0.2f) min(255, Color.blue(col) + 120) else Color.blue(col)
                )
                canvas.drawPath(pth, rayPaint)
            }
            // 放电电弧（少数枝条，需要独立锯齿形状，逐个画）
            if (win > 0f) {
                for (k in idxs) {
                    val dn = dendrites[k]
                    var h = (k * 977 + own * 131 + dischargeCycle * 37) * 2654435761L.toInt()
                    h = h and 0x7fffffff
                    if (h % 100 >= 42) continue
                    val a = proj(dn.ax, dn.ay, dn.az)
                    val b = proj(dn.bx, dn.by, dn.bz)
                    val near = 1f - (a[3] + b[3]) * 0.5f
                    drawBolt(
                        canvas, a[0], a[1], b[0], b[1],
                        amp = (1.8f + 2.4f * near) * d,
                        seed = k * 977 + own,
                        tq = now,
                        alpha = win * (0.34f + 0.40f * near) * appear,
                        cr = Color.red(col), cg = Color.green(col), cb = Color.blue(col),
                        wid = (0.42f + 0.32f * near) * d * dn.wid
                    )
                }
            }
        }

        // 玩家之间的连接：**不规则神经纤维**（不是平滑曲线）
        //
        // v8.19g296cg128（用户 11-30「各个名字之间的随机链接不像神经元，做成神经元的样子，
        //  允许旁边有突出做装饰」）：
        //  · 6 段折线 + 法线方向固定抖动（两端收 0，中段起伏）→ 有机纤维感，不是圆弧
        //  · 两端颜色渐变（LinearGradient）
        //  · 沿线 2 个**小刺**（短分叉 + 圆头，像树突侧芽做装饰）
        //  · 3 个神经节小点
        val crossPts = FloatArray((CROSS_SEGS + 1) * 2)
        for (cl in crossLinks) {
            if (cl.i >= px.size || cl.j >= px.size) continue
            val ci = nodes[cl.i].color; val cj = nodes[cl.j].color
            val ax = px[cl.i]; val ay = py[cl.i]
            val bx2 = px[cl.j]; val by2 = py[cl.j]
            val dx = bx2 - ax; val dy = by2 - ay
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val nx = -dy / len; val ny = dx / len
            val off = cl.bend * len * 0.18f
            val qx = (ax + bx2) / 2f + nx * off
            val qy = (ay + by2) / 2f + ny * off

            // ① 折线采样（固定抖动，形状稳定）
            for (sj in 0..CROSS_SEGS) {
                val t = sj / CROSS_SEGS.toFloat()
                val mt = 1f - t
                var vx = mt * mt * ax + 2 * mt * t * qx + t * t * bx2
                var vy = mt * mt * ay + 2 * mt * t * qy + t * t * by2
                if (sj in 1 until CROSS_SEGS) {
                    val env = sin(t * Math.PI.toFloat())
                    var h = (cl.i * 73856093) xor (cl.j * 19349663) xor (sj * 83492791)
                    h = h and 0x7fffffff
                    val r = (h % 2000) / 1000f - 1f
                    vx += nx * r * 8.0f * d * env
                    vy += ny * r * 8.0f * d * env
                }
                crossPts[sj * 2] = vx
                crossPts[sj * 2 + 1] = vy
            }

            val near = 1f - (pd[cl.i] + pd[cl.j]) * 0.5f
            // v8.19g296cg131（用户 11-30「我说的是玩家之间的随机线（喧宾夺主）」）：
            //  **玩家间连接整体压淡**——alpha 上限 125→72、线宽 1.15→0.85dp、光晕 3.2→2.4dp，
            //  小刺/神经节同步收小。它们是"关系暗示"，不该和主线、节点抢视线。
            val ta = ((0.14f + 0.13f * near) * 255).toInt().coerceIn(30, 80)
            paint.style = Paint.Style.STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.shader = LinearGradient(
                ax, ay, bx2, by2,
                Color.argb(ta, Color.red(ci), Color.green(ci), Color.blue(ci)),
                Color.argb(ta, Color.red(cj), Color.green(cj), Color.blue(cj)),
                Shader.TileMode.CLAMP
            )
            // ② 光晕层 + 亮线层（一条折线 path）
            linePath.reset()
            linePath.moveTo(crossPts[0], crossPts[1])
            for (sj in 1..CROSS_SEGS) linePath.lineTo(crossPts[sj * 2], crossPts[sj * 2 + 1])
            paint.strokeWidth = 2.4f * d
            paint.alpha = 46
            canvas.drawPath(linePath, paint)
            paint.strokeWidth = 0.85f * d
            paint.alpha = 255
            canvas.drawPath(linePath, paint)
            paint.shader = null
            paint.strokeJoin = Paint.Join.MITER

            // ③ 小刺（侧芽装饰）：三个位置，向法线两侧伸出短枝 + 圆头
            //  v8.19g296cg129（用户「允许旁边有突出做装饰」）：8dp → 13~20dp，末端圆头加大，
            //  放大看才是"神经末梢"而不是一点毛刺。
            //  v8.19g296cg131：随连线一起收小（13~20 → 9~15dp）。
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            for (fk in 0..2) {
                val sj = 1 + fk * 2
                if (sj > CROSS_SEGS) break
                val bxq = crossPts[sj * 2]; val byq = crossPts[sj * 2 + 1]
                val t = sj / CROSS_SEGS.toFloat()
                val rr = (Color.red(ci) * (1 - t) + Color.red(cj) * t).toInt()
                val gg = (Color.green(ci) * (1 - t) + Color.green(cj) * t).toInt()
                val bb = (Color.blue(ci) * (1 - t) + Color.blue(cj) * t).toInt()
                val dir = if (fk % 2 == 0) -1f else 1f
                val sl = (9f + (sj % 3) * 2.8f) * d
                // 顺着纤维方向稍微偏一点，刺不是垂直的（更像真树突侧芽）
                val along = (4f + (sj % 2) * 3f) * d
                val ex = bxq + nx * sl * dir + (dx / len) * along
                val ey = byq + ny * sl * dir + (dy / len) * along
                paint.strokeWidth = 0.8f * d
                paint.color = Color.argb((ta * 0.8f).toInt().coerceIn(18, 110), rr, gg, bb)
                canvas.drawLine(bxq, byq, ex, ey, paint)
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((ta * 0.85f).toInt().coerceIn(18, 120), rr, gg, bb)
                canvas.drawCircle(ex, ey, 1.15f * d, paint)
                paint.style = Paint.Style.STROKE
            }

            // ④ 神经节：3 个点，颜色按 t 从 A 插到 B
            paint.style = Paint.Style.FILL
            for (k in 1..3) {
                val sj = k * 2
                if (sj > CROSS_SEGS) break
                val t = sj / CROSS_SEGS.toFloat()
                val rr = (Color.red(ci) * (1 - t) + Color.red(cj) * t).toInt()
                val gg = (Color.green(ci) * (1 - t) + Color.green(cj) * t).toInt()
                val bb = (Color.blue(ci) * (1 - t) + Color.blue(cj) * t).toInt()
                paint.color = Color.argb((ta * 0.8f).toInt().coerceIn(18, 110), rr, gg, bb)
                canvas.drawCircle(crossPts[sj * 2], crossPts[sj * 2 + 1],
                    1.0f * d * (0.85f + 0.25f * near), paint)
            }
            paint.style = Paint.Style.STROKE
        }

        // 轴突（连线）：弯曲纤维 + 神经节
        val order = edges.indices.sortedByDescending { pd[edges[it].a] + pd[edges[it].b] }
        val segPts = FloatArray(10)
        for (ei in order) {
            val e = edges[ei]
            if (e.a >= px.size || e.b >= px.size) continue
            val depthAvg = (pd[e.a] + pd[e.b]) * 0.5f
            val near = 1f - depthAvg
            val ca = nodes[e.a].color; val cb = nodes[e.b].color
            val mr = (Color.red(ca) + Color.red(cb)) / 2
            val mg = (Color.green(ca) + Color.green(cb)) / 2
            val mb = (Color.blue(ca) + Color.blue(cb)) / 2
            val ax = px[e.a]; val ay = py[e.a]; val bx2 = px[e.b]; val by2 = py[e.b]
            val mx = (ax + bx2) / 2f; val my = (ay + by2) / 2f
            val dx = bx2 - ax; val dy = by2 - ay
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val bend = ((e.a * 131 + e.b * 17) % 100 - 50) / 50f
            val off = bend * len * 0.34f
            val nx = -dy / len; val ny = dx / len
            // v8.19g296cg118：轴突是 **4 段折线 + 端点垂直抖动**（不规则纤维质感）。
            // v8.19g296cg123：几何抽到 axonPts()，与电流脉冲共用同一份点 → 电流严格贴线。
            val segs = 4
            axonPts(e.a, e.b, segPts, d)
            paint.style = Paint.Style.STROKE
            // v8.19g296cg131（澄清：主线保持原亮度）
            // v8.19g296cg132：**折线合批**——三层各自一条 path，drawLine 12 次 → drawPath 2 次
            linePath.reset()
            linePath.moveTo(segPts[0], segPts[1])
            for (sj in 1..segs) linePath.lineTo(segPts[sj * 2], segPts[sj * 2 + 1])
            // 光晕层
            paint.color = Color.argb(((0.06f + 0.13f * near) * e.w * 255).toInt().coerceIn(4, 90), mr, mg, mb)
            paint.strokeWidth = 4.4f * d
            canvas.drawPath(linePath, paint)
            // 亮线层
            paint.color = Color.argb(((0.16f + 0.52f * near) * e.w * 255).toInt().coerceIn(10, 235), mr, mg, mb)
            paint.strokeWidth = 1.05f * d
            canvas.drawPath(linePath, paint)
            // 神经节（沿折线，段端点偏移一点）
            paint.strokeWidth = 1.1f * d
            paint.color = Color.argb(((0.25f + 0.45f * near) * e.w * 255).toInt().coerceIn(10, 200), mr, mg, mb)
            for (sj in 1 until segs) {
                canvas.drawCircle(segPts[sj * 2], segPts[sj * 2 + 1], 1.5f * d * (0.6f + 0.4f * near), paint)
            }
        }

        // 放电信号：**沿轴突流动的一团柔光**
        //
        // v8.19g296cg121（用户 11-30「到各个角色电流还是很奇怪，做点透明效果？
        //  还是发光看着来不要喧宾夺主」）：把上一版的横向锯齿抖动全部去掉——
        //  抖动让那条线像"扭动的蛇"，很怪。现在：
        //   · 严格贴着纤维走（零抖动）
        //   · 只有一层极淡的发光（外 6dp→内 0.9dp，alpha 0.05~0.20，全透明感）
        //   · 头部一个柔和径向光斑（光晕自然衰减，不是硬白点）
        //  —— 观感是"一小团光顺着神经纤维游过去"，只在暗处隐约发亮。
        val pulseEdges = edges.filter { it.a == 0 || it.b == 0 }
        val steps = 26
        val pos = FloatArray(2)
        val pulsePts = FloatArray((steps + 1) * 2)
        val seg4 = FloatArray(10)
        var pIdx = 0
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        for (e in pulseEdges) {
            if (e.a >= px.size || e.b >= px.size) { pIdx++; continue }
            // ① 用与主线**完全同一条折线**（axonPts）建路径 —— 电流贴线不飘
            axonPts(e.a, e.b, seg4, d)
            linePath.reset(); linePath.moveTo(seg4[0], seg4[1])
            for (sj in 1..4) linePath.lineTo(seg4[sj * 2], seg4[sj * 2 + 1])
            val pm = PathMeasure(linePath, false)
            val total = pm.length
            if (total <= 1f) { pIdx++; continue }

            // ① 贴纤维采样（无抖动）
            for (k in 0..steps) {
                pm.getPosTan(total * k / steps, pos, null)
                pulsePts[k * 2] = pos[0]
                pulsePts[k * 2 + 1] = pos[1]
            }

            val ph = (((now - startAt) % 3400L) / 3400f + pIdx * 0.37f) % 1f
            val fade = sin(ph * Math.PI.toFloat())
            val hi = (ph * steps).toInt().coerceIn(0, steps)
            // v8.19g296cg125（用户 11-30「根本不像电流像一个虫子」「还是看不见电流」）：
            //  旧版是"6 格短光团 + 10dp 大光斑"，在线上爬当然像虫。
            //  现在改成 **13 格（半条路径）的长光扫过**，分 4 段从尾巴 3% 亮度递进到头部 20%，
            //  线宽 1~2dp，头部只留 1dp 小结（不再有大光斑）——一道细光沿神经纤维扫过去。
            val ti = (hi - 13).coerceAtLeast(0)
            if (hi > ti && fade > 0.02f) {
                // 整段底光
                strokeBand(canvas, pulsePts, ti, hi, 4.6f * d, 0.032f * fade, 150, 212, 255)
                // 递进亮段（尾淡头亮）
                val bands = 4
                for (bk in 0 until bands) {
                    val f0 = ti + ((hi - ti) * bk) / bands
                    val f1 = ti + ((hi - ti) * (bk + 1)) / bands
                    val k = (bk + 1) / bands.toFloat()
                    strokeBand(canvas, pulsePts, f0, f1,
                        (2.0f - 0.9f * k) * d,
                        (0.030f + 0.150f * k * k) * fade,
                        205, 238, 255)
                }
                // 头部白亮收口（细，不鼓）
                val h2 = (hi - 2).coerceAtLeast(ti)
                strokeBand(canvas, pulsePts, h2, hi, 1.7f * d, 0.24f * fade, 232, 246, 255)
                strokeBand(canvas, pulsePts, h2, hi, 0.80f * d, 0.50f * fade, 255, 255, 255)
                // 头部小光点（3dp 柔光 + 1dp 白点，替代原来的大光团）
                val hx = pulsePts[hi * 2]; val hy = pulsePts[hi * 2 + 1]
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((60 * fade).toInt().coerceIn(0, 60), 200, 236, 255)
                canvas.drawCircle(hx, hy, 3.0f * d, paint)
                paint.color = Color.argb((165 * fade).toInt().coerceIn(0, 165), 255, 255, 255)
                canvas.drawCircle(hx, hy, 1.0f * d, paint)
                paint.style = Paint.Style.STROKE
            }
            pIdx++
        }

        // 胞体 + 标签
        //
        // v8.19g296cg124（用户 11-30 截图里「大号」和「小易」叠成「大号小易」）：
        //  标签先统一排位置再画——近的节点优先占位，重叠就上移/下移，三处都占不到就**不画**
        //  （宁可少一个名字，也不要两个名字糊在一起）。
        labelY.clear()
        run {
            val rects = ArrayList<android.graphics.RectF>(nodes.size)
            val order = nodes.indices
                .filter { nodes[it].kind != MemoryGraph.KIND_MEMORY || it == selected }
                .sortedBy { pd[it] }                    // pd 小 = 近 → 先占位
            for (li in order) {
                val n = nodes[li]
                val lp = if (n.kind == MemoryGraph.KIND_CENTER) centerLabelPaint else labelPaint
                val tw = lp.measureText(n.label)
                val th = lp.textSize * 1.02f
                val bR = when (n.kind) {
                    MemoryGraph.KIND_CENTER -> 6.5f * d
                    MemoryGraph.KIND_PERSON -> 4.2f * d
                    else -> 2.6f * d
                }
                val cands = floatArrayOf(
                    py[li] - bR - 10f * d,
                    py[li] - bR - 23f * d,
                    py[li] + bR + 15f * d
                )
                for (ly in cands) {
                    val rc = android.graphics.RectF(
                        px[li] - tw / 2f - 2f * d, ly - th,
                        px[li] + tw / 2f + 2f * d, ly + 3f * d
                    )
                    var hit = false
                    for (o in rects) if (android.graphics.RectF.intersects(o, rc)) { hit = true; break }
                    if (!hit) { rects.add(rc); labelY[li] = ly; break }
                }
            }
        }

        val nodeOrder = nodes.indices.sortedByDescending { pd[it] }
        for (i in nodeOrder) {
            val n = nodes[i]
            val near = 1f - pd[i]
            // 入场：节点按索引依次点亮（远→近不会，因为按索引与深度无关，观感是"逐个苏醒"）
            val appear = ((et - 0.20f - i * 0.020f) / 0.26f).coerceIn(0f, 1f)
            if (appear <= 0.01f) continue
            val depthA = (0.30f + 0.70f * Math.pow(near.toDouble(), 1.25).toFloat()) * appear
            val breath = 1f + 0.06f * sin(now / 720f + i * 1.9f) +
                0.03f * sin(now / 1330f + i * 2.7f) + 0.015f * sin(now / 2370f + i * 0.7f)
            val win = dischargeWin(i, now)
            val baseR = when (n.kind) {
                MemoryGraph.KIND_CENTER -> 5.0f * d
                MemoryGraph.KIND_PERSON -> 3.4f * d
                else -> 1.9f * d
            } * breath * (1f + win * 0.26f)
            val ret = n.retention
            val glowR = baseR * (5.6f + 3.2f * ret) * (1f + 0.07f * sin(now / 700f + i)) * (1f + win * 0.55f)
            val ga = (((0.30f + 0.60f * ret) * depthA + win * 0.15f) * 255).toInt().coerceIn(10, 252)
            paint.style = Paint.Style.FILL
            paint.shader = null
            // 预渲染辉光位图（不再每帧建 RadialGradient）
            glowRect.set(px[i] - glowR, py[i] - glowR, px[i] + glowR, py[i] + glowR)
            paint.alpha = ga
            canvas.drawBitmap(glowFor(n.color), null, glowRect, paint)
            paint.alpha = 255
            val ca = ((0.68f + 0.32f * ret) * depthA * 255).toInt().coerceIn(50, 255)
            paint.color = Color.argb(ca,
                min(255, Color.red(n.color) + 110),
                min(255, Color.green(n.color) + 110),
                min(255, Color.blue(n.color) + 110))
            canvas.drawCircle(px[i], py[i], baseR, paint)
            paint.color = Color.argb((245 * depthA).toInt(), 255, 255, 255)
            canvas.drawCircle(px[i], py[i], baseR * 0.34f, paint)

            // v8.19g296cg120：**放电特效**压到点缀级——一圈淡扩散环 + 轻微白闪
            val dt = dischargeT(i, now)
            if (dt >= 0f) {
                paint.style = Paint.Style.STROKE
                val tt = dt
                if (tt > 0f && tt < 1f) {
                    paint.strokeWidth = (1.6f - 1.0f * tt) * d
                    paint.color = Color.argb(
                        ((1f - tt) * (1f - tt) * 70f * depthA).toInt().coerceIn(0, 70), 185, 238, 255)
                    canvas.drawCircle(px[i], py[i], baseR * 1.4f + tt * baseR * 6.5f, paint)
                }
                paint.style = Paint.Style.FILL
                if (dt < 0.28f) {
                    val a = 1f - dt / 0.28f
                    paint.color = Color.argb((a * 110 * depthA).toInt().coerceIn(0, 110), 255, 255, 255)
                    canvas.drawCircle(px[i], py[i], baseR * (0.35f + a * 0.35f), paint)
                }
            }

            if (n.kind == MemoryGraph.KIND_CENTER) {
                // v8.19g296cg118：中心只留一圈细脉冲环（旧版三层环像"靶心圆点"，
                //  用户要神经元感 → 让树突主导形态）
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f * d
                paint.color = Color.argb((115 * depthA).toInt(), 150, 232, 255)
                canvas.drawCircle(px[i], py[i], baseR * 2.4f + 3.5f * d * sin(now / 900f), paint)
                // v8.19g296cg127：**开场冲击波**——两圈光从中心扩散到屏幕边缘（入场专用）
                if (et < 0.45f) {
                    for (k in 0..1) {
                        val tt = (et - k * 0.10f) / 0.42f
                        if (tt <= 0f || tt >= 1f) continue
                        paint.strokeWidth = (3.4f - 2.6f * tt) * d
                        paint.color = Color.argb(
                            ((1f - tt) * (1f - tt) * 165f).toInt().coerceIn(0, 165), 175, 232, 255)
                        canvas.drawCircle(px[i], py[i], min(w, h) * 0.92f * tt, paint)
                    }
                }
                paint.style = Paint.Style.FILL
            }

            val showLabel = n.kind == MemoryGraph.KIND_CENTER ||
                n.kind == MemoryGraph.KIND_PERSON || i == selected
            val ly = labelY[i]
            if (showLabel && ly != null) {
                // v8.19g296cg134（用户 11-30「我要的是从看不见到出现，而不是黑到白」）：
                //  **纯透明度淡入 + 轻微上浮**——颜色始终是白的。
                // v8.19g296cg135：raw → **easeOut**，让它很快到高亮度，
                //  中间"半透明灰白"的过渡态压到最短（用户对这段非常敏感）。
                val raw = ((et - 0.58f - i * 0.014f) / 0.34f).coerceIn(0f, 1f)
                val la = 1f - (1f - raw) * (1f - raw)
                if (la > 0.005f) {
                    // v8.19g296cg135：淡入未完成时**不用带阴影的画笔**——
                    //  黑色阴影层不随 alpha 变淡，会在深色背景上先显形，就是"纯黑的名字"。
                    val fading = la < 0.999f
                    val lp = when {
                        n.kind == MemoryGraph.KIND_CENTER ->
                            if (fading) centerLabelFadePaint else centerLabelPaint
                        else -> if (fading) labelFadePaint else labelPaint
                    }
                    lp.color = Color.WHITE
                    lp.alpha = ((0.52f + 0.48f * near) * 255 * la *
                        (if (ret < 0.35f) 0.62f else 1f)).toInt().coerceIn(0, 255)
                    // 出现时从下方 5dp 浮上来（越早越靠下）
                    val rise = (1f - la) * 5f * d
                    canvas.drawText(n.label, px[i], ly + rise, lp)
                }
            }

            if (i == selected) {
                paint.style = Paint.Style.STROKE
                for (k in 0..1) {
                    val ph = ((now / 1100f) + k * 0.5f) % 1f
                    paint.strokeWidth = 1.6f * d
                    paint.color = Color.argb(((1f - ph) * 225).toInt().coerceIn(0, 225), 185, 238, 255)
                    canvas.drawCircle(px[i], py[i], baseR * 1.8f + ph * 34f * d, paint)
                }
                paint.style = Paint.Style.FILL
            }
        }

        // v8.19g296cg130（用户 11-30「进入界面的动画也要有高级感」）：
        //  入场前 55% 用**黑幕淡出**——画面从全黑渐亮，配合放大与节点逐个点亮，
        //  比"啪一下出现"高级得多。
        if (et < 0.55f) {
            val fade = (et / 0.55f).coerceIn(0f, 1f)
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = Color.argb(((1f - fade) * (1f - fade) * 248f).toInt().coerceIn(0, 248), 2, 4, 10)
            canvas.drawRect(0f, 0f, w, h, paint)
        }
    }

    // —— 手势 ——
    private var lastX = 0f; private var lastY = 0f
    private var downX = 0f; private var downY = 0f
    private var downT = 0L
    private var dragging = false
    private var lastPinch = 0f
    /** v8.19g296cg130：旋转惯性（松手后继续转，指数衰减） */
    private var flingVX = 0f
    private var flingVY = 0f
    private var vt: android.view.VelocityTracker? = null

    private fun spacing(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        return hypot((e.getX(0) - e.getX(1)).toDouble(), (e.getY(0) - e.getY(1)).toDouble()).toFloat()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        if (vt == null) vt = android.view.VelocityTracker.obtain()
        vt?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y; downX = e.x; downY = e.y
                downT = SystemClock.uptimeMillis(); dragging = false; userTouched = true
                lastPinch = 0f
                flingVX = 0f; flingVY = 0f          // 按下立即停惯性
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                dragging = true
                lastPinch = spacing(e)
                flingVX = 0f; flingVY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    val sp0 = spacing(e)
                    if (lastPinch > 1f && sp0 > 1f) {
                        dist = (dist * (lastPinch / sp0)).coerceIn(1.2f, 16f)
                    }
                    lastPinch = sp0
                    invalidate()
                } else if (e.pointerCount == 1) {
                    val dx = e.x - lastX; val dy = e.y - lastY
                    if (hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > 8) dragging = true
                    if (dragging) {
                        yaw += dx * 0.0075f
                        // v8.19g296cg149（用户 22:36「上下滑动是反的」）：pitch 增大时前方内容上移，
                        //  原来 += 会变成"手指往下拖、画面往上跑" → 改成减号，内容跟着手指走。
                        pitch = (pitch - dy * 0.006f).coerceIn(-1.2f, 1.2f)
                        lastX = e.x; lastY = e.y
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // v8.19g296cg130（用户 11-30「双指松手一瞬间会突然挪动摄像头」）：
                //  两根手指不可能同时抬起，剩下的那根在下一帧 MOVE 时 lastX/lastY 还是**双指时**的旧值
                //  → dx/dy 一次跳几十像素 → 相机瞬移。这里把 lastX/lastY 重置为**剩余手指的当前位置**。
                lastPinch = 0f
                val remain = if (e.actionIndex == 0) 1 else 0
                if (remain < e.pointerCount) {
                    lastX = e.getX(remain)
                    lastY = e.getY(remain)
                }
                dragging = false
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging && SystemClock.uptimeMillis() - downT < 400) {
                    pick(e.x, e.y)
                } else if (dragging) {
                    // v8.19g296cg130：松手惯性（像素/秒 → 每帧弧度，指数衰减）
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    val vy = vt?.yVelocity ?: 0f
                    if (abs(vx) > 80f) flingVX = vx * 0.000042f
                    if (abs(vy) > 80f) flingVY = vy * 0.000034f
                }
                userTouched = false
                lastPinch = 0f
                vt?.recycle(); vt = null
            }
            MotionEvent.ACTION_CANCEL -> {
                userTouched = false; lastPinch = 0f
                flingVX = 0f; flingVY = 0f
                vt?.recycle(); vt = null
            }
        }
        return true
    }

    private fun pick(x: Float, y: Float) {
        var best = -1
        var bestD = 46f * resources.displayMetrics.density
        for (i in px.indices) {
            val dd = hypot((px[i] - x).toDouble(), (py[i] - y).toDouble()).toFloat()
            if (dd < bestD) { bestD = dd; best = i }
        }
        selected = best
        val n = nodes.getOrNull(best)
        if (n != null) {
            flyTo(n.x, n.y, n.z, if (n.kind == MemoryGraph.KIND_MEMORY) 2.4f else 2.9f)
        } else {
            flyTo(0f, 0f, 0f, BASE_DIST)
        }
        onSelect?.invoke(best)
        invalidate()
    }

    /**
     * v8.19g296cg136（用户 11-30「这个界面帧率是多少，感觉稍微有点卡，希望自适应跑 120/90」）：
     *
     * 原来是 `postDelayed(frameTick, 33)` —— **33ms 是在绘制完成之后额外等待的**，
     * 真实帧率 = 1 / (绘制耗时 + 33ms)，绘制 20ms 时只有 ~19fps。这就是卡顿根因。
     *
     * 现在改用 **Choreographer** 跟随屏幕刷新率：60Hz 跑 60fps、90Hz 跑 90fps、120Hz 跑 120fps，
     * 由系统 vsync 驱动（不再人为 sleep）。同时按每 40 帧统计实际帧间隔写 logcat（GalaxyFps），
     * 便于确认到底跑到了多少帧。
     */
    private var fpsLastNanos = 0L
    private var fpsSumNs = 0L
    private var fpsCount = 0

    private val frameCb = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (fpsLastNanos > 0L) {
                fpsSumNs += frameTimeNanos - fpsLastNanos
                fpsCount++
                if (fpsCount >= 40) {
                    val avgMs = fpsSumNs / fpsCount / 1_000_000f
                    android.util.Log.i("GalaxyFps",
                        "avg frame=%.1fms → %.0f fps".format(avgMs, if (avgMs > 0f) 1000f / avgMs else 0f))
                    fpsSumNs = 0L
                    fpsCount = 0
                }
            }
            fpsLastNanos = frameTimeNanos
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Choreographer.getInstance().removeFrameCallback(frameCb)
        fpsLastNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCb)
    }

    /** v8.19g296cg132：窗口不可见时停掉重绘循环（后台不再空转，减少异常面） */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        Choreographer.getInstance().removeFrameCallback(frameCb)
        if (visibility == View.VISIBLE) {
            fpsLastNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCb)
        }
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(frameCb)
        super.onDetachedFromWindow()
    }
}
