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
        val content = DefaultPromptTemplate.CONTENT
        assertTrue(content.startsWith("# 通用编码任务执行规则\n\n## 工具使用原则\n"))
        assertTrue(content.contains("不把查找或读取 `AGENTS.md` 作为例行启动步骤"))
        assertTrue(content.contains("### 2.1 初始化 AGENTS.md"))
        assertTrue(content.contains("### 2.2 更新 AGENTS.md"))
        assertTrue(content.contains("要求暂存不等于授权提交，要求提交不等于授权推送"))
        assertTrue(content.contains("必须在根因所属层修复问题，不得在当前层掩盖上游错误"))
        assertTrue(content.contains("禁止静默失败、伪造成功或通过局部补丁绕过真实问题"))
        assertTrue(content.endsWith("如果本次任务没有产生需要长期记录的项目级变化，明确说明：本轮无需更新 AGENTS.md。"))
    }
}
