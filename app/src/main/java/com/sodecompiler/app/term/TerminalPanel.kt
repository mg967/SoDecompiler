package com.sodecompiler.app.term

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.provider.Settings
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.widget.Toast

/**
 * 内置终端页：会话由本 App 自己持有（PTY via libtermux.so），
 * AI 的 termux_run 也写进这同一个会话，所以 AI 跑完命令这里能直接看到全过程。
 */
@Composable
fun TerminalPanel(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(PtyTerminal.isRunning) }
    var status by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val handler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(Unit) {
        val refresh = Runnable { tick++ }
        val listener: (String) -> Unit = { _ ->
            // 合并高频输出，避免每个字节都触发重组
            handler.removeCallbacks(refresh)
            handler.postDelayed(refresh, 90)
        }
        PtyTerminal.addListener(listener)
        onDispose { PtyTerminal.removeListener(listener) }
    }

    var exportMsg by remember { mutableStateOf("") }
    val clip = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val text = remember(tick) { PtyTerminal.snapshot().let { if (it.length > 120_000) it.takeLast(120_000) else it } }
    val rows = remember(text) {
        text.split('\n').takeLast(600).map { clean(it) }
    }

    LaunchedEffect(rows.size) {
        if (rows.isNotEmpty()) runCatching { listState.scrollToItem(rows.size - 1) }
    }

    Column(modifier.fillMaxSize().background(Color(0xFF060A08))) {
        // 状态条
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (running) "● 会话运行中" else "○ 会话未启动",
                fontSize = 10.sp,
                color = if (running) Color(0xFF7BD88F) else Color(0xFF78909C)
            )
            Spacer(Modifier.width(8.dp))
            Text(PtyTerminal.shellPath, fontSize = 9.sp, color = Color(0xFF546E7A), maxLines = 1)
            Spacer(Modifier.weight(1f))
            if (!running) {
                OutlinedButton(
                    onClick = {
                        val r = PtyTerminal.start(ctx)
                        running = PtyTerminal.isRunning
                        status = if (running) "" else "启动失败：${r.exceptionOrNull()?.message ?: "未知"}"
                        tick++
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) { Text("启动", fontSize = 10.sp) }
            } else {
                OutlinedButton(
                    onClick = {
                        PtyTerminal.stop()
                        running = false
                        tick++
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) { Text("停止", fontSize = 10.sp) }
            }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(
                onClick = { PtyTerminal.clear(); tick++ },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) { Text("清屏", fontSize = 10.sp) }
        }
        Divider(color = Color(0xFF15241C))

        // 工作区条：AI 与终端共用这个专属目录，一定可写，不需要 /storage 权限
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "工作区：Android/data/${ctx.packageName}/files/ai_workspace  ${WorkspaceExport.summary(ctx)}",
                fontSize = 9.sp, color = Color(0xFF66BB6A), maxLines = 1,
                modifier = Modifier.weight(1f).clickable {
                    clip.setText(AnnotatedString(PtyTerminal.workspace(ctx).absolutePath))
                    Toast.makeText(ctx, "完整路径已复制，粘到 MT 管理器地址栏即可", Toast.LENGTH_SHORT).show()
                }
            )
            OutlinedButton(
                onClick = {
                    exportMsg = "导出中…"
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { WorkspaceExport.export(ctx) }
                        exportMsg = r
                        Toast.makeText(ctx, r, Toast.LENGTH_LONG).show()
                        tick++
                    }
                },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) { Text("导出", fontSize = 10.sp) }
        }
        if (exportMsg.isNotEmpty()) {
            Text(exportMsg, Modifier.padding(horizontal = 10.dp), fontSize = 9.sp, color = Color(0xFF80CBC4), maxLines = 2)
        }
        Divider(color = Color(0xFF15241C))

        // 输出区
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
            if (rows.isEmpty()) {
                item {
                    Text(
                        "内置终端（/system/bin/sh）。AI 执行的命令也会写进这个会话。\n" +
                            "需要 python / git / apt 这类完整工具链时，用 ZeroTermux 那条通道。",
                        Modifier.padding(10.dp), fontSize = 11.sp, color = Color(0xFF546E7A)
                    )
                }
            }
            items(rows) { line ->
                Text(
                    line.ifEmpty { " " },
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = lineColor(line),
                    fontFamily = FontFamily.Monospace,
                    style = TextStyle(fontFamily = FontFamily.Monospace)
                )
            }
        }

        if (status.isNotEmpty()) {
            Text(status, Modifier.padding(horizontal = 10.dp), fontSize = 10.sp, color = Color(0xFFEF9A9A))
        }

        // 输入行
        Row(
            Modifier.fillMaxWidth().padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFFB9F6CA)),
                placeholder = { Text("输入命令，回车执行", fontSize = 11.sp, color = Color(0xFF546E7A)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    val cmd = input
                    input = ""
                    if (cmd.isNotBlank()) {
                        if (!PtyTerminal.isRunning) PtyTerminal.start(ctx)
                        running = PtyTerminal.isRunning
                        PtyTerminal.write(cmd + "\n")
                    }
                })
            )
            Button(
                onClick = {
                    val cmd = input
                    input = ""
                    if (cmd.isNotBlank()) {
                        if (!PtyTerminal.isRunning) PtyTerminal.start(ctx)
                        running = PtyTerminal.isRunning
                        PtyTerminal.write(cmd + "\n")
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E6B4A)),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) { Text("运行", fontSize = 12.sp) }
        }
    }
}

private fun clean(s: String): String {
    var t = s
    t = t.replace(Regex("\\u001B\\][^\u0007\\u001B]*(\u0007|\\u001B\\\\)"), "")
    t = t.replace(Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]"), "")
    t = t.replace("\r", "")
    if (t.contains('\b')) {
        val sb = StringBuilder()
        for (c in t) {
            if (c == '\b') { if (sb.isNotEmpty()) sb.setLength(sb.length - 1) } else sb.append(c)
        }
        t = sb.toString()
    }
    return t
}

private fun lineColor(line: String): Color = when {
    line.startsWith("$") -> Color(0xFF8AC6FF)
    line.contains("已连接到内置终端") -> Color(0xFF7BD88F)
    else -> Color(0xFFB0BEC5)
}
