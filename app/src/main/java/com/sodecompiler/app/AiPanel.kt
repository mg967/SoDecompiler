package com.sodecompiler.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.sodecompiler.app.ai.AgentEngine
import com.sodecompiler.app.ai.AiClient
import com.sodecompiler.app.ai.AiMessage
import com.sodecompiler.app.ai.AiToolEnv
import com.sodecompiler.app.ai.AiTools
import com.sodecompiler.app.ai.VncLog
import com.sodecompiler.app.ai.VncRemote
import com.sodecompiler.app.ai.RemoteTools
import com.sodecompiler.app.ai.Caps
import com.sodecompiler.app.ai.GuardDialog
import com.sodecompiler.app.ai.GuardSection
import com.sodecompiler.app.ai.Dsh
import com.sodecompiler.app.ai.TermuxBridge
import com.sodecompiler.app.ai.ToolLabels
import com.sodecompiler.app.ai.Verdict
import com.sodecompiler.app.cap.ScreenCap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import com.sodecompiler.app.term.PtyTerminal
import com.sodecompiler.app.disasm.Disassembler
import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtTag
import com.sodecompiler.app.pseudo.PseudoGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 模型最近一条回复的正文：file_write_reply 从这里原样搬代码块 */
private var lastReplyHolder: String = ""

/** 小小电脑固定版本预设（VNC 默认配置）。自定义模式下忽略这些默认值。 */
private const val SMALL_PC_NAME = "小小电脑"
private const val SMALL_PC_VER = "1.0.16"
private const val SMALL_PC_HOST = "127.0.0.1"
private const val SMALL_PC_PORT = 5904
private const val SMALL_PC_PASS = "12345678"
/** 下载链接占位：拿到固定版本 APK 的下载地址后填这里，留空时按钮提示待补 */
private const val SMALL_PC_URL = ""

/** 后台检测本机是否装了小小电脑、版本是否为固定版本。返回空串=通过，否则为弹窗提示。 */
private fun detectSmallPc(ctx: Context): String {
    return try {
        val pm = ctx.packageManager
        var hit: android.content.pm.ApplicationInfo? = null
        var ver: String? = null
        for (a in pm.getInstalledApplications(0)) {
            if (pm.getApplicationLabel(a).toString() == SMALL_PC_NAME) {
                hit = a
                ver = try { pm.getPackageInfo(a.packageName, 0).versionName } catch (_: Throwable) { null }
                break
            }
        }
        when {
            hit == null -> "未检测到「$SMALL_PC_NAME」。请先安装固定版本 $SMALL_PC_VER，或切到「自定义（高级）」连接你自己的 VNC。"
            ver != SMALL_PC_VER -> "检测到「$SMALL_PC_NAME」版本 $ver，推荐固定版本 $SMALL_PC_VER，版本不符可能连不上。"
            else -> ""
        }
    } catch (t: Throwable) { "检测失败：${t.message}" }
}

private data class AiChatLine(
    val role: String,
    val text: String,
    /** 只放在内存里给当轮请求用，不写进 SharedPreferences（base64 太大） */
    val images: List<String> = emptyList()
)

/** 一个会话：id 唯一，title 用于列表里认人 */
private data class AiConv(val id: String, val title: String, val ts: Long)

private fun readConvs(prefs: SharedPreferences): MutableList<AiConv> {
    val list = ArrayList<AiConv>()
    runCatching {
        val arr = JSONArray(prefs.getString("conv_list", "[]") ?: "[]")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            list.add(AiConv(id, o.optString("title", "会话"), o.optLong("ts", 0L)))
        }
    }
    if (list.isEmpty()) {
        // 首次运行 / 旧版本升级：把原来的单条历史搬成第一个会话，不丢记录
        val id = "c0"
        list.add(AiConv(id, "默认会话", System.currentTimeMillis()))
        val old = prefs.getString("history", "") ?: ""
        if (old.isNotEmpty() && (prefs.getString("hist_$id", "") ?: "").isEmpty()) {
            prefs.edit().putString("hist_$id", old).apply()
        }
        writeConvs(prefs, list)
    }
    return list
}

private fun writeConvs(prefs: SharedPreferences, list: List<AiConv>) {
    runCatching {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("title", it.title).put("ts", it.ts)) }
        prefs.edit().putString("conv_list", arr.toString()).apply()
    }
}

private fun readHistLines(prefs: SharedPreferences, id: String): List<AiChatLine> {
    val out = ArrayList<AiChatLine>()
    runCatching {
        val arr = JSONArray(prefs.getString("hist_$id", "[]") ?: "[]")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(AiChatLine(o.optString("r", "assistant"), o.optString("t", "")))
        }
    }
    return out
}

/** 读取保存的 AI 配置档案（Key + 地址 + 模型 + 开关），损坏时静默返回空表 */
private fun readProfiles(prefs: SharedPreferences): List<JSONObject> {
    val out = ArrayList<JSONObject>()
    runCatching {
        val arr = JSONArray(prefs.getString("ai_profiles", "[]") ?: "[]")
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
    }
    return out
}

private fun writeProfiles(prefs: SharedPreferences, list: List<JSONObject>) {
    runCatching {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString("ai_profiles", arr.toString()).apply()
    }
}

private fun writeHistLines(prefs: SharedPreferences, id: String, lines: List<AiChatLine>) {
    runCatching {
        val arr = JSONArray()
        lines.takeLast(80).forEach { arr.put(JSONObject().put("r", it.role).put("t", it.text)) }
        prefs.edit().putString("hist_$id", arr.toString()).apply()
    }
}

private val PRESETS = listOf(
    Triple("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    Triple("DeepSeek", "https://api.deepseek.com", "deepseek-chat"),
    Triple("通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    Triple("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash")
)

@Composable
fun AiPanel(
    elf: ElfFile?,
    bytes: ByteArray?,
    nbtDoc: NbtDoc?,
    fileName: String,
    structureDoc: com.sodecompiler.app.structure.StructureDoc? = null,
    onBytesChanged: (ByteArray) -> Unit,
    onNbtChanged: (NbtDoc) -> Unit,
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    var pendingImages by remember { mutableStateOf<List<String>>(emptyList()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var stopping by remember { mutableStateOf(false) }

    // 截图授权 -> 前台服务截一帧 -> base64 待发
    val capLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val act = ctx as? Activity
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null && act != null) {
            ScreenCap.start(act, res.resultCode, data) { bmp ->
                if (bmp == null) {
                    android.widget.Toast.makeText(ctx, "截图失败（可能被系统拦了）", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    pendingImages = listOf(ScreenCap.toBase64(bmp))
                    android.widget.Toast.makeText(ctx, "已截图，发送时会一起带给 AI", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    fun capture() {
        val act = ctx as? Activity ?: return
        val mpm = act.getSystemService(MediaProjectionManager::class.java)
        capLauncher.launch(mpm.createScreenCaptureIntent())
    }
    val prefs = remember { ctx.getSharedPreferences("ai_cfg", Context.MODE_PRIVATE) }
    // 独立于 composition 的 scope：切到别的标签时请求也不会被掐断
    val scope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    var apiKey by remember { mutableStateOf(prefs.getString("apiKey", "") ?: "") }
    var baseUrl by remember { mutableStateOf(prefs.getString("baseUrl", "https://api.openai.com/v1") ?: "") }
    var model by remember { mutableStateOf(prefs.getString("model", "gpt-4o-mini") ?: "") }
    var proxyBase by remember { mutableStateOf(prefs.getString("proxyBase", "") ?: "") }
    var sharedSecret by remember { mutableStateOf(prefs.getString("sharedSecret", "") ?: "") }
    var tempToken by remember { mutableStateOf(prefs.getString("token", "") ?: "") }
    var tokenExpireAt by remember { mutableLongStateOf(prefs.getLong("tokenExpireAt", 0L)) }

    // —— 引擎：直连 / 代理 / DSH 渠道 ——
    var engineName by remember { mutableStateOf(prefs.getString("engine", "direct") ?: "direct") }
    var dshScan by remember { mutableStateOf<Dsh.Scan?>(null) }
    var dshBusy by remember { mutableStateOf(false) }
    var dshMsg by remember { mutableStateOf("") }
    var dshPick by remember { mutableStateOf(-1) }

    var showHelp by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showGuard by remember { mutableStateOf(false) }
    var customPromptIn by remember { mutableStateOf(prefs.getString("customPrompt", "").orEmpty()) }
    var vncHostIn by remember { mutableStateOf(prefs.getString("vncHost", SMALL_PC_HOST) ?: SMALL_PC_HOST) }
    var vncPortIn by remember { mutableStateOf((prefs.getInt("vncPort", SMALL_PC_PORT)).toString()) }
    var vncPassIn by remember { mutableStateOf(prefs.getString("vncPass", SMALL_PC_PASS) ?: SMALL_PC_PASS) }
    var vncCustom by remember { mutableStateOf(prefs.getBoolean("vncCustom", false)) }
    var vncVision by remember { mutableStateOf(prefs.getBoolean("vncVision", false)) }
    var vncMsg by remember { mutableStateOf("") }
    var vncWarn by remember { mutableStateOf<String?>(null) }
    var showVncLog by remember { mutableStateOf(false) }
    var vncLogText by remember { mutableStateOf("") }
    var shellHostIn by remember { mutableStateOf(prefs.getString("shellHost", "127.0.0.1") ?: "127.0.0.1") }
    var shellPortIn by remember { mutableStateOf((prefs.getInt("shellPort", 8770)).toString()) }
    var shellTokenIn by remember { mutableStateOf(prefs.getString("shellToken", "") ?: "") }
    var shellMsg by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    /** 正在执行的那一步：卡片上用旋转图标+闪烁文字，完成后落到正式步骤卡片 */
    var runningLabel by remember { mutableStateOf<String?>(null) }
    var runningDetail by remember { mutableStateOf("") }

    // ---------------- 多会话 ----------------
    val convs = remember { mutableStateListOf<AiConv>().apply { addAll(readConvs(prefs)) } }
    var convId by remember {
        mutableStateOf(
            (prefs.getString("conv_cur", "") ?: "").takeIf { cur -> convs.any { it.id == cur } }
                ?: convs.first().id
        )
    }
    var showConvs by remember { mutableStateOf(false) }
    val lines = remember {
        mutableStateListOf<AiChatLine>().apply { addAll(readHistLines(prefs, convId)) }
    }
    val listState = rememberLazyListState()

    // ---------------- 后台任务（长任务跑在终端 B，主终端不堵） ----------------
    val bgStates = remember { mutableStateMapOf<Int, String>() }
    var bgDialogText by remember { mutableStateOf<String?>(null) }
    val bgScope = rememberCoroutineScope()
    LaunchedEffect(busy) {
        while (true) {
            if (!busy && TermuxBridge.knownJobs().isNotEmpty() && TermuxBridge.isPermissionGranted(ctx)) {
                val txt = runCatching {
                    withContext(Dispatchers.IO) { TermuxBridge.bgStatus(ctx, 0) }
                }.getOrNull()
                if (txt != null) {
                    Regex("#(\\d+)\\s+(运行中|完成[^\\n]*|已结束[^\\n]*)").findAll(txt).forEach { m ->
                        bgStates[m.groupValues[1].toIntOrNull() ?: return@forEach] = m.groupValues[2]
                    }
                }
            }
            delay(if (TermuxBridge.knownJobs().isNotEmpty()) 5000 else 20000)
        }
    }

    fun persistHistory() {
        writeHistLines(prefs, convId, lines)
        // 会话标题跟着第一条用户消息走，列表里一眼能认出来
        val idx = convs.indexOfFirst { it.id == convId }
        if (idx >= 0) {
            val first = lines.firstOrNull { it.role == "user" }?.text ?: ""
            if (first.isNotBlank() && convs[idx].title.startsWith("会话 ")) {
                convs[idx] = convs[idx].copy(title = first.replace("\n", " ").take(18))
                writeConvs(prefs, convs)
            }
        }
    }

    fun switchConv(id: String) {
        showConvs = false
        if (id == convId) return
        if (busy) { AiClient.abort(); job?.cancel(); job = null; busy = false; status = "" }
        writeHistLines(prefs, convId, lines)
        convId = id
        prefs.edit().putString("conv_cur", id).apply()
        lines.clear()
        lines.addAll(readHistLines(prefs, id))
    }

    fun newConv() {
        if (busy) { AiClient.abort(); job?.cancel(); job = null; busy = false; status = "" }
        writeHistLines(prefs, convId, lines)
        val id = "c" + System.currentTimeMillis()
        convs.add(0, AiConv(id, "会话 ${convs.size + 1}", System.currentTimeMillis()))
        writeConvs(prefs, convs)
        convId = id
        prefs.edit().putString("conv_cur", id).apply()
        lines.clear()
        TermuxBridge.clearHistory()
        showConvs = false
    }

    fun deleteConv(id: String) {
        if (convs.size <= 1) return
        prefs.edit().remove("hist_$id").apply()
        val wasCur = convId == id
        convs.removeAll { it.id == id }
        writeConvs(prefs, convs)
        if (wasCur) {
            convId = convs.first().id
            prefs.edit().putString("conv_cur", convId).apply()
            lines.clear()
            lines.addAll(readHistLines(prefs, convId))
        }
    }

    val deviceId = remember {
        try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        } catch (t: Throwable) { "unknown" }
    }

    val termuxReady = remember {
        TermuxBridge.findService(ctx) != null && TermuxBridge.isPermissionGranted(ctx)
    }
    val termuxStatus = remember { TermuxBridge.statusText(ctx) }

    fun hasProxy() = proxyBase.isNotBlank() && sharedSecret.isNotBlank()
    fun tokenValid() = tempToken.isNotBlank() && System.currentTimeMillis() < tokenExpireAt
    fun configured() = apiKey.isNotBlank() || hasProxy()

    // ------------------------------------------------------------- tools
    var allowShell by remember { mutableStateOf(prefs.getBoolean("allowShell", true)) }
    var shellVisible by remember { mutableStateOf(prefs.getBoolean("shellVisible", true)) }
    // true = 优先把命令交给 Termux 跑（只有 Termux 的进程才能访问 /data/data/com.termux/files/usr，
    //        apt / python / javap / frida 这些工具都在那里；本 App 自己的 uid 访问会 Permission denied）
    var preferTermux by remember { mutableStateOf(prefs.getBoolean("preferTermux", true)) }
    // 默认关闭：每轮结束后历史里的工具输出不再回灌给模型，避免它一直复述上一条结果
    var replayTool by remember { mutableStateOf(prefs.getBoolean("replayTool", false)) }
    // 默认开启工具调用；本地 llama.cpp / 小模型跑不动 tools 模板时可以关掉，退化成纯聊天
    var noTools by remember { mutableStateOf(prefs.getBoolean("noTools", false)) }
    val env = remember(elf, bytes, nbtDoc, structureDoc, allowShell, shellVisible, preferTermux) {
        object : AiToolEnv {
            override fun describe(): String {
                val sb = StringBuilder()
                sb.appendLine("当前文件：${fileName.ifEmpty { "未打开" }}")
                sb.appendLine("ELF：${if (elf != null) "${elf.archName}，${elf.symbols.size} 符号，入口 0x${elf.entry.toString(16)}" else "无"}")
                sb.appendLine("NBT：${if (nbtDoc != null) "${nbtDoc.edition}，根 ${nbtDoc.root.entries.size} 项" else "无"}")
                sb.appendLine("字节数：${bytes?.size ?: 0}")
                sb.appendLine("结构：" + (structureDoc?.let {
                    "${it.edition}，${it.sx}×${it.sy}×${it.sz}，${it.count} 个方块，${it.entities.size} 个方块实体"
                } ?: "无"))
                sb.appendLine("可用工具：app_context / nbt_* / structure_* / hex_* / strings_search / disasm_function / " +
                    "file_list / file_read / file_write / file_replace / file_grep / file_delete / " +
                    "code_run / http_get / apk_info / device_info / termux_status / termux_run")
                return sb.toString()
            }

            override fun nbtTree(): String? = nbtDoc?.let { AiTools.renderTree(it.root, 3) }

            override fun nbtGet(path: String): String? {
                val doc = nbtDoc ?: return null
                return when (val t = AiTools.resolve(doc.root, path) ?: return null) {
                    is NbtTag.StringTag -> t.v
                    is NbtTag.ByteTag -> t.v.toString()
                    is NbtTag.ShortTag -> t.v.toString()
                    is NbtTag.IntTag -> t.v.toString()
                    is NbtTag.LongTag -> t.v.toString()
                    is NbtTag.FloatTag -> t.v.toString()
                    is NbtTag.DoubleTag -> t.v.toString()
                    is NbtTag.CompoundTag -> "Compound{${t.entries.size}}"
                    is NbtTag.ListTag -> "List<${NbtTag.shortName(t.itemType)}>[${t.items.size}]"
                    else -> "数组"
                }
            }

            override fun nbtSet(path: String, value: String): String {
                val doc = nbtDoc ?: return "当前没有打开 NBT 文件"
                val res = AiTools.set(doc.root, path, value)
                if (res.startsWith("已")) onNbtChanged(doc.copy())
                return res
            }

            override fun structureInfo(): String? =
                structureDoc?.let { com.sodecompiler.app.structure.StructureTools.summary(it) }

            override fun structureTypes(limit: Int): String? =
                structureDoc?.let { com.sodecompiler.app.structure.StructureTools.types(it, limit) }

            override fun structureEntities(filter: String, limit: Int): String? =
                structureDoc?.let { com.sodecompiler.app.structure.StructureTools.entities(it, filter, limit) }

            override fun structureEntityAt(x: Int, y: Int, z: Int): String? =
                structureDoc?.let { com.sodecompiler.app.structure.StructureTools.entityAt(it, x, y, z) }

            override fun structureFind(name: String, limit: Int): String? =
                structureDoc?.let { com.sodecompiler.app.structure.StructureTools.find(it, name, limit) }

            override fun structureColumn(x: Int, z: Int): String? =
                structureDoc?.let { com.sodecompiler.app.structure.StructureTools.column(it, x, z) }

            override fun structureSetCommand(x: Int, y: Int, z: Int, command: String): String {
                val doc = nbtDoc ?: return "当前没有打开 NBT 文档，无法修改"
                val r = com.sodecompiler.app.structure.StructureTools.setCommand(doc, x, y, z, command)
                if (r.startsWith("已")) onNbtChanged(doc.copy())
                return r
            }

            override fun hexRead(offset: Int, len: Int): String? {
                val b = bytes ?: return null
                if (offset < 0 || offset >= b.size) return null
                val end = minOf(b.size, offset + len)
                val sb = StringBuilder()
                for (i in offset until end) {
                    sb.append(String.format("%02X ", b[i].toInt() and 0xFF))
                    if ((i - offset + 1) % 16 == 0) sb.append('\n')
                }
                return "0x${offset.toString(16)}: $sb"
            }

            override fun hexWrite(offset: Int, hex: String): String {
                val b = bytes ?: return "当前没有打开 ELF 文件"
                val clean = hex.replace(" ", "").replace("\n", "")
                if (clean.isEmpty() || clean.length % 2 != 0) return "hex 长度必须是偶数"
                val arr = ByteArray(clean.length / 2)
                for (i in arr.indices) {
                    val v = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return "hex 含非法字符"
                    arr[i] = v.toByte()
                }
                if (offset < 0 || offset + arr.size > b.size) return "越界：文件大小 ${b.size}"
                val nb = b.copyOf()
                System.arraycopy(arr, 0, nb, offset, arr.size)
                onBytesChanged(nb)
                return "已修改 ${arr.size} 字节 @0x${offset.toString(16)}（去 Hex 标签点保存）"
            }

            override fun searchStrings(query: String): String? {
                val b = bytes ?: return null
                val hits = ArrayList<String>()
                var i = 0
                while (i < b.size && hits.size < 200) {
                    val c = b[i].toInt() and 0xFF
                    if (c in 0x20..0x7E) {
                        var j = i
                        val sb = StringBuilder()
                        while (j < b.size) {
                            val cc = b[j].toInt() and 0xFF
                            if (cc in 0x20..0x7E) { sb.append(cc.toChar()); j++ } else break
                        }
                        if (sb.length >= 4 && sb.contains(query, ignoreCase = true)) hits.add("0x${i.toString(16)}: $sb")
                        i = j + 1
                    } else i++
                }
                return if (hits.isEmpty()) null else hits.joinToString("\n")
            }

            override fun disasm(name: String): String? {
                val e = elf ?: return null
                val sym = e.symbols.firstOrNull { it.name == name }
                    ?: e.symbols.firstOrNull { it.name.contains(name) } ?: return null
                val list = Disassembler.disassembleFunction(e, sym)
                return PseudoGenerator.renderAsm(list.instructions)
            }

            override fun lastReplyText(): String = lastReplyHolder

            override suspend fun runShell(cmd: String, timeoutSec: Int, lane: Int): String {
                if (!allowShell) return "用户已在设置中关闭「命令执行」，无法执行 shell。"

                // 优先 Termux：只有跑在 Termux 进程里才能访问 /data/data/com.termux/files/usr
                // （apt / python / javap / unzip / frida 全在那儿）。用 App 自己的 uid 访问必然 Permission denied。
                if (preferTermux &&
                    TermuxBridge.findService(ctx) != null &&
                    TermuxBridge.isPermissionGranted(ctx)
                ) {
                    val r = TermuxBridge.run(ctx, cmd, timeoutSec, visible = shellVisible, lane = lane)
                    if (!r.startsWith("未检测到") && !r.startsWith("缺少 com.termux")) {
                        // 顺手回显到「终端」页，方便直接看执行记录
                        runCatching {
                            val exit = TermuxBridge.exitOf(r)
                            val head = r.lineSequence().take(16).joinToString("\n")
                            val mark = when {
                                exit == 0 -> "[exit 0 · 成功]"
                                exit == -1 -> "[没拿到退出码 · 结果不可信]"
                                else -> "[exit $exit · 失败]"
                            }
                            PtyTerminal.echo("\n\$ $cmd\n$head\n$mark\n")
                        }
                        return r
                    }
                }

                // 回落到内置 PTY（只能访问本 App 的 ai_workspace）
                return try {
                    PtyTerminal.exec(ctx, cmd, timeoutSec)
                } catch (t: Throwable) {
                    "内置终端启动失败（${t.message}）"
                }
            }

            override suspend fun runShellBg(cmd: String, name: String, lane: Int): String {
                if (!allowShell) return "用户已在设置中关闭「命令执行」，无法执行 shell。"
                if (!(preferTermux && TermuxBridge.findService(ctx) != null && TermuxBridge.isPermissionGranted(ctx))) {
                    return "后台任务需要 Termux/ZeroTermux 通道，当前只有内置终端，无法后台运行。"
                }
                return TermuxBridge.startBg(ctx, cmd, name, lane)
            }

            override suspend fun bgStatus(jobId: Int): String {
                if (!(preferTermux && TermuxBridge.findService(ctx) != null && TermuxBridge.isPermissionGranted(ctx))) {
                    return "后台任务需要 Termux/ZeroTermux 通道。"
                }
                return TermuxBridge.bgStatus(ctx, jobId)
            }

            override fun shellStatus(): String = TermuxBridge.statusText(ctx)

            override fun appCtx(): android.content.Context = ctx
        }
    }

    // ------------------------------------------------------------- send
    fun send() {
        val q = input.trim()
        if (q.isEmpty() || busy) return
        if (!configured()) {
            showSettings = true
            android.widget.Toast.makeText(ctx, "请先填写 API Key 或配置代理", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        input = ""
        lines.add(AiChatLine("user", q, pendingImages))
        pendingImages = emptyList()
        persistHistory()
        busy = true
        status = "思考中…"
        job = scope.launch {
            // 实时思考流：网络线程只往这两个原子字段里写，UI 由轮询协程读出来刷新气泡，
            // 不跨线程直接改 Compose 状态
            val liveThink = java.util.concurrent.atomic.AtomicReference("")
            val liveAnswer = java.util.concurrent.atomic.AtomicReference("")
            var ticker: Job? = null
            // 本轮自己的思考气泡索引。绝不能去「找最后一条 thinking」——
            // 那样第二轮会把内容写进上一轮已经完成的思考卡里
            var thinkIdx = -1
            val roundStart = lines.size
            // 每次发起新请求都把思考气泡另起一个，ReAct 多轮之间不会串到同一个卡片
            val newRequest = java.util.concurrent.atomic.AtomicBoolean(true)
            try {
                ticker = scope.launch {
                    while (true) {
                        if (newRequest.getAndSet(false)) thinkIdx = -1
                        val r = liveThink.get()
                        val c = liveAnswer.get()
                        val t = if (r.isNotBlank()) r else c
                        if (t.isNotBlank()) {
                            val valid = thinkIdx >= roundStart && thinkIdx < lines.size &&
                                lines[thinkIdx].role == "thinking"
                            if (valid) {
                                if (lines[thinkIdx].text != t) lines[thinkIdx] = lines[thinkIdx].copy(text = t)
                            } else {
                                // 本轮第一次有输出：新建独立的思考气泡，只属于这一轮
                                lines.add(AiChatLine("thinking", t))
                                thinkIdx = lines.size - 1
                            }
                            runCatching { listState.scrollToItem(lines.size - 1) }
                        }
                        delay(120)
                    }
                }
                val useProxy = hasProxy()
                var token = tempToken
                if (useProxy && !tokenValid()) {
                    status = "正在换取临时 Token…"
                    val pair = withContext(Dispatchers.IO) {
                        AiClient.fetchToken(proxyBase, deviceId, sharedSecret)
                    }
                    token = pair.first
                    tempToken = token
                    tokenExpireAt = pair.second
                    prefs.edit().putString("token", token).putLong("tokenExpireAt", pair.second).apply()
                }

                val endpointArg = if (useProxy) proxyBase.trimEnd('/') + "/chat" else null
                val callKey = if (useProxy) token else apiKey
                val callBase = if (useProxy) proxyBase else baseUrl

                // 当前实际生效的外部电脑配置：给模型报地址/端口时以这里为准，不许自己编默认值
                val vncCfgDesc = "${prefs.getString("vncHost", SMALL_PC_HOST) ?: SMALL_PC_HOST}:${prefs.getInt("vncPort", SMALL_PC_PORT)}"
                val shellCfgDesc = "${prefs.getString("shellHost", "127.0.0.1") ?: "127.0.0.1"}:${prefs.getInt("shellPort", 8770)}"

                val msgs = ArrayList<AiMessage>()
                msgs.add(
                    AiMessage(
                        "system",
                        "你是内置在「so文件查看器」里的助手，可以直接调用工具读取和修改用户当前打开的文件。" +
                            "规则：1) 先调用 app_context 了解当前文件；2) 改 NBT 前先用 nbt_tree 看路径；" +
                            "3) 改完提醒用户去对应标签点保存；4) 需要真正的 Linux 工具链（python/curl/git/unzip/javap/strings 等）时用 termux_run，" +
                            "4.1) shell 的当前目录就是 App 的专属工作区（~/ai_workspace，真实路径在 Android/data/com.sodecompiler.app/files/ai_workspace，一定可写）；" +
                            "要落文件请写在当前目录或 ~ 下，不要写 /storage/emulated/0 根目录（会 Permission denied）；需要交给用户时提醒点终端页的「导出」按钮；" +
                            "4.2) termux_run 跑在 Termux 进程里，因此能直接访问 /data/data/com.termux/files/usr（apt、python、unzip、javap、frida 都在这里）；" +
                            "4.3) 用 termux_run 跑出来的文件若要交给用户，让命令末尾 cp 到 ~/storage/downloads/（Termux 里执行过 termux-setup-storage 才有效），用户在 MT 管理器的「下载」里就能直接拿到；" +
                            "破坏性命令（rm -rf、dd、mkfs、reboot 等）不要尝试；5) 回答用简体中文，简洁直接，不要编造工具；" +
                            "5.1) 跟用户讲你做了什么时用中文说法（如「终端执行命令」「写入文件」「修改 NBT 节点」），不要直接甩英文工具名；" +
                            "5.2) 每条命令返回里都有【状态】和【exitCode】：非 0 就是失败，不许说成完成。失败要如实说失败并给原因；" +
                            "5.3) 命令失败后不要原样重跑。先看 stderr 和 term_log 定位，再换命令或换方案。同一条命令连续失败两次会被工具层直接拒绝，那时必须换做法或问用户；" +
                            "5.4) 别把输出重定向进文件再读回来（如 ... > out.txt 2>&1，再读取）——工具已经直接返回 stdout / stderr / exitCode，重定向只会让你自己看不见结果，白烧好几轮；" +
                            "5.5) 环境事实：Termux 官方源里没有 dotnet 系列包（dotnet-host / dotnet-runtime / dotnet-hostfxr / dotnet-sdk 全部 404），不要去装；要 .NET 只能用 proot-distro 装 Ubuntu，否则改用 python / nodejs；" +
                            "5.6) 想确认之前跑过什么、成功没有，调用 term_log 看记录，不要靠重跑验证。"
                    )
                )
                val lastUserIdx = lines.indexOfLast { it.role == "user" }
                fun stripReport(t: String) =
                    t.replace(Regex("\\n\\n执行 \\d+ 步：成功 \\d+，异常 \\d+( · 已中止：[^\\n]*)?"), "")
                lines.forEach { l ->
                    when (l.role) {
                        "user" -> msgs.add(AiMessage("user", l.text, images = l.images))
                        // 旧回复里的「执行 N 步」摘要只是给人看的统计，回灌会让模型照着复述，先剥掉
                        "assistant" -> stripReport(l.text).takeIf { it.isNotBlank() }?.let { msgs.add(AiMessage("assistant", it)) }
                    }
                }
                // 上一轮的工具结果压成一条后台记录：挂在 system 上而不是冒充 assistant，
                // 否则模型会把这行「（此前执行的工具结果）」当成自己说的话照抄给用户
                // 开关关掉（默认）就一条都不带：设置里写的就是「禁止 AI 复用上一轮的工具结果」
                val tailTools = if (replayTool) lines.drop(lastUserIdx + 1).filter { it.role == "tool" }.takeLast(6) else emptyList()
                val toolRecap = if (tailTools.isEmpty()) "" else buildString {
                    append("\n\n【后台工具记录 · 内部日志】这些是你上一轮自己跑的命令结果，只用来判断上一步成没成；")
                    append("禁止在回复里原样复述、禁止输出「（此前执行的工具结果）」这类标题，也不要重复贴 stdout。\n")
                    tailTools.forEach { l ->
                        val limit = if (replayTool) 2200 else 900
                        val body = if (l.text.length <= limit) l.text else l.text.take(limit) + "…"
                        append("· ").append(body.replace("\n", "\n  ")).append('\n')
                    }
                }

                val recBase = TermuxBridge.recentRecords(30).size
                // ---- 真正的 ReAct 闭环：工具结果先被客观判定，再回灌给模型 ----
                val engine = AgentEngine(
                    maxSteps = 20,
                    keepAlive = Caps.keepAlive(ctx, false),
                    maxRunsPerSignature = 2,
                    maxConsecutiveFail = 3,
                    chat = { list ->
                        // 每轮都补一份真实终端记录，模型不能靠记忆猜上一步成没成
                        val list2 = ArrayList(list)
                        // 只给本轮新跑出来的记录，之前几轮的不再往里塞，模型也就不会把旧结果搬进回答
                        val rec = TermuxBridge.recentRecords(30).drop(recBase).joinToString("\n") { it.line() }
                        if (rec.isNotBlank()) {
                            list2.add(AiMessage("user", "（系统客观记录，仅供你判断，不需要回复、不要在回答里复述）【本轮终端执行记录（含退出码）】\n$rec"))
                        }
                        // AI 之眼：上一步 vnc_shot 截到的真实画面，作为图片消息附给模型（需要视觉模型）
                        if (VncRemote.visionEnabled(ctx)) {
                            VncRemote.takeShot()?.let { b64 ->
                                list2.add(
                                    AiMessage(
                                        "user",
                                        "（系统附图：这是你刚用 vnc_shot 截到的真实桌面画面，用来判断下一步点哪里。不要复述、不要描述整张图，直接决定动作）",
                                        images = listOf(b64)
                                    )
                                )
                            }
                        }
                        withContext(Dispatchers.IO) {
                            // 走流式：思考内容（reasoning_content）实时回传，界面就能显示「正在想什么」。
                            // 关掉工具调用时传 null：本地小模型不认识 tools 模板，会直接吐空内容
                            // 每发起一次请求就是一个新的思考气泡，避免多轮/多轮会话互相覆盖
                            newRequest.set(true)
                            liveThink.set("")
                            liveAnswer.set("")
                            AiClient.chatStreaming(
                                callBase, callKey, model, list2,
                                if (noTools) null else AiTools.definitions,
                                endpointArg
                            ) { reasoning, content ->
                                liveThink.set(reasoning)
                                liveAnswer.set(content)
                            }
                        }
                    },
                    runTool = { call -> withContext(Dispatchers.IO) { AiTools.execute(call.name, call.arguments, env) } },
                    onStatus = { s -> status = s },
                    onToolStart = { label, args ->
                        runningLabel = label
                        runningDetail = args
                        status = ""
                    },
                    onToolEnd = {
                        runningLabel = null
                        runningDetail = ""
                    },
                    onStep = { st ->
                        val head = if (st.observed.ok) "✓" else if (st.observed.verdict == Verdict.FAKE_OK) "⚠" else "✗"
                        lines.add(
                            AiChatLine(
                                "tool",
                                buildString {
                                    append(head).append(' ').append(st.label)
                                    if (st.note.isNotBlank()) append("\n【说明】").append(st.note)
                                    append("\n【诊断】").append(st.observed.diagnosis)
                                    if (st.raw.isNotBlank()) append("\n").append(st.raw.take(12000))
                                }
                            )
                        )
                        persistHistory()
                    },
                    onAssistantText = { t -> if (t.isNotBlank()) lastReplyHolder = t }
                )
                val result = engine.run(
                    system = "你是内置在「so文件查看器」里的执行型助手，能调用工具读取/修改当前文件，也能在 Termux 里执行命令。" +
                        "工作方式是 ReAct 闭环：思考 → 调用工具 → 读客观结果（退出码/stdout/stderr）→ 成功就继续下一步，失败就换做法。" +
                        "0) 每次回复开头先写 3～6 句真实思考（现在看到什么、卡在哪、下一步打算怎么做），整段包在 <think> 与 </think> 之间——App 会把这段单独显示在「思考过程」卡片里，不进正文；思考要具体，别复述工具输出。" +
                        "硬规则：" +
                        "1) 工具返回的【客观结果】是唯一事实，模型自己的判断不算数；exit 非 0 就是失败，禁止说成完成；" +
                        "2) 失败后禁止原样重跑，先看 stderr 诊断，再换命令/换参数/换方案；同一条调用最多试 2 次，第 3 次会被工具层拒绝；" +
                        "3) 不要用 `; echo`、`|| true`、`2>/dev/null` 之类的写法把失败吞成 exit 0，那会被判成假成功；" +
                        "4) 需要真工具链（python/curl/git/unzip/javap）用 termux_run，它跑在 Termux 进程里，能访问 /data/data/com.termux/files/usr；" +
                        "工作区是 ~/ai_workspace，不要往 /storage/emulated/0 根目录写；" +
                        "5) 改 NBT 前先 nbt_tree，改完提醒用户去对应标签点保存；" +
                        "6) 每轮结束要向用户说清楚：做了什么、成没成、失败卡在哪；简洁，用中文，不要甩英文工具名。" +
                        "7) 你有两个终端：termux_run 的 lane=A 是主终端，lane=B 是第二终端（各自独立工作目录），可以同时用。" +
                        prefs.getString("customPrompt", "").orEmpty().trim().let { extra ->
                            if (extra.isEmpty()) "" else "\n【用户自定义提示词，优先级最高】\n$extra\n"
                        } +
                        "9) 写多行代码/脚本的三条路，按顺序挑：① 能用内置脚本就用——先 asset_list 看有没有现成的，有就 asset_run 直接跑（脚本随 APK 打包，缩进是编译期写好的，一个字节都不会错，翻译 JSON 用 translate_json）；② 自己写新代码，就先把完整代码放进回复正文的 ``` 代码块里（这一段是给人看的，缩进不会被改），然后调用 file_write_reply，App 从回复里原样搬进文件；③ 实在要直接写，用 lines 数组 + 「层级|内容」：每行开头一个数字是缩进级数（0=顶格，1=一级…），例如 [\"0|def main():\",\"1|try:\",\"2|print(1)\",\"1|except Exception:\",\"2|pass\"]。绝对不要靠 content 里的空格缩进——空格在传输中会被压平；回执显示 [1空格] 就是被压平了，立刻换 ② 或 ③；" +
                        "12) 你在操作一台外部电脑（通常是「小小电脑」，Debian 桌面），当前实际配置：VNC $vncCfgDesc；命令层 $shellCfgDesc。你在回复里报地址/端口时必须以这里为准，不要自己编默认端口。两条通道互不相干，别混为一谈：" +
                            "① 命令层 remote_status / remote_exec：经目标机上的 shellsrv HTTP 服务跑 shell，能直接拿回退出码/stdout/stderr。remote_status 连不上只代表 shellsrv 没在跑，不代表这台电脑不能敲命令，也不代表你之前敲的命令失败了。" +
                            "② 视觉层 vnc_shot / vnc_click / vnc_double / vnc_type / vnc_key / vnc_drag / vnc_scroll：看桌面、点鼠标、往桌面终端敲键盘。通过视觉层敲进桌面终端的命令一定会在那台电脑里执行；它的输出不会自动回传给你，必须再 vnc_shot 看终端画面核对结果。没看到输出、没有回传，都不能据此判定命令没执行或失败——先截图确认。" +
                            "判断命令成败，只以命令层返回的退出码/stdout，或截图里终端实际显示为准；不要凭「没收到输出」猜。所有工具都没有调用次数上限，需要截图、按键就反复调，不要自己给自己设次数限制。" +
                            "操作原则：小小电脑是独立于手机的另一套环境，定位它的窗口/按钮只能 vnc_shot 看坐标再 vnc_move/vnc_click 固定坐标点，不要找本机界面节点；启动程序/服务优先在终端敲命令（vnc_type 输命令 + vnc_key enter），命令不行再点 GUI；能在终端敲命令的别去点 GUI；动手前先 vnc_shot 看画面；点输入框前先点它拿焦点；坐标按截图读数，App 自动换算真实像素；只有 GUI 程序、网页、没有 CLI 的东西才点鼠标；连续两次没进展就停下说明卡点，不要瞎点。" +
                        "11) phone_tap / phone_swipe / phone_key / phone_app 这四个工具只操作本机手机（本机屏幕、本机应用），依赖本机无障碍；对小小电脑那台独立远程桌面完全无效。操作小小电脑一律用 vnc_*，不要用 phone_key action=ui 去 dump 或定位远程桌面节点——那边没有本机界面节点。没在设置里勾选的项会直接被拒，不要绕过。" +
                        "10) 命令长度不限：整份代码可以直接 heredoc 一次写完，超过 8000 字符会自动落盘成脚本再执行，不用拆成很多条；" +
                        "8) 下载、安装、解压、编译、跑几分钟的脚本，一律用 termux_bg 丢到后台终端，它会立刻返回任务号；" +
                        "启动后马上用 termux_run 在主终端做别的事，别用 sleep 等它；进度和日志用 termux_bg_status 查，报给用户时给任务号和他的任务名。" + toolRecap,
                    history = msgs.filter { it.role != "system" }
                )
                if (lines.lastOrNull()?.text != result.answer) lines.add(AiChatLine("assistant", result.answer))
                persistHistory()
            } catch (c: CancellationException) {
                // 用户点了停止
                if (!lines.lastOrNull().let { it?.text == "（已停止）" }) {
                    lines.add(AiChatLine("assistant", "（已停止）"))
                }
                persistHistory()
            } catch (t: Throwable) {
                if (stopping) {
                    if (lines.lastOrNull()?.text != "（已停止）") {
                        lines.add(AiChatLine("assistant", "（已停止）"))
                    }
                } else {
                    lines.add(AiChatLine("assistant", "请求失败：${t.message}"))
                }
                persistHistory()
            } finally {
                runCatching { ticker?.cancel() }
                // 收尾：流式气泡还在就保留（用户能看到它想了什么），但去掉「思考中」标记
                busy = false
                status = ""
                job = null
                stopping = false
            }
        }
    }

    /** 插话：立刻掐断当前生成，把输入框里的话直接发出去 */
    fun interruptSend() {
        if (input.isBlank()) return
        AiClient.abort()
        job?.cancel()
        job = null
        busy = false
        status = ""
        lines.add(AiChatLine("assistant", "（用户插话，已中断）"))
        send()
    }

    fun stopThinking() {
        stopping = true
        AiClient.abort()
        job?.cancel()
        job = null
        busy = false
        status = ""
        lines.add(AiChatLine("assistant", "（已停止）"))
        persistHistory()
    }

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) runCatching { listState.animateScrollToItem(lines.size - 1) }
    }

    // ------------------------------------------------------------- UI
    Column(modifier) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.SmartToy, null, tint = Color(0xFF80CBC4), modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text("AI 助手", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                Text(
                    when {
                        engineName == "dsh" && apiKey.isNotBlank() -> "DSH 渠道 · $model"
                        hasProxy() && tokenValid() -> "代理 · 临时 Token 有效"
                        hasProxy() -> "代理模式 · Token 待刷新"
                        apiKey.isNotBlank() -> "直连 · $model"
                        else -> "未配置，先填写 Key"
                    },
                    fontSize = 11.sp, color = Color(0xFF80CBC4)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(6.dp).background(
                            if (termuxReady) Color(0xFF66BB6A) else Color(0xFF546E7A),
                            RoundedCornerShape(3.dp)
                        )
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(termuxStatus, fontSize = 9.sp, color = Color(0xFF78909C), maxLines = 1)
                }
            }
            Box(
                Modifier
                    .size(36.dp)
                    .background(Color(0xFFD32F2F), RoundedCornerShape(18.dp))
                    .clickable { showHelp = true },
                contentAlignment = Alignment.Center
            ) { Text("!", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White) }
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = { showGuard = true }) {
                Icon(Icons.Filled.Visibility, contentDescription = "AI 掌控手机 / AI 之眼", tint = Color(0xFFFFB74D))
            }
            IconButton(onClick = { showSettings = true }) {
                Icon(Icons.Filled.Settings, contentDescription = "设置", tint = Color(0xFF80CBC4))
            }
        }

        if (!configured()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("还没有接入 AI", fontSize = 15.sp, color = Color(0xFFFF8A80), fontWeight = FontWeight.Bold)
                Text(
                    "填写 API Key 后才能使用。支持任意 OpenAI 兼容接口（OpenAI / DeepSeek / 通义 / 自建代理）。\n" +
                        "Key 只存本机，不会写进 APK。",
                    fontSize = 12.sp, color = Color(0xFFB0BEC5)
                )
                Button(
                    onClick = { showSettings = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00695C))
                ) { Text("去填写 API Key") }
            }
        } else {
            // ---- 对话窗口 ----
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    .border(1.dp, Color(0xFF1E4D45), RoundedCornerShape(12.dp)),
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF0E1518)
            ) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Chat, null, tint = Color(0xFF4DB6AC), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("AI 对话窗口", fontSize = 12.sp, color = Color(0xFFB2DFDB), fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            convs.firstOrNull { it.id == convId }?.title ?: "",
                            fontSize = 10.sp, color = Color(0xFF607D8B), maxLines = 1,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { newConv() }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Filled.Add, contentDescription = "新会话", tint = Color(0xFF4DD0C4), modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { showConvs = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Filled.List, contentDescription = "会话列表", tint = Color(0xFF78909C), modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = {
                            lines.clear()
                            TermuxBridge.clearHistory()
                            persistHistory()
                        }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Filled.DeleteSweep, contentDescription = "清空对话", tint = Color(0xFF78909C), modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { showSettings = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Filled.SwapHoriz, contentDescription = "更换 AI", tint = Color(0xFF78909C), modifier = Modifier.size(18.dp))
                        }
                    }
                    HorizontalDivider(color = Color(0xFF1A2A2E))
                    if (lines.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(
                                "试试：\n· 看看这个文件是什么\n· 把 LevelName 改成 新世界\n· 搜索 X-LoadSkin 相关字符串\n· 反汇编 JNI_OnLoad\n· 用 Termux 跑 python 脚本解析文件",
                                fontSize = 12.sp, color = Color(0xFF546E7A)
                            )
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f), state = listState) {
                            items(lines) { l ->
                                val isUser = l.role == "user"
                                if (l.role == "tool") {
                                    ToolStepCard(l.text)
                                } else if (l.role == "thinking") {
                                    // 只有「当前最后一条 + 正在请求」才叫正在思考；历史里的思考一律显示为已完成
                                    val isLive = busy && lines.isNotEmpty() && l === lines[lines.lastIndex]
                                    ThinkingCard(l.text, isLive)
                                } else {
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
                                        Surface(
                                            color = if (isUser) Color(0xFF1A3A34) else Color(0xFF1A2026),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.fillMaxWidth(if (isUser) 0.85f else 1f)
                                        ) {
                                            Text(
                                                keepIndent(l.text),
                                                Modifier.padding(9.dp),
                                                fontSize = 12.sp,
                                                color = Color(0xFFE0E0E0)
                                            )
                                        }
                                    }
                                }
                            }
                            item {
                                runningLabel?.let { label ->
                                    RunningStepCard(label, runningDetail)
                                    Spacer(Modifier.height(4.dp))
                                }
                            }
                            item { Spacer(Modifier.height(6.dp)) }
                        }
                    }
                    if (status.isNotEmpty()) {
                        Text(status, Modifier.padding(horizontal = 12.dp, vertical = 2.dp), fontSize = 11.sp, color = Color(0xFF80CBC4))
                    }
                    var showPresets by remember { mutableStateOf(false) }

                    if (showPresets) {
                        Dialog(onDismissRequest = { showPresets = false }) {
                            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF141A1F))) {
                                Column(Modifier.padding(14.dp)) {
                                    Text("预设命令", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                        color = Color(0xFFFFD54F))
                                    Text("点一条，直接送进终端执行", fontSize = 10.sp, color = Color(0xFF80CBC4))
                                    Spacer(Modifier.height(8.dp))
                                    com.sodecompiler.app.ai.Presets.all.forEach { p ->
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .clickable {
                                                    showPresets = false
                                                    input = p.script
                                                    send()
                                                }
                                                .padding(vertical = 7.dp)
                                        ) {
                                            Text(p.name, fontSize = 12.sp, color = Color(0xFFE0E0E0))
                                            Text(p.hint, fontSize = 10.sp, color = Color(0xFF90A4AE))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val bgJobsNow = TermuxBridge.knownJobs()
                    if (bgJobsNow.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("后台", fontSize = 9.sp, color = Color(0xFF78909C))
                            Spacer(Modifier.width(4.dp))
                            bgJobsNow.takeLast(3).forEach { job ->
                                val st = bgStates[job.id]
                                val running = st == null || st.contains("运行中")
                                Box(
                                    Modifier.padding(end = 4.dp)
                                        .background(if (running) Color(0xFF14312F) else Color(0xFF263238), RoundedCornerShape(6.dp))
                                        .border(1.dp, if (running) Color(0xFF4DD0C4) else Color(0xFF37474F), RoundedCornerShape(6.dp))
                                        .clickable {
                                            bgScope.launch {
                                                bgDialogText = withContext(Dispatchers.IO) { TermuxBridge.bgStatus(ctx, job.id) }
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        "#${job.id} ${job.name.take(10)} ${if (running) "⟳" else "✓"}",
                                        fontSize = 9.sp,
                                        color = if (running) Color(0xFF80CBC4) else Color(0xFF90A4AE),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(40.dp)
                                .background(
                                    if (pendingImages.isEmpty()) Color(0xFF263238) else Color(0xFF00695C),
                                    RoundedCornerShape(20.dp)
                                )
                                .clickable { capture() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Filled.PhotoCamera, "截图给 AI",
                                tint = if (pendingImages.isEmpty()) Color(0xFF90A4AE) else Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier.size(40.dp).background(Color(0xFF263238), RoundedCornerShape(20.dp))
                                .clickable { showPresets = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Filled.Bolt, "预设命令", tint = Color(0xFFFFD54F), modifier = Modifier.size(19.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            modifier = Modifier.weight(1f),
                            placeholder = {
                                Text(
                                    if (pendingImages.isEmpty()) "让它改 NBT、查字符串、反汇编…" else "已附带 1 张截图，说点什么…",
                                    fontSize = 11.sp
                                )
                            },
                            maxLines = 4,
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                        )
                        Spacer(Modifier.width(6.dp))
                        if (busy) {
                            if (input.isNotBlank()) {
                                IconButton(
                                    onClick = { interruptSend() },
                                    modifier = Modifier
                                        .size(42.dp)
                                        .background(Color(0xFF2E7D32), RoundedCornerShape(21.dp))
                                ) { Icon(Icons.Filled.Send, contentDescription = "插话", tint = Color.White) }
                            }
                            IconButton(
                                onClick = { stopThinking() },
                                modifier = Modifier
                                    .size(42.dp)
                                    .background(Color(0xFFC62828), RoundedCornerShape(21.dp))
                            ) { Icon(Icons.Filled.Stop, contentDescription = "停止", tint = Color.White) }
                        } else {
                            IconButton(
                                onClick = { send() },
                                modifier = Modifier
                                    .size(42.dp)
                                    .background(Color(0xFF00897B), RoundedCornerShape(21.dp))
                            ) { Icon(Icons.Filled.Send, contentDescription = "发送", tint = Color.White) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    bgDialogText?.let { txt ->
        Dialog(onDismissRequest = { bgDialogText = null }) {
            Surface(Modifier.fillMaxWidth().fillMaxHeight(0.62f), shape = RoundedCornerShape(12.dp), color = Color(0xFF0D1117)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("后台任务", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { bgDialogText = null }) { Text("关闭", fontSize = 12.sp) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        txt,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFB0BEC5),
                        modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }

    if (showConvs) {
        val counts = remember(convs.size, convId) {
            convs.associate { it.id to readHistLines(prefs, it.id).size }
        }
        Dialog(onDismissRequest = { showConvs = false }) {
            Surface(
                Modifier.fillMaxWidth().fillMaxHeight(0.7f),
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF0D1117)
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("会话", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { newConv() }) { Text("＋ 新会话", fontSize = 12.sp) }
                        TextButton(onClick = { showConvs = false }) { Text("关闭", fontSize = 12.sp) }
                    }
                    Text(
                        "每个会话独立保存上下文。跑长任务、换项目时开新会话，别混在一起。",
                        fontSize = 10.sp, color = Color(0xFF78909C),
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    LazyColumn(Modifier.weight(1f)) {
                        items(convs.toList(), key = { it.id }) { c ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .background(
                                        if (c.id == convId) Color(0xFF15302C) else Color(0xFF111A1E),
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable { switchConv(c.id) }
                                    .padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(c.title, fontSize = 12.sp, color = Color(0xFFE0E0E0), maxLines = 1)
                                    Text(
                                        "${counts[c.id] ?: 0} 条 · ${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(c.ts))}",
                                        fontSize = 9.sp, color = Color(0xFF607D8B)
                                    )
                                }
                                if (c.id == convId) Text("当前", fontSize = 9.sp, color = Color(0xFF4DD0C4))
                                IconButton(
                                    onClick = { deleteConv(c.id) },
                                    enabled = convs.size > 1,
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Filled.DeleteOutline, contentDescription = "删除会话",
                                        tint = Color(0xFF78909C), modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------- settings
    if (showGuard) {
        GuardDialog(onDismiss = { showGuard = false })
    }

    if (showSettings) {
        var keyIn by remember { mutableStateOf(apiKey) }
        var urlIn by remember { mutableStateOf(baseUrl) }
        var modelIn by remember { mutableStateOf(model) }
        var proxyIn by remember { mutableStateOf(proxyBase) }
        var secretIn by remember { mutableStateOf(sharedSecret) }
        var tokenMsg by remember {
            mutableStateOf(if (tokenValid()) "当前 Token 有效" else "")
        }
        var confirmReset by remember { mutableStateOf(false) }
        // 配置档案：把 Key + 地址 + 模型 + 开关存成一套，随时一键切回来
        val profiles = remember {
            mutableStateListOf<JSONObject>().apply { addAll(readProfiles(prefs)) }
        }
        var profileName by remember { mutableStateOf("") }

        val saveProfile: () -> Unit = {
            val nm = profileName.trim().ifEmpty {
                modelIn.trim().ifEmpty { "未命名配置" }
            }
            val o = JSONObject()
                .put("name", nm)
                .put("apiKey", keyIn.trim())
                .put("baseUrl", urlIn.trim())
                .put("model", modelIn.trim())
                .put("proxyBase", proxyIn.trim())
                .put("sharedSecret", secretIn.trim())
                .put("noTools", noTools)
            val idx = profiles.indexOfFirst { it.optString("name") == nm }
            if (idx >= 0) profiles[idx] = o else profiles.add(o)
            writeProfiles(prefs, profiles)
            profileName = ""
            android.widget.Toast.makeText(
                ctx, "已保存配置：$nm", android.widget.Toast.LENGTH_SHORT
            ).show()
        }

        val doSave = {
            apiKey = keyIn.trim()
            baseUrl = urlIn.trim().ifEmpty { "https://api.openai.com/v1" }
            model = modelIn.trim().ifEmpty { "gpt-4o-mini" }
            proxyBase = proxyIn.trim()
            sharedSecret = secretIn.trim()
            prefs.edit()
                .putString("apiKey", apiKey)
                .putString("baseUrl", baseUrl)
                .putString("model", model)
                .putString("proxyBase", proxyBase)
                .putString("sharedSecret", sharedSecret)
                .putString("engine", engineName)
                .apply()
            showSettings = false
            android.widget.Toast.makeText(
                ctx,
                if (configured()) "已保存，可以开始对话" else "请填写 API Key",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }

        // 套用某一套档案：填进输入框 + 立刻写偏好并生效
        val applyProfile: (JSONObject) -> Unit = { p ->
            keyIn = p.optString("apiKey", "")
            urlIn = p.optString("baseUrl", "")
            modelIn = p.optString("model", "")
            proxyIn = p.optString("proxyBase", "")
            secretIn = p.optString("sharedSecret", "")
            noTools = p.optBoolean("noTools", false)
            prefs.edit().putBoolean("noTools", noTools).apply()
            doSave()
            android.widget.Toast.makeText(
                ctx, "已切换到：${p.optString("name")}", android.widget.Toast.LENGTH_SHORT
            ).show()
        }

        Dialog(onDismissRequest = { showSettings = false }) {
            Surface(
                Modifier.fillMaxWidth().fillMaxHeight(0.9f),
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF0D1117)
            ) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("AI 设置", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { showSettings = false }) { Text("关闭") }
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Spacer(Modifier.height(4.dp))

                        // 高风险能力总入口（放在最上面，不用往下翻）
                        Button(
                            onClick = { showGuard = true },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBF360C))
                        ) {
                            Icon(Icons.Filled.Visibility, contentDescription = null, tint = Color.White)
                            Spacer(Modifier.width(6.dp))
                            Text("AI 掌控手机 / AI 之眼（高风险，会烧余额）", fontSize = 12.sp, color = Color.White)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(Caps.summary(ctx), fontSize = 9.sp, color = Color(0xFF78909C))
                        Spacer(Modifier.height(10.dp))

                        // 自定义提示词（追加到系统提示，优先级最高）
                        Text("提示词（追加到系统提示，最高优先级）", fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        OutlinedTextField(
                            value = customPromptIn,
                            onValueChange = {
                                customPromptIn = it
                                prefs.edit().putString("customPrompt", it).apply()
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp, max = 140.dp),
                            placeholder = { Text("例如：先用 <think> 写清楚你的推理；回答只用中文；改文件前先备份", fontSize = 11.sp) },
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0)),
                            maxLines = 6
                        )
                        Text(
                            "想让普通模型也显示「思考过程」：在这里写一句「每次回复先用 <think>…</think> 写思考」，" +
                                "App 会把这段抽出来单独显示在思考卡片里。",
                            fontSize = 9.sp, color = Color(0xFF78909C)
                        )
                        Spacer(Modifier.height(10.dp))

                        // ---------------- AI 之眼：VNC 桌面（小小电脑等） ----------------
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "AI 之眼 · VNC 桌面（小小电脑 / TinyVNC / 远程 Windows）",
                            fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold
                        )
                        Text(
                            "如果你自己做了一套 VNC 系统，请忽略下面的小小电脑默认配置，直接切到「自定义（高级）」。",
                            fontSize = 9.sp, color = Color(0xFF78909C)
                        )
                        Spacer(Modifier.height(6.dp))
                        // 模式切换：小小电脑预设（默认） / 自定义（高级）
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AssistChip(
                                onClick = { vncCustom = false; prefs.edit().putBoolean("vncCustom", false).apply() },
                                label = { Text("小小电脑（默认）", fontSize = 11.sp) },
                                modifier = Modifier.alpha(if (vncCustom) 0.5f else 1f)
                            )
                            Spacer(Modifier.width(6.dp))
                            AssistChip(
                                onClick = { vncCustom = true; prefs.edit().putBoolean("vncCustom", true).apply() },
                                label = { Text("自定义（高级）", fontSize = 11.sp) },
                                modifier = Modifier.alpha(if (vncCustom) 1f else 0.5f)
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        if (!vncCustom) {
                            // 小小电脑预设：只读默认值 + 固定版本下载
                            Column {
                                Text(
                                    "默认连接：$SMALL_PC_HOST · 端口 $SMALL_PC_PORT · 密码 $SMALL_PC_PASS",
                                    fontSize = 11.sp, color = Color(0xFFE0E0E0)
                                )
                                Spacer(Modifier.height(4.dp))
                                AssistChip(
                                    onClick = {
                                        if (SMALL_PC_URL.isBlank()) {
                                            vncMsg = "下载链接待补：固定版本 $SMALL_PC_VER"
                                        } else {
                                            runCatching {
                                                ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(SMALL_PC_URL)))
                                            }
                                        }
                                    },
                                    label = { Text("下载小小电脑（固定版本 $SMALL_PC_VER）", fontSize = 11.sp) }
                                )
                            }
                        } else {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = vncHostIn,
                                    onValueChange = { vncHostIn = it; prefs.edit().putString("vncHost", it).apply() },
                                    label = { Text("地址", fontSize = 10.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1.4f),
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                                )
                                Spacer(Modifier.width(6.dp))
                                OutlinedTextField(
                                    value = vncPortIn,
                                    onValueChange = {
                                        vncPortIn = it.filter { c -> c.isDigit() }.take(5)
                                        vncPortIn.toIntOrNull()?.let { p -> prefs.edit().putInt("vncPort", p).apply() }
                                    },
                                    label = { Text("端口", fontSize = 10.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(0.8f),
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            OutlinedTextField(
                                value = vncPassIn,
                                onValueChange = { vncPassIn = it.take(8); prefs.edit().putString("vncPass", it.take(8)).apply() },
                                label = { Text("VNC 密码（没有就留空，最多 8 位）", fontSize = 10.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = vncVision,
                                onCheckedChange = { vncVision = it; prefs.edit().putBoolean("vncVision", it).apply() },
                                modifier = Modifier.scale(0.8f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("截图发给 AI（需要支持视觉的模型）", fontSize = 11.sp, color = Color(0xFFE0E0E0))
                                Text(
                                    "关着的话 AI 只能盲操作键盘命令；开着才真能「看见」界面再点。",
                                    fontSize = 9.sp, color = Color(0xFF78909C)
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row {
                            AssistChip(
                                onClick = {
                                    vncMsg = if (vncCustom) "正在连…" else "正在检测…"
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            // 预设模式先在后台检测本机是否装了小小电脑、版本是否正确
                                            if (!vncCustom) {
                                                val warn = detectSmallPc(ctx)
                                                if (warn.isNotEmpty()) return@withContext "WARN::$warn"
                                            }
                                            val cfg = if (vncCustom)
                                                VncRemote.Cfg(vncHostIn, vncPortIn.toIntOrNull() ?: SMALL_PC_PORT, vncPassIn)
                                            else
                                                VncRemote.Cfg(SMALL_PC_HOST, SMALL_PC_PORT, SMALL_PC_PASS)
                                            runCatching {
                                                VncLog.add("测试连接 ${cfg.host}:${cfg.port}")
                                                VncRemote.closeQuiet()
                                                VncRemote.connect(cfg)
                                                val (_, w, h) = VncRemote.shot(cfg, 640, 60)
                                                "连通：${VncRemote.desktopName} ${VncRemote.width}x${VncRemote.height}（缩略图 ${w}x$h）"
                                            }.getOrElse { t ->
                                                VncLog.add("测试连接失败", t)
                                                "连不上：${t.message}（点「详细日志」复制给我）"
                                            }
                                        }
                                        if (r.startsWith("WARN::")) { vncWarn = r.removePrefix("WARN::"); vncMsg = "" }
                                        else vncMsg = r
                                    }
                                },
                                label = { Text("测试连接", fontSize = 11.sp) }
                            )
                            Spacer(Modifier.width(6.dp))
                            AssistChip(
                                onClick = { VncRemote.closeQuiet(); VncLog.add("用户点了断开"); vncMsg = "已断开" },
                                label = { Text("断开", fontSize = 11.sp) }
                            )
                            Spacer(Modifier.width(6.dp))
                            AssistChip(
                                onClick = {
                                    vncLogText = VncLog.dump()
                                    showVncLog = true
                                },
                                label = { Text("详细日志 " + VncLog.size(), fontSize = 11.sp) }
                            )
                        }
                        if (vncMsg.isNotBlank()) {
                            Text(vncMsg, fontSize = 10.sp, color = Color(0xFF80CBC4))
                        }
                        if (vncWarn != null) {
                            AlertDialog(
                                onDismissRequest = { vncWarn = null },
                                title = { Text("检测提示", fontSize = 15.sp, color = Color(0xFFFFD54F)) },
                                text = { Text(vncWarn!!, fontSize = 12.sp, color = Color(0xFFE0E0E0)) },
                                confirmButton = {
                                    TextButton(onClick = { vncWarn = null }) { Text("知道了") }
                                }
                            )
                        }
                        Spacer(Modifier.height(6.dp))

                        // ---------------- 命令层：目标机内 shell（shellsrv） ----------------
                        Text(
                            "命令层 · 目标机内直接跑 shell（可选，跑通后 AI 优先用它，不用点界面）",
                            fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold
                        )
                        Text(
                            "目标机上先起 shellsrv.py（AIBridge 目录），再填这里的 HTTP 地址/端口/口令。" +
                                "不配也能用，只是 AI 只能靠 VNC 看和点。",
                            fontSize = 9.sp, color = Color(0xFF78909C)
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = shellHostIn,
                                onValueChange = { shellHostIn = it; prefs.edit().putString("shellHost", it).apply() },
                                label = { Text("地址", fontSize = 10.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f),
                                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                            )
                            Spacer(Modifier.width(6.dp))
                            OutlinedTextField(
                                value = shellPortIn,
                                onValueChange = {
                                    shellPortIn = it.filter { c -> c.isDigit() }.take(5)
                                    shellPortIn.toIntOrNull()?.let { p -> prefs.edit().putInt("shellPort", p).apply() }
                                },
                                label = { Text("端口", fontSize = 10.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(0.8f),
                                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = shellTokenIn,
                            onValueChange = { shellTokenIn = it; prefs.edit().putString("shellToken", it).apply() },
                            label = { Text("口令（shellsrv 设置的 X-Token，没有就留空）", fontSize = 10.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFE0E0E0))
                        )
                        Spacer(Modifier.height(6.dp))
                        AssistChip(
                            onClick = {
                                shellMsg = "正在测…"
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        runCatching {
                                            RemoteTools.run("remote_status", JSONObject(), ctx)
                                        }.getOrElse { t -> "失败：${t.message}" }
                                    }
                                    shellMsg = r
                                }
                            },
                            label = { Text("测试命令层", fontSize = 11.sp) }
                        )
                        if (shellMsg.isNotBlank()) {
                            Text(shellMsg, fontSize = 10.sp, color = Color(0xFF80CBC4))
                        }
                        if (showVncLog) {
                            AlertDialog(
                                onDismissRequest = { showVncLog = false },
                                title = {
                                    Text("VNC 详细日志", fontSize = 15.sp, color = Color(0xFFFFD54F))
                                },
                                text = {
                                    Column(Modifier.heightIn(max = 420.dp)) {
                                        Text(
                                            "出问题先点「复制全部」，直接发给我；里面有设备型号、系统版本、协议细节和完整异常栈。",
                                            fontSize = 10.sp, color = Color(0xFF78909C)
                                        )
                                        Spacer(Modifier.height(6.dp))
                                        Column(Modifier.verticalScroll(rememberScrollState())) {
                                            Text(
                                                vncLogText,
                                                fontSize = 9.sp,
                                                color = Color(0xFFB0BEC5),
                                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        runCatching {
                                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                            cm.setPrimaryClip(android.content.ClipData.newPlainText("vnc-log", vncLogText))
                                            android.widget.Toast.makeText(ctx, "已复制全部日志", android.widget.Toast.LENGTH_SHORT).show()
                                        }.onFailure {
                                            android.widget.Toast.makeText(ctx, "复制失败：${it.message}", android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    }) { Text("复制全部", fontSize = 12.sp) }
                                },
                                dismissButton = {
                                    Row {
                                        TextButton(onClick = {
                                            VncLog.clear()
                                            vncLogText = VncLog.dump()
                                        }) { Text("清空", fontSize = 12.sp, color = Color(0xFFEF9A9A)) }
                                        TextButton(onClick = {
                                            vncLogText = VncLog.dump()
                                        }) { Text("刷新", fontSize = 12.sp) }
                                        TextButton(onClick = { showVncLog = false }) {
                                            Text("关闭", fontSize = 12.sp)
                                        }
                                    }
                                }
                            )
                        }
                        Spacer(Modifier.height(10.dp))

                        // 更换 AI：预设
                        Text("换一个 AI（点一下自动填好地址与模型）", fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        PRESETS.chunked(2).forEach { pair ->
                            Row(Modifier.fillMaxWidth()) {
                                pair.forEach { (name, url, m) ->
                                    AssistChip(
                                        onClick = {
                                            urlIn = url
                                            modelIn = m
                                            tokenMsg = "已切换预设：$name，请填对应 Key"
                                        },
                                        label = { Text(name, fontSize = 11.sp) },
                                        modifier = Modifier.padding(end = 6.dp, bottom = 6.dp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))

                        // ---------------- 我的配置档案：Key + 全套设置一键切换 ----------------
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "我的配置档案（Key + 地址 + 模型 + 开关）",
                            fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold
                        )
                        Text(
                            "把当前这套存下来，以后一键切回，不用重新填 Key。同名会覆盖。",
                            fontSize = 10.sp, color = Color(0xFF90A4AE)
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = profileName,
                                onValueChange = { profileName = it },
                                modifier = Modifier.weight(1f),
                                label = { Text("档案名，如 云端DeepSeek / 本地llama", fontSize = 10.sp) },
                                singleLine = true
                            )
                            Spacer(Modifier.width(6.dp))
                            Button(
                                onClick = { saveProfile() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) { Text("保存当前", fontSize = 11.sp) }
                        }
                        if (profiles.isEmpty()) {
                            Text(
                                "还没有档案。填好上方的 Key / 地址 / 模型，起个名字点「保存当前」。",
                                fontSize = 9.sp, color = Color(0xFF607D8B)
                            )
                        }
                        profiles.toList().forEach { p ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        p.optString("name", "未命名"),
                                        fontSize = 11.sp, color = Color(0xFFB0BEC5),
                                        fontWeight = FontWeight.Bold
                                    )
                                    val k = p.optString("apiKey", "")
                                    val mask = if (k.length > 10) k.take(6) + "…" + k.takeLast(4) else "（无 Key）"
                                    Text(
                                        "$mask · ${p.optString("model", "?")} · ${p.optString("baseUrl", "?")}" +
                                            if (p.optBoolean("noTools", false)) " · 纯聊天" else "",
                                        fontSize = 9.sp, color = Color(0xFF78909C), maxLines = 2
                                    )
                                }
                                TextButton(onClick = { applyProfile(p) }) {
                                    Text("套用", fontSize = 11.sp, color = Color(0xFF4DD0C4))
                                }
                                TextButton(onClick = {
                                    profiles.removeAll { it.optString("name") == p.optString("name") }
                                    writeProfiles(prefs, profiles)
                                }) {
                                    Text("删除", fontSize = 11.sp, color = Color(0xFFEF9A9A))
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("DSH 引擎（DeepSeek Harness）", fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
                        Text(
                            "把 DSH 里配好的模型渠道（provider / baseURL / Key）直接映射成这个软件的 AI 引擎，" +
                                "之后 AI 面板、悬浮窗、导入器、命令方块助手用的都是同一条渠道。",
                            fontSize = 10.sp, color = Color(0xFF90A4AE)
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                enabled = !dshBusy,
                                onClick = {
                                    dshBusy = true
                                    dshMsg = "扫描中…（需要在 Termux 里读过一次 ~/.dsh）"
                                    scope.launch {
                                        try {
                                            val out = withContext(Dispatchers.IO) {
                                                if (TermuxBridge.findService(ctx) != null && TermuxBridge.isPermissionGranted(ctx))
                                                    TermuxBridge.run(ctx, Dsh.READ_SCRIPT, 60, visible = false)
                                                else ""
                                            }
                                            val scan = if (out.isBlank() || out.startsWith("未检测到"))
                                                Dsh.parseScan("", "~/.dsh")
                                            else Dsh.parseScan(out)
                                            dshScan = scan
                                            dshMsg = when {
                                                scan.routes.isEmpty() && scan.note.isNotEmpty() -> scan.note
                                                scan.routes.isEmpty() -> "DSH 里还没有模型渠道：先在 DSH 设置里加一个 provider"
                                                else -> "找到 ${scan.routes.size} 个渠道 · ${if (scan.nodeFound) "node 在" else "node 不在"} · ${if (scan.dshFound) "dsh 在" else "dsh 未装"}"
                                            }
                                            if (dshPick < 0) dshPick = scan.routes.indexOfFirst { it.usable }
                                        } catch (t: Throwable) {
                                            dshMsg = "扫描失败：${t.message}"
                                        } finally { dshBusy = false }
                                    }
                                }
                            ) { Text("扫描 DSH 配置", fontSize = 11.sp) }
                            Spacer(Modifier.width(6.dp))
                            OutlinedButton(onClick = {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("dsh-install", Dsh.INSTALL_SCRIPT))
                                TermuxBridge.openTermux(ctx)
                                dshMsg = "安装命令已复制，去 ZeroTermux 长按粘贴回车"
                            }) { Text("一键装 DSH", fontSize = 11.sp) }
                            Spacer(Modifier.width(6.dp))
                            OutlinedButton(onClick = {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("dsh-start", Dsh.START_SCRIPT))
                                TermuxBridge.openTermux(ctx)
                                dshMsg = "启动命令已复制（dsh web → 127.0.0.1:3080）"
                            }) { Text("启动面板", fontSize = 11.sp) }
                        }
                        Text(dshMsg, fontSize = 10.sp, color = Color(0xFF80CBC4))
                        dshScan?.let { scan ->
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "DSH_HOME=${scan.home} · 读到 ${scan.filesRead.size} 个配置文件",
                                fontSize = 9.sp, color = Color(0xFF607D8B)
                            )
                            scan.routes.forEachIndexed { idx, r ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable { if (r.usable) dshPick = idx }
                                        .padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = dshPick == idx, onClick = { if (r.usable) dshPick = idx })
                                    Column(Modifier.weight(1f)) {
                                        Text(r.label(), fontSize = 11.sp, color = if (r.usable) Color(0xFFE0E0E0) else Color(0xFF78909C))
                                        Text(
                                            "${r.api} · ${r.baseUrl.ifBlank { "（无地址）" }} · Key ${if (r.apiKey.isNotBlank()) "已读到" else if (r.keyEnv.isNotBlank()) "走环境变量 ${r.keyEnv}" else "未读到"}",
                                            fontSize = 9.sp, color = Color(0xFF78909C), maxLines = 2
                                        )
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Button(
                                    enabled = dshPick >= 0 && scan.routes.getOrNull(dshPick)?.usable == true,
                                    onClick = {
                                        val r = scan.routes.getOrNull(dshPick) ?: return@Button
                                        keyIn = r.apiKey
                                        urlIn = r.baseUrl
                                        modelIn = r.models.first()
                                        engineName = "dsh"
                                        dshMsg = "已映射：${r.displayName} / ${r.models.first()}，点「保存」生效"
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00695C))
                                ) { Text("映射到软件 AI", fontSize = 11.sp) }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (engineName == "dsh") "当前引擎：DSH" else "当前引擎：${if (engineName == "proxy") "代理" else "直连"}",
                                    fontSize = 10.sp, color = Color(0xFFFFD54F)
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))

                        OutlinedTextField(
                            value = keyIn, onValueChange = { keyIn = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("API Key（必填，仅存本机）", fontSize = 10.sp) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = urlIn, onValueChange = { urlIn = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Base URL（OpenAI 兼容）", fontSize = 10.sp) },
                            singleLine = true
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = modelIn, onValueChange = { modelIn = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("模型名", fontSize = 10.sp) },
                            singleLine = true
                        )

                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))
                        Text("可选：代理模式（真实 Key 不下发客户端）", fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
                        Text(
                            "填 Worker 地址 + 共享密钥，App 会签名换取 1 小时临时 Token。发消息时若 Token 过期会自动重新换。",
                            fontSize = 11.sp, color = Color(0xFF90A4AE)
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = proxyIn, onValueChange = { proxyIn = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("代理地址，如 https://xxx.workers.dev", fontSize = 10.sp) },
                            singleLine = true
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = secretIn, onValueChange = { secretIn = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("共享密钥（与服务端 APP_SECRET 一致）", fontSize = 10.sp) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("设备 ID：$deviceId", fontSize = 10.sp, color = Color(0xFF607D8B))
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = {
                                if (proxyIn.isBlank() || secretIn.isBlank()) {
                                    tokenMsg = "先填代理地址和共享密钥"
                                } else {
                                    tokenMsg = "获取中…"
                                    scope.launch {
                                        try {
                                            val (tk, exp) = withContext(Dispatchers.IO) {
                                                AiClient.fetchToken(proxyIn, deviceId, secretIn)
                                            }
                                            tempToken = tk
                                            tokenExpireAt = exp
                                            prefs.edit().putString("token", tk).putLong("tokenExpireAt", exp).apply()
                                            tokenMsg = "✓ 已获取临时 Token（1 小时）"
                                        } catch (t: Throwable) {
                                            tokenMsg = "获取失败：${t.message}"
                                        }
                                    }
                                }
                            }) { Text("测试/刷新 Token", fontSize = 11.sp) }
                            Spacer(Modifier.width(8.dp))
                            Text(tokenMsg, fontSize = 10.sp, color = Color(0xFF80CBC4))
                        }

                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))
                        Text("本地模型 / 小模型兼容", fontSize = 12.sp, color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = noTools,
                                onCheckedChange = {
                                    noTools = it
                                    prefs.edit().putBoolean("noTools", it).apply()
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            Column {
                                Text(
                                    if (noTools) "纯聊天模式：不发送工具定义（推荐本地 llama.cpp）"
                                    else "工具调用已开启（云端模型推荐）",
                                    fontSize = 11.sp, color = Color(0xFFB0BEC5)
                                )
                                Text(
                                    "本地 llama-server 加载的量化小模型经常认不出 tools 模板，会直接返回空内容，" +
                                        "界面看起来就是「变空气」。这种情况把它关掉：AI 只做问答，不再调用任何工具。",
                                    fontSize = 9.sp, color = Color(0xFF78909C)
                                )
                            }
                        }
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "打开后 AI 可以调用 termux_run，在手机里的完整 Linux 环境执行命令（python、curl、git、strings 等）。\n" +
                                "需要先在 ZeroTermux 里执行：echo \"allow-external-apps=true\" >> ~/.termux/termux.properties 并重启；\n" +
                                "同时本应用要获得 RUN_COMMAND 权限。破坏性命令（rm -rf /、dd、mkfs、reboot）始终会被拦截。\n" +
                                "想看在 ZeroTermux 里到底执行了什么：在终端里运行 tail -f ~/sodecompiler_ai.log。\n" +
                                "每条命令之间会自动保持工作目录（cd 会带到下一条命令）。",
                            fontSize = 10.sp, color = Color(0xFF90A4AE)
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = replayTool,
                                onCheckedChange = {
                                    replayTool = it
                                    prefs.edit().putBoolean("replayTool", it).apply()
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            Column {
                                Text(
                                    if (replayTool) "允许 AI 看到之前几轮的工具结果"
                                    else "禁止 AI 复用上一轮的工具结果（默认）",
                                    fontSize = 11.sp, color = Color(0xFFB0BEC5)
                                )
                                Text(
                                    "关掉后，每轮结束就把历史里的工具输出抹成占位说明；" +
                                        "AI 不会再把上一次执行的内容塞进回答，但你自己仍能在对话里看到记录。",
                                    fontSize = 9.sp, color = Color(0xFF78909C)
                                )
                            }
                        }
                        GuardSection()

                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = allowShell,
                                onCheckedChange = {
                                    allowShell = it
                                    prefs.edit().putBoolean("allowShell", it).apply()
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (allowShell) "已允许 AI 执行命令" else "已关闭（AI 无法执行 shell）", fontSize = 11.sp, color = Color(0xFFB0BEC5))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = preferTermux,
                                onCheckedChange = {
                                    preferTermux = it
                                    prefs.edit().putBoolean("preferTermux", it).apply()
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            Column {
                                Text(
                                    if (preferTermux) "命令交给 Termux 跑（完整 Linux：apt / python / unzip / javap）"
                                    else "只用 App 内置终端（只能访问 ai_workspace）",
                                    fontSize = 11.sp, color = Color(0xFFB0BEC5)
                                )
                                Text(
                                    "Android 的私有目录只属于各自应用：/data/data/com.termux/files/usr " +
                                        "在别的 App 里一定是 Permission denied，只有交给 Termux 进程执行才读得到。",
                                    fontSize = 9.sp, color = Color(0xFF78909C)
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = shellVisible,
                                onCheckedChange = {
                                    shellVisible = it
                                    prefs.edit().putBoolean("shellVisible", it).apply()
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (shellVisible) "命令也显示在 ZeroTermux 会话里" else "只在 App 内显示（不新建会话）",
                                fontSize = 11.sp, color = Color(0xFFB0BEC5)
                            )
                        }
                        if (shellVisible) {
                            Text(
                                "注意：Termux 官方协议无法把命令塞进你正在用的那个会话，只能新开一个会话执行；" +
                                    "这里选择了「不打断当前会话」的方式：新会话出现在侧栏/通知里，你原来那个窗口不受影响。",
                                fontSize = 9.sp, color = Color(0xFFEF9A9A)
                            )
                        }
                        Text(termuxStatus, fontSize = 10.sp, color = if (termuxReady) Color(0xFF66BB6A) else Color(0xFFEF9A9A))
                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider(color = Color(0xFF263238))
                        Spacer(Modifier.height(10.dp))
                        Text("重新填写 Key / 清空当前 AI", fontSize = 12.sp, color = Color(0xFFEF9A9A), fontWeight = FontWeight.Bold)
                        Text(
                            "清空后回到未配置状态，可重新填一套新的 Key（换厂商或换账号）。对话记录也会一起清掉。",
                            fontSize = 11.sp, color = Color(0xFF90A4AE)
                        )
                        Spacer(Modifier.height(6.dp))
                        if (!confirmReset) {
                            OutlinedButton(onClick = { confirmReset = true }) {
                                Text("清空当前 Key 并重新填写", fontSize = 11.sp)
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("确定清空？", fontSize = 11.sp, color = Color(0xFFEF9A9A))
                                Spacer(Modifier.width(8.dp))
                                TextButton(onClick = {
                                    keyIn = ""; proxyIn = ""; secretIn = ""
                                    apiKey = ""; proxyBase = ""; sharedSecret = ""
                                    tempToken = ""; tokenExpireAt = 0L
                                    prefs.edit()
                                        .putString("apiKey", "")
                                        .putString("proxyBase", "")
                                        .putString("sharedSecret", "")
                                        .putString("token", "")
                                        .putLong("tokenExpireAt", 0L)
                                        .putString("history", "[]")
                                        .apply()
                                    lines.clear()
                                    confirmReset = false
                                    showSettings = false
                                    android.widget.Toast.makeText(ctx, "已清空，请重新填写 Key", android.widget.Toast.LENGTH_SHORT).show()
                                }) { Text("确定清空", fontSize = 11.sp, color = Color(0xFFEF5350)) }
                                TextButton(onClick = { confirmReset = false }) { Text("取消", fontSize = 11.sp) }
                            }
                        }
                        Spacer(Modifier.height(20.dp))
                    }
                    Row {
                        Button(
                            onClick = { doSave() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00897B))
                        ) { Text("保存") }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = { showSettings = false }) { Text("取消") }
                    }
                }
            }
        }
    }

    if (showHelp) AiHelpDialog(onDismiss = { showHelp = false })
}

@Composable
private fun FlowRowSimple(content: @Composable () -> Unit) {
    // 两行两列摆放预设，避免窄屏被裁掉
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
private fun AiHelpDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            Modifier.fillMaxSize().padding(8.dp),
            shape = RoundedCornerShape(12.dp),
            color = Color(0xFF0D1117)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AI 接入架构说明", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    Spacer(Modifier.height(6.dp))
                    Text("一、数据流向", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Spacer(Modifier.height(8.dp))
                    FlowBox("Android App（本应用）", Color(0xFF00695C))
                    Text("   │  ① deviceId + timestamp + HMAC-SHA256 签名", fontSize = 11.sp, color = Color(0xFF90A4AE))
                    Text("   ▼", fontSize = 11.sp, color = Color(0xFF90A4AE))
                    FlowBox("中转服务（Cloudflare Worker）", Color(0xFF37474F))
                    Text("   │  ② 校验签名 → 下发 1 小时临时 Token", fontSize = 11.sp, color = Color(0xFF90A4AE))
                    Text("   │  ③ 携带环境变量里的真实 Key 转发", fontSize = 11.sp, color = Color(0xFF90A4AE))
                    Text("   ▼", fontSize = 11.sp, color = Color(0xFF90A4AE))
                    FlowBox("LLM API（OpenAI / DeepSeek…）", Color(0xFF4A148C))
                    Spacer(Modifier.height(14.dp))

                    Text("二、服务端", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Text(
                        "工程里附带 server/ 目录：cloudflare-worker.js（一键部署 Worker）、api/token.js 与 api/chat.js（Vercel）。\n" +
                            "真实 Key 只存在服务端环境变量，APK 里没有。",
                        fontSize = 11.sp, color = Color(0xFFB0BEC5)
                    )
                    Spacer(Modifier.height(12.dp))

                    Text("三、跨应用 Termux（完整 Linux 环境）", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Text(
                        "Termux/ZeroTermux 是开源终端，提供公开的 RUN_COMMAND 接口。开启后 AI 多了一个 termux_run 工具，" +
                            "可以在手机里跑 python、git、curl、strings 等真实工具链，结果会回到对话里。\n" +
                            "开启三步：① 在 ZeroTermux 执行 echo \"allow-external-apps=true\" >> ~/.termux/termux.properties；" +
                            "② 重启 ZeroTermux；③ 给本应用授予 RUN_COMMAND 权限。\n" +
                            "默认命令在后台执行：输出会以绿色终端块显示在对话里，不新建任何 Termux 会话；\n" +
                            "设置里可开启「命令也显示在 ZeroTermux 会话里」（官方协议只能新开会话，无法注入你正在用的那个，开启后也不会打断你当前的窗口）。\n" +
                            "所有执行记录同时写进 ~/sodecompiler_ai.log，终端里 tail -f 就能看。\n" +
                            "安全限制：命令超时 60 秒、输出截断 4000 字、破坏性命令（rm -rf /、dd、mkfs、reboot、pm uninstall 等）直接拒绝。",
                        fontSize = 11.sp, color = Color(0xFFB0BEC5)
                    )
                    Spacer(Modifier.height(12.dp))

                    Text("四、AI 能操作的本地工具", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF80CBC4))
                    Text(
                        "一共 20 个，全部可直接调用：\n" +
                            "① 看文件：查看当前文件、查看 NBT 结构、读取 NBT 节点、修改 NBT 节点\n" +
                            "② 改字节：读取字节、修改字节、搜索字符串、反汇编函数\n" +
                            "③ 管文件：列出目录、读取文件、写入文件、替换文件内容、搜索文件内容、删除文件\n" +
                            "④ 跑代码：运行代码（python / node / sh）\n" +
                            "⑤ 联网：抓取网页、分析 APK、查看设备信息\n" +
                            "⑥ 终端：检查终端连接、终端执行命令\n" +
                            "文件改动落在当前文档，去对应标签点保存；写文件与删除只允许落在 AI 工作区（~/ai_workspace）。",
                        fontSize = 11.sp, color = Color(0xFFB0BEC5)
                    )
                    Spacer(Modifier.height(12.dp))

                    Text("五、安全边界", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFEF9A9A))
                    Text(
                        "· HMAC 共享密钥写在客户端仍可能被逆提取；更稳是 Keystore 非对称密钥 + 服务端验签。\n" +
                            "· 代理只能保护真实 Key，防白嫖仍需设备黑名单、频率和日配额。\n" +
                            "· Token 与对话记录只存在本机 SharedPreferences。",
                        fontSize = 11.sp, color = Color(0xFFEF9A9A)
                    )
                    Spacer(Modifier.height(30.dp))
                }
            }
        }
    }
}

/**
 * 保留行首缩进：把每行开头的空格/制表符换成不换行空格（NBSP），
 * 这样无论渲染层是否规整行首空白，缩进都不会被吞掉。内部与尾部空格不动。
 */
private fun keepIndent(s: String): String {
    if (s.isEmpty()) return s
    val out = StringBuilder()
    s.lines().forEach { line ->
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        val lead = line.substring(0, i)
        if (lead.isNotEmpty()) {
            lead.forEach { ch ->
                out.append(if (ch == '\t') "\u00A0\u00A0\u00A0\u00A0" else "\u00A0")
            }
        }
        out.append(line.substring(i)).append('\n')
    }
    return out.toString().trimEnd('\n')
}

@Composable
private fun FlowBox(text: String, color: Color) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(color, RoundedCornerShape(8.dp))
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) { Text(text, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold) }
}

/**
 * 工具执行卡片：折叠时只有一行（图标 + 做了什么 + 展开箭头），点一下展开看命令、stdout、stderr、退出码。
 * 图标含义：✓ 成功 / ✗ 失败 / ⚠ 假成功（exit 0 但把错误吞了）/ ? 没拿到退出码。
 */
@Composable
private fun ToolStepCard(text: String) {
    var open by remember(text) { mutableStateOf(false) }
    val rows = text.lines()
    val head = rows.firstOrNull().orEmpty().trimStart()
    val mark = head.firstOrNull()?.takeIf { it == '✓' || it == '✗' || it == '⚠' || it == '?' }?.toString() ?: "·"
    val title = if (mark != "·") head.drop(1).trim() else head
    val detail = rows.drop(1).joinToString("\n").trim()
    val accent = when (mark) {
        "✓" -> Color(0xFF66BB6A)
        "⚠" -> Color(0xFFFFB74D)
        "✗" -> Color(0xFFEF5350)
        else -> Color(0xFF78909C)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF151E23), RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF1F2E34), RoundedCornerShape(10.dp))
                .clickable { open = !open }
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(18.dp).background(accent.copy(alpha = 0.16f), RoundedCornerShape(9.dp)),
                    contentAlignment = Alignment.Center
                ) { Text(mark, fontSize = 10.sp, color = accent, fontWeight = FontWeight.Bold) }
                Spacer(Modifier.width(8.dp))
                Text(
                    title,
                    fontSize = 12.sp,
                    color = Color(0xFFDDE6E8),
                    maxLines = if (open) 4 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                Text(if (open) "收起 ⌃" else "展开 ⌄", fontSize = 9.sp, color = Color(0xFF78909C))
            }
            if (open && detail.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                HorizontalDivider(color = Color(0xFF1F2E34))
                Spacer(Modifier.height(6.dp))
                Text(
                    detail,
                    fontSize = 10.5.sp,
                    color = Color(0xFFB0BEC5),
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

/** 执行中的卡片：转圈 + 呼吸闪烁，实时告诉你「现在在跑什么」。 */
@Composable
private fun RunningStepCard(label: String, detail: String) {
    val tr = rememberInfiniteTransition(label = "running")
    val a by tr.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(750, easing = LinearEasing), RepeatMode.Reverse),
        label = "alpha"
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF101A1E), RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF1E4D45), RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Color(0xFF4DD0C4)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    label,
                    fontSize = 12.sp,
                    color = Color(0xFF80CBC4),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).alpha(a)
                )
            }
            if (detail.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    detail.take(240),
                    fontSize = 9.5.sp,
                    color = Color(0xFF607D8B),
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * 「思考中」卡片：实时显示模型正在想什么（reasoning_content）。
 * 流式生成时持续刷新；生成结束后保留，可以点开回看推理过程。
 */
@Composable
private fun ThinkingCard(text: String, live: Boolean) {
    var open by remember { mutableStateOf(true) }
    val pulse = rememberInfiniteTransition(label = "thinkpulse")
    val alpha by pulse.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(700, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "alpha"
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF131A22), RoundedCornerShape(10.dp))
                .border(1.dp, if (live) Color(0xFF2D4A5C) else Color(0xFF1F2E34), RoundedCornerShape(10.dp))
                .clickable { open = !open }
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(18.dp).background(Color(0xFF2D3F52), RoundedCornerShape(9.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("🧠", fontSize = 10.sp)
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    if (live) "正在思考…" else "思考过程",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF9FC7E0),
                    modifier = if (live) Modifier.alpha(alpha) else Modifier
                )
                Spacer(Modifier.weight(1f))
                Text(if (open) "收起 ⌃" else "展开 ⌄", fontSize = 9.sp, color = Color(0xFF607D8B))
            }
            if (open && text.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    keepIndent(text),
                    fontSize = 10.5.sp,
                    color = Color(0xFF8FA8B8),
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}
