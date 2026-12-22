package com.sodecompiler.app.floatwin

import android.content.Context
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream

/**
 * 「抓一次地址」监听器。
 *
 * 原理：Android 10 起普通 App 读不到别的进程的 /proc/net/tcp，要看见网易客户端连了哪儿，
 * 只能把自己装成 VPN 把它的流量接过来。这里只做一件事：读第一个 TCP SYN 包，记下目标
 * IP:端口，然后把包丢弃（不转发）。
 *
 * 所以监听期间网易客户端连不上服务器——这是预期行为。抓到地址后关掉监听，再正常进服。
 * 只接管 com.netease.x19，其它 App 完全不受影响。
 */
class McTraceService : VpnService() {

    private var fd: ParcelFileDescriptor? = null
    private var worker: Thread? = null

    @Volatile private var running = false

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        if (runCatching { fd != null }.getOrDefault(false)) return START_STICKY
        val ok = startCapture()
        if (!ok) stopSelf()
        return START_STICKY
    }

    private fun startCapture(): Boolean {
        return try {
            val b = Builder()
            b.setSession("SoTrace-抓地址")
            b.addAddress("10.8.0.1", 32)
            b.addRoute("0.0.0.0", 0)
            b.setMtu(1500)
            // 只接管网易客户端；找不到这个包名就放弃，绝不接管整机流量
            b.addAllowedApplication("com.netease.x19")
            val p = b.establish() ?: return false
            fd = p
            running = true
            worker = Thread { loop() }.also { it.isDaemon = true; it.start() }
            true
        } catch (e: Exception) {
            Log.w("SoTrace", "start failed: ${e.message}")
            markError(e.message ?: "无法接管网易客户端（没装？）")
            false
        }
    }

    private fun loop() {
        val p = fd ?: return
        val input = FileInputStream(p.fileDescriptor)
        val buf = ByteArray(8192)
        while (running) {
            val n = try { input.read(buf) } catch (e: Exception) { break }
            if (n <= 0) continue
            if (n < 20) continue
            parse(buf, n)
        }
    }

    private fun parse(b: ByteArray, n: Int) {
        val version = (b[0].toInt() and 0xFF) shr 4
        if (version != 4) return
        val ihl = (b[0].toInt() and 0x0F) * 4
        if (ihl < 20 || n < ihl + 14) return
        val proto = b[9].toInt() and 0xFF
        if (proto != 6) return                      // 只看 TCP
        val dst = "${u(b, 16)}.${u(b, 17)}.${u(b, 18)}.${u(b, 19)}"
        if (dst.startsWith("10.") || dst.startsWith("127.") || dst.startsWith("192.168.")) return

        val tcp = ihl
        val sport = ((u(b, tcp) shl 8) or u(b, tcp + 1))
        val dport = ((u(b, tcp + 2) shl 8) or u(b, tcp + 3))
        val flags = u(b, tcp + 13)
        val syn = (flags and 0x02) != 0
        val ack = (flags and 0x10) != 0
        if (!syn || ack) return                      // 只记录"新连接发起"

        if (dport < 1) return
        record("$dst:$dport")
    }

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun record(addr: String) {
        val sp = getSharedPreferences("so_trace", Context.MODE_PRIVATE)
        val old = sp.getString("hits", "") ?: ""
        if (old.lines().any { it.startsWith("$addr ") }) return
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
        val list = (addr + " " + t + "\n" + old).lines().filter { it.isNotBlank() }.take(40)
        sp.edit().putString("hits", list.joinToString("\n")).putLong("last", System.currentTimeMillis()).apply()
    }

    private fun markError(msg: String) {
        getSharedPreferences("so_trace", Context.MODE_PRIVATE)
            .edit().putString("error", msg).apply()
    }

    override fun onDestroy() {
        running = false
        try { worker?.interrupt() } catch (_: Exception) {}
        try { fd?.close() } catch (_: Exception) {}
        fd = null
        super.onDestroy()
    }
}
