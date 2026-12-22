package com.sodecompiler.app.pseudo

import com.sodecompiler.app.disasm.Disassembler
import com.sodecompiler.app.disasm.Instr
import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.elf.Symbol

/**
 * Turns a linear disassembly into a C-like pseudo listing.
 * This is *not* a real decompiler - it performs pattern-matching over the
 * instruction stream to produce a readable, annotated C-style view:
 *   - BL targets are resolved to symbol names
 *   - B.cond / B are rendered as if/goto
 *   - RET becomes `return;`
 *   - ADRP+ADD pairs are folded into a single absolute address comment
 *   - everything else is kept as an assembly comment
 */
object PseudoGenerator {

    fun generate(elf: ElfFile, sym: Symbol): String {
        val result = Disassembler.disassembleFunction(elf, sym)
        val insns = result.instructions
        val name = result.functionName

        // Build address -> symbol name map
        val addrToName = HashMap<Long, String>()
        (elf.symbols + elf.dynamicSymbols).forEach { s ->
            if (s.value != 0L && s.name.isNotEmpty()) addrToName.putIfAbsent(s.value, s.name)
        }

        // Collect branch targets -> labels
        val labels = HashSet<Long>()
        insns.forEach { i -> i.branchTarget?.let { labels.add(it) } }

        val sb = StringBuilder()
        val retType = "void"
        sb.appendLine("// ============================================")
        sb.appendLine("// Decompiled pseudo-C (lightweight)")
        sb.appendLine("// Source: ${elf.archName}")
        sb.appendLine("// Function: $name @ 0x%08x".format(sym.value))
        sb.appendLine("// Size: %d bytes".format(sym.size))
        sb.appendLine("// NOTE: This is a pattern-matched pseudo listing,")
        sb.appendLine("//       not a full decompilation.")
        sb.appendLine("// ============================================")
        sb.appendLine("$retType $name() {")

        var i = 0
        val insnList = insns
        while (i < insnList.size) {
            val ins = insnList[i]
            if (ins.address in labels) {
                sb.appendLine("  loc_%04x:".format(ins.address and 0xffffL))
            }

            // Fold ADRP + ADD (to compute absolute address)
            if (ins.mnemonic == "adrp" && i + 1 < insnList.size) {
                val next = insnList[i + 1]
                // ADD Xn, Xn, #imm
                val m = Regex("""x(\d+), x\1, #0x([0-9a-f]+)""").matchEntire(next.operands)
                if (m != null && next.mnemonic == "add") {
                    val page = ins.branchTarget ?: 0L
                    val off = m.groupValues[2].toLong(16)
                    val abs = page + off
                    val resolved = addrToName[abs]
                    val comment = if (resolved != null) "  ; -> $resolved" else ""
                    sb.appendLine("  // 0x%08x: ADRP+ADD = 0x%x$comment"
                        .format(ins.address, abs))
                    i += 2
                    continue
                }
            }

            when {
                ins.isCall -> {
                    val t = ins.branchTarget
                    val tName = t?.let { addrToName[it] } ?: "sub_%x".format(t ?: 0)
                    sb.appendLine("  $tName(/* x0, x1, x2, x3 */);")
                }
                ins.isReturn -> sb.appendLine("  return;")
                ins.mnemonic == "b" && ins.branchTarget != null -> {
                    sb.appendLine("  goto loc_%04x;".format(ins.branchTarget and 0xffffL))
                }
                ins.mnemonic.startsWith("b.") -> {
                    val cond = ins.mnemonic.removePrefix("b.")
                    val target = ins.branchTarget
                    val condC = when (cond) {
                        "eq" -> "=="; "ne" -> "!="; "ge" -> ">="; "lt" -> "<"
                        "gt" -> ">"; "le" -> "<="; "cs" -> ">="; "cc" -> "<"
                        else -> cond
                    }
                    sb.appendLine("  if (flags.$condC /* $cond */) goto loc_%04x;"
                        .format((target ?: 0L) and 0xffffL))
                }
                ins.mnemonic == "cbz" || ins.mnemonic == "cbnz" -> {
                    val r = ins.operands.substringBefore(',')
                    val target = ins.branchTarget ?: 0L
                    if (ins.mnemonic == "cbz") {
                        sb.appendLine("  if ($r == 0) goto loc_%04x;".format(target and 0xffffL))
                    } else {
                        sb.appendLine("  if ($r != 0) goto loc_%04x;".format(target and 0xffffL))
                    }
                }
                ins.mnemonic == "nop" -> {}
                ins.mnemonic == ".word" || ins.mnemonic == ".hword" -> {
                    sb.appendLine("  // 0x%08x: .word %s".format(ins.address, ins.operands))
                }
                ins.mnemonic == "ret" -> sb.appendLine("  return;")
                else -> {
                    sb.appendLine("  // %-8s %s".format(ins.mnemonic, ins.operands))
                }
            }
            i++
        }

        sb.appendLine("}")
        return sb.toString()
    }

    /** Render raw disassembly as text. */
    fun renderAsm(insns: List<Instr>): String {
        val sb = StringBuilder()
        insns.forEach { sb.appendLine(it.render()) }
        return sb.toString()
    }
}
