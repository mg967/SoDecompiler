package com.sodecompiler.app.world

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Inflater

/**
 * 直接读基岩版 / 网易版存档的 LevelDB 目录（db/）。
 *
 * 存档里的方块数据、结构模板（structuretemplate_*）、实体的数据全在这个库里面，
 * 不在目录里以独立文件存在——这也是「想把结构导出，结果发现它在存档文件夹里拿不出来」的原因。
 *
 * 只做读：.ldb（SSTable）用随机访问逐块读（不整文件读进内存，手机上一个世界几十上百 MB），
 * .log（write-ahead journal）整个读（通常几 MB）。不依赖任何第三方库。
 */
object LevelDb {

    private const val BLOCK_SIZE = 32768
    private const val FOOTER_SIZE = 48
    private const val MAX_JOURNAL = 96L * 1024 * 1024

    /** 读整个 db 目录；log 比 ldb 新，所以先读 log，同一个 key 只回一次 */
    fun read(dir: File, onKv: (String, ByteArray) -> Unit) {
        readFiltered(dir, null, onKv)
    }

    /** 只取前缀匹配的 key，省得把几十 MB 的方块数据全过一遍回调 */
    fun readByPrefix(dir: File, prefix: String, onKv: (String, ByteArray) -> Unit) {
        readFiltered(dir, prefix, onKv)
    }

    private fun readFiltered(dir: File, prefix: String?, onKv: (String, ByteArray) -> Unit) {
        if (!dir.isDirectory) return
        val emit: (String, ByteArray) -> Unit = { k, v ->
            if (prefix == null || k.startsWith(prefix)) onKv(k, v)
        }
        val logs = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }?.sortedBy { it.name } ?: emptyList()
        for (f in logs) readJournal(f, emit)
        // .ldb 编号越大越新；结构这类 key 在多个文件里不会重复，直接全读
        val tables = dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".ldb") || f.name.endsWith(".sst"))
        }?.sortedByDescending { it.name } ?: emptyList()
        for (f in tables) readTable(f, emit)
    }

    /* ---------------------------------------------------------------- .ldb */

    private fun readTable(f: File, onKv: (String, ByteArray) -> Unit) {
        runCatching {
            RandomAccessFile(f, "r").use { raf ->
                val total = raf.length()
                if (total < FOOTER_SIZE) return@use
                val footer = ByteArray(FOOTER_SIZE)
                raf.seek(total - FOOTER_SIZE)
                raf.readFully(footer)
                // footer = metaindex handle(2 varint) + index handle(2 varint) + magic(8B) + padding
                val cur = Cursor(footer, 0)
                cur.varint()
                cur.varint()
                val indexOff = cur.varint()
                val indexSize = cur.varint()
                val indexBlock = readBlock(raf, indexOff, indexSize) ?: return@use
                // index 里每个 entry 的 value 就是 data block 的位置（两个 varint）
                walkBlock(indexBlock) { _, value ->
                    val bc = Cursor(value, 0)
                    val off = bc.varint()
                    val size = bc.varint()
                    val block = readBlock(raf, off, size)
                    if (block != null) walkBlock(block, onKv)
                }
            }
        }
    }

    /** 一个 block = 数据 + 5 字节 trailer（1 字节压缩类型 + 4 字节 crc） */
    private fun readBlock(raf: RandomAccessFile, off: Long, size: Long): ByteArray? {
        if (off < 0 || size <= 5) return null
        if (off >= raf.length()) return null
        val n = (size - 5).toInt()
        if (n <= 0) return null
        raf.seek(off)
        val raw = ByteArray(n)
        raf.readFully(raw)
        raf.seek(off + n)
        val type = raf.readByte().toInt() and 0xFF
        return when (type) {
            0 -> raw
            1 -> Snappy.decode(raw)
            2 -> inflate(raw)
            else -> raw
        }
    }

    /** block 内部：prefix-compressed entries，尾部是 restarts 数组 */
    private fun walkBlock(block: ByteArray, onKv: (String, ByteArray) -> Unit) {
        if (block.size < 4) return
        val numRestarts = readIntLE(block, block.size - 4)
        val limit = block.size - 4 - 4 * numRestarts
        if (limit <= 0) return
        var p = 0
        var prev = ByteArray(0)
        while (p < limit) {
            val shared = readVarInt(block, p) ?: return
            p = shared.second
            val nonShared = readVarInt(block, p) ?: return
            p = nonShared.second
            val valueLen = readVarInt(block, p) ?: return
            p = valueLen.second
            if (p + nonShared.first + valueLen.first > block.size) return
            val key = ByteArray(shared.first + nonShared.first)
            if (shared.first > 0 && prev.isNotEmpty()) {
                System.arraycopy(prev, 0, key, 0, minOf(shared.first, prev.size))
            }
            System.arraycopy(block, p, key, shared.first, nonShared.first)
            p += nonShared.first
            val value = block.copyOfRange(p, p + valueLen.first)
            p += valueLen.first
            prev = key
            onKv(String(key, Charsets.UTF_8), value)
        }
    }

    /* ---------------------------------------------------------------- .log */

    private fun readJournal(f: File, onKv: (String, ByteArray) -> Unit) {
        if (f.length() > MAX_JOURNAL) return
        runCatching {
            val data = f.readBytes()
            var p = 0
            var pending: ByteArray? = null
            var prevKey = ByteArray(0)
            while (p + 7 <= data.size) {
                val len = (data[p + 4].toInt() and 0xFF) or ((data[p + 5].toInt() and 0xFF) shl 8)
                val type = data[p + 6].toInt() and 0xFF
                val start = p + 7
                val end = start + len
                if (len <= 0 || end > data.size) {
                    // 块尾对齐：跳到下一个 32KB 边界
                    p = (p / BLOCK_SIZE + 1) * BLOCK_SIZE
                    continue
                }
                when (type) {
                    1 -> prevKey = emitRecord(data, start, end, prevKey, onKv)          // FULL
                    2 -> pending = data.copyOfRange(start, end)                          // FIRST
                    3 -> {                                                            // MIDDLE
                        if (pending != null) pending = pending!! + data.copyOfRange(start, end)
                    }
                    4 -> {                                                            // LAST
                        val buf = (pending ?: ByteArray(0)) + data.copyOfRange(start, end)
                        pending = null
                        prevKey = emitRecord(buf, 0, buf.size, prevKey, onKv)
                    }
                }
                p += 7 + len
            }
        }
    }

    /** journal record: shared|non_shared|value_len varint + key delta + value；返回本条 key 供下一条复用前缀 */
    private fun emitRecord(
        b: ByteArray, start: Int, end: Int, prev: ByteArray,
        onKv: (String, ByteArray) -> Unit
    ): ByteArray {
        val shared = readVarInt(b, start) ?: return prev
        var p = shared.second
        val nonShared = readVarInt(b, p) ?: return prev
        p = nonShared.second
        val valueLen = readVarInt(b, p) ?: return prev
        p = valueLen.second
        if (p + nonShared.first > end) return prev
        val key = ByteArray(shared.first + nonShared.first)
        if (shared.first > 0 && prev.isNotEmpty()) {
            System.arraycopy(prev, 0, key, 0, minOf(shared.first, prev.size))
        }
        System.arraycopy(b, p, key, shared.first, nonShared.first)
        p += nonShared.first
        val vEnd = minOf(p + valueLen.first, end)
        val value = b.copyOfRange(p, vEnd)
        if (value.isNotEmpty()) onKv(String(key, Charsets.UTF_8), value)
        return key
    }

    /* ------------------------------------------------------------- 工具 */

    private class Cursor(val b: ByteArray, var p: Int) {
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (p >= b.size || shift > 63) return result
                val x = b[p++].toInt() and 0xFF
                result = result or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return result
                shift += 7
            }
        }
    }

    private fun readVarInt(b: ByteArray, start: Int): Pair<Int, Int>? {
        var p = start
        var result = 0
        var shift = 0
        while (p < b.size) {
            val x = b[p++].toInt() and 0xFF
            result = result or ((x and 0x7F) shl shift)
            if (x and 0x80 == 0) return result to p
            shift += 7
            if (shift > 28) return null
        }
        return null
    }

    private fun readIntLE(b: ByteArray, p: Int): Int =
        (b[p].toInt() and 0xFF) or
            ((b[p + 1].toInt() and 0xFF) shl 8) or
            ((b[p + 2].toInt() and 0xFF) shl 16) or
            ((b[p + 3].toInt() and 0xFF) shl 24)

    private fun inflate(raw: ByteArray): ByteArray? = runCatching {
        val inf = Inflater()
        inf.setInput(raw)
        val out = ByteArray(raw.size * 8 + 4096)
        val n = inf.inflate(out)
        inf.end()
        if (n <= 0) null else out.copyOfRange(0, n)
    }.getOrNull()
}
