package com.skyai.assistant.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.skyai.assistant.net.Http
import org.json.JSONObject

/**
 * v8.18g28：蒲公英检查更新（无需自建服务器）。
 *
 * 接口：POST https://www.pgyer.com/apiv2/app/check（application/x-www-form-urlencoded）
 * 官方字段：buildHaveNewVersion(是否有新版) / buildVersion(版本号) / buildVersionNo(版本编号)
 *          buildBuildVersion(蒲公英自增 build 号) / buildUpdateDescription(更新说明)
 *          buildFileSize(包大小) / appURl(单页地址) / downloadURL(直链)
 *
 * 安全纪律：downloadURL 内含 api_key，官方明令禁止写入日志与公开传播——
 *          本类全程只用 appURl（单页地址）跳转，downloadURL 不读取、不落盘、不打印。
 *
 * v8.18g106：分发载体改为夸克网盘（下载量计入收益），蒲公英退化为「版本公告板」：
 *   ① 检查更新/更新日志显示：仍走蒲公英 check，逻辑不变；
 *   ② 下载地址：从更新说明里 [QUARK] 行读取（可用 apiv2/app/updateApp 远程改），
 *      读不到则用内置 QUARK_URL_DEFAULT 兜底。
 *   ③ 每次 check 都落盘远程链接（不看是否有新版本），保证换链立刻生效。
 */
object UpdateChecker {

    // ============ 蒲公英配置 ============
    /** API Key（账号级）：https://www.pgyer.com/account/api 页面里的"API Key"字段 */
    private const val PGYER_API_KEY = "c5aa02cda3a07992e1b03158608dae42"
    /** appKey（应用级）：蒲公英「应用管理」页鲸宝应用旁那个钥匙图标 */
    private const val PGYER_APP_KEY = "886c3089d992f688e68b3d8fa61d7a1c"

    /** 兜底单页地址（接口未返回 appURl 时使用）——旧逻辑保留，现已不用于跳转 */
    const val FALLBACK_PAGE_URL = "https://www.pgyer.com/jingbao-android"

    /**
     * v8.18g106：夸克网盘下载地址（分发走夸克，下载量计入用户收益）。
     *
     * 这是**内置兜底值**。正常情况下用蒲公英更新说明里 [QUARK] 行远程下发的地址——
     * 换链接只需改蒲公英后台那一行更新说明，无需重发 APK、无需用户重装。
     */
    const val QUARK_URL_DEFAULT = "https://pan.quark.cn/s/461968a6b3e3"

    private const val CHECK_URL = "https://www.pgyer.com/apiv2/app/check"
    private const val PREFS = "skyai_update"
    private const val K_LAST_BUILD = "last_known_build"
    private const val K_LAST_CODE = "last_seen_code"
    /** v8.18g106：蒲公英更新说明里 [QUARK] 行远程下发的下载地址 */
    private const val K_QUARK_URL = "quark_url"
    /** v8.18g106：[QUARK] 标记前缀——更新说明里以此开头的行是下载地址，不作为日志展示 */
    private const val QUARK_TAG = "[QUARK]"

    data class UpdateInfo(
        val version: String,     // 远端 versionName，如 "1.2"
        val buildNo: String,     // 远端 versionCode 字符串
        val build: Int,          // 蒲公英自增 build 号
        val changelog: String,   // 更新说明
        val sizeBytes: Long,     // 包大小
        val pageUrl: String      // 单页地址（安全，可跳转）
    ) {
        val sizeText: String
            get() = when {
                sizeBytes <= 0 -> ""
                sizeBytes >= 1024 * 1024 -> String.format("%.1f MB", sizeBytes / 1048576.0)
                else -> String.format("%.0f KB", sizeBytes / 1024.0)
            }
        /** 展示用版本串：1.2 (132) */
        val versionText: String
            get() = if (buildNo.isBlank()) version else "$version ($buildNo)"
    }

    /** 是否已填好蒲公英 Key（没填时设置页显示「未配置」，避免误导成「已是最新版本」） */
    fun isConfigured(): Boolean = PGYER_API_KEY.isNotBlank() && PGYER_APP_KEY.isNotBlank()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun lastBuild(ctx: Context) = prefs(ctx).getInt(K_LAST_BUILD, 0)

    private fun lastCode(ctx: Context) = prefs(ctx).getInt(K_LAST_CODE, 0)

    /**
     * 异步检查更新，回调在主线程执行。
     * @param onResult 参数一：是否有新版本；参数二：新版本信息（无新版时为 null）
     */
    fun check(ctx: Context, onResult: (hasNew: Boolean, info: UpdateInfo?) -> Unit) {
        if (PGYER_API_KEY.isBlank() || PGYER_APP_KEY.isBlank()) {
            Logx.i("v8.18g28 检查更新跳过：蒲公英 Key 未配置")
            onResult(false, null)
            return
        }
        val app = ctx.applicationContext
        val localCode = localVersionCode(app)
        val knownBuild = lastBuild(app)
        val seenCode = lastCode(app)

        Thread {
            var hasNew = false
            var info: UpdateInfo? = null
            try {
                val resp = Http.postForm(
                    CHECK_URL, mapOf(
                        "_api_key" to PGYER_API_KEY,
                        "appKey" to PGYER_APP_KEY,
                        "buildBuildVersion" to knownBuild.toString()
                    )
                )
                val data = JSONObject(resp).optJSONObject("data") ?: JSONObject()
                val remoteBuild = data.optInt("buildBuildVersion", 0)
                val remoteVersion = data.optString("buildVersion", "")
                val remoteBuildNo = data.optString("buildVersionNo", "")
                val rawLog = data.optString("buildUpdateDescription", "").trim()
                // v8.18g106：更新说明里以 [QUARK] 开头的行是下载地址（可从蒲公英后台远程改），
                // 抽出来只用于跳转，不展示给用户——用户看到的是剔掉该行后的干净日志
                var remoteQuark = ""
                val changelog = rawLog.split("\n").filter { line ->
                    val t = line.trim()
                    if (t.startsWith(QUARK_TAG, ignoreCase = true)) {
                        remoteQuark = t.substring(QUARK_TAG.length).trim()
                        false
                    } else true
                }.joinToString("\n").trim()
                val size = data.optLong("buildFileSize", 0L)
                val page = data.optString("appURl", "").ifBlank { FALLBACK_PAGE_URL }
                val srvHasNew = data.optBoolean("buildHaveNewVersion", false)

                // 关键：无论本次是否有新版本，都先把远程链接落盘——
                // 否则"链接挂了临时换"要等到下次发版才生效
                if (remoteQuark.isNotBlank()) {
                    prefs(app).edit().putString(K_QUARK_URL, remoteQuark).apply()
                    Logx.i("v8.18g106 远程夸克链接已更新：$remoteQuark")
                }

                // v8.18g110：判据改用 versionCode（buildVersionNo）——
                // 蒲公英的 buildBuildVersion 只是"第几次上传"的自增序号，与 APK 内容无关。
                // 用它会误报：包装在用户机上、过一会儿才把**同一个包**传上蒲公英时，
                // 上传序号自增 → 明明已是最新版却弹"有新版本"（2026-09-11 实测）。
                val remoteCode = remoteBuildNo.toIntOrNull() ?: 0

                Logx.i("v8.18g110 检查更新：本地code=$localCode 远端code=$remoteCode " +
                    "本地版本=${localVersionName(app)} 远端版本=$remoteVersion 远端build=$remoteBuild " +
                    "服务端判定有新=$srvHasNew " +
                    "下载源=${if (remoteQuark.isNotBlank()) "远程下发" else "内置兜底"}")

                when {
                    // 首次安装或刚更新完（本地 versionCode 与上次记录不同）→ 静默同步基线，
                    // 否则会把"用户正在用的当前版本"误报成新版本
                    localCode != seenCode -> {
                        prefs(app).edit()
                            .putInt(K_LAST_BUILD, remoteBuild)
                            .putInt(K_LAST_CODE, localCode)
                            .apply()
                        Logx.i("v8.18g110 本地版本变化(${seenCode}→${localCode})，静默同步基线 build=$remoteBuild，本次不提示")
                    }
                    // v8.19g276：判新主依据改为 **versionName 分段比较** ——
                    //   versionCode 一直恒 233（发版惯例没涨过），导致 1.31 永远推不给 1.3 用户
                    //   （04:56 手机日志实锤：本地code=233 远端code=233 版本=1.31 → 判"无新版" ✗）
                    //   分段比较：1.3→[1,3] vs 1.31→[1,31] → 有新版 ✓；1.9 vs 1.10 → 10>9 ✓
                    //   versionCode 比较保留作兜底（将来若有人涨了 code 也能推）。
                    //   仍不叠加 `remoteBuild > knownBuild || srvHasNew`（上传序号重传会自增 → 误报）。
                    isNewerVersion(remoteVersion, localVersionName(app)) || remoteCode > localCode -> {
                        hasNew = true
                        info = UpdateInfo(remoteVersion, remoteBuildNo, remoteBuild, changelog, size, page)
                    }
                }
            } catch (e: Throwable) {
                Logx.err("v8.18g28 检查更新失败：${e.message}")
            }
            val rHasNew = hasNew
            val rInfo = info
            Handler(Looper.getMainLooper()).post { onResult(rHasNew, rInfo) }
        }.start()
    }

    /**
     * 用户已处理本次提示（点了「立即更新」）：立刻把基线抬到远端 build 号，
     * 避免装完新包再次启动时重复弹同一个版本的窗。
     */
    fun markHandled(ctx: Context, build: Int) {
        prefs(ctx.applicationContext).edit().putInt(K_LAST_BUILD, build).apply()
    }

    /**
     * v8.18g106：当前生效的夸克下载地址——优先用蒲公英远程下发值，读不到则用内置兜底。
     * 远程接口异常/断网/说明里没写 [QUARK]，都不会导致用户更新不了。
     */
    fun quarkUrl(ctx: Context): String =
        prefs(ctx.applicationContext).getString(K_QUARK_URL, "").orEmpty()
            .ifBlank { QUARK_URL_DEFAULT }

    @Suppress("DEPRECATION")
    private fun localVersionCode(ctx: Context): Int = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
    } catch (_: Throwable) {
        0
    }

    private fun localVersionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (_: Throwable) {
        "0"
    }

    /** v8.19g276：versionName 分段数字比较（"1.31" > "1.3"；"1.10" > "1.9"）。
     *  非数字段当 0；段数不足补 0；完全相等 = 无新版。 */
    private fun isNewerVersion(remote: String, local: String): Boolean {
        fun parse(v: String): List<Int> = v.split('.').map {
            it.filter { c -> c.isDigit() }.ifBlank { "0" }.toIntOrNull() ?: 0
        }
        if (remote.isBlank()) return false
        val a = parse(remote); val b = parse(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
