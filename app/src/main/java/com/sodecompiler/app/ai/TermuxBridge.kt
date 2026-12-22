package com.sodecompiler.app.ai

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * 通过 Termux / ZeroTermux 的公开 RUN_COMMAND 接口，在本机 Linux 环境执行命令。
 *
 * 协议已对齐 termux-app 的 TermuxConstants（0.118.1.43 实测确认）：
 *  · ACTION = com.termux.RUN_COMMAND
 *  · 服务 = com.termux.app.RunCommandService（exported，受 com.termux.permission.RUN_COMMAND 保护）
 *  · 结果通过 EXTRA_PENDING_INTENT 回传，结果 bundle 的 extra key 固定为 "result"
 *  · bundle 内字段：stdout / stderr / exitCode / err / errmsg
 *
 * 前提（用户需在 ZeroTermux 侧配合）：
 *  1. 在 Termux 里执行：echo "allow-external-apps=true" >> ~/.termux/termux.properties
 *  2. 重启 Termux
 *  3. 本 App 被授予 com.termux.permission.RUN_COMMAND（dangerous，需手动在系统设置里开）
 */
object TermuxBridge {

    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    const val RESULT_KEY = "result"

    private const val ACTION_RUN = "com.termux.RUN_COMMAND"
    private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_RUNNER = "com.termux.RUN_COMMAND_RUNNER"
    private const val EXTRA_PENDING = "com.termux.RUN_COMMAND_PENDING_INTENT"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    private const val EXTRA_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
    private const val EXTRA_DESC = "com.termux.RUN_COMMAND_COMMAND_DESCRIPTION"

    /** stdout 里回传当前目录的标记行，取回后会剥离，不污染 AI 读到的内容。 */

    /** 一次执行的记录：给「最近命令」面板和 AI 的 term_log 用。 */
    data class ExecRecord(
        val time: String,
        val cmd: String,
        val exit: Int,
        val ms: Long,
        val tail: String
    ) {
        fun line(): String {
            val st = if (exit == 0) "成功" else "失败"
            return "$time  [$exit $st]  ${ms}ms  ${cmd.replace("\n", " ⏎ ").take(120)}" +
                if (tail.isBlank()) "" else "\n     ↳ " + tail.replace("\n", "\n     ")
        }
    }

    private val records = java.util.Collections.synchronizedList(ArrayList<ExecRecord>())
    private val fmtTime = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    /** 最近 n 条执行记录（新的在后） */
    fun recentRecords(n: Int = 8): List<ExecRecord> =
        synchronized(records) { records.takeLast(n.coerceIn(1, 30)).toList() }

    /** 清空执行记录（用户清空对话/开新会话时调用，免得旧命令又被喂回模型） */
    fun clearHistory() {
        synchronized(records) { records.clear() }
    }

    /** 给模型看的最近执行记录文本；没有记录时返回空串 */
    fun recent(n: Int = 8): String {
        val list = recentRecords(n)
        if (list.isEmpty()) return ""
        return list.joinToString("\n") { it.line() }
    }

    /**
     * 从工具返回文本里取退出码。取不到返回 -1（表示压根没跑成，不是「成功」）。
     * 这条规则很重要：以前把 -1 当成功，AI 就会一直以为没事、接着循环。
     */
    fun exitOf(result: String): Int =
        Regex("【exitCode】\\s*(-?\\d+)").find(result)?.groupValues?.get(1)?.toIntOrNull() ?: -1

    /** 等待结果的回调，key = 执行 id（PendingIntent 的 requestCode 必须唯一）。 */
    private val waiters = ConcurrentHashMap<Int, (String) -> Unit>()
    private val execId = AtomicInteger(1000)
    private val taskSeq = AtomicInteger(1)

    /** 明确会破坏设备 / 越权的命令，一律拒绝，避免 AI 手抖。 */
    private val DANGEROUS = listOf(
        "rm -rf /", "rm -rf /data", "rm -rf /system", "rm -rf /sdcard", "rm -rf ~/",
        "mkfs", "dd if=", "dd of=/dev/block", "dd of=/dev/zero",
        "reboot", "shutdown", "poweroff", "halt",
        ":(){", "chmod -R 777 /", "chown -R root /",
        "pm uninstall", "pm clear", "wipe", "format /dev",
        "> /dev/block", "sudo ", "su -c", "su root", "setenforce", "mount -o rw /system"
    )

    fun blockedReason(cmd: String): String? {
        val c = cmd.lowercase()
        val hit = DANGEROUS.firstOrNull { c.contains(it) }
        if (hit != null) return "已拦截：命令包含「$hit」，属于破坏性/越权操作，不允许执行。"
        // 命令长度不设上限：超过 INLINE_LIMIT 的部分会先落盘成脚本再执行
        return null
    }

    /** 超过这个长度就别塞进 Intent（Binder 事务有上限，ARG_MAX 也有限），先写脚本再跑 */
    private const val INLINE_LIMIT = 8_000

    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 把长命令原样落盘成 .sh，返回文件。
     * 用 writeText 写，保证换行与行首缩进一个字节都不改。
     */
    private fun stageScript(command: String, id: Int, dirs: List<String>): File? {
        val body = command.replace("\r\n", "\n")
        for (d in dirs) {
            val dir = File(d)
            if (!dir.exists() && !dir.mkdirs()) continue
            val f = File(dir, ".sodec_cmd_$id.sh")
            if (runCatching { f.writeText(body, Charsets.UTF_8); true }.getOrDefault(false)) return f
        }
        return null
    }

    /**
     * 一行搞定 allow-external-apps：写进 termux.properties 并立即重载，不用重启 Termux。
     * 这是 RUN_COMMAND 能用的硬前提，缺了它 Termux 会抛
     * 「RunCommandService requires `allow-external-apps` property to be set to `true`」。
     */
    const val FIX_LINE =
        "mkdir -p ~/.termux && (grep -q '^allow-external-apps=true' ~/.termux/termux.properties 2>/dev/null || " +
            "echo 'allow-external-apps=true' >> ~/.termux/termux.properties) && termux-reload-settings && echo 已开启"

    /** 这条报错就是「属性没开」，单独识别出来，好做一键修复而不是让用户看原文 */
    fun needsExternalApps(text: String): Boolean =
        text.contains("allow-external-apps", true) || text.contains("RunCommandService requires", true)

    fun copyFixLine(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("termux-fix", FIX_LINE))
    }.isSuccess

    /** 直接把 Termux / ZeroTermux 拉到前台，让用户粘贴刚才复制的那行 */
    fun openTermux(ctx: Context): Boolean {
        val svc = findService(ctx)
        val pkgs = listOfNotNull(svc?.packageName, "com.termux", "com.termux.zerocore", "com.zerotermux").distinct()
        for (pkg in pkgs) {
            val comps = listOf(
                ComponentName(pkg, "com.termux.app.TermuxActivity"),
                ComponentName(pkg, "$pkg.app.TermuxActivity")
            )
            for (c in comps) {
                val i = Intent().apply { component = c; addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                if (runCatching { ctx.startActivity(i) }.isSuccess) return true
            }
            val li = ctx.packageManager.getLaunchIntentForPackage(pkg)
            if (li != null && runCatching { ctx.startActivity(li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return true
        }
        return false
    }

    fun isPermissionGranted(ctx: Context): Boolean =
        ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** 找到能处理 RUN_COMMAND 的 Termux 类应用（Termux / ZeroTermux 等）。 */
    fun findService(ctx: Context): ComponentName? = try {
        ctx.packageManager.queryIntentServices(Intent(ACTION_RUN), 0)
            .firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
    } catch (t: Throwable) { null }

    fun statusText(ctx: Context): String {
        val svc = findService(ctx)
        return when {
            svc == null -> "Termux 未检测到"
            !isPermissionGranted(ctx) -> "已找到 ${svc.packageName}，缺 RUN_COMMAND 权限"
            else -> "已连接 ${svc.packageName}"
        }
    }

    suspend fun run(
        ctx: Context,
        command: String,
        timeoutSec: Int = 60,
        /** true = 用前台会话跑（输出会留在 Termux 的会话里可见），false = 后台 app-shell（干净、不打扰界面）。 */
        visible: Boolean = false,
        /** 0 = 终端 A，1 = 终端 B。两个终端各自记自己的工作目录，可以同时各跑各的。 */
        lane: Int = 0
    ): String {
        blockedReason(command)?.let { return it }

        val svc = findService(ctx)
            ?: return "未检测到 Termux / ZeroTermux。请在 ZeroTermux 里执行：\n" +
                "echo \"allow-external-apps=true\" >> ~/.termux/termux.properties\n然后重启 ZeroTermux 再试。"

        if (!isPermissionGranted(ctx)) {
            return "缺少 com.termux.permission.RUN_COMMAND 权限。\n" +
                "请到 系统设置 → 应用 → so文件查看器 → 权限 → 其他权限，把 Termux 相关权限打开后重试。"
        }

        val startedAt = System.currentTimeMillis()
        val pkg = svc.packageName
        val id = execId.incrementAndGet()
        val tag = "SODEC_$id"
        val taskId = taskSeq.incrementAndGet()

        val dirs = outDirs(ctx)
        // 长命令（整份代码 / 大 heredoc）先落盘，再让 bash 执行脚本：
        // 既绕开 800 字符限制，也避开 Intent 事务上限与各种转义。
        val staged: File? = if (command.length > INLINE_LIMIT) stageScript(command, id, dirs) else null
        val execCmd = if (staged != null) "bash " + shq(staged.absolutePath) else command
        val outFiles = dirs.map { File(it, ".sodec_out_$id") }
        val doneFiles = dirs.map { File(it, ".sodec_done_$id") }
        outFiles.forEach { runCatching { it.delete() } }
        doneFiles.forEach { runCatching { it.delete() } }
        // 清掉上次超时没清干净的探针文件（超过 10 分钟的）
        runCatching {
            val now = System.currentTimeMillis()
            dirs.forEach { d ->
                File(d).listFiles()?.forEach { f ->
                    if (f.name.startsWith(".sodec_") && now - f.lastModified() > 600_000) f.delete()
                }
            }
        }

        val outcome = withTimeoutOrNull(timeoutSec.coerceIn(5, 1800) * 1000L) {
            suspendCancellableCoroutine<String> { cont ->
                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                fun settle(text: String) {
                    if (finished.compareAndSet(false, true)) {
                        waiters.remove(id)
                        if (cont.isActive) cont.resume(text)
                    }
                }
                waiters[id] = { settle(it) }

                val flags = PendingIntent.FLAG_ONE_SHOT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getService(
                    ctx,
                    id,
                    Intent(ctx, TermuxResultService::class.java)
                        .putExtra(TermuxResultService.EXTRA_EXEC_ID, id),
                    flags
                )

                val runIntent = Intent(ACTION_RUN).apply {
                    // 先按「广播回传」发；同时脚本会把结果落盘到 /sdcard，广播没回来时走文件兜底
                    setPackage(pkg)
                    component = svc
                    putExtra(EXTRA_PATH, "/data/data/$pkg/files/usr/bin/bash")
                    putExtra(EXTRA_ARGS, arrayOf("-lc", wrapCommand(execCmd, tag, id, dirs, lane)))
                    putExtra(EXTRA_WORKDIR, "/data/data/$pkg/files/home")
                    putExtra(EXTRA_BACKGROUND, true)
                    putExtra(EXTRA_RUNNER, "app-shell")
                    putExtra(EXTRA_PENDING, pending)
                    putExtra(EXTRA_LABEL, "AI 任务 #$taskId")
                    putExtra(EXTRA_DESC, (if (staged != null) "脚本 ${staged.name}（${command.length} 字符）" else command).take(200))
                }

                var started = runCatching { ctx.startService(runIntent) }.isSuccess
                if (!started) started = runCatching { ctx.startForegroundService(runIntent) }.isSuccess
                if (!started) {
                    settle("启动 Termux 执行服务失败：请先手动打开一次 ZeroTermux，让它保持后台运行。")
                    return@suspendCancellableCoroutine
                }

                // 文件兜底：Termux 端把 stdout 和 exitCode 写到共享存储，广播丢了也能读回来
                CoroutineScope(Dispatchers.IO).launch {
                    val t0 = System.currentTimeMillis()
                    while (cont.isActive && System.currentTimeMillis() - t0 < timeoutSec.coerceIn(5, 1800) * 1000L) {
                        var ret: String? = null
                        for (i in dirs.indices) {
                            if (doneFiles[i].exists()) {
                                val rc = runCatching { doneFiles[i].readText().trim() }.getOrNull()
                                val body = runCatching { outFiles[i].readText() }.getOrNull().orEmpty()
                                ret = formatRaw(body, tag, rc, dirs[i])
                                break
                            }
                        }
                        if (ret != null) {
                            outFiles.forEach { runCatching { it.delete() } }
                            doneFiles.forEach { runCatching { it.delete() } }
                            settle(ret)
                            break
                        }
                        delay(200)
                    }
                }

                cont.invokeOnCancellation { waiters.remove(id) }
            }
        }

        val finalOut = outcome ?: run {
            waiters.remove(id)
            "执行超时（${timeoutSec}s）。两条回传通道都没拿到结果：\n" +
                "· Termux 广播没回来（PendingIntent 未触发）\n" +
                "· /storage/emulated/0/Download 里也没出现结果文件（说明脚本没跑起来或没存储权限）\n" +
                "排查：① 打开 ZeroTermux 确认它没被系统冻结；② 在 ZeroTermux 里执行一次 termux-setup-storage 并允许存储权限；③ 再让它跑一条 echo ok 复测。"
        }
        // 脚本已经跑完（或已超时），清掉落盘的临时脚本
        staged?.let { runCatching { it.delete() } }
        val exit = exitOf(finalOut)
        val tail = finalOut.lines()
            .filter { it.isNotBlank() && !it.startsWith("【") && !it.startsWith("（命令执行完成") }
            .takeLast(3).joinToString(" / ").take(160)
        records.add(ExecRecord(fmtTime.format(java.util.Date(startedAt)), command.trim().take(4000), exit, System.currentTimeMillis() - startedAt, tail))
        while (records.size > 60) records.removeAt(0)
        if (needsExternalApps(finalOut)) {
            copyFixLine(ctx)
            return finalOut + "\n【一键修复·命令已复制到剪贴板】\n" + FIX_LINE +
                "\n去 ZeroTermux 长按粘贴 → 回车，看到「已开启」就回来重试，不用重启 Termux。"
        }
        return finalOut
    }

    // ---------------- 后台任务（长任务专用） ----------------
    // 下载、安装、解压、编译这类要跑几分钟的事，丢到这里；终端本身立刻空出来，
    // AI 可以继续用 termux_run 干别的 —— 这就是「两个终端同时干活」。

    data class BgJob(val id: Int, val name: String, val command: String, val lane: Int, val at: Long)

    private val bgJobs = java.util.Collections.synchronizedList(ArrayList<BgJob>())
    private val bgSeq = AtomicInteger(7000)

    fun knownJobs(): List<BgJob> = synchronized(bgJobs) { bgJobs.toList() }

    private fun bgDir(lane: Int) = "\$HOME/.sodecbg"

    /** 启动后台任务，立刻返回任务号（不占用终端） */
    suspend fun startBg(ctx: Context, command: String, name: String, lane: Int = 1): String {
        blockedReason(command)?.let { return it }
        val id = bgSeq.incrementAndGet()
        val b64 = android.util.Base64.encodeToString(command.toByteArray(), android.util.Base64.NO_WRAP)
        val wd = if (lane == 1) "\$HOME/.sodecompiler_wd_b" else "\$HOME/.sodecompiler_wd"
        val script = buildString {
            appendLine("J=\$HOME/.sodecbg; mkdir -p \"\$J\"")
            appendLine("cd \"\$(cat $wd 2>/dev/null)\" 2>/dev/null || cd \$HOME")
            appendLine("printf '%s' '$b64' | base64 -d > \"\$J/$id.sh\" 2>/dev/null")
            appendLine("nohup bash \"\$J/$id.sh\" > \"\$J/$id.log\" 2>&1 &")
            appendLine("echo \$! > \"\$J/$id.pid\"")
            appendLine("echo $id > \"\$J/$id.meta\"")
            appendLine("echo \"启动完成\"")
        }
        val out = run(ctx, script, 60, false, lane)
        val ok = out.contains("启动完成")
        if (ok) {
            bgJobs.add(BgJob(id, name.ifBlank { command.take(40) }, command, lane, System.currentTimeMillis()))
            while (bgJobs.size > 20) bgJobs.removeAt(0)
            return "后台任务 #$id「${name.ifBlank { command.take(40) }}」已启动，占用终端 B。\n" +
                "现在可以继续用 termux_run 干别的，进度用 termux_bg_status 查（job=$id）。"
        }
        return "后台任务启动失败：\n$out"
    }

    /** 查后台任务：jobId=0 列出全部，否则给这一个的进度 */
    suspend fun bgStatus(ctx: Context, jobId: Int = 0): String {
        val script = if (jobId == 0) buildString {
            appendLine("J=\$HOME/.sodecbg; mkdir -p \$J")
            appendLine("if ls \$J/*.meta >/dev/null 2>&1; then")
            appendLine("  for f in \$J/*.meta; do")
            appendLine("    I=\$(cat \$f)")
            appendLine("    if [ -f \$J/\$I.rc ]; then echo \"#\$I 完成 exit=\$(cat \$J/\$I.rc)\";")
            appendLine("    elif [ -f \$J/\$I.pid ] && kill -0 \$(cat \$J/\$I.pid) 2>/dev/null; then echo \"#\$I 运行中\";")
            appendLine("    else echo \"#\$I 已结束\"; fi")
            appendLine("  done")
            appendLine("else echo \"还没有后台任务\"; fi")
        } else buildString {
            appendLine("J=\$HOME/.sodecbg; I=$jobId")
            appendLine("if [ -f \$J/\$I.rc ]; then echo \"状态：已完成 exit=\$(cat \$J/\$I.rc)\";")
            appendLine("elif [ -f \$J/\$I.pid ] && kill -0 \$(cat \$J/\$I.pid) 2>/dev/null; then echo \"状态：运行中\";")
            appendLine("else echo \"状态：没有这条任务或已结束\"; fi")
            appendLine("echo \"--最近输出--\"; tail -n 15 \$J/\$I.log 2>/dev/null")
        }
        val out = run(ctx, script, 45, false, 0)
        val head = bgJobs.firstOrNull { it.id == jobId }?.let { "（${it.name}：${it.command.take(80)}）\n" } ?: ""
        return head + out
    }

    /**
     * Termux 的后台命令是「一次性 shell」，跑完即销毁：
     * 既不会把 cd / 输出留在终端里，也不会带到下一条命令。
     * 所以这里把每条命令包成一个脚本：恢复上次工作目录 → 执行 → 记住新目录 → 写执行日志。
     */
    private fun wrapCommand(command: String, tag: String, id: Int, dirs: List<String>, lane: Int = 0): String {
        val raw = command.replace("\r\n", "\n").trim().ifEmpty { "true" }
        val forLog = "'" + raw.replace("'", "'\\''").replace("\n", " ") + "'"
        return buildString {
            appendLine("WD=\$HOME/.sodecompiler_wd${if (lane == 1) "_b" else ""}")
            appendLine("LOG=\$HOME/sodecompiler_ai.log")
            appendLine("DIRS=\"${dirs.joinToString(" ")}\"")
            appendLine("TMPF=\$HOME/.sodec_tmp_$id")
            appendLine("rm -f \"\$TMPF\" 2>/dev/null")
            appendLine("for D in \$DIRS; do rm -f \"\$D/.sodec_done_$id\" 2>/dev/null; mkdir -p \"\$D\" 2>/dev/null; done")
            appendLine("cd \"\$(cat \"\$WD\" 2>/dev/null)\" 2>/dev/null || cd \$HOME")
            appendLine("[ \"\$(stat -c%s \"\$LOG\" 2>/dev/null || echo 0)\" -gt 1048576 ] && mv \"\$LOG\" \"\$LOG.1\"")
            appendLine("{")
            appendLine("printf '<<${tag}_BEGIN>>\\n'")
            appendLine(raw)
            appendLine("__rc=\$?")
            appendLine("pwd > \"\$WD\" 2>/dev/null")
            appendLine("printf '<<${tag}_END>> rc=%s cwd=%s\\n' \"\$__rc\" \"\$(cat \"\$WD\")\"")
            appendLine("} > \"\$TMPF\" 2>&1")
            appendLine("__rc=\$?")
            appendLine("for D in \$DIRS; do if cp \"\$TMPF\" \"\$D/.sodec_out_$id\" 2>/dev/null; then printf '%s' \"\$__rc\" > \"\$D/.sodec_done_$id\" 2>/dev/null; break; fi; done")
            appendLine("cat \"\$TMPF\" 2>/dev/null")
            appendLine("printf '%s  rc=%s  cwd=%s  cmd=%s\\n' \"\$(date +%H:%M:%S)\" \"\$__rc\" \"\$(cat \"\$WD\")\" $forLog >> \"\$LOG\"")
            appendLine("rm -f \"\$TMPF\" 2>/dev/null")
            append("exit \$__rc")
        }
    }

    private const val DIR = "/storage/emulated/0/Download"

    /** 结果落盘的两个位置：App 私有外置目录（自己一定可读）+ Download（Termux 有存储权限时可写） */
    private fun outDirs(ctx: Context): List<String> {
        val list = ArrayList<String>()
        runCatching { ctx.getExternalFilesDir("sodec")?.absolutePath }.getOrNull()?.let { list.add(it) }
        list.add(DIR)
        return list
    }

    /** 文件兜底通道的解析：内容和广播版一致，都有 BEGIN/END 标记 */
    private fun formatRaw(rawAll: String, tag: String, rcHint: String?, fromDir: String = ""): String {
        val raw = clean(rawAll)
        var exit = rcHint?.trim()?.toIntOrNull() ?: -1
        var cwd: String? = null
        var out = raw
        val beginMark = "<<${tag}_BEGIN>>"
        val endMark = "<<${tag}_END>>"
        val bi = raw.indexOf(beginMark)
        if (bi >= 0) {
            val st = raw.indexOf('\n', bi).let { if (it < 0) raw.length else it + 1 }
            val ei = raw.indexOf(endMark, st)
            out = if (ei >= 0) raw.substring(st, ei) else raw.substring(st)
        }
        raw.indexOf(endMark).takeIf { it >= 0 }?.let { ei2 ->
            val tail = raw.substring(ei2 + endMark.length)
            Regex("rc=(-?\\d+)").find(tail)?.let { exit = it.groupValues[1].toIntOrNull() ?: exit }
            Regex("cwd=([^\\n]*)").find(tail)?.let { cwd = it.groupValues[1].trim().ifEmpty { null } }
        }
        val sb = StringBuilder()
        sb.append(if (exit == 0) "【状态】成功（exit 0）\n" else "【状态】失败（exit $exit）\n")
        if (out.isNotBlank()) sb.append("【stdout】\n").append(out.trimEnd()).append('\n')
        sb.append("【exitCode】").append(exit)
        if (out.isBlank() && exit == -1) {
            sb.append("\n（回传文件是空的：Termux 写了“完成”标记但没写进内容，多半是它对该目录没有写权限）")
        }
        sb.append("\n【来源】文件回读：" + fromDir.ifBlank { "未知目录" })
        if (cwd != null) sb.append("\n【当前目录】").append(cwd)
        return sb.toString().take(30000)
    }

    fun deliver(id: Int, bundle: Bundle?) {
        waiters.remove(id)?.invoke(formatResult(bundle, "SODEC_$id"))
    }

    private val ANSI = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val OSC = Regex("\\u001B\\][^\u0007\\u001B]*(\u0007|\\u001B\\\\)")

    private fun clean(s: String): String =
        s.replace(OSC, "").replace(ANSI, "").replace("\r", "")

    /**
     * 前台会话模式下 stdout 是「终端录像」，会混着提示符和 ANSI 色码；
     * 所以脚本里埋了 <<TAG_BEGIN>> / <<TAG_END>> 标记，只取两者之间的真实输出。
     */
    fun formatResult(bundle: Bundle?, tag: String): String {
        if (bundle == null) {
            return "Termux 已执行，但没有回传结果 bundle（可能 Termux 版本过旧，或 allow-external-apps 未开启）。"
        }
        val rawOut = clean(bundle.getString("stdout").orEmpty())
        val err = clean(bundle.getString("stderr").orEmpty())
        var exit = bundle.getInt("exitCode", -1)
        var cwd: String? = null

        var out = rawOut
        val beginMark = "<<${tag}_BEGIN>>"
        val endMark = "<<${tag}_END>>"
        val bi = rawOut.indexOf(beginMark)
        if (bi >= 0) {
            val start = rawOut.indexOf('\n', bi).let { if (it < 0) rawOut.length else it + 1 }
            val ei = rawOut.indexOf(endMark, start)
            out = if (ei >= 0) rawOut.substring(start, ei) else rawOut.substring(start)
        }
        val ei2 = rawOut.indexOf(endMark)
        if (ei2 >= 0) {
            val tail = rawOut.substring(ei2 + endMark.length)
            Regex("rc=(-?\\d+)").find(tail)?.let { exit = it.groupValues[1].toIntOrNull() ?: exit }
            Regex("cwd=([^\\n]*)").find(tail)?.let { cwd = it.groupValues[1].trim().ifEmpty { null } }
        }
        out = out.trimEnd()

        val errCode = bundle.getInt("err", -1)
        val errMsg = clean(bundle.getString("errmsg").orEmpty())

        val sb = StringBuilder()
        sb.append(if (exit == 0) "【状态】成功（exit 0）\n" else "【状态】失败（exit $exit）\n")
        if (out.isNotBlank()) sb.append("【stdout】\n").append(out.trimEnd()).append('\n')
        if (err.isNotBlank()) sb.append("【stderr】\n").append(err.trimEnd()).append('\n')
        sb.append("【exitCode】").append(exit)
        if (errCode != -1 && errCode != 0) sb.append("\n【Termux 内部错误】err=").append(errCode)
        if (errMsg.isNotBlank()) sb.append("\n【详情】").append(errMsg)
        if (cwd != null) sb.append("\n【当前目录】").append(cwd)
        if (out.isBlank() && err.isBlank() && errMsg.isBlank()) {
            sb.append("\n（命令执行完成，但没有 stdout 输出：cd / export / mkdir 这类命令本身不打印内容，属正常）")
        }
        return sb.toString().take(30000)
    }
}
