package com.sodecompiler.app.install

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 手机终端（Termux / ZeroTermux）的检测与安装。
 *
 * 打开 App 时只看一眼有没有装：装了就不吭声，没装才弹一次提示，让用户点一下下载。
 * 下载的是我们自己留的 ZeroTermux 合并版（中文界面，装完直接在 App 里连上）。
 */
object TerminalSetup {

    /** 这几种都算「手机终端」：原版 Termux、ZeroTermux、带 zerocore 的定制版 */
    private val CANDIDATES = listOf(
        "com.termux" to "Termux / ZeroTermux",
        "com.termux.zerocore" to "ZeroTermux",
        "com.zerotermux" to "ZeroTermux",
        "com.termux.x11" to "Termux:X11"
    )

    const val DOWNLOAD_URL = "https://aka.doubaocdn.com/s/XSker6vEl7"
    const val EXPECTED_BYTES = 153_104_129L
    const val FILE_NAME = "ZeroTermux-0.118.1.43.apk"

    data class Found(val pkg: String, val label: String)

    fun find(ctx: Context): Found? {
        for ((pkg, label) in CANDIDATES) {
            val ok = runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess
            if (ok) return Found(pkg, label)
        }
        return null
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("term_cfg", Context.MODE_PRIVATE)

    /** 没装时提示过就缓几天，别每次开都弹 */
    fun isSnoozed(ctx: Context): Boolean = System.currentTimeMillis() < prefs(ctx).getLong("snoozeUntil", 0L)

    fun snooze(ctx: Context, days: Int = 7) {
        prefs(ctx).edit().putLong("snoozeUntil", System.currentTimeMillis() + days.toLong() * 24 * 3600 * 1000).apply()
    }

    fun clearSnooze(ctx: Context) {
        prefs(ctx).edit().remove("snoozeUntil").apply()
    }

    /** 已经下过的包不用重下 */
    fun cachedApk(ctx: Context): File? {
        val dir = File(ctx.filesDir, "terminal").apply { mkdirs() }
        val f = File(dir, FILE_NAME)
        return if (f.length() > 1_000_000L) f else null
    }

    suspend fun download(ctx: Context, onProgress: (done: Long, total: Long) -> Unit): File? =
        withContext(Dispatchers.IO) {
            cachedApk(ctx)?.let {
                onProgress(it.length(), it.length())
                return@withContext it
            }
            runCatching {
                val dir = File(ctx.filesDir, "terminal").apply { mkdirs() }
                val out = File(dir, FILE_NAME)
                val tmp = File(dir, "$FILE_NAME.part")
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 60000
                        instanceFollowRedirects = true
                        setRequestProperty("Accept-Encoding", "identity")
                    }
                    val total = conn.contentLengthLong.takeIf { it > 0 } ?: EXPECTED_BYTES
                    var done = 0L
                    conn.inputStream.use { input ->
                        tmp.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                done += n
                                onProgress(done, total)
                            }
                        }
                    }
                    if (tmp.length() < 1_000_000L) return@runCatching null
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.copyTo(out, overwrite = true)
                        tmp.delete()
                    }
                    out
                } finally {
                    conn?.disconnect()
                }
            }.getOrNull()
        }

    /** 系统里是否允许「安装未知应用」 */
    fun canInstall(ctx: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 26)
            runCatching { ctx.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
        else true

    fun openInstallPermission(ctx: Context) {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun install(ctx: Context, apk: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updater", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        true
    }.getOrDefault(false)
}
