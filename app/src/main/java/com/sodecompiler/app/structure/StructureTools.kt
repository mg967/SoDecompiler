package com.sodecompiler.app.structure

import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtTag

/**
 * 结构文件的只读查询 + 少量可写能力，供 AI 工具层调用。
 * 只依赖 StructureDoc 模型，不碰 Compose。
 */
object StructureTools {

    fun summary(doc: StructureDoc): String {
        val sb = StringBuilder()
        sb.appendLine("文件：${doc.fileName}")
        sb.appendLine("版本：${doc.edition}")
        sb.appendLine("尺寸：${doc.sx} × ${doc.sy} × ${doc.sz}（宽 × 高 × 长）")
        sb.appendLine("方块：${doc.count}（非空气）")
        sb.appendLine("类型：${doc.palette.size}")
        sb.appendLine("方块实体：${doc.entities.size}")
        if (doc.entities.isNotEmpty()) {
            val byType = doc.entities.groupingBy { it.type }.eachCount().entries
                .sortedByDescending { it.value }.take(8)
            sb.appendLine("实体构成：" + byType.joinToString("，") { "${it.key}×${it.value}" })
        }
        // 命令方块里的命令，直接给几条，AI 常问这个
        val cmds = doc.entities.filter { it.props.containsKey("Command") }.take(5)
        if (cmds.isNotEmpty()) {
            sb.appendLine("命令方块示例：")
            cmds.forEach { e ->
                sb.appendLine("  (${e.x},${e.y},${e.z}) ${e.props["Command"]}")
            }
        }
        if (doc.declaredCount >= 0) {
            sb.appendLine("注意：这是 WorldEdit .schematic，方块总量 ${doc.declaredCount}；" +
                "为省内存只保留每列最高的方块用于俯视，深层方块需要原始 Blocks 数组才能查。")
        }
        return sb.toString().trimEnd()
    }

    fun types(doc: StructureDoc, limit: Int): String {
        val map = doc.typeCountMap()
        val total = map.values.sum().coerceAtLeast(1)
        val sb = StringBuilder()
        sb.appendLine("共 ${map.size} 种方块类型：")
        map.entries.sortedByDescending { it.value }.take(limit.coerceIn(1, 40)).forEach { (st, n) ->
            val pct = String.format("%.1f", n * 100.0 / total)
            sb.appendLine("  ${doc.shortName(st)}  $n  ($pct%)")
        }
        return sb.toString().trimEnd()
    }

    fun entities(doc: StructureDoc, filter: String, limit: Int): String {
        if (doc.entities.isEmpty()) return "这个结构里没有方块实体（命令方块、箱子等）"
        val f = filter.trim().lowercase()
        val list = if (f.isEmpty()) doc.entities
        else doc.entities.filter { it.type.lowercase().contains(f) || it.props.keys.any { k -> k.lowercase().contains(f) } }
        if (list.isEmpty()) return "没有匹配「$filter」的方块实体（共 ${doc.entities.size} 个）"
        val sb = StringBuilder()
        sb.appendLine("匹配 ${list.size} 个（全部 ${doc.entities.size} 个）：")
        list.take(limit.coerceIn(1, 80)).forEach { e -> sb.appendLine(formatEntity(e)) }
        if (list.size > limit) sb.appendLine("…还有 ${list.size - limit} 个未列出")
        return sb.toString().trimEnd()
    }

    fun entityAt(doc: StructureDoc, x: Int, y: Int, z: Int): String {
        val e = doc.entities.firstOrNull { it.x == x && it.y == y && it.z == z }
            ?: return "($x,$y,$z) 没有方块实体"
        return formatEntity(e, full = true)
    }

    fun find(doc: StructureDoc, name: String, limit: Int): String {
        val q = name.trim().removePrefix("minecraft:").lowercase()
        if (q.isEmpty()) return "缺少方块名关键字"
        val hits = doc.blocks.filter {
            doc.shortName(it.state).lowercase().contains(q)
        }
        if (hits.isEmpty()) {
            return "没有找到名字包含「$name」的方块" +
                if (doc.declaredCount >= 0) "（schematic 只保留了每列最高方块，深层方块查不到）" else ""
        }
        val sb = StringBuilder()
        sb.appendLine("找到 ${hits.size} 个：")
        hits.take(limit.coerceIn(1, 200)).forEach { b ->
            sb.appendLine("  (${b.x}, ${b.y}, ${b.z})  ${doc.shortName(b.state)}")
        }
        if (hits.size > limit) sb.appendLine("…还有 ${hits.size - limit} 个")
        if (doc.declaredCount >= 0) sb.appendLine("（schematic 只统计每列最高的方块）")
        return sb.toString().trimEnd()
    }

    fun column(doc: StructureDoc, x: Int, z: Int): String {
        if (x !in 0 until doc.sx || z !in 0 until doc.sz) {
            return "坐标超出范围：x 需在 0..${doc.sx - 1}，z 需在 0..${doc.sz - 1}"
        }
        val col = doc.blocks.filter { it.x == x && it.z == z }.sortedBy { it.y }
        if (col.isEmpty()) return "($x,$z) 这一列没有方块"
        val sb = StringBuilder()
        sb.appendLine("($x,$z) 这一列共 ${col.size} 个方块：")
        col.forEach { b -> sb.appendLine("  y=${b.y}  ${doc.shortName(b.state)}") }
        if (doc.declaredCount >= 0) {
            sb.appendLine("（schematic 只保留了最高层，完整一列需要原始 Blocks 数组）")
        }
        return sb.toString().trimEnd()
    }

    /**
     * 修改某个方块实体的命令（通常是命令方块）。
     * 只在内存里改 NBT，用户仍要去 NBT 页保存。
     */
    fun setCommand(doc: NbtDoc, x: Int, y: Int, z: Int, command: String): String {
        val lists = ArrayList<NbtTag.ListTag>()
        val root = doc.root
        (root.entries["TileEntities"] as? NbtTag.ListTag)?.let { lists.add(it) }
        (root.entries["block_entities"] as? NbtTag.ListTag)?.let { lists.add(it) }
        (root.entries["entities"] as? NbtTag.ListTag)?.let { lists.add(it) }
        (root.entries["structure"] as? NbtTag.CompoundTag)?.let { s ->
            (s.entries["block_entities"] as? NbtTag.ListTag)?.let { lists.add(it) }
        }
        if (lists.isEmpty()) return "这个文件里没有方块实体列表，无法修改"

        var hit = 0
        for (l in lists) {
            for (t in l.items) {
                val c = t as? NbtTag.CompoundTag ?: continue
                val pos = posOf(c) ?: continue
                if (pos[0] == x && pos[1] == y && pos[2] == z) {
                    c.entries["Command"] = NbtTag.StringTag(command)
                    hit++
                }
            }
        }
        if (hit == 0) return "($x,$y,$z) 没有找到方块实体，命令没写入"
        return "已把 ($x,$y,$z) 的命令改成：$command\n" +
            "改动只在内存中，请到「NBT」标签页点保存才会写进文件；结构页需要重新打开才会显示新命令。"
    }

    private fun posOf(c: NbtTag.CompoundTag): IntArray? {
        val p = c.entries["pos"] as? NbtTag.ListTag
        if (p != null && p.items.size >= 3) {
            val a = p.items.map { (it as? NbtTag.IntTag)?.v }
            if (a.all { it != null }) return intArrayOf(a[0]!!, a[1]!!, a[2]!!)
        }
        fun n(k: String): Int? = when (val t = c.entries[k]) {
            is NbtTag.IntTag -> t.v
            is NbtTag.ShortTag -> t.v
            is NbtTag.ByteTag -> t.v
            else -> null
        }
        val x = n("x") ?: return null
        val y = n("y") ?: return null
        val z = n("z") ?: return null
        return intArrayOf(x, y, z)
    }

    private fun formatEntity(e: StructureDoc.StructureEntity, full: Boolean = false): String {
        val sb = StringBuilder()
        sb.append("(${e.x},${e.y},${e.z}) ${e.type.removePrefix("minecraft:")}")
        val cmd = e.props["Command"] ?: e.props["command"]
        if (cmd != null) sb.append("\n    命令：$cmd")
        e.props["Text1"]?.let { sb.append("\n    文本1：$it") }
        e.props["CustomName"]?.let { sb.append("\n    名称：$it") }
        e.props["Items"]?.let { sb.append("\n    物品：$it") }
        e.props["items"]?.let { sb.append("\n    物品：$it") }
        if (full) {
            for ((k, v) in e.props) {
                if (k in setOf("Command", "command", "Text1", "CustomName", "Items", "items")) continue
                if (v.isBlank()) continue
                sb.append("\n    $k：$v")
            }
        }
        return sb.toString()
    }
}
