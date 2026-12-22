package com.sodecompiler.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import com.sodecompiler.app.decomp.FullDecompiler
import com.sodecompiler.app.elf.ElfParser
import org.json.JSONObject
import java.io.File

/**
 * Runs the "full force" whole-file translation in a SEPARATE process
 * (android:process=":decompiler_process" in the manifest) so that an OOM kill
 * of this service never takes down the UI process.
 *
 * - Foreground service + notification progress (prevents background kill & lets
 *   the user watch the counter).
 * - PARTIAL_WAKE_LOCK so the screen turning off doesn't throttle the CPU.
 * - Memory fuse: every 100 translated functions the process PSS is checked;
 *   above ~2.5 GB the job stops gracefully, saves what is done and reports
 *   "fused" instead of letting the phone hang / brick.
 *
 * Communication back to the UI is via files under filesDir/decompile_jobs/:
 *   <id>.progress  -> "done/total"
 *   <id>.result.c|java -> generated source
 *   <id>.done      -> JSON meta written LAST (acts as completion flag)
 */
class DecompileService : Service() {

    companion object {
        const val EXTRA_INPUT = "input"
        const val EXTRA_ID = "id"
        const val EXTRA_MODE = "mode"          // "C" | "Java"
        const val CHANNEL_ID = "decompile"
        const val NOTIF_ID = 41
        const val DIR = "decompile_jobs"
        const val FUSE_LIMIT_PSS_KB = 2_500_000  // ~2.5 GB PSS -> protective fuse
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val input = intent?.getStringExtra(EXTRA_INPUT)
        val id = intent?.getStringExtra(EXTRA_ID) ?: "job"
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: "C"
        if (input.isNullOrEmpty() || !File(input).exists()) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 前台服务：万一通知权限/系统限制导致 startForeground 抛异常，
        // 降级为普通后台线程执行，任务照常跑，绝不让任务失败。
        var foreground = false
        try {
            startForeground(NOTIF_ID, buildNotification("正在翻译 0 / ? 个函数…", 0, 0))
            foreground = true
        } catch (t: Throwable) {
            foreground = false
        }

        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sodecompiler:decompile")
            wakeLock?.acquire(30 * 60 * 1000L)
        } catch (_: Throwable) { /* wake lock is best effort */ }

        Thread {
            try {
                runJob(input, id, mode, foreground)
            } catch (t: Throwable) {
                writeDone(id, error = t.message ?: t.javaClass.simpleName)
            } finally {
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
                try { if (foreground) stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
                stopSelf()
            }
        }.start()

        return START_NOT_STICKY
    }

    private fun runJob(input: String, id: String, mode: String, foreground: Boolean) {
        val dir = File(filesDir, DIR).apply { mkdirs() }
        val t0 = System.currentTimeMillis()
        val elf = ElfParser.parse(File(input).readBytes())
        var lastProgress = -1

        val out = FullDecompiler.generate(
            elf,
            maxFuncs = Int.MAX_VALUE,
            onProgress = { done, total ->
                if (done - lastProgress >= 100 || done == total) {
                    lastProgress = done
                    writeProgress(id, done, total)
                    if (foreground) {
                        try {
                            val nm = getSystemService(NotificationManager::class.java)
                            nm.notify(NOTIF_ID, buildNotification("正在翻译 $done / $total 个函数…", done, total))
                        } catch (_: Throwable) {}
                    }
                }
            },
            shouldStop = {
                val mi = Debug.MemoryInfo()
                Debug.getMemoryInfo(mi)
                mi.totalPss > FUSE_LIMIT_PSS_KB
            }
        )

        val text = if (mode == "C") out.c else out.java
        val ext = if (mode == "C") "c" else "java"
        File(dir, "$id.result.$ext").writeText(text)

        if (foreground) {
            try {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification(
                    if (out.fused) "任务已保护性熔断（内存极限），已保存已生成部分"
                    else "转译完成，正在收尾…", 0, 0
                ))
            } catch (_: Throwable) {}
        }

        writeDone(id, File(dir, "$id.result.$ext").absolutePath, out.funcs, out.insns,
            System.currentTimeMillis() - t0, out.fused)
    }

    private fun jobDir() = File(filesDir, DIR).apply { mkdirs() }

    private fun writeProgress(id: String, done: Int, total: Int) {
        try { File(jobDir(), "$id.progress").writeText("$done/$total") } catch (_: Throwable) {}
    }

    private fun writeDone(
        id: String,
        resultPath: String? = null,
        funcs: Int = 0,
        insns: Int = 0,
        ms: Long = 0L,
        fused: Boolean = false,
        error: String? = null
    ) {
        val meta = JSONObject()
            .put("id", id)
            .put("result", resultPath ?: "")
            .put("funcs", funcs)
            .put("insns", insns)
            .put("ms", ms)
            .put("fused", fused)
            .put("error", error ?: "")
        File(jobDir(), "$id.done").writeText(meta.toString())
    }

    private fun buildNotification(title: String, done: Int, total: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "反编译任务", NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        nm.createNotificationChannel(channel)

        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("so文件查看器 · 全量反编译进行中")
            // 用系统自带纯 alpha 图标（彩色 mipmap 在很多 ROM 上会导致通知不显示）
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(pi)
            .setOngoing(true)
        if (total > 0 && done >= 0) {
            b.setProgress(total, done, false)
        } else if (done == 0 && total == 0) {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }
}
