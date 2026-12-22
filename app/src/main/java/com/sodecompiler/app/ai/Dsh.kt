package com.sodecompiler.app.ai

/**
 * DSH（DeepSeek Harness，命令名 dsh）适配层。
 *
 * DSH 是「一切皆插件」的 Agent 运行时，模型路由写在：
 *   $DSH_HOME/profiles/web/cordis.patch.yml   （Web UI 写进去的 providers/models）
 *   $DSH_HOME/settings.yaml                   （旧版/手写形式）
 *   $DSH_HOME/.credentials.yaml               （密钥本体）
 * 默认 $DSH_HOME = ~/.dsh。
 *
 * 我们不重造 DSH，只做两件事：
 *  1. 把 DSH 里已经配好的 provider / 模型 / 密钥，映射成软件 AI 系统的「引擎」——
 *     这样 AI 面板、悬浮窗、导入器、命令方块助手，走的都是同一套 DSH 渠道；
 *  2. 提供检测 / 安装 / 启动 DSH 的脚本，让手机上也能跑（Termux，Node 18+）。
 *
 * 只解析我们需要的层级：providers -> id -> {api, baseURL, apiKeyEnv, models[]}。
 * YAML 的复杂结构（锚点、多行块）一概不碰，遇到就跳过，不猜。
 */
object Dsh {

    data class Route(
        val providerId: String,
        val displayName: String,
        val api: String,          // openai-completions / openai-responses / anthropic-messages
        val baseUrl: String,
        val apiKey: String = "",
        val keyEnv: String = "",
        val models: List<String> = emptyList()
    ) {
        /** 软件目前只走 OpenAI Chat Completions 协议 */
        val usable: Boolean
            get() = api.contains("openai-completions", true) && baseUrl.isNotBlank() && models.isNotEmpty()

        fun label(): String = "$displayName（$providerId）· ${models.size} 个模型"
    }

    data class Scan(
        val home: String,
        val nodeFound: Boolean,
        val nodeVersion: String,
        val dshFound: Boolean,
        val dshVersion: String,
        val routes: List<Route>,
        val filesRead: List<String>,
        val note: String = ""
    ) {
        val ready: Boolean get() = nodeFound && dshFound
    }

    // ---------------------------------------------------------------- 读取

    /** Termux 里一次性把所有相关文件冲出来，App 自己没有权限读 /data/data/com.termux */
    val READ_SCRIPT: String = """
set +e
H="${'$'}{DSH_HOME:-${'$'}HOME/.dsh}"
echo "==HOME==${'$'}H"
echo "==NODE=="
command -v node >/dev/null 2>&1 && echo "node ${'$'}(node -v 2>/dev/null)" || echo "node 未安装"
echo "==DSH=="
command -v dsh >/dev/null 2>&1 && echo "dsh 已安装 ${'$'}(dsh --version 2>/dev/null | head -1)" || echo "dsh 未安装"
for F in "${'$'}H/profiles/web/cordis.patch.yml" "${'$'}H/cordis.patch.yml" "${'$'}H/settings.yaml" "${'$'}H/.credentials.yaml"; do
  if [ -f "${'$'}F" ]; then
    echo "==FILE==${'$'}F"
    cat "${'$'}F" 2>/dev/null
    echo "==END=="
  fi
done
echo "==DONE=="
""".trimIndent()

    /** AI 工具用的一行探测：只回答「能不能用 / 有哪些渠道」，不打印密钥 */
    val PROBE_SCRIPT: String = """
set +e
echo "node: ${'$'}(node -v 2>/dev/null || echo 未安装)"
echo "dsh: ${'$'}(command -v dsh >/dev/null 2>&1 && dsh --version 2>/dev/null | head -1 || echo 未安装)"
H="${'$'}{DSH_HOME:-${'$'}HOME/.dsh}"
echo "DSH_HOME: ${'$'}H"
if [ -f "${'$'}H/profiles/web/cordis.patch.yml" ]; then
  echo "providers:"; grep -nE "^\s{2,}[A-Za-z0-9_.-]+:\s*$" "${'$'}H/profiles/web/cordis.patch.yml" 2>/dev/null | head -20
  echo "models:"; grep -nE "^\s*-\s*id:" "${'$'}H/profiles/web/cordis.patch.yml" 2>/dev/null | head -30
else
  echo "还没有 profiles/web/cordis.patch.yml"
fi
""".trimIndent()

    /** PC 版直接读文件列表 */    fun candidateFiles(home: String): List<String> = listOf(
        "$home/profiles/web/cordis.patch.yml",
        "$home/cordis.patch.yml",
        "$home/settings.yaml",
        "$home/.credentials.yaml"
    )

    /** 解析 READ_SCRIPT 的输出 */
    fun parseScan(stdout: String, homeHint: String = "~/.dsh"): Scan {
        var home = homeHint
        var nodeFound = false
        var nodeVer = ""
        var dshFound = false
        var dshVer = ""
        val files = LinkedHashMap<String, String>()
        var current: String? = null
        val buf = StringBuilder()
        stdout.lineSequence().forEach { line ->
            when {
                line.startsWith("==HOME==") -> home = line.removePrefix("==HOME==").trim()
                line.startsWith("==NODE==") -> {
                    val v = line.removePrefix("==NODE==").trim()
                    nodeFound = v.contains("node v", true) || v.startsWith("node")
                    nodeVer = v
                }
                line.startsWith("==DSH==") -> {
                    val v = line.removePrefix("==DSH==").trim()
                    dshFound = !v.contains("未安装")
                    dshVer = v
                }
                line.startsWith("==FILE==") -> {
                    current?.let { files[it] = buf.toString() }
                    buf.setLength(0)
                    current = line.removePrefix("==FILE==").trim()
                }
                line.startsWith("==END==") -> {
                    current?.let { files[it] = buf.toString() }
                    buf.setLength(0); current = null
                }
                current != null -> buf.appendLine(line)
            }
        }
        val routes = ArrayList<Route>()
        files.forEach { (path, text) ->
            routes.addAll(parseProviders(text, path.endsWith(".credentials.yaml")))
        }
        // 合并同名 provider 的密钥
        val merged = LinkedHashMap<String, Route>()
        routes.forEach { r ->
            val old = merged[r.providerId]
            merged[r.providerId] = if (old == null) r else old.copy(
                apiKey = r.apiKey.ifBlank { old.apiKey },
                models = if (r.models.isEmpty()) old.models else r.models,
                baseUrl = r.baseUrl.ifBlank { old.baseUrl }
            )
        }
        return Scan(
            home = home,
            nodeFound = nodeFound,
            nodeVersion = nodeVer,
            dshFound = dshFound,
            dshVersion = dshVer,
            routes = merged.values.filter { it.baseUrl.isNotBlank() || it.models.isNotEmpty() },
            filesRead = files.keys.toList(),
            note = if (files.isEmpty()) "没找到 DSH 配置文件：先在 DSH 设置里添加一个模型渠道，或确认 DSH_HOME。" else ""
        )
    }

    /**
     * 极简 providers 解析。支持两种常见形状：
     *   llm-pi-ai:\n  providers:\n    my-gateway:\n      api: ...\n      models:\n        - id: xxx
     *   - id: llm-pi-ai\n  config:\n    providers:\n      ...
     */
    fun parseProviders(yaml: String, isCredentials: Boolean = false): List<Route> {
        val lines = yaml.lines()
        val out = ArrayList<Route>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (!line.trimStart().startsWith("providers:")) { i++; continue }
            val baseIndent = indentOf(line)
            i++
            // 逐个 provider
            while (i < lines.size) {
                val l = lines[i]
                if (l.isBlank()) { i++; continue }
                val ind = indentOf(l)
                if (ind <= baseIndent) break
                val trimmed = l.trim()
                if (!trimmed.endsWith(":")) { i++; continue }
                val pid = trimmed.removeSuffix(":").trim().trim('"', '\'')
                if (pid.isEmpty() || pid.contains(" ")) { i++; continue }

                var display = pid
                var api = "openai-completions"
                var baseUrl = ""
                var key = ""
                var keyEnv = ""
                val models = ArrayList<String>()
                i++
                while (i < lines.size) {
                    val t = lines[i]
                    if (t.isBlank()) { i++; continue }
                    val ti = indentOf(t)
                    if (ti <= ind) break
                    val s = t.trim()
                    when {
                        s.startsWith("displayName:") -> display = valueOf(s)
                        s.startsWith("api:") -> api = valueOf(s)
                        s.startsWith("baseURL:") || s.startsWith("baseUrl:") || s.startsWith("base_url:") -> baseUrl = valueOf(s)
                        s.startsWith("apiKeyEnv:") -> keyEnv = valueOf(s)
                        s.startsWith("apiKey:") || s.startsWith("key:") || s.startsWith("secret:") -> key = valueOf(s)
                        s.startsWith("models:") -> {
                            i++
                            while (i < lines.size) {
                                val ml = lines[i]
                                if (ml.isBlank()) { i++; continue }
                                if (indentOf(ml) <= ti) break
                                val ms = ml.trim()
                                if (ms.startsWith("- ")) {
                                    val body = ms.removePrefix("- ").trim()
                                    if (body.startsWith("id:")) models.add(valueOf(body))
                                    else if (!body.contains(":") && body.length in 1..80) models.add(body.trim('"', '\''))
                                }
                                i++
                            }
                            continue
                        }
                    }
                    i++
                }
                if (isCredentials) {
                    // 凭据文件里 provider 名下通常只有 apiKey: xxx
                    if (key.isNotBlank() || baseUrl.isNotBlank() || models.isNotEmpty())
                        out.add(Route(pid, display, "credential", baseUrl, key, keyEnv, models))
                } else {
                    out.add(Route(pid, display, api, baseUrl, key, keyEnv, models))
                }
            }
        }
        return out
    }

    private fun indentOf(s: String): Int = s.indexOfFirst { it != ' ' }.let { if (it < 0) s.length else it }

    private fun valueOf(s: String): String {
        val raw = s.substringAfter(':').trim()
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) return raw.substring(1, raw.length - 1)
        if (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) return raw.substring(1, raw.length - 1)
        return raw
    }

    // ---------------------------------------------------------------- 安装 / 启动

    val INSTALL_SCRIPT: String = """
set +e
export DEBIAN_FRONTEND=noninteractive
command -v node >/dev/null 2>&1 || {
  echo "[DSH] 安装 nodejs-lts…"
  timeout 200 pkg install -y nodejs-lts 2>&1 || timeout 200 apt install -y nodejs 2>&1
}
node -v 2>/dev/null || { echo "[DSH] node 仍不可用，先解决 Termux 包源"; exit 1; }
echo "[DSH] 安装 @deepseek-ai/dsh…"
timeout 400 npm install -g @deepseek-ai/dsh --registry=https://registry.npmmirror.com 2>&1 | tail -20
command -v dsh >/dev/null 2>&1 && { echo "[DSH] 安装完成：${'$'}(dsh --version 2>/dev/null | head -1)"; } || echo "[DSH] 装完但 PATH 里没有 dsh，重开一次 Termux 会话"
""".trimIndent()

    val START_SCRIPT: String = """
set +e
command -v dsh >/dev/null 2>&1 || { echo "[DSH] 还没装，先点「一键安装 DSH」"; exit 1; }
echo "[DSH] 启动 Web UI：http://127.0.0.1:3080"
${'$'}(command -v termux-open-url >/dev/null 2>&1 && sleep 1 && termux-open-url http://127.0.0.1:3080 >/dev/null 2>&1 &)
exec dsh web --host 127.0.0.1 --port 3080
""".trimIndent()

    /** 软件当前的 AI 引擎 */
    enum class Engine { DIRECT, PROXY, DSH }

    fun engineLabel(e: Engine): String = when (e) {
        Engine.DIRECT -> "直连（OpenAI 兼容）"
        Engine.PROXY -> "自建代理（设备签名换 Token）"
        Engine.DSH -> "DSH 渠道"
    }
}
