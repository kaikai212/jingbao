package com.skyai.assistant.vision

import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject

/** 归一化坐标点（0..1000） */
data class P(val x: Int, val y: Int)

/** 一条别人发出的聊天消息（outfit=发言者衣服外观特征，用于人物分辨） */
data class Msg(val from: String, val text: String, val outfit: String = "", val yNorm: Int = -1)

/** 可点击目标（w/h 为归一化 0..1000 的框宽高，仅本地语义识别填充，云端为 0） */
data class Target(
    val name: String,
    val p: P,
    val conf: Double,
    val w: Int = 0,
    val h: Int = 0
)

/**
 * 视觉模型输出的结构化场景。
 * 解析器对模型输出做了宽容处理：允许带 markdown 代码块、允许字段缺失、允许坐标是对象或数组。
 */
data class Scene(
    val scene: String,
    val inGame: Boolean,
    /** 仅在确认好友聊天或同桌/同凳公开聊天时为 true，防止对看不见聊天的陌生小黑人乱发言。 */
    val replySafe: Boolean,
    val messages: List<Msg>,
    val chatEntry: P?,
    val inputBox: P?,
    val sendButton: P?,
    val targets: List<Target>,
    val raw: String
) {
    fun summary(): String = buildString {
        if (!inGame) append("【非光遇画面】")
        append(scene.ifBlank { "未知场景" })
        if (messages.isNotEmpty()) append(" | 消息${messages.size}条")
        if (replySafe) append(" | 可安全回复")
        if (inputBox != null) append(" | 输入框✓")
        if (sendButton != null) append(" | 发送键✓")
        if (chatEntry != null) append(" | 聊天入口✓")
        if (targets.isNotEmpty()) append(" | 目标${targets.size}个")
    }

    companion object {

        val EMPTY = Scene("", true, false, emptyList(), null, null, null, emptyList(), "")

        fun parse(rawText: String): Scene {
            val json = extractJson(rawText) ?: run {
                Logx.err("视觉输出无法解析为 JSON：${rawText.take(120)}")
                return EMPTY.copy(raw = rawText)
            }
            return try {
                val o = JSONObject(json)

                val msgs = ArrayList<Msg>()
                o.optJSONArray("messages")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        when (val item = arr.opt(i)) {
                            is JSONObject -> {
                                val t = item.optString("text").trim()
                                if (t.isNotEmpty() && t != "null") {
                                    msgs.add(Msg(
                                        item.optString("from", "未知").trim(),
                                        t,
                                        item.optString("outfit", "").trim()
                                    ))
                                }
                            }
                            is String -> if (item.isNotBlank()) msgs.add(Msg("未知", item.trim()))
                        }
                    }
                }

                val targets = ArrayList<Target>()
                o.optJSONArray("targets")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        val p = point(t) ?: continue
                        targets.add(Target(t.optString("name", "目标"), p, t.optDouble("conf", 0.5)))
                    }
                }

                Scene(
                    scene = o.optString("scene", "").trim(),
                    inGame = o.optBoolean("in_game", true),
                    replySafe = o.optBoolean("reply_safe", false),
                    messages = msgs,
                    chatEntry = point(o.opt("chat_entry")),
                    inputBox = point(o.opt("input_box")),
                    sendButton = point(o.opt("send_button")),
                    targets = targets,
                    raw = json
                )
            } catch (e: Exception) {
                Logx.err("场景解析失败：${e.message}")
                EMPTY.copy(raw = rawText)
            }
        }

        /** 从可能夹带 markdown / 说明文字的输出里抠出第一个完整 JSON 对象 */
        private fun extractJson(text: String): String? {
            val t = text.trim()
            val start = t.indexOf('{')
            if (start < 0) return null
            var depth = 0
            var inStr = false
            var esc = false
            for (i in start until t.length) {
                val c = t[i]
                if (inStr) {
                    when {
                        esc -> esc = false
                        c == '\\' -> esc = true
                        c == '"' -> inStr = false
                    }
                    continue
                }
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return t.substring(start, i + 1)
                    }
                }
            }
            return null
        }

        /** 兼容 [x,y] / {"x":..,"y":..} / null 三种形式 */
        private fun point(v: Any?): P? = when (v) {
            null, JSONObject.NULL -> null
            is JSONArray -> if (v.length() >= 2) P(v.optInt(0), v.optInt(1)) else null
            is JSONObject -> {
                if (v.has("x") && v.has("y")) P(v.optInt("x"), v.optInt("y")) else null
            }
            else -> null
        }
    }
}
