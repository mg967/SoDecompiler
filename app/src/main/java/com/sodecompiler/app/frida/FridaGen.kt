package com.sodecompiler.app.frida

/**
 * Frida script templates generated for the currently loaded .so.
 *
 * Everything is plain text: the user copies it into a .js file and runs
 *   frida -U -f <package> -l hook.js --no-pause
 * Templates cover:
 *  1. enumerating the module's exported functions and printing addresses/offsets
 *  2. hooking a chosen JNI function, dumping x0..x7 and decoding jstring args
 *  3. replacing the return value in onLeave (int / long / boolean / pointer / string)
 */
object FridaGen {

    private fun jstringHelper() = """
    // ---------- jstring 解码（失败则按普通指针显示） ----------
    function tryJString(env, p) {
        try {
            if (p === null || p.isNull()) return "<null>";
            var chars = env.getStringUtfChars(p, null);
            var s = chars.readUtf8String();
            env.releaseStringUtfChars(p, chars);
            return "=> \"" + s + "\"";
        } catch (e) {
            return "（非字符串 / 解码失败）";
        }
    }
""".trimIndent()

    /** Full script: module info + all exported functions + optional hook block. */
    fun build(
        moduleName: String,
        exports: List<Pair<String, Long>>,          // name, offset from module base
        hookFunc: String?,
        hookOffset: Long?,
        printArgs: Boolean,
        modifyReturn: Boolean,
        returnType: String,
        returnValue: String
    ): String {
        val mod = moduleName.ifEmpty { "libtarget.so" }
        val sb = StringBuilder()
        sb.appendLine("// ============================================================")
        sb.appendLine("//  SoDecompiler · Frida Hook 模板（由 so文件查看器生成）")
        sb.appendLine("//  目标模块: $mod")
        sb.appendLine("//  用法:")
        sb.appendLine("//    启动即注入:  frida -U -f <包名> -l hook.js --no-pause")
        sb.appendLine("//    附加进程:    frida -U <包名或PID> -l hook.js")
        sb.appendLine("//  提示：Android 需 root 或使用可调试包 / frida-gadget")
        sb.appendLine("// ============================================================")
        sb.appendLine()
        sb.appendLine("Java.perform(function () {")
        sb.appendLine("    var MODULE_NAME = \"$mod\";")
        sb.appendLine()
        sb.appendLine("    var mod = Process.findModuleByName(MODULE_NAME);")
        sb.appendLine("    if (!mod) {")
        sb.appendLine("        console.log(\"[!] 模块未加载: \" + MODULE_NAME);")
        sb.appendLine("        console.log(\"[*] 当前已加载的模块:\");")
        sb.appendLine("        Process.enumerateModules().forEach(function (m) {")
        sb.appendLine("            console.log(\"    \" + m.name + \"  @ \" + m.base);")
        sb.appendLine("        });")
        sb.appendLine("        return;")
        sb.appendLine("    }")
        sb.appendLine("    console.log(\"[*] \" + MODULE_NAME + \" base=\" + mod.base + \" size=\" + mod.size);")
        sb.appendLine("    console.log(\"[*] path=\" + mod.path);")
        sb.appendLine()
        sb.appendLine("    // ============ 1. 遍历导出函数，打印地址 / 偏移 ============")
        sb.appendLine("    var exports = Module.enumerateExports(MODULE_NAME);")
        sb.appendLine("    console.log(\"[*] 导出条目: \" + exports.length);")
        sb.appendLine("    exports.forEach(function (e) {")
        sb.appendLine("        if (e.type !== \"function\") return;")
        sb.appendLine("        var off = e.address.sub(mod.base);")
        sb.appendLine("        console.log(\"[EXP] \" + e.name + \"\\t\" + e.address + \"\\toffset=0x\" + off.toString(16));")
        sb.appendLine("    });")
        sb.appendLine()
        sb.append(jstringHelper())
        sb.appendLine()

        if (hookFunc != null || hookOffset != null) {
            sb.appendLine("    // ============ 2. Hook 目标函数 ============")
            if (hookOffset != null && hookOffset >= 0) {
                sb.appendLine("    // 由 PC 端静态分析得到的偏移: base + 0x${hookOffset.toString(16)}")
                sb.appendLine("    var TARGET = mod.base.add(0x${hookOffset.toString(16)});")
            } else {
                sb.appendLine("    // 按导出名定位（若被混淆可改为 mod.base.add(0x...)：用 PC 端算出的偏移）")
                sb.appendLine("    var TARGET = Module.findExportByName(MODULE_NAME, \"$hookFunc\");")
                sb.appendLine("    // var TARGET = mod.base.add(0x123456);  // <- 换成你在 PC 上算出的偏移")
            }
            sb.appendLine("    if (TARGET === null) {")
            sb.appendLine("        console.log(\"[!] 未找到目标函数，请确认导出名或改用偏移\");")
            sb.appendLine("        return;")
            sb.appendLine("    }")
            sb.appendLine("    console.log(\"[*] Hook 目标 @ \" + TARGET + \"  (offset 0x\" + TARGET.sub(mod.base).toString(16) + \")\");")
            sb.appendLine()
            sb.appendLine("    Interceptor.attach(TARGET, {")
            sb.appendLine("        onEnter: function (args) {")
            sb.appendLine("            this.env = Java.vm.getEnv();   // JNIEnv*")
            sb.appendLine("            console.log(\"\\n[+] ${hookFunc ?: "target"} 被调用\");")
            if (printArgs) {
                sb.appendLine("            console.log(\"    arg0(JNIEnv*)=\" + args[0]);")
                sb.appendLine("            console.log(\"    arg1(jobject/jclass)=\" + args[1]);")
                sb.appendLine("            // ARM64: x2..x7 为后续参数；自动尝试按 jstring 解码")
                sb.appendLine("            for (var i = 2; i < 8; i++) {")
                sb.appendLine("                console.log(\"    arg[\" + i + \"]=\" + args[i] + \" \" + tryJString(this.env, args[i]));")
                sb.appendLine("            }")
            }
            sb.appendLine("        },")
            sb.appendLine("        onLeave: function (retval) {")
            sb.appendLine("            console.log(\"    retval=\" + retval);")
            if (modifyReturn) {
                sb.appendLine()
                sb.appendLine("            // ============ 3. 动态修改返回值 ============")
                when (returnType) {
                    "string" -> {
                        sb.appendLine("            var env = this.env || Java.vm.getEnv();")
                        sb.appendLine("            var fake = env.newStringUtf(\"${escapeJs(returnValue)}\");")
                        sb.appendLine("            retval.replace(fake);")
                        sb.appendLine("            console.log(\"    -> 返回值已替换为字符串: ${escapeJs(returnValue)}\");")
                    }
                    "boolean" -> {
                        val v = if (returnValue.trim() == "true" || returnValue.trim() == "1") "1" else "0"
                        sb.appendLine("            retval.replace(ptr($v));")
                        sb.appendLine("            console.log(\"    -> 返回值已替换为 $v (boolean)\");")
                    }
                    "pointer" -> {
                        sb.appendLine("            retval.replace(${normalizePtr(returnValue)});")
                        sb.appendLine("            console.log(\"    -> 返回值已替换为指针\");")
                    }
                    "long" -> {
                        sb.appendLine("            retval.replace(ptr(${normalizeNumber(returnValue)}));")
                        sb.appendLine("            console.log(\"    -> 返回值已替换为 long\");")
                    }
                    else -> {
                        sb.appendLine("            retval.replace(ptr(${normalizeNumber(returnValue)}));")
                        sb.appendLine("            console.log(\"    -> 返回值已替换为 int\");")
                    }
                }
            }
            sb.appendLine("        }")
            sb.appendLine("    });")
        } else {
            sb.appendLine("    // ============ 2. Hook 示例（取消注释并填入目标） ============")
            sb.appendLine("    // var TARGET = Module.findExportByName(MODULE_NAME, \"JNI_OnLoad\");")
            sb.appendLine("    // Interceptor.attach(TARGET, {")
            sb.appendLine("    //     onEnter: function (args) {")
            sb.appendLine("    //         console.log(\"[+] called, arg0=\" + args[0]);")
            sb.appendLine("    //         var env = Java.vm.getEnv();")
            sb.appendLine("    //         for (var i = 2; i < 8; i++) console.log(\"    arg[\" + i + \"]=\" + args[i] + \" \" + tryJString(env, args[i]));")
            sb.appendLine("    //     },")
            sb.appendLine("    //     onLeave: function (retval) { console.log(\"    ret=\" + retval); }")
            sb.appendLine("    // });")
        }

        if (exports.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("    // ---------- 本模块导出函数清单（供复制参考，已注释） ----------")
            exports.take(400).forEach { (name, off) ->
                sb.appendLine("    // 0x${off.toString(16)}  $name")
            }
            if (exports.size > 400) sb.appendLine("    // ... 其余 ${exports.size - 400} 个见 App 内列表")
        }
        sb.appendLine("});")
        return sb.toString()
    }

    private fun escapeJs(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private fun normalizeNumber(s: String): String {
        val t = s.trim()
        if (t.isEmpty()) return "1"
        if (t.startsWith("0x", true)) {
            val v = t.drop(2).toLongOrNull(16) ?: return "1"
            return v.toString()
        }
        return t.toLongOrNull()?.toString() ?: "1"
    }

    private fun normalizePtr(s: String): String {
        val t = s.trim()
        if (t.isEmpty()) return "ptr(0x1)"
        return if (t.startsWith("ptr(", true)) t else "ptr(${if (t.startsWith("0x", true)) t else "0x$t"})"
    }
}
