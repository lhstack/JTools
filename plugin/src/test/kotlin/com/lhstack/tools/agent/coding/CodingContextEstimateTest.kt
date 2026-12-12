package com.lhstack.tools.agent.coding

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lhstack.tools.agent.model.params.ModelExecutionParams
import com.lhstack.tools.agent.model.params.ModelRuntimeParams
import com.lhstack.tools.agent.model.params.OpenAiApi
import com.lhstack.tools.agent.model.params.OpenAiProviderType
import com.lhstack.tools.agent.model.params.ProviderKind
import com.lhstack.tools.agent.model.params.ResolvedModelConfig
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.lhstack.tools.llm.provider.ProviderRequestInput
import com.lhstack.tools.llm.provider.RoundContextBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CodingContextEstimateTest {
    @Test
    fun `context status and compaction use the same provider input estimate`() {
        for ((kind, api) in listOf(
            ProviderKind.OPEN_AI to OpenAiApi.COMPLETIONS,
            ProviderKind.OPEN_AI to OpenAiApi.RESPONSES,
            ProviderKind.ANTHROPIC to OpenAiApi.DEFAULT,
        )) {
            val model = model(kind, api)
            val runtime = runtime(listOf(tool))
            val estimate = CodingContextEstimate(model, runtime)
            val messages = MessageHistorySupport.toModelHistory(listOf(delivery(), toolEvent()))
            val before = estimate.measure(runtime.preamble, messages)
            val summary = CompactionTranscriptSupport.appendSummary(runtime.preamble, "保留工作进度")
            val after = estimate.measure(summary, emptyList())
            val request = ProviderRequestInput(model, null, listOf(tool.definition("")))
            assertEquals(RoundContextBudget.estimate(request.body(runtime.preamble, messages), 0.7), before.input)
            assertEquals(RoundContextBudget.estimate(request.body(summary, emptyList()), 0.7), after.input)
            assertEquals(120L, before.reservedOutput)
            assertEquals(before.input, before.history + before.fixedInput)
            assertTrue(before.fixedInput > CodingContextEstimate(model, runtime()).measure(runtime.preamble, emptyList()).fixedInput)
            assertTrue(before.input > after.input)
            assertEquals(0L, after.history)
        }
    }

    @Test
    fun `history trim budgets current input and retains complete tool exchange`() {
        val base = model(ProviderKind.OPEN_AI, OpenAiApi.RESPONSES)
        val runtime = runtime(listOf(tool))
        val events = listOf(delivery(), toolEvent())
        val current = listOf(Message.user("continue"))
        val toolMessages = MessageHistorySupport.toModelHistory(events.takeLast(1))
        val exact = CodingContextEstimate(base, runtime).measure(runtime.preamble, toolMessages + current)
        val model = base.copy(params = base.params.copy(contextWindow = exact.input + exact.reservedOutput))
        val estimate = CodingContextEstimate(model, runtime)
        assertEquals(toolMessages, estimate.history(events, runtime.preamble, current, trimToWindow = true))
        assertEquals(MessageHistorySupport.toModelHistory(events), estimate.history(events, runtime.preamble, current, trimToWindow = false))
    }

    private fun runtime(tools: List<ToolDyn> = emptyList()) =
        CodingRuntimeSupport.AssembledRuntime("system and skill prompts", tools, emptyList(), null)

    private fun model(kind: ProviderKind, api: OpenAiApi): ResolvedModelConfig = ResolvedModelConfig(
        1, "local", 1, "test", null, kind, "test", "http://localhost", null,
        modelId = "test-model", api = api, openaiProviderType = OpenAiProviderType.COMPATIBLE,
        stream = false, anthropicVersion = null,
        params = ModelRuntimeParams(
            contextWindow = 20_000,
            modelParams = JsonObject().apply {
                addProperty(when {
                    kind == ProviderKind.ANTHROPIC -> "max_tokens"
                    api == OpenAiApi.COMPLETIONS -> "max_completion_tokens"
                    else -> "max_output_tokens"
                }, 120)
            },
            executionParams = ModelExecutionParams(historyTokenRatio = 0.7),
        ),
    )

    private fun delivery() = event(1, MessageEventType.RUNTIME_DELIVERY, JsonObject().apply {
        addProperty("output", "后台结果".repeat(500))
    })

    private fun toolEvent() = event(2, MessageEventType.TOOL_CALL, JsonObject().apply {
        addProperty("name", "read_test")
        add("arguments", JsonObject().apply { addProperty("path", "test.txt") })
        add("result", JsonObject().apply { addProperty("text", "tool result".repeat(400)) })
    })

    private fun event(id: Long, type: MessageEventType, context: JsonObject) = MessageEventRecord(
        id, null, 1, "old-turn", MessageEventStatus.COMPLETED, type, "event-$id", "", context, 1, null, null,
    )

    private val tool = object : ToolDyn {
        override fun definition(prompt: String) = ToolDefinition("read_test", "test tool", JsonParser.parseString("""{"type":"object"}"""))
        override fun callJsonBlocking(args: JsonElement): JsonElement = error("the estimator must not execute tools")
    }
}
