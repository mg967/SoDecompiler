package com.sodecompiler.app.structure

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * 基岩版 RakNet 的「未连接 ping」：一个 UDP 包就能问出这个地址到底是不是 MC 服务器。
 *
 * 用途：房间号解析出一堆候选地址时，靠它判断哪个是真的游戏端口、版本多少、几个人在线。
 * 如果连标准 ping 都不回，那基本可以断定是网易的私有中继（要它自己的握手），
 * 普通协议机器人直接连是进不去的 —— 这个结论本身比瞎试半小时有价值。
 */
object RakNetProbe {

    private val MAGIC = byteArrayOf(
        0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00,
        0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(),
        0xFD.toByte(), 0xFD.toByte(), 0xFD.toByte(), 0xFD.toByte(),
        0x12, 0x34, 0x56, 0x78
    )

    data class Pong(
        val edition: String,
        val motd: String,
        val protocol: Int,
        val version: String,
        val players: Int,
        val max: Int,
        val world: String,
        val mode: String,
        val latencyMs: Int
    )

    /**
     * @return 有响应返回 Pong；超时 / 不是基岩服务器 / 被拦，返回 null
     */
    fun ping(host: String, port: Int, timeoutMs: Int = 1600): Pong? {
        if (host.isBlank() || port !in 1..65535) return null
        var sock: DatagramSocket? = null
        return try {
            val addr = InetAddress.getByName(host)
            sock = DatagramSocket()
            sock.soTimeout = timeoutMs
            val t0 = System.currentTimeMillis()
            val ts = t0
            val buf = ByteArray(33)
            buf[0] = 0x01
            for (i in 0 until 8) buf[1 + i] = ((ts shr (8 * i)) and 0xFF).toByte()
            System.arraycopy(MAGIC, 0, buf, 9, MAGIC.size)
            for (i in 0 until 8) buf[25 + i] = ((0x51ED + i) and 0xFF).toByte()
            sock.send(DatagramPacket(buf, buf.size, InetSocketAddress(addr, port)))

            val inBuf = ByteArray(2048)
            val pkt = DatagramPacket(inBuf, inBuf.size)
            sock.receive(pkt)
            val latency = (System.currentTimeMillis() - t0).toInt()
            parse(pkt.data, pkt.length, latency)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun parse(d: ByteArray, n: Int, latency: Int): Pong? {
        if (n < 35 || d[0] != 0x1C.toByte()) return null
        var off = 1 + 8 + 8 + 16
        if (off + 2 > n) return null
        val len = ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)
        off += 2
        val real = minOf(len, n - off)
        if (real <= 0) return null
        val s = String(d, off, real, Charsets.UTF_8)
        val f = s.split(';')
        if (f.size < 6) return null
        return Pong(
            edition = f.getOrElse(0) { "" },
            motd = f.getOrElse(1) { "" },
            protocol = f.getOrElse(2) { "0" }.toIntOrNull() ?: 0,
            version = f.getOrElse(3) { "" },
            players = f.getOrElse(4) { "0" }.toIntOrNull() ?: 0,
            max = f.getOrElse(5) { "0" }.toIntOrNull() ?: 0,
            world = f.getOrElse(7) { "" },
            mode = f.getOrElse(8) { "" },
            latencyMs = latency
        )
    }

    /** 人话结论，直接丢进日志 */
    fun status(host: String, port: Int): String {
        val p = ping(host, port)
        return if (p == null) {
            "$host:$port 没有回 RakNet 握手。三种可能：\n" +
                "· 端口不对（候选里挑错了）\n" +
                "· 这是网易私有中继，只认它自己的握手，普通协议机器人连不进去\n" +
                "· 网络挡了 UDP"
        } else {
            "$host:$port 在线：" + p.edition + " " + p.version + "（协议 " + p.protocol + "）" +
                "，玩家 " + p.players + "/" + p.max + "，延迟 " + p.latencyMs + "ms" +
                (if (p.world.isNotBlank()) "，世界「" + p.world + "」" else "") +
                (if (p.mode.isNotBlank()) "，模式 " + p.mode else "")
        }
    }
}
