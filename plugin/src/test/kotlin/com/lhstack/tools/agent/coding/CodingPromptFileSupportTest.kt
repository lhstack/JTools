package com.lhstack.tools.agent.coding

import com.lhstack.tools.db.service.CodingEnvironmentConfig
import com.lhstack.tools.db.service.CodingEnvironmentService
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CodingPromptFileSupportTest {
    @Test
    fun `reads defaults from jtools home and project and skips missing and disabled entries`() {
        val root = Files.createTempDirectory("prompt-projects")
        try {
            val home = Files.createDirectories(root.resolve("home"))
            Files.writeString(home.resolve("AGENTS.md"), "not the default")
            Files.writeString(Files.createDirectories(home.resolve(".jtools")).resolve("AGENTS.md"), "user")
            val first = Files.createDirectory(root.resolve("first"))
            val second = Files.createDirectory(root.resolve("second"))
            Files.writeString(first.resolve("AGENTS.md"), "first")
            Files.writeString(second.resolve("AGENTS.md"), "second")
            val custom = Files.writeString(root.resolve("custom.md"), "outside")
            val user = PromptFileEntry("user-agents")
            val project = PromptFileEntry("project-agents")
            val attachment = CodingPromptFileSupport.custom(custom)
            val missing = CodingPromptFileSupport.custom(root.resolve("missing.md"))
            assertEquals(listOf("outside", "first", "user"), CodingPromptFileSupport.read(
                first, listOf(missing, attachment, project, user, attachment), home,
            ).map { it.second })
            assertEquals(listOf("second"), CodingPromptFileSupport.read(second, listOf(user.copy(enabled = false), project), home).map { it.second })
            Files.delete(custom)
            assertTrue(CodingPromptFileSupport.read(first, listOf(attachment), home).isEmpty())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `persisted entries keep their order flags and custom paths isolated by project root`() {
        val root = Files.createTempDirectory("prompt-state")
        try {
            val directory = root.resolve("jetbrains-config/coding-prompt-files")
            val first = Files.createDirectories(root.resolve("first/project"))
            val second = Files.createDirectories(root.resolve("second/project"))
            val firstState = CodingPromptFileSupport.stateFile(directory, first)
            val secondState = CodingPromptFileSupport.stateFile(directory, second)
            val defaults = listOf(PromptFileEntry("user-agents"), PromptFileEntry("project-agents"))
            val attachment = CodingPromptFileSupport.custom(root.resolve("自定义附件.md"))
            val ordered = listOf(defaults[1], defaults[0].copy(enabled = false), attachment)
            assertEquals(defaults, CodingPromptFileSupport.readEntries(firstState))
            CodingPromptFileSupport.writeEntries(firstState, ordered)
            assertEquals(ordered, CodingPromptFileSupport.readEntries(CodingPromptFileSupport.stateFile(directory, first)))
            assertEquals(defaults, CodingPromptFileSupport.readEntries(secondState))
            CodingPromptFileSupport.writeEntries(firstState, ordered.dropLast(1))
            assertEquals(ordered.dropLast(1), CodingPromptFileSupport.readEntries(firstState))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `invalid existing UTF-8 file reports a readable error`() {
        val root = Files.createTempDirectory("prompt-format")
        try {
            val file = Files.write(root.resolve("invalid.md"), byteArrayOf(0xC3.toByte(), 0x28))
            val error = assertFailsWith<IllegalArgumentException> {
                CodingPromptFileSupport.read(root, listOf(CodingPromptFileSupport.custom(file)))
            }
            assertTrue(error.message.orEmpty().contains("invalid.md"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `coding runtime controls use the environment tool selection policy`() {
        val names = setOf("ask_user", "run_background")
        assertTrue(CodingEnvironmentService.toolNames.containsAll(names))
        assertTrue(CodingEnvironmentService.enabledTools(CodingEnvironmentConfig()).containsAll(names))
        assertEquals(setOf("run_background"), CodingEnvironmentService.enabledTools(
            CodingEnvironmentConfig(toolsIncludeNew = false, tools = mapOf("run_background" to true, "ask_user" to false)),
        ))
    }
}
