package com.skyai.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.StatusHub
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * ???????????????? + ?????
 * ????????? ???? ??????????????????
 * ???????????????????????????????????????
 */
class ScreenshotCalibActivity : AppCompatActivity() {

    private lateinit var ivChat: ImageView
    private lateinit var frameChat: FrameLayout
    private lateinit var tvChatStatus: TextView
    private lateinit var btnSelBubble: TextView
    private lateinit var ivSend: ImageView
    private lateinit var frameSend: FrameLayout
    private lateinit var tvSendStatus: TextView

    private lateinit var markerBubble: TextView
    private lateinit var markerInput: TextView
    private lateinit var markerSend: TextView

    private var chatBitmap: Bitmap? = null
    private var sendBitmap: Bitmap? = null

    private var bubblePct = 0f to 0f
    private var inputPct = 0f to 0f
    private var sendPct = 0f to 0f

    /** ??????????????? */
    private var selectedChatMarker: TextView? = null
    private var dragging: View? = null

    private val pickChat = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { loadChat(it) }
    }
    private val pickSend = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { loadSend(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        // ????? onCreate ??????????? resources ????????
        markerBubble = makeMarker("1", R.drawable.bg_marker_red)
        markerInput = makeMarker("2", R.drawable.bg_marker_blue)
        markerSend = makeMarker("3", R.drawable.bg_marker_green)
        setContentView(R.layout.activity_screenshot_calib)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        ivChat = findViewById(R.id.ivChat)
        frameChat = findViewById(R.id.frameChat)
        tvChatStatus = findViewById(R.id.tvChatStatus)
        btnSelBubble = findViewById(R.id.btnSelBubble)
        ivSend = findViewById(R.id.ivSend)
        frameSend = findViewById(R.id.frameSend)
        tvSendStatus = findViewById(R.id.tvSendStatus)

        findViewById<Button>(R.id.btnPickChat).setOnClickListener { pickChat.launch("image/*") }
        findViewById<Button>(R.id.btnPickSend).setOnClickListener { pickSend.launch("image/*") }
        findViewById<Button>(R.id.btnSaveShot).setOnClickListener { saveCalib() }

        // ??????? View ???????????????
        frameChat.addView(markerBubble, FrameLayout.LayoutParams(dp(22), dp(22)))
        frameSend.addView(markerSend, FrameLayout.LayoutParams(dp(22), dp(22)))

        frameChat.setOnTouchListener(chatTouch)
        frameSend.setOnTouchListener(sendTouch)

        btnSelBubble.setOnClickListener { selectChatMarker(markerBubble) }
        findViewById<TextView>(R.id.btnTut).setOnClickListener { showTutDialog() }
        selectChatMarker(markerBubble)

        // ????????????????????????
        bubblePct = if (Config.shotBubbleX > 0f) Config.shotBubbleX to Config.shotBubbleY else 7f to 97f
        inputPct = if (Config.shotInputX > 0f) Config.shotInputX to Config.shotInputY else 7f to 94f
        sendPct = if (Config.shotSendX > 0f) Config.shotSendX to Config.shotSendY else 90f to 92f

        restoreSaved()
    }

    // ---------------------------------------------------------------- ??

    private fun loadChat(uri: Uri) {
        persistImage(uri, "chat.png")
        val bmp = decodeUri(uri) ?: return
        showChatBitmap(bmp)
    }

    private fun loadSend(uri: Uri) {
        persistImage(uri, "send.png")
        val bmp = decodeUri(uri) ?: return
        showSendBitmap(bmp)
    }

    private fun showChatBitmap(bmp: Bitmap) {
        chatBitmap = bmp
        ivChat.setImageBitmap(bmp)
        frameChat.visibility = View.VISIBLE
        frameChat.post {
            placeAll(frameChat, chatBitmap)
            tvChatStatus.text = "① 气泡已放置，点选标点后在图上点一下或拖动调整"
        }
    }

    private fun showSendBitmap(bmp: Bitmap) {
        sendBitmap = bmp
        ivSend.setImageBitmap(bmp)
        frameSend.visibility = View.VISIBLE
        frameSend.post {
            placeAll(frameSend, sendBitmap)
            tvSendStatus.text = "③ 发送键已放置，点一下或拖动调整"
        }
    }

    private fun restoreSaved() {
        val chatFile = File(filesDir, "shot_calib/chat.png")
        val sendFile = File(filesDir, "shot_calib/send.png")
        if (chatFile.exists()) {
            val bmp = loadBitmapFile(chatFile)
            if (bmp != null) showChatBitmap(bmp)
        }
        if (sendFile.exists()) {
            val bmp = loadBitmapFile(sendFile)
            if (bmp != null) showSendBitmap(bmp)
        }
        if (chatBitmap != null || sendBitmap != null) {
            tvChatStatus.text = "已恢复上次截图，可重新拖动标点调整"
        }
    }

    private fun persistImage(uri: Uri, name: String) {
        try {
            val dir = File(filesDir, "shot_calib").apply { mkdirs() }
            contentResolver.openInputStream(uri)?.use { ins ->
                FileOutputStream(File(dir, name)).use { outs -> ins.copyTo(outs) }
            }
        } catch (e: Exception) {
            Logx.err("保存截图到本地失败：${e.message}")
        }
    }

    private fun loadBitmapFile(file: File): Bitmap? = try {
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        val maxSide = 1600
        val s = if (bmp != null) max(bmp.width, bmp.height) else 0
        if (bmp != null && s > maxSide) {
            val scale = maxSide.toFloat() / s
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        } else bmp
    } catch (e: Exception) {
        Logx.err("读取截图失败：${e.message}")
        null
    }

    private fun decodeUri(uri: Uri): Bitmap? {
        return try {
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                ?: return null
            val maxSide = 1600
            val s = max(bmp.width, bmp.height)
            val afterScale = if (s > maxSide) {
                val scale = maxSide.toFloat() / s
                Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                )
            } else bmp
            // v8.17n：智能裁上下黑边（手机截图带状态栏/导航栏黑边）
            autoCropBlackBars(afterScale)
        } catch (e: Exception) {
            Logx.err("读取截图失败：${e.message}")
            null
        }
    }

    /** 智能裁掉截图上下黑边（手机截图带状态栏/导航栏）。
     *  从上/下逐行抽样检测，连续多行 RGB 均 < 阈值的视为黑边，跳过。
     *  保护：裁剪总量 > 30% 视为异常不裁。 */
    private fun autoCropBlackBars(bmp: Bitmap, blackThresh: Int = 28): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val step = max(1, w / 60)   // 60 列抽样
        fun isBlackRow(y: Int): Boolean {
            var blackCount = 0
            var total = 0
            var x = 0
            while (x < w) {
                val p = bmp.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r < blackThresh && g < blackThresh && b < blackThresh) blackCount++
                total++
                x += step
            }
            return total > 0 && blackCount * 5 >= total * 4   // ≥80% 抽样点黑
        }
        var top = 0
        while (top < h - 4 && isBlackRow(top)) top++
        var bottom = h - 1
        while (bottom > top + 4 && isBlackRow(bottom)) bottom--
        if (top <= 0 && bottom >= h - 1) return bmp           // 没黑边
        if (top >= bottom) return bmp                          // 异常保护
        if (top > h / 3 || (h - bottom) > h / 3) return bmp    // 裁太多异常保护
        Logx.i("智能裁黑边：去顶 ${top}px 去底 ${h - 1 - bottom}px（原 ${w}x${h}）")
        return Bitmap.createBitmap(bmp, 0, top, w, bottom - top + 1)
    }

    // ---------------------------------------------------------------- ??

    private fun makeMarker(num: String, bg: Int): TextView = TextView(this).apply {
        text = num
        setTextColor(Color.WHITE)
        textSize = 10.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setBackgroundResource(bg)
        setShadowLayer(3f, 0f, 0f, Color.argb(160, 0, 0, 0))
    }

    /** ????????????fitCenter??????? */
    private fun imageRect(container: View, bmp: Bitmap): FloatArray {
        val vw = container.width.toFloat()
        val vh = container.height.toFloat()
        val scale = min(vw / bmp.width, vh / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        return floatArrayOf((vw - dw) / 2f, (vh - dh) / 2f, (vw + dw) / 2f, (vh + dh) / 2f)
    }

    private fun placeAll(container: FrameLayout, bmp: Bitmap?) {
        val b = bmp ?: return
        placeMarker(container, markerBubble, bubblePct.first, bubblePct.second, b)
        placeMarker(container, markerSend, sendPct.first, sendPct.second, b)
    }

    private fun placeMarker(
        container: FrameLayout, marker: View, pctX: Float, pctY: Float, bmp: Bitmap
    ) {
        if (marker.parent !== container) return
        val rect = imageRect(container, bmp)
        val cx = rect[0] + pctX / 100f * (rect[2] - rect[0])
        val cy = rect[1] + pctY / 100f * (rect[3] - rect[1])
        val lp = marker.layoutParams as FrameLayout.LayoutParams
        val mw = if (marker.width > 0) marker.width / 2f else dp(11).toFloat()
        val mh = if (marker.height > 0) marker.height / 2f else dp(11).toFloat()
        lp.leftMargin = (cx - mw).toInt()
        lp.topMargin = (cy - mh).toInt()
        marker.layoutParams = lp
    }

    private fun touchToPct(container: View, tx: Float, ty: Float, bmp: Bitmap): Pair<Float, Float> {
        val rect = imageRect(container, bmp)
        val px = ((tx - rect[0]) / (rect[2] - rect[0]) * 100).coerceIn(0f, 100f)
        val py = ((ty - rect[1]) / (rect[3] - rect[1]) * 100).coerceIn(0f, 100f)
        return px to py
    }

    private fun moveMarker(m: View, e: MotionEvent, bmp: Bitmap, container: FrameLayout) {
        val pct = touchToPct(container, e.x, e.y, bmp)
        if (m === markerBubble) bubblePct = pct
        else if (m === markerInput) inputPct = pct
        // v8.17o：气泡/输入框合并为一个点，input 恒等于 bubble
        else sendPct = pct
        placeMarker(container, m, pct.first, pct.second, bmp)
    }

    private val chatTouch = View.OnTouchListener { _, e ->
        val b = chatBitmap ?: return@OnTouchListener true
        val m = selectedChatMarker ?: markerBubble
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = m
                moveMarker(m, e, b, frameChat)
                tvChatStatus.text =
                    if (m === markerBubble) "① 气泡 (${bubblePct.first.toInt()}%, ${bubblePct.second.toInt()}%)"
                    else "② 输入框 (${inputPct.first.toInt()}%, ${inputPct.second.toInt()}%)"
            }
            MotionEvent.ACTION_MOVE -> dragging?.let { moveMarker(it, e, b, frameChat) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = null
        }
        true
    }

    private val sendTouch = View.OnTouchListener { _, e ->
        val b = sendBitmap ?: return@OnTouchListener true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = markerSend
                moveMarker(markerSend, e, b, frameSend)
                tvSendStatus.text = "③ 发送 (${sendPct.first.toInt()}%, ${sendPct.second.toInt()}%)"
            }
            MotionEvent.ACTION_MOVE -> dragging?.let { moveMarker(it, e, b, frameSend) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = null
        }
        true
    }

    private fun selectChatMarker(m: TextView) {
        selectedChatMarker = m
        btnSelBubble.setBackgroundResource(if (m === markerBubble) R.drawable.bg_btn_engine else R.drawable.bg_chip)
        btnSelBubble.setTextColor(if (m === markerBubble) Color.WHITE else Color.rgb(0x8A, 0x95, 0xB0))
    }

    // ---------------------------------------------------------------- ??

    private fun saveCalib() {
        if (chatBitmap == null || sendBitmap == null) {
            toast("请先上传两张截图（①聊天界面 + ②发送键）")
            return
        }
        // v8.17o：气泡/输入框合并为同一个校准点——两个坐标恒等
        inputPct = bubblePct
        Config.shotBubbleX = bubblePct.first
        Config.shotBubbleY = bubblePct.second
        Config.shotInputX = bubblePct.first
        Config.shotInputY = bubblePct.second
        Config.shotSendX = sendPct.first
        Config.shotSendY = sendPct.second
        Config.shotCalibEnabled = true
        StatusHub.notifyUpdate()
        Logx.ok(
            "截图校准已保存：聊天位置(${bubblePct.first.toInt()}%,${bubblePct.second.toInt()}%) " +
                "发送(${sendPct.first.toInt()}%,${sendPct.second.toInt()}%)"
        )
        toast("截图校准已保存并启用 ✓")
        finish()
    }

    /** 点位教程弹窗（v8.17p：鲸宝白底圆角风格，不再是系统黑框） */
    private fun showTutDialog() {
        val scroll = android.widget.ScrollView(this).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(14))
        }
        fun tv(text: String, dim: Boolean = false, title: Boolean = false) = TextView(this).apply {
            this.text = text
            textSize = when { title -> 16f; dim -> 11.5f; else -> 13.5f }
            setTextColor(
                when {
                    title -> 0xFF1A2540.toInt()
                    dim -> 0xFF6B7A99.toInt()
                    else -> 0xFF1A2540.toInt()
                }
            )
            if (title) typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(4))
        }
        fun img(res: Int) = ImageView(this).apply {
            setImageResource(res)
            adjustViewBounds = true
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xFFF4F8FF.toInt())
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        box.addView(tv("① 第一个点：左下角聊天按钮", title = true))
        box.addView(tv("在游戏里截一张能看到左下角聊天按钮的图，标点放在按钮上（点了这个位置就能唤出聊天面板）", dim = true))
        box.addView(img(R.drawable.tut_calib_point1))
        box.addView(tv("② 第二个点：键盘「发送」键", title = true))
        box.addView(tv("再截一张键盘弹出后的图，标点放在右下角中/英「发送」键上", dim = true))
        box.addView(img(R.drawable.tut_calib_point2))
        box.addView(tv("小提示：标点在图上点一下即可放置，拖动可微调；保存后到悬浮窗点「启用截图校准方案」。", dim = true))
        scroll.addView(box)
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
            .setTitle(" 点位教程")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
