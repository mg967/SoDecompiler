package com.sodecompiler.app.decode

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sodecompiler.app.ui.LocalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_BYTES = 16L * 1024 * 1024

@Composable
fun FileCrackPanel(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()

    var fileName by remember { mutableStateOf("") }
    var fileSize by remember { mutableStateOf(0L) }
    var data by remember { mutableStateOf<ByteArray?>(null) }
    var hits by remember { mutableStateOf<List<FileBreaker.Hit>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var bigFile by remember { mutableStateOf(false) }
    var openIndex by remember { mutableStateOf(-1) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
            .onSuccess { bytes ->
                if (bytes == null) {
                    message = "读不到这个文件，换一个试试"
                    return@onSuccess
                }
                bigFile = bytes.size.toLong() > MAX_BYTES
                data = bytes
                fileSize = bytes.size.toLong()
                fileName = queryName(ctx, uri) ?: "未命名"
                hits = emptyList()
                openIndex = -1
                message = if (bigFile) "文件较大，破译时只取前 8 MB 参与计算" else ""
            }
            .onFailure { message = "打开失败：" + (it.message ?: "未知错误") }
    }

    Column(modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
        Text("文件破译", fontSize = 18.sp, color = palette.onBg, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "把文件丢进来，点一键破译。会依次尝试 Base64、Hex、URL 编码、ROT13、Atbash、字节反转、单字节 XOR、GZip/Zlib 以及它们的组合。",
            fontSize = 12.sp, color = Color(0xFF8FA5A1), lineHeight = 18.sp
        )
        Spacer(Modifier.height(12.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                Text("选择文件", fontSize = 13.sp)
            }
            Spacer(Modifier.width(10.dp))
            if (fileName.isNotEmpty()) {
                Column {
                    Text(fileName, fontSize = 12.5.sp, color = Color(0xFFE0F2EF), maxLines = 1)
                    Text(fmtSize(fileSize), fontSize = 11.sp, color = Color(0xFF6E8581))
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Button(
            onClick = {
                val d = data ?: run {
                    message = "先选一个文件"
                    return@Button
                }
                busy = true
                message = "正在尝试各种解法和组合…"
                scope.launch {
                    val r = withContext(Dispatchers.Default) { FileBreaker.crack(d) }
                    hits = r
                    busy = false
                    message = if (r.isEmpty()) "没找到能读出来的结果" else "跑完了，按可信度排序"
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accent,
                contentColor = palette.bg
            )
        ) {
            Text(if (busy) "破译中…" else "一键破译", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }

        if (message.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(message, fontSize = 12.sp, color = Color(0xFFFFD54F))
        }

        if (hits.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Text("结果（点一条展开全文，再点复制）", fontSize = 12.sp, color = Color(0xFF6E8581))
            Spacer(Modifier.height(6.dp))
            hits.forEachIndexed { idx, hit ->
                val expanded = openIndex == idx
                Surface(
                    color = Color(0xFF161D21),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clickable { openIndex = if (expanded) -1 else idx }
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(hit.method, fontSize = 13.sp, color = palette.accent, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.weight(1f))
                            Text(
                                if (hit.score >= 88) "可信 ${"%.0f".format(hit.score)}" else "参考 ${"%.0f".format(hit.score)}",
                                fontSize = 11.sp,
                                color = if (hit.score >= 88) Color(0xFF7CE8A4) else Color(0xFF7B908C),
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        val preview = if (expanded) hit.text else hit.text.take(260)
                        Text(preview, fontSize = 12.sp, color = Color(0xFFD7E3E1), fontFamily = FontFamily.Monospace, lineHeight = 17.sp)
                        if (!expanded && hit.text.length > 260) {
                            Spacer(Modifier.height(4.dp))
                            Text("……共 ${hit.text.length} 字符，点开看全部", fontSize = 10.5.sp, color = Color(0xFF6E8581))
                        }
                        if (expanded) {
                            Spacer(Modifier.height(8.dp))
                            Row {
                                OutlinedButton(onClick = {
                                    clipboard.setText(AnnotatedString(hit.text))
                                    message = "已复制：" + hit.method
                                }) { Text("复制全文", fontSize = 12.sp) }
                                Spacer(Modifier.width(8.dp))
                                OutlinedButton(onClick = { openIndex = -1 }) {
                                    Text("收起", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(18.dp))
        Surface(color = Color(0xFF12191C), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("能解什么、不能解什么", fontSize = 12.5.sp, color = Color(0xFF4DD0C4), fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                SelectionContainer {
                    Text(
                        "能：Base64（含多层、URL 安全变体）、Hex、URL 百分号编码、ROT13、Atbash、字节反转、" +
                            "单字节 XOR（暴力试 key，含「先 Base64 再 XOR」这种两层套法）、GZip / Zlib 压缩流。\n\n" +
                            "不能：AES / DES / RSA、带密码的 RAR / ZIP、换成密钥的 Vigenère 长密钥——这些没有密钥就解不出来，" +
                            "试也没用，别指望它变魔术。\n\n" +
                            "可信度 ≥ 88 的才当「解出来了」，中间的只算参考：可能是巧合凑出的一段可读字节。",
                        fontSize = 11.5.sp, color = Color(0xFF8FA5A1), lineHeight = 17.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

private fun fmtSize(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> ("%.1f KB").format(n / 1024.0)
    else -> ("%.2f MB").format(n / 1024.0 / 1024.0)
}

private fun queryName(ctx: Context, uri: Uri): String? = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
    }
}.getOrNull()
