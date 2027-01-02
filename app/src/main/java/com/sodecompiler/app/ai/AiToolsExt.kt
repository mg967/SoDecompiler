package com.sodecompiler.app.ai

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Base64
import com.sodecompiler.app.axml.AXmlParser
import com.sodecompiler.app.decode.FileBreaker
import com.sodecompiler.app.term.PtyTerminal
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile
import java.util.concurrent.atomic.AtomicInteger

/**
 * 扩展工具集：文件读写 / 搜索 / 代码执行 / 网络抓取 / APK 结构。
 * 设计原则：读放开、写收紧（写与删只允许落在 AI 专属工作区内，防止误改系统文件）。
 */
object AiToolsExt {

    private val seq = AtomicInteger(0)

    fun ws(ctx: Context): File = PtyTerminal.workspace(ctx)

    private fun resolve(ctx: Context, raw: String): File {
        val s = raw.trim()
        val w = ws(ctx)
        return when {
            s.isEmpty() || s == "~" -> w
            s.startsWith("~/") -> File(w, s.removePrefix("~/"))
            s.startsWith("/storage") || s.startsWith("/sdcard") -> File(s)
            s.startsWith("/") -> File(s)
            else -> File(w, s)
        }
    }

    private fun insideWs(ctx: Context, f: File): Boolean {
        val w = ws(ctx).canonicalFile.path
        val c = f.canonicalFile.path
        return c == w || c.startsWith("$w/")
    }

    private fun human(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "${n / 1024} KB"
        else -> "${n / (1024 * 1024)} MB"
    }

    /** Termux 的私有目录在别的 App 里读不了，这类路径统一交给 Termux 进程去操作 */
    private fun isTermuxPath(raw: String): Boolean {
        val p = raw.trim()
        return p.contains("com.termux") || p.startsWith("/data/data/com.termux")
    }

    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private suspend fun termuxFileOp(
        name: String, a: JSONObject, shell: suspend (String) -> String
    ): String? {
        val p = shq(a.optString("path"))
        return when (name) {
            "file_list" -> shell("ls -la --time-style=long-iso $p 2>&1 | head -220")
            "file_read" -> {
                val max = a.optInt("max_chars", 60000).coerceIn(500, 150000)
                shell("head -c $max $p 2>&1")
            }
            "file_grep" -> {
                val q = shq(a.optString("query", a.optString("pattern")))
                shell("grep -rn --binary-files=text -I $q $p 2>&1 | head -120")
            }
            else -> null
        }
    }

    suspend fun run(
        name: String,
        a: JSONObject,
        ctx: Context,
        lastReply: String = "",
        shell: suspend (String) -> String
    ): String? {
        // 1) 明确是 Termux 私有路径 → 直接交给 Termux 进程（本 App 的 uid 永远 Permission denied）
        if (isTermuxPath(a.optString("path"))) {
            termuxFileOp(name, a, shell)?.let { return it }
        }

        val local = when (name) {
            "file_list" -> fileList(ctx, a)
            "file_read" -> fileRead(ctx, a)
            "file_write" -> fileWrite(ctx, a, lastReply)
            "file_write_reply" -> fileWriteReply(ctx, a, lastReply)
            "file_copy" -> fileCopy(ctx, a)
            "asset_run" -> assetRun(ctx, a, shell)
            "phone_tap", "phone_swipe", "phone_key", "phone_app" -> PhoneTools.run(name, a, ctx)
            "vnc_status", "vnc_shot", "vnc_click", "vnc_double", "vnc_move", "vnc_type",
            "vnc_key", "vnc_drag", "vnc_scroll" -> VncTools.run(name, a, ctx)
            "remote_status", "remote_exec" -> RemoteTools.run(name, a, ctx)
            "asset_list" -> assetList(ctx)
            "file_replace" -> fileReplace(ctx, a)
            "file_grep" -> fileGrep(ctx, a)
            "file_delete" -> fileDelete(ctx, a)
            "code_run" -> codeRun(ctx, a, shell)
            "http_get" -> httpGet(a)
            "apk_info" -> apkInfo(ctx, a)
            "device_info" -> deviceInfo(ctx)
            "file_crack" -> fileCrack(ctx, a, shell)
            else -> null
        }

        // 2) 本地读不到（例如传的是 ~/xxx 而它其实在 Termux 的 home 里）→ 让 Termux 再试一次
        if (local != null && (local.startsWith("文件不存在") || local.startsWith("路径不存在")) && name in
            setOf("file_read", "file_list", "file_grep")
        ) {
            val p = a.optString("path")
            if (p.isNotBlank()) {
                val remote = termuxFileOp(name, a, shell)
                if (remote != null && remote.isNotBlank() && !remote.contains("No such file") &&
                    !remote.contains("cannot access")
                ) {
                    return "（来自 Termux 环境）\n$remote"
                }
            }
        }
        return local
    }

    // ------------------------------------------------------------------ 破译

    /**
     * 破译：把文件整份丢进 FileBreaker（与「文件破译」标签页同一套算法），
     * 本地读不到时（例如路径在 Termux 私有目录）让 Termux 用 base64 把字节传回来。
     */
    private suspend fun fileCrack(ctx: Context, a: JSONObject, shell: suspend (String) -> String): String {
        val path = a.optString("path").trim()
        if (path.isEmpty()) return "缺少 path 参数"
        val limit = a.optInt("limit", 4).coerceIn(1, 8)
        val preview = a.optInt("preview", 600).coerceIn(200, 3000)

        val bytes: ByteArray = run {
            val f = resolve(ctx, path)
            val local = if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
            if (local != null) return@run local
            // 回退：交给 Termux 读
            val out = shell("base64 -w0 ${shq(path)} 2>/dev/null")
            val clean = out.filterNot { it.isWhitespace() }
            if (clean.length < 4) null
            else runCatching { Base64.decode(clean, Base64.DEFAULT) }.getOrNull()
        } ?: return "读不到这个文件：$path（本地和 Termux 都没拿到字节）"

        if (bytes.isEmpty()) return "文件是空的：$path"
        val hits = FileBreaker.crack(bytes)
        if (hits.isEmpty()) return "没有找到可读的候选结果（文件：$path，${human(bytes.size.toLong())}）"

        val sb = StringBuilder()
        sb.append("文件：").append(path).append("（").append(human(bytes.size.toLong())).append("）\n")
        sb.append("按可读性排序的候选结果（可信度 ≥88 才算真的解出来）：\n")
        hits.take(limit).forEachIndexed { i, h ->
            sb.append("\n[").append(i + 1).append("] ").append(h.method)
            sb.append("　可信度 ").append("%.0f".format(h.score))
            if (h.score >= 88) sb.append("（可信）")
            sb.append("\n")
            val text = h.text.take(preview)
            sb.append(text)
            if (h.text.length > preview) sb.append("\n…（共 ").append(h.text.length).append(" 字符，要全文就用 file_read 读原文件或让用户去「文件破译」页展开）")
            sb.append("\n")
        }
        return sb.toString().trim()
    }

    // ------------------------------------------------------------------ 文件

    private fun fileList(ctx: Context, a: JSONObject): String {
        val root = resolve(ctx, a.optString("path"))
        if (!root.exists()) return "路径不存在：${root.absolutePath}"
        if (!root.isDirectory) return "不是目录：${root.absolutePath}（${human(root.length())}）"
        val depth = a.optInt("depth", 2).coerceIn(0, 4)
        val sb = StringBuilder("目录 ${root.absolutePath}\n")
        var n = 0

        fun walk(f: File, d: Int, indent: String) {
            if (n >= 220) return
            val kids = f.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: return
            for (k in kids) {
                if (n++ >= 220) { sb.append("$indent…（已截断）\n"); return }
                sb.append("$indent${k.name}${if (k.isDirectory) "/" else "  ${human(k.length())}"}\n")
                if (k.isDirectory && d < depth) walk(k, d + 1, "$indent  ")
            }
        }
        walk(root, 0, "")
        return sb.toString().take(30000)
    }

    private fun fileRead(ctx: Context, a: JSONObject): String {
        val f = resolve(ctx, a.optString("path"))
        if (!f.exists() || f.isDirectory) return "文件不存在：${f.absolutePath}"
        val max = a.optInt("maxBytes", 60000).coerceIn(200, 2_000_000)
        val bytes = f.readBytes()
        // 二进制探测：前 512 字节出现 NUL 就当二进制
        val probe = bytes.take(512)
        if (probe.any { it.toInt() == 0 }) {
            return "这是二进制文件（${human(f.length())}），不适合直接读文本。" +
                "可以用 hex_read（若已打开）或 termux_run 里的 file/strings 处理。"
        }
        val text = f.readText()
        return if (text.length <= max) {
            "文件 ${f.name}（${human(f.length())}）\n$text"
        } else {
            "文件 ${f.name}（${human(f.length())}，只显示前 $max 字符）\n${text.take(max)}"
        }
    }

    private fun fileWrite(ctx: Context, a: JSONObject, lastReply: String): String {
        val f = resolve(ctx, a.optString("path"))
        if (!insideWs(ctx, f) && !Caps.allow(ctx, Caps.FS)) {
            return "拒绝写入：只能写到工作区 ${ws(ctx).absolutePath} 内（要写到手机任意目录，请在设置 → AI 掌控手机里勾选「访问手机目录并生成文件并运行」）"
        }
        val content = decodeContent(a, "content", "content_b64")
            ?: return "content_b64 解码失败（请确认是标准 base64，不带 data: 前缀）"
        var body = normalizeLiteralNewlines(content)
        var note = ""

        // 第一道保险：参数里的缩进被压平了，但上一条回复里有「去掉空白后一模一样」的代码块
        // → 说明模型本身排好过，只是参数这条路丢了空白，直接改用回复里那份。
        if (looksFlat(body)) {
            val fromReply = pickReplyBlock(lastReply, body)
            if (fromReply != null && !looksFlat(fromReply)) {
                body = fromReply
                note = "\n（参数里的缩进被压平，已自动改用你上一条回复里的同一段代码）"
            }
        }

        // 第二道保险：还是压平状态 → 不落盘。写一份跑不起来的代码只会让后面反复报错，直接拒写并给路。
        val ext = f.name.substringAfterLast('.', "").lowercase()
        if (ext in setOf("py", "pyw", "yaml", "yml") && isIndentBroken(body)) {
            val pth = a.optString("path")
            return "已拒写 ${f.name}：内容里的缩进被压平了（以 : 结尾的块后面没有更深的缩进），这份写下去也跑不起来。\n" +
                "三条路任选一条：\n" +
                "① 把完整代码放进你回复正文的三个反引号代码块里，然后调用 file_write_reply(path=\"$pth\")——App 从回复里原样搬，缩进一个字节都不会变；\n" +
                "② 用 lines 数组：每行写成「层级|内容」，例如 0|def main(): 1|try: 2|print(1) 1|except Exception: 2|pass，层级是数字，空格由 App 生成；\n" +
                "③ 只是想跑现成脚本的话，先 asset_list 看有没有内置的，asset_run 直接执行。"
        }

        if (a.optBoolean("append", false)) f.appendText(body) else f.writeText(body)
        return "已写入 ${f.name}（${f.length()} 字节 / ${body.count { it == '\n' } + 1} 行，当前工作区：${ws(ctx).absolutePath}）" +
            note + indentReport(body)
    }

    /** 行首缩进 <=1 个空格，却出现以 : 结尾的块 → 认定被压平 */
    private fun looksFlat(t: String): Boolean {
        val ls = t.lines()
        if (ls.count { it.isNotBlank() } < 2) return false
        for (i in ls.indices) {
            val cur = ls[i]
            val s = cur.trimEnd()
            if (!s.endsWith(":") || s.trimStart().startsWith("#")) continue
            if (cur.takeWhile { it == ' ' }.length > 1) continue
            val next = ls.drop(i + 1).firstOrNull { it.isNotBlank() } ?: continue
            val ni = next.takeWhile { it == ' ' }.length
            if (ni <= 1) return true
        }
        return false
    }

    private fun isIndentBroken(t: String): Boolean = looksFlat(t)

    private fun squash(t: String): String = t.filterNot { it.isWhitespace() }

    /** 在回复里找一段「去空白后与 flat 相同」的代码块 */
    private fun pickReplyBlock(lastReply: String, flat: String): String? {
        if (lastReply.isBlank()) return null
        val key = squash(flat)
        if (key.isEmpty()) return null
        return Regex("```[a-zA-Z0-9_+.#-]*\\r?\\n([\\s\\S]*?)```").findAll(lastReply)
            .map { it.groupValues[1].trimEnd('\n') }
            .firstOrNull { squash(it) == key }
    }

    /** 模型把换行写成两个字符「\\n」时还原成真换行（只在整份没有真换行时生效） */
    private fun normalizeLiteralNewlines(s: String): String {
        if (s.contains('\n')) return s
        if (!s.contains("\\n")) return s
        return s.replace("\\r\\n", "\n").replace("\\n", "\n").replace("\\t", "\t")
    }

    private fun fileWriteReply(ctx: Context, a: JSONObject, lastReply: String): String {
        val f = resolve(ctx, a.optString("path"))
        if (!insideWs(ctx, f) && !Caps.allow(ctx, Caps.FS)) {
            return "拒绝写入：只能写到工作区 ${ws(ctx).absolutePath} 内（任意目录写入需要开「AI 掌控手机」里的目录权限）"
        }
        if (lastReply.isBlank()) {
            return "上一条回复没有正文。用法：先用 ``` 把完整代码包成代码块回复，再调用 file_write_reply。"
        }
        val blocks = Regex("```[a-zA-Z0-9_+.#-]*\\r?\\n([\\s\\S]*?)```").findAll(lastReply)
            .map { it.groupValues[1] }
            .toList()
        if (blocks.isEmpty()) {
            return "上一条回复里没有代码块。请把代码用三个反引号包起来再回复一次，然后重新调用本工具。"
        }
        val idx = a.optInt("index", blocks.size - 1).coerceIn(0, blocks.size - 1)
        val code = blocks[idx].trimEnd('\n')
        val body = if (a.optBoolean("append", false)) {
            f.appendText(code + "\n"); f.readText()
        } else {
            f.writeText(code); code
        }
        return "已从回复搬入第 ${idx + 1}/${blocks.size} 个代码块 → ${f.name}（${f.length()} 字节 / ${body.count { it == '\n' } + 1} 行）" +
            indentReport(body)
    }

    /** 原样复制/移动文件，不做任何文本转换 */
    private fun fileCopy(ctx: Context, a: JSONObject): String {
        val fromS = a.optString("from")
        val toS = a.optString("to")
        if (fromS.isBlank() || toS.isBlank()) return "缺少 from / to 参数"
        val src = resolve(ctx, fromS)
        if (!src.exists()) return "源文件不存在：${src.absolutePath}"
        val dst = resolve(ctx, toS)
        if (!insideWs(ctx, dst) && !Caps.allow(ctx, Caps.FS)) return "拒绝写入：目标必须在工作区 ${ws(ctx).absolutePath} 内"
        dst.parentFile?.mkdirs()
        val move = a.optBoolean("move", false)
        val ok = runCatching {
            src.copyTo(dst, overwrite = true)
            if (move) src.delete()
            true
        }.getOrDefault(false)
        if (!ok) return "复制失败（权限不足或空间不够）：${src.absolutePath} → ${dst.absolutePath}"
        return "已${if (move) "移动" else "复制"} ${src.name} → ${dst.absolutePath}（${dst.length()} 字节，内容未改动）"
    }

    /** 列出 App 内置的现成脚本（打进 APK 的 assets/scripts） */
    private fun assetList(ctx: Context): String {
        val names = runCatching { ctx.assets.list("scripts")?.toList() ?: emptyList() }.getOrDefault(emptyList())
        if (names.isEmpty()) return "内置脚本为空"
        return "内置脚本（可直接用 asset_run 执行）：\n" + names.joinToString("\n") { "· $it" }
    }

    /**
     * 跑内置脚本：把 assets/scripts 里的脚本原样复制到工作区再执行。
     * 这类脚本的缩进是编译期就写好的，完全不经模型的手，所以不会出现「缩进被压平」。
     */
    private suspend fun assetRun(ctx: Context, a: JSONObject, shell: suspend (String) -> String): String {
        val raw = a.optString("name").trim()
        if (raw.isEmpty()) return "缺少 name 参数（先用 asset_list 看有哪些脚本）"
        val name = if (raw.contains('.')) raw else "$raw.py"
        val dst = File(ws(ctx), name)
        val copied = runCatching {
            ctx.assets.open("scripts/$name").use { input ->
                dst.outputStream().use { out -> input.copyTo(out) }
            }
            true
        }.getOrDefault(false)
        if (!copied) return "没有这个内置脚本：$name（先用 asset_list 看可用列表）"
        val args = a.optString("args").trim()
        val cmd = "cd ${shq(ws(ctx).absolutePath)} && python3 ${shq(dst.absolutePath)}${if (args.isEmpty()) "" else " $args"}"
        val out = shell(cmd)
        return "已把内置脚本 $name 复制到 ${dst.absolutePath} 并执行：\n$out"
    }

    /** 文本参数：优先 lines 数组 / base64，最后才是原文（原文最容易被模型压平缩进） */
    private fun decodeContent(a: JSONObject, plain: String, b64: String, linesKey: String = "lines"): String? {
        val arr = a.optJSONArray(linesKey)
        if (arr != null && arr.length() > 0) {
            // 每行可以写「层级|内容」，例如 "2|return x"。层级是数字，不是空格，
            // 所以不管传输链路怎么处理空白，缩进都不会丢。
            val unit = " ".repeat(a.optInt("indent", 4).coerceIn(1, 8))
            val levelRe = Regex("^\\s*(\\d{1,2})\\|(.*)$")
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                if (i > 0) sb.append('\n')
                val raw = arr.optString(i)
                val m = levelRe.find(raw)
                if (m != null) {
                    sb.append(unit.repeat(m.groupValues[1].toInt())).append(m.groupValues[2])
                } else {
                    sb.append(raw)
                }
            }
            return sb.toString()
        }
        val rawB64 = a.optString(b64)
        if (rawB64.isNotBlank()) {
            return runCatching {
                String(android.util.Base64.decode(rawB64.filterNot { it.isWhitespace() }, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
        }
        if (a.optBoolean("b64", false)) {
            return runCatching {
                String(android.util.Base64.decode(a.optString(plain).filterNot { it.isWhitespace() }, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
        }
        return a.optString(plain)
    }

    /**
     * 缩进回执：把前几行非空行的行首空格数量报出来（·=空格），
     * 模型据此能立刻发现「缩进是不是被压平了」，不用猜。
     */
    private fun indentReport(text: String): String {
        val nonEmpty = text.lines().filter { it.isNotBlank() }
        val sample = nonEmpty.take(3)
        if (sample.isEmpty()) return ""
        val shown = sample.joinToString(" ⏎ ") { line ->
            val lead = line.takeWhile { it == ' ' }.length
            "[${lead}空格]" + line.trimStart().take(30)
        }
        // 硬检测：以「:」结尾的行，下一行缩进没有更深 → 这个块是空的/被压平了
        val lines = text.lines()
        val broken = ArrayList<Int>()
        lines.forEachIndexed { i, cur ->
            if (!cur.trimEnd().endsWith(":") || cur.trimStart().startsWith("#")) return@forEachIndexed
            val curIn = cur.takeWhile { it == ' ' }.length
            val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() } ?: return@forEachIndexed
            if (next.takeWhile { it == ' ' }.length <= curIn) broken.add(i + 1)
        }
        if (broken.isNotEmpty()) {
            return "\n缩进回执：$shown" +
                "\n❌ 第 ${broken.take(5).joinToString("/")} 行的块（以 : 结尾）后面没有缩进，文件跑不起来。改用 lines 数组 + 「层级|内容」重写：" +
                "\n   lines=[\"0|def main():\",\"1|try:\",\"2|pass\",\"1|except Exception:\",\"2|pass\"]"
        }
        // 只有 1 个空格的行首 + 出现 python 关键字 → 基本可以断定缩进被压平了
        val flattened = sample.any { it.startsWith(" ") && !it.startsWith("  ") } &&
            Regex("^\\s*(def|class|for|if|elif|else|while|try|except|with)\\b", RegexOption.MULTILINE)
                .containsMatchIn(text)
        val warn = if (flattened)
            "\n⚠ 缩进疑似被压平（行首只有 1 个空格）。缩进敏感的代码请把内容做 base64 后用 content_b64 重写，那条通道不改动任何字节。"
        else ""
        return "\n缩进回执：$shown$warn"
    }

    private fun fileReplace(ctx: Context, a: JSONObject): String {
        val f = resolve(ctx, a.optString("path"))
        if (!insideWs(ctx, f)) return "拒绝修改：只能改工作区内的文件"
        if (!f.exists()) return "文件不存在：${f.name}"
        val old = a.optString("old")
        val new = a.optString("new")
        if (old.isEmpty()) return "old 不能为空"
        val text = f.readText()
        val count = text.split(old).size - 1
        if (count == 0) return "没有找到要替换的内容"
        val out = if (a.optBoolean("all", true)) text.replace(old, new) else text.replaceFirst(old, new)
        f.writeText(out)
        return "已替换 ${if (a.optBoolean("all", true)) count else 1} 处"
    }

    private fun fileGrep(ctx: Context, a: JSONObject): String {
        val pattern = a.optString("pattern")
        if (pattern.isEmpty()) return "缺少 pattern"
        val root = resolve(ctx, a.optString("path"))
        val glob = a.optString("glob").trim()
        val re = runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
        val sb = StringBuilder()
        var files = 0
        var hits = 0

        fun match(f: File) {
            if (files++ > 400 || hits >= 60) return
            if (f.length() > 2 * 1024 * 1024) return
            val text = runCatching { f.readText() }.getOrNull() ?: return
            text.lineSequence().forEachIndexed { i, line ->
                if (hits >= 60) return
                val ok = if (re != null) re.containsMatchIn(line) else line.contains(pattern, true)
                if (ok) { sb.append("${f.name}:${i + 1}: ${line.trim().take(160)}\n"); hits++ }
            }
        }

        fun walk(f: File, d: Int) {
            if (d > 4) return
            if (f.isDirectory) {
                f.listFiles()?.forEach { walk(it, d + 1) }
            } else if (glob.isEmpty() || f.name.lowercase().endsWith(glob.removePrefix("*").lowercase())
                || f.name.lowercase().contains(glob.lowercase())
            ) match(f)
        }
        if (!root.exists()) return "路径不存在：${root.absolutePath}"
        walk(root, 0)
        return if (sb.isEmpty()) "没有匹配（扫描 $files 个文件）" else sb.toString()
    }

    private fun fileDelete(ctx: Context, a: JSONObject): String {
        val f = resolve(ctx, a.optString("path"))
        if (!insideWs(ctx, f)) return "拒绝删除：只能删工作区内的文件"
        if (f.canonicalPath == ws(ctx).canonicalPath) return "不能删除工作区根目录"
        if (!f.exists()) return "文件不存在"
        val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
        return if (ok) "已删除 ${f.name}" else "删除失败（可能被占用）"
    }

    // ------------------------------------------------------------------ 执行

    private suspend fun codeRun(ctx: Context, a: JSONObject, shell: suspend (String) -> String): String {
        val lang = a.optString("language", "python").trim().lowercase()
        val code = decodeContent(a, "code", "code_b64") ?: return "code_b64 解码失败"
        if (code.isEmpty()) return "缺少 code"

        val (ext, bin) = when (lang) {
            "python", "py", "python3" -> "py" to "python3"
            "node", "js", "javascript" -> "js" to "node"
            "sh", "shell", "bash", "cmd" -> "sh" to "sh"
            else -> return "不支持的语言：$lang（可选 python / node / sh）"
        }
        val dir = File(ws(ctx), ".run").apply { mkdirs() }
        val f = File(dir, "code_${seq.incrementAndGet()}.$ext")
        f.writeText(code)

        // 先看当前 shell 有没有这个解释器（内置终端是 /system/bin/sh，通常只有 sh）
        val probe = shell("command -v $bin >/dev/null 2>&1 && echo OK || echo MISSING")
        if (probe.contains("OK") && !probe.contains("MISSING")) {
            return shell("$bin '${f.absolutePath}'")
        }
        // 回退到 Termux：完整 Linux 才有 python/node
        val termux = TermuxBridge.run(ctx, "$bin '${f.absolutePath}'", timeoutSec = 90, visible = false)
        if (termux.contains("未安装") || termux.contains("不支持") || termux.contains("no such") ||
            termux.contains("not found") || termux.contains("Permission denied") && termux.contains("termux")
        ) {
            return "运行环境里找不到 $bin。在 ZeroTermux 里执行 pkg install ${if (bin == "python3") "python" else "nodejs"} 即可。\n\n$termux"
        }
        return termux
    }

    // ------------------------------------------------------------------ 网络

    private fun httpGet(a: JSONObject): String {
        val url = a.optString("url").trim()
        if (url.isEmpty()) return "缺少 url"
        val max = a.optInt("maxBytes", 60000).coerceIn(200, 2_000_000)
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoDecompiler")
            }
            val code = conn.responseCode
            val body = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            "HTTP $code（${body.length} 字符）\n${body.take(max)}"
        } catch (t: Throwable) {
            "请求失败：${t.message}"
        }
    }

    // ------------------------------------------------------------------ 包结构

    private fun apkInfo(ctx: Context, a: JSONObject): String {
        val f = resolve(ctx, a.optString("path"))
        if (!f.exists()) return "文件不存在：${f.absolutePath}"
        val sb = StringBuilder("${f.name}（${human(f.length())}）\n")
        return try {
            ZipFile(f).use { zf ->
                val entries = zf.entries().toList()
                val dex = entries.filter { it.name.endsWith(".dex") }
                val so = entries.filter { it.name.endsWith(".so") }
                sb.appendLine("条目 ${entries.size} 个；dex ${dex.size} 个（${human(dex.sumOf { it.size })}）；so ${so.size} 个")
                val key = entries.filter { it.name.startsWith("lib/") || it.name == "resources.arsc" }
                key.take(20).forEach { sb.appendLine("  ${it.name}  ${if (it.size > 0) human(it.size) else "目录"}") }

                val manifestEntry = zf.getEntry("AndroidManifest.xml")
                if (manifestEntry != null) {
                    val raw = zf.getInputStream(manifestEntry).use { it.readBytes() }
                    val text = runCatching { AXmlParser.parse(raw) }.getOrNull()
                    if (text != null) {
                        listOf(
                            "package" to Regex("""package="([^"]+)""""),
                            "versionName" to Regex("""versionName="([^"]+)""""),
                            "versionCode" to Regex("""versionCode="([^"]+)""""),
                            "minSdk" to Regex("""minSdkVersion="([^"]+)""""),
                            "targetSdk" to Regex("""targetSdkVersion="([^"]+)"""")
                        ).forEach { (k, re) ->
                            re.find(text)?.let { sb.appendLine("$k: ${it.groupValues[1]}") }
                        }
                        val perms = Regex("""uses-permission[^>]*name="([^"]+)"""")
                            .findAll(text).map { it.groupValues[1] }.toList()
                        if (perms.isNotEmpty()) sb.appendLine("权限(${perms.size}): ${perms.joinToString(", ")}")
                    } else sb.appendLine("AndroidManifest.xml 是明文或解析失败")
                } else sb.appendLine("没有 AndroidManifest.xml（不是 APK）")
                Unit
            }
            sb.toString()
        } catch (t: Throwable) {
            "不是可读的 zip/apk：${t.message}"
        }
    }

    private fun deviceInfo(ctx: Context): String {
        val sb = StringBuilder()
        sb.appendLine("设备：${Build.BRAND} ${Build.MODEL}")
        sb.appendLine("系统：Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        sb.appendLine("ABI：${Build.SUPPORTED_ABIS.joinToString(", ")}")
        val dm = ctx.resources.displayMetrics
        sb.appendLine("屏幕：${dm.widthPixels}×${dm.heightPixels} @${dm.density} dpi")
        runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            sb.appendLine("内存：可用 ${human(mi.availMem)} / 共 ${human(mi.totalMem)}")
            sb.appendLine("工作区：${ws(ctx).absolutePath}")
        }
        return sb.toString()
    }
}
