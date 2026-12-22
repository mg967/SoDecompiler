package com.sodecompiler.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

private val PRESETS = listOf(
    "青" to 172f,
    "蓝" to 205f,
    "紫" to 268f,
    "品红" to 322f,
    "红" to 5f,
    "琥珀" to 38f,
    "绿" to 128f
)

@Composable
fun SettingsDialog(
    hue: Float,
    sat: Float,
    lum: Float,
    onHue: (Float) -> Unit,
    onSat: (Float) -> Unit,
    onLum: (Float) -> Unit,
    onFit: () -> Unit,
    onReset: () -> Unit,
    termLabel: String?,
    termBusy: Boolean,
    termProgress: Int,
    termMessage: String,
    onInstallTerm: () -> Unit,
    onRecheckTerm: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = paletteOf(hue, sat, lum)
    Dialog(onDismissRequest = onDismiss) {
        Surface(color = palette.surfaceAlt, shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(16.dp).fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("外观设置", fontSize = 17.sp, color = palette.onBg, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text("关闭", fontSize = 13.sp, color = palette.accent)
                    }
                }
                Spacer(Modifier.height(10.dp))

                // 预览
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .background(palette.bg, RoundedCornerShape(6.dp))
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .background(palette.surface, RoundedCornerShape(6.dp))
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .background(palette.accent, RoundedCornerShape(6.dp))
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text("底色 / 顶栏与标签 / 强调", fontSize = 11.5.sp, color = Color(0xFF8FA5A1))

                Spacer(Modifier.height(14.dp))
                Label("色相  ${"%.0f".format(hue)}°")
                Slider(value = hue, onValueChange = onHue, valueRange = 0f..360f)
                Label("浓度  ${"%.0f".format(sat * 100)}%")
                Slider(value = sat, onValueChange = onSat, valueRange = 0f..1f)
                Label("亮度  ${"%.0f".format(lum * 100)}%")
                Slider(value = lum, onValueChange = onLum, valueRange = 0f..1f)

                Spacer(Modifier.height(10.dp))
                Text("预设", fontSize = 12.sp, color = Color(0xFF8FA5A1))
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PRESETS.forEach { (name, h) ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .background(Color.hsv(h, 0.75f, 0.8f), CircleShape)
                                    .border(
                                        2.dp,
                                        if (kotlin.math.abs(hue - h) < 1f) palette.accent else Color.Transparent,
                                        CircleShape
                                    )
                                    .clickable { onHue(h) }
                            )
                            Text(name, fontSize = 10.sp, color = Color(0xFF8FA5A1))
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onFit,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.bg
                        )
                    ) { Text("一键适配", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                    OutlinedButton(onClick = onReset, modifier = Modifier.weight(1f)) {
                        Text("重置为默认", fontSize = 13.sp, color = palette.onBg)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "适配：按当前色相重配一套协调的浓度与亮度；重置：回到原来的深青默认配色。改完立刻生效，下次打开还在。",
                    fontSize = 11.sp, color = Color(0xFF7E9693), lineHeight = 16.sp
                )

                Spacer(Modifier.height(16.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF2A383B)))
                Spacer(Modifier.height(14.dp))
                Text("手机终端", fontSize = 14.sp, color = palette.onBg, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (termLabel != null) "已安装：$termLabel　AI 终端可直接用"
                    else "未检测到 Termux / ZeroTermux，AI 跑不了命令",
                    fontSize = 12.sp,
                    color = if (termLabel != null) Color(0xFF7CE8A4) else Color(0xFFFFB74D)
                )
                if (termBusy) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { termProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("$termMessage  $termProgress%", fontSize = 11.5.sp, color = palette.accent)
                } else if (termMessage.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(termMessage, fontSize = 11.5.sp, color = Color(0xFFFFD54F))
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onInstallTerm, enabled = !termBusy, modifier = Modifier.weight(1f)) {
                        Text(if (termLabel != null) "重新安装" else "下载并安装", fontSize = 12.5.sp, color = palette.onBg)
                    }
                    OutlinedButton(onClick = onRecheckTerm, enabled = !termBusy, modifier = Modifier.weight(1f)) {
                        Text("重新检测", fontSize = 12.5.sp, color = palette.onBg)
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, fontSize = 12.5.sp, color = Color(0xFFB6C9C6))
}
