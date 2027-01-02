package com.sodecompiler.app.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 内置 VNC(RFB 3.8) 客户端 —— 「AI 之眼 / AI 之手」的底座。
 *
 * 目标可以是手机上任何对外开了 VNC 的东西：小小电脑、TinyVNC、x11vnc、
 * 远程 Windows 桌面。协议本身只认识「像素 + 鼠标 + 键盘」，所以不分系统。
 *
 * 只依赖标准库 + android.graphics（PNG 编码用 Bitmap.compress）。
 * 全部是阻塞 IO，调用方必须在 IO 线程（Dispatchers.IO）里用。
 */

/**
 * VNC 详细日志（环形缓冲，最多 500 条）。
 * 出问题就一键复制发出去，里面已经带设备型号、系统版本、App 版本、协议细节和完整异常栈。
 */
object VncLog {
    private val buf = ArrayDeque<String>()
    private const val MAX = 500
    private val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    @Synchronized
    fun add(msg: String) {
        val t = fmt.format(java.util.Date())
        buf.addLast("$t  $msg")
        while (buf.size > MAX) buf.removeFirst()
    }

    @Synchronized
    fun add(tag: String, t: Throwable) {
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        add("$tag 异常: " + sw.toString().trim().replace("\n", "\n    "))
    }

    @Synchronized
    fun clear() = buf.clear()

    @Synchronized
    fun size(): Int = buf.size

    @Synchronized
    fun dump(): String {
        val sb = StringBuilder()
        sb.append("===== SoDecompiler VNC 诊断日志 =====\n")
        sb.append("时间: ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append('\n')
        sb.append("设备: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
          .append(" / Android ").append(android.os.Build.VERSION.RELEASE)
          .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(") / ")
          .append(android.os.Build.SUPPORTED_ABIS.joinToString(",")).append('\n')
        sb.append("连接: ").append(
            if (VncRemote.isConnected()) "已连接 ${VncRemote.width}x${VncRemote.height} [${VncRemote.desktopName}]"
            else "未连接"
        ).append('\n')
        sb.append("日志条数: ").append(buf.size).append('\n')
        sb.append("------------------------------------\n")
        for (l in buf) sb.append(l).append('\n')
        return sb.toString()
    }
}

object VncRemote {

    private val lock = Any()
    private var sock: Socket? = null
    private var din: DataInputStream? = null
    private var out: OutputStream? = null

    var width = 0; private set
    var height = 0; private set
    var desktopName = ""; private set

    /** 最近一次截图（JPEG/PNG base64），给 AiPanel 自动附带用 */
    @Volatile var pendingShotB64: String? = null
        private set
    @Volatile var pendingShotNote: String = ""

    /** 最近一次截图送给模型时的尺寸（用来把模型给的坐标换算回真实像素） */
    @Volatile var lastOutW = 0; private set
    @Volatile var lastOutH = 0; private set

    /** 模型按「看到的那张图」给的坐标 -> 真实 VNC 像素坐标 */
    fun mapXY(x: Int, y: Int): Pair<Int, Int> {
        if (lastOutW <= 0 || lastOutH <= 0) return x to y
        if (x <= lastOutW && y <= lastOutH) {
            val fx = width.toFloat() / lastOutW
            val fy = height.toFloat() / lastOutH
            return (x * fx).toInt() to (y * fy).toInt()
        }
        return x.coerceIn(0, width - 1) to y.coerceIn(0, height - 1)
    }

    /** 供工具层写入待附带的截图 */
    fun setPendingShot(b64: String?, note: String = "") {
        pendingShotB64 = b64
        pendingShotNote = note
    }

    fun takeShot(): String? {
        val s = pendingShotB64
        pendingShotB64 = null
        pendingShotNote = ""
        return s
    }

    // ------------------------------------------------------------ 配置
    data class Cfg(val host: String, val port: Int, val password: String)

    fun cfg(ctx: Context): Cfg {
        val p = ctx.getSharedPreferences("ai_cfg", Context.MODE_PRIVATE)
        return Cfg(
            p.getString("vncHost", "127.0.0.1") ?: "127.0.0.1",
            p.getInt("vncPort", 5904),
            p.getString("vncPass", "12345678") ?: "12345678"
        )
    }

    fun visionEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("ai_cfg", Context.MODE_PRIVATE).getBoolean("vncVision", false)

    fun isConnected(): Boolean = sock?.isConnected == true && !(sock?.isClosed ?: true)

    // ------------------------------------------------------------ 连接
    private fun io(): DataInputStream = din ?: throw IllegalStateException("VNC 未连接")
    private fun os(): OutputStream = out ?: throw IllegalStateException("VNC 未连接")

    fun connect(c: Cfg) {
        synchronized(lock) {
            if (isConnected()) return
            closeQuiet()
            VncLog.add("连接 ${c.host}:${c.port}（密码${if (c.password.isEmpty()) "无" else "有"}）")
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(c.host, c.port), 6000)
            s.soTimeout = 25000
            val d = DataInputStream(s.getInputStream().buffered(64 * 1024))
            val o = s.getOutputStream()

            // 版本握手
            val ver = ByteArray(12)
            d.readFully(ver)
            val v = String(ver, Charsets.US_ASCII)
            VncLog.add("服务端版本: " + v.trim())
            if (!v.startsWith("RFB ")) throw IllegalStateException("不是 VNC 服务（返回 $v）")
            o.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII)); o.flush()

            val n = d.readUnsignedByte()
            if (n == 0) {
                val len = d.readInt()
                val msg = ByteArray(len); d.readFully(msg)
                throw IllegalStateException("服务器拒绝连接：" + String(msg, Charsets.UTF_8))
            }
            val types = ByteArray(n); d.readFully(types)
            VncLog.add("认证方式: " + types.joinToString(","))
            val hasNone = types.any { it.toInt() == 1 }
            val hasVnc = types.any { it.toInt() == 2 }
            when {
                hasNone -> o.write(1)
                hasVnc -> {
                    if (c.password.isEmpty()) throw IllegalStateException(
                        "这台 VNC 设了密码，先在设置里填「VNC 密码」（VNC 协议最多 8 位）")
                    o.write(2); o.flush()
                    o.write(desResponse(c.password, ByteArray(16).also { d.readFully(it) })); o.flush()
                }
                else -> throw IllegalStateException("不支持的认证方式：" + types.joinToString())
            }
            o.flush()
            val sec = d.readInt()
            if (sec != 0) throw IllegalStateException("VNC 认证失败（密码不对？）")

            o.write(1); o.flush()                      // ClientInit shared
            val w = d.readUnsignedShort(); val h = d.readUnsignedShort()
            val pf = ByteArray(16); d.readFully(pf)
            val nlen = d.readInt(); val nb = ByteArray(nlen); d.readFully(nb)
            width = w; height = h; desktopName = String(nb, Charsets.UTF_8)
            VncLog.add("ServerInit: ${w}x$h name=[$desktopName]")

            // 统一像素格式：32bpp 真彩，BGRA 字节序
            val msg = ByteArray(20)
            msg[0] = 0                    // SetPixelFormat
            msg[4] = 32                   // bpp
            msg[5] = 24                   // depth
            msg[7] = 1                    // truecolor
            msg[8] = 0; msg[9] = -1       // rmax 255（16 位大端：高字节 0、低字节 255）
            msg[10] = 0; msg[11] = -1     // gmax
            msg[12] = 0; msg[13] = -1     // bmax
            msg[14] = 16                  // rshift
            msg[15] = 8                   // gshift
            msg[16] = 0                   // bshift
            o.write(msg)
            // SetEncodings: Raw + DesktopSize 伪编码
            o.write(byteArrayOf(2, 0, 0, 2,
                0, 0, 0, 0,
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21.toByte()))  // -223 = 0xFFFFFF21 伪编码 DesktopSize
            o.flush()

            sock = s; din = d; out = o
            VncLog.add("握手完成，像素格式已设为 32bpp BGRA，编码 Raw+DesktopSize")
        }
    }

    fun closeQuiet() {
        runCatching { sock?.close() }
        sock = null; din = null; out = null
    }

    private fun ensure(c: Cfg) {
        if (!isConnected()) connect(c)
    }

    // ------------------------------------------------------------ 截屏
    /** 返回 JPEG base64（长边限制 maxW）+ 实际像素 */
    fun shot(c: Cfg, maxW: Int = 1100, jpegQuality: Int = 78): Triple<String, Int, Int> {
        synchronized(lock) {
            ensure(c)
            val o = os(); val d = io()
            val req = ByteArray(10)
            req[0] = 3                       // FramebufferUpdateRequest
            req[1] = 0                       // incremental=0 全帧
            putU16(req, 2, 0); putU16(req, 4, 0)
            putU16(req, 6, width); putU16(req, 8, height)
            o.write(req); o.flush()
            VncLog.add("已发全帧请求 ${width}x$height，等待服务端消息")

            val t = d.readUnsignedByte()
            VncLog.add("服务端消息类型=$t")
            if (t != 0) throw IllegalStateException("意外的 VNC 消息 $t（Bell/ServerCutText 暂未处理）")
            d.readUnsignedByte()
            val rects = d.readUnsignedShort()
            val w = width; val h = height
            val pixels = IntArray(w * h) { 0xFF000000.toInt() }
            for (i in 0 until rects) {
                val rx = d.readUnsignedShort(); val ry = d.readUnsignedShort()
                val rw = d.readUnsignedShort(); val rh = d.readUnsignedShort()
                val enc = d.readInt()
                if (enc == -223) {                       // DesktopSize：分辨率变了
                    width = rw; height = rh
                    throw IllegalStateException("分辨率变化为 ${rw}x$rh，请重试")
                }
                if (enc != 0) throw IllegalStateException("收到未支持的编码 $enc")
                val row = ByteArray(rw * 4)
                for (y in 0 until rh) {
                    d.readFully(row)
                    val py = ry + y
                    if (py >= h) continue
                    var si = 0
                    var px = rx
                    while (px < rx + rw && px < w) {
                        val b = row[si].toInt() and 0xFF
                        val g = row[si + 1].toInt() and 0xFF
                        val r = row[si + 2].toInt() and 0xFF
                        pixels[py * w + px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        si += 4; px++
                    }
                }
            }
            VncLog.add("帧: ${w}x$h, $rects 个矩形")
            var bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
            var outW = w; var outH = h
            if (w > maxW) {
                val s = maxW.toFloat() / w
                outW = maxW; outH = Math.max(1, (h * s).toInt())
                bmp = Bitmap.createScaledBitmap(bmp, outW, outH, true)
            }
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos)
            bmp.recycle()
            val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            lastOutW = outW; lastOutH = outH
            VncLog.add("截图完成: 输出 ${outW}x$outH, base64 ${b64.length / 1024} KB")
            return Triple(b64, outW, outH)
        }
    }

    // ------------------------------------------------------------ 输入
    fun pointer(mask: Int, x: Int, y: Int) {
        synchronized(lock) {
            val o = os()
            val m = ByteArray(6)
            m[0] = 5
            m[1] = mask.toByte()
            putU16(m, 2, x.coerceIn(0, maxOf(1, width - 1)))
            putU16(m, 4, y.coerceIn(0, maxOf(1, height - 1)))
            o.write(m); o.flush()
            VncLog.add("pointer mask=$mask ($x,$y)")
        }
    }

    fun click(x: Int, y: Int, button: Int = 1) {
        pointer(0, x, y); Thread.sleep(25)
        pointer(button, x, y); Thread.sleep(55)
        pointer(0, x, y)
    }

    fun doubleClick(x: Int, y: Int) {
        click(x, y); Thread.sleep(90); click(x, y)
    }

    fun drag(x1: Int, y1: Int, x2: Int, y2: Int, steps: Int = 12) {
        pointer(0, x1, y1); Thread.sleep(25)
        pointer(1, x1, y1)
        for (i in 1..steps) {
            pointer(1, x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps)
            Thread.sleep(20)
        }
        pointer(0, x2, y2)
    }

    fun scroll(x: Int, y: Int, dy: Int) {
        pointer(0, x, y)
        val mask = if (dy > 0) 8 else 16
        repeat(kotlin.math.abs(dy)) {
            pointer(mask, x, y); pointer(0, x, y); Thread.sleep(25)
        }
    }

    private fun key(down: Boolean, keysym: Int) {
        synchronized(lock) {
            val o = os()
            val m = ByteArray(8)
            m[0] = 4
            m[1] = if (down) 1 else 0
            m[4] = ((keysym ushr 24) and 0xFF).toByte()
            m[5] = ((keysym ushr 16) and 0xFF).toByte()
            m[6] = ((keysym ushr 8) and 0xFF).toByte()
            m[7] = (keysym and 0xFF).toByte()
            o.write(m); o.flush()
            VncLog.add("key ${if (down) "down" else "up"} 0x" + Integer.toHexString(keysym))
        }
    }

    fun typeText(text: String, delayMs: Long = 12) {
        for (ch in text) {
            when (ch) {
                '\n' -> tap(0xFF0D)
                '\t' -> tap(0xFF09)
                else -> {
                    val cp = ch.code
                    tap(if (cp < 0x80) cp else 0x01000000 + cp)
                }
            }
            Thread.sleep(delayMs)
        }
    }

    private fun tap(keysym: Int) { key(true, keysym); key(false, keysym) }

    fun keyCombo(combo: String) {
        val parts = combo.replace(" ", "").split("+").filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        val mods = parts.dropLast(1).mapNotNull { KEYSYMS[it.lowercase()] }
        mods.forEach { key(true, it) }
        Thread.sleep(40)
        val last = parts.last()
        val ks = KEYSYMS[last.lowercase()] ?: if (last.length == 1) last[0].code else null
        if (ks != null) { key(true, ks); Thread.sleep(35); key(false, ks) }
        Thread.sleep(35)
        mods.reversed().forEach { key(false, it) }
    }

    private val KEYSYMS = mapOf(
        "ctrl" to 0xFFE3, "control" to 0xFFE3, "alt" to 0xFFE9, "shift" to 0xFFE1,
        "win" to 0xFFEB, "super" to 0xFFEB, "meta" to 0xFFEB, "cmd" to 0xFFEB,
        "enter" to 0xFF0D, "return" to 0xFF0D, "tab" to 0xFF09,
        "esc" to 0xFF1B, "escape" to 0xFF1B, "backspace" to 0xFF08,
        "delete" to 0xFFFF, "insert" to 0xFF63, "space" to 0x20,
        "home" to 0xFF50, "end" to 0xFF57, "pageup" to 0xFF55, "pagedown" to 0xFF56,
        "left" to 0xFF51, "up" to 0xFF52, "right" to 0xFF53, "down" to 0xFF54,
        "capslock" to 0xFFE5, "printscreen" to 0xFF61, "menu" to 0xFF67,
        "f1" to 0xFFBE, "f2" to 0xFFBF, "f3" to 0xFFC0, "f4" to 0xFFC1,
        "f5" to 0xFFC2, "f6" to 0xFFC3, "f7" to 0xFFC4, "f8" to 0xFFC5,
        "f9" to 0xFFC6, "f10" to 0xFFC7, "f11" to 0xFFC8, "f12" to 0xFFC9
    )

    /** VNC 认证：DES 用密码（8 字节、每字节比特反转）加密 16 字节挑战 */
    private fun desResponse(password: String, challenge: ByteArray): ByteArray {
        val pw = ByteArray(8)
        val raw = password.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until minOf(8, raw.size)) pw[i] = reverseBits(raw[i])
        val c = Cipher.getInstance("DES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(pw, "DES"))
        return c.doFinal(challenge)
    }

    private fun reverseBits(b: Byte): Byte {
        var v = b.toInt() and 0xFF
        var r = 0
        repeat(8) { r = (r shl 1) or (v and 1); v = v shr 1 }
        return r.toByte()
    }

    private fun putU16(a: ByteArray, off: Int, v: Int) {
        a[off] = ((v shr 8) and 0xFF).toByte()
        a[off + 1] = (v and 0xFF).toByte()
    }
}
