package com.sodecompiler.app.disasm

/**
 * Minimal ARM32 / Thumb-2 disassembler. Recognises the most common 16-bit Thumb
 * encodings and a few 32-bit ones; everything else falls back to `.hword`.
 * This is intentionally lightweight - for a full ARM32 decode a production app
 * would bundle Capstone, but this keeps the APK self-contained.
 */
object Arm32Disassembler {

    fun decodeThumb(bytes: ByteArray, vaddr: Long, length: Int): List<Instr> {
        val out = ArrayList<Instr>(length / 2)
        var off = 0
        while (off + 2 <= length) {
            val hw = (bytes[off].toInt() and 0xff) or ((bytes[off + 1].toInt() and 0xff) shl 8)
            // 32-bit Thumb: high half in 0xE8..0xFF range of top 5 bits
            val top5 = (hw ushr 11) and 0x1f
            if (top5 in 0x1d..0x1f && off + 4 <= length) {
                val hw2 = (bytes[off + 2].toInt() and 0xff) or ((bytes[off + 3].toInt() and 0xff) shl 8)
                out.add(decode32(vaddr + off, hw, hw2))
                off += 4
            } else {
                out.add(decode16(vaddr + off, hw))
                off += 2
            }
        }
        return out
    }

    private fun reg8(n: Int): String = "r$n"
    private fun regLow(n: Int): String = "r$n"

    private fun decode16(addr: Long, hw: Int): Instr {
        // B.N conditional / unconditional short
        // 1101 0xxx imm8 (cond)
        val op1 = (hw ushr 12) and 0xf
        when (op1) {
            0b1101 -> {
                val cond = (hw ushr 8) and 0xf
                if (cond == 0xf) {
                    // breakpoint / undefined
                    return Instr(addr, hw.toLong(), ".hword", "0x%04x".format(hw), null, false, false, false)
                }
                val imm8 = hw and 0xff
                val off = signExtend8(imm8) shl 1
                val target = addr + 4 + off   // Thumb PC = addr + 4
                val cc = when (cond) {
                    0x0 -> "eq"; 0x1 -> "ne"; 0x2 -> "cs"; 0x3 -> "cc"
                    0x4 -> "mi"; 0x5 -> "pl"; 0x6 -> "vs"; 0x7 -> "vc"
                    0x8 -> "hi"; 0x9 -> "ls"; 0xa -> "ge"; 0xb -> "lt"
                    0xc -> "gt"; 0xd -> "le"; else -> "?"
                }
                return Instr(addr, hw.toLong(), "b.$cc", "0x%x".format(target), target, false, false, true)
            }
            0b1110 -> {
                // Unconditional B: 11100 imm11
                val imm11 = hw and 0x7ff
                val off = signExtend(imm11.toLong(), 11) shl 1
                val target = addr + 4 + off
                return Instr(addr, hw.toLong(), "b", "0x%x".format(target), target, false, false, true)
            }
            0b1011 -> {
                // 1011 xxxx: various
                val op = (hw ushr 8) and 0xf
                if (op == 0x1) {
                    // CBZ/CBNZ: 1011 x0x1
                    val i = (hw ushr 11) and 1
                    val op2 = (hw ushr 8) and 7
                    if (op2 == 0 || op2 == 1) {
                        val rn = hw and 7
                        val imm5 = (hw ushr 3) and 0x1f
                        val off = (imm5.toLong() shl 1) + (i.toLong() shl 5)
                        val target = addr + 4 + off
                        val mnem = if (op2 == 1) "cbnz" else "cbz"
                        return Instr(addr, hw.toLong(), mnem, "r$rn, 0x%x".format(target), target, false, false, true)
                    }
                }
            }
        }
        // MOV immediate: 00100 xxx imm8 -> mov r8? Actually: 00100 Rd(3) imm8
        if ((hw ushr 11) and 0x1f == 0b00100) {
            val rd = (hw ushr 8) and 7
            val imm8 = hw and 0xff
            return Instr(addr, hw.toLong(), "mov", "r$rd, #0x%x".format(imm8), null, false, false, false)
        }
        // ADD immediate: 00110 Rd imm8
        if ((hw ushr 11) and 0x1f == 0b00110) {
            val rd = (hw ushr 8) and 7
            val imm8 = hw and 0xff
            return Instr(addr, hw.toLong(), "add", "r$rd, #0x%x".format(imm8), null, false, false, false)
        }
        // CMP immediate
        if ((hw ushr 11) and 0x1f == 0b00101) {
            val rd = (hw ushr 8) and 7
            val imm8 = hw and 0xff
            return Instr(addr, hw.toLong(), "cmp", "r$rd, #0x%x".format(imm8), null, false, false, false)
        }
        // LDR literal: 01001 Rd(3) imm8
        if ((hw ushr 11) and 0x1f == 0b01001) {
            val rd = (hw ushr 8) and 7
            val imm8 = hw and 0xff
            val target = (addr + 4) + (imm8.toLong() shl 2)
            return Instr(addr, hw.toLong(), "ldr", "r$rd, =0x%x".format(target), target, false, false, false)
        }
        return Instr(addr, hw.toLong(), ".hword", "0x%04x".format(hw), null, false, false, false)
    }

    private fun decode32(addr: Long, hw1: Int, hw2: Int): Instr {
        // BL imm: 11110 S imm11 | 11x J1 J2 imm11
        if ((hw1 ushr 11) and 0x1f == 0b11110) {
            val s = (hw1 ushr 10) and 1
            val imm11h = hw1 and 0x7ff
            val j1 = (hw2 ushr 13) and 1
            val j2 = (hw2 ushr 11) and 1
            val imm11l = hw2 and 0x7ff
            val i1 = if (j1 == 1) 0 else 1
            val i2 = if (j2 == 1) 0 else 1
            val imm32 = ((s.toLong() shl 24) or (i1.toLong() shl 23) or (i2.toLong() shl 22) or
                    (imm11h.toLong() shl 12) or (imm11l.toLong() shl 1))
            val off = signExtend(imm32, 25)
            val target = addr + 4 + off
            // BLX if bit 1 is 0 (bit 0 of hw2 set = 1 for BL)
            val isBlx = (hw2 and 1) == 0
            return if (isBlx) {
                Instr(addr, (hw1.toLong() shl 16) or hw2.toLong(), "blx", "0x%x".format(target and 1.inv()),
                    target, true, false, false)
            } else {
                Instr(addr, (hw1.toLong() shl 16) or hw2.toLong(), "bl", "0x%x".format(target),
                    target, true, false, false)
            }
        }
        return Instr(addr, (hw1.toLong() shl 16) or hw2.toLong(), ".word",
            "0x%08x".format((hw1.toLong() shl 16) or hw2.toLong()), null, false, false, false)
    }

    private fun signExtend8(v: Int): Long = signExtend(v.toLong(), 8)
    private fun signExtend(v: Long, bits: Int): Long {
        val shift = 64 - bits
        return (v shl shift) shr shift
    }
}
