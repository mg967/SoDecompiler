package com.sodecompiler.app.ai

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 命令层：在「小小电脑」那台目标机内部直接执行命令并拿回 stdout/stderr/退出码。
 *
 * 依赖目标机上跑了 shellsrv.py（纯 stdlib 的 HTTP 执行服务器，见 AIBridge 目录）。
 * 没装/没跑时，工具会明确返回提示，不会冒充成功。
 *
 * 和 VNC 视觉层分工：命令能做的绝不去点界面；GUI 程序、网页、没有 CLI 的才用 vnc_*。
 */
object RemoteTools {

    data class Cfg(val host: String, val port: Int, val token: String)

    fun cfg(ctx: Context): Cfg {
        val p = ctx.getSharedPreferences("ai_cfg", Context.MODE_PRIVATE)
        return Cfg(
            p.getString("shellHost", "127.0.0.1") ?: "127.0.0.1",
            p.getInt("shellPort", 8770),
            p.getString("shellToken", "") ?: ""
        )
    }

    fun run(name: String, a: JSONObject, ctx: Context): String {
        val c = cfg(ctx)
        val base = "http://${c.host}:${c.port}"
        return try {
            when (name) {
                "remote_status" -> ping(base, c)
                "remote_exec" -> exec(base, c, a)
                else -> "未知工具：$name"
            }
        } catch (t: Throwable) {
            "命令层失败（$base）：${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun req(base: String, path: String, body: JSONObject?, c: Cfg, timeoutMs: Int): JSONObject {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "SoDecompiler")
            if (body != null) {
                requestMethod = "POST"
                doOutput = true
            }
            if (c.token.isNotEmpty()) setRequestProperty("X-Token", c.token)
        }
        try {
            if (body != null) {
                val out = JSONObject(body.toString())
                if (c.token.isNotEmpty()) out.put("t", c.token)
                conn.outputStream.use { it.write(out.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val raw = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.bufferedReader()?.use { it.readText() } ?: "{}"
            return JSONObject(raw)
        } finally {
            conn.disconnect()
        }
    }

    private fun ping(base: String, c: Cfg): String {
        val j = req(base, "/ping", null, c, 6000)
        if (!j.optBoolean("ok", false)) return "命令层不可用（$base）：" + j.optString("error", "无响应")
        return "命令层在线：平台=${j.optString("platform")}，工作目录=${j.optString("cwd")}，Python=${j.optString("py")}，目标 $base"
    }

    private fun exec(base: String, c: Cfg, a: JSONObject): String {
        val cmd = a.optString("cmd").trim()
        if (cmd.isEmpty()) return "缺少 cmd 参数"
        val timeout = a.optInt("timeout", 30).coerceIn(1, 1800)
        val body = JSONObject()
            .put("cmd", cmd)
            .put("timeout", timeout)
        if (a.optString("cwd").isNotBlank()) body.put("cwd", a.optString("cwd"))

        val j = req(base, "/exec", body, c, timeout * 1000 + 5000)
        val out = j.optString("out", "")
        val err = j.optString("err", "")
        val code = j.optInt("code", -1)
        val ms = j.optInt("ms", 0)
        val sb = StringBuilder()
        sb.append("【退出码 $code】${j.optInt("ms", ms)} ms")
        if (j.optString("cwd").isNotBlank()) sb.append("  目录=${j.optString("cwd")}")
        sb.append('\n')
        if (out.isNotBlank()) sb.append(out.trimEnd('\n')).append('\n')
        if (err.isNotBlank()) sb.append("[stderr]\n").append(err.trimEnd('\n')).append('\n')
        if (code != 0) sb.append("注意：退出码非 0 就是失败，先看 stderr，不要说成完成。")
        if (j.optString("error").isNotBlank()) sb.append("\n错误：").append(j.optString("error"))
        return sb.toString().take(20000)
    }
}
