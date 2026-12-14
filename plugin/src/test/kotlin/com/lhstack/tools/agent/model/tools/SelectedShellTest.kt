package com.lhstack.tools.agent.model.tools

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SelectedShellTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `Windows detects pwsh exe in PATH directories containing spaces`() {
        val directory = Files.createDirectory(root.resolve("PowerShell 7"))
        Files.createFile(directory.resolve("pwsh.exe"))

        val shell = SelectedShell.select("Windows 10", directory.toString())

        assertEquals("pwsh", shell.label)
        assertEquals(directory.resolve("pwsh.exe").toString(), shell.program)
        assertContentEquals(arrayOf("-NoLogo", "-NoProfile", "-NonInteractive", "-InputFormat", "Text", "-OutputFormat", "Text", "-EncodedCommand"), shell.args)
        assertEquals(Charsets.UTF_8, shell.outputCharset)
        assertContentEquals(arrayOf("-NonInteractive", "-Command"), assertNotNull(shell.envProbe).args)
    }

    @Test
    fun `Windows selects powershell exe when pwsh is absent`() {
        Files.createFile(root.resolve("powershell.exe"))

        val shell = SelectedShell.select("Windows 11", root.toString())

        assertEquals("powershell", shell.label)
        assertEquals(root.resolve("powershell.exe").toString(), shell.program)
        assertEquals("-EncodedCommand", shell.args.last())
        assertEquals(Charsets.UTF_8, shell.outputCharset)
        assertNotNull(shell.envProbe)
    }

    @Test
    fun `Windows prefers pwsh even when powershell appears earlier in PATH`() {
        val legacy = Files.createDirectory(root.resolve("legacy"))
        val modern = Files.createDirectory(root.resolve("modern"))
        Files.createFile(legacy.resolve("powershell.exe"))
        Files.createFile(modern.resolve("pwsh.exe"))

        val shell = SelectedShell.select("Windows 10", ";$legacy;;$modern;")

        assertEquals("pwsh", shell.label)
    }

    @Test
    fun `Windows ignores directories named like executables and selects cmd when shells are absent`() {
        Files.createDirectory(root.resolve("pwsh.exe"))
        Files.createDirectory(root.resolve("powershell.exe"))

        for (path in listOf(null, "", ";;", root.toString())) {
            val shell = SelectedShell.select("Windows 10", path)
            assertEquals("cmd", shell.label)
            assertContentEquals(arrayOf("/D", "/Q", "/V:OFF", "/S", "/C"), shell.args)
            assertEquals(Charsets.UTF_8, shell.outputCharset)
            assertNull(shell.envProbe)
        }
    }

    @Test
    fun `Windows retains detection of extensionless shell files`() {
        Files.createFile(root.resolve("pwsh"))

        assertEquals("pwsh", SelectedShell.select("Windows 10", root.toString()).label)
    }

    @Test
    fun `manual choice beats auto and unavailable shell is described as fallback`() {
        Files.createFile(root.resolve("pwsh.exe"))
        Files.createFile(root.resolve("powershell.exe"))
        val manual = SelectedShell.select("Windows 11", root.toString(), "powershell")
        assertEquals("powershell", manual.label)
        assertNull(manual.fallbackFrom)
        kotlin.test.assertContains(manual.description(), "不支持 &&")
        val fallback = SelectedShell.select("Windows 11", root.toString(), "git-bash")
        assertEquals("pwsh", fallback.label)
        assertEquals("git-bash", fallback.fallbackFrom)
        kotlin.test.assertContains(fallback.description(), "回退")
        kotlin.test.assertContains(fallback.description(), "支持 &&")
    }

    @Test
    fun `Git Bash uses non login invocation and is not confused with WSL bash exe`() {
        Files.createFile(root.resolve("bash.exe"))
        assertEquals("cmd", SelectedShell.select("Windows 11", root.toString(), "git-bash").label)
        val git = Files.createDirectories(root.resolve("Git/bin"))
        val executable = Files.createFile(git.resolve("bash.exe"))
        val shell = SelectedShell.select("Windows 11", root.toString(), "git-bash", mapOf("ProgramFiles" to root.toString()))
        assertEquals("git-bash", shell.label)
        assertEquals(executable.toString(), shell.program)
        assertContentEquals(arrayOf("--noprofile", "--norc", "-c"), shell.args)
    }

    @Test
    fun `Unix retains zsh bash sh priority without exe matching`() {
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
        Files.createFile(root.resolve("zsh.exe"))
        Files.createFile(root.resolve("bash.exe"))
        for (osName in listOf("Linux", "Mac OS X")) {
            assertEquals("sh", SelectedShell.select(osName, root.toString()).label)
        }
        Files.createFile(root.resolve("bash")).toFile().setExecutable(true)
        for (osName in listOf("Linux", "Mac OS X")) {
            assertEquals("bash", SelectedShell.select(osName, root.toString()).label)
        }
        Files.createFile(root.resolve("zsh")).toFile().setExecutable(true)
        for (osName in listOf("Linux", "Mac OS X")) {
            val shell = SelectedShell.select(osName, root.toString())
            assertEquals("zsh", shell.label)
            assertContentEquals(arrayOf("-lc"), shell.args)
            assertEquals(Charsets.UTF_8, shell.outputCharset)
        }
    }
}
