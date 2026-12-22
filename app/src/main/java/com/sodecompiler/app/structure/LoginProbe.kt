package com.sodecompiler.app.structure

import java.io.File

/**
 * 登录票据探测：不去猜，直接翻本机上网易客户端留下的痕迹。
 * 找到什么就自动填什么，找不到就明确说「缺哪一样、去哪补」。
 */
object LoginProbe {

    const val SD = "/storage/emulated/0"

    data class Ticket(
        val account: String,
        val uid: String,
        val session: String,
        val cookie: String,
        val from: String
    ) {
        val filled: Int get() = listOf(account, uid, session, cookie).count { it.isNotBlank() }
        fun summary(): String = buildString {
            append(from)
            if (uid.isNotBlank()) append(" · uid=").append(uid)
            if (account.isNotBlank()) append(" · ").append(account)
            if (session.isNotBlank()) append(" · session=").append(session.take(8)).append("…")
            if (cookie.isNotBlank()) append(" · cookie=").append(cookie.take(10)).append("…")
        }
    }

    data class Slot(val path: String, val readable: Boolean, val note: String)

    private val RE_ACC = Regex("""(?i)(?:account|username|user_name|nickname|phone|email)\s*["']?\s*[:=]\s*["']([^"'\r\n]{2,40})""")
    private val RE_UID = Regex("""(?i)(?:uid|userId|user_id)\s*["']?\s*[:=]\s*["']?([0-9]{6,20})\b""")
    private val RE_SES = Regex("""(?i)(?:sessionid|session_id|session|sauth|token)\s*["']?\s*[:=]\s*["']([A-Za-z0-9_.\-]{16,200})""")
    private val RE_COOKIE = Regex("""(?i)(?:cookie|set-cookie)\s*["']?\s*[:=]\s*["']?([A-Za-z0-9_=%.;:\-]{20,400})""")

    private val TEXT_EXT = setOf("json", "txt", "cfg", "ini", "conf", "dat", "log", "xml", "properties", "")

    private fun roots() = listOf(
        "$SD/games/com.netease",
        "$SD/games/com.netease/x19",
        "$SD/games/com.netease/minecraftpe",
        "$SD/Android/data/com.netease.x19/files",
        "$SD/Download",
        "$SD/SoDecompiler",
        "$SD/SoDecompiler/room",
        "/data/data/com.netease.x19/files",
        "/data/user/0/com.netease.x19/files"
    )

    /** 每个候选位置能不能读，读不到就说明原因——这本身就是「要填什么」的答案。 */
    fun slots(): List<Slot> = roots().map { path ->
        val f = File(path)
        when {
            !f.exists() -> Slot(path, false, "不存在（客户端没写到这里）")
            !f.canRead() -> Slot(path, false, "读不到（Android 11 起别的应用进不了 Android/data；/data/data 要 root 或 Termux su）")
            else -> {
                val n = runCatching { f.walkTopDown().maxDepth(2).count { it.isFile } }.getOrDefault(0)
                Slot(path, true, "可读，里面 $n 个文件")
            }
        }
    }

    private fun hit(file: File, text: String): Ticket? {
        val acc = RE_ACC.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val uid = RE_UID.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val ses = RE_SES.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val ck = RE_COOKIE.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        if (acc.isBlank() && uid.isBlank() && ses.isBlank() && ck.isBlank()) return null
        // 至少要有一项够格，避免把随便一个数字当 uid
        if (uid.isBlank() && ses.isBlank() && ck.isBlank() && acc.length < 4) return null
        return Ticket(acc, uid, ses, ck, file.path.removePrefix("$SD/"))
    }

    /** 全盘翻一遍可读位置，返回所有疑似票据。 */
    fun probe(limit: Int = 8): List<Ticket> {
        val out = ArrayList<Ticket>()
        var seen = 0
        for (s in slots()) {
            if (!s.readable) continue
            val root = File(s.path)
            runCatching {
                root.walkTopDown().maxDepth(3)
                    .onEnter { !it.name.startsWith(".") }
                    .forEach { f ->
                        if (seen >= 400 || out.size >= limit) return@forEach
                        if (!f.isFile || f.length() > 4L * 1024 * 1024) return@forEach
                        val ext = f.name.substringAfterLast('.', "").lowercase()
                        if (ext !in TEXT_EXT) return@forEach
                        seen++
                        val text = runCatching { f.readText() }.getOrNull()?.take(262144) ?: return@forEach
                        hit(f, text)?.let { t -> if (out.none { o -> o.from == t.from }) out.add(t) }
                    }
            }
        }
        return out.sortedByDescending { it.filled }
    }

    /** 人话报告：找到了什么 / 没找到什么 / 下一步填哪儿。 */
    fun report(): String {
        val sb = StringBuilder()
        val tks = probe()
        if (tks.isEmpty()) {
            sb.append("本机没翻到现成票据。\n")
        } else {
            sb.append("翻到 ${tks.size} 处线索：\n")
            tks.forEach { sb.append("  ● ").append(it.summary()).append('\n') }
        }
        val unread = slots().filter { !it.readable }
        if (unread.isNotEmpty()) {
            sb.append("读不到的：\n")
            unread.take(4).forEach { sb.append("  × ").append(it.path).append(" — ").append(it.note).append('\n') }
        }
        sb.append(guidance(tks))
        return sb.toString()
    }

    /** 把票子直接转成要填的几个框。 */
    fun apply(t: Ticket): Map<String, String> = mapOf(
        "account" to t.account,
        "uid" to t.uid,
        "cookie" to (t.cookie.ifBlank { t.session })
    )

    fun guidance(tks: List<Ticket> = emptyList()): String {
        val sb = StringBuilder()
        sb.append("\n导入器只认这几样，手上有什么就填什么：\n")
        sb.append("  · 账号：小号的网易账号（手机号或邮箱，登录用）\n")
        sb.append("  · uid：一串数字，跟着账号走，票子里有就自动填\n")
        sb.append("  · Cookie：网页面板或抓包里那一长串，最保险\n")
        sb.append("  · 鉴权码：导入器自己界面上显示的那个，不是这里给的\n")
        if (tks.isEmpty()) {
            sb.append("\n往哪补：\n")
            sb.append("  1) 在网易客户端里重新登录一次小号，再点本按钮，客户端会把票据写回文件\n")
            sb.append("  2) 把票据文本丢进 /storage/emulated/0/SoDecompiler/ 再点一次，这里会直接读到\n")
            sb.append("  3) 有 Termux 的话，用 ai 页的「检查终端环境」确认 su 可用，就能读 /data/data\n")
        } else {
            val t = tks.first()
            sb.append("\n已自动填：")
            val got = buildList {
                if (t.account.isNotBlank()) add("账号")
                if (t.uid.isNotBlank()) add("uid")
                if (t.cookie.isNotBlank()) add("Cookie")
                if (t.session.isNotBlank()) add("session")
            }
            sb.append(if (got.isEmpty()) "无" else got.joinToString("、")).append('\n')
            val miss = buildList {
                if (t.account.isBlank()) add("账号")
                if (t.uid.isBlank()) add("uid")
                if (t.cookie.isBlank() && t.session.isBlank()) add("Cookie")
            }
            if (miss.isNotEmpty()) sb.append("还缺：").append(miss.joinToString("、")).append("，从上面那个位置复制，或重新登录一次再点。\n")
        }
        return sb.toString()
    }
}
