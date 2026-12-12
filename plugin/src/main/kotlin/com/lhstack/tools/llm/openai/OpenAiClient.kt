package com.lhstack.tools.llm.openai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.http.ModelHttpExecutor
import com.lhstack.tools.agent.model.http.ModelHttpStatusException
import com.lhstack.tools.agent.model.http.ModelHttpSupport
import com.lhstack.tools.agent.model.http.ModelHttpTrace
import com.lhstack.tools.agent.model.http.ModelRequestCancelledException
import com.lhstack.tools.agent.model.http.SseParser
import com.lhstack.tools.agent.model.log.FirstTokenTrace
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ProviderRound
import com.lhstack.tools.llm.ProviderToolCall
import com.lhstack.tools.llm.Usage
import com.lhstack.tools.agent.model.params.OpenAiProviderType
import com.lhstack.tools.llm.provider.AppendMessage
import com.lhstack.tools.llm.provider.AppendMessageChannel
import com.lhstack.tools.llm.provider.ClaimedContinuationBatch
import com.lhstack.tools.llm.provider.ModelContinuationPort
import com.lhstack.tools.llm.provider.asContinuationPort
import com.lhstack.tools.llm.provider.ContextLimitExceeded
import com.lhstack.tools.llm.provider.StreamPartialFailure
import com.lhstack.tools.llm.provider.StreamRetryCarry
import com.lhstack.tools.llm.provider.waitBeforeModelRetry
import com.lhstack.tools.llm.provider.ModelStreamSink
import com.lhstack.tools.llm.provider.ToolRuntime
import com.lhstack.tools.llm.provider.toUserMessage

/**
 * OpenAI 客户端。完全照抄 awake-claw openai.rs 的 OpenAiClient。
 *
 * 覆盖 Chat Completions / Responses 两种 API，各支持 stream / 非 stream，
 * 工具回环、重试、SSE 增量、reasoning、usage 全部照抄。
 *
 * 与 awake 差异仅在运行时机制：
 * - reqwest 异步 -> JDK11 HttpClient 阻塞（由 ModelHttpExecutor 承接）。
 * - tokio::select 取消 -> ModelCancel 关流中断。
 * - emit_stream_event 线程局部 writer -> ModelStreamSink 显式回调。
 * 请求构建、字段筛选、解析逻辑与 awake 一一对应。
 */
class OpenAiClientParams(
    val executor: ModelHttpExecutor,
    val apiKey: String,
    val baseUrl: String,
    val openaiProviderType: OpenAiProviderType,
    val customHeaders: Map<String, String> = emptyMap(),
    val httpTrace: ModelHttpTrace?,
    val streamSink: ModelStreamSink = ModelStreamSink.NOOP,
    val eventSink: com.lhstack.tools.llm.provider.ToolEventSink? = null,
    val firstTokenTrace: FirstTokenTrace? = null,
)

class OpenAiClient(private val params: OpenAiClientParams) {

    private val executor = params.executor
    private val apiKey = params.apiKey
    private val baseUrl = params.baseUrl
    private val httpTrace = params.httpTrace
    private val streamSink = params.streamSink

    fun openaiProviderType(): OpenAiProviderType = params.openaiProviderType

    // -------- chat completions --------

    /** 照抄 chat：非流式工具回环。 */
    internal fun chat(
        request: OpenAiChatRequest,
        toolRuntime: ToolRuntime,
        cancel: ModelCancel?,
        appendMessageChannel: AppendMessageChannel,
        continuation: ModelContinuationPort = appendMessageChannel.asContinuationPort(),
    ): ProviderRound {
        val total = ProviderRound()
        var rounds = 0
        val awaitingDelivery = request.initialContinuationBatchId?.let { mutableListOf(it) } ?: mutableListOf()
        while (true) {
            throwIfCancelled(cancel)
            val round = request.sendRound { chatOnce(request, cancel) }
            emitRoundText(round)
            confirmContinuationDelivery(continuation, awaitingDelivery)
            val continued = continueChatToolLoop(request, total, round, rounds, toolRuntime, cancel, continuation, awaitingDelivery)
            if (!continued.continueLoop && !cancel.isCancelledOrFalse() && continueWithPendingAppend(request::appendMessages, total, continuation, awaitingDelivery)) {
                continue
            }
            if (!continued.continueLoop) return total
            rounds = continued.rounds
        }
    }

    /** 照抄 stream：流式工具回环。 */
    internal fun stream(
        request: OpenAiChatRequest,
        toolRuntime: ToolRuntime,
        cancel: ModelCancel?,
        appendMessageChannel: AppendMessageChannel,
        continuation: ModelContinuationPort = appendMessageChannel.asContinuationPort(),
    ): ProviderRound {
        val total = ProviderRound()
        var rounds = 0
        val awaitingDelivery = request.initialContinuationBatchId?.let { mutableListOf(it) } ?: mutableListOf()
        while (true) {
            throwIfCancelled(cancel)
            val round = request.sendRound { chatStream(request, chatUrl(), cancel) }
            confirmContinuationDelivery(continuation, awaitingDelivery)
            val continued = continueChatToolLoop(request, total, round, rounds, toolRuntime, cancel, continuation, awaitingDelivery)
            if (!continued.continueLoop && !cancel.isCancelledOrFalse() && continueWithPendingAppend(request::appendMessages, total, continuation, awaitingDelivery)) {
                continue
            }
            if (!continued.continueLoop) return total
            rounds = continued.rounds
        }
    }

    // -------- responses --------

    /** 照抄 responses：Responses API，按 stream 标志走流式或非流式，工具回环。 */
    internal fun responses(
        request: OpenAiResponsesRequest,
        toolRuntime: ToolRuntime,
        cancel: ModelCancel?,
        appendMessageChannel: AppendMessageChannel,
        continuation: ModelContinuationPort = appendMessageChannel.asContinuationPort(),
    ): ProviderRound {
        val total = ProviderRound()
        var rounds = 0
        val awaitingDelivery = request.initialContinuationBatchId?.let { mutableListOf(it) } ?: mutableListOf()
        while (true) {
            throwIfCancelled(cancel)
            val round = request.sendRound {
                if (request.stream) {
                    responsesStream(request, responsesUrl(), cancel)
                } else {
                    postJsonWithRetries(
                        "/responses",
                        request.body,
                        request.maxRetries,
                        request.retryIntervalMs,
                        "OpenAI Responses API",
                        cancel,
                        OpenAiParser::parseResponse,
                        request.roundBudget != null,
                    )
                }
            }
            if (!request.stream) emitRoundText(round)
            confirmContinuationDelivery(continuation, awaitingDelivery)
            val continued = continueResponsesToolLoop(request, total, round, rounds, toolRuntime, cancel, continuation, awaitingDelivery)
            if (!continued.continueLoop && !cancel.isCancelledOrFalse() && continueWithPendingAppend(request::appendMessages, total, continuation, awaitingDelivery)) {
                continue
            }
            if (!continued.continueLoop) return total
            rounds = continued.rounds
        }
    }

    // -------- list models --------

    /** 照抄 list_models。 */
    fun listModels(): List<JsonElement> {
        val text = try {
            executor.getForText(
                ModelHttpSupport.joinUrl(baseUrl, "/models"),
                mapOf("Authorization" to "Bearer $apiKey"),
                null,
            )
        } catch (e: ModelHttpStatusException) {
            throw IllegalStateException("model API returned ${e.status}: ${e.bodyText}")
        }
        val value = JsonParser.parseString(text)
        val data = value.takeIf { it.isJsonObject }?.asJsonObject?.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw IllegalStateException("OpenAI /models 响应缺少 data 数组")
        return data.mapNotNull { openaiRemoteModel(it) }
    }

    // -------- internal request helpers --------

    private fun chatOnce(request: OpenAiChatRequest, cancel: ModelCancel?): ProviderRound {
        return postJsonWithRetries(
            "/chat/completions",
            request.body,
            request.maxRetries,
            request.retryIntervalMs,
            "OpenAI Chat Completions API",
            cancel,
            OpenAiParser::parseChatResponse,
            request.roundBudget != null,
        )
    }

    /** 照抄 post_json_with_retries：单次失败累计重试信息，超过阈值抛错。取消不重试。 */
    private fun postJsonWithRetries(
        path: String,
        body: JsonObject,
        maxRetries: Int,
        retryIntervalMs: Long,
        apiName: String,
        cancel: ModelCancel?,
        parseResponse: (JsonElement) -> ProviderRound,
        detectOverflow: Boolean,
    ): ProviderRound {
        val url = ModelHttpSupport.joinUrl(baseUrl, path)
        var retryAttempt = 0
        val failures = mutableListOf<String>()
        while (true) {
            try {
                val value = postJsonOnce(url, body, cancel, detectOverflow)
                if (detectOverflow && value.isJsonObject && (value.asJsonObject.has("error") || value.asJsonObject.get("status")?.asString == "failed")) {
                    ContextLimitExceeded.fromEvent(value)?.let { throw it }
                }
                return parseResponse(value)
            } catch (e: ModelRequestCancelledException) {
                throw e
            } catch (e: Throwable) {
                throwIfCancelled(cancel)
                if (e is ContextLimitExceeded) throw e
                retryAttempt += 1
                failures.add("第 $retryAttempt 次重试判定，异常: ${e.message ?: e.toString()}")
                if (retryAttempt <= maxRetries) {
                    httpTrace?.retry()
                    waitBeforeModelRetry(params.eventSink, e, cancel, retryIntervalMs)
                    continue
                }
                throw IllegalStateException("调用 $apiName 失败:\n${failures.joinToString("\n")}")
            }
        }
    }

    /** 照抄 post_json_once：序列化去 null、trace 记录、非成功状态带响应体报错。 */
    private fun postJsonOnce(url: String, body: JsonObject, cancel: ModelCancel?, detectOverflow: Boolean): JsonElement {
        val serialized = ModelHttpSupport.serializedRequestBody(body)
        httpTrace?.request(url, serialized)
        val text = try {
            executor.sendJson(url, authHeaders(), serialized.toString(), cancel)
        } catch (e: ModelHttpStatusException) {
            httpTrace?.error(url, e.status.toString(), "model API returned non-success status", com.google.gson.JsonPrimitive(e.bodyText))
            if (detectOverflow) ContextLimitExceeded.fromHttp(e)?.let { throw it }
            val toolError = OpenAiToolSchemaSupport.rejectedTool(e.bodyText, serialized.asJsonObject.getAsJsonArray("tools"))
            throw IllegalStateException(listOfNotNull(toolError, "model API returned ${e.status}: ${e.bodyText}").joinToString("\n"))
        } catch (e: ModelRequestCancelledException) {
            throw e
        } catch (e: Throwable) {
            httpTrace?.error(url, null, e.message ?: e.toString(), null)
            throw e
        }
        val value = try {
            JsonParser.parseString(text)
        } catch (e: Throwable) {
            httpTrace?.response(url, com.google.gson.JsonPrimitive(text))
            httpTrace?.error(url, null, e.message ?: e.toString(), null)
            throw e
        }
        httpTrace?.response(url, value)
        return value
    }

    private fun authHeaders(): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        headers.putAll(params.customHeaders)
        // 系统鉴权优先，避免自定义头覆盖 Authorization。
        headers["Authorization"] = "Bearer $apiKey"
        return headers
    }

    private fun chatUrl(): String = ModelHttpSupport.joinUrl(baseUrl, "/chat/completions")
    private fun responsesUrl(): String = ModelHttpSupport.joinUrl(baseUrl, "/responses")

    // -------- chat stream --------

    private fun chatStream(
        request: OpenAiChatRequest,
        url: String,
        cancel: ModelCancel?,
    ): ProviderRound {
        var retryAttempt = 0
        var emittedPartial = false
        val failures = mutableListOf<String>()
        while (true) {
            try {
                return chatStreamOnce(url, request.body, cancel, request.roundBudget != null)
            } catch (e: ModelRequestCancelledException) {
                throw e
            } catch (e: StreamPartialFailure) {
                emittedPartial = true
                throwIfCancelled(cancel)
                retryAttempt += 1
                failures.add("第 $retryAttempt 次重试判定，异常: ${e.original.message ?: e.original.toString()}")
                if (retryAttempt <= request.maxRetries) {
                    httpTrace?.retry()
                    waitBeforeModelRetry(params.eventSink, e.original, cancel, request.retryIntervalMs)
                    StreamRetryCarry.appendPartialToRequest(request::appendMessages, e.partial)
                    continue
                }
                throw IllegalStateException("调用 OpenAI Chat Completions stream API 失败:\n${failures.joinToString("\n")}")
            } catch (e: Throwable) {
                throwIfCancelled(cancel)
                if (e is ContextLimitExceeded) throw if (emittedPartial) e.withoutReplay() else e
                retryAttempt += 1
                failures.add("第 $retryAttempt 次重试判定，异常: ${e.message ?: e.toString()}")
                if (retryAttempt <= request.maxRetries) {
                    httpTrace?.retry()
                    waitBeforeModelRetry(params.eventSink, e, cancel, request.retryIntervalMs)
                    continue
                }
                throw IllegalStateException("调用 OpenAI Chat Completions stream API 失败:\n${failures.joinToString("\n")}")
            }
        }
    }

    private fun chatStreamOnce(url: String, body: JsonObject, cancel: ModelCancel?, detectOverflow: Boolean): ProviderRound {
        val responseText = StringBuilder()
        val reasoning = mutableListOf<String>()
        var usage = Usage()
        val calls = sortedMapOf<Int, StreamToolCall>()
        try {
        val parser = openStream(url, body, cancel, detectOverflow)
        parser.use {
            while (true) {
                throwIfCancelled(cancel)
                val event = parser.next() ?: break
                if (event.data == "[DONE]") break
                val value = try {
                    JsonParser.parseString(event.data)
                } catch (e: Throwable) {
                    httpTrace?.error(url, null, e.message ?: e.toString(), null)
                    throw e
                }
                if (detectOverflow && value.isJsonObject) {
                    val eventObject = value.asJsonObject
                    if (eventObject.has("error") || stringField(eventObject, "type") in setOf("error", "response.failed", "response.incomplete")) {
                        ContextLimitExceeded.fromEvent(value)?.let {
                            httpTrace?.error(url, null, it.message.orEmpty(), value)
                            throw it
                        }
                    }
                }
                streamErrorMessage(value)?.let { message ->
                    httpTrace?.error(url, null, message, null)
                    throw IllegalStateException(message)
                }
                val delta = OpenAiParser.primaryChatDelta(value)
                val hadReasoningDelta = delta?.let { OpenAiParser.chatReasoningDelta(it) }.isNullOrEmpty().not()
                if (delta != null) {
                    collectChatDelta(delta, responseText, reasoning, calls)
                }
                if (!hadReasoningDelta) {
                    OpenAiParser.streamReasoningValue(value)?.let { text ->
                        OpenAiParser.appendReasoningDelta(reasoning, text)
                        streamSink.onReasoningDelta(text)
                    }
                }
                value.takeIf { it.isJsonObject }?.asJsonObject?.get("usage")
                    ?.takeIf { !it.isJsonNull }
                    ?.let { usage = OpenAiParser.chatUsage(it) }
            }
        }
        throwIfCancelled(cancel)
        val round = roundFromParts(responseText.toString(), reasoning, calls, usage)
        traceRoundResponse(url, round)
        return round
        } catch (e: ModelRequestCancelledException) {
            throw e
        } catch (e: ContextLimitExceeded) {
            throw if (responseText.isNotEmpty() || reasoning.isNotEmpty() || calls.isNotEmpty()) e.withoutReplay() else e
        } catch (e: com.lhstack.tools.llm.ToolCallParseException) {
            // 完整响应中的非法工具调用不能降级成部分成功或携带到重试上下文。
            throw e
        } catch (e: Throwable) {
            return StreamRetryCarry.throwOrComplete(
                StreamRetryCarry.outcome(
                    e,
                    responseText.toString(),
                    reasoning,
                    completeStreamToolCalls(calls.values),
                    usage,
                ),
            )
        }
    }

    /** 照抄 collect_chat_delta：content / reasoning* / tool_calls 增量聚合并回调。 */
    private fun collectChatDelta(
        delta: JsonObject,
        responseText: StringBuilder,
        reasoning: MutableList<String>,
        calls: MutableMap<Int, StreamToolCall>,
    ) {
        stringField(delta, "content")?.let {
            responseText.append(it)
            streamSink.onResponseDelta(it)
        }
        OpenAiParser.chatReasoningDelta(delta)?.let {
            OpenAiParser.appendReasoningDelta(reasoning, it)
            streamSink.onReasoningDelta(it)
        }
        val toolCalls = delta.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        for (call in toolCalls) {
            if (!call.isJsonObject) continue
            val obj = call.asJsonObject
            val index = obj.get("index")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
            val entry = calls.getOrPut(index) { StreamToolCall() }
            stringField(obj, "id")?.takeIf { it.isNotEmpty() }?.let { entry.id = it }
            val function = obj.get("function")?.takeIf { it.isJsonObject }?.asJsonObject
            function?.let { fn ->
                stringField(fn, "name")?.takeIf { it.isNotEmpty() }?.let { entry.name = it }
                stringField(fn, "arguments")?.let { entry.arguments.append(it) }
            }
        }
    }

    // -------- responses stream --------

    private fun responsesStream(
        request: OpenAiResponsesRequest,
        url: String,
        cancel: ModelCancel?,
    ): ProviderRound {
        var retryAttempt = 0
        var emittedPartial = false
        val failures = mutableListOf<String>()
        while (true) {
            try {
                return responsesStreamOnce(url, request.body, cancel, request.roundBudget != null)
            } catch (e: ModelRequestCancelledException) {
                throw e
            } catch (e: StreamPartialFailure) {
                emittedPartial = true
                throwIfCancelled(cancel)
                retryAttempt += 1
                failures.add("第 $retryAttempt 次重试判定，异常: ${e.original.message ?: e.original.toString()}")
                if (retryAttempt <= request.maxRetries) {
                    httpTrace?.retry()
                    waitBeforeModelRetry(params.eventSink, e.original, cancel, request.retryIntervalMs)
                    StreamRetryCarry.appendPartialToRequest(request::appendMessages, e.partial)
                    continue
                }
                throw IllegalStateException("调用 OpenAI Responses stream API 失败:\n${failures.joinToString("\n")}")
            } catch (e: Throwable) {
                throwIfCancelled(cancel)
                if (e is ContextLimitExceeded) throw if (emittedPartial) e.withoutReplay() else e
                retryAttempt += 1
                failures.add("第 $retryAttempt 次重试判定，异常: ${e.message ?: e.toString()}")
                if (retryAttempt <= request.maxRetries) {
                    httpTrace?.retry()
                    waitBeforeModelRetry(params.eventSink, e, cancel, request.retryIntervalMs)
                    continue
                }
                throw IllegalStateException("调用 OpenAI Responses stream API 失败:\n${failures.joinToString("\n")}")
            }
        }
    }

    private fun responsesStreamOnce(url: String, body: JsonObject, cancel: ModelCancel?, detectOverflow: Boolean): ProviderRound {
        val text = StringBuilder()
        val reasoning = mutableListOf<String>()
        var rawFinal: JsonElement = com.google.gson.JsonNull.INSTANCE
        val outputItems = sortedMapOf<Long, JsonElement>()
        try {
        val parser = openStream(url, body, cancel, detectOverflow)
        parser.use {
            while (true) {
                throwIfCancelled(cancel)
                val event = parser.next() ?: break
                val value = try {
                    JsonParser.parseString(event.data)
                } catch (e: Throwable) {
                    httpTrace?.error(url, null, e.message ?: e.toString(), null)
                    throw e
                }
                if (detectOverflow && value.isJsonObject) {
                    val eventObject = value.asJsonObject
                    if (eventObject.has("error") || stringField(eventObject, "type") in setOf("error", "response.failed", "response.incomplete")) {
                        ContextLimitExceeded.fromEvent(value)?.let {
                            httpTrace?.error(url, null, it.message.orEmpty(), value)
                            throw it
                        }
                    }
                }
                streamErrorMessage(value)?.let { message ->
                    httpTrace?.error(url, null, message, null)
                    throw IllegalStateException(message)
                }
                val obj = value.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                when (stringField(obj, "type") ?: "") {
                    "response.output_text.delta" -> pushTextDelta(text, obj)
                    "response.reasoning_summary_text.delta" -> pushReasoningDelta(reasoning, obj)
                    "response.output_item.done" -> collectDoneOutputItem(obj, outputItems)
                    "response.completed" -> {
                        rawFinal = completedStreamResponse(obj)
                    }
                }
            }
        }
        throwIfCancelled(cancel)
        if (rawFinal.isJsonObject) {
            mergeStreamOutputItems(rawFinal.asJsonObject, outputItems)
            val round = OpenAiParser.parseResponse(rawFinal)
            if (text.isNotEmpty()) round.response = text.toString()
            if (reasoning.isNotEmpty()) {
                round.reasoning.clear()
                round.reasoning.addAll(reasoning)
            }
            traceRoundResponse(url, round)
            return round
        }
        if (outputItems.isNotEmpty()) {
            val wrapper = JsonObject().apply {
                add("output", JsonArray().apply { outputItems.values.forEach { add(it) } })
            }
            val round = OpenAiParser.parseResponse(wrapper)
            if (text.isNotEmpty()) round.response = text.toString()
            if (reasoning.isNotEmpty()) {
                round.reasoning.clear()
                round.reasoning.addAll(reasoning)
            }
            traceRoundResponse(url, round)
            return round
        }
        val round = ProviderRound(response = text.toString())
        round.reasoning.addAll(reasoning)
        traceRoundResponse(url, round)
        return round
        } catch (e: ModelRequestCancelledException) {
            throw e
        } catch (e: ContextLimitExceeded) {
            throw if (text.isNotEmpty() || reasoning.isNotEmpty() || outputItems.isNotEmpty()) e.withoutReplay() else e
        } catch (e: com.lhstack.tools.llm.ToolCallParseException) {
            throw e
        } catch (e: Throwable) {
            val calls = runCatching {
                if (rawFinal.isJsonObject) {
                    mergeStreamOutputItems(rawFinal.asJsonObject, outputItems)
                    OpenAiParser.parseResponse(rawFinal).toolCalls.toList()
                } else if (outputItems.isNotEmpty()) {
                    val wrapper = JsonObject().apply {
                        add("output", JsonArray().apply { outputItems.values.forEach { add(it) } })
                    }
                    OpenAiParser.parseResponse(wrapper).toolCalls.toList()
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())
            return StreamRetryCarry.throwOrComplete(
                StreamRetryCarry.outcome(e, text.toString(), reasoning, calls),
            )
        }
    }

    private fun pushTextDelta(text: StringBuilder, value: JsonObject) {
        stringField(value, "delta")?.let {
            text.append(it)
            streamSink.onResponseDelta(it)
        }
    }

    private fun pushReasoningDelta(reasoning: MutableList<String>, value: JsonObject) {
        OpenAiParser.responseReasoningText(value)?.let {
            OpenAiParser.appendReasoningDelta(reasoning, it)
            streamSink.onReasoningDelta(it)
        }
    }

    /** 照抄 completed_stream_response：只取 status=completed 的 response。 */
    private fun completedStreamResponse(value: JsonObject): JsonElement {
        val response = value.get("response")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return com.google.gson.JsonNull.INSTANCE
        if (stringField(response, "status") != "completed") {
            return com.google.gson.JsonNull.INSTANCE
        }
        return response
    }

    private fun collectDoneOutputItem(value: JsonObject, outputItems: MutableMap<Long, JsonElement>) {
        val item = value.get("item")?.takeIf { it.isJsonObject } ?: return
        val index = value.get("output_index")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
            ?: outputItems.size.toLong()
        outputItems[index] = item
    }

    private fun mergeStreamOutputItems(rawFinal: JsonObject, outputItems: Map<Long, JsonElement>) {
        if (outputItems.isEmpty()) return
        val outputEmpty = rawFinal.get("output")?.takeIf { it.isJsonArray }?.asJsonArray?.size()?.let { it == 0 } ?: true
        if (outputEmpty) {
            rawFinal.add("output", JsonArray().apply { outputItems.values.forEach { add(it) } })
        }
    }

    // -------- stream open + trace --------

    private fun openStream(url: String, body: JsonObject, cancel: ModelCancel?, detectOverflow: Boolean): SseParser {
        val serialized = ModelHttpSupport.serializedRequestBody(body)
        httpTrace?.request(url, serialized)
        return try {
            executor.sendJsonStream(url, authHeaders(), serialized.toString(), cancel, params.firstTokenTrace)
        } catch (e: ModelHttpStatusException) {
            httpTrace?.error(url, e.status.toString(), "model API returned non-success status", com.google.gson.JsonPrimitive(e.bodyText))
            if (detectOverflow) ContextLimitExceeded.fromHttp(e)?.let { throw it }
            val toolError = OpenAiToolSchemaSupport.rejectedTool(e.bodyText, serialized.asJsonObject.getAsJsonArray("tools"))
            throw IllegalStateException(listOfNotNull(toolError, "model API returned ${e.status}: ${e.bodyText}").joinToString("\n"))
        } catch (e: ModelRequestCancelledException) {
            throw e
        } catch (e: Throwable) {
            httpTrace?.error(url, null, e.message ?: e.toString(), null)
            throw e
        }
    }

    private fun throwIfCancelled(cancel: ModelCancel?) {
        if (cancel?.isCancelled() == true) {
            throw ModelRequestCancelledException()
        }
    }

    private fun traceRoundResponse(url: String, round: ProviderRound) {
        val trace = httpTrace ?: return
        trace.response(url, providerRoundResponseBody(round))
    }

    private fun emitRoundText(round: ProviderRound) {
        if (round.response.isNotEmpty()) {
            streamSink.onResponseDelta(round.response)
        }
        round.reasoning.filter { it.isNotBlank() }.joinToString("\n\n").takeIf { it.isNotBlank() }?.let {
            streamSink.onReasoningDelta(it)
        }
    }

    // -------- tool loops --------

    private data class LoopResult(val continueLoop: Boolean, val rounds: Int)

    private fun continueChatToolLoop(
        request: OpenAiChatRequest,
        total: ProviderRound,
        round: ProviderRound,
        rounds: Int,
        toolRuntime: ToolRuntime,
        cancel: ModelCancel?,
        continuation: ModelContinuationPort,
        awaitingDelivery: MutableList<String>,
    ): LoopResult {
        val toolCalls = mergeProviderRound(total, round)
        if (toolCalls.isEmpty()) {
            params.eventSink?.onStreamEvent("model_round_completed", com.google.gson.JsonObject())
            return LoopResult(false, rounds)
        }
        if (cancel.isCancelledOrFalse()) return LoopResult(false, rounds)
        val nextRounds = rounds + 1
        if (nextRounds > request.maxToolRounds) {
            throw IllegalStateException("工具回环超过最大轮次 ${request.maxToolRounds}")
        }
        val toolBatch = toolRuntime.executeToolCalls(toolCalls)
        val claimed = continuation.claimPending()
        val appended = buildList {
            total.providerMessages.lastOrNull()?.let(::add)
            addAll(toolBatch.currentMessages)
            claimed?.let { add(it.message) }
        }
        claimed?.let { emitClaimedEvents(it) }
        request.appendMessages(appended, 1 + toolBatch.currentMessages.size)
        total.providerMessages.addAll(toolBatch.currentMessages)
        total.historyMessages.addAll(toolBatch.historyMessages)
        if (claimed != null) {
            total.providerMessages.add(claimed.message)
            total.historyMessages.add(claimed.historyMessage)
            awaitingDelivery.add(claimed.batchId)
        }
        if (toolBatch.pauseTurn) return LoopResult(false, nextRounds)
        return LoopResult(true, nextRounds)
    }

    private fun continueResponsesToolLoop(
        request: OpenAiResponsesRequest,
        total: ProviderRound,
        round: ProviderRound,
        rounds: Int,
        toolRuntime: ToolRuntime,
        cancel: ModelCancel?,
        continuation: ModelContinuationPort,
        awaitingDelivery: MutableList<String>,
    ): LoopResult {
        val toolCalls = mergeProviderRound(total, round)
        if (toolCalls.isEmpty()) {
            params.eventSink?.onStreamEvent("model_round_completed", com.google.gson.JsonObject())
            return LoopResult(false, rounds)
        }
        if (cancel.isCancelledOrFalse()) return LoopResult(false, rounds)
        val nextRounds = rounds + 1
        if (nextRounds > request.maxToolRounds) {
            throw IllegalStateException("工具回环超过最大轮次 ${request.maxToolRounds}")
        }
        val toolBatch = toolRuntime.executeToolCalls(toolCalls)
        val claimed = continuation.claimPending()
        val appended = buildList {
            total.providerMessages.lastOrNull()?.let(::add)
            addAll(toolBatch.currentMessages)
            claimed?.let { add(it.message) }
        }
        claimed?.let { emitClaimedEvents(it) }
        request.appendMessages(appended, 1 + toolBatch.currentMessages.size)
        total.providerMessages.addAll(toolBatch.currentMessages)
        total.historyMessages.addAll(toolBatch.historyMessages)
        if (claimed != null) {
            total.providerMessages.add(claimed.message)
            total.historyMessages.add(claimed.historyMessage)
            awaitingDelivery.add(claimed.batchId)
        }
        if (toolBatch.pauseTurn) return LoopResult(false, nextRounds)
        return LoopResult(true, nextRounds)
    }

    private fun continueWithPendingAppend(
        appendMessages: (List<Message>) -> Unit,
        total: ProviderRound,
        continuation: ModelContinuationPort,
        awaitingDelivery: MutableList<String>,
    ): Boolean {
        val batch = continuation.claimOrSeal() ?: return false
        emitClaimedEvents(batch)
        appendMessages(listOf(total.providerMessages.last(), batch.message))
        total.providerMessages.add(batch.message)
        total.historyMessages.add(batch.historyMessage)
        awaitingDelivery.add(batch.batchId)
        return true
    }

    private fun emitClaimedEvents(batch: ClaimedContinuationBatch) {
        batch.claimedEvents.forEach { params.eventSink?.onStreamEvent(it.eventType, it.data) }
    }

    private fun confirmContinuationDelivery(continuation: ModelContinuationPort, awaitingDelivery: MutableList<String>) {
        awaitingDelivery.toList().forEach { continuation.markDelivered(it) }
        awaitingDelivery.clear()
    }

    companion object {
        /** 照抄 openai_remote_model。 */
        private fun openaiRemoteModel(item: JsonElement): JsonElement? {
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return null
            return JsonObject().apply {
                addProperty("id", id)
                val displayName = (obj.get("display_name") ?: obj.get("name"))
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                if (displayName != null) addProperty("display_name", displayName) else add("display_name", com.google.gson.JsonNull.INSTANCE)
                obj.get("object")?.takeIf { it.isJsonPrimitive }?.let { add("object", it) }
                obj.get("created")?.takeIf { it.isJsonPrimitive }?.let { add("created", it) }
                obj.get("owned_by")?.takeIf { it.isJsonPrimitive }?.let { add("owned_by", it) }
            }
        }

        /** 照抄 merge_provider_round：累计 response/reasoning/usage/tool_calls/messages，返回本轮 tool_calls。 */
        private fun mergeProviderRound(total: ProviderRound, round: ProviderRound): List<ProviderToolCall> {
            appendRoundResponse(total, round.response)
            total.reasoning.addAll(round.reasoning)
            total.usage.add(round.usage)
            total.toolCalls.addAll(round.toolCalls)
            total.historyMessages.addAll(round.providerMessages)
            total.providerMessages.addAll(round.providerMessages)
            total.appendMessages.addAll(round.appendMessages)
            return round.toolCalls.toList()
        }

        private fun appendRoundResponse(total: ProviderRound, response: String) {
            val normalized = response.trim()
            if (normalized.isEmpty()) return
            total.response += normalized
        }

        private fun toolResultMessage(results: List<com.lhstack.tools.llm.UserContent>): Message {
            if (results.isEmpty()) {
                throw IllegalStateException("OneOrMany requires at least one item")
            }
            return Message.User(results)
        }

        /** 照抄 round_from_parts：流式片段拼装成 ProviderRound。 */
        private fun roundFromParts(
            text: String,
            reasoning: List<String>,
            calls: Map<Int, StreamToolCall>,
            usage: Usage,
        ): ProviderRound {
            val providerCalls = calls.values.map { call ->
                com.lhstack.tools.llm.LlmJson.toolCall(
                    id = call.id,
                    callId = call.id,
                    name = call.name,
                    raw = call.arguments.toString(),
                )
            }
            val round = ProviderRound(response = text)
            round.reasoning.addAll(reasoning)
            round.toolCalls.addAll(providerCalls)
            round.providerMessages.add(OpenAiParser.assistantMessage(text, providerCalls))
            round.usage.add(usage)
            return round
        }

        private fun completeStreamToolCalls(calls: Collection<StreamToolCall>): List<ProviderToolCall> =
            calls.mapNotNull { StreamRetryCarry.completeToolCall(it.id, it.name, it.arguments.toString()) }

        /** 照抄 stream_error_message。 */
        private fun streamErrorMessage(value: JsonElement): String? {
            val obj = value.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val error = obj.get("error")?.takeIf { !it.isJsonNull }
                ?: (if (stringField(obj, "type") == "error") obj else null)
                ?: return null
            if (!error.isJsonObject) return error.toString()
            val errorObj = error.asJsonObject
            val message = errorObj.get("message")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (message != null) {
                val errorType = errorObj.get("type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                return if (!errorType.isNullOrEmpty()) "$errorType: $message" else message
            }
            return error.toString()
        }

        private fun providerRoundResponseBody(round: ProviderRound): JsonObject {
            return JsonObject().apply {
                addProperty("response", round.response)
                add("reasoning", JsonArray().apply { round.reasoning.forEach { add(it) } })
                add("tool_calls", JsonArray().apply {
                    round.toolCalls.forEach { call ->
                        add(JsonObject().apply {
                            addProperty("tool_name", call.name)
                            call.callId?.let { addProperty("tool_call_id", it) }
                            addProperty("internal_call_id", call.id)
                            add("args", call.arguments)
                        })
                    }
                })
                add("usage", round.usage.toJson())
            }
        }

        private fun stringField(obj: JsonObject, key: String): String? {
            val value = obj.get(key) ?: return null
            return if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
        }
    }
}

/** 流式工具调用累积块，对齐 awake 的 StreamToolCall。 */
private class StreamToolCall(
    var id: String = "",
    var name: String = "",
    val arguments: StringBuilder = StringBuilder(),
)


private fun ModelCancel?.isCancelledOrFalse(): Boolean = this?.isCancelled() == true
