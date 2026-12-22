package com.sodecompiler.app.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 局域网被控端：无障碍服务。
 *
 * 能力边界（刻意保持克制）：点按 / 输入 / 滑动 / 返回 / 主页 / 最近任务 / 打开指定 App / 读界面文字。
 * 不读密码框内容、不触发系统设置的敏感操作；服务端只接受私有网段 + 口令。
 *
 * 关键设计：每个动作执行后用「界面指纹」复查，只有界面真的变了才算成功。
 * 原因：不少 ROM（vivo / OPPO）上 ACTION_CLICK 与 dispatchGesture 都会返回 true，
 * 但注入的触摸被系统吞掉，屏幕一动不动——只看返回值就会一直报"成功"。
 */
class RemoteAccessService : AccessibilityService() {

    data class ActResult(val ok: Boolean, val detail: String)

    companion object {
        const val MAX_LOG = 60

        @Volatile
        var instance: RemoteAccessService? = null
            private set

        @Volatile
        var connected: Boolean = false

        val logs: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

        /** 权限是否被系统登记为已启用：Settings.Secure 为准，再与 Manager 列表取并集 */
        fun enabledBySystem(ctx: android.content.Context): Boolean {
            val cr = ctx.contentResolver
            val raw = runCatching {
                android.provider.Settings.Secure.getString(
                    cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull() ?: ""
            if (raw.isNotBlank() && raw.split(':').any { it.contains(ctx.packageName) }) return true
            val master = runCatching {
                android.provider.Settings.Secure.getInt(cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }.getOrDefault(0)
            if (master == 1 && raw.isBlank()) return true
            return managerList(ctx).any { it.contains(ctx.packageName) }
        }

        fun managerList(ctx: android.content.Context): List<String> = runCatching {
            val am = ctx.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
                as? android.view.accessibility.AccessibilityManager ?: return emptyList()
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .mapNotNull { it.resolveInfo?.serviceInfo?.let { si -> "${si.packageName}/${si.name}" } }
        }.getOrDefault(emptyList())

        fun rawSetting(ctx: android.content.Context): String = runCatching {
            android.provider.Settings.Secure.getString(
                ctx.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: "(空)"
        }.getOrDefault("(读取失败)")

        fun running(): Boolean = instance != null

        /** 最近 n 条日志（供远程 /log 排查） */
        fun logText(n: Int = 40): String = synchronized(logs) { logs.takeLast(n.coerceIn(1, 200)) }.joinToString("\n")

        fun addLog(s: String) {
            logs.add("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())}  $s")
            while (logs.size > MAX_LOG) logs.removeAt(0)
        }
    }

    override fun onServiceConnected() {
        runCatching { super.onServiceConnected() }
        instance = this
        connected = true
        addLog("无障碍服务已连接")
        // 无障碍一连接就把 HTTP 服务挂成常驻，避免"面板没点开过 → 不在监听"
        runCatching {
            getSharedPreferences("remote_ctrl", MODE_PRIVATE).edit().putBoolean("keep", true).apply()
            RemoteKeepService.start(this)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        connected = false
        addLog("无障碍服务被系统解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        connected = false
        addLog("无障碍服务已断开")
        super.onDestroy()
    }

    // ------------------------------------------------------------ 界面指纹

    /** 包名 + windowId + 文字摘要 + 节点数 */
    private fun uiStamp(): String {
        val root = rootInActiveWindow ?: return "null"
        val sb = StringBuilder(root.packageName?.toString() ?: "?")
        sb.append('#').append(root.windowId)
        var n = 0
        fun walk(x: AccessibilityNodeInfo?, d: Int) {
            if (x == null || d > 20 || n > 600) return
            val t = x.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) sb.append('|').append(t.take(16))
            n++
            for (i in 0 until x.childCount) walk(x.getChild(i), d + 1)
        }
        walk(root, 0)
        return sb.append('#').append(n).toString()
    }

    /** 动作后复查：隔 350ms 再看界面指纹，变了才算真的生效 */
    private fun changed(before: String): Boolean {
        runCatching { Thread.sleep(350) }
        return uiStamp() != before
    }

    // ------------------------------------------------------------ 查找

    /** 按文字或描述找节点（桌面图标通常只有 contentDescription） */
    private fun findByText(root: AccessibilityNodeInfo?, text: String, exact: Boolean): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 24 || out.size > 40) return
            val t = n.text?.toString()?.trim().orEmpty()
            val c = n.contentDescription?.toString()?.trim().orEmpty()
            val hit = if (exact) t == text || c == text else
                (t.isNotEmpty() && t.contains(text, true)) || (c.isNotEmpty() && c.contains(text, true))
            if (hit) out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        return out
    }

    private fun clickableAncestor(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = n
        while (cur != null) {
            if ((cur.isClickable || cur.isCheckable) && cur.isEnabled) return cur
            cur = cur.parent
        }
        return null
    }

    private fun findClickableAt(n: AccessibilityNodeInfo?, x: Int, y: Int, d: Int = 0): AccessibilityNodeInfo? {
        if (n == null || d > 30) return null
        val b = Rect()
        n.getBoundsInScreen(b)
        if (!b.contains(x, y)) return null
        for (i in n.childCount - 1 downTo 0) {
            val c = findClickableAt(n.getChild(i), x, y, d + 1)
            if (c != null) return c
        }
        return if ((n.isClickable || n.isCheckable) && n.isVisibleToUser) n else null
    }

    private fun nodeLabel(n: AccessibilityNodeInfo): String {
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
        val name = n.text?.toString()?.take(16) ?: n.contentDescription?.toString()?.take(16) ?: ""
        return if (name.isEmpty()) cls else "$cls[$name]"
    }

    private fun countNodes(root: AccessibilityNodeInfo): Int {
        var n = 0
        fun walk(x: AccessibilityNodeInfo?, d: Int) {
            if (x == null || d > 24 || n > 3000) return
            n++
            for (i in 0 until x.childCount) walk(x.getChild(i), d + 1)
        }
        walk(root, 0)
        return n
    }

    // ------------------------------------------------------------ 点击

    /** 按文字点：控件点击 → 复查 → 无效则坐标手势 → 再复查 */
    fun clickByText(text: String, exact: Boolean = false): ActResult {
        val before = uiStamp()
        val root = rootInActiveWindow ?: return ActResult(false, "rootInActiveWindow 为空")
        val hits = findByText(root, text, exact)
        if (hits.isEmpty()) return ActResult(false, "找不到「$text」（节点 ${countNodes(root)} 个）")
        val first = hits.sortedByDescending { clickableAncestor(it) != null }.first()

        val cl = clickableAncestor(first)
        val okAction = cl?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        if (okAction && changed(before)) return ActResult(true, "控件点击生效：${nodeLabel(cl!!)}")

        val b = Rect()
        first.getBoundsInScreen(b)
        if (b.width() <= 0 || b.height() <= 0) return ActResult(false, "命中节点没有可见区域")
        val g = gestureSync(Path().apply { moveTo(b.centerX().toFloat(), b.centerY().toFloat()) }, 60)
        if (g == "completed" && changed(before)) {
            return ActResult(true, "手势回落生效(${b.centerX()},${b.centerY()})")
        }
        return ActResult(
            false,
            "点了但界面没变化：控件点击=${if (okAction) "受理" else "拒绝"}，手势=$g" +
                "（触摸注入可能被系统拦截）"
        )
    }

    /** 坐标点按：落点控件及其父链各试一次 ACTION_CLICK，再用两种手势兜底，每步都复查 */
    fun tap(x: Float, y: Float): ActResult {
        lastTouch = x to y
        val before = uiStamp()
        val root = rootInActiveWindow
        var node = findClickableAt(root, x.toInt(), y.toInt())
        var hop = 0
        val trail = StringBuilder()
        while (node != null && hop <= 3) {
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            trail.append("${nodeLabel(node)}=").append(if (ok) "受理" else "拒绝").append(' ')
            if (ok && changed(before)) return ActResult(true, "控件点击生效：${nodeLabel(node)}")
            node = node.parent
            hop++
        }
        for (ms in listOf(60L, 130L)) {
            val off = if (ms == 130L) 3f else 0f
            val r = gestureSync(Path().apply { moveTo(x + off, y + off) }, ms)
            trail.append("gesture$ms=$r ")
            if (r == "completed" && changed(before)) return ActResult(true, "手势点按生效（$ms ms）")
        }
        return ActResult(false, "点了但界面没变化：$trail")
    }

    /** 最近一次点按坐标，长按兜底时优先用它 */
    @Volatile
    private var lastTouch: Pair<Float, Float>? = null

    /** 长按（duration ≥ 500ms 才会被系统当成长按） */
    private fun longPress(x: Float, y: Float, ms: Long): String =
        gestureSync(Path().apply { moveTo(x, y) }, ms, waitMs = ms + 1200)

    /** 下发手势并同步等回调：completed / cancelled / rejected / timeout */
    private fun gestureSync(path: Path, ms: Long, waitMs: Long = 1500): String {
        val latch = java.util.concurrent.CountDownLatch(1)
        var state = "rejected"
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
            .build()
        val accepted = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                state = "completed"; latch.countDown()
            }

            override fun onCancelled(d: GestureDescription?) {
                state = "cancelled"; latch.countDown()
            }
        }, null)
        if (!accepted) return "rejected"
        runCatching { latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return state
    }

    /** 滑动 */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 260): ActResult {
        val before = uiStamp()
        val r = gestureSync(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, ms)
        val ok = r == "completed" && changed(before)
        return ActResult(ok, "($x1,$y1)→($x2,$y2) → $r" + if (!ok) " · 界面未变化" else "")
    }

    // ------------------------------------------------------------ 输入

    /**
     * 输入。三层策略，逐层降级：
     * 1) 标准 EditText：ACTION_FOCUS + ACTION_SET_TEXT
     * 2) 同上但被拒绝：写剪贴板 + ACTION_PASTE
     * 3) 自绘编辑器（MT 那类没有 EditText 节点的）：写剪贴板 → 长按编辑区 → 点弹出的「粘贴」
     */
    fun inputText(text: String): ActResult {
        if (com.sodecompiler.app.SovTypeIme.isReady() && com.sodecompiler.app.SovTypeIme.commitSmart(text)) {
            return ActResult(true, "输入法直接提交 ${text.length} 字（\\b 按退格真删除）")
        }
        val root = rootInActiveWindow ?: return ActResult(false, "rootInActiveWindow 为空")
        var editable = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (editable == null || !editable.isEditable) editable = firstEditable(root, 0)

        if (editable != null) {
            editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            if (editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return ActResult(true, "已写入 ${text.length} 字")
            }
            if (setClipboard(text) && editable.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                return ActResult(true, "SET_TEXT 被拒，已用 ACTION_PASTE 写入 ${text.length} 字")
            }
        }
        return pasteViaLongPressMenu(text, editable != null)
    }

    private fun setClipboard(text: String): Boolean = runCatching {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("soviewer", text))
        true
    }.getOrDefault(false)

    /** 自绘编辑器兜底：剪贴板 → 长按 → 点「粘贴」 */
    private fun pasteViaLongPressMenu(text: String, sawEditable: Boolean): ActResult {
        if (!setClipboard(text)) return ActResult(false, "剪贴板写入失败")
        val root = rootInActiveWindow ?: return ActResult(false, "rootInActiveWindow 为空")
        val pt = lastTouch ?: runCatching { largestTextArea(root) }.getOrNull()
            ?: return ActResult(false, "不知道该长按哪里：先 tap 到编辑区再发 input")
        val before = uiStamp()
        val g = longPress(pt.first, pt.second, 560)
        if (g != "completed") {
            return ActResult(false, "长按未受理($g)" + if (sawEditable) " · SET_TEXT 与 PASTE 都被拒绝" else "")
        }
        Thread.sleep(650)
        val r2 = rootInActiveWindow
        for (label in listOf("粘贴", "Paste", "PASTE", "贴入")) {
            val hits = findByText(r2, label, false)
            if (hits.isEmpty()) continue
            val target = clickableAncestor(hits.first()) ?: hits.first()
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Thread.sleep(500)
            if (ok) {
                val stamp = if (changed(before)) " · 界面已变化" else " · 界面未见变化，请自查"
                return ActResult(true, "长按菜单「$label」已点：${nodeLabel(target)}$stamp")
            }
        }
        return if (changed(before)) {
            ActResult(true, "长按后界面已变化，文本应已插入（未定位到菜单项，请核对内容）")
        } else {
            ActResult(false, "长按已发出但没找到可点的「粘贴」菜单（该编辑器可能不支持长按粘贴）")
        }
    }

    /** 找屏幕中央那一块最大的文字区域，作为长按落点 */
    private fun largestTextArea(root: AccessibilityNodeInfo): Pair<Float, Float>? {
        var best: Pair<Float, Float>? = null
        var bestArea = 0f
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 24) return
            val r = Rect()
            n.getBoundsInScreen(r)
            val area = r.width() * r.height() * 1f
            if (area > bestArea && r.width() > 100 && r.height() > 100) {
                bestArea = area
                best = r.centerX().toFloat() to r.centerY().toFloat()
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        return best
    }

    /** 按键序列（依赖注入输入法），如 home,shift+end,del */
    fun keySeq(spec: String): ActResult {
        val n = com.sodecompiler.app.SovTypeIme.sendKeys(spec)
        return if (n == 0) ActResult(false, "输入法未就绪：请在系统设置里启用并选中「SO 注入键盘」")
        else ActResult(true, "已发送 $n 个按键：$spec")
    }

    /** 删除当前整行：优先 InputConnection 双向 deleteSurroundingText，失败再退回按键序列 */
    fun deleteLine(): ActResult {
        if (com.sodecompiler.app.SovTypeIme.isReady()) {
            val d = com.sodecompiler.app.SovTypeIme.deleteLine()
            if (d.startsWith("整行已删除")) return ActResult(true, "$d ｜ ${com.sodecompiler.app.SovTypeIme.tail()}")
            val k = keySeq("home,shift+end,del,del")
            return ActResult(k.ok, "IC 路径：$d ｜ 按键兜底：${k.detail}")
        }
        return keySeq("home,shift+end,del,del")
    }

    /** 删光标前 n 个字符 */
    fun deleteChars(n: Int): ActResult {
        if (!com.sodecompiler.app.SovTypeIme.isReady())
            return ActResult(false, "输入法未就绪：请在系统设置里启用并选中「SO 注入键盘」")
        val d = com.sodecompiler.app.SovTypeIme.deleteBefore(n)
        return ActResult(d.startsWith("已删除") || d.startsWith("位置前移"), "$d ｜ ${com.sodecompiler.app.SovTypeIme.tail()}")
    }

    /** 删光标后 n 个字符 */
    fun deleteForward(n: Int): ActResult {
        if (!com.sodecompiler.app.SovTypeIme.isReady())
            return ActResult(false, "输入法未就绪：请在系统设置里启用并选中「SO 注入键盘」")
        val d = com.sodecompiler.app.SovTypeIme.deleteAfter(n)
        return ActResult(d.startsWith("已删除"), d)
    }

    /** 全文替换（清空后写入，不依赖选中与坐标） */
    fun replaceAllText(text: String): ActResult {
        if (!com.sodecompiler.app.SovTypeIme.isReady())
            return ActResult(false, "输入法未就绪：请在系统设置里启用并选中「SO 注入键盘」")
        val d = com.sodecompiler.app.SovTypeIme.replaceAll(text)
        return ActResult(d.startsWith("全文替换"), d)
    }

    /** 先删整行再写新内容 */
    fun replaceLine(text: String): ActResult {
        val del = deleteLine()
        if (!del.ok) return del
        if (text.isEmpty()) return del
        return inputText(text)
    }

    private fun firstEditable(n: AccessibilityNodeInfo?, d: Int): AccessibilityNodeInfo? {
        if (n == null || d > 24) return null
        if (n.isEditable && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) {
            val r = firstEditable(n.getChild(i), d + 1)
            if (r != null) return r
        }
        return null
    }

    // ------------------------------------------------------------ 系统动作

    fun globalBack(): ActResult = ActResult(performGlobalAction(GLOBAL_ACTION_BACK), "back")
    fun globalHome(): ActResult = ActResult(performGlobalAction(GLOBAL_ACTION_HOME), "home")
    fun globalRecents(): ActResult = ActResult(performGlobalAction(GLOBAL_ACTION_RECENTS), "recents")

    // ------------------------------------------------------------ 读取

    /** 当前界面可见文字 + 坐标 + 控件类名，最多 300 条 */
    fun dumpUi(limit: Int = 300): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        var count = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || count >= limit || depth > 24) return
            val t = n.text?.toString()?.trim().orEmpty()
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() || d.isNotEmpty()) {
                val r = Rect()
                n.getBoundsInScreen(r)
                sb.append(if (n.isClickable) "▶ " else "· ")
                    .append('[').append(n.className?.toString()?.substringAfterLast('.')?.take(16) ?: "?").append("] ")
                    .append((t.ifEmpty { d }).take(80))
                    .append("  [").append(r.centerX()).append(',').append(r.centerY()).append("]\n")
                count++
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return sb.toString()
    }

    /** 可启动应用列表（按名字/包名模糊匹配），解决 launch 包名猜错 */
    fun listApps(query: String, limit: Int = 25): String {
        val arr = org.json.JSONArray()
        runCatching {
            val pm = packageManager
            val main = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            var count = 0
            for (ri in pm.queryIntentActivities(main, 0)) {
                if (count >= limit) break
                val label = ri.loadLabel(pm)?.toString().orEmpty()
                val pkg = ri.activityInfo?.packageName.orEmpty()
                if (query.isBlank() || label.contains(query, true) || pkg.contains(query, true)) {
                    arr.put(org.json.JSONObject().put("label", label).put("package", pkg))
                    count++
                }
            }
        }
        return arr.toString()
    }

    /** 自检：屏幕尺寸、根窗口包名、节点数、gesture/window 能力 */
    fun probe(): String {
        val root = rootInActiveWindow
        val dm = resources.displayMetrics
        val si = serviceInfo
        val sb = StringBuilder()
        sb.append("screen=").append(dm.widthPixels).append('x').append(dm.heightPixels).append('\n')
        sb.append("root=").append(if (root == null) "null" else (root.packageName?.toString() ?: "?")).append('\n')
        sb.append("nodes=").append(if (root == null) 0 else countNodes(root)).append('\n')
        sb.append("cap.gesture=").append(
            si != null && (si.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        ).append('\n')
        sb.append("cap.window=").append(
            si != null && (si.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) != 0
        )
        return sb.toString()
    }
}
