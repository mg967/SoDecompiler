package com.sodecompiler.app.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sodecompiler.app.decode.FileBreaker
import com.sodecompiler.app.ui.LocalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 悬浮窗里的破译：不弹文件选择器（悬浮窗里没法接 SAF 结果），直接给路径。
 * 输入 /sdcard/Download/xxx.dat 或 ~/xxx 就能解。
 */
@Composable
fun OverlayCrackPanel(modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var path by remember { mutableStateOf("/storage/emulated/0/Download") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<FileBreaker.Hit>>(emptyList()) }
    var openIndex by remember { mutableStateOf(-1) }

    fun runCrack() {
        val p = path.trim()
        if (p.isEmpty()) {
            msg = "先填文件路径"
            return
        }
        busy = true
        msg = "读取中…"
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val f = File(p)
                if (!f.isFile) return@withContext null to "文件不存在：$p"
                val bytes = runCatching { f.readBytes() }.getOrNull()
                    ?: return@withContext null to "读取失败（检查「所有文件访问权限」）"
                FileBreaker.crack(bytes) to ""
            }
            val (list, err) = res
            busy = false
            msg = if (err.isNotEmpty()) err else "跑完了，按可信度排序"
            hits = list ?: emptyList()
            openIndex = -1
        }
    }

    Column(modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
        Text("文件破译", fontSize = 16.sp, color = palette.onBg, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "填路径直接解，不弹选择器。支持 Base64 / Hex / URL / ROT13 / Atbash / 字节反转 / 单字节 XOR / GZip。",
            fontSize = 11.sp, color = Color(0xFF8FA5A1), lineHeight = 16.sp
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = path,
            onValueChange = { path = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("文件路径", fontSize = 11.sp) },
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { runCrack() },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
        ) { Text(if (busy) "破译中…" else "一键破译", fontSize = 13.sp) }
        if (msg.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(msg, fontSize = 11.5.sp, color = Color(0xFFFFD54F))
        }
        Spacer(Modifier.height(10.dp))
        hits.forEachIndexed { idx, h ->
            val expanded = openIndex == idx
            Surface(
                color = Color(0xFF141C1F),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .clickable { openIndex = if (expanded) -1 else idx }
            ) {
                Column(Modifier.padding(9.dp)) {
                    Row {
                        Text(h.method, fontSize = 12.sp, color = palette.accent, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        Text(
                            if (h.score >= 88) "可信 ${"%.0f".format(h.score)}" else "参考 ${"%.0f".format(h.score)}",
                            fontSize = 10.5.sp,
                            color = if (h.score >= 88) Color(0xFF7CE8A4) else Color(0xFF7B908C),
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (expanded) h.text.take(6000) else h.text.take(220),
                        fontSize = 11.sp, color = Color(0xFFD7E3E1),
                        fontFamily = FontFamily.Monospace, lineHeight = 16.sp
                    )
                    if (expanded) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "点这里复制全文",
                            fontSize = 10.5.sp,
                            color = palette.accent,
                            modifier = Modifier.clickable {
                                clipboard.setText(AnnotatedString(h.text))
                                msg = "已复制：" + h.method
                            }
                        )
                    }
                }
            }
        }
    }
}
