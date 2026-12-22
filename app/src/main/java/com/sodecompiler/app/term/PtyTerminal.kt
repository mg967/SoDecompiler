package com.sodecompiler.app.term

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import android.system.Os
import com.termux.terminal.JNI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 自己持有的 PTY 会话（借 Termux 的 libtermux.so 只做内核）。
 * 因为会话是我们自己的，所以可以随时把命令写进去、把输出读回来 ——
 * 这就是「直接改会话」的通道，不依赖 Termux 的 RUN_COMMAND，也不会新建任何别人的会话。
 */
object PtyTerminal {

    private const val MAX_KEEP = 200_000
    private val lock = Any()

    private var fd = -1
    private var pfd: ParcelFileDescriptor? = null
    private var pid = 0
    private var reader: Thread? = null

    @Volatile
    private var running = false

    private val raw = StringBuilder()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val seq = AtomicInteger(1)

    @Volatile
    var shellPath: String = "/system/bin/sh"
        private set

    val isRunning: Boolean get() = running

    /** AI 与终端共用的专属工作目录：App 私有、一定可写，不受 /storage 权限限制。 */
    fun workspace(ctx: Context): File {
        // 放外部私有目录：/storage/emulated/0/Android/data/<pkg>/files/ai_workspace
        // 好处 1：App 对自己的这个目录天然可写，不需要任何存储权限；
        // 好处 2：MT 管理器（开了「所有文件访问」）能直接进去浏览、复制、编辑。
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "ai_workspace").apply { if (!exists()) mkdirs() }
    }

    fun snapshot(): String = synchronized(lock) { raw.toString() }

    fun clear() = synchronized(lock) { raw.setLength(0) }

    /** 只往终端画面里写一段文字（不执行命令），用于把别处执行的命令回显出来 */
    fun echo(text: String) {
        synchronized(lock) { raw.append(text) }
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        h.post { listeners.forEach { runCatching { it(text) } } }
    }

    fun addListener(l: (String) -> Unit) { listeners.add(l) }

    fun removeListener(l: (String) -> Unit) { listeners.remove(l) }

    /** 启动交互 shell；已在运行则直接返回 true。 */
    fun ensureStarted(ctx: Context, rows: Int = 40, cols: Int = 120): Boolean {
        if (running) return true
        return start(ctx, rows, cols).isSuccess
    }

    fun start(ctx: Context, rows: Int = 40, cols: Int = 120): Result<Unit> {
        if (running) return Result.success(Unit)
        val shell = pickShell()
        shellPath = shell
        val ws = workspace(ctx)
        val cwd = ws.absolutePath
        val env = arrayOf(
            "HOME=${ws.absolutePath}",
            "PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8"
        )
        return try {
            val pidArr = intArrayOf(0)
            val nfd = JNI.createSubprocess(shell, cwd, arrayOf(shell, "-i"), env, pidArr, rows, cols)
            if (nfd < 0) {
                Result.failure(IllegalStateException("PTY 创建失败（fd=$nfd）"))
            } else {
                fd = nfd
                pfd = ParcelFileDescriptor.adoptFd(nfd)
                pid = pidArr[0]
                running = true
                runCatching { JNI.setPtyUTF8Mode(fd, true) }
                synchronized(lock) { raw.setLength(0) }
                startReader()
                runCatching {
                    write("export PS1='\$ '\n")
                    write("clear 2>/dev/null; printf '已连接到内置终端（%s）\\n' \"$shell\"\n")
                }
                Result.success(Unit)
            }
        } catch (t: Throwable) {
            running = false
            Result.failure(t)
        }
    }

    private fun pickShell(): String {
        // Android 系统自带的 sh（mksh/toybox）始终存在，且无需 bootstrap
        return "/system/bin/sh"
    }

    private fun startReader() {
        val thread = Thread {
            val buf = ByteArray(4096)
            try {
                while (running && fd >= 0) {
                    val desc = pfd?.fileDescriptor ?: break
                    val n = try {
                        Os.read(desc, buf, 0, buf.size)
                    } catch (t: Throwable) {
                        break
                    }
                    if (n <= 0) break
                    val chunk = String(buf, 0, n, Charsets.UTF_8)
                    synchronized(lock) {
                        raw.append(chunk)
                        if (raw.length > MAX_KEEP) raw.delete(0, raw.length - MAX_KEEP)
                    }
                    listeners.forEach { runCatching { it(chunk) } }
                }
            } finally {
                running = false
            }
        }
        thread.isDaemon = true
        thread.name = "pty-reader"
        reader = thread
        thread.start()
    }

    fun write(text: String) {
        if (!running) return
        val desc = pfd?.fileDescriptor ?: return
        val bytes = text.toByteArray(Charsets.UTF_8)
        runCatching { Os.write(desc, bytes, 0, bytes.size) }
    }

    fun resize(rows: Int, cols: Int) {
        val f = fd
        if (f >= 0) runCatching { JNI.setPtyWindowSize(f, rows, cols) }
    }

    fun stop() {
        running = false
        val f = fd
        fd = -1
        runCatching { pfd?.close() }
        pfd = null
        runCatching { if (f >= 0) JNI.close(f) }
        runCatching { reader?.interrupt() }
        reader = null
        pid = 0
        synchronized(lock) { raw.setLength(0) }
    }

    /**
     * 在同一个会话里执行一条命令并取回输出（AI 也走这条通道）。
     * 用标记行切出真实输出，自动过滤 ANSI 与提示符。
     */
    suspend fun exec(ctx: Context, command: String, timeoutSec: Int = 60): String {
        if (!ensureStarted(ctx)) return "内置终端启动失败（/system/bin/sh 无法创建 PTY）"

        val tag = "A${seq.incrementAndGet()}"
        val cmd = command.replace("\r\n", "\n").trim().ifEmpty { "true" }
        val work = File(ctx.filesDir, ".sodec").apply { mkdirs() }
        val cwdFile = File(work, "cwd")
        // 旧脚本清一清，别堆垃圾
        runCatching {
            work.listFiles()?.filter { it.name.startsWith("A") && it.name.endsWith(".sh") && it != File(work, "$tag.sh") }
                ?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.delete() }
        }

        // 关键：命令写进脚本文件再执行。
        // 交互式 shell 会回显「输入给它的每一行」，直接写命令会让标记被回显包裹、解析全乱。
        // 脚本由 sh 读取执行，内容不经过 PTY 输入，所以不会回显，标记干净且唯一。
        val oneLine = cmd.replace("\n", " ")
            .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`")
        val body = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("cd \"\$(cat '${cwdFile.absolutePath}' 2>/dev/null)\" 2>/dev/null || cd '${workspace(ctx).absolutePath}'")
            appendLine("printf '[AI] %s\\n' \"$oneLine\"")
            appendLine("printf '<<${tag}_B>>\\n'")
            appendLine(cmd)
            appendLine("__rc=\$?")
            appendLine("pwd > '${cwdFile.absolutePath}' 2>/dev/null")
            appendLine("printf '<<${tag}_E>> rc=%s cwd=%s\\n' \"\$__rc\" \"\$(pwd)\"")
        }
        val script = File(work, "$tag.sh")
        runCatching { script.writeText(body) }
            .onFailure { return "写入临时脚本失败：${it.message}" }

        val done = CompletableDeferred<String>()
        val collector = StringBuilder()
        val listener: (String) -> Unit = { chunk ->
            collector.append(chunk)
            if (collector.contains("<<${tag}_E>>") && !done.isCompleted) {
                done.complete(collector.toString())
            }
        }
        listeners.add(listener)
        try {
            write("sh ${script.absolutePath}\n")
            val res = withTimeoutOrNull(timeoutSec.coerceIn(5, 120) * 1000L) { done.await() }
            if (res == null) {
                return "执行超时（${timeoutSec}s）：命令可能仍在运行，去终端页看实时输出。"
            }
            return parse(res, "<<${tag}_B>>", "<<${tag}_E>>")
        } finally {
            listeners.remove(listener)
        }
    }

    private fun parse(text: String, begin: String, end: String): String {
        val clean = cleanAnsi(text)
        val bi = clean.indexOf(begin)
        val start = if (bi >= 0) {
            val nl = clean.indexOf('\n', bi)
            if (nl < 0) clean.length else nl + 1
        } else 0
        val ei = clean.indexOf(end, start)
        val body = if (ei >= 0) clean.substring(start, ei) else clean.substring(start)
        val tail = if (ei >= 0) clean.substring(ei + end.length) else ""

        val rc = Regex("rc=(-?\\d+)").find(tail)?.groupValues?.get(1) ?: "?"
        val cwd = Regex("cwd=([^\\n]*)").find(tail)?.groupValues?.get(1)?.trim()

        val sb = StringBuilder()
        val out = body.trim()
        if (out.isNotEmpty()) sb.append(out).append('\n')
        sb.append("【exitCode】").append(rc)
        if (!cwd.isNullOrEmpty()) sb.append("\n【当前目录】").append(cwd)
        if (out.isEmpty()) sb.append("\n（命令执行完成，但没有 stdout 输出）")
        return sb.toString().take(4000)
    }

    private fun cleanAnsi(s: String): String {
        var t = s
        t = t.replace(Regex("\\u001B\\][^\u0007\\u001B]*(\u0007|\\u001B\\\\)"), "")
        t = t.replace(Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]"), "")
        t = t.replace("\r\n", "\n").replace("\r", "")
        // 退格：删掉前一个字符
        if (t.contains('\b')) {
            val sb = StringBuilder()
            for (c in t) {
                if (c == '\b') {
                    if (sb.isNotEmpty()) sb.setLength(sb.length - 1)
                } else sb.append(c)
            }
            t = sb.toString()
        }
        return t
    }

    fun info(): String =
        if (running) "内置终端：$shellPath（pid=$pid）" else "内置终端：未启动"
}
