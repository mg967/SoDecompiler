package com.sodecompiler.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

/**
 * 启动时没检测到手机终端才会弹这个。装了就完全不弹。
 */
@Composable
fun TerminalPromptDialog(
    busy: Boolean,
    progress: Int,
    message: String,
    onInstall: () -> Unit,
    onSnooze: () -> Unit,
    onRecheck: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalPalette.current
    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Surface(color = palette.surfaceAlt, shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(18.dp).fillMaxWidth()) {
                Text("没检测到手机终端", fontSize = 17.sp, color = palette.onBg, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "AI 的终端功能要靠 Termux / ZeroTermux 才能真正跑命令。手机上现在没装，装了之后 AI、终端页、脚本工具才能用。",
                    fontSize = 13.sp, color = Color(0xFFB6C9C6), lineHeight = 19.sp
                )
                Spacer(Modifier.height(10.dp))
                Text("将下载 ZeroTermux 合并版（中文界面，约 153 MB）", fontSize = 11.5.sp, color = Color(0xFF7E9693))

                if (busy) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("$message  $progress%", fontSize = 12.sp, color = palette.accent)
                } else if (message.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(message, fontSize = 12.sp, color = Color(0xFFFFD54F))
                }

                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onInstall,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
                ) { Text(if (busy) "下载中…" else "立即下载并安装", fontSize = 14.sp, fontWeight = FontWeight.Medium) }
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = onRecheck, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("我已经装好了，重新检测", fontSize = 13.sp, color = palette.onBg)
                }
                TextButton(onClick = onSnooze, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("暂不安装（7 天内不再提示）", fontSize = 12.5.sp, color = Color(0xFF8FA5A1))
                }
            }
        }
    }
}
