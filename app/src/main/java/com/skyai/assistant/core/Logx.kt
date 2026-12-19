package com.skyai.assistant.core

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 统一日志总线：同时输出到 logcat、主界面日志区和悬浮窗面板。
 */
object Logx {

    private const val TAG = "SkyAI"
    private const val MAX = 240

    private val buffer = ArrayList<String>(MAX)
    private val listeners = ArrayList<(String) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    // v8.19g296cg104（用户 2026-11-29「日志没看见有 100ms」）：时间戳加毫秒——
    //  秒级格式下所有亚秒级等待（点①②间隔、写入轮询、发送链各段）都不可见，
    //  排查时序只能靠猜。HH:mm:ss.SSS 之后点间隔/轮询/重试全部有据可查。
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA)

    fun i(msg: String) = add("·", msg)
    fun ok(msg: String) = add("✓", msg)
    fun err(msg: String) = add("✗", msg)

    /** 行为分析/深度思考等"AI 内部日志"：带 AI| 标记，悬浮窗面板默认过滤（只主界面显示） */
    fun ai(msg: String) = add("AI|", msg)

    /** 悬浮窗等场景过滤掉 AI 内部日志（仅保留回复相关日志） */
    fun isAI(line: String): Boolean = line.contains("] AI| ")

    private fun add(mark: String, msg: String) {
        // v8.19g296ccw：SimpleDateFormat 非线程安全——树巡检独立线程 + 主线程同时打日志时
        //  fmt.format 在锁外会偶发异常/时间戳错乱（自查发现）。时间戳生成单独加锁。
        val line = synchronized(fmt) { "[${fmt.format(Date())}] $mark $msg" }
        Log.d(TAG, line)
        synchronized(buffer) {
            buffer.add(line)
            while (buffer.size > MAX) buffer.removeAt(0)
        }
        main.post { listeners.toList().forEach { it(line) } }
        appendFile(line)   // v8.18：持久化到文件，logcat 被系统冲掉后仍可回溯
    }

    // ---------------- v8.18：文件日志（内部存储，run-as 可拉） ----------------
    @Volatile private var logFile: java.io.File? = null
    @Volatile private var logDir: java.io.File? = null
    private const val FILE_MAX_BYTES = 2 * 1024 * 1024   // 2MB 滚动

    /**
     * v8.19g296cg101（用户 2026-11-29「修日志」）：**日志/追踪文件的统一落盘目录**。
     *
     * 改因：v541 起打包改 release 变体（debuggable=false）→ `run-as` 全部失效，
     *   内部 filesDir 的 skyai.log / judge_trace.jsonl / autolog.jsonl 都拉不出来，
     *   排查只能靠 logcat 缓冲（一滚动就没了）。
     * 现在优先写**外部私有目录** `/sdcard/Android/data/<pkg>/files/`（无需任何权限，
     *   `adb pull` 直接可取）；外部不可用（极少数 ROM/存储异常）时退回内部 filesDir。
     */
    fun logDirOf(ctx: android.content.Context): java.io.File =
        try { ctx.getExternalFilesDir(null) ?: ctx.filesDir } catch (_: Throwable) { ctx.filesDir }

    fun bindFile(ctx: android.content.Context) {
        try {
            val dir = logDirOf(ctx)
            logDir = dir
            val f = java.io.File(dir, "skyai.log")
            // 一次性迁移：外部目录还没有日志、但内部存着旧日志 → 搬过去，不丢历史
            if (!f.exists()) {
                try {
                    val old = java.io.File(ctx.filesDir, "skyai.log")
                    if (old.exists() && old.length() > 0) old.copyTo(f, overwrite = true)
                } catch (_: Throwable) {}
            }
            if (f.length() > FILE_MAX_BYTES) {
                val bak = java.io.File(dir, "skyai.log.1")
                bak.delete(); f.renameTo(bak)
            }
            logFile = f
        } catch (_: Throwable) { }
    }

    private fun appendFile(line: String) {
        // v8.19g232：懒初始化 —— 修复"引擎未启动时 bindFile 未调用 → logFile=null →
        // UI 层日志（视觉探测/模型保存）全部静默丢失"（实弹 10-07：日志冻结在 00:10）
        val dir = logDir ?: return
        val f = logFile ?: run {
            val nf = java.io.File(dir, "skyai.log")
            try {
                if (nf.length() > FILE_MAX_BYTES) {
                    val bak = java.io.File(dir, "skyai.log.1")
                    bak.delete(); nf.renameTo(bak)
                }
            } catch (_: Throwable) { }
            logFile = nf
            nf
        }
        try {
            synchronized(f) {
                java.io.FileOutputStream(f, true).use {
                    it.write((line + "\n").toByteArray(Charsets.UTF_8))
                }
            }
        } catch (_: Throwable) { }
    }

    fun dump(): String = synchronized(buffer) { buffer.joinToString("\n") }

    fun clear() {
        synchronized(buffer) { buffer.clear() }
        main.post { listeners.toList().forEach { it("") } }
    }

    fun addListener(l: (String) -> Unit) {
        main.post { listeners.add(l) }
    }

    fun removeListener(l: (String) -> Unit) {
        main.post { listeners.remove(l) }
    }
}
