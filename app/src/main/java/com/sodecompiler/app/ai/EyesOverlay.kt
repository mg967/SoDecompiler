package com.sodecompiler.app.ai

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 「AI 之眼」：一个常驻桌面的悬浮窗。
 *
 * - 可导入图片（png/jpg/webp）直接显示
 * - 可导入建模文件（.obj / .stl），用线框渲染，双指缩放、单指拖动旋转
 * - 顶部一行小工具：导入 / 缩放 / 复位 / 收起 / 关闭
 * - 底部一行状态：AI 当前在干什么（让 AI 与用户看到同一块屏幕上的东西）
 */
class EyesOverlay : Service() {

    companion object {
        var instance: EyesOverlay? = null
        /** AI 当前步骤文案，由 AiPanel / AgentEngine 写入，悬浮窗实时显示 */
        @Volatile var status: String = "待机"
    }

    private lateinit var wm: WindowManager
    private var root: FrameLayout? = null
    private var view: EyesView? = null
    private var hud: TextView? = null
    private var lp: WindowManager.LayoutParams? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        show()
    }

    override fun onDestroy() {
        instance = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        super.onDestroy()
    }

    private fun show() {
        val v = EyesView(this)
        view = v
        val box = FrameLayout(this)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#CC102027"))
            setPadding(6, 4, 6, 4)
        }
        fun btn(text: String, onClick: () -> Unit): TextView =
            TextView(this).apply {
                setText(text)
                setTextColor(Color.parseColor("#8FD3F4"))
                textSize = 12f
                setPadding(14, 6, 14, 6)
                setOnClickListener { onClick() }
                bar.addView(this)
            }

        btn("图片") { pick("image/*") }
        btn("模型") { pick("*/*") }
        btn("－") { v.zoomBy(0.78f) }
        btn("＋") { v.zoomBy(1.28f) }
        btn("复位") { v.resetView() }
        btn("关闭") { stopSelf() }

        hud = TextView(this).apply {
            setTextColor(Color.parseColor("#B2EBF2"))
            textSize = 10f
            setBackgroundColor(Color.parseColor("#99000000"))
            setPadding(8, 4, 8, 4)
            text = "AI 之眼 · ${status}"
        }

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hud)
        }

        box.addView(v, FrameLayout.LayoutParams(-1, -1))
        box.addView(bar, FrameLayout.LayoutParams(-2, -2).apply { gravity = Gravity.TOP })
        box.addView(bottom, FrameLayout.LayoutParams(-2, -2).apply { gravity = Gravity.BOTTOM })

        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        val p = WindowManager.LayoutParams(
            dp(200), dp(200), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(24); y = dp(120)
        }
        root = box
        lp = p
        runCatching { wm.addView(box, p) }.onFailure {
            Toast.makeText(this, "没有悬浮窗权限，请先在设置里允许「显示在其他应用上层」", Toast.LENGTH_LONG).show()
            stopSelf()
        }

        // 顶栏拖动整个窗口
        bar.setOnTouchListener(object : View.OnTouchListener {
            var dx = 0f; var dy = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX - p.x; dy = e.rawY - p.y }
                    MotionEvent.ACTION_MOVE -> {
                        p.x = (e.rawX - dx).toInt(); p.y = (e.rawY - dy).toInt()
                        runCatching { wm.updateViewLayout(box, p) }
                    }
                }
                return true
            }
        })

        ticker.start()
    }

    /** 每 500ms 刷新一次状态行，AI 走到哪一步用户都能看见 */
    private val ticker = object : Thread() {
        override fun run() {
            while (instance != null) {
                runCatching {
                    val t = status
                    if (hud?.text?.toString() != "AI 之眼 · $t") {
                        hud?.post { hud?.text = "AI 之眼 · $t" }
                    }
                }
                Thread.sleep(500)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pick(mime: String) {
        val i = Intent(this, EyesPickActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("mime", mime)
        }
        startActivity(i)
    }

    fun load(uri: Uri): String {
        val name = queryName(uri)
        val lower = name.lowercase()
        val res = when {
            lower.endsWith(".obj") || lower.endsWith(".stl") -> {
                val m = runCatching { ModelIO.fromUri(this, uri) }.getOrNull()
                if (m == null || m.tris.isEmpty()) "解析失败：$name" else {
                    view?.setModel(m, name)
                    "已载入模型 $name（${m.tris.size} 个三角形）"
                }
            }
            else -> {
                val bmp = runCatching {
                    contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
                if (bmp == null) "解析失败：$name" else {
                    view?.setImage(bmp)
                    "已载入图片 $name（${bmp.width}×${bmp.height}）"
                }
            }
        }
        return res
    }

    private fun queryName(uri: Uri): String {
        val p = runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        }.getOrNull()
        return p ?: uri.lastPathSegment ?: "未命名"
    }
}

/** 极简 3D：三角面表 + 包围盒，够用来看「这个模型长什么样」 */
class Model3D(val tris: List<FloatArray>, val name: String = "") {
    val minV = FloatArray(3) { Float.MAX_VALUE }
    val maxV = FloatArray(3) { -Float.MAX_VALUE }

    init {
        for (t in tris) {
            var i = 0
            while (i + 2 < t.size) {
                for (k in 0..2) {
                    val v = t[i + k]
                    if (v < minV[k]) minV[k] = v
                    if (v > maxV[k]) maxV[k] = v
                }
                i += 3
            }
        }
        if (tris.isEmpty()) { minV.fill(0f); maxV.fill(0f) }
    }
}

object ModelIO {
    fun fromUri(ctx: Context, uri: Uri): Model3D? {
        val name = uri.lastPathSegment ?: ""
        val lower = name.lowercase()
        return if (lower.endsWith(".obj")) {
            ctx.contentResolver.openInputStream(uri)?.use { parseObj(it.bufferedReader().readText()) }
        } else {
            ctx.contentResolver.openInputStream(uri)?.use { parseStl(it.readBytes()) }
        }
    }

    /** OBJ：只取 v 与 f，f 支持 v / v/vt / v//vn / v/vt/vn */
    fun parseObj(text: String): Model3D {
        val verts = ArrayList<FloatArray>()
        val tris = ArrayList<FloatArray>()
        for (line in text.lineSequence()) {
            val s = line.trim()
            if (s.startsWith("v ")) {
                val p = s.split(Regex("\\s+"))
                if (p.size >= 4) {
                    verts.add(floatArrayOf(p[1].toFloatOrNull() ?: 0f, p[2].toFloatOrNull() ?: 0f, p[3].toFloatOrNull() ?: 0f))
                }
            } else if (s.startsWith("f ")) {
                val idx = s.split(Regex("\\s+")).drop(1).mapNotNull { tok ->
                    val i = tok.substringBefore('/').toIntOrNull() ?: return@mapNotNull null
                    if (i < 0) verts.size + i else i - 1
                }
                // 扇形三角化
                for (k in 1 until idx.size - 1) {
                    val a = verts.getOrNull(idx[0]) ?: continue
                    val b = verts.getOrNull(idx[k]) ?: continue
                    val c = verts.getOrNull(idx[k + 1]) ?: continue
                    tris.add(floatArrayOf(a[0], a[1], a[2], b[0], b[1], b[2], c[0], c[1], c[2]))
                }
            }
        }
        return Model3D(tris)
    }

    /** STL：先试 ASCII，再按二进制 50 字节一格切 */
    fun parseStl(bytes: ByteArray): Model3D {
        val head = String(bytes, 0, minOf(bytes.size, 200), Charsets.US_ASCII)
        val tris = ArrayList<FloatArray>()
        if (head.trimStart().startsWith("solid") && head.contains("facet")) {
            val re = Regex("vertex\\s+([-\\d.eE+]+)\\s+([-\\d.eE+]+)\\s+([-\\d.eE+]+)")
            val vs = re.findAll(String(bytes, Charsets.ISO_8859_1)).map {
                floatArrayOf(it.groupValues[1].toFloat(), it.groupValues[2].toFloat(), it.groupValues[3].toFloat())
            }.toList()
            var i = 0
            while (i + 2 < vs.size) { tris.add(vs[i] + vs[i + 1] + vs[i + 2]); i += 3 }
        } else if (bytes.size > 84) {
            val n = java.nio.ByteBuffer.wrap(bytes, 80, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            val cap = minOf(n, (bytes.size - 84) / 50)
            val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (t in 0 until cap) {
                val off = 84 + t * 50 + 12
                val a = floatArrayOf(bb.getFloat(off), bb.getFloat(off + 4), bb.getFloat(off + 8))
                val b = floatArrayOf(bb.getFloat(off + 12), bb.getFloat(off + 16), bb.getFloat(off + 20))
                val c = floatArrayOf(bb.getFloat(off + 24), bb.getFloat(off + 28), bb.getFloat(off + 32))
                tris.add(a + b + c)
            }
        }
        return Model3D(tris)
    }
}

/** 画布：图片按缩放平移；模型按线框 + 旋转 */
class EyesView(ctx: Context) : View(ctx) {

    private var bmp: Bitmap? = null
    private var model: Model3D? = null
    private var label = ""

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var yaw = 35f
    private var pitch = 20f

    private val lineP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
        color = Color.parseColor("#66E0FF")
    }
    private val txtP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B2EBF2")
        textSize = 22f
    }
    private val frameP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.parseColor("#551DE9B6")
    }

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoom = (zoom * d.scaleFactor).coerceIn(0.15f, 12f)
            invalidate()
            return true
        }
    })

    private var lastX = 0f
    private var lastY = 0f

    init {
        setBackgroundColor(Color.parseColor("#66000000"))
    }

    fun setImage(b: Bitmap) {
        bmp = b; model = null; label = "图片"; resetView()
    }

    fun setModel(m: Model3D, name: String) {
        model = m; bmp = null; label = name; resetView()
    }

    fun zoomBy(f: Float) {
        zoom = (zoom * f).coerceIn(0.15f, 12f); invalidate()
    }

    fun resetView() {
        zoom = 1f; panX = 0f; panY = 0f; yaw = 35f; pitch = 20f; invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; parent?.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDet.isInProgress) {
                    val dx = e.x - lastX; val dy = e.y - lastY
                    if (model != null) {
                        yaw += dx * 0.5f
                        pitch = (pitch + dy * 0.5f).coerceIn(-89f, 89f)
                    } else {
                        panX += dx; panY += dy
                    }
                    lastX = e.x; lastY = e.y
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRect(2f, 2f, w - 2, h - 2, frameP)
        c.drawText(label.ifEmpty { "拖入图片或模型" }, 12f, h - 14f, txtP.apply { textSize = 20f })

        val b = bmp
        val m = model
        if (b != null) drawImage(c, b, w, h) else if (m != null) drawModel(c, m, w, h)
        else {
            txtP.textSize = 22f
            c.drawText("AI 之眼 · 空", 12f, 32f, txtP)
        }
    }

    private fun drawImage(c: Canvas, b: Bitmap, w: Float, h: Float) {
        val fit = minOf(w / b.width, h / b.height) * zoom
        c.save()
        c.translate(w / 2 + panX, h / 2 + panY)
        c.scale(fit, fit)
        c.drawBitmap(b, -b.width / 2f, -b.height / 2f, null)
        c.restore()
    }

    private fun drawModel(c: Canvas, m: Model3D, w: Float, h: Float) {
        val span = max(max(m.maxV[0] - m.minV[0], m.maxV[1] - m.minV[1]), m.maxV[2] - m.minV[2])
        if (span <= 0f) return
        val unit = (minOf(w, h) * 0.62f / span) * zoom
        val cx = (m.minV[0] + m.maxV[0]) / 2f
        val cy = (m.minV[1] + m.maxV[1]) / 2f
        val cz = (m.minV[2] + m.maxV[2]) / 2f
        val ry = Math.toRadians(yaw.toDouble()).toFloat()
        val rx = Math.toRadians(pitch.toDouble()).toFloat()
        val sy = sin(ry); val cyy = cos(ry)
        val sx = sin(rx); val cxx = cos(rx)

        fun project(x: Float, y: Float, z: Float): FloatArray {
            val dx = x - cx; val dy = y - cy; val dz = z - cz
            val x1 = dx * cyy + dz * sy
            val z1 = -dx * sy + dz * cyy
            val y1 = dy * cxx - z1 * sx
            return floatArrayOf(w / 2 + panX + x1 * unit, h / 2 + panY - y1 * unit)
        }

        for (t in m.tris) {
            val a = project(t[0], t[1], t[2])
            val b = project(t[3], t[4], t[5])
            val d = project(t[6], t[7], t[8])
            c.drawLine(a[0], a[1], b[0], b[1], lineP)
            c.drawLine(b[0], b[1], d[0], d[1], lineP)
            c.drawLine(d[0], d[1], a[0], a[1], lineP)
        }
    }
}

/** 透明的小 Activity：只负责把系统文件选择器的结果交给悬浮窗 */
class EyesPickActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val mime = intent.getStringExtra("mime") ?: "*/*"
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(i, 1001)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val msg = EyesOverlay.instance?.load(uri) ?: "悬浮窗没在运行"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    companion object {
        fun canOverlay(ctx: Context): Boolean =
            Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)
    }
}
