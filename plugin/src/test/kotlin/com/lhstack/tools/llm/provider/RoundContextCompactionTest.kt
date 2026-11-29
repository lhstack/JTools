package com.lhstack.tools.llm.provider

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.http.ModelHttpExecutor
import com.lhstack.tools.agent.model.http.ModelHttpStatusException
import com.lhstack.tools.agent.model.http.ModelHttpTrace
import com.lhstack.tools.agent.model.http.ModelRequestCancelledException
import com.lhstack.tools.agent.model.params.*
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.*

class RoundContextCompactionTest {
    private enum class Api { CHAT, RESPONSES, ANTHROPIC }

    @Test
    fun `each API compacts before the first request and folds only older exchanges during the same run`() {
        for (api in Api.entries) for (stream in listOf(false, true)) {
            withServer(listOf(toolReply(api, stream, 1), toolReply(api, stream, 2), done(api, stream))) { url, requests ->
                val calls = mutableListOf<Int>()
                val published = mutableListOf<Pair<String?, String?>>()
                val delivered = mutableListOf<String>()
                val continuation = appendPort(delivered)
                val policy = policy(2800, past = 1,
                    history = {
                        assertTrue(requests.isEmpty())
                        RoundCompactionPolicy.HistoryDigest("HISTORY-DIGEST", 7)
                    }, exchanges = { previous, exchanges ->
                        assertNull(previous)
                        assertEquals(listOf(1, 2), calls)
                        assertEquals(2, requests.size)
                        assertEquals(1, exchanges.size)
                        "TURN-DIGEST-ONE"
                    }, publish = { history, task, before, after, forced ->
                        assertTrue(after < before)
                        assertFalse(forced)
                        published += history?.text to task
                    })
                val output = run(api, stream, url, listOf(Message.user("OLD-HISTORY-" + "h".repeat(2400))), policy, calls, continuation)
                assertEquals("done", output.output, "$api stream=$stream")
                assertEquals(listOf(1, 2), calls)
                assertEquals(listOf("initial-append", "late-append"), delivered)
                assertEquals(listOf("HISTORY-DIGEST" to null, null to "TURN-DIGEST-ONE"), published)
                assertEquals(3, requests.size)
                requests.forEach {
                    assertContains(it, "HISTORY-DIGEST")
                    assertContains(it, "USER-ORIGINAL")
                    assertContains(it, "APPEND-ORIGINAL")
                    assertFalse(it.contains("OLD-HISTORY-"))
                }
                assertContains(requests[1], "RESULT-1-")
                assertContains(requests[2], "TOOL-LATE-APPEND")
                assertContains(requests[2], "TURN-DIGEST-ONE")
                assertContains(requests[2], "RESULT-2-")
                assertFalse(requests[2].contains("RESULT-1-"))
                assertEquals(2, Regex("call_2").findAll(requests[2]).count(), "$api must keep the paired call and result")
                assertContains(ProviderMessageHistory.toJson(output.roundMessages).toString(), "RESULT-1-")
            }
        }
    }

    @Test
    fun `HTTP context limit recovers once without running the prior tool again`() {
        for (api in Api.entries) for (stream in listOf(false, true)) {
            val overflow = Reply(400, """{"error":{"code":"context_length_exceeded","message":"too many tokens"}}""")
            withServer(listOf(toolReply(api, stream, 1), overflow, done(api, stream))) { url, requests ->
                val calls = mutableListOf<Int>()
                var publishes = 0
                val policy = policy(50_000, past = 1,
                    history = { RoundCompactionPolicy.HistoryDigest("FORCED-DIGEST", 1) },
                    publish = { _, _, _, _, forced -> assertTrue(forced); publishes++ })
                val output = run(api, stream, url, listOf(Message.user("old " + "h".repeat(800))), policy, calls)
                assertEquals("done", output.output)
                assertEquals(listOf(1), calls)
                assertEquals(1, publishes)
                assertEquals(3, requests.size)
                assertFalse(requests[1].contains("FORCED-DIGEST"))
                assertContains(requests[2], "FORCED-DIGEST")
                assertContains(requests[2], "RESULT-1-")
            }
        }
    }

    @Test
    fun `SSE context refusal before output retries but one after a delta never replays`() {
        for (api in Api.entries) {
            val error = sse("""{"type":"error","error":{"code":"context_length_exceeded","message":"too big"}}""")
            for (partial in listOf(false, true)) {
                val response = if (partial) Reply(200, done(api, true).body.substringBeforeLast("data:") + error.body, stream = true) else error
                withServer(if (partial) listOf(response) else listOf(response, done(api, true))) { url, requests ->
                    val policy = policy(10_000, past = 1, history = { RoundCompactionPolicy.HistoryDigest("RETRY-DIGEST", 1) })
                    val history = listOf(Message.user("h".repeat(1200)))
                    if (partial) {
                        val failure = assertFailsWith<ContextLimitExceeded> { run(api, true, url, history, policy, mutableListOf()) }
                        assertFalse(failure.canReplay)
                        assertEquals(1, requests.size)
                    } else {
                        assertEquals("done", run(api, true, url, history, policy, mutableListOf()).output)
                        assertContains(requests[1], "RETRY-DIGEST")
                    }
                }
            }
        }
    }

    @Test
    fun `second provider refusal does not retry the same request a third time`() {
        val overflow = Reply(400, """{"error":{"code":"context_length_exceeded","message":"too many tokens"}}""")
        withServer(listOf(overflow, overflow)) { url, requests ->
            var summaries = 0
            val policy = policy(20_000, past = 1, history = {
                summaries++
                RoundCompactionPolicy.HistoryDigest("DIGEST", 1)
            })
            assertFailsWith<ContextLimitExceeded> {
                run(Api.CHAT, false, url, listOf(Message.user("old ".repeat(200))), policy, mutableListOf())
            }
            assertEquals(2, requests.size)
            assertEquals(1, summaries)
        }
    }

    @Test
    fun `timeline starts before summarizing and closes before sending even when not applied`() {
        for (applied in listOf(true, false)) {
            withServer(listOf(done(Api.CHAT, false))) { url, requests ->
                val calls = mutableListOf<String>()
                val policy = policy(2400, past = 1, history = {
                    assertEquals(listOf("started"), calls)
                    assertTrue(requests.isEmpty())
                    calls += "summarized"
                    RoundCompactionPolicy.HistoryDigest(if (applied) "short digest" else "long".repeat(700), 1)
                }, publish = { _, _, _, _, _ -> calls += "applied" }, tracking = object : RoundCompactionPolicy.Tracking {
                    override fun started(before: Long, forced: Boolean) {
                        assertFalse(forced)
                        calls += "started"
                    }

                    override fun notApplied(error: Throwable?) {
                        assertNull(error)
                        assertTrue(requests.isEmpty())
                        calls += "not applied"
                    }
                })
                assertEquals("done", run(Api.CHAT, false, url, listOf(Message.user("h".repeat(1900))), policy, mutableListOf()).output)
                assertEquals(listOf("started", "summarized", if (applied) "applied" else "not applied"), calls)
            }
        }
    }

    @Test
    fun `failed compression and cancellation never publish or send a candidate`() {
        for (cancelAfterSummary in listOf(false, true)) {
            val cancel = ModelCancel()
            withServer(emptyList()) { url, requests ->
                var started = false
                var notApplied: Throwable? = null
                val policy = policy(900, past = 1, history = {
                    assertTrue(started)
                    if (!cancelAfterSummary) error("summary failed")
                    cancel.cancel()
                    RoundCompactionPolicy.HistoryDigest("digest", 1)
                }, publish = { _, _, _, _, _ -> fail("must not change history") }, cancel = cancel,
                    tracking = object : RoundCompactionPolicy.Tracking {
                        override fun started(before: Long, forced: Boolean) { started = true }
                        override fun notApplied(error: Throwable?) { notApplied = error }
                    })
                val error = assertFails { run(Api.CHAT, false, url, listOf(Message.user("old ".repeat(900))), policy, mutableListOf()) }
                assertSame(error, notApplied)
                if (cancelAfterSummary) assertIs<ModelRequestCancelledException>(error) else assertContains(error.message.orEmpty(), "summary failed")
                assertTrue(requests.isEmpty())
            }
        }
    }

    @Test
    fun `non-context errors are not eligible and irreducible inputs fail visibly`() {
        assertNull(ContextLimitExceeded.fromHttp(ModelHttpStatusException(429, "maximum context length")))
        assertNull(ContextLimitExceeded.fromHttp(ModelHttpStatusException(400, "invalid tool schema")))
        withServer(emptyList()) { url, requests ->
            val policy = policy(800, publish = { _, _, _, _, _ -> fail("nothing can be compacted") })
            val error = assertFailsWith<IllegalArgumentException> { run(Api.CHAT, false, url,
                listOf(Message.user("required ".repeat(900))), policy, mutableListOf()) }
            assertContains(error.message.orEmpty(), "保留本轮用户输入和最新工具结果")
            assertTrue(requests.isEmpty())
        }
    }

    private fun policy(
        window: Long,
        past: Int = 0,
        history: () -> RoundCompactionPolicy.HistoryDigest? = { null },
        exchanges: (String?, List<List<Message>>) -> String = { _, _ -> fail("unexpected exchange compression") },
        publish: (RoundCompactionPolicy.HistoryDigest?, String?, Long, Long, Boolean) -> Unit = { _, _, _, _, _ -> },
        cancel: ModelCancel = ModelCancel(),
        tracking: RoundCompactionPolicy.Tracking? = null,
    ) = RoundCompactionPolicy(window, 1.0, "BASE", null, past, history, exchanges,
        { base, historical, task -> listOfNotNull(base, historical, task).joinToString("\n") }, publish,
        { if (cancel.isCancelled()) throw ModelRequestCancelledException() }, tracking,
    )

    private fun appendPort(delivered: MutableList<String>) = object : ModelContinuationPort {
        private var next = 0
        override fun claimPending(): ClaimedContinuationBatch? = when (next++) {
            0 -> batch("initial-append", "APPEND-ORIGINAL")
            1 -> batch("late-append", "TOOL-LATE-APPEND")
            else -> null
        }
        override fun claimOrSeal(): ClaimedContinuationBatch? = claimPending()
        override fun markDelivered(batchId: String) { delivered += batchId }
        private fun batch(id: String, value: String) = Message.user(value).let { ClaimedContinuationBatch(id, it, it, emptyList()) }
    }

    private fun run(
        api: Api, stream: Boolean, url: String, history: List<Message>, policy: RoundCompactionPolicy,
        calls: MutableList<Int>, continuation: ModelContinuationPort = AppendMessageChannel.NONE.asContinuationPort(),
    ): RunOutput {
        val tool = object : ToolDyn {
            override fun definition(prompt: String) = ToolDefinition("read_test", "test", JsonParser.parseString("""{"type":"object"}"""))
            override fun callJsonBlocking(args: JsonElement): JsonElement {
                val index = args.asJsonObject.get("index").asInt
                calls += index
                return JsonPrimitive("RESULT-$index-" + "v".repeat(1600))
            }
        }
        val model = ResolvedModelConfig(1, "local", 1, "test", null,
            if (api == Api.ANTHROPIC) ProviderKind.ANTHROPIC else ProviderKind.OPEN_AI, "test", url, null,
            modelId = "model", api = if (api == Api.RESPONSES) OpenAiApi.RESPONSES else OpenAiApi.COMPLETIONS,
            openaiProviderType = OpenAiProviderType.COMPATIBLE, stream = stream, anthropicVersion = null,
            params = ModelRuntimeParams(modelParams = JsonObject().apply {
                addProperty(when (api) {
                    Api.CHAT -> "max_completion_tokens"
                    Api.RESPONSES -> "max_output_tokens"
                    Api.ANTHROPIC -> "max_tokens"
                }, 120)
            }),
        )
        val req = ModelProviderRequest(model, "BASE", Message.user("USER-ORIGINAL"), history, null,
            listOf(tool.definition("")), listOf(tool), 2, 2, streamed = stream,
            httpTrace = ModelHttpTrace("compaction-test"), continuation = continuation, roundCompaction = policy)
        val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
        return ModelProvider.execute(ModelHttpExecutor(client), req)
    }

    private fun toolReply(api: Api, stream: Boolean, index: Int): Reply {
        val args = """{"index":$index}"""
        val function = """{"name":"read_test","arguments":${JsonPrimitive(args)}}"""
        val chatCall = """{"index":0,"id":"call_$index","type":"function","function":$function}"""
        val item = """{"type":"function_call","id":"fc_$index","call_id":"call_$index","name":"read_test","arguments":${JsonPrimitive(args)}}"""
        val block = """{"type":"tool_use","id":"call_$index","name":"read_test","input":$args}"""
        return if (stream) when (api) {
            Api.CHAT -> sse("""{"choices":[{"index":0,"delta":{"tool_calls":[$chatCall]},"finish_reason":"tool_calls"}]}""", "[DONE]")
            Api.RESPONSES -> sse("""{"type":"response.completed","response":{"status":"completed","output":[$item]}}""")
            Api.ANTHROPIC -> sse("""{"type":"content_block_start","index":0,"content_block":$block}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(args)}}}""",
                """{"type":"message_stop"}""")
        } else when (api) {
            Api.CHAT -> Reply(200, """{"choices":[{"message":{"tool_calls":[$chatCall]}}]}""")
            Api.RESPONSES -> Reply(200, """{"output":[$item]}""")
            Api.ANTHROPIC -> Reply(200, """{"content":[$block]}""")
        }
    }

    private fun done(api: Api, stream: Boolean): Reply = if (stream) when (api) {
        Api.CHAT -> sse("""{"choices":[{"index":0,"delta":{"content":"done"},"finish_reason":"stop"}]}""", "[DONE]")
        Api.RESPONSES -> sse("""{"type":"response.output_text.delta","delta":"done"}""", """{"type":"response.completed","response":{"status":"completed","output":[]}}""")
        Api.ANTHROPIC -> sse("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}""", """{"type":"message_stop"}""")
    } else when (api) {
        Api.CHAT -> Reply(200, """{"choices":[{"message":{"content":"done"}}]}""")
        Api.RESPONSES -> Reply(200, """{"output":[{"type":"message","content":[{"type":"output_text","text":"done"}]}]}""")
        Api.ANTHROPIC -> Reply(200, """{"content":[{"type":"text","text":"done"}]}""")
    }

    private fun sse(vararg values: String) = Reply(200, values.joinToString("") { "data: $it\n\n" }, stream = true)
    private data class Reply(val status: Int, val body: String, val stream: Boolean = false)

    private fun withServer(replies: List<Reply>, block: (String, List<String>) -> Unit) {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += exchange.requestBody.bufferedReader().use { it.readText() }
            val reply = replies.getOrNull(requests.size - 1) ?: Reply(500, "unexpected request")
            exchange.responseHeaders.add("Content-Type", if (reply.stream) "text/event-stream" else "application/json")
            val bytes = reply.body.toByteArray()
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}", requests) } finally { server.stop(0) }
    }
}
