package com.lhstack.tools.llm.provider

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lhstack.tools.agent.model.http.ModelHttpStatusException
import com.lhstack.tools.llm.AssistantContent
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.UserContent
import kotlin.math.ceil

/** 只修改待发请求，不修改工具循环、消息记录或追加消息送达状态。 */
class RoundCompactionPolicy(
    val window: Long,
    val ratio: Double,
    val basePreamble: String,
    val initialSummary: String?,
    val historicalMessageCount: Int,
    val summarizeHistory: () -> HistoryDigest?,
    val summarizeExchanges: (String?, List<List<Message>>) -> String,
    val preamble: (String, String?, String?) -> String,
    val publish: (HistoryDigest?, String?, Long, Long, Boolean) -> Unit,
    val checkCancelled: () -> Unit,
    val tracking: Tracking? = null,
) {
    interface Tracking {
        fun started(before: Long, forced: Boolean)
        fun notApplied(error: Throwable?)
    }

    data class HistoryDigest(val text: String, val through: Long)
}

internal class RoundContextBudget(private val policy: RoundCompactionPolicy, messages: List<Message>) {
    private var history = messages.take(policy.historicalMessageCount)
    private var summary = policy.initialSummary
    private var taskSummary: String? = null
    private var current = messages.drop(policy.historicalMessageCount).map { Batch(listOf(it), false) }
    private var historyExhausted = false

    private data class Batch(val messages: List<Message>, val exchange: Boolean)
    data class Input(val preamble: String, val messages: List<Message>)

    fun append(messages: List<Message>, exchangeSize: Int) {
        val exchange = messages.take(exchangeSize)
        if (exchange.isNotEmpty()) current += Batch(exchange, isClosedExchange(exchange))
        current += messages.drop(exchangeSize).map { Batch(listOf(it), false) }
    }

    fun <T> send(
        body: () -> JsonObject,
        withInput: (Input) -> JsonObject,
        install: (JsonObject) -> Unit,
        send: () -> T,
    ): T {
        prepare(body(), withInput, install, forced = false)
        return try {
            send()
        } catch (error: ContextLimitExceeded) {
            if (!error.canReplay || !prepare(body(), withInput, install, forced = true)) throw error
            send()
        }
    }

    private fun prepare(
        body: JsonObject,
        withInput: (Input) -> JsonObject,
        install: (JsonObject) -> Unit,
        forced: Boolean,
    ): Boolean {
        policy.checkCancelled()
        val budget = policy.window - outputTokens(body)
        require(budget > 0) { "模型输出 token 保留已占满 Coding 上下文窗口" }
        val before = estimate(body, policy.ratio)
        val softLimit = budget - budget / 10
        if (!forced && before < softLimit) return false
        var started = false
        val applied = try {
            compact(body, withInput, install, forced, before, budget, softLimit) {
                if (!started) {
                    policy.tracking?.started(before, forced)
                    started = true
                }
            }
        } catch (error: Throwable) {
            if (started) {
                try {
                    policy.tracking?.notApplied(error)
                } catch (trackingError: Throwable) {
                    if (trackingError !== error) error.addSuppressed(trackingError)
                }
            }
            throw error
        }
        if (!applied && started) policy.tracking?.notApplied(null)
        return applied
    }

    private fun compact(
        body: JsonObject,
        withInput: (Input) -> JsonObject,
        install: (JsonObject) -> Unit,
        forced: Boolean,
        before: Long,
        budget: Long,
        softLimit: Long,
        onSummarize: () -> Unit,
    ): Boolean {
        var retainedHistory = history
        var retainedCurrent = current
        var nextTaskSummary = taskSummary
        var candidate = body
        var estimated = before
        fun rebuild(historySummary: String?) {
            candidate = withInput(Input(
                policy.preamble(policy.basePreamble, historySummary, nextTaskSummary),
                retainedHistory + retainedCurrent.flatMap { it.messages },
            ))
            estimated = estimate(candidate, policy.ratio)
        }

        val digest = if (!historyExhausted && history.isNotEmpty()) {
            onSummarize()
            policy.summarizeHistory()
        } else null
        historyExhausted = true
        if (digest != null) {
            retainedHistory = emptyList()
            rebuild(digest.text)
        }
        val olderExchanges = current.filter { it.exchange }.dropLast(1)
        if (olderExchanges.isNotEmpty() && (estimated >= softLimit || forced && estimated >= before)) {
            retainedCurrent = current.filter { batch -> olderExchanges.none { it === batch } }
            // 不调用摘要模型来尝试一个连必保内容都放不下的请求。
            val previousTaskSummary = nextTaskSummary
            nextTaskSummary = null
            rebuild(digest?.text ?: summary)
            require(estimated < budget) { overflow(estimated, budget) }
            onSummarize()
            nextTaskSummary = policy.summarizeExchanges(previousTaskSummary, olderExchanges.map { it.messages })
            rebuild(digest?.text ?: summary)
        }
        if (estimated >= before) {
            require(before <= budget) { overflow(before, budget) }
            return false
        }
        require(estimated <= budget) { overflow(estimated, budget) }
        policy.checkCancelled()
        policy.publish(digest, nextTaskSummary.takeIf { it != taskSummary }, before, estimated, forced)
        install(candidate)
        history = retainedHistory
        current = retainedCurrent
        summary = digest?.text ?: summary
        taskSummary = nextTaskSummary
        return true
    }

    private fun overflow(estimated: Long, budget: Long) =
        "当前 Coding 请求超过上下文预算（预计输入 $estimated / 可用 $budget token）；无法在保留本轮用户输入和最新工具结果的情况下继续"

    companion object {
        private fun isClosedExchange(messages: List<Message>): Boolean {
            val calls = (messages.firstOrNull() as? Message.Assistant)?.content.orEmpty()
                .filterIsInstance<AssistantContent.ToolCall>().map { it.toolCall.callId ?: it.toolCall.id }
            val results = messages.filterIsInstance<Message.User>().flatMap { it.content }
                .filterIsInstance<UserContent.ToolResult>().map { it.toolResult.callId ?: it.toolResult.id }
            return calls.isNotEmpty() && calls.toSet().size == calls.size && calls.sorted() == results.sorted()
        }

        fun outputTokens(body: JsonObject): Long = sequenceOf("max_output_tokens", "max_completion_tokens", "max_tokens")
            .mapNotNull { body.get(it)?.takeIf(JsonElement::isJsonPrimitive)?.asString?.toLongOrNull() }
            .firstOrNull { it > 0 } ?: 0L

        fun estimate(body: JsonObject, ratio: Double): Long =
            listOf("messages", "input", "system", "instructions", "tools", "tool_choice", "response_format", "text")
                .sumOf { field -> body.get(field)?.let { estimateElement(it, ratio) } ?: 0L }

        private fun estimateElement(value: JsonElement, ratio: Double): Long = when {
            value.isJsonArray -> value.asJsonArray.sumOf { estimateElement(it, ratio) + 4 }
            value.isJsonObject -> {
                val obj = value.asJsonObject
                val kind = obj.string("type")
                when (kind) {
                    "image", "image_url", "input_image" -> 1024L
                    "input_audio", "audio", "video", "input_video", "document", "input_file", "file" -> 4096L
                    else -> obj.entrySet().sumOf { (key, child) ->
                        // 签名和加密推理不是普通自然语言，以固定开销估算。
                        if (key in OPAQUE_FIELDS && child.isJsonPrimitive) 32L
                        else ceil((key.length + 3) * ratio).toLong() + estimateElement(child, ratio)
                    }
                }
            }
            value.isJsonPrimitive && value.asJsonPrimitive.isString -> ceil(value.asString.length * ratio).toLong()
            else -> ceil(value.toString().length * ratio).toLong()
        }

        private val OPAQUE_FIELDS = setOf("encrypted_content", "signature")
    }
}

internal class ContextLimitExceeded(message: String, val canReplay: Boolean = true) : IllegalStateException(message) {
    fun withoutReplay() = ContextLimitExceeded(message.orEmpty(), canReplay = false)

    companion object {
        fun fromHttp(error: ModelHttpStatusException): ContextLimitExceeded? =
            if (error.status in setOf(400, 413, 422)) {
                val value = runCatching { JsonParser.parseString(error.bodyText) }.getOrNull()
                if (value?.isJsonObject == true) fromEvent(value) else fromMessage(error.bodyText)
            } else null

        fun fromEvent(value: JsonElement?): ContextLimitExceeded? {
            val root = value?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val response = root.get("response")?.takeIf { it.isJsonObject }?.asJsonObject
            val error = (root.get("error") ?: response?.get("error"))?.takeIf { it.isJsonObject }?.asJsonObject ?: root
            val message = error.string("message").orEmpty()
            return if (error.string("code") in codes || error.string("type") in codes) {
                ContextLimitExceeded(message.ifBlank { "模型服务端拒绝请求：上下文长度超限" })
            } else fromMessage(message)
        }

        private val codes = setOf("context_length_exceeded", "context_window_exceeded", "max_context_length_exceeded")
        private fun fromMessage(message: String): ContextLimitExceeded? {
            val text = message.lowercase()
            return if ("maximum context length" in text || "context window exceeded" in text ||
                ("prompt is too long" in text && "token" in text)
            ) ContextLimitExceeded(message) else null
        }
    }
}

private fun JsonObject.string(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
