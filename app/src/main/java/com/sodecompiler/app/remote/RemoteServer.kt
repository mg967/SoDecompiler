package com.sodecompiler.app.remote

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 局域网被控端：极简 HTTP 服务（不用 WebSocket，省掉依赖和握手问题）。
 *
 * 安全设计：
 *  1) 只监听本机网卡，且**拒绝所有非私有网段来源**（192.168/10/172.16-31 之外一律 403），
 *     等于把能力锁在同一个 Wi-Fi 里，跨公网连不上。
 *  2) 每个请求都要带 token（面板上显示），错 token 直接 401。
 *  3) 不开端口转发、不上云中转。
 */
object RemoteServer {

    const val PORT = 8787

    @Volatile
    var running = false
        private set

    private var server: ServerSocket? = null
    private val sockets = java.util.ArrayList<ServerSocket>()
    private var pool: java.util.concurrent.ExecutorService? = null
    private var appCtx: Context? = null

    fun token(ctx: Context): String {
        val p = ctx.getSharedPreferences("remote_ctrl", Context.MODE_PRIVATE)
        var t = p.getString("token", "") ?: ""
        if (t.length < 8) {
            t = (1..8).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".random() }.joinToString("")
            p.edit().putString("token", t).apply()
        }
        return t
    }

    fun regenerateToken(ctx: Context): String {
        val t = (1..8).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".random() }.joinToString("")
        ctx.getSharedPreferences("remote_ctrl", Context.MODE_PRIVATE).edit().putString("token", t).apply()
        return t
    }

    /** 本机在局域网里的 IPv4（拿不到就返回 null） */
    fun lanIp(): String? {
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                ni.inetAddresses?.toList()?.forEach { a ->
                    if (a is Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) {
                        return a.hostAddress
                    }
                }
            }
        }
        return null
    }

    fun start(ctx: Context) {
        if (running) return
        appCtx = ctx.applicationContext
        pool = Executors.newFixedThreadPool(4)
        // 8787 为主端口；8080 空闲时也一并监听，避免外部工具按默认端口猜错
        for (p in listOf(PORT, 8080)) {
            runCatching {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(p))
                sockets.add(s)
                RemoteAccessService.addLog("服务监听 $p")
                Thread { acceptLoop(s) }.start()
            }
        }
        running = sockets.isNotEmpty()
        if (!running) {
            RemoteAccessService.addLog("端口绑定失败（可能被占用）")
        }
    }

    /** 实际在监听的端口 */
    fun boundPorts(): String = sockets.map { it.localPort }.sorted().joinToString(",")

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val sock = runCatching { s.accept() }.getOrNull() ?: break
            runCatching { pool?.submit { handle(sock) } }
        }
    }

    fun stop() {
        running = false
        runCatching { sockets.forEach { it.close() } }
        sockets.clear()
        runCatching { server?.close() }
        server = null
        runCatching { pool?.shutdownNow() }
        pool = null
        RemoteAccessService.addLog("服务已停止")
    }

    // ---------------------------------------------------------------- 请求处理

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 8000
            val raw = BufferedInputStream(sock.getInputStream())
            val head = readHead(raw) ?: return
            val lines = head.split("\r\n")
            if (lines.isEmpty()) return
            val first = lines[0].split(" ")
            if (first.size < 2) return
            val method = first[0].uppercase()
            val pathFull = first[1]
            val path = pathFull.substringBefore('?')
            val query = if (pathFull.contains('?')) pathFull.substringAfter('?') else ""

            val headers = HashMap<String, String>()
            lines.drop(1).forEach {
                val i = it.indexOf(':')
                if (i > 0) headers[it.substring(0, i).trim().lowercase()] = it.substring(i + 1).trim()
            }

            // 只允许私有网段
            val remote = sock.inetAddress
            if (!isPrivate(remote)) {
                respond(sock, 403, """{"ok":false,"error":"只允许局域网访问"}""")
                return
            }

            // token 校验（/ping 免校验，方便先确认「服务活着吗」）
            val expect = appCtx?.let { token(it) } ?: ""
            var tk = headers["x-token"] ?: paramsOf(query)["token"]
            var pathUse = path
            if (tk.isNullOrBlank()) {
                // 兼容 /ui/49RXUP3E 这种把 token 拼在路径上的写法
                val seg = path.substringAfterLast('/')
                if (seg.isNotEmpty() && seg == expect) {
                    tk = seg
                    pathUse = path.substringBeforeLast('/').ifBlank { "/" }
                }
            }
            val needTok = pathUse != "/ping"
            if (needTok && tk != expect) {
                respond(sock, 401, """{"ok":false,"error":"token 不正确","hint":"把 token 放 X-Token 头，或直接写在路径上：/ui/<你的口令>"}""")
                return
            }

            val bodyLen = headers["content-length"]?.toIntOrNull() ?: 0
            val body = readBody(raw, bodyLen)

            val out = when (pathUse) {
                "/ping" -> JSONObject()
                    .put("ok", true)
                    .put("device", android.os.Build.MODEL)
                    .put("port", PORT)
                    .put("ports", boundPorts())
                    .put("acc", RemoteAccessService.connected)
                    .put("ime", com.sodecompiler.app.SovTypeIme.isReady())
                    .put("time", System.currentTimeMillis())
                    .toString()
                "/log" -> JSONObject().put("ok", true).put("log", RemoteAccessService.logText(paramsOf(query)["n"]?.toIntOrNull() ?: 40)).toString()
                "/ui.txt", "/uiraw" -> {
                    val svc = RemoteAccessService.instance
                    if (svc == null) "无障碍服务未开启"
                    else uiDump(svc)
                }
                "/ui" -> {
                    val svc = RemoteAccessService.instance
                    if (svc == null) """{"ok":false,"error":"无障碍服务未开启"}"""
                    else {
                        val d = uiDump(svc)
                        if (d.startsWith("ERROR:")) """{"ok":false,"error":${JSONObject.quote(d.removePrefix("ERROR:"))},"acc":${RemoteAccessService.connected}}"""
                        else JSONObject().put("ok", true).put("count", d.lines().size).put("ui", d).toString()
                    }
                }
                "/info" -> JSONObject()
                    .put("ok", true)
                    .put("model", android.os.Build.MODEL)
                    .put("brand", android.os.Build.BRAND)
                    .put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("port", PORT)
                    .put("acc", RemoteAccessService.connected)
                    .toString()
                "/help", "/api", "/routes", "/docs" -> HELP
                "/act" -> act(if (method == "GET") fromQuery(pathUse, query) else body)
                // 兼容「把动作写成路径」的客户端：GET /del?n=1、GET /input?text=abc ……
                "/del", "/delete", "/backspace", "/bs", "/delchar", "/erase", "/remove",
                "/delForward", "/delforward", "/deleteLine", "/delLine", "/delline",
                "/delAll", "/clear", "/input", "/text", "/key", "/keys", "/tap",
                "/launch", "/back", "/home", "/recents", "/replaceAll", "/replaceLine",
                "/action", "/edit" -> act(fromQuery(pathUse, query))
                "/apps" -> """{"ok":true,"apps":${RemoteAccessService.instance?.listApps(paramsOf(query)["q"].orEmpty()) ?: "[]"}}"""
                "/probe" -> {
                    val svc = RemoteAccessService.instance
                    if (svc == null) """{"ok":false,"error":"无障碍服务未开启"}"""
                    else JSONObject().put("ok", true).put("probe", svc.probe()).toString()
                }
                else -> """{"ok":false,"error":"未知接口 $path"}"""
            }
            respond(sock, 200, out, json = !(pathUse == "/ui.txt" || pathUse == "/uiraw"))
        } catch (t: Throwable) {
            RemoteAccessService.addLog("请求异常 ${t.javaClass.simpleName}: ${t.message}")
            runCatching { respond(sock, 500, """{"ok":false,"error":${JSONObject.quote(t.message ?: "内部错误")}}""") }
        } finally {
            runCatching { sock.close() }
        }
    }

    /** 能力清单：给只会 GET 的客户端/AI 一份可直接照抄的接口表 */
    private val HELP = JSONObject()
        .put("ok", true)
        .put("read", "GET /ping（免口令）｜GET /ui ｜GET /ui.txt（纯文本界面）｜GET /log?n=40 ｜GET /apps?q=关键词 ｜GET /probe")
        .put("post", "POST /act，body 为 JSON：{\"action\":\"input\",\"text\":\"abc\"}")
        .put("get_alias", "上面每个动作也能当 GET 用：/input?text=abc、/del?n=3、/deleteLine、/key?text=home,shift+end,del、/tap?x=540&y=1200、/replaceAll?text=新内容")
        .put("actions", "clickText(text) / input(text) / key(text) / del(n) / delForward(n) / deleteLine / delAll / replaceAll(text) / replaceLine(text) / tap(x,y) / swipe(x1,y1,x2,y2) / back / home / recents / launch(package|label) / probe")
        .put("input_escape", "input 里写 \\b 会真的退格删掉一个字（不会塞进控制字符）")
        .put("delete_note", "del / deleteLine 走 InputConnection.deleteSurroundingText，不依赖 Home/Shift+End 硬件按键；回执带 …前文|后文… 快照")
        .put("token", "口令放 X-Token 头；也可直接拼在路径上：/ui/<口令>、/del/3/<口令> 不支持时用 ?token=")
        .toString()

    // ---------------------------------------------------------------- GET 兼容

    /** 把 /del?n=3 这类 GET 请求翻译成 /act 的 JSON 体 */
    private fun fromQuery(path: String, query: String): String {
        val p = paramsOf(query)
        val o = JSONObject()
        val act = p["action"] ?: when (path) {
            "/del", "/delete", "/backspace", "/bs", "/delchar", "/erase", "/remove" -> "del"
            "/delForward", "/delforward" -> "delForward"
            "/deleteLine", "/delLine", "/delline" -> "deleteLine"
            "/delAll", "/clear" -> "delAll"
            "/input", "/text", "/edit" -> "input"
            "/key", "/keys" -> "key"
            "/tap" -> "tap"
            "/launch" -> "launch"
            "/back" -> "back"
            "/home" -> "home"
            "/recents" -> "recents"
            "/replaceAll" -> "replaceAll"
            "/replaceLine" -> "replaceLine"
            else -> ""
        }
        o.put("action", act)
        p["text"]?.let { o.put("text", it) }
        p["n"]?.toIntOrNull()?.let { o.put("n", it) }
        p["x"]?.toDoubleOrNull()?.let { o.put("x", it) }
        p["y"]?.toDoubleOrNull()?.let { o.put("y", it) }
        p["package"]?.let { o.put("package", it) }
        p["label"]?.let { o.put("label", it) }
        return o.toString()
    }

    /** 执行一条动作，body 形如 {"action":"clickText","text":"发送"} */
    private fun act(body: String): String {
        val svc = RemoteAccessService.instance
            ?: return """{"ok":false,"error":"无障碍服务未开启：请在系统设置里授权","detail":"instance=null"}"""
        val o = runCatching { JSONObject(body) }.getOrNull()
            ?: return """{"ok":false,"error":"请求体不是合法 JSON","detail":"body=${body.take(60)}"}"""
        val action = o.optString("action")
        val r: RemoteAccessService.ActResult = when (action) {
            "clickText" -> svc.clickByText(o.optString("text"), o.optBoolean("exact", false))
            "input" -> svc.inputText(o.optString("text"))
            "key" -> svc.keySeq(o.optString("text"))
            "deleteLine", "delLine" -> svc.deleteLine()
            "del", "delete", "backspace" -> svc.deleteChars(o.optInt("n", 1))
            "delForward", "delFwd" -> svc.deleteForward(o.optInt("n", 1))
            "delAll", "clear" -> svc.replaceAllText("")
            "replaceAll" -> svc.replaceAllText(o.optString("text"))
            "replaceLine" -> svc.replaceLine(o.optString("text"))
            "tap" -> svc.tap(o.optDouble("x", 0.0).toFloat(), o.optDouble("y", 0.0).toFloat())
            "swipe" -> svc.swipe(
                o.optDouble("x1", 0.0).toFloat(), o.optDouble("y1", 0.0).toFloat(),
                o.optDouble("x2", 0.0).toFloat(), o.optDouble("y2", 0.0).toFloat()
            )
            "back" -> svc.globalBack()
            "home" -> svc.globalHome()
            "recents" -> svc.globalRecents()
            "probe" -> RemoteAccessService.ActResult(true, svc.probe())
            "launch" -> {
                val given = o.optString("package")
                val label = o.optString("label")
                val pkg = if (given.isNotBlank()) given else resolveByLabel(label)
                if (pkg.isBlank()) {
                    RemoteAccessService.ActResult(false, "找不到应用：package=\"$given\" label=\"$label\"（先 GET /apps?q=关键词）")
                } else {
                    RemoteAccessService.ActResult(launchPkg(pkg), "launch $pkg" + if (label.isNotBlank()) "（$label）" else "")
                }
            }
            else -> {
                RemoteAccessService.addLog("未知动作：$action")
                return """{"ok":false,"error":"不支持的动作 $action","detail":"支持 clickText/input/key/del/delForward/deleteLine/delAll/replaceAll/replaceLine/tap/swipe/back/home/recents/launch/probe/ui"}"""
            }
        }
        RemoteAccessService.addLog("$action ${if (r.ok) "成功" else "失败"} · ${r.detail.take(60)}")
        return JSONObject()
            .put("ok", r.ok)
            .put("action", action)
            .put("detail", r.detail)
            .toString()
    }

    private fun resolveByLabel(label: String): String {
        val ctx = appCtx ?: return ""
        if (label.isBlank()) return ""
        return runCatching {
            val pm = ctx.packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(main, 0)
                .firstOrNull { it.loadLabel(pm)?.toString()?.contains(label, true) == true }
                ?.activityInfo?.packageName.orEmpty()
        }.getOrDefault("")
    }

    private fun launchPkg(pkg: String): Boolean = runCatching {
        val ctx = appCtx ?: return false
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) {
            false
        } else {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            ctx.startActivity(i)
            true
        }
    }.getOrDefault(false)

    // ---------------------------------------------------------------- 工具

    private fun isPrivate(a: InetAddress?): Boolean {
        if (a == null) return false
        if (a.isLoopbackAddress) return true
        val host = a.hostAddress ?: return false
        val ip = host.substringBefore('.').toIntOrNull() ?: return false
        if (ip == 10) return true
        if (ip == 172) {
            val second = host.split(".").getOrNull(1)?.toIntOrNull() ?: return false
            return second in 16..31
        }
        return ip == 192 && host.split(".").getOrNull(1) == "168"
    }

    private fun paramsOf(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        return q.split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to java.net.URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()
    }

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        var last4 = ""
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            last4 = (last4 + b.toChar()).takeLast(4)
            if (last4 == "\r\n\r\n") return sb.toString()
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun readBody(input: InputStream, len: Int): String {
        if (len <= 0) return ""
        val buf = ByteArrayOutputStream()
        var left = len
        val tmp = ByteArray(4096)
        while (left > 0) {
            val n = input.read(tmp, 0, minOf(tmp.size, left))
            if (n <= 0) break
            buf.write(tmp, 0, n)
            left -= n
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    private fun respond(sock: Socket, code: Int, body: String, json: Boolean = true) {
        val out: OutputStream = sock.getOutputStream()
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(if (code == 200) " OK" else " ERR").append("\r\n")
            append("Content-Type: ").append(if (json) "application/json; charset=utf-8" else "text/plain; charset=utf-8").append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
        // 主动半关闭，避免 close() 时带未发完的数据被 RST 掉（curl 会报 exit 23 写失败）
        runCatching { sock.shutdownOutput() }
    }

    /** 抓界面：多次重试（无障碍在跨线程取根节点时偶发返回 null），失败给出原因 */
    private fun uiDump(svc: RemoteAccessService): String {
        repeat(3) {
            val d = runCatching { svc.dumpUi() }.getOrElse { return "ERROR:dumpUi 抛异常：${it.message}" }
            if (d.isNotBlank()) return d
            runCatching { Thread.sleep(150) }
        }
        return "ERROR:界面为空（rootInActiveWindow=null）：屏幕已锁、被遮挡，或无障碍服务刚重启正在初始化"
    }
}
