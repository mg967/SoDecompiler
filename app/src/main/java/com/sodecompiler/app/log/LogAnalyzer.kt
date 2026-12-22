package com.sodecompiler.app.log

/**
 * Minecraft launcher (FCL / PCL / HMCL) crash-log rule engine.
 *
 * Safety-first design (crash-proof):
 *  - No catastrophic-backtracking regex (`.*` etc are banned).
 *  - Long lines are truncated before matching.
 *  - Every entry point is wrapped in try-catch so a weird file can never
 *    crash the app - worst case it reports "analysis failed".
 *
 * Mod attribution: every diagnosis tries to name the mod / class involved so
 * the user can find and fix the culprit instead of guessing.
 */
object LogAnalyzer {

    data class Diagnosis(
        val severity: String,   // "高" / "中" / "低"
        val title: String,
        val detail: String,
        val fix: String,
        val mods: List<String> = emptyList(),   // related mod names / class names
        val kind: String = ""                   // "" / "conflict" / "resourcepack"
    )

    private enum class Extract { NONE, MIXIN, CLASS, CLASS_CAUSE, MISSING_MOD, MOD_FILE, ERROR_LOAD, PROBLEM_FRAME, CONFLICT, RESOURCE_PACK }

    private data class Rule(
        val severity: String,
        val needles: List<String>,   // literal substrings, matched case-insensitively
        val title: String,
        val detail: String,
        val fix: String,
        val extract: Extract = Extract.NONE,
        val kind: String = ""
    )

    // Literal needles only - never use ".*" here.
    private val RULES: List<Rule> = listOf(
        Rule("高",
            listOf("OutOfMemoryError", "Java heap space", "GC overhead limit exceeded"),
            "内存不足 (OutOfMemoryError)",
            "JVM 堆内存耗尽。",
            "在启动器设置里把 JVM 参数的 -Xmx 调大（比如 4G/6G），不要用默认 1G；同时不要装太多 mod。"),
        Rule("高",
            listOf("Could not find or load main class", "找不到或无法加载主类"),
            "找不到主类",
            "Java 路径或版本不对，或启动器没下载完整游戏文件。",
            "在启动器设置里把 Java 路径设对；点启动器里的[重新下载游戏文件]；确认游戏版本没下坏。"),
        Rule("高",
            listOf("UnsupportedClassVersionError", "has been compiled by a more recent version"),
            "Java 版本不对",
            "游戏需要更高版本的 Java。",
            "MC 1.17+ 需要 Java 17；1.20.5+ 需要 Java 21。在启动器里切换到对应版本的 JDK。"),
        Rule("高",
            listOf("Mixin apply failed", "mixin apply failed", "was not applied", "Mixin transformation failed"),
            "Mixin 应用失败",
            "某个 mod 的 Mixin 注入失败，通常是 mod 版本冲突或 Forge/Fabric 版本不匹配。",
            "把下面的模组更新到与当前 loader 版本匹配；或暂时移除该模组。",
            Extract.MIXIN),
        Rule("高",
            listOf("NoSuchMethodError", "NoSuchFieldError", "NoClassDefFoundError"),
            "mod 类/方法缺失",
            "mod 依赖的类或方法不存在，通常是 mod 版本不兼容或依赖没装。",
            "把下面的类名/模组更新或安装对应版本；确认依赖 mod 已装。",
            Extract.CLASS),
        Rule("高",
            listOf("Caused by: java.lang.ClassNotFoundException", "Caused by: java.lang.NoClassDefFoundError"),
            "崩溃链: 类缺失",
            "崩溃根因链里缺一个类（只在 Caused by 链里报，避免正常 WARN 误报）。",
            "把下面的类名对应到它的 mod（搜类名前几个包名即可找到），检查该 mod 是否安装、版本是否兼容。",
            Extract.CLASS_CAUSE),
        Rule("高",
            listOf("GLFW error", "OpenGL error", "glGetError", "Xlib:  extension", "Failed to create window", "Failed to initialize GL"),
            "显卡 / OpenGL 错误",
            "显卡驱动、OpenGL 上下文创建失败。",
            "更新显卡驱动；如果是集显，换电脑或加 optifine；如果是虚拟机，开启 3D 加速；笔记本双显卡切独显运行。"),
        Rule("高",
            listOf("Connection refused", "java.net.ConnectException", "UnknownHostException", "SocketTimeoutException"),
            "网络连接失败",
            "连服务器或验证服务失败。",
            "检查网络；如果是离线登录，把验证关闭；如果是连服失败，换网络/加速器；确认服务器在线。"),
        Rule("高",
            listOf("InvalidSession", "InvalidSessionException", "not authenticated", "Failed to verify user", "Bad login", "Session has expired", "Authentication servers are down", "disconnected from server"),
            "登录 / 会话失败",
            "正版验证失败或会话过期。",
            "重新登录；离线账号别开正版验证；检查系统时间是否正确。"),
        Rule("高",
            listOf("A fatal error has been detected by the Java Runtime Environment", "SIGSEGV", "hs_err_pid"),
            "JVM 原生崩溃 (hs_err)",
            "Java 虚拟机在 native 代码里崩溃（SIGSEGV），通常是 mod 的 native 库/显卡驱动问题。",
            "优先处理下面的 Problematic frame 指向的库；更新显卡驱动、关光影/降低渲染设置；移除可疑的 native mod 逐个测试。",
            Extract.PROBLEM_FRAME),
        Rule("高",
            listOf("Already open", "session.lock", "Could not rename", "Could not save", "Unable to acquire lock", "file is locked", "File lock"),
            "存档/文件被占用",
            "另一个 MC 实例还开着，或存档被锁。",
            "关闭所有 MC 进程；检查任务管理器里有没有 javaw.exe；删除存档目录下的 session.lock（如确已关闭）。"),
        Rule("中",
            listOf("Missing Mod", "Missing mod", "requires version", "requires a mod", "requires at least"),
            "mod 依赖缺失",
            "有 mod 要求另一个 mod 或某个版本。",
            "把下面列出的缺失 mod 下载到对应版本。",
            Extract.MISSING_MOD),
        Rule("中",
            listOf("FML has discovered a problem", "For Mod Loader:", "Loading error"),
            "Forge 加载错误",
            "Forge 在加载阶段发现问题。",
            "往下翻日志找 Caused by: 行，那才是根因；常见是 mod 冲突。",
            Extract.MISSING_MOD),
        Rule("中",
            listOf("crash report saved to", "Crash report saved to", "crash-reports"),
            "已生成崩溃报告",
            "MC 写了一份 crash-report 文件。",
            "打开 .minecraft/crash-reports/ 下最新的 .txt，里面有完整堆栈；把里面 'Description' 和 'Caused by' 发给启动器分析或我。"),
        Rule("中",
            listOf("Too many requests", "Cloudflare"),
            "下载被限流",
            "从 Mojang/CDN 下载文件时被限流。",
            "挂代理或换启动器源；PCL/HMCL 设置里换下载源（BMCLAPI 等）。"),
        Rule("中",
            listOf("not a mod", "Invalid mod file", "invalid mod"),
            "无效 mod 文件",
            "mods 文件夹里有文件不是合法 mod（可能放错了 jar 或下坏了）。",
            "把下面点名的文件从 mods 里移走；确认从官网下载完整。",
            Extract.MOD_FILE),
        Rule("中",
            listOf("Error loading class", "classloading error"),
            "类加载警告",
            "mod 尝试加载客户端专用类失败，多数是加载器在服务端/数据生成环境跳过渲染类的正常警告，不一定是崩溃。",
            "如果游戏能正常进，可忽略；如果伴随崩溃，看下面的类名对应哪个 mod 是否版本不兼容。",
            Extract.ERROR_LOAD),
        Rule("高",
            listOf("mod resolution", "conflict", "Conflicts", "conflicts with", "Missing or unsupported mandatory dependencies"),
            "模组冲突",
            "加载器检测到模组之间存在冲突或依赖不满足。",
            "把下面列出的冲突双方更新到互相兼容的版本，或移除其中不需要的一个。",
            Extract.CONFLICT, "conflict"),
        Rule("高",
            listOf("Failed to load pack", "Error loading pack", "Error loading resource pack", "Error loading resourcepack", "Exception loading pack", "pack loading failed", "Failed to load resourcepack", "Couldn't load resource pack", "Unable to load pack", "Failed to load resource pack"),
            "资源包/材质包加载失败",
            "某个材质包（资源包）加载出错。",
            "把下面点名的资源包从 resourcepacks 文件夹移出或重装；确认 zip 没损坏、格式是 zip 而不是文件夹。",
            Extract.RESOURCE_PACK, "resourcepack"),
        Rule("中",
            listOf("Failed to download", "DownloadException", "Cannot download", "Unable to download", "Download failed", "download failed"),
            "文件下载失败 (FCL)",
            "FCL 下载文件失败，通常是网络或下载源问题。",
            "检查网络/代理；在 FCL 设置里切换下载源（MCBBS / BMCLAPI / 官方）；稍后重试。"),
        Rule("中",
            listOf("NetworkException", "ConnectException", "SocketTimeoutException", "Connection reset", "UnknownHostException", "Connection refused"),
            "网络连接异常 (FCL)",
            "FCL 连接服务器失败或中断。",
            "检查网络/代理；多试几次；切换镜像源。"),
        Rule("高",
            listOf("Failed to parse config", "Config exception", "Invalid config", "JSON parse error", "Cannot parse config"),
            "配置文件损坏 (FCL)",
            "FCL 的配置文件读取失败。",
            "备份后删除 /FCL/ 目录下对应的 .json 配置文件让 FCL 重新生成；或重装 FCL。"),
        Rule("低",
            listOf("com.tungsten.fcl", "[com.tungsten.fcl"),
            "FCL 启动器自身日志",
            "这是 FCL 应用自身的操作日志（不是游戏启动/崩溃日志），所以模组冲突等游戏类分析不适用。",
            "要看游戏崩溃原因，请在 FCL 里导出游戏日志，或用本 App 打开 crash-reports 下的 latest.log / hs_err 文件。"),
        Rule("低",
            listOf("Setting user:", "Loading for game:"),
            "正常启动信息",
            "这些不是错误，是日志里的正常输出。",
            "无需处理。"),
    )

    // Up to 2 MB of log text is analyzed; logs bigger than this are truncated
    // from the front. Large NeoForge debug.log files can exceed 1.4 MB, and the
    // mod-loading / conflict lines usually sit in the middle, so keep the cap
    // generous while staying safe on phones.
    // Up to 16 MB of log text is analyzed; logs bigger than this are truncated
    // from the front. Large NeoForge debug.log files can exceed 1.4 MB, and the
    // mod-loading / conflict lines usually sit in the middle, so keep the cap
    // generous while staying safe on phones.
    private val MAX_TEXT_LEN = 16_000_000
    private val MAX_LINE_LEN = 600

    /** Trim the log so pathological files can never blow memory. */
    private fun normalize(log: String): String {
        val limited = if (log.length > MAX_TEXT_LEN) log.substring(0, MAX_TEXT_LEN) else log
        val sb = StringBuilder(limited.length)
        var lineLen = 0
        for (c in limited) {
            if (c == '\n') {
                sb.append('\n')
                lineLen = 0
            } else {
                if (lineLen < MAX_LINE_LEN) sb.append(c)
                lineLen++
            }
        }
        return sb.toString()
    }

    // ---- safe extractors (no ".*", bounded input) ----

    private val RE_MIXIN_FROM = Regex("""from mod "([^"]+)"""")
    private val RE_MIXIN_NAME = Regex("""mixin\s+"?([a-zA-Z0-9_.\-]+)\.(json|mixins\.json)?"? apply""")
    private val RE_CLASS_ERR = Regex("""(?:ClassNotFoundException|NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError):\s*([a-zA-Z0-9_$.]+)""")
    private val RE_MISSING_MOD = Regex("""Missing mod(?:s)?\s+"?([a-zA-Z0-9_.\- ]+?)"?(?:\s|:|\()""")
    private val RE_REQUIRES_MOD = Regex("""requires (?:mod )?['"]?([A-Za-z0-9_.\-]+)['"]?(?:\s|$|,|:)""")
    private val RE_INVALID_MOD = Regex("""(?:Invalid mod file|not a mod)[^\n]*?([a-zA-Z0-9_.\-]+\.jar)""")
    private val RE_ERROR_LOAD = Regex("""Error loading class:\s*([a-zA-Z0-9_/$.\-]+)""")
    private val RE_FOUND_MOD = Regex("""Found mod file "?([^"\\/]+?\.jar)"?""")
    private val RE_MISSING_DEPS = Regex("""Missing or unsupported mandatory dependencies:\s*\[([^\]]+)\]""")
    private val RE_CONFLICTS_WITH = Regex("""(?:conflicts? with|conflict with) mod '([^']+)'""")
    private val RE_CONFLICT_PAIR = Regex("""mod '([^']+)' conflicts? with (?:mod )?'([^']+)'""")
    private val RE_FABRIC_REQUIRES = Regex("""- Mod '([^']+)' requires (?:mod )?'([^']+)'""")
    private val RE_MODFILE_REQUIRES = Regex("""Mod file "([^"]+?\.jar)" requires (?:mod )?'?([^'"]+)""")
    private val RE_QUOTED_REQUIRES = Regex("""'([^']+)' requires (?:mod )?'([^']+)'""")
    private val RE_MOD_PAIR = Regex("""mods? '([^']+)' and '([^']+)'""")
    private val RE_PACK_FOUND = Regex("""(?:Found resourcepack file|Found resource pack|Loading resource pack|Loaded resource pack|Using resource pack)\s+"?([^"\n]+)"?\s*(?:,|$|\n)""")
    private val RE_PACK_NAMED = Regex("""(?:Failed to load pack|Error loading pack|Error loading resource pack|Error loading resourcepack|Exception loading pack)\s*:?\s*"?([^"\n]+)"?""")

    private fun unique(rows: List<String>, max: Int = 8): List<String> {
        val seen = LinkedHashSet<String>()
        for (r in rows) {
            val v = r.trim()
            if (v.isNotEmpty() && seen.size < max) seen.add(v)
            if (seen.size >= max) break
        }
        return seen.toList()
    }

    private fun extractBy(log: String, kind: Extract): List<String> = when (kind) {
        Extract.MIXIN -> {
            val r = ArrayList<String>()
            r += RE_MIXIN_FROM.findAll(log).map { it.groupValues[1] }
            r += RE_MIXIN_NAME.findAll(log).map { it.groupValues[1] }
            unique(r)
        }
        Extract.CLASS -> unique(RE_CLASS_ERR.findAll(log).map { it.groupValues[1] }.toList())
        Extract.CLASS_CAUSE -> {
            val lines = log.split('\n')
            val out = ArrayList<String>()
            for (line in lines) {
                val low = line.lowercase()
                if (low.startsWith("caused by") || low.contains("caused by:")) {
                    RE_CLASS_ERR.find(line)?.let { out += it.groupValues[1] }
                }
            }
            unique(out)
        }
        Extract.MISSING_MOD -> {
            val r = ArrayList<String>()
            r += RE_MISSING_MOD.findAll(log).map { it.groupValues[1] }
            r += RE_REQUIRES_MOD.findAll(log).map { it.groupValues[1] }
            val stop = setOf("mod", "version", "a", "an", "the", "of", "or", "above", "found", "but", "and", "for", "with")
            val ver = Regex("""\d+(\.\d+)*""")
            unique(r.filter { it.lowercase() !in stop && !ver.matches(it) })
        }
        Extract.MOD_FILE -> unique(RE_INVALID_MOD.findAll(log).map { it.groupValues[1] }.toList())
        Extract.ERROR_LOAD -> unique(RE_ERROR_LOAD.findAll(log).map { it.groupValues[1] }.toList(), 5)
        Extract.PROBLEM_FRAME -> {
            val lines = log.split('\n')
            val out = ArrayList<String>()
            val reLib = Regex("""\[([^\]\s]+\.so)[^\]]*\]""")
            val reJava = Regex("""#\s*J\s+\d+\s+([^\s(]+)""")
            val reNative = Regex("""#\s*C\s+([^\s]+)""")
            var inProblem = false
            for (line in lines) {
                val t = line.trim()
                if (!inProblem) {
                    if (t.contains("Problematic frame")) inProblem = true
                    continue
                }
                if (!t.startsWith("#")) break
                val lib = reLib.find(t)
                if (lib != null) { out += lib.groupValues[1]; continue }
                val jm = reJava.find(t)
                if (jm != null) { out += jm.groupValues[1]; continue }
                val cm = reNative.find(t)
                if (cm != null) {
                    val v = cm.groupValues[1]
                    if (v != "0x0000000000000000" && v != "0x0" && v != "#") out += v
                    continue
                }
                if (t == "#") continue
                if (t.startsWith("# Failed") || t.startsWith("# If") || t.startsWith("# The") || t.startsWith("# See")) continue
                break
            }
            unique(out, 3)
        }
        Extract.CONFLICT -> {
            val out = ArrayList<String>()
            RE_MISSING_DEPS.findAll(log).forEach { m ->
                m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { out += it }
            }
            RE_CONFLICT_PAIR.findAll(log).forEach { m ->
                out += m.groupValues[1]; out += m.groupValues[2]
            }
            RE_CONFLICTS_WITH.findAll(log).forEach { m -> out += m.groupValues[1] }
            RE_FABRIC_REQUIRES.findAll(log).forEach { m ->
                out += m.groupValues[1]; out += m.groupValues[2]
            }
            RE_MODFILE_REQUIRES.findAll(log).forEach { m ->
                out += m.groupValues[1].removeSuffix(".jar"); out += m.groupValues[2]
            }
            RE_MOD_PAIR.findAll(log).forEach { m ->
                out += m.groupValues[1]; out += m.groupValues[2]
            }
            RE_QUOTED_REQUIRES.findAll(log).forEach { m ->
                out += m.groupValues[1]; out += m.groupValues[2]
            }
            if (out.isEmpty()) {
                // Fallback: pull any quoted names (mod ids / jar names) from
                // lines that talk about conflicts / requirements / missing mods.
                val reQuoted = Regex("""['"]([^'"]{2,60})['"]""")
                for (line in log.split('\n')) {
                    val ll = line.lowercase()
                    if (ll.contains("conflict") || ll.contains("requires") ||
                        ll.contains("missing mod") || ll.contains("incompatible") ||
                        ll.contains("dependency")) {
                        reQuoted.findAll(line).forEach { out += it.groupValues[1] }
                    }
                }
            }
            unique(out, 10)
        }
        Extract.RESOURCE_PACK -> {
            val out = ArrayList<String>()
            RE_PACK_FOUND.findAll(log).forEach { m -> out += m.groupValues[1].trim() }
            RE_PACK_NAMED.findAll(log).forEach { m -> out += m.groupValues[1].trim() }
            unique(out, 6)
        }
        Extract.NONE -> emptyList()
    }

    /**
     * All mods mentioned as loaded in the log (Found mod file "x.jar").
     */
    fun detectMods(log: String): List<String> = try {
        val text = normalize(log)
        val jars = RE_FOUND_MOD.findAll(text).map { it.groupValues[1] }.toList()
        val names = jars.map { j ->
            var n = j.substringAfterLast('/').substringAfterLast('\\')
            if (n.endsWith(".jar")) n = n.dropLast(4)
            n
        }
        unique(names, 60)
    } catch (t: Throwable) {
        emptyList()
    }

    fun analyze(log: String): List<Diagnosis> = try {
        val text = normalize(log)
        val lower = text.lowercase()
        val out = ArrayList<Diagnosis>()
        val seen = HashSet<String>()
        for (r in RULES) {
            if (r.needles.any { lower.contains(it.lowercase()) }) {
                if (seen.add(r.title)) {
                    val mods = extractBy(text, r.extract)
                    out.add(Diagnosis(r.severity, r.title, r.detail, r.fix, mods, r.kind))
                }
            }
        }
        val cause = CAUSE_RE.find(text)
        if (cause != null) {
            val cm = cause.groupValues[1].trim()
            // Network-ish causes are routine on FCL (update check, realms) and
            // are not the reason a game failed to load, so don't flag them high.
            val netOnly = cm.contains("EOFException") || cm.contains("SSL") ||
                    cm.contains("ConnectException") || cm.contains("SocketTimeout") ||
                    cm.contains("UnknownHostException") || cm.contains("Realms")
            if (!netOnly) {
                var msg = cm
                if (msg.length > 200) msg = msg.take(200) + "…"
                val causeMods = RE_CLASS_ERR.find(msg)?.let { listOf(it.groupValues[1]) } ?: emptyList()
                out.add(0, Diagnosis("高", "根因 (Caused by)", msg,
                    "顺着这条消息搜，或直接把它发给 AI/论坛问。", causeMods))
            }
        }
        // FCL 模组更新列表 CSV (fcl-mod-update-list-*.csv)
        val csvUpdates = parseModUpdateCsv(text)
        if (csvUpdates.isNotEmpty()) {
            out.add(0, Diagnosis("低", "FCL 模组可更新 (更新列表)",
                "检测到 ${csvUpdates.size} 个模组有新版可用。",
                "在 FCL 的模组管理里点更新即可；不更新不影响启动。", csvUpdates))
        }
        if (out.isEmpty()) {
            out.add(Diagnosis("低", "未识别出已知错误", "没匹配到常见崩溃模式。",
                "把日志里带 Exception/Error 的行发给 AI，或看启动器自带的分析；也可能是启动器本身的问题，不是游戏崩溃。"))
        }
        out
    } catch (t: Throwable) {
        listOf(Diagnosis("低", "分析过程出错", t.message ?: t.javaClass.simpleName,
            "这个文件比较特殊，分析器没能处理。不影响 App 使用，可换一个日志试试。"))
    }

    private val CAUSE_RE = Regex("Caused by:\\s*(.+)")

    /**
     * Which launcher produced this log: FCL / PCL2 / HMCL / 未知.
     */
    fun detectLauncher(log: String): String = try {
        val lower = log.take(30000).lowercase()
        val has = { s: String -> lower.contains(s) }
        when {
            has("fold craft launcher") || has("pojav") || has("fcl version") ||
                has("fcl[") || has("[fcl]") || has("fcl/") || has("org.fcl") || has("(fcl") ||
                has("com.tungsten.fcl") || has("tungsten.fcl") -> "FCL"
            has("plain craft launcher") || has("pcl2") || has("pcl start") ||
                has("pcl2") || has("net.ghostclient.pcl") -> "PCL2"
            has("hello minecraft! launcher") || has("hmcl") || has("hellominecraft") ||
                has("org.jackhuang.hmcl") -> "HMCL"
            else -> "未知"
        }
    } catch (t: Throwable) {
        "未知"
    }

    /**
     * One-line auto-analysis verdict shown above the diagnosis cards.
     * Picks the single most likely culprit instead of dumping every rule hit.
     */
    fun autoSummary(diagnoses: List<Diagnosis>): String {
        return try {
            if (diagnoses.isEmpty()) return "日志中没有识别出问题。"
            val hsErr = diagnoses.firstOrNull { it.title.contains("原生崩溃") }
            val conflict = diagnoses.firstOrNull { it.kind == "conflict" }
            val pack = diagnoses.firstOrNull { it.kind == "resourcepack" }
            val oom = diagnoses.firstOrNull { it.title.contains("内存不足") }
            val cause = diagnoses.firstOrNull { it.title.contains("根因") }
            val high = diagnoses.filter { it.severity == "高" }
            val mid = diagnoses.filter { it.severity == "中" }
            when {
                hsErr != null ->
                    "结论：JVM 原生崩溃（可能是指纹/渲染驱动/模组的原生库问题）。" +
                        (if (hsErr.mods.isNotEmpty()) " 崩溃点附近：${hsErr.mods.take(2).joinToString(" · ")}。" else "")
                conflict != null && conflict.mods.isNotEmpty() ->
                    "结论：模组冲突/依赖问题，点名：${conflict.mods.take(6).joinToString("、")}。先更新或移除这些模组再启动。"
                pack != null && pack.mods.isNotEmpty() ->
                    "结论：资源包加载失败，点名：${pack.mods.take(3).joinToString("、")}。移出 resourcepacks 文件夹或重装即可。"
                oom != null -> "结论：内存不足。调大启动器的 -Xmx 参数，或减少模组数量。"
                cause != null && cause.mods.isNotEmpty() ->
                    "结论：根因异常与 ${cause.mods.joinToString("、")} 相关。${cause.detail.take(60)}"
                high.isNotEmpty() ->
                    "结论：检测到 ${high.size} 个高危问题（${high.take(3).joinToString("；") { it.title }}）。按卡片建议处理。"
                mid.isNotEmpty() ->
                    "结论：没有致命错误，但有 ${mid.size} 个警告（${mid.take(2).joinToString("；") { it.title }}）。可正常游玩。"
                else -> "结论：日志没有发现严重错误，基本正常。"
            }
        } catch (t: Throwable) {
            "自动分析失败"
        }
    }

    /**
     * FCL mod-update-list CSV: header "Source File Name,Current Version,Target Version,Update Source".
     * Returns lines like "name: old → new".
     */
    private val CSV_HEAD = "source file name,current version,target version,update source"

    private fun parseModUpdateCsv(log: String): List<String> {
        return try {
            val lines = log.lines()
            if (lines.isEmpty() || lines.first().trim().lowercase() != CSV_HEAD) {
                emptyList()
            } else {
                val out = ArrayList<String>()
                for (line in lines.drop(1)) {
                    if (line.isBlank()) continue
                    val cols = line.split(',')
                    if (cols.size < 3) continue
                    val name = cols[0].trim()
                    val cur = cols[1].trim().removeSuffix(".jar").take(40)
                    val target = cols[2].trim().removeSuffix(".jar").take(40)
                    if (name.isNotEmpty() && target.isNotEmpty()) out += "$name: $cur → $target"
                }
                unique(out, 20)
            }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun quickSummary(log: String): String = try {
        val text = normalize(log)
        val lower = text.lowercase()
        val sb = StringBuilder()
        var errCount = 0
        var i = 0
        while (i < lower.length) {
            val nl = lower.indexOf('\n', i)
            val end = if (nl < 0) lower.length else nl
            val line = lower.substring(i, end)
            val rawLine = text.substring(i, end)
            if (line.contains("error") || line.contains("fatal") ||
                line.contains("exception") || line.contains("crash")) {
                sb.appendLine(rawLine.trim().take(300))
                errCount++
                if (errCount >= 20) break
            }
            if (nl < 0) break
            i = nl + 1
        }
        if (sb.isEmpty()) "(日志里没找到明显错误行)" else sb.toString()
    } catch (t: Throwable) {
        "(分析出错: ${t.message ?: t.javaClass.simpleName})"
    }
}
