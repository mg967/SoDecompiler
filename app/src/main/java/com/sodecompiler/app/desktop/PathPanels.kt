package com.sodecompiler.app.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import com.sodecompiler.app.MainActivity
import com.sodecompiler.app.axml.AXmlParser
import com.sodecompiler.app.nbt.NbtFile
import com.sodecompiler.app.nbt.NbtTag
import java.io.File
import java.util.zip.ZipFile

/* ------------------------------------------------------------------ 公共小件 */

private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

private fun makePathBar(
    ctx: Context,
    initial: String,
    hint: String,
    onNeedFocus: () -> Unit,
    onOpen: (String) -> Unit
): Pair<LinearLayout, EditText> {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val ed = EditText(ctx).apply {
        this.hint = hint
        setHintTextColor(0xFF607D8B.toInt())
        setTextColor(0xFFE7F3F0.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.MONOSPACE
        setSingleLine(true)
        setText(initial)
        setPadding(dp(ctx, 8), dp(ctx, 5), dp(ctx, 8), dp(ctx, 5))
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 8).toFloat()
            setColor(0xFF1A2628.toInt())
        }
        setOnClickListener { onNeedFocus() }
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
    }
    row.addView(ed, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val btn = TextView(ctx).apply {
        text = "打开"
        setTextColor(0xFF06302B.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 8).toFloat()
            setColor(0xFF4DD0C4.toInt())
        }
        setOnClickListener { onOpen(ed.text.toString()) }
    }
    row.addView(btn, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { leftMargin = dp(ctx, 8) })
    return row to ed
}

private fun makeBody(ctx: Context): Pair<ScrollView, TextView> {
    val scroll = ScrollView(ctx)
    val tv = TextView(ctx).apply {
        setTextColor(0xFFCFE3E0.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.MONOSPACE
        setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 10))
        setTextIsSelectable(true)
    }
    scroll.addView(tv, android.widget.FrameLayout.LayoutParams(
        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
    ))
    return scroll to tv
}

/* ------------------------------------------------------------------ 清单 */

/** APK 路径 → 解包 AndroidManifest.xml → 反编译成可读 XML */
fun buildManifestPanel(
    ctx: Context,
    initialPath: String,
    onNeedFocus: () -> Unit,
    slot: IntakeSlot? = null
): View {
    val main = Handler(Looper.getMainLooper())
    val (scroll, out) = makeBody(ctx)
    var zipPath = ""

    fun load(path: String) {
        val p = PathFix.clean(path)
        val bad = PathFix.problem(p)
        if (bad != null) { out.text = bad; return }
        val f = File(p)
        out.text = "解析中…\n$p"
        Thread {
            val res = runCatching {
                ZipFile(f).use { zip ->
                    val e = zip.getEntry("AndroidManifest.xml") ?: error("这个包里没有 AndroidManifest.xml")
                    val bytes = zip.getInputStream(e).readBytes()
                    AXmlParser.parse(bytes)
                }
            }
            main.post {
                res.onSuccess {
                    zipPath = p
                    out.text = it.take(200_000)
                    scroll.scrollTo(0, 0)
                }.onFailure { out.text = "解析失败：" + (it.message ?: "未知错误") }
            }
        }.start()
    }

    val (bar, ed) = makePathBar(ctx, initialPath, "APK 完整路径", onNeedFocus) { load(it) }
    slot?.open = { raw ->
        val p = PathFix.clean(raw)
        val l = p.lowercase()
        val ok = l.endsWith(".apk") || l.endsWith(".apks") || l.endsWith(".xapk") ||
            l.endsWith(".zip") || l.endsWith(".jar") || l.endsWith(".aar")
        if (ok && runCatching { File(p).isFile }.getOrDefault(false)) {
            ed.setText(p)
            load(p)
            true
        } else false
    }

    val tools = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    listOf("复制全文", "只看权限").forEach { label ->
        tools.addView(TextView(ctx).apply {
            text = label
            setTextColor(0xFF4DD0C4.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 10), dp(ctx, 5))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8).toFloat()
                setColor(0xFF1E3A38.toInt())
            }
            setOnClickListener {
                val body = out.text.toString()
                if (body.isBlank()) return@setOnClickListener
                val text = if (label == "复制全文") body else body.lines()
                    .filter { it.contains("uses-permission") || it.contains("permission.") }
                    .joinToString("\n")
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("manifest", text))
                Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(ctx, 8) })
    }

    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
        addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(tools, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(ctx, 6)
        })
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(ctx, 4)
        })
    }
    if (initialPath.isNotBlank()) load(initialPath) else out.text = "把 APK 的完整路径粘到上面，点「打开」"
    return root
}

/* ------------------------------------------------------------------ NBT */

/** 路径 → NBT 树（Java / 基岩 / 网络 NBT 自动识别） */
fun buildNbtPanel(
    ctx: Context,
    initialPath: String,
    onNeedFocus: () -> Unit,
    slot: IntakeSlot? = null
): View {
    val main = Handler(Looper.getMainLooper())
    val (scroll, out) = makeBody(ctx)

    fun dump(name: String, tag: NbtTag, depth: Int, sb: StringBuilder, counter: IntArray) {
        if (counter[0] > 3000) return
        counter[0]++
        val indent = "  ".repeat(depth.coerceAtMost(12))
        when (tag) {
            is NbtTag.CompoundTag -> {
                sb.append(indent).append(name).append(": ").append(NbtTag.shortName(tag.type))
                    .append(" {").append(tag.entries.size).append("}\n")
                tag.entries.forEach { (k, v) -> dump(k, v, depth + 1, sb, counter) }
            }
            is NbtTag.ListTag -> {
                sb.append(indent).append(name).append(": List<").append(NbtTag.shortName(tag.itemType))
                    .append("> [").append(tag.items.size).append("]\n")
                tag.items.take(200).forEachIndexed { i, v -> dump("[$i]", v, depth + 1, sb, counter) }
            }
            is NbtTag.ByteArrayTag -> sb.append(indent).append(name).append(": Byte[").append(tag.v.size).append("]\n")
            is NbtTag.IntArrayTag -> sb.append(indent).append(name).append(": Int[").append(tag.v.size).append("]\n")
            is NbtTag.LongArrayTag -> sb.append(indent).append(name).append(": Long[").append(tag.v.size).append("]\n")
            is NbtTag.StringTag -> sb.append(indent).append(name).append(": \"").append(tag.v.take(120)).append("\"\n")
            is NbtTag.ByteTag -> sb.append(indent).append(name).append(": ").append(tag.v).append("b\n")
            is NbtTag.ShortTag -> sb.append(indent).append(name).append(": ").append(tag.v).append("s\n")
            is NbtTag.IntTag -> sb.append(indent).append(name).append(": ").append(tag.v).append('\n')
            is NbtTag.LongTag -> sb.append(indent).append(name).append(": ").append(tag.v).append("L\n")
            is NbtTag.FloatTag -> sb.append(indent).append(name).append(": ").append(tag.v).append('f').append('\n')
            is NbtTag.DoubleTag -> sb.append(indent).append(name).append(": ").append(tag.v).append("d\n")
        }
    }

    fun load(path: String) {
        val p = PathFix.clean(path)
        val bad = PathFix.problem(p)
        if (bad != null) { out.text = bad; return }
        val f = File(p)
        out.text = "解析中…\n$p"
        Thread {
            val res = runCatching {
                val doc = NbtFile.parse(f.readBytes()) ?: error("不是 NBT 文件")
                val sb = StringBuilder()
                sb.append("文件    ").append(f.name).append('\n')
                sb.append("版本    ").append(doc.edition).append('\n')
                sb.append("压缩    ").append(doc.compression).append('\n')
                sb.append("根名    ").append(doc.rootName).append('\n')
                sb.append("─────────────────────\n")
                dump(doc.rootName.ifBlank { "root" }, doc.root, 0, sb, intArrayOf(0))
                sb.toString()
            }
            main.post {
                res.onSuccess { out.text = it; scroll.scrollTo(0, 0) }
                    .onFailure { out.text = "打开失败：" + (it.message ?: "未知错误") }
            }
        }.start()
    }

    val (bar, edNbt) = makePathBar(ctx, initialPath, ".dat / .nbt / .mcstructure 完整路径", onNeedFocus) { load(it) }
    slot?.open = { raw ->
        val p = PathFix.clean(raw)
        val l = p.lowercase()
        val ok = l.endsWith(".nbt") || l.endsWith(".dat") || l.endsWith(".mcstructure")
        if (ok && runCatching { File(p).isFile }.getOrDefault(false)) {
            edNbt.setText(p)
            load(p)
            true
        } else false
    }
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
        addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(ctx, 4)
        })
    }
    if (initialPath.isNotBlank()) load(initialPath) else out.text = "把 NBT 文件的完整路径粘到上面，点「打开」"
    return root
}

/* ------------------------------------------------------------------ 结构 */

/** 结构（3D）在悬浮窗里跑不了：给一条明确的窗内提示 */
fun buildStructureNotice(ctx: Context): View {
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 14), dp(ctx, 14), dp(ctx, 14), dp(ctx, 14))
    }
    root.addView(TextView(ctx).apply {
        text = "悬浮窗内无法打开此结构文件"
        setTextColor(0xFFFFB74D.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
    })
    root.addView(TextView(ctx).apply {
        text = "结构渲染要 3D 画布和后台任务，只能在主程序里开。\n请前往 App 内打开（数据包 / 结构放置都在那边）。"
        setTextColor(0xFF9DB2AF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        gravity = Gravity.CENTER
        setPadding(0, dp(ctx, 10), 0, dp(ctx, 10))
    })
    root.addView(TextView(ctx).apply {
        text = "去主程序打开"
        setTextColor(0xFF06302B.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8))
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 10).toFloat()
            setColor(0xFF4DD0C4.toInt())
        }
        setOnClickListener {
            val i = Intent(ctx, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            runCatching { ctx.startActivity(i) }
        }
    })
    return root
}
