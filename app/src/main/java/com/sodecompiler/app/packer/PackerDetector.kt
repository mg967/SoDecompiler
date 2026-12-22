package com.sodecompiler.app.packer

/**
 * Lightweight packer / protector signature detector.
 * Scans the raw ELF bytes for well-known strings / section names / sonames
 * and reports which commercial packer (or pack family) the .so belongs to.
 *
 * This is NOT a generic unpacker / de-virtualizer. It just tells you what you're
 * looking at so you can pick the right unpacking approach off-device.
 */
object PackerDetector {

    data class Hit(
        val name: String,
        val description: String,
        val evidence: String
    )

    data class CrackResult(
        val method: String,
        val summary: String,
        val detail: String
    )

    /**
     * Try a few simple, self-contained "crack" actions on the raw bytes.
     * This is deliberately limited: single-byte XOR brute force + entropy scan.
     * Real packer unpacking (UPX decompression, VM unflattening) is out of scope.
     */
    fun tryCrack(bytes: ByteArray, sections: List<com.sodecompiler.app.elf.Section>): List<CrackResult> {
        val results = ArrayList<CrackResult>()

        // 1) Single-byte XOR brute force on first 4KB
        val sample = bytes.copyOfRange(0, minOf(4096, bytes.size))
        var bestKey: Int? = null
        var bestScore = 0
        for (key in 0..255) {
            var score = 0
            // ELF magic?
            if ((sample[0].toInt() xor key) and 0xff == 0x7f &&
                (sample[1].toInt() xor key) and 0xff == 'E'.code &&
                (sample[2].toInt() xor key) and 0xff == 'L'.code &&
                (sample[3].toInt() xor key) and 0xff == 'F'.code) {
                score += 100
            }
            // printable ratio
            var printable = 0
            for (b in sample) {
                val v = (b.toInt() xor key) and 0xff
                if (v in 0x20..0x7e || v == 0 || v == 0x0a) printable++
            }
            score += printable * 10 / sample.size
            if (score > bestScore) {
                bestScore = score
                bestKey = key
            }
        }
        if (bestKey != null && bestScore > 30) {
            val decoded = sample.map { ((it.toInt() xor bestKey) and 0xff).toByte() }
            val head = decoded.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            results.add(CrackResult(
                "单字节 XOR 尝试",
                "疑似单字节 XOR 加密，key = 0x%02x (score=$bestScore)".format(bestKey),
                "前 16 字节 XOR 后: $head\n" +
                "如果开头出现 7f 45 4c 46 (ELF)，说明整个文件用 0x%02x 异或加密。".format(bestKey)
            ))
        } else {
            results.add(CrackResult(
                "单字节 XOR 尝试",
                "未发现明显的单字节 XOR 加密",
                "试了 256 个 key，没有哪个 key 能解出 ELF 头或大量可读文本。"
            ))
        }

        // 2) Entropy per section -> flag encrypted blobs
        val highEntropy = ArrayList<String>()
        for (s in sections) {
            if (s.size < 64 || s.offset < 0 || s.offset + s.size > bytes.size) continue
            var ent = 0.0
            val freq = IntArray(256)
            val end = (s.offset + s.size).toInt()
            for (i in s.offset.toInt() until end) freq[bytes[i].toInt() and 0xff]++
            val n = s.size.toDouble()
            for (f in freq) {
                if (f == 0) continue
                val p = f / n
                ent -= p * (Math.log(p) / Math.log(2.0))
            }
            if (ent > 7.0) {
                highEntropy.add("  %-16s entropy=%.2f size=0x%x".format(s.name, ent, s.size))
            }
        }
        if (highEntropy.isNotEmpty()) {
            results.add(CrackResult(
                "高熵段扫描",
                "发现 ${highEntropy.size} 个高熵节 (entropy>7.0)，疑似加密/压缩数据",
                highEntropy.joinToString("\n")
            ))
        } else {
            results.add(CrackResult(
                "高熵段扫描",
                "未发现明显高熵节",
                "所有节熵值都 < 7.0，不像整体加密。"
            ))
        }

        // 3) UPX specific hint
        val text = bytes.copyOfRange(0, minOf(bytes.size, 65536)).joinToString("") {
            val c = it.toInt() and 0xff
            if (c in 0x20..0x7e) c.toChar().toString() else " "
        }
        if (text.contains("UPX!")) {
            results.add(CrackResult(
                "UPX 壳",
                "检测到 UPX 壳标记",
                "UPX 是开源压缩壳，手机端不实现解压。\n把 .so 拷到 PC，运行: upx -d your.so\n即可脱壳。"
            ))
        }

        return results
    }

    private data class Rule(val name: String, val desc: String, val patterns: List<String>)

    private val RULES: List<Rule> = listOf(
        Rule(
            "VMProtect",
            "俄罗斯商业虚拟机保护，常见 .vmp0/.vmp1 节，指令被翻译成自定义字节码",
            listOf(".vmp0", ".vmp1", "VMProtect")
        ),
        Rule(
            "UPX",
            "开源压缩壳，特征明显，脱壳简单",
            listOf("UPX!", "UPX0", "UPX1", "UPX2")
        ),
        Rule(
            "360 加固 (Qihoo)",
            "360 加固保，特征 libjiagu",
            listOf("libjiagu.so", "libjiagu_64.so", "libjiagu_x86.so", "qihoo", "jiagu")
        ),
        Rule(
            "梆梆加固 (Bangcle)",
            "国内早期加固方案",
            listOf("libsecexe.so", "libsecmain.so", "bangcle", "SecShell")
        ),
        Rule(
            "腾讯乐固 / TP (Tencent)",
            "腾讯 Bugly 加固 / 天御",
            listOf("libshell.so", "libshellx", "tencent", "libshella.so", "libshellx-super")
        ),
        Rule(
            "爱加密 (Ijiami)",
            "北京智游爱加密",
            listOf("libexec.so", "ijiami", "exec-native")
        ),
        Rule(
            "百度加固 (Baidu)",
            "百度安全加固",
            listOf("libbaiduprotect.so", "baiduprotect", "baidu")
        ),
        Rule(
            "网易易盾 (NetEase)",
            "网易云盾",
            listOf("libnesec.so", "nesec", "netease")
        ),
        Rule(
            "阿里聚安全 (Alibaba)",
            "阿里聚安全/阿里移动安全",
            listOf("libsgmain.so", "libsgsecuritybody.so", "alibaba", "aliyun", "libaesmain")
        ),
        Rule(
            "腾讯乐固原腾讯手机管家",
            "原 Tencent 加固老版本",
            listOf("libtup.so", "libmobisec.so", "libtss.so")
        ),
        Rule(
            "娜迦 / DEX 加密",
            "娜迦爱加密老版本特征",
            listOf("libchaosvmp.so", "libddog.so", "libfdog.so", "nagain")
        ),
        Rule(
            "OLLVM 混淆 (推测)",
            "未发现商业壳特征，但节名/导出异常，可能是 OLLVM 混淆编译",
            listOf(".bss.llvm.", ".text.llvm", "obfuscator")
        ),
        Rule(
            "加壳/加密段 (可疑)",
            "发现高熵节段，可能是自加密壳",
            listOf(".packed", ".enc", ".crypt")
        )
    )

    fun detect(bytes: ByteArray, sections: List<com.sodecompiler.app.elf.Section>): List<Hit> {
        val text = buildString {
            val limit = minOf(bytes.size, 2 * 1024 * 1024)
            for (i in 0 until limit) {
                val c = bytes[i].toInt() and 0xff
                append(if (c in 0x20..0x7e) c.toChar() else ' ')
            }
        }
        val sectionNames = sections.joinToString(" ") { it.name.lowercase() }
        val haystack = text.lowercase() + " " + sectionNames

        val hits = ArrayList<Hit>()
        for (rule in RULES) {
            val found = rule.patterns.filter { p -> haystack.contains(p.lowercase()) }
            if (found.isNotEmpty()) {
                hits.add(Hit(rule.name, rule.desc, found.joinToString(", ")))
            }
        }
        if (hits.isEmpty()) {
            hits.add(Hit("未识别到商业壳", "未发现常见加固特征字符串/节名，可能是原生未加固 .so，或使用了非常规/私有混淆", "—"))
        }
        return hits
    }

    /** Shannon entropy 0..8 for a byte range. >7.0 usually means compressed/encrypted. */
    fun entropy(bytes: ByteArray, off: Int, len: Int): Double {
        if (len <= 0) return 0.0
        val freq = IntArray(256)
        var n = 0
        var i = off
        while (i < off + len && i < bytes.size) {
            freq[bytes[i].toInt() and 0xff]++
            i++; n++
        }
        if (n == 0) return 0.0
        var e = 0.0
        for (f in freq) {
            if (f == 0) continue
            val p = f.toDouble() / n
            e -= p * (Math.log(p) / Math.log(2.0))
        }
        return e
    }

    /** Try all 256 single-byte XOR keys on a window and return top candidates. */
    fun bruteXor(bytes: ByteArray, window: Int = 4096): List<Pair<Int, Int>> {
        val n = minOf(window, bytes.size)
        val scores = ArrayList<Pair<Int, Int>>(256)
        for (key in 0..255) {
            var printable = 0
            var i = 0
            while (i < n) {
                val c = (bytes[i].toInt() xor key) and 0xff
                if (c in 0x20..0x7e || c == 0x0a || c == 0x0d || c == 0x09) printable++
                i++
            }
            scores.add(key to printable)
        }
        return scores.sortedByDescending { it.second }.take(5)
    }
}
