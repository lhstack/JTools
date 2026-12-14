package com.lhstack.tools.agent.model.tools

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShellEnvironmentTest {

    private fun bashToolSource(): String = Files.readString(
        Path.of("src/main/kotlin/com/lhstack/tools/agent/model/tools/BashTool.kt"),
    )

    private fun shellEnvironmentSource(): String = Files.readString(
        Path.of("src/main/kotlin/com/lhstack/tools/agent/model/tools/ShellEnvironment.kt"),
    )

    @Test
    fun `user environment is resolved with interactive login shell`() {
        // login shell 只读 .zprofile/.bash_profile，交互式才读 .zshrc/.bashrc，
        // 而 sdkman/nvm/fnm/gvm 的初始化通常写在后者。必须同时带 -i 才能拿到。
        val bash = bashToolSource()
        assertTrue(bash.contains("args = arrayOf(\"-ilc\")"))
        assertTrue(bash.contains("dumpCommand = \"env -0\""))
    }

    @Test
    fun `environment resolution does not block on stdin and drops rc noise`() {
        val source = shellEnvironmentSource()
        // rc 文件可能包含交互式读取，stdin 必须给空，否则进程会挂住。
        assertTrue(source.contains("Redirect.from"))
        assertTrue(source.contains("/dev/null"))
        // Windows 的空设备名不同，不能写死 /dev/null。
        assertTrue(source.contains("\"NUL\""))
        // rc 在非 TTY 下常打印 banner/告警，与环境解析无关，不能混进结果。
        assertTrue(source.contains("process.errorStream.use"))
    }

    @Test
    fun `only shells with rc files are probed`() {
        // pwsh/cmd 没有 rc 机制；POSIX sh 的 -i 行为在各实现间不一致。
        val source = shellEnvironmentSource()
        assertTrue(source.contains("val probe = shell.envProbe ?: return null"))

        val bash = bashToolSource()
        assertTrue(bash.contains("\"sh\" -> \"语法是 POSIX sh"))
        assertTrue(bash.contains("\"cmd\" -> SelectedShell(id, program, arrayOf(\"/C\"), winCharset)"))
    }

    @Test
    fun `refresh_env parameter is exposed to the model`() {
        val source = bashToolSource()
        assertTrue(source.contains("\"refresh_env\""))
        assertTrue(source.contains("command not found"))
    }

    @Test
    fun `explicit env vars win over resolved user environment`() {
        // 调用方显式传入的 envVars 必须后写入，覆盖推导出的用户环境。
        val source = bashToolSource()
        val envBlock = source.substringAfter("val refreshEnv").substringBefore("val process")
        val userEnvAt = envBlock.indexOf("ShellEnvironment")
        val explicitAt = envBlock.indexOf("putAll(envVars)")
        assertTrue(userEnvAt in 0 until explicitAt)
    }

    @Test
    fun `shell without an environment probe does not populate the cache`() {
        val shell = SelectedShell.select("Windows 11", null)
        assertTrue(ShellEnvironment.refresh(shell).isEmpty())
        assertFalse(ShellEnvironment.cached(shell))
    }

    @Test
    fun `shell cache isolates executable and refreshes only the selected shell`() {
        val shell = SelectedShell.current()
        if (shell.label != "bash" && shell.label != "zsh") return
        fun probe(label: String, value: String) = shell.copy(
            label = label,
            envProbe = ShellEnvProbe(arrayOf("-c"), "export JTOOLS_TEST=$value; env -0", "test"),
        )
        val first = probe("test-first", "one")
        val second = probe("test-second", "two")
        assertEquals("one", ShellEnvironment.current(first)["JTOOLS_TEST"])
        assertEquals("two", ShellEnvironment.current(second)["JTOOLS_TEST"])
        assertEquals("three", ShellEnvironment.refresh(probe("test-first", "three"))["JTOOLS_TEST"])
        assertEquals("two", ShellEnvironment.current(second)["JTOOLS_TEST"])
    }

    @Test
    fun `tool description states capability and shell launch mode`() {
        val desc = BashTool(WorkspaceTools(".")).definition("").description
        // 工具描述只说明这是什么工具、用哪个 shell、有哪些能力。
        assertTrue(desc.contains("返回 stdout、stderr、退出码"))
        if (SelectedShell.current().envProbe != null) assertTrue(desc.contains("自动加载用户 shell 环境"))
        assertTrue(desc.contains("启动方式："))
        assertFalse(desc.contains("AI"))
        assertFalse(desc.contains("必须都是 UTF-8 内容"))
        assertFalse(desc.contains("解码失败"))
        assertFalse(desc.contains("output_encoding"))
        assertFalse(desc.contains("refresh_env"))
        assertFalse(desc.contains("refresh_vfs"))
        assertFalse(desc.contains("省略 cwd"))
        assertFalse(desc.contains("head/tail/grep"))
    }

    @Test
    fun `parameter descriptions carry the usage contract`() {
        val source = bashToolSource()
        val params = source.substringAfter("override fun definition(").substringBefore("override fun executeBlocking")
        assertTrue(params.contains("head/tail/sed"))
        assertTrue(params.contains("文件地址"))
        assertTrue(params.contains("command not found"))
        assertTrue(params.contains("终止整个进程树"))
        assertTrue(params.contains("\"required\": [\"command\"]"))
        assertFalse(params.contains("output_encoding"))
        assertTrue(params.contains("工具名 bash 不表示当前使用 Bash"))
        assertFalse(params.contains("必须都是 UTF-8 内容"))
    }

    @Test
    fun `env output is split on NUL to survive multiline values`() {
        val source = shellEnvironmentSource()
        assertTrue(source.contains("'\\u0000'"))
        // 值里可能带 '='，只能按首个 '=' 切分。
        assertTrue(source.contains("entry.indexOf('=')"))
        assertTrue(source.contains("if (separator <= 0) return@mapNotNull null"))
    }

    @Test
    fun `resolved environment contains rc level tooling on this machine`() {
        // 真实解析一次：验证拿到的 PATH 比 login-only 更完整。
        // 无 zsh/bash 的环境下跳过，不做无意义断言。
        val shell = SelectedShell.current()
        if (shell.label != "bash" && shell.label != "zsh") return

        val env = ShellEnvironment.refresh(shell)
        if (env.isEmpty()) return

        assertTrue(env.containsKey("PATH"))
        assertTrue(ShellEnvironment.cached())

        val loginOnly = ProcessBuilder(shell.program, "-lc", "printf %s \"\$PATH\"")
            .redirectErrorStream(false)
            .start()
            .let { p ->
                val text = p.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                p.waitFor()
                text
            }
        val interactive = env.getValue("PATH")
        // 交互式解析出的 PATH 不应短于 login-only，否则说明 -ilc 没生效。
        assertTrue(interactive.split(':').size >= loginOnly.split(':').size)
    }

    @Test
    fun `cached flag reflects resolution state`() {
        val shell = SelectedShell.current()
        if (shell.envProbe == null) return
        ShellEnvironment.refresh()
        assertEquals(true, ShellEnvironment.cached())
    }

    @Test
    fun `command execution keeps login shell args and injects resolved env`() {
        // 执行命令仍用 -lc；用户级工具通过注入解析出的环境获得，
        // 而不是把执行参数改成 -ilc，否则每条命令都要重跑一遍 rc 初始化。
        val source = bashToolSource()
        assertTrue(source.contains("ShellEnvironment.current(shell)"))
        assertTrue(source.contains("ShellEnvironment.refresh(shell)"))

        val currentFn = source
            .substringAfter("fun current(): SelectedShell {")
            .substringBefore("fun systemNativeCharset")
        assertTrue(currentFn.contains("arrayOf(\"-lc\")"))
        // -ilc 只属于探测策略，不得泄漏到执行路径。
        assertFalse(currentFn.contains("-ilc"))
    }

}
