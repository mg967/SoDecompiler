package com.sodecompiler.app.desktop

import android.app.Service
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.sodecompiler.app.decode.FileBreaker
import java.io.File

/**
 * 系统级窗口服务：每个窗口都是 TYPE_APPLICATION_OVERLAY，浮在整个手机上面。
 * 内容全部原生 View，不依赖 Compose / Activity。
 *
 * 性能相关：
 *  - 默认不给窗口焦点（FLAG_NOT_FOCUSABLE），不触发输入法反复 resize；
 *    只有破译窗口里点了输入框才切成可聚焦。
 *  - 拖动/缩放对 updateViewLayout 做 16ms 节流，避免每个触摸事件都让合成器重排。
 *  - 窗口尺寸按屏幕比例开，不会一开就铺满整屏，减少重叠面积。
 */
class DesktopWindowService : Service() {

    companion object {
        const val ACTION_OPEN = "com.sodecompiler.app.desktop.OPEN"
        const val ACTION_CLOSE_ALL = "com.sodecompiler.app.desktop.CLOSE_ALL"
        const val EXTRA_KEY = "key"

        val TITLES = mapOf(
            "files" to "文件",
            "crack" to "文件破译",
            "mc" to "MC 查询",
            "so" to "SO 查看",
            "manifest" to "清单",
            "nbt" to "NBT",
            "structure" to "结构",
            "world" to "存档",
            "ai" to "AI 系统"
        )

        fun open(ctx: Context, key: String, tab: Int = 0, path: String = "") {
            val i = Intent(ctx, DesktopWindowService::class.java).apply {
                action = ACTION_OPEN
                putExtra(EXTRA_KEY, key)
                putExtra("tab", tab)
                putExtra("path", path)
            }
            runCatching { ctx.startService(i) }.onFailure {
                runCatching { Toast.makeText(ctx, "打不开窗口：${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private lateinit var wm: WindowManager
    private val roots = mutableMapOf<Long, View>()
    private val lps = mutableMapOf<Long, WindowManager.LayoutParams>()
    /** 窗口是否还在用默认比例尺寸（用户没手动缩放）。转屏时只有这类窗口会自动重排 */
    private val autoSize = mutableMapOf<Long, Boolean>()
    private var seq = 0L
    private var topId = 0L
    /** 正在拖动 / 缩放：这段时间内不要重排窗口（转屏回调 + 尺寸重算会让画面闪） */
    private var dragActive = false

    /** 当前屏幕尺寸 + 系统栏占位，横竖屏切换后会刷新 */
    private var scrW = 0
    private var scrH = 0
    private var inL = 0
    private var inT = 0
    private var inR = 0
    private var inB = 0

    /** 更新窗口参数：视图必须还在 WM 里，异常一律吞掉，绝不让拖动过程中崩进程 */
    private fun safeUpdate(v: View?, p: WindowManager.LayoutParams) {
        val view = v ?: return
        if (!view.isAttachedToWindow) return
        runCatching { wm.updateViewLayout(view, p) }
    }

    private fun refreshScreen() {
        // Service 的 resources 在转屏后不一定马上更新，currentWindowMetrics 在部分 ROM 上也
        // 会返回过时的 bounds（横屏还按竖屏的 1080×2400 算，窗口就被算成比屏幕还大）。
        // 直接问 Display 要实时尺寸最可靠。
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        val d = wm.defaultDisplay
        if (d != null) {
            @Suppress("DEPRECATION")
            d.getRealMetrics(dm)
        } else {
            dm.setTo(resources.displayMetrics)
        }
        scrW = dm.widthPixels
        scrH = dm.heightPixels
        inL = 0
        inT = 0
        inR = 0
        inB = 0
        if (Build.VERSION.SDK_INT >= 30) {
            val m = runCatching { wm.currentWindowMetrics }.getOrNull()
            // 只有它和真实分辨率对得上时才敢用它扣系统栏，否则宁可当整屏可用
            if (m != null && m.bounds.width() == scrW && m.bounds.height() == scrH) {
                runCatching {
                    val ins = m.windowInsets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                    inL = ins.left
                    inT = ins.top
                    inR = ins.right
                    inB = ins.bottom
                }
            }
        }
    }

    /** 去掉状态栏 / 导航栏 / 刘海之后真正能放的区域 */
    private fun availW() = (scrW - inL - inR).coerceAtLeast(dp(200))
    private fun availH() = (scrH - inT - inB).coerceAtLeast(dp(200))
    private fun isLandscape() = availW() > availH()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val ow = scrW
        val oh = scrH
        val oi = intArrayOf(inL, inT, inR, inB)
        android.os.Handler(mainLooper).postDelayed({
            refreshScreen()
            // 尺寸没变（游戏里进出沉浸模式很常见）就别动窗口，否则画面会闪一下
            if (scrW != ow || scrH != oh || inL != oi[0] || inT != oi[1] || inR != oi[2] || inB != oi[3]) {
                // 手指还按在窗口上时不重排：一边拖一边被改尺寸/位置，就是「拖一下闪一下、最后拖不动」
                if (dragActive) return@postDelayed
                clampAll()
            }
        }, 180L)
    }

    /** 横竖屏切换后把所有窗口收进屏幕，别让它们卡在屏幕外点不到 */
    private fun clampInScreen() {
        if (scrW <= 0 || scrH <= 0) return
        val aw = availW()
        val ah = availH()
        roots.forEach { (id, v) ->
            val p = lps[id] ?: return@forEach
            if (p.width > aw) p.width = aw
            if (p.height > ah) p.height = ah
            p.x = p.x.coerceIn(inL, (scrW - inR - p.width).coerceAtLeast(inL))
            p.y = p.y.coerceIn(inT, (scrH - inB - p.height).coerceAtLeast(inT))
            safeUpdate(v, p)
        }
    }

    /** 破译窗口注册的「接文件」回调：拖进来就把路径填上并开跑 */
    private var crackIntake: ((String) -> Unit)? = null
    /** 每个窗口的「就地接文件」插槽，拖进去直接在该窗口打开，不再新开窗口 */
    private val intakes = HashMap<Long, (String) -> Boolean>()
    /** 最小化前记下的窗口尺寸与位置 [w,h,x,y] */
    private val minState = HashMap<Long, IntArray>()
    /** 最小化窗口的还原函数 */
    private val minRestore = HashMap<Long, () -> Unit>()
    private val winKeys = HashMap<Long, String>()
    /** 窗口叠放次序（越大越上），用于跨窗口拖拽时判定落点归哪个窗口 */
    private val zOrder = HashMap<Long, Long>()
    private var zSeq = 0L

    private fun clampAll() {
        if (scrW <= 0 || scrH <= 0) return
        val aw = availW()
        val ah = availH()
        val land = aw > ah
        roots.forEach { (id, v) ->
            val p = lps[id] ?: return@forEach
            if (autoSize[id] == true) {
                // 竖屏开成 84% × 42% 的窗口，转横屏后比例整个不对；按新方向重算并居中。
                // AI 窗口是三栏，它有自己的比例，不能跟其他窗口共用一套。
                val big = winKeys[id] == "ai"
                p.width = (aw * (if (land) (if (big) 0.94f else 0.62f) else (if (big) 0.96f else 0.84f))).toInt()
                p.height = (ah * (if (land) (if (big) 0.90f else 0.78f) else (if (big) 0.70f else 0.42f))).toInt()
                p.x = inL + (aw - p.width) / 2
                p.y = inT + if (land) (ah - p.height) / 2 else (ah * 0.10f).toInt()
            } else {
                if (p.width > aw) p.width = aw
                if (p.height > ah) p.height = ah
                p.x = p.x.coerceIn(inL, (scrW - inR - p.width).coerceAtLeast(inL))
                p.y = p.y.coerceIn(inT, (scrH - inB - p.height).coerceAtLeast(inT))
            }
            safeUpdate(v, p)
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        refreshScreen()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OPEN -> openWindow(
                intent.getStringExtra(EXTRA_KEY) ?: "files",
                intent.getIntExtra("tab", 0),
                intent.getStringExtra("path") ?: ""
            )
            ACTION_CLOSE_ALL -> closeAll()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        closeAll()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 粘贴进来的路径统一清洗（file:// / 引号 / %20 / 缺前导斜杠 / sdcard 别名…） */
    private fun normPath(raw: String): String = PathFix.clean(raw)

    private fun openWindow(
        key: String,
        tab: Int = 0,
        pathRaw: String = "",
        anchorX: Int? = null,
        anchorY: Int? = null
    ) {
        // AI 窗口全局只能开一个：再开一次会把已有的调出来，而不是复制出第二份
        if (key == "ai") {
            val exist = winKeys.entries.firstOrNull { it.value == "ai" }?.key
            if (exist != null) {
                minRestore[exist]?.invoke()
                bringToFront(exist)
                Toast.makeText(this, "AI 系统窗口只能开一个，已把已有的调出来", Toast.LENGTH_SHORT).show()
                return
            }
        }
        seq += 1
        val id = seq
        val path = normPath(pathRaw)
        val baseTitle = TITLES[key] ?: key
        val tail = if (path.isNotBlank()) java.io.File(path).name.take(20) else ""
        val title = if (tail.isNotBlank()) "$baseTitle　·　$tail" else baseTitle

        // 每次都按当前方向重新量一遍：横屏游戏里开窗时也能拿到正确的宽高
        refreshScreen()
        val screenW = scrW
        val screenH = scrH
        val aw = availW()
        val ah = availH()
        val land = aw > ah
        // 竖屏：宽扁一点；横屏：屏高只有一小截，窗口要更方一些，否则内容被压没
        val big = key == "ai"      // AI 是三栏，默认就要更大一些
        val startW = (aw * (if (land) (if (big) 0.94f else 0.62f) else (if (big) 0.96f else 0.84f))).toInt()
        val startH = (ah * (if (land) (if (big) 0.90f else 0.78f) else (if (big) 0.70f else 0.42f))).toInt()
        val shift = dp(10) * (roots.size % 6)

        val lp = WindowManager.LayoutParams(
            startW,
            startH,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                // 必须开硬件加速：悬浮窗默认是软件绘制，拖动时每次 relayout 都要把整块内容
                // 重新画一遍，游戏横屏下主线程一忙就出现「窗口只剩标题条 / 内容白闪一下」。
                // 开硬加后平移只是 surface 换位置，内容不用重绘，闪和卡一起消失。
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (anchorX != null && anchorY != null) {
                // 拖到空白处新开的窗口：就生在你松手的地方（夹在可用区内）
                x = (anchorX - dp(16)).coerceIn(inL, (inL + aw - startW).coerceAtLeast(inL))
                y = (anchorY - dp(24)).coerceIn(inT, (inT + ah - startH).coerceAtLeast(inT))
            } else {
                x = inL + (aw - startW) / 2 + shift
                y = inT + (if (land) (ah - startH) / 2 else (ah * 0.10f).toInt()) + shift
            }
        }

        val root = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFF0F1719.toInt())
                setStroke(dp(1), 0xFF24332F.toInt())
            }
            // 不再用 clipToOutline：窗口每次 updateViewLayout 都会重算 outline 裁剪，
            // 部分 ROM（Mali / PowerVR）在裁剪重算的那一帧直接露成透明或白块。
            // 圆角交给背景自己画，内容本来就是矩形，不裁也看不出来。
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 标题栏
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(6), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFF1A2427.toInt())
            }
        }
        val label = TextView(this).apply {
            text = "$title　·　按住这行移动"
            setTextColor(0xFFE7F3F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bar.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val minBtn = TextView(this).apply {
            text = "—"
            setTextColor(0xFF8FD8CE.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(9), 0, dp(6), 0)
        }
        bar.addView(minBtn)
        val close = TextView(this).apply {
            text = "×"
            setTextColor(0xFFFF8A80.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(8), 0)
            setOnClickListener { removeWindow(id) }
        }
        bar.addView(close)

        // 需要输入时才让窗口拿焦点（否则一直抢焦点会拖慢整机）
        var focusable = false

        fun findEditable(v: View): EditText? {
            if (v is EditText) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    findEditable(v.getChildAt(i))?.let { return it }
                }
            }
            return null
        }

        fun hideIme() {
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(root.windowToken, 0)
            }
        }

        /**
         * 用完就把窗口退回「不可聚焦」。一直保持可聚焦的 overlay 会霸占输入法连接，
         * 导致别的 App 点输入框打不进字（键盘弹了也没反应）。
         */
        fun disableFocus() {
            if (!focusable) return
            focusable = false
            // 这里不主动 hideSoftInput：IME 会随着窗口失焦自己收，
            // 硬 hide 反而会让下一个 App 的键盘弹不出来
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            safeUpdate(root, lp)
        }

        fun enableFocus() {
            if (!focusable) {
                focusable = true
                // 注意别把 FLAG_HARDWARE_ACCELERATED 丢掉：直接整体赋值会让窗口退回
                // 软件绘制并重建 surface，点一次输入框就闪一下。
                lp.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                // 键盘只挤压窗口，不改窗口的 x/y，拖动照旧可用
                lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                safeUpdate(root, lp)
            }
            // 换成可聚焦后，手指的这一次点击已经过去了，输入框不会自己拿到焦点，
            // 表现就是「键盘不弹、光标点不动」。这里补一次真实的聚焦 + 抬键盘。
            root.post {
                val ed = (root.findFocus() as? EditText) ?: findEditable(root) ?: return@post
                ed.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.showSoftInput(ed, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                // 有的 ROM 第一次 showSoftInput 不生效，再补一次
                root.postDelayed({
                    if (ed.hasFocus() && imm?.isActive(ed) == false) {
                        imm.showSoftInput(ed, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    }
                }, 320L)
                // 输入框一失焦（点了窗口外、切到别的 App、收键盘），立刻把焦点还给系统
                ed.setOnFocusChangeListener { _, has ->
                    if (has) return@setOnFocusChangeListener
                    root.postDelayed({
                        if (root.findFocus() == null) disableFocus()
                    }, 400L)
                }
            }
        }

        val content = FrameLayout(this).apply { setBackgroundColor(0x00000000) }
        val slot = IntakeSlot()
        val body = runCatching {
            when (key) {
                "crack" -> buildCrack { enableFocus() }
                "mc" -> buildMcToolbox(this, tab) { enableFocus() }
                "so" -> buildSoPanel(this, path, tab, { enableFocus() }, slot)
                "manifest" -> buildManifestPanel(this, path, { enableFocus() }, slot)
                "nbt" -> buildNbtPanel(this, path, { enableFocus() }, slot)
                "structure" -> buildStructureNotice(this)
                "world" -> buildWorldPanel(this, path, { enableFocus() })
                "ai" -> buildAiPanel(this) { enableFocus() }
                else -> buildFiles(path, slot)
            }
        }.getOrElse { e ->
            TextView(this).apply {
                text = "窗口内容创建失败：\n$e"
                setTextColor(0xFFFF8A80.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
        }
        content.addView(
            body,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        column.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val grip = TextView(this).apply {
            text = "◢"
            setTextColor(0xFF4DD0C4.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xFF16211F.toInt())
                setStroke(dp(1), 0xFF2C4A45.toInt())
            }
        }

        root.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(grip, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(8), dp(8))
        })

        /**
         * 最小化：整个窗口缩成只剩标题的一条小悬浮窗，内容原样留着，
         * 点 ▢ 就回到原来的大小和位置。两个窗口各自独立，互不影响。
         */
        fun applyMinimized(min: Boolean) {
            if (min) {
                if (minState.containsKey(id)) return
                refreshScreen()
                minState[id] = intArrayOf(lp.width, lp.height, lp.x, lp.y)
                autoSize[id] = false          // 转屏时不按比例重排，保持收起的小条
                content.visibility = View.GONE
                grip.visibility = View.GONE
                label.text = "▣ $baseTitle"
                minBtn.text = "▢"
                lp.width = dp(190).coerceAtMost((scrW - inL - inR).coerceAtLeast(dp(120)))
                lp.height = dp(44)
                lp.x = lp.x.coerceIn(inL, (scrW - inR - lp.width).coerceAtLeast(inL))
                lp.y = lp.y.coerceIn(inT, (scrH - inB - lp.height).coerceAtLeast(inT))
                safeUpdate(root, lp)
                disableFocus()
            } else {
                val saved = minState.remove(id) ?: return
                refreshScreen()
                content.visibility = View.VISIBLE
                grip.visibility = View.VISIBLE
                label.text = "$title　·　按住这行移动"
                minBtn.text = "—"
                lp.width = saved[0].coerceIn(dp(200), (scrW - inL - inR).coerceAtLeast(dp(200)))
                lp.height = saved[1].coerceIn(dp(200), (scrH - inT - inB).coerceAtLeast(dp(200)))
                lp.x = saved[2].coerceIn(inL, (scrW - inR - lp.width).coerceAtLeast(inL))
                lp.y = saved[3].coerceIn(inT, (scrH - inB - lp.height).coerceAtLeast(inT))
                safeUpdate(root, lp)
                bringToFront(id)
            }
        }
        minBtn.setOnClickListener {
            if (minState.containsKey(id)) applyMinimized(false) else applyMinimized(true)
        }
        minRestore[id] = { applyMinimized(false) }

        // 拖动：帧同步合并，一个屏幕刷新周期最多提交一次 updateViewLayout
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var tx = 0
        var ty = 0
        var posQueued = false
        val flushPos = Runnable {
            posQueued = false
            if (tx != lp.x || ty != lp.y) {
                lp.x = tx
                lp.y = ty
                safeUpdate(root, lp)
            }
        }
        bar.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    // 转屏后窗口可能比当前屏幕还宽/高，先在内存里收紧。
                    // 这里刻意不调 updateViewLayout：起手就 relayout 会先闪一帧，
                    // 收紧后的尺寸跟着第一次 MOVE 一起提交就够了。
                    refreshScreen()
                    if (lp.width > scrW - inL - inR) lp.width = (scrW - inL - inR).coerceAtLeast(dp(200))
                    if (lp.height > scrH - inT - inB) lp.height = (scrH - inT - inB).coerceAtLeast(dp(200))
                    if (lp.x > scrW - inR - lp.width) lp.x = (scrW - inR - lp.width).coerceAtLeast(inL)
                    if (lp.y > scrH - inB - lp.height) lp.y = (scrH - inB - lp.height).coerceAtLeast(inT)
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    tx = lp.x
                    ty = lp.y
                    moved = false
                    dragActive = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (Math.abs(dx) > 6f || Math.abs(dy) > 6f) moved = true
                    // 只记目标坐标，真正提交放到下一帧：MOVE 一秒能来上百个，
                    // 每个都直接 updateViewLayout 会把 WMS 和合成器压爆，表现就是闪烁 + 拖不动。
                    tx = (startX + dx.toInt()).coerceIn(inL, (scrW - inR - lp.width).coerceAtLeast(inL))
                    ty = (startY + dy.toInt()).coerceIn(inT, (scrH - inB - lp.height).coerceAtLeast(inT))
                    if (!posQueued) {
                        posQueued = true
                        root.postOnAnimation(flushPos)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragActive = false
                    root.removeCallbacks(flushPos)
                    posQueued = false
                    tx = (startX + (e.rawX - downX).toInt()).coerceIn(inL, (scrW - inR - lp.width).coerceAtLeast(inL))
                    ty = (startY + (e.rawY - downY).toInt()).coerceIn(inT, (scrH - inB - lp.height).coerceAtLeast(inT))
                    if (tx != lp.x || ty != lp.y) {
                        lp.x = tx
                        lp.y = ty
                        safeUpdate(root, lp)
                    }
                    // 只是点了一下标题栏：把输入法焦点还给系统
                    if (!moved) disableFocus()
                    // 去掉点击标题栏的「抬层」：同 type 悬浮窗只能摘了重挂才能换层级，
                    // 摘挂那 80ms 窗口是真消失的，游戏画面里就是明显一闪，而且双击/拖拽
                    // 的事件链会被打断（看着像「拖不动」）。层级顺序交给开窗顺序决定。
                    true
                }
                else -> false
            }
        }

        // 缩放：同样按帧合并，尺寸变化本身要重排内容，不能再叠加高频 relayout
        var gw = 0
        var gh = 0
        var gx = 0f
        var gy = 0f
        var sizeQueued = false
        var nwTmp = 0
        var nhTmp = 0
        val flushSize = Runnable {
            sizeQueued = false
            if (nwTmp != lp.width || nhTmp != lp.height) {
                lp.width = nwTmp
                lp.height = nhTmp
                safeUpdate(root, lp)
            }
        }
        grip.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    gw = lp.width
                    gh = lp.height
                    gx = e.rawX
                    gy = e.rawY
                    dragActive = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    autoSize[id] = false
                    nwTmp = (gw + (e.rawX - gx).toInt()).coerceIn(dp(200), (scrW - inL - inR).coerceAtLeast(dp(200)))
                    nhTmp = (gh + (e.rawY - gy).toInt()).coerceIn(dp(200), (scrH - inT - inB).coerceAtLeast(dp(200)))
                    if (!sizeQueued) {
                        sizeQueued = true
                        root.postOnAnimation(flushSize)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragActive = false
                    root.removeCallbacks(flushSize)
                    sizeQueued = false
                    nwTmp = (gw + (e.rawX - gx).toInt()).coerceIn(dp(200), (scrW - inL - inR).coerceAtLeast(dp(200)))
                    nhTmp = (gh + (e.rawY - gy).toInt()).coerceIn(dp(200), (scrH - inT - inB).coerceAtLeast(dp(200)))
                    if (nwTmp != lp.width || nhTmp != lp.height) {
                        lp.width = nwTmp
                        lp.height = nhTmp
                        safeUpdate(root, lp)
                    }
                    true
                }
                else -> false
            }
        }

        val added = runCatching { wm.addView(root, lp) }.isSuccess
        if (!added) {
            Toast.makeText(this, "悬浮窗添加失败：检查「显示在其他应用上层」权限", Toast.LENGTH_LONG).show()
            if (roots.isEmpty()) stopSelf()
            return
        }
        roots[id] = root
        lps[id] = lp
        autoSize[id] = true
        winKeys[id] = key
        zOrder[id] = ++zSeq
        val slotRef = slot
        intakes[id] = { p -> slotRef.open?.invoke(p) ?: false }
        topId = id
        // 顺手把之前开着的窗口按当前方向收回屏内：转屏万一没收到回调，也不会出现
        // 旧窗口标题栏落在屏幕外、用户根本按不到从而「拖不动」的死局
        clampInScreen()
    }

    private fun removeWindow(id: Long) {
        val v = roots.remove(id)
        lps.remove(id)
        autoSize.remove(id)
        zOrder.remove(id)
        intakes.remove(id)
        minState.remove(id)
        minRestore.remove(id)
        if (winKeys[id] == "crack") crackIntake = null
        winKeys.remove(id)
        // 关窗可能是在这个窗口自己的按钮回调里触发的，当场摘会崩，挪到事件之后
        android.os.Handler(mainLooper).postDelayed({
            runCatching { wm.removeViewImmediate(v) }
            if (roots.isEmpty()) stopSelf()
        }, 40L)
    }

    private fun closeAll() {
        val all = roots.values.toList()
        roots.clear()
        lps.clear()
        autoSize.clear()
        topId = 0L
        android.os.Handler(mainLooper).postDelayed({
            all.forEach { runCatching { wm.removeViewImmediate(it) } }
        }, 40L)
    }

    /**
     * 提到第一层：同 type 的窗口按添加顺序排，重挂一次就到最上。
     *
     * 重挂时位置不能靠 LayoutParams 自己记住 —— 摘窗口/重新添加这两步里，
     * 系统（尤其国产 ROM）会把 lp.x / lp.y 归一化成 0，窗口就跳回左上角。
     * 所以这里把位置单独抄一份，添加前后各写回一次。
     */
    private var frontBusy = false

    private fun bringToFront(id: Long) {
        if (topId == id || frontBusy) return
        val v = roots[id] ?: return
        val p = lps[id] ?: return
        frontBusy = true
        topId = id
        val px = p.x
        val py = p.y
        val pw = p.width
        val ph = p.height
        p.windowAnimations = 0
        val h = android.os.Handler(mainLooper)
        // 关键：摘窗口不能放在触摸回调里同步做，否则 ViewRootImpl 正在分发事件时被销毁，
        // 轻则窗口消失一下、重则整进程崩掉。这里全部挪到事件循环之后。
        h.postDelayed({
            runCatching { wm.removeViewImmediate(v) }
            h.postDelayed({
                p.gravity = Gravity.TOP or Gravity.START
                p.x = px
                p.y = py
                p.width = pw
                p.height = ph
                frontBusy = false
                val ok = runCatching { wm.addView(v, p) }.isSuccess
                if (ok) zOrder[id] = ++zSeq
                if (!ok) {
                    // 重挂失败就再试一次，别让窗口直接消失
                    h.postDelayed({
                        p.x = px
                        p.y = py
                        runCatching { wm.addView(v, p) }
                    }, 120L)
                }
                h.postDelayed({ safeUpdate(v, p) }, 24L)
            }, 40L)
        }, 40L)
    }

    // ---------- 跨窗口拖拽（长按文件/文件夹拖到别的窗口里去） ----------
    private var dragGhost: View? = null
    private var dragGhostLp: WindowManager.LayoutParams? = null

    /** 拖影窗口：只负责画个跟随手指的小牌子，不接收触摸，绝不阻塞下面的窗口 */
    fun beginDragFile(label: String, path: String, isDir: Boolean, x: Float, y: Float) {
        hideDragGhost()
        val tv = TextView(this).apply {
            text = (if (isDir) "▸ " else "· ") + label
            setTextColor(0xFFE7F3F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            maxWidth = dp(240)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xF2172724.toInt())
                setStroke(dp(1), 0xFF4DD0C4.toInt())
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = (x - dp(40)).toInt()
            this.y = (y - dp(56)).toInt()
        }
        dragGhost = tv
        dragGhostLp = lp
        runCatching { wm.addView(tv, lp) }
    }

    fun moveDragGhost(x: Float, y: Float) {
        val lp = dragGhostLp ?: return
        lp.x = (x - dp(40)).toInt()
        lp.y = (y - dp(56)).toInt()
        safeUpdate(dragGhost, lp)
    }

    /** 移除拖影：不能在手势回调里同步摘，挪到事件之后，避免 ViewRootImpl 分发中被销毁 */
    fun hideDragGhost() {
        val v = dragGhost ?: return
        dragGhost = null
        dragGhostLp = null
        android.os.Handler(mainLooper).postDelayed({
            runCatching { wm.removeViewImmediate(v) }
        }, 40L)
    }

    private fun winRect(v: View, lp: WindowManager.LayoutParams): android.graphics.Rect {
        val loc = IntArray(2)
        runCatching { v.getLocationOnScreen(loc) }
        val w = if (v.width > 0) v.width else lp.width
        val h = if (v.height > 0) v.height else lp.height
        return android.graphics.Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
    }

    /** 落点命中哪个窗口：取叠在最上面的那个 */
    private fun hitWindow(x: Float, y: Float): Long? {
        var bestId: Long? = null
        var bestZ = Long.MIN_VALUE
        roots.forEach { (id, v) ->
            val lp = lps[id] ?: return@forEach
            if (!v.isAttachedToWindow) return@forEach
            if (!winRect(v, lp).contains(x.toInt(), y.toInt())) return@forEach
            val z = zOrder[id] ?: 0L
            if (z > bestZ) {
                bestZ = z
                bestId = id
            }
        }
        return bestId
    }

    /** 按扩展名决定该进哪个功能窗口 */
    private fun routeKey(path: String): String? {
        val l = path.lowercase()
        return when {
            l.endsWith(".so") || l.contains(".so.") || l.endsWith(".elf") -> "so"
            l.endsWith(".apk") || l.endsWith(".apks") || l.endsWith(".xapk") ||
                l.endsWith(".zip") || l.endsWith(".jar") || l.endsWith(".aar") -> "manifest"
            l.endsWith(".nbt") || l.endsWith(".dat") || l.endsWith(".mcstructure") -> "nbt"
            l.endsWith(".structure") || l.endsWith(".schematic") || l.endsWith(".schem") -> "structure"
            else -> null
        }
    }

    private fun keyAccepts(winKey: String, route: String?): Boolean = when (winKey) {
        "files" -> true          // 文件窗口什么都能接
        "crack" -> true          // 破译窗口什么文件都接（拖进去自动解）
        "so" -> route == "so"
        "manifest" -> route == "manifest"
        "nbt" -> route == "nbt"
        "structure" -> route == "structure"
        else -> false
    }

    private fun copyToWorkspace(f: File) {
        Thread {
            var ok = false
            var msg = ""
            runCatching {
                val dir = File(getExternalFilesDir(null), "ai_workspace").apply { mkdirs() }
                val dst = File(dir, f.name)
                f.copyTo(dst, overwrite = true)
                ok = dst.exists() && dst.length() > 0
                msg = dst.absolutePath
            }.onFailure { msg = it.message ?: "复制失败" }
            android.os.Handler(mainLooper).post {
                Toast.makeText(
                    this,
                    if (ok) "已复制到 AI 工作区：$msg\n（在 AI 窗口左栏点「目录」即可刷新看到）" else "复制失败：$msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    /**
     * 松手判定：
     *  - 落到 AI 窗口 → 文件直接复制进 ai_workspace
     *  - 落到 SO / 清单 / NBT / 结构 → 扩展名对得上就按该路径打开，对不上直接驳回
     *  - 落到文件窗口 → 文件按扩展名分流，文件夹另开一个文件窗口
     *  - 没落到任何窗口 → 按扩展名开新窗口，认不出就提示
     */
    fun handleDrop(path: String, isDir: Boolean, x: Float, y: Float) {
        val f = File(path)
        if (!f.exists()) {
            Toast.makeText(this, "文件不在了：$path", Toast.LENGTH_SHORT).show()
            return
        }
        val ax = x.toInt()
        val ay = y.toInt()
        val id = hitWindow(x, y)
        if (id == null) {
            // 落到空白：窗口就开在你松手的那个位置，不跑到屏幕中间去
            if (isDir) {
                openWindow("files", 0, path, ax, ay)
            } else {
                val r = routeKey(path)
                if (r != null) openWindow(r, 0, path, ax, ay)
                else Toast.makeText(this, "没落到任何窗口上（也没有能接这个后缀的功能窗口）", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val key = winKeys[id] ?: "files"
        if (key == "ai") {
            if (isDir) {
                Toast.makeText(this, "文件夹不能塞进 AI 工作区，已单独开一个文件窗口", Toast.LENGTH_SHORT).show()
                openWindow("files", 0, path, ax, ay)
            } else {
                copyToWorkspace(f)
            }
            return
        }
        if (isDir) {
            // 文件夹：单独开一个文件窗口，位置就在松手的地方
            openWindow("files", 0, path, ax, ay)
            Toast.makeText(this, "已打开文件夹：" + f.name, Toast.LENGTH_SHORT).show()
            return
        }
        if (key == "crack") {
            val intake = crackIntake
            if (intake != null && !isDir) {
                intake(path)
                Toast.makeText(this, "已拖入破译窗口：" + f.name, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "文件夹不能破译，请拖具体文件", Toast.LENGTH_SHORT).show()
            }
            return
        }
        // 就地打开：让落点窗口自己吃下这个文件，绝不新开第二个窗口
        val intake = intakes[id]
        if (intake != null && intake(path)) {
            Toast.makeText(this, "已打开：" + f.name, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "该文件不支持在此窗口展示（${TITLES[key] ?: key}）：${f.name}\n可拖到 AI / 文件 / SO / 清单 / NBT 窗口",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // ---------- 文件：仿 MT 的路径浏览，只预览 .txt ----------

    private fun buildFiles(initialPath: String = "", slot: IntakeSlot? = null): View {
        val wrap = FrameLayout(this)
        val list = ListView(this).apply {
            dividerHeight = 0
            setBackgroundColor(0xFF0F1719.toInt())
        }
        val pathText = TextView(this).apply {
            setTextColor(0xFF9FD7CF.toInt())
            textSize = 10.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(dp(10), dp(6), dp(10), dp(4))
        }
        val upBtn = TextView(this).apply {
            text = "↑ 上级"
            setTextColor(0xFFB2DFDB.toInt())
            textSize = 11f
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val homeBtn = TextView(this).apply {
            text = "主存储"
            setTextColor(0xFFB2DFDB.toInt())
            textSize = 11f
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(0xFF14201F.toInt()) }
        }
        bar.addView(pathText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(upBtn)
        btnRow.addView(homeBtn)
        bar.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(0xFF0F1719.toInt())
        }
        val previewHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val previewName = TextView(this).apply {
            setTextColor(0xFF4DD0C4.toInt())
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        previewHead.addView(previewName, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val backBtn = TextView(this).apply {
            text = "返回"
            setTextColor(0xFFB2DFDB.toInt())
            textSize = 11f
            setPadding(dp(10), dp(4), dp(4), dp(4))
            setOnClickListener {
                previewBox.visibility = View.GONE
                list.visibility = View.VISIBLE
            }
        }
        previewHead.addView(backBtn)
        previewBox.addView(previewHead, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val previewScroll = ScrollView(this)
        val previewText = TextView(this).apply {
            setTextColor(0xFFD7E3E1.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(4), dp(10), dp(10))
        }
        previewScroll.addView(previewText)
        previewBox.addView(previewScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        wrap.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        wrap.addView(previewBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val rootDir = File("/storage/emulated/0")
        var cur = rootDir
        var items: List<File> = emptyList()

        fun sizeLabel(f: File): String {
            if (f.isDirectory) return ""
            val kb = f.length() / 1024L
            return if (kb < 1024) "${kb}K" else "${kb / 1024L}M"
        }

        fun openFile(f: File) {
            if (!f.name.lowercase().endsWith(".txt")) {
                Toast.makeText(this, "请前往 MT 管理器正常打开（这里只看 .txt）", Toast.LENGTH_LONG).show()
                return
            }
            val text = runCatching { f.readText() }.getOrElse { "" }
            previewName.text = f.name
            previewText.text = if (text.isEmpty()) "（空文件或读取失败）" else text
            list.visibility = View.GONE
            previewBox.visibility = View.VISIBLE
        }

        fun load(dir: File) {
            cur = dir
            pathText.text = dir.absolutePath
            items = runCatching {
                (dir.listFiles() ?: emptyArray())
                    .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            }.getOrElse { emptyList() }
            if (items.isEmpty()) {
                Toast.makeText(this, "这个目录读不到内容（可能没给「所有文件访问权限」）", Toast.LENGTH_SHORT).show()
            }
            val rows = items.map { f ->
                (if (f.isDirectory) "▸ " else "·  ") + f.name + (if (f.isDirectory) "" else "    " + sizeLabel(f))
            }
            list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent)
                    if (v is TextView) {
                        v.setTextColor(0xFFD7E3E1.toInt())
                        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        v.setPadding(dp(12), dp(7), dp(12), dp(7))
                        v.setSingleLine(true)
                        v.ellipsize = TextUtils.TruncateAt.MIDDLE
                    }
                    return v
                }
            }
            list.setOnItemClickListener { _, _, pos, _ ->
                val f = items.getOrNull(pos) ?: return@setOnItemClickListener
                if (f.isDirectory) load(f) else openFile(f)
            }
            // 长按条目 → 拖着走。手势还在这个窗口手里（Android 会把后续 MOVE/UP 继续发给
            // 按下时的那个窗口，哪怕手指已经移到窗口外），所以落点用手指的屏幕坐标去算。
            val slop = android.view.ViewConfiguration.get(this@DesktopWindowService).scaledTouchSlop
            var downRawX = 0f
            var downRawY = 0f
            var dragging = false
            var dragPath = ""
            var dragIsDir = false
            var longPress: Runnable? = null
            list.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = e.rawX
                        downRawY = e.rawY
                        dragging = false
                        val pos = list.pointToPosition(e.x.toInt(), e.y.toInt())
                        val f = items.getOrNull(pos)
                        if (f != null) {
                            val r = Runnable {
                                dragging = true
                                dragPath = f.absolutePath
                                dragIsDir = f.isDirectory
                                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                beginDragFile(f.name, f.absolutePath, f.isDirectory, downRawX, downRawY)
                            }
                            longPress = r
                            v.postDelayed(r, 520L)
                        }
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dragging) {
                            moveDragGhost(e.rawX, e.rawY)
                            true
                        } else {
                            if (Math.abs(e.rawX - downRawX) > slop || Math.abs(e.rawY - downRawY) > slop) {
                                longPress?.let { v.removeCallbacks(it) }
                                longPress = null
                            }
                            false
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        longPress?.let { v.removeCallbacks(it) }
                        longPress = null
                        if (dragging) {
                            dragging = false
                            val rawX = e.rawX
                            val rawY = e.rawY
                            val p = dragPath
                            val d = dragIsDir
                            dragPath = ""
                            dragIsDir = false
                            hideDragGhost()
                            if (e.actionMasked == MotionEvent.ACTION_UP && p.isNotEmpty()) {
                                // 松手这一下还在窗口自己的回调里，不能同步开窗/复制，
                                // 挪到事件之后，避免正被分发的 View 树在回调里被换掉
                                android.os.Handler(mainLooper).postDelayed({
                                    handleDrop(p, d, rawX, rawY)
                                }, 40L)
                            }
                            true
                        } else false
                    }
                    else -> false
                }
            }
        }

        upBtn.setOnClickListener { cur.parentFile?.let { load(it) } }
        homeBtn.setOnClickListener { load(rootDir) }

        // 拖进来的东西就地处理：目录直接进，文件直接预览（不再另开窗口）
        slot?.open = { raw ->
            val p = PathFix.clean(raw)
            val f = File(p)
            when {
                f.isFile -> {
                    load(f.parentFile ?: rootDir)
                    openFile(f)
                    true
                }
                else -> false
            }
        }

        // 带路径进来：目录直接进，文件进父目录并立刻预览
        val target = if (initialPath.isBlank()) null else java.io.File(initialPath)
        when {
            target == null -> load(rootDir)
            target.isDirectory -> load(target)
            target.isFile -> {
                load(target.parentFile ?: rootDir)
                openFile(target)
            }
            else -> {
                load(rootDir)
                Toast.makeText(this, "路径不存在：$initialPath", Toast.LENGTH_SHORT).show()
            }
        }
        return wrap
    }

    // ---------- 文件破译：填路径直接解 ----------

    private fun buildCrack(onNeedFocus: () -> Unit): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val title = TextView(this).apply {
            text = "文件破译"
            setTextColor(0xFF4DD0C4.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        column.addView(title)

        val hint = TextView(this).apply {
            text = "填路径直接解：Base64 / Hex / URL / ROT13 / Atbash / 字节反转 / 单字节 XOR / GZip。"
            setTextColor(0xFF8FA5A1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(4), 0, dp(8))
        }
        column.addView(hint)

        val input = EditText(this).apply {
            setHint("粘贴文件完整路径，或从文件窗口长按拖进这个窗口")
            setHintTextColor(0xFF607D8B.toInt())
            setTextColor(0xFFD7E3E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            inputType = InputType.TYPE_CLASS_TEXT
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setBackgroundColor(0xFF1A2628.toInt())
            setOnClickListener { onNeedFocus() }
            setOnFocusChangeListener { _, has -> if (has) onNeedFocus() }
        }
        column.addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val runBtn = TextView(this).apply {
            text = "一键破译"
            setTextColor(0xFF0F1719.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setPadding(0, dp(9), 0, dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xFF4DD0C4.toInt())
            }
        }
        column.addView(runBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(8), 0, dp(8))
        })

        val outScroll = ScrollView(this)
        val out = TextView(this).apply {
            setTextColor(0xFFD7E3E1.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        outScroll.addView(out)
        column.addView(outScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        fun runCrack() {
            val p = PathFix.clean(input.text.toString())
            val bad = PathFix.problem(p)
            if (bad != null) {
                out.text = bad
                return
            }
            input.setText(p)
            out.text = "读取中…"
            Thread {
                val f = File(p)
                val msg = if (!f.isFile) {
                    "打不开（不是文件）：$p"
                } else {
                    val bytes = runCatching { f.readBytes() }.getOrNull()
                    if (bytes == null) {
                        "读取失败（检查「所有文件访问权限」）"
                    } else {
                        val hits = runCatching { FileBreaker.crack(bytes) }.getOrNull()
                        if (hits.isNullOrEmpty()) "没解出可读文本"
                        else hits.take(8).joinToString("\n\n") { h ->
                            val tag = if (h.score >= 88) "可信" else "参考"
                            "【${h.method}】 $tag ${"%.0f".format(h.score)}\n" + h.text.take(1200)
                        }
                    }
                }
                android.os.Handler(mainLooper).post { out.text = msg }
            }.start()
        }

        runBtn.setOnClickListener { runCrack() }
        // 别的窗口把文件拖到这个窗口时，直接填进来并开跑
        crackIntake = { path ->
            input.setText(path)
            runCrack()
        }

        return column
    }
}
