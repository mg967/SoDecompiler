package com.sodecompiler.app.structure

import java.io.File

/**
 * 摸清「网易版 Minecraft 在手机上留下了什么」。
 *
 * 思路：不开第三个客户端、不渲染，只把网易自己的文件读出来 ——
 * 里面的登录态（uid / 昵称 / token 缓存）就是现成的账号，不用再登一次、也不用管 IP。
 *
 * 读得到什么取决于权限：
 *   · /storage/emulated/0/Android/data/com.netease.x19  —— App 自己能读（存档、日志、配置）
 *   · /data/data/com.netease.x19                        —— 要 root，里面有 shared_prefs 的登录缓存
 * 读不到就明确告诉你「要用 Termux 的 su 去读」，不假装成功。
 */
object NeteaseFiles {

    private val PKGS = listOf("com.netease.x19", "com.netease.mc")

    private fun roots(): List<File> {
        val out = ArrayList<File>()
        for (p in PKGS) {
            out.add(File("/data/data/$p"))
            out.add(File("/data/user/0/$p"))
            out.add(File("/storage/emulated/0/Android/data/$p"))
            out.add(File("/sdcard/Android/data/$p"))
            out.add(File("/storage/emulated/0/games/$p"))
        }
        out.add(File("/storage/emulated/0/games/com.netease"))
        out.add(File("/storage/emulated/0/netease"))
        return out
    }

    private val CRED = Regex(
        "\"([A-Za-z0-9_]*(?:uid|user|account|nick|token|session|openid|passport)[A-Za-z0-9_]*)\"\\s*[:=]\\s*\"([^\"]{1,80})\"",
        RegexOption.IGNORE_CASE
    )

    /** 返回一份人话报告 */
    fun probe(): String {
        val sb = StringBuilder()
        sb.append("== 网易客户端文件探测 ==\n")
        var anyRoot = false
        for (r in roots()) {
            if (!r.exists()) continue
            if (!r.canRead()) {
                sb.append("· ${r.path}  存在但读不了（需要 root / Termux su）\n")
                continue
            }
            anyRoot = true
            val size = runCatching { countFiles(r, 0) }.getOrDefault(0)
            sb.append("· ${r.path}  可读，约 $size 个文件\n")
        }
        if (!anyRoot) {
            sb.append("没找到可读的网易目录。分两种情况：\n")
            sb.append("  1) 手机上没装网易版（包名 com.netease.x19）\n")
            sb.append("  2) 装了但数据在 /data/data 里，普通 App 读不到 → 用 Termux 跑：\n")
            sb.append("     su -c 'ls /data/data/com.netease.x19'\n")
            return sb.toString()
        }

        sb.append("\n== 登录相关文件 ==\n")
        var found = 0
        for (r in roots()) {
            if (!r.exists() || !r.canRead()) continue
            walk(r, 0) { f ->
                if (f.isFile && f.length() in 1..(512 * 1024) && looksLikeCredFile(f)) {
                    found++
                    if (found <= 12) {
                        sb.append("· ${f.path}  ${f.length()} B\n")
                        readCreds(f)?.let { sb.append(it) }
                    }
                }
            }
        }
        if (found == 0) sb.append("没找到明显的登录缓存文件（可能在 /data/data 的 shared_prefs 里）\n")
        else if (found > 12) sb.append("… 还有 ${found - 12} 个同类文件\n")

        sb.append("\n== 结论 ==\n")
        sb.append(
            "有 uid / token 就能当「已登录的账号」用：驱动脚本拿它去连，不需要再输密码、不需要 IP。\n" +
                "没有就先用游戏正常登录一次，登录态会落到这些文件里，再回来探测。"
        )
        return sb.toString()
    }

    private fun countFiles(f: File, d: Int): Int {
        if (d > 3) return 0
        if (f.isFile) return 1
        val ls = f.listFiles() ?: return 0
        var n = 0
        for (c in ls) n += if (c.isDirectory) countFiles(c, d + 1) else 1
        return n
    }

    private fun walk(f: File, d: Int, onFile: (File) -> Unit) {
        if (d > 4) return
        if (f.isFile) { onFile(f); return }
        val ls = f.listFiles() ?: return
        for (c in ls) {
            if (c.name.startsWith("cache") || c.name.startsWith("lib")) continue
            walk(c, d + 1, onFile)
        }
    }

    private fun looksLikeCredFile(f: File): Boolean {
        val n = f.name.lowercase()
        if (n.endsWith(".so") || n.endsWith(".apk") || n.endsWith(".png") || n.endsWith(".jpg")) return false
        return n.contains("prefs") || n.contains("login") || n.contains("account") || n.contains("user") ||
            n.contains("session") || n.contains("passport") || n.endsWith(".xml") ||
            n.endsWith(".json") || n.endsWith(".dat") || n.endsWith(".cfg") || n.endsWith(".ini")
    }

    /** 从文件里抠出 uid/token 这类键值，密码一律打码 */
    private fun readCreds(f: File): String? {
        val txt = runCatching { f.readText().take(200_000) }.getOrNull() ?: return null
        val hits = CRED.findAll(txt).take(10).map { it.groupValues[1] to it.groupValues[2] }
        if (hits.none()) return null
        val sb = StringBuilder()
        for ((k, v) in hits) {
            val masked = if (k.contains("pass", true) || k.contains("pwd", true)) "***" else v.take(40)
            sb.append("    $k = $masked\n")
        }
        return sb.toString()
    }
}
