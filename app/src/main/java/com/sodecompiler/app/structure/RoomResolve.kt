package com.sodecompiler.app.structure

import java.io.File

/**
 * 房间号 → 直连地址。
 *
 * 网易的联机房间不会把 host:port 写在界面上，但客户端自己连接时必须知道它，
 * 所以这个地址一定会落在客户端的日志/缓存/配置文件里。这里不解协议、不动无障碍，
 * 只读客户端自己写的文件，把里面出现过的「地址:端口」全部捞出来。
 *
 * 捞到之后：房间号 + 这个地址一起交给现成的导入器（HW / AetherEdge / FIClash / NexusEgo）
 * 或协议机器人（Vector），它们就能进房把命令发出去——整个过程不用你手填 IP。
 */
object RoomResolve {

    data class Hit(
        val addr: String,
        val host: String,
        val port: Int,
        val from: String,
        val mtime: Long,
        val nearRoom: Boolean   // 同一行/邻近出现过房间号，可信度更高
    )

    private val DIRS = listOf(
        "/storage/emulated/0/Android/data/com.netease.x19",
        "/storage/emulated/0/Android/data/com.netease.mc",
        "/storage/emulated/0/games/com.netease",
        "/data/data/com.netease.x19",
        "/data/user/0/com.netease.x19"
    )

    private val IP_PORT = Regex("((?:\\d{1,3}\\.){3}\\d{1,3}):(\\d{2,5})")
    private val HOST_PORT = Regex("([A-Za-z0-9][A-Za-z0-9._-]{4,60}\\.(?:com|cn|net|xyz|top|io|cc|me)):(\\d{2,5})")

    private val TEXT_EXT = listOf(
        ".log", ".txt", ".json", ".dat", ".xml", ".cfg", ".ini", ".yml", ".yaml", ".conf", ".cache", ".properties"
    )

    /**
     * @param roomNo 房间号，用来判断哪条记录更可能是这个房间
     */
    fun candidates(roomNo: String = ""): List<Hit> {
        val out = ArrayList<Hit>()
        var scanned = 0
        for (path in DIRS) {
            val root = File(path)
            if (!root.exists() || !root.canRead()) continue
            walk(root, 0) { f ->
                if (scanned > 1200) return@walk
                if (!f.isFile || f.length() > 16L * 1024 * 1024 || f.length() < 8) return@walk
                val n = f.name.lowercase()
                val looksText = TEXT_EXT.any { n.endsWith(it) } || n.contains("log") || n.contains("cache")
                if (!looksText) return@walk
                scanned++
                val txt = runCatching { f.readText() }.getOrNull() ?: return@walk
                val lines = txt.split('\n')
                for (i in lines.indices) {
                    val line = lines[i]
                    if (line.length > 600) continue
                    for (m in IP_PORT.findAll(line)) {
                        addHit(out, m.value, m.groupValues[1], m.groupValues[2].toIntOrNull() ?: continue,
                            f, roomNo, nearRoom(lines, i, roomNo))
                    }
                    for (m in HOST_PORT.findAll(line)) {
                        addHit(out, m.value, m.groupValues[1], m.groupValues[2].toIntOrNull() ?: continue,
                            f, roomNo, nearRoom(lines, i, roomNo))
                    }
                }
            }
        }
        // 近房间的排前面，其次按文件修改时间
        return out.distinctBy { it.addr }
            .sortedWith(compareByDescending<Hit> { it.nearRoom }.thenByDescending { it.mtime })
            .take(30)
    }

    private fun addHit(
        out: MutableList<Hit>, addr: String, host: String, port: Int,
        f: File, roomNo: String, near: Boolean
    ) {
        // 明显不是游戏端口的先收着，但标出来
        if (port <= 0 || port > 65535) return
        out.add(Hit(addr, host, port, f.absolutePath, f.lastModified(), near))
    }

    /** 前后三行里有没有出现房间号 */
    private fun nearRoom(lines: List<String>, i: Int, roomNo: String): Boolean {
        if (roomNo.length < 4) return false
        for (k in (i - 3)..(i + 3)) {
            if (k < 0 || k >= lines.size) continue
            if (lines[k].contains(roomNo)) return true
        }
        return false
    }

    private fun walk(f: File, d: Int, onFile: (File) -> Unit) {
        if (d > 5) return
        if (f.isFile) { onFile(f); return }
        val ls = f.listFiles() ?: return
        for (c in ls) {
            if (c.name == "lib" || c.name == "oat" || c.name == "cache_http") continue
            walk(c, d + 1, onFile)
        }
    }

    /** 人话报告 */
    fun report(roomNo: String): String {
        val list = candidates(roomNo)
        val sb = StringBuilder("== 房间 $roomNo 的地址候选 ==\n")
        if (list.isEmpty()) {
            sb.append("没捞到。两个原因：\n")
            sb.append("  · 你还没在这台手机上进过这个房间（客户端没写过连接记录）\n")
            sb.append("  · 记录在 /data/data 里，普通 App 读不到 → 用 Termux 的 su 跑一次\n")
            sb.append("先正常进一次房再点解析，成功率最高。\n")
            return sb.toString()
        }
        for (h in list.take(10)) {
            sb.append(if (h.nearRoom) "★ " else "· ")
            sb.append(h.addr)
            if (h.nearRoom) sb.append("   （附近有房间号，大概率就是这个）")
            sb.append("\n   来源：").append(h.from).append('\n')
        }
        sb.append("\n把挑中的那个地址填进「直连地址」，或者直接交给导入器，就不用再要 IP 了。")
        return sb.toString()
    }

    /**
     * 生成导入任务包：命令列表 + 房间信息 + 说明。
     * 有房间号、有地址、有命令，剩下的交给现成导入器，不用手填 IP。
     */
    fun makeTask(
        doc: StructureDoc,
        roomNo: String,
        serverNo: String,
        addr: String,
        account: String,
        uid: String = ""
    ): String {
        val dir = File("/storage/emulated/0/SoDecompiler/room")
        if (!dir.isDirectory && !dir.mkdirs()) return "建不了目录 ${dir.path}"
        val cmds = McImporter.plan(doc, McImporter.Config(
            host = addr.substringBeforeLast(':', ""),
            port = addr.substringAfterLast(':', "25565").toIntOrNull() ?: 25565,
            neteaseRoom = "$serverNo/$roomNo",
            mode = "command"
        )).lines
        File(dir, "commands.txt").writeText(cmds.joinToString("\n"))
        val meta = buildString {
            append("{\n")
            append("  \"roomNo\": \"").append(roomNo).append("\",\n")
            append("  \"serverNo\": \"").append(serverNo).append("\",\n")
            append("  \"addr\": \"").append(addr).append("\",\n")
            append("  \"account\": \"").append(account).append("\",\n")
            append("  \"uid\": \"").append(uid).append("\",\n")
            append("  \"blocks\": ").append(doc.blocks.size).append(",\n")
            append("  \"commands\": ").append(cmds.size).append("\n")
            append("}\n")
        }
        File(dir, "meta.json").writeText(meta)
        File(dir, "README.txt").writeText(
            """
            房间 $roomNo（服务器 $serverNo）导入任务
            地址 $addr
            命令 ${cmds.size} 条，来源方块 ${doc.blocks.size} 个

            怎么用：
            1) 打开你手机上已有的导入器（HW / AetherEdge / FIClash / NexusEgo 之一）
            2) 房间号填 $roomNo；如果它自己要地址，就填 $addr
            3) 命令文件选 commands.txt（或在导入器里粘贴内容）
            4) 账号用你自己的小号登录；如果它要 Cookie，就在 App 里填 Cookie

            为什么这样能不用 IP：房间号到地址的转换是客户端在本地做的，
            我们已经把客户端自己写进文件的地址捞出来了，导入器要的正是这一条。
            """.trimIndent()
        )
        return "已生成：${dir.path}\n  commands.txt（${cmds.size} 条）\n  meta.json\n  README.txt"
    }
}
