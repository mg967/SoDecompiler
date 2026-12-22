package com.sodecompiler.app.structure

import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtFile
import com.sodecompiler.app.nbt.NbtTag
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 导出成「原版结构文件 / 数据包」——这就是主流导入器（Litematica / WorldEdit / mcschematic）
 * 的做法：不直连服务器，只产出文件，由服务器端一条命令放进去。
 * 好处：不需要 IP:端口、不需要机器人账号、不需要 OP，服主/管理把包丢进 datapacks 就行。
 */
object StructureExport {

    /** 结构内最小角，导出时把坐标归到 0 起点 */
    private fun minCorner(doc: StructureDoc): IntArray {
        var mx = Int.MAX_VALUE; var my = Int.MAX_VALUE; var mz = Int.MAX_VALUE
        for (b in doc.blocks) {
            if (b.x < mx) mx = b.x
            if (b.y < my) my = b.y
            if (b.z < mz) mz = b.z
        }
        if (mx == Int.MAX_VALUE) return intArrayOf(0, 0, 0)
        return intArrayOf(mx, my, mz)
    }

    /**
     * Java 1.13+ 结构文件（.nbt），gzip 包裹。
     * 放到 world/generated/minecraft/structures/<名字>.nbt 后，
     * 游戏里 /place template minecraft:<名字> x y z 就能整块放下去。
     */
    fun javaNbt(doc: StructureDoc, dataVersion: Int = 3700): ByteArray {
        val (mx, my, mz) = minCorner(doc).let { Triple(it[0], it[1], it[2]) }
        val root = NbtTag.CompoundTag(LinkedHashMap())
        root.entries["DataVersion"] = NbtTag.IntTag(dataVersion)
        root.entries["size"] = NbtTag.ListTag(
            3, mutableListOf(NbtTag.IntTag(doc.sx), NbtTag.IntTag(doc.sy), NbtTag.IntTag(doc.sz))
        )
        val palette = NbtTag.ListTag(10, mutableListOf())
        for (name in doc.palette) {
            val c = NbtTag.CompoundTag(LinkedHashMap())
            c.entries["Name"] = NbtTag.StringTag(if (name.contains(":")) name else "minecraft:$name")
            palette.items.add(c)
        }
        root.entries["palette"] = palette
        val blocks = NbtTag.ListTag(10, mutableListOf())
        for (b in doc.blocks) {
            val c = NbtTag.CompoundTag(LinkedHashMap())
            c.entries["pos"] = NbtTag.ListTag(
                3, mutableListOf(
                    NbtTag.IntTag(b.x - mx), NbtTag.IntTag(b.y - my), NbtTag.IntTag(b.z - mz)
                )
            )
            c.entries["state"] = NbtTag.IntTag(b.state)
            blocks.items.add(c)
        }
        root.entries["blocks"] = blocks
        root.entries["entities"] = NbtTag.ListTag(10, mutableListOf())
        val nbt = NbtDoc(
            root = root,
            rootName = "",
            littleEndian = false,
            varintStrings = false,
            compression = NbtDoc.Compression.GZIP
        )
        return NbtFile.encode(nbt)
    }

    /**
     * 基岩版 / 网易版结构文件（.mcstructure）：小端 NBT，不压缩。
     * 这就是「存档里翻出来的 structuretemplate_ 原样物」的落地格式，直接丢进
     * 行为包 structures/ 或用导入器打开都行。
     */
    fun mcstructure(doc: StructureDoc): ByteArray {
        val sx = doc.sx.coerceAtLeast(1)
        val sy = doc.sy.coerceAtLeast(1)
        val sz = doc.sz.coerceAtLeast(1)
        val root = NbtTag.CompoundTag(LinkedHashMap())
        root.entries["format_version"] = NbtTag.IntTag(1)
        root.entries["size"] = NbtTag.ListTag(
            3, mutableListOf(NbtTag.IntTag(sx), NbtTag.IntTag(sy), NbtTag.IntTag(sz))
        )
        root.entries["structure_world_origin"] = NbtTag.ListTag(
            3, mutableListOf(NbtTag.IntTag(0), NbtTag.IntTag(0), NbtTag.IntTag(0))
        )
        val structure = NbtTag.CompoundTag(LinkedHashMap())
        // block_indices：每个 y 层一条，索引 x + z * sx，-1 表示这一层是空气
        val indices = NbtTag.ListTag(9, mutableListOf())
        for (y in 0 until sy) {
            val layer = NbtTag.ListTag(3, mutableListOf())
            val arr = IntArray(sx * sz) { -1 }
            for (b in doc.blocks) {
                if (b.y != y) continue
                if (b.x < 0 || b.x >= sx || b.z < 0 || b.z >= sz) continue
                arr[b.x + b.z * sx] = b.state
            }
            for (v in arr) layer.items.add(NbtTag.IntTag(v))
            indices.items.add(layer)
        }
        structure.entries["block_indices"] = indices

        val paletteRoot = NbtTag.CompoundTag(LinkedHashMap())
        val default = NbtTag.CompoundTag(LinkedHashMap())
        val blockPalette = NbtTag.ListTag(10, mutableListOf())
        for (name in doc.palette) {
            val c = NbtTag.CompoundTag(LinkedHashMap())
            c.entries["name"] = NbtTag.StringTag(if (name.contains(":")) name else "minecraft:$name")
            c.entries["states"] = NbtTag.CompoundTag(LinkedHashMap())
            c.entries["version"] = NbtTag.IntTag(17959425)
            blockPalette.items.add(c)
        }
        default.entries["block_palette"] = blockPalette
        default.entries["block_position_data"] = NbtTag.CompoundTag(LinkedHashMap())
        paletteRoot.entries["default"] = default
        structure.entries["palette"] = paletteRoot
        root.entries["structure"] = structure

        val nbt = NbtDoc(
            root = root,
            rootName = "",
            littleEndian = true,
            varintStrings = false,
            compression = NbtDoc.Compression.NONE
        )
        return NbtFile.encode(nbt)
    }

    /** 数据包 zip：整包丢进存档的 datapacks/ 目录，/reload 之后
     * /place template sode:struct x y z 直接放。
     */
    fun datapack(doc: StructureDoc, ns: String = "sode", name: String = "struct"): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("pack.mcmeta"))
            z.write("""{"pack":{"pack_format":15,"description":"SoDecompiler structure import"}}""".toByteArray())
            z.closeEntry()
            z.putNextEntry(ZipEntry("data/$ns/structures/$name.nbt"))
            z.write(javaNbt(doc))
            z.closeEntry()
        }
        return out.toByteArray()
    }

    /** 面板上要显示的那两行命令 */
    fun placeCommands(ns: String = "sode", name: String = "struct"): String =
        "/reload\n/place template $ns:$name ~ ~ ~"
}
