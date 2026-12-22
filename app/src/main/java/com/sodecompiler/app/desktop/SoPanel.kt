package com.sodecompiler.app.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.sodecompiler.app.disasm.Disassembler
import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.elf.ElfParser
import com.sodecompiler.app.elf.Symbol
import java.io.File

/**
 * SO 查看面板（合体版）：
 *   上：路径栏（粘贴 MT 管理器复制的完整路径）+ 功能标签页
 *   下：左 = 列表（函数 / 字符串 / 节区），中间留一条几个格子的空白，右 = 详情（汇编 / hex）
 * 外壳（标题栏、×、缩放）由 DesktopWindowService 统一提供，和别的窗口是同一套。
 */
fun buildSoPanel(
    ctx: Context,
    initialPath: String,
    initialTab: Int,
    onNeedFocus: () -> Unit,
    slot: IntakeSlot? = null
): View {
    fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    val main = Handler(Looper.getMainLooper())

    var elf: ElfFile? = null
    var tab = initialTab.coerceIn(0, 7)
    var curPath = ""

    /* ---------------- 路径栏 ---------------- */
    val pathRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val pathEd = EditText(ctx).apply {
        hint = "粘贴 .so 完整路径"
        setHintTextColor(0xFF607D8B.toInt())
        setTextColor(0xFFE7F3F0.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.MONOSPACE
        setSingleLine(true)
        setText(initialPath)
        setPadding(dp(8), dp(5), dp(8), dp(5))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xFF1A2628.toInt())
        }
        setOnClickListener { onNeedFocus() }
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
    }
    pathRow.addView(pathEd, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val openBtn = TextView(ctx).apply {
        text = "打开"
        setTextColor(0xFF06302B.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xFF4DD0C4.toInt())
        }
    }
    pathRow.addView(openBtn, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { leftMargin = dp(8) })

    /* ---------------- 标签行 ---------------- */
    val tabRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    val tabViews = ArrayList<TextView>()
    val names = listOf("概览", "汇编", "伪代码", "完整转换", "字符串", "节区", "十六进制", "Frida")

    /* ---------------- 主体：左列表 | 空白 | 右详情 ---------------- */
    val body = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
    }

    val leftList = android.widget.ListView(ctx).apply {
        divider = null
        dividerHeight = 0
        setBackgroundColor(0x00000000)
    }
    val gap = View(ctx).apply { setBackgroundColor(0x00000000) }
    val rightScroll = ScrollView(ctx).apply {
        setBackgroundColor(0x00000000)
    }
    val detail = TextView(ctx).apply {
        setTextColor(0xFFCFE3E0.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.MONOSPACE
        setPadding(dp(8), dp(6), dp(8), dp(10))
        setTextIsSelectable(true)
    }
    rightScroll.addView(detail, FrameLayoutParams())

    body.addView(leftList, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.42f))
    body.addView(gap, LinearLayout.LayoutParams(dp(6), LinearLayout.LayoutParams.MATCH_PARENT))
    body.addView(rightScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f))

    /* ---------------- 适配器 ---------------- */
    val adapter = object : BaseAdapter() {
        var rows: List<Pair<String, Any?>> = emptyList()
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = rows[position]
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(7), dp(4), dp(7))
            }
            col.addView(TextView(ctx).apply {
                text = row.first
                setTextColor(0xFFE7F3F0.toInt())
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val sub = row.second as? Symbol
            if (sub != null) {
                col.addView(TextView(ctx).apply {
                    text = "0x%08x".format(sub.value) + "  ·  " + sub.size + " B"
                    setTextColor(0xFF78909C.toInt())
                    textSize = 8.5f
                    typeface = Typeface.MONOSPACE
                })
            }
            return col
        }
    }
    leftList.adapter = adapter

    /* ---------------- 渲染 ---------------- */
    /* ---------------- 完整转换（走 App 里同一个独立进程服务） ---------------- */
    var fullState = "还没生成。点「生成 C」或「生成 Java」开始，任务跑在独立进程，不卡这个窗口"
    var fullJobId: String? = null

    fun pollFull(id: String) {
        val dir = File(ctx.filesDir, com.sodecompiler.app.DecompileService.DIR)
        val prog = File(dir, "$id.progress")
        val done = File(dir, "$id.done")
        val t0 = System.currentTimeMillis()
        val tick = object : Runnable {
            override fun run() {
                if (fullJobId != id) return
                if (done.exists()) {
                    val meta = runCatching { org.json.JSONObject(done.readText()) }.getOrNull()
                    val err = meta?.optString("error") ?: ""
                    val rp = meta?.optString("result") ?: ""
                    val funcs = meta?.optInt("funcs") ?: 0
                    val insns = meta?.optInt("insns") ?: 0
                    val ms = meta?.optLong("ms") ?: 0
                    val head = if (err.isNotEmpty()) "转换失败：$err"
                    else "完成：$funcs 个函数 / $insns 条指令 / ${ms} ms"
                    val body = if (rp.isNotEmpty() && File(rp).exists())
                        File(rp).readText().take(200_000) else "（结果文件为空或读不到）"
                    fullState = head + "\n─────────────────────\n" + body
                    detail.text = fullState
                    rightScroll.scrollTo(0, 0)
                    return
                }
                val p = runCatching { if (prog.exists()) prog.readText().trim() else "" }.getOrDefault("")
                fullState = "执行中" + if (p.isEmpty()) "…" else "：$p"
                detail.text = fullState
                if (System.currentTimeMillis() - t0 > 15 * 60 * 1000L) {
                    fullState = "超时：任务可能被系统回收，回 App 里重跑"
                    detail.text = fullState
                    return
                }
                main.postDelayed(this, 500)
            }
        }
        main.postDelayed(tick, 500)
    }

    fun startFull(mode: String) {
        val e = elf ?: run { toast("先打开一个 .so"); return }
        val id = java.util.UUID.randomUUID().toString()
        val dir = File(ctx.filesDir, com.sodecompiler.app.DecompileService.DIR).apply { mkdirs() }
        val input = File(dir, "$id.so")
        runCatching { input.writeBytes(e.bytes) }.onFailure {
            fullState = "写任务文件失败：${it.message}"
            detail.text = fullState
            return
        }
        fullJobId = id
        fullState = "已提交（$mode 模式），独立进程执行中…\n任务 $id"
        detail.text = fullState
        val intent = android.content.Intent(ctx, com.sodecompiler.app.DecompileService::class.java).apply {
            putExtra(com.sodecompiler.app.DecompileService.EXTRA_INPUT, input.absolutePath)
            putExtra(com.sodecompiler.app.DecompileService.EXTRA_ID, id)
            putExtra(com.sodecompiler.app.DecompileService.EXTRA_MODE, mode)
        }
        runCatching {
            androidx.core.content.ContextCompat.startForegroundService(ctx, intent)
        }.onFailure {
            fullState = "启动反编译服务失败：${it.message}\n$fullState"
            detail.text = fullState
        }
        pollFull(id)
    }

    fun renderOverview(e: ElfFile) {
        val sb = StringBuilder()
        sb.append("文件    ").append(File(curPath).name).append('\n')
        sb.append("路径    ").append(curPath).append('\n')
        sb.append("架构    ").append(e.archName).append('\n')
        sb.append("位数    ").append(if (e.is64Bit) "64-bit" else "32-bit").append('\n')
        sb.append("字节序  ").append(if (e.littleEndian) "little-endian" else "big-endian").append('\n')
        sb.append("入口    0x").append("%x".format(e.entry)).append('\n')
        if (!e.soname.isNullOrBlank()) sb.append("soname  ").append(e.soname).append('\n')
        sb.append("节区    ").append(e.sections.size).append(" 个\n")
        sb.append("符号    ").append(e.symbols.size).append(" 个（动态 ").append(e.dynamicSymbols.size).append("）\n")
        sb.append("依赖    ").append(if (e.neededLibs.isEmpty()) "无" else e.neededLibs.joinToString(", ")).append('\n')
        sb.append("大小    ").append(e.bytes.size).append(" B\n")
        detail.text = sb.toString()
    }

    fun renderFunction(e: ElfFile, s: Symbol) {
        val sb = StringBuilder()
        val fallback = "sub_%x".format(s.value)
        sb.append("函数    ").append(if (s.name.isBlank()) fallback else s.name).append('\n')
        sb.append("地址    0x").append("%08x".format(s.value)).append('\n')
        sb.append("大小    ").append(s.size).append(" B\n")
        sb.append("绑定    ").append(if (s.isLocal) "local" else "global").append('\n')
        sb.append("─────────────────────\n")
        runCatching {
            val r = Disassembler.disassembleFunction(e, s)
            if (r.instructions.isEmpty()) {
                sb.append("（该架构暂不支持反汇编，架构：").append(e.archName).append("）\n")
            } else {
                r.instructions.take(400).forEach { sb.append(it.render()).append('\n') }
                if (r.instructions.size > 400) sb.append("… 共 ").append(r.instructions.size).append(" 条\n")
            }
            Unit
        }.onFailure { sb.append("反汇编失败：").append(it.message).append('\n') }
        detail.text = sb.toString()
        rightScroll.scrollTo(0, 0)
    }

    fun renderAsm(e: ElfFile, s: Symbol) {
        val sb = StringBuilder()
        sb.append("函数    ").append(if (s.name.isBlank()) "sub_%x".format(s.value) else s.name).append("\n")
        sb.append("地址    0x").append("%08x".format(s.value)).append("    大小 ").append(s.size).append(" B\n")
        sb.append("─────────────────────\n")
        runCatching {
            val insns = Disassembler.disassembleFunction(e, s).instructions
            if (insns.isEmpty()) sb.append("（该架构暂不支持反汇编：").append(e.archName).append("）\n")
            else sb.append(com.sodecompiler.app.pseudo.PseudoGenerator.renderAsm(insns))
        }.onFailure { sb.append("反汇编失败：").append(it.message).append("\n") }
        detail.text = sb.toString()
        rightScroll.scrollTo(0, 0)
    }

    fun renderPseudo(e: ElfFile, s: Symbol) {
        detail.text = "生成伪代码…"
        Thread {
            val txt = runCatching { com.sodecompiler.app.pseudo.PseudoGenerator.generate(e, s) }
                .getOrElse { "生成失败：" + (it.message ?: it::class.java.simpleName) }
            main.post {
                detail.text = txt
                rightScroll.scrollTo(0, 0)
            }
        }.start()
    }

    fun renderFrida(e: ElfFile, s: Symbol) {
        val lib = File(curPath).name
        val name = if (s.name.isBlank()) "sub_%x".format(s.value) else s.name
        val sb = StringBuilder()
        sb.append("// Frida hook for ").append(lib).append(" :: ").append(name).append("\n")
        sb.append("// 在 PC 上用: frida -U -f <包名> -l hook.js\n")
        sb.append("var lib = \"").append(lib).append("\";\n")
        sb.append("var base = Module.findBaseAddress(lib);\n")
        sb.append("if (!base) { console.log(lib + \" not loaded\"); } else {\n")
        sb.append("  var target = base.add(0x").append("%x".format(s.value)).append(");  // ").append(name).append("\n")
        sb.append("  Interceptor.attach(target, {\n")
        sb.append("    onEnter: function (args) {\n")
        sb.append("      console.log(\"[+] ").append(name).append(" hit\");\n")
        sb.append("      for (var i = 0; i < 8; i++) console.log(\"  x\" + i + \" = \" + args[i]);\n")
        sb.append("      // jstring 参数可以在这里解码：\n")
        sb.append("      // try { console.log(Java.vm.getEnv().getStringUTFChars(args[2], null)); } catch (e) {}\n")
        sb.append("    },\n")
        sb.append("    onLeave: function (retval) {\n")
        sb.append("      console.log(\"[-] ").append(name).append(" ret = \" + retval);\n")
        sb.append("      // retval.replace(ptr(1));  // 想改返回值就放开这行\n")
        sb.append("    }\n")
        sb.append("  });\n")
        sb.append("}\n")
        detail.text = sb.toString()
        rightScroll.scrollTo(0, 0)
    }

    // ---- 十六进制：分页看，不一次性把整库铺成几 MB 文本
    var hexOff = 0
    fun renderHex(e: ElfFile) {
        val per = 4096
        val from = hexOff.coerceIn(0, e.bytes.size)
        val to = (from + per).coerceAtMost(e.bytes.size)
        val sb = StringBuilder()
        sb.append("文件 ").append(File(curPath).name).append("   ").append(e.bytes.size).append(" B")
        sb.append("   偏移 0x").append("%x".format(from)).append(" - 0x").append("%x".format(to)).append("\n")
        sb.append("─────────────────────\n")
        var i = from
        while (i < to) {
            sb.append("%08x  ".format(i))
            val line = StringBuilder()
            for (j in 0 until 16) {
                if (i + j < to) {
                    val b = e.bytes[i + j].toInt() and 0xff
                    sb.append("%02x ".format(b))
                    line.append(if (b in 0x20..0x7e) b.toChar() else '.')
                } else {
                    sb.append("   ")
                    line.append(' ')
                }
            }
            sb.append(" |").append(line).append("|\n")
            i += 16
        }
        sb.append("─────────────────────\n")
        sb.append("用下面的「上一页 / 下一页」翻，跳转填十六进制偏移（如 1a00）\n")
        detail.text = sb.toString()
    }

    fun renderSection(e: ElfFile, name: String, addr: Long, off: Long, size: Long) {
        val sb = StringBuilder()
        sb.append("节区    ").append(name).append('\n')
        sb.append("vaddr   0x").append("%x".format(addr)).append('\n')
        sb.append("offset  0x").append("%x".format(off)).append('\n')
        sb.append("大小    ").append(size).append(" B\n")
        sb.append("─────────────────────\n")
        runCatching {
            val from = off.toInt().coerceIn(0, e.bytes.size)
            val to = (off + minOf(size, 512L)).toInt().coerceIn(from, e.bytes.size)
            var i = from
            while (i < to) {
                sb.append("%08x  ".format(i))
                for (j in 0 until 16) {
                    if (i + j < to) sb.append("%02x ".format(e.bytes[i + j].toInt() and 0xff)) else sb.append("   ")
                }
                sb.append('\n')
                i += 16
            }
        }.onFailure { sb.append("读取失败：").append(it.message).append('\n') }
        detail.text = sb.toString()
    }

    fun fill(el: ElfFile) {
        when (tab) {
            1, 2, 7 -> {
                val fns = (el.symbols + el.dynamicSymbols).distinctBy { it.value to it.name }
                    .filter { it.isFunction && it.name.isNotBlank() }
                    .sortedBy { it.value }
                adapter.rows = fns.map { ("${it.name}") to (it as Any) }
            }
            4 -> {
                val strs = ArrayList<Pair<String, Any?>>()
                var i = 0
                val sb = StringBuilder()
                while (i < el.bytes.size && strs.size < 4000) {
                    val c = el.bytes[i].toInt() and 0xff
                    if (c in 0x20..0x7e) {
                        sb.append(c.toChar())
                    } else {
                        if (sb.length >= 4) strs.add(sb.toString() to null)
                        sb.setLength(0)
                    }
                    i++
                }
                if (sb.length >= 4) strs.add(sb.toString() to null)
                adapter.rows = strs
            }
            5 -> adapter.rows = el.sections.filter { it.name.isNotBlank() }.map {
                (it.name + "   " + it.size + " B") to null
            }
            else -> adapter.rows = emptyList()
        }
        adapter.notifyDataSetChanged()
        leftList.setSelection(0)
        if (tab == 0 || tab == 6) {
            leftList.visibility = View.GONE
            gap.visibility = View.GONE
            rightScroll.visibility = View.VISIBLE
            if (tab == 0) renderOverview(el) else runCatching { renderHex(el) }
        } else if (tab == 3) {
            leftList.visibility = View.GONE
            gap.visibility = View.GONE
            rightScroll.visibility = View.VISIBLE
            detail.text = fullState
        } else {
            leftList.visibility = View.VISIBLE
            gap.visibility = View.VISIBLE
            rightScroll.visibility = View.VISIBLE
            detail.text = when (tab) {
                1 -> "← 点左边的函数，看它的汇编"
                2 -> "← 点左边的函数，生成伪代码"
                7 -> "← 点左边的函数，生成 Frida hook 脚本"
                else -> "← 点左边一项看详细"
            }
        }
    }

    fun load(path: String) {
        val p = PathFix.clean(path)
        val bad = PathFix.problem(p)
        if (bad != null) {
            toast(bad.replace("\n", " "))
            detail.text = bad
            return
        }
        pathEd.setText(p)
        val f = File(p)
        detail.text = "解析中…\n$p"
        Thread {
            val res = runCatching { ElfParser.parse(f.readBytes()) }
            main.post {
                res.onSuccess { e ->
                    elf = e
                    curPath = p
                    fill(e)
                }.onFailure { ex ->
                    detail.text = "打开失败：" + (ex.message ?: ex::class.java.simpleName) + "\n\n路径：" + p
                    toast("打开失败：" + (ex.message ?: "未知错误"))
                }
            }
        }.start()
    }

    leftList.setOnItemClickListener { _, _, pos, _ ->
        val e = elf ?: return@setOnItemClickListener
        val row = adapter.rows.getOrNull(pos) ?: return@setOnItemClickListener
        when (tab) {
            1 -> (row.second as? Symbol)?.let { renderAsm(e, it) }
            2 -> (row.second as? Symbol)?.let { renderPseudo(e, it) }
            7 -> (row.second as? Symbol)?.let { renderFrida(e, it) }
            4 -> {
                runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("so", row.first))
                    toast("已复制")
                }
                detail.text = row.first
            }
            5 -> {
                val s = e.sections.firstOrNull { it.name + "   " + it.size + " B" == row.first }
                if (s != null) renderSection(e, s.name, s.addr, s.offset, s.size)
            }
        }
    }

    /* ---------------- 工具行：完整转换按钮 / 六号页翻页 ---------------- */
    val toolRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    fun toolText(label: String, color: Int, block: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(5), dp(10), dp(5))
        isSingleLine = true
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xFF1E3A38.toInt())
        }
        setOnClickListener { block() }
    }

    fun copyDetail() {
        val t = detail.text?.toString().orEmpty()
        if (t.isBlank()) { toast("没有内容可复制"); return }
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("so", t))
            toast("已复制")
        }
    }

    fun updateTools() {
        toolRow.removeAllViews()
        when (tab) {
            3 -> {
                toolRow.addView(toolText("生成 C", 0xFF4DD0C4.toInt()) { startFull("C") },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
                toolRow.addView(toolText("生成 Java", 0xFF4DD0C4.toInt()) { startFull("Java") },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
                toolRow.addView(toolText("复制结果", 0xFFB2DFDB.toInt()) { copyDetail() })
            }
            6 -> {
                toolRow.addView(toolText("上一页", 0xFFB2DFDB.toInt()) {
                    hexOff = (hexOff - 4096).coerceAtLeast(0)
                    elf?.let { renderHex(it) }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
                toolRow.addView(toolText("下一页", 0xFFB2DFDB.toInt()) {
                    hexOff += 4096
                    elf?.let { e -> if (hexOff >= e.bytes.size) hexOff = (e.bytes.size - 1).coerceAtLeast(0) ; renderHex(e) }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
                val jump = EditText(ctx).apply {
                    hint = "偏移"
                    setTextColor(0xFFE7F3F0.toInt())
                    setHintTextColor(0xFF607D8B.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setSingleLine(true)
                    setPadding(dp(6), dp(3), dp(6), dp(3))
                    inputType = android.text.InputType.TYPE_CLASS_TEXT
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        setColor(0xFF1A2628.toInt())
                    }
                    setOnClickListener { onNeedFocus() }
                }
                toolRow.addView(jump, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
                toolRow.addView(toolText("跳到", 0xFF4DD0C4.toInt()) {
                    val raw = jump.text.toString().trim().removePrefix("0x").ifBlank { "0" }
                    val v = runCatching { raw.toLong(16).toInt() }.getOrElse { -1 }
                    if (v < 0) toast("偏移要十六进制，例如 1a00")
                    else {
                        hexOff = v.coerceIn(0, elf?.bytes?.size ?: 0)
                        elf?.let { renderHex(it) }
                    }
                })
            }
        }
        toolRow.visibility = if (toolRow.childCount > 0) View.VISIBLE else View.GONE
    }

    fun paintTabs(sel: Int) {
        tabViews.forEachIndexed { i, tv ->
            tv.setTextColor(if (i == sel) 0xFF4DD0C4.toInt() else 0xFF78909C.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (i == sel) 0xFF1E3A38.toInt() else 0x00000000)
            }
        }
    }

    names.forEachIndexed { i, n ->
        val tv = TextView(ctx).apply {
            text = n
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isSingleLine = true
            setOnClickListener {
                tab = i
                paintTabs(tab)
                updateTools()
                elf?.let { e -> fill(e) } ?: run {
                    detail.text = "先打开一个 .so"
                }
            }
        }
        tabViews.add(tv)
        tabRow.addView(tv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(2) })
    }
    paintTabs(tab)
    updateTools()

    openBtn.setOnClickListener { load(pathEd.text.toString()) }
    pathEd.setOnEditorActionListener { _, _, _ -> load(pathEd.text.toString()); true }

    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), dp(6), dp(8), dp(6))
        addView(pathRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(android.widget.HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        addView(toolRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })
    }

    if (initialPath.isNotBlank()) load(initialPath) else detail.text = "把 .so 的完整路径粘到上面，点「打开」"

    // 被别的窗口拖进文件时：就在这个窗口里直接打开，不再新开一个窗口
    slot?.open = { raw ->
        val p = PathFix.clean(raw)
        val lower = p.lowercase()
        val isSo = lower.endsWith(".so") || lower.contains(".so.") || lower.endsWith(".elf")
        val isFile = runCatching { File(p).isFile }.getOrDefault(false)
        if (isSo && isFile) {
            pathEd.setText(p)
            load(p)
            true
        } else {
            false
        }
    }

    return root
}

private fun FrameLayoutParams(): android.widget.FrameLayout.LayoutParams =
    android.widget.FrameLayout.LayoutParams(
        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
    )
