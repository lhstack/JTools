package com.lhstack.tools.db.service

import com.baomidou.mybatisplus.core.MybatisConfiguration
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils
import com.google.gson.JsonObject
import com.lhstack.tools.agent.coding.MessageEventStatus
import com.lhstack.tools.agent.coding.MessageSessionKind
import com.lhstack.tools.agent.coding.PendingMessageTask
import com.lhstack.tools.agent.model.http.ModelRequestCancelledException
import com.lhstack.tools.db.AgentMetaObjectHandler
import com.lhstack.tools.db.AgentSchemaManager
import com.lhstack.tools.db.mapper.ChatSessionMapper
import com.lhstack.tools.db.mapper.ContextCompactionMapper
import com.lhstack.tools.db.mapper.MessageEventMapper
import com.lhstack.tools.db.mapper.MessageProcessingTaskMapper
import org.apache.ibatis.mapping.Environment
import org.apache.ibatis.session.SqlSession
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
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
    fun `late errors after cancel or deletion cannot recreate the turn`() = withDatabase(includeToolOutput = false) { session ->
        session.connection.createStatement().use { sql ->
            sql.executeUpdate("update message_processing_tasks set status='cancelled' where id=1")
            assertNull(MessageStoreService.failMessageTask(session, task, "late after cancel"))
            sql.executeUpdate("delete from message_processing_tasks where id=1")
            assertNull(MessageStoreService.failMessageTask(session, task, "late after deletion"))
        }
        assertEquals("0", query(session, "select count(*) from message_events where event_type='task_failed'"))
    }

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
                addMapper(ContextCompactionMapper::class.java)
            }
            DefaultSqlSessionFactory(config).openSession(false).use(action)
        } finally {
            file.delete()
        }
    }
}
