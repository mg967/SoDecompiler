package com.sodecompiler.app.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * 全局配色：只存三个数（色相 / 浓度 / 亮度），其余底色、卡片色、强调色都由这三个数推出来。
 * 这样调色盘只需要三条滑杆，界面其余部分的明暗关系不会崩。
 */
data class UiPalette(
    val hue: Float,
    val sat: Float,
    val lum: Float,
    val accent: Color,
    val bg: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val onBg: Color,
)

const val DEFAULT_HUE = 172f
const val DEFAULT_SAT = 0.42f
const val DEFAULT_LUM = 0.32f

fun paletteOf(hue: Float, sat: Float, lum: Float): UiPalette {
    val accent = Color.hsv(hue.coerceIn(0f, 360f), (0.30f + 0.62f * sat).coerceIn(0f, 1f), (0.45f + 0.45f * lum).coerceIn(0.05f, 1f))
    val bg = Color.hsv(hue.coerceIn(0f, 360f), (0.10f + 0.18f * sat).coerceIn(0f, 1f), (0.035f + 0.10f * lum).coerceIn(0.01f, 1f))
    val surface = Color.hsv(hue.coerceIn(0f, 360f), (0.08f + 0.14f * sat).coerceIn(0f, 1f), (0.07f + 0.14f * lum).coerceIn(0.02f, 1f))
    val surfaceAlt = Color.hsv(hue.coerceIn(0f, 360f), (0.07f + 0.12f * sat).coerceIn(0f, 1f), (0.105f + 0.16f * lum).coerceIn(0.03f, 1f))
    val onBg = Color.hsv(hue.coerceIn(0f, 360f), 0.045f, 0.91f)
    return UiPalette(hue, sat, lum, accent, bg, surface, surfaceAlt, onBg)
}

val LocalPalette = staticCompositionLocalOf { paletteOf(DEFAULT_HUE, DEFAULT_SAT, DEFAULT_LUM) }
