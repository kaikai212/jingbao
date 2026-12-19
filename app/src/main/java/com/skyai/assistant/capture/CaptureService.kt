package com.skyai.assistant.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import com.skyai.assistant.MainActivity
import com.skyai.assistant.R
import com.skyai.assistant.core.Logx
import com.skyai.assistant.core.Screen

/**
 * 屏幕采集服务（前台服务 + MediaProjection）。
 *
 * 职责：
 *  1. 持有用户授权后的 MediaProjection 会话；
 *  2. 创建一个降采样的 VirtualDisplay，把画面投到 ImageReader；
 *  3. 对外提供 grab() 同步取帧，供决策引擎调用。
 *
 * Android 14 起要求：必须先 startForeground(type=mediaProjection)，
 * 并且 createVirtualDisplay 之前必须 registerCallback，否则直接抛异常。
 */
class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.skyai.assistant.CAPTURE_START"
        const val ACTION_STOP = "com.skyai.assistant.CAPTURE_STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        private const val CHANNEL = "skyai_capture"
        private const val NOTIF_ID = 1001

        @Volatile
        var instance: CaptureService? = null
            private set

        val isReady: Boolean get() = instance?.projection != null

        fun start(ctx: Context, code: Int, data: Intent) {
            val i = Intent(ctx, CaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CODE, code)
                putExtra(EXTRA_DATA, data)
            }
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, CaptureService::class.java).apply { action = ACTION_STOP })
        }
    }

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var capW = 0
    private var capH = 0

    /** 最近一帧的缩略图（内存缓存，供主界面预览）。每次取帧自动覆盖，不落盘、不占磁盘。 */
    @Volatile
    var preview: Bitmap? = null
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // 诊断信息：运行时长 = 当前时刻 - 授权成功时刻（精确到秒）
            val runS = (SystemClock.elapsedRealtime() - sessionStartTs) / 1000
            Logx.err("录屏会话已终止（运行 ${runS}s）。原因排查：①Android14 起划掉\"正在采集\"通知会立即停止录屏；" +
                "②手机省电策略在后台杀掉助手；③进程被系统回收。请回主界面重新授权录屏，并：别划通知 / 给助手加后台白名单")
            releaseCapture()
        }
    }

    /** 授权成功时刻（用于精确计算会话运行时长） */
    private var sessionStartTs = 0L


    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        thread = HandlerThread("capture").also { it.start() }
        handler = Handler(thread!!.looper)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "skyai:capture").apply {
            acquire(2 * 60 * 60 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须第一时间进入前台，否则 Android 14 会抛 SecurityException
        startForegroundCompat()

        when (intent?.action) {
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data == null) {
                    Logx.err("录屏授权数据丢失，请重新授权")
                    stopSelf()
                } else {
                    setup(code, data)
                }
            }
            ACTION_STOP -> {
                releaseCapture()
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "画面采集", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        val n = buildCaptureNotification()
        // Android 14：media projection 通知被划掉 = 录屏会话立即终止。FLAG_NO_CLEAR 防止误滑/一键清理
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
    }

    /** 构建前台通知（v8.18g45 抽取：供 startForeground 复用） */
    private fun buildCaptureNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, CHANNEL)
            .setContentTitle("光遇AI助手运行中")
            .setContentText("正在采集游戏画面用于 AI 识别（请勿划掉此通知，否则录屏会停止）")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        // v8.18c 修复：setForegroundServiceBehavior 是 API 31+ 方法，Android 11 及以下手机
        // 无条件调用必崩 NoSuchMethodError（其他用户崩溃实锤）——版本判断+try-catch 双保险
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            } catch (_: Throwable) {}
        }
        val n: Notification = b.build()
        n.flags = n.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        return n
    }

    private fun setup(code: Int, data: Intent) {
        releaseCapture()
        try {
            Screen.refresh(this)
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data)
            if (mp == null) {
                Logx.err("获取 MediaProjection 失败，请重新授权录屏")
                return
            }
            // Android 14 强制要求
            mp.registerCallback(projectionCallback, handler)
            projection = mp

            buildVirtualDisplay()
            sessionStartTs = SystemClock.elapsedRealtime()
            Logx.ok("画面采集已就绪 ${capW}x$capH（横屏 ${Screen.gameWidth}x${Screen.gameHeight}）")
            // 记录"曾成功授权"，供主界面在会话终止后提醒重新授权
            try { com.skyai.assistant.core.Config.captureGrantedOnce = true } catch (_: Exception) {}
        } catch (e: Exception) {
            Logx.err("初始化画面采集失败：${e.message}")
            releaseCapture()
        }
    }

    /** 按固定横屏语义创建降采样采集 buffer。
     *  光遇是横屏游戏，一切 AI 识别/校准都发生在横屏画面里，因此 buffer 固定为横屏尺寸
     *  （x=物理长边、y=物理短边），且**不在方向变化时重建**——重建 VirtualDisplay 会触发
     *  MediaProjection 会话终止（切游戏横屏即崩的根因）。 */
    private fun buildVirtualDisplay() {
        val mp = projection ?: return
        // v8.17u：分辨率改用 Config.captureWidth（UI 可调，默认 1280）——原来写死 maxW=720，
        // 导致 UI"画面参数"和实际采集不一致，且 720 太低 OCR 大量读乱码
        val maxW = com.skyai.assistant.core.Config.captureWidth.coerceIn(360, Screen.gameWidth)
        val scale = if (Screen.gameWidth > maxW) maxW.toFloat() / Screen.gameWidth else 1f
        capW = (Screen.gameWidth * scale).toInt() / 2 * 2
        capH = (Screen.gameHeight * scale).toInt() / 2 * 2

        try { reader?.close() } catch (_: Exception) {}
        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        try { display?.release() } catch (_: Exception) {}
        display = mp.createVirtualDisplay(
            "SkyAICapture",
            capW, capH, Screen.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        )
        Logx.i("采集 buffer：${capW}x$capH（横屏语义 ${Screen.gameWidth}x${Screen.gameHeight}）")
    }

    /** 同步取一帧。可能返回 null（画面尚未产生新帧）。 */
    fun grab(): Bitmap? {
        val r = reader ?: return null
        val image = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return null

        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * capW
            val bmp = Bitmap.createBitmap(
                capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888
            )
            bmp.copyPixelsFromBuffer(buffer)
            val out = if (rowPadding == 0) bmp
            else Bitmap.createBitmap(bmp, 0, 0, capW, capH).also { if (it !== bmp) bmp.recycle() }
            updatePreview(out)
            out
        } catch (e: Exception) {
            Logx.err("取帧失败：${e.message}")
            null
        } finally {
            image.close()
        }
    }

    /** 生成内存缩略图供主界面预览；旧缩略图失去引用后由 GC 回收，避免与 UI 线程的 recycle 竞态 */
    private fun updatePreview(src: Bitmap) {
        try {
            val tw = 360
            val th = (src.height.toFloat() * tw / src.width).toInt().coerceAtLeast(1)
            preview = Bitmap.createScaledBitmap(src, tw, th, true)
        } catch (_: Exception) {
        }
    }

    private fun releaseCapture() {
        try { display?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        } catch (_: Exception) {}
        display = null
        reader = null
        projection = null
    }

    override fun onDestroy() {
        releaseCapture()
        try { wakeLock?.release() } catch (_: Exception) {}
        thread?.quitSafely()
        thread = null
        handler = null
        instance = null
        super.onDestroy()
    }
}
