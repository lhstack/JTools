package com.lhstack.tools.db

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AgentSchemaManagerTest {

    @Test
    fun `new database creates current schema and default prompt`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.autoCommit = false
            AgentSchemaManager.apply(connection, File("agent.db"))

            assertEquals(AgentDatabaseVersion.CURRENT_SCHEMA_VERSION, schemaVersion(connection))
            assertTrue(tableExists(connection, "message_sessions"))
            assertEquals(1, countDefaultPrompts(connection))
        }
    }

    @Test
    fun `unversioned database is wiped by sql and rebuilt`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.execute("pragma foreign_keys = on")
                statement.execute("create table providers (id integer primary key, name text)")
                statement.execute("create table models (id integer primary key, provider_id integer references providers(id))")
                statement.execute("create table agents (id integer primary key, model_id integer references models(id))")
                statement.execute("create table chat_sessions (id integer primary key, model_id integer references models(id))")
                statement.execute("insert into providers(id, name) values (1, 'p')")
                statement.execute("insert into models(id, provider_id) values (1, 1)")
                statement.execute("insert into agents(id, model_id) values (1, 1)")
                statement.execute("insert into chat_sessions(id, model_id) values (1, 1)")
                connection.commit()
            }

            AgentSchemaManager.apply(connection, File("agent.db"))

            assertEquals(AgentDatabaseVersion.CURRENT_SCHEMA_VERSION, schemaVersion(connection))
            assertFalse(tableExists(connection, "chat_sessions"))
            assertTrue(tableExists(connection, "message_sessions"))
            assertEquals(0, countRows(connection, "models"))
            assertEquals(1, countDefaultPrompts(connection))
        }
    }

    @Test
    fun `unversioned schema with parent table first still rebuilds when autoCommit is false`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.execute("pragma foreign_keys = on")
                statement.execute("create table agents (id integer primary key, name text)")
                statement.execute(
                    "create table context_compactions (id integer primary key, agent_id integer references agents(id) on delete restrict)",
                )
                statement.execute("insert into agents(id, name) values (1, 'a')")
                statement.execute("insert into context_compactions(id, agent_id) values (1, 1)")
                connection.commit()
            }

            AgentSchemaManager.apply(connection, File("agent.db"))

            assertEquals(AgentDatabaseVersion.CURRENT_SCHEMA_VERSION, schemaVersion(connection))
            assertTrue(tableExists(connection, "message_sessions"))
            assertEquals(0, countRows(connection, "agents"))
        }
    }

    @Test
    fun `unversioned schema should be rebuilt`() {
        assertTrue(AgentDatabaseVersion.shouldRebuildSchema(0))
        assertFalse(AgentDatabaseVersion.shouldRebuildSchema(1))
        assertFailsWith<IllegalStateException> {
            AgentDatabaseVersion.shouldRebuildSchema(3)
        }
    }

    @Test
    fun `newer database schema version fails explicitly`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.execute("pragma user_version = 3")
                connection.commit()
            }

            assertFailsWith<IllegalStateException> {
                AgentSchemaManager.apply(connection, File("agent.db"))
            }

            assertEquals(3, schemaVersion(connection))
        }
    }

    @Test
    fun `current schema version preserves existing data`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.autoCommit = false
            AgentSchemaManager.apply(connection, File("agent.db"))
            connection.createStatement().use { statement ->
                statement.execute(
                    "insert into global_config(key, value) values ('test.key', 'test.value')",
                )
                connection.commit()
            }

            AgentSchemaManager.apply(connection, File("agent.db"))

            assertEquals(AgentDatabaseVersion.CURRENT_SCHEMA_VERSION, schemaVersion(connection))
            connection.prepareStatement("select value from global_config where key = ?").use { statement ->
                statement.setString(1, "test.key")
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("test.value", rows.getString(1))
                }
            }
        }
    }

    @Test
    fun `both known legacy prompts upgrade in place without changing custom prompts or references`() = withExistingPromptTable { connection ->
        val legacy = legacyPrompt(2)
        insertPrompt(connection, 11, legacyPrompt(1))
        insertPrompt(connection, 12, legacy)
        insertPrompt(connection, 13, "$legacy\n")
        insertPrompt(connection, 14, legacy, "自定义模板")
        connection.createStatement().use {
            it.execute("insert into agents(name, prompt_id) values ('existing-agent', 12)")
        }
        val original = promptRows(connection)
        connection.commit()

        AgentSchemaManager.apply(connection, File("agent.db"))

        val upgraded = promptRows(connection)
        assertEquals(original.keys, upgraded.keys)
        for (id in listOf(11, 12)) {
            val before = original.getValue(id)
            val after = upgraded.getValue(id)
            assertEquals(before.copy(preamble = DefaultPromptTemplate.CONTENT, updatedAt = after.updatedAt), after)
            assertNotEquals(before.updatedAt, after.updatedAt)
        }
        assertEquals(original.getValue(13), upgraded.getValue(13))
        assertEquals(original.getValue(14), upgraded.getValue(14))
        connection.createStatement().use { statement ->
            statement.executeQuery("select prompt_id from agents where name = 'existing-agent'").use { rows ->
                assertTrue(rows.next())
                assertEquals(12, rows.getInt(1))
            }
            statement.execute("""
                create trigger prohibit_repeat_prompt_upgrade before update on prompt_templates
                begin select raise(FAIL, 'template was updated again'); end
            """.trimIndent())
        }
        connection.commit()

        AgentSchemaManager.apply(connection, File("agent.db"))

        assertEquals(upgraded, promptRows(connection))
    }

    @Test
    fun `existing database does not restore a deleted default prompt`() = withExistingPromptTable { connection ->
        AgentSchemaManager.apply(connection, File("agent.db"))

        assertTrue(promptRows(connection).isEmpty())
    }

    @Test
    fun `prompt upgrade error rolls back the database change`() = withExistingPromptTable { connection ->
        insertPrompt(connection, 11, legacyPrompt(1))
        insertPrompt(connection, 12, legacyPrompt(2))
        connection.createStatement().use { statement ->
            // RAISE(FAIL) leaves the write in the transaction; apply must roll it back.
            statement.execute("""
                create trigger reject_prompt_upgrade after update on prompt_templates
                begin select raise(FAIL, 'prompt upgrade failed'); end
            """.trimIndent())
        }
        val original = promptRows(connection)
        connection.commit()

        val failure = assertFailsWith<SQLException> { AgentSchemaManager.apply(connection, File("agent.db")) }

        assertContains(failure.message.orEmpty(), "prompt upgrade failed")
        assertEquals(original, promptRows(connection))
    }

    private fun withExistingPromptTable(test: (Connection) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.autoCommit = false
            AgentSchemaManager.apply(connection, File("agent.db"))
            connection.createStatement().use { it.execute("delete from prompt_templates") }
            connection.commit()
            test(connection)
        }
    }

    private fun legacyPrompt(version: Int): String = checkNotNull(
        javaClass.getResourceAsStream("/prompts/coding-default-legacy-v$version.md"),
    ).bufferedReader(Charsets.UTF_8).use { it.readText() }.replace("\r\n", "\n").removeSuffix("\n")

    private fun insertPrompt(connection: Connection, id: Int, preamble: String, name: String = DefaultPromptTemplate.NAME) {
        connection.prepareStatement(
            """
            insert into prompt_templates(id, name, preamble, created_at, updated_at)
            values (?, ?, ?, '2000-01-01 00:00:00', '2000-01-02 00:00:00')
            """.trimIndent(),
        ).use { statement ->
            statement.setInt(1, id)
            statement.setString(2, name)
            statement.setString(3, preamble)
            statement.executeUpdate()
        }
    }

    private data class PromptRow(val name: String, val preamble: String, val createdAt: String, val updatedAt: String)

    private fun promptRows(connection: Connection): Map<Int, PromptRow> =
        connection.createStatement().use { statement ->
            statement.executeQuery("select id, name, preamble, created_at, updated_at from prompt_templates").use { rows ->
                buildMap {
                    while (rows.next()) {
                        put(rows.getInt(1), PromptRow(rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5)))
                    }
                }
            }
        }

    private fun schemaVersion(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("pragma user_version").use { rows ->
                assertTrue(rows.next())
                rows.getInt(1)
            }
        }

    private fun databaseObjectExists(connection: Connection, objectName: String, objectType: String): Boolean =
        connection.prepareStatement(
            "select count(*) from sqlite_master where type = ? and name = ?",
        ).use { statement ->
            statement.setString(1, objectType)
            statement.setString(2, objectName)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getInt(1) == 1
            }
        }

    private fun tableExists(connection: Connection, tableName: String): Boolean =
        connection.prepareStatement(
            "select count(*) from sqlite_master where type = 'table' and name = ?",
        ).use { statement ->
            statement.setString(1, tableName)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getInt(1) == 1
            }
        }

    private fun countRows(connection: Connection, tableName: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("select count(*) from $tableName").use { rows ->
                assertTrue(rows.next())
                rows.getInt(1)
            }
        }

    private fun countDefaultPrompts(connection: Connection): Int =
        connection.prepareStatement(
            "select count(*) from prompt_templates where name = ? and preamble = ?",
        ).use { statement ->
            statement.setString(1, DefaultPromptTemplate.NAME)
            statement.setString(2, DefaultPromptTemplate.CONTENT)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getInt(1)
            }
        }
}
