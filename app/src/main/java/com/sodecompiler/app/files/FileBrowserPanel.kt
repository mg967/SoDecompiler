package com.sodecompiler.app.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.sodecompiler.app.ui.LocalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 仿 MT 管理器的文件浏览：只看路径、进目录、打开 .txt。
 * 其他后缀一律不处理，提示去 MT 管理器正常打开——这里是浏览，不是万能编辑器。
 */
@Composable
fun FileBrowserPanel(modifier: Modifier = Modifier, startPath: String? = null) {
    val ctx = LocalContext.current
    val palette = LocalPalette.current
    val clipboard = LocalClipboardManager.current

    var cur by remember { mutableStateOf(startPath ?: "/storage/emulated/0") }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var previewName by remember { mutableStateOf<String?>(null) }
    var previewText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }

    fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else true

    fun list(dir: String) {
        loading = true
        val f = File(dir)
        val r = runCatching {
            f.listFiles()?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                ?: emptyList()
        }
        entries = r.getOrDefault(emptyList())
        error = when {
            !f.exists() -> "目录不存在：$dir"
            !f.canRead() -> "没有读取权限：$dir"
            r.isFailure -> "列举失败：" + (r.exceptionOrNull()?.message ?: "")
            else -> ""
        }
        loading = false
    }

    LaunchedEffect(cur) { withContext(Dispatchers.IO) { list(cur) } }

    Column(modifier.padding(10.dp)) {
        Text("文件", fontSize = 17.sp, color = palette.onBg, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(
            "仿 MT 的路径浏览：能进目录、能看 .txt。其他文件不在这里打开，去 MT 管理器。",
            fontSize = 11.5.sp, color = Color(0xFF8FA5A1), lineHeight = 17.sp
        )
        Spacer(Modifier.height(8.dp))

        if (!hasAllFiles()) {
            Surface(color = Color(0xFF2A2213), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Text("还没拿到「所有文件访问权限」", fontSize = 12.5.sp, color = Color(0xFFFFB74D))
                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = {
                            runCatching {
                                ctx.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:${ctx.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }.onFailure {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
                    ) { Text("去授权", fontSize = 12.5.sp) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                val p = File(cur).parent
                if (p != null && p.length >= 2) cur = p
            }) { Text("上级", fontSize = 12.sp) }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(onClick = { cur = "/storage/emulated/0" }) { Text("主存储", fontSize = 12.sp) }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(onClick = { list(cur) }) { Text("刷新", fontSize = 12.sp) }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            cur,
            fontSize = 11.5.sp,
            color = palette.accent,
            fontFamily = FontFamily.Monospace,
            maxLines = 3
        )
        Spacer(Modifier.height(6.dp))
        if (error.isNotEmpty()) {
            Text(error, fontSize = 12.sp, color = Color(0xFFFF8A80))
            Spacer(Modifier.height(6.dp))
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(entries, key = { it.absolutePath }) { f ->
                val isDir = f.isDirectory
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (isDir) {
                                cur = f.absolutePath
                            } else if (f.name.lowercase().endsWith(".txt")) {
                                previewName = f.name
                                previewText = runCatching {
                                    val limit = 512 * 1024
                                    if (f.length() > limit) f.readText().take(limit) + "\n\n…（文件超过 512 KB，只显示前面部分）"
                                    else f.readText()
                                }.getOrElse { "读取失败：" + (it.message ?: "") }
                            } else {
                                Toast.makeText(
                                    ctx,
                                    "请前往 MT 管理器正常打开（这里只预览 .txt）",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        .padding(vertical = 9.dp, horizontal = 4.dp)
                ) {
                    Text(
                        if (isDir) "▸" else "·",
                        fontSize = 13.sp, color = if (isDir) palette.accent else Color(0xFF6E8581),
                        modifier = Modifier.width(20.dp)
                    )
                    Text(
                        f.name,
                        fontSize = 13.sp,
                        color = if (isDir) palette.onBg else Color(0xFFBCC9C7),
                        maxLines = 1,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        if (isDir) "目录" else human(f.length()),
                        fontSize = 11.sp, color = Color(0xFF6E8581)
                    )
                }
            }
            if (entries.isEmpty() && error.isEmpty() && !loading) {
                item { Text("这个目录是空的", fontSize = 12.sp, color = Color(0xFF6E8581)) }
            }
        }
    }

    val pname = previewName
    if (pname != null) {
        Dialog(onDismissRequest = { previewName = null }) {
            Surface(color = palette.surfaceAlt, shape = RoundedCornerShape(12.dp)) {
                Column(Modifier.padding(14.dp).fillMaxWidth()) {
                    Text(pname, fontSize = 14.sp, color = palette.onBg, fontWeight = FontWeight.Medium, maxLines = 2)
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        SelectionContainer {
                            Text(previewText, fontSize = 12.sp, color = Color(0xFFD7E3E1), fontFamily = FontFamily.Monospace, lineHeight = 17.sp)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row {
                        OutlinedButton(onClick = {
                            clipboard.setText(AnnotatedString(previewText))
                            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show()
                        }) { Text("复制", fontSize = 12.sp) }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = { previewName = null }) { Text("关闭", fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}

private fun human(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    else -> "%.2f MB".format(n / 1024.0 / 1024.0)
}
