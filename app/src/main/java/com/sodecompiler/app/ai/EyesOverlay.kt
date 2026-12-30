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
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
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
    private var boxView: FrameLayout? = null
    private var web: WebView? = null
    /** Live2D 解出来的目录（缓存根），WebView 通过 sod.local/model/… 取文件 */
    private var l2dRoot: java.io.File? = null
    private var webReady = false
    private var pendingBase: String? = null
    private var pendingInfo: String = ""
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
        runCatching { web?.stopLoading(); web?.destroy() }
        web = null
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
        btn("－") { zoomTo(0.78f) }
        btn("＋") { zoomTo(1.28f) }
        btn("复位") { resetZoom() }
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

        boxView = box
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
            // ---- 打包目录 / zip：先找 Live2D，再找 obj / stl，最后按图片处理
            lower.endsWith(".zip") -> {
                val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                if (bytes == null) "读取失败：$name" else {
                    val l2d = runCatching { Live2DIO.fromZip(bytes) }.getOrNull()
                    if (l2d != null) {
                        // 先解包给 WebView 真渲染（Core + WebGL 画网格）；渲染不出来再退回纹理预览
                        val packed = runCatching { packLive2D(bytes) }.getOrNull()
                        if (packed != null && showLive2D(packed.second, name)) {
                            "已载入 Live2D 模型 $name，正在按网格渲染（${l2d.parts} 部件 / ${l2d.textures.size} 纹理）"
                        } else {
                            view?.setLive2D(l2d)
                            "已载入 Live2D 模型 $name（设备 WebGL 不可用，只能给纹理预览）"
                        }
                    } else {
                        val m = runCatching { ModelIO.fromZip(bytes) }.getOrNull()
                        if (m != null && m.tris.isNotEmpty()) {
                            view?.setModel(m, name)
                            "已载入模型 $name（${m.tris.size} 个三角形，来自 zip）"
                        } else {
                            val entries = runCatching { ZipEntries.list(bytes) }.getOrNull() ?: emptyList()
                            "这个 zip 里没找到 model3.json / obj / stl。里面有：" +
                                entries.take(6).joinToString("、") + "（共 ${entries.size} 个文件）"
                        }
                    }
                }
            }
            // ---- Live2D 配置：单独导入时纹理在同目录，读不到，只能给提示
            lower.endsWith(".model3.json") -> {
                val obj = runCatching {
                    contentResolver.openInputStream(uri)?.use { JSONObject(it.bufferedReader().readText()) }
                }.getOrNull()
                if (obj == null) "解析失败：$name（不是合法 JSON）" else {
                    val tex = obj.optJSONObject("FileReferences")?.optJSONArray("Textures")
                    val n = tex?.length() ?: 0
                    if (n == 0) "解析失败：$name（没有纹理引用）" else
                        "这个模型要 ${n} 张纹理，单独选 .model3.json 读不到旁边的文件——把整个模型目录压成 zip 再导入"
                }
            }
            lower.endsWith(".moc3") ->
                "moc3 是 Live2D 的网格二进制，必须配 model3.json 和纹理一起看：把整个模型目录压成 zip 再导入"
            lower.endsWith(".fbx") || lower.endsWith(".pmx") || lower.endsWith(".vrm") ||
                lower.endsWith(".blend") || lower.endsWith(".max") || lower.endsWith(".c4d") ->
                "暂不支持 ${name.substringAfterLast('.')}：先把模型导出成 .obj 或 .stl（或整个 Live2D 目录压成 zip）再导入"
            // ---- 标准三角网格
            lower.endsWith(".obj") || lower.endsWith(".stl") -> {
                val m = runCatching { ModelIO.fromUri(this, uri) }.getOrNull()
                if (m == null || m.tris.isEmpty()) "解析失败：$name（文件不是有效 OBJ/STL，或一个三角面都没有）" else {
                    hideWeb()
                    view?.setModel(m, name)
                    "已载入模型 $name（${m.tris.size} 个三角形）"
                }
            }
            // ---- 其余按图片
            else -> {
                val bmp = runCatching {
                    contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
                if (bmp == null) "解析失败：$name（既不是模型也不是能解码的图片，支持 obj/stl/zip/图片）" else {
                    hideWeb()
                    view?.setImage(bmp)
                    "已载入图片 $name（${bmp.width}×${bmp.height}）"
                }
            }
        }
        return res
    }

    // ---------------------------------------------------------------- Live2D 真渲染
    /** zip 解到一个独立目录，返回 (目录, model3.json 的相对目录) */
    private fun packLive2D(bytes: ByteArray): Pair<java.io.File, String>? {
        val dir = java.io.File(cacheDir, "l2d/" + System.currentTimeMillis())
        if (!dir.exists() && !dir.mkdirs()) return null
        var modelRel: String? = null
        var zis: ZipInputStream? = null
        try {
            zis = ZipInputStream(bytes.inputStream())
            while (true) {
                val e = zis.nextEntry ?: break
                if (e.isDirectory) continue
                val rel = e.name.replace('\\', '/')
                if (rel.contains("__MACOSX") || rel.startsWith("/")) continue
                val target = java.io.File(dir, rel)
                if (!target.canonicalPath.startsWith(dir.canonicalPath + java.io.File.separator)) continue
                target.parentFile?.mkdirs()
                val out = java.io.FileOutputStream(target)
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = zis.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 48L * 1024 * 1024) break
                    out.write(buf, 0, n)
                }
                out.close()
                if (rel.endsWith(".model3.json") && !rel.contains("__MACOSX")) modelRel = rel
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { zis?.close() }
        }
        val model = modelRel ?: return null
        val modelDirRel = model.substringBeforeLast('/', "")
        // 把 model3.json 复制成 model.json，WebView 只需认一个固定文件名
        runCatching {
            val src = java.io.File(dir, model)
            val dst = java.io.File(src.parentFile, "model.json")
            if (src.canonicalPath != dst.canonicalPath) src.copyTo(dst, overwrite = true)
        }
        l2dRoot?.let { old -> runCatching { old.deleteRecursively() } }
        l2dRoot = dir
        return dir to modelDirRel
    }

    /** 让 WebView 加载 /model/<sub>/model.json */
    private fun showLive2D(modelDirRel: String, name: String): Boolean {
        val w = ensureWeb() ?: return false
        view?.visibility = View.GONE
        w.visibility = View.VISIBLE
        val base = if (modelDirRel.isEmpty()) "model" else "model/" + modelDirRel
        pendingBase = base
        pendingInfo = name
        if (webReady) pushModel()
        return true
    }

    private fun pushModel() {
        val w = web ?: return
        val base = pendingBase ?: return
        val info = pendingInfo.replace("\"", "").replace("'", "")
        w.evaluateJavascript("sodLoadModel('$base','$info')", null)
    }

    private fun ensureWeb(): WebView? {
        web?.let { return it }
        val box = boxView ?: return null
        val w = WebView(this)
        w.setBackgroundColor(Color.TRANSPARENT)
        w.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        w.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        w.setInitialScale(100)
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView?, req: WebResourceRequest?): WebResourceResponse? {
                val url = req?.url ?: return null
                if (url.host != "sod.local") return null
                val path = url.path?.trimStart('/') ?: return null
                return when {
                    path == "render.html" -> asset("render.html", "text/html")
                    path == "render.js" -> asset("render.js", "application/javascript")
                    path == "core.js" -> asset("core.js", "application/javascript")
                    path.startsWith("model/") -> serveModelFile(path.removePrefix("model/"))
                    else -> null
                }
            }

            override fun onPageFinished(v: WebView?, url: String?) {
                webReady = true
                if (pendingBase != null) pushModel()
            }
        }
        box.addView(w, FrameLayout.LayoutParams(-1, -1))
        w.visibility = View.GONE
        web = w
        webReady = false
        w.loadUrl("https://sod.local/render.html")
        return w
    }

    private fun asset(name: String, mime: String): WebResourceResponse? {
        val bytes = runCatching { assets.open("live2d/$name").use { it.readBytes() } }.getOrNull() ?: return null
        return WebResourceResponse(mime, "UTF-8", java.io.ByteArrayInputStream(bytes))
    }

    private fun serveModelFile(relEncoded: String): WebResourceResponse? {
        val rel = runCatching { java.net.URLDecoder.decode(relEncoded, "UTF-8") }.getOrDefault(relEncoded)
        val root = l2dRoot ?: return null
        val f = java.io.File(root, rel)
        if (!f.exists() || !f.isFile) return null
        if (!f.canonicalPath.startsWith(root.canonicalPath + java.io.File.separator)) return null
        val mime = when {
            rel.endsWith(".json", true) -> "application/json"
            rel.endsWith(".png", true) -> "image/png"
            rel.endsWith(".jpg", true) || rel.endsWith(".jpeg", true) -> "image/jpeg"
            rel.endsWith(".webp", true) -> "image/webp"
            rel.endsWith(".moc3", true) -> "application/octet-stream"
            else -> "application/octet-stream"
        }
        return WebResourceResponse(mime, null, java.io.FileInputStream(f))
    }

    private fun hideWeb() {
        web?.visibility = View.GONE
        view?.visibility = View.VISIBLE
    }

    private fun zoomTo(f: Float) {
        if (web?.visibility == View.VISIBLE) {
            web?.evaluateJavascript("sodZoom($f)", null)
        } else view?.zoomBy(f)
    }

    private fun resetZoom() {
        if (web?.visibility == View.VISIBLE) {
            web?.evaluateJavascript("sodReset()", null)
        } else view?.resetView()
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

    /** zip 里翻一个 obj / stl 出来解析（模型目录常被打包传入） */
    fun fromZip(bytes: ByteArray): Model3D? {
        for ((n, b) in ZipEntries.read(bytes)) {
            val l = n.lowercase()
            val m = runCatching {
                if (l.endsWith(".obj")) parseObj(String(b, Charsets.UTF_8))
                else if (l.endsWith(".stl")) parseStl(b)
                else null
            }.getOrNull()
            if (m != null && m.tris.isNotEmpty()) return m
        }
        return null
    }
}

/** zip 只解内存，路径统一成正斜杠、小写键用于匹配 */
object ZipEntries {
    fun read(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        var zis: ZipInputStream? = null
        try {
            zis = ZipInputStream(bytes.inputStream())
            while (true) {
                val e = zis.nextEntry ?: break
                if (e.isDirectory) continue
                val buf = ByteArrayOutputStream()
                val tmp = ByteArray(8192)
                while (true) {
                    val n = zis.read(tmp)
                    if (n <= 0) break
                    buf.write(tmp, 0, n)
                    if (buf.size() > 24 * 1024 * 1024) break // 单个文件最多 24MB，别把内存吃光
                }
                out.add(e.name.replace('\\', '/') to buf.toByteArray())
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { zis?.close() }
        }
        return out
    }

    fun list(bytes: ByteArray): List<String> =
        read(bytes).map { it.first }.filter { !it.contains("__MACOSX") }.take(30)
}

/**
 * Live2D Cubism 3/4 模型预览。
 * 真渲染需要 Cubism SDK 的原生 moc3 解码器，APK 里不带；这里做能落地的部分：
 * 解析 model3.json / cdi3.json，取全部纹理拼成一张预览图，并汇总模型结构信息。
 */
class Live2DPreview(
    val name: String,
    val textures: List<Bitmap>,
    val canvasW: Int,
    val canvasH: Int,
    val parts: Int,
    val paramGroups: Int,
    val motions: Int,
    val expressions: Int,
    val physics: Boolean,
    val mocVersion: Int
) {
    /** 把多张纹理按格子拼成一张，省得只看到第一张 */
    fun atlas(): Bitmap {
        val n = textures.size
        if (n == 0) return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        if (n == 1) return textures[0]
        val cols = if (n <= 4) 2 else 3
        val rows = (n + cols - 1) / cols
        val cell = 512
        val out = Bitmap.createBitmap(cols * cell, rows * cell, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.parseColor("#FF14181C"))
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.parseColor("#FF262F35")
        for (i in 0 until cols * rows) {
            val cx = (i % cols) * cell
            val cy = (i / cols) * cell
            c.drawRect(cx.toFloat() + 2, cy.toFloat() + 2, cx + cell - 2f, cy + cell - 2f, p)
        }
        for (i in 0 until n) {
            val b = textures[i]
            val cx = (i % cols) * cell
            val cy = (i / cols) * cell
            val s = minOf((cell - 12f) / b.width, (cell - 12f) / b.height)
            val dw = b.width * s
            val dh = b.height * s
            val dx = cx + (cell - dw) / 2f
            val dy = cy + (cell - dh) / 2f
            c.drawBitmap(b, null, android.graphics.RectF(dx, dy, dx + dw, dy + dh), null)
        }
        return out
    }

    fun summary(): String =
        "Live2D · 纹理${textures.size} · 部件$parts · 参数组$paramGroups · 动作$motions · 表情$expressions" +
            (if (physics) " · 物理" else "") + (if (mocVersion > 0) " · moc$mocVersion" else "")
}

object Live2DIO {
    /** 从 zip 里认 Live2D 模型：找 *.model3.json（优先 xxx.model3.json，其次任意） */
    fun fromZip(bytes: ByteArray): Live2DPreview? {
        val entries = ZipEntries.read(bytes)
        if (entries.isEmpty()) return null
        val byLower = HashMap<String, ByteArray>()
        for ((n, b) in entries) byLower[n.lowercase()] = b

        val modelKey = byLower.keys.firstOrNull { it.endsWith(".model3.json") && !it.contains("__macosx") }
            ?: return null
        val modelBytes = byLower[modelKey] ?: return null
        val root = modelKey.substringBeforeLast('/', "")
        val json = runCatching { JSONObject(String(modelBytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        val fr = json.optJSONObject("FileReferences") ?: JSONObject()

        fun resolve(rel: String): String? {
            val clean = rel.replace('\\', '/').removePrefix("./")
            val candidates = listOf(
                if (root.isEmpty()) clean else "$root/$clean",
                clean.substringAfterLast('/'),
            )
            for (c in candidates) {
                val k = c.lowercase()
                if (byLower.containsKey(k)) return k
            }
            // 退化：按文件名尾匹配
            val tail = clean.substringAfterLast('/').lowercase()
            return byLower.keys.firstOrNull { it.endsWith("/$tail") || it == tail }
        }

        // 纹理
        val texArr = fr.optJSONArray("Textures")
        val bmps = ArrayList<Bitmap>()
        var cw = 0
        var ch = 0
        if (texArr != null) {
            for (i in 0 until texArr.length()) {
                val rel = texArr.optString(i, "")
                if (rel.isEmpty()) continue
                val key = resolve(rel) ?: continue
                val data = byLower[key] ?: continue
                val b = runCatching { BitmapFactory.decodeByteArray(data, 0, data.size) }.getOrNull() ?: continue
                bmps.add(b)
                if (b.width > cw) cw = b.width
                if (b.height > ch) ch = b.height
            }
        }
        if (bmps.isEmpty()) return null // 一张纹理都没有就不是能预览的模型

        // 动作
        var motions = 0
        val mo = json.optJSONObject("Motions")
        if (mo != null) {
            val it2 = mo.keys()
            while (it2.hasNext()) {
                val arr = mo.optJSONArray(it2.next())
                motions += arr?.length() ?: 0
            }
        }

        // cdi3.json：部件 / 参数组
        var parts = 0
        var groups = 0
        runCatching {
            val cdiKey = (fr.optString("DisplayInfo", "").let { if (it.isNotEmpty()) resolve(it) else null })
                ?: byLower.keys.firstOrNull { it.endsWith(".cdi3.json") }
            if (cdiKey != null) {
                val cdi = JSONObject(String(byLower[cdiKey] ?: ByteArray(0), Charsets.UTF_8))
                parts = cdi.optJSONArray("Parts")?.length() ?: 0
                groups = cdi.optJSONArray("ParameterGroups")?.length() ?: 0
            }
        }

        // 表情
        var exprs = 0
        runCatching {
            val exp = fr.optJSONArray("Expressions")
            if (exp != null) exprs = exp.length()
        }

        val physics = fr.optString("Physics", "").isNotEmpty()

        // moc3 版本号：头部前 4 字节 "MOC3"，版本在 4..7 字节附近，取不到就算了
        var mocVer = 0
        runCatching {
            val mocKey = fr.optString("Moc", "").let { if (it.isNotEmpty()) resolve(it) else null }
                ?: byLower.keys.firstOrNull { it.endsWith(".moc3") }
            if (mocKey != null) {
                val mb = byLower[mocKey] ?: ByteArray(0)
                if (mb.size > 8) mocVer = mb[4].toInt() and 0xFF
            }
        }

        val name = modelKey.substringAfterLast('/').removeSuffix(".model3.json")
        return Live2DPreview(name, bmps, cw, ch, parts, groups, motions, exprs, physics, mocVer)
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

    /** Live2D：用纹理拼图预览，缺 moc3 解码器时这是能看到的最真实的东西 */
    fun setLive2D(p: Live2DPreview) {
        model = null
        bmp = p.atlas()
        label = p.summary()
        resetView()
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
