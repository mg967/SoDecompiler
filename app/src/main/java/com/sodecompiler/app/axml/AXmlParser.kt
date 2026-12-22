package com.sodecompiler.app.axml

import java.io.ByteArrayOutputStream

/**
 * Minimal Android Binary XML (AXML) parser.
 *
 * Decodes the string pool, the resource map and the XML element/attribute
 * chunks into indented, human-readable XML text — enough to read any
 * AndroidManifest.xml (or any other compiled resource XML) exported from an
 * APK without external tools.
 */
object AXmlParser {

    fun isAxml(bytes: ByteArray): Boolean =
        bytes.size >= 8 && bytes[0] == 0x03.toByte() && bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x08.toByte() && bytes[3] == 0x00.toByte()

    private const val TYPE_STRING_POOL = 0x0001
    private const val TYPE_RESOURCE_MAP = 0x0180
    private const val TYPE_START_NAMESPACE = 0x0100
    private const val TYPE_END_NAMESPACE = 0x0101
    private const val TYPE_START_ELEMENT = 0x0102
    private const val TYPE_END_ELEMENT = 0x0103
    private const val TYPE_CDATA = 0x0104
    private const val TYPE_LAST = 0x0105

    private const val FLAG_UTF8 = 0x100

    // typed-value data types (android.util.TypedValue.TYPE_*)
    private const val TYPE_REFERENCE = 0x01
    private const val TYPE_INT_DEC = 0x10 // actually string pool index for strings
    private const val TYPE_INT_HEX = 0x11
    private const val TYPE_INT_BOOLEAN = 0x12
    private const val TYPE_STRING = 0x03 // string pool index
    private const val TYPE_FLOAT = 0x04
    private const val TYPE_DIMENSION = 0x05
    private const val TYPE_FRACTION = 0x06
    private const val TYPE_COLOR = 0x1C
    private const val TYPE_INT_COLOR_ARGB8 = 0x1C
    private const val TYPE_INT_COLOR_RGB8 = 0x1D

    fun parse(bytes: ByteArray): String {
        val data = bytes
        if (!isAxml(data)) {
            // plain text XML: pass through (lightly trimmed)
            return String(data, Charsets.UTF_8)
        }

        var pos = 8 // skip header (type + headerSize + fileSize)
        val strings = ArrayList<String>()
        var end = data.size
        var resourceMapStart = -1

        // walk chunks to locate string pool + resource map first
        var p = 8
        while (p + 8 <= data.size) {
            val type = u16(data, p)
            val headerSize = u16(data, p + 2)
            val chunkSize = i32(data, p + 4)
            if (chunkSize < 8 || p + chunkSize > data.size) break
            when (type) {
                TYPE_STRING_POOL -> { strings.addAll(readStringPool(data, p)); end = p + chunkSize }
                TYPE_RESOURCE_MAP -> { resourceMapStart = p; end = p + chunkSize }
            }
            p += chunkSize
            if (type == TYPE_LAST) break
        }
        // XML nodes start after string pool + resource map
        pos = end

        val sb = StringBuilder()
        sb.appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        sb.appendLine("<!-- parsed from Android binary XML by so文件查看器 -->")
        sb.appendLine()

        var indent = 0
        var iter = 0
        while (pos + 8 <= data.size) {
            val type = u16(data, pos)
            val headerSize = u16(data, pos + 2)
            val chunkSize = i32(data, pos + 4)
            if (chunkSize < 8 || pos + chunkSize > data.size) break
            when (type) {
                TYPE_START_ELEMENT -> {
                    val nsIdx = i32(data, pos + 16)
                    val nameIdx = i32(data, pos + 20)
                    val attrStart = u16(data, pos + 24)
                    val attrCount = u16(data, pos + 28)
                    val name = str(strings, nameIdx)
                    val ns = str(strings, nsIdx)
                    val nsShort = ns.substringAfterLast('/').substringAfterLast(':')
                    sb.append("  ".repeat(indent))
                    sb.append("<$name")
                    if (nsShort.isNotEmpty()) sb.append(" xmlns:$nsShort=\"$ns\"")
                    // attributes begin at node(16) + attributeStart
                    var a = pos + 16 + attrStart
                    for (i in 0 until attrCount) {
                        if (a + 20 > pos + chunkSize) break
                        val aNs = i32(data, a)
                        val aName = i32(data, a + 4)
                        val raw = i32(data, a + 8)
                        val vType = data[a + 15].toInt() and 0xFF
                        val vData = i32(data, a + 16)
                        val an = attrName(strings, aNs, aName)
                        val av = attrValue(strings, raw, vType, vData)
                        sb.append(" $an=\"$av\"")
                        a += 20
                    }
                    sb.appendLine(">")
                    indent++
                    iter++
                }
                TYPE_END_ELEMENT -> {
                    indent = (indent - 1).coerceAtLeast(0)
                    val nameIdx = i32(data, pos + 20)
                    sb.append("  ".repeat(indent))
                    sb.appendLine("</${str(strings, nameIdx)}>")
                }
                TYPE_CDATA -> {
                    val nameIdx = i32(data, pos + 16)
                    val v = str(strings, nameIdx)
                    if (v.isNotEmpty()) {
                        sb.append("  ".repeat(indent))
                        sb.appendLine(v.trim())
                    }
                }
            }
            pos += chunkSize
            if (type == TYPE_LAST) break
            if (iter > 5000) break // safety
        }
        return sb.toString()
    }

    private fun readStringPool(data: ByteArray, base: Int): List<String> {
        val out = ArrayList<String>()
        val stringCount = i32(data, base + 8)
        val flags = i32(data, base + 16)
        val stringsStart = i32(data, base + 20)
        if (stringCount <= 0 || stringCount > 100_000) return out
        val offsets = ArrayList<Int>(stringCount)
        var p = base + 28
        for (i in 0 until stringCount) {
            offsets.add(i32(data, p)); p += 4
        }
        val utf8 = (flags and FLAG_UTF8) != 0
        for (i in 0 until stringCount) {
            val off = stringsStart + offsets[i]
            if (off < 0 || off >= data.size) { out.add(""); continue }
            val s = if (utf8) readUtf8(data, base + off) else readUtf16(data, base + off)
            out.add(s ?: "")
        }
        return out
    }

    /** UTF-16LE length-prefixed string. */
    private fun readUtf16(data: ByteArray, start: Int): String? {
        if (start + 2 > data.size) return null
        val len = u16(data, start)
        val sb = StringBuilder()
        var p = start + 2
        for (i in 0 until len) {
            if (p + 2 > data.size) break
            val ch = ((data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)).toChar()
            sb.append(ch)
            p += 2
        }
        return sb.toString()
    }

    /** UTF-8 length-prefixed (Android stringpool encoding: 1-2 byte length). */
    private fun readUtf8(data: ByteArray, start: Int): String? {
        if (start >= data.size) return null
        val (l1, p1) = readLen(data, start)
        val (_, p2) = readLen(data, p1) // char count, skip
        val p = p2
        if (l1 < 0) return null
        val bytes = ByteArray(l1)
        var q = p
        var i = 0
        while (i < l1 && q < data.size) {
            bytes[i] = data[q]; i++; q++
        }
        return String(bytes, 0, i, Charsets.UTF_8)
    }

    private fun readLen(data: ByteArray, start: Int): Pair<Int, Int> {
        if (start >= data.size) return -1 to start
        val b = data[start].toInt() and 0xFF
        if (b and 0x80 != 0) {
            if (start + 1 >= data.size) return -1 to start + 1
            val b2 = data[start + 1].toInt() and 0xFF
            return ((b and 0x7F) shl 8) or b2 to start + 2
        }
        return b to start + 1
    }

    private fun attrValue(strings: List<String>, raw: Int, vType: Int, vData: Int): String {
        if (raw >= 0 && raw < strings.size && raw != -1) {
            return escapeXml(strings[raw])
        }
        return when (vType) {
            TYPE_STRING -> {
                if (vData >= 0 && vData < strings.size) escapeXml(strings[vData]) else "?"
            }
            TYPE_INT_DEC -> vData.toString()
            TYPE_REFERENCE -> "@0x%08x".format(vData)
            TYPE_INT_HEX, TYPE_DIMENSION, TYPE_FRACTION -> "0x%x".format(vData)
            TYPE_INT_BOOLEAN -> if (vData != 0) "true" else "false"
            TYPE_FLOAT -> {
                val f = Float.fromBits(vData)
                if (f.isNaN()) "?" else f.toString()
            }
            TYPE_COLOR, TYPE_INT_COLOR_ARGB8, TYPE_INT_COLOR_RGB8 -> "#%08x".format(vData)
            else -> "0x%x".format(vData)
        }
    }

    /** Attribute name: prefer the string-pool name; if only a resource id is
     *  available (name index == -1), fall back to the raw id in hex. */
    private fun attrName(strings: List<String>, nsIdx: Int, nameIdx: Int): String {
        val n = str(strings, nameIdx)
        if (n.isNotEmpty()) return n
        return "attr_0x%08x".format(nsIdx)
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("\n", "\\n")

    private fun str(strings: List<String>, idx: Int): String =
        if (idx >= 0 && idx < strings.size) strings[idx] else ""

    private fun u16(d: ByteArray, o: Int): Int {
        if (o + 2 > d.size) return 0
        return (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
    }

    private fun i32(d: ByteArray, o: Int): Int {
        if (o + 4 > d.size) return 0
        return (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8) or
            ((d[o + 2].toInt() and 0xFF) shl 16) or ((d[o + 3].toInt() and 0xFF) shl 24)
    }
}
