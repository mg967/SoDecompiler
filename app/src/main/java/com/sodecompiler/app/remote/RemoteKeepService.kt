package com.sodecompiler.app.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 远程控制常驻服务：把 RemoteServer 挂在一条前台通知上，
 * 进程被系统回收后能回来，开机也能自启。
 */
class RemoteKeepService : Service() {

    companion object {
        private const val CH_ID = "remote_keep"
        private const val NOTI_ID = 1001

        fun start(ctx: Context) {
            val i = Intent(ctx, RemoteKeepService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, RemoteKeepService::class.java)) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundSafely()
        RemoteServer.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RemoteServer.start(this)
        return START_STICKY
    }

    private fun startForegroundSafely() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH_ID, "远程控制常驻", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val noti = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CH_ID)
        else
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        val n = noti
            .setContentTitle("远程控制待命")
            .setContentText("端口 ${RemoteServer.PORT} 可接受局域网指令")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        runCatching { startForeground(NOTI_ID, n) }
    }

    override fun onDestroy() {
        RemoteServer.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
