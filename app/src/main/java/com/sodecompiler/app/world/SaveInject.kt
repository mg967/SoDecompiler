package com.sodecompiler.app.world

import com.sodecompiler.app.structure.StructureDoc
import com.sodecompiler.app.structure.StructureExport
import java.io.File

/**
 * 直接把结构写进存档，让游戏自己的结构方块去 Import。
 *
 * 这条路什么辅助功能都不用：不开无障碍、不点屏幕、不渲染、不连服务器、不要 IP。
 * 原理只有一句：Bedrock 的结构方块认 `<世界>/structures/<名字>.mcstructure`，
 * 文件放进去了，游戏里摆个结构方块选「导入」就能读。
 *
 * 唯一的限制（必须说清）：结构方块只能在自己的存档里用，进不了别人的房间。
 * 所以顺序是「先退房 → 在存档里导入 → 再开房」，房主自己的房间才走这一套。
 */
object SaveInject {

    data class World(val dir: File, val name: String, val writable: Boolean, val structures: Int)

    /** 列出所有能写的世界 */
    fun worlds(): List<World> {
        val out = ArrayList<World>()
        for (root in WorldScan.candidateRoots()) {
            for (dir in WorldScan.worldsUnder(root)) {
                val st = File(dir, "structures")
                out.add(
                    World(
                        dir = dir,
                        name = WorldScan.worldName(dir),
                        writable = dir.canWrite(),
                        structures = st.listFiles()?.size ?: 0
                    )
                )
            }
        }
        return out.distinctBy { it.dir.absolutePath }
    }

    /** 写进 <世界>/structures/xx.mcstructure，返回人话结果 */
    fun inject(dir: File, doc: StructureDoc, name: String): String {
        if (!dir.isDirectory) return "世界目录不存在"
        if (!dir.canWrite()) return "这个世界目录不可写（需要用系统文件管理授权，或先把游戏退掉）"
        val safe = name.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifBlank { "sode" }
        val st = File(dir, "structures")
        if (!st.isDirectory && !st.mkdirs()) return "建不了 structures 目录"
        val f = File(st, "$safe.mcstructure")
        return runCatching {
            f.writeBytes(StructureExport.mcstructure(doc))
            "已写入 ${f.absolutePath}（${f.length() / 1024} KB）\n" +
                "游戏里：摆结构方块 → 模式选「加载」 → 点「导入」 → 选 $safe → 点「加载」"
        }.getOrElse { "写入失败：" + (it.message ?: it.toString()) }
    }
}
