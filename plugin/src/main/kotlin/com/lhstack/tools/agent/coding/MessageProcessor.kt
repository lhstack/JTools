package com.lhstack.tools.agent.coding

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.http.ModelRequestCancelledException
import com.lhstack.tools.agent.model.log.ModelLogContext
import com.lhstack.tools.agent.model.log.FirstTokenTrace
import com.lhstack.tools.agent.model.params.ModelResolver
import com.lhstack.tools.concurrent.AgentExecutors
import com.lhstack.tools.db.service.CatalogService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.lhstack.tools.db.service.ChatSessionRecord
import com.lhstack.tools.db.service.ChatSessionService
import com.lhstack.tools.db.service.CodingEnvironmentService
import com.lhstack.tools.db.service.MessageStoreService
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.provider.ModelRuntime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

enum class MessageTaskCancelTarget { TOOL_BATCH, MODEL, RUNTIME }

private data class ActiveMessageTask(
    val sessionId: Long,
    val turnId: String,
    val model: ModelCancel,
    val toolSlot: java.util.concurrent.atomic.AtomicReference<ModelCancel>,
    val modelCancelRequested: AtomicBoolean,
)

/**
 * 对齐 awake-claw MessageProcessor 的 coding 路径。
 * 单会话串行，processing 任务启动时 resume，claimed 追加先释放。
 */
object MessageProcessor {
    private val listeners = CopyOnWriteArrayList<(JsonObject) -> Unit>()
    private val activeTasks = ConcurrentHashMap<Long, ActiveMessageTask>()
    private val scheduledTasks = ConcurrentHashMap.newKeySet<Long>()
    private val started = AtomicBoolean(false)

    fun addListener(listener: (JsonObject) -> Unit) {
        listeners += listener
    }

    fun notifySessionUsage(sessionId: Long) {
        broadcast(JsonObject().apply {
            addProperty("type", "session_usage")
            addProperty("session_id", sessionId)
        })
    }

    fun notifyMessageEvent(eventId: Long) {
        if (eventId <= 0) return
        val event = MessageStoreService.messageEvent(eventId, true)?.toBrowserJson() ?: return
        event.addProperty("type", "message_event")
        broadcast(event)
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        recover()
    }

    fun recover() {
        MessageStoreService.recoverMessageTasks()
        scan()
    }

    fun triggerScan() = scan()

    fun workspaceOpened() {
        if (started.get()) AgentExecutors.shared.execute { scan() }
    }

    fun enqueue(
        sessionId: Long,
        content: String,
        attachments: List<Long> = emptyList(),
        promptId: Long? = null,
    ): com.google.gson.JsonObject {
        val session = ChatSessionService.sessionById(sessionId)
            ?: throw IllegalArgumentException("消息会话 `$sessionId` 不存在")
        require(MessageStoreService.runningContextCompactionId(sessionId) == null) {
            "上下文正在压缩，请等待压缩结果"
        }
        val created = MessageStoreService.createMessageTask(
            sessionId = sessionId,
            turnId = java.util.UUID.randomUUID().toString(),
            content = content,
            attachments = attachments,
            executionConfig = messageTaskConfig(session, promptId),
        )
        val task = MessageStoreService.sessionTasks(sessionId).first { it.id == created.taskId }
        val json = MessageStoreService.sessionTaskJson(task).apply { addProperty("type", "message_task") }
        broadcast(json.deepCopy())
        scan()
        return json
    }

    internal fun enqueueAgentRunDelivery(logId: Long, sessionId: Long, runId: String, content: String) {
        val session = ChatSessionService.sessionById(sessionId)
            ?: throw IllegalArgumentException("消息会话 `$sessionId` 不存在")
        val created = MessageStoreService.enqueueAgentRunDelivery(logId, sessionId, runId, content, messageTaskConfig(session))
            ?: return
        MessageStoreService.sessionTasks(sessionId).firstOrNull { it.id == created.taskId }?.let { task ->
            broadcast(MessageStoreService.sessionTaskJson(task).apply { addProperty("type", "message_task") })
        }
        scan()
    }

    private fun messageTaskConfig(session: ChatSessionRecord, promptId: Long? = null): JsonObject = JsonObject().apply {
        addProperty("agent_id", session.agentId)
        addProperty("cwd", session.cwd)
        (promptId ?: session.promptId)?.let { addProperty("prompt_id", it) }
    }

    data class AppendDelivery(
        val delivery: String,
        val turnId: String,
        val taskId: Long? = null,
        val appendId: Long? = null,
    )

    fun enqueueAppend(sessionId: Long, turnId: String, content: String, attachments: List<Long> = emptyList()): AppendDelivery {
        require(MessageStoreService.runningContextCompactionId(sessionId) == null) {
            "上下文正在压缩，请等待压缩结果"
        }
        val processingTurn = MessageStoreService.processingTurnId(sessionId)
        if (processingTurn == turnId) {
            val id = MessageStoreService.enqueueAppendItem(sessionId, turnId, content, attachments)
            broadcast(JsonObject().apply {
                addProperty("type", "message_task")
                addProperty("session_id", sessionId)
                addProperty("turn_id", turnId)
                addProperty("status", "append_queued")
            })
            return AppendDelivery(delivery = "append", turnId = turnId, appendId = id)
        }
        val created = enqueue(sessionId, content, attachments)
        return AppendDelivery(
            delivery = "task",
            turnId = created.get("turn_id").asString,
            taskId = created.get("id").asLong,
        )
    }

    fun cancelPending(sessionId: Long, taskId: Long): Boolean {
        val deleted = MessageStoreService.cancelPendingTask(sessionId, taskId)
        if (deleted) {
            broadcast(JsonObject().apply {
                addProperty("type", "message_task")
                addProperty("id", taskId)
                addProperty("session_id", sessionId)
                addProperty("status", "cancelled")
                addProperty("deleted", true)
            })
        }
        return deleted
    }

    fun updatePending(sessionId: Long, taskId: Long, content: String, attachments: List<Long> = emptyList()): Boolean {
        val updated = MessageStoreService.updatePendingTask(sessionId, taskId, content, attachments)
        if (updated) {
            broadcast(JsonObject().apply {
                addProperty("type", "message_task")
                addProperty("id", taskId)
                addProperty("session_id", sessionId)
                addProperty("status", "pending")
                addProperty("content", content)
            })
        }
        return updated
    }

    fun answerQuestions(sessionId: Long, turnId: String, answers: List<MessageStoreService.QuestionAnswer>) {
        val created = MessageStoreService.answerQuestions(sessionId, turnId, answers)
        answers.forEach { notifyMessageEvent(it.eventId) }
        notifyQueuedTask(sessionId, created.taskId)
        triggerScan()
    }

    internal fun notifyQueuedTask(sessionId: Long, taskId: Long) {
        val task = MessageStoreService.sessionTasks(sessionId).firstOrNull { it.id == taskId } ?: return
        broadcast(MessageStoreService.sessionTaskJson(task).apply { addProperty("type", "message_task") })
    }

    fun cancelBackground(sessionId: Long, eventId: Long): Boolean = CodingBackgroundTasks.cancel(sessionId, eventId)

    fun clearSession(sessionId: Long) {
        CodingBackgroundTasks.invalidate(sessionId) { MessageStoreService.clearSession(sessionId) }
        activeTasks.values.filter { it.sessionId == sessionId }.forEach(::stopActiveTurn)
    }

    fun deleteDiagnosticEvent(sessionId: Long, eventId: Long): Boolean {
        if (!MessageStoreService.deleteDiagnosticEvent(sessionId, eventId)) return false
        broadcast(JsonObject().apply {
            addProperty("type", "message_event_deleted")
            addProperty("session_id", sessionId)
            addProperty("id", eventId)
        })
        return true
    }

    fun deleteTurn(sessionId: Long, turnId: String): Boolean {
        var deleted = false
        CodingBackgroundTasks.invalidate(sessionId, turnId) { deleted = MessageStoreService.deleteMessageTurn(sessionId, turnId) }
        activeTasks.values.firstOrNull { it.sessionId == sessionId && it.turnId == turnId }?.let(::stopActiveTurn)
        if (deleted) {
            broadcast(JsonObject().apply {
                addProperty("type", "message_task")
                addProperty("session_id", sessionId)
                addProperty("turn_id", turnId)
                addProperty("deleted", true)
            })
        }
        return deleted
    }

    private fun stopActiveTurn(active: ActiveMessageTask) {
        active.modelCancelRequested.set(true)
        active.model.cancel()
        active.toolSlot.get()?.cancel()
    }

    fun cancelActiveTaskForSession(sessionId: Long): MessageTaskCancelTarget? {
        val questions = MessageStoreService.cancelQuestions(sessionId)
        questions.forEach(::notifyMessageEvent)
        val background = CodingBackgroundTasks.cancelForSession(sessionId)
        val active = activeTasks.values.firstOrNull { it.sessionId == sessionId }
        if (active != null) {
            stopActiveTurn(active)
            MessageStoreService.cancelQuestions(sessionId).forEach(::notifyMessageEvent)
            CodingBackgroundTasks.cancelForSession(sessionId)
        }
        if (questions.isNotEmpty()) triggerScan()
        return when {
            active != null -> MessageTaskCancelTarget.MODEL
            questions.isNotEmpty() || background -> MessageTaskCancelTarget.RUNTIME
            else -> null
        }
    }

    fun cancelActiveTask(sessionId: Long, taskId: Long): MessageTaskCancelTarget? {
        val active = activeTasks[taskId] ?: return null
        if (active.sessionId != sessionId) return null
        val tool = active.toolSlot.get()
        if (tool != null) {
            tool.cancel()
            return MessageTaskCancelTarget.TOOL_BATCH
        }
        active.modelCancelRequested.set(true)
        active.model.cancel()
        return MessageTaskCancelTarget.MODEL
    }

    private fun scan() {
        val workspaces = ProjectManager.getInstance().openProjects.asSequence()
            .filterNot { it.isDisposed }
            .mapNotNull { it.basePath }
            .map(CodingSessionSupport::canonicalizePath)
            .toSet()
        MessageStoreService.pendingMessageTasks(5, workspaces).forEach { task ->
            if (!scheduledTasks.add(task.id)) return@forEach
            AgentExecutors.shared.execute {
                try {
                    processTask(task)
                } catch (error: Throwable) {
                    if (isCancelError(error)) handleTaskCancellation(task) else handleTaskFailure(task, error)
                } finally {
                    scheduledTasks.remove(task.id)
                    scan()
                }
            }
        }
    }

    private fun processTask(task: PendingMessageTask) {
        val session = ChatSessionService.sessionById(task.sessionId) ?: return
        // 项目可能在任务被选中后关闭；未领取任务仍留在原队列等待重新打开。
        val project = CodingRuntimeSupport.projectForWorkspace(session.cwd)?.takeUnless { it.isDisposed } ?: return
        val active = ActiveMessageTask(
            sessionId = task.sessionId,
            turnId = task.turnId,
            model = ModelCancel(),
            toolSlot = java.util.concurrent.atomic.AtomicReference(null),
            modelCancelRequested = AtomicBoolean(false),
        )
        activeTasks[task.id] = active
        try {
            processCodingTask(task, active, session, project)
            if (active.modelCancelRequested.get()) {
                MessageStoreService.cancelQuestions(task.sessionId, task.turnId).forEach(::notifyMessageEvent)
                if (!finishTaskIfProcessing(task, MessageTaskStatus.CANCELLED, "模型回复已取消")) {
                    broadcastTerminalTask(task)
                    return
                }
                val recorder = UnifiedMessageEventRecorder(task.sessionId, broadcaster = ::broadcast)
                recorder.recordCancellation(task.turnId)
                broadcastTask(task, MessageTaskStatus.CANCELLED)
                return
            }
            if (discardTurnWithoutModelOutput(task)) return
        } finally {
            activeTasks.remove(task.id)
        }
    }

    private fun processCodingTask(task: PendingMessageTask, active: ActiveMessageTask, session: ChatSessionRecord, ideProject: Project) {
        if (task.resumed) {
            broadcastTask(task, MessageTaskStatus.PROCESSING)
        } else {
            val claimed = MessageStoreService.claimMessageTask(task.id)
            if (!claimed) {
                return // 任务可能已删除，或被同会话任务/压缩/提问暂时阻塞。
            }
            broadcastTask(task, MessageTaskStatus.PROCESSING)
            broadcastClaimedUserEvent(task)
        }
        val firstTokenTrace = FirstTokenTrace(task.sessionId, task.id, task.turnId)
        firstTokenTrace.mark("task_started")
        val model = CodingContextEstimate.resolveModel(session)
        val environment = CodingEnvironmentService.requireEnabled(session.codingEnvironmentId)
        val attachments = MessageStoreService.listAttachmentsByIds(task.sessionId, task.attachments)
        require(attachments.size == task.attachments.size) { "Coding 消息包含无效附件" }
        val previousSummary = session.config.get("coding_compaction_summary")?.takeIf { it.isJsonPrimitive }?.asString
        val contextWindow = model.params.contextWindow?.takeIf { it > 0 }
        val compactionAgent = contextWindow?.let {
            CodingEnvironmentService.compactionAgentId(environment.config) ?: ContextCompactionService.compactionAgentId()
        }
        val historyEvents = MessageStoreService.assembledHistoryEvents(task.sessionId, task.turnId)
        firstTokenTrace.mark("history_loaded")
        val promptMessage = when {
            task.resumed -> Message.user(MessageEventSupport.RESUMED_PROMPT)
            task.executionConfig.has("_background_result") -> Message.user(CodingRuntimeDelivery.text(task.executionConfig.getAsJsonObject("_background_result")))
            task.executionConfig.has("_question_answers") -> Message.user(CodingRuntimeDelivery.questionBatchText(task.executionConfig.getAsJsonArray("_question_answers")))
            task.executionConfig.has("_question_id") -> Message.user(CodingRuntimeDelivery.questionText(JsonObject().apply {
                add("question_id", task.executionConfig.get("_question_id"))
                add("question_outcome", task.executionConfig.get("_question_outcome"))
                add("question", task.executionConfig.get("_question_text"))
                addProperty("content", task.content)
            }))
            else -> CodingAttachmentPrompt.currentUserMessage(
                content = task.content,
                attachments = attachments,
                modalities = model.params.modalities,
            )
        }
        val promptId = task.executionConfig.get("prompt_id")?.takeIf { it.isJsonPrimitive }?.asLong ?: session.promptId
        firstTokenTrace.mark("runtime_binding_resolved")
        val runtime = CodingRuntimeSupport.assemble(
            model = model,
            environment = environment,
            sessionId = task.sessionId,
            cwd = session.cwd,
            promptId = promptId,
            cancel = ModelCancel(active.toolSlot),
            project = ideProject,
            turnId = task.turnId,
            toolCancelSlot = active.toolSlot,
            broadcaster = ::broadcast,
        )
        firstTokenTrace.mark("runtime_assembled")
        val preamble = CompactionTranscriptSupport.appendSummary(runtime.preamble, previousSummary)
        val resumedMessages = if (task.resumed) {
            val events = MessageStoreService.messageEventsForTurn(task.sessionId, task.turnId, true)
            // 当前轮恢复内容是本轮消息，不能误当成历史从重建请求中移除。
            MessageHistorySupport.toModelHistory(events, task.turnId, includeCurrentTurn = true) +
                ResourceReplaySupport.restore(events, runtime.tools)
        } else emptyList()
        val contextEstimate = CodingContextEstimate(model, runtime)
        val history = contextEstimate.history(historyEvents, preamble, resumedMessages + promptMessage,
            trimToWindow = compactionAgent == null)
        val roundCompaction = if (compactionAgent != null) {
            CodingAutoCompaction(
                task, session.cwd, compactionAgent, active.model, previousSummary,
                session.config.get("coding_compacted_through_event_id")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
            ).policy(contextWindow, contextEstimate.ratio, runtime.preamble, history.size)
        } else null
        val recorder = UnifiedMessageEventRecorder(
            sessionId = task.sessionId,
            broadcaster = ::broadcast,
            firstTokenTrace = firstTokenTrace,
        )
        val continuation = MessageAppendContinuation(task.sessionId, task.turnId, model.params.modalities)
        firstTokenTrace.mark("model_request_started")
        val result = ModelRuntime.execute(
            model = model,
            agentMaxTurns = model.params.executionParams.maxToolCallRounds,
            preamble = preamble,
            promptMessage = promptMessage,
            history = history + resumedMessages,
            tools = runtime.tools,
            logContext = ModelLogContext(
                sourceType = "message",
                sourceId = task.turnId,
                agentId = session.agentId.takeIf { it > 0 },
                messageType = "coding_message_turn",
                requestSnapshot = task.executionConfig,
            ),
            environmentId = null,
            streamed = model.stream,
            eventSink = recorder.streamSink(task.turnId),
            cancel = active.model,
            toolCancel = ModelCancel(active.toolSlot),
            toolCancelSlot = active.toolSlot,
            continuation = continuation,
            firstTokenTrace = firstTokenTrace,
            roundCompaction = roundCompaction,
        )
        if (active.modelCancelRequested.get()) return
        result.value.get("usage")?.let { recorder.recordTurnUsage(task.turnId, com.lhstack.tools.llm.Usage.withoutAttribution(it)) }
        recorder.completeTurn(task.turnId)
        val completed = finishTaskIfProcessing(task, MessageTaskStatus.COMPLETED, null) ||
            MessageStoreService.messageTaskStatus(task.sessionId, task.id) == MessageTaskStatus.COMPLETED
        if (completed) broadcastTask(task, MessageTaskStatus.COMPLETED)
        // 续接入口可能已在同一事务中完成任务并写入回执，此处仍需刷新原任务卡片。
        MessageStoreService.backgroundEventIdForDelivery(task.sessionId, task.turnId)?.let(::notifyMessageEvent)
    }

    private fun discardTurnWithoutModelOutput(task: PendingMessageTask): Boolean {
        if (task.executionConfig.has("_background_result") || task.executionConfig.has("_question_answers") || task.executionConfig.has("_question_id")) return false
        if (MessageStoreService.turnHasModelOutput(task.sessionId, task.turnId)) return false
        MessageStoreService.deleteMessageTurn(task.sessionId, task.turnId)
        broadcastTask(task, MessageTaskStatus.CANCELLED, deleted = true)
        return true
    }

    private fun handleTaskCancellation(task: PendingMessageTask) {
        val current = MessageStoreService.messageTaskStatus(task.sessionId, task.id) ?: return
        if (current.isTerminal()) {
            broadcastTerminalTask(task)
            return
        }
        if (current != MessageTaskStatus.PROCESSING) return
        MessageStoreService.cancelQuestions(task.sessionId, task.turnId).forEach(::notifyMessageEvent)
        if (!finishTaskIfProcessing(task, MessageTaskStatus.CANCELLED, "模型回复已取消")) {
            broadcastTerminalTask(task)
            return
        }
        val recorder = UnifiedMessageEventRecorder(task.sessionId, broadcaster = ::broadcast)
        recorder.recordCancellation(task.turnId)
        broadcastTask(task, MessageTaskStatus.CANCELLED)
    }

    private fun isCancelError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is ModelRequestCancelledException || current is java.util.concurrent.CancellationException) return true
            current = current.cause
        }
        return false
    }

    private fun handleTaskFailure(task: PendingMessageTask, error: Throwable) {
        val message = error.message?.takeIf { it.isNotBlank() } ?: error.toString()
        val eventId = MessageStoreService.failMessageTask(task, message)
        if (eventId == null) {
            broadcastTerminalTask(task)
            return
        }
        notifyMessageEvent(eventId)
        broadcastTask(task, MessageTaskStatus.FAILED)
        notifySessionUsage(task.sessionId)
    }

    private fun broadcastTerminalTask(task: PendingMessageTask): Boolean {
        val status = MessageStoreService.messageTaskStatus(task.sessionId, task.id) ?: return false
        if (!status.isTerminal()) return false
        broadcastTask(task, status)
        MessageStoreService.backgroundEventIdForDelivery(task.sessionId, task.turnId)?.let(::notifyMessageEvent)
        return true
    }

    private fun finishTaskIfProcessing(task: PendingMessageTask, status: MessageTaskStatus, error: String?): Boolean {
        return try {
            MessageStoreService.finishMessageTask(task.id, status, error)
        } catch (finishError: Throwable) {
            val current = MessageStoreService.messageTaskStatus(task.sessionId, task.id)
            if (current == null || current.isTerminal()) false else throw finishError
        }
    }

    private fun broadcastClaimedUserEvent(task: PendingMessageTask) {
        val eventId = MessageStoreService.messageEventIdForTurn(task.sessionId, task.turnId) ?: return
        UnifiedMessageEventRecorder(task.sessionId, broadcaster = ::broadcast).broadcastEventId(eventId)
    }

    private fun broadcastTask(task: PendingMessageTask, status: MessageTaskStatus, deleted: Boolean = false) {
        broadcast(JsonObject().apply {
            addProperty("type", "message_task")
            addProperty("id", task.id)
            addProperty("session_id", task.sessionId)
            addProperty("turn_id", task.turnId)
            addProperty("status", status.value)
            addProperty("content", task.content)
            add("attachments", JsonArray().apply { task.attachments.forEach(::add) })
            add("attachment_items", JsonArray().apply { task.attachmentItems.forEach(::add) })
            addProperty("deleted", deleted)
        })
    }

    private fun broadcast(payload: JsonObject) {
        listeners.forEach { listener -> runCatching { listener(payload) } }
    }
}
