package com.sodecompiler.app.structure

/**
 * 导入前体检：这个结构到底能不能用「机器人逐条发命令」导入。
 *
 * 视频里那种 30 万方块的结构，光看预览很漂亮，但命令数是几万条，
 * 服务器聊天限流下要跑几个小时，中途一定被当成刷屏踢掉 —— 这不是 bug，
 * 是通道选错了。体检的作用就是在点「开始导入」之前把这句话说清楚。
 */
object StructureCheck {

    const val OK = 0
    const val WARN = 1
    const val BAD = 2

    data class Report(
        val level: Int,
        val head: String,
        val lines: List<String>,
        val commands: Int,
        val etaSec: Int
    )

    /**
     * Java 版和基岩版确实写法不同的几个高频 ID（基岩旧名在左，Java 名在右）。
     * 这里只做提示不改数据：基岩 1.21 之后大量 ID 已经和 Java 对齐，
     * 硬改反而会把新版世界写坏，所以只告诉你「这个词可能要换写法」。
     */
    private val BEDROCK_ALIAS = linkedMapOf(
        "stone_bricks" to "stonebrick",
        "mossy_stone_bricks" to "mossy_stonebrick",
        "cracked_stone_bricks" to "cracked_stonebrick",
        "chiseled_stone_bricks" to "chiseled_stonebrick",
        "grass_block" to "grass（1.20.10 以前的基岩）",
        "short_grass" to "grass",
        "wall_sign" to "sign 的挂墙形态，部分版本写法不同"
    )

    fun of(doc: StructureDoc, cfg: McImporter.Config): Report {
        val plan = McImporter.plan(doc, cfg)
        val cmds = plan.lines.size
        val batch = cfg.batch.coerceAtLeast(1)
        val eta = (cmds.toLong() * cfg.intervalMs / batch / 1000L).toInt().coerceAtLeast(0)
        val ents = doc.entities
        val names = doc.palette.map { it.removePrefix("minecraft:") }
        val suspects = BEDROCK_ALIAS.keys.filter { k -> names.any { it == k || it.endsWith("_$k") } }
            .map { k -> "$k → ${BEDROCK_ALIAS[k]}" }

        val lines = ArrayList<String>()
        lines.add("方块 ${fmt(doc.solidCount)} 个，压成 ${fmt(cmds)} 条命令（合并率 ${if (cmds == 0) "-" else "${doc.solidCount / cmds}×" }）")
        lines.add("按每 ${batch} 条歇 ${cfg.intervalMs}ms 算，跑完约 ${dur(eta)}")
        if (ents.isNotEmpty()) {
            lines.add("方块实体 ${ents.size} 个：命令只能放方块本体，里面的内容带不过去")
            ents.take(6).forEach {
                lines.add("  · ${it.type} (${it.x}, ${it.y}, ${it.z})" + if (it.props["Command"] != null) "  有命令" else "")
            }
            if (ents.size > 6) lines.add("  · 还有 ${ents.size - 6} 个…")
        }
        if (suspects.isNotEmpty()) {
            lines.add("可能要在基岩里换写法的 ID（共 ${suspects.size} 类）：")
            suspects.take(6).forEach { lines.add("  · $it") }
        }

        val level = when {
            cmds > 60_000 || eta > 3 * 3600 -> BAD
            cmds > 8_000 || ents.isNotEmpty() || suspects.isNotEmpty() -> WARN
            else -> OK
        }
        val head = when (level) {
            BAD -> "不建议这么导：${fmt(cmds)} 条命令，预计 ${dur(eta)}，服务器会先把你当刷屏踢掉"
            WARN -> "能导但不完整：${fmt(cmds)} 条命令 / 约 ${dur(eta)}" +
                (if (ents.isNotEmpty()) "，${ents.size} 个方块实体的内容会丢" else "")
            else -> "可以导：${fmt(cmds)} 条命令，约 ${dur(eta)}"
        }
        return Report(level, head, lines, cmds, eta)
    }

    private fun fmt(n: Int): String = when {
        n >= 1_000_000 -> String.format("%.1fM", n / 1_000_000.0)
        n >= 10_000 -> String.format("%.1f万", n / 10_000.0)
        else -> n.toString()
    }

    private fun dur(sec: Int): String = when {
        sec >= 3600 -> String.format("%.1f 小时", sec / 3600.0)
        sec >= 60 -> "${sec / 60} 分 ${sec % 60} 秒"
        else -> "$sec 秒"
    }
}
