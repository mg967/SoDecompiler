package com.sodecompiler.app.desktop

import java.io.File

/**
 * 所有「填路径」的输入框统一走这里。
 *
 * 现场遇到的粘法五花八门：MT 复制的是 `file:///storage/...`、有的带引号、有的带
 * `%20`、有的少了前导斜杠（`storage/emulated/0/...`）、有的写 `/sdcard/`、
 * 有的还带一行「文件名: xxx」。以前各窗口各写一套 trim，破译窗口直接把
 * `file://...` 当路径去 File() 打开，必然 isFile=false → 「文件不存在」。
 */
object PathFix {

    fun clean(raw: String): String {
        var v = raw.replace("\r", "")
        // 多行粘贴（列表里一次复制了好几行）只取第一行有内容的
        if (v.contains('\n')) v = v.lines().firstOrNull { it.isNotBlank() } ?: v
        v = v.trim()
        // 前后可能带引号、书名号、括号、全角空格、NBSP
        val junk = charArrayOf('"', '\'', '`', '「', '」', '『', '』', '（', '）', '(', ')', '<', '>', '\u3000', '\u00A0')
        v = v.trimStart(*junk).trimEnd(*junk, ',', ';', '、').trim()
        // 去掉「文件名: 」这类前缀
        Regex("^(文件名|路径|路径名|path|file)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
            .find(v)?.let { v = v.substring(it.range.last + 1).trim() }
        // Windows 反斜杠 / 连续斜杠
        v = v.replace('\\', '/').replace(Regex("/{2,}"), "/")
        // file:// 前缀（大小写都认，中间残留在也剥）
        v = Regex("^file:\\/\\/", RegexOption.IGNORE_CASE).replace(v, "")
        v = v.replace("file://", "")
        // 查询串、锚点、尾注
        v = v.substringBefore('?').substringBefore('#').trim()
        // URL 编码（%20、中文 %E4%B8%AD 等）
        v = runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
        // 尾部斜杠（根目录 "/" 保留）
        while (v.length > 1 && v.endsWith("/")) v = v.dropLast(1)
        // 常见别名 / 省了前导斜杠的写法 → 真实路径
        v = when {
            v == "/sdcard" || v.startsWith("/sdcard/") ->
                "/storage/emulated/0" + v.removePrefix("/sdcard")
            v.startsWith("/storage/self/primary") ->
                "/storage/emulated/0" + v.removePrefix("/storage/self/primary")
            v.startsWith("/mnt/sdcard") ->
                "/storage/emulated/0" + v.removePrefix("/mnt/sdcard")
            v.startsWith("sdcard/") -> "/storage/emulated/0/" + v.removePrefix("sdcard/")
            v.startsWith("storage/") -> "/$v"
            v.startsWith("emulated/0") -> "/storage/$v"
            v.startsWith("Android/") || v.startsWith("Download/") ||
                v.startsWith("DCIM/") || v.startsWith("Documents/") ->
                "/storage/emulated/0/$v"
            else -> v
        }
        return v
    }

    /** 打不开的原因（一句人话）；null 表示这个路径能用 */
    fun problem(p: String): String? {
        if (p.isBlank()) return "路径是空的：把文件完整路径粘进来"
        if (p.startsWith("content://") || p.startsWith("android.resource://")) {
            return "这是 content:// 地址，不是文件路径。\n在 MT 管理器里长按文件 → 复制路径（形如 /storage/emulated/0/…）"
        }
        val f = File(p)
        if (f.isDirectory) return "这是目录，不是文件。\n请给到具体文件：$p"
        if (!f.exists()) {
            val parent = f.parentFile
            return when {
                parent != null && parent.exists() ->
                    "目录在，但里面没有这个文件：$p\n（确认名字有没有打错、是不是已经被删/改名）"
                parent != null -> "上级目录都不存在：$p"
                else -> "路径不存在：$p"
            }
        }
        if (!f.canRead()) return "没有读取权限：$p\n（到系统设置里给「所有文件访问权限」）"
        return null
    }
}
