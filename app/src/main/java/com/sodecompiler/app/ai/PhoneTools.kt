package com.sodecompiler.app.ai

import android.content.Context
import android.content.Intent
import com.sodecompiler.app.remote.RemoteAccessService
import org.json.JSONObject

/**
 * 让 AI 真的能碰手机：点击 / 滑动 / 按键 / 打开 APP。
 * 每一项都要在「AI 掌控手机」里单独授权，没授权直接返回拒绝原因（不是静默失败）。
 */
object PhoneTools {

    fun run(name: String, a: JSONObject, ctx: Context): String? {
        if (!Caps.on(ctx, Caps.MASTER)) {
            return "已拒绝：用户没有开启「AI 掌控手机」（设置 → AI 掌控手机）。"
        }
        return when (name) {
            "phone_tap" -> tap(ctx, a)
            "phone_swipe" -> swipe(ctx, a)
            "phone_key" -> key(ctx, a)
            "phone_app" -> app(ctx, a)
            else -> null
        }
    }

    private fun svc(ctx: Context, cap: String): Pair<RemoteAccessService?, String?> {
        if (!Caps.allow(ctx, cap)) return null to "已拒绝：没有授权「$cap」。请在设置 → AI 掌控手机里勾选对应项。"
        val s = RemoteAccessService.instance
            ?: return null to "已拒绝：无障碍服务没在运行（先在系统设置里启用 SoDecompiler 的无障碍服务）。"
        return s to null
    }

    private fun tap(ctx: Context, a: JSONObject): String {
        val (s, err) = svc(ctx, Caps.TAP); if (s == null) return err!!
        val x = a.optDouble("x", -1.0)
        val y = a.optDouble("y", -1.0)
        if (x < 0 || y < 0) return "缺少 x / y（单位：像素，可用 phone_key action=ui 先 dump 界面拿坐标）"
        val r = s.tap(x.toFloat(), y.toFloat())
        return "phone_tap(${x.toInt()},${y.toInt()}) → ${if (r.ok) "成功" else "失败"} · ${r.detail}"
    }

    private fun swipe(ctx: Context, a: JSONObject): String {
        val (s, err) = svc(ctx, Caps.OPERATE); if (s == null) return err!!
        val x1 = a.optDouble("x1", -1.0); val y1 = a.optDouble("y1", -1.0)
        val x2 = a.optDouble("x2", -1.0); val y2 = a.optDouble("y2", -1.0)
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return "缺少 x1/y1/x2/y2"
        val ms = a.optInt("ms", 260).toLong()
        val r = s.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), ms)
        return "phone_swipe(${x1.toInt()},${y1.toInt()} → ${x2.toInt()},${y2.toInt()}, ${ms}ms) → ${if (r.ok) "成功" else "失败"} · ${r.detail}"
    }

    private fun key(ctx: Context, a: JSONObject): String {
        val what = a.optString("action").lowercase()
        if (what == "ui" || what == "dump") {
            val s = RemoteAccessService.instance ?: return "无障碍服务没在运行"
            return "当前界面节点：\n" + s.dumpUi(a.optInt("limit", 120))
        }
        val (s, err) = svc(ctx, Caps.OPERATE); if (s == null) return err!!
        return when (what) {
            "back" -> "back → ${s.globalBack().detail}"
            "home" -> "home → ${s.globalHome().detail}"
            "recents" -> "recents → ${s.globalRecents().detail}"
            "text" -> {
                val t = a.optString("text")
                if (t.isEmpty()) return "缺少 text"
                "input → ${s.inputText(t).detail}"
            }
            else -> "不支持的动作：$what（可用 back/home/recents/text/ui）"
        }
    }

    private fun app(ctx: Context, a: JSONObject): String {
        if (!Caps.allow(ctx, Caps.LAUNCH)) return "已拒绝：没有授权「允许打开 APP」。"
        val pkg = a.optString("pkg").trim()
        val label = a.optString("name").trim()
        val target = when {
            pkg.isNotEmpty() -> pkg
            label.isNotEmpty() -> {
                val pm = ctx.packageManager
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(i, 0)
                    .firstOrNull { it.loadLabel(pm)?.toString()?.contains(label, true) == true }
                    ?.activityInfo?.packageName ?: ""
            }
            else -> ""
        }
        if (target.isEmpty()) return "没找到这个 APP（可以先用 phone_app 传 pkg，或用 name 模糊匹配）"
        val i = ctx.packageManager.getLaunchIntentForPackage(target) ?: return "没有启动入口：$target"
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        ctx.startActivity(i)
        return "已打开 $target"
    }
}
