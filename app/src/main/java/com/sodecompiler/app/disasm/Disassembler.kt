package com.sodecompiler.app.disasm

import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.elf.Section
import com.sodecompiler.app.elf.Symbol

/**
 * Top-level disassembly facade: picks the right backend from ELF metadata and
 * disassembles a vaddr range.
 */
object Disassembler {

    data class DisasmResult(
        val instructions: List<Instr>,
        val functionName: String
    )

    /** Find the section that maps a given vaddr. */
    private fun sectionForVaddr(elf: ElfFile, vaddr: Long): Section? {
        return elf.sections.firstOrNull { s ->
            s.size > 0 && s.addr != 0L && vaddr >= s.addr && vaddr < s.addr + s.size
        }
    }

    /** Disassemble the range [startVaddr, startVaddr + length) bytes. */
    fun disassembleRange(elf: ElfFile, startVaddr: Long, length: Int): List<Instr> {
        val sec = sectionForVaddr(elf, startVaddr) ?: return emptyList()
        val offsetInSec = startVaddr - sec.addr
        val fileOff = sec.offset + offsetInSec
        if (fileOff < 0 || fileOff + length > elf.bytes.size) return emptyList()
        val buf = elf.bytes.copyOfRange(fileOff.toInt(), (fileOff + length).toInt())
        return when (elf.machine) {
            183 /* EM_AARCH64 */ -> Arm64Disassembler.decode(buf, startVaddr, buf.size)
            40  /* EM_ARM     */ -> Arm32Disassembler.decodeThumb(buf, startVaddr, buf.size)
            else -> emptyList()
        }
    }

    /** Disassemble one function symbol. */
    fun disassembleFunction(elf: ElfFile, sym: Symbol): DisasmResult {
        val len = if (sym.size > 0) sym.size.toInt() else 256  // fallback size
        val safeLen = len.coerceIn(4, 4096)
        val insns = disassembleRange(elf, sym.value, safeLen)
        return DisasmResult(insns, sym.name.ifEmpty { "sub_%x".format(sym.value) })
    }
}
