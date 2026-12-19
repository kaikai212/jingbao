package com.skyai.assistant.net

import com.skyai.assistant.core.Logx
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.zip.GZIPInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * 极简 HTTP 客户端（基于 HttpURLConnection，无三方依赖）。
 * 注意：必须在工作线程调用。
 */
object Http {

    class HttpError(val code: Int, val body: String) :
        RuntimeException("HTTP $code: ${body.take(300)}")

    // ==================== g106：本地模型（自签证书）兼容 ====================

    /**
     * 是否为本机/私有网段地址。
     * 只对这类地址放宽 TLS 校验——官方厂商域名（DeepSeek / 豆包 / 智谱 / 千问 / Kimi）
     * 仍走系统默认的严格证书校验，安全性不受影响。
     */
    private fun isPrivateHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h == "::1" || h.endsWith(".local")) return true
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.")) return true
        // 172.16.0.0 – 172.31.255.255
        val m = Regex("^172\\.(\\d{1,3})\\.").find(h)
        if (m != null) {
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n in 16..31) return true
        }
        return false
    }

    /** 信任自签证书的 SSLContext——只给私有地址用，避免官方域名也被降级 */
    private val trustAllSsl: SSLContext by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }
    }

    /**
     * g106：按地址类型决定 TLS 策略。
     * 本地模型（ollama / LM Studio / vLLM 自建）几乎都用自签证书，
     * Android 默认不信任 → 报 "Trust anchor for certification path not found"。
     * 必须在建立连接（读 responseCode / 写 outputStream）之前调用。
     */
    internal fun applyTls(conn: HttpURLConnection, url: URL) {
        if (url.protocol != "https" || conn !is HttpsURLConnection) return
        if (!isPrivateHost(url.host)) return
        conn.sslSocketFactory = trustAllSsl.socketFactory
        conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
        Logx.i("v8.18g106 私有地址 TLS 放宽（信任自签证书）：${url.host}")
    }

    fun postJson(
        url: String,
        json: String,
        bearer: String? = null,
        connectTimeout: Int = 15000,
        readTimeout: Int = 90000
    ): String {
        val u = URL(url)
        val conn = (u.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            useCaches = false
            instanceFollowRedirects = true
            this.connectTimeout = connectTimeout
            this.readTimeout = readTimeout
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "gzip")
            setRequestProperty("User-Agent", "SkyAIAssistant/1.0 (Android)")
            if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
        }
        applyTls(conn, u)

        try {
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val gzip = conn.contentEncoding?.contains("gzip", true) == true
            val text = BufferedReader(
                InputStreamReader(if (gzip) GZIPInputStream(stream) else stream, Charsets.UTF_8)
            ).use { it.readText() }
            if (code !in 200..299) throw HttpError(code, text)
            return text
        } finally {
            conn.disconnect()
        }
    }

    /**
     * v8.19g296cg21：极简 GET（只用来查厂商模型清单 `/models`）。
     * 失败照常抛 HttpError —— 调用方自己决定是否静默吞掉（模型自查全程不打扰用户）。
     * 必须在工作线程调用。
     */
    fun getJson(
        url: String,
        bearer: String? = null,
        connectTimeout: Int = 6000,
        readTimeout: Int = 8000
    ): String {
        val u = URL(url)
        val conn = (u.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            doInput = true
            useCaches = false
            instanceFollowRedirects = true
            this.connectTimeout = connectTimeout
            this.readTimeout = readTimeout
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "gzip")
            setRequestProperty("User-Agent", "SkyAIAssistant/1.0 (Android)")
            if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
        }
        applyTls(conn, u)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val gzip = conn.contentEncoding?.contains("gzip", true) == true
            val text = BufferedReader(
                InputStreamReader(if (gzip) GZIPInputStream(stream) else stream, Charsets.UTF_8)
            ).use { it.readText() }
            if (code !in 200..299) throw HttpError(code, text)
            return text
        } finally {
            conn.disconnect()
        }
    }

    /**
     * v8.18g28：表单 POST（application/x-www-form-urlencoded）。
     * 蒲公英 API 2.0 要求此格式（postJson 的 JSON 体它不认）。必须在工作线程调用。
     */
    fun postForm(
        url: String,
        params: Map<String, String>,
        connectTimeout: Int = 10000,
        readTimeout: Int = 15000
    ): String {
        val body = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val u = URL(url)
        val conn = (u.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            useCaches = false
            instanceFollowRedirects = true
            this.connectTimeout = connectTimeout
            this.readTimeout = readTimeout
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "gzip")
            setRequestProperty("User-Agent", "SkyAIAssistant/1.0 (Android)")
        }
        applyTls(conn, u)
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val gzip = conn.contentEncoding?.contains("gzip", true) == true
            val text = BufferedReader(
                InputStreamReader(if (gzip) GZIPInputStream(stream) else stream, Charsets.UTF_8)
            ).use { it.readText() }
            if (code !in 200..299) throw HttpError(code, text)
            return text
        } finally {
            conn.disconnect()
        }
    }
}
