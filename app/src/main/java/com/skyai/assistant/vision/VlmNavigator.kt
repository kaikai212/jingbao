package com.skyai.assistant.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * VLM 领航员：没门/没目标时问智谱"该往哪走"，取代无脑扇形探路。
 *
 * 实测（PC 端 bench_vlm_speed.py）：384px + max_tokens 32 + 关思考链 = **0.6 秒**。
 * 注意 `thinking:{"type":"disabled"}` 必须带——glm-4.5v 默认吐思考链，
 * 32 个 token 全被思考吃光、正文为空（这个坑踩过两次）。
 *
 * 回答是单个字母：F=前方 L=左前 R=右前 B=后退绕行 J=前方要跳 A=已到达热点。
 *
 * 同时把 (画面, 方向) 存进 files/navdata/，攒够后蒸馏成本地小模型
 * （照抄界面分类器的做法），以后就不用每 3 秒问云端了。
 *
 * 画面来源：AutoEngine 每秒喂一帧到 files/nav_latest.jpg（节流），
 * 本线程读文件而不是自己抓屏，避免和引擎的 MediaProjection 抢帧。
 */
object VlmNavigator {

    private const val API = "https://open.bigmodel.cn/api/paas/v4/chat/completions"
    private const val MODEL = "glm-4.5v"
    private const val IMG_PX = 384
    private const val MAX_TOKENS = 32
    private const val CYCLE_MS = 2500L
    private const val STALE_MS = 9000L          // 方向超过 9s 没刷新就当过期
    private const val SAMPLE_MIN_MS = 5000L     // 蒸馏样本最多 5 秒存一条
    private const val NAVDATA_MAX_FILES = 4000  // 数据目录上限，防止撑爆存储

    private val DIRS = "FLRBJA"

    @Volatile var latest: String? = null
        private set
    @Volatile var latestTs = 0L
        private set
    @Volatile var calls = 0
        private set
    @Volatile var fails = 0
        private set

    @Volatile private var running = false
    private var thread: Thread? = null

    /** 当前领航方向是否可用（没过期）。
     *  PC 辅助模式：如果 files/nav_override.txt 在 8 秒内被写过（电脑通过 run-as 写入），
     *  直接用电脑的决定——电脑的大脑有地图知识和上下文，比单帧 6 选 1 强得多。 */
    fun current(): String? {
        val d = overrideDir()
        if (d != null) return d
        val v = latest ?: return null
        return if (System.currentTimeMillis() - latestTs <= STALE_MS) v else null
    }

    private fun overrideDir(): String? {
        val f = overrideFile ?: return null
        return try {
            if (System.currentTimeMillis() - f.lastModified() <= 8000) {
                f.readText().trim().uppercase().takeIf { it.length == 1 && it in "FLRBJA" }
            } else null
        } catch (_: Exception) { null }
    }

    @Volatile private var overrideFile: File? = null

    fun start(context: Context) {
        if (running) return
        overrideFile = File(context.applicationContext.filesDir, "nav_override.txt")
        if (Config.vKey.isBlank()) {
            Logx.err("VLM 领航未启动：视觉 Key 未填写（设置里那个视觉模型 Key）")
            return
        }
        running = true
        val ctx = context.applicationContext
        thread = Thread {
            Logx.ok("VLM 领航启动：目标「${Config.navGoal}」")
            while (running) {
                try {
                    step(ctx)
                } catch (e: Exception) {
                    fails++
                    Logx.err("领航异常：${e.message}")
                }
                try { Thread.sleep(CYCLE_MS) } catch (_: InterruptedException) { break }
            }
            Logx.ok("VLM 领航停止")
        }.apply { name = "vlm-navigator"; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    /** 领航主循环单步 */
    private fun step(ctx: Context) {
        val f = File(ctx.filesDir, "nav_latest.jpg")
        if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 15_000) {
            Thread.sleep(800)   // 还没有引擎喂数据（可能没在跑图）
            return
        }
        val bytes = f.readBytes()
        val dir = ask(bytes) ?: return
        calls++
        val changed = dir != latest
        latest = dir
        latestTs = System.currentTimeMillis()
        if (changed || calls % 8 == 1) {
            Logx.ai(" 领航：$dir（$calls 次调用）")
        }
        saveSample(ctx, bytes, dir)
    }

    /** 调智谱，返回 F/L/R/B/J/A 或 null */
    private fun ask(jpeg: ByteArray): String? {
        val small = downscale(jpeg) ?: return null
        val b64 = Base64.encodeToString(small, Base64.NO_WRAP)
        val content = JSONArray().apply {
            put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
            })
            put(JSONObject().apply {
                put("type", "text")
                put("text", prompt())
            })
        }
        val body = JSONObject().apply {
            put("model", MODEL)
            put("max_tokens", MAX_TOKENS)
            put("thinking", JSONObject().put("type", "disabled"))   // 关键：不关正文是空的
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", content)
            }))
        }
        val conn = URL(API).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer ${Config.vKey}")
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) {
                fails++
                return null
            }
            val resp = conn.inputStream.bufferedReader().readText()
            val text = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content").trim()
            // 模型偶尔会说一句话再带字母，取第一个出现的合法字母
            Regex("[$DIRS]").find(text.uppercase())?.value
        } catch (e: Exception) {
            fails++
            Logx.err("领航请求失败：${e.message}")
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun prompt(): String =
        "这是《光·遇》游戏画面。目标：${Config.navGoal}\n" +
            "只回答一个字母，不要任何解释：\n" +
            "F=正前方继续走 L=左前方 R=右前方 B=需要后退绕行 J=前方要跳 A=已经到达热点"

    /** API 要小图：缩到 384px 再压成 JPEG，省流量也省时间 */
    private fun downscale(jpeg: ByteArray): ByteArray? = try {
        val src = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        val w = src.width
        val h = src.height
        val s = IMG_PX / maxOf(w, h).toFloat()
        val small = if (s < 1f)
            android.graphics.Bitmap.createScaledBitmap(src, (w * s).toInt(), (h * s).toInt(), true)
        else src
        val out = java.io.ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 80, out)
        if (small !== src) small.recycle()
        src.recycle()
        out.toByteArray()
    } catch (e: Exception) {
        Logx.err("领航缩图失败：${e.message}")
        null
    }

    /** 存蒸馏样本：navdata/时间戳_方向.jpg，超上限就停存（旧数据训练完可手动清） */
    private fun saveSample(ctx: Context, jpeg: ByteArray, dir: String) {
        try {
            val d = File(ctx.filesDir, "navdata")
            if (!d.exists()) d.mkdirs()
            val existing = d.listFiles() ?: return
            if (existing.size >= NAVDATA_MAX_FILES) return
            val newest = existing.maxOfOrNull { it.lastModified() } ?: 0L
            if (System.currentTimeMillis() - newest < SAMPLE_MIN_MS) return
            val ts = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
            File(d, "${ts}_$dir.jpg").writeBytes(jpeg)
        } catch (e: Exception) {
            Logx.err("领航样本保存失败：${e.message}")
        }
    }

    /** 引擎每秒喂一帧（AutoEngine 调，bmp 未 recycle） */
    fun feedFrame(bmp: Bitmap, ctx: Context) {
        try {
            val f = File(ctx.filesDir, "nav_latest.jpg")
            val tmp = File(ctx.filesDir, "nav_latest.tmp.jpg")
            tmp.outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            tmp.renameTo(f)   // 原子替换，读的那边最多拿到旧图，不会拿到半张
        } catch (e: Exception) {
            Logx.err("领航喂数据失败：${e.message}")
        }
    }
}
