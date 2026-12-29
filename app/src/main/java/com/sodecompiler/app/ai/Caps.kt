package com.sodecompiler.app.ai

import android.content.Context

/**
 * 「AI 掌控手机」的权限开关。
 *
 * 全部默认关闭，必须用户在设置里逐项打开；打开前会弹一次高风险提示
 * （非常消耗余额、非常消耗对话长度）。任何一项关闭，对应工具会直接拒绝执行。
 */
object Caps {

    const val MASTER = "cap_master"        // 总开关（AI 掌控手机）
    const val OPERATE = "cap_operate"      // 操作手机：点击 / 滑动 / 返回 / 主页
    const val TAP = "cap_tap"              // 模拟用户点击（单独一项，便于只放行一半）
    const val LAUNCH = "cap_launch"        // 允许打开其它 APP
    const val FS = "cap_fs"                // 访问手机目录、生成文件并运行
    const val EYES = "cap_eyes"            // 桌面悬浮窗「AI 之眼」
    const val KEEPALIVE = "cap_keepalive"  // 防死亡：预算耗尽自动续跑

    private fun sp(ctx: Context) = ctx.getSharedPreferences("ai_caps", Context.MODE_PRIVATE)

    fun on(ctx: Context, key: String): Boolean = sp(ctx).getBoolean(key, false)

    fun set(ctx: Context, key: String, v: Boolean) {
        sp(ctx).edit().putBoolean(key, v).apply()
    }

    /** 总开关关着时，所有细分权限一律视为关闭 */
    fun allow(ctx: Context, key: String): Boolean = on(ctx, MASTER) && on(ctx, key)

    fun keepAlive(ctx: Context, fallback: Boolean = false): Boolean {
        val sp = sp(ctx)
        return sp.getBoolean(KEEPALIVE, fallback)
    }

    fun summary(ctx: Context): String {
        if (!on(ctx, MASTER)) return "关着：AI 只会回答你，不会自己循环，也不会碰手机"
        val parts = ArrayList<String>()
        if (on(ctx, OPERATE)) parts.add("操作手机")
        if (on(ctx, TAP)) parts.add("模拟点击")
        if (on(ctx, LAUNCH)) parts.add("打开 APP")
        if (on(ctx, FS)) parts.add("任意目录读写+运行")
        if (on(ctx, EYES)) parts.add("悬浮窗之眼")
        if (on(ctx, KEEPALIVE)) parts.add("防死亡续跑")
        return if (parts.isEmpty()) "已开启总开关，但所有细分权限都关着" else parts.joinToString(" · ")
    }
}
