package com.sodecompiler.app.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设置里的「AI 掌控手机」区块。
 *
 * 打开总开关时会先弹一次高风险提示：这个模式会持续烧余额、持续拉长对话，
 * 而且是真正的手机控制（点击、开 APP、写任意目录）。用户点「我知道，继续」才生效。
 */
@Composable
fun GuardSection() {
    val ctx = LocalContext.current
    var master by remember { mutableStateOf(Caps.on(ctx, Caps.MASTER)) }
    var operate by remember { mutableStateOf(Caps.on(ctx, Caps.OPERATE)) }
    var tap by remember { mutableStateOf(Caps.on(ctx, Caps.TAP)) }
    var launch by remember { mutableStateOf(Caps.on(ctx, Caps.LAUNCH)) }
    var fs by remember { mutableStateOf(Caps.on(ctx, Caps.FS)) }
    var eyes by remember { mutableStateOf(Caps.on(ctx, Caps.EYES)) }
    var keep by remember { mutableStateOf(Caps.keepAlive(ctx)) }
    var warn by remember { mutableStateOf(false) }
    var eyesHint by remember { mutableStateOf("") }

    fun sync() {
        master = Caps.on(ctx, Caps.MASTER); operate = Caps.on(ctx, Caps.OPERATE)
        tap = Caps.on(ctx, Caps.TAP); launch = Caps.on(ctx, Caps.LAUNCH)
        fs = Caps.on(ctx, Caps.FS); eyes = Caps.on(ctx, Caps.EYES)
        keep = Caps.keepAlive(ctx)
    }

    Column(
        Modifier.fillMaxWidth()
            .background(Color(0xFF3E2723), RoundedCornerShape(10.dp))
            .border(1.dp, Color(0xFFFF7043), RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("🤖", fontSize = 20.sp)
            Spacer(Modifier.width(6.dp))
            Column {
                Text("AI 自主循环 · 自己动手", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFAB91))
                Text("打开 = AI 会一直自己跑下去，并且真的能点你的手机、开 APP、写任意目录", fontSize = 10.sp, color = Color(0xFFFFCCBC))
            }
        }
        Spacer(Modifier.height(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = master,
                onCheckedChange = { v ->
                    if (v) warn = true else {
                        Caps.set(ctx, Caps.MASTER, false)
                        sync()
                    }
                },
                colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFFFF7043))
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    if (master) "已开启：AI 会自己循环、自己操作手机"
                    else "关着：AI 只会聊天回答，不会循环，也碰不到手机",
                    fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    color = if (master) Color(0xFFFFAB91) else Color(0xFFFFCCBC)
                )
                Text(Caps.summary(ctx), fontSize = 9.sp, color = Color(0xFFBCAAA4))
            }
        }

        if (master) {
            Spacer(Modifier.height(4.dp))
            CapRow("允许操作手机（滑动/返回/主页/输入）", operate) {
                operate = it; Caps.set(ctx, Caps.OPERATE, it)
            }
            CapRow("允许模拟用户点击（按坐标点）", tap) {
                tap = it; Caps.set(ctx, Caps.TAP, it)
            }
            CapRow("允许打开其它 APP", launch) {
                launch = it; Caps.set(ctx, Caps.LAUNCH, it)
            }
            CapRow("允许访问手机目录、生成文件并运行", fs) {
                fs = it; Caps.set(ctx, Caps.FS, it)
            }
            CapRow("允许桌面悬浮窗「AI 之眼」", eyes) {
                eyes = it; Caps.set(ctx, Caps.EYES, it)
            }
            Spacer(Modifier.height(6.dp))
            Text("防死亡（一直跑）", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF80DEEA))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = keep, onCheckedChange = {
                    keep = it; Caps.set(ctx, Caps.KEEPALIVE, it)
                })
                Spacer(Modifier.width(6.dp))
                Text(
                    if (keep) "开着：预算用完 / 连续失败都不收尾，自动续命继续跑"
                    else "关着：按 20 步预算走，超了就停下给结论",
                    fontSize = 10.sp, color = Color(0xFFB0BEC5)
                )
            }
            Text(
                "⚠ 开着会持续消耗余额，也会把对话越拉越长，建议只在你盯着的时候开。",
                fontSize = 9.sp, color = Color(0xFFEF9A9A)
            )

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (!eyes) { eyesHint = "先勾选「允许桌面悬浮窗」，再来启动"; return@Button }
                    if (!EyesPickActivity.canOverlay(ctx)) {
                        eyesHint = "还没有悬浮窗权限，正在跳转系统设置…"
                        runCatching {
                            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    } else {
                        runCatching {
                            ctx.startService(Intent(ctx, EyesOverlay::class.java))
                            eyesHint = "已启动 AI 之眼（拖顶部栏可移动，双指缩放）"
                        }.onFailure { eyesHint = "启动失败：${it.message}" }
                    }
                }) { Text("启动 AI 之眼", fontSize = 11.sp) }

                OutlinedButton(onClick = {
                    runCatching { ctx.stopService(Intent(ctx, EyesOverlay::class.java)) }
                    eyesHint = "已关闭悬浮窗"
                }) { Text("关闭", fontSize = 11.sp) }
            }
            if (eyesHint.isNotEmpty()) {
                Text(eyesHint, fontSize = 10.sp, color = Color(0xFF90CAF9))
            }
            Text(
                "AI 之眼里可以直接导入图片（png/jpg/webp）或建模文件（.obj/.stl），" +
                    "单指拖动旋转/平移、双指缩放，顶部 ←－＋→ 复位。",
                fontSize = 9.sp, color = Color(0xFF78909C)
            )
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = Color(0xFF4E342E))
        Spacer(Modifier.height(8.dp))
        Text(
            "🚧 当前正在开发，目前功能不完整：\n" +
                "· 手机操作依赖无障碍服务，部分 ROM（vivo/OPPO）上的点击可能被系统吞掉，只能靠控件点击兜底\n" +
                "· 悬浮窗目前只解析 .obj / .stl，.glb/.gltf 还不支持，高面数模型会掉帧\n" +
                "· 防死亡续跑上限 30 次，跑到上限会停下并要求你介入\n" +
                "· 「AI 看到你操作」目前是共享状态条，还没有真正的屏幕内容回传",
            fontSize = 9.sp, color = Color(0xFFFFB74D)
        )
    }

    if (warn) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("开启前请确认", fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    Text("这个功能会非常消耗你的余额，也会非常消耗对话长度，请谨慎选择。", color = Color(0xFFFF8A65))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "开启后 AI 才能真正操作这台手机：点屏幕、开 APP、读写任意目录、跑生成的脚本，\n" +
                            "并且每一步都会把界面状态喂回给模型——token 消耗会成倍上涨。\n\n" +
                            "建议：只在自己盯着屏幕、并且只让它做具体任务时打开；做完随手关掉。",
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("下一步会让你逐项勾选：是否允许操作手机 / 模拟点击 / 打开 APP / 访问目录并运行 / 悬浮窗。",
                        fontSize = 11.sp, color = Color(0xFFB0BEC5))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    Caps.set(ctx, Caps.MASTER, true)
                    // 默认把「防死亡」也带上，用户仍可关
                    Caps.set(ctx, Caps.KEEPALIVE, true)
                    sync(); warn = false
                }) { Text("我知道，继续") }
            },
            dismissButton = {
                TextButton(onClick = { warn = false }) { Text("先不开") }
            },
            containerColor = Color(0xFF1B2730)
        )
    }
}

/** 整窗的「AI 掌控手机」对话框，聊天页顶栏和设置页都能直接打开 */
@Composable
fun GuardDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            Modifier.fillMaxWidth().fillMaxHeight(0.86f),
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF0D1117)
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AI 掌控手机", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF8A65))
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    GuardSection()
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun CapRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).background(Color(0x22000000), RoundedCornerShape(6.dp)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, fontSize = 11.sp, color = Color(0xFFCFD8DC))
    }
}
