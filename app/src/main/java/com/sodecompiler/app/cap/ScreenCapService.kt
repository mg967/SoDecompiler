package com.sodecompiler.app.cap

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * 截一张当前屏幕给 AI 看。
 *
 * Android 14 起 MediaProjection 必须在「前台服务 + mediaProjection 服务类型」里跑，
 * 所以这里做一个一次性的前台服务：截一帧、回调、立刻 stopSelf。
 */
object ScreenCap {

    @Volatile
    var pending: ((Bitmap?) -> Unit)? = null

    fun start(activity: Activity, resultCode: Int, data: Intent, onDone: (Bitmap?) -> Unit) {
        pending = onDone
        val i = Intent(activity, ScreenCapService::class.java)
        i.putExtra("code", resultCode)
        i.putExtra("data", data)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.startForegroundService(i)
        } else {
            activity.startService(i)
        }
    }

    internal fun deliver(bmp: Bitmap?) {
        val cb = pending
        pending = null
        Handler(Looper.getMainLooper()).post { cb?.invoke(bmp) }
    }

    /** 缩到最长边 1280 再压 JPEG 70，避免 base64 把请求撑爆。 */
    fun toBase64(src: Bitmap): String {
        val maxSide = 1280
        val w = src.width
        val h = src.height
        val scale = if (maxOf(w, h) > maxSide) maxSide.toFloat() / maxOf(w, h) else 1f
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(src, (w * scale).toInt(), (h * scale).toInt(), true)
        } else src
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        if (bmp !== src) bmp.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}

class ScreenCapService : Service() {

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var attempt = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null || code == 0) {
            finish(null)
            return START_NOT_STICKY
        }

        return try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val mp = mpm.getMediaProjection(code, data)
            if (mp == null) { finish(null); return START_NOT_STICKY }
            projection = mp

            val dm = resources.displayMetrics
            val w = dm.widthPixels
            val h = dm.heightPixels
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            display = mp.createVirtualDisplay(
                "sodec-cap",
                w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader!!.surface, null, null
            )
            // 屏幕镜像需要一两帧才稳定，轮询取图
            Handler(Looper.getMainLooper()).postDelayed({ grab() }, 350)
            START_NOT_STICKY
        } catch (t: Throwable) {
            finish(null)
            START_NOT_STICKY
        }
    }

    private fun grab() {
        val r = reader ?: return finish(null)
        val img = try { r.acquireLatestImage() } catch (t: Throwable) { null }
        if (img == null) {
            if (++attempt <= 4) {
                Handler(Looper.getMainLooper()).postDelayed({ grab() }, 200)
                return
            }
            return finish(null)
        }
        val bmp = try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * img.width
            val padded = Bitmap.createBitmap(
                img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(buf)
            val out = Bitmap.createBitmap(padded, 0, 0, img.width, img.height)
            if (out !== padded) padded.recycle()
            out
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { img.close() }
        }
        finish(bmp)
    }

    private fun finish(bmp: Bitmap?) {
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        display = null; reader = null; projection = null
        ScreenCap.deliver(bmp)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "屏幕截图", NotificationManager.IMPORTANCE_LOW)
            runCatching { nm.createNotificationChannel(ch) }
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return b.setContentTitle("正在截取屏幕")
            .setContentText("给 AI 看一眼当前界面")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "sodec_screencap"
        private const val NOTIF_ID = 4311
    }
}
