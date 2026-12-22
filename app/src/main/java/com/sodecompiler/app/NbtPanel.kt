package com.sodecompiler.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.launch
import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtFile
import com.sodecompiler.app.nbt.NbtTag

/** A flattened row of the NBT tree (Compound entries + List elements). */
private data class NbtRow(
    val key: String,
    val tag: NbtTag,
    val depth: Int,
    val path: String,
    val parent: NbtTag?,
    val parentKey: String
)

/** NBT editor panel：Java / Bedrock tree editor with help page and .txt export. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NbtPanel(
    doc: NbtDoc?,
    fileName: String,
    onDocLoaded: (NbtDoc, String) -> Unit,
    onDocChange: (NbtDoc) -> Unit,
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember(doc) { mutableStateOf(if (doc != null) setOf("/") else emptySet()) }
    var nbtError by remember { mutableStateOf<String?>(null) }
    var validating by remember { mutableStateOf(false) }
    var version by remember { mutableStateOf(0) } // bump to recompose after mutation
    var editing by remember { mutableStateOf<NbtRow?>(null) }
    var showHelp by remember { mutableStateOf(false) }

    if (showHelp) {
        NbtHelpDialog(doc, onDismiss = { showHelp = false })
    }

    val pickLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri: android.net.Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        validating = true
        nbtError = null
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var parsed: NbtDoc? = null
            var name = "file.nbt"
            try {
                val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                name = uri.lastPathSegment ?: "file.nbt"
                if (raw != null) parsed = NbtFile.parse(raw)
            } catch (t: Throwable) {
                parsed = null
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                validating = false
                if (parsed != null) {
                    val d = parsed.copy(fileName = name)
                    onDocLoaded(d, name)
                    val compText = when (d.compression) {
                        NbtDoc.Compression.GZIP -> "gzip 压缩"
                        NbtDoc.Compression.ZLIB -> "zlib 压缩"
                        NbtDoc.Compression.NONE -> "未压缩"
                    }
                    android.widget.Toast.makeText(
                        ctx,
                        "✓ NBT 校验通过：${d.edition} · ${if (d.varintStrings) "网络 NBT" else "标准 NBT"} · " +
                            "$compText · ${countTags(d.root)} 个标签",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } else {
                    nbtError = "该文件不是 NBT 文件，打开失败，请选择正确的文件"
                    android.widget.Toast.makeText(ctx, "该文件不是 NBT 文件，打开失败，请选择正确的文件", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    if (doc == null) {
        Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("NBT 修改器", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
            if (nbtError != null) {
                Text(
                    "✗ $nbtError",
                    fontSize = 13.sp, color = Color(0xFFFF8A80),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF3A1A1A), RoundedCornerShape(8.dp))
                        .padding(12.dp)
                )
            }
            if (validating) {
                Text("正在校验文件是否为 NBT…", fontSize = 12.sp, color = Color(0xFF80CBC4))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "支持 Java 版（大端 / gzip）与基岩版（小端 / 网络 NBT）存档、物品、结构文件。\n" +
                    "打开 .dat / .nbt / .mcstructure 文件后，在这里以树状结构查看并修改每个属性。",
                fontSize = 12.sp, color = Color(0xFFB0BEC5)
            )
            Button(
                onClick = { pickLauncher.launch(arrayOf("*/*")) },
                enabled = !validating,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00695C))
            ) {
                Icon(Icons.Filled.FolderOpen, null)
                Spacer(Modifier.width(6.dp))
                Text(if (nbtError != null) "重新选择文件" else "打开 NBT 文件")
            }
            Text(
                "打开后会先校验文件头：真正的 NBT 才进入图形化树视图，其它文件会提示打开失败",
                fontSize = 11.sp, color = Color(0xFF90A4AE)
            )
        }
        return
    }

    val rows = remember(doc, expanded, version) { flatten(doc.root, expanded) }

    val saveLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: android.net.Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val out = NbtFile.encode(doc)
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(out) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "已保存 NBT（${NbtTag.shortName(doc.root.type)} 根，${out.size} 字节）", android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "保存失败: ${t.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    val txtLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: android.net.Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val text = NbtFile.toText(doc)
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "已导出 ${text.length} 字符的 TXT", android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "导出失败: ${t.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    Column(modifier) {
        // ---- header: edition + red exclamation + actions ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 重新打开一个新的 NBT 文件（会替换当前文档，同样走 NBT 校验）
            IconButton(
                onClick = { pickLauncher.launch(arrayOf("*/*")) },
                enabled = !validating,
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    Icons.Filled.FolderOpen,
                    contentDescription = "重新打开新的 NBT 文件",
                    tint = Color(0xFF80CBC4)
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    fileName.ifEmpty { "未命名.nbt" },
                    fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White,
                    maxLines = 1
                )
                Text(
                    "${doc.edition} · ${if (doc.varintStrings) "网络 NBT" else "标准 NBT"} · " +
                        when (doc.compression) {
                            NbtDoc.Compression.GZIP -> "gzip"
                            NbtDoc.Compression.ZLIB -> "zlib"
                            NbtDoc.Compression.NONE -> "未压缩"
                        },
                    fontSize = 11.sp, color = Color(0xFF80CBC4)
                )
            }
            // 红色感叹号（中等大小 40dp）→ 属性说明页
            Box(
                Modifier
                    .size(40.dp)
                    .background(Color(0xFFD32F2F), CircleShape)
                    .clickable { showHelp = true },
                contentAlignment = Alignment.Center
            ) {
                Text("!", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = {
                onDocChange(doc.copy(littleEndian = !doc.littleEndian, varintStrings = false))
            }) {
                Icon(
                    if (doc.littleEndian) Icons.Filled.PhoneAndroid else Icons.Filled.Computer,
                    contentDescription = "切换 Java/基岩",
                    tint = Color(0xFF80CBC4)
                )
            }
            IconButton(onClick = {
                saveLauncher.launch(fileName.ifEmpty { "modified.nbt" })
            }) {
                Icon(Icons.Filled.Save, contentDescription = "保存", tint = Color(0xFF66BB6A))
            }
            IconButton(onClick = {
                val base = fileName.substringBeforeLast('.')
                txtLauncher.launch("${base.ifEmpty { "nbt" }}.txt")
            }) {
                Icon(Icons.Filled.Description, contentDescription = "导出 TXT", tint = Color(0xFFFFD54F))
            }
        }
        Text(
            "模式：${doc.edition}（点 ${if (doc.littleEndian) "手机" else "电脑"} 图标切换）· 保存会严格按当前格式写回",
            Modifier.padding(horizontal = 12.dp),
            fontSize = 11.sp, color = Color(0xFF90A4AE)
        )
        HorizontalDivider(color = Color(0xFF263238))
        LazyColumn(Modifier.weight(1f)) {
            items(rows, key = { it.path }) { row ->
                NbtRowItem(
                    row = row,
                    expanded = expanded.contains(row.path),
                    onToggle = {
                        expanded = if (expanded.contains(row.path)) expanded - row.path else expanded + row.path
                    },
                    onClick = {
                        if (NbtTag.isContainer(row.tag.type)) {
                            expanded = if (expanded.contains(row.path)) expanded - row.path else expanded + row.path
                        } else {
                            editing = row
                        }
                    }
                )
            }
            item { Spacer(Modifier.height(80.dp)) }
        }
    }

    editing?.let { row ->
        NbtEditDialog(
            row = row,
            onDismiss = { editing = null },
            onApply = { newText ->
                applyEdit(row, newText)
                version++
                editing = null
                onDocChange(doc.copy())
            },
            onDelete = {
                deleteRow(row)
                version++
                editing = null
                onDocChange(doc.copy())
            }
        )
    }
}

// ------------------------------------------------------------------ tree flatten

/** 结构文件动辄几十万标签：展平必须有硬上限，否则直接 OOM 崩溃 */
private const val MAX_ROWS = 20000

private fun flatten(root: NbtTag, expanded: Set<String>): List<NbtRow> {
    val out = ArrayList<NbtRow>()
    fun walk(key: String, tag: NbtTag, depth: Int, path: String, parent: NbtTag?, parentKey: String) {
        if (out.size >= MAX_ROWS) return
        out.add(NbtRow(key, tag, depth, path, parent, parentKey))
        if (!expanded.contains(path)) return
        when (tag) {
            is NbtTag.CompoundTag -> tag.entries.forEach { (k, v) ->
                walk(k, v, depth + 1, "$path/$k", tag, k)
            }
            is NbtTag.ListTag -> tag.items.forEachIndexed { i, v ->
                walk("#$i", v, depth + 1, "$path[$i]", tag, i.toString())
            }
            else -> {}
        }
    }
    walk("(根)", root, 0, "/", null, "")
    return out
}

private fun applyEdit(row: NbtRow, text: String) {
    when (val t = row.tag) {
        is NbtTag.StringTag -> t.v = text
        is NbtTag.ByteTag -> t.v = text.trim().toIntOrNull()?.coerceIn(-128, 127) ?: t.v
        is NbtTag.ShortTag -> t.v = text.trim().toIntOrNull()?.coerceIn(-32768, 32767) ?: t.v
        is NbtTag.IntTag -> t.v = text.trim().toIntOrNull() ?: t.v
        is NbtTag.LongTag -> t.v = text.trim().toLongOrNull() ?: t.v
        is NbtTag.FloatTag -> t.v = text.trim().toFloatOrNull() ?: t.v
        is NbtTag.DoubleTag -> t.v = text.trim().toDoubleOrNull() ?: t.v
        is NbtTag.ByteArrayTag -> {
            val parts = text.split(',', ' ', '\n').mapNotNull { it.trim().toIntOrNull() }
            if (parts.isNotEmpty()) t.v = parts.map { it.toByte() }.toByteArray()
        }
        is NbtTag.IntArrayTag -> {
            val parts = text.split(',', ' ', '\n').mapNotNull { it.trim().toIntOrNull() }
            if (parts.isNotEmpty()) t.v = parts.toIntArray()
        }
        is NbtTag.LongArrayTag -> {
            val parts = text.split(',', ' ', '\n').mapNotNull { it.trim().toLongOrNull() }
            if (parts.isNotEmpty()) t.v = parts.toLongArray()
        }
        else -> {}
    }
}

private fun deleteRow(row: NbtRow) {
    when (val p = row.parent) {
        is NbtTag.CompoundTag -> p.entries.remove(row.parentKey)
        is NbtTag.ListTag -> {
            val idx = row.parentKey.toIntOrNull() ?: return
            if (idx in p.items.indices) p.items.removeAt(idx)
        }
        else -> {}
    }
}

// ------------------------------------------------------------------ row render

@Composable
private fun NbtRowItem(
    row: NbtRow,
    expanded: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit
) {
    val container = NbtTag.isContainer(row.tag.type)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = (6 + row.depth * 14).dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (container) {
            Icon(
                if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = Color(0xFF80CBC4),
                modifier = Modifier.size(18.dp)
            )
        } else {
            Spacer(Modifier.width(18.dp))
        }
        Text(
            typeBadge(row.tag.type),
            fontSize = 10.sp,
            color = typeColor(row.tag.type),
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(62.dp)
        )
        Text(
            row.key,
            fontSize = 12.sp,
            color = if (row.depth == 0) Color(0xFFFFD54F) else Color(0xFFE0E0E0),
            fontWeight = if (row.depth == 0) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        if (!container) {
            Text(
                valuePreview(row.tag),
                fontSize = 11.sp,
                color = Color(0xFF9CCC65),
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                modifier = Modifier.weight(1.4f)
            )
        } else {
            Text(
                when (val t = row.tag) {
                    is NbtTag.CompoundTag -> "{${t.entries.size}}"
                    is NbtTag.ListTag -> "[${t.items.size}] ${NbtTag.shortName(t.itemType)}"
                    else -> ""
                },
                fontSize = 11.sp, color = Color(0xFF90A4AE)
            )
        }
    }
}

private fun typeBadge(type: Int) = when (type) {
    1 -> "Byte"; 2 -> "Short"; 3 -> "Int"; 4 -> "Long"; 5 -> "Float"
    6 -> "Double"; 7 -> "Byte[]"; 8 -> "String"; 9 -> "List"
    10 -> "Compound"; 11 -> "Int[]"; 12 -> "Long[]"; else -> "?"
}

private fun typeColor(type: Int) = when (type) {
    1, 2, 3, 4 -> Color(0xFFCE93D8)
    5, 6 -> Color(0xFFFFAB91)
    7, 11, 12 -> Color(0xFFEF9A9A)
    8 -> Color(0xFFA5D6A7)
    9 -> Color(0xFF90CAF9)
    10 -> Color(0xFFFFD54F)
    else -> Color(0xFFB0BEC5)
}

private fun valuePreview(tag: NbtTag): String = when (tag) {
    is NbtTag.StringTag -> "\"${tag.v.take(80)}\""
    is NbtTag.ByteTag -> "${tag.v}b"
    is NbtTag.ShortTag -> "${tag.v}s"
    is NbtTag.IntTag -> tag.v.toString()
    is NbtTag.LongTag -> "${tag.v}L"
    is NbtTag.FloatTag -> "${tag.v}f"
    is NbtTag.DoubleTag -> "${tag.v}d"
    is NbtTag.ByteArrayTag -> "[${tag.v.size}] " + tag.v.take(12).joinToString(",")
    is NbtTag.IntArrayTag -> "[${tag.v.size}] " + tag.v.take(8).joinToString(",")
    is NbtTag.LongArrayTag -> "[${tag.v.size}] " + tag.v.take(6).joinToString(",")
    else -> ""
}

// ------------------------------------------------------------------ edit dialog

@Composable
private fun NbtEditDialog(
    row: NbtRow,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
    onDelete: () -> Unit
) {
    val initial = when (val t = row.tag) {
        is NbtTag.StringTag -> t.v
        is NbtTag.ByteTag -> t.v.toString()
        is NbtTag.ShortTag -> t.v.toString()
        is NbtTag.IntTag -> t.v.toString()
        is NbtTag.LongTag -> t.v.toString()
        is NbtTag.FloatTag -> t.v.toString()
        is NbtTag.DoubleTag -> t.v.toString()
        is NbtTag.ByteArrayTag -> t.v.joinToString(",")
        is NbtTag.IntArrayTag -> t.v.joinToString(",")
        is NbtTag.LongArrayTag -> t.v.joinToString(",")
        else -> ""
    }
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "${NbtTag.typeName(row.tag.type)}  ·  ${row.key}",
                fontSize = 14.sp, color = Color(0xFFFFD54F)
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Color(0xFFE0E0E0)
                ),
                label = { Text("值", fontSize = 11.sp) },
                singleLine = false
            )
        },
        confirmButton = {
            TextButton(onClick = { onApply(text) }) { Text("应用") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) { Text("删除", color = Color(0xFFEF9A9A)) }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}

// ------------------------------------------------------------------ help page

/**
 * 属性说明页：解释所有 TAG 类型 + MC 常见属性含义。
 * 返回是否处于显示状态（调用方无需处理返回值）。
 */
@Composable
private fun NbtHelpDialog(
    doc: NbtDoc?,
    onDismiss: () -> Unit
) {
    val types = listOf(
        Triple("TAG_Byte (1)", "0~255 / -128~127 的单字节整数", "常用：布尔开关（0/1）、等级 lvl、槽位 Slot、伤害 Damage"),
        Triple("TAG_Short (2)", "-32768~32767 的短整数", "常用：物品数量一般用 Byte，Short 多见于旧版本/坐标"),
        Triple("TAG_Int (3)", "32 位整数", "常用：Count 数量、version/DataVersion、坐标 Pos、时间 Time、经验 Xp"),
        Triple("TAG_Long (4)", "64 位整数", "常用：世界种子 Seed、随机序列、UUID 的高低 64 位"),
        Triple("TAG_Float (5)", "32 位浮点", "常用：坐标/旋转 Rotation、生命值 Health、移动速度"),
        Triple("TAG_Double (6)", "64 位浮点", "常用：精确坐标（Java 版实体 Pos 通常是 Double 列表）"),
        Triple("TAG_Byte_Array (7)", "字节数组", "常用：方块数据、NBT 里的二进制块、部分模组自定义数据"),
        Triple("TAG_String (8)", "UTF-8 字符串", "常用：id/Name 物品或方块 ID、CustomName 自定义名称、Command 命令"),
        Triple("TAG_List (9)", "同类型元素列表", "常用：Enchantments 附魔、Inventory 背包、Pos 坐标、Items 容器内容"),
        Triple("TAG_Compound (10)", "键值对容器（可嵌套）", "常用：tag/display/BlockEntityTag 等所有复合属性"),
        Triple("TAG_Int_Array (11)", "32 位整数数组", "常用：部分模组数据、地图颜色、结构尺寸"),
        Triple("TAG_Long_Array (12)", "64 位整数数组", "常用：1.16+ 的 UUID、部分模组数据"),
    )
    val common = listOf(
        "Count / count" to "物品堆叠数量（Byte/Int）",
        "id / Name / newItemName" to "物品或方块 ID，如 minecraft:diamond_sword",
        "Damage / newAuxValue" to "物品损伤值 / 附加值（基岩版）",
        "tag / userData" to "物品附加数据（附魔、显示名、方块实体数据）",
        "display" to "显示相关：Name 显示名称、Lore 描述、color 颜色",
        "Enchantments / ench" to "附魔列表：id 附魔 ID、lvl 等级",
        "RepairCost" to "铁砧修复累计惩罚值",
        "CustomName" to "实体/物品的自定义名称，支持 § 颜色代码",
        "Command" to "命令方块内的命令文本（隐藏命令方块常藏在这里）",
        "Ticking / TickDelay" to "命令方块是否循环执行、延迟（秒）",
        "Pos / Rotation" to "坐标与朝向",
        "Health / AbsorptionAmount" to "生命值与伤害吸收（黄心）",
        "foodLevel / foodSaturation" to "饥饿值与饱和度",
        "Xp / XpLevel / XpTotal" to "经验值、等级、总经验",
        "Inventory" to "玩家/容器背包列表（Slot 槽位 + id + Count + tag）",
        "EnderItems" to "末影箱内容",
        "DataVersion" to "存档对应的游戏版本号（跨版本导入时要匹配）",
        "LevelName" to "世界名称",
        "Seed" to "世界种子（Long）",
        "hardcore / allowCommands" to "极限模式 / 是否允许作弊",
        "GameRules" to "游戏规则（keepInventory、doDaylightCycle 等）",
        "movingBlock / movingEntity" to "活塞移动中的方块/实体数据（可被用来藏东西）",
        "Occupants / Passengers" to "骑乘/乘客实体列表（隐藏实体常挂在这里）",
    )
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            Modifier
                .fillMaxSize()
                .padding(8.dp),
            shape = RoundedCornerShape(12.dp),
            color = Color(0xFF0D1117)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("NBT 属性说明", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                Text(
                    if (doc != null) "当前文件：${doc.edition}，共 ${countTags(doc.root)} 个标签" else "",
                    fontSize = 11.sp, color = Color(0xFF90A4AE)
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text("一、标签类型", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Spacer(Modifier.height(4.dp))
                    types.forEach { (name, desc, use) ->
                        Text(name, fontSize = 12.sp, color = Color(0xFFCE93D8), fontFamily = FontFamily.Monospace)
                        Text(desc, fontSize = 11.sp, color = Color(0xFFB0BEC5))
                        Text(use, fontSize = 11.sp, color = Color(0xFF9CCC65))
                        Spacer(Modifier.height(6.dp))
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("二、MC 常见属性", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Spacer(Modifier.height(4.dp))
                    common.forEach { (k, v) ->
                        Row(Modifier.padding(vertical = 3.dp)) {
                            Text(k, fontSize = 12.sp, color = Color(0xFFFFD54F), fontFamily = FontFamily.Monospace,
                                modifier = Modifier.width(150.dp))
                            Text(v, fontSize = 11.sp, color = Color(0xFFB0BEC5))
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("三、格式说明", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Text(
                        "· Java 版：大端字节序，存档通常 gzip 压缩（.dat）\n" +
                            "· 基岩版：小端字节序，标准文件用 short 字符串长度（.dat/.mcstructure）\n" +
                            "· 基岩网络 NBT：小端 + varint 字符串长度（物品/实体网络负载）\n" +
                            "· 保存时会自动沿用打开文件的字节序与压缩方式，保证格式完全一致",
                        fontSize = 11.sp, color = Color(0xFFB0BEC5)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("四、安全提醒", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFEF9A9A))
                    Text(
                        "隐藏命令方块（把 Command/Ticking 塞进 movingBlock、Occupants 等结构）" +
                            "可以在别人放置物品时自动执行命令，属于破坏他人服务器的行为，请勿用于此类用途。",
                        fontSize = 11.sp, color = Color(0xFFEF9A9A)
                    )
                    Spacer(Modifier.height(30.dp))
                }
            }
        }
    }
}

internal fun countTags(tag: NbtTag): Int {
    var n = 1
    when (tag) {
        is NbtTag.CompoundTag -> tag.entries.values.forEach { n += countTags(it) }
        is NbtTag.ListTag -> tag.items.forEach { n += countTags(it) }
        else -> {}
    }
    return n
}
