/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.ai

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class AiFallbackServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private class Mock : AutoCloseable {
        @Volatile var last = ""
        val calls = AtomicInteger()
        @Volatile var content = "\n“你好 API”\n"
        @Volatile var slow = false
        @Volatile var redirect = false
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@Mock.executor
            createContext("/v1/chat/completions") { exchange ->
                calls.incrementAndGet()
                val body = JSONObject(exchange.requestBody.bufferedReader().readText())
                val messages = body.getJSONArray("messages")
                last = messages.getJSONObject(messages.length() - 1).getString("content")
                val valid = body.getInt("temperature") == 0 && body.getInt("max_tokens") == 128 &&
                    messages.length() == (if ("纠错提示:" in last && '`' !in last) 14 else 10) && messages.getJSONObject(messages.length() - 2).getString("role") == "assistant" &&
                    body.getString("model") == "fixture" && body.getJSONArray("messages").getJSONObject(0).getString("role") == "system"
                val text = content
                if (slow) try { Thread.sleep(1200) } catch (_: InterruptedException) { }
                try {
                    if (redirect) {
                        exchange.responseHeaders.add("Location", "/stolen")
                        exchange.sendResponseHeaders(302, -1)
                    } else {
                        val bytes = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message",
                            JSONObject().put("content", if (valid) text else "解释：invalid request")))).toString().toByteArray()
                        exchange.responseHeaders.add("Connection", "close")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                } catch (_: Exception) { } finally { exchange.close() }
            }
            createContext("/stolen") { exchange -> calls.addAndGet(1000); exchange.sendResponseHeaders(200, -1); exchange.close() }
            start()
        }
        fun config(auto: Boolean = false) = AiFallbackService.Config(enabled = true,
            baseUrl = "http://127.0.0.1:${server.address.port}/v1", model = "fixture", timeoutMs = 500,
            autoLongSentence = auto, autoMinLength = 4, autoDebounceMs = 100)
        override fun close() { server.stop(0); executor.shutdownNow() }
    }
    private data class Reply(val code: Int, val json: JSONObject)
    private fun state(root: File) = JSONObject(root.resolve(AiFallbackService.STATE).readText())
    private fun request(state: JSONObject, route: String = "rewrite", input: String = "nihao",
                        token: String? = state.getString("token"), hints: JSONObject = JSONObject()): Reply {
        val connection = URI("http://127.0.0.1:${state.getInt("port")}/v1/$route").toURL()
            .openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = 1000; connection.readTimeout = 2000
            connection.requestMethod = "POST"; connection.doOutput = true
            token?.let { connection.setRequestProperty("X-Qiwo-Token", it) }
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = hints.put("input", input).toString().toByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            val body = (if (code < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }
            return Reply(code, if (body.isNullOrEmpty()) JSONObject() else JSONObject(body))
        } finally { connection.disconnect() }
    }

    @Test fun defaultsAreEntirelyOffline() {
        val root = File(temp.root, "rime")
        val config = AiFallbackService.Config()
        assertFalse(config.enabled); assertFalse(config.autoLongSentence)
        assertEquals(1500, config.timeoutMs); assertEquals(12, config.autoMinLength)
        AiFallbackService(root).use { service ->
            assertFalse(service.configure(config)); assertFalse(service.isRunning); assertFalse(root.exists())
            assertTrue(runCatching { service.testConnection() }.isFailure)
        }
    }

    @Test fun publishesProtocolWithoutCredentialsAndDisableCleansUp() {
        Mock().use { mock ->
            val root = temp.newFolder()
            val secret = java.util.UUID.randomUUID().toString()
            AiFallbackService(root).use { service ->
                val config = AiFallbackService.Config(enabled = true, baseUrl = mock.config().baseUrl, model = "fixture", apiKey = secret)
                assertTrue(service.configure(config)); assertTrue(service.isRunning)
                val bridge = state(root)
                assertTrue(bridge.getBoolean("enabled"))
                assertTrue(bridge.getString("token").matches(Regex("[a-f0-9]{64}")))
                assertEquals(1500, bridge.getInt("timeout_ms"))
                assertEquals(12, bridge.getInt("auto_min_length"))
                assertEquals(250, bridge.getInt("auto_debounce_ms"))
                assertFalse(root.resolve(AiFallbackService.STATE).readText().contains(secret))
                assertFalse(config.toString().contains(secret))
                assertEquals(AiFallbackService.ACTIVE, root.resolve(AiFallbackService.PATCH).readText())
                assertEquals(0, mock.calls.get())
                assertTrue(service.configure(AiFallbackService.Config()))
                assertFalse(service.isRunning)
                assertFalse(root.resolve(AiFallbackService.STATE).exists())
                assertFalse(root.resolve(AiFallbackService.PATCH).exists())
                assertTrue(runCatching { request(bridge) }.isFailure)
            }
        }
    }

    @Test fun rejectsWrongTokenAndOriginBeforeUpstream() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); val state = state(root)
                assertEquals(403, request(state, token = null).code)
                assertEquals(403, request(state, token = "invalid").code)
                java.net.Socket("127.0.0.1", state.getInt("port")).use { socket ->
                    socket.soTimeout = 1000
                    socket.getOutputStream().write(("POST /v1/rewrite HTTP/1.1\r\nOrigin: https://untrusted.invalid\r\n" +
                        "X-Qiwo-Token: ${state.getString("token")}\r\nContent-Length: 17\r\n\r\n{\"input\":\"nihao\"}").toByteArray())
                    assertTrue(socket.getInputStream().bufferedReader().readLine().contains("403"))
                }
                assertEquals(0, mock.calls.get())
            }
        }
    }

    @Test fun rewriteCleansAndCachesWhileProbeBypassesCache() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); val state = state(root)
                repeat(2) {
                    val response = request(state)
                    assertEquals(200, response.code); assertEquals("ready", response.json.getString("status"))
                    assertEquals("你好 API", response.json.getString("candidate"))
                }
                assertEquals(1, mock.calls.get())
                service.testConnection(); service.testConnection(); assertEquals(3, mock.calls.get())
            }
        }
    }

    @Test fun timeoutAndInvalidResponseAreNotCached() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); val state = state(root)
                mock.slow = true
                val start = System.nanoTime()
                assertEquals(502, request(state).code)
                assertTrue(System.nanoTime() - start < 1100000000L)
                mock.slow = false; mock.content = "解释：这是结果"
                assertEquals(502, request(state).code)
                mock.content = "你好"
                assertEquals(200, request(state).code); assertEquals(3, mock.calls.get())
            }
        }
    }

    @Test fun asyncDebouncesLatestAndHitsCache() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config(auto = true)); val state = state(root)
                assertEquals("pending", request(state, "async_query", "niha").json.getString("status"))
                assertEquals("pending", request(state, "async_query").json.getString("status"))
                var response: Reply
                val deadline = System.nanoTime() + 2000000000L
                do {
                    Thread.sleep(15); response = request(state, "async_query")
                } while (response.json.getString("status") != "ready" && System.nanoTime() < deadline)
                assertEquals("ready", response.json.getString("status"))
                assertEquals("你好 API", response.json.getString("candidate"))
                assertEquals(1, mock.calls.get())
                assertEquals("拼音: nihao", mock.last)
                mock.content = "拟好"
                assertEquals("拟好", request(state).json.getString("candidate"))
                assertTrue("纠错提示:" in mock.last)
                assertEquals("你好 API", request(state, "async_query").json.getString("candidate"))
                assertEquals(2, mock.calls.get())
            }
        }
    }

    @Test fun asyncRequiresOptInAndInputValidation() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); assertEquals(403, request(state(root), "async_query").code)
                service.configure(mock.config(auto = true)); val state = state(root)
                assertEquals(403, request(state, "async_query", "ni").code)
                for (code in listOf("", "中文", "ni\nhao", "123", "a".repeat(257), "a\"b")) assertEquals(400, request(state, input = code).code)
                assertEquals(404, request(state, route = "unknown").code); assertEquals(0, mock.calls.get())
            }
        }
    }

    @Test fun rotationAndCloseRevokeAccess() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); val old = state(root)
                service.configure(mock.config()); val next = state(root)
                assertFalse(old.getString("token") == next.getString("token"))
                assertEquals(403, request(next, token = old.getString("token")).code)
                service.close()
                assertFalse(root.resolve(AiFallbackService.STATE).exists())
                assertTrue(runCatching { request(next) }.isFailure); assertEquals(0, mock.calls.get())
            }
        }
    }

    @Test fun automaticPromptKeepsNormalizedLocalCandidates() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config(auto = true))
                val state = state(root)
                val hints = JSONObject().put("preedit", "ni hao\n")
                    .put("candidates", org.json.JSONArray(listOf("你好", "你\t好", "拟好", "尼好", "泥好")))
                val deadline = System.nanoTime() + 2_000_000_000L
                do {
                    val reply = request(state, "async_query", hints = hints)
                    if (reply.json.getString("status") == "ready") break
                    Thread.sleep(15)
                } while (System.nanoTime() < deadline)
                assertEquals("拼音: nihao\n音节: ni hao\n本地候选: 你好 | 拟好 | 尼好", mock.last)
                assertEquals(1, mock.calls.get())
            }
        }
    }

    @Test fun contextIsNormalizedAndPartitionsCache() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config())
                val state = state(root)
                assertEquals(200, request(state).code)
                assertTrue(mock.last.startsWith("拼音: nihao\n纠错提示: "))
                val hints = JSONObject().put("preedit", "ni hao\n")
                    .put("candidates", org.json.JSONArray(listOf("你好", "你\t好", "拟好", "尼好", "泥好")))
                repeat(2) { assertEquals(200, request(state, hints = hints).code) }
                assertTrue(mock.last.startsWith("拼音: nihao\n音节: ni hao\n纠错提示: "))
                assertFalse("拟好" in mock.last)
                assertEquals(2, mock.calls.get())
                assertEquals(200, request(state, input = "wo`id`").code)
            }
        }
    }

    @Test fun sanitationMatchesDesktop() {
        assertEquals("你好？", AiFallbackService.sanitizeCandidate("<think>分析\n</think>**“你好？”**。", "nihao"))
        assertEquals("useState", AiFallbackService.sanitizeCandidate("useState", "`useState`"))
        for (raw in listOf("<think>你好", "Hello", "Hi all", "请问", "抱歉", "不知道", "好".repeat(6), "好123456789"))
            assertNull(AiFallbackService.sanitizeCandidate(raw, "nihao"))
        for (raw in listOf("\n“你好”\n", "```text\n你好\n```", "**你好**", "__你好__", "「你好」"))
            assertEquals("你好", AiFallbackService.sanitizeCandidate(raw, "nihao"))
        for (raw in listOf("", "解释：你好", "回答\n你好", "以下是句子", "好".repeat(32), "```python\n你好\n```", "你\u2028好"))
            assertNull(AiFallbackService.sanitizeCandidate(raw, "nihao"))
    }

    @Test fun lruCacheEvictsOldestAndRetainsRecentlyUsedCandidate() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); val state = state(root)
                repeat(128) { assertEquals(200, request(state, input = "code$it").code) }
                request(state, input = "code0") // Refresh its recency.
                request(state, input = "code128")
                assertEquals(129, mock.calls.get())
                request(state, input = "code0")
                assertEquals(129, mock.calls.get())
                request(state, input = "code1")
                assertEquals(130, mock.calls.get())
            }
        }
    }

    @Test fun oversizedUpstreamBodyIsRejectedAndDoesNotPoisonCache() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); val state = state(root)
                mock.content = "a".repeat(70000)
                assertEquals(502, request(state).code)
                mock.content = "你好"
                assertEquals(200, request(state).code)
                assertEquals(2, mock.calls.get())
            }
        }
    }

    @Test fun disabledServiceCancelsDebounceWithoutSendingInput() {
        Mock().use { mock ->
            val root = temp.newFolder()
            AiFallbackService(root).use { service ->
                val base = mock.config()
                service.configure(AiFallbackService.Config(enabled = true, baseUrl = base.baseUrl, model = "fixture",
                    autoLongSentence = true, autoMinLength = 4, autoDebounceMs = 300))
                assertEquals("pending", request(state(root), "async_query").json.getString("status"))
                service.configure(AiFallbackService.Config())
                Thread.sleep(400)
                assertEquals(0, mock.calls.get())
                assertFalse(root.resolve(AiFallbackService.STATE).exists())
            }
        }
    }

    @Test fun validatesUrlsAndDoesNotFollowRedirects() {
        for (url in listOf("http://cloud.example/v1", "https://user:password@example.com/v1", "https://example.com/v1?key=secret", "file:///tmp/api"))
            assertTrue(runCatching { AiFallbackService.Config(enabled = true, providerPreset = "openai_compatible", baseUrl = url).validate() }.isFailure)
        AiFallbackService.Config(enabled = true, baseUrl = "http://192.168.1.2:11434/v1").validate()
        assertTrue(runCatching { AiFallbackService.Config(enabled = true, baseUrl = "http://192.168.1.2/v1", apiKey = "fixture").validate() }.isFailure)
        Mock().use { mock ->
            val root = temp.newFolder(); mock.redirect = true
            AiFallbackService(root).use { service ->
                service.configure(mock.config()); assertEquals(502, request(state(root)).code); assertEquals(1, mock.calls.get())
            }
        }
    }
}
