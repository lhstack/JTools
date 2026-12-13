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
