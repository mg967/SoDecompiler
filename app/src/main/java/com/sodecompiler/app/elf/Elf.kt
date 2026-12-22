package com.sodecompiler.app.elf

/** In-memory representation of a parsed ELF file. */
data class ElfFile(
    val is64Bit: Boolean,
    val littleEndian: Boolean,
    val machine: Int,          // EM_* (e_machine)
    val entry: Long,
    val sections: List<Section>,
    val symbols: List<Symbol>,
    val dynamicSymbols: List<Symbol>,
    val neededLibs: List<String>,
    val soname: String?,
    val bytes: ByteArray
) {
    val archName: String
        get() = when (machine) {
            3 -> "x86 (32-bit)"
            40 -> "ARM (32-bit)"
            62 -> "x86-64 (64-bit)"
            183 -> "AArch64 (ARM64)"
            else -> "machine=0x${machine.toString(16)}"
        }

    fun readStringAt(offset: Long): String {
        if (offset < 0L || offset >= bytes.size) return ""
        val end = offset.toInt()
        val sb = StringBuilder()
        var i = end
        while (i < bytes.size && bytes[i].toInt() != 0) {
            sb.append(bytes[i].toInt().toChar())
            i++
        }
        return sb.toString()
    }
}

data class Section(
    val name: String,
    val type: Int,
    val flags: Long,
    val addr: Long,
    val offset: Long,
    val size: Long,
    val link: Int,
    val info: Int,
    val addralign: Long,
    val entSize: Long
) {
    fun containsVaddr(vaddr: Long): Boolean =
        vaddr >= addr && vaddr < addr + size
}

data class Symbol(
    val name: String,
    val value: Long,
    val size: Long,
    val info: Byte,
    val shndx: Int,
    val isFunction: Boolean,
    val isLocal: Boolean,
    val section: Section?
) {
    val type: Int get() = (info.toInt() and 0x0f)
    val binding: Int get() = (info.toInt() ushr 4) and 0x0f
}
