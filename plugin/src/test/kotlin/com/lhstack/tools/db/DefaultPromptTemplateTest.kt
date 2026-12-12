package com.lhstack.tools.db

import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultPromptTemplateTest {
    @Test
    fun `default prompt is inserted as one complete template`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    create table prompt_templates (
                        id integer primary key autoincrement,
                        name text not null,
                        preamble text not null,
                        created_at text not null default (CURRENT_TIMESTAMP),
                        updated_at text not null default (CURRENT_TIMESTAMP)
                    )
                    """.trimIndent(),
                )
            }

            DefaultPromptTemplate.insert(connection)

            connection.createStatement().use { statement ->
                statement.executeQuery("select name, preamble from prompt_templates").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(DefaultPromptTemplate.NAME, rows.getString("name"))
                    assertEquals(DefaultPromptTemplate.CONTENT, rows.getString("preamble"))
                    assertFalse(rows.next())
                }
            }
        }
    }

    @Test
    fun `default prompt has the confirmed name and engineering rules`() {
        assertEquals("工程任务执行规范（默认）", DefaultPromptTemplate.NAME)
        assertTrue(DefaultPromptTemplate.CONTENT.contains("## 1. 任务启动"))
        assertTrue(DefaultPromptTemplate.CONTENT.contains("### 2.1 已存在 AGENTS.md"))
        assertTrue(DefaultPromptTemplate.CONTENT.contains("### 2.2 不存在 AGENTS.md"))
        assertTrue(DefaultPromptTemplate.CONTENT.contains("不得覆盖、重写或扩展已有内容"))
        assertTrue(DefaultPromptTemplate.CONTENT.contains("初始化阶段不得自动执行：\n- 依赖安装；\n- 完整构建；\n- 全量测试；"))
        assertTrue(DefaultPromptTemplate.CONTENT.contains("必须在根因所属层修复问题，不得在当前层掩盖上游错误"))
        assertTrue(DefaultPromptTemplate.CONTENT.contains("禁止静默失败、伪造成功或通过局部补丁绕过真实问题"))
        assertFalse(DefaultPromptTemplate.CONTENT.contains("私有方法种"))
    }
}
