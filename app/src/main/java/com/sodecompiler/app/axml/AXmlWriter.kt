package com.sodecompiler.app.axml

import java.io.ByteArrayOutputStream

/**
 * Minimal Android Binary XML (AXML) encoder.
 *
 * Takes the plain-text XML edited in the Manifest tab and re-encodes it into
 * the same binary format the APK stores — so MT Manager / aapt can open the
 * saved file directly without decompiling.
 *
 * Layout produced (matches standard AXML):
 *   ResXMLTree header (type 0x0003)
 *   StringPool chunk  (type 0x0001, UTF-8)
 *   XML chunks: StartNamespace(android), StartElement / EndElement per node,
 *               EndNamespace
 *
 * Attribute names are stored as strings (like aapt2 output) with the android
 * namespace id when they carry the "android:" prefix, so tools display them
 * as android:xxx.
 */
object AXmlWriter {

    private const val TYPE_STRING_POOL = 0x0001
    private const val TYPE_START_NAMESPACE = 0x0100
    private const val TYPE_END_NAMESPACE = 0x0101
    private const val TYPE_START_ELEMENT = 0x0102
    private const val TYPE_END_ELEMENT = 0x0103

    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11
    private const val TYPE_INT_BOOLEAN = 0x12
    private const val TYPE_REFERENCE = 0x01

    private const val ANDROID_URI = "http://schemas.android.com/apk/res/android"
    private const val ANDROID_PREFIX = "android"

    private class Attr(val name: String, val value: String)
    private class Event(
        val name: String,
        val attrs: List<Attr> = emptyList(),
        val isStart: Boolean = true,
        val selfClose: Boolean = false
    )

    fun encode(xml: String): ByteArray {
        val events = parseXml(xml)
        if (events.isEmpty()) throw IllegalArgumentException("没有可解析的 XML 内容")

        // ---- collect strings (dedup, first-seen order) ----
        val pool = LinkedHashMap<String, Int>()
        fun intern(s: String): Int = pool.getOrPut(s) { pool.size }
        intern(ANDROID_URI)
        intern(ANDROID_PREFIX)
        for (ev in events) {
            intern(ev.name)
            for (a in ev.attrs) {
                intern(a.name.substringAfter(':').ifEmpty { a.name })
                intern(a.value)
            }
        }
        val poolBytes = buildStringPool(pool.keys.toList())

        // ---- build XML chunks ----
        val xml = ByteArrayOutputStream()
        var line = 1
        // StartNamespace(android)
        writeStartNamespace(xml, pool, line++)
        for (ev in events) {
            if (ev.isStart) {
                writeStartElement(xml, pool, ev, line++)
            } else {
                writeEndElement(xml, pool, ev.name, line++)
            }
            if (ev.selfClose) {
                writeEndElement(xml, pool, ev.name, line++)
            }
        }
        // EndNamespace
        writeEndNamespace(xml, pool)

        // ---- assemble ----
        val total = 8 + poolBytes.size + xml.size()
        val out = ByteArrayOutputStream()
        writeU16(out, 0x0003)          // RES_XML_TYPE
        writeU16(out, 8)               // headerSize
        writeU32(out, total)           // fileSize
        out.write(poolBytes)
        out.write(xml.toByteArray())
        return out.toByteArray()
    }

    // ---------------- XML parsing (plain-text -> events) ----------------

    private fun parseXml(xml: String): List<Event> {
        val events = ArrayList<Event>()
        var i = 0
        while (i < xml.length) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) break
            val c = if (lt + 1 < xml.length) xml[lt + 1] else '?'
            when {
                c == '?' || c == '!' -> { // PI or comment / doctype
                    val end = if (c == '!') {
                        val e = xml.indexOf("-->", lt)
                        if (e < 0) xml.length else e + 3
                    } else {
                        val e = xml.indexOf('>', lt)
                        if (e < 0) xml.length else e + 1
                    }
                    i = end
                }
                c == '/' -> { // end tag
                    val gt = xml.indexOf('>', lt)
                    if (gt < 0) break
                    val name = xml.substring(lt + 2, gt).trim()
                    events.add(Event(name, isStart = false))
                    i = gt + 1
                }
                else -> { // start tag
                    val gt = xml.indexOf('>', lt)
                    if (gt < 0) break
                    var body = xml.substring(lt + 1, gt)
                    var selfClose = false
                    if (body.endsWith("/")) {
                        selfClose = true
                        body = body.dropLast(1)
                    }
                    val nameEnd = body.indexOfAny(charArrayOf(' ', '\t', '\n', '\r'))
                    val name = if (nameEnd < 0) body.trim() else body.substring(0, nameEnd).trim()
                    if (name.isEmpty()) { i = gt + 1; continue }
                    val attrs = ArrayList<Attr>()
                    var p = if (nameEnd < 0) body.length else nameEnd
                    while (p < body.length) {
                        while (p < body.length && body[p].isWhitespace()) p++
                        if (p >= body.length) break
                        val eq = body.indexOf('=', p)
                        if (eq < 0) break
                        val aname = body.substring(p, eq).trim()
                        var q = eq + 1
                        while (q < body.length && body[q].isWhitespace()) q++
                        if (q >= body.length) break
                        val quote = body[q]
                        val qEnd = body.indexOf(quote, q + 1)
                        if (qEnd < 0) break
                        val aval = body.substring(q + 1, qEnd)
                        attrs.add(Attr(aname, aval))
                        p = qEnd + 1
                    }
                    events.add(Event(name, attrs, isStart = true, selfClose = selfClose))
                    i = gt + 1
                }
            }
        }
        return events
    }

    // ---------------- StringPool (UTF-8) ----------------

    private fun buildStringPool(strings: List<String>): ByteArray {
        val data = ByteArrayOutputStream()
        val offsets = ArrayList<Int>(strings.size)
        for (s in strings) {
            offsets.add(data.size())
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeUtf8Len(data, bytes.size)
            writeUtf8Len(data, s.length)
            data.write(bytes)
            data.write(0)
        }
        val header = ByteArrayOutputStream()
        writeU16(header, TYPE_STRING_POOL)
        writeU16(header, 28)
        writeU32(header, 28 + 4 * strings.size + data.size())
        writeU32(header, strings.size)
        writeU32(header, 0)                    // styleCount
        writeU32(header, 0x100)                // UTF-8 flag
        writeU32(header, 28 + 4 * strings.size) // stringsStart
        writeU32(header, 28 + 4 * strings.size) // stylesStart
        for (o in offsets) writeU32(header, o)
        val out = ByteArrayOutputStream()
        out.write(header.toByteArray())
        out.write(data.toByteArray())
        return out.toByteArray()
    }

    /** Android stringpool UTF-8 length prefix: 1 byte < 0x80 else 0x80|hi, lo. */
    private fun writeUtf8Len(out: ByteArrayOutputStream, len: Int) {
        if (len < 0x80) {
            out.write(len)
        } else {
            out.write(0x80 or (len shr 8))
            out.write(len and 0xFF)
        }
    }

    // ---------------- XML chunks ----------------

    private fun writeStartNamespace(out: ByteArrayOutputStream, pool: Map<String, Int>, line: Int) {
        val chunk = ByteArrayOutputStream()
        writeU16(chunk, TYPE_START_NAMESPACE)
        writeU16(chunk, 16)
        writeU32(chunk, 24)
        writeU32(chunk, line)
        writeU32(chunk, -1)
        writeU32(chunk, pool[ANDROID_PREFIX] ?: 0)
        writeU32(chunk, pool[ANDROID_URI] ?: 0)
        out.write(chunk.toByteArray())
    }

    private fun writeEndNamespace(out: ByteArrayOutputStream, pool: Map<String, Int>) {
        val chunk = ByteArrayOutputStream()
        writeU16(chunk, TYPE_END_NAMESPACE)
        writeU16(chunk, 16)
        writeU32(chunk, 24)
        writeU32(chunk, 1)
        writeU32(chunk, -1)
        writeU32(chunk, pool[ANDROID_PREFIX] ?: 0)
        writeU32(chunk, pool[ANDROID_URI] ?: 0)
        out.write(chunk.toByteArray())
    }

    private fun writeStartElement(
        out: ByteArrayOutputStream, pool: Map<String, Int>,
        ev: Event, line: Int
    ) {
        val size = 36 + 20 * ev.attrs.size
        val chunk = ByteArrayOutputStream()
        writeU16(chunk, TYPE_START_ELEMENT)
        writeU16(chunk, 16)
        writeU32(chunk, size)
        writeU32(chunk, line)
        writeU32(chunk, -1)                    // comment
        writeU32(chunk, -1)                    // ns (manifest-level: none)
        writeU32(chunk, pool[ev.name] ?: 0)    // element name
        writeU16(chunk, 20)                    // attributeStart (offset from nodeExt at +16)
        writeU16(chunk, 20)                    // attributeSize
        writeU16(chunk, ev.attrs.size)         // attributeCount
        writeU16(chunk, 0)                     // idIndex
        writeU16(chunk, 0)                     // classIndex
        writeU16(chunk, 0)                     // styleIndex
        for (a in ev.attrs) {
            val short = a.name.substringAfter(':').ifEmpty { a.name }
            val isAndroid = a.name.startsWith("android:")
            writeU32(chunk, if (isAndroid) (pool[ANDROID_URI] ?: 0) else -1) // ns
            writeU32(chunk, pool[short] ?: 0)   // attr name
            val (dataType, data, rawIdx) = typedValue(pool, a.value)
            writeU32(chunk, rawIdx)             // rawValue
            writeU16(chunk, 8)                  // Res_value size
            chunk.write(0)                      // res0
            chunk.write(dataType)               // dataType
            writeU32(chunk, data)               // data
        }
        out.write(chunk.toByteArray())
    }

    private fun writeEndElement(out: ByteArrayOutputStream, pool: Map<String, Int>, name: String, line: Int) {
        val chunk = ByteArrayOutputStream()
        writeU16(chunk, TYPE_END_ELEMENT)
        writeU16(chunk, 16)
        writeU32(chunk, 24)
        writeU32(chunk, line)
        writeU32(chunk, -1)
        writeU32(chunk, -1)
        writeU32(chunk, pool[name] ?: 0)
        out.write(chunk.toByteArray())
    }

    /** Infer the typed-value (dataType, data) and rawValue string index. */
    private fun typedValue(
        pool: Map<String, Int>, value: String
    ): Triple<Int, Int, Int> {
        val v = value.trim()
        when {
            v.startsWith("@0x") -> {
                val id = v.removePrefix("@0x").toLongOrNull(16)
                return if (id != null && id <= 0xFFFFFFFFL) Triple(TYPE_REFERENCE, id.toInt(), -1)
                else Triple(TYPE_STRING, pool[v] ?: 0, pool[v] ?: 0)
            }
            v == "true" || v == "false" ->
                return Triple(TYPE_INT_BOOLEAN, if (v == "true") 1 else 0, -1)
            v.startsWith("0x") -> {
                val id = v.removePrefix("0x").toLongOrNull(16)
                return if (id != null && id <= 0xFFFFFFFFL) Triple(TYPE_INT_HEX, id.toInt(), -1)
                else Triple(TYPE_STRING, pool[v] ?: 0, pool[v] ?: 0)
            }
            v.matches(Regex("-?\\d+")) -> {
                val n = v.toLongOrNull()
                return if (n != null && n >= Int.MIN_VALUE && n <= Int.MAX_VALUE) Triple(TYPE_INT_DEC, n.toInt(), -1)
                else Triple(TYPE_STRING, pool[v] ?: 0, pool[v] ?: 0)
            }
            else -> {
                val idx = pool[v] ?: 0
                return Triple(TYPE_STRING, idx, idx)
            }
        }
    }

    // ---------------- byte helpers ----------------

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }
}
