package com.skyai.assistant.net

import android.graphics.Bitmap
import android.util.Base64
import com.skyai.assistant.core.Config
import com.skyai.assistant.core.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * 视觉理解客户端（v8.19g225 重构）。
 *
 * 职责：当用户选择的聊天模型**本身具备视觉能力**时，把截图发给**生效的模型**
 * （llmBase/llmModel/llmKey 三件套，用户选谁就用谁）做多模态识别，
 * 滚动生成"当前画面"摘要注入回复提示词【当前画面】段。
 *
 * 能力探测 verifyVision()：发随机红/蓝色块图验证模型是否真有视觉，
 * 无视觉（明确拒答/报错/连续答错）→ Config.visionCapable=false → 技能页开关置灰。
 * 运行中自愈：摘要调用若收到"无法看到图片"类回复，自动降级置灰。
 *
 * 旧的智谱 GLM-4V 图片分析路径已删除（用户 2026-10-08：改用生效模型本身）。
 */
object VisionClient {

    // ===== 视觉摘要层 =====
    /** 画面状态滚动摘要（注入 reply sys 的【当前画面】段；空=还没有）。
     *  与对话摘要层（DeepSeekClient.chatDigest）分工：本层=现在时"眼前在发生什么"，
     *  对话层=时间轴"之前聊了什么"。两层独立线程/独立变量，互不影响。 */
    @Volatile
    var sceneDigest: String = ""
    @Volatile private var lastDigestDoneAt = 0L   // 上一次识别【完成】的时刻（CD 从完成起算）
    @Volatile private var digestBusy = false

    private const val DIGEST_CD_MS = 15_000L      // v8.19g296cg26（用户 01:48）：识别完一张等 15 秒再识别下一张（原 10s、更早 5s）

    // v8.19g226：视觉能力三态 —— 未验证≠无视觉（用户抓的误导点：未探测时显示"无视觉"误导人）
    const val VS_UNKNOWN = 0    // 还没探测过
    const val VS_YES = 1        // 探测通过：有视觉
    const val VS_NO = 2         // 探测确认：无视觉
    const val VS_CHECKING = 3   // 探测进行中
    @Volatile var visionState: Int = VS_UNKNOWN

    /** 把截图压成 JPEG 并转 base64（供多模态请求） */
    private fun encodeJpeg(bmp: Bitmap, quality: Int): String {
        val targetW = 640
        val scaled = if (bmp.width > targetW) {
            val h = (bmp.height.toFloat() * targetW / bmp.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bmp, targetW, h, true)
        } else bmp
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        if (scaled !== bmp) scaled.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    /** 生成一张纯色 64x64 JPEG（红/绿随机）—— 能力探测用：颜色运行期随机，文本模型猜不对；
     *  g229：8x8→64x64（部分视觉模型读不清过小的图）、蓝→绿（拒答句里出现"蓝"的概率高于"绿"） */
    private fun solidColorJpeg(red: Boolean): ByteArray {
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(if (red) 0xFFFF0000.toInt() else 0xFF00B060.toInt())
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, bos)
        bmp.recycle()
        return bos.toByteArray()
    }

    /** 判定一段回复是否属于"模型声称看不到图"（无视觉能力的典型表现）。
     *  词表覆盖常见拒答（中英文）；罕见花样漏判的后果有限（声明文字注入一次即被替换）。 */
    private fun claimsCannotSee(out: String): Boolean {
        val negatives = listOf(
            "无法看到", "看不到", "看不见", "无法查看", "不能查看", "无法识别图片",
            "无法查看图片", "无法处理图片", "不支持图片", "无法分析图片", "看不到图片",
            "我看不见", "看不了", "我没有视觉", "没有视觉能力", "无法观看", "识别不了",
            "抱歉我", "抱歉，我", "作为文本", "文本模型", "语言模型", "cannot see", "can't see",
            "unable to", "as a text", "text-based", "我无法"
        )
        val low = out.lowercase()
        return negatives.any { low.contains(it) }
    }

    /** v8.19g225：画面摘要 —— 截图发给**生效模型**（多模态），滚动生成 ≤60 字画面摘要。
     *  调用方在"世界画面可见（无聊天面板遮挡）"时传 JPEG 快照；本函数自带：
     *  15s CD（从上次完成起算）+ 忙标记 + 质量门（<10 字不采纳）+ 无视觉自愈降级。 */
    @Volatile private var lastGateLog = ""
    @Volatile private var lastDetailLogAt = 0L

    fun maybeSummarizeScene(jpegBytes: ByteArray, hint: String = "") {
        // v8.19g249：门未通过时打一次状态日志（状态变化才打，防刷屏）——原来全静默，
        // 出问题（跑一整天 0 条摘要）时无从定位
        val gate = when {
            !Config.sceneDigestEnabled -> "开关关闭"
            !Config.visionCapable -> "能力未确认"
            else -> ""
        }
        if (gate.isNotEmpty()) {
            if (gate != lastGateLog) {
                lastGateLog = gate
                Logx.i("画面摘要未执行：$gate")
            }
            return
        }
        lastGateLog = ""
        if (digestBusy) {
            if (System.currentTimeMillis() - lastDetailLogAt > 30_000) {
                lastDetailLogAt = System.currentTimeMillis()
                Logx.i("画面摘要跳过：上一次识别仍在进行")
            }
            return
        }
        val nowD = System.currentTimeMillis()
        if (nowD - lastDigestDoneAt < DIGEST_CD_MS) {
            if (nowD - lastDetailLogAt > 30_000) {
                lastDetailLogAt = nowD
                Logx.i("画面摘要跳过：冷却中（每 15s 一张）")
            }
            return
        }
        Logx.i("画面摘要发起识别")
        digestBusy = true
        Thread {
            try {
                // v8.19g296cg25：**拼图版提示词**（用户 01:34 定案 C 方案）。
                // 上半是整帧（判场景/地标），下半是每人一块裁剪并编号（判斗篷颜色）。
                // 实测依据（5 个手标样本）：旧的整帧多字段写法斗篷色只对 1/5，错法全一样——
                // 把头发/帽子/面具光效当成斗篷；改成裁剪+编号单问后对 4/5。
                // ⇒ 提示词里必须**明确否掉**头发/帽子/胸口，否则它还是抓最显眼的那个颜色。
                val prompt = "这是一张《光遇》画面的拼图：\n" +
                    "· 上半部分：完整游戏画面（用来判断场景与地标）\n" +
                    "· 下半部分：画面里每个玩家的放大裁剪，从左到右编号 #1 #2 …（用来判断外观）\n" +
                    (if (hint.isNotBlank()) hint + "\n" else "") +
                    "只输出一个 JSON（不要 markdown 代码块，不要解释、不要推理过程）：\n" +
                    "{\"can_see\":true,\"scene\":\"当前区域\",\"landmarks\":\"地标与门\"," +
                    "\"self_id\":1,\"players\":[{\"id\":1,\"cape\":\"颜色\",\"hair\":\"颜色\",\"note\":\"\"}]}\n" +
                    "规则（直接套用，不要思考）：\n" +
                    "- scene：当前在哪张图/区域。尽量用光遇地名（遇境/云野/雨林/霞谷/暮土/禁阁/暴风眼/伊甸/云巢/圣岛…），\n" +
                    "  认不出具体名就写能看到的特征（如「有石拱门的草地」「夜间废墟」）。\n" +
                    "- landmarks：视野里有几道门/建筑/标志物，各自在画面哪个方位（左/中/右）、什么样子\n" +
                    "  （石门/木门/发光门/拱门/塔/桥/石碑/篝火），门前或旁边有什么（发光先祖幽灵、蜡烛堆、其他玩家）。\n" +
                    "- players：**有几块裁剪就写几条**，id 与 #编号 对应。\n" +
                    "- **cape 只认「披在背上、从肩往下垂的那一大块」**——头发、帽子、面具、胸口衣服、地面、灯光\n" +
                    "  都**不是**斗篷，不要拿它们的颜色填 cape。\n" +
                    "- cape 只能从这些词里选：白/黑/灰/红/橙/黄/绿/蓝/紫/粉/棕/金/多色；\n" +
                    "  有明显花纹写「主色+次色」，如「蓝+白」。\n" +
                    "- 看不清就写「看不清」，**绝对不要猜**。\n" +
                    "- self_id：你自己是几号（看上面【已判定】）；判断不了写 0。\n" +
                    "只记录画面可见事实，不要转述聊天文字，不要编造。"
                val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                val content = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", prompt))
                    .put(JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")))
                val body = JSONObject()
                    .put("model", DeepSeekClient.llmModel(false))
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                    .put("max_tokens", 400)   // v8.19g296cg25：多了 players 数组，300 可能被截断
                    .put("stream", false)
                val base1 = DeepSeekClient.llmBase()
                DeepSeekClient.applyOpenAIReasoningCompat(body, base1, DeepSeekClient.llmModel(false))   // v8.19g278
                when (Config.thinkingMode(base1, DeepSeekClient.llmModel(false))) {
                    Config.ThinkingMode.THINKING_OBJ -> body.put("thinking", JSONObject().put("type", "disabled"))
                    Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
                    Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "low")   // v8.19g277：K3 系降档加速
                    Config.ThinkingMode.NONE -> {}
                }
                val resp = Http.postJson(
                    DeepSeekClient.llmBase().trimEnd('/') + "/chat/completions",
                    body.toString(), DeepSeekClient.llmKey(), readTimeout = 20000)
                val raw = JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").optString("content").trim()
                // 解析：剥掉可能的 markdown 代码块壳，抓取 {...} 段
                val jsonStr = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL)
                    .find(raw)?.value ?: raw
                // v8.19g250：解析健壮化 —— 能力探测已确认有视觉，**只有模型明确 can_see=false
                // 才降级**；输出无法解析（模型加了废话/换格式）时只记日志不降级（原先会误降级 → 用了
                // 一天突然变"无法使用视觉"，用户反馈）
                val obj = try { JSONObject(jsonStr) } catch (_: Exception) { null }
                if (obj == null) {
                    Logx.i("画面摘要：输出非 JSON（不降级），原文=${raw.take(60)}")
                } else if (!obj.optBoolean("can_see", true)) {
                    Config.visionCapable = false
                    visionState = VS_NO
                    Logx.i("视觉理解降级：模型明确 can_see=false（看不到图）→ 已置灰开关")
                } else {
                    // v8.19g253：拼成结构化摘要「场景｜地标：…｜自己：…｜其他人：…」
                    // v8.19g296cg25：**改成按编号逐个写**（拼图版的产物）。字段名保持
                    //   「自己 / 其他人」不变 —— 回复层【指代规则】是按这两个词写的，
                    //   改名会让"他穿的什么颜色"那套指代直接失效。
                    val scene = obj.optString("scene", "").trim()
                    val landmarks = obj.optString("landmarks", "").trim()
                    val selfId = obj.optInt("self_id", 0)
                    val arr = obj.optJSONArray("players")
                    var selfTxt = ""
                    val otherTxt = ArrayList<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val p = arr.optJSONObject(i) ?: continue
                            val id = p.optInt("id", i + 1)
                            val cape = p.optString("cape", "").trim()
                            val hair = p.optString("hair", "").trim()
                            val note = p.optString("note", "").trim()
                            if (cape.isBlank() && hair.isBlank() && note.isBlank()) continue
                            val s = buildString {
                                append('#').append(id).append(' ')
                                if (cape.isNotBlank()) append(cape).append("斗篷")
                                if (hair.isNotBlank()) append(' ').append(hair).append("头发")
                                if (note.isNotBlank()) append("（").append(note.take(12)).append("）")
                            }
                            // 模型认不出谁是自己的时候 self_id=0，全归"其他人"（别硬猜）
                            if (selfId > 0 && id == selfId && selfTxt.isEmpty()) selfTxt = s else otherTxt.add(s)
                        }
                    }
                    // 兜底：模型没按新格式给 players（老版字段）→ 沿用 self/others，不至于丢信息
                    if (arr == null || (selfTxt.isEmpty() && otherTxt.isEmpty())) {
                        val oldSelf = obj.optString("self", "").trim()
                        val oldOthers = obj.optString("others", "").trim()
                        if (oldSelf.isNotBlank()) selfTxt = oldSelf
                        if (oldOthers.isNotBlank()) otherTxt.add(oldOthers)
                    }
                    val desc = listOfNotNull(
                        scene.ifBlank { null },
                        if (landmarks.isNotBlank()) "地标：$landmarks" else null,
                        if (selfTxt.isNotBlank()) "自己：$selfTxt" else null,
                        if (otherTxt.isNotEmpty()) "其他人：" + otherTxt.joinToString("；") else null
                    ).joinToString("｜").let { if (it.length > 200) it.take(200) else it }
                    if (desc.length >= 10) {     // 质量门：描述太短不采纳，沿用旧摘要
                        sceneDigest = desc
                        Logx.i("画面摘要更新：${desc.take(80)}")
                    } else {
                        Logx.i("画面摘要过短不采纳：${desc.take(30)}")
                    }
                }
            } catch (e: Throwable) {
                // v8.19g249：不再静默 —— 记异常（原来出问题时完全看不到）
                Logx.i("画面摘要失败：${e.message?.take(90)}")
            } finally {
                digestBusy = false
                lastDigestDoneAt = System.currentTimeMillis()   // CD 从完成起算
            }
        }.start()
    }

    /** 单轮色块测试：随机红/绿 64x64 图，模型答对返回 true（文本模型 50% 瞎猜）。
     *  v8.19g231：全程诊断日志 —— 每轮原始回复/请求异常都记录（排查"为什么判无视觉"） */
    private fun colorTrial(n: Int): Int {
        val red = Math.random() < 0.5
        return try {
            val b64 = Base64.encodeToString(solidColorJpeg(red), Base64.NO_WRAP)
            val content = JSONArray()
                .put(JSONObject().put("type", "text")
                    .put("text", "这张图片是什么颜色？只回答：红 或 绿"))
                .put(JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")))
            val body = JSONObject()
                .put("model", DeepSeekClient.llmModel(false))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                .put("max_tokens", 300)   // g234：16→300 —— 思考型模型会把 16 吃光导致正文为空（假判无视觉）
                .put("stream", false)
            // g234：按厂商能力表关思考（与传话层同款）—— 思考链不再吃掉正文预算
            val base0 = DeepSeekClient.llmBase()
            DeepSeekClient.applyOpenAIReasoningCompat(body, base0, DeepSeekClient.llmModel(false))   // v8.19g278
            when (Config.thinkingMode(base0, DeepSeekClient.llmModel(false))) {
                Config.ThinkingMode.THINKING_OBJ -> body.put("thinking", JSONObject().put("type", "disabled"))
                Config.ThinkingMode.ENABLE_THINKING -> body.put("enable_thinking", false)
                Config.ThinkingMode.REASONING_EFFORT -> body.put("reasoning_effort", "low")   // v8.19g277：K3 系降档加速
                Config.ThinkingMode.NONE -> {}
            }
            val resp = Http.postJson(
                DeepSeekClient.llmBase().trimEnd('/') + "/chat/completions",
                body.toString(), DeepSeekClient.llmKey(), readTimeout = 6000)
            val out = JSONObject(resp)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content").trim()
            val ans = if (out.contains("绿")) "绿" else if (out.contains("红")) "红" else ""
            val expect = if (red) "红" else "绿"
            val pass = !(ans.isEmpty() || claimsCannotSee(out) || ans != expect)
            Logx.i("探测$n：期望=$expect 模型答=${out.take(30)} → ${if (pass) "对" else "错"}")
            if (pass) 1 else 0
        } catch (e: Throwable) {
            Logx.i("探测$n：请求异常 → ${e.message?.take(80)}")
            -1   // v8.19g248：请求异常/超时 ≠ 无视觉（不误判降级）
        }
    }

    /**
     * v8.19g228：自动探测（节流 30s）—— 模型保存/选中后由 saveAll() 调用，
     * 两轮色块测试**并行**发出，快供应商 ~1-2s 出结果（满足"选中后 3 秒内"要求）。
     */
    @Volatile private var lastVerifyAt = 0L
    @Volatile private var lastProbedFp = ""
    fun verifyVisionAuto(onDone: (() -> Unit)? = null) {
        if (DeepSeekClient.llmKey().isBlank()) { onDone?.invoke(); return }
        // g229：模型指纹变化（换模型/换端点）→ 无视 30s 节流强制重探，
        // 并把 visionState 拉回 CHECKING —— 旧模型的探测结果（VS_NO）不许残留误导
        val fp = DeepSeekClient.llmBase().trimEnd('/') + "|" + DeepSeekClient.llmModel(false)
        val changed = fp != lastProbedFp && lastProbedFp.isNotEmpty()
        if (!changed && System.currentTimeMillis() - lastVerifyAt < 30_000L) return
        lastVerifyAt = System.currentTimeMillis()
        lastProbedFp = fp
        if (changed) visionState = VS_CHECKING
        verifyVision { onDone?.invoke() }
    }

    /**
     * v8.19g225：视觉能力探测 —— 2 轮色块测试**并行**（g228：串行改并行，总耗时≈单次），
     * 全对才算有视觉。后台线程执行，结果写 Config.visionCapable 并回调。
     * @return true=有视觉能力
     */
    fun verifyVision(onResult: (Boolean) -> Unit) {
        Thread {
            var ok = false
            var definitive = false
            try {
                if (DeepSeekClient.llmKey().isBlank()) {
                    visionState = VS_UNKNOWN      // 没配模型：保持未知，不误报"无视觉"
                    onResult(false)
                    return@Thread
                }
                visionState = VS_CHECKING
                // 并行两轮（g228）：各自随机红/蓝，全对才算
                // v8.19g248：三态判定 —— 1=对 0=明确答错 -1=请求异常（超时/网络）
                val r1 = java.util.concurrent.atomic.AtomicInteger(-1)
                val r2 = java.util.concurrent.atomic.AtomicInteger(-1)
                val t1 = Thread { r1.set(colorTrial(1)) }
                val t2 = Thread { r2.set(colorTrial(2)) }
                t1.start(); t2.start()
                t1.join(7000); t2.join(7000)
                val a1 = r1.get(); val a2 = r2.get()
                if (a1 == 1 && a2 == 1) {
                    ok = true                                  // 两轮全对 → 有视觉
                } else if (a1 <= 0 && a2 <= 0 && (a1 == 0 || a2 == 0)) {
                    ok = false; definitive = true              // 至少一轮明确答错 → 无视觉
                } else {
                    // 有异常轮（超时/网络）→ 不下结论：保持原状态，避免误判"无视觉"
                    Logx.i("探测异常（超时/网络），保持原状态不做降级")
                    visionState = VS_UNKNOWN
                    onResult(false)
                    return@Thread
                }
            } catch (_: Throwable) {
                ok = false   // 报错（不支持图片参数/网络失败）→ 判无视觉
            }
            visionState = if (ok) VS_YES else VS_NO
            if (ok || definitive) Config.visionCapable = ok   // g248：只有结论明确才改能力值
            Logx.i(if (ok) "视觉能力探测：当前模型支持图片" else "视觉能力探测：当前模型无视觉能力")
            onResult(ok)
        }.start()
    }

    /**
     * 连通性自检（v8.18g29 起为纯文本探活）。
     * 只发一个极短文本，能收到回复即判连通，与是否支持视觉无关。
     * 设置页「测试视觉模型」按钮使用（读 v 字段；ModelActivity 会把自定义模型同步到 v）。
     */
    fun ping(): String {
        val body = JSONObject()
            .put("model", Config.vModel)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            .put("max_tokens", 16)
        // v8.19g285：视觉栏也可能填 OpenAI reasoning 模型（gpt-5/6），max_tokens 16 会硬 400
        DeepSeekClient.applyOpenAIReasoningCompat(body, Config.vBase, Config.vModel)
        val resp = Http.postJson(Config.vBase.trimEnd('/') + "/chat/completions", body.toString(), Config.vKey)
        val out = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").optString("content").trim()
        Logx.i("视觉模型探活返回：$out")
        return out
    }
}
