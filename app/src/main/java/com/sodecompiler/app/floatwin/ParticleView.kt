package com.sodecompiler.app.floatwin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.SystemClock
import android.view.View
import kotlin.math.sin
import kotlin.random.Random

/**
 * 粒子预览：用 Minecraft Java 版资源包里的真实粒子贴图（assets/particles/<style>/ 下的帧图）。
 * 每张贴图都是原版 8x8 / 16x16 像素图，按帧序列循环播放，所以你看到的就是游戏里的样子。
 */
class ParticleView(ctx: Context, private val style: String) : View(ctx) {

    private val frames: List<Bitmap> = framesOf(ctx, style)

    private val tint: Int = when (style) {
        "mobflame" -> 0xFFFFC0A0.toInt()
        "smoke", "campfire" -> 0xFFD0D0D0.toInt()
        "portal" -> 0xFFC77DFF.toInt()
        "redstone" -> 0xFFFF6666.toInt()
        "enchant", "spell" -> 0xFFD8C4FF.toInt()
        "spore" -> 0xFFA0E8A0.toInt()
        "dragon" -> 0xFFE0A0FF.toInt()
        "ink" -> 0xFF9AA4AA.toInt()
        "dust" -> 0xFFD0C2B0.toInt()
        "wind" -> 0xFFDCEEFF.toInt()
        "conduit" -> 0xFFA0E8F0.toInt()
        "sculk" -> 0xFF80F0E0.toInt()
        "electric" -> 0xFFB8ECFF.toInt()
        "star" -> 0xFFFFF0A0.toInt()
        "sonic" -> 0xFFB4E4FF.toInt()
        "shriek" -> 0xFF8CFFFF.toInt()
        "happy" -> 0xFFA8FFA8.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    private val speed: Float = when (style) {
        "smoke", "campfire" -> 0.6f
        "explosion", "bigExplosion", "sonic" -> 1.3f
        else -> 1.0f
    }

    private val sizeK: Float = when (style) {
        "explosion", "bigExplosion", "sonic" -> 1.35f
        "smoke", "campfire", "ink" -> 1.2f
        else -> 1.0f
    }

    private val rise: Boolean = style !in setOf("splash", "water", "dust", "star", "redstone")

    private val t0 = SystemClock.uptimeMillis()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = false
        colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.MULTIPLY)
    }
    private val seeds: List<Triple<Float, Float, Float>> =
        Random(style.hashCode().toLong()).let { r -> List(6) { Triple(r.nextFloat(), r.nextFloat(), r.nextFloat()) } }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val t = (SystemClock.uptimeMillis() - t0) / 1000f
        canvas.drawColor(0xFF0B1416.toInt())

        if (frames.isEmpty()) {
            postInvalidateDelayed(60)
            return
        }

        val n = frames.size
        val fw = w * 0.42f * sizeK
        seeds.forEachIndexed { i, s ->
            val life = ((t * speed + s.second) % 1f)
            val x = w * (0.18f + 0.64f * s.first) + sin((t + s.third) * 2.2f) * w * 0.035f
            val y = if (rise) h * 0.95f - life * h * 1.0f else life * h * 1.0f
            val alpha = ((1f - life) * 255f).toInt().coerceIn(0, 255)
            paint.alpha = alpha
            val bmp = frames[((Math.floor(t * speed * 9.0).toInt() + i * 2) % n + n) % n]
            val s2 = fw * (0.7f + 0.5f * s.third)
            canvas.drawBitmap(
                bmp, null,
                android.graphics.RectF(x - s2 / 2f, y - s2 / 2f, x + s2 / 2f, y + s2 / 2f),
                paint
            )
        }
        postInvalidateDelayed(52)
    }

    companion object {
        /** 按风格缓存已解码的帧，避免列表每次重建行都去解 8~16 张 png */
        private val cache = HashMap<String, List<Bitmap>>()

        private fun framesOf(ctx: Context, style: String): List<Bitmap> = synchronized(cache) {
            cache[style] ?: run {
                val dir = "particles/$style"
                val app = ctx.applicationContext
                val names = try {
                    app.assets.list(dir)?.sorted() ?: emptyList()
                } catch (t: Throwable) { emptyList() }
                val list = names.mapNotNull { n ->
                    runCatching { app.assets.open("$dir/$n").use { BitmapFactory.decodeStream(it) } }.getOrNull()
                }
                cache[style] = list
                list
            }
        }
    }
}
