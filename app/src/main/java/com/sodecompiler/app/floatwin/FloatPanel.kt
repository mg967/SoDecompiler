package com.sodecompiler.app.floatwin

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** 悬浮窗独立标签页：开关、权限、说明 */
@Composable
fun FloatPanel(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var running by remember { mutableStateOf(false) }
    var hasPerm by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var tip by remember { mutableStateOf("") }

    fun refresh() {
        val sp = ctx.getSharedPreferences("so_importer", Context.MODE_PRIVATE)
        running = sp.getBoolean("floatOn", false)
        hasPerm = Settings.canDrawOverlays(ctx)
    }

    LaunchedEffect(Unit) {
        refresh()
        while (true) {
            delay(1200)
            refresh()
        }
    }

    Column(modifier.fillMaxSize().padding(14.dp)) {
        Text("悬浮窗", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
        Spacer(Modifier.height(6.dp))
        Text(
            "悬浮球不打开文件，只做轻量控制台：查物品 ID、药水效果、指令格式，复制后直接粘进游戏。",
            fontSize = 12.sp, color = Color(0xFFB0BEC5)
        )
        Spacer(Modifier.height(12.dp))

        Text(
            "权限：" + if (hasPerm) "已允许「显示在其他应用上层」" else "还没给权限",
            fontSize = 12.sp, color = if (hasPerm) Color(0xFFA5D6A7) else Color(0xFFEF9A9A)
        )
        Text(
            "运行状态：" + if (running) "悬浮球已在屏幕上" else "未开启",
            fontSize = 12.sp, color = if (running) Color(0xFFA5D6A7) else Color(0xFFEF9A9A)
        )
        Spacer(Modifier.height(14.dp))

        if (!hasPerm) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    ctx.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + ctx.packageName)
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    tip = "去把「显示在其他应用上层」打开，再回来点一次"
                }
            ) { Text("① 给悬浮窗权限", fontSize = 13.sp) }
            Spacer(Modifier.height(8.dp))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = hasPerm,
                onClick = {
                    val i = Intent(ctx, FloatingService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                    else ctx.startService(i)
                    tip = "已开启，屏幕上会出现青色「导」字小球"
                }
            ) { Text("开启悬浮窗", fontSize = 12.sp) }

            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = running,
                onClick = {
                    ctx.stopService(Intent(ctx, FloatingService::class.java))
                    val sp = ctx.getSharedPreferences("so_importer", Context.MODE_PRIVATE)
                    sp.edit().putBoolean("floatOn", false).apply()
                    running = false
                    tip = "已关闭悬浮窗"
                }
            ) { Text("关闭悬浮窗", fontSize = 12.sp) }
        }

        if (tip.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(tip, fontSize = 11.sp, color = Color(0xFFB2DFDB))
        }

        Spacer(Modifier.height(16.dp))
        Column(
            Modifier.fillMaxWidth().background(Color(0xFF141A1F), RoundedCornerShape(10.dp)).padding(12.dp)
        ) {
            Text("怎么用", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFB74D))
            Spacer(Modifier.height(6.dp))
            Text(
                "1. 点「导」小球 → 展开主面板\n" +
                    "2. 主面板里点「物品 ID / 效果 查询」或「全指令格式 / 子命令」\n" +
                    "3. 按住顶部标题条可以拖到屏幕任意位置\n" +
                    "4. 右上 × 是收起（回到小球），不是关掉\n" +
                    "5. 长按小球 1 秒 = 彻底退出悬浮窗",
                fontSize = 11.sp, color = Color(0xFFB0BEC5)
            )
        }
    }
}
