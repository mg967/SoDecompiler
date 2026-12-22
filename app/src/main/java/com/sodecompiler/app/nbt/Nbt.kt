package com.sodecompiler.app.nbt

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.DeflaterOutputStream

/**
 * Minecraft NBT (Named Binary Tag) reader/writer.
 *
 * Supports the three layouts found in the wild:
 *  - Java Edition  : big-endian, string length = signed short
 *  - Bedrock files : little-endian, string length = signed short (.dat/.mcstructure)
 *  - Bedrock network NBT : little-endian, string length = unsigned varint (item/entity payloads)
 *
 * Compression (gzip / zlib / none) is detected from the file head and preserved on save.
 */
sealed class NbtTag {
    abstract val type: Int

    class ByteTag(var v: Int) : NbtTag() { override val type = 1 }
    class ShortTag(var v: Int) : NbtTag() { override val type = 2 }
    class IntTag(var v: Int) : NbtTag() { override val type = 3 }
    class LongTag(var v: Long) : NbtTag() { override val type = 4 }
    class FloatTag(var v: Float) : NbtTag() { override val type = 5 }
    class DoubleTag(var v: Double) : NbtTag() { override val type = 6 }
    class ByteArrayTag(var v: ByteArray) : NbtTag() { override val type = 7 }
    class StringTag(var v: String) : NbtTag() { override val type = 8 }
    class ListTag(var itemType: Int, val items: MutableList<NbtTag>) : NbtTag() { override val type = 9 }
    class CompoundTag(val entries: LinkedHashMap<String, NbtTag>) : NbtTag() { override val type = 10 }
    class IntArrayTag(var v: IntArray) : NbtTag() { override val type = 11 }
    class LongArrayTag(var v: LongArray) : NbtTag() { override val type = 12 }

    companion object {
        fun typeName(t: Int): String = when (t) {
            1 -> "TAG_Byte"
            2 -> "TAG_Short"
            3 -> "TAG_Int"
            4 -> "TAG_Long"
            5 -> "TAG_Float"
            6 -> "TAG_Double"
            7 -> "TAG_Byte_Array"
            8 -> "TAG_String"
            9 -> "TAG_List"
            10 -> "TAG_Compound"
            11 -> "TAG_Int_Array"
            12 -> "TAG_Long_Array"
            else -> "TAG_End"
        }

        fun shortName(t: Int): String = when (t) {
            1 -> "Byte"; 2 -> "Short"; 3 -> "Int"; 4 -> "Long"; 5 -> "Float"
            6 -> "Double"; 7 -> "Byte[]"; 8 -> "String"; 9 -> "List"
            10 -> "Compound"; 11 -> "Int[]"; 12 -> "Long[]"; else -> "End"
        }

        /** Whether this tag can own children (Compound / List). */
        fun isContainer(t: Int) = t == 9 || t == 10
    }
}

/** Parsed NBT document keeping the original encoding so saving is byte-compatible. */
data class NbtDoc(
    var root: NbtTag.CompoundTag,
    var rootName: String,
    var littleEndian: Boolean,
    var varintStrings: Boolean,
    var compression: Compression,
    var fileName: String = ""
) {
    enum class Compression { NONE, GZIP, ZLIB }

    val edition: String
        get() = if (littleEndian) "基岩版" else "Java 版"
}

object NbtFile {

    // ------------------------------------------------------------------ parse

    /** Parse any supported NBT payload; returns null when the bytes are not NBT. */
    fun parse(bytes: ByteArray): NbtDoc? {
        var body = bytes
        var compression = NbtDoc.Compression.NONE
        try {
            when {
                bytes.size > 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte() -> {
                    compression = NbtDoc.Compression.GZIP
                    body = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                }
                bytes.size > 2 && bytes[0] == 0x78.toByte() -> {
                    compression = NbtDoc.Compression.ZLIB
                    body = InflaterInputStream(ByteArrayInputStream(bytes), Inflater()).use { it.readBytes() }
                }
            }
        } catch (t: Throwable) {
            return null
        }
        if (body.isEmpty()) return null

        // Java big-endian first, then Bedrock little-endian (short strings), then network (varint strings)
        attempt(body, littleEndian = false, varint = false)?.let {
            return NbtDoc(it.first, it.second, littleEndian = false, varintStrings = false, compression = compression)
        }
        attempt(body, littleEndian = true, varint = false)?.let {
            return NbtDoc(it.first, it.second, littleEndian = true, varintStrings = false, compression = compression)
        }
        attempt(body, littleEndian = true, varint = true)?.let {
            return NbtDoc(it.first, it.second, littleEndian = true, varintStrings = true, compression = compression)
        }
        return null
    }

    private fun attempt(
        body: ByteArray, littleEndian: Boolean, varint: Boolean
    ): Pair<NbtTag.CompoundTag, String>? {
        return try {
            val r = NbtReader(body, littleEndian, varint)
            val type = r.u8()
            if (type != 10) return null
            val name = r.readString()
            val root = r.readPayload(10) as? NbtTag.CompoundTag ?: return null
            // Whole payload must be consumed (allow trailing zero padding in a few files)
            if (r.pos < body.size) {
                val rest = body.size - r.pos
                if (rest > 8) return null
                for (i in r.pos until body.size) if (body[i] != 0.toByte()) return null
            }
            root to name
        } catch (t: Throwable) {
            null
        }
    }

    // ----------------------------------------------------------------- encode

    fun encode(doc: NbtDoc): ByteArray {
        val w = NbtWriter(doc.littleEndian, doc.varintStrings)
        w.u8(10)
        w.writeString(doc.rootName)
        w.writePayload(doc.root, 10)
        val raw = w.toBytes()
        return when (doc.compression) {
            NbtDoc.Compression.GZIP -> {
                val out = ByteArrayOutputStream()
                GZIPOutputStream(out).use { it.write(raw) }
                out.toByteArray()
            }
            NbtDoc.Compression.ZLIB -> {
                val out = ByteArrayOutputStream()
                DeflaterOutputStream(out).use { it.write(raw) }
                out.toByteArray()
            }
            NbtDoc.Compression.NONE -> raw
        }
    }

    /** Pretty plain-text dump (also used by the .txt exporter). */
    fun toText(doc: NbtDoc): String {
        val sb = StringBuilder()
        sb.append("# NBT 导出（").append(doc.edition).append("，")
            .append(when (doc.compression) {
                NbtDoc.Compression.GZIP -> "gzip"
                NbtDoc.Compression.ZLIB -> "zlib"
                else -> "未压缩"
            }).append("，")
            .append(if (doc.varintStrings) "网络 NBT" else "标准 NBT").append("）\n")
        sb.append("# 根标签: ").append(doc.rootName.ifEmpty { "(空)" }).append("\n\n")
        dump(sb, "root", doc.root, 0)
        return sb.toString()
    }

    private fun dump(sb: StringBuilder, name: String, tag: NbtTag, depth: Int) {
        val pad = "  ".repeat(depth)
        val key = if (name.isEmpty()) "(空)" else name
        when (tag) {
            is NbtTag.CompoundTag -> {
                sb.append(pad).append("[").append(key).append("] TAG_Compound {")
                    .append(tag.entries.size).append(" 项}\n")
                tag.entries.forEach { (k, v) -> dump(sb, k, v, depth + 1) }
            }
            is NbtTag.ListTag -> {
                sb.append(pad).append("[").append(key).append("] TAG_List<")
                    .append(NbtTag.typeName(tag.itemType)).append("> ")
                    .append(tag.items.size).append(" 项\n")
                tag.items.forEachIndexed { i, v -> dump(sb, "#$i", v, depth + 1) }
            }
            is NbtTag.StringTag -> sb.append(pad).append(key).append(" = \"").append(tag.v).append("\"\n")
            is NbtTag.ByteTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("b\n")
            is NbtTag.ShortTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("s\n")
            is NbtTag.IntTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("\n")
            is NbtTag.LongTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("L\n")
            is NbtTag.FloatTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("f\n")
            is NbtTag.DoubleTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("d\n")
            is NbtTag.ByteArrayTag -> sb.append(pad).append(key).append(" = byte[").append(tag.v.size)
                .append("] ").append(tag.v.take(64).joinToString(",")).append("\n")
            is NbtTag.IntArrayTag -> sb.append(pad).append(key).append(" = int[").append(tag.v.size)
                .append("] ").append(tag.v.take(32).joinToString(",")).append("\n")
            is NbtTag.LongArrayTag -> sb.append(pad).append(key).append(" = long[").append(tag.v.size)
                .append("] ").append(tag.v.take(16).joinToString(",")).append("\n")
        }
    }

    // ----------------------------------------------------------------- reader

    private class NbtReader(
        private val data: ByteArray,
        private val littleEndian: Boolean,
        private val varintStrings: Boolean
    ) {
        var pos = 0

        fun u8(): Int {
            if (pos >= data.size) throw IllegalStateException("越界")
            return data[pos++].toInt() and 0xFF
        }

        private fun i16(): Int {
            val b0 = u8(); val b1 = u8()
            return if (littleEndian) (b1 shl 8) or b0 else (b0 shl 8) or b1
        }

        private fun i32(): Int {
            val b0 = u8(); val b1 = u8(); val b2 = u8(); val b3 = u8()
            return if (littleEndian) (b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0
            else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        private fun i64(): Long {
            val b0 = u8(); val b1 = u8(); val b2 = u8(); val b3 = u8()
            val b4 = u8(); val b5 = u8(); val b6 = u8(); val b7 = u8()
            return if (littleEndian) {
                (b7.toLong() shl 56) or (b6.toLong() shl 48) or (b5.toLong() shl 40) or (b4.toLong() shl 32) or
                    (b3.toLong() shl 24) or (b2.toLong() shl 16) or (b1.toLong() shl 8) or b0.toLong()
            } else {
                (b0.toLong() shl 56) or (b1.toLong() shl 48) or (b2.toLong() shl 40) or (b3.toLong() shl 32) or
                    (b4.toLong() shl 24) or (b5.toLong() shl 16) or (b6.toLong() shl 8) or b7.toLong()
            }
        }

        private fun varInt(): Int {
            var value = 0
            var shift = 0
            while (true) {
                val b = u8()
                value = value or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
                if (shift > 35) throw IllegalStateException("varint 过长")
            }
            return value
        }

        fun readString(): String {
            val len = if (varintStrings) varInt() else i16()
            if (len < 0) throw IllegalStateException("负字符串长度")
            if (pos + len > data.size) throw IllegalStateException("字符串越界")
            val s = String(data, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        fun readPayload(type: Int): NbtTag = when (type) {
            1 -> NbtTag.ByteTag(u8().let { if (it > 127) it - 256 else it })
            2 -> NbtTag.ShortTag(i16().let { if (it > 32767) it - 65536 else it })
            3 -> NbtTag.IntTag(i32())
            4 -> NbtTag.LongTag(i64())
            5 -> NbtTag.FloatTag(Float.fromBits(i32()))
            6 -> NbtTag.DoubleTag(Double.fromBits(i64()))
            7 -> {
                val n = i32()
                if (n < 0 || pos + n > data.size) throw IllegalStateException("ByteArray 越界")
                val a = ByteArray(n)
                System.arraycopy(data, pos, a, 0, n); pos += n
                NbtTag.ByteArrayTag(a)
            }
            8 -> NbtTag.StringTag(readString())
            9 -> {
                val itemType = u8()
                val n = i32()
                if (n < 0) throw IllegalStateException("负列表长度")
                val items = ArrayList<NbtTag>(minOf(n, 1024))
                repeat(n) { items.add(readPayload(itemType)) }
                NbtTag.ListTag(itemType, items)
            }
            10 -> {
                val map = LinkedHashMap<String, NbtTag>()
                while (true) {
                    val t = u8()
                    if (t == 0) break
                    val name = readString()
                    map[name] = readPayload(t)
                }
                NbtTag.CompoundTag(map)
            }
            11 -> {
                val n = i32()
                if (n < 0 || pos + n * 4 > data.size) throw IllegalStateException("IntArray 越界")
                val a = IntArray(n) { i32() }
                NbtTag.IntArrayTag(a)
            }
            12 -> {
                val n = i32()
                if (n < 0 || pos + n * 8 > data.size) throw IllegalStateException("LongArray 越界")
                val a = LongArray(n) { i64() }
                NbtTag.LongArrayTag(a)
            }
            else -> throw IllegalStateException("未知标签类型 $type")
        }
    }

    // ----------------------------------------------------------------- writer

    private class NbtWriter(
        private val littleEndian: Boolean,
        private val varintStrings: Boolean
    ) {
        private val out = ByteArrayOutputStream()

        fun toBytes(): ByteArray = out.toByteArray()

        fun u8(v: Int) { out.write(v and 0xFF) }

        private fun i16(v: Int) {
            if (littleEndian) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            } else {
                out.write((v shr 8) and 0xFF); out.write(v and 0xFF)
            }
        }

        private fun i32(v: Int) {
            if (littleEndian) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
                out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
            } else {
                out.write((v shr 24) and 0xFF); out.write((v shr 16) and 0xFF)
                out.write((v shr 8) and 0xFF); out.write(v and 0xFF)
            }
        }

        private fun i64(v: Long) {
            if (littleEndian) {
                for (s in 0..56 step 8) out.write(((v shr s) and 0xFF).toInt())
            } else {
                for (s in 56 downTo 0 step 8) out.write(((v shr s) and 0xFF).toInt())
            }
        }

        private fun varInt(v: Int) {
            var value = v
            while (true) {
                var b = value and 0x7F
                value = value ushr 7
                if (value != 0) b = b or 0x80
                out.write(b)
                if (value == 0) break
            }
        }

        fun writeString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            if (varintStrings) varInt(bytes.size) else i16(bytes.size)
            out.write(bytes)
        }

        fun writePayload(tag: NbtTag, type: Int) {
            when (tag) {
                is NbtTag.ByteTag -> u8(tag.v)
                is NbtTag.ShortTag -> i16(tag.v)
                is NbtTag.IntTag -> i32(tag.v)
                is NbtTag.LongTag -> i64(tag.v)
                is NbtTag.FloatTag -> i32(java.lang.Float.floatToRawIntBits(tag.v))
                is NbtTag.DoubleTag -> i64(java.lang.Double.doubleToRawLongBits(tag.v))
                is NbtTag.ByteArrayTag -> {
                    i32(tag.v.size); out.write(tag.v)
                }
                is NbtTag.StringTag -> writeString(tag.v)
                is NbtTag.ListTag -> {
                    u8(tag.itemType)
                    i32(tag.items.size)
                    tag.items.forEach { writePayload(it, tag.itemType) }
                }
                is NbtTag.CompoundTag -> {
                    tag.entries.forEach { (k, v) ->
                        u8(v.type)
                        writeString(k)
                        writePayload(v, v.type)
                    }
                    u8(0) // TAG_End
                }
                is NbtTag.IntArrayTag -> {
                    i32(tag.v.size)
                    tag.v.forEach { i32(it) }
                }
                is NbtTag.LongArrayTag -> {
                    i32(tag.v.size)
                    tag.v.forEach { i64(it) }
                }
            }
        }
    }
}
