package com.sodecompiler.app

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.unit.sp
import com.sodecompiler.app.axml.AXmlParser
import com.sodecompiler.app.axml.AXmlWriter
import com.sodecompiler.app.decomp.FullDecompiler
import com.sodecompiler.app.disasm.Disassembler
import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.elf.ElfParser
import com.sodecompiler.app.elf.Symbol
import com.sodecompiler.app.ui.DEFAULT_HUE
import com.sodecompiler.app.ui.DEFAULT_LUM
import com.sodecompiler.app.ui.DEFAULT_SAT
import com.sodecompiler.app.ui.LocalPalette
import com.sodecompiler.app.ui.SettingsDialog
import com.sodecompiler.app.ui.UiPalette
import com.sodecompiler.app.ui.paletteOf
import com.sodecompiler.app.ui.TerminalPromptDialog
import com.sodecompiler.app.ui.DeskApp
import com.sodecompiler.app.ui.DeskAppPickerDialog
import com.sodecompiler.app.ui.DeskWin
import com.sodecompiler.app.ui.DesktopLayer
import com.sodecompiler.app.install.TerminalSetup
import com.sodecompiler.app.log.LogAnalyzer
import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtFile
import com.sodecompiler.app.structure.StructureDoc
import com.sodecompiler.app.structure.StructurePanel
import com.sodecompiler.app.structure.StructureViewState
import com.sodecompiler.app.structure.StructureParser
import com.sodecompiler.app.update.UpdateFeed
import com.sodecompiler.app.packer.PackerDetector
import com.sodecompiler.app.pseudo.PseudoGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private enum class Tab(val label: String) {
        Overview("概览"), Asm("汇编"), Pseudo("伪代码"), Full("完整转换"), Hex("十六进制"), Strings("字符串"), Decode("破译"), FileCrack("文件破译"), Manifest("清单"), Nbt("NBT"), Structure("结构"), Cmd("指令"), Float("悬浮窗"), Ai("AI"), Terminal("终端"), Remote("远程"), Frida("Frida"), Logs("日志")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全量反编译前台服务通知（Android 13+ 需要运行时授权）
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // Android 10 及以下：申请存储权限，让 AI 的终端结果能直接从 Download 目录回读
        if (android.os.Build.VERSION.SDK_INT <= 29) {
            val need = arrayOf(
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            if (need.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }) {
                requestPermissions(need, 2)
            }
        }
        // 崩溃时把堆栈写到 filesDir/crash_last.txt，方便定位（不再无迹可查）
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                java.io.File(filesDir, "crash_last.txt").writeText(
                    "time=" + java.util.Date() + "\nthread=" + t.name + "\n" + e.stackTraceToString()
                )
            }
            android.os.Process.killProcess(android.os.Process.myPid())
            kotlin.system.exitProcess(10)
        }
        if (getSharedPreferences("remote_ctrl", MODE_PRIVATE).getBoolean("keep", false)) {
            runCatching { com.sodecompiler.app.remote.RemoteKeepService.start(this) }
        }
        val initialUri = intent?.data
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF101418)) {
                    Box(Modifier.fillMaxSize()) {
                        App(initialUri)
                        UpdatePrompt()
                    }
                }
            }
        }
    }

    /** 启动即查官网 version.json：只认 channel=official，稳定版和测试包一律不提示 */
    @Composable
    private fun UpdatePrompt() {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var offer by remember { mutableStateOf<UpdateFeed.Offer?>(null) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("") }

        LaunchedEffect(Unit) {
            val o = withContext(Dispatchers.IO) { UpdateFeed.fetch() }
            if (o != null && o.versionCode > UpdateFeed.localVersionCode(ctx) &&
                !UpdateFeed.isSkipped(ctx, o.version)
            ) {
                offer = o
            }
        }

        offer?.let { o ->
            Dialog(onDismissRequest = { if (!busy) offer = null }) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                    color = Color(0xFF151B1F)
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text(
                            "发现正式版 v" + o.version,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF0F8F6)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "当前已出现正式版，请前往官网更新，也可以点下面直接更新。",
                            fontSize = 13.sp,
                            color = Color(0xFF8FA5A1),
                            lineHeight = 19.sp
                        )
                        if (o.note.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "本次更新：" + o.note,
                                fontSize = 12.5.sp,
                                color = Color(0xFFB9CCC8),
                                lineHeight = 18.sp
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            (if (o.sizeMb > 0) "包体 " + (("%.2f").format(o.sizeMb)) + " MB · " else "") +
                                "当前 v" + UpdateFeed.localVersionName(ctx),
                            fontSize = 11.5.sp,
                            color = Color(0xFF6E8581)
                        )
                        if (status.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(status, fontSize = 12.sp, color = Color(0xFFFFD54F))
                        }
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = {
                                busy = true
                                status = "正在下载…"
                                scope.launch {
                                    val f = UpdateFeed.download(ctx, o.apk)
                                    if (f != null) {
                                        status = "下载完成，正在打开安装…"
                                        if (!UpdateFeed.install(ctx, f)) status = "自动安装被系统拦了，请点「去官网更新」"
                                    } else {
                                        status = "下载失败，检查网络或去官网下载"
                                    }
                                    busy = false
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF4DD0C4),
                                contentColor = Color(0xFF06201D)
                            )
                        ) { Text(if (busy) "下载中…" else "立即更新", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { UpdateFeed.openSite(ctx) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("去官网更新", fontSize = 14.sp) }
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            onClick = { if (!busy) offer = null },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("取消", fontSize = 14.sp, color = Color(0xFF8FA5A1)) }
                        TextButton(
                            onClick = {
                                UpdateFeed.skipFor24h(ctx, o.version)
                                status = ""
                                offer = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("24 小时内不接受此更新", fontSize = 12.5.sp, color = Color(0xFF6E8581)) }
                    }
                }
            }
        }
    }

    /** Tab bar that drives a HorizontalPager (tap tab = animate pager). */
    @OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
    @Composable
    private fun TabBarRow(tab: Tab, pagerState: PagerState, scope: CoroutineScope, palette: UiPalette) {
        ScrollableTabRow(
            selectedTabIndex = tab.ordinal,
            containerColor = palette.surface,
            contentColor = palette.accent
        ) {
            Tab.entries.forEach { t ->
                Tab(selected = tab == t, onClick = {
                    scope.launch { pagerState.animateScrollToPage(t.ordinal) }
                }, text = {
                    Text(
                        if (t == Tab.Full) "完整转换⚡" else t.label,
                        fontWeight = if (t == Tab.Full) FontWeight.Bold else FontWeight.Normal,
                        color = if (t == Tab.Full) Color(0xFFFFD54F) else Color.Unspecified
                    )
                })
            }
        }
    }

    /** Mirror tab -> pager: when the tab changes programmatically (e.g. an
     *  external AXML file jumps to the Manifest tab), move the pager there. */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun syncTabToPager(tab: Tab, pagerState: PagerState) {
        LaunchedEffect(tab, pagerState) {
            if (pagerState.currentPage != tab.ordinal) {
                pagerState.scrollToPage(tab.ordinal)
            }
        }
    }

    /** Sync the tab state with the pager (swipe left/right changes tab).
     *  Follows currentPage so the tab indicator tracks the finger while
     *  swiping — the user always sees which tab they're heading to. */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun syncPagerTab(tab: Tab, onTabChange: (Tab) -> Unit, pagerState: PagerState) {
        LaunchedEffect(pagerState) {
            snapshotFlow { pagerState.currentPage }.collect { p ->
                val t = Tab.entries.getOrNull(p) ?: return@collect
                if (t != tab) onTabChange(t)
            }
        }
    }

    /** Page content host: one full page per tab, swipeable. Neighbour pages are
     *  pre-composed so switching feels instant and stable. */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun TabPager(
        pagerState: PagerState,
        modifier: Modifier = Modifier,
        content: @Composable (Tab) -> Unit
    ) {
        HorizontalPager(state = pagerState, modifier = modifier) { page ->
            val t = Tab.entries.getOrNull(page) ?: return@HorizontalPager
            key(t) { content(t) }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
    @Composable
    fun App(initialUri: Uri? = null) {
        var elf by remember { mutableStateOf<ElfFile?>(null) }
        var bytes by remember { mutableStateOf<ByteArray?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var selected by remember { mutableStateOf<Symbol?>(null) }
        var tab by remember { mutableStateOf(Tab.Overview) }
        var fullscreen by remember { mutableStateOf(false) }
        // 全屏 = 强制横屏 + 隐藏一切文字/按钮；退出回默认方向
        val setFullScreen: (Boolean) -> Unit = { on ->
            fullscreen = on
            this@MainActivity.requestedOrientation = if (on)
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            // 标准全屏：把状态栏和导航栏也收掉，退出时恢复
            runCatching {
                val wic = androidx.core.view.WindowCompat.getInsetsController(
                    this@MainActivity.window, this@MainActivity.window.decorView
                )
                if (on) {
                    wic.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                } else {
                    wic.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        // 兜底：某些机型在组合函数里直接设方向会被忽略，等窗口挂上后再设一次
        androidx.compose.runtime.LaunchedEffect(fullscreen) {
            kotlinx.coroutines.delay(80)
            runCatching {
                this@MainActivity.requestedOrientation = if (fullscreen)
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        androidx.activity.compose.BackHandler(enabled = fullscreen) { setFullScreen(false) }
        val scope = rememberCoroutineScope()

        var exportText by remember { mutableStateOf("") }
        var dirty by remember { mutableStateOf(false) }
        var fileName by remember { mutableStateOf("") }
        var externalLog by remember { mutableStateOf<Pair<String, String>?>(null) }
        var manifestText by remember { mutableStateOf<String?>(null) }
        var nbtDoc by remember { mutableStateOf<NbtDoc?>(null) }
        var nbtFileName by remember { mutableStateOf("") }

        // ---- 外观（配色）----
        val themePrefs = remember { getSharedPreferences("ui_theme", MODE_PRIVATE) }
        var themeHue by remember { mutableStateOf(themePrefs.getFloat("hue", DEFAULT_HUE)) }
        var themeSat by remember { mutableStateOf(themePrefs.getFloat("sat", DEFAULT_SAT)) }
        var themeLum by remember { mutableStateOf(themePrefs.getFloat("lum", DEFAULT_LUM)) }
        var showSettings by remember { mutableStateOf(false) }
        val palette = paletteOf(themeHue, themeSat, themeLum)

        // ---- 桌面窗口（可重复打开、随便拖、点 × 才关）----
        val density = LocalDensity.current
        val wins = remember { mutableStateListOf<DeskWin>() }
        var winSeq by remember { mutableStateOf(0L) }
        var showDeskPicker by remember { mutableStateOf(false) }
        fun px(v: Float): Float = with(density) { v.dp.toPx() }
        fun openWin(key: String, title: String) {
            winSeq += 1
            val n = wins.size
            val shift = 14f * (n % 7)
            wins.add(
                DeskWin(
                    id = winSeq,
                    key = key,
                    title = title,
                    x = px(20f) + shift,
                    y = px(96f) + shift,
                    w = px(330f),
                    h = px(470f)
                )
            )
            showDeskPicker = false
        }
        fun closeWin(id: Long) {
            wins.removeAll { it.id == id }
        }
        fun moveWin(id: Long, dx: Float, dy: Float) {
            val i = wins.indexOfFirst { it.id == id }
            if (i >= 0) wins[i] = wins[i].copy(x = wins[i].x + dx, y = wins[i].y + dy)
        }
        fun resizeWin(id: Long, dx: Float, dy: Float) {
            val i = wins.indexOfFirst { it.id == id }
            if (i >= 0) {
                val w = wins[i]
                wins[i] = w.copy(
                    w = (w.w + dx).coerceAtLeast(px(220f)),
                    h = (w.h + dy).coerceAtLeast(px(260f))
                )
            }
        }
        fun focusWin(id: Long) {
            val i = wins.indexOfFirst { it.id == id }
            if (i >= 0 && i != wins.lastIndex) {
                val w = wins.removeAt(i)
                wins.add(w)
            }
        }

        // ---- 手机终端（Termux/ZeroTermux）检测 ----
        var termLabel by remember { mutableStateOf<String?>(null) }
        var showTermPrompt by remember { mutableStateOf(false) }
        var termBusy by remember { mutableStateOf(false) }
        var termProgress by remember { mutableStateOf(0) }
        var termMessage by remember { mutableStateOf("") }

        // 悬浮窗点「文件」时直接把这个窗口铺出来
        LaunchedEffect(Unit) {
            val k = intent?.getStringExtra("open_window")
            if (!k.isNullOrEmpty()) {
                val t = when (k) {
                    "files" -> "文件"
                    "crack" -> "文件破译"
                    "nbt" -> "NBT 编辑"
                    "structure" -> "结构 3D"
                    "terminal" -> "终端"
                    "ai" -> "AI 助手"
                    "logs" -> "日志分析"
                    else -> null
                }
                if (t != null) openWin(k, t)
                intent?.removeExtra("open_window")
            }
        }

        LaunchedEffect(Unit) {
            val found = withContext(Dispatchers.IO) { TerminalSetup.find(this@MainActivity) }
            termLabel = found?.label
            if (found == null && !TerminalSetup.isSnoozed(this@MainActivity)) showTermPrompt = true
        }

        var structureDoc by remember { mutableStateOf<StructureDoc?>(null) }
        var structureSeq by remember { mutableStateOf(0) }
        // 视图状态提到这里，切标签页不会丢、也不用重新确认
        val structureView = remember { StructureViewState() }
        /** SAF 的 lastPathSegment 常是 "msf:123" 这类 ID，取真实文件名要靠 DISPLAY_NAME */
        fun displayNameOf(u: Uri): String = try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                ?: u.lastPathSegment ?: ""
        } catch (t: Throwable) {
            u.lastPathSegment ?: ""
        }

        /** 「结构」标签导出/复制时用的纯文本摘要 */
        fun structureText(): String {
            val d = structureDoc ?: return "(未打开结构文件)"
            val sb = StringBuilder()
            sb.appendLine("版本：${d.edition}")
            sb.appendLine("文件：${d.fileName}")
            sb.appendLine("尺寸：${d.sx} × ${d.sy} × ${d.sz}")
            sb.appendLine("方块数：${d.count}（非空气 ${d.solidCount}）")
            sb.appendLine("类型数：${d.palette.size}")
            sb.appendLine()
            sb.appendLine("[调色板]")
            d.palette.forEachIndexed { i, n -> sb.appendLine("  $i  ${n.removePrefix("minecraft:")}") }
            sb.appendLine()
            sb.appendLine("[方块分布]")
            d.typeCountMap().entries.sortedByDescending { it.value }
                .forEach { (st, n) -> sb.appendLine("  ${d.shortName(st)}  ×$n") }
            return sb.toString()
        }

        fun reloadFromBytes(src: ByteArray) {
            bytes = src
            try {
                elf = ElfParser.parse(src)
                error = null
                dirty = false
            } catch (t: Throwable) {
                error = "重新解析失败: ${t.message}"
            }
        }

        // Handle "open with" from file managers (VIEW intent): .so -> ELF view,
        // anything else -> log analyzer. Never crash on weird files.
        LaunchedEffect(initialUri) {
            if (initialUri == null) return@LaunchedEffect
            try {
                val result = withContext(Dispatchers.IO) {
                    val input = contentResolver.openInputStream(initialUri)
                        ?: return@withContext null
                    val head = ByteArray(4)
                    var hn = 0
                    input.use { s ->
                        while (hn < 4) {
                            val n = s.read(head, hn, 4 - hn)
                            if (n < 0) break
                            hn += n
                        }
                    }
                    val isElf = hn >= 4 && head[0] == 0x7f.toByte() &&
                        head[1] == 'E'.toByte() && head[2] == 'L'.toByte() && head[3] == 'F'.toByte()
                    if (isElf) {
                        // 无长度限制：全量读入；超大文件（>512MB）提示去 PC，避免 OOM 闪退
                        val all = contentResolver.openFileDescriptor(initialUri!!, "r")?.use { fd ->
                            if (fd.statSize > 512L * 1024 * 1024) {
                                withContext(Dispatchers.Main) {
                                    error = "文件过大（${fd.statSize / 1024 / 1024}MB），请在 PC 上处理"
                                }
                                null
                            } else {
                                contentResolver.openInputStream(initialUri)!!.use { it.readBytes() }
                            }
                        }
                        if (all != null) {
                            withContext(Dispatchers.Main) {
                                reloadFromBytes(all)
                                tab = Tab.Overview
                                fileName = initialUri.lastPathSegment ?: "lib.so"
                            }
                        }
                        null
                    } else {
                        val all = contentResolver.openInputStream(initialUri)!!.use { it.readBytes() }
                        // 二进制 Android XML（AndroidManifest.xml 等）-> 专属 Manifest 标签解析
                        if (AXmlParser.isAxml(all)) {
                            val txt = try { AXmlParser.parse(all) } catch (t: Throwable) { "AXML 解析失败: ${t.message}" }
                            withContext(Dispatchers.Main) {
                                manifestText = txt
                                fileName = initialUri.lastPathSegment ?: "AndroidManifest.xml"
                                tab = Tab.Manifest
                            }
                            null
                        } else {
                            // Minecraft NBT（Java 大端 / 基岩小端 / 基岩网络）
                            val nbt = try { NbtFile.parse(all) } catch (t: Throwable) { null }
                            if (nbt != null) {
                                val name = displayNameOf(initialUri)
                                val nextSeq = structureSeq + 1
                                val st = StructureParser.parse(nbt, nextSeq)
                                val isStructName = StructureParser.isStructureFile(name)
                                val isStruct = (st != null || isStructName)
                                withContext(Dispatchers.Main) {
                                    structureSeq = nextSeq
                                    // 结构文件只归结构页，绝不塞进 NBT 编辑器（两者彻底分开）
                                    nbtDoc = if (isStruct) null else nbt.copy(fileName = name.ifEmpty { "file.nbt" })
                                    nbtFileName = name.ifEmpty { "file.nbt" }
                                    fileName = name.ifEmpty { "file.nbt" }
                                    structureDoc = st
                                    elf = null
                                    bytes = null
                                    tab = if (isStruct) Tab.Structure else Tab.Nbt
                                }
                                null
                            } else {
                                val text = String(all, Charsets.UTF_8)
                                (text to (initialUri.lastPathSegment ?: "log"))
                            }
                        }
                    }
                }
                if (result != null) {
                    externalLog = result
                    tab = Tab.Logs
                }
            } catch (t: Throwable) {
                error = "打开文件失败: ${t.message}"
            }
        }

        val openLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            busy = true
            error = null
            scope.launch(Dispatchers.IO) {
                try {
                    // 无长度限制：全量读入；超大文件（> 512MB）提前提示，避免 OOM 闪退
                    val raw = contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                        val size = fd.statSize
                        if (size > 512L * 1024 * 1024) {
                            withContext(Dispatchers.Main) {
                                busy = false
                                error = "文件过大（${size / 1024 / 1024}MB），已超出手机安全读取范围，请在 PC 上处理"
                            }
                            return@use null
                        }
                        contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }
                    if (raw == null) {
                        withContext(Dispatchers.Main) { busy = false; error = "无法读取文件或文件过大" }
                        return@launch
                    }
                    if (AXmlParser.isAxml(raw)) {
                        val txt = try { AXmlParser.parse(raw) } catch (t: Throwable) { "AXML 解析失败: ${t.message}" }
                        withContext(Dispatchers.Main) {
                            manifestText = txt
                            selected = null
                            tab = Tab.Manifest
                            fileName = uri.lastPathSegment ?: "AndroidManifest.xml"
                            busy = false
                        }
                        return@launch
                    }
                    // Minecraft NBT（Java 大端 / 基岩小端 / 基岩网络）
                    val nbt = try { NbtFile.parse(raw) } catch (t: Throwable) { null }
                    if (nbt != null) {
                        val name = displayNameOf(uri)
                        val nextSeq = structureSeq + 1
                        val st = StructureParser.parse(nbt, nextSeq)
                        val isStructName = StructureParser.isStructureFile(name)
                        val isStruct = (st != null || isStructName)
                        withContext(Dispatchers.Main) {
                            structureSeq = nextSeq
                            nbtDoc = if (isStruct) null else nbt.copy(fileName = name.ifEmpty { "file.nbt" })
                            nbtFileName = name.ifEmpty { "file.nbt" }
                            selected = null
                            structureDoc = st
                            elf = null
                            bytes = null
                            tab = if (isStruct) Tab.Structure else Tab.Nbt
                            fileName = name.ifEmpty { "file.nbt" }
                            busy = false
                        }
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        reloadFromBytes(raw)
                        selected = null
                        tab = Tab.Overview
                        fileName = uri.lastPathSegment ?: "lib.so"
                        busy = false
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        busy = false
                        error = t.message ?: t.javaClass.simpleName
                    }
                }
            }
        }

        var exportMode by remember { mutableStateOf("text") }
        // 结构页自己的「打开」：不看后缀，直接按结构解析
        val structureLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                try {
                    val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
                    val doc = NbtFile.parse(raw)
                    val nextSeq = structureSeq + 1
                    val st = doc?.let { StructureParser.parse(it, nextSeq) }
                    withContext(Dispatchers.Main) {
                        structureSeq = nextSeq
                        structureDoc = st
                        nbtDoc = null
                        nbtFileName = displayNameOf(uri)
                        fileName = displayNameOf(uri)
                        elf = null
                        bytes = null
                        tab = Tab.Structure
                        error = if (st == null) "这个文件里没有找到结构数据（需要 size + palette + blocks，或基岩 block_indices）" else null
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) { error = "打开结构失败: ${t.message}" }
                }
            }
        }

        val exportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                val bLocal = bytes
                contentResolver.openOutputStream(uri)?.use { out ->
                    if (exportMode == "hex" && bLocal != null) {
                        hexDumpToStream(bLocal, out)
                    } else {
                        out.write(exportText.toByteArray())
                    }
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "已导出", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val saveSoLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            val data = bytes ?: return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                contentResolver.openOutputStream(uri)?.use { it.write(data) }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "已保存新 .so (${data.size} 字节)", Toast.LENGTH_LONG).show()
                }
            }
        }

        fun startTermInstall() {
            if (termBusy) return
            termBusy = true
            termProgress = 0
            termMessage = "正在下载终端安装包"
            scope.launch {
                val apk = TerminalSetup.download(this@MainActivity) { done, total ->
                    termProgress = ((done * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                }
                termBusy = false
                if (apk == null) {
                    termMessage = "下载失败，检查网络后重试"
                    return@launch
                }
                termMessage = "下载完成，正在拉起安装器"
                if (!TerminalSetup.canInstall(this@MainActivity)) {
                    termMessage = "需要先允许「安装未知应用」，已跳到系统设置，回来后再点一次"
                    TerminalSetup.openInstallPermission(this@MainActivity)
                } else if (!TerminalSetup.install(this@MainActivity, apk)) {
                    termMessage = "安装器没拉起来，可能是系统限制"
                } else {
                    showTermPrompt = false
                }
            }
        }

        fun recheckTerm() {
            val found = TerminalSetup.find(this@MainActivity)
            termLabel = found?.label
            if (found != null) {
                TerminalSetup.clearSnooze(this@MainActivity)
                showTermPrompt = false
                termMessage = "已检测到 " + found.label
            } else {
                termMessage = "还是没检测到，装完回来点一次「重新检测」"
            }
        }

        CompositionLocalProvider(LocalPalette provides palette) {
        Box(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = palette.bg,
            topBar = {
                if (!fullscreen) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Filled.Settings, contentDescription = "外观设置")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = palette.surface,
                        titleContentColor = palette.onBg,
                        actionIconContentColor = palette.accent,
                        navigationIconContentColor = palette.accent
                    ),
                    title = {
                        Text(
                            if (dirty) "SoDecompiler *" else "SoDecompiler",
                            fontSize = 17.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    },
                    actions = {
                        IconButton(onClick = { showDeskPicker = true }) {
                            Icon(Icons.Filled.Widgets, contentDescription = "打开窗口")
                        }
                        IconButton(onClick = { openLauncher.launch(arrayOf("*/*")) }, enabled = !busy) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = "打开 .so")
                        }
                        val clipboard = LocalClipboardManager.current
                        IconButton(onClick = {
                            val e = elf ?: return@IconButton
                            val s = selected
                            val b = bytes
                            val text = when (tab) {
                                Tab.Overview -> overviewText(e)
                                Tab.Asm -> if (s != null) PseudoGenerator.renderAsm(
                                    Disassembler.disassembleFunction(e, s).instructions
                                ) else "(未选择函数)"
                                Tab.Pseudo -> if (s != null) PseudoGenerator.generate(e, s) else "(未选择函数)"
                                Tab.Full -> "(完整转译请到\"完整转换\"标签页生成)"
                                Tab.Hex -> if (b != null) hexDumpText(b, 65536) else ""
                                Tab.Strings -> if (b != null) scanStrings(b).joinToString("\n") { it.second } else ""
                                Tab.Decode -> if (b != null) PackerDetector.detect(b, e.sections).joinToString("\n\n") {
                                    "【${it.name}】\n${it.description}\n证据: ${it.evidence}"
                                } else ""
                                Tab.Manifest -> manifestText ?: "(打开 Manifest 文件后显示)"
                                Tab.Nbt -> nbtDoc?.let { NbtFile.toText(it) } ?: "(未打开 NBT 文件)"
                                Tab.Structure -> "(结构还原请在「结构」标签页内查看)"
                                Tab.Cmd -> "(指令编辑请在「指令」标签页内使用)"
                                Tab.Frida -> "(Frida 脚本请在 Frida 标签页内复制或导出)"
                                Tab.Float -> "(悬浮窗设置请到「悬浮窗」标签页操作)"
                                Tab.FileCrack -> "(文件破译结果请在「文件破译」页点条目复制)"
                                Tab.Ai -> "(AI 对话请在 AI 标签页内使用)"
                                Tab.Terminal -> "(终端输出请在终端标签页内查看，或用终端页的清屏)"
                                Tab.Logs -> "(在日志分析标签内打开日志文件)"
                                Tab.Remote -> "(远程控制在「远程」标签页内配置开关和口令)"
                            }
                            val MAX = 2_000_000
                            if (text.length > MAX) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "内容太大 (${text.length} 字符 > $MAX)，复制会卡死，请用导出按钮保存为文件",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                clipboard.setText(AnnotatedString(text))
                                Toast.makeText(this@MainActivity, "已复制 (${text.length} 字符)", Toast.LENGTH_SHORT).show()
                            }
                        }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "复制全部")
                        }
                        IconButton(onClick = {
                            val e2 = elf ?: return@IconButton
                            val s2 = selected
                            val b2 = bytes
                            if (tab == Tab.Hex && b2 != null) {
                                exportMode = "hex"
                                exportLauncher.launch("hex_dump.txt")
                                return@IconButton
                            }
                            exportMode = "text"
                            val text = when (tab) {
                                Tab.Overview -> overviewText(e2)
                                Tab.Asm -> if (s2 != null) PseudoGenerator.renderAsm(
                                    Disassembler.disassembleFunction(e2, s2).instructions
                                ) else "(未选择函数)"
                                Tab.Pseudo -> if (s2 != null) PseudoGenerator.generate(e2, s2) else "(未选择函数)"
                                Tab.Full -> "(完整转译请到\"完整转换\"标签页生成)"
                                Tab.Hex -> if (b2 != null) hexDumpText(b2) else ""
                                Tab.Strings -> if (b2 != null) scanStrings(b2).joinToString("\n") { it.second } else ""
                                Tab.Decode -> if (b2 != null) PackerDetector.detect(b2, e2.sections).joinToString("\n\n") {
                                    "【${it.name}】\n${it.description}\n证据: ${it.evidence}"
                                } else ""
                                Tab.Manifest -> manifestText ?: "(打开 Manifest 文件后显示)"
                                Tab.Nbt -> nbtDoc?.let { NbtFile.toText(it) } ?: "(未打开 NBT 文件)"
                                Tab.Structure -> structureText()
                                Tab.Cmd -> "(指令编辑请在「指令」标签页内使用)"
                                Tab.Frida -> "(Frida 脚本请在 Frida 标签页内复制或导出)"
                                Tab.Float -> "(悬浮窗设置请到「悬浮窗」标签页操作)"
                                Tab.FileCrack -> "(文件破译结果请在「文件破译」页点条目复制)"
                                Tab.Ai -> "(AI 对话请在 AI 标签页内使用)"
                                Tab.Terminal -> "(终端输出请在终端标签页内查看，或用终端页的清屏)"
                                Tab.Logs -> "(在日志分析标签内打开日志文件后，用日志页内的复制)"
                                Tab.Remote -> "(远程控制在「远程」标签页内配置开关和口令)"
                            }
                            exportText = text
                            val suggested = when (tab) {
                                Tab.Hex -> "hex_dump.txt"
                                Tab.Strings -> "strings.txt"
                                Tab.Asm -> "asm.txt"
                                Tab.Pseudo -> "pseudo_c.txt"
                                Tab.Decode -> "decode.txt"
                                    Tab.FileCrack -> "decoded.txt"
                                Tab.Manifest -> "AndroidManifest.xml"
                                Tab.Nbt -> "nbt_export.txt"
                                Tab.Structure -> "structure_summary.txt"
                                Tab.Cmd -> "command_blocks.txt"
                                Tab.Frida -> "hook.js"
                                Tab.Ai -> "ai_chat.txt"
                                Tab.Terminal -> "terminal.txt"
                                else -> "export.txt"
                            }
                            exportLauncher.launch(suggested)
                        }, enabled = bytes != null) {
                            Icon(Icons.Filled.Download, contentDescription = "导出文本")
                        }
                        IconButton(onClick = {
                            val b = bytes ?: return@IconButton
                            saveSoLauncher.launch("modified.so")
                        }, enabled = bytes != null) {
                            Icon(Icons.Filled.Save, contentDescription = "另存为 .so")
                        }
                        IconButton(onClick = { setFullScreen(!fullscreen) }) {
                            Icon(
                                if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                                contentDescription = if (fullscreen) "退出全屏" else "全屏"
                            )
                        }
                    }
                )
                }
            }
        ) { padding ->
            val e = elf
            val b = bytes
            if (e == null || b == null) {
                // Log analyzer works even without a .so loaded.
                Column(Modifier.padding(padding).fillMaxSize()) {
                    val pagerState = rememberPagerState(initialPage = tab.ordinal) { Tab.entries.size }
                    val scope = rememberCoroutineScope()
                    syncPagerTab(tab, { tab = it }, pagerState)
                        syncTabToPager(tab, pagerState)
                    if (!fullscreen) TabBarRow(tab, pagerState, scope, palette)
                    TabPager(pagerState, Modifier.weight(1f)) { t ->
                        when {
                            t == Tab.Logs -> LogPanel(
                                Modifier.fillMaxSize(),
                                externalLog = externalLog,
                                onExternalLogConsumed = { externalLog = null }
                            )
                            t == Tab.Manifest -> ManifestPanel(manifestText, Modifier.fillMaxSize())
                            t == Tab.Nbt -> NbtPanel(
        nbtDoc, nbtFileName,
        onDocLoaded = { d, n -> nbtDoc = d; nbtFileName = n; fileName = n; elf = null; bytes = null; tab = Tab.Nbt },
        onDocChange = { nbtDoc = it },
        modifier = Modifier.fillMaxSize()
    )
                            t == Tab.Float -> com.sodecompiler.app.floatwin.FloatPanel(Modifier.fillMaxSize())
                            t == Tab.Structure -> StructurePanel(
                                structureDoc,
                                onOpenFile = { structureLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.fillMaxSize(),
                                viewState = structureView
                            )
                            t == Tab.Ai -> AiPanel(elf, bytes, nbtDoc, fileName, structureDoc, onBytesChanged = { bytes = it; dirty = true }, onNbtChanged = { nbtDoc = it }, modifier = Modifier.fillMaxSize())
                            t == Tab.Cmd -> com.sodecompiler.app.structure.CommandPanel(
                                structureDoc,
                                onOpenFile = { structureLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.fillMaxSize(),
                                isFullscreen = fullscreen,
                                onToggleFullscreen = { setFullScreen(!fullscreen) }
                            )
                            t == Tab.FileCrack -> com.sodecompiler.app.decode.FileCrackPanel(Modifier.fillMaxSize())
                            t == Tab.Terminal -> com.sodecompiler.app.term.TerminalPanel(Modifier.fillMaxSize())
                            t == Tab.Frida -> FridaPanel(elf, fileName, Modifier.fillMaxSize())
                            t == Tab.Remote -> com.sodecompiler.app.remote.RemotePanel(Modifier.fillMaxSize())
                            else -> EmptyHint(error, Modifier.fillMaxSize())
                        }
                    }
                }
            } else {
                val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
                if (isLandscape && !fullscreen) {
                    Row(Modifier.padding(padding).fillMaxSize()) {
                        FunctionList(
                            elf = e,
                            selected = selected,
                            onSelect = { selected = it; tab = Tab.Pseudo },
                            modifier = Modifier
                                .width(280.dp)
                                .fillMaxHeight()
                        )
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            val pagerState = rememberPagerState(initialPage = tab.ordinal) { Tab.entries.size }
                            val scope = rememberCoroutineScope()
                            syncPagerTab(tab, { tab = it }, pagerState)
                        syncTabToPager(tab, pagerState)
                            if (!fullscreen) TabBarRow(tab, pagerState, scope, palette)
                            TabPager(pagerState, Modifier.weight(1f)) { t ->
                                when (t) {
                                    Tab.Overview -> OverviewPanel(e, Modifier.fillMaxSize())
                                    Tab.Asm -> AsmPanel(e, selected, Modifier.fillMaxSize())
                                    Tab.Pseudo -> PseudoPanel(e, selected, Modifier.fillMaxSize())
                                    Tab.Full -> FullPanel(e, b, Modifier.fillMaxSize())
                                    Tab.Hex -> HexPanel(
                                        bytes = b,
                                        onBytesEdited = { nb -> bytes = nb; dirty = true },
                                        onReload = { reloadFromBytes(bytes ?: return@HexPanel) },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    Tab.Strings -> StringsPanel(
                                        bytes = b,
                                        onBytesEdited = { nb -> bytes = nb; dirty = true },
                                        modifier = Modifier.fillMaxSize(),
                                        moduleName = fileName
                                    )
                                    Tab.Decode -> DecodePanel(e, b, Modifier.fillMaxSize())
                                Tab.FileCrack -> com.sodecompiler.app.decode.FileCrackPanel(Modifier.fillMaxSize())
                                    Tab.Manifest -> ManifestPanel(manifestText, Modifier.fillMaxSize())
                                    Tab.Nbt -> NbtPanel(
        nbtDoc, nbtFileName,
        onDocLoaded = { d, n -> nbtDoc = d; nbtFileName = n; fileName = n; elf = null; bytes = null; tab = Tab.Nbt },
        onDocChange = { nbtDoc = it },
        modifier = Modifier.fillMaxSize()
    )
                                Tab.Structure -> StructurePanel(
                                    structureDoc,
                                    onOpenFile = { structureLauncher.launch(arrayOf("*/*")) },
                                    modifier = Modifier.fillMaxSize(),
                                    viewState = structureView
                                )
                                Tab.Cmd -> com.sodecompiler.app.structure.CommandPanel(
                                    structureDoc,
                                    onOpenFile = { structureLauncher.launch(arrayOf("*/*")) },
                                    modifier = Modifier.fillMaxSize(),
                                    isFullscreen = fullscreen,
                                    onToggleFullscreen = { setFullScreen(!fullscreen) }
                                )
                                    Tab.Ai -> AiPanel(e, b, nbtDoc, fileName, structureDoc, onBytesChanged = { bytes = it; dirty = true }, onNbtChanged = { nbtDoc = it }, modifier = Modifier.fillMaxSize())
                                    Tab.Terminal -> com.sodecompiler.app.term.TerminalPanel(Modifier.fillMaxSize())
                                    Tab.Float -> com.sodecompiler.app.floatwin.FloatPanel(Modifier.fillMaxSize())
                                Tab.Frida -> FridaPanel(e, fileName, Modifier.fillMaxSize())
                                Tab.Remote -> com.sodecompiler.app.remote.RemotePanel(Modifier.fillMaxSize())
                                    Tab.Logs -> LogPanel(Modifier.fillMaxSize())
                                }
                            }
                        }
                    }
                } else {
                    Column(Modifier.padding(padding).fillMaxSize()) {
                        if (!fullscreen) {
                            FunctionList(
                                elf = e,
                                selected = selected,
                                onSelect = { selected = it; tab = Tab.Pseudo },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(280.dp)
                            )
                        }
                        val pagerState = rememberPagerState(initialPage = tab.ordinal) { Tab.entries.size }
                        val scope = rememberCoroutineScope()
                        syncPagerTab(tab, { tab = it }, pagerState)
                        syncTabToPager(tab, pagerState)
                        if (!fullscreen) TabBarRow(tab, pagerState, scope, palette)
                        TabPager(pagerState, Modifier.weight(1f)) { t ->
                            when (t) {
                                Tab.Overview -> OverviewPanel(e, Modifier.fillMaxSize())
                                Tab.Asm -> AsmPanel(e, selected, Modifier.fillMaxSize())
                                Tab.Pseudo -> PseudoPanel(e, selected, Modifier.fillMaxSize())
                                Tab.Full -> FullPanel(e, b, Modifier.fillMaxSize())
                                Tab.Hex -> HexPanel(
                                    bytes = b,
                                    onBytesEdited = { nb -> bytes = nb; dirty = true },
                                    onReload = { reloadFromBytes(bytes ?: return@HexPanel) },
                                    modifier = Modifier.fillMaxSize()
                                )
                                Tab.Strings -> StringsPanel(
                                    bytes = b,
                                    onBytesEdited = { nb -> bytes = nb; dirty = true },
                                    modifier = Modifier.fillMaxSize(),
                                    moduleName = fileName
                                )
                                Tab.Decode -> DecodePanel(e, b, Modifier.fillMaxSize())
                                Tab.FileCrack -> com.sodecompiler.app.decode.FileCrackPanel(Modifier.fillMaxSize())
                                Tab.Manifest -> ManifestPanel(manifestText, Modifier.fillMaxSize())
                                Tab.Nbt -> NbtPanel(
        nbtDoc, nbtFileName,
        onDocLoaded = { d, n -> nbtDoc = d; nbtFileName = n; fileName = n; elf = null; bytes = null; tab = Tab.Nbt },
        onDocChange = { nbtDoc = it },
        modifier = Modifier.fillMaxSize()
    )
                                Tab.Structure -> StructurePanel(
                                    structureDoc,
                                    onOpenFile = { structureLauncher.launch(arrayOf("*/*")) },
                                    modifier = Modifier.fillMaxSize(),
                                    viewState = structureView
                                )
                                Tab.Cmd -> com.sodecompiler.app.structure.CommandPanel(
                                    structureDoc,
                                    onOpenFile = { structureLauncher.launch(arrayOf("*/*")) },
                                    modifier = Modifier.fillMaxSize(),
                                    isFullscreen = fullscreen,
                                    onToggleFullscreen = { setFullScreen(!fullscreen) }
                                )
                                Tab.Ai -> AiPanel(e, b, nbtDoc, fileName, structureDoc, onBytesChanged = { bytes = it; dirty = true }, onNbtChanged = { nbtDoc = it }, modifier = Modifier.fillMaxSize())
                                Tab.Terminal -> com.sodecompiler.app.term.TerminalPanel(Modifier.fillMaxSize())
                                Tab.Float -> com.sodecompiler.app.floatwin.FloatPanel(Modifier.fillMaxSize())
                                Tab.Frida -> FridaPanel(e, fileName, Modifier.fillMaxSize())
                                Tab.Remote -> com.sodecompiler.app.remote.RemotePanel(Modifier.fillMaxSize())
                                Tab.Logs -> LogPanel(Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
        }

        if (showDeskPicker) {
            DeskAppPickerDialog(
                apps = listOf(
                    DeskApp("files", "文件", "仿 MT 的路径浏览，浮在系统上层，只预览 .txt"),
                    DeskApp("crack", "文件破译", "填路径直接解，浮在系统上层"),
                    DeskApp("terminal", "终端", "接 Termux 的本地终端，浮在系统上层"),
                    DeskApp("ai", "AI 系统", "设置区 + 设备内置 + 对话框 + 工具入口，四块一体")
                ),
                onPick = { key ->
                    showDeskPicker = false
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        Toast.makeText(
                            this@MainActivity,
                            "先给「显示在其他应用上层」权限，回来再点",
                            Toast.LENGTH_LONG
                        ).show()
                        runCatching {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:$packageName")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    } else {
                        com.sodecompiler.app.desktop.DesktopWindowService.open(this@MainActivity, key)
                    }
                },
                onDismiss = { showDeskPicker = false }
            )
        }
        }

        if (showSettings) {
            SettingsDialog(
                hue = themeHue, sat = themeSat, lum = themeLum,
                onHue = {
                    themeHue = it
                    themePrefs.edit().putFloat("hue", it).apply()
                },
                onSat = {
                    themeSat = it
                    themePrefs.edit().putFloat("sat", it).apply()
                },
                onLum = {
                    themeLum = it
                    themePrefs.edit().putFloat("lum", it).apply()
                },
                onFit = {
                    themeSat = 0.50f
                    themeLum = 0.38f
                    themePrefs.edit().putFloat("sat", themeSat).putFloat("lum", themeLum).apply()
                },
                onReset = {
                    themeHue = DEFAULT_HUE
                    themeSat = DEFAULT_SAT
                    themeLum = DEFAULT_LUM
                    themePrefs.edit()
                        .putFloat("hue", DEFAULT_HUE)
                        .putFloat("sat", DEFAULT_SAT)
                        .putFloat("lum", DEFAULT_LUM).apply()
                },
                termLabel = termLabel,
                termBusy = termBusy,
                termProgress = termProgress,
                termMessage = termMessage,
                onInstallTerm = { startTermInstall() },
                onRecheckTerm = { recheckTerm() },
                onDismiss = { showSettings = false }
            )
        }

        if (showTermPrompt) {
            TerminalPromptDialog(
                busy = termBusy,
                progress = termProgress,
                message = termMessage,
                onInstall = { startTermInstall() },
                onSnooze = {
                    TerminalSetup.snooze(this@MainActivity)
                    showTermPrompt = false
                },
                onRecheck = { recheckTerm() },
                onDismiss = { showTermPrompt = false }
            )
        }
    }

    @Composable
    fun EmptyHint(error: String?, modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("还没有打开文件", fontSize = 18.sp, color = Color.White)
                Spacer(Modifier.height(8.dp))
                Text("点左上角文件夹图标选 .so；结构、NBT、文件破译各有自己的打开按钮", fontSize = 12.sp, color = Color.Gray)
                if (error != null) {
                    Spacer(Modifier.height(16.dp))
                    Text("错误: $error", color = Color(0xFFFF8A80))
                }
            }
        }
    }

    @Composable
    fun FunctionList(
        elf: ElfFile,
        selected: Symbol?,
        onSelect: (Symbol) -> Unit,
        modifier: Modifier = Modifier
    ) {
        var query by remember { mutableStateOf("") }
        var addrInput by remember { mutableStateOf("") }

        val allSyms = remember(elf) {
            (elf.symbols + elf.dynamicSymbols)
                .filter { it.name.isNotEmpty() && it.value != 0L && it.shndx != 0 }
                .distinctBy { it.value to it.name }
                .sortedBy { it.value }
        }
        val funcs = remember(allSyms, query) {
            if (query.isBlank()) allSyms
            else allSyms.filter { it.name.contains(query, ignoreCase = true) }
        }
        Surface(modifier, color = Color(0xFF181C20)) {
            Column {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("搜索符号名…", fontSize = 12.sp) },
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    )
                    Spacer(Modifier.width(6.dp))
                    OutlinedTextField(
                        value = addrInput,
                        onValueChange = { addrInput = it },
                        modifier = Modifier.width(130.dp),
                        singleLine = true,
                        placeholder = { Text("0x…", fontSize = 12.sp) },
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    )
                    TextButton(onClick = {
                        val s = addrInput.trim()
                        if (s.isNotEmpty()) {
                            try {
                                val v = if (s.startsWith("0x") || s.startsWith("0X")) s.substring(2).toLong(16)
                                        else s.toLong(16)
                                val sym = Symbol(
                                    name = "sub_%x".format(v),
                                    value = v,
                                    size = 256,
                                    info = 0x12, // STB_GLOBAL | STT_FUNC
                                    shndx = 0,
                                    isFunction = true,
                                    isLocal = false,
                                    section = null
                                )
                                onSelect(sym)
                            } catch (e: Exception) {
                                Toast.makeText(this@MainActivity, "地址格式错", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) { Text("跳") }
                }
                Text(
                    "共 ${allSyms.size} 个符号 (含数据对象；F=函数 O=其他)，已显示 ${funcs.size}",
                    fontSize = 10.sp,
                    color = Color.Gray,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                )
                LazyColumn(Modifier.fillMaxSize()) {
                    items(funcs) { s ->
                        val isSel = s == selected
                        val tag = if (s.isFunction) "F" else "O"
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(if (isSel) Color(0xFF2A4D69) else Color.Transparent)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { onSelect(s) }
                                .padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Text(
                                "[$tag] ",
                                fontFamily = FontFamily.Monospace,
                                color = if (s.isFunction) Color(0xFF80CBC4) else Color(0xFFFFB74D),
                                fontSize = 12.sp
                            )
                            Text(
                                "0x%08x  ".format(s.value),
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF80CBC4),
                                fontSize = 12.sp
                            )
                            Text(
                                s.name,
                                fontFamily = FontFamily.Monospace,
                                color = Color.White,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    fun OverviewPanel(elf: ElfFile, modifier: Modifier) {
        val text = remember(elf) { overviewText(elf) }
        MonoScrollText(text, modifier)
    }

    @Composable
    fun AsmPanel(elf: ElfFile, sym: Symbol?, modifier: Modifier) {
        val text = remember(elf, sym) {
            sym ?: return@remember "(从上方列表选择一个函数)"
            PseudoGenerator.renderAsm(Disassembler.disassembleFunction(elf, sym).instructions)
        }
        MonoScrollText(text, modifier)
    }

    @Composable
    fun PseudoPanel(elf: ElfFile, sym: Symbol?, modifier: Modifier) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var allPseudo by remember { mutableStateOf<String?>(null) }
        var busyAll by remember { mutableStateOf(false) }
        val singleText = remember(elf, sym) {
            sym?.let { PseudoGenerator.generate(elf, it) }
        }

        val exportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri: Uri? ->
            val t = allPseudo ?: singleText ?: return@rememberLauncherForActivityResult
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(t.toByteArray()) }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "已导出伪C源码", Toast.LENGTH_SHORT).show()
                    }
                } catch (t2: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "导出失败: ${t2.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        Column(modifier) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        if (busyAll) return@Button
                        busyAll = true
                        scope.launch(Dispatchers.Default) {
                            try {
                                val out = FullDecompiler.generatePseudoAll(elf)
                                withContext(Dispatchers.Main) {
                                    allPseudo = out.c
                                    busyAll = false
                                }
                            } catch (t: Throwable) {
                                withContext(Dispatchers.Main) {
                                    allPseudo = "反编译失败: ${t.message ?: t.javaClass.simpleName}"
                                    busyAll = false
                                }
                            }
                        }
                    },
                    enabled = !busyAll,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF00695C)
                    )
                ) {
                    Text(if (busyAll) "反编译中…" else "反编译全部函数", fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(8.dp))
                if (allPseudo != null) {
                    Button(
                        onClick = {
                            val t = allPseudo ?: return@Button
                            val cl = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cl.setPrimaryClip(android.content.ClipData.newPlainText("pseudo-c", t))
                            Toast.makeText(ctx, "已复制 ${t.length} 字符", Toast.LENGTH_SHORT).show()
                        },
                        enabled = allPseudo != null
                    ) { Text("复制") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { exportLauncher.launch("pseudo_all.c") }) { Text("导出") }
                }
            }

            val display = allPseudo ?: singleText
            if (display != null && display.length > 300_000) {
                Text(
                    "源码过长（${display.length} 字符），仅预览前 300KB，复制/导出包含完整内容",
                    Modifier.padding(horizontal = 12.dp),
                    fontSize = 11.sp, color = Color(0xFFFFD54F)
                )
            }
            MonoScrollText(
                when {
                    display == null -> "(在上方列表选择一个函数，或点「反编译全部函数」)"
                    display.length > 300_000 -> display.take(300_000) + "\n\n…… 已截断预览，复制/导出为完整内容 ……"
                    else -> display
                },
                Modifier.weight(1f)
            )
        }
    }

    @Composable
    fun HexPanel(
        bytes: ByteArray,
        onBytesEdited: (ByteArray) -> Unit,
        onReload: () -> Unit,
        modifier: Modifier = Modifier
    ) {
        var editingRow by remember { mutableStateOf<Int?>(null) }
        val lines = (bytes.size + 15) / 16

        Column(modifier) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1E2A32))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "点某行编辑 16 字节",
                    color = Color(0xFFB0BEC5),
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onReload) {
                    Icon(Icons.Filled.Refresh, contentDescription = "应用修改并重新解析", tint = Color(0xFF80CBC4))
                }
            }
            Surface(Modifier.weight(1f).fillMaxWidth(), color = Color(0xFF101418)) {
                LazyColumn {
                    items(lines) { row ->
                        val off = row * 16
                        val end = minOf(off + 16, bytes.size)
                        val hexPart = (off until end).joinToString(" ") {
                            "%02x".format(bytes[it].toInt() and 0xff)
                        }
                        val asciiPart = (off until end).joinToString("") {
                            val c = bytes[it].toInt() and 0xff
                            if (c in 32..126) c.toChar().toString() else "."
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { editingRow = row }
                                .padding(horizontal = 10.dp, vertical = 3.dp)
                        ) {
                            Text(
                                "%08x  ".format(off),
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFFFB74D),
                                fontSize = 12.sp
                            )
                            Text(
                                hexPart.padEnd(48),
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFE0E0E0),
                                fontSize = 12.sp
                            )
                            Text(
                                " |$asciiPart|",
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF81C784),
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }

        val rowIdx = editingRow
        if (rowIdx != null) {
            val off = rowIdx * 16
            val end = minOf(off + 16, bytes.size)
            val currentHex = (off until end).joinToString(" ") {
                "%02x".format(bytes[it].toInt() and 0xff)
            }
            var input by remember(rowIdx) { mutableStateOf(currentHex) }
            AlertDialog(
                onDismissRequest = { editingRow = null },
                title = { Text("编辑偏移 0x%08x".format(off)) },
                text = {
                    Column {
                        Text("输入新的字节 (hex，空格分隔或连续均可)：", fontSize = 12.sp, color = Color.Gray)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            singleLine = false,
                            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace)
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val clean = input.filter { it.isLetterOrDigit() }
                        if (clean.length % 2 != 0) {
                            Toast.makeText(this@MainActivity, "hex 位数必须是偶数", Toast.LENGTH_SHORT).show()
                            return@TextButton
                        }
                        val newBytes = bytes.copyOf()
                        var i = 0
                        var pos = off
                        while (i + 1 < clean.length && pos < end) {
                            val b = clean.substring(i, i + 2).toInt(16)
                            newBytes[pos] = b.toByte()
                            pos++
                            i += 2
                        }
                        onBytesEdited(newBytes)
                        editingRow = null
                        Toast.makeText(this@MainActivity, "已改 ${pos - off} 字节", Toast.LENGTH_SHORT).show()
                    }) { Text("应用") }
                },
                dismissButton = {
                    TextButton(onClick = { editingRow = null }) { Text("取消") }
                }
            )
        }
    }

    @Composable
    fun MonoScrollText(text: String, modifier: Modifier) {
        val vs = rememberScrollState()
        val hs = rememberScrollState()
        Box(modifier.padding(8.dp)) {
            SelectionContainer {
                Column(Modifier.verticalScroll(vs)) {
                    Row(Modifier.horizontalScroll(hs)) {
                        Text(
                            text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = Color(0xFFE0E0E0)
                        )
                    }
                }
            }
        }
    }

    @Composable
    fun StringsPanel(
        bytes: ByteArray,
        onBytesEdited: (ByteArray) -> Unit,
        modifier: Modifier = Modifier,
        moduleName: String = "libtarget.so"
    ) {
        var query by remember { mutableStateOf("") }
        var editing by remember { mutableStateOf<Pair<Long, String>?>(null) }
        var hideNoise by remember { mutableStateOf(true) }

        val all = remember(bytes) { scanStrings(bytes) }
        val noisePat = remember {
            Regex("^(_ZN|_ZTI|_ZTV|__cxa|__gnu|std::|vtable|typeinfo|guard variable|invalid|GCC:|clang version|libc\\+\\+)", RegexOption.IGNORE_CASE)
        }
        var shown by remember(all) { mutableStateOf(all) }
        LaunchedEffect(all, query, hideNoise) {
            delay(300)
            val q = query
            val noise = hideNoise
            val base = all
            val filtered = withContext(Dispatchers.Default) {
                var r = base
                if (noise) r = r.filterNot { noisePat.containsMatchIn(it.second) }
                if (q.isNotBlank()) r = r.filter { it.second.contains(q, ignoreCase = true) }
                r
            }
            shown = filtered
        }

        Column(modifier) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                singleLine = true,
                placeholder = { Text("搜索字符串内容…", fontSize = 12.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp)
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp)
            ) {
                androidx.compose.material3.Switch(checked = hideNoise, onCheckedChange = { hideNoise = it })
                Spacer(Modifier.width(8.dp))
                Text("隐藏 C++ 符号噪音 (_ZN/std:: 等)", fontSize = 12.sp, color = Color(0xFF80CBC4))
            }
            Text(
                "共 ${all.size} 个，已显示 ${shown.size}。点任意一条直接改文字。",
                fontSize = 11.sp,
                color = Color.Gray,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
            )
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(shown) { (off, s) ->
                    val clip = LocalClipboardManager.current
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { editing = off to s }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "0x%08x  ".format(off),
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFFFB74D),
                            fontSize = 12.sp
                        )
                        Text(
                            s,
                            fontFamily = FontFamily.Monospace,
                            color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = {
                            val pattern = s.toByteArray(Charsets.US_ASCII).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
                            val modName = moduleName.substringAfterLast('/')
                            val script = """// Frida: 查找字符串 "$s" 在 $modName 中的地址
var mod = Process.findModuleByName("$modName");
if (!mod) {
    console.log("找不到模块 $modName");
} else {
    console.log("模块 $modName @", mod.base);
    Memory.scanSync(mod.base, mod.size, "$pattern").forEach(function(m) {
        console.log("字符串 \"$s\" @", m.address, "(偏移", m.address.sub(mod.base), ")");
    });
}"""
                            clip.setText(AnnotatedString(script))
                            Toast.makeText(this@MainActivity, "Frida 脚本已复制", Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = "生成 Frida", tint = Color(0xFF81C784))
                        }
                    }
                }
            }
        }

        val edit = editing
        if (edit != null) {
            val off = edit.first
            val orig = edit.second
            var input by remember(edit) { mutableStateOf(orig) }
            AlertDialog(
                onDismissRequest = { editing = null },
                title = { Text("编辑字符串 @ 0x%08x".format(off)) },
                text = {
                    Column {
                        Text("原文：\"$orig\"", fontSize = 12.sp, color = Color.Gray)
                        Text("原长度 ${orig.length} 字节（新内容需留一个 \\0 结尾）", fontSize = 11.sp, color = Color.Gray)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            singleLine = false,
                            label = { Text("新内容") }
                        )
                        if (input.length > orig.length - 1) {
                            Spacer(Modifier.height(6.dp))
                            Text("新内容超过原长度，会覆盖后面的数据", color = Color(0xFFFF8A80), fontSize = 11.sp)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val limit = orig.length - 1
                        if (input.length > limit) {
                            Toast.makeText(this@MainActivity, "太长了，最多 $limit 字节", Toast.LENGTH_SHORT).show()
                            return@TextButton
                        }
                        val newBytes = bytes.copyOf()
                        val newUtf8 = input.toByteArray(Charsets.UTF_8)
                        newUtf8.copyInto(newBytes, off.toInt())
                        for (i in off.toInt() + newUtf8.size until off.toInt() + orig.length) {
                            newBytes[i] = 0
                        }
                        onBytesEdited(newBytes)
                        editing = null
                        Toast.makeText(this@MainActivity, "已修改", Toast.LENGTH_SHORT).show()
                    }) { Text("保存") }
                },
                dismissButton = {
                    TextButton(onClick = { editing = null }) { Text("取消") }
                }
            )
        }
    }

    @Composable
    fun DecodePanel(elf: ElfFile, bytes: ByteArray, modifier: Modifier) {
        val hits = remember(bytes, elf) { PackerDetector.detect(bytes, elf.sections) }
        var runAnalysis by remember { mutableStateOf(false) }
        val entropyReport = remember(bytes, runAnalysis) {
            if (!runAnalysis) null
            else elf.sections
                .filter { it.size > 0 && it.offset > 0 }
                .map { s ->
                    val off = s.offset.toInt()
                    val len = s.size.toInt()
                    val e = if (off + len <= bytes.size) PackerDetector.entropy(bytes, off, len) else 0.0
                    Triple(s.name, e, s.size)
                }
                .sortedByDescending { it.second }
                .take(10)
        }
        val xorReport = remember(bytes, runAnalysis) {
            if (!runAnalysis) null
            else PackerDetector.bruteXor(bytes, 4096)
        }
        Column(modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
            Text("壳 / 加固识别", fontSize = 18.sp, color = Color.White)
            Spacer(Modifier.height(4.dp))
            Text(
                "识别是静态特征匹配。点下面按钮跑熵分析和 XOR 暴力。",
                fontSize = 12.sp,
                color = Color(0xFFFFB74D)
            )
            Spacer(Modifier.height(8.dp))
            Button(onClick = { runAnalysis = true }) {
                Text("尝试分析这个壳")
            }
            Spacer(Modifier.height(12.dp))
            hits.forEach { hit ->
                Surface(
                    color = Color(0xFF1E2A32),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(hit.name, fontSize = 14.sp, color = Color(0xFF80CBC4))
                        Spacer(Modifier.height(4.dp))
                        Text(hit.description, fontSize = 12.sp, color = Color(0xFFE0E0E0))
                        Spacer(Modifier.height(4.dp))
                        Text("证据: ${hit.evidence}", fontSize = 11.sp, color = Color.Gray)
                    }
                }
            }
            entropyReport?.let { rows ->
                Spacer(Modifier.height(12.dp))
                Text("节区熵分析 (越高越像加密/压缩):", fontSize = 13.sp, color = Color.White)
                rows.forEach { (name, e, size) ->
                    Row(Modifier.padding(vertical = 2.dp)) {
                        Text("%-16s ".format(name), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                            color = if (e > 7.0) Color(0xFFFF8A80) else Color(0xFFE0E0E0))
                        Text("%.2f  size=0x%x".format(e, size), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                            color = Color.Gray)
                    }
                }
            }
            xorReport?.let { top ->
                Spacer(Modifier.height(12.dp))
                Text("单字节 XOR 候选 key (前 5 名，看哪个能解出 ASCII):", fontSize = 13.sp, color = Color.White)
                top.forEach { (key, score) ->
                    Text("  key=0x%02x (%3d%% ASCII)".format(key, score * 100 / 4096),
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color(0xFF81C784))
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "如果某 key 的 ASCII 率接近 100%，说明前 4KB 大概率是单字节 XOR 加密。\n" +
                    "把这个 key 填到 Hex 视图……不，目前只展示结果，不自动 patch。",
                    fontSize = 11.sp, color = Color.Gray
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "脱壳思路（通用）：\n" +
                "• UPX：PC 上 upx -d\n" +
                "• 360/腾讯/爱加密：root 手机上 frida-dump / FART\n" +
                "• VMProtect/VMP：PC 上 IDA + 半自动分析\n" +
                "• 单字节 XOR：拿到 key 后在 Hex 视图手动 patch",
                fontSize = 11.sp, color = Color.Gray
            )
        }
    }

    @Composable
    fun FullPanel(elf: ElfFile, bytes: ByteArray, modifier: Modifier) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var mode by remember { mutableStateOf("C") }          // "C" / "Java"
        var result by remember { mutableStateOf("") }          // 完整结果（从结果文件读入）
        var busy by remember { mutableStateOf(false) }
        var elapsedMs by remember { mutableStateOf(0L) }
        var funcs by remember { mutableStateOf(0) }
        var insns by remember { mutableStateOf(0) }
        var fusedFlag by remember { mutableStateOf(false) }
        var jobState by remember { mutableStateOf("") }        // "" / "running…" / "done" / "fused" / "error:…"
        var showConfirm by remember { mutableStateOf(false) }
        var confirmText by remember { mutableStateOf("") }
        var jobId by remember { mutableStateOf<String?>(null) }
        var bigLines by remember { mutableStateOf(0) }      // 实测超过 2000 行时记录，用于弹窗文案

        // ---- 轮询独立进程任务（progress / done 文件） ----
        LaunchedEffect(jobId) {
            val id = jobId ?: return@LaunchedEffect
            val dir = File(ctx.filesDir, DecompileService.DIR)
            val t0 = System.currentTimeMillis()
            while (true) {
                val prog = File(dir, "$id.progress")
                if (prog.exists()) {
                    val p = prog.readText()
                    jobState = "running:$p"
                }
                val done = File(dir, "$id.done")
                if (done.exists()) {
                    val meta = try { org.json.JSONObject(done.readText()) } catch (t: Throwable) { org.json.JSONObject() }
                    val rp = meta.optString("result")
                    funcs = meta.optInt("funcs")
                    insns = meta.optInt("insns")
                    elapsedMs = meta.optLong("ms")
                    fusedFlag = meta.optBoolean("fused")
                    val err = meta.optString("error")
                    if (err.isNotEmpty()) {
                        jobState = "error:$err"
                    } else {
                        jobState = if (fusedFlag) "fused" else "done"
                        if (rp.isNotEmpty()) {
                            val f = File(rp)
                            if (f.exists()) result = f.readText()
                        }
                    }
                    busy = false
                    return@LaunchedEffect
                }
                if (System.currentTimeMillis() - t0 > 15 * 60 * 1000L) {
                    jobState = "error:反编译服务已意外终止（可能内存不足被系统回收）"
                    busy = false
                    return@LaunchedEffect
                }
                delay(500)
            }
        }

        // ---- 把当前 .so 交到独立进程跑全量转译 ----
        fun launchJob(m: String) {
            if (busy) return
            val id = java.util.UUID.randomUUID().toString()
            val dir = File(ctx.filesDir, DecompileService.DIR).apply { mkdirs() }
            val input = File(dir, "$id.so")
            try {
                input.writeBytes(bytes)
            } catch (t: Throwable) {
                Toast.makeText(ctx, "写入任务文件失败: ${t.message}", Toast.LENGTH_SHORT).show()
                return
            }
            mode = m
            busy = true
            result = ""
            jobState = "running:0/0"
            jobId = id
            Toast.makeText(
                ctx,
                "已提交全量反编译任务，正在独立进程执行…（App 内实时显示进度）",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(ctx, DecompileService::class.java).apply {
                putExtra(DecompileService.EXTRA_INPUT, input.absolutePath)
                putExtra(DecompileService.EXTRA_ID, id)
                putExtra(DecompileService.EXTRA_MODE, m)
            }
            try {
                androidx.core.content.ContextCompat.startForegroundService(ctx, intent)
            } catch (t: Throwable) {
                Toast.makeText(ctx, "启动反编译服务失败: ${t.message}", Toast.LENGTH_LONG).show()
                busy = false
            }
        }

        // ---- 先真实生成，按实际 C 源码行数决定是否需要“我确认” ----
        // < 2000 行：直接在主进程后台线程生成并显示，不弹窗；
        // ≥ 2000 行：弹确认框，确认后交给独立进程（DecompileService）重新全量跑。
        fun start(m: String) {
            if (busy) return
            busy = true
            mode = m
            result = ""
            jobState = ""
            bigLines = 0
            Toast.makeText(
                ctx,
                "正在转译成完整 $m 源码…根据设备性能不同，时间也不同，请稍候",
                Toast.LENGTH_LONG
            ).show()
            val t0 = System.currentTimeMillis()
            scope.launch(Dispatchers.Default) {
                try {
                    val out = FullDecompiler.generate(elf)
                    val text = if (m == "C") out.c else out.java
                    val lines = text.count { it == '\n' } + 1
                    withContext(Dispatchers.Main) {
                        if (lines < 2000) {
                            // 小文件：直接用这次生成结果
                            result = text
                            elapsedMs = System.currentTimeMillis() - t0
                            funcs = out.funcs
                            insns = out.insns
                            fusedFlag = out.fused
                            busy = false
                        } else {
                            // 大文件：实测超过 2000 行，弹确认，确认后交独立进程
                            bigLines = lines
                            busy = false
                            showConfirm = true
                            confirmText = ""
                        }
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        result = "转换失败: ${t.message ?: t.javaClass.simpleName}"
                        elapsedMs = System.currentTimeMillis() - t0
                        busy = false
                    }
                }
            }
        }

        val exportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri: Uri? ->
            if (uri == null || result.isEmpty()) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(result.toByteArray()) }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "已导出 $mode 源码", Toast.LENGTH_SHORT).show()
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "导出失败: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val confirmOk = confirmText.trim() == "我确认"

        LazyColumn(modifier) {
            item {
                Column(Modifier.padding(12.dp)) {
                    // 按钮放最顶，一眼可见
                    Row {
                        Button(onClick = { start("C") }, enabled = !busy) {
                            Text(if (busy && mode == "C") "转译中…" else "生成完整 C 源码")
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { start("Java") }, enabled = !busy) {
                            Text(if (busy && mode == "Java") "转译中…" else "生成完整 Java 源码")
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "点击后先真实生成并测量源码行数：低于 2000 行直接出结果；达到 2000 行及以上才需要输入“我确认”交给独立进程。",
                        fontSize = 11.sp, color = Color(0xFF80CBC4)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("完整转译 (C / Java)", fontSize = 18.sp, color = Color.White)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "把整个 .so 的所有函数转译成结构完整、可编译运行的 C 源码和 Java 源码（状态机式，每条指令都保留语义）。",
                        fontSize = 12.sp, color = Color.Gray
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "全量模式会在独立进程中执行（与主界面隔离），并在通知栏实时显示进度；内存逼近极限时会保护性熔断并保存已生成部分。",
                        fontSize = 12.sp, color = Color(0xFF80CBC4)
                    )
                    if (busy) {
                        Spacer(Modifier.height(8.dp))
                        val msg = when {
                            jobState.startsWith("running:") -> {
                                val p = jobState.removePrefix("running:")
                                "独立进程转译中… ${p.split("/").getOrNull(0)} / ${p.split("/").getOrNull(1)} 个函数（通知栏可看进度）"
                            }
                            else -> "正在提交/启动反编译服务…"
                        }
                        Text(msg, color = Color(0xFF80CBC4))
                    }
                    if (elapsedMs > 0L && result.isNotEmpty() && !busy) {
                        Spacer(Modifier.height(8.dp))
                        val status = when (jobState) {
                            "fused" -> "（内存已达物理极限，任务已保护性熔断，已生成部分已保存）"
                            else -> "完成"
                        }
                        Text(
                            "$status：$funcs 个函数 / $insns 条指令，耗时 ${elapsedMs}ms，架构 ${elf.archName}",
                            fontSize = 12.sp,
                            color = if (jobState == "fused") Color(0xFFFFB74D) else Color(0xFF81C784)
                        )
                        Spacer(Modifier.height(4.dp))
                        Row {
                            Button(
                                onClick = {
                                    val t = result
                                    val cl = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cl.setPrimaryClip(android.content.ClipData.newPlainText("so-source", t))
                                    if (t.length > 400_000) {
                                        Toast.makeText(ctx, "源码过长(${t.length}字符)，建议用导出", Toast.LENGTH_LONG).show()
                                    } else {
                                        Toast.makeText(ctx, "已复制 ${t.length} 字符", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = result.isNotEmpty()
                            ) { Text("复制") }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { exportLauncher.launch("translated_$mode.${if (mode == "C") "c" else "java"}") },
                                enabled = result.isNotEmpty()
                            ) { Text("导出") }
                        }
                    }
                    if (jobState.startsWith("error:")) {
                        Spacer(Modifier.height(8.dp))
                        Text(jobState.removePrefix("error:"), color = Color(0xFFEF5350))
                    }
                }
            }
            if (result.isNotEmpty() && !busy) {
                item {
                    Text(
                        if (result.length > 500_000) result.take(500_000) + "\n\n…… 源码过长，仅预览前 500KB（复制/导出会包含完整内容）……" else result,
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFE0E0E0)
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }

        // ---- 发射密码确认弹窗 ----
        if (showConfirm) {
            AlertDialog(
                onDismissRequest = { showConfirm = false; confirmText = "" },
                title = { Text("⚠️ 【极度危险】全量强制反编译确认", color = Color(0xFFEF5350), fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        Text(
                            if (bigLines > 0) "本次实测将生成约 $bigLines 行源码（已超过 2000 行阈值）。"
                            else "本次生成源码已超过 2000 行阈值。",
                            color = Color(0xFFFFD54F), fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("您正在试图突破物理算力极限。", color = Color(0xFFEF5350), fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "该操作将强行翻译数万条 ARM64 汇编指令。预计将占用 2GB-5GB 的瞬时运行内存。",
                            color = Color(0xFFEF5350)
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "您的手机将面临：严重发热、极度卡顿、系统强制杀后台、甚至直接黑屏或死机变砖。",
                            color = Color(0xFFEF5350)
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "强烈警告：如果您的手机运行内存低于 5GB，请不要执行此操作！",
                            color = Color(0xFFFF1744), fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "请确保手机电量充足，并放置在空调风口或散热背夹上。",
                            color = Color(0xFFFFD54F)
                        )
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = confirmText,
                            onValueChange = { confirmText = it },
                            label = { Text("请输入“我确认”以开启此项致命任务") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showConfirm = false
                            confirmText = ""
                            launchJob(mode)
                        },
                        enabled = confirmOk,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (confirmOk) Color(0xFFD32F2F) else Color(0xFF37474F)
                        )
                    ) { Text("确认执行", color = Color.White, fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { showConfirm = false; confirmText = "" }) { Text("取消") }
                }
            )
        }
    }

    /** Manifest 标签页：显示解析后的 AndroidManifest.xml（含二进制 AXML）。
     *  整个页面放在 LazyColumn 里，保证上下滑动看全所有内容；
     *  最下方是「修改窗口」——纯明文、无分析文字、可编辑、可滚动。 */
    @Composable
    fun ManifestPanel(text: String?, modifier: Modifier) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var editText by remember(text) { mutableStateOf(text ?: "") }
        val exportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                var savedBinary = false
                try {
                    // 明文 -> 二进制 AXML（MT 管理器可直接打开，无需反编译）
                    val bin = try {
                        AXmlWriter.encode(editText)
                    } catch (t: Throwable) {
                        null // 用户改坏了结构：退回保存明文
                    }
                    contentResolver.openOutputStream(uri)?.use { s ->
                        if (bin != null) {
                            s.write(bin)
                            savedBinary = true
                        } else {
                            s.write(editText.toByteArray())
                        }
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            ctx,
                            if (savedBinary) "已保存为二进制 AXML（MT 可直接打开）" else "XML 结构有误，已保存为明文，请检查修改",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (t2: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "保存失败: ${t2.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        if (text == null) {
            Text(
                "（打开 AndroidManifest.xml / 二进制 AXML 文件后在这里显示）",
                Modifier.padding(12.dp)
            )
            return
        }

        LazyColumn(modifier) {
            item {
                val perms = Regex("uses-permission[^>]*name=\"([^\"]+)\"").findAll(editText)
                    .map { it.groupValues[1] }.toList()
                val comps = Regex("<(activity|service|receiver|provider)").findAll(editText).count()
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            val cl = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cl.setPrimaryClip(android.content.ClipData.newPlainText("manifest", editText))
                            Toast.makeText(ctx, "已复制 ${editText.length} 字符", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F))
                    ) { Text("复制", fontSize = 12.sp) }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { exportLauncher.launch("AndroidManifest.xml") },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00695C))
                    ) { Text("保存修改", fontSize = 12.sp) }
                }
                Text(
                    "权限 ${perms.size} 个 · 组件 ${comps} 个：${perms.joinToString("、") { it.removePrefix("android.permission.") }}",
                    Modifier.padding(horizontal = 12.dp),
                    fontSize = 11.sp, color = Color(0xFF80CBC4)
                )
                Text(
                    "▼ 修改窗口：纯明文 XML，可直接编辑；点「保存修改」会转回二进制 AXML（MT 直接打开，无需反编译）",
                    Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    fontSize = 11.sp, color = Color(0xFFFFD54F)
                )
            }
            item {
                // 修改窗口：纯明文、可编辑、内部可滚动
                OutlinedTextField(
                    value = editText,
                    onValueChange = { editText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .heightIn(min = 420.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = Color(0xFFE0E0E0)
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF00695C),
                        unfocusedBorderColor = Color(0xFF37474F),
                        focusedContainerColor = Color(0xFF101820),
                        unfocusedContainerColor = Color(0xFF101820),
                        cursorColor = Color(0xFF80CBC4)
                    ),
                    label = { Text("AndroidManifest.xml 明文（可编辑）", fontSize = 11.sp) },
                    minLines = 12
                )
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    @Composable
    fun LogPanel(
        modifier: Modifier,
        externalLog: Pair<String, String>? = null,
        onExternalLogConsumed: () -> Unit = {}
    ) {
        var logText by remember { mutableStateOf("") }
        var fileName by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()

        LaunchedEffect(externalLog) {
            val ext = externalLog ?: return@LaunchedEffect
            logText = ext.first
            fileName = ext.second
            onExternalLogConsumed()
        }

        val picker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                var text = ""
                var err: String? = null
                try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val cap = 32 * 1024 * 1024
                        val buf = ByteArray(cap)
                        var read = 0
                        while (read < cap) {
                            val n = stream.read(buf, read, cap - read)
                            if (n < 0) break
                            read += n
                        }
                        text = String(buf, 0, read, Charsets.UTF_8)
                    }
                    if (text.isEmpty()) err = "文件为空或无法读取"
                } catch (t: Throwable) {
                    err = t.message ?: t.javaClass.simpleName
                }
                val name = uri.lastPathSegment ?: "log"
                withContext(Dispatchers.Main) {
                    logText = text
                    fileName = name
                    if (err != null) {
                        Toast.makeText(this@MainActivity, "读取失败: $err", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        var diagnoses by remember { mutableStateOf<List<LogAnalyzer.Diagnosis>>(emptyList()) }
        var errors by remember { mutableStateOf("") }
        var detectedMods by remember { mutableStateOf<List<String>>(emptyList()) }
        var launcherName by remember { mutableStateOf("") }
        var verdict by remember { mutableStateOf("") }
        var analyzing by remember { mutableStateOf(false) }
        LaunchedEffect(logText) {
            if (logText.isBlank()) return@LaunchedEffect
            analyzing = true
            try {
                val d = withContext(Dispatchers.Default) { LogAnalyzer.analyze(logText) }
                val e = withContext(Dispatchers.Default) { LogAnalyzer.quickSummary(logText) }
                val m = withContext(Dispatchers.Default) { LogAnalyzer.detectMods(logText) }
                val l = withContext(Dispatchers.Default) { LogAnalyzer.detectLauncher(logText) }
                diagnoses = d
                errors = e
                detectedMods = m
                launcherName = l
                verdict = LogAnalyzer.autoSummary(d)
            } catch (t: Throwable) {
                diagnoses = listOf(
                    LogAnalyzer.Diagnosis("低", "分析失败", t.message ?: t.javaClass.simpleName,
                        "这个文件比较特殊，分析器没能处理。不影响 App 使用，可换一个日志试试。")
                )
            } finally {
                analyzing = false
            }
        }

        val exportLogLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri: Uri? ->
            if (uri == null || logText.isBlank()) return@rememberLauncherForActivityResult
            scope.launch(Dispatchers.IO) {
                val out = buildString {
                    appendLine("=== MC 日志分析报告 ===")
                    appendLine("文件: $fileName")
                    appendLine()
                    appendLine("--- 诊断 ---")
                    diagnoses.forEach { d ->
                        appendLine("[${d.severity}] ${d.title}")
                        if (d.mods.isNotEmpty()) appendLine("涉及: ${d.mods.joinToString(" · ")}")
                        appendLine(d.detail)
                        appendLine("建议: ${d.fix}")
                        appendLine()
                    }
                    if (detectedMods.isNotEmpty()) {
                        appendLine("--- 检测到的模组 (${detectedMods.size}) ---")
                        detectedMods.forEach { appendLine(it) }
                        appendLine()
                    }
                    appendLine("--- 错误行摘录 ---")
                    appendLine(errors)
                }
                contentResolver.openOutputStream(uri)?.use { it.write(out.toByteArray()) }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "已导出分析报告", Toast.LENGTH_SHORT).show()
                }
            }
        }

        LazyColumn(modifier) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("MC 启动器日志分析", fontSize = 18.sp, color = Color.White, modifier = Modifier.weight(1f))
                    Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("打开日志") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { exportLogLauncher.launch("log_analysis.txt") },
                        enabled = logText.isNotBlank()
                    ) { Text("导出报告") }
                }
            }
            item {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    Text("支持 FCL / PCL2 / HMCL 导出的 .log / .txt", fontSize = 12.sp, color = Color.Gray)
                    if (fileName.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("当前文件: $fileName (${logText.length} 字符)", fontSize = 11.sp, color = Color(0xFF80CBC4))
                    }
                    if (launcherName.isNotEmpty() && launcherName != "未知") {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "检测到: $launcherName 启动器日志",
                            fontSize = 11.sp,
                            color = Color(0xFF80D8FF)
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
            if (verdict.isNotBlank() && !analyzing) {
                item {
                    Surface(
                        color = Color(0xFF263238),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text("🔍 自动分析", fontSize = 13.sp, color = Color(0xFFFFD54F))
                            Spacer(Modifier.height(4.dp))
                            Text(verdict, fontSize = 13.sp, color = Color.White)
                        }
                    }
                }
            }
            if (analyzing) {
                item { Text("分析中… 请稍候", Modifier.padding(horizontal = 12.dp), color = Color(0xFF80CBC4)) }
            } else if (logText.isBlank()) {
                item { Text("还没选日志。点右上角[打开日志]选一个 .log 文件。", Modifier.padding(horizontal = 12.dp), color = Color.Gray) }
            } else if (diagnoses.isEmpty()) {
                item { Text("没有可用结果", Modifier.padding(horizontal = 12.dp), color = Color.Gray) }
            } else {
                if (detectedMods.isNotEmpty()) {
                    item {
                        Surface(
                            color = Color(0xFF1A2A22),
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Text("检测到 ${detectedMods.size} 个模组", fontSize = 13.sp, color = Color(0xFF81C784))
                                Spacer(Modifier.height(4.dp))
                                val shownMods = detectedMods.take(40)
                                Text(
                                    shownMods.joinToString(" · ") +
                                        (if (detectedMods.size > 40) "\n…等 ${detectedMods.size} 个" else ""),
                                    fontSize = 11.sp,
                                    color = Color(0xFFB0BEC5)
                                )
                            }
                        }
                    }
                }
                items(diagnoses, key = { it.title }) { d ->
                    val color = when (d.severity) {
                        "高" -> Color(0xFFFF8A80)
                        "中" -> Color(0xFFFFB74D)
                        else -> Color(0xFF81C784)
                    }
                    Surface(
                        color = Color(0xFF1E2A32),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text("[${d.severity}] ${d.title}", fontSize = 14.sp, color = color)
                            if (d.mods.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                val prefix = when (d.kind) {
                                    "conflict" -> "冲突双方"
                                    "resourcepack" -> "资源包"
                                    else -> "涉及"
                                }
                                Text(
                                    "$prefix: " + d.mods.joinToString(" · ").take(200),
                                    fontSize = 12.sp,
                                    color = Color(0xFFFFD54F)
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(d.detail, fontSize = 12.sp, color = Color(0xFFE0E0E0))
                            Spacer(Modifier.height(4.dp))
                            Text("建议: ${d.fix}", fontSize = 12.sp, color = Color(0xFF80CBC4))
                        }
                    }
                }
                if (errors.isNotBlank()) {
                    item {
                        Spacer(Modifier.height(12.dp))
                        Text("错误行摘录:", Modifier.padding(horizontal = 12.dp), fontSize = 13.sp, color = Color.White)
                    }
                    item {
                        Text(
                            errors,
                            Modifier.padding(horizontal = 12.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color(0xFFE0E0E0)
                        )
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    private fun scanStrings(bytes: ByteArray): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        var i = 0
        while (i < bytes.size) {
            val c = bytes[i].toInt() and 0xff
            if (c in 0x20..0x7e) {
                val start = i
                val sb = StringBuilder()
                while (i < bytes.size && (bytes[i].toInt() and 0xff) in 0x20..0x7e) {
                    sb.append((bytes[i].toInt() and 0xff).toChar())
                    i++
                }
                if (sb.length >= 4) {
                    out.add(start.toLong() to sb.toString())
                }
            } else {
                i++
            }
        }
        return out
    }

    private fun hexDumpText(b: ByteArray, limitBytes: Int = Int.MAX_VALUE): String = buildString {
        val maxOff = minOf(b.size, limitBytes)
        var off = 0
        while (off < maxOff) {
            val end = minOf(off + 16, maxOff)
            val hex = (off until end).joinToString(" ") { "%02x".format(b[it].toInt() and 0xff) }
            appendLine("%08x  %s".format(off, hex))
            off = end
        }
        if (maxOff < b.size) {
            appendLine("... (文件共 ${b.size} 字节，这里只 dump 了前 $maxOff 字节，完整数据请用导出按钮)")
        }
    }

    private fun hexDumpToStream(b: ByteArray, out: java.io.OutputStream) {
        val writer = out.bufferedWriter(Charsets.US_ASCII)
        var off = 0
        while (off < b.size) {
            val end = minOf(off + 16, b.size)
            val hex = (off until end).joinToString(" ") { "%02x".format(b[it].toInt() and 0xff) }
            writer.write("%08x  %s%n".format(off, hex))
            off = end
        }
        writer.flush()
    }

    private fun overviewText(e: ElfFile): String = buildString {
        appendLine("=== ELF 概览 ===")
        appendLine("架构: ${e.archName}")
        appendLine("64位: ${e.is64Bit}")
        appendLine("入口点: 0x%x".format(e.entry))
        appendLine("节区数: ${e.sections.size}")
        appendLine("符号数(本地): ${e.symbols.size}")
        appendLine("符号数(动态): ${e.dynamicSymbols.size}")
        appendLine()
        appendLine("=== 依赖库 (DT_NEEDED) ===")
        if (e.neededLibs.isEmpty()) appendLine("(无)")
        e.neededLibs.forEach { appendLine("  $it") }
        e.soname?.let { appendLine("SONAME: $it") }
        appendLine()
        appendLine("=== 节区 ===")
        e.sections.forEach { s ->
            appendLine("  %-16s addr=0x%08x size=0x%-6x type=%d".format(s.name, s.addr, s.size, s.type))
        }
    }
}
