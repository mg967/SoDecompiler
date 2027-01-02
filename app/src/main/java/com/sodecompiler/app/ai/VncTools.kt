package com.sodecompiler.app.ai

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File

/**
 * VNC 桌面操作工具（「AI 之眼 / AI 之手」）。
 * 对应 AiTools.definitions 里的 vnc_* 工具；真正干活的是 VncRemote。
 */
object VncTools {

    fun run(name: String, a: JSONObject, ctx: Context): String {
        val cfg = VncRemote.cfg(ctx)
        VncLog.add("工具 $name ${a.toString().take(180)}")
        return try {
            when (name) {
                "vnc_status" -> status(cfg)
                "vnc_shot" -> shot(ctx, cfg, a.optInt("width", 1100))
                "vnc_click" -> {
                    val (x, y) = VncRemote.mapXY(a.optInt("x", 0), a.optInt("y", 0))
                    VncRemote.connect(cfg)
                    VncRemote.click(x, y, a.optInt("button", 1))
                    "已点击 ($x,$y) button=${a.optInt("button", 1)}"
                }
                "vnc_double" -> {
                    val (x, y) = VncRemote.mapXY(a.optInt("x", 0), a.optInt("y", 0))
                    VncRemote.connect(cfg)
                    VncRemote.doubleClick(x, y)
                    "已双击 ($x,$y)"
                }
                "vnc_move" -> {
                    val (x, y) = VncRemote.mapXY(a.optInt("x", 0), a.optInt("y", 0))
                    VncRemote.connect(cfg)
                    VncRemote.pointer(0, x, y)
                    "鼠标已移动到 ($x,$y)（未点击）"
                }
                "vnc_type" -> {
                    val t = a.optString("text")
                    if (t.isEmpty()) "缺少 text" else {
                        VncRemote.connect(cfg)
                        VncRemote.typeText(t)
                        "已输入 ${t.length} 个字符"
                    }
                }
                "vnc_key" -> {
                    val c = a.optString("combo")
                    if (c.isEmpty()) "缺少 combo" else {
                        VncRemote.connect(cfg)
                        VncRemote.keyCombo(c)
                        "已发送 $c"
                    }
                }
                "vnc_drag" -> {
                    val (x1, y1) = VncRemote.mapXY(a.optInt("x1", 0), a.optInt("y1", 0))
                    val (x2, y2) = VncRemote.mapXY(a.optInt("x2", 0), a.optInt("y2", 0))
                    VncRemote.connect(cfg)
                    VncRemote.drag(x1, y1, x2, y2)
                    "已拖拽 ($x1,$y1) → ($x2,$y2)"
                }
                "vnc_scroll" -> {
                    val (x, y) = VncRemote.mapXY(a.optInt("x", 0), a.optInt("y", 0))
                    VncRemote.connect(cfg)
                    VncRemote.scroll(x, y, a.optInt("dy", 1))
                    "已在 ($x,$y) 滚动 ${a.optInt("dy", 1)} 格"
                }
                else -> null
            } ?: "未知工具：$name"
        } catch (t: Throwable) {
            VncLog.add("工具 $name 失败", t)
            VncRemote.closeQuiet()
            "VNC 失败：${t.message ?: t.javaClass.simpleName}（详情见 AI 之眼 → 详细日志）"
        }
    }

    private fun status(c: VncRemote.Cfg): String = buildString {
        append("VNC 目标：").append(c.host).append(':').append(c.port)
        append(c.password.isEmpty().let { if (it) "（无密码）" else "（有密码）" })
        append('\n')
        if (VncRemote.isConnected()) {
            append("已连接 · 桌面 ").append(VncRemote.desktopName)
            append(" · ").append(VncRemote.width).append('x').append(VncRemote.height)
        } else {
            append("未连接（第一次调用 vnc_shot/click 时会自动连）")
        }
    }

    private fun shot(ctx: Context, c: VncRemote.Cfg, maxW: Int): String {
        val (b64, w, h) = VncRemote.shot(c, maxW.coerceIn(320, 2000))
        // 存一份到工作区，用户/模型都能回头看
        runCatching {
            val f = File(com.sodecompiler.app.term.PtyTerminal.workspace(ctx), "vnc_shot.jpg")
            f.writeBytes(Base64.decode(b64, Base64.NO_WRAP))
        }
        VncRemote.setPendingShot(b64, "vnc_shot ${w}x$h")
        val vision = VncRemote.visionEnabled(ctx)
        return buildString {
            append("截图成功：真实分辨率 ").append(VncRemote.width).append('x').append(VncRemote.height)
            append("，送给模型的图 ").append(w).append('x').append(h)
            if (vision) {
                append("\n这张图已作为图片消息附在下一轮请求里，直接看图判断。")
                append("点击时可以直接用你在这张图上读到的坐标（App 会自动换算成真实像素）。")
            } else {
                append("\n注意：设置里没开「截图发给 AI（需要支持视觉的模型）」，所以你看不到图。")
                append("只能靠 vnc_key 操作或让用户开这个开关。")
            }
        }
    }
}
