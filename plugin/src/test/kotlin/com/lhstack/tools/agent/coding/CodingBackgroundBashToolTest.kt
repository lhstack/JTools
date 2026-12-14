package com.lhstack.tools.agent.coding

import com.google.gson.JsonObject
import com.lhstack.tools.agent.model.tools.BashTool
import com.lhstack.tools.agent.model.tools.SelectedShell
import com.lhstack.tools.agent.model.tools.WorkspaceTools
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CodingBackgroundBashToolTest {
    @Test
    fun `foreground and background describe the same effective shell`(@TempDir root: Path) {
        for (shell in listOf(
            SelectedShell.select("Linux", null, "bash"),
            SelectedShell.select("Windows 11", null),
        )) {
            val foreground = BashTool(WorkspaceTools(root.toString()), shell = shell, backgroundAvailable = true).definition("")
            val background = CodingBackgroundBashTool(1, "turn", root.toString(), 8000, shell).definition("")
            assertTrue(foreground.description.contains(shell.description()))
            assertTrue(background.description.contains(shell.description()))
            assertTrue(foreground.description.contains("run_background"))
            assertTrue(background.description.contains("自动送达"))
            val foregroundCommand = foreground.parameters.asJsonObject.getAsJsonObject("properties").get("command")
            val backgroundCommand = background.parameters.asJsonObject.getAsJsonObject("properties").get("command")
            assertEquals(foregroundCommand, backgroundCommand)
        }
    }
    @Test
    fun `background shell uses explicit working directory or defaults to workspace`(@TempDir root: Path) {
        val workspace = Files.createDirectory(root.resolve("workspace"))
        val external = Files.createDirectory(root.resolve("outside workspace"))
        Files.writeString(workspace.resolve("marker.txt"), "workspace")
        Files.writeString(external.resolve("marker.txt"), "external")
        val command = when (SelectedShell.current().label) {
            "cmd" -> "type marker.txt"
            "pwsh", "powershell" -> "Get-Content marker.txt"
            else -> "cat marker.txt"
        }
        val bash = BashTool(WorkspaceTools(workspace.toString()))

        for ((cwd, expected) in listOf(null to "workspace", workspace to "workspace", external to "external")) {
            val input = JsonObject().apply {
                addProperty("command", command)
                addProperty("description", "读取工作目录标记")
                cwd?.let { addProperty("cwd", it.toString()) }
            }
            val (_, shellArgs) = CodingBackgroundBashTool.parse(input)
            assertEquals(input.get("cwd"), shellArgs.get("cwd"))
            val result = bash.callJsonBlocking(shellArgs).asJsonObject
            assertTrue(result["success"].asBoolean, result.toString())
            assertEquals(expected, result["stdout"].asString.trim())
        }
    }
}
