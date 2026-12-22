package com.sodecompiler.app.structure

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Color as AColor
import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtTag
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * 结构文件（Minecraft structure）的统一模型。
 * Java 版：.structure = gzip 包裹的 NBT，palette + blocks(pos/state)
 * 基岩版：.mcstructure = 小端 NBT，structure.block_indices 分层 + block_palette
 */
data class StructureDoc(
    val edition: String,
    val sx: Int,
    val sy: Int,
    val sz: Int,
    /** 调色板里的方块名，下标就是 block.state */
    val palette: List<String>,
    val blocks: List<Block>,
    val fileName: String,
    /** 真实方块总数（.schematic 这种几百万方块时，blocks 只保留每列最高的一个） */
    val declaredCount: Int = -1,
    /** 全量类型计数（state -> 数量）；null 表示按 blocks 现算 */
    val typeCounts: Map<Int, Int>? = null,
    /** 方块实体（命令方块、箱子、告示牌等） */
    val entities: List<StructureEntity> = emptyList(),
    /** 每次打开文件递增，用于让 UI 的重置逻辑不依赖内容相等 */
    val openSeq: Int = 0
) {
    data class Block(val x: Int, val y: Int, val z: Int, val state: Int)

    /** 方块实体：坐标 + 类型 + 关键属性（命令、物品等） */
    data class StructureEntity(
        val x: Int, val y: Int, val z: Int,
        val type: String,
        val props: Map<String, String>
    )

    val count: Int get() = if (declaredCount >= 0) declaredCount else blocks.size

    /** 方块（不含 air）的数量 */
    val solidCount: Int
        get() = if (declaredCount >= 0) declaredCount
        else blocks.count { palette.getOrNull(it.state)?.endsWith("air") != true }

    /** 图例用的类型计数 */
    fun typeCountMap(): Map<Int, Int> = typeCounts ?: blocks.groupingBy { it.state }.eachCount()

    /** 俯视投影：每列取最高的那个方块，索引 = x + z * sx，-1 表示空列 */
    fun topView(): IntArray {
        val out = IntArray(sx * sz) { -1 }
        val topY = IntArray(sx * sz) { Int.MIN_VALUE }
        for (b in blocks) {
            if (b.x < 0 || b.x >= sx || b.z < 0 || b.z >= sz) continue
            val i = b.x + b.z * sx
            if (b.y > topY[i]) {
                topY[i] = b.y
                out[i] = b.state
            }
        }
        return out
    }

    fun paletteColor(state: Int): Int {
        val name = palette.getOrNull(state) ?: return 0xFF424242.toInt()
        return colorOf(name)
    }

    fun shortName(index: Int): String =
        (palette.getOrNull(index) ?: "?").removePrefix("minecraft:")

    /** 方块名 -> 颜色（常见方块给固定色，染色系按颜色词，其余按名字哈希） */
    fun colorOf(name: String): Int {
        FIXED[name]?.let { return it }
        // 染色系：red_wool / lime_stained_glass / cyan_terracotta ...
        val bare = name.removePrefix("minecraft:")
        val dye = DYES.entries.firstOrNull { bare == it.key || bare.startsWith(it.key + "_") || bare.contains("_" + it.key + "_") || bare.endsWith("_" + it.key) }
        if (dye != null) {
            val base = dye.value
            // 统一给不透明色：半透明在 3D 视图里会被后面的方块透出来，视觉上像「方块破洞/透明」
            return AColor.rgb(AColor.red(base), AColor.green(base), AColor.blue(base))
        }
        var h = 0
        for (c in name) h = h * 31 + c.code
        val hue = ((h % 360) + 360) % 360
        return AColor.HSVToColor(floatArrayOf(hue.toFloat(), 0.36f, 0.66f))
    }

    companion object {
        private val DYES: Map<String, Int> = mapOf(
            "white" to 0xFFE9ECEC.toInt(), "orange" to 0xFFF07613.toInt(),
            "magenta" to 0xFFBD44B3.toInt(), "light_blue" to 0xFF3AAFD9.toInt(),
            "yellow" to 0xFFF8C627.toInt(), "lime" to 0xFF70B919.toInt(),
            "pink" to 0xFFED8DAC.toInt(), "gray" to 0xFF3E4447.toInt(),
            "light_gray" to 0xFF8E8E86.toInt(), "cyan" to 0xFF158991.toInt(),
            "purple" to 0xFF792AAC.toInt(), "blue" to 0xFF35399D.toInt(),
            "brown" to 0xFF724728.toInt(), "green" to 0xFF546D1B.toInt(),
            "red" to 0xFFA12722.toInt(), "black" to 0xFF141519.toInt()
        )

        private val FIXED: Map<String, Int> = mapOf(
            "minecraft:air" to 0x00000000,
            "minecraft:cave_air" to 0x00000000,
            "minecraft:water" to 0xFF2E6BB0.toInt(),
            "minecraft:lava" to 0xFFD2691E.toInt(),
            "minecraft:grass_block" to 0xFF4C8B3A.toInt(),
            "minecraft:dirt" to 0xFF8B5A2B.toInt(),
            "minecraft:stone" to 0xFF808080.toInt(),
            "minecraft:cobblestone" to 0xFF6E6E6E.toInt(),
            "minecraft:bedrock" to 0xFF333333.toInt(),
            "minecraft:sand" to 0xFFE0D6A8.toInt(),
            "minecraft:oak_planks" to 0xFFB08D57.toInt(),
            "minecraft:glass" to 0xB399CCDD.toInt(),
            "minecraft:gravel" to 0xFF9E9282.toInt(),
            "minecraft:oak_log" to 0xFF6B4F2A.toInt(),
            "minecraft:oak_leaves" to 0xFF3E7A2E.toInt(),
            "minecraft:stone_bricks" to 0xFF7C7C7C.toInt(),
            "minecraft:stone_brick_stairs" to 0xFF7C7C7C.toInt(),
            "minecraft:mossy_cobblestone" to 0xFF6F7F55.toInt(),
            "minecraft:obsidian" to 0xFF3B2A4A.toInt(),
            "minecraft:grass" to 0xFF4C8B3A.toInt(),
            "minecraft:short_grass" to 0xFF5A9B44.toInt(),
            "minecraft:tall_grass" to 0xFF6BA84E.toInt(),
            "minecraft:fern" to 0xFF5A9B44.toInt(),
            "minecraft:sandstone" to 0xFFDDD3A0.toInt(),
            "minecraft:quartz_block" to 0xFFE8E2D6.toInt(),
            "minecraft:iron_block" to 0xFFD8D8D8.toInt(),
            "minecraft:gold_block" to 0xFFF8E14C.toInt(),
            "minecraft:diamond_block" to 0xFF5CE0DA.toInt(),
            "minecraft:emerald_block" to 0xFF3FD46B.toInt(),
            "minecraft:redstone_block" to 0xFFB9201C.toInt(),
            "minecraft:lapis_block" to 0xFF2E4F9E.toInt(),
            "minecraft:coal_block" to 0xFF232323.toInt(),
            "minecraft:brick_block" to 0xFF97513C.toInt(),
            "minecraft:bricks" to 0xFF97513C.toInt(),
            "minecraft:nether_brick" to 0xFF40202B.toInt(),
            "minecraft:netherrack" to 0xFF7A2222.toInt(),
            "minecraft:soul_sand" to 0xFF4B3A2E.toInt(),
            "minecraft:glowstone" to 0xFFF2D9A0.toInt(),
            "minecraft:ice" to 0xFF9CC3E6.toInt(),
            "minecraft:packed_ice" to 0xFF93B8E2.toInt(),
            "minecraft:snow_block" to 0xFFF2FAFA.toInt(),
            "minecraft:snow" to 0xFFF2FAFA.toInt(),
            "minecraft:clay" to 0xFFA0A6B2.toInt(),
            "minecraft:leaves" to 0xFF3E7A2E.toInt(),
            "minecraft:log" to 0xFF6B4F2A.toInt(),
            "minecraft:planks" to 0xFFB08D57.toInt(),
            "minecraft:spruce_planks" to 0xFF7A5A34.toInt(),
            "minecraft:birch_planks" to 0xFFD8C88C.toInt(),
            "minecraft:dark_oak_planks" to 0xFF4B3520.toInt(),
            "minecraft:wooden_slab" to 0xFFB08D57.toInt(),
            "minecraft:double_wooden_slab" to 0xFFB08D57.toInt(),
            "minecraft:stone_slab" to 0xFF7E7E7E.toInt(),
            "minecraft:double_stone_slab" to 0xFF7E7E7E.toInt(),
            "minecraft:cobblestone_wall" to 0xFF6E6E6E.toInt(),
            "minecraft:end_stone" to 0xFFDBE0A2.toInt(),
            "minecraft:prismarine" to 0xFF63A89E.toInt(),
            "minecraft:sea_lantern" to 0xFFB6D6C9.toInt(),
            "minecraft:hay_block" to 0xFFC09A1C.toInt(),
            "minecraft:wool" to 0xFFE9ECEC.toInt(),
            "minecraft:red_flower" to 0xFFCE3B2A.toInt(),
            "minecraft:yellow_flower" to 0xFFF8C627.toInt(),
            "minecraft:glass_pane" to 0xB399CCDD.toInt(),
            "minecraft:iron_bars" to 0xFF9AA0A6.toInt(),
            "minecraft:ladder" to 0xFF8C6B3C.toInt(),
            "minecraft:bookshelf" to 0xFF9C7C50.toInt(),
            "minecraft:crafting_table" to 0xFF8C6239.toInt(),
            "minecraft:furnace" to 0xFF6B6B6B.toInt(),
            "minecraft:chest" to 0xFF9C7C42.toInt(),
            "minecraft:tnt" to 0xFFD33B28.toInt(),
            "minecraft:melon_block" to 0xFF6BA82E.toInt(),
            "minecraft:pumpkin" to 0xFFD98A1E.toInt(),
            "minecraft:cactus" to 0xFF4E8B34.toInt(),
            "minecraft:sand" to 0xFFE0D6A8.toInt(),
            "minecraft:gravel" to 0xFF9E9282.toInt(),
            "minecraft:bedrock" to 0xFF333333.toInt(),
            "minecraft:torch" to 0xFFFFC84D.toInt(),
            "minecraft:redstone_lamp" to 0xFF9B6B2E.toInt(),
            "minecraft:trapdoor" to 0xFF8C6B3C.toInt(),
            "minecraft:fence" to 0xFF9C7C50.toInt(),
            "minecraft:nether_wart_block" to 0xFF8C1A1A.toInt(),
            "minecraft:magma" to 0xFF8C3A1E.toInt(),
            "minecraft:structure_block" to 0xFFB8A06E.toInt(),
            "minecraft:barrier" to 0xC0FF0000.toInt()
        )
    }
}

object StructureParser {

    /** 只认这两个后缀，避免普通 .nbt（level.dat、存档等）被误判成结构 */
    fun isStructureFile(fileName: String): Boolean {
        val n = fileName.lowercase()
        return n.endsWith(".structure") || n.endsWith(".mcstructure") ||
            n.endsWith(".schematic") || n.endsWith(".schem")
    }

    /** 这个 NBT 是不是结构文件（Java .structure 或基岩 .mcstructure） */
    fun looksLikeStructure(doc: NbtDoc): Boolean = parse(doc) != null

    fun parse(doc: NbtDoc, seq: Int = 0): StructureDoc? {
        return try {
        val root = doc.root
        parseSchematic(doc, root, seq)?.let { return it }
        val size = ints(root.entries["size"]) ?: return null
        if (size.size < 3) return null
        val sx = size[0]
        val sy = size[1]
        val sz = size[2]
        if (sx <= 0 || sy <= 0 || sz <= 0 || sx.toLong() * sy * sz > 64_000_000L) return null

        val javaPalette = root.entries["palette"] as? NbtTag.ListTag
        val javaBlocks = root.entries["blocks"] as? NbtTag.ListTag
        if (javaPalette != null && javaBlocks != null && javaPalette.items.isNotEmpty() && javaBlocks.items.isNotEmpty()) {
            // 结构文件的 palette 每一项都必须带 Name，否则不是真的结构文件
            if (javaPalette.items.any { nameOf(it) == null }) return null
            val names = javaPalette.items.map { nameOf(it) ?: "minecraft:air" }
            val blocks = ArrayList<StructureDoc.Block>(javaBlocks.items.size)
            for (t in javaBlocks.items) {
                val c = t as? NbtTag.CompoundTag ?: return null
                val pos = ints(c.entries["pos"]) ?: return null
                if (pos.size < 3) return null
                val state = (c.entries["state"] as? NbtTag.IntTag)?.v
                    ?: (c.entries["state"] as? NbtTag.ShortTag)?.v
                    ?: 0
                blocks.add(StructureDoc.Block(pos[0], pos[1], pos[2], state))
            }
            val ents = readEntities(root, "block_entities", "entities")
            return StructureDoc(doc.edition, sx, sy, sz, names, blocks, doc.fileName,
                entities = ents, openSeq = seq)
        }

        val structure = root.entries["structure"] as? NbtTag.CompoundTag ?: return null
        val indices = structure.entries["block_indices"] as? NbtTag.ListTag ?: return null
        val paletteRoot = structure.entries["palette"] as? NbtTag.CompoundTag ?: return null
        val def = paletteRoot.entries["default"] as? NbtTag.CompoundTag ?: paletteRoot
        val blockPalette = def.entries["block_palette"] as? NbtTag.ListTag ?: return null
        val names = blockPalette.items.map { nameOf(it) ?: "minecraft:air" }

        val blocks = ArrayList<StructureDoc.Block>()
        val layerCount = minOf(indices.items.size, sy)
        for (y in 0 until layerCount) {
            val layer = indices.items[y] as? NbtTag.ListTag ?: continue
            val cols = minOf(layer.items.size, sx * sz)
            for (i in 0 until cols) {
                val v = (layer.items[i] as? NbtTag.IntTag)?.v ?: -1
                if (v < 0 || v >= names.size) continue
                val x = i % sx
                val z = i / sx
                blocks.add(StructureDoc.Block(x, y, z, v))
            }
        }
        StructureDoc("基岩版", sx, sy, sz, names, blocks, doc.fileName,
            entities = readEntities(structure, "block_entities"), openSeq = seq)
        } catch (t: Throwable) {
            null
        }
    }

    private fun ints(t: NbtTag?): IntArray? = when (t) {
        is NbtTag.ListTag -> t.items.mapNotNull { (it as? NbtTag.IntTag)?.v }.toIntArray()
        is NbtTag.IntArrayTag -> t.v
        else -> null
    }

    private fun nameOf(t: NbtTag?): String? {
        val c = t as? NbtTag.CompoundTag ?: return null
        val n = c.entries["Name"] ?: c.entries["name"] ?: return null
        return (n as? NbtTag.StringTag)?.v
    }

    /** 从某个 compound 里读出方块实体列表（命令方块、箱子等） */
    private fun readEntities(root: NbtTag.CompoundTag, vararg keys: String): List<StructureDoc.StructureEntity> {
        var list: NbtTag.ListTag? = null
        for (k in keys) {
            list = root.entries[k] as? NbtTag.ListTag
            if (list != null) break
        }
        if (list == null || list.items.isEmpty()) return emptyList()
        val out = ArrayList<StructureDoc.StructureEntity>(minOf(list.items.size, 4096))
        for (t in list.items) {
            val c = t as? NbtTag.CompoundTag ?: continue
            val pos = posOf(c) ?: continue
            val id = ((c.entries["id"] ?: c.entries["Id"] ?: c.entries["name"]) as? NbtTag.StringTag)?.v
                ?: "unknown"
            val props = LinkedHashMap<String, String>()
            for ((k, v) in c.entries) {
                if (k == "pos" || k == "x" || k == "y" || k == "z" || k == "id" || k == "Id") continue
                val txt = when (v) {
                    is NbtTag.StringTag -> if (v.v.length > 300) v.v.take(300) + "…" else v.v
                    is NbtTag.IntTag -> v.v.toString()
                    is NbtTag.ShortTag -> v.v.toString()
                    is NbtTag.ByteTag -> v.v.toString()
                    is NbtTag.LongTag -> v.v.toString()
                    is NbtTag.FloatTag -> v.v.toString()
                    is NbtTag.DoubleTag -> v.v.toString()
                    is NbtTag.ListTag -> if (k == "Items" || k == "items") itemsSummary(v) ?: "list[${v.items.size}]"
                    else "list[${v.items.size}]"
                    is NbtTag.CompoundTag -> "compound{${v.entries.keys.joinToString(",").take(120)}}"
                    is NbtTag.ByteArrayTag -> "byte[${v.v.size}]"
                    is NbtTag.IntArrayTag -> "int[${v.v.size}]"
                    is NbtTag.LongArrayTag -> "long[${v.v.size}]"
                    else -> null
                } ?: continue
                props[k] = txt
            }
            out.add(StructureDoc.StructureEntity(pos.first, pos.second, pos.third, id, props))
        }
        return out
    }

    private fun posOf(c: NbtTag.CompoundTag): Triple<Int, Int, Int>? {
        val pos = ints(c.entries["pos"])
        if (pos != null && pos.size >= 3) return Triple(pos[0], pos[1], pos[2])
        val x = numOf(c.entries["x"]) ?: return null
        val y = numOf(c.entries["y"]) ?: return null
        val z = numOf(c.entries["z"]) ?: return null
        return Triple(x, y, z)
    }

    /** 箱子/容器里的物品摘要 */
    private fun itemsSummary(t: NbtTag?): String? {
        val list = t as? NbtTag.ListTag ?: return null
        val parts = ArrayList<String>()
        for (item in list.items.take(10)) {
            val c = item as? NbtTag.CompoundTag ?: continue
            val id = ((c.entries["id"] ?: c.entries["Name"] ?: c.entries["name"]) as? NbtTag.StringTag)?.v ?: continue
            val cnt = numOf(c.entries["Count"] ?: c.entries["count"] ?: c.entries["Damage"]) ?: 1
            val slot = numOf(c.entries["Slot"] ?: c.entries["slot"])
            parts.add(id.removePrefix("minecraft:") + "×" + cnt + (slot?.let { "槽$it" } ?: ""))
        }
        if (parts.isEmpty()) return "0 件物品"
        return parts.joinToString("、") + if (list.items.size > 10) " 等 ${list.items.size} 件" else ""
    }

    private fun numOf(t: NbtTag?): Int? = when (t) {
        is NbtTag.ShortTag -> t.v
        is NbtTag.IntTag -> t.v
        is NbtTag.ByteTag -> t.v
        else -> null
    }

    /**
     * WorldEdit / MCEdit 的 .schematic（根名通常为 Schematic）：
     * Width/Length/Height(short) + Blocks(byte[]) + Data(byte[])，方块是数字 ID。
     * 索引顺序 index = (y * Length + z) * Width + x。
     * 这种文件动辄几百万方块，这里只保留每列最高的一个方块用于俯视，另存全量类型计数。
     */
    private fun parseSchematic(doc: NbtDoc, root: NbtTag.CompoundTag, seq: Int): StructureDoc? {
        val blocksArr = (root.entries["Blocks"] as? NbtTag.ByteArrayTag)?.v ?: return null
        val w = numOf(root.entries["Width"]) ?: return null
        val l = numOf(root.entries["Length"]) ?: return null
        val h = numOf(root.entries["Height"]) ?: return null
        if (w <= 0 || l <= 0 || h <= 0) return null
        // 尺寸必须和数组长度严格自洽，否则不是 schematic（避免误判别的 NBT）
        if (blocksArr.size.toLong() != w.toLong() * l * h) return null

        val dataArr = (root.entries["Data"] as? NbtTag.ByteArrayTag)?.v
        val addArr = (root.entries["AddBlocks"] as? NbtTag.ByteArrayTag)?.v

        val cols = w * l
        val counts = HashMap<Int, Int>(256)
        val palIdx = IntArray(1 shl 16) { -1 }
        val pal = ArrayList<String>(256)
        var solid = 0
        var idx = 0

        // 立方体格子总数决定内存上限；非空气方块通常只占一部分，所以先全收，超限再降级
        val maxKeep = 1_200_000
        var out = ArrayList<StructureDoc.Block>(minOf(w.toLong() * h * l, 300_000L).toInt())
        // 降级时用的「每列最高」缓冲
        val topState = IntArray(cols) { -1 }
        val topY = IntArray(cols) { -1 }

        for (y in 0 until h) {
            for (z in 0 until l) {
                val row = z * w
                for (x in 0 until w) {
                    val raw = blocksArr[idx].toInt() and 0xFF
                    val cur = idx
                    idx++
                    if (raw == 0) continue
                    val meta = if (dataArr != null && cur < dataArr.size) dataArr[cur].toInt() and 0x0F else 0
                    var id = raw
                    if (addArr != null && cur < addArr.size) {
                        val hi = addArr[cur].toInt() and 0x0F
                        if (hi != 0) id = (hi shl 8) or raw
                    }
                    solid++
                    val key = (id shl 4) or meta
                    var st = palIdx[key]
                    if (st < 0) {
                        st = pal.size
                        palIdx[key] = st
                        pal.add(schemName(id, meta))
                    }
                    counts[st] = (counts[st] ?: 0) + 1

                    // 关键：保留全部非空气方块（含地下/内部），否则 3D 只剩一层壳
                    if (out.size <= maxKeep) out.add(StructureDoc.Block(x, y, z, st))
                    val ci = row + x
                    if (y > topY[ci]) {
                        topY[ci] = y
                        topState[ci] = st
                    }
                }
            }
        }
        if (pal.isEmpty()) return null

        // 方块太多（几十万个以上）才退回「每列最高」，避免内存爆掉
        if (out.size > maxKeep) {
            out = ArrayList(cols)
            for (i in 0 until cols) {
                val st = topState[i]
                if (st >= 0) out.add(StructureDoc.Block(i % w, topY[i], i / w, st))
            }
        }
        return StructureDoc("Schematic", w, h, l, pal, out, doc.fileName, solid, counts,
            entities = readEntities(root, "TileEntities", "block_entities", "Entities"),
            openSeq = seq)
    }

    private val DYE_SEQ = arrayOf(
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
        "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
    )

    private fun schemName(id: Int, meta: Int): String {
        val dye = DYE_SEQ.getOrElse(meta) { "white" }
        val n = when (id) {
            1 -> when (meta) {
                1 -> "granite"; 2 -> "polished_granite"; 3 -> "diorite"
                4 -> "polished_diorite"; 5 -> "andesite"; 6 -> "polished_andesite"
                else -> "stone"
            }
            5 -> when (meta) {
                1 -> "spruce_planks"; 2 -> "birch_planks"; 3 -> "jungle_planks"
                4 -> "acacia_planks"; 5 -> "dark_oak_planks"; else -> "oak_planks"
            }
            12 -> if (meta == 1) "red_sand" else "sand"
            17 -> when (meta and 3) {
                1 -> "spruce_log"; 2 -> "birch_log"; 3 -> "jungle_log"; else -> "oak_log"
            }
            18 -> when (meta and 3) {
                1 -> "spruce_leaves"; 2 -> "birch_leaves"; 3 -> "jungle_leaves"; else -> "oak_leaves"
            }
            35 -> dye + "_wool"
            43, 44 -> "stone_slab"
            95 -> dye + "_stained_glass"
            98 -> when (meta) {
                1 -> "infested_stone_bricks"; 2 -> "cracked_stone_bricks"
                3 -> "chiseled_stone_bricks"; else -> "stone_bricks"
            }
            125 -> "oak_planks"
            126 -> "oak_slab"
            159 -> dye + "_terracotta"
            160 -> dye + "_stained_glass_pane"
            171 -> dye + "_carpet"
            179 -> "red_sandstone"
            181, 182 -> "sandstone_slab"
            206 -> "end_stone_bricks"
            in 219..234 -> DYE_SEQ.getOrElse(id - 219) { "white" } + "_shulker_box"
            in 235..250 -> DYE_SEQ.getOrElse(id - 235) { "white" } + "_glazed_terracotta"
            in 251..266 -> DYE_SEQ.getOrElse(id - 251) { "white" } + "_concrete"
            else -> LEGACY[id] ?: "legacy_block_$id"
        }
        return "minecraft:$n"
    }

    /** 1.8~1.12 常用方块数字 ID 表（够覆盖建筑类地图） */
    private val LEGACY: Map<Int, String> = mapOf(
        0 to "air", 1 to "stone", 2 to "grass_block", 3 to "dirt", 4 to "cobblestone",
        5 to "oak_planks", 6 to "oak_sapling", 7 to "bedrock", 8 to "water", 9 to "water",
        10 to "lava", 11 to "lava", 12 to "sand", 13 to "gravel", 14 to "gold_ore",
        15 to "iron_ore", 16 to "coal_ore", 17 to "oak_log", 18 to "oak_leaves",
        19 to "sponge", 20 to "glass", 21 to "lapis_ore", 22 to "lapis_block",
        23 to "dispenser", 24 to "sandstone", 25 to "note_block", 26 to "red_bed",
        27 to "powered_rail", 28 to "detector_rail", 29 to "sticky_piston",
        30 to "cobweb", 31 to "short_grass", 32 to "dead_bush", 33 to "piston",
        34 to "piston_head", 35 to "white_wool", 36 to "moving_piston",
        37 to "yellow_flower", 38 to "red_flower", 39 to "brown_mushroom",
        40 to "red_mushroom", 41 to "gold_block", 42 to "iron_block",
        43 to "stone_slab", 44 to "stone_slab", 45 to "brick_block",
        46 to "tnt", 47 to "bookshelf", 48 to "mossy_cobblestone", 49 to "obsidian",
        50 to "torch", 51 to "fire", 52 to "spawner", 53 to "oak_stairs",
        54 to "chest", 55 to "redstone_wire", 56 to "diamond_ore", 57 to "diamond_block",
        58 to "crafting_table", 59 to "wheat", 60 to "farmland", 61 to "furnace",
        62 to "furnace", 63 to "oak_sign", 64 to "oak_door", 65 to "ladder",
        66 to "rail", 67 to "stone_stairs", 68 to "wall_sign", 69 to "lever",
        70 to "stone_pressure_plate", 71 to "iron_door", 72 to "oak_pressure_plate",
        73 to "redstone_ore", 74 to "redstone_ore", 75 to "redstone_torch",
        76 to "redstone_torch", 77 to "stone_button", 78 to "snow",
        79 to "ice", 80 to "snow_block", 81 to "cactus", 82 to "clay", 83 to "reeds",
        84 to "jukebox", 85 to "oak_fence", 86 to "pumpkin", 87 to "netherrack",
        88 to "soul_sand", 89 to "glowstone", 90 to "nether_portal", 91 to "jack_o_lantern",
        92 to "cake", 93 to "repeater", 94 to "repeater", 95 to "stained_glass",
        96 to "oak_trapdoor", 97 to "infested_stone", 98 to "stone_bricks",
        99 to "brown_mushroom_block", 100 to "red_mushroom_block", 101 to "iron_bars",
        102 to "glass_pane", 103 to "melon_block", 104 to "pumpkin_stem",
        105 to "melon_stem", 106 to "vine", 107 to "oak_fence_gate",
        108 to "brick_stairs", 109 to "stone_brick_stairs", 110 to "mycelium",
        111 to "waterlily", 112 to "nether_brick", 113 to "nether_brick_fence",
        114 to "nether_brick_stairs", 115 to "nether_wart", 116 to "enchanting_table",
        117 to "brewing_stand", 118 to "cauldron", 119 to "end_portal",
        120 to "end_portal_frame", 121 to "end_stone", 122 to "dragon_egg",
        123 to "redstone_lamp", 124 to "redstone_lamp", 125 to "oak_planks",
        126 to "oak_slab", 127 to "cocoa", 128 to "sandstone_stairs",
        129 to "emerald_ore", 130 to "ender_chest", 131 to "tripwire_hook",
        132 to "tripwire", 133 to "emerald_block", 134 to "spruce_stairs",
        135 to "birch_stairs", 136 to "jungle_stairs", 137 to "command_block",
        138 to "beacon", 139 to "cobblestone_wall", 140 to "flower_pot",
        141 to "carrots", 142 to "potatoes", 143 to "oak_button", 144 to "skeleton_skull",
        145 to "anvil", 146 to "trapped_chest", 147 to "light_weighted_pressure_plate",
        148 to "heavy_weighted_pressure_plate", 149 to "comparator", 150 to "comparator",
        151 to "daylight_detector", 152 to "redstone_block", 153 to "quartz_ore",
        154 to "hopper", 155 to "quartz_block", 156 to "quartz_stairs",
        157 to "activator_rail", 158 to "dropper", 159 to "white_terracotta",
        160 to "white_stained_glass_pane", 161 to "acacia_leaves", 162 to "acacia_log",
        163 to "acacia_stairs", 164 to "dark_oak_stairs", 165 to "slime_block",
        166 to "barrier", 167 to "iron_trapdoor", 168 to "prismarine",
        169 to "sea_lantern", 170 to "hay_block", 171 to "white_carpet",
        172 to "terracotta", 173 to "coal_block", 174 to "packed_ice",
        175 to "tall_grass", 176 to "white_banner", 177 to "white_wall_banner",
        178 to "daylight_detector", 179 to "red_sandstone", 180 to "red_sandstone_stairs",
        181 to "stone_slab", 182 to "stone_slab", 183 to "spruce_fence_gate",
        184 to "birch_fence_gate", 185 to "jungle_fence_gate",
        186 to "dark_oak_fence_gate", 187 to "acacia_fence_gate",
        188 to "spruce_fence", 189 to "birch_fence", 190 to "jungle_fence",
        191 to "dark_oak_fence", 192 to "acacia_fence", 193 to "spruce_door",
        194 to "birch_door", 195 to "jungle_door", 196 to "acacia_door",
        197 to "dark_oak_door", 198 to "end_rod", 199 to "chorus_plant",
        200 to "chorus_flower", 201 to "purpur_block", 202 to "purpur_pillar",
        203 to "purpur_stairs", 204 to "purpur_block", 205 to "purpur_slab",
        206 to "end_stone_bricks", 207 to "beetroots", 208 to "dirt_path",
        209 to "end_gateway", 210 to "repeating_command_block",
        211 to "chain_command_block", 212 to "frosted_ice", 213 to "magma",
        214 to "nether_wart_block", 215 to "red_nether_brick",
        216 to "red_nether_brick", 217 to "structure_block", 218 to "observer",
        255 to "structure_block"
    )
}

object StructureRender {

    private const val MAX_PIXELS = 6_000_000L

    /** 明暗调整（保留 alpha，方便玻璃这种半透明方块） */
    fun shade(c: Int, f: Float): Int {
        // 强制不透明：3D 视图里半透明方块会互相透叠，看起来像「有的方块变透明了」
        val a = 0xFF
        val r = (((c shr 16) and 0xFF) * f).toInt().coerceIn(0, 255)
        val g = (((c shr 8) and 0xFF) * f).toInt().coerceIn(0, 255)
        val b = ((c and 0xFF) * f).toInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** 俯视图位图：一格一像素，放大时保持方块锐利感 */
    fun topBitmap(doc: StructureDoc): Bitmap? {
        val top = doc.topView()
        val total = doc.sx.toLong() * doc.sz
        if (total <= 0) return null

        if (total <= MAX_PIXELS) {
            val colors = IntArray(total.toInt())
            for (i in colors.indices) {
                val s = top[i]
                colors[i] = if (s < 0) 0 else doc.paletteColor(s)
            }
            return Bitmap.createBitmap(colors, doc.sx, doc.sz, Bitmap.Config.ARGB_8888)
        }

        // 超大结构按 factor 降采样
        val factor = ceil(sqrt(total.toDouble() / MAX_PIXELS)).toInt().coerceAtLeast(2)
        val ow = (doc.sx / factor).coerceAtLeast(1)
        val oh = (doc.sz / factor).coerceAtLeast(1)
        val colors = IntArray(ow * oh) { -0x1000000 }  // 不透明黑底
        for (z in 0 until oh) {
            for (x in 0 until ow) {
                var s = -1
                for (dz in 0 until factor) {
                    val zz = z * factor + dz
                    if (zz >= doc.sz) break
                    for (dx in 0 until factor) {
                        val xx = x * factor + dx
                        if (xx >= doc.sx) break
                        val v = top[xx + zz * doc.sx]
                        if (v >= 0) { s = v; break }
                    }
                    if (s >= 0) break
                }
                colors[x + z * ow] = if (s < 0) 0 else doc.paletteColor(s)
            }
        }
        return Bitmap.createBitmap(colors, ow, oh, Bitmap.Config.ARGB_8888)
    }
}

/**
 * 实时 3D 体素场景（可自由拖动视角）。
 *
 * 与「只取每列最高方块」不同，这里把**所有方块**的可见面都算出来：
 * 只有贴着邻居被完全挡住的面才丢掉，所以建筑内部空腔、坑洞、屋顶底面都能看见。
 * 面数只和表面面积有关（不会因为方块总数爆炸），因此拖动时仍能实时重画。
 *
 * 每帧按 yaw（左右朝向）/ pitch（上下俯仰）重新投影，所以不是死的 4 个方向。
 */
class VoxelScene(doc: StructureDoc) {

    val sx = doc.sx
    val sy = doc.sy
    val sz = doc.sz

    /** 面朝向：0=+Y 顶面, 1=+X, 2=-X, 3=+Z, 4=-Z（-Y 底面从上方永远看不到，不生成） */
    val n: Int
    private val fx: IntArray
    private val fy: IntArray
    private val fz: IntArray
    private val fdir: ByteArray
    private val fcolor: IntArray
    private val fstate: IntArray
    /** ≤500 方块时贴程序化纹理，超过就只画色块（性能 + 用户要求） */
    val textured: Boolean = doc.count <= 500
    private val palette: List<String> = doc.palette
    private val texVerts = FloatArray(8)
    private val texPaintTop = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = android.graphics.PorterDuffColorFilter(0xFFF2F2F2.toInt(), android.graphics.PorterDuff.Mode.MULTIPLY)
    }
    private val texPaintLeft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = android.graphics.PorterDuffColorFilter(0xFFB4B4B4.toInt(), android.graphics.PorterDuff.Mode.MULTIPLY)
    }
    private val texPaintRight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = android.graphics.PorterDuffColorFilter(0xFF8C8C8C.toInt(), android.graphics.PorterDuff.Mode.MULTIPLY)
    }
    private val texPaintBottom = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = android.graphics.PorterDuffColorFilter(0xFF6E6E6E.toInt(), android.graphics.PorterDuff.Mode.MULTIPLY)
    }
    private val px: FloatArray
    private val py: FloatArray
    private val depth: FloatArray
    private val sortBuf: LongArray
    private val ocx = sx / 2f
    private val ocy = sy / 2f
    private val ocz = sz / 2f
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    /** 顶面面数 / 侧面面数，用于判断是否需要降级绘制 */
    val topFaces: Int
    val sideFaces: Int

    init {
        val vol = sx.toLong() * sy.toLong() * sz.toLong()
        val flat: IntArray? = if (vol in 1..16_000_000L) IntArray(vol.toInt()) { -1 } else null
        val sparse: java.util.HashMap<Long, Int>? = if (flat == null) java.util.HashMap(doc.blocks.size * 2) else null

        fun idx(x: Int, y: Int, z: Int): Long = (y.toLong() * sz + z) * sx + x

        // 空气类方块不参与遮挡、也不画
        val isAir = BooleanArray(doc.palette.size) { i ->
            val n = doc.palette.getOrNull(i).orEmpty()
            n.endsWith("air") || n == "minecraft:void_air" || n == "minecraft:structure_void"
        }
        for (b in doc.blocks) {
            if (b.x < 0 || b.x >= sx || b.y < 0 || b.y >= sy || b.z < 0 || b.z >= sz) continue
            if (isAir.getOrElse(b.state) { false }) continue
            if (flat != null) flat[(((b.y.toLong() * sz) + b.z) * sx + b.x).toInt()] = b.state
            else sparse!![idx(b.x, b.y, b.z)] = b.state
        }

        fun at(x: Int, y: Int, z: Int): Int {
            if (x < 0 || x >= sx || y < 0 || y >= sy || z < 0 || z >= sz) return -1
            return if (flat != null) flat[((y.toLong() * sz + z) * sx + x).toInt()] else (sparse!![idx(x, y, z)] ?: -1)
        }

        val cap = minOf(doc.blocks.size * 4, 320_000)
        val cx = IntArray(cap)
        val cy = IntArray(cap)
        val cz = IntArray(cap)
        val cd = ByteArray(cap)
        val cs = IntArray(cap)
        var k = 0
        for (b in doc.blocks) {
            if (b.x < 0 || b.x >= sx || b.y < 0 || b.y >= sy || b.z < 0 || b.z >= sz) continue
            if (isAir.getOrElse(b.state) { false }) continue
            if (k + 4 > cap) break
            if (at(b.x, b.y + 1, b.z) < 0) {
                cx[k] = b.x; cy[k] = b.y; cz[k] = b.z; cd[k] = 0; cs[k] = b.state; k++
            }
            if (at(b.x + 1, b.y, b.z) < 0) {
                cx[k] = b.x; cy[k] = b.y; cz[k] = b.z; cd[k] = 1; cs[k] = b.state; k++
            }
            if (at(b.x - 1, b.y, b.z) < 0) {
                cx[k] = b.x; cy[k] = b.y; cz[k] = b.z; cd[k] = 2; cs[k] = b.state; k++
            }
            if (at(b.x, b.y, b.z + 1) < 0) {
                cx[k] = b.x; cy[k] = b.y; cz[k] = b.z; cd[k] = 3; cs[k] = b.state; k++
            }
            if (at(b.x, b.y, b.z - 1) < 0) {
                cx[k] = b.x; cy[k] = b.y; cz[k] = b.z; cd[k] = 4; cs[k] = b.state; k++
            }
            // 底面：抬到负俯仰角时能看到，用来检查结构最底盘
            if (at(b.x, b.y - 1, b.z) < 0) {
                cx[k] = b.x; cy[k] = b.y; cz[k] = b.z; cd[k] = 5; cs[k] = b.state; k++
            }
        }
        n = k
        fx = cx.copyOf(k); fy = cy.copyOf(k); fz = cz.copyOf(k)
        fdir = cd.copyOf(k)

        // 颜色表按 palette 预计算一次
        val cache = IntArray(doc.palette.size) { doc.paletteColor(it) }
        fcolor = IntArray(k) { cache.getOrElse(cs[it]) { 0xFF808080.toInt() } }
        fstate = cs.copyOf(k)
        px = FloatArray(k); py = FloatArray(k); depth = FloatArray(k)
        sortBuf = LongArray(k)
        var t = 0
        var sd = 0
        for (i in 0 until k) if (fdir[i].toInt() == 0) t++ else sd++
        topFaces = t
        sideFaces = sd
    }

    /**
     * 绘制。[yawDeg] 左右旋转，[pitchDeg] 上下俯仰（4°~88°），[zoom] 相对铺满画布的倍率。
     * 返回本次实际绘制的面数。
     */
    fun draw(canvas: Canvas, yawDeg: Float, pitchDeg: Float, zoom: Float, w: Float, h: Float, bg: Int): Int {
        canvas.drawColor(bg)
        if (n == 0 || w <= 0f || h <= 0f) return 0

        val yaw = Math.toRadians(yawDeg.toDouble()).toFloat()
        val pitch = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val sn = kotlin.math.sin(yaw)
        val cs = kotlin.math.cos(yaw)
        val sp = kotlin.math.sin(pitch)
        val cp = kotlin.math.cos(pitch)

        // 世界 +X / +Z / +Y 的屏幕单位向量
        val axX = cs;      val axY = -sn * sp
        val azX = sn;      val azY = cs * sp
        val ayY = -cp
        // 深度（越大越靠近相机）
        val dXA = -sn * cp
        val dXZ = cs * cp
        val dXY = sp

        // 视角决定哪些朝向的面是「朝相机」的
        val visPlusX = sn < 0f
        val visPlusZ = cs > 0f

        // 第一遍：投影（未缩放）+ 实际内容包围盒，让画面尽量占满
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var used = 0
        for (i in 0 until n) {
            val d = fdir[i].toInt()
            val visible = when (d) {
                0 -> sp > 0f        // 顶面：从上方看才可见
                1 -> visPlusX
                2 -> !visPlusX
                3 -> visPlusZ
                4 -> !visPlusZ
                else -> sp < 0f     // 底面：抬到下方才可见
            }
            if (!visible) continue

            val rx = fx[i] - ocx
            val ry = fy[i] - ocy
            val rz = fz[i] - ocz
            val vx = rx * axX + rz * azX
            val vy = rx * axY + rz * azY + ry * ayY
            px[i] = vx
            py[i] = vy
            depth[i] = rx * dXA + rz * dXZ + ry * dXY
            if (vx < minX) minX = vx
            if (vx > maxX) maxX = vx
            if (vy < minY) minY = vy
            if (vy > maxY) maxY = vy
            // 24 位量化 + 20 位索引：深度差 0.0005 就能区分，远不会饱和
            val q = ((depth[i] + 4096f) * 2000f).toLong().coerceIn(0L, 0xFFFFFFL)
            sortBuf[used] = (q shl 20) or i.toLong()
            used++
        }
        if (used == 0) return 0

        // 每个方块在屏幕上最多占 2 个单位宽、1 个单位高，留 1.5 余量
        val spanX = (maxX - minX + 3f).coerceAtLeast(1f)
        val spanY = (maxY - minY + 2.5f).coerceAtLeast(spanX * 0.12f)
        val scale = minOf(w / spanX, h / spanY) * zoom * 0.96f
        val offX = w / 2f - (minX + maxX) / 2f * scale
        val offY = h / 2f - (minY + maxY) / 2f * scale

        val aX = axX * scale; val aY = axY * scale
        val zX = azX * scale; val zY = azY * scale
        val yX = 0f;          val yY = ayY * scale
        val tiny = scale < 2.0f

        java.util.Arrays.sort(sortBuf, 0, used)

        for (k in 0 until used) {
            val i = (sortBuf[k] and 0xFFFFFL).toInt()
            val dirI = fdir[i].toInt()
            if (tiny && dirI != 0 && dirI != 5) continue
            val x0 = px[i] * scale + offX; val y0 = py[i] * scale + offY
            val base = fcolor[i]

            if (textured) {
                // 小结构：用程序化纹理贴到四边形上
                val bmp = StructureTexture.of(palette.getOrNull(fstate[i]) ?: "stone", base)
                val c = faceCorners(dirI, x0, y0, aX, aY, zX, zY, yX, yY)
                // drawBitmapMesh 需要 (左上, 右上, 左下, 右下)
                texVerts[0] = c[0]; texVerts[1] = c[1]
                texVerts[2] = c[2]; texVerts[3] = c[3]
                texVerts[4] = c[6]; texVerts[5] = c[7]
                texVerts[6] = c[4]; texVerts[7] = c[5]
                val tp = when (dirI) {
                    0 -> texPaintTop
                    5 -> texPaintBottom
                    1, 2 -> texPaintLeft
                    else -> texPaintRight
                }
                canvas.drawBitmapMesh(bmp, 1, 1, texVerts, 0, null, 0, tp)
                continue
            }

            path.reset()
            when (dirI) {
                0 -> { // 顶面 (+Y)
                    paint.color = StructureRender.shade(base, 1.05f)
                    path.moveTo(x0, y0 + yY); path.lineTo(x0 + aX, y0 + aY + yY)
                    path.lineTo(x0 + aX + zX, y0 + aY + zY + yY); path.lineTo(x0 + zX, y0 + zY + yY)
                }
                1 -> { // +X
                    paint.color = StructureRender.shade(base, 0.72f)
                    path.moveTo(x0 + aX, y0 + aY); path.lineTo(x0 + aX + yX, y0 + aY + yY)
                    path.lineTo(x0 + aX + zX + yX, y0 + aY + zY + yY); path.lineTo(x0 + aX + zX, y0 + aY + zY)
                }
                2 -> { // -X
                    paint.color = StructureRender.shade(base, 0.72f)
                    path.moveTo(x0, y0); path.lineTo(x0 + zX, y0 + zY)
                    path.lineTo(x0 + zX + yX, y0 + zY + yY); path.lineTo(x0 + yX, y0 + yY)
                }
                3 -> { // +Z
                    paint.color = StructureRender.shade(base, 0.52f)
                    path.moveTo(x0 + zX, y0 + zY); path.lineTo(x0 + aX + zX, y0 + aY + zY)
                    path.lineTo(x0 + aX + zX + yX, y0 + aY + zY + yY); path.lineTo(x0 + zX + yX, y0 + zY + yY)
                }
                4 -> { // -Z
                    paint.color = StructureRender.shade(base, 0.52f)
                    path.moveTo(x0, y0); path.lineTo(x0 + yX, y0 + yY)
                    path.lineTo(x0 + aX + yX, y0 + aY + yY); path.lineTo(x0 + aX, y0 + aY)
                }
                else -> { // -Y 底面
                    paint.color = StructureRender.shade(base, 0.42f)
                    path.moveTo(x0, y0); path.lineTo(x0 + aX, y0 + aY)
                    path.lineTo(x0 + aX + zX, y0 + aY + zY); path.lineTo(x0 + zX, y0 + zY)
                }
            }
            path.close()
            canvas.drawPath(path, paint)
        }
        return used
    }

    /** 返回某个朝向面的四个顶点（顺时针：左上、右上、右下、左下），用于纹理贴图 */
    private fun faceCorners(
        dir: Int, x0: Float, y0: Float,
        aX: Float, aY: Float, zX: Float, zY: Float, yX: Float, yY: Float
    ): FloatArray {
        val v = FloatArray(8)
        when (dir) {
            0 -> { // +Y 顶面
                v[0] = x0; v[1] = y0 + yY
                v[2] = x0 + aX; v[3] = y0 + aY + yY
                v[4] = x0 + aX + zX; v[5] = y0 + aY + zY + yY
                v[6] = x0 + zX; v[7] = y0 + zY + yY
            }
            1 -> { // +X
                v[0] = x0 + aX; v[1] = y0 + aY
                v[2] = x0 + aX + yX; v[3] = y0 + aY + yY
                v[4] = x0 + aX + zX + yX; v[5] = y0 + aY + zY + yY
                v[6] = x0 + aX + zX; v[7] = y0 + aY + zY
            }
            2 -> { // -X
                v[0] = x0; v[1] = y0
                v[2] = x0 + zX; v[3] = y0 + zY
                v[4] = x0 + zX + yX; v[5] = y0 + zY + yY
                v[6] = x0 + yX; v[7] = y0 + yY
            }
            3 -> { // +Z
                v[0] = x0 + zX; v[1] = y0 + zY
                v[2] = x0 + aX + zX; v[3] = y0 + aY + zY
                v[4] = x0 + aX + zX + yX; v[5] = y0 + aY + zY + yY
                v[6] = x0 + zX + yX; v[7] = y0 + zY + yY
            }
            4 -> { // -Z
                v[0] = x0; v[1] = y0
                v[2] = x0 + yX; v[3] = y0 + yY
                v[4] = x0 + aX + yX; v[5] = y0 + aY + yY
                v[6] = x0 + aX; v[7] = y0 + aY
            }
            else -> { // -Y 底面
                v[0] = x0; v[1] = y0
                v[2] = x0 + aX; v[3] = y0 + aY
                v[4] = x0 + aX + zX; v[5] = y0 + aY + zY
                v[6] = x0 + zX; v[7] = y0 + zY
            }
        }
        return v
    }
}
