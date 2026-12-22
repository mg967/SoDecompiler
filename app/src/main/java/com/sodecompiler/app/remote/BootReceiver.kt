package com.sodecompiler.app.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机后把远程常驻服务拉起来（前提是用户开过一次） */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val on = context.getSharedPreferences("remote_ctrl", Context.MODE_PRIVATE)
            .getBoolean("keep", false)
        if (on) runCatching { RemoteKeepService.start(context) }
    }
}
