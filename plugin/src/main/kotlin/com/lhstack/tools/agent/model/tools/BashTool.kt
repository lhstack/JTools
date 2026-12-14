package com.lhstack.tools.agent.model.tools

import com.lhstack.tools.llm.ToolExecutionStatus
import com.lhstack.tools.llm.ToolExecutionResult
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.lhstack.tools.db.AgentDatabase
import com.lhstack.tools.db.service.SettingService
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * Shell 执行工具。
 *
 * 用系统 shell 执行命令，返回 stdout / stderr / exit_code / success；超限文件化交付。
 * 命令输出依次尝试严格 UTF-8、严格 GBK、宽松 UTF-8 解码；交付文件统一为 UTF-8。
 * cwd 省略时用 workspace 根目录；timeout_secs 未设置时默认 300s，设置后按该秒数超时。
 * 超时/取消时销毁进程树，返回明确状态并保留已捕获输出，success=false。
 *
 * 环境变量由 [ShellEnvironment] 提供：登录 shell 不读 .zshrc/.bashrc，而版本管理器
 * 多数安装在那里，因此单靠 -lc 会丢失用户级工具。详见 ShellEnvironment 注释。
 *
 * 与 awake 差异：Rust 用 setsid + SIGKILL 杀进程组，Kotlin 用 Process.destroyForcibly
 * 递归销毁（JDK9 descendants）。shell 选择照抄 selected_shell 的 zsh>bash>sh。
 */
class BashTool(
    private val workspace: WorkspaceTools,
    private val envVars: Map<String, String> = emptyMap(),
    private val cancel: ModelCancel? = null,
    private val maxOutputChars: Int = 8000,
    private val shell: SelectedShell = SelectedShell.current(),
    private val backgroundAvailable: Boolean = false,
) : ToolDyn {

    private val outputs = BashOutputSupport()

    /** ToolRuntime 外层超时。默认覆盖 300s，参数 timeout_secs 更大时由 ToolRuntime 再抬高。 */
    override val executionTimeoutSeconds: Long = 310L

    override fun definition(prompt: String): ToolDefinition {
        val envHint = shell.envProbe?.let { "会自动加载用户 shell 环境（${it.sourceLabel}），可使用用户安装的命令行工具。" }.orEmpty()
        val backgroundHint = if (backgroundAvailable) "长时间运行的构建、测试等命令用 run_background；短命令或需要立刻查看结果时用 bash。" else ""
        val commandHint = JsonPrimitive("必填。按上述 Shell 语法编写；工具名 bash 不表示当前使用 Bash。需要其他 Shell 时须在命令中显式启动，并处理外层 Shell 的引号和转义。输出超限会返回文件地址，可用适合当前 Shell 的命令分批读取（如 head/tail/sed），不要重复执行原命令。")
        return ToolDefinition(
            name = NAME,
            description = "在本机执行 Shell 命令，返回 stdout、stderr、退出码和成功标志。$envHint${shell.description()}支持指定工作目录、超时控制和进程树终止。输出超限时不终止命令，而是返回摘要和完整输出的 UTF-8 文件地址，可按需分批读取。$backgroundHint",
            parameters = JsonParser.parseString(
                """
                {
                    "type": "object",
                    "properties": {
                        "command": {
                            "type": "string",
                            "description": $commandHint
                        },
                        "cwd": {
                            "type": "string",
                            "description": "可选。命令的工作目录，可显式指定工作区内外的绝对路径。省略时使用当前工作区根目录。"
                        },
                        "timeout_secs": {
                            "type": "integer",
                            "description": "可选。超时秒数。未设置时默认 300；设置后按该秒数超时并终止整个进程树。"
                        },
                        "refresh_vfs": {
                            "type": "boolean",
                            "description": "可选。默认 false。命令改动了工作区文件、且随后要用 read_project_files 等基于 IDE VFS 的工具读取时设为 true，刷新 IDE 缓存。纯查询命令保持 false 以免影响性能。"
                        },
                        "refresh_env": {
                            "type": "boolean",
                            "description": "可选。默认 false。用户 shell 环境在首次执行时解析并缓存，后续复用。当命令报 command not found 但该工具应当已安装，或用户提到刚安装工具、刚改过 shell 配置时，设为 true 重新解析环境后再执行本命令。"
                        }
                    },
                    "required": ["command"]
                }
                """.trimIndent()
            ),
        )
    }

    override fun executeBlocking(args: JsonElement): ToolExecutionResult {
        val result = callJsonBlocking(args).asJsonObject
        val status = when {
            result["cancelled"]?.asBoolean == true -> ToolExecutionStatus.CANCELLED
            result["success"].asBoolean -> ToolExecutionStatus.COMPLETED
            else -> ToolExecutionStatus.FAILED
        }
        val text = buildList {
            when {
                status == ToolExecutionStatus.CANCELLED -> add("用户手动取消")
                result["timed_out"]?.asBoolean == true -> add("命令执行超时")
                status == ToolExecutionStatus.FAILED ->
                    add("命令执行失败，退出码：${result["exit_code"]}")
            }
            result["summary"]?.let { add(it.asString) }
            for (stream in listOf("stdout", "stderr")) {
                result[stream]?.asString?.takeIf { it.isNotEmpty() }?.let { add("$stream:\n$it") }
                result.getAsJsonObject("files")?.getAsJsonObject(stream)?.get("path")?.let {
                    add("$stream 完整输出文件：${it.asString}")
                }
            }
            if (isEmpty()) add("命令执行成功，无输出。")
        }.joinToString("\n\n")
        return ToolExecutionResult(result, status = status, text = text)
    }

    override fun callJsonBlocking(args: JsonElement): JsonElement {
        val obj = args.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        BashOutputSupport.validateConfiguredLimit(maxOutputChars.toString())
        val command = obj.get("command")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
        if (command.isNullOrEmpty()) {
            throw ToolException.emptyCommand()
        }
        val cwdArg = obj.get("cwd")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
        val cwd: File = if (cwdArg != null) {
            File(cwdArg)
        } else {
            try {
                workspace.canonicalRoot()
            } catch (e: Throwable) {
                throw ToolException.invalidCwd(e.message ?: e.toString())
            }
        }
        // 未设置、0 或负值按默认 300 秒；设置了正数就按该秒数超时，不再夹取到 300。
        val timeoutSecs = obj.get("timeout_secs")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asLong?.takeIf { it > 0 } ?: 300
        val refreshVfs = obj.get("refresh_vfs")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean ?: false
        val refreshEnv = obj.get("refresh_env")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean ?: false

        val builder = ProcessBuilder(shell.program, *shell.args, command)
            .directory(cwd)
            .redirectErrorStream(false)
        // 先应用用户 shell 环境（含 rc 文件里的 PATH 与版本管理器设置），再叠加调用方传入的
        // envVars，保证显式配置优先级高于推导出的用户环境。
        builder.environment().putAll(if (refreshEnv) ShellEnvironment.refresh(shell) else ShellEnvironment.current(shell))
        builder.environment().putAll(envVars)

        val capture = outputs.begin(maxOutputChars)
        var process: Process? = null
        try {
            process = builder.redirectOutput(capture.raw("stdout").toFile())
                .redirectError(capture.raw("stderr").toFile()).start()
            var timedOut = false
            var cancelled = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSecs)
            while (true) {
                if (cancel?.isCancelled() == true) {
                    cancelled = true
                    destroyTree(process)
                    break
                }
                if (process.waitFor(50, TimeUnit.MILLISECONDS)) break
                if (System.nanoTime() >= deadline) {
                    timedOut = true
                    destroyTree(process)
                    break
                }
            }
            if (timedOut || cancelled) {
                check(process.waitFor(5, TimeUnit.SECONDS)) { "命令终止后仍未退出" }
            }
            val result = outputs.deliver(capture, process.exitValue(), timedOut, cancelled, maxOutputChars)
            if (refreshVfs) refreshVfsAfterCommand(cwd)
            return result
        } catch (error: Throwable) {
            try {
                if (process?.isAlive == true) {
                    destroyTree(process)
                    check(process.waitFor(5, TimeUnit.SECONDS)) { "命令终止后仍未退出" }
                }
            } catch (cleanupError: Throwable) {
                error.addSuppressed(cleanupError)
            }
            try {
                outputs.discard(capture)
            } catch (cleanupError: Throwable) {
                error.addSuppressed(cleanupError)
            }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }

    /**
     * 命令执行后刷新工作目录的 VFS：让 IDE 重新扫描磁盘变更，
     * 使 read_project_files 等基于 VFS 的工具能读到 bash 刚写入/修改的最新内容。
     * async=true 不阻塞工具线程；文件不在 VFS 中（如全新目录）时静默跳过。
     */
    private fun refreshVfsAfterCommand(cwd: File) {
        runCatching {
            ApplicationManager.getApplication().executeOnPooledThread {
                val file = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(cwd) ?: return@executeOnPooledThread
                VfsUtil.markDirtyAndRefresh(true, true, true, file)
            }
        }
    }

    /** 递归销毁进程树，对齐 awake 的 kill_child_process_tree。 */
    private fun destroyTree(process: Process) {
        runCatching {
            process.descendants().forEach { it.destroyForcibly() }
        }
        process.destroyForcibly()
    }

    companion object {
        const val NAME = "bash"
    }
}

/**
 * 用户环境探测策略。各 shell 的用户配置机制不同，因此由 shell 自己声明如何倒出
 * 完整用户环境，而不是在解析侧写死假设。
 *
 * @param args 探测用的 shell 参数，需能加载用户配置文件
 * @param dumpCommand 把环境变量以 NUL 分隔的 KEY=VALUE 写到 stdout 的命令
 * @param sourceLabel 用户配置来源描述，仅用于日志与诊断
 */
data class ShellEnvProbe(
    val args: Array<String>,
    val dumpCommand: String,
    val sourceLabel: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ShellEnvProbe) return false
        return args.contentEquals(other.args) &&
            dumpCommand == other.dumpCommand &&
            sourceLabel == other.sourceLabel
    }

    override fun hashCode(): Int =
        31 * (31 * args.contentHashCode() + dumpCommand.hashCode()) + sourceLabel.hashCode()
}

/** 工具说明和进程启动共享同一份生效 Shell。 */
data class SelectedShell(
    val label: String,
    val program: String,
    val args: Array<String>,
    /** 子进程 stdout/stderr 的实际编码：Windows 用系统 native 编码（代码页，如 GBK），Unix 用 UTF-8。 */
    val outputCharset: Charset,
    /**
     * 用户环境探测策略；null 表示该 shell 没有可靠的用户配置可加载。
     * 执行命令仍用 [args]，探测只在首次或显式刷新时发生。
     */
    val envProbe: ShellEnvProbe? = null,
    val fallbackFrom: String? = null,
) {
    internal fun description(): String = buildString {
        append("命令由 ${displayName(label)} 执行（启动方式：$program ${args.joinToString(" ")}）。")
        fallbackFrom?.let { append("所选 Shell（${displayName(it)}）不可用，已按自动优先级回退。") }
        append(when (label) {
            "pwsh" -> "语法是 PowerShell 7：用 Get-ChildItem、Select-String、Test-Path 等 cmdlet；支持 &&，不要套用 Bash 的变量赋值和命令替换。"
            "powershell" -> "语法是 Windows PowerShell 5.1：用 Get-ChildItem、Select-String、Test-Path 等 cmdlet；不支持 &&，按结果分支请用 if 和 \$?。"
            "cmd" -> "语法是 cmd：用 dir、type、findstr，环境变量写 %NAME%；不要使用 PowerShell cmdlet 或 POSIX 命令替换。"
            "sh" -> "语法是 POSIX sh：支持管道和 &&，不要使用 Bash 数组、[[ ]] 或进程替换。"
            "zsh" -> "语法是 zsh：支持管道、&& 和 \$(...)；不要假定 Bash 专用语法可用。"
            else -> "语法是 Bash：支持管道、&& 和 \$(...)，路径分隔符用 /。"
        })
    }

    companion object {
        internal const val SETTING_KEY = "bash.shell"
        internal const val AUTO = "auto"
        private val windowsPriority = listOf("pwsh", "powershell", "cmd", "git-bash")
        private val unixPriority = listOf("zsh", "bash", "sh")

        private fun displayName(id: String): String = when (id) {
            "pwsh" -> "PowerShell 7"
            "powershell" -> "Windows PowerShell 5.1"
            "git-bash" -> "Git Bash"
            "bash" -> "Bash"
            else -> id
        }
        /** zsh：版本管理器几乎都写在 .zshrc，而 login 模式不读它，必须叠加 -i。 */
        private val ZSH_PROBE = ShellEnvProbe(
            args = arrayOf("-ilc"),
            dumpCommand = "env -0",
            sourceLabel = ".zshenv/.zprofile/.zshrc",
        )

        /** bash：同理，.bashrc 仅在交互式下加载。 */
        private val BASH_PROBE = ShellEnvProbe(
            args = arrayOf("-ilc"),
            dumpCommand = "env -0",
            sourceLabel = ".bash_profile/.bashrc",
        )

        /**
         * PowerShell：执行命令时用 -NoProfile 保证确定性与启动速度，但用户安装的工具
         * 往往写在 $PROFILE 里。探测时改为加载 profile，并按 NUL 分隔输出环境变量。
         */
        private val PWSH_PROBE = ShellEnvProbe(
            args = arrayOf("-NonInteractive", "-Command"),
            dumpCommand = "[Console]::Out.Write(((Get-ChildItem env:)." +
                "ForEach-Object { \"\$(\$_.Name)=\$(\$_.Value)\" } -join \"`0\"))",
            sourceLabel = "\$PROFILE",
        )

        fun current(): SelectedShell {
            val configured = if (AgentDatabase.isReady()) SettingService.setting(SETTING_KEY) else null
            return select(System.getProperty("os.name"), System.getenv("PATH"), configured, System.getenv())
        }

        internal fun validateSetting(id: String) {
            require(id == AUTO || id in windowsPriority || id in unixPriority) { "未知的命令 Shell：$id" }
        }

        internal fun settingOptions(configured: String?): List<Map<String, String>> {
            val osName = System.getProperty("os.name")
            val env = System.getenv()
            val path = System.getenv("PATH")
            val effective = select(osName, path, AUTO, env)
            val ids = (if (isWindows(osName)) windowsPriority else unixPriority) + listOfNotNull(configured?.takeUnless { it == AUTO })
            return listOf(mapOf("value" to AUTO, "label" to "自动（当前：${displayName(effective.label)}）")) +
                ids.distinct().map { id ->
                    val selection = select(osName, path, id, env)
                    val suffix = if (selection.fallbackFrom != null) "（不可用，回退到 ${displayName(selection.label)}）" else ""
                    mapOf("value" to id, "label" to (displayName(id) + suffix))
                }
        }

        internal fun select(
            osName: String, path: String?, configured: String? = null, env: Map<String, String> = emptyMap(),
        ): SelectedShell {
            val windows = isWindows(osName)
            val priority = if (windows) windowsPriority else unixPriority
            val preferred = configured?.takeUnless { it == AUTO }
            val available = priority.mapNotNull { id -> resolveProgram(id, path, windows, env)?.let { id to it } }
            val (id, program) = available.firstOrNull { it.first == preferred }
                ?: available.firstOrNull() ?: (if (windows) "cmd" else "sh").let { it to it }
            val winCharset = if (windows) systemNativeCharset() else Charsets.UTF_8
            val shell = when (id) {
                "pwsh", "powershell" -> SelectedShell(id, program, arrayOf("-NoProfile", "-NonInteractive", "-Command"), winCharset, envProbe = PWSH_PROBE)
                "cmd" -> SelectedShell(id, program, arrayOf("/C"), winCharset)
                "git-bash" -> SelectedShell(id, program, arrayOf("--noprofile", "--norc", "-c"), Charsets.UTF_8)
                "zsh" -> SelectedShell(id, program, arrayOf("-lc"), Charsets.UTF_8, envProbe = ZSH_PROBE)
                "bash" -> SelectedShell(id, program, arrayOf("-lc"), Charsets.UTF_8, envProbe = BASH_PROBE)
                else -> SelectedShell(id, program, arrayOf("-lc"), Charsets.UTF_8)
            }
            return shell.copy(fallbackFrom = preferred?.takeUnless { it == id })
        }

        private fun isWindows(osName: String): Boolean = osName.startsWith("Windows", ignoreCase = true)

        private fun resolveProgram(id: String, path: String?, windows: Boolean, env: Map<String, String>): String? {
            val dirs = path.orEmpty().split(if (windows) ';' else ':').map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }
            fun envValue(key: String): String? = env[key] ?: if (windows) env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value else null
            fun under(key: String, child: String): File? = envValue(key)?.takeIf { it.isNotBlank() }?.let { File(it, child) }
            val known = when (id) {
                "pwsh" -> listOfNotNull(under("ProgramFiles", "PowerShell/7/pwsh.exe"), under("ProgramW6432", "PowerShell/7/pwsh.exe"))
                "powershell" -> listOfNotNull(under("SystemRoot", "System32/WindowsPowerShell/v1.0/powershell.exe"))
                "cmd" -> listOfNotNull(envValue("ComSpec")?.let(::File), under("SystemRoot", "System32/cmd.exe"))
                "git-bash" -> listOfNotNull(under("ProgramFiles", "Git/bin/bash.exe"), under("ProgramW6432", "Git/bin/bash.exe"), under("LOCALAPPDATA", "Programs/Git/bin/bash.exe"))
                else -> emptyList()
            }
            val inPath = if (id == "git-bash") {
                // 不把 Windows 自带的 WSL bash.exe 识别成 Git Bash。
                dirs.map(::File).filter { dir ->
                    val gitRoot = if (dir.parentFile?.name.equals("usr", ignoreCase = true)) dir.parentFile?.parentFile else dir.parentFile
                    gitRoot != null && File(gitRoot, "cmd/git.exe").isFile
                }.map { File(it, "bash.exe") }
            } else {
                val names = if (windows) listOf("$id.exe", id) else listOf(id)
                dirs.flatMap { dir -> names.map { File(dir, it) } }
            }
            val unixDefaults = if (!windows && env.isNotEmpty()) listOf("/bin", "/usr/bin").map { File(it, id) } else emptyList()
            return (known + inPath + unixDefaults).firstOrNull { it.isAbsolute && it.isFile && (windows || it.canExecute()) }?.absolutePath
        }

        /**
         * 系统 native 编码：子进程（PowerShell/cmd）输出字节按此编码。
         * Windows 中文环境下为 GBK（代码页 936）。取 sun.jnu.encoding（JVM 推导的平台原生编码），
         * 而不是 file.encoding（JDK18+ 默认 UTF-8，与子进程实际输出不一致）。
         */
        fun systemNativeCharset(): Charset {
            val name = System.getProperty("sun.jnu.encoding") ?: System.getProperty("native.encoding")
            return name?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charset.defaultCharset()
        }
    }
}
