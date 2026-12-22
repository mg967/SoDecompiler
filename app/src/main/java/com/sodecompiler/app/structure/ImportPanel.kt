package com.sodecompiler.app.structure

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.sodecompiler.app.ai.TermuxBridge
import com.sodecompiler.app.world.SaveInject
import com.sodecompiler.app.floatwin.FloatingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import android.util.Base64

/**
 * 结构导入面板：虚拟玩家机器人（mineflayer）把结构还原进服务器。
 * 机器人跑在 Termux 的 node 里，本面板负责生成脚本、传输数据、装依赖、启动。
 */
private val ACC = Color(0xFF4DD0C4)
private val DIM = Color(0xFF6F858E)

/** Vector（NTvector）插件骨架：无渲染协议机器人自己读命令、自己发 */
private fun vectorPy(): String = """
# Vector / NTvector 导入插件（骨架）
# 用法：把这个 .py 放进 Vector 的 scripts/<名字>/ 下，命令文件改名为 commands.txt 放同一目录
# 启动：按官方文档登记入口（一般是 engine.register(on_start, "ModEventStartUp")
import os
import time

INTERVAL = 0.62          # 每条之间间隔，太密会被聊天节流
CTL = False              # 想中途停就建个 stop 文件

def on_start(args):
    here = os.path.dirname(os.path.abspath(__file__))
    path = os.path.join(here, 'commands.txt')
    if not os.path.exists(path):
        engine.message('', '[导入] 找不到 commands.txt')
        return
    with open(path, 'r', encoding='utf-8') as f:
        lines = [x.strip() for x in f if x.strip()]
    engine.message('', '[导入] 共 %d 条，开始' % len(lines))
    for i, cmd in enumerate(lines):
        if CTL and os.path.exists(os.path.join(here, 'stop')):
            engine.message('', '[导入] 手动停止于第 %d 条' % i)
            return
        engine.message('', cmd)
        time.sleep(INTERVAL)
        if (i + 1) % 20 == 0:
            engine.message('', '[导入] %d / %d' % (i + 1, len(lines)))
    engine.message('', '[导入] 完成')
""".trimIndent()

@Composable
private fun Chip(text: String, on: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 2.dp),
        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
            contentColor = if (on) ACC else DIM
        )
    ) { Text(text, fontSize = 11.sp) }
}

@Composable
fun ImportCard(doc: StructureDoc, viewState: StructureViewState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var tab by remember { mutableStateOf(ImportPrefs.getInt(ctx, "tab", 0)) }
    var host by remember { mutableStateOf(ImportPrefs.get(ctx, "host", "")) }
    var port by remember { mutableStateOf(ImportPrefs.get(ctx, "port", "25565")) }
    var username by remember { mutableStateOf(ImportPrefs.get(ctx, "user", "SoBuilder")) }
    var version by remember { mutableStateOf(ImportPrefs.get(ctx, "ver", "1.20.4")) }
    var offline by remember { mutableStateOf(ImportPrefs.getInt(ctx, "offline", 1) == 1) }
    var placeMode by remember { mutableStateOf(ImportPrefs.get(ctx, "place", "command")) }
    var mcServerNo by remember { mutableStateOf(ImportPrefs.get(ctx, "serverNo", "")) }
    var roomNo by remember { mutableStateOf(ImportPrefs.get(ctx, "roomNo", "")) }
    var ox by remember { mutableStateOf(ImportPrefs.get(ctx, "ox", "0")) }
    var oy by remember { mutableStateOf(ImportPrefs.get(ctx, "oy", "64")) }
    var oz by remember { mutableStateOf(ImportPrefs.get(ctx, "oz", "0")) }
    var acked by remember { mutableStateOf(false) }
    var adv by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var log by remember { mutableStateOf("") }
    var planInfo by remember { mutableStateOf("") }
    var retries by remember { mutableStateOf(ImportPrefs.get(ctx, "retries", "2")) }
    var retryGap by remember { mutableStateOf(ImportPrefs.get(ctx, "retryGap", "20")) }

    fun cfg() = McImporter.Config(
        host = host.trim(), port = port.toIntOrNull() ?: 25565,
        username = username.trim().ifBlank { "SoBuilder" },
        version = version.trim().ifBlank { "1.20.4" }, offline = offline,
        ox = ox.toIntOrNull() ?: 0, oy = oy.toIntOrNull() ?: 64, oz = oz.toIntOrNull() ?: 0,
        mode = placeMode, neteaseRoom = mcServerNo + "/" + roomNo
    )

    fun addLog(s: String) { log = (log + s + "\n").takeLast(3000) }

    val txtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) scope.launch {
            withContext(Dispatchers.IO) {
                val p = McImporter.plan(doc, cfg())
                ctx.contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(p.lines.joinToString("\n").toByteArray())
                }
            }
            addLog("[导出] 命令文件已保存：一行一条，机器人 / RCON / 服主面板都能直接读")
        }
    }
    val nbtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) scope.launch {
            addLog("[导出] 正在写结构文件…")
            val n = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = StructureExport.javaNbt(doc)
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    bytes.size
                }.getOrNull()
            }
            addLog(if (n != null) "[导出] 结构文件 ${n / 1024} KB 已保存" else "[导出失败]")
        }
    }
    val pyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) scope.launch {
            withContext(Dispatchers.IO) {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(vectorPy().toByteArray()) }
            }
            addLog("[导出] 插件已保存：和 so-commands.txt 改名成 commands.txt 放同一目录")
        }
    }
    val packLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) scope.launch {
            addLog("[导出] 正在打包…")
            val n = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = StructureExport.datapack(doc)
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    bytes.size
                }.getOrNull()
            }
            addLog(if (n != null) "[导出] 数据包 ${n / 1024} KB 已保存" else "[导出失败]")
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF131A1F))
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("导入", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = ACC)
                Spacer(Modifier.weight(1f))
                Text("${doc.blocks.size} 方块", fontSize = 10.sp, color = DIM)
            }
            Spacer(Modifier.height(4.dp))
            TermuxStrip()
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("房间号", tab == 0) { tab = 0; ImportPrefs.putInt(ctx, "tab", 0) }
                Chip("存档", tab == 1) { tab = 1; ImportPrefs.putInt(ctx, "tab", 1) }
                Chip("服务器", tab == 2) { tab = 2; ImportPrefs.putInt(ctx, "tab", 2) }
                Chip("导出", tab == 3) { tab = 3; ImportPrefs.putInt(ctx, "tab", 3) }
            }
            Spacer(Modifier.height(8.dp))

            // ---------------- ③ 服务器 ----------------
            if (tab == 2) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = host, onValueChange = { host = it; ImportPrefs.put(ctx, "host", it) },
                        label = { Text("服务器地址", fontSize = 11.sp) },
                        singleLine = true, modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(6.dp))
                    OutlinedTextField(
                        value = port, onValueChange = { port = it.filter { c -> c.isDigit() }; ImportPrefs.put(ctx, "port", port) },
                        label = { Text("端口", fontSize = 11.sp) },
                        singleLine = true, modifier = Modifier.width(84.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = {
                            scope.launch {
                                addLog("[探测] 正在问 " + host + ":" + port + " …")
                                val r = withContext(Dispatchers.IO) {
                                    RakNetProbe.status(host.trim(), port.toIntOrNull() ?: 25565)
                                }
                                addLog("[探测] " + r)
                            }
                        }
                    ) { Text("测端口（RakNet 握手）", fontSize = 10.sp) }
                    Spacer(Modifier.width(6.dp))
                    Text("只问一句「你是不是 MC」，不动服务器", fontSize = 9.sp, color = DIM)
                }
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip("发命令", placeMode == "command") { placeMode = "command"; ImportPrefs.put(ctx, "place", "command") }
                    Chip("物理放置", placeMode == "place") { placeMode = "place"; ImportPrefs.put(ctx, "place", "place") }
                    Spacer(Modifier.weight(1f))
                    Text(if (placeMode == "place") "创造模式，不用 OP" else "需要 OP", fontSize = 9.sp, color = DIM)
                }

                Spacer(Modifier.height(4.dp))
                if (!adv) {
                    Row { Text("高级", fontSize = 10.sp, color = DIM); Spacer(Modifier.width(4.dp))
                        Text("▸", fontSize = 10.sp, color = DIM, modifier = Modifier.clickable { adv = true }) }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("高级 ▾", fontSize = 10.sp, color = DIM, modifier = Modifier.clickable { adv = false })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(value = username, onValueChange = { username = it; ImportPrefs.put(ctx, "user", it) },
                            label = { Text("机器人名", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(6.dp))
                        OutlinedTextField(value = version, onValueChange = { version = it; ImportPrefs.put(ctx, "ver", it) },
                            label = { Text("版本", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.width(96.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = offline, onCheckedChange = { offline = it; ImportPrefs.putInt(ctx, "offline", if (it) 1 else 0) },
                            modifier = Modifier.size(24.dp))
                        Text("离线登录", fontSize = 10.sp, color = DIM)
                    }
                    Row {
                        OutlinedTextField(value = ox, onValueChange = { ox = it.filter { c -> c.isDigit() || c == '-' }; ImportPrefs.put(ctx, "ox", ox) },
                            label = { Text("X", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(4.dp))
                        OutlinedTextField(value = oy, onValueChange = { oy = it.filter { c -> c.isDigit() || c == '-' }; ImportPrefs.put(ctx, "oy", oy) },
                            label = { Text("Y", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(4.dp))
                        OutlinedTextField(value = oz, onValueChange = { oz = it.filter { c -> c.isDigit() || c == '-' }; ImportPrefs.put(ctx, "oz", oz) },
                            label = { Text("Z", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = acked, onCheckedChange = { acked = it }, modifier = Modifier.size(24.dp))
                        Text("这台服是我的或已获授权", fontSize = 10.sp, color = Color(0xFFFFAB91))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("重启计划：失败重试", fontSize = 10.sp, color = DIM)
                        NumField(retries, { retries = it; ImportPrefs.put(ctx, "retries", it) }, "次", 40)
                        Text("间隔", fontSize = 10.sp, color = DIM)
                        NumField(retryGap, { retryGap = it; ImportPrefs.put(ctx, "retryGap", it) }, "s", 44)
                    }
                }

                Spacer(Modifier.height(4.dp))
                val rep = remember(doc.openSeq, placeMode, ox, oy, oz) { StructureCheck.of(doc, cfg()) }
                var showRep by remember { mutableStateOf(false) }
                val repColor = when (rep.level) {
                    StructureCheck.BAD -> Color(0xFFFF8A80)
                    StructureCheck.WARN -> Color(0xFFFFD180)
                    else -> ACC
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("体检 ", fontSize = 9.sp, color = DIM)
                    Text(
                        rep.head, fontSize = 9.sp, color = repColor,
                        modifier = Modifier.weight(1f).clickable { showRep = !showRep }
                    )
                    Text(if (showRep) "收起" else "详情", fontSize = 9.sp, color = ACC,
                        modifier = Modifier.clickable { showRep = !showRep })
                }
                if (showRep) {
                    Column(Modifier.fillMaxWidth().background(Color(0xFF0B1114), RoundedCornerShape(4.dp))
                        .padding(6.dp)) {
                        rep.lines.forEach {
                            Text(it, fontSize = 9.sp, color = Color(0xFFB0BEC5), fontFamily = FontFamily.Monospace)
                        }
                        if (rep.level == StructureCheck.BAD) {
                            Text(
                                "这种体量只有一条路：走「存档」把 .mcstructure 写进去，或者导出 .nbt 丢进 structures/ 用结构方块加载。",
                                fontSize = 9.sp, color = Color(0xFFFFAB91)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        enabled = !busy && acked && host.isNotBlank() && rep.level != StructureCheck.BAD,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            job = scope.launch {
                                busy = true
                                val n = (retries.toIntOrNull() ?: 2).coerceIn(0, 10)
                                val gap = (retryGap.toIntOrNull() ?: 20).coerceIn(5, 600)
                                try {
                                    var done = false
                                    for (i in 0..n) {
                                        if (i > 0) {
                                            addLog("[重启计划] 第 $i/$n 次重试，等 ${gap}s")
                                            kotlinx.coroutines.delay(gap * 1000L)
                                        }
                                        try {
                                            runImport(ctx, doc, cfg(), ::addLog)
                                            done = true
                                            break
                                        } catch (e: Exception) {
                                            addLog("[失败] " + (e.message ?: e.toString()))
                                        }
                                    }
                                    if (!done && n > 0) addLog("[重启计划] $n 次重试都失败，停在这里")
                                    else if (done && n > 0) addLog("[重启计划] 这次成功，不用再重试")
                                } finally { busy = false }
                            }
                        }
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Color(0xFF0A0E11))
                            Spacer(Modifier.width(6.dp))
                            Text("导入中…", fontSize = 11.sp)
                        } else Text("开始导入", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = {
                        val p = McImporter.plan(doc, cfg())
                        planInfo = "${p.lines.size} 条命令，覆盖 ${p.covered}/${p.total}"
                    }) { Text("估算", fontSize = 11.sp) }
                    if (busy) {
                        OutlinedButton(onClick = {
                            job?.cancel(); job = null; busy = false
                            addLog("[停止] App 不再等这条命令了（Termux 里它可能还在跑，进 ZeroTermux 可看到）")
                        }) { Text("停止等待", fontSize = 11.sp) }
                    }
                }
                if (planInfo.isNotEmpty()) Text(planInfo, fontSize = 10.sp, color = ACC)
            }

            // ---------------- ① 房间号 ----------------
            if (tab == 0) {
                RoomSection(doc, ::addLog)
            }

            // ---------------- ② 存档 ----------------
            if (tab == 1) {
                SaveSection(doc, ::addLog)
            }

            // ---------------- ③ 导出 ----------------
            if (tab == 3) {
                Text("导出成文件，不连服务器、不需要 IP，也不渲染。", fontSize = 10.sp, color = DIM)
                Spacer(Modifier.height(6.dp))
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { nbtLauncher.launch("so-structure.nbt") }) {
                    Text("结构文件 .nbt（原版结构方块可直接导入）", fontSize = 11.sp)
                }
                Spacer(Modifier.height(4.dp))
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { txtLauncher.launch("so-commands.txt") }) {
                    Text("命令列表 .txt（机器人 / RCON / 服主面板读）", fontSize = 11.sp)
                }
                Spacer(Modifier.height(4.dp))
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { packLauncher.launch("so-structure-datapack.zip") }) {
                    Text("数据包 .zip（丢进 datapacks 后 /place template）", fontSize = 11.sp)
                }
                Spacer(Modifier.height(4.dp))
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { pyLauncher.launch("vector_import.py") }) {
                    Text("Vector 插件 .py（协议机器人自己发命令，不渲染）", fontSize = 11.sp)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "别人那种「网页导入器」的原理就这三步，没有魔法：\n" +
                        "1) 把你的结构转成 mcstructure / 命令文本；\n" +
                        "2) 用你自己的网易账号 Cookie 登录（所以它必须让你登录）；\n" +
                        "3) 起一个无渲染的协议机器人（开源的有 Vector / Velox）进房，把命令逐条发出去。\n" +
                        "这三步在这台手机上都能自己做完，不用把结构传到别人服务器。",
                    fontSize = 9.sp, color = Color(0xFF607D8B)
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) {
                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        addLog("先给「显示在其他应用上层」权限")
                    } else {
                        val i = Intent(ctx, FloatingService::class.java)
                        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
                        addLog("悬浮窗已开启")
                    }
                }) { Text("开启悬浮窗（边玩边导入）", fontSize = 11.sp) }
            }

            if (log.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Column(Modifier.fillMaxWidth().heightIn(max = 200.dp)
                    .background(Color(0xFF06090B), RoundedCornerShape(6.dp))
                    .verticalScroll(rememberScrollState()).padding(8.dp)) {
                    Text(log, fontSize = 10.sp, color = Color(0xFF9CCC65), fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

/** 房间号段：房间号 → 客户端自己写下的地址 → 生成导入任务。不碰无障碍、不用手填 IP。 */
@Composable
private fun RoomSection(doc: StructureDoc, addLog: (String) -> Unit) {
    val ctx = LocalContext.current
    var serverNo by remember { mutableStateOf(ImportPrefs.get(ctx, "serverNo", "")) }
    var roomNo by remember { mutableStateOf(ImportPrefs.get(ctx, "roomNo", "")) }
    var addr by remember { mutableStateOf(ImportPrefs.get(ctx, "direct", "")) }
    var account by remember { mutableStateOf(ImportPrefs.get(ctx, "account", "")) }
    var uid by remember { mutableStateOf(ImportPrefs.get(ctx, "uid", "")) }
    var cookie by remember { mutableStateOf(ImportPrefs.get(ctx, "cookie", "")) }
    var loginOpen by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var probeOut by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf(emptyList<RoomResolve.Hit>()) }
    var busy by remember { mutableStateOf(false) }
    var out by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = roomNo, onValueChange = { roomNo = it.filter { c -> c.isDigit() }; ImportPrefs.put(ctx, "roomNo", roomNo) },
            label = { Text("房间号", fontSize = 10.sp) }, singleLine = true,
            modifier = Modifier.weight(1f),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        Spacer(Modifier.width(6.dp))
        OutlinedTextField(
            value = serverNo, onValueChange = { serverNo = it.filter { c -> c.isDigit() }; ImportPrefs.put(ctx, "serverNo", serverNo) },
            label = { Text("服务器号（可空）", fontSize = 10.sp) }, singleLine = true,
            modifier = Modifier.weight(1f),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
    }
    Text("只填房间号就能用：地址由客户端自己写进日志，App 去读，不让你手填 IP。",
        fontSize = 9.sp, color = DIM)

    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(enabled = !busy && roomNo.isNotBlank(), onClick = {
            busy = true
            out = "解析中…"
            scope.launch {
                val h = withContext(Dispatchers.IO) { RoomResolve.candidates(roomNo) }
                val r = withContext(Dispatchers.IO) { RoomResolve.report(roomNo) }
                hits = h
                out = r
                addLog("[房间] " + r)
                busy = false
            }
        }) { Text("解析地址", fontSize = 12.sp) }
        OutlinedButton(onClick = {
            scope.launch {
                val a = addr.ifBlank { hits.firstOrNull()?.addr.orEmpty() }
                if (a.isBlank()) { addLog("[探测] 先解析一次，或手填一个地址"); return@launch }
                addLog("[探测] 正在问 " + a + " …")
                val r = withContext(Dispatchers.IO) {
                    RakNetProbe.status(
                        a.substringBeforeLast(':'),
                        a.substringAfterLast(':').toIntOrNull() ?: 25565
                    )
                }
                addLog("[探测] " + r)
            }
        }) { Text("测活", fontSize = 11.sp) }
        OutlinedButton(onClick = { loginOpen = !loginOpen }) {
            Text(if (loginOpen) "登录 ▾" else "登录 ▸", fontSize = 11.sp)
        }
        Spacer(Modifier.weight(1f))
        Text("${doc.blocks.size} 方块", fontSize = 9.sp, color = DIM)
    }

    if (loginOpen) {
        Spacer(Modifier.height(5.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !probing, onClick = {
                probing = true
                probeOut = "正在翻本机…"
                scope.launch {
                    val r = withContext(Dispatchers.IO) { LoginProbe.report() }
                    val t = withContext(Dispatchers.IO) { LoginProbe.probe().firstOrNull() }
                    probeOut = r
                    if (t != null) {
                        val m = LoginProbe.apply(t)
                        if (m["account"].orEmpty().isNotBlank()) account = m["account"]!!
                        if (m["uid"].orEmpty().isNotBlank()) uid = m["uid"]!!
                        if (m["cookie"].orEmpty().isNotBlank()) cookie = m["cookie"]!!
                        ImportPrefs.put(ctx, "account", account)
                        ImportPrefs.put(ctx, "uid", uid)
                        ImportPrefs.put(ctx, "cookie", cookie)
                        addLog("[房间] 票据已自动填：${t.summary()}")
                    }
                    probing = false
                }
            }) { Text(if (probing) "翻本机…" else "自动匹配票据", fontSize = 12.sp) }
            Spacer(Modifier.weight(1f))
            Text(if (uid.isBlank()) "uid 未填" else "uid 已有", fontSize = 9.sp,
                color = if (uid.isBlank()) DIM else ACC)
        }
        if (probeOut.isNotEmpty()) {
            Text(
                probeOut, fontSize = 9.sp, color = Color(0xFF9CCC65),
                fontFamily = FontFamily.Monospace, modifier = Modifier.heightIn(max = 150.dp)
            )
        }
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = account, onValueChange = { account = it; ImportPrefs.put(ctx, "account", it) },
            label = { Text("小号账号（可空）", fontSize = 10.sp) }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp)
        )
        OutlinedTextField(
            value = uid, onValueChange = { uid = it; ImportPrefs.put(ctx, "uid", it) },
            label = { Text("uid（数字，自动填，可空）", fontSize = 10.sp) }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        OutlinedTextField(
            value = cookie, onValueChange = { cookie = it; ImportPrefs.put(ctx, "cookie", it) },
            label = { Text("Cookie / 登录票据（导入器要就填）", fontSize = 10.sp) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 110.dp),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 10.sp)
        )
        Text("这些只在本机保存，用来喂给导入器，不会上传到任何地方。", fontSize = 9.sp, color = Color(0xFF607D8B))
    }

    if (hits.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("候选地址（点一个自动填）", fontSize = 10.sp, color = DIM)
        for (h in hits.take(6)) {
            val on = addr == h.addr
            Row(
                Modifier.fillMaxWidth().clickable {
                    addr = h.addr
                    ImportPrefs.put(ctx, "direct", h.addr)
                }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (on) "●" else "○", fontSize = 10.sp, color = if (on) ACC else DIM)
                Spacer(Modifier.width(5.dp))
                Column(Modifier.weight(1f)) {
                    Text(h.addr + (if (h.nearRoom) "  ★" else ""), fontSize = 10.sp,
                        color = if (on) Color(0xFFE3EAEC) else Color(0xFFB0BEC5), fontFamily = FontFamily.Monospace)
                    Text(h.from.substringAfterLast('/'), fontSize = 8.sp, color = DIM)
                }
            }
        }
    }

    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = addr, onValueChange = { addr = it; ImportPrefs.put(ctx, "direct", it) },
        label = { Text("直连地址（解析后自动填，可手改）", fontSize = 10.sp) }, singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp)
    )

    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(enabled = roomNo.isNotBlank(), onClick = {
            scope.launch {
                out = withContext(Dispatchers.IO) { RoomResolve.makeTask(doc, roomNo, serverNo, addr, account, uid) }
                addLog("[房间] " + out)
            }
        }) { Text("生成导入任务", fontSize = 12.sp) }
        OutlinedButton(onClick = {
            ImportPrefs.put(ctx, "host", addr.substringBeforeLast(':', ""))
            ImportPrefs.put(ctx, "port", addr.substringAfterLast(':', "25565"))
            addLog("[房间] 已把地址同步到「服务器」段")
        }) { Text("带到服务器段", fontSize = 11.sp) }
    }

    if (out.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(out, fontSize = 9.sp, color = Color(0xFF9CCC65), fontFamily = FontFamily.Monospace)
    }
    Spacer(Modifier.height(4.dp))
    Text(
        "为什么不直接连：网易房间走的是它自己的联机握手，第三方客户端拿房间号连不进去。\n" +
            "所以这条做的是两件事——把房间号换成客户端自己记录过的地址，再把命令交给现成导入器。\n" +
            "生成的任务包在 /storage/emulated/0/SoDecompiler/room/，导入器读 commands.txt 就能导。",
        fontSize = 9.sp, color = Color(0xFF607D8B)
    )
}

/** 存档段：直接把 .mcstructure 写进世界目录，游戏自己的结构方块去读。零辅助功能。 */
@Composable
private fun SaveSection(doc: StructureDoc, addLog: (String) -> Unit) {
    val ctx = LocalContext.current
    var worlds by remember { mutableStateOf(SaveInject.worlds()) }
    var picked by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("sode_" + doc.blocks.size) }
    var result by remember { mutableStateOf("") }

    Text("不开无障碍、不点屏幕、不渲染、不连服务器、不要 IP。", fontSize = 10.sp, color = DIM)
    Text("把结构写成 .mcstructure 放进存档的 structures/，游戏里结构方块自己导入。",
        fontSize = 10.sp, color = DIM)

    Spacer(Modifier.height(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("存档目录", fontSize = 10.sp, color = DIM)
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = { worlds = SaveInject.worlds(); result = "" },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
            Text("重新扫描", fontSize = 10.sp)
        }
    }
    if (worlds.isEmpty()) {
        Text("没找到存档。确认网易版装过、并且进过一次自己的世界（存档在 Android/data/com.netease.x19 下）。",
            fontSize = 9.sp, color = Color(0xFFFFAB91))
        Text("读不到就用「导出文件」那一段：结构 .nbt 存到手机里，再用文件管理器丢进 structures/。",
            fontSize = 9.sp, color = DIM)
    } else {
        for (w in worlds.take(8)) {
            val on = picked == w.dir.absolutePath
            Row(
                Modifier.fillMaxWidth().padding(vertical = 1.dp).clickable { picked = w.dir.absolutePath },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (on) "●" else "○", fontSize = 11.sp, color = if (on) ACC else DIM)
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(w.name, fontSize = 11.sp, color = if (on) Color(0xFFE3EAEC) else Color(0xFFB0BEC5))
                    Text(
                        (if (w.writable) "可写" else "只读") + " · 已有 ${w.structures} 个结构",
                        fontSize = 9.sp, color = if (w.writable) DIM else Color(0xFFFFAB91)
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = name, onValueChange = { name = it.filter { c -> c.isLetterOrDigit() || c == '_' || c == '-' } },
                label = { Text("结构名", fontSize = 10.sp) }, singleLine = true,
                modifier = Modifier.weight(1f),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp)
            )
            Spacer(Modifier.width(6.dp))
            Button(enabled = picked.isNotBlank(), onClick = {
                val w = worlds.firstOrNull { it.dir.absolutePath == picked }
                if (w == null) { result = "先选一个存档" } else {
                    result = SaveInject.inject(w.dir, doc, name)
                    addLog("[存档] " + result)
                }
            }) { Text("写入存档", fontSize = 12.sp) }
        }
        if (result.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(result, fontSize = 10.sp, color = if (result.startsWith("已写入")) ACC else Color(0xFFFF8A80),
                fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "房间是别人的（或者你是进别人的房）就不走这条：结构方块只能在自己的存档里用。\n" +
                "自己的房间：先退房 → 用这条写进去 → 游戏里摆结构方块 → 加载 → 导入 → 再开房。",
            fontSize = 9.sp, color = Color(0xFF607D8B)
        )
    }
}

@Composable
private fun NumField(value: String, onChange: (String) -> Unit, unit: String, widthDp: Int) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(it.filter { c -> c.isDigit() }) },
        modifier = Modifier.padding(horizontal = 3.dp).width(widthDp.dp).height(42.dp),
        singleLine = true, suffix = { Text(unit, fontSize = 8.sp) },
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 10.sp)
    )
}

private const val NPM_MIRROR = "https://registry.npmmirror.com"

/**
 * Termux 里的 apt / pkg 默认没有任何超时：源一卡、锁一占用，就永远停在那，
 * App 侧也只能干等 —— 这就是「一直在加载」。所以这里每条都套 timeout，
 * 并且把 DEBIAN_FRONTEND 设成 noninteractive，免得它在后台等一个没人回答的 y/n。
 */
private const val APT_ENV =
    "export DEBIAN_FRONTEND=noninteractive; mkdir -p \$PREFIX/tmp; export TMPDIR=\$PREFIX/tmp; "

/** 有 node 就返回 true；没有就装一次（带超时），装完再验一遍 */
private suspend fun ensureNode(ctx: Context, log: (String) -> Unit): Boolean {
    val has = sendTermux(ctx, "command -v node >/dev/null 2>&1 && node -v || echo NONE", 60)
    if (!has.contains("NONE")) {
        log("已有 node：" + has.lines().firstOrNull { it.contains("v") }?.trim().orEmpty())
        return true
    }
    log("Termux 里没有 node，开始装（apt 卡住会在 7 分钟内自己放弃，不用一直等）")
    val install = sendTermux(
        ctx,
        APT_ENV + "timeout 90 apt-get update -y >/dev/null 2>&1; " +
            "timeout 200 pkg install -y nodejs-lts || timeout 200 pkg install -y nodejs; " +
            "command -v node >/dev/null 2>&1 && node -v || echo NONE",
        520
    )
    log(install.takeLast(900))
    if (!install.contains("NONE")) return true
    log(
        "node 没装上。常见就三种：\n" +
            "· 源连不上 → 在 ZeroTermux 里执行 termux-change-repo 换一个源\n" +
            "· 上次安装被打断，锁没释放 → 重启一次 ZeroTermux 再试\n" +
            "· 存储满了 → df -h 看一眼"
    )
    return false
}

/** mineflayer 走国内镜像装，官方源在国内基本等于卡死 */
private suspend fun ensureDeps(ctx: Context, dir: String, log: (String) -> Unit): Boolean {
    val has = sendTermux(ctx, "cd $dir && [ -d node_modules/mineflayer ] && echo HAVE || echo NONE", 60)
    if (has.contains("HAVE")) return true
    log("安装 mineflayer（走 npmmirror 镜像，最多等 7 分钟）")
    val r = sendTermux(
        ctx,
        "cd $dir && timeout 400 npm i --registry=$NPM_MIRROR --no-audit --no-fund " +
            "mineflayer prismarine-item vec3 2>&1 | tail -n 12",
        460
    )
    log(r.takeLast(900))
    val ok = sendTermux(ctx, "cd $dir && [ -d node_modules/mineflayer ] && echo HAVE || echo NONE", 60)
    return ok.contains("HAVE")
}

private suspend fun sendTermux(ctx: Context, cmd: String, timeoutSec: Int = 60): String =
    withContext(Dispatchers.IO) { TermuxBridge.run(ctx, cmd, timeoutSec, visible = false) }

private fun gzipB64(s: String): String {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(s.toByteArray()) }
    return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
}

private object ImportPrefs {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("so_importer", Context.MODE_PRIVATE)
    fun get(ctx: Context, k: String, d: String): String = sp(ctx).getString(k, d) ?: d
    fun getInt(ctx: Context, k: String, d: Int): Int = sp(ctx).getInt(k, d)
    fun put(ctx: Context, k: String, v: String) = sp(ctx).edit().putString(k, v).apply()
    fun putInt(ctx: Context, k: String, v: Int) = sp(ctx).edit().putInt(k, v).apply()
}

private suspend fun startTest(ctx: Context, cfg: McImporter.Config, log: (String) -> Unit) {
    val ping = sendTermux(ctx, "echo __SODEC_PONG__", 40)
    if (!ping.contains("__SODEC_PONG__")) {
        log("Termux 通道不通，先点上面「一键修复」再试")
        if (TermuxBridge.needsExternalApps(ping)) {
            TermuxBridge.copyFixLine(ctx); TermuxBridge.openTermux(ctx)
            log(TermuxBridge.FIX_LINE)
        } else log(ping.lines().filter { it.isNotBlank() }.take(4).joinToString("\n"))
        return
    }
    log("① 写测试脚本")
    val script = McImporter.botScript(cfg.copy(mode = "test"), "blocks.txt", "plan.txt")
    val b64 = Base64.encodeToString(script.toByteArray(), Base64.NO_WRAP)
    sendTermux(ctx, "mkdir -p ~/sodecomp")
    log(sendTermux(ctx, "cd ~/sodecomp && printf '%s' '$b64' | base64 -d > test.js && wc -l test.js").take(200))

    log("② 检查 node + mineflayer")
    if (!ensureNode(ctx, log)) { log("停：node 没装好"); return }
    if (!ensureDeps(ctx, "~/sodecomp", log)) { log("停：mineflayer 没装上"); return }

    log("③ 后台启动（日志写 bot.log）")
    sendTermux(ctx, "cd ~/sodecomp && rm -f ctl bot.log && (nohup node test.js > bot.log 2>&1 &) ; sleep 4 ; tail -n 25 bot.log")
    log(sendTermux(ctx, "cd ~/sodecomp && tail -n 25 bot.log 2>/dev/null || echo 无日志"))
}

private suspend fun pushGz(
    ctx: Context, dir: String, target: String, b64: String, tag: String, log: (String) -> Unit
) {
    log("  传输 $target（${b64.length / 1024} KB）")
    sendTermux(ctx, "cd $dir && rm -f $tag.part* ${tag}_tmp && echo CLEAN")
    val chunk = 90_000
    var idx = 0
    var off = 0
    while (off < b64.length) {
        val end = minOf(off + chunk, b64.length)
        val part = b64.substring(off, end)
        idx++
        val name = tag + ".part" + idx.toString().padStart(3, '0')
        val r = sendTermux(ctx, "cd $dir && printf '%s' '$part' > $name && echo $name", 90)
        if (r.contains("Permission") || r.contains("No such")) {
            log("  传输失败：${r.take(200)}")
            return
        }
        off = end
    }
    val r = sendTermux(ctx, "cd $dir && cat $tag.part* | base64 -d | gunzip > $target && ls -l $target", 150)
    log("  合并结果：" + r.takeLast(200).trim())
}

private suspend fun runImport(
    ctx: Context,
    doc: StructureDoc,
    cfg: McImporter.Config,
    log: (String) -> Unit
) {
    val dir = "~/sodecomp"
    log("⓪ 自检 Termux 通道")
    val ping = sendTermux(ctx, "echo __SODEC_PONG__", 40)
    if (!ping.contains("__SODEC_PONG__")) {
        if (TermuxBridge.needsExternalApps(ping)) {
            TermuxBridge.copyFixLine(ctx)
            log("通道没打开：ZeroTermux 没允许外部 App 调用。修复命令已复制，去 ZeroTermux 粘贴回车一次：")
            log(TermuxBridge.FIX_LINE)
            TermuxBridge.openTermux(ctx)
        } else {
            log("通道不通，先处理这一条再导入：")
            log(ping.lines().filter { it.isNotBlank() }.take(5).joinToString("\n"))
        }
        return
    }
    log("通道正常")
    val rep = StructureCheck.of(doc, cfg)
    log("体检：" + rep.head)
    if (rep.level == StructureCheck.BAD) {
        rep.lines.forEach { log("  " + it) }
        log("停：这个体量不适合用机器人逐条发命令，改用「存档」那条写 .mcstructure。")
        return
    }
    log("① 准备目录")
    log(sendTermux(ctx, "mkdir -p $dir && echo READY").take(400))

    log("② 检查 node")
    if (!ensureNode(ctx, log)) { log("停在这里：node 没装好，后面都跑不了"); return }

    if (cfg.mode == "place") {
        log("③ 打包方块数据（物理放置模式）")
        val b64 = McImporter.binaryB64(doc, cfg)
        log("共 ${doc.blocks.size} 个方块，压缩后 ${b64.length / 1024} KB")
        if (doc.blocks.size > 20000) {
            log("提示：物理放置是逐块飞过去放的，${doc.blocks.size} 块会跑很久，建议只导小结构。")
        }
        pushGz(ctx, dir, "blocks.bin", b64, "blocks", log)

        val palText = doc.palette.joinToString("\n") { n ->
            if (n.contains(":")) n else "minecraft:" + n
        }
        pushGz(ctx, dir, "palette.txt", gzipB64(palText), "palette", log)
    } else {
        log("③ 生成命令计划")
        val plan = McImporter.plan(doc, cfg)
        log("共 ${plan.lines.size} 条指令，覆盖 ${plan.covered}/${plan.total} 方块")
        if (plan.lines.size > 40000) {
            log("警告：命令太多（>4 万条），服务器很可能判定刷屏把你踢掉。建议改用结构包 /place template。")
        }
        val planText = plan.lines.joinToString("\n")
        pushGz(ctx, dir, "plan.txt", gzipB64(planText), "plan", log)
    }

    log("④ 写机器人脚本")
    val script = McImporter.botScript(cfg, "blocks.txt", "plan.txt")
    val sb64 = Base64.encodeToString(script.toByteArray(), Base64.NO_WRAP)
    val chunk = 90_000
    sendTermux(ctx, "cd $dir && rm -f import.part* && echo OK")
    var so = 0
    var si = 0
    while (so < sb64.length) {
        val end = minOf(so + chunk, sb64.length)
        si++
        val name = "import.part" + si.toString().padStart(3, '0')
        sendTermux(ctx, "cd $dir && printf '%s' '${sb64.substring(so, end)}' > $name && echo $name", 90)
        so = end
    }
    log(sendTermux(ctx, "cd $dir && cat import.part* | base64 -d > import.js && wc -l import.js", 60).take(400))

    log("⑥ 安装 mineflayer（首次较慢）")
    if (!ensureDeps(ctx, dir, log)) { log("停在这里：mineflayer 没装上"); return }

    log("⑦ 启动机器人")
    val run = sendTermux(ctx, "cd $dir && node import.js", 1800)
    log(run.takeLast(3000))
    log("⑧ 结束")
}

/** 从 Compose 的 Context 里挖出 Activity，用来申请 RUN_COMMAND 权限 */
private fun Context.findActivity(): android.app.Activity? {
    var c: Context? = this
    while (c is android.content.ContextWrapper) {
        if (c is android.app.Activity) return c
        c = c.baseContext
    }
    return c as? android.app.Activity
}

/**
 * 导入的第一步永远是这条：Termux 通道通不通。
 * 以前这条不通，后面 20 多步全在报同一个错、日志刷屏，人也不知道怎么办。
 * 现在一行状态 + 一个「修复」：缺权限就顺手申请，缺属性就复制命令并跳到 ZeroTermux。
 */
@Composable
private fun TermuxStrip() {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val status = remember(tick) { TermuxBridge.statusText(ctx) }
    val ok = status.startsWith("已连接")
    var hint by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "● " else "○ ", fontSize = 9.sp, color = if (ok) ACC else Color(0xFFFFAB91))
        Text(
            if (ok) "Termux 通道就绪 · 机器人可直连" else status,
            fontSize = 9.sp, color = if (ok) DIM else Color(0xFFFFAB91)
        )
        Spacer(Modifier.weight(1f))
        if (!ok) {
            Text(
                "一键修复", fontSize = 9.sp, color = ACC,
                modifier = Modifier.clickable {
                    if (!TermuxBridge.isPermissionGranted(ctx)) {
                        runCatching { ctx.findActivity()?.requestPermissions(arrayOf(TermuxBridge.PERMISSION), 0x5E01) }
                    }
                    val copied = TermuxBridge.copyFixLine(ctx)
                    val opened = TermuxBridge.openTermux(ctx)
                    hint = when {
                        copied && opened -> "修复命令已复制，去 ZeroTermux 粘贴回车（只需一次）"
                        copied -> "修复命令已复制，手动打开 ZeroTermux 粘贴回车"
                        else -> "复制失败，手动执行：" + TermuxBridge.FIX_LINE
                    }
                    tick++
                }
            )
        }
    }
    if (hint.isNotEmpty()) {
        Text(hint, fontSize = 8.sp, color = Color(0xFF9CCC65), fontFamily = FontFamily.Monospace)
    }
}
