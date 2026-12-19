package com.skyai.assistant.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * v8.19g296cdw：**印象卡**——从对方的话里用规则抓「关于他的事实」。
 *
 * 【为什么是规则抽取，不是让模型总结】
 * 模型总结会漂移/编造（"他说过他怕黑"其实是他怕虫）。规则只认**明确的句式**，
 * 抓不到就不记 —— 宁可少记，不可记错。这套做法来自 DSH 的 dsh-alive（脏记忆）。
 *
 * 【只认三类句式】（其余一律不记）
 *  ① 名字：「我叫X」「我的名字是X」
 *  ② 喜好：「我喜欢/爱/讨厌/怕/不怕/不喜欢 X」
 *  ③ 身份：「我在X上班/上学/工作」「我住在X」
 *
 * 【容量】最多 8 条（同名/同类别去重覆盖），注入时最多 5 条。
 * 【隔离】只服务 prompt 注入，不参与任何判定/回复逻辑。
 */
object Impression {

    private const val K_IMPR = "impressions_v1"
    private const val MAX_STORE = 8
    private const val MAX_INJECT = 5

    private val items = ArrayList<Pair<String, String>>()   // (类别, 值)
    private var loaded = false

    private val reName1 = Regex("我(?:的名字)?叫([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})")
    private val reName2 = Regex("我的名字是([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})")
    private val reLike = Regex("我(喜欢|爱|讨厌|怕|不怕|不喜欢|想要|不想要)([\\u4e00-\\u9fa5A-Za-z0-9]{1,10})")
    private val reWork = Regex("我在([\\u4e00-\\u9fa5A-Za-z0-9]{2,10})(上班|上学|读书|工作)")
    private val reLive = Regex("我(?:住在|住|家在)([\\u4e00-\\u9fa5A-Za-z0-9]{2,8})")

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val raw = Config.prefs().getString(K_IMPR, "") ?: return
            if (raw.isBlank()) return
            val arr = JSONArray(raw)
            var dirty = false
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val k = o.optString("k")
                val v = o.optString("v")
                // v8.19g296cg76：**清掉历史脏记忆**——旧版把「你知道我叫什么吗」抓成
                //  「名字 = 什么吗」，不清掉模型会一直以为对方叫"什么吗"。
                if (k == "名字" && !looksLikeName(v)) { dirty = true; continue }
                items.add(k to v)
            }
            if (dirty) {
                Logx.i("印象卡：清掉 ${arr.length() - items.size} 条脏记忆")
                persist()
            }
        } catch (_: Throwable) {}
    }

    private fun persist() {
        try {
            val arr = JSONArray()
            items.forEach { (k, v) -> arr.put(JSONObject().put("k", k).put("v", v)) }
            Config.prefs().edit().putString(K_IMPR, arr.toString()).apply()
        } catch (_: Throwable) {}
    }

    private fun put(kind: String, value: String) {
        val v = value.trim()
        if (v.isEmpty() || v.length > 12) return
        // 同类别去重：名字/身份类覆盖旧的；喜好多条并存但去重
        val sameKindIdx = items.indexOfFirst { it.first == kind && it.second == v }
        if (sameKindIdx >= 0) return
        if (kind == "名字" || kind == "身份") {
            items.removeAll { it.first == kind }
        }
        items.add(0, kind to v)                     // 最新的放最前
        while (items.size > MAX_STORE) items.removeAt(items.size - 1)
        persist()
        Logx.i("印象卡：记下「$kind = $v」（共 ${items.size} 条）")
    }

    /** 观察一句「对方」说的话（只在 role=user 时调用） */
    fun observe(text: String) {
        ensureLoaded()
        val s = text.trim()
        if (s.length < 2) return
        reName1.find(s)?.groupValues?.getOrNull(1)?.let { if (looksLikeName(it)) put("名字", it) }
        reName2.find(s)?.groupValues?.getOrNull(1)?.let { if (looksLikeName(it)) put("名字", it) }
        reLike.find(s)?.let { m ->
            val verb = m.groupValues[1]
            val obj = m.groupValues[2]
            val neg = verb == "讨厌" || verb == "怕" || verb == "不喜欢" || verb == "不想要"
            put("喜好", (if (neg) "不喜欢" else "喜欢") + obj)
        }
        reWork.find(s)?.let { m -> put("身份", "在" + m.groupValues[1] + m.groupValues[2]) }
        reLive.find(s)?.groupValues?.getOrNull(1)?.let { put("身份", "住" + it) }
    }

    /**
     * v8.19g296cg76：**问句里抓到的不是名字**。
     *  实弹 13:33:41：「你知道我叫什么吗」被 reName1（我(?:的名字)?叫 + 1~8字）抓成
     *  「名字 = 什么吗」→ 之后一直以为对方叫"什么吗"。
     *  判据：疑问词/代词开头的捕获值一律丢。
     */
    private val NOT_NAME = setOf(
        "什么", "什么吗", "什么呀", "啥", "啥呀", "谁", "谁呀", "哪儿", "哪里",
        "名字", "什么名字", "啥名字", "什么鬼", "个啥", "啥玩意"
    )
    private fun looksLikeName(v: String): Boolean {
        val t = v.trim()
        if (t.length !in 2..8) return false
        if (t in NOT_NAME) return false
        if (t.startsWith("什么") || t.startsWith("啥") || t.startsWith("谁") ||
            t.startsWith("哪") || t.startsWith("怎")
        ) return false
        // 含疑问/语气助词尾 → 是问句不是名字
        if (t.endsWith("吗") || t.endsWith("呢") || t.endsWith("吧") || t.endsWith("？")) return false
        return true
    }

    /** 给 prompt 的段落（最多 5 条）；没有就返回 null */
    fun promptBlock(): String? {
        ensureLoaded()
        if (items.isEmpty()) return null
        val sb = StringBuilder("【你记得关于他的事】")
        sb.append("（这些是对方以前亲口说过的，聊天时自然带出来就行，别像查户口一样逐条复述）\n")
        items.take(MAX_INJECT).forEach { (k, v) ->
            when (k) {
                "名字" -> sb.append("- 他叫 ").append(v).append("\n")
                "喜好" -> sb.append("- 他").append(v).append("\n")
                else -> sb.append("- 他").append(v).append("\n")
            }
        }
        return sb.toString().trimEnd()
    }

    /** 调试用：当前全部印象 */
    fun dump(): String {
        ensureLoaded()
        return items.joinToString("；") { "${it.first}=${it.second}" }.ifBlank { "（空）" }
    }
}
