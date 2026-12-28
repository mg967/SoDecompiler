package com.sodecompiler.app.ai

/**
 * AgentCore —— 真正的 ReAct 闭环（Reason → Act → Observe → Correct）。
 *
 * 和「线性打字机」的区别就在 Observe 这一步：
 *  - 每条工具结果都要解析出客观退出码，而不是看模型自己说成没成；
 *  - 分号 / `|| true` / 重定向把失败吞掉的情况判成「假成功」，不算过关；
 *  - 失败结果连同 stderr 一起回灌，并强制标注「必须换做法」；
 *  - 同一条命令默认只允许再试 1 次（共 2 次），第 3 次直接拒绝执行；
 *  - 连续失败到上限就中止，输出失败报告，不再无限撞墙。
 *
 * 这个类不依赖 Android / Swing，只吃两个回调（chat / runTool），
 * 安卓面板和 PC 版共用同一份判定逻辑。
 */

enum class Verdict {
    OK,        // exit 0 且没有可疑的吞错写法
    FAIL,      // exit != 0
    UNKNOWN,   // 没拿到退出码（超时 / 通道断开）
    FAKE_OK    // exit 0 但命令里有吞错写法，或输出里出现明显报错
}

/** 一次工具调用被客观观察到的结果 */
data class Observed(
    val exit: Int,
    val verdict: Verdict,
    val stdout: String,
    val stderr: String,
    val diagnosis: String
) {
    val ok: Boolean get() = verdict == Verdict.OK
    fun badge(): String = when (verdict) {
        Verdict.OK -> "✓ 成功"
        Verdict.FAIL -> "✗ 失败 (exit $exit)"
        Verdict.UNKNOWN -> "? 结果未知"
        Verdict.FAKE_OK -> "⚠ 假成功"
    }
}

object Observe {

    /** 会把上一条命令的失败吞掉的写法 */
    private val SWALLOW = listOf(
        "; echo", "；echo", "|| true", "|| :", "|| exit 0",
        "&& true", "; true", ";exit 0", "; exit 0",
        ">/dev/null 2>&1", "2>/dev/null", "2> /dev/null",
        "| cat", "| tee"
    )

    /** 输出里出现这些就当它在报错（配合 exit 0 判定假成功） */
    private val ERROR_WORDS = listOf(
        "error:", "fatal:", "not found", "no such file", "permission denied",
        "unable to locate", "command not found", "failed", "cannot ", "can't "
    )

    fun exitOf(raw: String): Int =
        Regex("【exitCode】\\s*(-?\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: -1

    /** 把 TermuxBridge / 内置 PTY 的混合文本切成 stdout / stderr 两段 */
    fun split(raw: String): Pair<String, String> {
        val out = StringBuilder()
        val err = StringBuilder()
        var inErr = false
        raw.lineSequence().forEach { line ->
            when {
                line.startsWith("【stdout】") -> { inErr = false }
                line.startsWith("【stderr】") -> { inErr = true }
                line.startsWith("【") || line.startsWith("（命令执行完成") -> { inErr = false }
                else -> if (inErr) err.appendLine(line) else out.appendLine(line)
            }
        }
        return out.toString().trim() to err.toString().trim()
    }

    fun parse(toolName: String, command: String?, raw: String): Observed {
        val exit = exitOf(raw)
        val (out, err) = split(raw)
        val isShell = toolName == "termux_run" || toolName == "code_run" ||
            toolName == "bash_run" || toolName == "shell_run"
        val swallowHit = command?.let { c -> SWALLOW.firstOrNull { c.lowercase().contains(it) } }

        // 非 shell 工具大多是「读/写/查询」，没有退出码是常态，不该判失败
        if (!isShell) {
            val looksFail = raw.contains("失败") || raw.contains("不存在") || raw.contains("没有找到")
            return Observed(exit, if (looksFail) Verdict.FAIL else Verdict.OK, out, err,
                if (looksFail) "工具直接报告了失败" else "工具正常返回")
        }

        if (exit == -1) {
            return Observed(-1, Verdict.UNKNOWN, out, err,
                "没拿到退出码：命令可能超时、Termux 被冻结或回传断了。先确认连接，不要原地重跑。")
        }

        val corpus = (out + "\n" + err).lowercase()
        val errish = ERROR_WORDS.count { corpus.contains(it) }

        // 关键：exit 0 但命令行里有 `; echo` / `|| true` / 重定向，就是在吞错误
        if (exit == 0 && swallowHit != null) {
            return Observed(exit, Verdict.FAKE_OK, out, err,
                "退出码 0 是假成功：命令里的「${swallowHit.trim()}」把上一条的失败吞掉了。" +
                    "把真正要跑的那条单独再跑一次（去掉 echo / || true / 重定向）才能拿到真实状态。")
        }
        if (exit == 0 && errish >= 2 && out.length < 300) {
            return Observed(exit, Verdict.FAKE_OK, out, err,
                "退出码 0 但输出里有报错字样，结果不可信。按报错先修，再重跑同一条目标命令。")
        }
        if (exit == 0) {
            return Observed(0, Verdict.OK, out, err,
                "命令成功（exit 0）。需要确认历史用 term_log，不要再跑一遍。")
        }
        val reason = when {
            corpus.contains("404") || corpus.contains("unable to fetch") -> "下载/源 404：这个版本或包在源里不存在，重跑无意义。"
            corpus.contains("unable to locate package") -> "包名不在索引里：先 apt update，再 apt-cache search 确认真名。"
            corpus.contains("command not found") -> "缺命令：先装对应工具，或用 which 定位。"
            corpus.contains("permission denied") -> "权限不足：换到 ~/ai_workspace 或 ~ 下，别写存储根目录。"
            corpus.contains("no such file") || corpus.contains("not found") -> "路径不存在：先 ls 看清楚。"
            corpus.contains("exec format error") -> "架构不对：这个二进制不是给这台机器编的（例如 x86 的 exe 拿到 ARM 上跑）。"
            else -> "看上面 stderr 定位原因。"
        }
        return Observed(exit, Verdict.FAIL, out, err, "命令失败（exit $exit）。$reason")
    }
}

/** 一步完整轨迹 */
data class AgentStep(
    val index: Int,
    val tool: String,
    val args: String,
    val label: String,
    val observed: Observed,
    val raw: String = "",
    val note: String = ""
)

data class AgentResult(
    val answer: String,
    val steps: List<AgentStep>,
    val aborted: Boolean,
    val abortReason: String = ""
) {
    fun report(): String = buildString {
        val ok = steps.count { it.observed.ok }
        val bad = steps.size - ok
        append("执行 ${steps.size} 步：成功 $ok，异常 $bad")
        if (aborted) append(" · 已中止：$abortReason")
    }
}

/**
 * ReAct 主循环。外部只提供 chat 和 runTool 两个 suspend 回调。
 */
class AgentEngine(
    private val maxSteps: Int = 12,
    /** 防死亡：预算用完 / 连续失败都不收尾，自动给自己续命继续跑（会持续烧 token） */
    private val keepAlive: Boolean = false,
    private val maxRevive: Int = 30,
    private val maxRunsPerSignature: Int = 2,
    private val maxConsecutiveFail: Int = 3,
    private val chat: suspend (List<AiMessage>) -> AiClient.ChatResult,
    private val runTool: suspend (AiToolCall) -> String,
    private val onStatus: (String) -> Unit = {},
    private val onStep: (AgentStep) -> Unit = {},
    private val onToolStart: (String, String) -> Unit = { _, _ -> },
    private val onToolEnd: () -> Unit = {},
    private val onAssistantText: (String) -> Unit = {}
) {

    private val sigRuns = LinkedHashMap<String, Int>()
    private val steps = ArrayList<AgentStep>()

    private fun signature(call: AiToolCall): String =
        call.name + "::" + Regex("\\s+").replace(call.arguments.trim(), " ")

    suspend fun run(system: String, history: List<AiMessage>): AgentResult {
        val msgs = ArrayList<AiMessage>()
        msgs.add(AiMessage("system", system))
        msgs.addAll(history)

        var consecutiveFail = 0
        var abortReason = ""
        var round = 0
        var revives = 0
        val total = if (keepAlive) maxSteps * (maxRevive + 1) else maxSteps

        while (round < total) {
            val budgetLeft = total - round
            msgs.add(
                AiMessage(
                    "system",
                    "【闭环状态】第 ${round + 1}/${maxSteps} 步，剩余预算 $budgetLeft 步，连续失败 $consecutiveFail 次。" +
                        "规则：每次工具返回的「客观结果」才是唯一事实，工具说失败就是失败；" +
                        "失败必须换命令或换方案，禁止原样重跑；预算用尽前必须给用户一个真实结论（成了什么、没成什么、卡在哪）。"
                )
            )
            onStatus(if (round == 0) "思考中…" else "第 ${round + 1} 步：推理中…")
            EyesOverlay.status = if (round == 0) "思考中" else "第 ${round + 1} 步 · 推理中"
            val res = chat(msgs)

            if (res.toolCalls.isEmpty()) {
                // content 为空要让用户看到明确原因，不能留一条空白气泡（看着像「AI 变空气」）
                val text = res.content?.takeIf { it.isNotBlank() }
                    ?: when {
                        res.truncated ->
                            "模型输出被上下文长度上限截断了（还没生成正文就把 token 用完了）。" +
                                "请把 llama-server 的 -c 调到 4096 以上再试，或在设置里关掉「工具调用」用纯聊天模式。"
                        else ->
                            "模型没有返回任何内容。常见原因：本地模型上下文太小、tools 模板不兼容，" +
                                "或模型名/地址填错。可以在设置里关掉「工具调用」再试一次。"
                    }
                onAssistantText(text)
                val rep = if (steps.isEmpty()) "" else "\n\n" + AgentResult(text, steps, false).report()
                return AgentResult(text + rep, steps, false)
            }
            if (!res.content.isNullOrBlank()) onAssistantText(res.content)
            msgs.add(AiMessage("assistant", res.content, res.toolCalls))

            for (call in res.toolCalls) {
                val sig = signature(call)
                val runs = sigRuns[sig] ?: 0
                if (runs >= maxRunsPerSignature) {
                    val refusal = "【客观结果】拒绝执行。这条调用（${call.name}）已经试过 $runs 次都没成，工具层不再放行。\n" +
                        "【必须】换命令、换参数或换方案；如果确实没有别的做法，直接告诉用户卡在哪。"
                    msgs.add(AiMessage("tool", refusal, toolCallId = call.id, name = call.name))
                    val st = AgentStep(round, call.name, call.arguments, ToolLabels.renderCall(call.name, call.arguments),
                        Observed(-1, Verdict.FAIL, "", "", "重复调用被拒"), "", "重复被拒")
                    steps.add(st); onStep(st)
                    consecutiveFail++
                    continue
                }
                sigRuns[sig] = runs + 1

                onStatus("第 ${round + 1} 步：执行 ${ToolLabels.renderCall(call.name, call.arguments)}")
                val label = ToolLabels.renderCall(call.name, call.arguments)
                onToolStart(label, call.arguments)
                val raw = runCatching { runTool(call) }.getOrElse { "【状态】失败\n【exitCode】-1\n工具执行异常：${it.message}" }
                val obs = Observe.parse(call.name, argOf(call, "command") ?: argOf(call, "code"), raw)
                onToolEnd()

                val payload = buildString {
                    appendLine("【客观结果】${obs.badge()}")
                    appendLine("【诊断】${obs.diagnosis}")
                    if (obs.stdout.isNotBlank()) {
                        appendLine("【stdout】")
                        appendLine(obs.stdout.take(6000))
                    }
                    if (obs.stderr.isNotBlank()) {
                        appendLine("【stderr】")
                        appendLine(obs.stderr.take(4000))
                    }
                    if (!obs.ok) {
                        appendLine("【retry 计数】这条调用第 ${runs + 1}/$maxRunsPerSignature 次")
                        appendLine("【必须】下一步要么换命令/换参数，要么先诊断环境；禁止原样重跑。")
                    }
                }

                msgs.add(AiMessage("tool", payload, toolCallId = call.id, name = call.name))
                val step = AgentStep(round, call.name, call.arguments, label, obs, raw)
                steps.add(step); onStep(step)

                EyesOverlay.status = "第 ${round + 1} 步 · ${label} → ${obs.badge()}"
                if (obs.ok) {
                    consecutiveFail = 0
                } else {
                    consecutiveFail++
                    if (keepAlive && consecutiveFail >= maxConsecutiveFail && revives < maxRevive) {
                        // 防死亡：不中止，改成一次「自我复盘」后继续
                        revives++
                        consecutiveFail = 0
                        msgs.add(AiMessage("system",
                            "【防死亡 · 第 $revives/$maxRevive 次续命】连续失败已达上限，但用户开启了「一直跑」。\n" +
                                "先别急着照原样重试：用一条消息说明当前真实状态（哪一步成功、哪一步失败、退出码），" +
                                "然后换一种全新思路继续推进；如果确实要停，明确写出「需要用户决定：A / B」。"))
                    } else if (consecutiveFail >= maxConsecutiveFail) {
                        abortReason = "连续 $consecutiveFail 次失败，已经停下（最后一步：${ToolLabels.renderCall(call.name, call.arguments)}，${obs.diagnosis}）"
                    }
                }
            }

            round++
            if (abortReason.isNotEmpty()) {
                // 再给模型一次机会，把失败原因整理成人话
                onStatus("收尾：整理失败报告…")
                msgs.add(AiMessage("system",
                    "【中止】$abortReason\n现在不要再调用任何工具。用简体中文写清楚：目标是什么、试了哪几步、每步的真实退出码、卡在哪、用户接下来能怎么做。"))
                val closing = chat(msgs)
                val text = closing.content?.takeIf { it.isNotBlank() }
                    ?: if (closing.truncated) "模型输出被长度上限截断，没能整理出失败报告。$abortReason" else abortReason
                onAssistantText(text)
                return AgentResult(text + "\n\n" + AgentResult(text, steps, true, abortReason).report(), steps, true, abortReason)
            }
        }

        // 预算耗尽
        abortReason = if (keepAlive) "防死亡模式跑了 ${revives + 1} 轮共 $total 步仍未收敛（已达上限 $maxRevive 次续命）"
        else "用完 $maxSteps 步预算还没收敛"
        return AgentResult(
            "（用完 $maxSteps 步工具调用后暂停，没有原地硬撑。上面每一步都带真实退出码，把标红的那步截图发我，或直接说下一步想怎么做。）\n\n" +
                AgentResult("", steps, true, abortReason).report(),
            steps, true, abortReason
        )
    }

    private fun argOf(call: AiToolCall, key: String): String? =
        Regex("\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(call.arguments)?.groupValues?.get(1)
}
