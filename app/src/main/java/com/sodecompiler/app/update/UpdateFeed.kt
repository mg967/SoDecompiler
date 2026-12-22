package com.sodecompiler.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 官网版本检测。
 *
 * 只认 version.json 里 channel=official 的那一条：稳定版、测试包一律不提示，
 * 避免把自己迭代中的包推给所有人。
 */
object UpdateFeed {

    const val SITE = "https://4mfqapk52c9qb.doubao.link/app/app_17hsmny0wa2"
    const val FEED = "$SITE/version.json"

    data class Offer(
        val version: String,
        val versionCode: Int,
        val apk: String,
        val note: String,
        val sizeMb: Double
    )

    fun localVersionCode(ctx: Context): Int = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
    }.getOrDefault(0)

    fun localVersionName(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("update_cfg", Context.MODE_PRIVATE)

    /** 24 小时内不再提示这个版本 */
    fun skipFor24h(ctx: Context, version: String) {
        prefs(ctx).edit()
            .putString("skipVer", version)
            .putLong("skipUntil", System.currentTimeMillis() + 24L * 3600 * 1000)
            .apply()
    }

    fun isSkipped(ctx: Context, version: String): Boolean {
        val p = prefs(ctx)
        if (p.getString("skipVer", null) != version) return false
        return System.currentTimeMillis() < p.getLong("skipUntil", 0L)
    }

    fun fetch(): Offer? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(FEED).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(body)
            // 只检测正式版
            if (o.optString("channel") != "official") return null
            val ver = o.optString("version")
            val vc = o.optInt("versionCode", 0)
            val apk = o.optString("apk")
            if (ver.isEmpty() || vc <= 0 || apk.isEmpty()) return null
            Offer(ver, vc, apk, o.optString("note"), o.optDouble("sizeMb", 0.0))
        } catch (e: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    suspend fun download(ctx: Context, apk: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
            if (!dir.exists()) dir.mkdirs()
            val out = File(dir, apk)
            val conn = (URL("$SITE/$apk").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
                setRequestProperty("Accept-Encoding", "identity")
            }
            conn.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
            conn.disconnect()
            if (out.length() > 1000L) out else null
        }.getOrNull()
    }

    fun install(ctx: Context, apkFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updater", apkFile)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        true
    }.getOrDefault(false)

    fun openSite(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(SITE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
