package com.lhstack.tools.llm.openai

import com.lhstack.tools.agent.model.http.ModelHttpExecutor
import com.lhstack.tools.agent.model.params.ModelRuntimeParams
import com.lhstack.tools.agent.model.params.OpenAiProviderType
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.lhstack.tools.llm.anthropic.AnthropicClient
import com.lhstack.tools.llm.anthropic.AnthropicClientParams
import com.lhstack.tools.llm.anthropic.AnthropicMessageRequest
import com.lhstack.tools.llm.ProviderRound
import com.lhstack.tools.llm.provider.AppendMessageChannel
import com.lhstack.tools.llm.provider.ToolHook
import com.lhstack.tools.llm.provider.ToolRuntime
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenAiStreamErrorTest {
    @Test
    fun `Responses top-level error preserves provider message instead of null pointer`() {
        val failure = streamFailure("""{"type":"error","code":"server_error","message":"upstream connection closed"}""")
        assertTrue(failure.message.orEmpty().contains("upstream connection closed"), failure.message)
        assertFalse(failure.message.orEmpty().contains("isJsonObject"))
    }

    @Test
    fun `Responses error without message is reported explicitly`() {
        val failure = streamFailure("""{"type":"error","code":"server_error"}""")
        assertTrue(failure.message.orEmpty().contains("server_error"), failure.message)
        assertFalse(failure.message.orEmpty().contains("isJsonObject"))
    }

    @Test
    fun `nested error format retains provider type and message`() {
        val failure = streamFailure("""{"error":{"type":"rate_limit_error","message":"too many requests"}}""")
        assertTrue(failure.message.orEmpty().contains("rate_limit_error: too many requests"), failure.message)
    }

    @Test
    fun `null nested error still preserves top-level error details`() {
        val failure = streamFailure("""{"type":"error","error":null,"message":"upstream failed"}""")
        assertTrue(failure.message.orEmpty().contains("upstream failed"), failure.message)
    }

    @Test
    fun `normal Responses events without error field complete successfully`() {
        val round = runStream(listOf(
            """{"type":"response.output_text.delta","delta":"hello"}""",
            """{"type":"response.completed","response":{"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"hello"}]}]}}""",
        ))
        assertEquals("hello", round.response)
    }

    @Test
    fun `completed event starts next tool round without another stream read`() {
        val first = openStreamAfter(toolRound)
        val fixture = Fixture(first, stream(finalRound))

        assertEquals("done", fixture.run().response)
        assertEquals(1, fixture.executions)
        assertEquals(2, fixture.requests.size)
        assertTrue(first.closed)
        assertTrue(fixture.requests[1].contains("function_call_output"))
    }

    @Test
    fun `empty continuation fails without replaying a completed tool or request`() {
        val fixture = Fixture(stream(toolRound), stream())

        assertTrue(assertFailsWith<IllegalStateException> { fixture.run() }.message.orEmpty().contains("response.completed"))
        assertEquals(2, fixture.requests.size)
        assertEquals(1, fixture.executions)
    }

    @Test
    fun `truncated stream does not execute an unconfirmed tool item`() {
        val partial = stream("""{"type":"response.output_item.done","output_index":0,"item":$toolItem}""")
        val fixture = Fixture(partial)

        assertTrue(assertFailsWith<IllegalStateException> { fixture.run() }.message.orEmpty().contains("response.completed"))
        assertEquals(1, fixture.requests.size)
        assertEquals(0, fixture.executions)
    }

    @Test
    fun `read failure after an output item does not execute the tool`() {
        val partial = openStreamAfter("""{"type":"response.output_item.done","output_index":0,"item":$toolItem}""")
        val fixture = Fixture(partial)

        assertTrue(assertFailsWith<IllegalStateException> { fixture.run() }.message.orEmpty().contains("读取"))
        assertEquals(1, fixture.requests.size)
        assertEquals(0, fixture.executions)
        assertTrue(partial.closed)
    }

    @Test
    fun `failed and incomplete terminal events show provider detail`() {
        val failed = streamFailure("""{"type":"response.failed","response":{"status":"failed","error":{"message":"provider failed"}}}""")
        assertTrue(failed.message.orEmpty().contains("response.failed：provider failed"))
        val incomplete = streamFailure("""{"type":"response.incomplete","response":{"status":"incomplete","error":null,"incomplete_details":{"reason":"max_output_tokens"}}}""")
        assertTrue(incomplete.message.orEmpty().contains("response.incomplete：max_output_tokens"))
    }

    @Test
    fun `completed without text or tools and bare done are failures`() {
        val empty = streamFailure("""{"type":"response.completed","response":{"status":"completed","output":[]}}""")
        assertTrue(empty.message.orEmpty().contains("没有正文或工具调用"))
        val done = streamFailure("[DONE]")
        assertTrue(done.message.orEmpty().contains("response.completed"))
    }

    @Test
    fun `Chat and Anthropic reject EOF and read failures before terminal even with tool output`() {
        for ((api, event) in listOf(Api.CHAT to chatTool, Api.ANTHROPIC to anthropicTool)) {
            for (body in listOf(stream(event), openStreamAfter(event))) {
                val fixture = Fixture(body)
                val error = assertFailsWith<IllegalStateException> { fixture.run(api) }
                assertTrue(error.message.orEmpty().contains(if (api == Api.CHAT) "Chat Completions" else "Anthropic"))
                assertEquals(0, fixture.executions)
                assertEquals(1, fixture.requests.size)
            }
        }
    }

    @Test
    fun `Chat keeps trailing usage and stops on DONE without reading the open tail`() {
        val body = openStreamAfter(
            """{"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}""",
            "[DONE]",
        )
        val result = Fixture(body).run(Api.CHAT)
        assertEquals("ok", result.response)
        assertEquals(6L, result.usage.toJson().asJsonObject.get("total_tokens").asLong)
        assertTrue(body.closed)
    }

    @Test
    fun `Anthropic message stop starts next request without reading the open tail`() {
        val first = openStreamAfter(anthropicTool, """{"type":"message_stop"}""")
        val fixture = Fixture(first, stream(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}""",
            """{"type":"message_stop"}""",
        ))
        assertEquals("done", fixture.run(Api.ANTHROPIC).response)
        assertTrue(first.closed)
        assertEquals(1, fixture.executions)
        assertEquals(2, fixture.requests.size)
        assertTrue(fixture.requests[1].contains("tool_result"))
    }

    @Test
    fun `Chat and Anthropic reject terminal streams without output or truncated by token limits`() {
        for ((api, end, truncated) in listOf(
            Triple(Api.CHAT, "[DONE]", """{"choices":[{"index":0,"delta":{"content":"partial"},"finish_reason":"length"}]}"""),
            Triple(Api.ANTHROPIC, """{"type":"message_stop"}""", """{"type":"message_delta","delta":{"stop_reason":"max_tokens"}}"""),
        )) {
            val empty = assertFailsWith<IllegalStateException> { Fixture(stream(end)).run(api) }
            assertTrue(empty.message.orEmpty().contains("没有正文或工具调用"))
            val partial = assertFailsWith<IllegalStateException> { Fixture(stream(truncated, end)).run(api) }
            assertTrue(partial.message.orEmpty().contains("输出未完成"))
        }
    }

    @Test
    fun `Anthropic error is reported even without compaction`() {
        val fixture = Fixture(stream("""{"type":"error","error":{"type":"overloaded_error","message":"provider overloaded"}}"""))
        val error = assertFailsWith<IllegalStateException> { fixture.run(Api.ANTHROPIC) }
        assertTrue(error.message.orEmpty().contains("provider overloaded"))
        assertEquals(1, fixture.requests.size)
    }

    private enum class Api { RESPONSES, CHAT, ANTHROPIC }

    private fun streamFailure(event: String): IllegalStateException =
        assertFailsWith { runStream(listOf(event)) }

    private fun runStream(events: List<String>): ProviderRound = Fixture(stream(*events.toTypedArray())).run()

    private class Fixture(vararg bodies: ResponseBody) {
        val requests = mutableListOf<String>()
        var executions = 0
            private set
        private val executor = ModelHttpExecutor(OkHttpClient.Builder().addInterceptor { chain ->
            val index = requests.size
            requests.add(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
            check(index < bodies.size) { "Unexpected request ${index + 1}" }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bodies[index]).build()
        }.build())
        private val tool = object : ToolDyn {
            override fun definition(prompt: String) = ToolDefinition("probe", "fixture", JsonParser.parseString("""{"type":"object"}"""))
            override fun callJsonBlocking(args: JsonElement): JsonElement {
                executions++
                return JsonParser.parseString("\"ok\"")
            }
        }

        fun run(api: Api = Api.RESPONSES): ProviderRound {
            val params = ModelRuntimeParams()
            val messages = listOf(Message.user("hello"))
            val definitions = listOf(tool.definition(""))
            val runtime = ToolRuntime(definitions, listOf(tool), ToolHook.NOOP, null)
            val provider = OpenAiProviderType.COMPATIBLE
            val client = OpenAiClient(OpenAiClientParams(executor, "", "https://fixture.invalid/v1", provider, httpTrace = null))
            val channel = AppendMessageChannel.NONE
            return when (api) {
                Api.RESPONSES -> client.responses(
                    OpenAiResponsesRequest.fromRuntime("test", "", messages, params, provider, null, definitions, true, 2, 1),
                    runtime, null, channel,
                )
                Api.CHAT -> client.stream(
                    OpenAiChatRequest.fromRuntime("test", "", messages, params, provider, null, definitions, true, 2, 1),
                    runtime, null, channel,
                )
                Api.ANTHROPIC -> AnthropicClient(AnthropicClientParams(executor, "", "https://fixture.invalid", null, httpTrace = null)).stream(
                    AnthropicMessageRequest.fromRuntime("test", "", messages, params, null, definitions, true, 2, 1),
                    runtime, null, channel,
                )
            }
        }
    }

    private class OpenTailBody(data: String) : ResponseBody() {
        var closed = false
            private set
        private val pending = Buffer().writeUtf8(data)
        private val buffered = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (pending.exhausted()) throw IOException("stream has not closed")
                return pending.read(sink, byteCount)
            }
            override fun timeout() = Timeout.NONE
            override fun close() { closed = true }
        }.buffer()
        override fun contentType() = "text/event-stream".toMediaType()
        override fun contentLength() = -1L
        override fun source() = buffered
    }

    private companion object {
        const val toolItem = """{"type":"function_call","id":"f1","call_id":"c1","name":"probe","arguments":"{}"}"""
        const val toolRound = """{"type":"response.completed","response":{"status":"completed","output":[$toolItem]}}"""
        const val finalRound = """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"done"}]}]}}"""
        const val chatTool = """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"probe","arguments":"{}"}}]}}]}"""
        const val anthropicTool = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"c1","name":"probe","input":{}}}"""
        fun stream(vararg events: String) = sse(events).toResponseBody("text/event-stream".toMediaType())
        fun openStreamAfter(vararg events: String) = OpenTailBody(sse(events))
        private fun sse(events: Array<out String>) = events.joinToString("") { "data: $it\n\n" }
    }
}
