package com.sodecompiler.app.structure

import java.io.File
import java.util.UUID

/**
 * 把当前这套命令方块「在游戏里真正跑一遍」。
 *
 * 基岩版里没有“从外部执行命令方块”的接口，能严格按引擎规则跑的方式只有一种：
 * 把它们写成**行为包里的函数**，进游戏用 /function 触发，函数体里每一条都用
 * `execute rotated <yaw> <pitch> positioned <方块中心> run <命令>` 包起来，
 * 这样 ~ ~ ~ / ^ ^ ^ 的基准、朝向，跟命令方块被红石触发时完全一致。
 *
 * 命令方块自己的模式怎么落到函数里（严格照基岩版）：
 *  - 脉冲：执行一次；
 *  - 循环：函数里执行一次（函数不会周期跑，周期得靠方块本体），注释里标出 TickDelay；
 *  - 连锁：只有被前一块激活才跑 —— 函数里按链序紧跟在前一块后面执行；
 *  - 条件制约：需要前一块执行成功 —— 函数里做不到判断成功，注释标出，顺序仍然紧跟。
 */
object CmdRunner {

    const val PACK = "sode_cmdrun"
    const val FUNC = "sode_run"

    /** 一条要写进函数里的记录 */
    data class Line(val cmd: BedrockCmd.Cmd, val command: String, val note: String)

    private fun center(c: BedrockCmd.Cmd) =
        "%.1f %.1f %.1f".format(c.x + 0.5f, c.y + 0.5f, c.z + 0.5f)

    /** 方块朝向换算成执行者的 yaw / pitch，基岩版 rotated 用的就是这两个 */
    private fun rot(facing: Int): Pair<Int, Int> = when (facing) {
        0 -> 0 to 90      // 下
        1 -> 0 to -90     // 上
        2 -> 180 to 0     // 北
        3 -> 0 to 0       // 南
        4 -> 90 to 0      // 西
        else -> -90 to 0  // 东
    }

    private fun body(c: BedrockCmd.Cmd): String {
        val raw = c.command.trim().removePrefix("/")
        if (raw.isEmpty()) return ""
        val (yaw, pitch) = rot(c.facing)
        return "execute rotated $yaw $pitch positioned ${center(c)} run $raw"
    }

    /**
     * 排序：先把脉冲/循环这些“链头”按坐标排好，再把连锁块挂到指向它的那一块后面。
     * 找不到前驱的连锁块单独放最后一组，注释里说明。
     */
    fun plan(list: List<BedrockCmd.Cmd>): List<Line> {
        val out = ArrayList<Line>()
        val byPos = list.associateBy { Triple(it.x, it.y, it.z) }
        val chain = list.filter { it.mode == BedrockCmd.CHAIN }
        val heads = list.filter { it.mode != BedrockCmd.CHAIN }
            .sortedWith(compareBy({ it.y }, { it.z }, { it.x }))

        fun nextOf(c: BedrockCmd.Cmd): BedrockCmd.Cmd? {
            val f = BedrockCmd.faceVec(c.facing)
            val nx = c.x + f.first
            val ny = c.y + f.second
            val nz = c.z + f.third
            val n = byPos[Triple(nx, ny, nz)] ?: return null
            return if (n.mode == BedrockCmd.CHAIN) n else null
        }

        val used = HashSet<Int>()
        fun walk(c: BedrockCmd.Cmd) {
            if (!used.add(c.id)) return
            val b = body(c)
            if (b.isNotEmpty()) {
                val note = buildString {
                    append(BedrockCmd.MODE_NAME.getOrElse(c.mode) { "?" })
                    if (c.conditional) append(" · 条件制约")
                    if (c.auto) append(" · 始终激活")
                    if (c.mode == BedrockCmd.REPEAT) append(" · 延迟 ${c.delay} tick")
                    append(" · 朝向 ${c.facingName}")
                }
                out.add(Line(c, b, note))
            }
            nextOf(c)?.let { walk(it) }
        }

        heads.forEach { walk(it) }
        chain.filter { it.id !in used }.sortedWith(compareBy({ it.y }, { it.z }, { it.x }))
            .forEach { c ->
                val b = body(c)
                if (b.isNotEmpty()) out.add(Line(c, b, "连锁 · 没找到指向它的方块，单独执行"))
                used.add(c.id)
            }
        return out
    }

    /** 生成 .mcfunction 全文 */
    fun mcfunctions(list: List<BedrockCmd.Cmd>): String = buildString {
        val lines = plan(list)
        appendLine("# 由 SoDecompiler 生成的命令方块执行函数")
        appendLine("# 共 ${list.size} 块：脉冲 ${list.count { it.mode == BedrockCmd.IMPULSE }} / " +
            "循环 ${list.count { it.mode == BedrockCmd.REPEAT }} / 连锁 ${list.count { it.mode == BedrockCmd.CHAIN }}")
        appendLine("# 每条都按方块中心与朝向执行，等价于该命令方块被红石激活一次")
        appendLine()
        if (lines.isEmpty()) {
            appendLine("# 没有可执行的命令")
        }
        lines.forEachIndexed { i, l ->
            appendLine("# [${i + 1}] #${l.cmd.id + 1} (${l.cmd.x}, ${l.cmd.y}, ${l.cmd.z}) ${l.note}")
            appendLine(l.command)
            appendLine()
        }
    }

    /** 只算提示文字，不落盘 */
    fun preview(list: List<BedrockCmd.Cmd>): String {
        val lines = plan(list)
        return "共 ${list.size} 块命令方块，按基岩版规则排成 ${lines.size} 条执行指令"
    }

    /**
     * 装进某一个世界：写行为包 + 在 world_behavior_packs.json 里注册。
     * 返回给人看的结果。
     */
    fun install(worldDir: File, list: List<BedrockCmd.Cmd>): String {
        if (!worldDir.isDirectory) return "世界目录不存在"
        if (!worldDir.canWrite()) return "这个世界目录不可写：先把游戏完全退掉，或换一个存档"
        if (list.isEmpty()) return "还没有命令方块，先加几块再运行"

        val lines = plan(list)
        if (lines.isEmpty()) return "这些命令方块里没有可执行的命令"

        val packDir = File(worldDir, "behavior_packs/$PACK")
        return runCatching {
            File(packDir, "functions").mkdirs()
            val uid = UUID.nameUUIDFromBytes(("sode_cmdrun" + worldDir.name).toByteArray()).toString()
            File(packDir, "manifest.json").writeText(
                """
                {
                  "format_version": 2,
                  "header": {
                    "name": "SoDecompiler 命令执行",
                    "description": "由 SoDecompiler 生成，进游戏输入 /function $FUNC 即可按方块顺序执行一遍",
                    "uuid": "$uid",
                    "version": [1, 0, 0],
                    "min_engine_version": [1, 19, 50]
                  },
                  "modules": [
                    { "type": "data", "uuid": "${UUID.nameUUIDFromBytes(("sode_cmdrun_mod" + worldDir.name).toByteArray())}", "version": [1, 0, 0] }
                  ]
                }
                """.trimIndent()
            )
            File(packDir, "functions/$FUNC.mcfunction").writeText(mcfunctions(list))

            // 注册到世界：保留已有行为包，只补我们这一条
            val reg = File(worldDir, "world_behavior_packs.json")
            val old = if (reg.isFile) reg.readText() else ""
            val entry = """{"pack_id": "$uid", "version": [1, 0, 0]}"""
            val merged = when {
                old.isBlank() -> "[$entry]"
                old.contains(uid) -> old
                old.trim().endsWith("]") -> old.trim().dropLast(1).trimEnd()
                    .let { if (it.endsWith("[")) "$it$entry]" else "$it, $entry]" }
                else -> "[$entry]"
            }
            reg.writeText(merged)

            "已装入世界「${worldDir.name}」\n" +
                "行为包：behavior_packs/$PACK（函数 functions/$FUNC.mcfunction，${lines.size} 条）\n\n" +
                "进游戏后：聊天栏输入  /function $FUNC  回车，就按方块顺序全部执行一遍。\n" +
                "第一次需要这个存档处于「允许作弊 / 开启实验玩法」的存档；函数跑完可以再用 /function 重复跑。"
        }.getOrElse { "写入失败：" + (it.message ?: it.toString()) }
    }

    /** 把函数单独导出成一个文件，方便自己丢进别的行为包 */
    fun exportFunction(list: List<BedrockCmd.Cmd>, dir: File): File? {
        if (!dir.exists()) dir.mkdirs()
        return runCatching {
            val f = File(dir, "$FUNC.mcfunction")
            f.writeText(mcfunctions(list))
            f
        }.getOrNull()
    }
}
