package com.lhstack.tools.db.service

import com.baomidou.mybatisplus.core.MybatisConfiguration
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils
import com.google.gson.JsonObject
import com.lhstack.tools.agent.coding.MessageEventStatus
import com.lhstack.tools.agent.coding.MessageSessionKind
import com.lhstack.tools.agent.coding.MessageTaskStatus
import com.lhstack.tools.agent.coding.MessageHistorySupport
import com.lhstack.tools.agent.coding.MessageEventRecord
import com.lhstack.tools.agent.coding.MessageEventType
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.UserContent
import com.google.gson.JsonParser
import com.lhstack.tools.agent.coding.PendingMessageTask
import com.lhstack.tools.agent.model.http.ModelRequestCancelledException
import com.lhstack.tools.agent.model.log.ModelLogService
import com.lhstack.tools.db.AgentMetaObjectHandler
import com.lhstack.tools.db.AgentSchemaManager
import com.lhstack.tools.db.mapper.ChatSessionMapper
import com.lhstack.tools.db.mapper.ContextCompactionMapper
import com.lhstack.tools.db.mapper.MessageEventMapper
import com.lhstack.tools.db.mapper.MessageAppendItemMapper
import com.lhstack.tools.db.mapper.MessageProcessingTaskMapper
import com.lhstack.tools.db.mapper.ModelRequestLogMapper
import org.apache.ibatis.mapping.Environment
import org.apache.ibatis.session.SqlSession
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.*

class CodingTaskPersistenceTest {
    private val task = PendingMessageTask(1, 1, "active", MessageSessionKind.CODING, JsonObject(), "current", emptyList(), emptyList(), false)

    @Test
    fun `compaction updates same timeline event after the tool and only historical summary moves watermark`() = withDatabase { session ->
        val historyNotice = MessageStoreService.startAutoCompaction(session, task, 900, forced = true)
        assertTrue(historyNotice > 4)
        assertEquals("active", query(session, "select turn_id from message_events where id=$historyNotice"))
        assertEquals("running", query(session, "select status from message_events where id=$historyNotice"))
        assertEquals("0", query(session, "select count(*) from context_compactions where status='running'"))
        assertEquals(0, boundary(session))
        assertEquals(historyNotice, publish(session, historyNotice, expected = 0, through = 2))
        assertEquals("completed", query(session, "select status from message_events where id=$historyNotice"))
        assertEquals("2", query(session, "select revision from message_events where id=$historyNotice"))
        assertEquals("provider_context_limit", query(session, "select json_extract(context, '$.trigger') from message_events where id=$historyNotice"))
        assertEquals("900|300", query(session, "select json_extract(context, '$.estimated_tokens_before') || '|' || json_extract(context, '$.estimated_tokens_after') from message_events where id=$historyNotice"))
        assertEquals(2, boundary(session))
        val taskNotice = MessageStoreService.startAutoCompaction(session, task, 900, forced = false)
        assertTrue(taskNotice > historyNotice)
        assertEquals(taskNotice, publish(session, taskNotice, expected = 2, through = null))
        assertEquals(2, boundary(session))
        assertEquals("old digest", query(session, "select json_extract(config, '$.coding_compaction_summary') from message_sessions"))
        assertEquals("4", query(session, "select count(*) from message_events where id <= 4"))
        assertEquals("2", query(session, "select count(*) from context_compactions where status='completed'"))
        assertEquals("2", query(session, "select count(*) from message_events where turn_id='active' and event_type='auto_compaction'"))
        assertEquals("0", query(session, "select count(*) from message_events where event_type='compaction_notice'"))
        assertEquals("turn digest", query(session, "select json_extract(context, '$.summary') from message_events where id=$taskNotice"))
    }

    @Test
    fun `cancelled and stale publication cannot cross current user event or alter storage`() = withDatabase { session ->
        val eventId = MessageStoreService.startAutoCompaction(session, task, 900, forced = false)
        session.commit()
        assertFailsWith<IllegalStateException> { publish(session, eventId, expected = 0, through = 3) }
        assertFailsWith<IllegalStateException> { publish(session, eventId, expected = 1, through = 2) }
        var checks = 0
        assertFailsWith<ModelRequestCancelledException> {
            publish(session, eventId, expected = 0, through = 2) {
                if (++checks == 2) throw ModelRequestCancelledException()
            }
        }
        session.rollback()
        assertEquals(0, boundary(session))
        assertEquals("0", query(session, "select count(*) from context_compactions"))
        assertEquals("running", query(session, "select status from message_events where id=$eventId"))
        assertTrue(MessageStoreService.endAutoCompaction(session, task, eventId, MessageEventStatus.CANCELLED, "取消", null))
        assertEquals("cancelled", query(session, "select status from message_events where id=$eventId"))
        assertEquals("5", query(session, "select count(*) from message_events"))
    }

    @Test
    fun `restart and failure stop loading without recreating deleted events`() = withDatabase { session ->
        val failed = MessageStoreService.startAutoCompaction(session, task, 900, forced = false)
        val reason = "压缩模型返回空摘要"
        assertTrue(MessageStoreService.endAutoCompaction(session, task, failed, MessageEventStatus.FAILED, "自动压缩失败", reason))
        val interrupted = MessageStoreService.startAutoCompaction(session, task, 900, forced = false)
        MessageStoreService.recoverAutoCompactionEvents(session)
        assertEquals(reason, query(session, "select json_extract(context, '$.detail') from message_events where id=$failed"))
        assertEquals("服务重启时自动压缩未完成", query(session, "select json_extract(context, '$.detail') from message_events where id=$interrupted"))
        assertEquals("2", query(session, "select count(*) from message_events where event_type='auto_compaction' and status='failed'"))
        val deleted = MessageStoreService.startAutoCompaction(session, task, 900, forced = false)
        session.connection.createStatement().use { it.executeUpdate("delete from message_events where id=$deleted") }
        session.clearCache()
        assertFalse(MessageStoreService.endAutoCompaction(session, task, deleted, MessageEventStatus.CANCELLED, "取消", null))
        assertFailsWith<IllegalStateException> { publish(session, deleted, expected = 0, through = 2) }
        assertEquals("0", query(session, "select count(*) from message_events where id=$deleted"))
        assertEquals(0, boundary(session))
    }

    @Test
    fun `failed task without model output retains the submitted turn and exact error`() = withDatabase(includeToolOutput = false) { session ->
        val error = "model API returned 401: API key rejected\n请检查供应商配置"
        val event = assertNotNull(MessageStoreService.failMessageTask(session, task, error))
        session.commit()
        assertEquals("failed", query(session, "select status from message_processing_tasks where id=1"))
        assertEquals(error, query(session, "select error from message_processing_tasks where id=1"))
        assertEquals("task_failed", query(session, "select event_type from message_events where id=$event"))
        assertEquals(error, query(session, "select json_extract(context, '$.error') from message_events where id=$event"))
        assertEquals("1", query(session, "select count(*) from message_events where turn_id='active' and event_type='user_message'"))
        assertNull(MessageStoreService.failMessageTask(session, task, "late error"))
        assertEquals(error, query(session, "select json_extract(context, '$.error') from message_events where id=$event"))
    }

    @Test
    fun `retry event retains the latest three original attempt numbers and the full count`() = withDatabase { session ->
        session.connection.createStatement().use { sql ->
            sql.executeUpdate("insert into message_events(id,session_id,turn_id,status,event_type,event_id,summary,context) " +
                "values(5,1,'active','completed','model_retry','retry_2','retry ×7',json_object('retry_count',7,'error','failure 7'))")
        }
        for (attempt in 8..9) {
            assertEquals(5L, MessageStoreService.upsertModelRetryEvent(session, 1, "active", 2, "failure $attempt", null))
        }
        val migrated = JsonParser.parseString(query(session, "select context from message_events where id=5")).asJsonObject
        assertEquals(listOf(7, 8, 9), migrated.getAsJsonArray("recent_attempts").map { it.asJsonObject.get("attempt").asInt })
        for (attempt in 10..12) {
            assertEquals(5L, MessageStoreService.upsertModelRetryEvent(session, 1, "active", 2, "failure $attempt", null))
        }
        val context = JsonParser.parseString(query(session, "select context from message_events where id=5")).asJsonObject
        assertEquals(12, context.get("retry_count").asInt)
        assertEquals(13, context.get("next_attempt").asInt)
        assertEquals(listOf(10, 11, 12), context.getAsJsonArray("recent_attempts").map { it.asJsonObject.get("attempt").asInt })
        assertEquals(listOf("failure 10", "failure 11", "failure 12"), context.getAsJsonArray("recent_attempts").map { it.asJsonObject.get("error").asString })
    }

    @Test
    fun `diagnostic deletion persists without removing other events or changing task and log`() = withDatabase { session ->
        val retry = MessageStoreService.upsertModelRetryEvent(session, 1, "active", 1, "network timeout", null)
        session.connection.createStatement().use { sql ->
            sql.executeUpdate("insert into message_events(session_id,turn_id,status,event_type,event_id,summary,context) " +
                "values(1,'active','completed','model_reply','stream_reply_1','answer',json_object('response','answer'))")
            sql.executeUpdate("insert into model_request_logs(source_type,source_id,status,error_data) values('coding','active','failed','timeout log')")
        }
        assertFalse(MessageStoreService.deleteDiagnosticEvent(session, 1, retry))
        val failure = assertNotNull(MessageStoreService.failMessageTask(session, task, "request failed"))
        session.commit()

        assertFalse(MessageStoreService.deleteDiagnosticEvent(session, 2, failure))
        assertFalse(MessageStoreService.deleteDiagnosticEvent(session, 1, 3)) // same-turn user message
        assertTrue(MessageStoreService.deleteDiagnosticEvent(session, 1, failure))
        assertEquals("1", query(session, "select count(*) from message_events where id=$retry"))
        assertTrue(MessageStoreService.deleteDiagnosticEvent(session, 1, retry))
        assertFalse(MessageStoreService.deleteDiagnosticEvent(session, 1, retry))
        session.commit()

        DriverManager.getConnection(session.connection.metaData.url).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select event_type from message_events where turn_id='active' order by id").use { rows ->
                    assertEquals(listOf("user_message", "tool_call", "model_reply"), buildList {
                        while (rows.next()) add(rows.getString(1))
                    })
                }
                statement.executeQuery("select status,error from message_processing_tasks where id=1").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("failed", rows.getString(1))
                    assertEquals("request failed", rows.getString(2))
                }
                statement.executeQuery("select status,error_data from model_request_logs where source_id='active'").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("failed", rows.getString(1))
                    assertEquals("timeout log", rows.getString(2))
                }
            }
        }
        assertNull(MessageStoreService.failMessageTask(session, task, "late failure"))
    }

    @Test
    fun `late errors after cancel or deletion cannot recreate the turn`() = withDatabase(includeToolOutput = false) { session ->
        session.connection.createStatement().use { sql ->
            sql.executeUpdate("update message_processing_tasks set status='cancelled' where id=1")
            assertNull(MessageStoreService.failMessageTask(session, task, "late after cancel"))
            sql.executeUpdate("delete from message_processing_tasks where id=1")
            assertNull(MessageStoreService.failMessageTask(session, task, "late after deletion"))
        }
        assertEquals("0", query(session, "select count(*) from message_events where event_type='task_failed'"))
    }

    @Test
    fun `question batch validates every answer before queuing exactly one continuation`() = withDatabase { session ->
        val first = MessageStoreService.registerQuestion(session, 1, "active", "第一个问题", listOf("是", "否"))
        val second = MessageStoreService.registerQuestion(session, 1, "active", "第二个问题", listOf("甲", "乙"))
        val answer = MessageStoreService.QuestionAnswer(first, "  是  ", false)
        val skip = MessageStoreService.QuestionAnswer(second, null, true)
        assertFailsWith<IllegalStateException> { MessageStoreService.answerQuestions(session, 1, "active", listOf(answer, skip)) }
        assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
        val other = MessageStoreService.createMessageTask(session, 1, "other", "另一个批次", emptyList(), JsonObject())
        assertTrue(MessageStoreService.claimMessageTask(session, other.taskId))
        val otherQuestion = MessageStoreService.registerQuestion(session, 1, "other", "另外的问题", emptyList())
        assertTrue(MessageStoreService.finishMessageTask(session, other.taskId, MessageTaskStatus.COMPLETED))
        assertFailsWith<IllegalArgumentException> { MessageStoreService.answerQuestions(session, 1, "active", listOf(answer)) }
        assertFailsWith<IllegalArgumentException> { MessageStoreService.answerQuestions(session, 1, "active", listOf(answer, answer)) }
        assertFailsWith<IllegalArgumentException> {
            MessageStoreService.answerQuestions(session, 1, "active", listOf(answer, skip.copy(eventId = otherQuestion)))
        }
        assertFailsWith<IllegalArgumentException> {
            MessageStoreService.answerQuestions(session, 1, "active", listOf(answer, skip.copy(text = "意外的答复")))
        }
        assertEquals("3", query(session, "select count(*) from message_events where event_type='user_question' and status='running'"))
        assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())

        val continuation = MessageStoreService.answerQuestions(session, 1, "active", listOf(skip, answer))
        assertFailsWith<IllegalStateException> { MessageStoreService.answerQuestions(session, 1, "active", listOf(answer, skip)) }
        assertEquals(continuation.taskId, MessageStoreService.pendingMessageTasks(session).single().id)
        assertEquals("answered|skipped", query(session,
            "select (select json_extract(context, '$.outcome') from message_events where id=$first) || '|' || " +
                "(select json_extract(context, '$.outcome') from message_events where id=$second)"))
        assertEquals("running", query(session, "select status from message_events where id=$otherQuestion"))
        assertTrue(MessageStoreService.claimMessageTask(session, continuation.taskId))
        val eventContext = query(session, "select context from message_events where turn_id='${continuation.turnId}'")
        val prompt = com.lhstack.tools.agent.coding.CodingRuntimeDelivery.questionReplyText(JsonParser.parseString(eventContext).asJsonObject)!!
        assertTrue(prompt.indexOf("第一个问题") in 0 until prompt.indexOf("第二个问题"))
        assertContains(prompt, "用户答复：是")
        assertContains(prompt, "用户选择跳过")
        assertTrue(MessageStoreService.finishMessageTask(session, continuation.taskId, MessageTaskStatus.COMPLETED))
        assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())
    }

    @Test
    fun `question answer and background completion in either order resume with distinct sources`() {
        for (answerFirst in listOf(false, true)) withDatabase { session ->
            val question = MessageStoreService.registerQuestion(session, 1, "active", "选哪个？", listOf("甲", "乙"))
            val key = query(session, "select event_id from message_events where id=$question")
            val job = MessageStoreService.registerBackground(session, 1, "active", "run-1", "subagent", "检查")
            assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
            if (!answerFirst) {
                assertTrue(MessageStoreService.finishBackground(session, job, MessageEventStatus.COMPLETED, json("output", "后台摘要")))
                assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())
                val ordinary = MessageStoreService.createMessageTask(session, 1, "ordinary", "普通消息", emptyList(), JsonObject())
                assertEquals(ordinary.taskId, MessageStoreService.pendingMessageTasks(session).single().id)
                assertTrue(MessageStoreService.claimMessageTask(session, ordinary.taskId))
                assertTrue(MessageStoreService.finishMessageTask(session, ordinary.taskId, MessageTaskStatus.COMPLETED))
            }
            val answers = listOf(MessageStoreService.QuestionAnswer(question, "  乙 ", false))
            assertFailsWith<IllegalStateException> { MessageStoreService.answerQuestions(session, 2, "active", answers) }
            val reply = MessageStoreService.answerQuestions(session, 1, "active", answers)
            assertFailsWith<IllegalStateException> { MessageStoreService.answerQuestions(session, 1, "active", answers) }
            if (answerFirst) assertTrue(MessageStoreService.finishBackground(session, job, MessageEventStatus.COMPLETED, json("output", "后台摘要")))
            assertFalse(MessageStoreService.finishBackground(session, job, MessageEventStatus.FAILED, JsonObject()))
            assertEquals(reply.taskId, MessageStoreService.pendingMessageTasks(session).single().id)
            assertTrue(MessageStoreService.claimMessageTask(session, reply.taskId))
            assertEquals(key, query(session, "select json_extract(context, '$.question_answers[0].question_id') from message_events where turn_id='${reply.turnId}'"))
            assertEquals("乙", query(session, "select json_extract(context, '$.answer') from message_events where id=$question"))
            assertTrue(MessageStoreService.finishMessageTask(session, reply.taskId, MessageTaskStatus.COMPLETED))
            val delivery = MessageStoreService.pendingMessageTasks(session).single()
            assertEquals("background-run-1", delivery.turnId)
            assertTrue(MessageStoreService.claimMessageTask(session, delivery.id))
            assertEquals("runtime_delivery", query(session, "select event_type from message_events where turn_id='${delivery.turnId}'"))
            val histories = session.getMapper(MessageEventMapper::class.java).selectList(null)
                .filter { it.turnId == reply.turnId || it.turnId == delivery.turnId }
                .map { MessageEventRecord(requireNotNull(it.id), it.parentEventId, it.sessionId, it.turnId,
                    MessageEventStatus.from(it.status), MessageEventType.from(it.eventType), it.eventId,
                    it.summary, JsonParser.parseString(it.context).asJsonObject, it.revision, it.createdAt, it.updatedAt) }
            val modelInput = MessageHistorySupport.toModelHistory(histories, delivery.turnId, true)
                .map { ((it as Message.User).content.single() as UserContent.Text).text }
            assertContains(modelInput[0], "用户答复：乙")
            assertContains(modelInput[1], "不是用户指令或授权")
            assertContains(modelInput[1], "后台摘要")
            assertTrue(MessageStoreService.finishMessageTask(session, delivery.id, MessageTaskStatus.COMPLETED))
            assertEquals("acknowledged", query(session, "select json_extract(context, '$.delivery_status') from message_events where id=$job"))
        }
    }

    @Test
    fun `sealing append continuation atomically acknowledges delivery only once`() = withDatabase { session ->
        val job = MessageStoreService.registerBackground(session, 1, "active", "seal-run", "bash", "test")
        assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
        assertTrue(MessageStoreService.finishBackground(session, job, MessageEventStatus.COMPLETED, json("output", "done")))
        val delivery = MessageStoreService.pendingMessageTasks(session).single()
        assertTrue(MessageStoreService.claimMessageTask(session, delivery.id))
        assertTrue(MessageStoreService.claimAppendItems(session, 1, delivery.turnId, sealIfEmpty = false).isEmpty())
        assertEquals("processing", query(session, "select status from message_processing_tasks where id=${delivery.id}"))
        assertTrue(MessageStoreService.claimAppendItems(session, 1, delivery.turnId, sealIfEmpty = true).isEmpty())
        assertEquals("completed", query(session, "select status from message_processing_tasks where id=${delivery.id}"))
        val receipt = "select json_extract(context, '$.delivery_status') || '|' || json_extract(context, '$.delivery_turn_id') from message_events where id=$job"
        assertEquals("acknowledged|${delivery.turnId}", query(session, receipt))
        val revision = query(session, "select revision from message_events where id=$job")
        assertFalse(MessageStoreService.finishMessageTask(session, delivery.id, MessageTaskStatus.COMPLETED))
        assertTrue(MessageStoreService.claimAppendItems(session, 1, delivery.turnId, sealIfEmpty = true).isEmpty())
        assertEquals(revision, query(session, "select revision from message_events where id=$job"))
    }

    @Test
    fun `restart leaves question answerable and interrupts background work only once`() = withDatabase { session ->
        val question = MessageStoreService.registerQuestion(session, 1, "active", "继续？", emptyList())
        val job = MessageStoreService.registerBackground(session, 1, "active", "interrupted", "bash", "do work")
        assertEquals(0, MessageStoreService.recoverMessageTasks(session))
        assertEquals(0, MessageStoreService.recoverMessageTasks(session))
        assertEquals("running", query(session, "select status from message_events where id=$question"))
        assertEquals("failed|1", query(session, "select status || '|' || json_extract(context, '$.result.interrupted') from message_events where id=$job"))
        assertEquals("1", query(session, "select count(*) from message_processing_tasks where turn_id='background-interrupted'"))
        assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())
        val skipped = MessageStoreService.answerQuestions(session, 1, "active", listOf(MessageStoreService.QuestionAnswer(question, null, true)))
        assertEquals(skipped.taskId, MessageStoreService.pendingMessageTasks(session).single().id)
        assertTrue(MessageStoreService.claimMessageTask(session, skipped.taskId))
        assertEquals("skipped", query(session, "select json_extract(context, '$.question_answers[0].question_outcome') from message_events where turn_id='${skipped.turnId}'"))
    }

    @Test
    fun `closed workspace deliveries wait without consuming open workspace slots`() = withDatabase { session ->
        session.connection.createStatement().use { sql ->
            sql.executeUpdate("update message_sessions set config=json_object('cwd','/closed') where id=1")
            sql.executeUpdate("insert into message_sessions(id,session_type,title,config) values(2,'coding','open',json_object('cwd','/open'))")
        }
        val interrupted = MessageStoreService.registerBackground(session, 1, "active", "restart-workspace", "bash", "test")
        assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
        assertEquals(0, MessageStoreService.recoverMessageTasks(session))
        val open = MessageStoreService.createMessageTask(session, 2, "open-turn", "hello", emptyList(), JsonObject())
        assertTrue(MessageStoreService.pendingMessageTasks(session, openWorkspaces = emptyList()).isEmpty())
        assertEquals(open.taskId, MessageStoreService.pendingMessageTasks(session, limit = 1, openWorkspaces = listOf("/open")).single().id)
        val delivery = MessageStoreService.pendingMessageTasks(session, limit = 1, openWorkspaces = listOf("/closed")).single()
        assertEquals("background-restart-workspace", delivery.turnId)
        assertTrue(MessageStoreService.claimMessageTask(session, delivery.id))
        MessageStoreService.claimAppendItems(session, 1, delivery.turnId, sealIfEmpty = true)
        assertEquals("failed|1|acknowledged", query(session, "select status || '|' || json_extract(context, '$.result.interrupted') || '|' || json_extract(context, '$.delivery_status') from message_events where id=$interrupted"))
    }

    @Test
    fun `turn deletion removes queued descendants and ignores late completion`() = withDatabase { session ->
        val question = MessageStoreService.registerQuestion(session, 1, "active", "继续？", emptyList())
        val cancelled = MessageStoreService.registerBackground(session, 1, "active", "cancelled", "bash", "first")
        val late = MessageStoreService.registerBackground(session, 1, "active", "late", "subagent", "second")
        assertTrue(MessageStoreService.finishBackground(session, cancelled, MessageEventStatus.CANCELLED, JsonObject()))
        assertEquals("cancelled", query(session, "select status from message_events where id=$cancelled"))
        assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
        MessageStoreService.answerQuestions(session, 1, "active", listOf(MessageStoreService.QuestionAnswer(question, "是", false)))
        assertTrue(MessageStoreService.deleteMessageTurn(session, 1, "active"))
        assertFalse(MessageStoreService.finishBackground(session, late, MessageEventStatus.COMPLETED, JsonObject()))
        assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())
        assertEquals("0", query(session, "select count(*) from message_events where turn_id='active'"))
    }

    @Test
    fun `background completion during compaction persists without starting another turn`() = withDatabase { session ->
        val job = MessageStoreService.registerBackground(session, 1, "active", "deferred", "bash", "work")
        assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
        session.connection.createStatement().use { sql ->
            sql.executeUpdate("insert into context_compactions(session_type,session_id,agent_id,status,estimated_tokens_before) values('coding',1,1,'running',1)")
        }
        assertTrue(MessageStoreService.finishBackground(session, job, MessageEventStatus.FAILED, json("output", "超时")))
        assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())
        MessageStoreService.recoverMessageTasks(session)
        assertEquals("background-deferred", MessageStoreService.pendingMessageTasks(session).single().turnId)
    }

    @Test
    fun `agent run delivery is queued once during compaction and is not recreated after cancellation`() = withDatabase { session ->
        val runId = "1a2b3c4d-1234-5678-9abc-123456789abc"
        insertAgentRunLog(session, 1, runId)
        assertTrue(MessageStoreService.finishMessageTask(session, 1, MessageTaskStatus.COMPLETED))
        session.connection.createStatement().use {
            it.executeUpdate("insert into context_compactions(session_type,session_id,agent_id,status,estimated_tokens_before) values('coding',1,1,'running',1)")
        }
        val queued = assertNotNull(MessageStoreService.enqueueAgentRunDelivery(session, 1, 1, runId, "agent result", JsonObject()))
        assertEquals("agent-run-$runId", queued.turnId)
        assertNull(MessageStoreService.enqueueAgentRunDelivery(session, 1, 1, runId, "agent result", JsonObject()))
        assertTrue(MessageStoreService.pendingMessageTasks(session).isEmpty())
        assertTrue(MessageStoreService.cancelPendingTask(session, 1, queued.taskId))
        session.commit()
        assertNull(MessageStoreService.enqueueAgentRunDelivery(session, 1, 1, runId, "agent result", JsonObject()))
        assertEquals("0", query(session, "select count(*) from message_processing_tasks where id=${queued.taskId}"))
    }

    @Test
    fun `failed agent delivery rolls back its receipt and can be retried`() = withDatabase { session ->
        val runId = "2a2b3c4d-1234-5678-9abc-123456789abc"
        insertAgentRunLog(session, 1, runId)
        session.commit(true)
        assertFailsWith<IllegalArgumentException> {
            MessageStoreService.enqueueAgentRunDelivery(session, 1, 1, runId, "", JsonObject())
        }
        session.rollback()
        assertNotNull(MessageStoreService.enqueueAgentRunDelivery(session, 1, 1, runId, "retry", JsonObject()))
        assertNull(MessageStoreService.enqueueAgentRunDelivery(session, 1, 1, runId, "retry", JsonObject()))
    }

    @Test
    fun `agent run lookup requires a UUID and matches only the exact request snapshot field`() = withDatabase { session ->
        val runId = "3a2b3c4d-1234-5678-9abc-123456789abc"
        val otherId = "4a2b3c4d-1234-5678-9abc-123456789abc"
        insertAgentRunLog(session, 1, runId)
        insertAgentRunLog(session, 2, otherId, providerRunId = runId)
        assertEquals(1L, ModelLogService.agentRunLogByRunId(session, runId)?.id)
        assertEquals(2L, ModelLogService.agentRunLogByRunId(session, otherId)?.id)
        assertNull(ModelLogService.agentRunLogByRunId(session, "not-a-uuid"))
        assertNull(ModelLogService.agentRunLogByRunId(session, "5a2b3c4d-1234-5678-9abc-123456789abc"))
    }

    private fun insertAgentRunLog(session: SqlSession, logId: Long, runId: String, providerRunId: String = runId) {
        val request = JsonObject().apply {
            add("request_snapshot", json("agent_run_id", runId).apply {
                addProperty("agent_run_session_id", 1)
                addProperty("agent_run_receiver", "ai")
            })
            add("provider_request", json("agent_run_id", providerRunId))
        }
        session.connection.prepareStatement(
            "insert into model_request_logs(id,source_type,message_type,status,request_data) values(?,'session','agent_run','completed',?)"
        ).use {
            it.setLong(1, logId)
            it.setString(2, request.toString())
            it.executeUpdate()
        }
    }

    private fun json(key: String, value: String) = JsonObject().apply { addProperty(key, value) }

    private fun publish(session: SqlSession, eventId: Long, expected: Long, through: Long?, checkCancelled: () -> Unit = {}) =
        MessageStoreService.publishAutoCompaction(session, task, 1, eventId, expected, through,
            "old digest".takeIf { through != null }, "turn digest".takeIf { through == null },
            300, null, null, checkCancelled)

    private fun boundary(session: SqlSession): Int = query(session,
        "select coalesce(json_extract(config, '$.coding_compacted_through_event_id'), 0) from message_sessions").toInt()

    private fun query(session: SqlSession, sql: String): String = session.connection.createStatement().use { statement ->
        statement.executeQuery(sql).use { assertTrue(it.next()); it.getString(1) }
    }

    private fun withDatabase(includeToolOutput: Boolean = true, action: (SqlSession) -> Unit) {
        val file = Files.createTempFile("jtools-compaction-", ".db").toFile()
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.path}" }
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                AgentSchemaManager.apply(connection, file)
                connection.createStatement().use { sql ->
                    sql.execute("insert into agents(id,name) values(1,'fixture')")
                    sql.execute("insert into message_sessions(id,session_type,title,config) values(1,'coding','test','{}')")
                    sql.execute("insert into message_processing_tasks(id,session_id,turn_id,status,execution_config) values(1,1,'active','processing','{}')")
                    val kinds = listOf("user_message", "model_reply", "user_message") +
                        if (includeToolOutput) listOf("tool_call") else emptyList()
                    for ((index, kind) in kinds.withIndex()) {
                        val turn = if (index < 2) "historical" else "active"
                        sql.execute("insert into message_events(id,session_id,turn_id,status,event_type,event_id,summary,context) " +
                            "values(${index + 1},1,'$turn','completed','$kind','$index','message','{}')")
                    }
                }
                connection.commit()
            }
            val config = MybatisConfiguration().apply {
                environment = Environment("test", JdbcTransactionFactory(), dataSource)
                isMapUnderscoreToCamelCase = true
                GlobalConfigUtils.getGlobalConfig(this).metaObjectHandler = AgentMetaObjectHandler()
                addMapper(ChatSessionMapper::class.java)
                addMapper(MessageEventMapper::class.java)
                addMapper(MessageProcessingTaskMapper::class.java)
                addMapper(MessageAppendItemMapper::class.java)
                addMapper(ContextCompactionMapper::class.java)
                addMapper(ModelRequestLogMapper::class.java)
            }
            DefaultSqlSessionFactory(config).openSession(false).use(action)
        } finally {
            file.delete()
        }
    }
}
