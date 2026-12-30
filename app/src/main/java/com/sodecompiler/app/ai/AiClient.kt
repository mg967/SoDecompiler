package com.sodecompiler.app.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class AiToolCall(val id: String, val name: String, val arguments: String)

data class AiMessage(
    val role: String,              // system / user / assistant / tool
    val content: String?,
    val toolCalls: List<AiToolCall> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null,
    /** base64（不含 data: 前缀）的 JPEG，多模态模型用 */
    val images: List<String> = emptyList()
)

/** OpenAI-compatible chat client + device-signed temporary-token proxy support. */
object AiClient {

    class AiException(message: String) : Exception(message)

    /** 正在进行的 HTTP 连接；用户点「停止」时直接断开，阻塞中的读会立刻抛异常。 */
    @Volatile
    private var active: HttpURLConnection? = null

    fun abort() {
        runCatching { active?.disconnect() }
        active = null
    }

    // ---------------------------------------------------------------- device auth

    fun hmacSha256Hex(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val raw = mac.doFinal(data.toByteArray())
        return raw.joinToString("") { String.format("%02x", it) }
    }

    /** Exchange device signature for a 1-hour token from the proxy server. */
    fun fetchToken(proxyBase: String, deviceId: String, sharedSecret: String): Pair<String, Long> {
        val ts = System.currentTimeMillis()
        val sign = hmacSha256Hex(sharedSecret, "$deviceId:$ts")
        val body = JSONObject()
            .put("deviceId", deviceId)
            .put("timestamp", ts)
            .put("sign", sign)
            .toString()
        val url = proxyBase.trimEnd('/') + "/token"
        val resp = httpJson(url, "POST", mapOf("Content-Type" to "application/json"), body)
        val obj = JSONObject(resp)
        val token = obj.optString("token", "")
        if (token.isEmpty()) throw AiException("服务端未返回 token：$resp")
        val ttl = obj.optLong("expiresIn", 3600L)
        return token to (System.currentTimeMillis() + ttl * 1000)
    }

    // ---------------------------------------------------------------------- chat

    data class ChatResult(
        val content: String?,
        val toolCalls: List<AiToolCall>,
        /** finish_reason == "length"：输出被上下文上限截断 */
        val truncated: Boolean = false,
        val finishReason: String = "",
        /** 思考过程：推理模型的 reasoning_content，或正文里 <think> 段被抽出来的部分 */
        val reasoning: String = ""
    )

    /**
     * One round of chat completion.
     * @param toolsJson OpenAI "tools" array as JSON string, or null.
     */
    fun chat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<AiMessage>,
        toolsJson: String? = null,
        endpointUrl: String? = null
    ): ChatResult {
        // 代理模式直接用 {proxy}/chat，直连模式才补 /v1/chat/completions
        val url = endpointUrl ?: normalizeChatUrl(baseUrl)
        val headers = mapOf("Content-Type" to "application/json", "Authorization" to "Bearer $apiKey")

        fun body(useTools: Boolean, msgs: List<AiMessage> = messages): String {
            val payload = JSONObject()
                .put("model", model)
                .put("messages", messagesJson(msgs))
                .put("temperature", 0.3)
                .put("stream", false)
            if (useTools && toolsJson != null) {
                payload.put("tools", JSONArray(toolsJson))
                payload.put("tool_choice", "auto")
            }
            return payload.toString()
        }

        // 免费 / 公共网关常有字符上限（pollinations 免费档 16000 字符，含 tools）。
        // 与其发出去等 413，不如本地先按预算裁：先删旧消息，再砍 tools。
        var msgs = messages
        var payload = body(true, msgs)
        if (payload.length > PAYLOAD_BUDGET) {
            msgs = trimTail(msgs, 10)
            payload = body(true, msgs)
        }
        if (payload.length > PAYLOAD_BUDGET) payload = body(false, msgs)

        var result = try {
            parseCompletion(httpJson(url, "POST", headers, payload))
        } catch (e: AiException) {
            // 服务端仍然回 413 时，再压一轮：纯聊天 + 只留最近 6 条
            if (!(e.message ?: "").contains("413") && !(e.message ?: "").contains("PAYLOAD_TOO_LARGE")) throw e
            val shrunk = body(false, trimTail(msgs, 6))
            parseCompletion(httpJson(url, "POST", headers, shrunk))
        }
        // 本地 llama.cpp / 量化小模型常常吃不消 tools 模板，直接吐空内容。
        // 第一次拿到「既没文字也没工具调用」的结果时，退回纯聊天再请求一次，保证界面一定有东西。
        if (toolsJson != null && result.content.isNullOrBlank() &&
            result.toolCalls.isEmpty() && !result.truncated
        ) {
            result = parseCompletion(httpJson(url, "POST", headers, body(false)))
        }
        return result
    }

    /**
     * 流式一轮对话（stream=true）。
     * 每收到一段就回调累计文本：onDelta(累计思考, 累计正文)，界面就能实时显示「正在思考什么」。
     * 服务端不支持 SSE（直接回整段 JSON）时自动回退解析，不影响可用性。
     */
    fun chatStreaming(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<AiMessage>,
        toolsJson: String? = null,
        endpointUrl: String? = null,
        onDelta: (reasoning: String, content: String) -> Unit
    ): ChatResult {
        val url = endpointUrl ?: normalizeChatUrl(baseUrl)
        val payload = JSONObject()
            .put("model", model)
            .put("messages", messagesJson(messages))
            .put("temperature", 0.3)
            .put("stream", true)
        if (toolsJson != null) {
            payload.put("tools", JSONArray(toolsJson))
            payload.put("tool_choice", "auto")
        }

        val conn = URL(url).openConnection() as HttpURLConnection
        active = conn
        var sawDone = false
        var finish = ""
        val contentSb = StringBuilder()
        val reasonSb = StringBuilder()
        val toolBuf = LinkedHashMap<Int, JSONObject>()   // index -> {id,name,args}

        fun emit() {
            // 正文里手写的 <think>…</think> 段也并进「思考」，正文只留结论
            val (th, ans) = splitThink(contentSb.toString())
            val r = if (th.isBlank()) reasonSb.toString()
            else if (reasonSb.isBlank()) th else reasonSb.toString() + "\n\n" + th
            runCatching { onDelta(r.trim(), ans) }
        }

        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = 300_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.doOutput = true
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                } ?: ""
                throw AiException("HTTP $code: ${err.take(600)}")
            }

            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            val ctype = conn.contentType ?: ""
            if (!ctype.contains("event-stream", ignoreCase = true)) {
                // 服务端无视 stream 直接回整段 JSON
                val text = reader.use { it.readText() }
                val r = parseCompletion(text)
                // 整段返回时没有「思考流」，只把正文回填一次（传空思考，避免界面重复两遍）
                runCatching { onDelta(r.reasoning, r.content.orEmpty()) }
                return r
            }

            var lastEmit = 0L
            reader.use { rd ->
                while (true) {
                    val line = rd.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty()) continue
                    if (data == "[DONE]") { sawDone = true; break }
                    val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    if (obj.has("error")) {
                        val e = obj.opt("error")
                        val m = if (e is JSONObject) e.optString("message", data) else (e?.toString() ?: data)
                        throw AiException(m.take(600))
                    }
                    val choices = obj.optJSONArray("choices") ?: continue
                    if (choices.length() == 0) continue
                    val c0 = choices.getJSONObject(0)
                    c0.optString("finish_reason", "").takeIf { it.isNotBlank() }?.let { finish = it }
                    val d = c0.optJSONObject("delta") ?: c0.optJSONObject("message") ?: continue

                    // 思考过程（DeepSeek-R1 / Qwen3 等）
                    listOf("reasoning_content", "reasoning", "reasoning_text").forEach { k ->
                        d.optString(k, "").takeIf { it.isNotBlank() }?.let { reasonSb.append(it) }
                    }
                    d.optString("content", "").takeIf { it.isNotBlank() }?.let { contentSb.append(it) }

                    // 工具调用是分片下发的：按 index 累加 id / name / arguments
                    val tcs = d.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (i in 0 until tcs.length()) {
                            val t = tcs.getJSONObject(i)
                            val idx = t.optInt("index", i)
                            val buf = toolBuf.getOrPut(idx) {
                                JSONObject().put("id", "").put("name", "").put("args", "")
                            }
                            t.optString("id", "").takeIf { it.isNotBlank() }?.let { buf.put("id", it) }
                            val fn = t.optJSONObject("function") ?: continue
                            fn.optString("name", "").takeIf { it.isNotBlank() }?.let { buf.put("name", it) }
                            fn.optString("arguments", "").takeIf { it.isNotBlank() }?.let { buf.put("args", buf.optString("args") + it) }
                        }
                    }

                    // 节流：最多每 80ms 通知一次，避免高频重组
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 80) { lastEmit = now; emit() }
                }
            }
            emit()

            val calls = ArrayList<AiToolCall>()
            toolBuf.forEach { (idx, b) ->
                val name = b.optString("name")
                if (name.isNotBlank()) {
                    calls.add(
                        AiToolCall(
                            id = b.optString("id").ifBlank { "call_$idx" },
                            name = name,
                            arguments = b.optString("args").ifBlank { "{}" }
                        )
                    )
                }
            }
            // 流式没拿到任何东西（有的服务 stream 参数无效）→ 退回一次性请求
            if (!sawDone && contentSb.isBlank() && reasonSb.isBlank() && calls.isEmpty()) {
                val fallback = chat(baseUrl, apiKey, model, messages, toolsJson, endpointUrl)
                runCatching { onDelta("", fallback.content.orEmpty()) }
                return fallback
            }
            val (th, ans) = splitThink(contentSb.toString())
            val merged = if (th.isBlank()) reasonSb.toString()
            else if (reasonSb.isBlank()) th else reasonSb.toString() + "\n\n" + th
            return parseStreamResult(merged, ans, calls, finish)
        } finally {
            if (active === conn) active = null
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 请求体字符预算。自有 Key（DeepSeek / OpenAI 兼容网关）上下文远大于免费档，
     * 这里按 200k 字符先裁，真遇到 413 再走下面的降级。
     */
    private const val PAYLOAD_BUDGET = 200_000

    /** 历史消息单条允许保留的字符数（整份代码不再被砍成 2000 字） */
    private const val KEEP_FULL_CHARS = 80_000

    /**
     * 只留一条 system + 最近 keep 条。
     * 规则：**最新一条永不截断**（否则 AI 看不到刚给它的文件/命令全文），
     * 更早的消息才做软截断。
     */
    private fun trimTail(messages: List<AiMessage>, keep: Int): List<AiMessage> {
        val head = messages.firstOrNull()?.takeIf { it.role == "system" }
        val tail = if (messages.size <= keep + 1) messages else messages.takeLast(keep)
        val out = ArrayList<AiMessage>(tail.size + 1)
        head?.let { out.add(it) }
        tail.forEachIndexed { i, m ->
            out.add(if (i == tail.lastIndex) m else softClip(m))
        }
        return out
    }

    private fun softClip(m: AiMessage): AiMessage {
        val c = m.content ?: return m
        return if (c.length > KEEP_FULL_CHARS) {
            m.copy(content = c.take(KEEP_FULL_CHARS) + "…（此条历史较长，已省略后 ${c.length - KEEP_FULL_CHARS} 字）")
        } else m
    }

    private fun messagesJson(messages: List<AiMessage>): JSONArray {
        val arr = JSONArray()
        messages.forEach { m ->
            val o = JSONObject()
            o.put("role", m.role)
            if (m.images.isNotEmpty()) {
                // 多模态：content 用 parts 数组，文本 + image_url(base64)
                val parts = JSONArray()
                if (!m.content.isNullOrEmpty()) {
                    parts.put(JSONObject().put("type", "text").put("text", m.content))
                }
                m.images.forEach { b64 ->
                    parts.put(
                        JSONObject().put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
                    )
                }
                o.put("content", parts)
            } else if (m.content != null) {
                o.put("content", m.content)
            } else {
                o.put("content", JSONObject.NULL)
            }
            if (m.toolCalls.isNotEmpty()) {
                val tc = JSONArray()
                m.toolCalls.forEach { c ->
                    tc.put(
                        JSONObject().put("id", c.id).put("type", "function").put(
                            "function", JSONObject().put("name", c.name).put("arguments", c.arguments)
                        )
                    )
                }
                o.put("tool_calls", tc)
            }
            if (m.toolCallId != null) o.put("tool_call_id", m.toolCallId)
            if (m.name != null) o.put("name", m.name)
            arr.put(o)
        }
        return arr
    }

    /**
     * 把正文里的 <think>…</think>（也认 <思考>…</思考>）抽出来单独当思考过程。
     * 普通模型没有 reasoning_content，但只要提示词让它这样写，界面就能正常显示「它在想什么」。
     */
    fun splitThink(content: String): Pair<String, String> {
        if (content.isBlank()) return "" to ""
        val sb = StringBuilder()
        var ans = content
        val re = Regex("<(?:think|思考)>([\\s\\S]*?)</(?:think|思考)>", RegexOption.IGNORE_CASE)
        re.findAll(content).forEach { m ->
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append(m.groupValues[1].trim())
        }
        if (sb.isNotEmpty()) ans = re.replace(content, "").trim()
        return sb.toString() to ans
    }

    /** 把流式累积的 思考/正文/工具调用 收成一个 ChatResult，规则与非流式一致。 */
    private fun parseStreamResult(
        reasoning: String,
        content: String,
        calls: List<AiToolCall>,
        finish: String
    ): ChatResult {
        val truncated = finish.equals("length", true)
        var text: String? = content.takeIf { it.isNotBlank() }
            ?: reasoning.takeIf { it.isNotBlank() }
        if (text != null && truncated) {
            text += "\n\n（注：本条达到上下文/输出上限被截断，末尾可能不完整。）"
        } else if (text == null && truncated && calls.isEmpty()) {
            text = "（输出被上下文长度截断：模型还在思考就把 token 用完了，正文没生成出来。" +
                "把 llama-server 的 -c 调大（建议 4096 以上），或在设置里关掉工具调用再试。）"
        }
        return ChatResult(text, calls, truncated, finish, reasoning.trim())
    }

    /** 解析 OpenAI 兼容的 chat completion 响应；兼容推理模型的 reasoning_content。 */
    private fun parseCompletion(resp: String): ChatResult {
        val root = JSONObject(resp)
        if (root.has("error")) {
            val e = root.opt("error")
            val m = when (e) {
                is JSONObject -> e.optString("message", "")
                else -> e?.toString() ?: ""
            }.ifBlank { resp.take(600) }
            throw AiException(m.take(600))
        }
        val choices = root.optJSONArray("choices")
            ?: throw AiException("响应缺少 choices：${resp.take(400)}")
        if (choices.length() == 0) throw AiException("响应 choices 为空：${resp.take(400)}")
        val c0 = choices.getJSONObject(0)
        val finish = c0.optString("finish_reason", "")
        val msg = c0.optJSONObject("message")
            ?: throw AiException("响应缺少 message：${resp.take(400)}")

        var content = if (msg.has("content") && !msg.isNull("content")) msg.optString("content") else null
        // DeepSeek-R1 / Qwen3 这类推理模型把思考过程放在 reasoning_content。
        var reasoning = listOf("reasoning_content", "reasoning", "reasoning_text")
            .firstNotNullOfOrNull { k -> msg.optString(k).takeIf { it.isNotBlank() } } ?: ""
        if (content.isNullOrBlank()) content = reasoning.takeIf { it.isNotBlank() }
        // 正文里手写的 <think> 段也归到思考里
        if (!content.isNullOrBlank()) {
            val (th, ans) = splitThink(content)
            if (th.isNotBlank()) {
                reasoning = if (reasoning.isBlank()) th else reasoning + "\n\n" + th
                content = ans
            }
        }
        // 少数服务（llama.cpp 原生 /completion 风格）只给 text 字段
        if (content.isNullOrBlank()) content = c0.optString("text").takeIf { it.isNotBlank() }

        val calls = ArrayList<AiToolCall>()
        msg.optJSONArray("tool_calls")?.let { ta ->
            for (i in 0 until ta.length()) {
                val c = ta.getJSONObject(i)
                val fn = c.optJSONObject("function") ?: continue
                val name = fn.optString("name")
                if (name.isBlank()) continue
                calls.add(
                    AiToolCall(
                        id = c.optString("id", "call_$i"),
                        name = name,
                        arguments = fn.optString("arguments", "{}")
                    )
                )
            }
        }

        val truncated = finish.equals("length", true) ||
            c0.optBoolean("truncated", false)
        if (content.isNullOrBlank()) {
            content = when {
                truncated ->
                    "（输出被上下文长度截断：模型还在思考就把 token 用完了，正文没生成出来。" +
                        "把 llama-server 的 -c 调大（建议 4096 以上），或在设置里关掉工具调用再试。）"
                calls.isNotEmpty() -> null
                else -> null
            }
        } else if (truncated) {
            content = content + "\n\n（注：本条达到上下文/输出上限被截断，末尾可能不完整。）"
        }
        return ChatResult(content, calls, truncated, finish, reasoning.trim())
    }

    private fun normalizeChatUrl(baseUrl: String): String {
        val b = baseUrl.trim().trimEnd('/')
        if (b.contains("/chat/completions")) return b
        val tail = b.substringAfterLast('/')
        // 路径末尾已经带版本段（/v1、/v4、/v1beta…）或 OpenAI 兼容根（/openai）时
        // 直接拼 /chat/completions，不再强行补 /v1（智谱 /api/paas/v4、Gemini /v1beta/openai 等）
        val hasVersion = Regex("""v\d+[a-z]*""", RegexOption.IGNORE_CASE).matches(tail)
        val isOpenAiRoot = tail.equals("openai", ignoreCase = true)
        return if (hasVersion || isOpenAiRoot) "$b/chat/completions" else "$b/v1/chat/completions"
    }

    // ---------------------------------------------------------------------- http

    fun httpJson(
        urlStr: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        connectTimeoutMs: Int = 20_000,
        readTimeoutMs: Int = 300_000
    ): String {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        active = conn
        return try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
            } ?: ""
            if (code !in 200..299) {
                throw AiException("HTTP $code: ${text.take(600)}")
            }
            text
        } finally {
            if (active === conn) active = null
            runCatching { conn.disconnect() }
        }
    }
}
