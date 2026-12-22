package com.sodecompiler.app.world

import com.sodecompiler.app.nbt.NbtDoc
import com.sodecompiler.app.nbt.NbtFile
import com.sodecompiler.app.nbt.NbtTag
import com.sodecompiler.app.structure.StructureDoc
import com.sodecompiler.app.structure.StructureExport
import com.sodecompiler.app.structure.StructureParser
import java.io.File

/**
 * 存档扫描：把「世界文件夹里到底有哪些 NBT 数据、结构能不能拿出来」一次问清楚。
 *
 * 两类来源：
 *  1) 目录里的独立文件：level.dat / *.dat / *.nbt / *.mcstructure / *.schematic（网易版也会往这里丢）
 *  2) LevelDB（db/）：结构模板没做成文件，而是存在 db 里的 structuretemplate_* 键里，
 *     这是「结构在存档里、但翻遍文件夹找不到」的真正原因，得直接读库。
 */
object WorldScan {

    /** 一个被识别出来的东西 */
    data class Hit(
        val name: String,
        val kind: String,          // 结构 / 存档 / 区块 / NBT / 未识别
        val source: String,        // 文件路径 或 "存档库（db）"
        val sizeBytes: Int,
        val doc: NbtDoc?,
        val structure: StructureDoc?,
        val raw: ByteArray
    )

    private val NBT_EXT = listOf(".dat", ".nbt", ".mcstructure", ".structure", ".schematic", ".schem", ".dat_old")

    /** 常见的存档根目录（网易先，基岩后） */
    fun candidateRoots(): List<File> {
        val base = "/storage/emulated/0"
        val list = listOf(
            "$base/Android/data/com.netease.x19/files/minecraftWorlds",
            "$base/Android/data/com.netease.x19/files/games/com.netease/minecraftWorlds",
            "$base/Android/data/com.netease.x19/files/games/minecraftWorlds",
            "$base/Android/data/com.netease.x19/files/minecraftpe/minecraftWorlds",
            "$base/Android/data/com.netease.x19/files/minecraftpe/games/com.netease/minecraftWorlds",
            "$base/games/com.netease/minecraftWorlds",
            "$base/minecraftWorlds",
            "$base/Android/data/com.mojang.minecraftpe/files/games/com.mojang/minecraftWorlds",
            "$base/games/com.mojang/minecraftWorlds",
            "$base/minecraftWorlds"
        )
        return list.map { File(it) }.filter { it.isDirectory }
    }

    /** 在某个根目录下找世界文件夹：有 db/ 或 level.dat 的就算 */
    fun worldsUnder(root: File): List<File> {
        val out = ArrayList<File>()
        fun probe(dir: File, depth: Int) {
            if (depth > 3 || out.size > 200) return
            val hasDb = File(dir, "db").isDirectory
            val hasLevel = File(dir, "level.dat").isFile ||
                File(dir, "levelname.txt").isFile ||
                File(dir, "world_icon.jpeg").isFile
            if (hasDb || hasLevel) out.add(dir)
            val kids = dir.listFiles() ?: return
            for (k in kids) {
                if (!k.isDirectory) continue
                if (k.name.startsWith(".")) continue
                if (k.name == "db") continue
                probe(k, depth + 1)
            }
        }
        probe(root, 0)
        return out
    }

    /** 世界名：优先读 levelname.txt，没有就用文件夹名 */
    fun worldName(dir: File): String {
        runCatching {
            val lf = File(dir, "levelname.txt")
            if (lf.isFile) {
                val t = lf.readText().trim()
                if (t.length in 1..40) return t
            }
        }
        return dir.name
    }

    /**
     * 扫一个世界。结构优先，其次是普通 NBT。总量控制在几百条以内，别在手机上把内存吃满。
     */
    fun scan(world: File, sizeCap: Long = 48L * 1024 * 1024): List<Hit> {
        val hits = ArrayList<Hit>()
        val dbDir = File(world, "db").takeIf { it.isDirectory } ?: world.takeIf {
            it.listFiles()?.any { f -> f.name.endsWith(".ldb") } == true
        }

        // 1) db 里的结构模板
        if (dbDir != null) {
            var dbStructures = 0
            runCatching {
                LevelDb.readByPrefix(dbDir, "structuretemplate") { key, value ->
                    dbStructures++
                    if (hits.size < 300) {
                        val doc = NbtFile.parse(value)
                        val st = doc?.let { StructureParser.parse(it) }
                        hits.add(
                            Hit(
                                name = key.removePrefix("structuretemplate_").ifBlank { key },
                                kind = if (st != null) "结构（存档库）" else "存档库数据",
                                source = "存档库（${dbDir.parentFile?.name ?: "db"}/db）",
                                sizeBytes = value.size,
                                doc = doc,
                                structure = st,
                                raw = value
                            )
                        )
                    }
                }
            }
            // 有些版本（含网易某些分支）不叫 structuretemplate，兜底再按 structure 前缀捞一遍
            if (dbStructures == 0) {
                runCatching {
                    LevelDb.readByPrefix(dbDir, "structure") { key, value ->
                        if (hits.size < 300 && !key.startsWith("structuretemplate")) {
                            val doc = NbtFile.parse(value)
                            val st = doc?.let { StructureParser.parse(it) }
                            if (st != null) {
                                hits.add(
                                    Hit(
                                        name = key.substringAfterLast('_', key),
                                        kind = "结构（存档库）",
                                        source = "存档库（${dbDir.parentFile?.name ?: "db"}/db）",
                                        sizeBytes = value.size,
                                        doc = doc,
                                        structure = st,
                                        raw = value
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2) 目录里的 NBT 类型文件
        val stack = ArrayDeque<File>()
        stack.add(world)
        var walked = 0
        while (stack.isNotEmpty() && walked < 400) {
            val dir = stack.removeFirst()
            val kids = dir.listFiles() ?: continue
            for (f in kids) {
                if (f.isDirectory) {
                    if (f.name == "db" || f.name.startsWith(".")) continue
                    if (dir == world || f.name in setOf("structures", "behavior_packs", "resource_packs", "netease")) {
                        stack.add(f)
                    }
                    continue
                }
                walked++
                val l = f.name.lowercase()
                if (!NBT_EXT.any { l.endsWith(it) }) continue
                if (f.length() > sizeCap) continue
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
                val doc = NbtFile.parse(bytes) ?: continue
                val st = StructureParser.parse(doc, hits.size)
                hits.add(
                    Hit(
                        name = f.name,
                        kind = when {
                            st != null -> "结构（文件）"
                            doc.root.entries.containsKey("Level") -> "区块数据"
                            doc.root.entries.containsKey("Data") -> "存档数据"
                            else -> "NBT"
                        },
                        source = f.absolutePath,
                        sizeBytes = bytes.size,
                        doc = doc,
                        structure = st,
                        raw = bytes
                    )
                )
            }
        }
        // 结构排前面，同类型按体积降序
        return hits.sortedWith(compareBy({ if (it.structure != null) 0 else 1 }, { -it.sizeBytes }))
    }

    /** 默认导出目录：公共存储优先，写不进去再退到 App 私有目录 */
    fun exportDir(fallback: File): File {
        val pub = File("/storage/emulated/0/SoDecompiler/structures")
        val dir = runCatching {
            if (!pub.exists()) pub.mkdirs()
            if (pub.isDirectory && pub.canWrite()) pub else fallback
        }.getOrDefault(fallback)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * 把一个结构 Hit 导出：原样 .mcstructure（能直接给导入器 / 行为包）+ Java .nbt（服务器 /place template）。
     * 返回写出来的文件。
     */
    fun export(hit: Hit, dir: File): List<File> {
        val st = hit.structure ?: return emptyList()
        val base = hit.name.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "structure" }.take(60)
        val out = ArrayList<File>()
        runCatching {
            val mc = File(dir, "$base.mcstructure")
            mc.writeBytes(StructureExport.mcstructure(st))
            out.add(mc)
        }
        runCatching {
            val jn = File(dir, "$base.nbt")
            jn.writeBytes(StructureExport.javaNbt(st))
            out.add(jn)
        }
        return out
    }

    /** 是不是「看着像结构但解析不出来」——给面板显示人话提示 */
    fun explain(hit: Hit): String {
        if (hit.structure != null) {
            val st = hit.structure
            return "${st.sx}×${st.sy}×${st.sz}，方块 ${st.count}"
        }
        val root = hit.doc?.root ?: return "不是 NBT"
        val keys = root.entries.keys.joinToString(" ")
        return "根键：$keys"
    }
}
