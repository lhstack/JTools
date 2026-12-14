package com.lhstack.tools.agent.coding

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.tools.BashTool
import com.lhstack.tools.agent.model.tools.SelectedShell
import com.lhstack.tools.agent.model.tools.WorkspaceTools
import com.lhstack.tools.concurrent.AgentExecutors
import com.lhstack.tools.db.service.MessageStoreService
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.lhstack.tools.llm.ToolExecutionResult
import com.lhstack.tools.llm.ToolExecutionStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal object CodingBackgroundTasks {
    private data class Run(val sessionId: Long, val turnId: String, val cancel: ModelCancel)
    private val running = ConcurrentHashMap<Long, Run>()
    private val lock = Any()

    fun start(sessionId: Long, turnId: String, kind: String, title: String,
              work: (String, Long, ModelCancel) -> ToolExecutionResult): JsonObject {
        val runId = UUID.randomUUID().toString()
        val run = Run(sessionId, turnId, ModelCancel())
        val eventId = synchronized(lock) {
            MessageStoreService.registerBackground(sessionId, turnId, runId, kind, title).also { running[it] = run }
        }
        MessageProcessor.notifyMessageEvent(eventId)
        try {
            AgentExecutors.shared.execute {
                try {
                    val output = if (run.cancel.isCancelled()) null else work(runId, eventId, run.cancel)
                    val status = when {
                        run.cancel.isCancelled() || output?.status == ToolExecutionStatus.CANCELLED -> MessageEventStatus.CANCELLED
                        output?.status == ToolExecutionStatus.COMPLETED -> MessageEventStatus.COMPLETED
                        else -> MessageEventStatus.FAILED
                    }
                    finish(eventId, status, JsonObject().apply {
                        output?.let {
                        val text = it.text.take(12000)
                            .let { prefix -> if (prefix.lastOrNull()?.isHighSurrogate() == true) prefix.dropLast(1) else prefix }
                            addProperty("output", text)
                            if (text.length < it.text.length) addProperty("truncated", true)
                            val data = it.result.takeIf(JsonElement::isJsonObject)?.asJsonObject
                            for (key in listOf("exit_code", "timed_out", "cancelled", "success", "files", "error")) {
                                data?.get(key)?.let { value -> add(key, value) }
                            }
                        }
                    })
                } catch (error: Exception) {
                    finish(eventId, if (run.cancel.isCancelled()) MessageEventStatus.CANCELLED else MessageEventStatus.FAILED,
                        JsonObject().apply { addProperty("error", (error.message ?: error.toString()).take(12000)) })
                } finally {
                    running.remove(eventId)
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            running.remove(eventId)
            finish(eventId, MessageEventStatus.FAILED, JsonObject().apply { addProperty("error", "后台执行器不可用") })
            throw error
        }
        return JsonObject().apply {
            addProperty("status", "accepted")
            addProperty(if (kind == "subagent") "run_id" else "task_id", runId)
        }
    }

    private fun finish(eventId: Long, status: MessageEventStatus, result: JsonObject) {
        if (!MessageStoreService.finishBackground(eventId, status, result)) return
        MessageProcessor.notifyMessageEvent(eventId)
        MessageProcessor.triggerScan()
    }

    fun cancel(sessionId: Long, eventId: Long): Boolean {
        val run = running[eventId]?.takeIf { it.sessionId == sessionId } ?: return false
        AgentExecutors.shared.execute { run.cancel.cancel() }
        return true
    }

    fun invalidate(sessionId: Long, turnId: String? = null, remove: () -> Unit) {
        val toCancel = synchronized(lock) {
            remove()
            running.values.filter { it.sessionId == sessionId && (turnId == null || it.turnId == turnId) }
        }
        toCancel.forEach { AgentExecutors.shared.execute { it.cancel.cancel() } }
    }

    fun cancelForSession(sessionId: Long): Boolean {
        val runs = synchronized(lock) { running.values.filter { it.sessionId == sessionId } }
        runs.forEach { AgentExecutors.shared.execute { it.cancel.cancel() } }
        return runs.isNotEmpty()
    }
}

internal class CodingAskUserTool(private val sessionId: Long, private val turnId: String) : ToolDyn {
    override fun definition(prompt: String) = ToolDefinition(NAME,
        "向用户提一个问题并暂停当前轮；同批可以提出多个问题，用户逐题答复或跳过，完成后统一提交。",
        JsonParser.parseString("""{"type":"object","properties":{"question":{"type":"string","maxLength":2000},"options":{"type":"array","maxItems":8,"items":{"type":"string","maxLength":300}}},"required":["question"],"additionalProperties":false}"""))

    override fun executeBlocking(args: JsonElement): ToolExecutionResult = ToolExecutionResult(callJsonBlocking(args), pauseTurn = true)

    override fun callJsonBlocking(args: JsonElement): JsonElement {
        val (question, options) = parse(args)
        val eventId = MessageStoreService.registerQuestion(sessionId, turnId, question, options)
        val event = checkNotNull(MessageStoreService.messageEvent(eventId, false))
        MessageProcessor.notifyMessageEvent(eventId)
        return JsonObject().apply {
            addProperty("status", "waiting_for_user")
            addProperty("question_id", event.eventId)
            addProperty("question", question)
        }
    }

    companion object {
        const val NAME = "ask_user"
        internal fun parse(args: JsonElement): Pair<String, List<String>> {
            require(args.isJsonObject) { "ask_user 参数必须是对象" }
            val obj = args.asJsonObject
            require(obj.keySet().all { it == "question" || it == "options" }) { "ask_user 参数包含未知字段" }
            fun text(value: JsonElement?, max: Int): String {
                require(value?.isJsonPrimitive == true && value.asJsonPrimitive.isString) { "问题与选项必须是字符串" }
                return value.asString.trim().also { require(it.length in 1..max) { "问题或选项长度无效" } }
            }
            val options = obj.get("options")?.let {
                require(it.isJsonArray && it.asJsonArray.size() <= 8) { "选项必须是至多 8 项的数组" }
                it.asJsonArray.map { option -> text(option, 300) }
            }.orEmpty()
            require(options.distinct().size == options.size) { "选项不能重复" }
            return text(obj.get("question"), 2000) to options
        }
    }
}

internal class CodingBackgroundBashTool(
    private val sessionId: Long,
    private val turnId: String,
    private val cwd: String,
    private val outputLimit: Int,
    private val shell: SelectedShell = SelectedShell.current(),
) : ToolDyn {
    override fun definition(prompt: String): ToolDefinition {
        val schema = BashTool(WorkspaceTools(cwd), shell = shell).definition(prompt).parameters.deepCopy().asJsonObject
        schema.getAsJsonObject("properties").apply {
            add("description", JsonParser.parseString("""{"type":"string","description":"任务短标题"}"""))
            add("timeout_secs", JsonParser.parseString("""{"type":"integer","minimum":1,"maximum":300,"default":30}"""))
        }
        schema.getAsJsonArray("required").add("description")
        return ToolDefinition(NAME, "在后台启动长时间运行的 Shell 命令（如构建、测试），立即返回任务 ID。短命令用 bash。结果自动送达，不要轮询或重复执行。${shell.description()}", schema)
    }

    override fun callJsonBlocking(args: JsonElement): JsonElement {
        val (title, shellArgs) = parse(args)
        return CodingBackgroundTasks.start(sessionId, turnId, "bash", title) { _, _, cancel ->
            BashTool(WorkspaceTools(cwd), cancel = cancel, maxOutputChars = outputLimit, shell = shell).executeBlocking(shellArgs)
        }
    }

    companion object {
        const val NAME = "run_background"

        internal fun parse(args: JsonElement): Pair<String, JsonObject> {
            val obj = args.asJsonObject.deepCopy()
            fun required(key: String): String {
                val value = obj.remove(key)
                require(value?.isJsonPrimitive == true && value.asJsonPrimitive.isString) { "缺少 $key" }
                return value.asString.trim().also { require(it.isNotEmpty()) { "$key 不能为空" } }
            }
            val command = required("command")
            val title = required("description")
            require(title.length <= 200) { "后台任务标题最多 200 字符" }
            val timeout = obj.get("timeout_secs")?.let {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "timeout_secs 必须是整数" }
                it.asString.toIntOrNull()?.takeIf { seconds -> seconds in 1..300 }
                    ?: throw IllegalArgumentException("timeout_secs 必须为 1–300 秒")
            } ?: 30
            obj.addProperty("command", command)
            obj.addProperty("timeout_secs", timeout)
            // cwd 原样交给 BashTool，前台和后台使用同一套工作目录规则。
            return title to obj
        }
    }
}
