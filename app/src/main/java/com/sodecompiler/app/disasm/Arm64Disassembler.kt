package com.sodecompiler.app.disasm

/**
 * Lightweight ARMv8-A (AArch64) disassembler.
 * Covers the most common integer/branch/load-store encodings seen in normal .so code.
 * Unknown encodings fall back to `.word 0x...`.
 */
object Arm64Disassembler {

    fun decode(bytes: ByteArray, vaddr: Long, length: Int): List<Instr> {
        val out = ArrayList<Instr>(length / 4)
        var off = 0
        while (off + 4 <= length) {
            val w = ((bytes[off].toInt() and 0xff) or
                    ((bytes[off + 1].toInt() and 0xff) shl 8) or
                    ((bytes[off + 2].toInt() and 0xff) shl 16) or
                    ((bytes[off + 3].toInt() and 0xff) shl 24)).toLong() and 0xffffffffL
            out.add(decodeOne(vaddr + off.toLong(), w))
            off += 4
        }
        return out
    }

    private fun signExtend(v: Long, bits: Int): Long {
        val shift = 64 - bits
        return (v shl shift) shr shift
    }

    private fun reg(n: Int, is64: Boolean): String = when {
        n == 31 && is64 -> "xzr"
        n == 31 -> "wzr"
        else -> (if (is64) "x" else "w") + n
    }

    private fun regMaybeSp(n: Int, is64: Boolean): String = when (n) {
        31 -> if (is64) "sp" else "wsp"
        else -> (if (is64) "x" else "w") + n
    }

    private fun condName(c: Int): String = when (c) {
        0x0 -> "eq"; 0x1 -> "ne"; 0x2 -> "cs"; 0x3 -> "cc"
        0x4 -> "mi"; 0x5 -> "pl"; 0x6 -> "vs"; 0x7 -> "vc"
        0x8 -> "hi"; 0x9 -> "ls"; 0xa -> "ge"; 0xb -> "lt"
        0xc -> "gt"; 0xd -> "le"; 0xe -> "al"; else -> "??"
    }

    private fun decodeOne(addr: Long, w: Long): Instr {
        val u = w and 0xffffffffL
        val sf = (u shr 31) and 1L
        val is64 = sf == 1L

        // ---- Unconditional branch (immediate): B / BL ----
        if ((u and 0x7c000000L) == 0x14000000L) {
            val imm26 = u and 0x03ffffffL
            val off = signExtend(imm26, 26) shl 2
            val target = addr + off
            val link = (u shr 31) and 1L
            return if (link == 1L) {
                Instr(addr, w, "bl", "0x%x".format(target), target, true, false, false)
            } else {
                Instr(addr, w, "b", "0x%x".format(target), target, false, false, true)
            }
        }

        // ---- Branch with condition: B.cond ----
        if ((u and 0xff000010L) == 0x54000000L) {
            val imm19 = (u shr 5) and 0x7ffffL
            val off = signExtend(imm19, 19) shl 2
            val target = addr + off
            val cond = (u and 0xfL).toInt()
            return Instr(addr, w, "b.${condName(cond)}", "0x%x".format(target), target, false, false, true)
        }

        // ---- Compare & branch: CBZ/CBNZ ----
        if ((u and 0x7e000000L) == 0x34000000L) {
            val sf2 = (u shr 31) and 1L
            val is64b = sf2 == 1L
            val op = (u shr 24) and 1L
            val imm19 = (u shr 5) and 0x7ffffL
            val off = signExtend(imm19, 19) shl 2
            val target = addr + off
            val rt = (u and 0x1fL).toInt()
            val mnem = if (op == 1L) "cbnz" else "cbz"
            return Instr(addr, w, mnem, "${reg(rt, is64b)}, 0x%x".format(target), target, false, false, true)
        }

        // ---- Test & branch: TBZ/TBNZ ----
        if ((u and 0x7e000000L) == 0x36000000L) {
            val op = (u shr 24) and 1L
            val b5 = (u shr 31) and 1L
            val b40 = (u shr 19) and 0x1fL
            val bit = (b5 shl 5) or b40
            val imm14 = (u shr 5) and 0x3fffL
            val off = signExtend(imm14, 14) shl 2
            val target = addr + off
            val rt = (u and 0x1fL).toInt()
            val mnem = if (op == 1L) "tbnz" else "tbz"
            return Instr(addr, w, mnem, "${reg(rt, false)}, #$bit, 0x%x".format(target), target, false, false, true)
        }

        // ---- Unconditional branch (register): BR/BLR/RET ----
        if ((u and 0xfffffc1cL) == 0xd61f0000L) {
            val rn = ((u shr 5) and 0x1fL).toInt()
            return Instr(addr, w, "br", "${reg(rn, true)}", null, false, false, true)
        }
        if ((u and 0xfffffc1cL) == 0xd63f0000L) {
            val rn = ((u shr 5) and 0x1fL).toInt()
            return Instr(addr, w, "blr", "${reg(rn, true)}", null, true, false, false)
        }
        if ((u and 0xfffffc1cL) == 0xd65f0000L) {
            val rn = ((u shr 5) and 0x1fL).toInt()
            return Instr(addr, w, "ret", if (rn == 30) "" else "${reg(rn, true)}", null, false, true, true)
        }

        // ---- NOP ----
        if (u == 0xd503201fL) return Instr(addr, w, "nop", "", null, false, false, false)

        // ---- ADR / ADRP ----
        if ((u and 0x1f000000L) == 0x10000000L) {
            val op = (u shr 31) and 1L
            val immlo = (u shr 29) and 0x3L
            val immhi = (u shr 5) and 0x7ffffL
            val imm = signExtend((immhi shl 2) or immlo, 21)
            val rd = (u and 0x1fL).toInt()
            return if (op == 1L) {
                val pageBase = addr and 0xfffL.inv()
                val target = pageBase + (imm shl 12)
                Instr(addr, w, "adrp", "${reg(rd, true)}, 0x%x".format(target), target, false, false, false)
            } else {
                val target = addr + imm
                Instr(addr, w, "adr", "${reg(rd, true)}, 0x%x".format(target), target, false, false, false)
            }
        }

        // ---- Move wide: MOVN/MOVZ/MOVK ----
        if ((u and 0x7f800000L) == 0x12800000L) {
            val opc = (u shr 29) and 0x3L
            val hw = (u shr 21) and 0x3L
            val imm16 = (u shr 5) and 0xffffL
            val rd = (u and 0x1fL).toInt()
            val mnem = when (opc) {
                0L -> "movn"; 2L -> "movz"; 3L -> "movk"; else -> ".word"
            }
            val shifted = imm16 shl (hw.toInt() * 16)
            return Instr(addr, w, mnem, "${reg(rd, is64)}, #0x%x".format(shifted), null, false, false, false)
        }

        // ---- Add/Sub immediate ----
        if ((u and 0x1f000000L) == 0x11000000L) {
            val op = (u shr 30) and 1L
            val s = (u shr 29) and 1L
            val sh = (u shr 22) and 1L
            val imm12 = (u shr 10) and 0xfffL
            val rn = ((u shr 5) and 0x1fL).toInt()
            val rd = (u and 0x1fL).toInt()
            val v = if (sh == 1L) imm12 shl 12 else imm12
            val base = if (op == 1L) "sub" else "add"
            val mnem = if (s == 1L) base + "s" else base
            val mnem2 = if (rd == 31 && s == 1L) "cmp" else mnem
            val operands = when {
                rd == 31 && s == 1L -> "${regMaybeSp(rn, is64)}, #0x%x".format(v)
                else -> "${reg(rd, is64)}, ${regMaybeSp(rn, is64)}, #0x%x".format(v)
            }
            return Instr(addr, w, mnem2, operands, null, false, false, false)
        }

        // ---- Logical (immediate): AND/ORR/EOR etc. ----
        if ((u and 0x1f000000L) == 0x12000000L) {
            val opc = (u shr 29) and 0x3L
            val n = (u shr 22) and 1L
            if (n == 0L) {
                val immr = (u shr 16) and 0x3fL
                val immS = (u shr 10) and 0x3fL
                val rn = ((u shr 5) and 0x1fL).toInt()
                val rd = (u and 0x1fL).toInt()
                val mnem = when (opc) {
                    0L -> "and"; 1L -> "orr"; 2L -> "eor"; else -> "ands"
                }
                return Instr(addr, w, mnem,
                    "${reg(rd, is64)}, ${reg(rn, is64)}, #0x%x,0x%x".format(immr, immS),
                    null, false, false, false)
            }
        }

        // ---- Logical / Add-sub (shifted register) ----
        if ((u and 0x1f000000L) == 0x0a000000L || (u and 0x1f000000L) == 0x0b000000L) {
            val op = (u shr 30) and 1L
            val shift = (u shr 22) and 0x3L
            val imm6 = (u shr 10) and 0x3fL
            val rm = ((u shr 16) and 0x1fL).toInt()
            val rn = ((u shr 5) and 0x1fL).toInt()
            val rd = (u and 0x1fL).toInt()
            val mnem = if ((u and 0x1f000000L) == 0x0b000000L) {
                if (op == 1L) "sub" else "add"
            } else {
                when (op) {
                    0L -> "and"; 1L -> "orr"; 2L -> "eor"; else -> "ands"
                }
            }
            val sh = when (shift) { 1L -> "lsl"; 2L -> "lsr"; else -> "" }
            val extra = if (imm6 != 0L && shift != 0L) ", $sh #$imm6" else ""
            return Instr(addr, w, mnem,
                "${reg(rd, is64)}, ${reg(rn, is64)}, ${reg(rm, is64)}$extra",
                null, false, false, false)
        }

        // ---- Load/store (immediate unsigned offset) ----
        val top8 = (u ushr 24) and 0xffL
        val isLoadStore = top8 in 0x39L..0x3bL || top8 in 0x79L..0x7bL ||
                top8 in 0xb9L..0xbbL || top8 in 0xf9L..0xfbL
        if (isLoadStore) {
            val opc = (u shr 22) and 0x3L
            val imm12 = (u shr 10) and 0xfffL
            val rn = ((u shr 5) and 0x1fL).toInt()
            val rt = (u and 0x1fL).toInt()
            val widthBits = when (top8) {
                0x3bL, 0x7bL -> 16
                0x39L, 0x79L -> 8
                0xb9L, 0xbbL -> 32
                else -> 64
            }
            val mnem = when (opc) {
                0L -> "str"; 1L -> "ldr"; else -> "ldr?"
            }
            return Instr(addr, w, mnem,
                "${reg(rt, widthBits == 64)}, [${regMaybeSp(rn, true)}, #0x%x]".format(imm12 * (widthBits / 8)),
                null, false, false, false)
        }
        // LDR (literal) - PC-relative
        if ((u and 0x3b000000L) == 0x18000000L) {
            val opc = (u shr 30) and 0x3L
            val imm19 = (u shr 5) and 0x7ffffL
            val off = signExtend(imm19, 19) shl 2
            val target = addr + off
            val rt = (u and 0x1fL).toInt()
            val mnem = if (opc == 1L) "ldrsw" else "ldr"
            return Instr(addr, w, mnem, "${reg(rt, opc == 1L)}, =0x%x".format(target), target, false, false, false)
        }

        // ---- Fallback ----
        return Instr(addr, w, ".word", "0x%08x".format(u), null, false, false, false)
    }
}
