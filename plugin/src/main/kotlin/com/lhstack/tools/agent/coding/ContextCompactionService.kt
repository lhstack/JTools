package com.lhstack.tools.agent.coding

import com.google.gson.JsonObject
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.params.ResolvedModelConfig
import com.lhstack.tools.agent.model.log.ModelLogContext
import com.lhstack.tools.agent.model.params.ModelResolver
import com.lhstack.tools.db.service.AgentService
import com.lhstack.tools.db.service.CatalogService
import com.lhstack.tools.db.service.ChatSessionRecord
import com.lhstack.tools.db.service.ChatSessionService
import com.lhstack.tools.db.service.CodingEnvironmentRecord
import com.lhstack.tools.db.service.CodingEnvironmentService
import com.lhstack.tools.db.service.MessageStoreService
import com.lhstack.tools.db.service.SettingService
import com.lhstack.tools.llm.Message
import com.lhstack.tools.concurrent.AgentExecutors
import com.lhstack.tools.llm.provider.ModelRuntime
import java.util.concurrent.ConcurrentHashMap

/**
 * 对齐 awake-claw compact_context：手动压缩当前会话水位后的事件。
 * 压缩 Agent 来自全局 Setting `coding.compaction_agent_id`，未配置直接失败。
 */
object ContextCompactionService {
    const val SETTING_KEY = "coding.compaction_agent_id"
    private val running = ConcurrentHashMap.newKeySet<Long>()

    fun compactionAgentId(): Long? =
        SettingService.setting(SETTING_KEY)?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.takeIf { it > 0 }

    fun contextStatus(sessionId: Long): JsonObject {
        val session = requireSession(sessionId)
        val status = MessageStoreService.messageContextStatus(sessionId, session.config)
        val environment = CodingEnvironmentService.environmentById(session.codingEnvironmentId)
        val agentId = environment?.let { CodingEnvironmentService.compactionAgentId(it.config) } ?: compactionAgentId()
        status.addProperty("compaction_agent_configured", agentId != null)
        try {
            val preview = preview(session, requireNotNull(environment?.takeIf { it.enabled }) { "编码环境不存在或已停用" })
            val size = preview.measure(previousSummary(session), trimToWindow = agentId == null)
            status.addProperty("estimated_tokens", size.input)
            status.addProperty("history_tokens", size.history)
            status.addProperty("reserved_tokens", size.fixedInput)
            status.addProperty("reserved_output_tokens", size.reservedOutput)
            preview.window?.let { window ->
                status.addProperty("context_window", window)
                status.addProperty("percent", kotlin.math.round(size.input.toDouble() / window * 10000.0) / 100.0)
            }
        } catch (error: Exception) {
            // 无法组装有效请求时不展示假占用，仍允许查看会话或修正配置。
            status.addProperty("estimate_error", error.message ?: error.javaClass.simpleName)
        }
        return status
    }

    private fun requireSession(sessionId: Long): ChatSessionRecord = ChatSessionService.sessionById(sessionId)
        ?: throw IllegalArgumentException("Coding 会话 `$sessionId` 不存在")

    private fun previousSummary(session: ChatSessionRecord): String? =
        session.config.get("coding_compaction_summary")?.takeIf { it.isJsonPrimitive }?.asString

    private class Preview(
        val window: Long?,
        val basePreamble: String,
        val events: List<MessageEventRecord>,
        val estimate: CodingContextEstimate,
    ) {
        fun measure(summary: String?, trimToWindow: Boolean = false, through: Long? = null): CodingContextEstimate.Size {
            val preamble = CompactionTranscriptSupport.appendSummary(basePreamble, summary)
            val retained = if (through == null) events else events.filter { it.id > through }
            return estimate.measure(preamble, estimate.history(retained, preamble, emptyList(), trimToWindow))
        }
    }

    private fun preview(session: ChatSessionRecord, environment: CodingEnvironmentRecord): Preview {
        val model = CodingContextEstimate.resolveModel(session)
        // 使用完整轮次工具集合，仅构建定义，不启动任何工具或网络请求。
        val runtime = CodingRuntimeSupport.assemble(model, environment, session.id, session.cwd, session.promptId,
            turnId = "context-preview")
        return Preview(model.params.contextWindow?.takeIf { it > 0 }, runtime.preamble,
            MessageStoreService.assembledHistoryEvents(session.id), CodingContextEstimate(model, runtime))
    }

    fun compact(sessionId: Long): JsonObject = start(sessionId)

    fun start(sessionId: Long): JsonObject {
        val session = requireSession(sessionId)
        val environment = CodingEnvironmentService.requireEnabled(session.codingEnvironmentId)
        val agentId = CodingEnvironmentService.compactionAgentId(environment.config) ?: compactionAgentId()
            ?: throw IllegalStateException("当前编码环境和全局设置都未配置压缩 Agent")
        require(!MessageStoreService.hasActiveMessageTasks(sessionId)) { "会话正在处理消息，无法压缩" }
        check(running.add(sessionId)) { "当前 Coding 会话正在压缩上下文" }
        try {
            val events = MessageStoreService.codingCompactionEvents(sessionId)
            require(events.isNotEmpty()) { "当前 Coding 会话没有可压缩的消息事件" }
            val previous = previousSummary(session)
            val preview = preview(session, environment)
            val estimatedBefore = preview.measure(previous).input
            val compactionId = MessageStoreService.createContextCompaction(sessionId, agentId, estimatedBefore)
            MessageProcessor.notifySessionUsage(sessionId)
            AgentExecutors.shared.submit {
                runCatching {
                    runCompaction(session.cwd, sessionId, compactionId, agentId, events, preview, previous, estimatedBefore)
                }
                    .onFailure { error ->
                        val noticeId = runCatching {
                            MessageStoreService.failContextCompaction(compactionId, error.message ?: error.toString())
                        }.getOrDefault(0L)
                        if (noticeId > 0) MessageProcessor.notifyMessageEvent(noticeId)
                    }
                running.remove(sessionId)
                MessageProcessor.notifySessionUsage(sessionId)
            }
            return contextStatus(sessionId)
        } catch (error: Throwable) {
            running.remove(sessionId)
            throw error
        }
    }

    private fun runCompaction(
        cwd: String,
        sessionId: Long,
        compactionId: Long,
        agentId: Long,
        events: List<MessageEventRecord>,
        preview: Preview,
        previous: String?,
        estimatedBefore: Long,
    ) {
        val output = executeCompactionAgent(agentId, cwd, compactionId, CompactionTranscriptSupport.prompt(events, previous))
        val summary = CompactionTranscriptSupport.mergeSummary(output.response, previous.orEmpty(), CompactionTranscriptSupport.fileCheckpoint(events))
        val lastEventId = events.last().id
        val estimatedAfter = preview.measure(summary, through = lastEventId).input
        require(estimatedAfter < estimatedBefore) {
            "上下文压缩未减少占用（$estimatedBefore → $estimatedAfter token），保留原摘要和历史"
        }
        val noticeId = MessageStoreService.completeContextCompaction(
            compactionId = compactionId,
            sessionId = sessionId,
            compactedThroughEventId = lastEventId,
            summary = summary,
            estimatedTokensAfter = estimatedAfter,
            modelLogId = output.modelLogId,
            usage = output.usage,
        )
        MessageProcessor.notifyMessageEvent(noticeId)
    }

    internal data class CompactionOutput(val response: String, val modelLogId: Long, val usage: com.google.gson.JsonElement?)

    internal data class CompactionModel(val config: ResolvedModelConfig, val preamble: String)

    internal fun resolveCompactionModel(agentId: Long): CompactionModel {
        val agent = AgentService.agentById(agentId)
            ?: throw IllegalArgumentException("上下文压缩 Agent `$agentId` 不存在")
        require(agent.enabled) { "上下文压缩 Agent `$agentId` 已停用" }
        val providerId = agent.providerId ?: throw IllegalStateException("上下文压缩 Agent `$agentId` 未绑定供应商")
        val modelId = agent.modelId ?: throw IllegalStateException("上下文压缩 Agent `$agentId` 未绑定模型")
        val provider = CatalogService.providerById(providerId)
            ?: throw IllegalStateException("供应商 `$providerId` 不存在")
        val modelEntity = CatalogService.modelById(modelId)
            ?: throw IllegalStateException("模型 `$modelId` 不存在")
        return CompactionModel(ModelResolver.resolveFromStore(provider, modelEntity), agent.extraPrompt.orEmpty())
    }

    private fun executeCompactionAgent(agentId: Long, cwd: String, compactionId: Long, prompt: String): CompactionOutput =
        executeSummary(resolveCompactionModel(agentId), agentId, cwd, compactionId.toString(), prompt, false, null)

    internal fun modelForAutomaticSummary(model: ResolvedModelConfig): ResolvedModelConfig {
        fun withoutTools(params: com.google.gson.JsonElement?) = params?.takeIf { it.isJsonObject }?.asJsonObject?.deepCopy()?.apply {
            listOf("tools", "tool_choice", "parallel_tool_calls", "previous_response_id", "conversation").forEach(::remove)
        }
        return model.copy(params = model.params.copy(
            modelParams = withoutTools(model.params.modelParams),
            additionalParams = withoutTools(model.params.additionalParams),
        ))
    }

    internal fun executeSummary(
        model: CompactionModel,
        agentId: Long,
        cwd: String,
        sourceId: String,
        prompt: String,
        automatic: Boolean,
        cancel: ModelCancel?,
    ): CompactionOutput {
        val result = ModelRuntime.execute(
            model = if (automatic) modelForAutomaticSummary(model.config) else model.config,
            agentMaxTurns = 1,
            preamble = model.preamble,
            promptMessage = Message.user(prompt),
            history = emptyList(),
            tools = emptyList(),
            logContext = ModelLogContext(
                sourceType = "message",
                sourceId = sourceId,
                agentId = agentId,
                messageType = "coding_context_compaction",
                requestSnapshot = JsonObject().apply {
                    addProperty("cwd", cwd)
                    if (automatic) addProperty("trigger", "automatic")
                    else addProperty("compaction_id", sourceId.toLong())
                },
            ),
            environmentId = null,
            streamed = false,
            cancel = cancel,
        )
        val response = result.value.get("response")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        return CompactionOutput(response, result.modelLogId, result.value.get("usage"))
    }
}
