package com.sodecompiler.app.remote

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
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
import kotlinx.coroutines.delay

/**
 * 局域网控制（被控端）面板：
 * 让同一 Wi-Fi 下的另一台设备（跑 SoDecompiler 的主控端或任意 curl）操作这台手机。
 *
 * 状态判定分三档，避免"系统里明明开了、面板却说未授权"：
 *  - 未授权：Settings.Secure 与 AccessibilityManager 里都没有本应用
 *  - 已授权·未连接：系统已登记，但服务实例还没起来（刚开启 / 被系统回收）
 *  - 已连接：服务实例在手，可以执行动作
 */
@Composable
fun RemotePanel(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val cb = LocalClipboardManager.current
    var tick by remember { mutableStateOf(0) }

    var authorized by remember { mutableStateOf(false) }
    var connectedNow by remember { mutableStateOf(false) }
    var on by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf(RemoteServer.token(ctx)) }
    var logs by remember { mutableStateOf(listOf<String>()) }
    var showDiag by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf("") }
    val ip = remember { RemoteServer.lanIp() }

    LaunchedEffect(tick) {
        while (true) {
            authorized = RemoteAccessService.enabledBySystem(ctx)
            connectedNow = RemoteAccessService.running()
            on = RemoteServer.running
            logs = RemoteAccessService.logs.toList().takeLast(20)
            delay(1200)
        }
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)
    ) {
        Text("📡 局域网控制（被控端）", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
        Spacer(Modifier.height(6.dp))
        Text(
            "开启后，同一 Wi-Fi 下的设备可以向这台手机发送点按、输入、滑动、打开 App 等指令。" +
                "只接受私有网段（192.168.x / 10.x / 172.16-31），公网连不上；每个请求都要带下面这个口令。",
            fontSize = 10.sp, color = Color(0xFF90A4AE)
        )

        Spacer(Modifier.height(10.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF12191F))) {
            Column(Modifier.padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        when {
                            connectedNow -> Text(
                                "无障碍服务：已连接，可以执行动作",
                                fontSize = 11.sp, color = Color(0xFF66BB6A)
                            )
                            authorized -> Text(
                                "无障碍服务：系统已授权，但服务还没连上",
                                fontSize = 11.sp, color = Color(0xFFFFB74D)
                            )
                            else -> Text(
                                "无障碍服务：未授权（不开就无法执行任何动作）",
                                fontSize = 11.sp, color = Color(0xFFEF9A9A)
                            )
                        }
                        if (authorized && !connectedNow) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "把系统设置里那个开关关掉再打开一次；还不行就强行停止本 App 后重新打开。",
                                fontSize = 9.5.sp, color = Color(0xFFB0BEC5)
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "本机地址：${ip ?: "未连接 Wi-Fi"} · 端口 ${RemoteServer.PORT}",
                            fontSize = 11.sp, color = Color(0xFF80CBC4)
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        OutlinedButton(onClick = {
                            runCatching {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }) { Text(if (authorized) "查看授权" else "去授权", fontSize = 10.sp) }
                        TextButton(onClick = { tick++ }) { Text("刷新状态", fontSize = 10.sp) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = on, onCheckedChange = {
                        if (it) {
                            authorized = RemoteAccessService.enabledBySystem(ctx)
                            if (!authorized) {
                                android.widget.Toast.makeText(ctx, "先到系统设置里开启无障碍权限", android.widget.Toast.LENGTH_SHORT).show()
                                return@Switch
                            }
                            ctx.getSharedPreferences("remote_ctrl", android.content.Context.MODE_PRIVATE)
                            .edit().putBoolean("keep", true).apply()
                        RemoteKeepService.start(ctx)
                        } else {
                            ctx.getSharedPreferences("remote_ctrl", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("keep", false).apply()
                            RemoteKeepService.stop(ctx)
                            RemoteServer.stop()
                        }
                        on = RemoteServer.running
                    })
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (on) "服务运行中" else "服务已停止", fontSize = 11.sp,
                        color = if (on) Color(0xFF66BB6A) else Color(0xFF78909C)
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        diag = buildString {
                            append("package: ").append(ctx.packageName).append('\n')
                            append("authorized(Settings.Secure): ").append(authorized).append('\n')
                            append("service.connected: ").append(RemoteAccessService.connected).append('\n')
                            append("service.instance: ").append(RemoteAccessService.instance != null).append('\n')
                            append("manager.list: ")
                                .append(RemoteAccessService.managerList(ctx).joinToString(" | ").ifEmpty { "(空)" })
                                .append('\n')
                            append("secure.raw: ").append(RemoteAccessService.rawSetting(ctx))
                        }
                        showDiag = true
                    }) { Text("自检", fontSize = 10.sp) }
                }
                Spacer(Modifier.height(6.dp))
                // 本机直接自测，不用另一台设备也能确认动作是否真的生效
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val svc = RemoteAccessService.instance
                    Text("本机自测：", fontSize = 9.5.sp, color = Color(0xFF78909C))
                    TextButton(enabled = svc != null, onClick = {
                        val r = svc?.globalBack()
                        RemoteAccessService.addLog("自测 back ${r?.ok} ${r?.detail}")
                        tick++
                    }) { Text("返回", fontSize = 10.sp) }
                    TextButton(enabled = svc != null, onClick = {
                        val dm = ctx.resources.displayMetrics
                        val r = svc?.tap(dm.widthPixels / 2f, dm.heightPixels / 2f)
                        RemoteAccessService.addLog("自测 tap ${r?.ok} ${r?.detail}")
                        tick++
                    }) { Text("点屏幕中心", fontSize = 10.sp) }
                    TextButton(enabled = svc != null, onClick = {
                        val r = svc?.probe() ?: "(服务未连接)"
                        diag = r
                        showDiag = true
                    }) { Text("能力自检", fontSize = 10.sp) }
                }
            }
        }

        if (showDiag) {
            Spacer(Modifier.height(8.dp))
            Column(
                Modifier.fillMaxWidth()
                    .background(Color(0xFF0E1418), RoundedCornerShape(8.dp))
                    .border(1.dp, Color(0xFF1F2E34), RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                Text(diag, fontSize = 9.sp, color = Color(0xFF90A4AE), fontFamily = FontFamily.Monospace)
                Row {
                    TextButton(onClick = { cb.setText(AnnotatedString(diag)) }) { Text("复制", fontSize = 10.sp) }
                    TextButton(onClick = { showDiag = false }) { Text("收起", fontSize = 10.sp) }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Text("口令（每个请求都要带）", fontSize = 11.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                token, fontSize = 15.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFE0E0E0),
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { cb.setText(AnnotatedString(token)) }) { Text("复制", fontSize = 11.sp) }
            TextButton(onClick = { token = RemoteServer.regenerateToken(ctx) }) { Text("换一个", fontSize = 11.sp) }
        }

        Spacer(Modifier.height(8.dp))
        Text("主控端怎么调（示例）", fontSize = 11.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
        val base = "http://${ip ?: "手机IP"}:${RemoteServer.PORT}"
        Text(
            "curl -s $base/ping -H \"X-Token: $token\"\n" +
                "curl -s $base/act -H \"X-Token: $token\" -H \"Content-Type: application/json\" \\\n" +
                "  -d '{\"action\":\"clickText\",\"text\":\"发送\"}'\n" +
                "curl -s $base/act -H \"X-Token: $token\" -H \"Content-Type: application/json\" \\\n" +
                "  -d '{\"action\":\"input\",\"text\":\"你好\"}'\n" +
                "curl -s $base/ui -H \"X-Token: $token\"",
            fontSize = 9.5.sp, color = Color(0xFFB0BEC5), fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "动作：clickText / input / tap / swipe / back / home / recents / launch(package) / ui",
            fontSize = 9.sp, color = Color(0xFF607D8B)
        )

        Spacer(Modifier.height(12.dp))
        Text("最近动作", fontSize = 11.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
        Column(
            Modifier.fillMaxWidth()
                .background(Color(0xFF0E1418), RoundedCornerShape(8.dp))
                .border(1.dp, Color(0xFF1F2E34), RoundedCornerShape(8.dp))
                .padding(8.dp)
        ) {
            if (logs.isEmpty()) Text("暂无记录", fontSize = 10.sp, color = Color(0xFF546E7A))
            logs.forEach {
                Text(it, fontSize = 9.5.sp, color = Color(0xFF90A4AE), fontFamily = FontFamily.Monospace)
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}
