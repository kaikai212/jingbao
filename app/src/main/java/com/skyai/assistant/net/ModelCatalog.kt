package com.skyai.assistant.net

import com.skyai.assistant.core.Config
import com.skyai.assistant.core.LlmVendor
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject

/**
 * v8.19g296cg21：**模型清单自查**（用户 2026-11-19 00:22 定案）。
 *
 * 【为什么要它】
 * 页面上那些模型名是**写死的**，会烂：厂商改代、退役旧模型、充值后才解锁旗舰，
 * 用户看到的列表和账号实际能用的不是一回事（自己代码注释里就记过：Kimi 未充值
 * `/models` 只回 k2.6+k2.7-code，不含 k3.1-pro；DeepSeek 也退役过 deepseek-chat）。
 *
 * 【行为（用户要求逐条）】
 *  · **有 Key 才查**：没填 Key 的厂商一律不请求（实测无 Key 全部 401，白跑）。
 *  · **开 App 全查一遍入盘**：`refreshAllAsync()` —— DeepSeek + 每个填过 Key 的预置厂商 + 自定义。
 *  · **不在册就自动改**：当前模型不在返回清单里 → 挑同族最接近的顶上，立即写盘。
 *  · **列表一起换**：抓到的清单入盘，页面下拉直接用盘里的（不是内存，关软件不丢）。
 *  · **全程无痕**：成功/失败/超时都不弹提示，只在日志留一行；查不到就保持原样。
 *
 * 【不做什么】
 *  · 不改 Base URL、不改 Key、不判断连通性（那是「测试」按钮的事）。
 *  · 不碰行为/回复/发送逻辑，纯清单维护。
 *
 * 【写盘格式】SharedPreferences `model_catalog_v1`：
 *   {"DeepSeek":{"base":"https://api.deepseek.com/v1","ts":1730000000000,"ids":["deepseek-flash"]}}
 *   base 不匹配就视为作废（用户换了 Base URL，旧清单不能拿来用）。
 */
object ModelCatalog {

    private const val K_CATALOG = "model_catalog_v1"

    /** DeepSeek 走独立通道，作用域名固定用它，别跟预置厂商混 */
    const val SCOPE_DS = "DeepSeek"

    /** 自定义厂商（Base 用户手填，清单按 base 校验） */
    private const val SCOPE_CUSTOM = "自定义"

    /** 同一家 10 分钟内不重复查（页面反复进出不打接口） */
    private const val MIN_INTERVAL_MS = 10 * 60_000L

    /** 明显不是对话模型的 id 片段 —— 下拉里不该出现（嵌/重排/语音/画图/视频/审核） */
    private val NON_CHAT = listOf(
        "embed", "rerank", "tts", "asr", "whisper", "audio", "speech",
        "cogview", "dall", "sora", "video", "moderation",
        "bge-", "gte-", "stable-diffusion", "-ocr", "ocr-", "image"
    )

    @Volatile private var startedAll = false
    private val lastTry = HashMap<String, Long>()
    private val lock = Any()

    // ------------------------------------------------------------------ 读

    private fun normBase(b: String): String = b.trim().trimEnd('/').lowercase()

    private fun load(): JSONObject = try {
        JSONObject(Config.prefs().getString(K_CATALOG, "{}") ?: "{}")
    } catch (_: Throwable) {
        JSONObject()
    }

    /** 取盘里某家的清单；没有 / base 变了 → null（调用方回落到内置预设） */
    fun modelsFor(scope: String, base: String): List<String>? {
        val o = try { load().optJSONObject(scope) } catch (_: Throwable) { null } ?: return null
        if (normBase(o.optString("base")) != normBase(base)) return null
        val arr = o.optJSONArray("ids") ?: return null
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            // 2026-12-19：盘里旧的缓存（装新版前抓的）也在这里滤掉已退役型号 —— 不用等重抓，装上就消失
            if (s.isNotBlank() && !isRetired(s)) out.add(s)
        }
        return if (out.isEmpty()) null else out
    }

    /** 某家清单里是否包含这个名字（用于判断"当前模型还在不在册"） */
    fun contains(scope: String, base: String, model: String): Boolean =
        modelsFor(scope, base)?.any { it == model } == true

    /** 最近一次抓取时间（0 = 没抓过），给页面/日志用 */
    fun lastSyncTs(scope: String): Long =
        try { load().optJSONObject(scope)?.optLong("ts", 0L) ?: 0L } catch (_: Throwable) { 0L }

    private fun save(scope: String, base: String, ids: List<String>) {
        synchronized(lock) {
            try {
                val root = load()
                val arr = JSONArray()
                ids.forEach { arr.put(it) }
                root.put(scope, JSONObject()
                    .put("base", base.trim().trimEnd('/'))
                    .put("ts", System.currentTimeMillis())
                    .put("ids", arr))
                Config.prefs().edit().putString(K_CATALOG, root.toString()).apply()
            } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------ 抓

    /** 取某家可用的 Key：先按厂商名从 key 簿取；簿里没有、但当前 oBase 正是这家 → 用老的单格 o_key */
    fun keyFor(scope: String, base: String): String {
        val k = Config.oKeyGet(scope)
        if (k.isNotBlank()) return k
        return if (normBase(Config.oBase) == normBase(base)) Config.oKey else ""
    }

    /** 开 App 调一次：有 Key 的全查一遍（后台线程，静默）
     *
     * v8.19g296cg23（用户 01:52「开机时要能把有 key 的都跑一遍，其它模型有 key 也要跑」）：
     *  先把"这次要跑哪几家"列出来打日志，跑完再打一行汇总 —— 否则用户只看到 DeepSeek 一条，
     *  会以为别家没跑（其实是没有 Key）。有 Key 的一家都不落：DeepSeek + 每个预置厂商 + 自定义。 */
    fun refreshAllAsync() {
        synchronized(lock) {
            if (startedAll) return
            startedAll = true
        }
        Thread {
            try {
                val plan = ArrayList<Triple<String, String, String>>()   // (scope, base, key)
                if (Config.dsKey.isNotBlank()) plan.add(Triple(SCOPE_DS, Config.dsBase, Config.dsKey))
                for (v in LlmVendor.PRESETS) {
                    if (v.name == SCOPE_CUSTOM) continue
                    // v8.19g296cg22：**老配置兜底** —— 早期版本只有一格全局 o_key，
                    // key 簿是后来才有的；只看簿会漏掉"已经填了 Key 但簿里没记"的那家。
                    val k = keyFor(v.name, v.base)
                    if (k.isNotBlank()) plan.add(Triple(v.name, v.base, k))
                }
                val cb = Config.oBaseCustom
                if (cb.isNotBlank()) {
                    val ck = keyFor(SCOPE_CUSTOM, cb)
                    if (ck.isNotBlank()) plan.add(Triple(SCOPE_CUSTOM, cb, ck))
                }
                if (plan.isEmpty()) {
                    Logx.i("模型自查：没有填 Key 的厂商，本次跳过（内置清单照常可用）")
                    return@Thread
                }
                Logx.i("模型自查：本次开跑 ${plan.size} 家 —— ${plan.joinToString("、") { it.first }}")
                var ok = 0
                for ((scope, base, key) in plan) {
                    if (fetch(scope, base, key)) ok++
                }
                Logx.i("模型自查：跑完 ${plan.size} 家，成功 $ok，未成功 ${plan.size - ok}（失败不影响使用）")
            } catch (e: Throwable) {
                Logx.i("模型自查：整体跳过（${e.javaClass.simpleName}）")
            }
        }.start()
    }

    /**
     * 页面打开时补查当前这家（DeepSeek + 当前选中的厂商），同样静默。
     * 受 10 分钟节流约束（App 启动时已查过的话这里基本是空跑）。**必须在工作线程调用**
     */
    fun refreshPage(scope: String?, base: String?) {
        try {
            if (Config.dsKey.isNotBlank()) fetch(SCOPE_DS, Config.dsBase, Config.dsKey)
            if (!scope.isNullOrBlank() && !base.isNullOrBlank()) {
                val k = keyFor(scope, base)
                if (k.isNotBlank()) fetch(scope, base, k)
            }
        } catch (_: Throwable) {}
    }

    /**
     * 抓一家并落盘。失败/超时/非 200 一律静默返回 false（用户要求"查成功失败都不弹提示"）。
     * 必须在工作线程调用。
     */
    fun fetch(scope: String, base0: String, key: String): Boolean {
        val base = base0.trim().trimEnd('/')
        if (base.isBlank() || key.isBlank()) return false
        if (!base.startsWith("http", true)) return false
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val last = lastTry[scope] ?: 0L
            if (now - last < MIN_INTERVAL_MS) return false
            lastTry[scope] = now
        }
        val body = try {
            Http.getJson(base + "/models", key, connectTimeout = 6000, readTimeout = 8000)
        } catch (e: Throwable) {
            // 失败只锁 60 秒（用户可能马上就去改 Key）——success 才锁 10 分钟，别把重试也一起锁死
            synchronized(lock) { lastTry[scope] = System.currentTimeMillis() - (MIN_INTERVAL_MS - 60_000L) }
            Logx.i("模型自查：$scope 没查到（${e.message?.take(70) ?: e.javaClass.simpleName}），保持原清单")
            return false
        }
        val raw = parseIds(body)
        if (raw.isEmpty()) {
            synchronized(lock) { lastTry[scope] = System.currentTimeMillis() - (MIN_INTERVAL_MS - 60_000L) }
            Logx.i("模型自查：$scope 返回空清单，忽略这次结果")
            return false
        }
        val chatAll = raw.filter { isChatModel(it) }.ifEmpty { raw }
        // 2026-12-19 用户：已退役型号（Kimi K2 系）不存也不显示；全被滤空时按「没查到」处理，下拉回落内置预设
        val chat = chatAll.filter { !isRetired(it) }
        if (chat.isEmpty()) {
            synchronized(lock) { lastTry[scope] = System.currentTimeMillis() - (MIN_INTERVAL_MS - 60_000L) }
            Logx.i("模型自查：$scope 返回 ${raw.size} 个模型但全是已退役型号，忽略这次结果")
            return false
        }
        save(scope, base, chat)
        // 注意：fixCurrent 的「在册」判断仍用 raw（含退役型号）→ 用户当前若用的正是 k2.6/k2.7-code，
        // 不悄悄改掉他在用的模型（只从下拉里移除）；要换 K3 系得用户自己选。
        val fixed = fixCurrent(scope, base, raw, chat)
        Logx.i("模型自查：$scope 拿到 ${chat.size} 个对话模型（原始 ${raw.size}，已滤退役 ${chatAll.size - chat.size}）" +
            (if (fixed != null) "｜当前模型不在册 → 已自动改为 $fixed" else "｜当前模型在册"))
        return true
    }

    /** 解析 {"data":[{"id":"x"}]} / {"models":[{"name":"x"}]} / ["x"] 三种常见形状 */
    private fun parseIds(body: String): List<String> {
        val out = ArrayList<String>()
        try {
            val t = body.trim()
            if (t.startsWith("[")) {
                val arr = JSONArray(t)
                for (i in 0 until arr.length()) {
                    when (val o = arr.opt(i)) {
                        is JSONObject -> o.optString("id", o.optString("name", "")).let { if (it.isNotBlank()) out.add(it) }
                        is String -> if (o.isNotBlank()) out.add(o)
                    }
                }
            } else {
                val root = JSONObject(t)
                val arr = root.optJSONArray("data") ?: root.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        when (val o = arr.opt(i)) {
                            is JSONObject -> o.optString("id", o.optString("name", ""))
                                .let { if (it.isNotBlank()) out.add(it) }
                            is String -> if (o.isNotBlank()) out.add(o)
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        return out.distinct().sorted()
    }

    private fun isChatModel(id: String): Boolean {
        val s = id.lowercase()
        return NON_CHAT.none { s.contains(it) }
    }

    /** 2026-12-19 用户：厂商官方已标「停止新用户 / 即将下线」的老模型，即使账号 /models 还返回，也别再摆进下拉。
     *  Kimi：K2 全系（kimi-k2.5 / k2.6 / k2.7-code / k2.7-code-highspeed…）官方文档写明「停止新用户，预计 12 月底下线」
     *  → 前缀 kimi-k2 一律过滤（k3/k3.1 不受影响）。 */
    private fun isRetired(id: String): Boolean = isRetiredModel(id)

    /** 公开版：页面判断「当前在用的模型是不是已退役型号」用（避免被误判成自定义导致厂商/Key 错位） */
    fun isRetiredModel(id: String): Boolean {
        val s = id.lowercase()
        return s.startsWith("kimi-k2")
    }

    // ------------------------------------------------------------------ 改

    /**
     * 当前模型不在清单里 → 换个同族的顶上（用户：「不在册就自动改呗」）。
     *
     * 三条安全边界（别踩）：
     *  ① 只改**当前正在用的那一家**。其它厂商的模型名不能往全局 oModel 写 ——
     *     否则几家的清单同时回来时互相覆盖，最后 oModel 配着别人的 base，直接 400/404。
     *  ② 火山方舟的推理接入点 id（ep-xxx）本来就不在 /models 里，属正常，不动。
     *  ③ 找不到同族（前缀对不上）不瞎改，只记日志 —— 宁可留着报错让用户看见，也不静默换成贵模型。
     */
    private fun fixCurrent(scope: String, base: String, all: List<String>, chat: List<String>): String? {
        if (chat.isEmpty()) return null
        val cur = when (scope) {
            SCOPE_DS -> Config.dsModel
            SCOPE_CUSTOM -> Config.oModelCustom
            else -> Config.oModel
        }
        if (scope != SCOPE_DS && normBase(Config.oBase) != normBase(base)) return null
        if (cur.isNotBlank() && all.any { it.equals(cur, ignoreCase = true) }) return null
        if (cur.startsWith("ep-")) return null
        val pick = choose(cur, chat) ?: run {
            Logx.i("模型自查：$scope 当前「$cur」不在册，且找不到同族替代 → 保持原样")
            return null
        }
        when (scope) {
            SCOPE_DS -> Config.dsModel = pick
            SCOPE_CUSTOM -> { Config.oModel = pick; Config.oModelCustom = pick }
            else -> Config.oModel = pick
        }
        return pick
    }

    /** 专用型号后缀 —— 同族里优先挑通用对话款，别一换就换成 code/math/reasoner 专用版 */
    private val SPECIALIZED = listOf("code", "coder", "math", "reason", "thinking", "search")

    /**
     * 同族优先：最长公共前缀；长度越接近越优先（deepseek-flash → deepseek-chat 而不是 reasoner）；
     * 带 code/math/reason 这类专用后缀的扣分，只有别无选择时才会被选中。
     */
    private fun choose(old: String, cand: List<String>): String? {
        if (cand.isEmpty()) return null
        if (old.isBlank()) return cand.first()
        val o = old.lowercase()
        var best: String? = null
        var bestScore = Int.MIN_VALUE
        for (c in cand) {
            val l = c.lowercase()
            var i = 0
            while (i < o.length && i < l.length && o[i] == l[i]) i++
            if (i < 3) continue                       // 前缀对不上 3 个字 → 不是同族
            val pen = if (SPECIALIZED.any { l.contains(it) }) 20_000 else 0
            val score = i * 1000 - Math.abs(c.length - old.length) - pen
            if (score > bestScore) { bestScore = score; best = c }
        }
        return best
    }

    // ------------------------------------------------------------------ 调试

    fun dumpLine(): String {
        val root = load()
        if (root.length() == 0) return "模型清单：（空）"
        val sb = StringBuilder()
        for (k in root.keys()) {
            val o = root.optJSONObject(k) ?: continue
            val n = o.optJSONArray("ids")?.length() ?: 0
            if (sb.isNotEmpty()) sb.append(" ｜ ")
            sb.append(k).append(' ').append(n).append("个")
        }
        return "模型清单：$sb"
    }
}
