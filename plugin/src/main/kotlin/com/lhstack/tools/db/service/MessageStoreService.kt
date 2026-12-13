package com.lhstack.tools.db.service

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lhstack.tools.agent.model.log.ModelLogService
import com.lhstack.tools.agent.model.params.ModelParams
import com.lhstack.tools.agent.coding.ClaimedAppendItem
import com.lhstack.tools.agent.coding.MessageAppendStatus
import com.lhstack.tools.agent.coding.MessageAttachmentRecord
import com.lhstack.tools.agent.coding.MessageEventRecord
import com.lhstack.tools.agent.coding.MessageEventStatus
import com.lhstack.tools.agent.coding.MessageEventSupport
import com.lhstack.tools.agent.coding.MessageEventType
import com.lhstack.tools.agent.coding.MessageSessionKind
import com.lhstack.tools.agent.coding.MessageTaskStatus
import com.lhstack.tools.agent.coding.NewMessageEvent
import com.lhstack.tools.agent.coding.PendingMessageTask
import com.lhstack.tools.db.AgentDatabase
import com.lhstack.tools.db.MessageEventTokenSupport
import com.lhstack.tools.db.entity.ChatSessionEntity
import com.lhstack.tools.db.entity.ContextCompactionEntity
import com.lhstack.tools.db.entity.MessageAppendItemEntity
import com.lhstack.tools.db.entity.MessageAttachmentEntity
import com.lhstack.tools.db.entity.MessageEventEntity
import com.lhstack.tools.db.entity.MessageProcessingTaskEntity
import com.lhstack.tools.db.mapper.ChatSessionMapper
import com.lhstack.tools.db.mapper.ContextCompactionMapper
import com.lhstack.tools.db.mapper.MessageAppendItemMapper
import com.lhstack.tools.db.mapper.MessageAttachmentMapper
import com.lhstack.tools.db.mapper.MessageEventMapper
import com.lhstack.tools.db.mapper.MessageProcessingTaskMapper
import org.apache.ibatis.session.SqlSession
import java.time.LocalDateTime
import java.util.UUID

/**
 * 对齐 awake-claw repository/message_event.rs 的编码会话子集：
 * 任务入队、claim、追加、流式事件、恢复。业务历史只认 message_events。
 */
object MessageStoreService {
    data class CreatedMessageTask(val sessionId: Long, val turnId: String, val taskId: Long)
    data class StreamRoundState(val round: Int, val running: Boolean)


    fun sessionTaskJson(record: SessionTaskRecord): JsonObject = JsonObject().apply {
        addProperty("id", record.id)
        addProperty("session_id", record.sessionId)
        addProperty("turn_id", record.turnId)
        addProperty("status", record.status.value)
        addProperty("content", record.content)
        add("attachments", jsonArrayOf(record.attachments))
        add("attachment_items", JsonArray().apply { record.attachmentItems.forEach(::add) })
        record.error?.let { addProperty("error", it) }
        record.createdAt?.let { addProperty("created_at", it) }
        record.claimedAt?.let { addProperty("claimed_at", it) }
        record.completedAt?.let { addProperty("completed_at", it) }
    }

    fun createMessageTask(
        sessionId: Long,
        turnId: String,
        content: String,
        attachments: List<Long>,
        executionConfig: JsonObject,
    ): CreatedMessageTask = AgentDatabase.execute { session ->
        createMessageTask(session, sessionId, turnId, content, attachments, executionConfig)
    }

    internal fun createMessageTask(
        session: SqlSession, sessionId: Long, turnId: String, content: String,
        attachments: List<Long>, executionConfig: JsonObject, deferWhileCompacting: Boolean = false,
    ): CreatedMessageTask {
        require(turnId.isNotBlank()) { "Turn ID 不能为空" }
        require(content.isNotBlank() || attachments.isNotEmpty()) { "消息内容和附件不能同时为空" }
        val sessionEntity = session.getMapper(ChatSessionMapper::class.java).selectById(sessionId)
            ?: throw IllegalArgumentException("消息会话 `$sessionId` 不存在")
        MessageSessionKind.from(sessionEntity.sessionType)
        require(deferWhileCompacting || runningCompactionId(session, sessionId) == null) { "上下文正在压缩，请等待压缩结果" }
        require(attachments.isEmpty() || countAttachments(session, sessionId, attachments) == attachments.size.toLong()) {
            "消息包含无效附件"
        }
        val config = taskExecutionConfig(session, sessionId, content, attachments, executionConfig)
        val entity = MessageProcessingTaskEntity().apply {
            this.sessionId = sessionId
            this.turnId = turnId
            this.status = MessageTaskStatus.PENDING.value
            this.executionConfig = config.toString()
        }
        session.getMapper(MessageProcessingTaskMapper::class.java).insert(entity)
        val taskId = entity.id ?: throw IllegalStateException("message_processing_tasks 写入后未获得 id")
        return CreatedMessageTask(sessionId, turnId, taskId)
    }

    internal fun enqueueAgentRunDelivery(
        logId: Long, sessionId: Long, runId: String, content: String, executionConfig: JsonObject,
    ): CreatedMessageTask? = AgentDatabase.execute { session ->
        enqueueAgentRunDelivery(session, logId, sessionId, runId, content, executionConfig)
    }

    internal fun enqueueAgentRunDelivery(
        session: SqlSession, logId: Long, sessionId: Long, runId: String, content: String, executionConfig: JsonObject,
    ): CreatedMessageTask? {
        if (!ModelLogService.markAgentRunEnqueued(session, logId, sessionId, runId)) return null
        return createMessageTask(session, sessionId, "agent-run-$runId", content, emptyList(), executionConfig,
            deferWhileCompacting = true)
    }

    fun pendingMessageTasks(limit: Int, openWorkspaces: Collection<String>): List<PendingMessageTask> =
        AgentDatabase.execute { pendingMessageTasks(it, limit, openWorkspaces) }

    internal fun pendingMessageTasks(
        session: SqlSession,
        limit: Int = 5,
        openWorkspaces: Collection<String>? = null,
    ): List<PendingMessageTask> {
        require(limit in 1..100) { "任务分页 limit 必须在 1..=100" }
        if (openWorkspaces?.isEmpty() == true) return emptyList()
        val workspacePredicate = if (openWorkspaces == null) "" else
            "and json_extract(s.config, '$.cwd') in (select value from json_each(?))"
        val connection = session.connection
        val sql = """
            select t.id,t.session_id,t.turn_id,s.session_type,t.execution_config,t.status
            from message_processing_tasks t
            join message_sessions s on s.id=t.session_id
            where t.status in ('pending','processing')
              $workspacePredicate
              and not exists (
                  select 1 from message_processing_tasks active
                  where active.session_id=t.session_id
                    and active.status='processing'
                    and t.status='pending'
              )
              and not exists (select 1 from context_compactions c where c.session_id=t.session_id and c.status='running')
              and (t.status='processing' or json_type(t.execution_config, '$._background_result') is null
                   or not exists (select 1 from message_events q where q.session_id=t.session_id
                                  and q.event_type='user_question' and q.status='running'))
              and not exists (
                  select 1 from message_processing_tasks earlier
                  where earlier.session_id=t.session_id
                    and earlier.status='pending'
                    and t.status='pending'
                    and (
                        (earlier.id < t.id and json_type(earlier.execution_config, '$._background_result') is null)
                        or (json_type(t.execution_config, '$._background_result') is not null
                            and (earlier.id < t.id or json_type(earlier.execution_config, '$._question_id') is not null
                                 or json_type(earlier.execution_config, '$._question_answers') is not null))
                    )
              )
            order by t.id limit ?
        """.trimIndent()
        return connection.prepareStatement(sql).use { statement ->
            if (openWorkspaces != null) {
                statement.setString(1, JsonArray().apply { openWorkspaces.forEach { add(it) } }.toString())
            }
            statement.setInt(if (openWorkspaces == null) 1 else 2, limit)
            statement.executeQuery().use { rows ->
                val tasks = mutableListOf<PendingMessageTask>()
                while (rows.next()) {
                    val config = JsonParser.parseString(rows.getString(5)).asJsonObject
                    val message = config.get("_message")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: throw IllegalStateException("消息任务缺少待消费消息")
                    val attachments = message.get("attachments")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.mapNotNull { it.takeIf { item -> item.isJsonPrimitive }?.asLong }
                        ?: emptyList()
                    val attachmentItems = message.get("attachment_items")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.toList() ?: emptyList()
                    val status = MessageTaskStatus.from(rows.getString(6))
                    tasks += PendingMessageTask(
                        id = rows.getLong(1),
                        sessionId = rows.getLong(2),
                        turnId = rows.getString(3),
                        sessionType = MessageSessionKind.from(rows.getString(4)),
                        executionConfig = config,
                        content = message.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                        attachments = attachments,
                        attachmentItems = attachmentItems,
                        resumed = status == MessageTaskStatus.PROCESSING,
                    )
                }
                tasks
            }
        }
    }

    fun claimMessageTask(id: Long): Boolean = AgentDatabase.execute { claimMessageTask(it, id) }

    internal fun claimMessageTask(session: SqlSession, id: Long): Boolean {
        val mapper = session.getMapper(MessageProcessingTaskMapper::class.java)
        val task = mapper.selectById(id) ?: return false
        if (task.status != MessageTaskStatus.PENDING.value) return false
        val config = JsonParser.parseString(task.executionConfig).asJsonObject
        val message = config.get("_message")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalStateException("消息任务缺少待消费消息")
        val content = message.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val attachments = message.get("attachments")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { item -> item.isJsonPrimitive }?.asLong } ?: emptyList()
        val attachmentItems = message.get("attachment_items") ?: JsonArray()
        val background = config.getAsJsonObject("_background_result")
        if (mapper.selectCount(QueryWrapper<MessageProcessingTaskEntity>().eq("session_id", task.sessionId)
                .eq("status", MessageTaskStatus.PROCESSING.value)) > 0L) return false
        if (runningCompactionId(session, task.sessionId) != null) return false
        if (background != null && session.getMapper(MessageEventMapper::class.java)
                .selectCount(waitingQuestions(task.sessionId)) > 0L) return false
        val eventType = if (background == null) MessageEventType.USER_MESSAGE else MessageEventType.RUNTIME_DELIVERY
        val context = eventContextWithTokenBudget(
            session,
            task.sessionId,
            eventType,
            background ?: JsonObject().apply {
                addProperty("content", content)
                config.get("_question_id")?.let { add("question_id", it) }
                config.get("_question_outcome")?.let { add("question_outcome", it) }
                config.get("_question_text")?.let { add("question", it) }
                config.get("_question_answers")?.let { add("question_answers", it) }
                add("attachments", jsonArrayOf(attachments))
                add("attachment_items", attachmentItems)
            },
        )
        insertEvent(
            session,
            NewMessageEvent(
                sessionId = task.sessionId,
                turnId = task.turnId,
                status = MessageEventStatus.COMPLETED,
                eventType = eventType,
                eventId = "1",
                summary = MessageEventSupport.summary(content),
                context = context,
            ),
        )
        task.status = MessageTaskStatus.PROCESSING.value
        task.claimedAt = nowText()
        task.error = null
        return mapper.updateById(task) == 1
    }

    fun finishMessageTask(id: Long, status: MessageTaskStatus, error: String?): Boolean =
        AgentDatabase.execute { finishMessageTask(it, id, status, error) }

    internal fun finishMessageTask(session: SqlSession, id: Long, status: MessageTaskStatus, error: String? = null): Boolean {
        require(status.isTerminal()) { "任务必须转换到终态" }
        val mapper = session.getMapper(MessageProcessingTaskMapper::class.java)
        val changed = mapper.update(
            null,
            UpdateWrapper<MessageProcessingTaskEntity>()
                .eq("id", id)
                .eq("status", MessageTaskStatus.PROCESSING.value)
                .set("status", status.value)
                .set("error", error)
                .set("completed_at", nowText()),
        )
        if (changed == 1) {
            if (status == MessageTaskStatus.COMPLETED) {
                val task = mapper.selectById(id)
                backgroundEventForDelivery(session, task.sessionId, task.turnId)?.let { event ->
                    event.context = parseObject(event.context).apply {
                        addProperty("delivery_status", "acknowledged")
                        addProperty("delivery_turn_id", task.turnId)
                    }.toString()
                    event.revision += 1
                    check(session.getMapper(MessageEventMapper::class.java).updateById(event) == 1) { "后台交付回执更新失败" }
                }
            }
            return true
        }
        val current = mapper.selectById(id)?.status?.let(MessageTaskStatus::from)
        if (current?.isTerminal() == true) return false
        throw IllegalStateException("任务不存在或不在 processing 状态")
    }

    fun failMessageTask(task: PendingMessageTask, error: String): Long? = AgentDatabase.execute { session ->
        failMessageTask(session, task, error)
    }

    /** 任务终态与原因事件一起提交；已取消或已删除的任务不重建事件。 */
    internal fun failMessageTask(session: SqlSession, task: PendingMessageTask, error: String): Long? {
        val changed = session.getMapper(MessageProcessingTaskMapper::class.java).update(
            null,
            UpdateWrapper<MessageProcessingTaskEntity>()
                .eq("id", task.id)
                .eq("session_id", task.sessionId)
                .eq("turn_id", task.turnId)
                .`in`("status", MessageTaskStatus.PENDING.value, MessageTaskStatus.PROCESSING.value)
                .set("status", MessageTaskStatus.FAILED.value)
                .set("error", error)
                .set("completed_at", nowText()),
        )
        if (changed != 1) return null
        return insertEvent(session, MessageEventSupport.taskFailure(task.sessionId, task.turnId, error))
    }

    /**
     * 读取任务当前状态供取消命令处理竞态。
     * 取消请求到达时任务可能已经由 Worker 收尾，调用方必须区分终态而不是重复抛错。
     */
    fun messageTaskStatus(sessionId: Long, taskId: Long): MessageTaskStatus? = AgentDatabase.execute { session ->
        val task = session.getMapper(MessageProcessingTaskMapper::class.java).selectById(taskId)
            ?: return@execute null
        if (task.sessionId != sessionId) return@execute null
        MessageTaskStatus.from(task.status)
    }

    fun recoverMessageTasks(): Int = AgentDatabase.execute(::recoverMessageTasks)

    internal fun recoverMessageTasks(session: SqlSession): Int {
        recoverContextCompactions(session)
        recoverAutoCompactionEvents(session)
        val appendMapper = session.getMapper(MessageAppendItemMapper::class.java)
        val claimed = appendMapper.selectList(
            QueryWrapper<MessageAppendItemEntity>().eq("status", MessageAppendStatus.CLAIMED.value),
        )
        claimed.forEach { item ->
            item.status = MessageAppendStatus.PENDING.value
            item.claimedAt = null
            appendMapper.updateById(item)
        }
        val eventMapper = session.getMapper(MessageEventMapper::class.java)
        eventMapper.selectList(QueryWrapper<MessageEventEntity>().eq("event_type", "background_task")
            .eq("status", "running")).forEach { event ->
            finishBackground(session, requireNotNull(event.id), MessageEventStatus.FAILED, JsonObject().apply {
                addProperty("error", MessageEventSupport.RESTART_TOOL_REASON)
                addProperty("interrupted", true)
            })
        }
        eventMapper.selectList(QueryWrapper<MessageEventEntity>().eq("event_type", "subagent")
            .eq("status", "running")).forEach { event ->
            event.status = "failed"
            event.context = parseObject(event.context).apply { addProperty("error", MessageEventSupport.RESTART_TOOL_REASON) }.toString()
            event.revision += 1
            eventMapper.updateById(event)
        }
        eventMapper.selectList(
            QueryWrapper<MessageEventEntity>()
                .eq("event_type", MessageEventType.TOOL_CALL.value)
                .eq("status", MessageEventStatus.RUNNING.value),
        ).forEach { event ->
            val context = parseObject(event.context)
            context.addProperty("outcome", "failed")
            context.addProperty("result", MessageEventSupport.RESTART_TOOL_REASON)
            context.addProperty("reason", MessageEventSupport.RESTART_TOOL_REASON)
            context.addProperty("result_status", "failed")
            event.status = MessageEventStatus.FAILED.value
            event.summary = MessageEventSupport.RESTART_TOOL_REASON
            event.context = context.toString()
            event.revision += 1
            eventMapper.updateById(event)
        }
        eventMapper.selectList(
            QueryWrapper<MessageEventEntity>()
                .`in`("event_type", MessageEventType.MODEL_REASONING.value, MessageEventType.MODEL_REPLY.value)
                .eq("status", MessageEventStatus.RUNNING.value),
        ).forEach { event ->
            val context = parseObject(event.context)
            context.addProperty("streaming", false)
            event.status = MessageEventStatus.COMPLETED.value
            event.context = context.toString()
            event.revision += 1
            eventMapper.updateById(event)
        }
        val tasks = session.getMapper(MessageProcessingTaskMapper::class.java)
        val pausedTurns = eventMapper.selectList(QueryWrapper<MessageEventEntity>()
            .eq("event_type", MessageEventType.USER_QUESTION.value)
            .`in`("status", MessageEventStatus.RUNNING.value, MessageEventStatus.COMPLETED.value))
        pausedTurns.forEach { question ->
            tasks.update(null, UpdateWrapper<MessageProcessingTaskEntity>()
                .eq("session_id", question.sessionId).eq("turn_id", question.turnId)
                .eq("status", MessageTaskStatus.PROCESSING.value)
                .set("status", MessageTaskStatus.COMPLETED.value).set("completed_at", nowText()))
        }
        return tasks.selectCount(QueryWrapper<MessageProcessingTaskEntity>()
            .eq("status", MessageTaskStatus.PROCESSING.value)).toInt()
    }

    fun processingTurnId(sessionId: Long): String? = AgentDatabase.execute { processingTurnId(it, sessionId) }

    private fun processingTurnId(session: SqlSession, sessionId: Long): String? =
        session.getMapper(MessageProcessingTaskMapper::class.java).selectOne(
            QueryWrapper<MessageProcessingTaskEntity>()
                .eq("session_id", sessionId)
                .eq("status", MessageTaskStatus.PROCESSING.value)
                .last("limit 1"),
        )?.turnId

    fun enqueueAppendItem(sessionId: Long, turnId: String, content: String, attachments: List<Long>): Long =
        AgentDatabase.execute { session ->
            require(content.isNotEmpty() || attachments.isNotEmpty()) { "追加消息不能为空" }
            require(attachments.isEmpty() || countAttachments(session, sessionId, attachments) == attachments.size.toLong()) {
                "消息包含无效附件"
            }
            val processingTurn = session.getMapper(MessageProcessingTaskMapper::class.java).selectOne(
                QueryWrapper<MessageProcessingTaskEntity>()
                    .eq("session_id", sessionId)
                    .eq("status", MessageTaskStatus.PROCESSING.value)
                    .last("limit 1"),
            )?.turnId
            require(processingTurn == turnId) { "当前会话没有进行中的消息任务，无法追加消息" }
            val nextSequence = (session.getMapper(MessageAppendItemMapper::class.java).selectList(
                QueryWrapper<MessageAppendItemEntity>()
                    .eq("session_id", sessionId)
                    .eq("turn_id", turnId),
            ).maxOfOrNull { it.sequence } ?: 0) + 1
            val entity = MessageAppendItemEntity().apply {
                this.sessionId = sessionId
                this.turnId = turnId
                this.sequence = nextSequence
                this.content = content
                this.attachments = jsonArrayOf(attachments).toString()
                this.status = MessageAppendStatus.PENDING.value
            }
            session.getMapper(MessageAppendItemMapper::class.java).insert(entity)
            touchSession(session, sessionId)
            entity.id ?: throw IllegalStateException("message_append_items 写入后未获得 id")
        }

    fun claimAppendItems(sessionId: Long, turnId: String, sealIfEmpty: Boolean): List<ClaimedAppendItem> =
        AgentDatabase.execute { claimAppendItems(it, sessionId, turnId, sealIfEmpty) }

    internal fun claimAppendItems(session: SqlSession, sessionId: Long, turnId: String, sealIfEmpty: Boolean): List<ClaimedAppendItem> {
        val mapper = session.getMapper(MessageAppendItemMapper::class.java)
        val pending = mapper.selectList(
            QueryWrapper<MessageAppendItemEntity>()
                .eq("session_id", sessionId)
                .eq("turn_id", turnId)
                .eq("status", MessageAppendStatus.PENDING.value)
                .orderByAsc("sequence", "id"),
        )
        if (pending.isEmpty()) {
            if (sealIfEmpty) {
                val task = session.getMapper(MessageProcessingTaskMapper::class.java).selectOne(
                    QueryWrapper<MessageProcessingTaskEntity>().eq("session_id", sessionId).eq("turn_id", turnId),
                ) ?: throw IllegalStateException("任务不存在或不在 processing 状态")
                // 原子关闭追加入口，同时走正常完成路径写入后台交付回执。
                finishMessageTask(session, requireNotNull(task.id), MessageTaskStatus.COMPLETED)
            }
            return emptyList()
        }
        return pending.map { item ->
            item.status = MessageAppendStatus.CLAIMED.value
            item.claimedAt = nowText()
            mapper.updateById(item)
            ClaimedAppendItem(item.id!!, item.content, parseLongArray(item.attachments))
        }
    }

    fun createClaimedAppendEvent(
        sessionId: Long,
        turnId: String,
        itemId: Long?,
        content: String,
        attachments: List<Long>,
        parentEventId: Long?,
    ): Long = AgentDatabase.execute { session ->
        val attachmentItems = attachmentItemsForIds(session, sessionId, attachments)
        val context = eventContextWithTokenBudget(
            session,
            sessionId,
            MessageEventType.APPEND_MESSAGE,
            JsonObject().apply {
                addProperty("content", content)
                add("attachments", jsonArrayOf(attachments))
                add("attachment_items", attachmentItems)
                itemId?.let { addProperty("append_item_id", it) }
            },
        )
        val eventId = insertEvent(
            session,
            NewMessageEvent(
                parentEventId = parentEventId,
                sessionId = sessionId,
                turnId = turnId,
                status = MessageEventStatus.COMPLETED,
                eventType = MessageEventType.APPEND_MESSAGE,
                eventId = itemId?.toString() ?: "append",
                summary = MessageEventSupport.summary(content),
                context = context,
            ),
        )
        if (itemId != null) {
            val mapper = session.getMapper(MessageAppendItemMapper::class.java)
            val item = mapper.selectById(itemId) ?: throw IllegalArgumentException("追加消息 `$itemId` 不存在")
            item.messageEventId = eventId
            mapper.updateById(item)
        }
        eventId
    }

    fun deliverAppendItems(ids: List<Long>) = AgentDatabase.execute { session ->
        val mapper = session.getMapper(MessageAppendItemMapper::class.java)
        ids.forEach { id ->
            val item = mapper.selectById(id) ?: throw IllegalStateException("追加消息 `$id` 不存在")
            require(item.status == MessageAppendStatus.CLAIMED.value && item.messageEventId != null) {
                "追加消息 `$id` 尚未写入对话记录，不能标记为已投递"
            }
            item.status = MessageAppendStatus.DELIVERED.value
            item.deliveredAt = nowText()
            mapper.updateById(item)
        }
    }

    fun releaseAppendItems(ids: List<Long>) = AgentDatabase.execute { session ->
        val mapper = session.getMapper(MessageAppendItemMapper::class.java)
        ids.forEach { id ->
            val item = mapper.selectById(id) ?: return@forEach
            if (item.status == MessageAppendStatus.CLAIMED.value) {
                item.status = MessageAppendStatus.PENDING.value
                item.claimedAt = null
                mapper.updateById(item)
            }
        }
    }

    private fun waitingQuestions(sessionId: Long) = QueryWrapper<MessageEventEntity>().eq("session_id", sessionId)
        .eq("event_type", MessageEventType.USER_QUESTION.value).eq("status", MessageEventStatus.RUNNING.value)

    fun registerQuestion(sessionId: Long, turnId: String, question: String, options: List<String>): Long =
        AgentDatabase.execute { registerQuestion(it, sessionId, turnId, question, options) }

    internal fun registerQuestion(session: SqlSession, sessionId: Long, turnId: String, question: String, options: List<String>): Long {
        requireActiveTurn(session, sessionId, turnId)
        val questionId = UUID.randomUUID().toString()
        return insertEvent(session, NewMessageEvent(sessionId = sessionId, turnId = turnId,
            status = MessageEventStatus.RUNNING, eventType = MessageEventType.USER_QUESTION,
            eventId = questionId, summary = MessageEventSupport.summary(question), context = JsonObject().apply {
                addProperty("question_id", questionId)
                addProperty("question", question)
                add("options", JsonArray().apply { options.forEach(::add) })
                addProperty("outcome", "waiting")
            }))
    }

    data class QuestionAnswer(val eventId: Long, val text: String?, val skip: Boolean)

    fun answerQuestions(sessionId: Long, turnId: String, answers: List<QuestionAnswer>): CreatedMessageTask =
        AgentDatabase.execute { answerQuestions(it, sessionId, turnId, answers) }

    internal fun answerQuestions(session: SqlSession, sessionId: Long, turnId: String, answers: List<QuestionAnswer>): CreatedMessageTask {
        // ask_user pauses after its tool batch, so the source turn identifies the pending batch.
        check(processingTurnId(session, sessionId) != turnId) { "提问仍在生成，请稍后提交" }
        val mapper = session.getMapper(MessageEventMapper::class.java)
        val pending = mapper.selectList(waitingQuestions(sessionId).eq("turn_id", turnId).orderByAsc("id"))
        check(pending.isNotEmpty()) { "问题已处理或不属于当前会话" }
        val byId = answers.associateBy { it.eventId }
        require(answers.size == pending.size && byId.keys == pending.map { it.id }.toSet()) { "请为这一批的每个问题填写答复或选择跳过" }
        val replies = pending.map { event ->
            val answer = byId.getValue(requireNotNull(event.id))
            val text = answer.text?.trim().orEmpty()
            require(if (answer.skip) text.isEmpty() else text.isNotEmpty() && text.length <= 8000) { "答复无效" }
            JsonObject().apply {
                addProperty("question_id", event.eventId)
                add("question", parseObject(event.context).get("question"))
                addProperty("question_outcome", if (answer.skip) "skipped" else "answered")
                addProperty("content", text)
            }
        }
        pending.zip(replies).forEach { (event, reply) ->
            event.context = parseObject(event.context).apply {
                add("outcome", reply.get("question_outcome"))
                if (reply.get("question_outcome").asString == "answered") add("answer", reply.get("content"))
            }.toString()
            event.status = MessageEventStatus.COMPLETED.value
            event.revision += 1
            check(mapper.updateById(event) == 1)
        }
        val batch = JsonArray().apply { replies.forEach(::add) }
        return createMessageTask(session, sessionId, UUID.randomUUID().toString(), "提问答复（${replies.size} 项）",
            emptyList(), JsonObject().apply {
                add("_question_answers", batch)
                sourcePromptId(session, sessionId, turnId)?.let { add("prompt_id", it) }
                addProperty("_source_turn_id", turnId)
            }, deferWhileCompacting = true)
    }

    fun backgroundEventIdForDelivery(sessionId: Long, turnId: String): Long? = AgentDatabase.execute { session ->
        backgroundEventForDelivery(session, sessionId, turnId)?.id
    }

    private fun backgroundEventForDelivery(session: SqlSession, sessionId: Long, turnId: String): MessageEventEntity? {
        val runId = turnId.takeIf { it.startsWith("background-") }?.removePrefix("background-") ?: return null
        return session.getMapper(MessageEventMapper::class.java).selectOne(QueryWrapper<MessageEventEntity>()
            .eq("session_id", sessionId).eq("event_type", MessageEventType.BACKGROUND_TASK.value).eq("event_id", runId))
    }

    fun cancelQuestions(sessionId: Long, turnId: String? = null, eventId: Long? = null): List<Long> =
        AgentDatabase.execute { cancelQuestions(it, sessionId, turnId, eventId) }

    internal fun cancelQuestions(session: SqlSession, sessionId: Long, turnId: String? = null, eventId: Long? = null): List<Long> {
        val mapper = session.getMapper(MessageEventMapper::class.java)
        return mapper.selectList(waitingQuestions(sessionId).eq(turnId != null, "turn_id", turnId).eq(eventId != null, "id", eventId))
            .mapNotNull { event ->
                event.status = "cancelled"
                event.context = parseObject(event.context).apply { addProperty("outcome", "cancelled") }.toString()
                event.revision += 1
                mapper.updateById(event)
                event.id
            }
    }

    fun registerBackground(sessionId: Long, turnId: String, runId: String, kind: String, title: String): Long =
        AgentDatabase.execute { registerBackground(it, sessionId, turnId, runId, kind, title) }

    internal fun registerBackground(session: SqlSession, sessionId: Long, turnId: String, runId: String, kind: String, title: String): Long {
        requireActiveTurn(session, sessionId, turnId)
        val count = session.getMapper(MessageEventMapper::class.java).selectCount(QueryWrapper<MessageEventEntity>()
            .eq("session_id", sessionId).eq("event_type", "background_task").eq("status", "running"))
        require(count < 8L) { "每个会话最多同时运行 8 个后台任务" }
        return insertEvent(session, NewMessageEvent(sessionId = sessionId, turnId = turnId,
            status = MessageEventStatus.RUNNING, eventType = MessageEventType.BACKGROUND_TASK,
            eventId = runId, summary = title, context = JsonObject().apply {
                addProperty(if (kind == "subagent") "run_id" else "task_id", runId)
                addProperty("kind", kind)
                addProperty("title", title)
            }))
    }

    fun finishBackground(eventId: Long, status: MessageEventStatus, result: JsonObject) = AgentDatabase.execute { session ->
        finishBackground(session, eventId, status, result)
    }

    internal fun finishBackground(session: SqlSession, eventId: Long, status: MessageEventStatus, result: JsonObject): Boolean {
        require(status != MessageEventStatus.RUNNING)
        val mapper = session.getMapper(MessageEventMapper::class.java)
        val event = mapper.selectById(eventId) ?: return false
        if (event.eventType != "background_task" || event.status != "running") return false
        val context = parseObject(event.context).apply {
            addProperty("status", status.value)
            addProperty("source_turn_id", event.turnId)
            add("result", result)
        }
        event.status = status.value
        event.context = context.toString()
        event.revision += 1
        check(mapper.updateById(event) == 1)
        createMessageTask(session, event.sessionId, "background-${event.eventId}", "后台任务结果：${event.summary}",
            emptyList(), JsonObject().apply {
                add("_background_result", context)
                sourcePromptId(session, event.sessionId, event.turnId)?.let { add("prompt_id", it) }
                addProperty("_source_turn_id", event.turnId)
            }, deferWhileCompacting = true)
        return true
    }

    private fun sourcePromptId(session: SqlSession, sessionId: Long, turnId: String): JsonElement? =
        session.getMapper(MessageProcessingTaskMapper::class.java).selectOne(QueryWrapper<MessageProcessingTaskEntity>()
            .eq("session_id", sessionId).eq("turn_id", turnId))?.let { parseObject(it.executionConfig).get("prompt_id") }

    private fun requireActiveTurn(session: SqlSession, sessionId: Long, turnId: String) {
        check(session.getMapper(MessageProcessingTaskMapper::class.java).selectCount(QueryWrapper<MessageProcessingTaskEntity>()
            .eq("session_id", sessionId).eq("turn_id", turnId).eq("status", "processing")) == 1L) {
            "会话轮次已结束或删除"
        }
    }

    fun updateSubagentResult(eventId: Long, status: MessageEventStatus, result: JsonObject, error: String?): Boolean =
        AgentDatabase.execute { session ->
            val mapper = session.getMapper(MessageEventMapper::class.java)
            val event = mapper.selectById(eventId) ?: return@execute false
            if (event.eventType != MessageEventType.SUBAGENT.value || event.status != MessageEventStatus.RUNNING.value) return@execute false
            event.status = status.value
            event.context = parseObject(event.context).apply {
                add("result", result)
                error?.let { addProperty("error", it) }
            }.toString()
            event.revision += 1
            mapper.updateById(event) == 1
        }

    fun upsertMessageEvent(event: NewMessageEvent): Long = AgentDatabase.execute { session ->
        insertEvent(session, event)
    }

    fun startSubagentEvent(event: NewMessageEvent, backgroundEventId: Long?): Long = AgentDatabase.execute { session ->
        if (backgroundEventId == null) requireActiveTurn(session, event.sessionId, event.turnId)
        else {
            val background = session.getMapper(MessageEventMapper::class.java).selectById(backgroundEventId)
            if (background?.sessionId != event.sessionId || background?.turnId != event.turnId || background.status != "running") {
                throw com.lhstack.tools.agent.model.http.ModelRequestCancelledException()
            }
        }
        insertEvent(session, event)
    }

    fun appendMessageEventText(
        sessionId: Long,
        turnId: String,
        eventType: MessageEventType,
        eventId: String,
        text: String,
        parentEventId: Long?,
    ): Long = AgentDatabase.execute { session ->
        require(eventType == MessageEventType.MODEL_REASONING || eventType == MessageEventType.MODEL_REPLY) {
            "只能累加模型推理或模型回复事件"
        }
        val mapper = session.getMapper(MessageEventMapper::class.java)
        val existing = findEvent(session, sessionId, turnId, parentEventId, eventType, eventId)
        val context = if (existing == null) {
            JsonObject()
        } else {
            require(existing.status == MessageEventStatus.RUNNING.value) { "模型事件 `$eventId` 已结束，不能继续写入" }
            parseObject(existing.context)
        }
        val previous = context.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        context.addProperty("text", previous + text)
        context.addProperty("streaming", true)
        val budgeted = eventContextWithTokenBudget(session, sessionId, eventType, context)
        if (existing == null) {
            insertEvent(
                session,
                NewMessageEvent(
                    parentEventId = parentEventId,
                    sessionId = sessionId,
                    turnId = turnId,
                    status = MessageEventStatus.RUNNING,
                    eventType = eventType,
                    eventId = eventId,
                    summary = MessageEventSupport.latestSummary(previous + text),
                    context = budgeted,
                ),
            )
        } else {
            existing.summary = MessageEventSupport.latestSummary(previous + text)
            existing.context = budgeted.toString()
            existing.revision += 1
            mapper.updateById(existing)
            touchSession(session, sessionId)
            existing.id!!
        }
    }

    fun completeStreamModelEvent(
        sessionId: Long,
        turnId: String,
        eventType: MessageEventType,
        eventId: String,
        parentEventId: Long?,
    ): Long? = AgentDatabase.execute { session ->
        val existing = findEvent(session, sessionId, turnId, parentEventId, eventType, eventId)
            ?: return@execute null
        if (existing.status != MessageEventStatus.RUNNING.value) return@execute null
        val context = parseObject(existing.context)
        context.addProperty("streaming", false)
        existing.status = MessageEventStatus.COMPLETED.value
        existing.context = eventContextWithTokenBudget(session, sessionId, eventType, context).toString()
        existing.revision += 1
        session.getMapper(MessageEventMapper::class.java).updateById(existing)
        touchSession(session, sessionId)
        existing.id
    }

    fun completeMessageModelEvents(sessionId: Long, turnId: String, parentEventId: Long?) = AgentDatabase.execute { session ->
        val mapper = session.getMapper(MessageEventMapper::class.java)
        mapper.selectList(
            QueryWrapper<MessageEventEntity>()
                .eq("session_id", sessionId)
                .eq("turn_id", turnId)
                .eq("status", MessageEventStatus.RUNNING.value)
                .`in`("event_type", MessageEventType.MODEL_REASONING.value, MessageEventType.MODEL_REPLY.value),
        ).filter { it.parentEventId == parentEventId }.forEach { event ->
            val context = parseObject(event.context)
            context.addProperty("streaming", false)
            event.status = MessageEventStatus.COMPLETED.value
            event.context = eventContextWithTokenBudget(session, sessionId, MessageEventType.from(event.eventType), context).toString()
            event.revision += 1
            mapper.updateById(event)
        }
        touchSession(session, sessionId)
    }

    fun finishRunningModelEvents(
        sessionId: Long,
        turnId: String,
        status: MessageEventStatus,
        outcome: String,
        parentEventId: Long?,
    ) = AgentDatabase.execute { session ->
        val mapper = session.getMapper(MessageEventMapper::class.java)
        val changed = mapper.selectList(
            QueryWrapper<MessageEventEntity>()
                .eq("session_id", sessionId)
                .eq("turn_id", turnId)
                .eq("status", MessageEventStatus.RUNNING.value),
        ).filter { it.parentEventId == parentEventId }.map { event ->
            val context = parseObject(event.context)
            context.addProperty("outcome", outcome)
            context.addProperty("streaming", false)
            event.status = status.value
            event.context = context.toString()
            event.revision += 1
            check(mapper.updateById(event) == 1)
            requireNotNull(event.id)
        }
        touchSession(session, sessionId)
        changed
    }

    fun upsertModelRetryEvent(
        sessionId: Long,
        turnId: String,
        round: Int,
        error: String,
        parentEventId: Long?,
    ): Long = AgentDatabase.execute { session -> upsertModelRetryEvent(session, sessionId, turnId, round, error, parentEventId) }

    internal fun upsertModelRetryEvent(
        session: SqlSession,
        sessionId: Long,
        turnId: String,
        round: Int,
        error: String,
        parentEventId: Long?,
    ): Long {
        val eventId = "retry_$round"
        val previous = findEvent(session, sessionId, turnId, parentEventId, MessageEventType.MODEL_RETRY, eventId)
            ?.let { parseObject(it.context) }
        val previousCount = previous?.get("retry_count")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        val retryCount = previousCount + 1L
        val attempts = previous?.get("recent_attempts")?.takeIf { it.isJsonArray }?.asJsonArray?.toList()
            ?: previous?.get("error")?.takeIf { it.isJsonPrimitive && previousCount > 0 }
                ?.let { listOf(retryAttempt(previousCount, it.asString)) }.orEmpty()
        return insertEvent(
            session,
            NewMessageEvent(
                parentEventId = parentEventId,
                sessionId = sessionId,
                turnId = turnId,
                status = MessageEventStatus.COMPLETED,
                eventType = MessageEventType.MODEL_RETRY,
                eventId = eventId,
                summary = "retry ×$retryCount",
                context = JsonObject().apply {
                    addProperty("round", round)
                    addProperty("retry_count", retryCount)
                    addProperty("failed_attempt", retryCount)
                    addProperty("next_attempt", retryCount + 1)
                    addProperty("error", error)
                    add("recent_attempts", JsonArray().apply {
                        attempts.takeLast(2).forEach(::add)
                        add(retryAttempt(retryCount, error))
                    })
                },
            ),
        )
    }

    private fun retryAttempt(number: Long, error: String) = JsonObject().apply {
        addProperty("attempt", number)
        addProperty("error", error)
    }

    fun mergeToolCallResult(
        sessionId: Long,
        turnId: String,
        callId: String,
        result: JsonElement,
        status: MessageEventStatus,
        reason: String?,
        parentEventId: Long?,
        resourceRead: JsonElement? = null,
    ): Long = AgentDatabase.execute { session ->
        require(status != MessageEventStatus.RUNNING) { "工具结果必须是终态" }
        val event = findEvent(session, sessionId, turnId, parentEventId, MessageEventType.TOOL_CALL, callId)
            ?: throw IllegalStateException("工具调用事件 `$callId` 不存在")
        val context = parseObject(event.context)
        context.add("result", result)
        if (resourceRead != null) context.add("resource_read", resourceRead)
        context.addProperty("result_status", status.value)
        if (reason != null) context.addProperty("reason", reason)
        event.status = status.value
        event.summary = context.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: "tool"
        event.context = eventContextWithTokenBudget(session, sessionId, MessageEventType.TOOL_CALL, context).toString()
        event.revision += 1
        session.getMapper(MessageEventMapper::class.java).updateById(event)
        touchSession(session, sessionId)
        event.id!!
    }

    fun streamRoundState(sessionId: Long, turnId: String, parentEventId: Long?): StreamRoundState? =
        AgentDatabase.execute { session ->
            val events = session.getMapper(MessageEventMapper::class.java).selectList(
                QueryWrapper<MessageEventEntity>()
                    .eq("session_id", sessionId)
                    .eq("turn_id", turnId)
                    .and { wrapper ->
                        wrapper.likeRight("event_id", "stream_reasoning_")
                            .or()
                            .likeRight("event_id", "stream_reply_")
                    }
                    .orderByDesc("id"),
            ).filter { it.parentEventId == parentEventId }
            val latest = events.firstOrNull { MessageEventSupport.parseStreamRound(it.eventType, it.eventId) != null }
                ?: return@execute null
            val round = MessageEventSupport.parseStreamRound(latest.eventType, latest.eventId) ?: return@execute null
            val running = events.any {
                it.status == MessageEventStatus.RUNNING.value &&
                    (it.eventId == "stream_reasoning_$round" || it.eventId == "stream_reply_$round")
            }
            StreamRoundState(round, running)
        }

    data class SessionTaskRecord(
        val id: Long,
        val sessionId: Long,
        val turnId: String,
        val status: MessageTaskStatus,
        val content: String,
        val attachments: List<Long>,
        val attachmentItems: List<JsonElement>,
        val error: String?,
        val createdAt: String?,
        val claimedAt: String?,
        val completedAt: String?,
    )

    fun sessionTasks(sessionId: Long): List<SessionTaskRecord> = AgentDatabase.execute { session ->
        session.connection.prepareStatement(
            """
            select t.id,t.session_id,t.turn_id,t.status,t.execution_config,t.error,t.created_at,t.claimed_at,t.completed_at
            from message_processing_tasks t
            where t.session_id=? and t.status in ('pending','processing')
            order by t.id asc
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, sessionId)
            statement.executeQuery().use { rows ->
                val tasks = mutableListOf<SessionTaskRecord>()
                while (rows.next()) {
                    val config = JsonParser.parseString(rows.getString(5)).asJsonObject
                    val message = config.get("_message")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                    tasks += SessionTaskRecord(
                        id = rows.getLong(1),
                        sessionId = rows.getLong(2),
                        turnId = rows.getString(3),
                        status = MessageTaskStatus.from(rows.getString(4)),
                        content = message.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                        attachments = message.get("attachments")?.takeIf { it.isJsonArray }?.asJsonArray
                            ?.mapNotNull { it.takeIf { item -> item.isJsonPrimitive }?.asLong } ?: emptyList(),
                        attachmentItems = message.get("attachment_items")?.takeIf { it.isJsonArray }?.asJsonArray?.toList()
                            ?: emptyList(),
                        error = rows.getString(6),
                        createdAt = rows.getString(7),
                        claimedAt = rows.getString(8),
                        completedAt = rows.getString(9),
                    )
                }
                tasks
            }
        }
    }

    fun cancelPendingTask(sessionId: Long, taskId: Long): Boolean =
        AgentDatabase.execute { cancelPendingTask(it, sessionId, taskId) }

    internal fun cancelPendingTask(session: SqlSession, sessionId: Long, taskId: Long): Boolean {
        val mapper = session.getMapper(MessageProcessingTaskMapper::class.java)
        val task = mapper.selectById(taskId) ?: return false
        if (task.sessionId != sessionId || task.status != MessageTaskStatus.PENDING.value) return false
        return mapper.deleteById(taskId) == 1
    }

    fun updatePendingTask(sessionId: Long, taskId: Long, content: String, attachments: List<Long>): Boolean =
        AgentDatabase.execute { session ->
            require(content.isNotBlank() || attachments.isNotEmpty()) { "排队消息不能为空" }
            require(attachments.isEmpty() || countAttachments(session, sessionId, attachments) == attachments.size.toLong()) {
                "消息包含无效附件"
            }
            val mapper = session.getMapper(MessageProcessingTaskMapper::class.java)
            val task = mapper.selectById(taskId) ?: return@execute false
            if (task.sessionId != sessionId || task.status != MessageTaskStatus.PENDING.value) return@execute false
            val config = JsonParser.parseString(task.executionConfig).asJsonObject
            config.add("_message", JsonObject().apply {
                addProperty("content", content)
                add("attachments", jsonArrayOf(attachments))
                add("attachment_items", attachmentItemsForIds(session, sessionId, attachments))
            })
            task.executionConfig = config.toString()
            mapper.updateById(task) == 1
        }

    data class MessageEventPage(
        val events: List<MessageEventRecord>,
        val hasMore: Boolean,
        val nextBeforeId: Long?,
    )

    fun subagentHistoryEvents(sessionId: Long, agentId: String, maxRuns: Int?): List<MessageEventRecord> = AgentDatabase.execute { session ->
        val query=QueryWrapper<com.lhstack.tools.db.entity.MessageEventEntity>()
            .eq("session_id",sessionId).eq("event_type","subagent").eq("status","completed")
            .apply("json_extract(context, '$.agent_id') = {0}",agentId).orderByDesc("id")
        if(maxRuns!=null)query.last("limit ${maxRuns.also {require(it>0)}}")
        val runs=session.getMapper(com.lhstack.tools.db.mapper.MessageEventMapper::class.java).selectList(query).reversed()
        if(runs.isEmpty())return@execute emptyList()
        val ids=runs.map {requireNotNull(it.id)}
        val children=session.getMapper(com.lhstack.tools.db.mapper.MessageEventMapper::class.java).selectList(
            QueryWrapper<com.lhstack.tools.db.entity.MessageEventEntity>().eq("session_id",sessionId).`in`("parent_event_id",ids).orderByAsc("id")
        )
        (runs+children).sortedBy {it.id}.map {toRecord(it,true)}
    }

    fun listMessageEvents(
        sessionId: Long,
        beforeId: Long? = null,
        limit: Int = 80,
        includeContext: Boolean = false,
    ): List<MessageEventRecord> = listMessageEventsPage(sessionId, beforeId, limit, includeContext).events

    fun listMessageEventsPage(
        sessionId: Long,
        beforeId: Long? = null,
        limit: Int = 80,
        includeContext: Boolean = false,
    ): MessageEventPage = AgentDatabase.execute { session ->
        require(limit in 1..200) { "事件分页 limit 必须在 1..=200" }
        val sql = buildString {
            append("select id from message_events where session_id=? and ifnull(parent_event_id, 0)=0 and not (event_type='model_reply' and event_id='final')")
            if (beforeId != null) append(" and id < ?")
            append(" order by id desc limit ?")
        }
        val candidateRootIds = session.connection.prepareStatement(sql).use { statement ->
            statement.setLong(1, sessionId)
            var index = 2
            if (beforeId != null) statement.setLong(index++, beforeId)
            statement.setInt(index, limit + 1)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getLong(1))
                }
            }
        }
        val hasMore = candidateRootIds.size > limit
        val rootIds = candidateRootIds.take(limit).asReversed()
        MessageEventPage(
            events = eventsForRootIds(session, sessionId, rootIds, includeContext),
            hasMore = hasMore,
            nextBeforeId = rootIds.firstOrNull()?.takeIf { hasMore },
        )
    }

    fun eventsAfter(sessionId: Long, afterId: Long, includeContext: Boolean = false): List<MessageEventRecord> =
        AgentDatabase.execute { session ->
            val rootIds = session.connection.prepareStatement(
                "select id from message_events where session_id=? and ifnull(parent_event_id, 0)=0 and id > ? and not (event_type='model_reply' and event_id='final') order by id"
            ).use { statement ->
                statement.setLong(1, sessionId)
                statement.setLong(2, afterId)
                statement.executeQuery().use { rows ->
                    val ids = mutableListOf<Long>()
                    while (rows.next()) ids += rows.getLong(1)
                    ids
                }
            }
            eventsForRootIds(session, sessionId, rootIds, includeContext)
        }

    fun messageEvent(id: Long, includeContext: Boolean): MessageEventRecord? = AgentDatabase.execute { session ->
        session.getMapper(MessageEventMapper::class.java).selectById(id)?.let { toRecord(it, includeContext) }
    }

    fun messageEventIdForTurn(sessionId: Long, turnId: String): Long? = AgentDatabase.execute { session ->
        session.getMapper(MessageEventMapper::class.java).selectOne(
            QueryWrapper<MessageEventEntity>()
                .eq("session_id", sessionId)
                .eq("turn_id", turnId)
                .`in`("event_type", MessageEventType.USER_MESSAGE.value, MessageEventType.RUNTIME_DELIVERY.value)
                .orderByAsc("id")
                .last("limit 1"),
        )?.id
    }

    fun messageEventsForTurn(sessionId: Long, turnId: String, includeContext: Boolean): List<MessageEventRecord> =
        AgentDatabase.execute { session ->
            session.getMapper(MessageEventMapper::class.java).selectList(
                QueryWrapper<MessageEventEntity>()
                    .eq("session_id", sessionId)
                    .eq("turn_id", turnId)
                    .orderByAsc("id"),
            ).map { toRecord(it, includeContext) }
        }

    internal fun assembledHistoryEvents(
        sessionId: Long,
        currentTurnId: String? = null,
    ): List<MessageEventRecord> = AgentDatabase.execute { session ->
        val config = sessionConfig(session, sessionId)
        val snapshot = config.get("model_snapshot")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val maxRounds = config.get("max_history_rounds")?.takeIf { it.isJsonPrimitive }?.asLong?.takeIf { it > 0 }
        val toolRetention = snapshot.get("execution_params")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.get("tool_call_retention_rounds")
            ?.takeIf { it.isJsonPrimitive }
            ?.asLong
        session.getMapper(MessageEventMapper::class.java).selectContextHistoryEvents(
            sessionId,
            currentTurnId,
            maxRounds,
            toolRetention,
        ).map { toRecord(it, true) }
    }

    internal fun messageContextStatus(sessionId: Long, config: JsonObject): JsonObject = AgentDatabase.execute { session ->
        val compactionId = runningCompactionId(session, sessionId)
        JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("session_type", "coding")
            addProperty("compacted_through_event_id", compactedThroughEventId(config))
            add("token_usage", com.lhstack.tools.llm.Usage.withoutAttribution(config.get("token_usage")?.takeIf { it.isJsonObject } ?: JsonObject()))
            add("compaction_id", compactionId?.let { com.google.gson.JsonPrimitive(it) } ?: com.google.gson.JsonNull.INSTANCE)
            addProperty("compaction_status", if (compactionId == null) "idle" else "running")
            config.get("coding_compaction_summary")?.takeIf { it.isJsonPrimitive }?.let { add("compaction_summary", it) }
        }
    }

    fun codingCompactionEvents(sessionId: Long): List<MessageEventRecord> = AgentDatabase.execute { session ->
        val boundary = compactedThroughEventId(sessionConfig(session, sessionId))
        session.getMapper(MessageEventMapper::class.java).selectList(
            QueryWrapper<MessageEventEntity>()
                .eq("session_id", sessionId)
                .gt("id", boundary)
                .`in`("event_type", MessageEventType.USER_MESSAGE.value, MessageEventType.APPEND_MESSAGE.value, MessageEventType.MODEL_REPLY.value, MessageEventType.TOOL_CALL.value, MessageEventType.RUNTIME_DELIVERY.value)
                .apply("ifnull(parent_event_id, 0) = 0")
                .orderByAsc("id"),
        ).map { toRecord(it, true) }.filterNot { it.eventType == MessageEventType.MODEL_REPLY && it.eventId == "final" }
    }

    fun autoCompactionHistory(sessionId: Long, turnId: String): List<MessageEventRecord> = AgentDatabase.execute { session ->
        val boundary = compactedThroughEventId(sessionConfig(session, sessionId))
        val first = currentTurnFirstEventId(session, sessionId, turnId)
        require(boundary < first) { "历史压缩水位与当前 Coding 轮冲突" }
        session.getMapper(MessageEventMapper::class.java).selectList(
            QueryWrapper<MessageEventEntity>()
                .eq("session_id", sessionId).gt("id", boundary).lt("id", first)
                .`in`("event_type", MessageEventType.USER_MESSAGE.value, MessageEventType.APPEND_MESSAGE.value,
                    MessageEventType.MODEL_REPLY.value, MessageEventType.TOOL_CALL.value, MessageEventType.RUNTIME_DELIVERY.value)
                .apply("ifnull(parent_event_id, 0) = 0").orderByAsc("id"),
        ).map { toRecord(it, true) }.filterNot { it.eventType == MessageEventType.MODEL_REPLY && it.eventId == "final" }
    }

    private fun currentTurnFirstEventId(session: SqlSession, sessionId: Long, turnId: String): Long =
        session.getMapper(MessageEventMapper::class.java).selectOne(
            QueryWrapper<MessageEventEntity>().eq("session_id", sessionId).eq("turn_id", turnId)
                .`in`("event_type", MessageEventType.USER_MESSAGE.value, MessageEventType.RUNTIME_DELIVERY.value).orderByAsc("id").last("limit 1"),
        )?.id ?: error("当前 Coding 轮没有用户消息")

    fun startAutoCompaction(task: PendingMessageTask, before: Long, forced: Boolean): Long = AgentDatabase.execute { session ->
        startAutoCompaction(session, task, before, forced)
    }

    internal fun startAutoCompaction(session: SqlSession, task: PendingMessageTask, before: Long, forced: Boolean): Long {
        requireAutoCompactionTask(session, task)
        return insertEvent(session, NewMessageEvent(
            sessionId = task.sessionId,
            turnId = task.turnId,
            status = MessageEventStatus.RUNNING,
            eventType = MessageEventType.AUTO_COMPACTION,
            eventId = UUID.randomUUID().toString(),
            summary = "正在自动压缩上下文",
            context = JsonObject().apply {
                addProperty("trigger", if (forced) "provider_context_limit" else "context_budget")
                addProperty("estimated_tokens_before", before)
            },
        ))
    }

    fun endAutoCompaction(
        task: PendingMessageTask, eventId: Long, status: MessageEventStatus, title: String, detail: String?,
    ): Boolean = AgentDatabase.execute { session -> endAutoCompaction(session, task, eventId, status, title, detail) }

    internal fun endAutoCompaction(
        session: SqlSession, task: PendingMessageTask, eventId: Long, status: MessageEventStatus, title: String, detail: String?,
    ): Boolean {
        val event = runningAutoCompactionEvent(session, task, eventId) ?: return false
        val context = parseObject(event.context).apply { detail?.let { addProperty("detail", it) } }
        finishAutoCompactionEvent(session, event, status, title, context)
        return true
    }

    private fun runningAutoCompactionEvent(session: SqlSession, task: PendingMessageTask, eventId: Long): MessageEventEntity? =
        session.getMapper(MessageEventMapper::class.java).selectById(eventId)?.takeIf {
            it.sessionId == task.sessionId && it.turnId == task.turnId &&
                it.eventType == MessageEventType.AUTO_COMPACTION.value && it.status == MessageEventStatus.RUNNING.value
        }

    private fun finishAutoCompactionEvent(
        session: SqlSession, event: MessageEventEntity, status: MessageEventStatus, title: String, context: JsonObject,
    ) {
        event.status = status.value
        event.summary = title
        event.context = context.toString()
        event.revision += 1
        session.getMapper(MessageEventMapper::class.java).updateById(event)
        touchSession(session, event.sessionId)
    }

    private fun requireAutoCompactionTask(session: SqlSession, task: PendingMessageTask) {
        val active = session.getMapper(MessageProcessingTaskMapper::class.java).selectById(task.id)
        check(active?.sessionId == task.sessionId && active.turnId == task.turnId && active.status == MessageTaskStatus.PROCESSING.value) {
            "Coding 任务已结束，无法自动压缩"
        }
    }

    /** 校验任务归属和水位、通知、摘要落库在同一短事务；不会跨过正在执行的轮。 */
    fun publishAutoCompaction(
        task: PendingMessageTask,
        agentId: Long,
        eventId: Long,
        expectedBoundary: Long,
        through: Long?,
        historySummary: String?,
        taskSummary: String?,
        after: Long,
        modelLogId: Long?,
        usage: JsonElement?,
        checkCancelled: () -> Unit,
    ): Long = AgentDatabase.execute { session ->
        publishAutoCompaction(session, task, agentId, eventId, expectedBoundary, through, historySummary, taskSummary,
            after, modelLogId, usage, checkCancelled)
    }

    internal fun publishAutoCompaction(
        session: SqlSession,
        task: PendingMessageTask,
        agentId: Long,
        eventId: Long,
        expectedBoundary: Long,
        through: Long?,
        historySummary: String?,
        taskSummary: String?,
        after: Long,
        modelLogId: Long?,
        usage: JsonElement?,
        checkCancelled: () -> Unit,
    ): Long {
        checkCancelled()
        require((through == null) == historySummary.isNullOrBlank()) { "历史摘要必须与压缩水位一起提交" }
        requireAutoCompactionTask(session, task)
        val event = checkNotNull(runningAutoCompactionEvent(session, task, eventId)) { "自动压缩事件已结束或删除" }
        val boundary = compactedThroughEventId(sessionConfig(session, task.sessionId))
        check(boundary == expectedBoundary && (through == null ||
            through > boundary && through < currentTurnFirstEventId(session, task.sessionId, task.turnId))) {
            "Coding 历史已变化，无法提交自动压缩结果"
        }
        val before = parseObject(event.context).get("estimated_tokens_before").asLong
        val compactionId = createContextCompaction(session, task.sessionId, agentId, before)
        return completeContextCompaction(session, compactionId, task.sessionId, through, historySummary, after, modelLogId, usage,
            taskSummary, autoEvent = event).also { checkCancelled() }
    }

    fun createContextCompaction(sessionId: Long, agentId: Long, estimatedTokensBefore: Long): Long = AgentDatabase.execute { session ->
        require(!hasActiveMessageTasks(session, sessionId)) { "会话正在处理消息，无法压缩" }
        createContextCompaction(session, sessionId, agentId, estimatedTokensBefore)
    }

    private fun createContextCompaction(session: SqlSession, sessionId: Long, agentId: Long, estimatedTokensBefore: Long): Long {
        val mapper = session.getMapper(ContextCompactionMapper::class.java)
        val running = mapper.selectList(
            QueryWrapper<ContextCompactionEntity>()
                .eq("session_id", sessionId)
                .eq("status", "running"),
        )
        require(running.isEmpty()) { "当前 Coding 会话正在压缩上下文" }
        val entity = ContextCompactionEntity().apply {
            this.sessionType = "coding"
            this.sessionId = sessionId
            this.agentId = agentId
            this.status = "running"
            this.estimatedTokensBefore = estimatedTokensBefore.coerceAtLeast(0)
        }
        mapper.insert(entity)
        return entity.id ?: throw IllegalStateException("context_compactions 写入后未获得 id")
    }

    fun completeContextCompaction(
        compactionId: Long,
        sessionId: Long,
        compactedThroughEventId: Long,
        summary: String,
        estimatedTokensAfter: Long,
        modelLogId: Long?,
        usage: JsonElement?,
    ): Long = AgentDatabase.execute { session ->
        completeContextCompaction(session, compactionId, sessionId, compactedThroughEventId, summary,
            estimatedTokensAfter, modelLogId, usage)
    }

    private fun completeContextCompaction(
        session: SqlSession,
        compactionId: Long,
        sessionId: Long,
        compactedThroughEventId: Long?,
        summary: String?,
        estimatedTokensAfter: Long,
        modelLogId: Long?,
        usage: JsonElement?,
        taskSummary: String? = null,
        autoEvent: MessageEventEntity? = null,
    ): Long {
        val noticeSummary = listOfNotNull(summary, taskSummary).joinToString("\n\n")
        require(noticeSummary.isNotBlank()) { "上下文压缩摘要不能为空" }
        val mapper = session.getMapper(ContextCompactionMapper::class.java)
        val entity = mapper.selectById(compactionId) ?: throw IllegalStateException("压缩记录 `$compactionId` 不存在")
        require(entity.status == "running") { "压缩记录 `$compactionId` 不在 running 状态" }
        entity.status = "completed"
        entity.summary = noticeSummary
        entity.estimatedTokensAfter = estimatedTokensAfter.coerceAtLeast(0)
        entity.modelLogId = modelLogId
        entity.completedAt = nowText()
        mapper.updateById(entity)
        val notice = (autoEvent?.let { parseObject(it.context) } ?: JsonObject()).apply {
            addProperty("summary", noticeSummary)
            addProperty("content", noticeSummary)
            compactedThroughEventId?.let { addProperty("compacted_through_event_id", it) }
            if (autoEvent != null) {
                addProperty("compaction_id", compactionId)
                addProperty("estimated_tokens_after", estimatedTokensAfter)
            } else {
                add("extra", JsonObject().apply {
                    addProperty("type", "compaction_notice")
                    addProperty("delivery_receiver", "user")
                })
            }
            usage?.takeUnless { it.isJsonNull }?.let { add("usage", it) }
        }
        val noticeId = if (autoEvent != null) {
            finishAutoCompactionEvent(session, autoEvent, MessageEventStatus.COMPLETED, "自动压缩上下文完成", notice)
            checkNotNull(autoEvent.id)
        } else {
            insertEvent(session, NewMessageEvent(
                sessionId = sessionId,
                turnId = "compaction-$compactionId",
                status = MessageEventStatus.COMPLETED,
                eventType = MessageEventType.COMPACTION_NOTICE,
                eventId = compactionId.toString(),
                summary = MessageEventSupport.latestSummary(noticeSummary),
                context = notice,
            ))
        }
        if (compactedThroughEventId != null) {
            val sessionMapper = session.getMapper(ChatSessionMapper::class.java)
            val chat = sessionMapper.selectById(sessionId) ?: throw IllegalStateException("会话 `$sessionId` 不存在")
            val config = parseObject(chat.config)
            config.addProperty("coding_compacted_through_event_id", compactedThroughEventId)
            config.addProperty("coding_compaction_summary", summary)
            chat.config = config.toString()
            sessionMapper.updateById(chat)
        }
        return noticeId
    }

    fun failContextCompaction(compactionId: Long, error: String): Long = AgentDatabase.execute { session ->
        failContextCompaction(session, compactionId, error)
    }

    fun hasActiveMessageTasks(sessionId: Long): Boolean = AgentDatabase.execute { session -> hasActiveMessageTasks(session, sessionId) }

    private fun hasActiveMessageTasks(session: SqlSession, sessionId: Long): Boolean =
        session.getMapper(MessageProcessingTaskMapper::class.java).selectCount(
            QueryWrapper<MessageProcessingTaskEntity>()
                .eq("session_id", sessionId)
                .`in`("status", MessageTaskStatus.PENDING.value, MessageTaskStatus.PROCESSING.value),
        ) > 0

    fun runningContextCompactionId(sessionId: Long): Long? = AgentDatabase.execute { session ->
        runningCompactionId(session, sessionId)
    }

    fun turnHasModelOutput(sessionId: Long, turnId: String): Boolean = AgentDatabase.execute { session ->
        session.getMapper(MessageEventMapper::class.java).selectList(
            QueryWrapper<MessageEventEntity>()
                .eq("session_id", sessionId)
                .eq("turn_id", turnId)
                .`in`("event_type", MessageEventType.MODEL_REASONING.value, MessageEventType.MODEL_REPLY.value, MessageEventType.TOOL_CALL.value),
        ).any { event ->
            if (event.eventType == MessageEventType.TOOL_CALL.value) return@any true
            val context = parseObject(event.context)
            listOf("text", "response", "reasoning", "reasoning_content").any { key ->
                context.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.isNotEmpty() == true
            }
        }
    }

    fun clearSession(sessionId: Long) = AgentDatabase.execute { session ->
        session.getMapper(MessageProcessingTaskMapper::class.java).delete(
            QueryWrapper<MessageProcessingTaskEntity>().eq("session_id", sessionId),
        )
        session.getMapper(MessageAppendItemMapper::class.java).delete(
            QueryWrapper<MessageAppendItemEntity>().eq("session_id", sessionId),
        )
        deleteMessageEventGraph(session, sessionId)
        session.getMapper(MessageAttachmentMapper::class.java).delete(
            QueryWrapper<MessageAttachmentEntity>().eq("session_id", sessionId),
        )
        session.getMapper(ContextCompactionMapper::class.java).delete(
            QueryWrapper<ContextCompactionEntity>().eq("session_id", sessionId),
        )
        val mapper = session.getMapper(ChatSessionMapper::class.java)
        val entity = mapper.selectById(sessionId) ?: return@execute
        val json = com.google.gson.JsonParser.parseString(entity.config).asJsonObject
        json.add("token_usage", com.google.gson.JsonObject())
        json.remove("coding_compacted_through_event_id")
        json.remove("coding_compaction_summary")
        entity.config = json.toString()
        mapper.updateById(entity)
        Unit
    }

    fun deleteDiagnosticEvent(sessionId: Long, eventId: Long): Boolean =
        AgentDatabase.execute { session -> deleteDiagnosticEvent(session, sessionId, eventId) }

    /** 仅删除当前会话的诊断叶子事件，不影响任务终态或模型日志。 */
    internal fun deleteDiagnosticEvent(session: SqlSession, sessionId: Long, eventId: Long): Boolean =
        session.getMapper(MessageEventMapper::class.java).deleteDiagnosticEvent(sessionId, eventId) == 1

    fun deleteMessageTurn(sessionId: Long, turnId: String): Boolean = AgentDatabase.execute { deleteMessageTurn(it, sessionId, turnId) }

    internal fun deleteMessageTurn(session: SqlSession, sessionId: Long, turnId: String): Boolean {
        val eventMapper = session.getMapper(MessageEventMapper::class.java)
        val events = eventMapper.selectList(
            QueryWrapper<MessageEventEntity>().eq("session_id", sessionId).eq("turn_id", turnId),
        )
        if (events.isEmpty()) return false
        session.getMapper(MessageProcessingTaskMapper::class.java).delete(
            QueryWrapper<MessageProcessingTaskEntity>().eq("session_id", sessionId).eq("turn_id", turnId),
        )
        session.getMapper(MessageAppendItemMapper::class.java).delete(
            QueryWrapper<MessageAppendItemEntity>().eq("session_id", sessionId).eq("turn_id", turnId),
        )
        session.getMapper(MessageProcessingTaskMapper::class.java).selectList(
            QueryWrapper<MessageProcessingTaskEntity>().eq("session_id", sessionId)
                .apply("json_extract(execution_config, '$._source_turn_id') = {0}", turnId),
        ).filter { it.status == MessageTaskStatus.PENDING.value }.forEach { continuation ->
            session.getMapper(MessageProcessingTaskMapper::class.java).deleteById(continuation.id)
        }
        deleteMessageEventGraph(session, sessionId, turnId)
        return true
    }

    private fun deleteMessageEventGraph(session: org.apache.ibatis.session.SqlSession, sessionId: Long, turnId: String? = null) {
        val sql = if (turnId == null) {
            """
            delete from message_events
            where session_id=?
              and id not in (
                select parent_event_id from (
                  select parent_event_id from message_events
                  where session_id=? and parent_event_id is not null
                )
              )
            """.trimIndent()
        } else {
            """
            delete from message_events
            where session_id=?
              and turn_id=?
              and id not in (
                select parent_event_id from (
                  select parent_event_id from message_events
                  where session_id=? and turn_id=? and parent_event_id is not null
                )
              )
            """.trimIndent()
        }
        session.connection.prepareStatement(sql).use { statement ->
            while (true) {
                statement.clearParameters()
                if (turnId == null) {
                    statement.setLong(1, sessionId)
                    statement.setLong(2, sessionId)
                } else {
                    statement.setLong(1, sessionId)
                    statement.setString(2, turnId)
                    statement.setLong(3, sessionId)
                    statement.setString(4, turnId)
                }
                if (statement.executeUpdate() == 0) break
            }
        }
        val remaining = session.getMapper(MessageEventMapper::class.java).selectCount(
            QueryWrapper<MessageEventEntity>().eq("session_id", sessionId).apply {
                if (turnId != null) eq("turn_id", turnId)
            },
        )
        if (remaining > 0) {
            throw IllegalStateException("清空消息事件失败：仍有 $remaining 条事件因 parent_event_id 外键无法删除")
        }
    }

    fun sessionAttachments(sessionId: Long): List<MessageAttachmentRecord> = AgentDatabase.execute { session ->
        session.getMapper(MessageAttachmentMapper::class.java).selectList(QueryWrapper<MessageAttachmentEntity>().eq("session_id",sessionId)).map(::toAttachmentRecord)
    }

        fun listAttachmentsByIds(sessionId: Long, ids: List<Long>): List<MessageAttachmentRecord> =
        AgentDatabase.execute { session ->
            if (ids.isEmpty()) return@execute emptyList()
            session.getMapper(MessageAttachmentMapper::class.java).selectList(
                QueryWrapper<MessageAttachmentEntity>()
                    .eq("session_id", sessionId)
                    .`in`("id", ids),
            ).map(::toAttachmentRecord)
        }

    fun createAttachment(
        sessionId: Long,
        fileName: String,
        contentType: String,
        size: Long,
        path: String,
        kind: String,
        textPreview: String?,
        metadata: JsonObject,
    ): Long = AgentDatabase.execute { session ->
        val entity = MessageAttachmentEntity().apply {
            this.sessionId = sessionId
            this.fileName = fileName
            this.contentType = contentType
            this.size = size
            this.path = path
            this.kind = kind
            this.textPreview = textPreview
            this.metadata = metadata.toString()
        }
        session.getMapper(MessageAttachmentMapper::class.java).insert(entity)
        entity.id ?: throw IllegalStateException("message_attachments 写入后未获得 id")
    }

    fun sessionConfig(sessionId: Long): JsonObject = AgentDatabase.execute { session ->
        val entity = session.getMapper(ChatSessionMapper::class.java).selectById(sessionId)
            ?: throw IllegalArgumentException("消息会话 `$sessionId` 不存在")
        parseObject(entity.config)
    }


    private fun eventsForRootIds(
        session: SqlSession,
        sessionId: Long,
        rootIds: List<Long>,
        includeContext: Boolean,
    ): List<MessageEventRecord> {
        if (rootIds.isEmpty()) return emptyList()
        val placeholders = rootIds.joinToString(",") { "?" }
        val columns = if (includeContext) {
            "id,parent_event_id,session_id,turn_id,status,event_type,event_id,summary,context,revision,created_at,updated_at"
        } else {
            "id,parent_event_id,session_id,turn_id,status,event_type,event_id,summary,revision,created_at,updated_at"
        }
        val sql = """
            select $columns from message_events
            where session_id=?
              and not (event_type='model_reply' and event_id='final')
              and (
                id in ($placeholders)
                or parent_event_id in ($placeholders)
                or (
                  event_type in ('user_message','append_message')
                  and turn_id in (select turn_id from message_events where session_id=? and id in ($placeholders))
                )
              )
            order by id
        """.trimIndent()
        return session.connection.prepareStatement(sql).use { statement ->
            var index = 1
            statement.setLong(index++, sessionId)
            repeat(2) { rootIds.forEach { id -> statement.setLong(index++, id) } }
            statement.setLong(index++, sessionId)
            rootIds.forEach { id -> statement.setLong(index++, id) }
            statement.executeQuery().use { rows ->
                val events = mutableListOf<MessageEventRecord>()
                while (rows.next()) events += eventFromRow(rows, includeContext)
                events
            }
        }
    }

    private fun eventFromRow(rows: java.sql.ResultSet, includeContext: Boolean): MessageEventRecord {
        val contextIndex = if (includeContext) 9 else null
        val offset = if (includeContext) 1 else 0
        return MessageEventRecord(
            id = rows.getLong(1),
            parentEventId = rows.getLong(2).takeUnless { rows.wasNull() },
            sessionId = rows.getLong(3),
            turnId = rows.getString(4),
            status = MessageEventStatus.from(rows.getString(5)),
            eventType = MessageEventType.from(rows.getString(6)),
            eventId = rows.getString(7),
            summary = rows.getString(8),
            context = contextIndex?.let { index -> rows.getString(index) }?.let(::parseObject),
            revision = rows.getInt(9 + offset),
            createdAt = rows.getString(10 + offset),
            updatedAt = rows.getString(11 + offset),
        )
    }

    private fun insertEvent(session: SqlSession, event: NewMessageEvent): Long {
        val mapper = session.getMapper(MessageEventMapper::class.java)
        val existing = findEvent(session, event.sessionId, event.turnId, event.parentEventId, event.eventType, event.eventId)
        val context = eventContextWithTokenBudget(session, event.sessionId, event.eventType, event.context)
        if (existing != null) {
            existing.status = event.status.value
            existing.summary = event.summary
            existing.context = context.toString()
            existing.revision += 1
            mapper.updateById(existing)
            touchSession(session, event.sessionId)
            return existing.id!!
        }
        val entity = MessageEventEntity().apply {
            parentEventId = event.parentEventId
            sessionId = event.sessionId
            turnId = event.turnId
            status = event.status.value
            eventType = event.eventType.value
            eventId = event.eventId
            summary = event.summary
            this.context = context.toString()
        }
        mapper.insert(entity)
        touchSession(session, event.sessionId)
        return entity.id ?: throw IllegalStateException("message_events 写入后未获得 id")
    }

    private fun findEvent(
        session: SqlSession,
        sessionId: Long,
        turnId: String,
        parentEventId: Long?,
        eventType: MessageEventType,
        eventId: String,
    ): MessageEventEntity? = session.getMapper(MessageEventMapper::class.java).selectList(
        QueryWrapper<MessageEventEntity>()
            .eq("session_id", sessionId)
            .eq("turn_id", turnId)
            .eq("event_type", eventType.value)
            .eq("event_id", eventId),
    ).firstOrNull { it.parentEventId == parentEventId }

    private fun eventContextWithTokenBudget(
        session: SqlSession,
        sessionId: Long,
        eventType: MessageEventType,
        value: JsonObject,
    ): JsonObject = MessageEventTokenSupport.reestimate(
        context = value,
        eventType = eventType.value,
        ratio = historyTokenRatio(session, sessionId),
    )

    fun historyTokenRatio(sessionId: Long): Double = AgentDatabase.execute { session ->
        historyTokenRatio(sessionConfig(session, sessionId))
    }

    private fun historyTokenRatio(session: SqlSession, sessionId: Long): Double =
        historyTokenRatio(sessionConfig(session, sessionId))

    private fun historyTokenRatio(config: JsonObject): Double {
        val snapshot = config.get("model_snapshot")?.takeIf { it.isJsonObject }?.asJsonObject
        return ModelParams.configuredHistoryTokenRatio(snapshot?.get("execution_params"))
    }

    private fun taskExecutionConfig(
        session: SqlSession,
        sessionId: Long,
        content: String,
        attachments: List<Long>,
        executionConfig: JsonObject,
    ): JsonObject {
        val config = executionConfig.deepCopy()
        config.add("_message", JsonObject().apply {
            addProperty("content", content)
            add("attachments", jsonArrayOf(attachments))
            add("attachment_items", attachmentItemsForIds(session, sessionId, attachments))
        })
        return config
    }

    private fun attachmentItemsForIds(session: SqlSession, sessionId: Long, ids: List<Long>): JsonArray {
        if (ids.isEmpty()) return JsonArray()
        val records = session.getMapper(MessageAttachmentMapper::class.java).selectList(
            QueryWrapper<MessageAttachmentEntity>().eq("session_id", sessionId).`in`("id", ids),
        )
        require(records.size == ids.size) { "消息包含无效附件" }
        return JsonArray().apply {
            records.sortedBy { ids.indexOf(it.id) }.forEach { record ->
                add(JsonObject().apply {
                    addProperty("id", record.id)
                    addProperty("file_name", record.fileName)
                    addProperty("content_type", record.contentType)
                    addProperty("size", record.size)
                    addProperty("kind", record.kind)
                    addProperty("path", record.path)
                    addProperty("created_at", record.createdAt.orEmpty())
                })
            }
        }
    }

    private fun countAttachments(session: SqlSession, sessionId: Long, ids: List<Long>): Long =
        session.getMapper(MessageAttachmentMapper::class.java).selectCount(
            QueryWrapper<MessageAttachmentEntity>().eq("session_id", sessionId).`in`("id", ids),
        )

    private fun touchSession(session: SqlSession, sessionId: Long) {
        session.getMapper(ChatSessionMapper::class.java).update(
            null,
            UpdateWrapper<ChatSessionEntity>().eq("id", sessionId).set("updated_at", nowText()),
        )
    }

    private fun toRecord(entity: MessageEventEntity, includeContext: Boolean): MessageEventRecord =
        MessageEventRecord(
            id = entity.id!!,
            parentEventId = entity.parentEventId,
            sessionId = entity.sessionId,
            turnId = entity.turnId,
            status = MessageEventStatus.from(entity.status),
            eventType = MessageEventType.from(entity.eventType),
            eventId = entity.eventId,
            summary = entity.summary,
            context = if (includeContext) parseObject(entity.context) else null,
            revision = entity.revision,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )

    private fun toAttachmentRecord(entity: MessageAttachmentEntity): MessageAttachmentRecord =
        MessageAttachmentRecord(
            id = entity.id!!,
            sessionId = entity.sessionId,
            fileName = entity.fileName,
            contentType = entity.contentType,
            size = entity.size,
            path = entity.path,
            kind = entity.kind,
            textPreview = entity.textPreview,
            metadata = parseObject(entity.metadata),
            createdAt = entity.createdAt,
        )

    internal fun recoverAutoCompactionEvents(session: SqlSession) {
        session.getMapper(MessageEventMapper::class.java).selectList(
            QueryWrapper<MessageEventEntity>().eq("event_type", MessageEventType.AUTO_COMPACTION.value)
                .eq("status", MessageEventStatus.RUNNING.value),
        ).forEach { event ->
            val context = parseObject(event.context).apply { addProperty("detail", "服务重启时自动压缩未完成") }
            finishAutoCompactionEvent(session, event, MessageEventStatus.FAILED, "自动压缩失败", context)
        }
    }

    private fun recoverContextCompactions(session: SqlSession) {
        val mapper = session.getMapper(ContextCompactionMapper::class.java)
        mapper.selectList(QueryWrapper<ContextCompactionEntity>().eq("status", "running")).forEach { entity ->
            failContextCompaction(session, entity.id ?: return@forEach, "服务重启时上下文压缩未完成")
        }
    }

    private fun failContextCompaction(session: SqlSession, compactionId: Long, error: String): Long {
        val mapper = session.getMapper(ContextCompactionMapper::class.java)
        val entity = mapper.selectById(compactionId) ?: throw IllegalStateException("压缩记录 `$compactionId` 不存在")
        if (entity.status != "running") return 0
        entity.status = "failed"
        entity.error = error
        entity.completedAt = nowText()
        mapper.updateById(entity)
        val sessionId = entity.sessionId
        val notice = JsonObject().apply {
            addProperty("summary", error)
            addProperty("content", error)
            addProperty("error", error)
            add("extra", JsonObject().apply {
                addProperty("type", "compaction_notice")
                addProperty("delivery_receiver", "user")
                addProperty("result", "failed")
            })
        }
        return insertEvent(
            session,
            NewMessageEvent(
                sessionId = sessionId,
                turnId = "compaction-$compactionId",
                status = MessageEventStatus.FAILED,
                eventType = MessageEventType.COMPACTION_NOTICE,
                eventId = "$compactionId-failed",
                summary = MessageEventSupport.latestSummary("上下文压缩失败：$error"),
                context = notice,
            ),
        )
    }

    private fun compactedThroughEventId(config: JsonObject): Long =
        config.get("coding_compacted_through_event_id")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L

    private fun runningCompactionId(session: SqlSession, sessionId: Long): Long? =
        session.getMapper(ContextCompactionMapper::class.java).selectList(
            QueryWrapper<ContextCompactionEntity>()
                .eq("session_id", sessionId)
                .eq("status", "running")
                .orderByDesc("id")
                .last("limit 1"),
        ).firstOrNull()?.id

    private fun sessionConfig(session: SqlSession, sessionId: Long): JsonObject {
        val entity = session.getMapper(ChatSessionMapper::class.java).selectById(sessionId)
            ?: throw IllegalStateException("会话 `$sessionId` 不存在")
        return parseObject(entity.config)
    }

    private fun parseObject(raw: String): JsonObject {
        val parsed = JsonParser.parseString(raw)
        require(parsed.isJsonObject) { "JSON 必须是 object" }
        return parsed.asJsonObject
    }

    private fun parseLongArray(raw: String): List<Long> {
        val parsed = JsonParser.parseString(raw)
        require(parsed.isJsonArray) { "附件列表必须是 JSON array" }
        return parsed.asJsonArray.mapNotNull { it.takeIf { item -> item.isJsonPrimitive }?.asLong }
    }

    private fun jsonArrayOf(ids: List<Long>): JsonArray = JsonArray().apply { ids.forEach(::add) }

    private fun nowText(): String = LocalDateTime.now().toString().replace('T', ' ')
}
