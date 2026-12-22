package com.sodecompiler.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 注入输入法：远程可以直接「真正打字」——通过 InputConnection 提交文本，
 * 对任何接受系统键盘的视图都有效（包括 MT 管理器那种自绘编辑器）。
 *
 * 同时自带一个精简键盘（英文 / 数字 / 常用符号），设为默认后自己也能正常打字。
 * 中文输入不支持（本机日常输入请切回系统输入法）。
 */
class SovTypeIme : InputMethodService() {

    companion object {
        @Volatile
        private var inst: SovTypeIme? = null

        /** 是否可用（已被系统选中且拿到连接） */
        fun isReady(): Boolean = inst?.currentInputConnection != null

        /** 发送按键序列（逗号分隔，可用 shift+/ctrl+ 前缀），返回成功发送个数；0 = 未就绪 */
        fun sendKeys(spec: String): Int {
            val ime = inst ?: return 0
            val ic = ime.currentInputConnection ?: return 0
            var sent = 0
            for (seg in spec.split(",")) {
                if (seg.isBlank()) continue
                var meta = 0
                var name = ""
                for (b in seg.trim().lowercase().split("+")) {
                    when (b) {
                        "shift" -> meta = meta or android.view.KeyEvent.META_SHIFT_ON
                        "ctrl" -> meta = meta or android.view.KeyEvent.META_CTRL_ON
                        "alt" -> meta = meta or android.view.KeyEvent.META_ALT_ON
                        else -> name = b
                    }
                }
                val code = keyCodeOf(name) ?: continue
                val t = android.os.SystemClock.uptimeMillis()
                ic.sendKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, code, 0, meta))
                ic.sendKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, code, 0, meta))
                sent++
            }
            return sent
        }

        private fun keyCodeOf(name: String): Int? = when (name) {
            "home" -> android.view.KeyEvent.KEYCODE_MOVE_HOME
            "end" -> android.view.KeyEvent.KEYCODE_MOVE_END
            "del", "delete" -> android.view.KeyEvent.KEYCODE_FORWARD_DEL
            "backspace", "bs" -> android.view.KeyEvent.KEYCODE_DEL
            "left" -> android.view.KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> android.view.KeyEvent.KEYCODE_DPAD_RIGHT
            "up" -> android.view.KeyEvent.KEYCODE_DPAD_UP
            "down" -> android.view.KeyEvent.KEYCODE_DPAD_DOWN
            "enter", "ret" -> android.view.KeyEvent.KEYCODE_ENTER
            "tab" -> android.view.KeyEvent.KEYCODE_TAB
            "space" -> android.view.KeyEvent.KEYCODE_SPACE
            "esc" -> android.view.KeyEvent.KEYCODE_ESCAPE
            "pageup" -> android.view.KeyEvent.KEYCODE_PAGE_UP
            "pagedown" -> android.view.KeyEvent.KEYCODE_PAGE_DOWN
            "a" -> android.view.KeyEvent.KEYCODE_A
            "c" -> android.view.KeyEvent.KEYCODE_C
            "v" -> android.view.KeyEvent.KEYCODE_V
            "x" -> android.view.KeyEvent.KEYCODE_X
            "z" -> android.view.KeyEvent.KEYCODE_Z
            "s" -> android.view.KeyEvent.KEYCODE_S
            else -> null
        }

        /** 往当前焦点直接提交文本；成功返回 true */
        fun commit(text: String): Boolean {
            val ic = inst?.currentInputConnection ?: return false
            return runCatching {
                ic.commitText(text, 1)
                true
            }.getOrDefault(false)
        }

        fun conn(): android.view.inputmethod.InputConnection? = inst?.currentInputConnection

        /**
         * 智能提交：把 \b(0x08) 与 0x7F 当作「退格真删除」，其余控制字符丢弃。
         * 这样 input 里写 "abc\b" 会真的删掉一个字，而不是塞进一个控制字符。
         */
        fun commitSmart(text: String): Boolean {
            val ic = conn() ?: return false
            return runCatching {
                val buf = StringBuilder()
                for (c in text) {
                    when {
                        c == '\b' || c.code == 8 || c.code == 127 -> {
                            if (buf.isNotEmpty()) { ic.commitText(buf.toString(), 1); buf.setLength(0) }
                            ic.deleteSurroundingText(1, 0)
                        }
                        c.code < 32 && c != '\n' && c != '\t' && c != '\r' -> { /* 丢弃 */ }
                        else -> buf.append(c)
                    }
                }
                if (buf.isNotEmpty()) ic.commitText(buf.toString(), 1)
                true
            }.getOrDefault(false)
        }

        private fun before(n: Int): String? = runCatching { conn()?.getTextBeforeCursor(n, 0)?.toString() }.getOrNull()
        private fun after(n: Int): String? = runCatching { conn()?.getTextAfterCursor(n, 0)?.toString() }.getOrNull()

        /** 光标位置附近内容，用于回执里给出「真的变了」的证据 */
        fun tail(around: Int = 14): String {
            val b = before(around) ?: return "?"
            val a = after(around) ?: return "?"
            return "…" + b.takeLast(around) + "|" + a.take(around) + "…"
        }

        /** 删除光标前 n 个字符 —— deleteSurroundingText，不产生字符 */
        fun deleteBefore(n: Int): String {
            val ic = conn() ?: return "输入法未就绪：先启用并选中「SO 注入键盘」"
            val k = n.coerceIn(1, 50000)
            val b0 = before(200)
            val r = runCatching { ic.deleteSurroundingText(k, 0); true }.getOrDefault(false)
            val b1 = before(200)
            if (b0 != null && b1 != null) {
                val d = b0.length - b1.length
                if (d > 0) return "已删除 $d 字符"
                if (d < 0) return "位置前移 ${-d} 字符（编辑器按退格处理，效果相同）"
            }
            if (!r) return "deleteSurroundingText 抛异常"
            val t = android.os.SystemClock.uptimeMillis()
            repeat(k) {
                ic.sendKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL, 0, 0))
                ic.sendKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL, 0, 0))
            }
            return "deleteSurroundingText 无效果，已改发 $k 次 KEYCODE_DEL（${tail()}）"
        }

        /** 删除光标后 n 个字符（向后删） */
        fun deleteAfter(n: Int): String {
            val ic = conn() ?: return "输入法未就绪"
            val k = n.coerceIn(1, 50000)
            val a0 = after(200)
            val r = runCatching { ic.deleteSurroundingText(0, k); true }.getOrDefault(false)
            val a1 = after(200)
            if (a0 != null && a1 != null && a0.length - a1.length > 0) return "已删除 ${a0.length - a1.length} 字符"
            if (!r) return "deleteSurroundingText 抛异常"
            return "deleteSurroundingText(0,$k) 无效果"
        }

        /**
         * 删除整行：先读出「光标前到行首」和「光标后到行尾」的长度，
         * 再用 deleteSurroundingText 双向删除，最后吃掉行尾换行符。
         * 完全不依赖 Home/Shift+End 这类硬件按键。
         */
        fun deleteLine(): String {
            val ic = conn() ?: return "输入法未就绪"
            val b = before(1_000_000) ?: return "编辑器拒绝 getTextBeforeCursor，读不到行内容"
            val a = after(1_000_000) ?: return "编辑器拒绝 getTextAfterCursor，读不到行内容"
            val back = b.length - (b.lastIndexOf('\n') + 1)
            val nl = a.indexOf('\n')
            val fwd = if (nl >= 0) nl else a.length
            val removed = back + fwd
            val b0 = b
            val r = runCatching { ic.deleteSurroundingText(back, fwd); true }.getOrDefault(false)
            val b1 = before(1_000_000)
            if (b1 != null && b0.length - b1.length > 0) {
                // 行内容删掉后，若原来后面是换行，再吃掉它，避免留空行
                if (nl >= 0) runCatching { ic.deleteSurroundingText(0, 1) }
                return "整行已删除：光标前 $back 字 + 光标后 $fwd 字" + if (nl >= 0) "（含行尾换行）" else ""
            }
            if (!r) return "deleteSurroundingText 抛异常（该编辑器可能不实现它）"
            return "deleteSurroundingText($back,$fwd) 无效果：编辑器未实现该接口，整行删除需靠按键路径"
        }

        /** 整体替换编辑器全部内容（先按光标前后长度双向删除，再提交新文本） */
        fun replaceAll(text: String): String {
            val ic = conn() ?: return "输入法未就绪"
            val b = before(1_000_000) ?: return "编辑器拒绝 getTextBeforeCursor"
            val a = after(1_000_000) ?: return "编辑器拒绝 getTextAfterCursor"
            val old = b.length + a.length
            val r = runCatching { ic.deleteSurroundingText(b.length, a.length); true }.getOrDefault(false)
            if (!r && old > 0) return "清空失败：deleteSurroundingText 抛异常"
            val ok = runCatching { ic.commitText(text, 1); true }.getOrDefault(false)
            val nb = before(1_000_000) ?: ""
            val na = after(1_000_000) ?: ""
            return if (ok) "全文替换：原 $old 字 → 新 ${nb.length + na.length} 字" else "清空成功但写入失败"
        }
    }

    private var shift = false
    private var symbols = false
    private var keyboard: View? = null

    override fun onCreate() {
        super.onCreate()
        inst = this
    }

    override fun onDestroy() {
        if (inst === this) inst = null
        super.onDestroy()
    }

    override fun onStartInput(attribute: android.view.inputmethod.EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        inst = this
    }

    override fun onCreateInputView(): View {
        val v = buildKeyboard()
        keyboard = v
        return v
    }

    // ------------------------------------------------------------ 键盘

    private fun buildKeyboard(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#12191F"))
            setPadding(dp(4), dp(6), dp(4), dp(8))
        }

        val rows = if (symbols) {
            listOf(
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                listOf("/", "\\", ":", ".", ",", "_", "-", "(", ")", "\""),
                listOf("{", "}", "[", "]", "<", ">", "=", "+", "*", "&"),
                listOf("#", "@", "!", "?", ";", "'", "%", "$", "^", "~")
            )
        } else {
            listOf(
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
                listOf("z", "x", "c", "v", "b", "n", "m")
            )
        }

        for (row in rows) {
            root.addView(makeRow(row))
        }

        // 功能行
        val fn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fn.addView(key(if (symbols) "abc" else "?123", weight = 1.4f) {
            symbols = !symbols
            refresh()
        })
        fn.addView(key(if (shift) "⇧↑" else "⇧", weight = 1.0f) {
            shift = !shift
            refresh()
        })
        fn.addView(key("空格", weight = 3.4f) { commitText(" ") })
        fn.addView(key("⌫", weight = 1.2f) { del() })
        fn.addView(key("↵", weight = 1.2f) { enter() })
        fn.addView(key("⌨", weight = 1.0f) { switchToSystemIme() })
        root.addView(fn)

        return root
    }

    private fun makeRow(keys: List<String>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        keys.forEach { k ->
            val label = if (k.length == 1 && k[0].isLetter()) {
                if (shift) k.uppercase() else k
            } else k
            row.addView(key(label, weight = 1f) { commitText(label) })
        }
        return row
    }

    private fun key(label: String, weight: Float, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D6E2E6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.parseColor("#1B262B"))
            setPadding(0, dp(9), 0, dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
                .apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
            setOnClickListener { onClick() }
        }

    private fun refresh() {
        keyboard?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
            val fresh = buildKeyboard()
            keyboard = fresh
            setInputView(fresh)
        }
    }

    // ------------------------------------------------------------ 文本操作

    private fun commitText(s: String) {
        val ic = currentInputConnection ?: return
        val out = if (shift && s.length == 1 && s[0].isLetter()) s.uppercase() else s
        ic.commitText(out, 1)
        if (shift && s.length == 1 && s[0].isLetter()) {
            shift = false
            refresh()
        }
        if (s == " ") return
    }

    private fun del() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
    }

    private fun enter() {
        val ic = currentInputConnection ?: return
        val action = currentInputEditorInfo?.imeOptions?.let { it and android.view.inputmethod.EditorInfo.IME_MASK_ACTION }
        if (action != null && action != android.view.inputmethod.EditorInfo.IME_ACTION_NONE) {
            ic.performEditorAction(action)
        } else {
            ic.commitText("\n", 1)
        }
    }

    private fun switchToSystemIme() {
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showInputMethodPicker()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
