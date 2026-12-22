package com.sodecompiler.app.desktop

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.sodecompiler.app.nbt.NbtFile
import com.sodecompiler.app.world.WorldScan
import java.io.File

private fun wdp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

/**
 * 存档结构提取窗口。
 *
 * 存在的理由：网易版 / 基岩版把结构塞在世界的 db（LevelDB）里，不是独立文件，
 * 在文件管理器里翻根本翻不到。这里直接读库 + 扫目录，把 structuretemplate_* 拎出来，
 * 一键导出成 .mcstructure 和 Java .nbt。
 */
fun buildWorldPanel(ctx: Context, initialPath: String, onNeedFocus: () -> Unit): View {
    val main = Handler(Looper.getMainLooper())

    fun bg(color: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = wdp(ctx, 8).toFloat()
        setColor(color)
    }

    val outer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(wdp(ctx, 8), wdp(ctx, 8), wdp(ctx, 8), wdp(ctx, 8))
    }

    val tip = TextView(ctx).apply {
        text = "扫存档目录（网易版在 Android/data/com.netease.x19/files/minecraftWorlds）。\n" +
            "结构优先从 world/db 里取 structuretemplate，目录里的 .mcstructure/.nbt/.schematic 也一起认。"
        setTextColor(0xFF8FA6A2.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setLineSpacing(0f, 1.15f)
    }
    outer.addView(tip)

    // 路径行
    val pathRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, wdp(ctx, 6), 0, wdp(ctx, 4))
    }
    val ed = EditText(ctx).apply {
        hint = "存档根目录或单个世界文件夹，例如 …/minecraftWorlds/<世界>"
        setHintTextColor(0xFF607D8B.toInt())
        setTextColor(0xFFE7F3F0.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.MONOSPACE
        setSingleLine(true)
        setText(initialPath)
        setPadding(wdp(ctx, 8), wdp(ctx, 5), wdp(ctx, 8), wdp(ctx, 5))
        background = bg(0xFF1A2628.toInt())
        setOnClickListener { onNeedFocus() }
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
    }
    pathRow.addView(ed, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val btnScan = TextView(ctx).apply {
        text = "扫描"
        gravity = Gravity.CENTER
        setTextColor(0xFF06201D.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setPadding(wdp(ctx, 12), wdp(ctx, 7), wdp(ctx, 12), wdp(ctx, 7))
        background = bg(0xFF4DD0C4.toInt())
    }
    pathRow.addView(btnScan, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = wdp(ctx, 6)
    })
    outer.addView(pathRow)

    val btnProbe = TextView(ctx).apply {
        text = "自动探测存档位置"
        gravity = Gravity.CENTER
        setTextColor(0xFFCBD9D6.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setPadding(wdp(ctx, 10), wdp(ctx, 6), wdp(ctx, 10), wdp(ctx, 6))
        background = bg(0xFF1F2E30.toInt())
    }
    outer.addView(btnProbe, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = wdp(ctx, 2)
        bottomMargin = wdp(ctx, 6)
    })

    val status = TextView(ctx).apply {
        text = "还没扫描。点「自动探测存档位置」或直接填路径后按「扫描」。"
        setTextColor(0xFFB7C9C5.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.MONOSPACE
        setLineSpacing(0f, 1.1f)
    }
    outer.addView(status)

    val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val scroll = ScrollView(ctx).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(listBox)
    }
    outer.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    val exportAll = TextView(ctx).apply {
        text = "导出所有结构"
        gravity = Gravity.CENTER
        setTextColor(0xFF06201D.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setPadding(wdp(ctx, 12), wdp(ctx, 8), wdp(ctx, 12), wdp(ctx, 8))
        background = bg(0xFF4DD0C4.toInt())
        visibility = View.GONE
    }
    outer.addView(exportAll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = wdp(ctx, 6)
    })

    var hits = emptyList<WorldScan.Hit>()
    var exportTarget: File? = null

    fun outDir(): File =
        WorldScan.exportDir(File(ctx.getExternalFilesDir(null), "structures"))

    fun row(text: String, color: Int, onClick: (() -> Unit)?): TextView {
        val v = TextView(ctx).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(wdp(ctx, 8), wdp(ctx, 6), wdp(ctx, 8), wdp(ctx, 6))
            background = bg(0xFF162224.toInt())
            this.text = text
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
        listBox.addView(v, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = wdp(ctx, 4) })
        return v
    }

    fun exportOne(h: WorldScan.Hit) {
        status.text = "导出中：${h.name}"
        Thread {
            val files = runCatching { WorldScan.export(h, outDir()) }.getOrDefault(emptyList())
            main.post {
                if (files.isEmpty()) {
                    status.text = "导出失败：${h.name}"
                    Toast.makeText(ctx, "导出失败", Toast.LENGTH_SHORT).show()
                } else {
                    status.text = "已导出 ${files.size} 个文件：\n" +
                        files.joinToString("\n") { it.absolutePath }
                    Toast.makeText(ctx, "结构已导出到 ${files[0].parentFile?.name}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    fun showDump(h: WorldScan.Hit) {
        val doc = h.doc ?: run {
            status.text = "不是 NBT：${h.name}"
            return
        }
        val sb = StringBuilder()
        sb.append("文件    ").append(h.name).append('\n')
        sb.append("来源    ").append(h.source).append('\n')
        sb.append("版本    ").append(doc.edition).append(" / ").append(doc.compression).append('\n')
        sb.append("根名    ").append(doc.rootName).append('\n')
        sb.append("─────\n")
        for ((k, v) in doc.root.entries) {
            sb.append(k).append("  ").append(com.sodecompiler.app.nbt.NbtTag.shortName(v.type))
            when (v) {
                is com.sodecompiler.app.nbt.NbtTag.StringTag -> sb.append("  \"").append(v.v.take(60)).append('"')
                is com.sodecompiler.app.nbt.NbtTag.IntTag -> sb.append("  ").append(v.v)
                is com.sodecompiler.app.nbt.NbtTag.LongTag -> sb.append("  ").append(v.v)
                is com.sodecompiler.app.nbt.NbtTag.CompoundTag -> sb.append("  {").append(v.entries.size).append('}')
                is com.sodecompiler.app.nbt.NbtTag.ListTag -> sb.append("  [").append(v.items.size).append(']')
                is com.sodecompiler.app.nbt.NbtTag.ByteArrayTag -> sb.append("  ").append(v.v.size).append(" 字节")
                is com.sodecompiler.app.nbt.NbtTag.IntArrayTag -> sb.append("  ").append(v.v.size).append(" 个 int")
                is com.sodecompiler.app.nbt.NbtTag.LongArrayTag -> sb.append("  ").append(v.v.size).append(" 个 long")
                else -> Unit
            }
            sb.append('\n')
        }
        status.text = sb.toString()
    }

    fun render(results: List<Pair<File, List<WorldScan.Hit>>>) {
        listBox.removeAllViews()
        hits = results.flatMap { it.second }
        exportTarget = results.firstOrNull()?.first
        if (hits.isEmpty()) {
            row("这个路径下没找到 NBT 数据。\n· 确认选的是世界文件夹（里面有 db/ 或 level.dat）\n· 网易版未启动过该世界时 db 可能是空的", 0xFF8FA6A2.toInt(), null)
            status.text = "扫描完成：0 条"
            exportAll.visibility = View.GONE
            return
        }
        for ((world, worldHits) in results) {
            row("● ${WorldScan.worldName(world)}　${worldHits.size} 条　${world.absolutePath}", 0xFF4DD0C4.toInt(), null)
            for (h in worldHits.take(200)) {
                val tag = when {
                    h.structure != null -> "结构"
                    h.kind == "区块数据" -> "区块"
                    h.kind == "存档数据" -> "存档"
                    else -> "NBT"
                }
                val color = if (h.structure != null) 0xFFE7F3F0.toInt() else 0xFF9CB2AD.toInt()
                row("[$tag] ${h.name.take(48)}　${h.sizeBytes / 1024} KB　${WorldScan.explain(h)}", color) {
                    if (h.structure != null) exportOne(h) else showDump(h)
                }
            }
        }
        val stCount = hits.count { it.structure != null }
        status.text = "扫描完成：${hits.size} 条，其中结构 $stCount 个" +
            if (stCount > 0) "。点结构那一行就导出到：${outDir().absolutePath}" else ""
        exportAll.visibility = if (stCount > 0) View.VISIBLE else View.GONE
    }

    var scanning = false
    fun doScan(raw: String) {
        if (scanning) return
        val p = PathFix.clean(raw)
        if (p.isBlank()) {
            status.text = "先填一个存档目录，或点「自动探测存档位置」。"
            return
        }
        val root = File(p)
        if (!root.isDirectory) {
            status.text = "路径不存在或不是目录：$p"
            return
        }
        scanning = true
        status.text = "扫描中…（读 db 时可能要几秒）\n$p"
        listBox.removeAllViews()
        exportAll.visibility = View.GONE
        Thread {
            val res = runCatching {
                val worlds = if (File(root, "db").isDirectory || File(root, "level.dat").isFile) listOf(root)
                else WorldScan.worldsUnder(root).take(6)
                if (worlds.isEmpty()) emptyList<Pair<File, List<WorldScan.Hit>>>()
                else worlds.map { it to WorldScan.scan(it) }
            }
            scanning = false
            main.post {
                res.onSuccess { render(it) }
                    .onFailure {
                        status.text = "扫描失败：" + (it.message ?: it.javaClass.simpleName)
                    }
            }
        }.start()
    }

    btnScan.setOnClickListener { doScan(ed.text.toString()) }

    btnProbe.setOnClickListener {
        val roots = WorldScan.candidateRoots()
        if (roots.isEmpty()) {
            status.text = "没找到常见的存档根目录。把路径手动填成 …/minecraftWorlds/世界名 再扫。"
        } else {
            val first = roots.first()
            ed.setText(first.absolutePath)
            status.text = "找到 ${roots.size} 个存档根目录，先从第一个开始：${first.absolutePath}"
            doScan(first.absolutePath)
        }
    }

    exportAll.setOnClickListener {
        val target = exportTarget
        val structures = hits.filter { it.structure != null }
        if (structures.isEmpty() || target == null) return@setOnClickListener
        status.text = "正在导出 ${structures.size} 个结构…"
        Thread {
            val dir = outDir()
            val written = ArrayList<File>()
            for (h in structures) {
                runCatching { WorldScan.export(h, dir) }.getOrDefault(emptyList()).forEach { written.add(it) }
            }
            main.post {
                status.text = if (written.isEmpty()) "没导出成功，检查存储权限"
                else "已导出 ${written.size} 个文件到：\n${dir.absolutePath}\n" +
                    written.take(8).joinToString("\n") { "· " + it.name }
            }
        }.start()
    }

    if (initialPath.isBlank()) {
        val roots = WorldScan.candidateRoots()
        if (roots.isNotEmpty()) ed.setText(roots.first().absolutePath)
    } else {
        main.post { doScan(initialPath) }
    }
    return outer
}
