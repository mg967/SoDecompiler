package com.sodecompiler.app.structure

/**
 * 基岩版命令方块：模型 + 规则校验 + 导出。
 * 只依赖 StructureDoc，不碰 Compose，方便以后被 AI 工具层复用。
 */
object BedrockCmd {

    /** 基岩版命令方块命令长度上限（Java 版是 32500，别搞混） */
    const val MAX_LEN = 32767

    const val IMPULSE = 0
    const val REPEAT = 1
    const val CHAIN = 2

    val MODE_NAME = arrayOf("脉冲", "循环", "连锁")
    val MODE_COLOR = intArrayOf(0xFFE8943D.toInt(), 0xFF9C6ADE.toInt(), 0xFF3DBFA0.toInt())
    val FACING_NAME = arrayOf("下", "上", "北", "南", "西", "东")

    /** facing -> 单位向量 (dx, dy, dz)，基岩版 0下 1上 2北 3南 4西 5东 */
    fun faceVec(f: Int): Triple<Int, Int, Int> = when (f) {
        0 -> Triple(0, -1, 0)
        1 -> Triple(0, 1, 0)
        2 -> Triple(0, 0, -1)
        3 -> Triple(0, 0, 1)
        4 -> Triple(-1, 0, 0)
        5 -> Triple(1, 0, 0)
        else -> Triple(0, 0, -1)
    }

    /** 方块 id 名，按模式 */
    fun blockId(mode: Int): String = when (mode) {
        REPEAT -> "repeating_command_block"
        CHAIN -> "chain_command_block"
        else -> "command_block"
    }

    data class Cmd(
        val id: Int,
        val x: Int,
        val y: Int,
        val z: Int,
        val mode: Int = IMPULSE,
        val conditional: Boolean = false,
        val auto: Boolean = false,
        val facing: Int = 2,
        val command: String = "",
        val delay: Int = 0
    ) {
        val modeName get() = MODE_NAME.getOrElse(mode) { "?" }
        val facingName get() = FACING_NAME.getOrElse(facing) { "?" }
        fun pos() = "($x, $y, $z)"
    }

    data class Issue(val level: Int, val text: String) {
        val mark get() = when (level) { 2 -> "✕"; 1 -> "⚠"; else -> "·" }
    }

    private fun truthy(v: String?): Boolean {
        if (v == null) return false
        val t = v.trim().lowercase()
        return t == "1" || t == "1b" || t == "true"
    }

    /** 从结构里抽出所有命令方块。基岩版模式看方块名，Java 版看 mode 属性。 */
    fun fromDoc(doc: StructureDoc): List<Cmd> =
        doc.entities
            .filter { it.type.lowercase().replace("minecraft:", "").contains("command_block") }
            .mapIndexed { i, e ->
                val bare = e.type.lowercase().replace("minecraft:", "")
                val mode = when {
                    bare.contains("chain") -> CHAIN
                    bare.contains("repeating") -> REPEAT
                    else -> when (e.props["mode"]?.lowercase()) {
                        "chain" -> CHAIN
                        "repeat" -> REPEAT
                        else -> IMPULSE
                    }
                }
                Cmd(
                    id = i, x = e.x, y = e.y, z = e.z,
                    mode = mode,
                    conditional = truthy(e.props["conditional"]),
                    auto = truthy(e.props["auto"]),
                    facing = e.props["facing"]?.toIntOrNull() ?: 2,
                    command = (e.props["Command"] ?: e.props["command"] ?: "").trim(),
                    delay = (e.props["TickDelay"] ?: e.props["delay"])?.toIntOrNull() ?: 0
                )
            }

    /** 按基岩版规则检查一块，返回问题清单（2=错 1=警告 0=提示）。 */
    fun check(c: Cmd, all: List<Cmd>): List<Issue> {
        val out = ArrayList<Issue>()
        val cmd = c.command.trim()

        if (cmd.isEmpty()) out += Issue(2, "命令为空，这个方块不会执行任何东西")
        if (cmd.length > MAX_LEN) out += Issue(2, "命令 ${cmd.length} 字符，超过基岩版上限 $MAX_LEN")
        if (cmd.startsWith("/")) out += Issue(0, "命令方块里第一格不用写 /（写了能跑，但链条之间容易混）")

        if (Regex("^/?execute\\b.*\\brun\\b", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
            out += Issue(1, "execute … run 是 Java 版写法；基岩版 1.19.60 起才支持，老版本要用 execute <目标> <x y z> <命令>")
        if (Regex("^/?data\\s+(merge|get|modify|remove)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
            out += Issue(2, "基岩版没有 /data 命令，这是 Java 版语法")
        if (Regex("@[aeprs]\\[[^\\]]*nbt=", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
            out += Issue(2, "基岩版选择器不支持 nbt=，只有 Java 版有")
        if (Regex("^/?bossbar\\b", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
            out += Issue(1, "基岩版没有 /bossbar")
        if (Regex("^/?team\\b", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
            out += Issue(1, "基岩版没有 /team，队伍请用 /scoreboard 管")
        if (Regex("^/?attribute\\b", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
            out += Issue(1, "基岩版没有 /attribute（只有 Java 版）")

        if (c.conditional && c.mode != CHAIN)
            out += Issue(0, "条件制约主要对连锁方块有意义，脉冲/循环上等于无条件")

        if (c.mode == CHAIN) {
            val v = faceVec(c.facing)
            val px = c.x - v.first
            val py = c.y - v.second
            val pz = c.z - v.third
            val prev = all.firstOrNull { it.id != c.id && it.x == px && it.y == py && it.z == pz }
            if (prev == null)
                out += Issue(1, "连锁方块前面（${c.facingName}侧）没有命令方块，永远不会被触发")
            else {
                if (prev.facing != c.facing)
                    out += Issue(1, "前一块朝「${prev.facingName}」，这块朝「${c.facingName}」，朝向不一致链条会断")
                if (c.conditional && prev.mode == IMPULSE)
                    out += Issue(0, "有条件连锁接在脉冲方块上：脉冲只跑一次，后面这块也只会跑一次")
            }
        }

        if (c.mode == IMPULSE && c.auto)
            out += Issue(0, "脉冲 + 始终开启：放下那一刻会立即执行一次")
        if (c.mode == REPEAT && !c.auto)
            out += Issue(0, "循环 + 需要红石：得一直通电才转，容易看起来像没生效")
        if (c.mode == REPEAT && c.delay == 0)
            out += Issue(0, "循环方块延迟 0：每 tick 跑一次，命令重了会卡")

        val dup = all.count { it.x == c.x && it.y == c.y && it.z == c.z }
        if (dup > 1) out += Issue(2, "同一坐标上有 $dup 个命令方块，只能存在一个")
        if (c.y < -64 || c.y > 320) out += Issue(1, "y=${c.y} 超出基岩版可放范围（-64 ~ 320）")
        if (c.delay < 0 || c.delay > 72000) out += Issue(1, "延迟 ${c.delay} tick 不合理（0 ~ 72000）")
        if (c.conditional && c.mode == CHAIN && all.none { it.mode != CHAIN })
            out += Issue(1, "整组里没有非连锁方块当起始，条件永远判不过")

        return out
    }

    /** 命令清单：给外面导入器 / 手动照着摆。 */
    fun toText(list: List<Cmd>): String = buildString {
        appendLine("# 基岩版命令方块清单 · 共 ${list.size} 个")
        appendLine("# 格式：(坐标) 类型 · 条件 · 红石 · 朝向 · 延迟")
        for (c in list.sortedWith(compareBy({ it.y }, { it.x }, { it.z }))) {
            appendLine()
            appendLine("${c.pos()}  ${c.modeName} · ${if (c.conditional) "有条件" else "无条件"}" +
                " · ${if (c.auto) "始终开启" else "需要红石"} · 朝${c.facingName}" +
                (if (c.delay > 0) " · 延迟 ${c.delay}t" else ""))
            val body = c.command.ifBlank { "（空）" }
            appendLine(body)
        }
    }.trimEnd()

    /** 放方块的命令：坐标和状态都能直接用，命令文本还得进游戏自己粘。 */
    fun toSetblocks(list: List<Cmd>): String = buildString {
        appendLine("# 先把方块摆到位（基岩版 setblock 语法，状态带 conditional_bit / facing_direction）")
        for (c in list.sortedWith(compareBy({ it.y }, { it.x }, { it.z }))) {
            val cube = blockId(c.mode)
            val cond = if (c.conditional) "true" else "false"
            appendLine("/setblock ${c.x} ${c.y} ${c.z} $cube [\"conditional_bit\"=$cond,\"facing_direction\"=${c.facing}]")
        }
    }.trimEnd()
}
