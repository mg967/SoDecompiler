package com.sodecompiler.app.disasm

/** One decoded instruction. */
data class Instr(
    val address: Long,
    val word: Long,             // raw 32-bit (ARM64) or 16/32-bit (ARM32)
    val mnemonic: String,
    val operands: String,
    val branchTarget: Long?,    // if this is a control-flow transfer, resolved target
    val isCall: Boolean,        // BL / BLR (call)
    val isReturn: Boolean,
    val isBarrier: Boolean      // end-of-basic-block marker
) {
    fun render(): String {
        val addrHex = "0x%08x".format(address)
        val bytesHex = "%08x".format(word and 0xffffffffL)
        return "$addrHex  $bytesHex  ${mnemonic.padEnd(8)} $operands"
    }
}
