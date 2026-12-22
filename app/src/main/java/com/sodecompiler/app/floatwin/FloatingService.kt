package com.sodecompiler.app.floatwin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.sodecompiler.app.MainActivity
import kotlin.math.abs

/**
 * 悬浮窗：不打开文件，只做「轻量控制台」。
 *  - 显示当前存下的服务器地址
 *  - 从剪贴板自动识别 IP:端口 / 域名:端口 并填进导入器（省得你手抄）
 *  - 一键回到 App
 */
class FloatingService : Service() {

    private lateinit var wm: WindowManager
    private var host: View? = null
    private var expanded = false
    private var params: WindowManager.LayoutParams? = null
    private var ballHost: View? = null
    private var ballLp: WindowManager.LayoutParams? = null
    /** 面板正在被拖动时不能重建，否则会把手里的这个 View 拆掉，直接崩 */
    private var dragPanel = false
    private var rotationPending = false
    /** 面板内容完整高度（不受窗口限高影响），拖动时用来恢复 */
    private var panelFullH = 0

    private val sp by lazy { getSharedPreferences("so_importer", Context.MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTI_ID, buildNotification())
        sp.edit().putBoolean("floatOn", true).apply()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        showBall()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (dragPanel) {
            rotationPending = true
            return
        }
        // 注意不能在这里比较「变化前后」的 displayMetrics：onConfigurationChanged 回调进来时
        // resources 已经是新值，前后比较永远相等，于是球的校正被整个跳过 —— 横屏一看球就没了。
        android.os.Handler(mainLooper).postDelayed({
            clampBall()
            if (expanded) {
                // 旋转后重建面板：先把旧的立刻摘掉，否则新旧两层叠在一起会闪一下
                safeRemove(host)
                host = null
                showPanel()
            }
        }, 180L)
    }

    /** 更新窗口参数：视图不在 WM 里就跳过，异常全吞，拖动时绝不崩 */
    private fun safeUpdate(v: View?, lp: WindowManager.LayoutParams) {
        val view = v ?: return
        if (!view.isAttachedToWindow) return
        runCatching { wm.updateViewLayout(view, lp) }
    }

    /** 屏幕可用边界：左、上、右、下（已扣掉状态栏 / 导航栏 / 刘海） */
    private fun usable(): IntArray {
        // 同样直接从 Display 取实时尺寸，避免 Service 资源未更新 / currentWindowMetrics 过时
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        val d = wm.defaultDisplay
        if (d != null) {
            @Suppress("DEPRECATION")
            d.getRealMetrics(dm)
        } else {
            dm.setTo(resources.displayMetrics)
        }
        var l = 0; var t = 0; var r = 0; var b = 0
        if (Build.VERSION.SDK_INT >= 30) {
            val m = runCatching { wm.currentWindowMetrics }.getOrNull()
            if (m != null && m.bounds.width() == dm.widthPixels && m.bounds.height() == dm.heightPixels) {
                runCatching {
                    val ins = m.windowInsets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                    l = ins.left; t = ins.top; r = ins.right; b = ins.bottom
                }
            }
        }
        return intArrayOf(l, t, dm.widthPixels - r, dm.heightPixels - b)
    }

    /** 切面板时不要当场拆掉旧宿主：它正在分发这次点击，移除早了会崩。延迟到事件结束再摘 */
    private fun dropHostLater() {
        val old = host
        host = null
        if (old != null) {
            android.os.Handler(mainLooper).postDelayed({ safeRemove(old) }, 60L)
        }
    }

    private fun safeRemove(v: View?) {
        val view = v ?: return
        runCatching { wm.removeViewImmediate(view) }
    }

    /** 横竖屏切换后把球收回屏幕内（横屏导航栏在侧边，也要扣掉） */
    private fun clampBall() {
        val b = ballHost ?: return
        val lp = ballLp ?: return
        val u = usable()
        val inside = lp.x >= u[0] && lp.x + dp(44) <= u[2] &&
            lp.y >= u[1] && lp.y + dp(44) <= u[3]
        if (inside) {
            lp.x = lp.x.coerceIn(u[0], (u[2] - dp(44)).coerceAtLeast(u[0]))
            lp.y = lp.y.coerceIn(u[1], (u[3] - dp(44)).coerceAtLeast(u[1]))
        } else {
            // 已经整个跑到屏外（竖屏那套坐标放到横屏就是这种结果）→ 直接放回右下默认位，别让它「消失」
            lp.x = (u[2] - dp(56)).coerceIn(u[0], (u[2] - dp(44)).coerceAtLeast(u[0]))
            lp.y = (u[1] + (u[3] - u[1]) * 0.66f).toInt().coerceIn(u[1], (u[3] - dp(44)).coerceAtLeast(u[1]))
        }
        safeUpdate(b, lp)
    }

    override fun onDestroy() {
        sp.edit().putBoolean("floatOn", false).apply()
        safeRemove(host)
        host = null
        safeRemove(ballHost)
        ballHost = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 悬浮球
    private fun showBall() {
        dropHostLater()
        if (ballHost != null) {
            // 球还在就不动它：重挂一次在动态画面下就是可见的一闪
            return
        }
        val ball = TextView(this).apply {
            text = "导"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF00897B.toInt())
            }
        }
        val lp = WindowManager.LayoutParams(
            dp(44), dp(44),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        val u0 = usable()
        // 球放在右下侧空白区，避免压住窗口标题和输入框（按当前方向算，横屏不会跑到屏幕外）
        lp.x = (u0[2] - dp(56)).coerceIn(u0[0], (u0[2] - dp(44)).coerceAtLeast(u0[0]))
        lp.y = (u0[1] + (u0[3] - u0[1]) * 0.66f).toInt().coerceIn(u0[1], (u0[3] - dp(44)).coerceAtLeast(u0[1]))
        params = lp

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        var downAt = 0L
        ball.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false
                    downAt = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    val u2 = usable()
                    lp.x = (startX + dx).coerceIn(u2[0], (u2[2] - dp(44)).coerceAtLeast(u2[0]))
                    lp.y = (startY + dy).coerceIn(u2[1], (u2[3] - dp(44)).coerceAtLeast(u2[1]))
                    safeUpdate(ball, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (System.currentTimeMillis() - downAt > 900L) stopSelf() else showPanel()
                    }
                    true
                }
                else -> false
            }
        }
        ballHost = ball
        ballLp = lp
        runCatching { wm.addView(ball, lp) }
    }

    /** 把球重新加到窗口栈顶，保证面板弹出后还能点到它 */
    private fun raiseBall() {
        val b = ballHost ?: return
        val lp = ballLp ?: return
        android.os.Handler(mainLooper).postDelayed({
            runCatching { wm.removeViewImmediate(b) }
            android.os.Handler(mainLooper).postDelayed({
                runCatching { wm.addView(b, lp) }
            }, 30L)
        }, 40L)
    }

    // ---------------------------------------------------------------- 展开面板
    private fun showPanel() {
        dropHostLater()
        expanded = true

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFF10201F.toInt())
            }
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val title = TextView(this).apply {
            text = "≡  菜单　（按住这行拖动）"
            setTextColor(0xFF80CBC4.toInt())
            textSize = 12f
            setPadding(0, dp(14), 0, dp(14))
        }
        head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val close = TextView(this).apply {
            text = "×"
            setTextColor(0xFFEF9A9A.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(2), dp(2))
            setOnClickListener { showBall() }
        }
        head.addView(close)
        card.addView(head)

        // 按钮都放进这个纵向容器里，再套一层 ScrollView 供内部滚动；
        // 标题行留在 ScrollView 外面 —— 否则 ScrollView 会把纵向拖动当成滚动抢走，面板就拖不动了
        val bodyCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val addr = TextView(this).apply {
            val h = sp.getString("host", "") ?: ""
            val p = sp.getString("port", "25565") ?: "25565"
            text = if (h.isBlank()) "地址：未填（复制地址后点下面按钮）" else "地址：$h:$p"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(0, dp(6), 0, dp(6))
        }
        bodyCol.addView(addr)

        fun action(label: String, color: Int, block: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                setTextColor(color)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0x33FFFFFF)
                }
                setOnClickListener { block() }
            }
        }

        bodyCol.addView(action("从剪贴板识别地址", 0xFFB2DFDB.toInt()) {
            val hit = pasteFromClipboard()
            if (hit != null) {
                addr.text = "地址：$hit（已保存）"
                toast("已填入 $hit")
            } else toast("剪贴板里没找到 IP:端口 或 域名:端口")
        })
        bodyCol.addView(space())
        bodyCol.addView(action("文件　（仿 MT 路径浏览，看 .txt）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "files")
        })
        bodyCol.addView(space())
        bodyCol.addView(action("文件破译　（填路径直接解）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "crack")
        })
        bodyCol.addView(space())
        bodyCol.addView(action("SO 查看　（粘路径看函数 / 汇编）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "so")
            showBall()
        })
        bodyCol.addView(space())
        bodyCol.addView(action("清单　（APK 路径看权限）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "manifest")
            showBall()
        })
        bodyCol.addView(space())
        bodyCol.addView(action("NBT　（路径看标签树）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "nbt")
            showBall()
        })
        bodyCol.addView(space())
        bodyCol.addView(action("结构　（悬浮窗内看不了，回 App 开）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "structure")
            showBall()
        })
        bodyCol.addView(space())
        bodyCol.addView(action("存档　（扫 db 里的结构并导出）", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "world")
            showBall()
        })
        bodyCol.addView(space())
        bodyCol.addView(action("AI 系统　（设置 / 设备内置 / 对话 / 工具）", 0xFF4DD0C4.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "ai")
            showBall()
        })
        bodyCol.addView(space())
        bodyCol.addView(action("打开 AI 导入器", 0xFFB2DFDB.toInt()) {
            val i = Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            startActivity(i)
        })
        bodyCol.addView(space())
        bodyCol.addView(action("物品 ID / 效果 查询", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "mc", 0)
        })
        bodyCol.addView(space())
        bodyCol.addView(action("全指令格式 / 子命令", 0xFFB2DFDB.toInt()) {
            com.sodecompiler.app.desktop.DesktopWindowService.open(this, "mc", 2)
        })
        bodyCol.addView(space())
        bodyCol.addView(action("收起", 0xFF90A4AE.toInt()) { showBall() })

        val body = android.widget.ScrollView(this).apply {
            setBackgroundColor(0x00000000)
            isFillViewport = false
            addView(bodyCol, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        card.addView(body, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val uP = usable()
        val lp = WindowManager.LayoutParams(
            dp(252), WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START

        // 先量出完整高度，再按屏幕可用区域居中摆放，绝不贴边 / 出屏
        card.measure(
            View.MeasureSpec.makeMeasureSpec(dp(252), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val fullH = card.measuredHeight
        panelFullH = fullH
        val availH = (uP[3] - uP[1]).coerceAtLeast(dp(160))
        val visH = minOf(fullH, (availH - dp(16)).coerceAtLeast(dp(160)))
        lp.x = (uP[0] + ((uP[2] - uP[0]) - dp(252)) / 2)
            .coerceIn(uP[0], (uP[2] - dp(252)).coerceAtLeast(uP[0]))
        lp.y = (uP[1] + (availH - visH) / 2)
            .coerceIn(uP[1], (uP[3] - dp(160)).coerceAtLeast(uP[1]))
        lp.height = minOf(fullH, (uP[3] - lp.y - dp(8)).coerceAtLeast(dp(160)))
        params = lp
        host = card
        runCatching { wm.addView(card, lp) }

        var mX = 0f; var mY = 0f; var oX = 0; var oY = 0; var isDrag = false
        val dragL = View.OnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    mX = e.rawX; mY = e.rawY; oX = lp.x; oY = lp.y; isDrag = false; dragPanel = true; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - mX).toInt(); val dy = (e.rawY - mY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) isDrag = true
                    if (isDrag) {
                        val u3 = usable()
                        val ny = (oY + dy).coerceIn(u3[1], (u3[3] - dp(120)).coerceAtLeast(u3[1]))
                        // 往下拖空间不够就自动变矮（内容可滚），往上拖回去再恢复
                        lp.height = minOf(panelFullH, (u3[3] - ny - dp(8)).coerceAtLeast(dp(120)))
                        lp.y = ny
                        lp.x = (oX + dx).coerceIn(u3[0], (u3[2] - lp.width).coerceAtLeast(u3[0]))
                        safeUpdate(host, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragPanel = false
                    if (rotationPending) {
                        rotationPending = false
                        android.os.Handler(mainLooper).postDelayed({
                            clampBall()
                            if (expanded) showPanel()
                        }, 80L)
                    }
                    true
                }
                else -> true
            }
        }
        head.setOnTouchListener(dragL)
        title.setOnTouchListener(dragL)
    }

    // ---------------------------------------------------------------- 内嵌查询面板（不跳 App）
    private data class ToolLine(val title: String, val sub: String, val tag: String, val copy: String, val style: String? = null)

    private fun showToolbox(initialTab: Int) {
        dropHostLater()

        var tab = initialTab
        var edition = "bedrock"
        var doRefresh: () -> Unit = {}
        var updateVer: (Int) -> Unit = {}

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFA0B1514.toInt())
            }
        }

        // 标题 + 右上角 ×
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "我的世界工具箱　（按住这行可拖动，右下角 ◢ 可缩放）"
            setTextColor(0xFF80CBC4.toInt())
            textSize = 12f
            setPadding(0, dp(14), 0, dp(14))
        }
        head.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val resizeBtn = TextView(this).apply {
            text = "◢"
            setTextColor(0xFF4DD0C4.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnLongClickListener { true }
        }
        head.addView(resizeBtn)
        head.addView(TextView(this).apply {
            text = "‹"
            setTextColor(0xFFB0BEC5.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(8), dp(2))
            setOnClickListener { showPanel() }
        })
        head.addView(TextView(this).apply {
            text = "×"
            setTextColor(0xFFEF9A9A.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(2), dp(2))
            setOnClickListener { showBall() }
        })
        root.addView(head)

        // Tab 行
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabViews = ArrayList<TextView>()
        val names = listOf("物品", "效果", "指令", "粒子")
        names.forEachIndexed { i, n ->
            val tv = TextView(this).apply {
                text = n
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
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
        val verRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val verViews = ArrayList<TextView>()
        listOf("bedrock" to "基岩版", "all" to "全版本").forEach { (key, label) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 10f
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(4))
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

        // 搜索框（这是能真的打字的：窗口去掉了 FLAG_NOT_FOCUSABLE）
        val search = android.widget.EditText(this).apply {
            hint = "搜索中文名或英文 ID"
            setHintTextColor(0xFF607D8B.toInt())
            setTextColor(Color.WHITE)
            textSize = 12f
            setSingleLine()
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0x33FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, dp(4)) }
        }
        root.addView(search)

        val list = android.widget.ListView(this).apply {
            divider = null
            dividerHeight = 0
            setPadding(0, 0, 0, 0)
        }
        root.addView(list, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val adapter = object : android.widget.BaseAdapter() {
            var data: List<ToolLine> = emptyList()
            override fun getCount(): Int = data.size
            override fun getItem(position: Int): Any = data[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val row = data[position]
                val box = LinearLayout(this@FloatingService).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                }
                if (row.style != null) {
                    val pv = ParticleView(this@FloatingService, row.style)
                    box.addView(pv, LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                        rightMargin = dp(6)
                        topMargin = dp(2)
                        bottomMargin = dp(2)
                    })
                }
                val col = LinearLayout(this@FloatingService).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this@FloatingService).apply {
                    text = row.title
                    setTextColor(Color.WHITE)
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                col.addView(TextView(this@FloatingService).apply {
                    text = row.sub
                    setTextColor(0xFF9DB2AF.toInt())
                    textSize = 9.5f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = android.graphics.Typeface.MONOSPACE
                })
                if (row.tag.isNotBlank()) col.addView(TextView(this@FloatingService).apply {
                    text = row.tag
                    setTextColor(0xFF78909C.toInt())
                    textSize = 8.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                box.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val btn = TextView(this@FloatingService).apply {
                    text = "复制"
                    setTextColor(0xFF80CBC4.toInt())
                    textSize = 10f
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        setColor(0xFF1E3A38.toInt())
                    }
                }
                btn.setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("mc", row.copy))
                    toast("已复制：" + row.copy.take(36))
                }
                box.addView(btn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) })
                if (convertView is LinearLayout) {
                    // 复用旧行：直接重建内容（行数不大，稳妥优先）
                }
                return box
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val row = adapter.data[pos]
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("mc", row.copy))
            toast("已复制：" + row.copy.take(36))
        }

        fun build(q: String): List<ToolLine> {
            val s = q.trim().lowercase()
            return when (tab) {
                0 -> McData.items.filter {
                    s.isEmpty() || it.name.contains(s) || it.id.lowercase().contains(s) || it.group.contains(s)
                }.map { ToolLine(it.name, it.id, it.group, it.id) }
                1 -> McData.effects.filter {
                    s.isEmpty() || it.name.contains(s) || it.id.lowercase().contains(s)
                }.map {
                    ToolLine(
                        it.name + " / " + it.id,
                        "/effect give @s minecraft:" + it.id + " 30 1",
                        it.desc,
                        "/effect give @s minecraft:" + it.id + " 30 1"
                    )
                }
                3 -> McData.particles.filter {
                    s.isEmpty() || it.name.contains(s) || it.id.lowercase().contains(s) || it.group.contains(s, true)
                }.map {
                    ToolLine(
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
                }.map { ToolLine(it.title, it.syntax, it.note, it.syntax) }
            }
        }

        fun refresh() {
            adapter.data = build(search.text.toString())
            adapter.notifyDataSetChanged()
            list.setSelection(0)
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refresh() }
        })

        paintTabs(tabViews, tab)
        updateVer = { t -> verRow.visibility = if (t == 2) View.VISIBLE else View.GONE }
        updateVer(tab)
        doRefresh = { refresh() }
        doRefresh()

        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        val prefs = getSharedPreferences("so_float", MODE_PRIVATE)
        val defH = minOf(dp(430), (screenH * 0.72f).toInt())
        val defW = dp(300)
        val w0 = prefs.getInt("toolW", 0).takeIf { it > 0 }?.coerceIn(dp(220), screenW - dp(24)) ?: defW
        val h0 = prefs.getInt("toolH", 0).takeIf { it > 0 }?.coerceIn(dp(240), screenH - dp(24)) ?: defH
        // 外层容器：root 铺满，窗口尺寸完全由 lp.width / lp.height 控制
        val frame = FrameLayout(this)
        frame.addView(
            root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val lp = WindowManager.LayoutParams(
            w0, h0,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.CENTER
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        lp.x = 0
        lp.y = 0
        // 按住标题可以拖到屏幕任意位置（左右上下都行）
        var downX = 0f; var downY = 0f; var sx = 0; var sy = 0; var dragging = false
        titleTv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; sx = lp.x; sy = lp.y; dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) dragging = true
                    if (dragging) {
                        val sw = resources.displayMetrics.widthPixels
                        val sh = resources.displayMetrics.heightPixels
                        val maxX = ((sw - lp.width) / 2).coerceAtLeast(0)
                        val maxY = ((sh - lp.height) / 2).coerceAtLeast(0)
                        lp.x = (sx + dx).coerceIn(-maxX, maxX)
                        lp.y = (sy + dy).coerceIn(-maxY, maxY)
                        safeUpdate(frame, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) { /* 只是点了标题，不做事 */ }
                    true
                }
                else -> false
            }
        }

        // 按住 ⤢ 拖动 = 改窗口大小（左上角保持不动，向右下缩放），松手记住尺寸
        var rDownX = 0f; var rDownY = 0f; var rw = 0; var rh = 0; var resizing = false
        resizeBtn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    rDownX = e.rawX; rDownY = e.rawY; rw = lp.width; rh = lp.height
                    resizing = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val nw = (rw + (e.rawX - rDownX)).toInt().coerceIn(dp(220), screenW - dp(16))
                    val nh = (rh + (e.rawY - rDownY)).toInt().coerceIn(dp(240), screenH - dp(16))
                    if (nw != lp.width || nh != lp.height) {
                        // 居中定位下让左上角不跟着动
                        lp.x += (lp.width - nw) / 2
                        lp.y += (lp.height - nh) / 2
                        lp.width = nw
                        lp.height = nh
                        safeUpdate(frame, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    resizing = false
                    prefs.edit().putInt("toolW", lp.width).putInt("toolH", lp.height).apply()
                    true
                }
                else -> false
            }
        }

        host = frame
        runCatching { wm.addView(frame, lp) }
        raiseBall()

        // 默认不抢焦点：不影响你切应用、截图、返回手势。
        // 要点搜索框时才把窗口切成可聚焦，键盘才弹得出来。
        var focusable = false
        fun enableTyping() {
            if (focusable) return
            focusable = true
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            runCatching { wm.updateViewLayout(frame, lp) }
            search.requestFocus()
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        search.setOnClickListener { enableTyping() }
        search.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) enableTyping()
            false
        }
    }

    private fun paintTabs(views: List<TextView>, sel: Int) {
        views.forEachIndexed { i, tv ->
            tv.setTextColor(if (i == sel) 0xFF80CBC4.toInt() else 0xFF78909C.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (i == sel) 0xFF1E3A38.toInt() else 0x00000000)
            }
        }
    }

    private fun space() = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(6))
    }

    private fun pasteFromClipboard(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString() ?: return null
        val m = Regex("([A-Za-z0-9][A-Za-z0-9._-]*):(\\d{2,5})").find(text) ?: return null
        val h = m.groupValues[1]
        val p = m.groupValues[2]
        sp.edit().putString("host", h).putString("port", p).apply()
        return "$h:$p"
    }

    // ---------------------------------------------------------------- 工具
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun buildNotification(): android.app.Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "悬浮窗", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("结构导入悬浮窗")
            .setContentText("点悬浮球可识别剪贴板里的服务器地址")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "so_float"
        private const val NOTI_ID = 4402
    }
}
