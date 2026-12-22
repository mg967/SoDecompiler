package com.sodecompiler.app.structure

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.sodecompiler.app.world.SaveInject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private val ACC = Color(0xFF4DD0C4)
private val DIM = Color(0xFF6F858E)
private val PANEL = Color(0xFF11171B)

private class Geo {
    var s = 1f
    var ox = 0f
    var oy = 0f
    /** 自适应算出来的基准缩放，最终 s = base × zoom */
    var base = 1f
    var cx = 0f
    var cy = 0f
    var cz = 0f
    var zoom = 1f
    var panX = 0f
    var panY = 0f
    // 自由视角（360° 环绕）
    var yaw = 45f
    var pitch = 32f
    var cyaw = 1f
    var syaw = 0f
    var cp = 1f
    var sp = 0f
    var w = 1f
    var h = 1f

    /** 放大到"一个方块几乎占满短边"时的上限 */
    fun maxZoom(): Float = ((min(w, h) * 0.96f) / base).coerceAtLeast(6f)

    fun resetView() {
        zoom = 1f; panX = 0f; panY = 0f
    }
}

private object Iso {
    const val K = 0.866f
    private const val DEG = 0.017453292f

    /** 通用相机投影：绕 Y 轴 yaw 旋转 + pitch 俯仰，正交投影 */
    fun proj(x: Float, y: Float, z: Float, g: Geo): Offset {
        val dx = x - g.cx
        val dy = y - g.cy
        val dz = z - g.cz
        val rx = dx * g.cyaw + dz * g.syaw
        val rz = -dx * g.syaw + dz * g.cyaw
        return Offset(
            g.ox + rx * g.s,
            g.oy + (rz * g.sp - dy * g.cp) * g.s
        )
    }

    /** 点到相机的距离（越大越近，用于排序） */
    fun depth(x: Float, y: Float, z: Float, g: Geo): Float {
        val dx = x - g.cx
        val dy = y - g.cy
        val dz = z - g.cz
        val rz = -dx * g.syaw + dz * g.cyaw
        return rz * g.cp + dy * g.sp
    }

    /** 面法线朝相机的程度，>0 表示这个面看得见，1 表示正对 */
    fun look(nx: Int, ny: Int, nz: Int, g: Geo): Float {
        val rz = -nx * g.syaw + nz * g.cyaw
        return rz * g.cp + ny * g.sp
    }

    /** 只算基准缩放和中心，不写 ox/oy —— 缩放要绕屏幕中心做 */
    fun fit(blocks: List<BedrockCmd.Cmd>, w: Float, h: Float, g: Geo) {
        if (blocks.isEmpty() || w <= 1f || h <= 1f) return
        val minX = blocks.minOf { it.x }.toFloat()
        val maxX = blocks.maxOf { it.x + 1 }.toFloat()
        val minY = blocks.minOf { it.y }.toFloat()
        val maxY = blocks.maxOf { it.y + 1 }.toFloat()
        val minZ = blocks.minOf { it.z }.toFloat()
        val maxZ = blocks.maxOf { it.z + 1 }.toFloat()
        val spanX = (maxX - minX).coerceAtLeast(1f)
        val spanY = (maxY - minY).coerceAtLeast(1f)
        val spanZ = (maxZ - minZ).coerceAtLeast(1f)
        // 任意角度旋转都不出界，用对角线当外接尺寸
        val diag = kotlin.math.sqrt(spanX * spanX + spanY * spanY + spanZ * spanZ)
        g.base = (min(w, h) * 0.88f / (diag * 1.02f)).coerceIn(2f, 400f)
        g.cx = (minX + maxX) / 2f
        g.cy = (minY + maxY) / 2f
        g.cz = (minZ + maxZ) / 2f
    }

    /** 按 zoom / pan / yaw / pitch 摆好最终缩放与原点 */
    fun applyView(w: Float, h: Float, g: Geo) {
        g.cyaw = kotlin.math.cos(g.yaw * DEG)
        g.syaw = kotlin.math.sin(g.yaw * DEG)
        g.cp = kotlin.math.cos(g.pitch * DEG)
        g.sp = kotlin.math.sin(g.pitch * DEG)
        g.w = w
        g.h = h
        g.s = (g.base * g.zoom).coerceIn(0.5f, 12000f)
        // 中心对准屏幕中心，pan 只是平移
        g.ox = w / 2f + g.panX
        g.oy = h / 2f + g.panY
    }
}

/** 原版命令方块贴图（assets/cmd 下的 16×16 真实素材） */
private class Skin(val front: android.graphics.Bitmap?, val side: android.graphics.Bitmap?)

private class SkinLoader(private val ctx: android.content.Context) {
    private val map = HashMap<String, Skin>()

    private fun bmp(name: String): android.graphics.Bitmap? = runCatching {
        ctx.assets.open("cmd/$name").use { android.graphics.BitmapFactory.decodeStream(it) }
    }.getOrNull()

    fun get(mode: Int, cond: Boolean): Skin {
        val k = mode.toString() + cond
        return map.getOrPut(k) {
            val tp = when (mode) { 1 -> "rep"; 2 -> "chn"; else -> "imp" }
            Skin(
                bmp(if (cond) "c_" + tp + "_cond.png" else "c_" + tp + "_front.png"),
                bmp("c_" + tp + "_side.png")
            )
        }
    }

    fun preload() {
        for (m in 0..2) { get(m, false); get(m, true) }
    }
}

/** 立方体 8 个角投影后的凸包，用于任意角度下的命中判定 */
private fun hullOf(b: BedrockCmd.Cmd, g: Geo): List<Offset> {
    val x = b.x.toFloat()
    val y = b.y.toFloat()
    val z = b.z.toFloat()
    val pts = ArrayList<Offset>(8)
    for (ix in 0..1) for (iy in 0..1) for (iz in 0..1) {
        pts.add(Iso.proj(x + ix, y + iy, z + iz, g))
    }
    return convexHull(pts)
}

private fun crossOf(a: Offset, b: Offset, c: Offset): Float =
    (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)

private fun convexHull(src: List<Offset>): List<Offset> {
    if (src.size < 3) return src
    val p = src.sortedWith(compareBy({ it.x }, { it.y }))
    val hull = ArrayList<Offset>(p.size * 2)
    for (i in p.indices) {
        while (hull.size >= 2 && crossOf(hull[hull.size - 2], hull[hull.size - 1], p[i]) <= 0f) {
            hull.removeAt(hull.size - 1)
        }
        hull.add(p[i])
    }
    val lower = hull.size + 1
    for (i in p.size - 2 downTo 0) {
        while (hull.size >= lower && crossOf(hull[hull.size - 2], hull[hull.size - 1], p[i]) <= 0f) {
            hull.removeAt(hull.size - 1)
        }
        hull.add(p[i])
    }
    if (hull.size <= 1) return src
    return hull.subList(0, hull.size - 1)
}

private fun inPoly(px: Float, py: Float, pts: List<Offset>): Boolean {
    if (pts.size < 3) return false
    var inside = false
    var j = pts.size - 1
    for (i in pts.indices) {
        val xi = pts[i].x; val yi = pts[i].y
        val xj = pts[j].x; val yj = pts[j].y
        if ((yi > py) != (yj > py) && px < (xj - xi) * (py - yi) / (yj - yi) + xi) inside = !inside
        j = i
    }
    return inside
}

private fun shade(c: Int, f: Float): Color {
    val a = Color(c)
    return Color(
        (a.red * f).coerceIn(0f, 1f),
        (a.green * f).coerceIn(0f, 1f),
        (a.blue * f).coerceIn(0f, 1f),
        1f
    )
}

private fun mulOf(base: Int, f: Float): Int {
    // 只压亮度，不染色：先前的实现把底色调进了贴图，绿色方块会被越涂越绿
    val v = (f.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    return android.graphics.Color.rgb(v, v, v)
}

/** 贴图源四角：整张 16×16 按 左上→右上→右下→左下 对应到面的四个角 */
private val TEX_SRC = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f)

/** 把 16×16 贴图用一个仿射矩阵贴到四边形上，mul 控制亮度 */
private fun drawFace(
    canvas: android.graphics.Canvas,
    bmp: android.graphics.Bitmap?,
    paint: android.graphics.Paint,
    src: FloatArray,
    pts: List<Offset>,
    mul: Int
) {
    if (bmp == null || pts.size < 4) return
    val dst = floatArrayOf(
        pts[0].x, pts[0].y,
        pts[1].x, pts[1].y,
        pts[2].x, pts[2].y,
        pts[3].x, pts[3].y
    )
    val m = android.graphics.Matrix()
    m.setPolyToPoly(src, 0, dst, 0, 4)
    paint.colorFilter = android.graphics.LightingColorFilter(mul, 0)
    canvas.drawBitmap(bmp, m, paint)
}

/** 正立贴图：图案永远正着画在面中心，不跟着视角/方块旋转歪掉 */
private fun drawFaceUprightLegacy(
    canvas: android.graphics.Canvas,
    bmp: android.graphics.Bitmap?,
    paint: android.graphics.Paint,
    pts: List<Offset>,
    mul: Int
) {
    if (bmp == null || pts.size < 4) return
    var cx = 0f
    var cy = 0f
    for (p in pts) { cx += p.x; cy += p.y }
    cx /= pts.size
    cy /= pts.size
    val w = ((pts[1] - pts[0]).getDistance() + (pts[2] - pts[3]).getDistance()) / 2f
    val h = ((pts[3] - pts[0]).getDistance() + (pts[2] - pts[1]).getDistance()) / 2f
    val s = kotlin.math.min(w, h)
    if (s < 1f) return
    val dst = android.graphics.RectF(cx - s / 2f, cy - s / 2f, cx + s / 2f, cy + s / 2f)
    paint.colorFilter = android.graphics.LightingColorFilter(mul, 0)
    canvas.drawBitmap(bmp, null, dst, paint)
}

/** 把四边形四个角按屏幕位置排成 左上/右上/右下/左下，贴图才不会歪或翻 */
private fun uprightQuad(pts: List<Offset>): List<Offset> {
    if (pts.size < 4) return pts
    val tl = pts.minByOrNull { it.x + it.y } ?: return pts
    val br = pts.maxByOrNull { it.x + it.y } ?: return pts
    val tr = pts.maxByOrNull { it.x - it.y } ?: return pts
    val bl = pts.minByOrNull { it.x - it.y } ?: return pts
    if (tl == br || tl == tr || tl == bl || br == tr || br == bl || tr == bl) return pts
    return listOf(tl, tr, br, bl)
}

private fun quad(a: Offset, b: Offset, c: Offset, d: Offset): Path {
    val p = Path()
    p.moveTo(a.x, a.y)
    p.lineTo(b.x, b.y)
    p.lineTo(c.x, c.y)
    p.lineTo(d.x, d.y)
    p.close()
    return p
}

/** 一个可见面：四个角、法线、深度、亮度、所属方块 */
private class Face(
    val pts: List<Offset>,
    val nx: Int,
    val ny: Int,
    val nz: Int,
    val depth: Float,
    val look: Float,
    val cmd: BedrockCmd.Cmd
)

/** 六面体里朝向相机的那些面（背面剔除，最多 3 个） */
private fun facesOf(b: BedrockCmd.Cmd, g: Geo): List<Face> {
    val x = b.x.toFloat()
    val y = b.y.toFloat()
    val z = b.z.toFloat()
    val out = ArrayList<Face>(3)
    fun add(nx: Int, ny: Int, nz: Int, p0: FloatArray, p1: FloatArray, p2: FloatArray, p3: FloatArray) {
        val look = Iso.look(nx, ny, nz, g)
        if (look <= 0.02f) return
        val depth = Iso.depth(x + (p0[0] + p2[0]) / 2f, y + (p0[1] + p2[1]) / 2f, z + (p0[2] + p2[2]) / 2f, g)
        out.add(
            Face(
                listOf(
                    Iso.proj(x + p0[0], y + p0[1], z + p0[2], g),
                    Iso.proj(x + p1[0], y + p1[1], z + p1[2], g),
                    Iso.proj(x + p2[0], y + p2[1], z + p2[2], g),
                    Iso.proj(x + p3[0], y + p3[1], z + p3[2], g)
                ),
                nx, ny, nz, depth, look, b
            )
        )
    }
    // 顶面
    add(0, 1, 0, floatArrayOf(0f, 1f, 0f), floatArrayOf(1f, 1f, 0f), floatArrayOf(1f, 1f, 1f), floatArrayOf(0f, 1f, 1f))
    // 底面
    add(0, -1, 0, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 1f), floatArrayOf(1f, 0f, 1f), floatArrayOf(1f, 0f, 0f))
    // +X
    add(1, 0, 0, floatArrayOf(1f, 0f, 0f), floatArrayOf(1f, 1f, 0f), floatArrayOf(1f, 1f, 1f), floatArrayOf(1f, 0f, 1f))
    // -X
    add(-1, 0, 0, floatArrayOf(0f, 0f, 1f), floatArrayOf(0f, 1f, 1f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 0f))
    // +Z
    add(0, 0, 1, floatArrayOf(0f, 0f, 1f), floatArrayOf(1f, 0f, 1f), floatArrayOf(1f, 1f, 1f), floatArrayOf(0f, 1f, 1f))
    // -Z
    add(0, 0, -1, floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(1f, 1f, 0f))
    return out
}

/**
 * 3D 命令方块画布。
 * 未选中时单指拖动 = 360° 转视角，双指 = 缩放（上限可放到单个方块铺满屏幕）；
 * 点一下选中，选中后单指拖动 = 沿地面移动方块，长按 = 弹出朝向与位置按钮。
 */
@Composable
private fun CmdCanvas(
    blocks: List<BedrockCmd.Cmd>,
    sel: Int?,
    onSelect: (Int?) -> Unit,
    onMove: (Int, Int, Int) -> Unit,
    onFacing: (Int, Int) -> Unit,
    onLift: (Int, Int) -> Unit,
    onSetPos: (Int, Int, Int, Int) -> Unit,
    showGhost: Boolean = true,
    showGizmo: Boolean = true,
    modifier: Modifier = Modifier,
    resetKey: Int = 0
) {
    val geo = remember { Geo() }
    val curBlocks = rememberUpdatedState(blocks)
    val curSel = rememberUpdatedState(sel)
    val ctx = LocalContext.current
    val skins = remember { SkinLoader(ctx) }
    val texPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            isFilterBitmap = false   // 16×16 像素图，放大保持锐利，不做平滑
        }
    }
    val srcPts = remember { floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { skins.preload() }
    }
    var viewZoom by remember { androidx.compose.runtime.mutableStateOf(1f) }
    var viewYaw by remember { androidx.compose.runtime.mutableStateOf(45f) }
    var viewPitch by remember { androidx.compose.runtime.mutableStateOf(32f) }
    var spinId by remember { androidx.compose.runtime.mutableStateOf<Int?>(null) }
    var spinAt by remember { androidx.compose.runtime.mutableStateOf(Offset.Unspecified) }
    var winOff by remember { androidx.compose.runtime.mutableStateOf(Offset.Zero) }
    var lastDragT by remember { androidx.compose.runtime.mutableStateOf(0L) }
    androidx.compose.runtime.LaunchedEffect(resetKey) {
        if (resetKey > 0) { viewZoom = 1f; viewYaw = 45f; viewPitch = 32f; spinId = null }
    }
    val labelSize = with(LocalDensity.current) { 9.sp.toPx() }
    val smallSize = with(LocalDensity.current) { 8.sp.toPx() }
    val paint = remember(labelSize) {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = labelSize
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }
    val paintSmall = remember(smallSize) {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = smallSize
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }

    fun hitAt(p: Offset): Int? {
        val bs = curBlocks.value
        var best: Int? = null
        var bestD = -Float.MAX_VALUE
        for (b in bs) {
            if (!inPoly(p.x, p.y, hullOf(b, geo))) continue
            val d = Iso.depth(b.x.toFloat() + 0.5f, b.y.toFloat() + 0.5f, b.z.toFloat() + 0.5f, geo)
            if (d > bestD) { bestD = d; best = b.id }
        }
        return best
    }

    Box(
        modifier
            .background(Color(0xFF080C0F), RoundedCornerShape(8.dp))
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { p ->
                        spinId = null
                        // 刚拖过方块就别当成空白点击，免得拖完把侧边栏关掉
                        if (System.currentTimeMillis() - lastDragT < 400) return@detectTapGestures
                        onSelect(hitAt(p))
                    },
                    onLongPress = { p ->
                        val id = hitAt(p)
                        if (id != null) {
                            onSelect(id)
                            spinId = id
                            spinAt = p
                            winOff = Offset.Zero
                        }
                    }
                )
            }
            .pointerInput(Unit) {
                var axisIdx = -1
                var acc = 0f
                var lastT = 0L
                detectTransformGestures { _, pan, zoom, _ ->
                    if (abs(zoom - 1f) > 0.05f) {
                        // 双指：往上分开=放大，往中间靠=缩小，最大放到单个方块铺满
                        viewZoom = (viewZoom * zoom).coerceIn(0.12f, geo.maxZoom())
                        axisIdx = -1
                        acc = 0f
                        return@detectTransformGestures
                    }
                    val id = curSel.value
                    if (id == null) {
                        // 没选中：单指拖动 = 360° 转视角
                        viewYaw += pan.x * 0.45f
                        viewPitch = (viewPitch - pan.y * 0.32f).coerceIn(-80f, 80f)
                        return@detectTransformGestures
                    }
                    // 选中：沿 X / Y / Z 三根轴里最接近手的那根走（含上下），一次手势锁一根轴
                    val now = System.currentTimeMillis()
                    if (now - lastT > 260) { axisIdx = -1; acc = 0f }
                    lastT = now
                    val b = curBlocks.value.firstOrNull { it.id == id } ?: return@detectTransformGestures
                    lastDragT = System.currentTimeMillis()
                    val bx = b.x.toFloat() + 0.5f
                    val by = b.y.toFloat() + 0.5f
                    val bz = b.z.toFloat() + 0.5f
                    val o = Iso.proj(bx, by, bz, geo)
                    val ux = Iso.proj(bx + 1f, by, bz, geo) - o
                    val uy = Iso.proj(bx, by + 1f, bz, geo) - o
                    val uz = Iso.proj(bx, by, bz + 1f, geo) - o
                    if (axisIdx < 0) {
                        val kx = abs(pan.x * ux.x + pan.y * ux.y) / kotlin.math.max(1f, ux.getDistance())
                        val ky = abs(pan.x * uy.x + pan.y * uy.y) / kotlin.math.max(1f, uy.getDistance())
                        val kz = abs(pan.x * uz.x + pan.y * uz.y) / kotlin.math.max(1f, uz.getDistance())
                        axisIdx = when {
                            kx >= ky && kx >= kz -> 0
                            ky >= kz -> 1
                            else -> 2
                        }
                    }
                    val u = when (axisIdx) { 0 -> ux; 1 -> uy; else -> uz }
                    val l2 = u.x * u.x + u.y * u.y
                    if (l2 < 1f) return@detectTransformGestures
                    acc += (pan.x * u.x + pan.y * u.y) / l2
                    if (abs(acc) >= 1f) {
                        val st = if (acc >= 1f) 1 else -1
                        // 有别的方块挡着就顶住不动，必须顺着空位绕过去
                        val tx = if (axisIdx == 0) b.x + st else b.x
                        val ty = if (axisIdx == 1) b.y + st else b.y
                        val tz = if (axisIdx == 2) b.z + st else b.z
                        val occupied = curBlocks.value.any { it.id != id && it.x == tx && it.y == ty && it.z == tz }
                        if (occupied) {
                            acc = 0f
                            return@detectTransformGestures
                        }
                        acc -= st
                        when (axisIdx) {
                            0 -> onMove(id, st, 0)
                            1 -> onLift(id, st)
                            else -> onMove(id, 0, st)
                        }
                    }
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            geo.zoom = viewZoom
            geo.yaw = viewYaw
            geo.pitch = viewPitch
            Iso.fit(curBlocks.value, size.width, size.height, geo)
            Iso.applyView(size.width, size.height, geo)

            val bs = curBlocks.value

            // 所有可见面统一按深度排序：远的先画，近的盖住
            if (bs.isNotEmpty()) {
                val faces = ArrayList<Face>(bs.size * 3)
                for (b in bs) faces.addAll(facesOf(b, geo))
                faces.sortBy { it.depth }
                for (f in faces) {
                    val q = uprightQuad(f.pts)
                    val base = BedrockCmd.MODE_COLOR.getOrElse(f.cmd.mode) { 0xFF888888.toInt() }
                    // 固定面亮度（原版那种顶亮侧暗），不随视角变色
                    val lum = when {
                        f.ny == 1 -> 1.0f
                        f.nx != 0 -> 0.82f
                        else -> 0.66f
                    }
                    drawPath(quad(q[0], q[1], q[2], q[3]), shade(base, lum))
                    val fv = BedrockCmd.faceVec(f.cmd.facing)
                    val skin = skins.get(f.cmd.mode, f.cmd.conditional)
                    // 条件块：六面统一用条件纹理，朝向怎么转都不变；普通块：只有正面对应的那一面用正面贴图
                    val isFront = f.nx == fv.first && f.ny == fv.second && f.nz == fv.third
                    val bmp = if (f.cmd.conditional || isFront) skin.front else skin.side
                    drawIntoCanvas { c ->
                        drawFace(c.nativeCanvas, bmp, texPaint, TEX_SRC, q, mulOf(base, lum))
                    }
                }
            }

            // 选中高亮 + 坐标标签
            val sid = curSel.value
            if (sid != null) {
                val sb = bs.firstOrNull { it.id == sid }
                if (sb != null) {
                    val hex = hullOf(sb, geo)
                    if (hex.isNotEmpty()) {
                        val p = Path()
                        p.moveTo(hex[0].x, hex[0].y)
                        for (i in 1 until hex.size) p.lineTo(hex[i].x, hex[i].y)
                        p.close()
                        drawPath(p, ACC, style = Stroke(width = 2.5f))
                    }
                }
            }

            // 虚拟格：选中块外面的线框 + 三轴每格刻度，拖动时用来对齐
            if (showGhost && sid != null) {
                val sb = bs.firstOrNull { it.id == sid }
                if (sb != null) {
                    val x0 = sb.x.toFloat(); val y0 = sb.y.toFloat(); val z0 = sb.z.toFloat()
                    val x1 = x0 + 1f; val y1 = y0 + 1f; val z1 = z0 + 1f
                    val fc = Color(0x8A4DD0C4)
                    val p000 = Iso.proj(x0, y0, z0, geo)
                    val p100 = Iso.proj(x1, y0, z0, geo)
                    val p110 = Iso.proj(x1, y1, z0, geo)
                    val p010 = Iso.proj(x0, y1, z0, geo)
                    val p001 = Iso.proj(x0, y0, z1, geo)
                    val p101 = Iso.proj(x1, y0, z1, geo)
                    val p111 = Iso.proj(x1, y1, z1, geo)
                    val p011 = Iso.proj(x0, y1, z1, geo)
                    val edges = listOf(
                        p000 to p100, p100 to p110, p110 to p010, p010 to p000,
                        p001 to p101, p101 to p111, p111 to p011, p011 to p001,
                        p000 to p001, p100 to p101, p110 to p111, p010 to p011
                    )
                    for ((a, b) in edges) drawLine(fc, a, b, 1.6f)
                    // 底面淡填充，让人一眼看出这一格的占地
                    drawPath(quad(p000, p100, p101, p001), Color(0x1E4DD0C4))

                    // 三轴刻度：每 1 格一个亮点
                    val cc = Color(0x664DD0C4)
                    for (i in -6..6) {
                        if (i == 0) continue
                        drawCircle(cc, 1.4f, Iso.proj(x0 + 0.5f + i, y0 + 0.5f, z0 + 0.5f, geo))
                        drawCircle(cc, 1.4f, Iso.proj(x0 + 0.5f, y0 + 0.5f + i, z0 + 0.5f, geo))
                        drawCircle(cc, 1.4f, Iso.proj(x0 + 0.5f, y0 + 0.5f, z0 + 0.5f + i, geo))
                    }
                }
            }

            // 选中即显示 3D 三轴手柄（中心加号），可沿任意一轴拖动
            if (showGizmo && sid != null) {
                val sb = bs.firstOrNull { it.id == sid }
                if (sb != null) {
                    val bx = sb.x.toFloat() + 0.5f
                    val by = sb.y.toFloat() + 0.5f
                    val bz = sb.z.toFloat() + 0.5f
                    val o = Iso.proj(bx, by, bz, geo)
                    val l = 1.25f
                    val exP = Iso.proj(bx + l, by, bz, geo)
                    val exN = Iso.proj(bx - l, by, bz, geo)
                    val eyP = Iso.proj(bx, by + l, bz, geo)
                    val eyN = Iso.proj(bx, by - l, bz, geo)
                    val ezP = Iso.proj(bx, by, bz + l, geo)
                    val ezN = Iso.proj(bx, by, bz - l, geo)
                    drawLine(Color(0xB3E57373), o, exP, 2f)
                    drawLine(Color(0x40E57373), o, exN, 1f)
                    drawLine(Color(0xB381C784), o, eyP, 2f)
                    drawLine(Color(0x4081C784), o, eyN, 1f)
                    drawLine(Color(0xB364B5F6), o, ezP, 2f)
                    drawLine(Color(0x4064B5F6), o, ezN, 1f)
                    // 中心加号：就是"可以拖"的抓手
                    drawLine(Color(0xFFE3EAEC), Offset(o.x - 8f, o.y), Offset(o.x + 8f, o.y), 2.5f)
                    drawLine(Color(0xFFE3EAEC), Offset(o.x, o.y - 8f), Offset(o.x, o.y + 8f), 2.5f)
                    drawCircle(Color(0xFFE3EAEC), 2f, o)
                    // 每根轴正向端一个实心点，方便看清正方向
                    drawCircle(Color(0xCCE57373), 2.5f, exP)
                    drawCircle(Color(0xCC81C784), 2.5f, eyP)
                    drawCircle(Color(0xCC64B5F6), 2.5f, ezP)
                    drawIntoCanvas { c ->
                        paintSmall.color = 0xFFFF8A80.toInt(); c.nativeCanvas.drawText("X", exP.x + 4f, exP.y + 9f, paintSmall)
                        paintSmall.color = 0xFFA5D6A7.toInt(); c.nativeCanvas.drawText("Y", eyP.x - 3f, eyP.y - 4f, paintSmall)
                        paintSmall.color = 0xFF90CAF9.toInt(); c.nativeCanvas.drawText("Z", ezP.x - 13f, ezP.y + 9f, paintSmall)
                    }
                }
            }

            // 左下角坐标轴，跟着视角一起转
            val ox0 = 34f
            val oy0 = size.height - 26f
            val ax = 28f
            fun giz(dx: Float, dy: Float, dz: Float): Offset {
                val rx = dx * geo.cyaw + dz * geo.syaw
                val rz = -dx * geo.syaw + dz * geo.cyaw
                return Offset(ox0 + rx * ax, oy0 + (rz * geo.sp - dy * geo.cp) * ax)
            }
            val ex = giz(1f, 0f, 0f)
            val ey = giz(0f, 1f, 0f)
            val ez = giz(0f, 0f, 1f)
            drawLine(Color(0xFFEF5350), Offset(ox0, oy0), ex, 2f)
            drawLine(Color(0xFF66BB6A), Offset(ox0, oy0), ey, 2f)
            drawLine(Color(0xFF42A5F5), Offset(ox0, oy0), ez, 2f)
            drawIntoCanvas { c ->
                paintSmall.color = 0xFFEF5350.toInt(); c.nativeCanvas.drawText("X", ex.x + 3f, ex.y + 8f, paintSmall)
                paintSmall.color = 0xFF66BB6A.toInt(); c.nativeCanvas.drawText("Y", ey.x - 3f, ey.y - 4f, paintSmall)
                paintSmall.color = 0xFF42A5F5.toInt(); c.nativeCanvas.drawText("Z", ez.x - 12f, ez.y + 8f, paintSmall)
            }

            if (bs.isEmpty()) {
                drawIntoCanvas { c ->
                    paintSmall.color = 0xFF78909C.toInt()
                    val t = "这个结构里没有命令方块"
                    c.nativeCanvas.drawText(t, size.width / 2f - paintSmall.measureText(t) / 2f, size.height / 2f, paintSmall)
                }
            }
        }

        // 长按后的朝向浮窗：可拖动的小窗口，里面直接拖模型改朝向 + 拖滑杆改坐标
        val id = spinId
        val target = if (id != null) curBlocks.value.firstOrNull { it.id == id } else null
        if (id != null && target != null) {
            val density = LocalDensity.current
            val winW = with(density) { 236.dp.toPx() }
            Column(
                Modifier
                    .offset {
                        IntOffset(
                            (spinAt.x - winW / 2f + winOff.x).roundToInt(),
                            (spinAt.y + winOff.y).roundToInt()
                        )
                    }
                    .width(236.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xF2131A1F))
                    .border(1.dp, ACC, RoundedCornerShape(10.dp))
            ) {
                // 纯拖动把手：不写字，按住这条就能挪窗
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(14.dp)
                        .background(Color(0xFF1B2429))
                        .pointerInput(Unit) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                winOff = Offset(winOff.x + drag.x, winOff.y + drag.y)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(Modifier.width(30.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(Color(0x553D4C55)))
                }
                // 迷你模型：拖它就是转朝向
                Box(
                    Modifier.fillMaxWidth().height(140.dp).padding(6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    MiniModel(
                        cmd = target,
                        skins = skins,
                        texPaint = texPaint,
                        srcPts = srcPts,
                        onFacing = { f -> onFacing(target.id, f) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                SliderRow("X", target.x, -64, 64) { onSetPos(target.id, it, target.y, target.z) }
                SliderRow("Y", target.y, -64, 96) { onSetPos(target.id, target.x, it, target.z) }
                SliderRow("Z", target.z, -64, 64) { onSetPos(target.id, target.x, target.y, it) }
                Row(
                    Modifier.fillMaxWidth().padding(start = 9.dp, end = 9.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${target.x}, ${target.y}, ${target.z} · ${target.modeName}",
                        fontSize = 9.sp, color = DIM
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { spinId = null }) { Text("关闭", fontSize = 10.sp) }
                }
            }
        }
    }
}

private fun yawOfFacing(f: Int): Float = when (f) {
    2 -> 180f
    3 -> 0f
    4 -> -90f
    5 -> 90f
    else -> 0f
}

private fun pitchOfFacing(f: Int): Float = when (f) {
    0 -> -90f
    1 -> 90f
    else -> 0f
}

/** 把任意旋转角量化到命令方块允许的 6 个朝向，绝不出现东南这类斜角 */
private fun quantFacing(yaw: Float, pitch: Float): Int {
    if (pitch > 45f) return 1      // 上
    if (pitch < -45f) return 0     // 下
    val y = ((yaw % 360f) + 360f) % 360f
    return when {
        y < 45f || y >= 315f -> 3   // 南 +Z
        y < 135f -> 5              // 东 +X
        y < 225f -> 2              // 北 -Z
        else -> 4                  // 西 -X
    }
}

/** 浮窗里的迷你 3D 方块：直接拖它就是转这个方块本身，一格一格卡在 6 个朝向里 */
@Composable
private fun MiniModel(
    cmd: BedrockCmd.Cmd,
    skins: SkinLoader,
    texPaint: android.graphics.Paint,
    srcPts: FloatArray,
    onFacing: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var yaw by remember(cmd.id) { androidx.compose.runtime.mutableStateOf(yawOfFacing(cmd.facing)) }
    var pitch by remember(cmd.id) { androidx.compose.runtime.mutableStateOf(pitchOfFacing(cmd.facing)) }
    var live by remember(cmd.id) { androidx.compose.runtime.mutableStateOf(cmd.facing) }
    val g = remember { Geo() }

    Box(modifier) {
        Canvas(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF0A1014))
                .pointerInput(cmd.id) {
                    detectDragGestures(
                        onDrag = { change, drag ->
                            change.consume()
                            yaw += drag.x * 1.1f
                            pitch = (pitch - drag.y * 1.0f).coerceIn(-90f, 90f)
                            val f = quantFacing(yaw, pitch)
                            if (f != live) {
                                live = f
                                // 一换向就把角度归到该朝向的标准值，拖动自带"卡格"手感
                                yaw = yawOfFacing(f)
                                pitch = pitchOfFacing(f)
                            }
                        },
                        onDragEnd = { onFacing(live) },
                        onDragCancel = { onFacing(live) }
                    )
                }
        ) {
            g.ox = size.width / 2f
            g.oy = size.height / 2f
            g.cx = 0.5f; g.cy = 0.5f; g.cz = 0.5f
            g.cyaw = kotlin.math.cos(0.76f); g.syaw = kotlin.math.sin(0.76f)
            g.cp = kotlin.math.cos(0.52f); g.sp = kotlin.math.sin(0.52f)
            g.s = size.minDimension * 0.34f

            val cube = cmd.copy(x = 0, y = 0, z = 0, facing = live)

            // 模型空间三条淡轴
            val o = Iso.proj(0.5f, 0.5f, 0.5f, g)
            drawLine(Color(0x22E57373), o, Iso.proj(1.4f, 0.5f, 0.5f, g), 1f)
            drawLine(Color(0x2281C784), o, Iso.proj(0.5f, 1.4f, 0.5f, g), 1f)
            drawLine(Color(0x2264B5F6), o, Iso.proj(0.5f, 0.5f, 1.4f, g), 1f)

            val faces = facesOf(cube, g).sortedBy { it.depth }
            for (f in faces) {
                val q = uprightQuad(f.pts)
                val base = BedrockCmd.MODE_COLOR.getOrElse(cube.mode) { 0xFF888888.toInt() }
                val lum = when {
                    f.ny == 1 -> 1.0f
                    f.nx != 0 -> 0.82f
                    else -> 0.66f
                }
                drawPath(quad(q[0], q[1], q[2], q[3]), shade(base, lum))
                val fv = BedrockCmd.faceVec(cube.facing)
                val sk = skins.get(cube.mode, cube.conditional)
                val isFront = f.nx == fv.first && f.ny == fv.second && f.nz == fv.third
                val bmp = if (cube.conditional || isFront) sk.front else sk.side
                drawIntoCanvas { c -> drawFace(c.nativeCanvas, bmp, texPaint, TEX_SRC, q, mulOf(base, lum)) }
            }

            // 只画一段短箭头表示这一步朝向，长度不到贴图的一半
            val v = BedrockCmd.faceVec(live)
            val tip = Iso.proj(
                0.5f + v.first * 0.55f,
                0.5f + v.second * 0.55f,
                0.5f + v.third * 0.55f,
                g
            )
            drawLine(ACC.copy(alpha = 0.8f), o, tip, 2f)
            drawCircle(ACC.copy(alpha = 0.8f), 2.5f, tip)
        }

        // 底下只留一行朝向名 + XYZ 参数，不用黑条
        val vec = BedrockCmd.faceVec(live)
        Text(
            "${BedrockCmd.FACING_NAME.getOrElse(live) { "?" }}   ${vec.first} ${vec.second} ${vec.third}",
            fontSize = 9.sp,
            color = Color(0xFF7FA6AE),
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.BottomStart).padding(start = 6.dp, bottom = 4.dp)
        )
    }
}

/** 坐标滑杆：拖动改整数坐标 */
@Composable
private fun SliderRow(label: String, value: Int, min: Int, max: Int, onChange: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 10.sp, color = DIM, fontWeight = FontWeight.Bold)
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = min.toFloat()..max.toFloat(),
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
        )
        Text(value.toString(), fontSize = 10.sp, color = Color(0xFFCFDADE))
    }
}

@Composable
private fun Tiny(text: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (on) ACC.copy(alpha = 0.16f) else Color(0xFF161D22))
            .border(1.dp, if (on) ACC else Color(0xFF243038), RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Text(text, fontSize = 11.sp, color = if (on) ACC else Color(0xFF9AAAB2))
    }
}

@Composable
private fun NumBox(label: String, value: Int, onChange: (Int) -> Unit) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { t -> t.filter { it.isDigit() || it == '-' }.toIntOrNull()?.let(onChange) },
        label = { Text(label, fontSize = 9.sp) },
        singleLine = true,
        textStyle = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace),
        modifier = Modifier.width(78.dp)
    )
}

/** 固定侧边栏：点开方块就从旁边弹出来，改的全部是基岩版命令方块的原生参数 */
@Composable
private fun CmdSidePanel(
    cur: BedrockCmd.Cmd,
    all: List<BedrockCmd.Cmd>,
    onChange: (BedrockCmd.Cmd) -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier
            .background(Color(0xFF0D1418))
            .padding(horizontal = 6.dp, vertical = 4.dp)
    ) {
        // 顶部：方块号
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("命令方块 #${cur.id + 1}", fontSize = 10.sp, color = ACC, fontWeight = FontWeight.Bold)
        }
        // 中间：参数滚动区
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            CmdEditor(
                c = cur,
                issues = BedrockCmd.check(cur, all),
                onChange = onChange,
                compact = true
            )
        }
        // 底部：退出
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onExit) { Text("退出编辑", fontSize = 11.sp, color = Color(0xFF8FA6AE)) }
        }
    }
}

/** 单个命令方块的编辑面板 */
@Composable
private fun CmdEditor(
    c: BedrockCmd.Cmd,
    issues: List<BedrockCmd.Issue>,
    onChange: (BedrockCmd.Cmd) -> Unit,
    compact: Boolean = false
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .background(PANEL, RoundedCornerShape(8.dp))
            .padding(8.dp)
    ) {
        if (!compact) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("命令方块 #${c.id + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    color = BedrockCmd_modeColor(c.mode))
                Spacer(Modifier.width(6.dp))
                Text(c.pos(), fontSize = 10.sp, color = DIM, fontFamily = FontFamily.Monospace)
            }
            Spacer(Modifier.height(6.dp))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            NumBox("X", c.x) { onChange(c.copy(x = it)) }
            NumBox("Y", c.y) { onChange(c.copy(y = it)) }
            NumBox("Z", c.z) { onChange(c.copy(z = it)) }
        }
        if (!compact) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Y", fontSize = 9.sp, color = DIM)
                Spacer(Modifier.width(4.dp))
                OutlinedButton(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    onClick = { onChange(c.copy(y = c.y + 1)) }
                ) { Text("+1", fontSize = 10.sp) }
                Spacer(Modifier.width(3.dp))
                OutlinedButton(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    onClick = { onChange(c.copy(y = c.y - 1)) }
                ) { Text("-1", fontSize = 10.sp) }
                Spacer(Modifier.width(8.dp))
                Text("拖动画布改 X/Z", fontSize = 9.sp, color = DIM)
            }
            Spacer(Modifier.height(6.dp))
            Text("类型", fontSize = 9.sp, color = DIM)
            Spacer(Modifier.height(3.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for (m in 0..2) {
                Tiny(BedrockCmd.MODE_NAME[m], c.mode == m) { onChange(c.copy(mode = m)) }
            }
        }

        Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Tiny("无条件", !c.conditional) { onChange(c.copy(conditional = false)) }
            Tiny("条件制约", c.conditional) { onChange(c.copy(conditional = true)) }
            Spacer(Modifier.width(6.dp))
            Tiny("需要红石", !c.auto) { onChange(c.copy(auto = false)) }
            Tiny("始终开启", c.auto) { onChange(c.copy(auto = true)) }
        }

        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("延迟", fontSize = 9.sp, color = DIM)
            Spacer(Modifier.width(6.dp))
            NumBox("tick", c.delay) { onChange(c.copy(delay = it)) }
            Spacer(Modifier.weight(1f))
            if (!compact) {
                Text("${c.command.length}/${BedrockCmd.MAX_LEN}", fontSize = 9.sp,
                    color = if (c.command.length > BedrockCmd.MAX_LEN) Color(0xFFEF5350) else DIM)
            }
        }

        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = c.command,
            onValueChange = { onChange(c.copy(command = it)) },
            label = {
                Text(if (compact) "命令" else "命令（基岩版，不写最前面的 /）", fontSize = 9.sp)
            },
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = if (compact) 58.dp else 72.dp, max = if (compact) 150.dp else 220.dp),
            textStyle = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        )

        if (issues.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Column(
                Modifier.fillMaxWidth().background(Color(0xFF0D1215), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 5.dp)
            ) {
                issues.take(8).forEach { i ->
                    Text(
                        "${i.mark} ${i.text}",
                        fontSize = 9.sp,
                        color = when (i.level) {
                            2 -> Color(0xFFEF9A9A)
                            1 -> Color(0xFFFFD54F)
                            else -> Color(0xFF90A4AE)
                        },
                        modifier = Modifier.padding(vertical = 1.dp)
                    )
                }
            }
        } else if (!compact) {
            Spacer(Modifier.height(4.dp))
            Text("✓ 这块没查出问题", fontSize = 9.sp, color = Color(0xFF9CCC65))
        }
    }
}

private fun BedrockCmd_modeColor(mode: Int): Color =
    Color(BedrockCmd.MODE_COLOR.getOrElse(mode) { 0xFFB0BEC5.toInt() })

/**
 * 指令编辑区：3D 视图 + 单块编辑 + 规则校验 + 导出。
 * 内嵌在结构页，右上角可切全屏。
 */


/**
 * 指令编辑工作台：3D 视图 + 单块编辑 + 规则校验 + 导出 + 全屏。
 * 内嵌和独立标签页共用这一套，只是画布高度不同。
 */
/** 全屏左上角悬浮设置：所有全局功能都收在这里 */
@Composable
private fun CmdGearMenu(
    showGhost: Boolean,
    showGizmo: Boolean,
    onShowGhost: (Boolean) -> Unit,
    onShowGizmo: (Boolean) -> Unit,
    onFit: () -> Unit,
    onAddBlock: () -> Unit,
    onRun: () -> Unit,
    onExitFull: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    var open by remember { androidx.compose.runtime.mutableStateOf(false) }
    Column(modifier) {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(Color(0xD9000000))
                .border(1.dp, Color(0x55C9A227), CircleShape)
                .clickable { open = !open },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Settings,
                contentDescription = null,
                tint = if (open) Color(0xFFE8C46A) else Color(0xFF9FB3BA),
                modifier = Modifier.size(18.dp)
            )
        }
        if (open) {
            Column(
                Modifier
                    .padding(top = 6.dp)
                    .width(148.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xF20A1014))
                    .border(1.dp, Color(0x44C9A227), RoundedCornerShape(8.dp))
                    .padding(vertical = 4.dp)
            ) {
                GearRow("＋ 添加命令方块") { open = false; onAddBlock() }
                GearRow("▶ 运行全部命令") { open = false; onRun() }
                GearRow(if (showGhost) "虚拟格 · 开" else "虚拟格 · 关") { onShowGhost(!showGhost) }
                GearRow(if (showGizmo) "三轴手柄 · 开" else "三轴手柄 · 关") { onShowGizmo(!showGizmo) }
                GearRow("适配视角") { onFit() }
                if (onExitFull != null) {
                    GearRow("退出全屏") { open = false; onExitFull() }
                }
            }
        }
    }
}

@Composable
private fun GearRow(text: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, fontSize = 11.sp, color = Color(0xFFDCE6E9))
    }
}

/** 运行全部命令：选一个世界，把这几块命令方块装成行为包函数 */
@Composable
private fun RunDialog(
    list: List<BedrockCmd.Cmd>,
    onClose: () -> Unit
) {
    var worlds by remember { androidx.compose.runtime.mutableStateOf<List<SaveInject.World>>(emptyList()) }
    var result by remember { androidx.compose.runtime.mutableStateOf("") }
    var busy by remember { androidx.compose.runtime.mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        worlds = withContext(Dispatchers.IO) { SaveInject.worlds() }
        busy = false
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth(0.92f)
                .background(Color(0xFF0E1418), RoundedCornerShape(10.dp))
                .padding(12.dp)
        ) {
            Text("运行全部命令", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = ACC)
            Spacer(Modifier.height(2.dp))
            Text(CmdRunner.preview(list), fontSize = 10.sp, color = DIM)
            Spacer(Modifier.height(8.dp))
            if (result.isNotEmpty()) {
                Text(result, fontSize = 10.sp, color = Color(0xFFDCE6E9),
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth()
                        .background(Color(0xFF0A1014), RoundedCornerShape(6.dp))
                        .padding(8.dp)
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()))
                Spacer(Modifier.height(8.dp))
            }
            if (busy) {
                Text("正在找存档…", fontSize = 11.sp, color = DIM)
            } else if (worlds.isEmpty()) {
                Text("没找到可写的世界。先把游戏退掉，再回这里点一次。", fontSize = 11.sp, color = Color(0xFFFFD54F))
            } else {
                Text("选一个世界装进去", fontSize = 10.sp, color = DIM)
                Spacer(Modifier.height(4.dp))
                Column(Modifier.heightIn(max = 190.dp).verticalScroll(rememberScrollState())) {
                    worlds.forEach { w ->
                        Row(
                            Modifier.fillMaxWidth()
                                .padding(vertical = 2.dp)
                                .background(Color(0xFF0A1014), RoundedCornerShape(6.dp))
                                .clickable {
                                    result = "写入中…"
                                    val snapshot = list
                                    scope.launch {
                                        result = withContext(Dispatchers.IO) {
                                            CmdRunner.install(w.dir, snapshot)
                                        }
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(w.name, fontSize = 11.sp, color = Color(0xFFDCE6E9),
                                maxLines = 1, modifier = Modifier.weight(1f))
                            Text(
                                if (w.writable) "可写 · 结构 ${w.structures}" else "只读",
                                fontSize = 9.sp,
                                color = if (w.writable) Color(0xFF9CCC65) else Color(0xFFE57373)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    scope.launch {
                        result = withContext(Dispatchers.IO) {
                            val dir = java.io.File("/storage/emulated/0/SoDecompiler")
                            val f = CmdRunner.exportFunction(list, dir)
                            if (f != null) "已导出：${f.absolutePath}" else "导出失败"
                        }
                    }
                }) { Text("只导出函数文件", fontSize = 11.sp) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("关闭", fontSize = 11.sp) }
            }
        }
    }
}

@Composable
fun CommandWorkbench(
    initial: List<BedrockCmd.Cmd>,
    syncKey: Any,
    sourceName: String,
    canvasHeight: Dp = 300.dp,
    onOpenFile: (() -> Unit)? = null,
    immersive: Boolean = false,
    onExitFullscreen: (() -> Unit)? = null,
    onEnterFull: (() -> Unit)? = null
) {
    var list by remember(syncKey) { mutableStateOf(initial) }
    var sel by remember(syncKey) { mutableStateOf<Int?>(null) }
    var full by remember(syncKey) { mutableStateOf(false) }
    var exportText by remember(syncKey) { mutableStateOf("") }
    var exportTitle by remember(syncKey) { mutableStateOf("") }
    var resetKey by remember(syncKey) { mutableStateOf(0) }
    var showGhost by remember(syncKey) { mutableStateOf(true) }
    var showGizmo by remember(syncKey) { mutableStateOf(true) }
    var runOpen by remember(syncKey) { mutableStateOf(false) }
    val faceSetter: (Int, Int) -> Unit = { id, f ->
        list = list.map { if (it.id == id) it.copy(facing = f) else it }
    }
    val liftSetter: (Int, Int) -> Unit = { id, dy ->
        list = list.map { if (it.id == id) it.copy(y = (it.y + dy).coerceIn(-64, 319)) else it }
    }
    val addBlock: () -> Unit = {
        val nx = (list.maxOfOrNull { it.x } ?: 0) + 2
        val ny = list.maxOfOrNull { it.y } ?: 0
        val nz = list.firstOrNull()?.z ?: 0
        val nid = (list.maxOfOrNull { it.id } ?: -1) + 1
        list = list + BedrockCmd.Cmd(
            id = nid, x = nx, y = ny, z = nz,
            mode = BedrockCmd.CHAIN, auto = true
        )
        sel = nid
    }
    val posSetter: (Int, Int, Int, Int) -> Unit = { id, x, y, z ->
        // 目标格被别的方块占了就不落下去，避免两块叠在一起
        if (list.none { it.id != id && it.x == x && it.y == y && it.z == z }) {
            list = list.map { if (it.id == id) it.copy(x = x, y = y, z = z) else it }
        }
    }
    val clip = LocalClipboardManager.current

    Column(if (immersive) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
        if (!immersive) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { addBlock() },
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                ) { Text("＋ 新块", fontSize = 10.sp) }
                OutlinedButton(
                    onClick = { if (onEnterFull != null) onEnterFull() else full = true },
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                ) { Text("⛶ 全屏", fontSize = 10.sp) }
                OutlinedButton(
                    onClick = { resetKey++ },
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                ) { Text("适配", fontSize = 10.sp) }
                OutlinedButton(
                    enabled = list.isNotEmpty(),
                    onClick = { runOpen = true },
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                ) { Text("▶ 运行", fontSize = 10.sp) }
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    enabled = list.isNotEmpty(),
                    onClick = { exportTitle = "命令清单"; exportText = BedrockCmd.toText(list) },
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                ) { Text("清单", fontSize = 10.sp) }
                OutlinedButton(
                    enabled = list.isNotEmpty(),
                    onClick = { exportTitle = "摆位命令"; exportText = BedrockCmd.toSetblocks(list) },
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                ) { Text("摆位", fontSize = 10.sp) }
            }
        }

        if (immersive) {
            // 沉浸：左画布、右属性，除控件外不出现任何说明文字和额外按钮
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    CmdCanvas(
                        blocks = list,
                        sel = sel,
                        onSelect = { sel = it },
                        onMove = { id, dx, dz ->
                            list = list.map {
                                if (it.id == id) it.copy(x = it.x + dx, z = it.z + dz) else it
                            }
                        },
                        onFacing = faceSetter,
                        onLift = liftSetter,
                        onSetPos = posSetter,
                        showGhost = showGhost,
                        showGizmo = showGizmo,
                        modifier = Modifier.fillMaxSize(),
                        resetKey = resetKey
                    )
                    CmdGearMenu(
                        showGhost = showGhost,
                        showGizmo = showGizmo,
                        onShowGhost = { showGhost = it },
                        onShowGizmo = { showGizmo = it },
                        onFit = { resetKey++ },
                        onAddBlock = addBlock,
                        onRun = { runOpen = true },
                        onExitFull = onExitFullscreen,
                        modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                    )
                }
                if (sel != null) {
                    val cur = list.firstOrNull { it.id == sel }
                    if (cur != null) {
                        // 固定侧边栏：不可拖动，点开方块就从右边弹出来
                        CmdSidePanel(
                            cur = cur,
                            all = list,
                            onChange = { nc -> list = list.map { if (it.id == nc.id) nc else it } },
                            onExit = { sel = null },
                            modifier = Modifier.width(300.dp).fillMaxHeight()
                        )
                    }
                }
            }
        } else {
            val cur = list.firstOrNull { it.id == sel }
            val drawCanvas: @Composable (Modifier) -> Unit = { m ->
                CmdCanvas(
                    blocks = list,
                    sel = sel,
                    onSelect = { sel = it },
                    onMove = { id, dx, dz ->
                        list = list.map {
                            if (it.id == id) it.copy(x = it.x + dx, z = it.z + dz) else it
                        }
                    },
                    onFacing = faceSetter,
                    onLift = liftSetter,
                    onSetPos = posSetter,
                    showGhost = showGhost,
                    showGizmo = showGizmo,
                    modifier = m,
                    resetKey = resetKey
                )
            }
            Row(Modifier.fillMaxWidth()) {
                drawCanvas(Modifier.weight(1f).height(canvasHeight).padding(top = 5.dp))
                if (cur != null) {
                    CmdSidePanel(
                        cur = cur, all = list,
                        onChange = { nc -> list = list.map { if (it.id == nc.id) nc else it } },
                        onExit = { sel = null },
                        modifier = Modifier.width(280.dp).height(canvasHeight)
                    )
                }
            }

            Text(
                "点方块选中拖动 = 移动（身上出 XYZ 轴）· 长按 = 拖模型转朝向 · 空白拖 = 360°转视角 · 双指 = 放大",
                fontSize = 9.sp, color = DIM, modifier = Modifier.padding(top = 3.dp)
            )

            if (cur != null) {
                OutlinedButton(onClick = {
                    list = list.filter { it.id != cur.id }
                    sel = null
                }) { Text("删除这块", fontSize = 10.sp) }
            }

            val allIssues = list.sumOf { c -> BedrockCmd.check(c, list).count { it.level >= 1 } }
            Text(
                if (list.isEmpty()) "还没有命令方块，点「＋ 新块」现加；也可以从结构文件导入"
                else if (allIssues == 0) "✓ ${list.size} 块全部通过基岩版规则检查"
                else "⚠ 共 $allIssues 处需要处理（选中方块看细节）",
                fontSize = 9.sp,
                color = if (allIssues == 0) Color(0xFF9CCC65) else Color(0xFFFFD54F),
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }

    if (exportText.isNotEmpty()) {
        Dialog(
            onDismissRequest = { exportText = "" },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxWidth(0.94f).background(Color(0xFF0E1418), RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Text("导出 · $exportTitle（只读，可复制）", fontSize = 12.sp,
                    fontWeight = FontWeight.Bold, color = ACC)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = exportText,
                    onValueChange = {},
                    readOnly = true,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 420.dp),
                    textStyle = TextStyle(fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 6.dp)) {
                    Button(onClick = { clip.setText(AnnotatedString(exportText)); exportText = "" }) {
                        Text("复制并关闭", fontSize = 11.sp)
                    }
                    OutlinedButton(onClick = { exportText = "" }) { Text("关闭", fontSize = 11.sp) }
                }
            }
        }
    }

    if (runOpen) RunDialog(list) { runOpen = false }

    if (full) {
        Dialog(
            onDismissRequest = { full = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(Modifier.fillMaxSize().background(Color(0xFF070B0E)).padding(6.dp)) {
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    CmdCanvas(
                        blocks = list,
                        sel = sel,
                        onSelect = { sel = it },
                        onMove = { id, dx, dz ->
                            list = list.map {
                                if (it.id == id) it.copy(x = it.x + dx, z = it.z + dz) else it
                            }
                        },
                        onFacing = faceSetter,
                        onLift = liftSetter,
                        onSetPos = posSetter,
                        showGhost = showGhost,
                        showGizmo = showGizmo,
                        modifier = Modifier.weight(1f).fillMaxHeight().padding(top = 5.dp),
                        resetKey = resetKey
                    )
                    val fcur = list.firstOrNull { it.id == sel }
                    if (fcur != null) {
                        CmdSidePanel(
                            cur = fcur,
                            all = list,
                            onChange = { nc -> list = list.map { if (it.id == nc.id) nc else it } },
                            onExit = { sel = null },
                            modifier = Modifier.width(300.dp).fillMaxHeight()
                        )
                    }
                }
                if (list.isEmpty()) {
                    Text("这个结构里没有命令方块",
                        fontSize = 10.sp, color = DIM, modifier = Modifier.padding(6.dp))
                }

            }
        }
    }
}

/** 结构页里的折叠入口（保留原地，不破坏原有布局） */
@Composable
fun CommandEditSection(doc: StructureDoc) {
    var open by remember(doc.openSeq) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { open = !open },
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 4.dp)
        ) {
            Text(
                (if (open) "指令编辑 ▾ " else "指令编辑 ▸ ") +
                    "3D 命令方块（${BedrockCmd.fromDoc(doc).size} 块）",
                fontSize = 11.sp
            )
        }
        if (open) {
            CommandWorkbench(
                initial = BedrockCmd.fromDoc(doc),
                syncKey = doc.openSeq,
                sourceName = doc.fileName,
                canvasHeight = 300.dp
            )
        }
    }
}

/** 独立「指令」标签页：没有结构文件也能自己建方块。 */
@Composable
fun CommandPanel(
    doc: StructureDoc?,
    onOpenFile: () -> Unit,
    modifier: Modifier = Modifier,
    isFullscreen: Boolean = false,
    onToggleFullscreen: () -> Unit = {}
) {
    val initial = remember(doc?.openSeq) { doc?.let { BedrockCmd.fromDoc(it) } ?: emptyList() }

    // 编辑器自己的全屏状态：和 App 的「全局全屏」彻底分开。
    // 以前两者共用同一个 fullscreen，点编辑器的「切换全屏」会把整个 App 强制横屏、
    // 隐藏底栏和工具栏，退出后方向又被打回竖屏，两个全屏互相打架。
    var selfFull by remember { mutableStateOf(false) }
    val act = LocalContext.current as? android.app.Activity
    fun lockOrientation(landscape: Boolean) {
        runCatching {
            act?.requestedOrientation = if (landscape)
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    // 真全屏：连状态栏和导航栏一起收掉（和工具栏那个全局全屏一致），不是「竖屏撑满」
    fun setSystemBarsHidden(hide: Boolean) {
        runCatching {
            val w = act?.window ?: return@runCatching
            val wic = androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)
            if (hide) wic.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            else wic.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }
    val enterSelfFull: () -> Unit = {
        selfFull = true
        lockOrientation(true)
        setSystemBarsHidden(true)
    }
    val exitSelfFull: () -> Unit = {
        selfFull = false
        // 退出内部全屏时如果 App 自己还处在全局全屏（锁着横屏/收着系统栏），保持原样，别把它打回竖屏
        lockOrientation(isFullscreen)
        setSystemBarsHidden(isFullscreen)
    }
    // 内部全屏时，返回键先退编辑器全屏，不去动 App 的全局全屏
    androidx.activity.compose.BackHandler(enabled = selfFull) { exitSelfFull() }

    // App 的全局全屏被关掉时方向会打回竖屏；如果编辑器还在沉浸态，重新锁回横屏
    androidx.compose.runtime.LaunchedEffect(isFullscreen) {
        if (!isFullscreen && selfFull) lockOrientation(true)
    }

    // 竖屏不渲染编辑器，只给一页提示，等用户自己把手机横过来
    val cfg = LocalConfiguration.current
    if (!selfFull && cfg.screenWidthDp <= cfg.screenHeightDp) {
        Box(
            Modifier.fillMaxSize().background(Color(0xFF05080A),
                RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Filled.Fullscreen,
                    contentDescription = null,
                    tint = ACC,
                    modifier = Modifier.size(42.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text("请把手机横过来", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    color = Color(0xFFE3EAEC))
                Spacer(Modifier.height(4.dp))
                Text("指令编辑只在横屏下工作", fontSize = 11.sp, color = DIM)
            }
        }
        return
    }

    if (selfFull) {
        // 沉浸：只在编辑器内部成立，所有说明文字和按钮都消失，只剩画布和右侧属性控件
        Box(Modifier.fillMaxSize().background(Color(0xFF05080A))) {
            CommandWorkbench(
                initial = initial,
                syncKey = doc?.openSeq ?: -1,
                sourceName = doc?.fileName ?: "新建",
                immersive = true,
                onExitFullscreen = exitSelfFull
            )
        }
        return
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("🧩 指令编辑", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
            Spacer(Modifier.width(8.dp))
            Text(
                doc?.let { "来自 ${it.fileName}" } ?: "没有结构文件（可以直接新建）",
                fontSize = 11.sp, color = Color(0xFF80CBC4), maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = onOpenFile) { Text("打开结构", fontSize = 11.sp) }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp)
                .background(Color(0x1FFFD54F), RoundedCornerShape(8.dp))
                .border(1.dp, Color(0x55FFD54F), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "请切换为全屏模式，以获得更好的体验",
                fontSize = 11.sp, color = Color(0xFFFFD54F),
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = enterSelfFull,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
            ) { Text("切换全屏", fontSize = 11.sp) }
        }
        CommandWorkbench(
            initial = initial,
            syncKey = doc?.openSeq ?: -1,
            sourceName = doc?.fileName ?: "新建",
            canvasHeight = 340.dp,
            onOpenFile = onOpenFile,
            onEnterFull = enterSelfFull
        )
        Spacer(Modifier.height(12.dp))
    }
}
