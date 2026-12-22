package com.sodecompiler.app.decode

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * 文件破译：对整份文件做一串无密钥 / 弱密钥的还原尝试，挑出最像人话的结果。
 *
 * 覆盖：Base64（含多层、URL 安全变体）、Hex、URL 编码、ROT13、Atbash、字节反转、
 * 单字节 XOR 暴力（含 Base64 之后再 XOR 的组合）、GZip / Zlib。
 * 不覆盖：AES / RSA / 带密码的压缩包——没有密钥就不做假承诺。
 */
object FileBreaker {

    data class Hit(val method: String, val score: Double, val text: String)

    private val KEYWORDS = listOf(
        "package ", "import ", "class ", "public ", "static ", "void ", "fun ", "val ", "var ",
        "http", "https", "://", "version", "server", "port", "token", "android", "java", "kotlin",
        "的", "是", "了", "文件", "版本", "配置", "服务器", "内容", "密码", "名字"
    )

    /** 可读性打分：UTF-8 可打印比例 + 常见词命中 */
    fun score(t: String): Double {
        if (t.isEmpty()) return 0.0
        val n = minOf(t.length, 20000)
        var good = 0
        for (i in 0 until n) {
            val c = t[i]
            when {
                c == '\n' || c == '\r' || c == '\t' -> good++
                c.code in 0x20..0x7E -> good++
                c.code in 0x4E00..0x9FFF -> good++
                c.code in 0x3000..0x303F -> good++
                c.code in 0xFF01..0xFF5E -> good++
            }
        }
        val ratio = good.toDouble() / n
        val sample = t.take(4000).lowercase()
        var hits = 0
        for (k in KEYWORDS) if (sample.contains(k)) hits++
        return ratio * 100.0 + hits * 2.5
    }

    fun isReadable(t: String): Boolean = score(t) >= 88.0

    fun crack(input: ByteArray): List<Hit> {
        val bytes = if (input.size > 8 * 1024 * 1024) input.copyOf(8 * 1024 * 1024) else input
        val out = LinkedHashMap<String, Hit>()

        fun add(method: String, text: String) {
            if (text.isBlank()) return
            val s = score(text)
            val key = text.take(512)
            val old = out[key]
            if (old == null || s > old.score) out[key] = Hit(method, s, text)
        }

        val rawText = String(bytes, Charsets.UTF_8)

        // 1. 原样
        add("原样（未加密）", rawText)

        // 2. Base64 及其组合
        decodeBase64(bytes)?.let { b64 ->
            add("Base64", String(b64, Charsets.UTF_8))
            add("Base64 → ROT13", rot13(String(b64, Charsets.UTF_8)))
            hexDecode(b64)?.let { add("Base64 → Hex", String(it, Charsets.UTF_8)) }
            decodeBase64(b64)?.let { add("Base64 ×2", String(it, Charsets.UTF_8)) }
            decodeGzip(b64)?.let { add("Base64 → GZip", String(it, Charsets.UTF_8)) }
            xorCandidates(b64).forEach { (k, t) ->
                add("Base64 → 单字节 XOR(0x%02X)".format(k), t)
            }
        }

        // 3. Hex
        hexDecode(bytes)?.let { h ->
            add("Hex", String(h, Charsets.UTF_8))
            decodeGzip(h)?.let { add("Hex → GZip", String(it, Charsets.UTF_8)) }
        }

        // 4. 单字节 XOR 暴力
        xorCandidates(bytes).forEach { (k, t) -> add("单字节 XOR(0x%02X)".format(k), t) }

        // 5. 字符级弱变换
        add("ROT13", rot13(rawText))
        add("Atbash", atbash(rawText))
        add("字节反转", String(bytes.reversedArray(), Charsets.UTF_8))
        add("URL 解码", urlDecode(rawText))

        // 6. 压缩
        decodeGzip(bytes)?.let { add("GZip / Zlib", String(it, Charsets.UTF_8)) }

        return out.values.sortedByDescending { it.score }.take(12)
    }

    // ---------- 变换 ----------

    private fun decodeBase64(src: ByteArray): ByteArray? {
        val s = String(src, Charsets.ISO_8859_1).filterNot { it.isWhitespace() }
        if (s.length < 8) return null
        if (!s.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' || it == '-' || it == '_' }) return null
        return runCatching {
            Base64.decode(s.replace('-', '+').replace('_', '/'), Base64.DEFAULT)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun hexDecode(src: ByteArray): ByteArray? {
        val s = String(src, Charsets.ISO_8859_1).filterNot { it.isWhitespace() }
        if (s.length < 8 || s.length % 2 != 0) return null
        if (!s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return runCatching {
            ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun rot13(s: String): String = s.map { c ->
        when {
            c in 'a'..'z' -> 'a' + ((c - 'a' + 13) % 26)
            c in 'A'..'Z' -> 'A' + ((c - 'A' + 13) % 26)
            else -> c
        }
    }.joinToString("")

    private fun atbash(s: String): String = s.map { c ->
        when {
            c in 'a'..'z' -> 'z' - (c - 'a')
            c in 'A'..'Z' -> 'Z' - (c - 'A')
            else -> c
        }
    }.joinToString("")

    private fun urlDecode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun decodeGzip(src: ByteArray): ByteArray? {
        if (src.size < 4) return null
        val b0 = src[0].toInt() and 0xFF
        val b1 = src[1].toInt() and 0xFF
        val isGzip = b0 == 0x1F && b1 == 0x8B
        val isZlib = b0 == 0x78 && (b1 == 0x01 || b1 == 0x9C || b1 == 0xDA)
        if (!isGzip && !isZlib) return null
        return runCatching {
            val stream = if (isGzip) GZIPInputStream(ByteArrayInputStream(src)) else InflaterInputStream(ByteArrayInputStream(src))
            stream.use { input ->
                val bos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > 8 * 1024 * 1024) break
                    bos.write(buf, 0, r)
                }
                bos.toByteArray()
            }
        }.getOrNull()
    }

    // ---------- XOR ----------

    /** 用「UTF-8 合法性」当信号，中文和英文都能挑出正确 key */
    private fun utf8Ratio(data: ByteArray, key: Int, n: Int): Double {
        var ok = 0
        var total = 0
        var i = 0
        while (i < n) {
            val b = (data[i].toInt() xor key) and 0xFF
            val len = when {
                b < 0x80 -> 1
                b in 0xC2..0xDF -> 2
                b in 0xE0..0xEF -> 3
                b in 0xF0..0xF4 -> 4
                else -> 0
            }
            if (len == 0) { total++; i++; continue }
            if (i + len > n) break
            var valid = true
            for (j in 1 until len) {
                if (j + i >= n) { valid = false; break }
                val c = (data[i + j].toInt() xor key) and 0xFF
                if (c !in 0x80..0xBF) { valid = false; break }
            }
            total += len
            if (valid) ok += len
            i += len
        }
        return if (total == 0) 0.0 else ok.toDouble() / total
    }

    private fun xorBytes(data: ByteArray, key: Int): ByteArray =
        ByteArray(data.size) { ((data[it].toInt() xor key) and 0xFF).toByte() }

    private fun xorCandidates(data: ByteArray): List<Pair<Int, String>> {
        if (data.isEmpty()) return emptyList()
        val sample = minOf(data.size, 65536)
        val ranked = (1..255).map { k -> k to utf8Ratio(data, k, sample) }
            .sortedByDescending { it.second }
            .take(6)
            .filter { it.second > 0.55 }
        return ranked.map { (k, _) -> k to String(xorBytes(data, k), Charsets.UTF_8) }
    }
}
