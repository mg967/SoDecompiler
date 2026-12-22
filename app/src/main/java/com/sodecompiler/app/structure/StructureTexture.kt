package com.sodecompiler.app.structure

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.graphics.Paint
import java.util.Random

/**
 * 小结构（≤500 方块）用的程序化方块纹理。
 *
 * 不含 Mojang 素材，全部按方块名程序生成 16×16 的像素材质：
 * 木板给竖纹、原木给竖向肌理、石砖给砖缝、圆石给块状噪点、树叶给斑点、玻璃给描边等。
 * 同一个方块名用固定随机种子，纹理始终一致。
 */
object StructureTexture {

    private const val SIZE = 16
    private val cache = HashMap<String, Bitmap>(64)

    fun of(name: String, base: Int): Bitmap = cache.getOrPut(name) { gen(name, base) }

    fun clear() = cache.clear()

    private fun bright(c: Int, f: Float): Int {
        val r = (((c shr 16) and 0xFF) * f).toInt().coerceIn(0, 255)
        val g = (((c shr 8) and 0xFF) * f).toInt().coerceIn(0, 255)
        val b = ((c and 0xFF) * f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun gen(name: String, base: Int): Bitmap {
        val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint()
        val rnd = Random(name.hashCode().toLong())
        val n = name.lowercase()

        // 底色
        canvas.drawColor(bright(base, 1f))

        fun px(x: Int, y: Int, f: Float) {
            if (x < 0 || y < 0 || x >= SIZE || y >= SIZE) return
            paint.color = bright(base, f)
            canvas.drawRect(x.toFloat(), y.toFloat(), (x + 1).toFloat(), (y + 1).toFloat(), paint)
        }

        when {
            // 木板：横纹
            n.contains("planks") -> {
                for (y in 0 until SIZE) {
                    if (y % 5 == 0) for (x in 0 until SIZE) px(x, y, 0.72f)
                    else if (rnd.nextInt(6) == 0) for (x in 0 until SIZE) px(x, y, 0.9f)
                }
                for (x in 0 until SIZE step 7) for (y in 0 until SIZE) px(x, y, 0.8f)
            }
            // 原木：竖纹
            n.contains("log") || n.contains("stem") -> {
                for (x in 0 until SIZE) {
                    val f = 0.72f + rnd.nextInt(5) * 0.06f
                    for (y in 0 until SIZE) if (rnd.nextInt(4) > 0) px(x, y, f)
                }
            }
            // 树叶：斑点 + 深浅
            n.contains("leaves") || n.contains("azalea") -> {
                for (i in 0 until 210) {
                    px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 0.6f + rnd.nextInt(9) * 0.05f)
                }
            }
            // 砖：错缝砖块
            n.contains("brick") -> {
                val bw = 8
                val bh = 4
                for (y in 0 until SIZE) {
                    for (x in 0 until SIZE) {
                        val row = y / bh
                        val off = if (row % 2 == 1) bw / 2 else 0
                        val lx = (x + off) % bw
                        val ly = y % bh
                        if (lx == 0 || ly == 0) px(x, y, 0.62f)
                        else if (rnd.nextInt(7) == 0) px(x, y, 0.88f)
                    }
                }
            }
            // 圆石：块状噪点
            n.contains("cobblestone") || n.contains("cobble") -> {
                for (i in 0 until 26) {
                    val x = rnd.nextInt(SIZE - 3)
                    val y = rnd.nextInt(SIZE - 3)
                    val f = 0.62f + rnd.nextInt(6) * 0.09f
                    for (dy in 0 until 3) for (dx in 0 until 3) px(x + dx, y + dy, f)
                }
            }
            // 玻璃：淡色 + 边框高光
            n.contains("glass") || n.contains("pane") -> {
                for (i in 0 until SIZE) {
                    px(i, 0, 1.25f); px(i, SIZE - 1, 0.8f)
                    px(0, i, 1.15f); px(SIZE - 1, i, 0.85f)
                }
                for (i in 1 until 6) px(i, i, 1.3f)
                for (i in 1 until 5) px(SIZE - 1 - i, i, 1.3f)
            }
            // 草方块：上部绿、下部土
            n.contains("grass_block") || n.contains("mycelium") || n.contains("podzol") -> {
                for (y in 0 until SIZE) {
                    for (x in 0 until SIZE) {
                        if (y < 5) px(x, y, 1.05f + rnd.nextInt(4) * 0.06f)
                        else px(x, y, 0.75f + rnd.nextInt(4) * 0.05f)
                    }
                }
            }
            // 沙子 / 沙砾：细点
            n.contains("sand") || n.contains("gravel") -> {
                for (i in 0 until 120) px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 0.82f + rnd.nextInt(6) * 0.05f)
            }
            // 石砖 / 石类：错缝 + 噪点
            n.contains("stone") || n.contains("andesite") || n.contains("diorite") ||
                n.contains("granite") || n.contains("deepslate") || n.contains("tuff") -> {
                for (y in 0 until SIZE) {
                    for (x in 0 until SIZE) {
                        val lx = x % 8; val ly = y % 8
                        if (lx == 0 || ly == 0) px(x, y, 0.68f)
                    }
                }
                for (i in 0 until 60) px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 0.86f + rnd.nextInt(8) * 0.04f)
            }
            // 金属 / 矿物块
            n.contains("iron") || n.contains("gold") || n.contains("copper") ||
                n.contains("diamond") || n.contains("emerald") -> {
                for (i in 0 until 40) px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 1.2f)
                for (i in 0 until 20) px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 0.82f)
            }
            // 羊毛 / 混凝土 / 陶瓦：纯色轻微噪点
            n.contains("wool") || n.contains("concrete") || n.contains("terracotta") ||
                n.contains("carpet") -> {
                for (i in 0 until 70) px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 0.9f + rnd.nextInt(5) * 0.04f)
            }
            // 水 / 岩浆
            n.contains("water") || n.contains("lava") -> {
                for (y in 0 until SIZE) for (x in 0 until SIZE) {
                    if ((x + y) % 5 == 0) px(x, y, 1.12f)
                    else if (rnd.nextInt(9) == 0) px(x, y, 0.85f)
                }
            }
            // 默认：斜向噪点
            else -> {
                for (i in 0 until 90) {
                    px(rnd.nextInt(SIZE), rnd.nextInt(SIZE), 0.82f + rnd.nextInt(8) * 0.045f)
                }
            }
        }
        return bmp
    }
}
