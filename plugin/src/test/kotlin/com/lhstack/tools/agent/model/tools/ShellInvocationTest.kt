package com.lhstack.tools.agent.model.tools

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class ShellInvocationTest {
    @Test
    fun `PowerShell preserves Unicode quotes and multiple lines in a UTF16LE command payload`() {
        val command = "Write-Output '中文 \"引号\"' # trailing comment\nWrite-Error '错误'"
        for (id in listOf("pwsh", "powershell")) {
            val shell = SelectedShell(id, "$id.exe", ShellInvocation.powerShellArgs(), Charsets.UTF_8)
            val argv = shell.invocation(command)
            assertEquals(listOf(shell.program, *shell.args), argv.dropLast(1))
            assertEquals("-EncodedCommand", argv[argv.lastIndex - 1])
            val script = Base64.getDecoder().decode(argv.last()).toString(Charsets.UTF_16LE)
            assertContains(script, "\n$command\n} 2>&1 | ForEach-Object")
            assertContains(script, "[Console]::OutputEncoding = \$OutputEncoding")
            assertContains(script, "[Console]::Error.WriteLine(")
            assertContains(script, "exit \$LASTEXITCODE")
        }
    }

    @Test
    fun `cmd switches to UTF8 while keeping the original command and inner quotes`() {
        val shell = SelectedShell.select("Windows 11", null)
        val command = "type \"带空格 的文件.txt\" & exit /b 7"
        assertEquals(
            listOf("cmd", "/D", "/Q", "/V:OFF", "/S", "/C", "\"chcp 65001>nul && $command\""),
            shell.invocation(command),
        )
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `cmd emits UTF8 on both streams and handles a quoted path`(@TempDir root: Path) {
        val shell = windowsShell("cmd")
        Files.writeString(root.resolve("带空格 的文件.txt"), "文件内容\n")
        val result = run(shell, "echo 中文输出 & echo 中文错误 1>&2 & type \"带空格 的文件.txt\" & exit /b 7", root)
        assertEquals(7, result.exitCode, result.toString())
        assertContains(result.stdout, "中文输出")
        assertContains(result.stdout, "文件内容")
        assertContains(result.stderr, "中文错误")
        assertFalse(result.stdout.contains("中文错误"))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows PowerShell 5 point 1 formats objects and separates errors`(@TempDir root: Path) =
        assertPowerShellBehavior(windowsShell("powershell"), root)

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `PowerShell 7 formats objects and separates errors`(@TempDir root: Path) =
        assertPowerShellBehavior(windowsShell("pwsh"), root)

    private fun assertPowerShellBehavior(shell: SelectedShell, root: Path) {
        val failure = run(shell, "[pscustomobject]@{ Label = '中文 \"引号\"' } | Format-Table # comment\nWrite-Error '中文错误'", root)
        assertEquals(1, failure.exitCode, failure.toString())
        assertContains(failure.stdout, "中文 \"引号\"")
        assertContains(failure.stderr, "中文错误")
        assertFalse(failure.stdout.contains("中文错误"))

        val native = run(shell, "cmd.exe /D /C 'exit /b 7'\nWrite-Output '中文输出'", root)
        assertEquals(7, native.exitCode, native.toString())
        assertEquals("中文输出", native.stdout.trim())
    }

    private fun windowsShell(id: String): SelectedShell {
        val os = System.getProperty("os.name")
        return SelectedShell.select(os, System.getenv("PATH"), id, System.getenv()).also {
            assumeTrue(it.label == id, "$id is not installed")
        }
    }

    private fun run(shell: SelectedShell, command: String, cwd: Path): ProcessResult {
        val stdout = Files.createTempFile(cwd, "stdout-", ".txt")
        val stderr = Files.createTempFile(cwd, "stderr-", ".txt")
        val process = ProcessBuilder(shell.invocation(command))
            .directory(cwd.toFile())
            .redirectOutput(stdout.toFile())
            .redirectError(stderr.toFile())
            .start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "${shell.label} did not exit")
            return ProcessResult(process.exitValue(), Files.readString(stdout), Files.readString(stderr))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

    @Test
    fun `Unix and Git Bash still pass the command without a wrapper`() {
        val command = "printf '%s\\n' '输出'"
        val sh = SelectedShell.select("Linux", null)
        val gitBash = SelectedShell("git-bash", "bash.exe", arrayOf("--noprofile", "--norc", "-c"), Charsets.UTF_8)
        for (shell in listOf(sh, gitBash)) {
            assertEquals(listOf(shell.program, *shell.args, command), shell.invocation(command))
        }
        assertFailsWith<IllegalArgumentException> { sh.invocation("printf '\u0000'") }
    }
}
