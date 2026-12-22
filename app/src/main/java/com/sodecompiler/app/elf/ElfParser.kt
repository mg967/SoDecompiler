package com.sodecompiler.app.elf

import java.nio.ByteBuffer
import java.nio.ByteOrder

class ElfParseException(message: String) : Exception(message)

object ElfParser {

    private const val SHT_NULL = 0
    private const val SHT_SYMTAB = 2
    private const val SHT_STRTAB = 3
    private const val SHT_DYNSYM = 11
    private const val SHT_DYNAMIC = 6

    private const val DT_NULL = 0L
    private const val DT_NEEDED = 1L
    private const val DT_SONAME = 14L
    private const val DT_STRTAB = 5L
    private const val DT_STRSZ = 10L
    private const val DT_SYMTAB = 6L
    private const val DT_SYMENT = 11L

    fun parse(data: ByteArray): ElfFile {
        if (data.size < 64) throw ElfParseException("File too small to be ELF")
        val magic = data[0].toInt() and 0xff == 0x7f &&
                data[1] == 'E'.code.toByte() &&
                data[2] == 'L'.code.toByte() &&
                data[3] == 'F'.code.toByte()
        if (!magic) throw ElfParseException("Not an ELF file (bad magic)")

        val eiClass = data[4].toInt()
        val eiData = data[5].toInt()
        val is64 = eiClass == 2
        val little = eiData == 1
        if (eiClass != 1 && eiClass != 2) throw ElfParseException("Unknown ELF class $eiClass")
        if (eiData != 1 && eiData != 2) throw ElfParseException("Unknown ELF data encoding $eiData")

        val buf = ByteBuffer.wrap(data).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)

        // e_ident[16]
        buf.position(16)
        val eType = buf.short.toInt() and 0xffff
        val machine = buf.short.toInt() and 0xffff
        buf.int // e_version
        val entry = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
        val phoff = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
        val shoff = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
        buf.int // e_flags
        buf.short // e_ehsize
        buf.short // e_phentsize
        buf.short // e_phnum
        buf.short // e_shentsize
        val shnum = buf.short.toInt() and 0xffff
        val shstrndx = buf.short.toInt() and 0xffff

        // Sections
        val sections = ArrayList<Section>(shnum.coerceAtLeast(0))
        if (shoff != 0L && shnum > 0) {
            for (i in 0 until shnum) {
                val base = shoff + (if (is64) 64L else 40L) * i
                if (base + (if (is64) 64 else 40) > data.size) break
                buf.position(base.toInt())
                val nameOff = buf.int
                val type = buf.int
                val flags = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                val addr = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                val offset = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                val size = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                val link = buf.int
                val info = buf.int
                val align = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                val entSize = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                sections.add(Section("", type, flags, addr, offset, size, link, info, align, entSize))
            }
        }

        // Resolve section names via shstrtab
        if (shstrndx in sections.indices) {
            val shstr = sections[shstrndx]
            val nameOffsets = ArrayList<Int>(sections.size)
            if (shoff != 0L && shnum > 0) {
                for (i in 0 until shnum) {
                    buf.position((shoff + (if (is64) 64L else 40L) * i).toInt())
                    nameOffsets.add(buf.int)
                }
            }
            sections.forEachIndexed { i, s ->
                val no = nameOffsets.getOrNull(i) ?: 0
                val name = readStr(data, shstr.offset + no)
                sections[i] = s.copy(name = name)
            }
        }

        // Load symbol tables
        fun parseSymtab(sec: Section, strSec: Section?): List<Symbol> {
            if (strSec == null || sec.size <= 0L) return emptyList()
            val entrySize = if (is64) 24L else 16L
            val count = (sec.size / entrySize).toInt()
            val out = ArrayList<Symbol>(count)
            for (i in 0 until count) {
                val off = sec.offset + entrySize * i
                buf.position(off.toInt())
                val nameIdx = buf.int
                val info: Byte
                val shndx: Int
                val value: Long
                val size: Long
                if (is64) {
                    info = buf.get()
                    buf.get() // other
                    shndx = buf.short.toInt() and 0xffff
                    value = buf.long
                    size = buf.long
                } else {
                    value = buf.int.toLong() and 0xffffffffL
                    size = buf.int.toLong() and 0xffffffffL
                    info = buf.get()
                    buf.get() // other
                    shndx = buf.short.toInt() and 0xffff
                }
                val name = readStr(data, strSec.offset + nameIdx)
                val type = (info.toInt() and 0x0f)
                val isFunc = type == 2
                val isLocal = (info.toInt() ushr 4) == 0
                out.add(Symbol(name, value, size, info, shndx, isFunc, isLocal,
                    sections.getOrNull(shndx)))
            }
            return out
        }

        var symtab: List<Symbol> = emptyList()
        var dynsym: List<Symbol> = emptyList()
        for (s in sections) {
            when (s.type) {
                SHT_SYMTAB -> {
                    val strSec = sections.getOrNull(s.link)
                    symtab = parseSymtab(s, strSec)
                }
                SHT_DYNSYM -> {
                    val strSec = sections.getOrNull(s.link)
                    dynsym = parseSymtab(s, strSec)
                }
            }
        }

        // Dynamic entries -> DT_NEEDED, DT_SONAME
        val needed = ArrayList<String>()
        var soname: String? = null
        for (s in sections) {
            if (s.type != SHT_DYNAMIC) continue
            // Find the linked strtab (.dynstr)
            val strSec = sections.getOrNull(s.link) ?: continue
            val ent = if (is64) 16L else 8L
            var off = s.offset
            val end = s.offset + s.size
            while (off + ent <= end) {
                buf.position(off.toInt())
                val tag = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                val val_ = if (is64) buf.long else (buf.int.toLong() and 0xffffffffL)
                when (tag) {
                    DT_NEEDED -> needed.add(readStr(data, strSec.offset + val_))
                    DT_SONAME -> soname = readStr(data, strSec.offset + val_)
                    DT_NULL -> break
                }
                off += ent
            }
        }

        return ElfFile(
            is64Bit = is64,
            littleEndian = little,
            machine = machine,
            entry = entry,
            sections = sections,
            symbols = symtab,
            dynamicSymbols = dynsym,
            neededLibs = needed,
            soname = soname,
            bytes = data
        )
    }

    private fun readStr(data: ByteArray, offset: Long): String {
        var i = offset.toInt()
        if (i < 0 || i >= data.size) return ""
        val sb = StringBuilder()
        while (i < data.size && data[i].toInt() != 0) {
            sb.append(data[i].toInt().toChar())
            i++
        }
        return sb.toString()
    }
}
