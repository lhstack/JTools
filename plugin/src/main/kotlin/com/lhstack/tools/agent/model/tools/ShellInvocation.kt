package com.lhstack.tools.agent.model.tools

import java.util.Base64

/** 构造实际进程参数；启动参数与工具提示共用 [SelectedShell.args]。 */
internal object ShellInvocation {
    fun powerShellArgs(): Array<String> = arrayOf(
        "-NoLogo", "-NoProfile", "-NonInteractive", "-InputFormat", "Text", "-OutputFormat", "Text", "-EncodedCommand",
    )

    fun cmdArgs(): Array<String> = arrayOf("/D", "/Q", "/V:OFF", "/S", "/C")

    fun build(shell: SelectedShell, command: String): List<String> {
        require('\u0000' !in command) { "命令不能包含 NUL 字符" }
        val script = when (shell.label) {
            "pwsh", "powershell" -> Base64.getEncoder().encodeToString(powerShellScript(command).toByteArray(Charsets.UTF_16LE))
            // /S 去掉最外层引号，用户命令里的引号留给 cmd 解释。
            "cmd" -> "\"chcp 65001>nul && $command\""
            else -> command
        }
        return listOf(shell.program, *shell.args, script)
    }

    // -EncodedCommand 避免 JVM/Windows 的 argv 引号规则改写 PowerShell 脚本。
    private fun powerShellScript(command: String): String = buildString {
        appendLine("""
            ${'$'}OutputEncoding = New-Object System.Text.UTF8Encoding(${'$'}false)
            [Console]::OutputEncoding = ${'$'}OutputEncoding
            ${'$'}ErrorActionPreference = 'Continue'
            ${'$'}ProgressPreference = 'SilentlyContinue'
            ${'$'}global:LASTEXITCODE = 0
            ${'$'}script:jtoolsShellError = ${'$'}false
            & {
        """.trimIndent())
        appendLine(command)
        append("""
            } 2>&1 | ForEach-Object {
                if (${'$'}_ -is [System.Management.Automation.ErrorRecord]) {
                    if (${'$'}_.FullyQualifiedErrorId -notlike 'NativeCommandError*') { ${'$'}script:jtoolsShellError = ${'$'}true }
                    [Console]::Error.WriteLine(${'$'}_.Exception.Message)
                } else {
                    ,${'$'}_
                }
            } | Out-Default
            if (${'$'}script:jtoolsShellError) { exit 1 }
            exit ${'$'}LASTEXITCODE
        """.trimIndent())
    }
}
