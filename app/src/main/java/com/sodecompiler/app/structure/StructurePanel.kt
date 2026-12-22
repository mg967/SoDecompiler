package com.sodecompiler.app.structure

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import com.sodecompiler.app.floatwin.FloatingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 「结构」标签页：把 .structure / .mcstructure / .schematic 还原成可视 3D 体素图，
 * 并列出方块实体（命令方块命令、箱子物品等）。
 *
 * 两个关键设计：
 * 1. 确认状态以 doc.openSeq 为 key，而不是 doc 本身——data class 的内容相等会让
 *    「重新打开同一个文件」复用旧状态，表现为一直卡在“待确认”。
 * 2. 视图状态（是否已确认、视角、缩放）放在 [StructureViewState] 里，由 MainActivity
 *    持有，所以切到别的标签页再切回来不会丢、也不用重新确认。
 */
@Stable
class StructureViewState {
    var seq by mutableStateOf(-1)
    var confirmed by mutableStateOf(false)
    var asking by mutableStateOf(false)
    var iso by mutableStateOf(true)
    var zoom by mutableStateOf(1f)
    var yaw by mutableStateOf(-42f)
    var pitch by mutableStateOf(34f)
    var panX by mutableStateOf(0f)
    var panY by mutableStateOf(0f)
    var scene by mutableStateOf<VoxelScene?>(null)
    var sceneSeq by mutableStateOf(-1)

    fun resetView() {
        zoom = 1f; yaw = -42f; pitch = 34f; panX = 0f; panY = 0f
    }
}

@Composable
fun StructurePanel(
    doc: StructureDoc?,
    onOpenFile: () -> Unit,
    modifier: Modifier = Modifier,
    viewState: StructureViewState = remember { StructureViewState() }
) {
    val seq = doc?.openSeq ?: -1
    val needConfirm = doc != null && doc.count > 2000

    // 只在「换了文件」时重置；同一文件切走再切回来保持已确认状态与视角
    LaunchedEffect(seq) {
        if (viewState.seq != seq) {
            viewState.seq = seq
            viewState.confirmed = doc != null && !needConfirm
            viewState.asking = doc != null && needConfirm
            viewState.resetView()
        }
    }

    // 2D 俯视图才需要位图；3D 是实时画的
    var bitmap by remember(seq) { mutableStateOf<Bitmap?>(null) }
    var building by remember(seq) { mutableStateOf(false) }

    // 3D 网格（所有可见面），后台构建一次
    val scene = viewState.scene
    LaunchedEffect(seq, viewState.confirmed) {
        if (doc != null && viewState.confirmed && viewState.sceneSeq != seq) {
            building = true
            val s = withContext(Dispatchers.Default) { VoxelScene(doc) }
            viewState.scene = s
            viewState.sceneSeq = seq
            building = false
        }
    }
    LaunchedEffect(seq, viewState.confirmed, viewState.iso) {
        bitmap = null
        if (doc != null && viewState.confirmed && !viewState.iso) {
            building = true
            bitmap = withContext(Dispatchers.Default) { StructureRender.topBitmap(doc) }
            building = false
        }
    }

    if (viewState.asking && doc != null) {
        var input by remember(seq) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { viewState.asking = false },
            title = { Text("这个结构有点大") },
            text = {
                Column {
                    Text(
                        "共 ${doc.count} 个方块（超过 2000），建立 3D 网格会占用较多内存，方块特别多时可能卡顿。",
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("确认继续请输入「确认」：", fontSize = 12.sp, color = Color(0xFFFFD54F))
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        singleLine = true,
                        placeholder = { Text("在这里输入 确认") }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = input.trim() == "确认",
                    onClick = { viewState.confirmed = true; viewState.asking = false }
                ) { Text("开始还原") }
            },
            dismissButton = {
                TextButton(onClick = { viewState.asking = false; viewState.confirmed = false }) { Text("取消") }
            }
        )
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        // 标题栏
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("📦 结构还原", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
            Spacer(Modifier.width(8.dp))
            Text(
                doc?.let { "${it.edition} · ${it.fileName}" } ?: "未打开结构文件",
                fontSize = 11.sp, color = Color(0xFF80CBC4), maxLines = 1, modifier = Modifier.weight(1f)
            )
            if (doc != null && viewState.confirmed) {
                TextButton(onClick = { viewState.iso = !viewState.iso }) {
                    Text(if (viewState.iso) "俯视" else "立体", fontSize = 11.sp)
                }
            }
            OutlinedButton(onClick = onOpenFile) { Text("打开结构", fontSize = 11.sp) }
        }

        if (doc == null) {
            Text(
                "支持四种结构文件：\n" +
                    "· .structure —— Java 版原版结构（gzip + 大端 NBT）\n" +
                    "· .mcstructure —— 基岩版（小端 NBT）\n" +
                    "· .schematic / .schem —— WorldEdit / MCEdit（数字 ID）\n\n" +
                    "打开后可切成 3D 立体视图：上下拖动调俯仰、左右拖动转方向、双指缩放；" +
                    "命令方块的命令、箱子里的物品也会一并列出。",
                Modifier.padding(16.dp), fontSize = 12.sp, color = Color(0xFF90A4AE)
            )
            return@Column
        }

        // 概要
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("尺寸 ${doc.sx}×${doc.sy}×${doc.sz}", fontSize = 11.sp, color = Color(0xFFB0BEC5))
            Spacer(Modifier.width(10.dp))
            Text("方块 ${doc.count}", fontSize = 11.sp, color = Color(0xFFB0BEC5))
            Spacer(Modifier.width(10.dp))
            Text("类型 ${doc.palette.size}", fontSize = 11.sp, color = Color(0xFFB0BEC5))
            if (doc.entities.isNotEmpty()) {
                Spacer(Modifier.width(10.dp))
                Text("实体 ${doc.entities.size}", fontSize = 11.sp, color = Color(0xFFFFB74D))
            }
        }

        // 打开新文件（大按钮，随时可换图）
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onOpenFile, modifier = Modifier.weight(1f)) {
                Text("打开另一个结构文件", fontSize = 12.sp)
            }
            if (viewState.confirmed) {
                OutlinedButton(onClick = { viewState.resetView() }) {
                    Text("重置视角", fontSize = 12.sp)
                }
            }
        }

        // 悬浮窗常驻入口（不依赖导入器面板是否折叠）
        val ctx = LocalContext.current
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 0.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp),
                onClick = {
                    if (!Settings.canDrawOverlays(ctx)) {
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + ctx.packageName)
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } else {
                        val i = Intent(ctx, FloatingService::class.java)
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                            ctx.startForegroundService(i)
                        else ctx.startService(i)
                    }
                }
            ) { Text("悬浮窗：物品 ID / 指令查询", fontSize = 11.sp) }
        }

        if (!viewState.confirmed) {
            Box(
                Modifier.fillMaxWidth().height(180.dp).padding(8.dp)
                    .background(Color(0xFF141A1F), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("这个结构有 ${doc.count} 个方块，需要确认后才渲染", fontSize = 12.sp, color = Color(0xFFFFD54F))
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { viewState.asking = true }) { Text("输入「确认」并还原") }
                }
            }
        } else {
            // 画布（固定高度，整页仍可上下滑动）
            val s = viewState.scene
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(320.dp)
                    .padding(horizontal = 8.dp)
                    .background(Color(0xFF0A0E11), RoundedCornerShape(8.dp))
                    .pointerInput(seq) {
                        detectTransformGestures { _, panChange, gestureZoom, _ ->
                            if (viewState.iso) {
                                viewState.yaw -= panChange.x * 0.45f
                                viewState.pitch = (viewState.pitch - panChange.y * 0.4f).coerceIn(-88f, 88f)
                            } else {
                                viewState.panX += panChange.x
                                viewState.panY += panChange.y
                            }
                            if (gestureZoom != 1f) {
                                viewState.zoom = (viewState.zoom * gestureZoom).coerceIn(0.0001f, 10000f)
                            }
                        }
                    }
            ) {
                if (viewState.iso) {
                    Canvas(Modifier.fillMaxSize()) {
                        val sc = s ?: return@Canvas
                        drawIntoCanvas { c ->
                            sc.draw(
                                c.nativeCanvas, viewState.yaw, viewState.pitch, viewState.zoom,
                                size.width, size.height, 0xFF0A0E11.toInt()
                            )
                        }
                    }
                    if (s == null) {
                        Text(
                            if (building) "正在建立 3D 网格…" else "准备中…",
                            Modifier.align(Alignment.Center), fontSize = 12.sp, color = Color(0xFF78909C)
                        )
                    }
                } else {
                    val bmp = bitmap
                    if (bmp == null) {
                        Text(
                            if (building) "正在生成俯视图…" else "视图为空",
                            Modifier.align(Alignment.Center), fontSize = 12.sp, color = Color(0xFF78909C)
                        )
                    } else {
                        val img = remember(bmp) { bmp.asImageBitmap() }
                        Canvas(Modifier.fillMaxSize()) {
                            val fit = min(size.width / doc.sx, size.height / doc.sz)
                            val cw = doc.sx * fit * viewState.zoom
                            val ch = doc.sz * fit * viewState.zoom
                            val left = (size.width - cw) / 2f + viewState.panX
                            val top = (size.height - ch) / 2f + viewState.panY
                            val wI = cw.roundToInt().coerceIn(1, 24000)
                            val hI = ch.roundToInt().coerceIn(1, 24000)
                            drawImage(
                                image = img,
                                dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                                dstSize = IntSize(wI, hI),
                                filterQuality = FilterQuality.None
                            )
                        }
                    }
                }
            }

            // 缩放
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("缩小", fontSize = 10.sp, color = Color(0xFF78909C))
                Slider(
                    value = log10(viewState.zoom).coerceIn(-4f, 4f),
                    onValueChange = { viewState.zoom = 10f.pow(it).coerceIn(0.0001f, 10000f) },
                    valueRange = -4f..4f,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                )
                Text("放大", fontSize = 10.sp, color = Color(0xFF78909C))
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "缩放 ×${fmtZoom(viewState.zoom)}",
                    fontSize = 11.sp, color = Color(0xFFFFD54F), fontFamily = FontFamily.Monospace
                )
                Text(
                    if (doc.count <= 500) "纹理" else "色块",
                    fontSize = 11.sp, color = Color(0xFF9CCC65)
                )
                Text(
                    if (viewState.iso)
                // 角度按 -180..180 归一化再显示：以前累计到 190°、-320° 这种，看着像坏了
                "立体 ${normDeg(viewState.yaw)}° / 俯仰 ${viewState.pitch.roundToInt()}°" +
                    if (viewState.pitch < 0f) "（从下往上）" else ""
            else "俯视",
                    // 小结构贴纹理，大结构只画色块

                    fontSize = 10.sp, color = Color(0xFF80CBC4)
                )
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = { viewState.zoom = (viewState.zoom - viewState.zoom * 0.3f).coerceIn(0.0001f, 10000f) },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("－", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { viewState.zoom = (viewState.zoom + viewState.zoom * 0.3f).coerceIn(0.0001f, 10000f) },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("＋", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { viewState.resetView() },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("适配", fontSize = 11.sp) }
            }
            Text(
                if (viewState.iso) "单指拖动：上下俯仰（可拖到负角从下往上、看最底盘）、左右 360° 转 · 双指缩放"
                else "单指拖动平移 · 双指缩放",
                Modifier.padding(horizontal = 12.dp, vertical = 2.dp), fontSize = 10.sp, color = Color(0xFF607D8B)
            )
        }

        // 主要方块类型
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text("主要方块类型", fontSize = 10.sp, color = Color(0xFF78909C))
            Spacer(Modifier.height(4.dp))
            val top = remember(seq) { doc.typeCountMap().entries.sortedByDescending { it.value }.take(12) }
            top.forEach { (state, n) ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 1.dp)) {
                    Box(Modifier.size(10.dp).background(Color(doc.paletteColor(state)), RoundedCornerShape(2.dp)))
                    Spacer(Modifier.width(6.dp))
                    Text("${doc.shortName(state)}  ×$n", fontSize = 10.sp, color = Color(0xFFB0BEC5), maxLines = 1)
                }
            }
        }

        // 方块实体：命令方块命令 / 箱子物品 / 告示牌文字
        if (doc.entities.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text(
                    "方块实体 ${doc.entities.size} 个（命令方块命令、容器物品等）",
                    fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFB74D)
                )
                Spacer(Modifier.height(4.dp))
                doc.entities.take(120).forEach { e -> EntityCard(e) }
                if (doc.entities.size > 120) {
                    Text("…还有 ${doc.entities.size - 120} 个未显示", fontSize = 10.sp, color = Color(0xFF78909C))
                }
            }
        }
        // 指令编辑：3D 命令方块（内嵌，右上角可切全屏）
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            CommandEditSection(doc)
        }

        // 导入到服务器（虚拟玩家机器人）—— 默认收起，要用再点开
        var importOpen by remember(seq) { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            OutlinedButton(
                onClick = { importOpen = !importOpen },
                modifier = Modifier.fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp)
            ) {
                Text(
                    if (importOpen) "使用 ▾ 导入器（测试中，问题较多）"
                    else "使用 ▸ 导入器（测试中，问题较多）",
                    fontSize = 11.sp
                )
            }
            if (importOpen) ImportCard(doc, viewState)
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun EntityCard(e: StructureDoc.StructureEntity) {
    val cmd = e.props["Command"] ?: e.props["command"]
    val text1 = e.props["Text1"]
    val custom = e.props["CustomName"]
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .background(Color(0xFF141A1F), RoundedCornerShape(6.dp))
            .padding(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(e.type.removePrefix("minecraft:"), fontSize = 11.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(6.dp))
            Text("(${e.x}, ${e.y}, ${e.z})", fontSize = 10.sp, color = Color(0xFF78909C), fontFamily = FontFamily.Monospace)
        }
        for ((k, v) in e.props) {
            if (k == "Command" || k == "command" || k == "Text1" || k == "CustomName") continue
            if (v.isBlank()) continue
            if (k == "Items" || k == "items") {
                Text("物品: $v", fontSize = 10.sp, color = Color(0xFFA5D6A7))
            } else {
                Text("$k: $v", fontSize = 10.sp, color = Color(0xFFB0BEC5))
            }
        }
        cmd?.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(3.dp))
            Text(it, fontSize = 11.sp, color = Color(0xFFFFD54F), fontFamily = FontFamily.Monospace)
        }
        if (cmd == null || cmd.isBlank()) {
            text1?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(3.dp))
                Text("Text1: $it", fontSize = 11.sp, color = Color(0xFFFFD54F))
            }
        }
        custom?.takeIf { it.isNotBlank() }?.let {
            Text("名称: ${it.removePrefix("\"{\"text\":\"").trimEnd('"', '}')}", fontSize = 10.sp, color = Color(0xFF90CAF9))
        }
    }
}

private fun fmtZoom(z: Float): String = when {
    z >= 1000 -> "%.0f".format(z)
    z >= 10 -> "%.1f".format(z)
    z >= 1 -> "%.2f".format(z)
    else -> "%.4f".format(z)
}

/** 把任意累计角压回 -180..180，只影响显示 */
private fun normDeg(v: Float): Int {
    var a = v % 360f
    if (a > 180f) a -= 360f
    if (a <= -180f) a += 360f
    return a.roundToInt()
}
