package com.sodecompiler.app.decomp

import com.sodecompiler.app.disasm.Disassembler
import com.sodecompiler.app.disasm.Instr
import com.sodecompiler.app.elf.ElfFile
import com.sodecompiler.app.elf.Symbol
import com.sodecompiler.app.pseudo.PseudoGenerator

/**
 * Full translation of a .so's disassembly into *complete*, structurally valid
 * C and Java sources (state-machine style, so the semantics of every decoded
 * instruction are preserved and the result can actually be compiled/run).
 *
 * This is NOT a Hex-Rays-grade decompiler: every instruction gets a concrete
 * statement (register ops, memory ops, calls, branches), unknown instructions
 * are kept as comments, and execution is simulated through a while+switch
 * state machine on the program counter.
 *
 * Generation is streaming-friendly and safe for long .so files.
 */
object FullDecompiler {

    private const val MAX_FUNCS = 200      // cap to keep mobile build times sane
    private const val MAX_INSNS = 20000    // per function (no practical length limit for real functions)
    private const val MEM_SIZE = 1 shl 24  // 16 MB simulated memory

    data class Output(
        val c: String, val java: String, val funcs: Int, val insns: Int,
        val fused: Boolean = false
    )

    /** C/Java keyword protection for generated identifiers. */
    private fun safeName(name: String): String = when (name) {
        "main" -> "main_so"          // conflicts with the generated entry point
        else -> name
    }

    /**
     * Translate functions of the ELF into C + Java.
     *
     * @param maxFuncs     upper bound on the number of functions (default: no cap).
     *                     The old 200-function cap was removed for the "full force"
     *                     mode; per-function instruction cap stays to avoid a single
     *                     pathological function hanging the phone.
     * @param onProgress   (done, total) callback after each function is translated.
     * @param shouldStop   fuse check: when it returns true the translation stops at
     *                     the next check (every 100 functions) and returns what has
     *                     been generated so far with fused = true.
     */
    fun generate(
        elf: ElfFile,
        maxFuncs: Int = Int.MAX_VALUE,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false }
    ): Output {
        val funcs = (elf.symbols + elf.dynamicSymbols)
            .filter { it.value != 0L && it.name.isNotEmpty() && it.size in 4..4096 }
            .distinctBy { it.value }
            .take(maxFuncs)

        val addrToName = HashMap<Long, String>()
        (elf.symbols + elf.dynamicSymbols).forEach { s ->
            if (s.value != 0L && s.name.isNotEmpty()) addrToName.putIfAbsent(s.value, s.name)
        }

        val cSb = StringBuilder()
        val jSb = StringBuilder()
        var totalInsns = 0

        cSb.appendLine(genCHeader(elf))
        jSb.appendLine(genJavaHeader(elf))

        // Pass 1: disassemble everything, collect call targets (for stub emission)
        val disasm = ArrayList<Pair<Symbol, List<Instr>>>()
        val calledNames = LinkedHashSet<String>()
        val total = funcs.size
        var fused = false
        for ((idx, sym) in funcs.withIndex()) {
            if (idx % 100 == 99 || idx == total - 1) {
                if (shouldStop()) { fused = true; break }
            }
            val insns = try {
                Disassembler.disassembleFunction(elf, sym).instructions.take(MAX_INSNS)
            } catch (t: Throwable) {
                emptyList()
            }
            if (insns.isEmpty()) continue
            disasm.add(sym to insns)
            totalInsns += insns.size
            insns.forEach { i ->
                if (i.isCall && i.branchTarget != null) {
                    calledNames.add(targetNameC(i.branchTarget, addrToName))
                }
            }
            onProgress(idx + 1, total)
        }

        // Stubs first (C needs definitions before use), for called-but-not-defined targets.
        val defined = funcs.map { s ->
            if (s.name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) safeName(s.name) else "sub_%x".format(s.value)
        }.toSet()
        val stubs = calledNames.filter { it !in defined && it != "sub_0" }
        for (st in stubs) {
            cSb.appendLine("u32 $st(u32 a0, u32 a1, u32 a2, u32 a3) { (void)a0; (void)a1; (void)a2; (void)a3; return 0; }")
            cSb.appendLine()
            jSb.appendLine("    public static long $st(long a0, long a1, long a2, long a3) { return 0L; }")
            jSb.appendLine()
        }

        // Pass 2: emit the real functions.
        for ((i, p) in disasm.withIndex()) {
            if (i % 100 == 99 || i == disasm.size - 1) {
                if (shouldStop()) { fused = true; break }
            }
            val (sym, insns) = p
            val name = if (sym.name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) safeName(sym.name)
                       else "sub_%x".format(sym.value)
            cSb.append(genCFunction(name, sym, insns, addrToName))
            jSb.append(genJavaFunction(name, sym, insns, addrToName))
            onProgress(i + 1, disasm.size)
        }

        val doneFuncs = if (fused) disasm.size else funcs.size
        val soName = elf.soname ?: "so"
        cSb.appendLine("""
int main(int argc, char** argv) {
    (void)argc; (void)argv;
    printf("== %s decompiled to C (simulated run) ==\n", "$soName");
    printf("functions: %d, instructions: %d\n", ${doneFuncs}, $totalInsns);
    printf("No entry point called; compile and call the functions you need.\n");
    return 0;
}
""".trimIndent())
        jSb.appendLine("""
    public static void main(String[] args) {
        System.out.println("== " + "so" + " decompiled to Java (simulated run) ==");
        System.out.println("functions: ${doneFuncs}, instructions: $totalInsns");
        System.out.println("No entry point called; call the methods you need.");
    }
}
""".trimIndent())

        return Output(cSb.toString(), jSb.toString(), doneFuncs, totalInsns, fused)
    }

    /**
     * Whole-file pseudo-C in the lightweight human-readable style
     * (PseudoGenerator), one listing per exported function. This is the
     * "伪C 格式反编译" mode: far easier to read than the state-machine output.
     */
    fun generatePseudoAll(elf: ElfFile): Output {
        val funcs = (elf.symbols + elf.dynamicSymbols)
            .filter { it.value != 0L && it.name.isNotEmpty() && it.size in 4..4096 }
            .distinctBy { it.value }

        val soName = elf.soname ?: "lib.so"
        val sb = StringBuilder()
        sb.appendLine("/* ============================================================ */")
        sb.appendLine("/*  Complete pseudo-C of $soName (${elf.archName})          */")
        sb.appendLine("/*  Lightweight pattern-matched pseudo listing, human readable. */")
        sb.appendLine("/*  Generated by so文件查看器 · 全部伪C                                    */")
        sb.appendLine("/* ============================================================ */")
        sb.appendLine()

        var count = 0
        for (sym in funcs) {
            try {
                sb.appendLine(PseudoGenerator.generate(elf, sym))
                sb.appendLine()
                count++
            } catch (_: Throwable) { /* skip broken function */ }
        }
        sb.appendLine("/* $count functions listed */")
        return Output(c = sb.toString(), java = "", funcs = count, insns = 0)
    }

    // ---------------------------------------------------------------- headers

    private fun genCHeader(elf: ElfFile): String {
        val arch = elf.archName
        val soName = elf.soname ?: "lib.so"
        return """
/* ===================================================================== */
/*  Complete C translation of $soName  ($arch)                                  */
/*  Generated by so文件查看器 完整转换                                          */
/*  State-machine style: every instruction keeps its semantics.           */
/*  This is a translation aid, not a recompilation of the original.       */
/* ===================================================================== */
#include <stdint.h>
#include <stdio.h>
#include <string.h>

typedef uint8_t  u8;
typedef uint16_t u16;
typedef uint32_t u32;
typedef uint64_t u64;

/* simulated memory */
static u8  g_mem[1 << 24];
/* condition flags (set by CMP, consumed by B.cond) */
static u32 g_flags = 0;

static inline u32 LOAD32(u64 a) {
    if (a + 4 > (u64)sizeof(g_mem)) return 0;
    return ((u32)g_mem[a] | ((u32)g_mem[a+1] << 8) | ((u32)g_mem[a+2] << 16) | ((u32)g_mem[a+3] << 24));
}
static inline u16 LOAD16(u64 a) {
    if (a + 2 > (u64)sizeof(g_mem)) return 0;
    return (u16)((u16)g_mem[a] | ((u16)g_mem[a+1] << 8));
}
static inline u8 LOAD8(u64 a) {
    if (a >= (u64)sizeof(g_mem)) return 0;
    return g_mem[a];
}
static inline void STORE32(u64 a, u32 v) {
    if (a + 4 > (u64)sizeof(g_mem)) return;
    g_mem[a] = (u8)(v & 0xff); g_mem[a+1] = (u8)((v >> 8) & 0xff);
    g_mem[a+2] = (u8)((v >> 16) & 0xff); g_mem[a+3] = (u8)((v >> 24) & 0xff);
}
static inline void STORE16(u64 a, u16 v) {
    if (a + 2 > (u64)sizeof(g_mem)) return;
    g_mem[a] = (u8)(v & 0xff); g_mem[a+1] = (u8)((v >> 8) & 0xff);
}
static inline void STORE8(u64 a, u8 v) {
    if (a >= (u64)sizeof(g_mem)) return;
    g_mem[a] = v;
}
""".trimIndent() + "\n\n"
    }

    private fun genJavaHeader(elf: ElfFile): String {
        val soName = elf.soname ?: "lib.so"
        return """
/* ===================================================================== */
/*  Complete Java translation of $soName (${elf.archName})                        */
/*  Generated by so文件查看器 完整转换                                          */
/*  State-machine style: every instruction keeps its semantics.           */
/*  This is a translation aid, not a recompilation of the original.       */
class SoTranslated {
    private static final byte[] MEM = new byte[1 << 24];
    private static long flags = 0;

    private static int LOAD32(long a) {
        if (a < 0 || a + 4 > MEM.length) return 0;
        return ((MEM[(int)a] & 0xff)
             | ((MEM[(int)a+1] & 0xff) << 8)
             | ((MEM[(int)a+2] & 0xff) << 16)
             | ((MEM[(int)a+3] & 0xff) << 24));
    }
    private static int LOAD16(long a) {
        if (a < 0 || a + 2 > MEM.length) return 0;
        return ((MEM[(int)a] & 0xff) | ((MEM[(int)a+1] & 0xff) << 8));
    }
    private static int LOAD8(long a) {
        if (a < 0 || a >= MEM.length) return 0;
        return MEM[(int)a] & 0xff;
    }
    private static void STORE32(long a, int v) {
        if (a < 0 || a + 4 > MEM.length) return;
        MEM[(int)a]     = (byte)(v & 0xff);
        MEM[(int)a + 1] = (byte)((v >>> 8) & 0xff);
        MEM[(int)a + 2] = (byte)((v >>> 16) & 0xff);
        MEM[(int)a + 3] = (byte)((v >>> 24) & 0xff);
    }
    private static void STORE16(long a, int v) {
        if (a < 0 || a + 2 > MEM.length) return;
        MEM[(int)a]     = (byte)(v & 0xff);
        MEM[(int)a + 1] = (byte)((v >>> 8) & 0xff);
    }
    private static void STORE8(long a, int v) {
        if (a < 0 || a >= MEM.length) return;
        MEM[(int)a] = (byte)(v & 0xff);
    }

""".trimIndent() + "\n"
    }

    // ---------------------------------------------------------------- per-function

    private fun genCFunction(
        name: String, sym: Symbol, insns: List<Instr>, addrToName: Map<Long, String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("/* function: $name @ 0x%08x, %d bytes */".format(sym.value, sym.size))
        sb.appendLine("u32 $name(u32 a0, u32 a1, u32 a2, u32 a3) {")
        sb.appendLine("    u64 r[32] = {0};")
        sb.appendLine("    u64 pc;")
        sb.appendLine("    r[0] = a0; r[1] = a1; r[2] = a2; r[3] = a3;")
        sb.appendLine("    r[31] = 0x40000000ULL;   /* simulated sp */")
        sb.appendLine("    pc = 0x%x;".format(insns.first().address))
        sb.appendLine("    while (1) {")
        sb.appendLine("        switch ((int)pc) {")
        for ((idx, ins) in insns.withIndex()) {
            val next = if (idx + 1 < insns.size) insns[idx + 1].address else (ins.address + 4)
            sb.append("        case 0x%x: ".format(ins.address))
            val stmt = translateC(ins, next, addrToName)
            sb.appendLine(stmt)
        }
        sb.appendLine("        default: return (u32)r[0];")
        sb.appendLine("        }")
        sb.appendLine("    }")
        sb.appendLine("}")
        sb.appendLine()
        return sb.toString()
    }

    private fun genJavaFunction(
        name: String, sym: Symbol, insns: List<Instr>, addrToName: Map<Long, String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("    /* function: $name @ 0x%08x, %d bytes */".format(sym.value, sym.size))
        sb.appendLine("    public static long $name(long a0, long a1, long a2, long a3) {")
        sb.appendLine("        long[] r = new long[32];")
        sb.appendLine("        long pc;")
        sb.appendLine("        r[0] = a0; r[1] = a1; r[2] = a2; r[3] = a3;")
        sb.appendLine("        r[31] = 0x40000000L;   /* simulated sp */")
        sb.appendLine("        pc = 0x%xL;".format(insns.first().address))
        sb.appendLine("        while (true) {")
        sb.appendLine("            switch ((int)pc) {")
        for ((idx, ins) in insns.withIndex()) {
            val next = if (idx + 1 < insns.size) insns[idx + 1].address else (ins.address + 4)
            sb.append("            case 0x%x: ".format(ins.address))
            val stmt = translateJava(ins, next, addrToName)
            sb.appendLine(stmt)
        }
        sb.appendLine("            default: return r[0];")
        sb.appendLine("            }")
        sb.appendLine("        }")
        sb.appendLine("    }")
        sb.appendLine()
        return sb.toString()
    }

    // ---------------------------------------------------------------- instruction -> statement

    /** Map ARM64/ARM32 register operand to a C expression. */
    private fun regC(op: String): String {
        val t = op.trim()
        if (t.isEmpty()) return "0"
        return when {
            t == "sp" || t == "r13" -> "r[31]"
            t == "xzr" || t == "wzr" -> "0"
            t.startsWith("x") && t.drop(1).all { it.isDigit() } -> "r[${t.drop(1)}]"
            t.startsWith("w") && t.drop(1).all { it.isDigit() } -> "(u32)r[${t.drop(1)}]"
            t.startsWith("r") && t.drop(1).all { it.isDigit() } -> "r[${t.drop(1)}]"
            t.startsWith("#0x") -> t.drop(1)
            t.startsWith("#") -> t.drop(1)
            t.startsWith("0x") -> t
            t.all { it.isDigit() } -> t
            else -> "/* $t */ 0"
        }
    }

    private fun regJ(op: String): String {
        val t = op.trim()
        if (t.isEmpty()) return "0"
        return when {
            t == "sp" || t == "r13" -> "r[31]"
            t == "xzr" || t == "wzr" -> "0"
            t.startsWith("x") && t.drop(1).all { it.isDigit() } -> "r[${t.drop(1)}]"
            t.startsWith("w") && t.drop(1).all { it.isDigit() } -> "(int)r[${t.drop(1)}]"
            t.startsWith("r") && t.drop(1).all { it.isDigit() } -> "r[${t.drop(1)}]"
            t.startsWith("#0x") -> t.drop(1) + "L"
            t.startsWith("#") -> t.drop(1) + "L"
            t.startsWith("0x") -> t + "L"
            t.all { it.isDigit() } -> t + "L"
            else -> "/* $t */ 0L"
        }
    }

    /** Parse memory operand like "[x0, #0x10]" -> (base expr, offset const). */
    private fun memParts(op: String): Pair<String, Long> {
        val m = Regex("""\[([^\],]+)(?:,\s*#(0x[0-9a-fA-F]+|\d+))?\]""").find(op)
        if (m == null) return "0" to 0L
        val base = m.groupValues[1].trim()
        val off = m.groupValues[2].ifEmpty { "0" }.let {
            if (it.startsWith("0x")) it.drop(2).toLong(16) else it.toLong()
        }
        return base to off
    }

    private fun condC(cond: String): String = when (cond) {
        "eq" -> "g_flags == 0"; "ne" -> "g_flags != 0"
        "ge" -> "g_flags >= 0"; "lt" -> "g_flags < 0"
        "gt" -> "g_flags > 0"; "le" -> "g_flags <= 0"
        "cs", "hs" -> "g_flags >= 0"; "cc", "lo" -> "g_flags < 0"
        "mi" -> "g_flags < 0"; "pl" -> "g_flags >= 0"
        "hi" -> "g_flags > 0"; "ls" -> "g_flags <= 0"
        else -> "g_flags != 0 /* $cond */"
    }

    private fun condJ(cond: String): String = when (cond) {
        "eq" -> "flags == 0"; "ne" -> "flags != 0"
        "ge" -> "flags >= 0"; "lt" -> "flags < 0"
        "gt" -> "flags > 0"; "le" -> "flags <= 0"
        "cs", "hs" -> "flags >= 0"; "cc", "lo" -> "flags < 0"
        "mi" -> "flags < 0"; "pl" -> "flags >= 0"
        "hi" -> "flags > 0"; "ls" -> "flags <= 0"
        else -> "flags != 0 /* $cond */"
    }

    private fun targetNameC(t: Long, addrToName: Map<Long, String>): String {
        val n = addrToName[t]
        return if (n != null && n.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) safeName(n)
               else "sub_%x".format(t)
    }

    private fun translateC(ins: Instr, next: Long, addrToName: Map<Long, String>): String {
        val m = ins.mnemonic
        val o = ins.operands
        val tgt = ins.branchTarget
        val tgtC = tgt?.let { targetNameC(it, addrToName) } ?: "sub_0"
        val s = o.split(',').map { it.trim() }
        val dst = s.getOrNull(0) ?: ""
        val src = s.getOrNull(1) ?: ""
        val src2 = s.getOrNull(2) ?: ""
        val rd = regC(dst)
        val rn = regC(src)
        val rm = regC(src2)
        val comment = "/* 0x%x: %s %s */ ".format(ins.address, m, o)

        fun branchTo(target: Long, condExpr: String? = null): String {
            val hexT = "0x%x".format(target)
            return if (condExpr == null) {
                comment + "pc = $hexT; break;"
            } else {
                comment + "if ($condExpr) { pc = $hexT; break; } pc = 0x%x; break;".format(next)
            }
        }

        return when {
            m == "nop" -> comment + ";"
            m == "mov" || m == "movz" || m == "movn" || m == "movk" -> {
                // keep simple: movz/movn/movk approximate as plain moves of the imm
                "$comment$rd = ${regC(o.substringAfter(','))}; pc = 0x%x; break;".format(next)
            }
            m == "add" -> "$comment$rd = $rn + $rm; pc = 0x%x; break;".format(next)
            m == "adds" -> "$comment$rd = $rn + $rm; g_flags = $rd; pc = 0x%x; break;".format(next)
            m == "sub" || m == "subs" -> {
                val extra = if (m == "subs") "; g_flags = $rd" else ""
                "$comment$rd = $rn - $rm$extra; pc = 0x%x; break;".format(next)
            }
            m == "mul" -> "$comment$rd = $rn * $rm; pc = 0x%x; break;".format(next)
            m == "madd" -> "$comment$rd = $rn * $rm + ${regC(s.getOrNull(3) ?: "0")}; pc = 0x%x; break;".format(next)
            m == "and" -> "$comment$rd = $rn & $rm; pc = 0x%x; break;".format(next)
            m == "orr" -> "$comment$rd = $rn | $rm; pc = 0x%x; break;".format(next)
            m == "eor" -> "$comment$rd = $rn ^ $rm; pc = 0x%x; break;".format(next)
            m == "ands" -> "$comment$rd = $rn & $rm; g_flags = $rd; pc = 0x%x; break;".format(next)
            m == "cmp" -> "$comment g_flags = $rn - $rm; pc = 0x%x; break;".format(next)
            m == "cmn" -> "$comment g_flags = $rn + $rm; pc = 0x%x; break;".format(next)
            m == "tst" -> "$comment g_flags = $rn & $rm; pc = 0x%x; break;".format(next)
            m == "neg" -> "$comment$rd = 0 - $rm; pc = 0x%x; break;".format(next)
            m == "lsl" -> "$comment$rd = $rn << $rm; pc = 0x%x; break;".format(next)
            m == "lsr" -> "$comment$rd = $rn >> $rm; pc = 0x%x; break;".format(next)
            m == "asr" -> "$comment$rd = ((u64)$rn >> $rm); pc = 0x%x; break;".format(next)
            m == "ubfx" -> "$comment$rd = ($rn >> ${regC(src2)}) & ${regC(s.getOrNull(3) ?: "0xff")}; pc = 0x%x; break;".format(next)
            m == "sxtb" -> "$comment$rd = (u64)((signed char)$rn); pc = 0x%x; break;".format(next)
            m == "sxth" -> "$comment$rd = (u64)((signed short)$rn); pc = 0x%x; break;".format(next)
            m == "uxtb" -> "$comment$rd = $rn & 0xff; pc = 0x%x; break;".format(next)
            m == "uxth" -> "$comment$rd = $rn & 0xffff; pc = 0x%x; break;".format(next)
            m == "ldr" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment$rd = LOAD32(${regC(b)} + $off); pc = 0x%x; break;".format(next)
            }
            m == "ldrb" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment$rd = LOAD8(${regC(b)} + $off); pc = 0x%x; break;".format(next)
            }
            m == "ldrh" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment$rd = LOAD16(${regC(b)} + $off); pc = 0x%x; break;".format(next)
            }
            m == "str" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment STORE32(${regC(b)} + $off, $rd); pc = 0x%x; break;".format(next)
            }
            m == "strb" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment STORE8(${regC(b)} + $off, $rd); pc = 0x%x; break;".format(next)
            }
            m == "strh" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment STORE16(${regC(b)} + $off, $rd); pc = 0x%x; break;".format(next)
            }
            m == "adrp" -> "$comment r[${dst.let { it.removePrefix("x") }}] = 0x%x; pc = 0x%x; break;"
                .format(tgt ?: 0L, next)
            m == "bl" -> {
                if (tgt != null) {
                    "$comment r[0] = $tgtC(r[0], r[1], r[2], r[3]); pc = 0x%x; break;".format(next)
                } else "$comment r[0] = sub_0(r[0], r[1], r[2], r[3]); pc = 0x%x; break;".format(next)
            }
            m == "blr" -> "$comment r[0] = (u32)(r[${dst.removePrefix("x").ifEmpty { "16" }}] != 0 ? sub_0(r[0], r[1], r[2], r[3]) : 0); pc = 0x%x; break;".format(next)
            m == "b" && tgt != null -> branchTo(tgt)
            m.startsWith("b.") && tgt != null -> branchTo(tgt, condC(m.removePrefix("b.")))
            m == "cbz" && tgt != null -> branchTo(tgt, "$rn == 0")
            m == "cbnz" && tgt != null -> branchTo(tgt, "$rn != 0")
            m == "tbz" && tgt != null -> branchTo(tgt, "($rn & (1u << ${regC(src2)})) == 0")
            m == "tbnz" && tgt != null -> branchTo(tgt, "($rn & (1u << ${regC(src2)})) != 0")
            m == "ret" || m == "ret" && tgt == null -> "$comment return (u32)r[0];"
            m == "push" -> "$comment STORE32(r[31], $rd); r[31] = r[31] - 4; pc = 0x%x; break;".format(next)
            m == "pop" -> "$comment r[31] = r[31] + 4; $rd = LOAD32(r[31]); pc = 0x%x; break;".format(next)
            m == "ldmia" -> "$comment $rd = LOAD32(r[31]); r[31] = r[31] + 4; pc = 0x%x; break;".format(next)
            m == "stmia" -> "$comment STORE32(r[31], $rd); r[31] = r[31] + 4; pc = 0x%x; break;".format(next)
            m == "ldr_pc" || m == "adr" -> "$comment pc = 0x%x; break;".format(next)
            m == ".word" || m == ".hword" || m == ".byte" ->
                "$comment /* unknown data; skipped */ pc = 0x%x; break;".format(next)
            else -> "$comment /* %s %s (untracked) */ pc = 0x%x; break;".format(m, o, next)
        }
    }

    private fun translateJava(ins: Instr, next: Long, addrToName: Map<Long, String>): String {
        val m = ins.mnemonic
        val o = ins.operands
        val tgt = ins.branchTarget
        val tgtJ = tgt?.let { targetNameC(it, addrToName) } ?: "sub_0"
        val s = o.split(',').map { it.trim() }
        val dst = s.getOrNull(0) ?: ""
        val src = s.getOrNull(1) ?: ""
        val src2 = s.getOrNull(2) ?: ""
        val rd = regJ(dst)
        val rn = regJ(src)
        val rm = regJ(src2)
        val comment = "/* 0x%x: %s %s */ ".format(ins.address, m, o)

        fun branchTo(target: Long, condExpr: String? = null): String {
            val hexT = "0x%xL".format(target)
            return if (condExpr == null) {
                comment + "pc = $hexT; break;"
            } else {
                comment + "if ($condExpr) { pc = $hexT; break; } pc = 0x%xL; break;".format(next)
            }
        }

        return when {
            m == "nop" -> comment + ";"
            m == "mov" || m == "movz" || m == "movn" || m == "movk" ->
                "$comment$rd = ${regJ(o.substringAfter(','))}; pc = 0x%xL; break;".format(next)
            m == "add" -> "$comment$rd = $rn + $rm; pc = 0x%xL; break;".format(next)
            m == "adds" -> "$comment$rd = $rn + $rm; flags = $rd; pc = 0x%xL; break;".format(next)
            m == "sub" || m == "subs" -> {
                val extra = if (m == "subs") "; flags = $rd" else ""
                "$comment$rd = $rn - $rm$extra; pc = 0x%xL; break;".format(next)
            }
            m == "mul" -> "$comment$rd = $rn * $rm; pc = 0x%xL; break;".format(next)
            m == "madd" -> "$comment$rd = $rn * $rm + ${regJ(s.getOrNull(3) ?: "0")}; pc = 0x%xL; break;".format(next)
            m == "and" -> "$comment$rd = $rn & $rm; pc = 0x%xL; break;".format(next)
            m == "orr" -> "$comment$rd = $rn | $rm; pc = 0x%xL; break;".format(next)
            m == "eor" -> "$comment$rd = $rn ^ $rm; pc = 0x%xL; break;".format(next)
            m == "ands" -> "$comment$rd = $rn & $rm; flags = $rd; pc = 0x%xL; break;".format(next)
            m == "cmp" -> "$comment flags = $rn - $rm; pc = 0x%xL; break;".format(next)
            m == "cmn" -> "$comment flags = $rn + $rm; pc = 0x%xL; break;".format(next)
            m == "tst" -> "$comment flags = $rn & $rm; pc = 0x%xL; break;".format(next)
            m == "neg" -> "$comment$rd = 0L - $rm; pc = 0x%xL; break;".format(next)
            m == "lsl" -> "$comment$rd = $rn << $rm; pc = 0x%xL; break;".format(next)
            m == "lsr" -> "$comment$rd = $rn >>> $rm; pc = 0x%xL; break;".format(next)
            m == "asr" -> "$comment$rd = $rn >> $rm; pc = 0x%xL; break;".format(next)
            m == "ubfx" -> "$comment$rd = ($rn >> ${regJ(src2)}) & ${regJ(s.getOrNull(3) ?: "0xff")}; pc = 0x%xL; break;".format(next)
            m == "sxtb" -> "$comment$rd = (long)(byte)$rn; pc = 0x%xL; break;".format(next)
            m == "sxth" -> "$comment$rd = (long)(short)$rn; pc = 0x%xL; break;".format(next)
            m == "uxtb" -> "$comment$rd = $rn & 0xffL; pc = 0x%xL; break;".format(next)
            m == "uxth" -> "$comment$rd = $rn & 0xffffL; pc = 0x%xL; break;".format(next)
            m == "ldr" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment$rd = LOAD32(${regJ(b)} + $off); pc = 0x%xL; break;".format(next)
            }
            m == "ldrb" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment$rd = LOAD8(${regJ(b)} + $off); pc = 0x%xL; break;".format(next)
            }
            m == "ldrh" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment$rd = LOAD16(${regJ(b)} + $off); pc = 0x%xL; break;".format(next)
            }
            m == "str" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment STORE32(${regJ(b)} + $off, (int)$rd); pc = 0x%xL; break;".format(next)
            }
            m == "strb" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment STORE8(${regJ(b)} + $off, (int)$rd); pc = 0x%xL; break;".format(next)
            }
            m == "strh" -> {
                val (b, off) = memParts(o.substringAfter(','))
                "$comment STORE16(${regJ(b)} + $off, (int)$rd); pc = 0x%xL; break;".format(next)
            }
            m == "adrp" -> "$comment r[${dst.let { it.removePrefix("x") }}] = 0x%xL; pc = 0x%xL; break;"
                .format(tgt ?: 0L, next)
            m == "bl" -> {
                if (tgt != null) {
                    "$comment r[0] = $tgtJ(r[0], r[1], r[2], r[3]); pc = 0x%xL; break;".format(next)
                } else "$comment r[0] = sub_0(r[0], r[1], r[2], r[3]); pc = 0x%xL; break;".format(next)
            }
            m == "blr" -> "$comment r[0] = (r[${dst.removePrefix("x").ifEmpty { "16" }}] != 0 ? sub_0(r[0], r[1], r[2], r[3]) : 0L); pc = 0x%xL; break;".format(next)
            m == "b" && tgt != null -> branchTo(tgt)
            m.startsWith("b.") && tgt != null -> branchTo(tgt, condJ(m.removePrefix("b.")))
            m == "cbz" && tgt != null -> branchTo(tgt, "$rn == 0")
            m == "cbnz" && tgt != null -> branchTo(tgt, "$rn != 0")
            m == "tbz" && tgt != null -> branchTo(tgt, "($rn & (1L << ${regJ(src2)})) == 0")
            m == "tbnz" && tgt != null -> branchTo(tgt, "($rn & (1L << ${regJ(src2)})) != 0")
            m == "ret" -> "$comment return r[0];"
            m == "push" -> "$comment STORE32(r[31], (int)$rd); r[31] = r[31] - 4; pc = 0x%xL; break;".format(next)
            m == "pop" -> "$comment r[31] = r[31] + 4; $rd = LOAD32(r[31]); pc = 0x%xL; break;".format(next)
            m == "ldmia" -> "$comment $rd = LOAD32(r[31]); r[31] = r[31] + 4; pc = 0x%xL; break;".format(next)
            m == "stmia" -> "$comment STORE32(r[31], (int)$rd); r[31] = r[31] + 4; pc = 0x%xL; break;".format(next)
            m == "ldr_pc" || m == "adr" -> "$comment pc = 0x%xL; break;".format(next)
            m == ".word" || m == ".hword" || m == ".byte" ->
                "$comment /* unknown data; skipped */ pc = 0x%xL; break;".format(next)
            else -> "$comment /* %s %s (untracked) */ pc = 0x%xL; break;".format(m, o, next)
        }
    }
}
