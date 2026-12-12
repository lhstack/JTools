package com.lhstack.tools.agent.coding

import com.lhstack.tools.agent.model.params.ModelParams
import com.lhstack.tools.agent.model.params.ModelResolver
import com.lhstack.tools.agent.model.params.ResolvedModelConfig
import com.lhstack.tools.db.service.CatalogService
import com.lhstack.tools.db.service.ChatSessionRecord
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.provider.ProviderRequestInput
import com.lhstack.tools.llm.provider.RoundContextBudget

/** 对同一个模型和运行时快照估算实际可发送的输入；输出额度不计入输入。 */
internal class CodingContextEstimate(model: ResolvedModelConfig, runtime: CodingRuntimeSupport.AssembledRuntime) {
    val ratio = model.params.executionParams.historyTokenRatio ?: ModelParams.DEFAULT_HISTORY_TOKEN_RATIO
    private val request = ProviderRequestInput(model, ModelParams.additionalParams(model, null), runtime.tools.map { it.definition("") })
    private val window = model.params.contextWindow?.takeIf { it > 0 }

    data class Size(val input: Long, val fixedInput: Long, val reservedOutput: Long) {
        val history: Long get() = input - fixedInput
    }

    fun measure(preamble: String, messages: List<Message>): Size {
        val base = request.body(preamble, emptyList())
        val body = if (messages.isEmpty()) base else request.body(preamble, messages)
        return Size(RoundContextBudget.estimate(body, ratio), RoundContextBudget.estimate(base, ratio),
            RoundContextBudget.outputTokens(body))
    }

    /** 没配置压缩时保留连续的历史尾部，不分割一条工具调用及其结果。 */
    fun history(
        events: List<MessageEventRecord>,
        preamble: String,
        current: List<Message>,
        trimToWindow: Boolean,
    ): List<Message> {
        fun project(from: Int) = MessageHistorySupport.toModelHistory(events.subList(from, events.size))
        val full = project(0)
        val limit = window ?: return full
        if (!trimToWindow || full.isEmpty()) return full
        fun fits(history: List<Message>): Boolean {
            val body = request.body(preamble, history + current)
            return RoundContextBudget.estimate(body, ratio) <= limit - RoundContextBudget.outputTokens(body)
        }
        if (fits(full)) return full
        var low = 1
        var high = events.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (fits(project(middle))) high = middle else low = middle + 1
        }
        return project(low)
    }

    companion object {
        fun resolveModel(session: ChatSessionRecord): ResolvedModelConfig {
            val provider = CatalogService.providerById(session.providerId)
                ?: error("供应商 `${session.providerId}` 不存在")
            val snapshot = CodingSessionSupport.applyReasoningOverride(
                session.modelSnapshot, session.reasoningLevel, session.reasoningConfig, provider.kind,
            )
            return ModelResolver.resolveFromSnapshot(provider, snapshot)
        }
    }
}
