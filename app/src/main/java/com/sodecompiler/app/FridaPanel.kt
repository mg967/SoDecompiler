package com.sodecompiler.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.frida.FridaGen
import kotlinx.coroutines.launch

/**
 * Frida 标签页：基于当前 .so 的导出符号生成可直接运行的 hook 脚本。
 *  - 遍历导出函数并打印地址/偏移
 *  - Hook 指定 JNI 函数并打印 x0..x7、自动解码 jstring
 *  - 按 PC 端分析得到的偏移 hook，并在 onLeave 里替换返回值
 */
@Composable
fun FridaPanel(
    elf: ElfFile?,
    moduleName: String,
    modifier: Modifier = Modifier
) {
    if (elf == null) {
        Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Frida Hook 生成器", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
            Text(
                "先打开一个 .so 文件。这里会根据它的导出符号，生成可在 PC 上直接跑的 Frida 脚本：\n" +
                    "· 遍历导出函数、打印地址与偏移\n" +
                    "· Hook JNI 函数并打印 x0~x7，jstring 自动解码\n" +
                    "· 用 PC 分析出的偏移 hook，并在 onLeave 修改返回值",
                fontSize = 12.sp, color = Color(0xFFB0BEC5)
            )
        }
        return
    }

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    // exported functions with offset from the lowest load address (== Frida mod.base)
    val baseAddr = remember(elf) {
        elf.sections.filter { it.addr > 0 && it.size > 0 }.minOfOrNull { it.addr } ?: 0L
    }
    val exports = remember(elf) {
        (elf.dynamicSymbols.ifEmpty { elf.symbols })
            .filter { it.isFunction && !it.isLocal && it.name.isNotEmpty() }
            .distinctBy { it.name }
            .map { it.name to (it.value - baseAddr) }
            .sortedBy { it.second }
    }

    var showPicker by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var hookFunc by remember { mutableStateOf<String?>(null) }
    var offsetText by remember { mutableStateOf("") }
    var printArgs by remember { mutableStateOf(true) }
    var modifyReturn by remember { mutableStateOf(false) }
    var returnType by remember { mutableStateOf("int") }
    var returnValue by remember { mutableStateOf("1") }
    var script by remember { mutableStateOf("") }

    val exportLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/javascript")
    ) { uri: android.net.Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(script.toByteArray()) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "已导出 hook.js", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "导出失败: ${t.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Column(modifier) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Frida Hook 生成器", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                Text(
                    "模块: ${moduleName.ifEmpty { "libtarget.so" }} · 导出函数 ${exports.size} 个",
                    fontSize = 11.sp, color = Color(0xFF80CBC4)
                )
            }
            Text(
                "⚠ 仅用于自有应用/授权测试",
                fontSize = 10.sp, color = Color(0xFFFFAB91)
            )
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
        ) {
            // ---- target ----
            Text("1. 目标函数", fontSize = 12.sp, color = Color(0xFF90CAF9), fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { showPicker = true },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Filled.List, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        hookFunc ?: "选择导出函数（可不选，只生成枚举脚本）",
                        fontSize = 12.sp, maxLines = 1
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = offsetText,
                onValueChange = { offsetText = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("PC 分析得到的偏移（hex，可选；填写后优先用 base+offset）", fontSize = 10.sp) },
                placeholder = { Text("例如 1a2b3c", fontSize = 11.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Color(0xFFE0E0E0)
                ),
                singleLine = true
            )

            Spacer(Modifier.height(14.dp))
            Text("2. Hook 行为", fontSize = 12.sp, color = Color(0xFF90CAF9), fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("打印入参（x0~x7 + jstring 自动解码）", fontSize = 12.sp, color = Color(0xFFE0E0E0), modifier = Modifier.weight(1f))
                Switch(checked = printArgs, onCheckedChange = { printArgs = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("修改返回值（onLeave 中覆盖）", fontSize = 12.sp, color = Color(0xFFE0E0E0), modifier = Modifier.weight(1f))
                Switch(checked = modifyReturn, onCheckedChange = { modifyReturn = it })
            }

            if (modifyReturn) {
                Spacer(Modifier.height(6.dp))
                Text("返回类型", fontSize = 11.sp, color = Color(0xFF90A4AE))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("int", "long", "boolean", "pointer", "string").forEach { t ->
                        FilterChip(
                            selected = returnType == t,
                            onClick = { returnType = t },
                            label = { Text(t, fontSize = 11.sp) }
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = returnValue,
                    onValueChange = { returnValue = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(
                            if (returnType == "string") "替换成的字符串" else "替换成的值（数字或 0x 指针）",
                            fontSize = 10.sp
                        )
                    },
                    textStyle = androidx.compose.ui.text.TextStyle(
                        fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Color(0xFFE0E0E0)
                    ),
                    singleLine = true
                )
            }

            Spacer(Modifier.height(14.dp))
            Row {
                Button(
                    onClick = {
                        val off = offsetText.trim().removePrefix("0x").toLongOrNull(16)
                        script = FridaGen.build(
                            moduleName = moduleName.ifEmpty { "libtarget.so" },
                            exports = exports,
                            hookFunc = if (off == null) hookFunc else null,
                            hookOffset = off,
                            printArgs = printArgs,
                            modifyReturn = modifyReturn,
                            returnType = returnType,
                            returnValue = returnValue
                        )
                        android.widget.Toast.makeText(ctx, "脚本已生成，可复制或导出", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00897B))
                ) {
                    Icon(Icons.Filled.Build, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("生成脚本")
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        if (script.isNotEmpty()) {
                            ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)?.let {
                                (it as android.content.ClipboardManager).setPrimaryClip(
                                    android.content.ClipData.newPlainText("hook.js", script)
                                )
                                android.widget.Toast.makeText(ctx, "已复制到剪贴板", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    enabled = script.isNotEmpty()
                ) { Text("复制", fontSize = 12.sp) }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { exportLauncher.launch("hook.js") },
                    enabled = script.isNotEmpty()
                ) { Text("导出 .js", fontSize = 12.sp) }
            }

            if (script.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("3. 脚本预览", fontSize = 12.sp, color = Color(0xFF90CAF9), fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = Color(0xFF0B1218),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 200.dp)
                ) {
                    Text(
                        script,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFCFD8DC),
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
            Spacer(Modifier.height(60.dp))
        }
    }

    // ---- function picker ----
    if (showPicker) {
        val filtered = remember(query) {
            if (query.isBlank()) exports.take(400)
            else exports.filter { it.first.contains(query, ignoreCase = true) }.take(400)
        }
        Dialog(onDismissRequest = { showPicker = false }) {
            Surface(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 600.dp),
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF0D1117)
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("选择导出函数（${exports.size}）", fontSize = 14.sp, color = Color(0xFFFFD54F))
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { showPicker = false }) { Text("关闭") }
                    }
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("搜索函数名", fontSize = 10.sp) },
                        singleLine = true
                    )
                    Spacer(Modifier.height(6.dp))
                    LazyColumn(Modifier.weight(1f)) {
                        items(filtered, key = { it.first }) { (name, off) ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { hookFunc = name; showPicker = false }
                                    .padding(vertical = 8.dp, horizontal = 4.dp)
                            ) {
                                Text(
                                    name,
                                    fontSize = 12.sp,
                                    color = Color(0xFFE0E0E0),
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1
                                )
                                Text("0x${off.toString(16)}", fontSize = 11.sp, color = Color(0xFF80CBC4))
                            }
                        }
                    }
                }
            }
        }
    }
}
