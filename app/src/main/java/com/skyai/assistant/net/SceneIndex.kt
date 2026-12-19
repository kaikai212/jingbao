package com.skyai.assistant.net

import android.graphics.Bitmap
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * 「画面索引」——空闲时持续问视觉模型"这屏有什么可以点的/可以去的"，缓存下来。
 *
 * 用户 2026-12-07：
 *   "你空的时候就要一直分析画面，假如有人说你点一下这个，你也可以尝试点击"
 *
 * 为什么不每次现场问：
 *   现场问要 1s，而人说"点一下这个"时往往已经指了 1 秒，慢了就错过时机。
 *   空闲时先建索引，等指令来了直接查表 → 0 延迟。
 *
 * 频率：**只有空闲（没有任务在跑）+ 智能操控开着**才扫，5 秒一次；
 *   屏幕在打字/发送时不扫（画面被键盘挡住，扫了也是废的）。
 *
 * 输出：最多 4 条 `名字|x1,y1,x2,y2`（0~1000），缓存 12 秒后失效。
 */
object SceneIndex {

    data class Item(val name: String, val l: Float, val t: Float, val r: Float, val b: Float, val at: Long) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
    }

    private const val SCAN_GAP_MS = 5_000L
    private const val TTL_MS = 12_000L
    private const val ASK_W = 448

    @Volatile private var lastScan = 0L
    @Volatile private var inFlight = false
    @Volatile private var disabledUntil = 0L
    @Volatile private var fails = 0
    private val pending = AtomicReference<List<Item>>(emptyList())
    @Volatile private var cache: List<Item> = emptyList()

    fun items(): List<Item> {
        val now = System.currentTimeMillis()
        cache = cache.filter { now - it.at < TTL_MS }
        return cache
    }

    fun available(): Boolean =
        Config.visionCapable && System.currentTimeMillis() >= disabledUntil

    /** 该不该扫这一帧 */
    fun shouldScan(now: Long, idle: Boolean): Boolean =
        idle && available() && !inFlight && now - lastScan > SCAN_GAP_MS

    /** 扫一次（**后台线程**） */
    fun scan(bmp: Bitmap) {
        if (inFlight || !available()) return
        inFlight = true
        lastScan = System.currentTimeMillis()
        try {
            val small = if (bmp.width > ASK_W) Bitmap.createScaledBitmap(
                bmp, ASK_W, (bmp.height.toFloat() * ASK_W / bmp.width).toInt(), true
            ) else bmp
            val bos = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            val b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)

            val url = DeepSeekClient.llmBase().trimEnd('/') + "/chat/completions"
            val model = DeepSeekClient.llmModel(false)
            val sys = """
                你在看一张游戏截图。坐标：x 0~1000（左→右），y 0~1000（上→下）。
                列出画面里**人能去点一下 / 走过去互动**的东西，最多 4 个，按重要性排序。
                每行一个，格式：名字|x1,y1,x2,y2
                名字用 2~6 个中文字，要能区分（如"绿色传送门"、"地上的蜡烛"、"右下角跳跃键"）。
                没有就输出：无
                不要解释，不要编号。
            """.trimIndent()
            val content = JSONArray()
                .put(JSONObject().put("type", "text").put("text", "列出可点的东西。"))
                .put(JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")))
            val body = JSONObject()
                .put("model", model)
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", sys))
                    .put(JSONObject().put("role", "user").put("content", content)))
                .put("max_tokens", 120)
                .put("temperature", 0.0)
                .put("stream", false)
            DeepSeekClient.applyOpenAIReasoningCompat(body, DeepSeekClient.llmBase(), model)
            when (Config.thinkingMode(DeepSeekClient.llmBase(), model)) {
                Config.ThinkingMode.THINKING_OBJ ->
                    body.put("thinking", JSONObject().put("type", "disabled"))
                Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
                Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "low")
                Config.ThinkingMode.NONE -> {}
            }
            val resp = Http.postJson(url, body.toString(), DeepSeekClient.llmKey(), readTimeout = 6000)
            val out = JSONObject(resp).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message")
                .optString("content").trim()
            val list = parse(out)
            if (list.isNotEmpty()) {
                cache = list
                Logx.i(" 画面索引：${list.joinToString("、") { it.name }}")
            }
            fails = 0
        } catch (e: Throwable) {
            fails += 1
            if (fails >= 3) {
                disabledUntil = System.currentTimeMillis() + 5 * 60_000L
                fails = 0
                Logx.err("画面索引：连续失败，暂停 5 分钟")
            }
        } finally {
            inFlight = false
        }
    }

    fun parse(raw: String): List<Item> {
        val now = System.currentTimeMillis()
        return raw.lineSequence().mapNotNull { line ->
            val s = line.trim()
            if (s.isBlank() || s.contains("无") && !s.contains("|")) return@mapNotNull null
            val parts = s.split('|')
            if (parts.size < 2) return@mapNotNull null
            val name = parts[0].trim().take(10)
            val nums = Regex("-?\\d+\\.?\\d*").findAll(parts[1]).map { it.value.toFloat() }.toList()
            if (nums.size < 4 || name.isEmpty()) return@mapNotNull null
            var x1 = nums[0]; var y1 = nums[1]; var x2 = nums[2]; var y2 = nums[3]
            if (x2 < x1) { val t = x1; x1 = x2; x2 = t }
            if (y2 < y1) { val t = y1; y1 = y2; y2 = t }
            if (x2 - x1 < 8 || y2 - y1 < 8) return@mapNotNull null
            Item(name, (x1 / 1000f).coerceIn(0f, 1f), (y1 / 1000f).coerceIn(0f, 1f),
                (x2 / 1000f).coerceIn(0f, 1f), (y2 / 1000f).coerceIn(0f, 1f), now)
        }.take(4).toList()
    }

    /** 按描述找最像的一个（简单包含匹配；名字都很短，够用） */
    fun match(hint: String): Item? {
        if (hint.isBlank()) return null
        val h = hint.trim()
        return items().firstOrNull {
            it.name.contains(h) || h.contains(it.name) ||
                it.name.any { c -> h.contains(c) && it.name.length <= 4 }
        }
    }
}
