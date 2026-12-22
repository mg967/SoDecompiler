package com.sodecompiler.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

/** 一个桌面窗口：位置和尺寸都用 px 存，拖动时直接加减，不用来回换单位 */
data class DeskWin(
    val id: Long,
    val key: String,
    val title: String,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
)

/**
 * 仿电脑的窗口层：每个窗口独立存在、可拖、可改大小、可重复打开，只有点 × 才消失。
 * 不拦截底下内容的操作——没窗口的地方点击照旧穿透。
 */
@Composable
fun DesktopLayer(
    wins: List<DeskWin>,
    onMove: (Long, Float, Float) -> Unit,
    onResize: (Long, Float, Float) -> Unit,
    onFocus: (Long) -> Unit,
    onClose: (Long) -> Unit,
    content: @Composable (String) -> Unit
) {
    val palette = LocalPalette.current
    val density = LocalDensity.current

    Box(Modifier.fillMaxSize()) {
        wins.forEachIndexed { index, win ->
            Box(
                Modifier
                    .offset { IntOffset(win.x.roundToInt(), win.y.roundToInt()) }
                    .size(
                        with(density) { win.w.toDp() },
                        with(density) { win.h.toDp() }
                    )
                    .zIndex((index + 1).toFloat())
                    .background(palette.surface, RoundedCornerShape(10.dp))
                    .border(1.dp, palette.accent.copy(alpha = 0.38f), RoundedCornerShape(10.dp))
                    .pointerInput(win.id) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            onMove(win.id, drag.x, drag.y)
                        }
                    }
            ) {
                Column(Modifier.fillMaxSize()) {
                    // 标题栏：按住这里拖
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(palette.surfaceAlt, RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp))
                            .pointerInput(win.id) {
                                detectDragGestures(
                                    onDragStart = { onFocus(win.id) }
                                ) { change, drag ->
                                    change.consume()
                                    onMove(win.id, drag.x, drag.y)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            win.title,
                            fontSize = 12.5.sp,
                            color = palette.onBg,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                        Spacer(Modifier.weight(1f))
                        Box(
                            Modifier
                                .size(26.dp)
                                .clickable { onClose(win.id) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("×", fontSize = 17.sp, color = Color(0xFFFF8A80))
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        content(win.key)
                    }
                }
                // 右下角缩放
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(26.dp)
                        .pointerInput(win.id) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                onResize(win.id, drag.x, drag.y)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("⤢", fontSize = 13.sp, color = palette.accent.copy(alpha = 0.7f))
                }
            }
        }
    }
}

/** 窗口选择面板用的条目 */
data class DeskApp(val key: String, val title: String, val desc: String)

/** 打开哪个窗口：可重复点，同一个开了两个就是两个独立窗口 */
@Composable
fun DeskAppPickerDialog(
    apps: List<DeskApp>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalPalette.current
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        androidx.compose.material3.Surface(color = palette.surfaceAlt, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(14.dp).fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("打开窗口", fontSize = 16.sp, color = palette.onBg, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text("关闭", fontSize = 12.5.sp, color = Color(0xFF8FA5A1), modifier = Modifier.clickable { onDismiss() })
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "窗口能随便拖、随便放大，点 × 才关；同一个可以开好几个。",
                    fontSize = 11.5.sp, color = Color(0xFF7E9693)
                )
                Spacer(Modifier.height(10.dp))
                apps.forEach { app ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPick(app.key) }
                            .padding(vertical = 7.dp)
                    ) {
                        Text(app.title, fontSize = 13.5.sp, color = palette.accent, fontWeight = FontWeight.Medium)
                        Text(app.desc, fontSize = 11.sp, color = Color(0xFF8FA5A1))
                    }
                }
            }
        }
    }
}
