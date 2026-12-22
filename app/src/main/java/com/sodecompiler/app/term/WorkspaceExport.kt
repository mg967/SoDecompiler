package com.sodecompiler.app.term

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 把 AI 工作区打包导出到手机「下载」目录。
 * Android 10+ 走 MediaStore，不需要任何存储权限；老系统退回公共 Downloads 目录。
 */
object WorkspaceExport {

    fun export(ctx: Context): String {
        val src = PtyTerminal.workspace(ctx)
        val files = src.listFiles()?.filter { it.isFile || it.isDirectory } ?: emptyList()
        if (files.isEmpty()) return "工作区还是空的，先让 AI 生成点东西"

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "ai_workspace_$stamp.zip"
        val tmp = File(ctx.cacheDir, name)

        // 打包
        ZipOutputStream(FileOutputStream(tmp).buffered()).use { zos ->
            fun add(f: File, base: String) {
                if (f.isDirectory) {
                    f.listFiles()?.forEach { add(it, "$base${f.name}/") }
                } else {
                    zos.putNextEntry(ZipEntry("$base${f.name}"))
                    FileInputStream(f).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            files.forEach { add(it, "") }
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "写入下载目录失败（MediaStore 拒绝）"
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tmp).use { it.copyTo(out) }
                } ?: return "打开下载目录输出流失败"
                "已导出到 下载/$name（${tmp.length() / 1024} KB，共 ${files.size} 项）"
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dir == null || (!dir.exists() && !dir.mkdirs())) return "找不到下载目录"
                val dst = File(dir, name)
                FileInputStream(tmp).use { input -> FileOutputStream(dst).use { out -> input.copyTo(out) } }
                "已导出到 ${dst.absolutePath}（${tmp.length() / 1024} KB）"
            }
        } catch (t: Throwable) {
            "导出失败：${t.message}"
        } finally {
            runCatching { tmp.delete() }
        }
    }

    fun summary(ctx: Context): String {
        val src = PtyTerminal.workspace(ctx)
        val files = src.listFiles() ?: return "工作区：空"
        val size = files.sumOf { if (it.isFile) it.length() else 0L }
        return "工作区 ${files.size} 项 / ${size / 1024} KB"
    }
}
