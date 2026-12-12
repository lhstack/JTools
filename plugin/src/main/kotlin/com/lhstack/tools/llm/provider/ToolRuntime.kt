package com.lhstack.tools.llm.provider

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.lhstack.tools.agent.model.tools.ToolOutputLimit
import com.lhstack.tools.concurrent.AgentExecutors
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ProviderToolCall
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.lhstack.tools.llm.ToolExecutionBatch
import com.lhstack.tools.llm.ToolExecutionResult
import com.lhstack.tools.llm.ToolExecutionStatus
import com.lhstack.tools.llm.ToolResult
import com.lhstack.tools.llm.ToolResultContent
import com.lhstack.tools.llm.UserContent
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 工具调用运行时。完全照抄 awake-claw 的 ToolRuntime（src/service/model_provider.rs）。
 *
 * awake 用 tokio 的 join_all 并发执行同轮工具调用并保序返回；Kotlin 侧改用 AgentExecutors 的（优先虚拟）线程池提交任务，再按原顺序收集结果，语义一致。
 *
 * 流式事件（tool_call / tool_result）通过 ToolEventSink 回调发出，对齐 awake 的 emit_stream_event；工具调用/结果记录通过
 * ToolHook 回调，对齐 TraceHook。
 */
class ToolRuntime(
    private val definitions: List<ToolDefinition>,
    private val tools: List<ToolDyn>,
    private val hook: ToolHook,
    private val eventSink: ToolEventSink?,
    private val toolCancel: com.lhstack.tools.agent.model.http.ModelCancel? = null,
    private val conversationCancel: com.lhstack.tools.agent.model.http.ModelCancel? = null,
    private val toolCancelSlot:
        java.util.concurrent.atomic.AtomicReference<
            com.lhstack.tools.agent.model.http.ModelCancel
        >? =
        null,
) {

    private val injectedResources = mutableSetOf<String>()

    /** 对齐 execute_tool_calls：先发 tool_call 事件，并发执行，再发 tool_result 事件。 */
    fun executeToolCalls(calls: List<ProviderToolCall>): ToolExecutionBatch {
        // 整批校验必须早于事件、记录和并发执行，避免失败重试造成部分工具重复执行。
        for (call in calls) {
            if (call.rawArguments != null || !call.arguments.isJsonObject) {
                throw com.lhstack.tools.llm.ToolCallParseException(
                    "工具 `${call.name}` 参数解析失败: 模型返回的工具参数必须是合法 JSON object"
                )
            }
        }
        emitToolCalls(calls)
        val batch = beginToolBatch()
        try {
            val results = callTools(calls)
            emitToolResults(results.historyMessages.flatMap { (it as Message.User).content })
            return results
        } finally {
            batch.close()
        }
    }

    private fun beginToolBatch(): AutoCloseable {
        val slot = toolCancelSlot ?: return AutoCloseable {}
        val token = com.lhstack.tools.agent.model.http.ModelCancel()
        slot.set(token)
        return AutoCloseable { slot.compareAndSet(token, null) }
    }

    private fun callTools(calls: List<ProviderToolCall>): ToolExecutionBatch {
        recordToolCalls(calls)
        val exclusive = calls.indexOfFirst { call ->
            val index = definitions.indexOfFirst { it.name == call.name }
            tools.getOrNull(index)?.exclusiveInBatch == true
        }
        val outputs = if (exclusive < 0) executeToolCallsConcurrently(calls) else {
            val result = executeToolCallsConcurrently(listOf(calls[exclusive])).single()
            calls.indices.map { index ->
                if (index == exclusive) result else failure("未执行：`${calls[exclusive].name}` 必须独占工具批次")
            }
        }
        recordToolResults(calls, outputs)
        val toolMessage = Message.User(calls.zip(outputs).map { (call, output) ->
            UserContent.ToolResult(ToolResult(
                id = call.id,
                callId = call.callId,
                content = listOf(ToolResultContent.text(output.text)),
                status = output.status,
                resourceRead = output.result.takeIf { output.resources.isNotEmpty() && output.status == ToolExecutionStatus.COMPLETED },
            ))
        })
        val resources =
            outputs
                .filter { it.status == ToolExecutionStatus.COMPLETED }
                .flatMap { it.resources }
                .filter { injectedResources.add(it.identity) }
                .flatMap { it.content }
        return ToolExecutionBatch(
            currentMessages =
                listOf(toolMessage) +
                    if (resources.isEmpty()) emptyList() else listOf(Message.User(resources)),
            historyMessages = listOf(toolMessage),
            pauseTurn = outputs.any { it.pauseTurn },
        )
    }

    private fun recordToolCalls(calls: List<ProviderToolCall>) {
        for (call in calls) {
            hook.onToolCall(call.name, call.callId, call.id, call.argsString())
        }
    }

    /**
     * 照抄 execute_tool_calls_concurrently：同轮多个工具并发执行，保序返回。 用共享线程池提交，futures 按提交顺序 get，等价 join_all
     * 的保序语义。
     */
    private fun executeToolCallsConcurrently(
        calls: List<ProviderToolCall>
    ): List<ToolExecutionResult> {
        if (calls.isEmpty()) return emptyList()
        val pending =
            calls.map { call ->
                val index = definitions.indexOfFirst { it.name == call.name }
                val timeoutSeconds = timeoutSecondsFor(call, index)
                PendingTool(
                    call,
                    timeoutSeconds,
                    AgentExecutors.shared.submit(Callable { executeToolCall(call) }),
                )
            }
        val futures = pending.map { it.future }
        val cancelFutures = {
            futures.forEach { it.cancel(true) }
            Unit
        }
        val batchToken = toolCancelSlot?.get()
        val batchInterruptId = batchToken?.registerInterrupt(cancelFutures)
        val toolInterruptId = toolCancel?.registerInterrupt(cancelFutures)
        val conversationInterruptId = conversationCancel?.registerInterrupt(cancelFutures)
        val deadlines =
            pending.associate {
                it.future to System.nanoTime() + TimeUnit.SECONDS.toNanos(it.timeoutSeconds)
            }
        try {
            return pending.map { invocation ->
                try {
                    val remaining = deadlines.getValue(invocation.future) - System.nanoTime()
                    val result = invocation.future.get(remaining.coerceAtLeast(0), TimeUnit.NANOSECONDS)
                    if (isCancellationRequested()) cancelled() else result
                } catch (_: CancellationException) {
                    if (isCancellationRequested()) cancelled()
                    else failure("工具调用失败: `${invocation.call.name}` 被执行器取消")
                } catch (_: TimeoutException) {
                    invocation.future.cancel(true)
                    if (isCancellationRequested()) {
                        cancelled()
                    } else {
                        failure(
                            "工具调用失败: `${invocation.call.name}` 超过 ${invocation.timeoutSeconds} 秒未完成"
                        )
                    }
                } catch (error: ExecutionException) {
                    val cause = error.cause ?: error
                    if (isCancellationRequested()) cancelled() else failure("工具调用失败: ${describeThrowable(cause)}")
                }
            }
        } finally {
            batchInterruptId?.let { batchToken.clearInterrupt(it) }
            toolInterruptId?.let { toolCancel?.clearInterrupt(it) }
            conversationInterruptId?.let { conversationCancel?.clearInterrupt(it) }
        }
    }

    private fun recordToolResults(calls: List<ProviderToolCall>, outputs: List<ToolExecutionResult>) {
        for ((call, output) in calls.zip(outputs)) {
            hook.onToolResult(call.name, call.callId, call.id, call.argsString(), output.text, output.status)
        }
    }

    private fun timeoutSecondsFor(call: ProviderToolCall, index: Int): Long {
        val declared = if (index >= 0) tools[index].executionTimeoutSeconds else 120L
        val requested = requestedTimeoutSeconds(call)
        return maxOf(declared, requested).coerceAtLeast(1L)
    }

    /** 工具参数里的 timeout_secs 若更长，外层必须让内部超时先返回。 */
    private fun requestedTimeoutSeconds(call: ProviderToolCall): Long {
        val args = call.arguments.takeIf { it.isJsonObject }?.asJsonObject ?: return 0L
        val value = args.get("timeout_secs") ?: return 0L
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return 0L
        val seconds = value.asLong
        if (seconds <= 0L) return 0L
        return seconds + 10L
    }

    /** 照抄 execute_tool_call：按名找工具，未注册返回错误文本，异常包成错误文本。 */
    private fun failure(text: String) = ToolExecutionResult(JsonNull.INSTANCE, status = ToolExecutionStatus.FAILED, text = text)

    private fun cancelled() = ToolExecutionResult(JsonNull.INSTANCE, status = ToolExecutionStatus.CANCELLED, text = "用户手动取消")

    private fun executeToolCall(call: ProviderToolCall): ToolExecutionResult {
        if (isCancellationRequested()) return cancelled()
        val index = definitions.indexOfFirst { it.name == call.name }
        if (index < 0) return failure("工具调用失败: 模型请求了未注册的工具 `${call.name}`")
        return try {
            val result = tools[index].executeBlocking(call.arguments)
            when {
                isCancellationRequested() || result.status == ToolExecutionStatus.CANCELLED -> cancelled()
                call.name in LIMITED_OUTPUT_TOOLS -> result.copy(text = ToolOutputLimit.truncateToLimit(call.name, result.text))
                else -> result
            }
        } catch (error: Throwable) {
            if (isCancellationRequested() || error is com.lhstack.tools.agent.model.tools.ToolCancelledException) cancelled()
            else failure("工具调用失败: ${describeThrowable(error)}")
        }
    }

    private fun isCancellationRequested(): Boolean =
        toolCancel?.isCancelled() == true ||
            conversationCancel?.isCancelled() == true ||
            toolCancelSlot?.get()?.isCancelled() == true

    private fun emitToolCalls(calls: List<ProviderToolCall>) {
        val sink = eventSink ?: return
        for (call in calls) {
            sink.onToolCall(call)
        }
    }

    private fun emitToolResults(results: List<UserContent>) {
        val sink = eventSink ?: return
        for (result in results) {
            val toolResult = (result as? UserContent.ToolResult)?.toolResult ?: continue
            sink.onToolResult(toolResult)
        }
    }

    private data class PendingTool(
        val call: ProviderToolCall,
        val timeoutSeconds: Long,
        val future: java.util.concurrent.Future<ToolExecutionResult>,
    )

    companion object {
        private val LIMITED_OUTPUT_TOOLS =
            setOf("search_project_text", "find_project_files", "find_project_classes")

        /**
         * 展开异常的 cause 链拼接可读信息。部分库（如 MCP SDK）把真实失败原因包在外层 包装异常里（例如 "Client failed to initialize by
         * explicit API call"），只取顶层 message 会掩盖根因，这里把整条 cause 链串起来暴露给模型和用户。
         */
        private fun describeThrowable(error: Throwable): String {
            val messages = LinkedHashSet<String>()
            var current: Throwable? = error
            while (current != null) {
                val text =
                    current.message?.trim().takeUnless { it.isNullOrBlank() }
                        ?: current.javaClass.simpleName
                messages.add(text)
                current = current.cause.takeIf { it !== current }
            }
            return messages.joinToString(" -> ")
        }

    }
}
