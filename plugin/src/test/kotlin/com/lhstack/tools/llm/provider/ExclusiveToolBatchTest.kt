package com.lhstack.tools.llm.provider

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.lhstack.tools.llm.*
import kotlin.test.*

class ExclusiveToolBatchTest {
    @Test
    fun `parallel ask user calls all pause the turn and preserve result order`() {
        val executed = mutableListOf<String>()
        fun tool(name: String, exclusive: Boolean) = object : ToolDyn {
            override val exclusiveInBatch = exclusive
            override fun definition(prompt: String) = ToolDefinition(name, "", JsonObject())
            override fun callJsonBlocking(args: JsonElement): JsonElement = args
            override fun executeBlocking(args: JsonElement): ToolExecutionResult {
                synchronized(executed) { executed += args.asJsonObject.get("id").asString }
                return ToolExecutionResult(args, pauseTurn = name == "ask_user")
            }
        }
        val tools = listOf(tool("ask_user", false), tool("ask_user", false))
        val trace = TraceHook()
        val runtime = ToolRuntime(tools.map { it.definition("") }, tools, trace, null)
        fun call(id: String) = ProviderToolCall(id, id, "ask_user", JsonObject().apply { addProperty("id", id) })
        val calls = listOf(call("question-a"), call("question-b"))
        val batch = runtime.executeToolCalls(calls)
        val results = (batch.historyMessages.single() as Message.User).content.map { (it as UserContent.ToolResult).toolResult }
        assertTrue(batch.pauseTurn)
        assertEquals(setOf("question-a", "question-b"), executed.toSet())
        assertEquals(calls.map { it.id }, results.map { it.id })
        assertEquals(listOf(ToolExecutionStatus.COMPLETED, ToolExecutionStatus.COMPLETED), results.map { it.status })
        assertEquals(results.map { it.status }, trace.events().filterIsInstance<TraceEvent.ToolResult>().map { it.status })
    }

    @Test
    fun `an exclusive tool still fails siblings without executing them`() {
        val executed = mutableListOf<String>()
        fun tool(name: String, exclusive: Boolean) = object : ToolDyn {
            override val exclusiveInBatch = exclusive
            override fun definition(prompt: String) = ToolDefinition(name, "", JsonObject())
            override fun callJsonBlocking(args: JsonElement): JsonElement = args
            override fun executeBlocking(args: JsonElement): ToolExecutionResult {
                executed += args.asJsonObject.get("id").asString
                return ToolExecutionResult(args, pauseTurn = exclusive)
            }
        }
        val tools = listOf(tool("ordinary", false), tool("exclusive", true))
        val runtime = ToolRuntime(tools.map { it.definition("") }, tools, TraceHook(), null)
        fun call(id: String, name: String) = ProviderToolCall(id, id, name, JsonObject().apply { addProperty("id", id) })
        val calls = listOf(call("first", "ordinary"), call("exclusive", "exclusive"), call("last", "ordinary"))
        val batch = runtime.executeToolCalls(calls)
        val results = (batch.historyMessages.single() as Message.User).content.map { (it as UserContent.ToolResult).toolResult }
        assertTrue(batch.pauseTurn)
        assertEquals(listOf("exclusive"), executed)
        assertEquals(calls.map { it.id }, results.map { it.id })
        assertEquals(listOf(ToolExecutionStatus.FAILED, ToolExecutionStatus.COMPLETED, ToolExecutionStatus.FAILED), results.map { it.status })
    }
}
