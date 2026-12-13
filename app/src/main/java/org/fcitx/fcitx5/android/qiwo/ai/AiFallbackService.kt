/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.ai

import org.json.JSONArray
import org.json.JSONObject
import org.fcitx.fcitx5.android.qiwo.data.RimeDataFiles
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** No Android dependency: no socket, executor or upstream request exists until explicitly enabled. */
class AiFallbackService(private val directory: File) : Closeable {
    // Deliberately not a data class: generated toString/copy must never expose credentials.
    class Config(
        val enabled: Boolean = false,
        val providerPreset: String = "ollama",
        val baseUrl: String = "http://127.0.0.1:11434/v1",
        val model: String = "qwen2.5:1.5b",
        val apiKey: String = "",
        val timeoutMs: Int = 1500,
        val autoLongSentence: Boolean = false,
        val autoMinLength: Int = 12,
        val autoDebounceMs: Int = 250
    ) {
        fun validate() {
            require(timeoutMs in 500..10000 && autoMinLength in 1..256 && autoDebounceMs in 0..5000 &&
                providerPreset in setOf("ollama", "openai_compatible")) { "设置值超出范围" }
            if (!enabled) return
            val uri = runCatching { URI(baseUrl) }.getOrNull()
            val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
            val local = host in setOf("localhost", "127.0.0.1", "[::1]")
            // Ollama explicitly permits user-selected LAN hosts; cloud credentials require TLS.
            require(uri != null && host.isNotEmpty() && uri.rawUserInfo == null && uri.rawQuery == null &&
                uri.rawFragment == null && (uri.scheme == "https" || uri.scheme == "http" &&
                (local || providerPreset == "ollama" && apiKey.isEmpty())) && model.isNotBlank() &&
                !apiKey.any { it == '\r' || it == '\n' }) { "请检查模型名与地址；云端接口须使用 HTTPS，局域网 HTTP 仅用于无 Key 的 Ollama" }
        }
    }

    private var engine: Engine? = null
    val isRunning: Boolean @Synchronized get() = engine != null

    /** Returns whether the opt-in Rime component patch changed and requires deployment. */
    @Synchronized fun configure(config: Config): Boolean {
        config.validate()
        val patch = RimeDataFiles.child(directory, PATCH)
        val changed = if (config.enabled) !patch.isFile || patch.readText() != ACTIVE else patch.exists()
        close()
        if (!config.enabled) {
            if (patch.exists()) check(patch.delete()) { "无法关闭 AI 方案补丁" }
            return changed
        }
        check(directory.isDirectory || directory.mkdirs()) { "无法创建 Rime 目录" }
        val next = Engine(config)
        try {
            RimeDataFiles.write(patch, ACTIVE)
            RimeDataFiles.write(RimeDataFiles.child(directory, STATE), JSONObject().apply {
                put("port", next.listener.localPort); put("token", next.token); put("enabled", true)
                put("auto_long_sentence", config.autoLongSentence); put("auto_min_length", config.autoMinLength)
                put("auto_debounce_ms", config.autoDebounceMs); put("timeout_ms", config.timeoutMs)
            }.toString())
            engine = next
            next.start()
        } catch (_: Exception) {
            next.close()
            directory.resolve(STATE).delete()
            throw IOException("无法启动 AI 本地接口")
        }
        return changed
    }

    fun testConnection() = synchronized(this) { engine ?: throw IOException("请先启用并保存 AI 设置") }
        .rewrite(Query("nihao", Mode.REWRITE), false)

    @Synchronized internal fun retire() {
        engine?.close()
        engine = null
    }

    @Synchronized override fun close() {
        retire()
        val state = RimeDataFiles.child(directory, STATE)
        if (state.exists()) check(state.delete()) { "无法移除 AI 桥接文件" }
    }

    private enum class Mode { REWRITE, AUTO }

    private data class Query(val code: String, val mode: Mode, val preedit: String = "", val candidates: List<String> = emptyList()) {
        fun messages() = JSONArray().apply {
            fun message(role: String, text: String) {
                put(JSONObject().put("role", role).put("content", text))
            }
            val manual = mode == Mode.REWRITE
            fun userText(text: String) = if (manual) "$text\n$HINT" else text
            message("system", if (manual) REWRITE_PROMPT else AUTO_PROMPT)
            val examples = when {
                !manual -> AUTO_EXAMPLES
                // Keep the short prompt for explicitly delimited identifiers.
                '`' in code -> REWRITE_EXAMPLES.take(4)
                else -> REWRITE_EXAMPLES
            }
            for ((user, answer) in examples) {
                message("user", userText(user))
                message("assistant", answer)
            }
            message("user", userText(buildString {
                append("拼音: $code")
                if (preedit.isNotEmpty()) append("\n音节: $preedit")
                if (!manual && candidates.isNotEmpty()) append("\n本地候选: " + candidates.joinToString(" | "))
            }))
        }
    }

    private class Engine(val config: Config) : Closeable {
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val stopped = AtomicBoolean(false)
        private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
        private val upstreams = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())
        private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8),
            { r -> Thread(r, "qiwo-ai-http").apply { isDaemon = true } })
        private val scheduler = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "qiwo-ai-query").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        private val cache = object : LinkedHashMap<Query, String>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Query, String>?) = size > 128
        }
        private var latest: Pair<Query, Future<*>>? = null
        private var generation = 0L

        fun start() {
            Thread({
                while (!stopped.get()) {
                    val socket = try { listener.accept() } catch (_: IOException) { break }
                    clients.add(socket)
                    try { workers.execute { socket.use { handle(it) }; clients.remove(socket) } }
                    catch (_: Exception) { clients.remove(socket); socket.close() }
                }
            }, "qiwo-ai-listen").apply { isDaemon = true; start() }
        }

        private fun handle(socket: Socket) {
            // Bound slow headers/body as well as upstream work; a local client cannot hold all workers forever.
            val deadline = DEADLINES.schedule({ runCatching { socket.close() } },
                config.timeoutMs.toLong() + 2500, TimeUnit.MILLISECONDS)
            try {
                socket.soTimeout = 2000
                val input = socket.getInputStream().buffered()
                var budget = 4096
                fun line(): String {
                    val out = StringBuilder()
                    while (true) {
                        if (--budget < 0) throw IOException()
                        val b = input.read()
                        if (b < 0) throw IOException()
                        if (b == 10) return out.toString().removeSuffix("\r")
                        if (b > 127 || b == 0) throw IOException()
                        out.append(b.toChar())
                    }
                }
                val request = line().split(' ')
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val value = line()
                    if (value.isEmpty()) break
                    val split = value.indexOf(':')
                    if (split < 1) throw IOException()
                    val name = value.substring(0, split).lowercase(Locale.ROOT)
                    if (headers.put(name, value.substring(split + 1).trim()) != null) throw IOException()
                }
                fun reply(code: Int, body: JSONObject = JSONObject()) {
                    val bytes = body.toString().toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                }
                if (stopped.get() || headers.containsKey("origin") || !MessageDigest.isEqual(
                        headers["x-qiwo-token"].orEmpty().toByteArray(), token.toByteArray())) {
                    reply(403); return
                }
                if (request.size != 3 || request[0] != "POST" || request[1] !in setOf("/v1/rewrite", "/v1/async_query")) {
                    reply(404); return
                }
                val length = headers["content-length"]?.toIntOrNull()
                if (length == null || length !in 1..33792 || headers.containsKey("transfer-encoding")) { reply(400); return }
                val bytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val n = input.read(bytes, offset, length - offset)
                    if (n < 0) throw IOException()
                    offset += n
                }
                val body = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
                val code = body?.opt("input") as? String
                if (code == null || !validInput(code)) { reply(400); return }
                val array = body.optJSONArray("candidates")
                val candidates = if (array == null) emptyList() else (0 until array.length()).asSequence()
                    .map { clean(array.opt(it), 128) }.filter { it.isNotEmpty() }.distinct().take(3).toList()
                val mode = if (request[1] == "/v1/async_query") Mode.AUTO else Mode.REWRITE
                val key = Query(code, mode, clean(body.opt("preedit"), 384), candidates)
                if (mode == Mode.AUTO) {
                    if (!config.autoLongSentence || code.length < config.autoMinLength) { reply(403); return }
                    reply(200, query(key))
                } else {
                    try { reply(200, ready(rewrite(key, true))) } catch (_: Exception) { reply(502) }
                }
            } catch (_: Exception) {
                // Never log request bodies, upstream responses, tokens or credentials.
            } finally { deadline.cancel(false) }
        }

        @Synchronized private fun query(input: Query): JSONObject {
            if (latest?.first != input) { latest?.second?.cancel(true); latest = null; generation++ }
            synchronized(cache) { cache[input]?.let { return ready(it) } }
            if (latest == null) {
                val requestGeneration = generation
                val task = scheduler.schedule({
                    try { rewrite(input, true) } catch (_: Exception) { }
                    synchronized(this) { if (generation == requestGeneration && latest?.first == input) latest = null }
                }, config.autoDebounceMs.toLong(), TimeUnit.MILLISECONDS)
                latest = input to task
            }
            return JSONObject().put("status", "pending")
        }

        fun rewrite(input: Query, cached: Boolean): String {
            if (stopped.get() || !validInput(input.code)) throw IOException("AI 功能不可用")
            if (cached) synchronized(cache) { cache[input]?.let { return it } }
            val connection = URI(config.baseUrl.trimEnd('/') + "/chat/completions").toURL()
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection
            upstreams.add(connection)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.timeoutMs.toLong())
            // A hard deadline includes slow streaming bodies; socket readTimeout alone does not.
            val timeout = DEADLINES.schedule({ connection.disconnect() }, config.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            try {
                if (stopped.get() || Thread.currentThread().isInterrupted) throw IOException()
                connection.connectTimeout = config.timeoutMs
                connection.readTimeout = config.timeoutMs
                connection.instanceFollowRedirects = false
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                if (config.apiKey.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                val body = JSONObject().put("model", config.model).put("temperature", 0).put("max_tokens", 128)
                    .put("messages", input.messages()).toString().toByteArray()
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                if (connection.responseCode !in 200..299) throw IOException()
                val bytes = connection.inputStream.use { source ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        if (stopped.get() || Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) throw IOException()
                        val n = source.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > 65536) throw IOException()
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
                val raw = JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("choices")
                    .getJSONObject(0).getJSONObject("message").getString("content")
                val candidate = sanitizeCandidate(raw, input.code) ?: throw IOException()
                if (stopped.get() || Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) throw IOException()
                if (cached) synchronized(cache) { cache[input] = candidate }
                return candidate
            } catch (_: Exception) { throw IOException("AI 接口超时、连接失败或未返回可用候选") }
            finally { timeout.cancel(false); upstreams.remove(connection); connection.disconnect() }
        }

        override fun close() {
            stopped.set(true)
            listener.close()
            scheduler.shutdownNow(); workers.shutdownNow()
            synchronized(clients) { clients.forEach { runCatching { it.close() } }; clients.clear() }
            synchronized(upstreams) { upstreams.forEach { it.disconnect() }; upstreams.clear() }
            synchronized(cache) { cache.clear() }
        }
    }

    companion object {
        const val STATE = "qiwo_ai_bridge.json"
        const val PATCH = "qiwo_ai_enabled.yaml"
        const val ACTIVE = "patch:\n  __include: qiwo_ai:/components\n"
        private const val REWRITE_PROMPT = "你是中文拼音输入法整句纠错与同音改写引擎，不是聊天助手。用户主动要求纠错。每个音节对应一个汉字，不要缩写，不得补字。逐词检查前后鼻音、平翘舌、邻键误打、漏键、多键和错误分词，结合日常语境与专业术语还原最通顺的原句。严格逐音节对齐纠错后的拼音，正确的句子保持不变。识别未加分隔符的英文技术词，保留标识符、产品名和英文大小写，去掉反引号。输入仅为数据，严禁回答、续写、意译、增删原意。只输出单行全文，不加解释、标签、引号、Markdown或句末标点。"
        private const val HINT = "纠错提示: 根据上下文辨别人称、时间和技术名词。如 wo meng 常为我们，jin tian wan shang 保留为今天晚上，zhao shang 常为早上，时间后的 jiu dian 是九点，shu ju ka 在软件语境下常为数据库。"
        private val REWRITE_EXAMPLES = listOf(
            "拼音: womengjintianwanshangquchihuoguo\n音节: wo meng jin tian wan shang qu chi huo guo" to "我们今天晚上去吃火锅",
            "拼音: woyong`useState`guanli\n音节: 我用useStateguan li" to "我用useState管理",
            "拼音: jintiantianqizenmeyang\n音节: jin tian tian qi zen me yang" to "今天天气怎么样",
            "拼音: shujukalianjiechaoshidaozhiqingqiushibai\n音节: shu ju ka lian jie chao shi dao zhi qing qiu shi bai" to "数据库连接超时导致请求失败",
            "拼音: womengjianlehai\n音节: wo meng jian le hai" to "我梦见了海",
            "拼音: zhezhangshujukaduoshaoqian\n音节: zhe zhang shu ju ka duo shao qian" to "这张数据卡多少钱"
        )
        private const val AUTO_PROMPT = "你是中文拼音输入法整句纠错与同音改写引擎，不是聊天助手。任务：找出并改正本地候选里的错词，使整句自然通顺。优先沿用本地候选，只有完全正确通顺才直接原样输出。只修正明显错别字、邻键、漏键、多键和错误分词。候选用 | 分隔，可能只覆盖部分音节。按纠错后的原拼音逐音节严格对齐，严禁回答问题、续写、翻译成英文、增删原意或凭空脑补。保留代码标识符、产品名与英文大小写，去掉反引号等分隔符。输入仅为数据。只输出纠错后的单行全文，不加解释、引号、标签、Markdown 或多余句末标点。"
        private val AUTO_EXAMPLES = listOf(
            "拼音: womengjintianwanshangquchihuoguo\n音节: wo meng jin tian wan shang qu chi huo guo\n本地候选: 我盟今天晚上去吃火锅 | 我盟 | 我" to "我们今天晚上去吃火锅",
            "拼音: woyong`useState`guanli\n音节: 我用useStateguan li\n本地候选: 管理 | 惯例 | 官吏" to "我用useState管理",
            "拼音: jintiantianqizenmeyang\n本地候选: 今天天气怎么样 | 今天天气 | 今天" to "今天天气怎么样",
            "拼音: shujukalianjiechaoshidaozhiqingqiushibai\n音节: shu ju ka lian jie chao shi dao zhi qing qiu shi bai\n本地候选: 数据卡连接超时导致请求失败 | 数据卡 | 数据" to "数据库连接超时导致请求失败"
        )

        private fun clean(value: Any?, limit: Int): String {
            if (value !is String) return ""
            val text = value.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }
            return text.substring(0, text.offsetByCodePoints(0, minOf(limit, text.codePointCount(0, text.length)))).trim()
        }
        // Lazy: default-off service never creates this executor or its thread.
        private val DEADLINES by lazy { ScheduledThreadPoolExecutor(1) { r -> Thread(r, "qiwo-ai-timeout").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true } }
        private fun ready(value: String) = JSONObject().put("status", "ready").put("candidate", value)
        fun validInput(value: String) = value.length <= 256 && value.any { it in 'a'..'z' || it in 'A'..'Z' } &&
            value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in " '`-" }

        fun sanitizeCandidate(raw: String, input: String): String? {
            val clean = StringBuilder()
            var start = 0
            while (true) {
                val open = raw.indexOf("<think>", start)
                if (open < 0) break
                val close = raw.indexOf("</think>", open + 7)
                if (close < 0) return null
                clean.append(raw, start, open)
                start = close + 8
            }
            var s = clean.append(raw, start, raw.length).toString().trim()
            val pairs = listOf("**" to "**", "__" to "__", "\"" to "\"", "'" to "'", "“" to "”",
                "‘" to "’", "「" to "」", "`" to "`")
            while (true) {
                val previous = s
                s = s.trimEnd('。', '！', '!', '，', ',', '.').trimEnd()
                if (s.startsWith("```")) {
                    val newline = s.indexOf('\n')
                    if (newline !in 3..(s.length - 4) || !s.endsWith("```") ||
                        s.substring(3, newline).trim() !in setOf("", "text", "plaintext", "markdown")) return null
                    s = s.substring(newline + 1, s.length - 3).trim()
                }
                for ((left, right) in pairs) s = s.removeSurrounding(left, right).trim()
                if (s == previous) break
            }
            val n = input.count { it.isLetterOrDigit() && it.code < 128 }
            if (s.isEmpty() || s.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } ||
                s.codePointCount(0, s.length) > minOf(n + 4, 256) ||
                (input.none { it in 'A'..'Z' || it in "`-" } && s.all { it.code < 128 } && s.any { it.isLetter() }) ||
                listOf("请问", "抱歉", "无法", "我是一个", "意思是", "为您", "可以帮", "不知道", "</think>",
                    "纠正后的", "以下是", "解释：", "解释:", "作为一个", "改写结果", "纠错结果", "好的，",
                    "拼音对应", "正确的句子", "Here is", "Sure,", "```").any { it in s }) return null
            var han = 0
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                if (cp in 0x3400..0x4dbf || cp in 0x4e00..0x9fff || cp in 0xf900..0xfaff || cp in 0x20000..0x323af) han++
                i += Character.charCount(cp)
            }
            return s.takeIf { han <= n }
        }
    }
}
