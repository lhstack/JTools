package com.lhstack.tools.agent.coding

import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.http.ModelRequestCancelledException
import com.lhstack.tools.agent.model.params.ModelParams
import com.lhstack.tools.agent.model.params.ResolvedModelConfig
import com.lhstack.tools.db.service.MessageStoreService
import com.lhstack.tools.llm.AssistantContent
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ToolResultContent
import com.lhstack.tools.llm.UserContent
import com.lhstack.tools.llm.provider.RoundCompactionPolicy
import com.lhstack.tools.llm.provider.RoundContextBudget

/** Coding 才有会话水位；供应商只接收本次待发消息与轮前策略。 */
internal class CodingAutoCompaction(
    private val task: PendingMessageTask,
    private val cwd: String,
    private val agentId: Long,
    private val cancel: ModelCancel,
    private val originalSummary: String?,
    private var boundary: Long,
) : RoundCompactionPolicy.Tracking {
    private val model by lazy { ContextCompactionService.resolveCompactionModel(agentId) }
    private var attemptEventId: Long? = null
    private var lastOutput: ContextCompactionService.CompactionOutput? = null

    fun policy(window: Long, ratio: Double, preamble: String, historyCount: Int): RoundCompactionPolicy =
        RoundCompactionPolicy(
            window = window,
            ratio = ratio,
            basePreamble = preamble,
            initialSummary = originalSummary,
            historicalMessageCount = historyCount,
            summarizeHistory = ::summarizeHistory,
            summarizeExchanges = ::summarizeExchanges,
            preamble = { base, history, turn ->
                CompactionTranscriptSupport.appendSummary(base, history) +
                    (turn?.let { "\n\n以下是本轮已完成工作及工具结果的压缩记录。按记录继续，不要重复执行已完成的操作。\n\n$it" } ?: "")
            },
            publish = { history, turn, _, after, _ -> publish(history, turn, after) },
            checkCancelled = ::checkCancelled,
            tracking = this,
        )

    private fun summarizeHistory(): RoundCompactionPolicy.HistoryDigest? {
        val events = MessageStoreService.autoCompactionHistory(task.sessionId, task.turnId)
        if (events.isEmpty()) return null
        val lines = events.mapNotNull(CompactionTranscriptSupport::transcriptLine)
        if (lines.isEmpty()) return null
        val summary = summarize(originalSummary, lines, CompactionTranscriptSupport.fileCheckpoint(events))
        return RoundCompactionPolicy.HistoryDigest(summary, events.last().id)
    }

    private fun summarizeExchanges(previous: String?, exchanges: List<List<Message>>): String {
        val lines = exchanges.map { group ->
            val calls = (group.first() as Message.Assistant).content.filterIsInstance<AssistantContent.ToolCall>()
            val results = group.filterIsInstance<Message.User>().flatMap { it.content }.filterIsInstance<UserContent.ToolResult>()
            buildString {
                (group.first() as Message.Assistant).content.filterIsInstance<AssistantContent.Text>().forEach {
                    appendLine("助手：${excerpt(it.text, 1600)}")
                }
                calls.forEach { entry ->
                    val call = entry.toolCall
                    val result = results.single { (it.toolResult.callId ?: it.toolResult.id) == (call.callId ?: call.id) }.toolResult
                    appendLine("工具 ${call.function.name}(${excerpt(call.function.arguments.toString(), 800)}) [${result.status.value}]")
                    result.content.filterIsInstance<ToolResultContent.Text>().forEach { appendLine(excerpt(it.text, 1600)) }
                }
                if (group.drop(1).filterIsInstance<Message.User>().flatMap { it.content }.any { it !is UserContent.ToolResult }) {
                    appendLine("该批工具返回过额外资源；路径见工具参数与结果，不在摘要请求中发送媒体。")
                }
            }
        }
        val callIds = exchanges.flatMap { group ->
            (group.first() as Message.Assistant).content.filterIsInstance<AssistantContent.ToolCall>()
                .map { it.toolCall.callId ?: it.toolCall.id }
        }.toSet()
        val toolEvents = MessageStoreService.messageEventsForTurn(task.sessionId, task.turnId, true).filter {
            it.parentEventId == null && it.eventType == MessageEventType.TOOL_CALL && it.eventId in callIds
        }
        return summarize(previous, lines, CompactionTranscriptSupport.fileCheckpoint(toolEvents))
    }

    private fun summarize(previous: String?, lines: List<String>, checkpoint: String): String {
        val budget = SummaryBudget.from(ContextCompactionService.modelForAutomaticSummary(model.config), model.preamble)
        var memory = previous.orEmpty()
        var offset = 0
        var passes = 0
        while (offset < lines.size) {
            checkCancelled()
            check(++passes <= MAX_PASSES) { "压缩 Agent 无法在 $MAX_PASSES 次摘要内处理待压缩历史" }
            val chunk = mutableListOf<String>()
            var chars = summaryPrompt(memory, emptyList(), checkpoint).length
            while (offset < lines.size) {
                val next = lines[offset]
                if (!budget.fits(chars + next.length + 1)) break
                chunk.add(next)
                chars += next.length + 1
                offset++
            }
            require(chunk.isNotEmpty()) { "压缩 Agent 上下文不足，无法容纳下一条待摘要记录" }
            val output = ContextCompactionService.executeSummary(
                model, agentId, cwd, task.turnId, summaryPrompt(memory, chunk, checkpoint), automatic = true, cancel = cancel,
            )
            checkCancelled()
            require(output.response.isNotBlank()) { "上下文压缩 Agent 未返回摘要" }
            memory = CompactionTranscriptSupport.mergeAutomaticSummary(output.response, memory, checkpoint)
            lastOutput = output
        }
        return memory
    }

    override fun started(before: Long, forced: Boolean) {
        checkCancelled()
        check(attemptEventId == null) { "自动压缩尚未结束" }
        val eventId = MessageStoreService.startAutoCompaction(task, before, forced)
        attemptEventId = eventId
        lastOutput = null
        MessageProcessor.notifyMessageEvent(eventId)
    }

    override fun notApplied(error: Throwable?) {
        val eventId = attemptEventId ?: return
        val status = when {
            error == null || cancel.isCancelled() || error is ModelRequestCancelledException -> MessageEventStatus.CANCELLED
            else -> MessageEventStatus.FAILED
        }
        val cancelled = status == MessageEventStatus.CANCELLED && error != null
        val title = when {
            error == null -> "自动压缩未应用"
            cancelled -> "自动压缩已取消"
            else -> "自动压缩失败"
        }
        val detail = when {
            error == null -> "没有可用的压缩结果，保留原请求。"
            cancelled -> null
            else -> error.message?.takeIf { it.isNotBlank() } ?: error.toString()
        }
        val updated = MessageStoreService.endAutoCompaction(task, eventId, status, title, detail)
        attemptEventId = null
        if (updated) MessageProcessor.notifyMessageEvent(eventId)
    }

    private fun publish(history: RoundCompactionPolicy.HistoryDigest?, turn: String?, after: Long) {
        val output = checkNotNull(lastOutput)
        val eventId = checkNotNull(attemptEventId)
        MessageStoreService.publishAutoCompaction(
            task, agentId, eventId, boundary, history?.through, history?.text, turn, after,
            output.modelLogId, output.usage, ::checkCancelled,
        )
        attemptEventId = null
        boundary = history?.through ?: boundary
        MessageProcessor.notifyMessageEvent(eventId)
        MessageProcessor.notifySessionUsage(task.sessionId)
    }

    private fun checkCancelled() {
        if (cancel.isCancelled()) throw ModelRequestCancelledException()
    }

    companion object {
        private const val MAX_PASSES = 8

        private fun summaryPrompt(previous: String, lines: List<String>, checkpoint: String): String = buildString {
            append(CompactionTranscriptSupport.COMPACTION_PROMPT)
            append("\n把已有摘要与新增记录合并，不重复、不丢失仍有效的约束和进度。\n\n<conversation>\n")
            if (previous.isNotBlank()) appendLine("已有摘要：\n$previous")
            lines.forEach { appendLine(it) }
            append("</conversation>")
            if (checkpoint.isNotBlank()) append("\n\n$checkpoint")
        }

        private fun excerpt(text: String, limit: Int): String =
            if (text.length <= limit) text else text.take(limit / 2) + "\n…（省略中间内容）…\n" + text.takeLast(limit / 2)
    }

    private data class SummaryBudget(val input: Long, val ratio: Double, val preamble: String) {
        fun fits(chars: Int): Boolean = kotlin.math.ceil(chars * ratio).toLong() +
            MessageEventSupport.estimateHistoryTokens(preamble, ratio) + 64 < input

        companion object {
            fun from(model: ResolvedModelConfig, preamble: String): SummaryBudget {
                val window = requireNotNull(model.params.contextWindow?.takeIf { it > 0 }) { "压缩 Agent 的模型未配置上下文窗口" }
                val params = com.lhstack.tools.llm.LlmJson.mergedModelAndAdditionalParams(
                    model.params.modelParams, ModelParams.additionalParams(model, null),
                )
                val output = RoundContextBudget.outputTokens(params).takeIf { it > 0 }
                    ?: ModelParams.runtimeOutputTokens(model) ?: 0L
                val input = window - output
                require(input > 0) { "压缩 Agent 的模型没有可用输入预算" }
                return SummaryBudget(input - input / 10,
                    model.params.executionParams.historyTokenRatio ?: ModelParams.DEFAULT_HISTORY_TOKEN_RATIO, preamble)
            }
        }
    }
}
