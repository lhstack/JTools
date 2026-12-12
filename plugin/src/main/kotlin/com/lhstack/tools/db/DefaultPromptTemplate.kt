package com.lhstack.tools.db

import java.sql.Connection

/** 内置提示词的初始写入，以及已知旧正文的精确升级。 */
internal object DefaultPromptTemplate {
    const val NAME = "工程任务执行规范（默认）"

    val CONTENT: String by lazy { readPrompt("coding-default.md") }

    private val legacyContents: List<String> by lazy {
        listOf(readPrompt("coding-default-legacy-v1.md"), readPrompt("coding-default-legacy-v2.md"))
    }

    fun insert(connection: Connection) {
        connection.prepareStatement(
            "insert into prompt_templates(name, preamble) values (?, ?)",
        ).use { statement ->
            statement.setString(1, NAME)
            statement.setString(2, CONTENT)
            check(statement.executeUpdate() == 1) { "Default prompt template was not inserted" }
        }
    }

    fun upgradeLegacy(connection: Connection) {
        connection.prepareStatement(
            """
            update prompt_templates
            set preamble = ?, updated_at = CURRENT_TIMESTAMP
            where name = ? and preamble in (?, ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, CONTENT)
            statement.setString(2, NAME)
            legacyContents.forEachIndexed { index, content -> statement.setString(index + 3, content) }
            statement.executeUpdate()
        }
    }

    private fun readPrompt(fileName: String): String {
        val path = "/prompts/$fileName"
        val resource = checkNotNull(DefaultPromptTemplate::class.java.getResourceAsStream(path)) {
            "Missing built-in prompt resource: $path"
        }
        // 与原 Kotlin 字符串的换行一致，保留正文中的缩进和空白。
        return resource.bufferedReader(Charsets.UTF_8).use { it.readText() }.replace("\r\n", "\n").removeSuffix("\n")
    }
}
