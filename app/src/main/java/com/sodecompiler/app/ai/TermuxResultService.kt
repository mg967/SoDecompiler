package com.sodecompiler.app.ai

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder

/**
 * 接收 Termux 通过 PendingIntent 回传的命令结果。
 * 声明在 Manifest（exported=false），只有我们自己创建的 PendingIntent 能拉起它。
 */
class TermuxResultService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getIntExtra(EXTRA_EXEC_ID, -1) ?: -1
        if (id >= 0) {
            val bundle = intent?.getBundleExtra(TermuxBridge.RESULT_KEY)
            TermuxBridge.deliver(id, bundle)
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        const val EXTRA_EXEC_ID = "exec_id"
    }
}
