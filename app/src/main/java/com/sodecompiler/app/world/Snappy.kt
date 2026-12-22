package com.sodecompiler.app.world

/**
 * Snappy 解压（只解压，不解压用的那套压缩器）。
 *
 * 为什么需要它：基岩版（含网易版）的存档是 LevelDB，.ldb 里的 data block 默认用 snappy
 * 压缩。不把这个解开，就读不到存档里的 structuretemplate_* 这些结构数据。
 * Android 没有现成的 snappy 实现，这里按格式手写一遍，够用且零依赖。
 */
object Snappy {

    /** 解压一段 snappy 数据；格式不认识时返回 null，调用方可以当作「没压缩」处理 */
    fun decode(input: ByteArray): ByteArray? = try {
        var p = 0
        var len = 0
        var shift = 0
        // 头一个 varint 是解压后的长度
        while (true) {
            if (p >= input.size || shift > 28) throw IllegalStateException("bad varint")
            val b = input[p++].toInt() and 0xFF
            len = len or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        if (len < 0 || len > 256 * 1024 * 1024) throw IllegalStateException("bad size")
        val out = ByteArray(len)
        var o = 0
        while (p < input.size) {
            val tag = input[p++].toInt() and 0xFF
            when (tag and 3) {
                0 -> { // literal
                    var n = (tag shr 2) + 1
                    if (n > 60) {
                        val extra = n - 60
                        n = 0
                        for (i in 0 until extra) {
                            n = n or ((input[p + i].toInt() and 0xFF) shl (8 * i))
                        }
                        n += 1
                        p += extra
                    }
                    if (o + n > out.size) break
                    System.arraycopy(input, p, out, o, n)
                    p += n
                    o += n
                }
                1 -> {
                    val n = 4 + ((tag shr 2) and 0x7)
                    val off = ((tag and 0xE0) shl 3) or (input[p++].toInt() and 0xFF)
                    o = copy(out, o, off, n)
                }
                2 -> {
                    val n = 1 + (tag shr 2)
                    val off = readIntLE(input, p)
                    p += 2
                    o = copy(out, o, off, n)
                }
                else -> {
                    val n = 1 + (tag shr 2)
                    val off = readIntLE(input, p)
                    p += 4
                    o = copy(out, o, off, n)
                }
            }
        }
        out
    } catch (t: Throwable) {
        null
    }

    /** 允许 offset 小于长度（重叠拷贝），所以要逐字节复制而不是 arraycopy */
    private fun copy(out: ByteArray, o: Int, off: Int, n: Int): Int {
        if (off <= 0 || off > o) return o
        var pos = o
        var src = o - off
        repeat(n) {
            if (pos >= out.size) return pos
            out[pos++] = out[src++]
        }
        return pos
    }

    private fun readIntLE(b: ByteArray, p: Int): Int =
        (b[p].toInt() and 0xFF) or
            ((b[p + 1].toInt() and 0xFF) shl 8) or
            ((b[p + 2].toInt() and 0xFF) shl 16) or
            ((b[p + 3].toInt() and 0xFF) shl 24)
}
