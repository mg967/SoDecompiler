package com.sodecompiler.app.desktop

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sodecompiler.app.ai.AiClient
import com.sodecompiler.app.ai.AiMessage
import com.sodecompiler.app.ai.AiToolEnv
import com.sodecompiler.app.ai.AiTools
import com.sodecompiler.app.ai.TermuxBridge
import com.sodecompiler.app.ai.ToolLabels
import com.sodecompiler.app.term.PtyTerminal
import android.graphics.Typeface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 悬浮窗里的 AI 系统窗口。
 *
 * 布局（尺寸按窗口宽高比例自适应）：
 *   顶部  AI 系统设置区域（点标题展开/收起：接口地址、模型、Key）
 *   左栏  设备内置（本机可直接跑的工具清单）
 *   中栏  AI 对话框（消息 + 输入 + 发送/停止）
 *   右栏  可打开的 AI 工具 / 按路径打开
 */
fun buildAiPanel(ctx: Context, onNeedFocus: () -> Unit): View {
    val prefs = ctx.getSharedPreferences("ai_cfg", Context.MODE_PRIVATE)

    // ---------------- 悬浮窗多会话 ----------------
    val convs = mutableListOf<WinConv>().apply { addAll(wReadConvs(prefs)) }
    var convId = (prefs.getString("win_cur", "") ?: "")
        .takeIf { cur -> convs.any { it.id == cur } } ?: convs.first().id
    var newConvAction: () -> Unit = {}
    var listConvAction: () -> Unit = {}
    val main = Handler(Looper.getMainLooper())
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var job: Job? = null
    var busy = false

    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xFF0F1719.toInt())
        setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8))
    }

    // ---------------------------------------------------------------- 顶部：设置区
    val setBody = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(0, dp(ctx, 6), 0, dp(ctx, 6))
    }
    val setHead = TextView(ctx).apply {
        text = "▸  AI 系统设置区域"
        setTextColor(0xFF80CBC4.toInt())
        textSize = 12f
        setPadding(dp(ctx, 6), dp(ctx, 8), dp(ctx, 6), dp(ctx, 8))
        setBackgroundColor(0x22FFFFFF)
        setOnClickListener {
            val open = setBody.visibility == View.GONE
            setBody.visibility = if (open) View.VISIBLE else View.GONE
            text = if (open) "▾  AI 系统设置区域" else "▸  AI 系统设置区域"
        }
    }

    fun cfgEdit(hint: String, value: String, password: Boolean = false): EditText {
        return EditText(ctx).apply {
            this.hint = hint
            setText(value)
            textSize = 11f
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF607D8B.toInt())
            setSingleLine(true)
            setBackgroundColor(0x1AFFFFFF)
            setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
            setOnClickListener { onNeedFocus() }
        }
    }

    val urlIn = cfgEdit("接口地址，如 https://api.openai.com/v1", prefs.getString("baseUrl", "") ?: "")
    val keyIn = cfgEdit("API Key（只存本机）", prefs.getString("apiKey", "") ?: "", password = true)
    val modelIn = cfgEdit("模型名，如 gpt-4o-mini", prefs.getString("model", "gpt-4o-mini") ?: "gpt-4o-mini")

    val status = TextView(ctx).apply {
        setTextColor(0xFF90A4AE.toInt())
        textSize = 10f
        setPadding(0, dp(ctx, 4), 0, 0)
    }

    fun refreshStatus() {
        val m = prefs.getString("model", "") ?: ""
        val ok = !prefs.getString("apiKey", "").isNullOrBlank() || !prefs.getString("proxyBase", "").isNullOrBlank()
        status.text = "模型：${if (m.isBlank()) "未设置" else m}　·　${if (ok) "已配置" else "未配置"}　·　${TermuxBridge.statusText(ctx)}"
    }

    val saveBtn = action(ctx, "保存设置", 0xFFB2DFDB.toInt()) {
        prefs.edit()
            .putString("baseUrl", urlIn.text.toString().trim())
            .putString("apiKey", keyIn.text.toString().trim())
            .putString("model", modelIn.text.toString().trim().ifBlank { "gpt-4o-mini" })
            .apply()
        refreshStatus()
        toast(ctx, "已保存")
    }
    val testBtn = action(ctx, "检查终端", 0xFFB2DFDB.toInt()) {
        status.text = "模型：${prefs.getString("model", "gpt-4o-mini")}　·　${TermuxBridge.statusText(ctx)}"
    }

    setBody.addView(urlIn, lpMatch(ctx, 6))
    setBody.addView(keyIn, lpMatch(ctx, 6))
    setBody.addView(modelIn, lpMatch(ctx, 6))
    val setRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    setRow.addView(saveBtn, LinearLayout.LayoutParams(0, dp(ctx, 32), 1f).apply { rightMargin = dp(ctx, 6) })
    setRow.addView(testBtn, LinearLayout.LayoutParams(0, dp(ctx, 32), 1f))
    setBody.addView(setRow, lpMatch(ctx, 6))
    setBody.addView(status, lpMatch(ctx, 0))

    root.addView(setHead, lpMatch(ctx, 0))
    root.addView(setBody, lpMatch(ctx, 0))

    // ---------------------------------------------------------------- 三栏
    val cols = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = dp(ctx, 6) }
    }

    // 左：设备内置 —— 真正的 shell（就是 App 里那个终端会话，同一个 PTY）
    val left = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xFF101A18.toInt())
        setPadding(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3))
    }
    left.addView(sectionTitle(ctx, "设备内置 · 终端"), lpMatch(ctx, 2))

    val termOut = TextView(ctx).apply {
        typeface = Typeface.MONOSPACE
        textSize = 8.5f
        setTextColor(0xFFB2DFDB.toInt())
        setBackgroundColor(0xFF0A100F.toInt())
        setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
        setLineSpacing(0f, 1.05f)
    }
    val termScroll = ScrollView(ctx).apply {
        isFillViewport = false
        addView(termOut, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))
    }
    left.addView(termScroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.60f
    ))

    // 输出缓冲：走 Termux 的命令结果和回落 PTY 的字节流都写进这里
    val termBuf = StringBuilder()
    fun paintTerm() {
        val t = termBuf.toString()
        termOut.text = if (t.length > 12000) t.takeLast(12000) else t
        termScroll.post { termScroll.fullScroll(View.FOCUS_DOWN) }
    }

    val termBar = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(ctx, 3), 0, dp(ctx, 3))
    }
    val ws = PtyTerminal.workspace(ctx)

    fun termRun(cmd: String) {
        val c = cmd.trimEnd('\n')
        if (c.isBlank()) return
        val termuxReady = runCatching { TermuxBridge.statusText(ctx).startsWith("已连接") }.getOrDefault(false)
        if (termuxReady) {
            termBuf.append("\n\u001b[36m$ " + c + "\u001b[0m\n")
            paintTerm()
            scope.launch {
                val out = withContext(Dispatchers.IO) {
                    runCatching { TermuxBridge.run(ctx, c, 180, false) }
                        .getOrElse { "执行失败：${it.message}" }
                }
                termBuf.append(out.trimEnd() + "\n")
                paintTerm()
            }
        } else {
            // 没装 Termux：回落 App 内置 PTY（只有 sh + busybox 级别的东西）
            if (!PtyTerminal.ensureStarted(ctx)) {
                termBuf.append("\n[终端未启动] 需要 ZeroTermux，或在 App 里先开一次内置终端\n")
                paintTerm()
                return
            }
            PtyTerminal.write(c)
            PtyTerminal.write("\n")
        }
    }

    val wsPath = TextView(ctx).apply {
        textSize = 8.5f
        typeface = Typeface.MONOSPACE
        setTextColor(0xFF80CBC4.toInt())
        setPadding(0, dp(ctx, 2), 0, 0)
        text = "~/"
    }
    val wsList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val wsScroll = ScrollView(ctx).apply {
        isFillViewport = false
        addView(wsList, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    var curDir = ws
    fun sizeLabel(n: Long): String = when {
        n < 1024 -> "${n}B"
        n < 1024 * 1024 -> "${n / 1024}K"
        else -> "${n / (1024 * 1024)}M"
    }

    fun openWorkspaceFile(f: File) {
        val bytes = runCatching { f.readBytes() }.getOrNull()
        if (bytes == null) {
            termBuf.append("\n[读不到] ${f.name}\n")
            paintTerm()
            return
        }
        val looksText = bytes.take(4096).none { it < 9 || (it in 14..31) }
        termBuf.append("\n===== ${f.name}  ${sizeLabel(f.length())} =====\n")
        if (looksText) {
            termBuf.append(String(bytes).take(8000))
        } else {
            termBuf.append("[binary] ${bytes.size} bytes，前 256 字节：\n")
            termBuf.append(bytes.take(256).joinToString(" ") { b -> java.lang.String.format("%02x", b.toInt() and 0xFF) })
        }
        termBuf.append("\n")
        paintTerm()
    }

    fun listWorkspace() {
        wsList.removeAllViews()
        val rel = curDir.absolutePath.removePrefix(ws.absolutePath).trimStart('/')
        wsPath.text = if (rel.isEmpty()) "~/ai_workspace" else "~/$rel"
        if (curDir != ws) {
            wsList.addView(chip(ctx, "..（上级）") {
                curDir.parentFile?.let { curDir = it }
                listWorkspace()
            }, lpMatch(ctx, 2))
        }
        val items = curDir.listFiles()
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            ?: emptyList()
        if (items.isEmpty()) {
            wsList.addView(TextView(ctx).apply {
                text = "(空目录)"
                textSize = 9f
                setTextColor(0xFF607D8B.toInt())
                setPadding(dp(ctx, 3), dp(ctx, 4), dp(ctx, 3), dp(ctx, 4))
            })
        }
        items.take(150).forEach { f ->
            val name = if (f.isDirectory) "▸ ${f.name}" else "${f.name}  ${sizeLabel(f.length())}"
            wsList.addView(chip(ctx, if (name.length > 34) name.take(33) + "…" else name) {
                if (f.isDirectory) {
                    curDir = f
                    listWorkspace()
                } else {
                    openWorkspaceFile(f)
                }
            }, lpMatch(ctx, 2))
        }
    }

    termBar.addView(action(ctx, "目录", 0xFF80CBC4.toInt()) {
        curDir = ws
        listWorkspace()
    }, LinearLayout.LayoutParams(0, dp(ctx, 26), 1f).apply { rightMargin = dp(ctx, 3) })
    termBar.addView(action(ctx, "清屏", 0xFF90A4AE.toInt()) {
        PtyTerminal.clear(); termOut.text = ""
    }, LinearLayout.LayoutParams(0, dp(ctx, 26), 1f).apply { rightMargin = dp(ctx, 3) })
    termBar.addView(action(ctx, "重启", 0xFF90A4AE.toInt()) {
        PtyTerminal.stop()
        if (PtyTerminal.ensureStarted(ctx)) termRun("cd '${ws.absolutePath}' && ls -lh")
    }, LinearLayout.LayoutParams(0, dp(ctx, 26), 1f))
    left.addView(termBar, lpMatch(ctx, 0))

    val termIn = EditText(ctx).apply {
        hint = "\$ 命令"
        textSize = 9f
        typeface = Typeface.MONOSPACE
        setTextColor(Color.WHITE)
        setHintTextColor(0xFF546E7A.toInt())
        setBackgroundColor(0x22FFFFFF)
        setPadding(dp(ctx, 5), dp(ctx, 4), dp(ctx, 5), dp(ctx, 4))
        setSingleLine(true)
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
        setOnClickListener { onNeedFocus() }
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO) {
                val c = text.toString()
                if (c.isNotBlank()) {
                    termRun(c)
                    setText("")
                }
                true
            } else false
        }
    }
    val termGo = action(ctx, "▶", 0xFF4DD0C4.toInt()) {
        val c = termIn.text.toString()
        if (c.isNotBlank()) {
            termRun(c)
            termIn.setText("")
        }
    }
    val termInRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    termInRow.addView(termIn, LinearLayout.LayoutParams(0, dp(ctx, 28), 1f).apply { rightMargin = dp(ctx, 3) })
    termInRow.addView(termGo, LinearLayout.LayoutParams(dp(ctx, 26), dp(ctx, 28)))
    left.addView(termInRow, lpMatch(ctx, 0))
    left.addView(sectionTitle(ctx, "工作区目录"), lpMatch(ctx, 4))
    left.addView(wsPath, lpMatch(ctx, 0))
    left.addView(wsScroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.40f
    ))

    // 真终端输出：订阅 App 内置 PTY 的字节流（Termux 那条路的结果直接拼进 termBuf）
    val termListener: (String) -> Unit = { chunk ->
        termBuf.append(chunk)
        if (termBuf.length > 24000) termBuf.delete(0, termBuf.length - 24000)
        main.post { paintTerm() }
    }
    PtyTerminal.addListener(termListener)
    termOut.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            main.post { runCatching { listWorkspace() } }
            termBuf.setLength(0)
            termBuf.append(PtyTerminal.snapshot())
            paintTerm()
            val termuxReady = runCatching { TermuxBridge.statusText(ctx).startsWith("已连接") }.getOrDefault(false)
            if (termuxReady) {
                termBuf.append("[Termux] connected — full Linux shell\n")
                termBuf.append("[workspace] ${ws.absolutePath}\n")
                termBuf.append("$ ")
                paintTerm()
            } else if (PtyTerminal.ensureStarted(ctx)) {
                main.postDelayed({
                    if (PtyTerminal.isRunning) PtyTerminal.write("cd '${ws.absolutePath}' && pwd && ls -lh\n")
                }, 500)
            } else {
                termBuf.append("[shell] Termux not found, built-in PTY failed to start\n")
                paintTerm()
            }
        }
        override fun onViewDetachedFromWindow(v: View) {
            PtyTerminal.removeListener(termListener)
        }
    })

    // 中：对话框
    val mid = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xFF101A1C.toInt())
        setPadding(dp(ctx, 6), dp(ctx, 4), dp(ctx, 6), dp(ctx, 4))
    }
    val midTitle = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    midTitle.addView(sectionTitle(ctx, "AI 对话框"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    midTitle.addView(chip(ctx, "＋ 新会话") { newConvAction() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    midTitle.addView(chip(ctx, "会话") { listConvAction() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    mid.addView(midTitle, lpMatch(ctx, 2))
    val chat = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 2), dp(ctx, 2), dp(ctx, 2), dp(ctx, 2))
    }
    val chatScroll = ScrollView(ctx).apply {
        isFillViewport = false
        addView(chat, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))
    }
    mid.addView(chatScroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
    ))

    val input = EditText(ctx).apply {
        hint = "问点什么…（可让它执行终端命令、读写文件）"
        textSize = 11f
        setTextColor(Color.WHITE)
        setHintTextColor(0xFF607D8B.toInt())
        setBackgroundColor(0x1AFFFFFF)
        setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        maxLines = 3
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
        setOnClickListener { onNeedFocus() }
    }
    var doSend: () -> Unit = {}
    val sendBtn = action(ctx, "发送", 0xFF4DD0C4.toInt()) { doSend() }
    val stopBtn = action(ctx, "停止", 0xFFEF9A9A.toInt()) {
        runCatching { AiClient.abort() }
        runCatching { job?.cancel() }
    }
    val inputRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(ctx, 4), 0, 0)
    }
    inputRow.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        rightMargin = dp(ctx, 4)
    })
    val btnCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    btnCol.addView(sendBtn, LinearLayout.LayoutParams(dp(ctx, 46), dp(ctx, 28)))
    btnCol.addView(stopBtn, LinearLayout.LayoutParams(dp(ctx, 46), dp(ctx, 26)).apply { topMargin = dp(ctx, 3) })
    inputRow.addView(btnCol)
    mid.addView(inputRow, lpMatch(ctx, 0))

    // 右：可打开的 AI 工具
    val right = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xFF14201F.toInt())
        setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
    }
    right.addView(sectionTitle(ctx, "可打开的 AI 工具"), lpMatch(ctx, 4))
    val rightList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val rightScroll = ScrollView(ctx).apply {
        isFillViewport = false
        addView(rightList, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))
    }
    right.addView(rightScroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
    ))

    val pathIn = EditText(ctx).apply {
        hint = "文件路径（可粘贴整条）"
        textSize = 10f
        setTextColor(Color.WHITE)
        setHintTextColor(0xFF607D8B.toInt())
        setBackgroundColor(0x1AFFFFFF)
        setPadding(dp(ctx, 6), dp(ctx, 4), dp(ctx, 6), dp(ctx, 4))
        setSingleLine(true)
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
    }
    val pathRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    pathRow.addView(pathIn, LinearLayout.LayoutParams(0, dp(ctx, 30), 1f).apply { rightMargin = dp(ctx, 4) })
    right.addView(pathRow, lpMatch(ctx, 4))

    val openByPath = action(ctx, "按路径打开", 0xFFB2DFDB.toInt()) {
        val p = PathFix.clean(pathIn.text.toString())
        when {
            p.isEmpty() -> toast(ctx, "先填路径")
            p.startsWith("content://") -> toast(ctx, "这是 content 地址，不是文件路径，请粘贴 /storage/… 形式")
            else -> {
                val f = File(p)
                val lower = p.lowercase()
                val key = when {
                    lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk") ||
                        lower.endsWith(".zip") || lower.endsWith(".jar") || lower.endsWith(".aar") -> "manifest"
                    lower.endsWith(".nbt") || lower.endsWith(".dat") || lower.endsWith(".mcstructure") -> "nbt"
                    lower.endsWith(".so") || lower.contains(".so.") || lower.endsWith(".elf") -> "so"
                    lower.endsWith(".structure") || lower.endsWith(".schematic") || lower.endsWith(".schem") -> "structure"
                    f.isDirectory -> "files"
                    else -> "files"
                }
                pathIn.setText(p)
                DesktopWindowService.open(ctx, key, path = p)
                toast(ctx, if (f.exists()) "按路径打开：${f.name}" else "路径不存在：$p")
            }
        }
    }
    val tellAi = action(ctx, "告诉 AI 这个路径", 0xFFB2DFDB.toInt()) {
        val p = pathIn.text.toString().trim()
        if (p.isNotEmpty()) {
            input.setText("看一下这个文件：$p")
            input.setSelection(input.text.length)
            onNeedFocus()
        }
    }
    right.addView(openByPath, lpMatch(ctx, 4))
    right.addView(tellAi, lpMatch(ctx, 4))

    cols.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.28f).apply {
        rightMargin = dp(ctx, 4)
    })
    cols.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.46f).apply {
        rightMargin = dp(ctx, 4)
    })
    cols.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.26f))
    root.addView(cols, lpMatch(ctx, 0))

    // ---------------------------------------------------------------- 对话逻辑
    val lines = mutableListOf<Pair<String, String>>()   // role to text
    val env = WinAiEnv(
        ctx,
        { pathIn.text.toString().trim().ifBlank { null } },
        { text -> main.post { termBuf.append(text); paintTerm() } }
    )

    fun persist() {
        wWriteHist(prefs, convId, lines)
        val i = convs.indexOfFirst { it.id == convId }
        if (i >= 0) {
            val first = lines.firstOrNull { it.first == "user" }?.second ?: ""
            if (first.isNotBlank() && convs[i].title.startsWith("会话 ")) {
                convs[i] = convs[i].copy(title = first.replace("\n", " ").take(16))
                wWriteConvs(prefs, convs)
            }
        }
    }

    fun bubble(role: String, text: String) {
        val tv = TextView(ctx).apply {
            this.text = if (role == "tool") text else text
            textSize = if (role == "tool") 9.5f else 11f
            setTextColor(
                when (role) {
                    "user" -> 0xFFE0F2F1.toInt()
                    "tool" -> 0xFF90A4AE.toInt()
                    else -> 0xFFCFD8DC.toInt()
                }
            )
            setPadding(dp(ctx, 7), dp(ctx, 5), dp(ctx, 7), dp(ctx, 5))
            setTextIsSelectable(true)
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8).toFloat()
                setColor(
                    when (role) {
                        "user" -> 0xFF17504A.toInt()
                        "tool" -> 0xFF1A2427.toInt()
                        else -> 0xFF1C2A2D.toInt()
                    }
                )
            }
        }
        val wrap = FrameLayout(ctx).apply {
            setPadding(if (role == "user") dp(ctx, 24) else 0, dp(ctx, 2), if (role == "user") 0 else dp(ctx, 24), dp(ctx, 2))
        }
        wrap.addView(tv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = if (role == "user") Gravity.END else Gravity.START
        })
        chat.addView(wrap, lpMatch(ctx, 0))
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    fun append(role: String, text: String, remember: Boolean = true) {
        bubble(role, text)
        if (remember) lines.add(role to text)
    }

    fun repaintConv() {
        chat.removeAllViews()
        lines.clear()
        lines.addAll(wReadHist(prefs, convId))
        lines.forEach { (r, t) -> bubble(r, t) }
    }

    fun switchTo(id: String) {
        if (id == convId) return
        if (busy) {
            runCatching { AiClient.abort() }
            runCatching { job?.cancel() }
            job = null
            busy = false
            runCatching { status.text = "" }
        }
        wWriteHist(prefs, convId, lines)
        convId = id
        prefs.edit().putString("win_cur", id).apply()
        repaintConv()
    }

    newConvAction = {
        if (busy) {
            runCatching { AiClient.abort() }
            runCatching { job?.cancel() }
            job = null
            busy = false
            runCatching { status.text = "" }
        }
        wWriteHist(prefs, convId, lines)
        val id = "c" + System.currentTimeMillis()
        convs.add(0, WinConv(id, "会话 ${convs.size + 1}", System.currentTimeMillis()))
        wWriteConvs(prefs, convs)
        convId = id
        prefs.edit().putString("win_cur", id).apply()
        chat.removeAllViews()
        lines.clear()
    }

    listConvAction = {
        val labels = convs.map { "${it.title}　(${wReadHist(prefs, it.id).size} 条)" }
        android.app.AlertDialog.Builder(ctx)
            .setTitle("会话（每个会话独立保存上下文）")
            .setItems(Array(labels.size) { labels[it] }) { _, i -> switchTo(convs[i].id) }
            .setNeutralButton("删除当前") { _, _ ->
                if (convs.size > 1) {
                    prefs.edit().remove("win_hist_$convId").apply()
                    convs.removeAll { it.id == convId }
                    wWriteConvs(prefs, convs)
                    convId = convs.first().id
                    prefs.edit().putString("win_cur", convId).apply()
                    repaintConv()
                }
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    fun configured(): Boolean {
        val key = prefs.getString("apiKey", "") ?: ""
        val base = prefs.getString("baseUrl", "") ?: ""
        val proxy = prefs.getString("proxyBase", "") ?: ""
        return (key.isNotBlank() && base.isNotBlank()) || proxy.isNotBlank()
    }

    doSend = snd@{
        val q = input.text.toString().trim()
        if (q.isEmpty() || busy) return@snd
        if (!configured()) {
            setBody.visibility = View.VISIBLE
            setHead.text = "▾  AI 系统设置区域"
            toast(ctx, "先填 API Key + 接口地址（或代理）")
            return@snd
        }
        input.setText("")
        append("user", q)
        persist()
        busy = true
        status.text = "思考中…"

        job = scope.launch {
            try {
                val baseUrl = prefs.getString("baseUrl", "")?.trim() ?: ""
                val apiKey = prefs.getString("apiKey", "")?.trim() ?: ""
                val proxyBase = prefs.getString("proxyBase", "")?.trim() ?: ""
                val secret = prefs.getString("sharedSecret", "")?.trim() ?: ""
                val model = prefs.getString("model", "gpt-4o-mini")?.trim().takeUnless { it.isNullOrBlank() }
                    ?: "gpt-4o-mini"
                val useProxy = proxyBase.isNotBlank()
                var token = prefs.getString("token", "") ?: ""
                val expireAt = prefs.getLong("tokenExpireAt", 0L)
                if (useProxy && (token.isBlank() || System.currentTimeMillis() > expireAt - 60_000L)) {
                    status.text = "换取临时 Token…"
                    val deviceId = "sodec-" + android.provider.Settings.Secure.getString(
                        ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID
                    )
                    val pair = withContext(Dispatchers.IO) {
                        AiClient.fetchToken(proxyBase, deviceId, secret)
                    }
                    token = pair.first
                    prefs.edit().putString("token", token).putLong("tokenExpireAt", pair.second).apply()
                }

                val callBase = if (useProxy) proxyBase else baseUrl
                val callKey = if (useProxy) token else apiKey
                val endpoint = if (useProxy) proxyBase.trimEnd('/') + "/chat" else null

                val msgs = ArrayList<AiMessage>()
                msgs.add(
                    AiMessage(
                        "system",
                        "你是跑在「so文件查看器」系统悬浮窗里的助手。可用工具：" +
                            "终端命令（termux_run）、文件列表/读取/写入/替换/搜索/删除、代码执行、抓网页、APK 解析、文件破译（file_crack）、设备信息。" +
                            "规则：1) 需要真实 Linux 工具链时用 termux_run，当前目录是可写工作区，别往 /storage/emulated/0 根目录写；" +
                            "2) 悬浮窗里没有打开的 NBT / ELF / 结构文件，用户要用那些能力时提示他去对应窗口；" +
                            "3) 回答用简体中文，简洁直接，别编造工具，别报英文工具名（用「终端执行命令」「读取文件」这种说法）；" +
                            "4) 破坏性命令不要尝试；" +
                            "5) 每条命令返回里都有【状态】和【exitCode】：非 0 就是失败，不许说成完成；" +
                            "6) 命令失败后不要原样重跑，先看 stderr 和 term_log 定位再换做法。同一条命令连续失败两次会被工具层直接拒绝；" +
                            "7) 别把输出重定向进文件再读回来（... > out.txt 2>&1），工具已经直接返回 stdout / stderr / exitCode；" +
                            "8) 环境事实：Termux 源里没有 dotnet 系列包（dotnet-host / dotnet-runtime / dotnet-hostfxr / dotnet-sdk 全 404），不要装；要 .NET 用 proot-distro 装 Ubuntu，或改 python / nodejs；" +
                            "9) 想确认之前跑过什么、成功没有，用 term_log 看记录，不要靠重跑验证。"
                    )
                )
                lines.forEach { (r, t) ->
                    when (r) {
                        "user" -> msgs.add(AiMessage("user", t))
                        "assistant" -> msgs.add(AiMessage("assistant", t))
                        "tool" -> {
                            // 必须保留工具结果（尤其 exitCode），否则模型下一轮只能靠重跑来确认，
                            // 这正是「同一条命令反复失败」的死循环来源
                            val body = if (t.length <= 1800) t
                            else t.take(1400) + "\n…（中间省略）…\n" + t.takeLast(380)
                            msgs.add(AiMessage("assistant", "（此前执行的工具结果）\n$body"))
                        }
                    }
                }

                var answer: String? = null
                var logIndex = -1
                val sigs = ArrayList<String>()
                val maxRounds = 14
                for (round in 0 until maxRounds) {
                    val rec = TermuxBridge.recent(10)
                    if (rec.isNotBlank()) {
                        val m = AiMessage("system", "【最近终端执行记录（含退出码）】\n$rec")
                        if (logIndex in 0 until msgs.size) msgs[logIndex] = m
                        else { msgs.add(m); logIndex = msgs.size - 1 }
                    }
                    status.text = if (round == 0) "思考中…" else "执行工具（第 ${round + 1} 轮）…"
                    val res = withContext(Dispatchers.IO) {
                        AiClient.chat(callBase, callKey, model, msgs, AiTools.definitions, endpoint)
                    }
                    if (res.toolCalls.isEmpty()) {
                        answer = res.content ?: "（模型返回了空内容）"
                        break
                    }
                    val sig = res.toolCalls.joinToString("\n") { it.name + ":" + it.arguments.take(90) }
                    sigs.add(sig)
                    if (sigs.size >= 3 && sigs.takeLast(3).distinct().size == 1) {
                        answer = "（连续 3 轮都在做同一件事，已经停下。这条命令大概率跑不通，换个做法或把失败截图发我。）"
                        break
                    }
                    msgs.add(AiMessage("assistant", res.content, res.toolCalls))
                    for (call in res.toolCalls) {
                        val out = withContext(Dispatchers.IO) {
                            AiTools.execute(call.name, call.arguments, env)
                        }
                        msgs.add(AiMessage("tool", out, toolCallId = call.id, name = call.name))
                        append("tool", "${ToolLabels.display(call.name)}\n$out")
                    }
                }
                append("assistant", answer ?: "（连续 $maxRounds 轮工具调用后暂停：这轮没跑通，别再原地重试。把失败的那条发我再换方案。）")
                persist()
            } catch (c: CancellationException) {
                append("assistant", "（已停止）")
                persist()
            } catch (t: Throwable) {
                append("assistant", "请求失败：${t.message}")
                persist()
            } finally {
                busy = false
                status.text = ""
                job = null
            }
        }
    }

    // 恢复当前会话的历史
    lines.addAll(wReadHist(prefs, convId))
    lines.forEach { (r, t) -> bubble(r, t) }


    // 右栏：可打开的 AI 工具入口
    listOf(
        "文件" to "files",
        "文件破译" to "crack",
        "SO 查看" to "so",
        "MC 查询" to "mc",
        "清单" to "manifest",
        "NBT" to "nbt",
        "结构" to "structure"
    ).forEach { (label, key) ->
        rightList.addView(chip(ctx, label) { DesktopWindowService.open(ctx, key) }, lpMatch(ctx, 3))
    }

    refreshStatus()
    return root
}

// ---------------------------------------------------------------- 悬浮窗 AI 的工具环境

private class WinAiEnv(
    private val ctx: Context,
    private val pathRef: () -> String?,
    /** 把 AI 执行的命令与输出同步回显到左栏终端 */
    private val onShellEcho: (String) -> Unit = {}
) : AiToolEnv {

    override fun describe(): String = buildString {
        appendLine("运行环境：Android ${android.os.Build.VERSION.RELEASE}（SDK ${android.os.Build.VERSION.SDK_INT}），系统悬浮窗")
        appendLine("这个窗口能用的：终端命令、文件读写与搜索、代码执行、网页抓取、APK 解析、文件破译、设备信息")
        appendLine("没有打开的 NBT / ELF / 结构文件；这些要在各自的窗口里操作")
        pathRef()?.let { appendLine("用户在前一个路径框里填了：$it（要读内容就用 file_read 或 file_crack）") }
    }

    override fun nbtTree(): String? = null
    override fun nbtGet(path: String): String? = null
    override fun nbtSet(path: String, value: String): String =
        "悬浮窗 AI 里没有打开的 NBT 文档，请到 NBT 窗口打开文件后在那里改"
    override fun hexRead(offset: Int, len: Int): String? = null
    override fun hexWrite(offset: Int, hex: String): String =
        "悬浮窗 AI 里没有打开的 ELF 文件，请到 SO 查看窗口打开后再改"
    override fun searchStrings(query: String): String? = null
    override fun disasm(name: String): String? = null

    override suspend fun runShell(cmd: String, timeoutSec: Int, lane: Int): String {
        onShellEcho("\n[AI] \$ " + cmd + "\n")
        val out = TermuxBridge.run(ctx, cmd, timeoutSec, false, lane)
        onShellEcho(
            out.trimEnd() + "\n" +
                (when (val e = TermuxBridge.exitOf(out)) {
                    0 -> "[exit 0 · 成功]\n"
                    -1 -> "[没拿到退出码 · 结果不可信]\n"
                    else -> "[exit $e · 失败]\n"
                })
        )
        return out
    }

    override suspend fun runShellBg(cmd: String, name: String, lane: Int): String =
        TermuxBridge.startBg(ctx, cmd, name, lane)

    override suspend fun bgStatus(jobId: Int): String = TermuxBridge.bgStatus(ctx, jobId)

    override fun shellStatus(): String = TermuxBridge.statusText(ctx)
    override fun appCtx(): Context = ctx
}

// ---------------------------------------------------------------- 小工具

private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

private fun lpMatch(ctx: Context, top: Int): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(ctx, top) }

private fun sectionTitle(ctx: Context, text: String): TextView = TextView(ctx).apply {
    this.text = text
    setTextColor(0xFF80CBC4.toInt())
    textSize = 11f
    setPadding(0, dp(ctx, 2), 0, dp(ctx, 4))
}

private fun action(ctx: Context, label: String, color: Int, block: () -> Unit): TextView =
    TextView(ctx).apply {
        text = label
        setTextColor(color)
        textSize = 11f
        gravity = Gravity.CENTER
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(ctx, 4), dp(ctx, 5), dp(ctx, 4), dp(ctx, 5))
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 8).toFloat()
            setColor(0x33FFFFFF)
        }
        setOnClickListener { block() }
    }

private fun chip(ctx: Context, label: String, block: () -> Unit): TextView =
    TextView(ctx).apply {
        text = label
        setTextColor(0xFFB2DFDB.toInt())
        textSize = 10f
        gravity = Gravity.CENTER_VERTICAL
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(ctx, 5), dp(ctx, 5), dp(ctx, 5), dp(ctx, 5))
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 6).toFloat()
            setColor(0x22FFFFFF)
        }
        setOnClickListener { block() }
    }

private fun toast(ctx: Context, msg: String) {
    runCatching { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show() }
}

// ---------------------------------------------------------------- 悬浮窗会话存储

private data class WinConv(val id: String, val title: String, val ts: Long)

private fun wReadConvs(prefs: SharedPreferences): MutableList<WinConv> {
    val list = ArrayList<WinConv>()
    runCatching {
        val arr = JSONArray(prefs.getString("win_convs", "[]") ?: "[]")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            list.add(WinConv(id, o.optString("title", "会话"), o.optLong("ts", 0L)))
        }
    }
    if (list.isEmpty()) {
        val id = "c0"
        list.add(WinConv(id, "默认会话", System.currentTimeMillis()))
        // 旧版的单条 win_hist 搬进来，不丢记录
        val old = prefs.getString("win_hist", "") ?: ""
        if (old.isNotEmpty() && (prefs.getString("win_hist_$id", "") ?: "").isEmpty()) {
            prefs.edit().putString("win_hist_$id", old).apply()
        }
        wWriteConvs(prefs, list)
    }
    return list
}

private fun wWriteConvs(prefs: SharedPreferences, list: List<WinConv>) {
    runCatching {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("title", it.title).put("ts", it.ts)) }
        prefs.edit().putString("win_convs", arr.toString()).apply()
    }
}

private fun wReadHist(prefs: SharedPreferences, id: String): List<Pair<String, String>> {
    val out = ArrayList<Pair<String, String>>()
    runCatching {
        val arr = JSONArray(prefs.getString("win_hist_$id", "[]") ?: "[]")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("t", "")
            if (t.isNotEmpty()) out.add(o.optString("r", "assistant") to t)
        }
    }
    return out
}

private fun wWriteHist(prefs: SharedPreferences, id: String, lines: List<Pair<String, String>>) {
    runCatching {
        val arr = JSONArray()
        lines.takeLast(40).forEach { (r, t) -> arr.put(JSONObject().put("r", r).put("t", t)) }
        prefs.edit().putString("win_hist_$id", arr.toString()).apply()
    }
}
