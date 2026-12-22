package com.sodecompiler.app.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.sodecompiler.app.floatwin.McData
import com.sodecompiler.app.floatwin.ParticleView

/** 玩具箱里的一行：标题 / 副标题 / 标签 / 复制内容 */
private data class McLine(
    val title: String,
    val sub: String,
    val tag: String,
    val copy: String,
    val style: String? = null
)

/**
 * 我的世界查询面板：物品 / 效果 / 指令 / 粒子。
 * 只负责内容，窗口外壳（标题栏、×、缩放）由 DesktopWindowService 统一提供，
 * 所以它和「文件」「文件破译」是同一套窗口，能重复开好几个。
 */
fun buildMcToolbox(ctx: Context, initialTab: Int, onNeedFocus: () -> Unit): View {
    fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    var tab = initialTab.coerceIn(0, 3)
    var edition = "bedrock"

    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    // Tab 行
    val tabRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    val tabViews = ArrayList<TextView>()

    fun paintTabs(views: List<TextView>, sel: Int) {
        views.forEachIndexed { i, tv ->
            tv.setTextColor(if (i == sel) 0xFF4DD0C4.toInt() else 0xFF78909C.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (i == sel) 0xFF1E3A38.toInt() else 0x00000000)
            }
        }
    }

    var doRefresh: () -> Unit = {}
    var updateVer: (Int) -> Unit = {}

    listOf("物品", "效果", "指令", "粒子").forEachIndexed { i, n ->
        val tv = TextView(ctx).apply {
            text = n
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, dp(7))
        }
        tv.setOnClickListener {
            tab = i
            paintTabs(tabViews, tab)
            updateVer(tab)
            doRefresh()
        }
        tabViews.add(tv)
        tabRow.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }
    root.addView(tabRow)

    // 版本筛选（只有指令页显示）
    val verRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    val verViews = ArrayList<TextView>()
    listOf("bedrock" to "基岩版", "all" to "全版本").forEach { (key, label) ->
        val tv = TextView(ctx).apply {
            text = label
            textSize = 10f
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(5))
            setOnClickListener {
                edition = key
                paintTabs(verViews, if (key == "bedrock") 0 else 1)
                doRefresh()
            }
        }
        verViews.add(tv)
        verRow.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }
    root.addView(verRow)
    paintTabs(verViews, 0)

    // 搜索框
    val search = EditText(ctx).apply {
        hint = "搜索中文名或英文 ID"
        setHintTextColor(0xFF607D8B.toInt())
        setTextColor(0xFFE7F3F0.toInt())
        textSize = 12f
        setSingleLine()
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xFF1A2628.toInt())
        }
        setOnClickListener { onNeedFocus() }
        setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
    }
    root.addView(search, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, dp(8), 0, dp(6))
    })

    val list = ListView(ctx).apply {
        divider = null
        dividerHeight = 0
        setBackgroundColor(0xFF0F1719.toInt())
    }
    root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    val adapter = object : BaseAdapter() {
        var data: List<McLine> = emptyList()
        override fun getCount(): Int = data.size
        override fun getItem(position: Int): Any = data[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = data[position]
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            if (row.style != null) {
                box.addView(
                    ParticleView(ctx, row.style),
                    LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                        rightMargin = dp(6)
                        topMargin = dp(2)
                        bottomMargin = dp(2)
                    }
                )
            }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(ctx).apply {
                text = row.title
                setTextColor(0xFFE7F3F0.toInt())
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(ctx).apply {
                text = row.sub
                setTextColor(0xFF9DB2AF.toInt())
                textSize = 9.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                typeface = Typeface.MONOSPACE
            })
            if (row.tag.isNotBlank()) col.addView(TextView(ctx).apply {
                text = row.tag
                setTextColor(0xFF78909C.toInt())
                textSize = 8.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            box.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val btn = TextView(ctx).apply {
                text = "复制"
                setTextColor(0xFF4DD0C4.toInt())
                textSize = 10f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(5), dp(8), dp(5))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(0xFF1E3A38.toInt())
                }
            }
            btn.setOnClickListener {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("mc", row.copy))
                toast("已复制：" + row.copy.take(36))
            }
            box.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) })
            return box
        }
    }
    list.adapter = adapter
    list.setOnItemClickListener { _, _, pos, _ ->
        val row = adapter.data.getOrNull(pos) ?: return@setOnItemClickListener
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("mc", row.copy))
        toast("已复制：" + row.copy.take(36))
    }

    fun build(q: String): List<McLine> {
        val s = q.trim().lowercase()
        return when (tab) {
            0 -> McData.items.filter {
                s.isEmpty() || it.name.contains(s) || it.id.lowercase().contains(s) || it.group.contains(s)
            }.map { McLine(it.name, it.id, it.group, it.id) }

            1 -> McData.effects.filter {
                s.isEmpty() || it.name.contains(s) || it.id.lowercase().contains(s)
            }.map {
                McLine(
                    it.name + " / " + it.id,
                    "/effect give @s minecraft:" + it.id + " 30 1",
                    it.desc,
                    "/effect give @s minecraft:" + it.id + " 30 1"
                )
            }

            3 -> McData.particles.filter {
                s.isEmpty() || it.name.contains(s) || it.id.lowercase().contains(s) || it.group.contains(s, true)
            }.map {
                McLine(
                    it.name,
                    it.id,
                    it.group + " · 预览",
                    "/particle " + it.id + " ~ ~1 ~",
                    it.style
                )
            }

            else -> McData.commands.filter { c ->
                (edition == "all" || c.edition != "java") &&
                    (s.isEmpty() || c.title.lowercase().contains(s) ||
                        c.syntax.lowercase().contains(s) || c.note.contains(s))
            }.map { McLine(it.title, it.syntax, it.note, it.syntax) }
        }
    }

    fun refresh() {
        adapter.data = build(search.text.toString())
        adapter.notifyDataSetChanged()
        list.setSelection(0)
    }

    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { refresh() }
    })

    paintTabs(tabViews, tab)
    updateVer = { t -> verRow.visibility = if (t == 2) View.VISIBLE else View.GONE }
    updateVer(tab)
    doRefresh = { refresh() }
    doRefresh()

    return root
}
