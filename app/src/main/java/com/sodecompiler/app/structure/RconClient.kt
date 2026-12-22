package com.sodecompiler.app.structure

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 极简 RCON 客户端（Source RCON 协议）。
 * 走服务器后台开放的 RCON 端口，直接把指令灌进去——不用虚拟玩家、不用账号、不用 OP 玩家身份，
 * 发命令不受聊天限速和刷屏检测影响，比机器人快一个数量级。
 */
class RconClient(private val host: String, private val port: Int, private val password: String) : Closeable {

    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var input: DataInputStream? = null
    private var nextId = 1

    /** 返回空串表示连上了；否则是错误原因 */
    fun connect(timeoutMs: Int = 10000): String {
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = 20000
            socket = s
            out = DataOutputStream(s.getOutputStream())
            input = DataInputStream(s.getInputStream())
            writePacket(3, password)
            val r = readPacket()
            if (r == null) "RCON 没有响应" else if (r.first == -1) "RCON 认证失败（密码不对）" else ""
        } catch (e: Exception) {
            "连不上 RCON $host:$port —— ${e.message}"
        }
    }

    private fun writePacket(type: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val id = nextId++
        val o = out ?: throw IllegalStateException("未连接")
        o.writeInt(4 + 4 + bytes.size)
        o.writeInt(id)
        o.writeInt(type)
        o.write(bytes)
        o.flush()
    }

    private fun readPacket(): Pair<Int, String>? {
        val i = input ?: return null
        val len = i.readInt()
        if (len < 10) return null
        val id = i.readInt()
        val type = i.readInt()
        val bodyLen = len - 8
        val buf = ByteArray(bodyLen)
        if (bodyLen > 0) i.readFully(buf)
        return id to String(buf, Charsets.UTF_8)
    }

    /** 单条指令，返回服务器回显（多包会拼接） */
    fun command(cmd: String): String {
        writePacket(2, cmd)
        val sb = StringBuilder()
        while (true) {
            val p = readPacket() ?: break
            if (p.second.isEmpty() && sb.isNotEmpty()) break
            if (p.second.isEmpty()) break
            sb.append(p.second)
            if (sb.length > 200_000) break
        }
        return sb.toString()
    }

    override fun close() {
        try { out?.flush() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }
}
