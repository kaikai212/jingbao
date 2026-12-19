package com.skyai.assistant.net

import android.graphics.Bitmap
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * 「目标定位器」—— 用**当前生效的视觉模型**在画面里找一个"用语言描述的东西"。
 *
 * 为什么要有它（用户 2026-12-07：不再标注、不再训练）：
 *   光遇里没见过的目标会一直出现（椅子、大树、摆件……），
 *   每来一个新目标就标一次数据、训一次模型，等于把问题转嫁给用户。
 *   而"找东西"本来就能用语言描述 —— 交给视觉模型即可，零训练、零标注。
 *
 * 精度路线（2026-12-15 模拟器实测重跑，结论有更新）：
 *   · 直接要归一化坐标：**不稳定** —— 同一张图两次，一次给 38×43（准），一次给 613×333（整屏草地）
 *   · 两轮（整图 + 裁出来放大）：对中等目标是好的，但小目标仍会漂
 *   · **两级九宫格（3×3 → 再 3×3）**：3/3 选中同一格，框位置误差 ≤2px，1.0~1.6s → 稳定
 *   → 所以现在的策略：**先直接要坐标，框不合理（>50% 屏）就自动退九宫格**，保证一定有框。
 *
 * 另外两条实测踩坑，都已写进实现：
 *   ① **必须裁掉 UI 再问**：顶部能量条/左上角悬浮图标旁有红点，模型会把 UI 当目标，
 *      人就会一直朝屏幕顶端走。→ [cropPlay]
 *   ② 思考模式必须关到底：`reasoning_effort=low` 实测仍要 2.3~2.8s，
 *      改成 **none** 后 0.33~0.70s（同一次请求，内容质量不变）。→ [applyNoThinking]
 *
 * 每轮 ~0.3~0.7s；只在"选择/收敛"时调，不是每帧。纯文本模型（无视觉）直接返回 null。
 */
object VisionLocator {

    data class Hit(
        val found: Boolean,
        val l: Float, val t: Float, val r: Float, val b: Float,   // 归一化 0..1
        val ms: Long,
        val raw: String
    ) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
        val w: Float get() = r - l
        val h: Float get() = b - t
    }

    private const val ASK_W = 512          // 发出去的图宽（越小越快越稳）
    private const val REFINE_PAD = 0.6f    // 二轮外扩比例
    private const val TIMEOUT_MS = 6000

    /** 送模型前裁掉的 UI 边（与 ColorTracker 一致；比例来自实测截图） */
    private const val PLAY_L = 0.08f
    private const val PLAY_T = 0.13f
    private const val PLAY_R = 0.92f
    private const val PLAY_B = 0.94f

    @Volatile private var inFlight = false
    @Volatile private var disabledUntil = 0L
    @Volatile private var fails = 0
    private val pending = AtomicReference<Hit?>(null)

    fun poll(): Hit? = pending.getAndSet(null)

    fun reset() {
        pending.set(null)
        fails = 0
    }

    fun available(): Boolean =
        Config.visionCapable && System.currentTimeMillis() >= disabledUntil

    /**
     * 两轮定位 + 九宫格兜底。**必须后台线程调用**（阻塞 HTTP）。
     * @param bmp  当前截图
     * @param what 中文描述，如"木椅子"、"蜡烛"、"一扇发光的门"
     */
    fun locate(bmp: Bitmap, what: String) {
        if (inFlight || !available()) return
        inFlight = true
        try {
            val t0 = System.currentTimeMillis()
            val play = cropPlay(bmp)               // ① 先裁掉 UI 再问
            val full = scaleTo(play, ASK_W)

            // ② 第一轮：直接要坐标
            var r1 = askOnce(encodeJpeg(full, 88), what)?.let { boxFromThousand(it) }
            var viaGrid = false
            if (r1 == null || !sane(r1)) {
                // ③ 兜底：两级九宫格（稳定但要两次请求）
                val g = gridLocate(full, what)
                if (g != null) { r1 = g; viaGrid = true }
            }
            if (r1 == null) {
                fail("没拿到框（直接问与九宫格都没成）")
                return
            }

            // ④ 二轮细化（九宫格命中后同样细化一次，把框收紧到目标本体）
            var fin = r1
            val padW = r1.w * REFINE_PAD
            val padH = r1.h * REFINE_PAD
            val cx1 = (r1.l - padW).coerceIn(0f, 1f)
            val cy1 = (r1.t - padH).coerceIn(0f, 1f)
            val cx2 = (r1.r + padW).coerceIn(0f, 1f)
            val cy2 = (r1.b + padH).coerceIn(0f, 1f)
            val px = (cx1 * full.width).toInt().coerceIn(0, full.width - 1)
            val py = (cy1 * full.height).toInt().coerceIn(0, full.height - 1)
            val pw = ((cx2 - cx1) * full.width).toInt().coerceAtLeast(8)
            val ph = ((cy2 - cy1) * full.height).toInt().coerceAtLeast(8)
            val crop = Bitmap.createBitmap(
                full, px, py,
                pw.coerceAtMost(full.width - px),
                ph.coerceAtMost(full.height - py)
            )
            val big = scaleTo(crop, ASK_W)
            val r2 = askOnce(encodeJpeg(big, 90), what)?.let { boxFromThousand(it) }
            if (r2 != null) {
                val cand = Hit(
                    true,
                    cx1 + r2.l * (cx2 - cx1),
                    cy1 + r2.t * (cy2 - cy1),
                    cx1 + r2.r * (cx2 - cx1),
                    cy1 + r2.b * (cy2 - cy1),
                    0, ""
                )
                // 细化结果必须仍在第一轮框附近，否则说明模型跑偏了，保留第一轮
                if (overlap(cand, r1) > 0.25f) fin = cand
            }

            // ⑤ 映射回全图（把裁掉的 UI 边加回去）
            val out = Hit(
                true,
                PLAY_L + fin.l * (PLAY_R - PLAY_L),
                PLAY_T + fin.t * (PLAY_B - PLAY_T),
                PLAY_L + fin.r * (PLAY_R - PLAY_L),
                PLAY_T + fin.b * (PLAY_B - PLAY_T),
                System.currentTimeMillis() - t0,
                if (viaGrid) "grid" else "direct${if (fin !== r1) "+refine" else ""}"
            )
            pending.set(out)
            fails = 0
            Logx.ai(" 定位器：找【$what】→ 中心(${(out.cx * 100).toInt()}%,${(out.cy * 100).toInt()}%) " +
                    "宽${(out.w * 100).toInt()}% 高${(out.h * 100).toInt()}% " +
                    "｜${out.ms}ms｜${out.raw}")
        } catch (e: Throwable) {
            fail(e.message?.take(50) ?: "异常")
        } finally {
            inFlight = false
        }
    }

    /** 框是否合理：太大会把草地当目标（实测出现过 613×333 的整屏框） */
    private fun sane(h: Hit): Boolean = h.w in 0.005f..0.50f && h.h in 0.005f..0.50f

    private fun overlap(a: Hit, b: Hit): Float {
        val il = maxOf(a.l, b.l); val it = maxOf(a.t, b.t)
        val ir = minOf(a.r, b.r); val ib = minOf(a.b, b.b)
        if (ir <= il || ib <= it) return 0f
        val inter = (ir - il) * (ib - it)
        val ua = a.w * a.h + b.w * b.h - inter
        return if (ua <= 0f) 0f else inter / ua
    }

    private fun fail(why: String) {
        fails += 1
        if (fails >= 3) {
            disabledUntil = System.currentTimeMillis() + 5 * 60_000L
            fails = 0
            Logx.err("定位器：连续失败，暂停 5 分钟（不影响其它功能）")
        }
        Logx.i(" 定位器：$why")
    }

    /**
     * 两级九宫格：整图 3×3 选格 → 裁该格再 3×3 → 返回该格矩形（归一化）。
     * 实测 3/3 命中同一格、误差 ≤2px、1.0~1.6s。框尺寸天然是格子大小（不会过大过小）。
     */
    private fun gridLocate(full: Bitmap, what: String): Hit? {
        val c1 = askCell(encodeJpeg(drawGrid(full), 88), what) ?: return null
        val r1 = (c1 - 1) / 3; val c1c = (c1 - 1) % 3
        val x1 = c1c / 3f; val y1 = r1 / 3f
        val cw = 1f / 3f
        val pad = cw * 0.2f
        val l = (x1 - pad).coerceIn(0f, 1f)
        val t = (y1 - pad).coerceIn(0f, 1f)
        val r = (x1 + cw + pad).coerceIn(0f, 1f)
        val b = (y1 + cw + pad).coerceIn(0f, 1f)
        val px = (l * full.width).toInt(); val py = (t * full.height).toInt()
        val pw = ((r - l) * full.width).toInt().coerceAtLeast(16)
        val ph = ((b - t) * full.height).toInt().coerceAtLeast(16)
        val crop = Bitmap.createBitmap(full, px, py,
            pw.coerceAtMost(full.width - px), ph.coerceAtMost(full.height - py))
        val c2 = askCell(encodeJpeg(drawGrid(crop), 90), what) ?: return null
        val r2 = (c2 - 1) / 3; val c2c = (c2 - 1) % 3
        val fl = l + (r - l) * (c2c / 3f)
        val ft = t + (b - t) * (r2 / 3f)
        val fr = fl + (r - l) / 3f
        val fb = ft + (b - t) / 3f
        return Hit(true, fl, ft, fr, fb, 0, "grid$c1/$c2")
    }

    /** 在图上画 3×3 白线并标 1..9，然后问"第几格" */
    private fun drawGrid(src: Bitmap): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = android.graphics.Canvas(bmp)
        val p = android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE; strokeWidth = 2f
            textSize = bmp.height * 0.06f; isAntiAlias = true
        }
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        for (i in 1..2) {
            c.drawLine(w * i / 3f, 0f, w * i / 3f, h, p)
            c.drawLine(0f, h * i / 3f, w, h * i / 3f, p)
        }
        var idx = 1
        for (r in 0..2) for (cc in 0..2) {
            c.drawText("$idx", w * cc / 3f + 6f, h * r / 3f + p.textSize, p)
            idx++
        }
        return bmp
    }

    private fun askCell(jpeg: ByteArray, what: String): Int? {
        val nums = ask(encodeBase64(jpeg), "画面被分成 3x3 九格，格子有编号 1-9。找【$what】在第几格？" +
                "只输出一个数字，找不到输出 0。", 8) ?: return null
        val m = Regex("[1-9]").find(nums) ?: return null
        return m.value.toInt()
    }

    /** 问一次坐标，返回模型原文；返回 null 表示"没有" */
    private fun askOnce(jpeg: ByteArray, what: String): String? =
        ask(encodeBase64(jpeg),
            "找【$what】，输出它的框 x1,y1,x2,y2（0~1000，左上角到右下角）。找不到只输出：无", 24)
            ?.takeIf { !it.contains("无") }

    /** 通用一问（复用当前生效模型的视觉能力；不写死任何厂商） */
    private fun ask(b64: String, userText: String, maxTok: Int): String? {
        val url = DeepSeekClient.llmBase().trimEnd('/') + "/chat/completions"
        val model = DeepSeekClient.llmModel(false)

        val sys = """
            你在看一张游戏截图。截图坐标：x 从 0（最左）到 1000（最右），y 从 0（最上）到 1000（最下）。
            只按要求输出，不要解释、不要单位、不要多余文字。
        """.trimIndent()

        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", userText))
            .put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")))

        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", sys))
                .put(JSONObject().put("role", "user").put("content", content)))
            .put("max_tokens", maxTok)
            .put("temperature", 0.0)
            .put("stream", false)
        applyNoThinking(body, model)
        return try {
            val resp = Http.postJson(url, body.toString(), DeepSeekClient.llmKey(), readTimeout = TIMEOUT_MS)
            JSONObject(resp).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message")
                .optString("content").trim().ifBlank { null }
        } catch (e: Throwable) {
            Logx.i(" 定位器：请求失败 ${e.message?.take(40)}")
            null
        }
    }

    /** 关掉思考（实测：low 仍 2.3~2.8s，none 才 0.33~0.70s）。按各家参数名分别下发。 */
    private fun applyNoThinking(body: JSONObject, model: String) {
        DeepSeekClient.applyOpenAIReasoningCompat(body, DeepSeekClient.llmBase(), model)
        when (Config.thinkingMode(DeepSeekClient.llmBase(), model)) {
            Config.ThinkingMode.THINKING_OBJ ->
                body.put("thinking", JSONObject().put("type", "disabled"))
            Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
            Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "none")
            Config.ThinkingMode.NONE -> {
                // 未知/自定义模型：把常见的两种写法都带上，多余的字段服务端会忽略
                body.put("reasoning_effort", "none")
            }
        }
    }

    /** 裁掉 UI 边，只留游玩区（截图上屏后坐标会映射回去） */
    private fun cropPlay(src: Bitmap): Bitmap {
        val l = (PLAY_L * src.width).toInt().coerceIn(0, src.width - 8)
        val t = (PLAY_T * src.height).toInt().coerceIn(0, src.height - 8)
        val r = (PLAY_R * src.width).toInt().coerceIn(l + 8, src.width)
        val b = (PLAY_B * src.height).toInt().coerceIn(t + 8, src.height)
        return Bitmap.createBitmap(src, l, t, r - l, b - t)
    }

    /** "345,285,465,525" → 归一化框（含容错：顺序颠倒、越界） */
    private fun boxFromThousand(raw: String): Hit? {
        val nums = Regex("-?\\d+\\.?\\d*").findAll(raw).map { it.value.toFloat() }.toList()
        if (nums.size < 4) return null
        var x1 = nums[0]; var y1 = nums[1]; var x2 = nums[2]; var y2 = nums[3]
        if (x2 < x1) { val t = x1; x1 = x2; x2 = t }
        if (y2 < y1) { val t = y1; y1 = y2; y2 = t }
        val l = (x1 / 1000f).coerceIn(0f, 1f)
        val t = (y1 / 1000f).coerceIn(0f, 1f)
        val r = (x2 / 1000f).coerceIn(0f, 1f)
        val b = (y2 / 1000f).coerceIn(0f, 1f)
        if (r - l < 0.01f || b - t < 0.01f) return null
        return Hit(true, l, t, r, b, 0, raw.take(40))
    }

    private fun scaleTo(src: Bitmap, w: Int): Bitmap {
        if (src.width <= w) return src
        val h = (src.height.toFloat() * w / src.width).toInt().coerceAtLeast(8)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun encodeJpeg(bmp: Bitmap, q: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)
        return bos.toByteArray()
    }

    private fun encodeBase64(jpeg: ByteArray): String =
        android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
}
