package com.lhstack.tools.agent.coding

import com.lhstack.tools.llm.ToolExecutionStatus
import com.lhstack.tools.llm.ToolExecutionResult
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lhstack.tools.agent.PluginFunctionToolSupport
import com.lhstack.tools.agent.model.http.ModelCancel
import com.lhstack.tools.agent.model.log.ModelLogContext
import com.lhstack.tools.agent.model.log.ModelRequestException
import com.lhstack.tools.agent.model.params.ModelResolver
import com.lhstack.tools.agent.model.provider.AgentRuntime
import com.lhstack.tools.agent.model.tools.PluginFunctionTool
import com.lhstack.tools.agent.model.tools.RuntimeTools
import com.lhstack.tools.db.service.AgentService
import com.lhstack.tools.db.service.CatalogService
import com.lhstack.tools.db.service.ChatSessionService
import com.lhstack.tools.db.service.CodingEnvironmentConfig
import com.lhstack.tools.db.service.CodingSubagentEntry
import com.lhstack.tools.db.service.MessageStoreService
import com.lhstack.tools.db.service.ResourceConfigService
import com.lhstack.tools.llm.Message
import com.lhstack.tools.llm.ToolDefinition
import com.lhstack.tools.llm.ToolDyn
import com.lhstack.tools.llm.Usage
import com.lhstack.tools.llm.provider.ModelRuntime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private data class ResolvedSubagent(
    val scope: String,
    val id: String,
    val agent: com.lhstack.tools.db.service.AgentRecord,
    val policy: CodingSubagentEntry,
)

object CodingSubagentTools {
    fun create(
        environment: CodingEnvironmentConfig,
        resources: com.lhstack.tools.agent.resources.RuntimeResourceSnapshot,
        sessionId: Long,
        turnId: String,
        cwd: String,
        toolCancelSlot: AtomicReference<ModelCancel>?,
        broadcaster: (JsonObject) -> Unit,
        project: com.intellij.openapi.project.Project?,
    ): List<ToolDyn> {
        val global =
            if (environment.subagents.enabled)
                environment.subagents.agents.map { entry ->
                    val id = entry.agentId ?: error("环境 SubAgent 缺少 agent_id")
                    val agent = AgentService.agentById(id) ?: error("环境 SubAgent $id 不存在")
                    require(agent.enabled) { "SubAgent ${agent.name} 已禁用" }
                    ResolvedSubagent("global", id.toString(), agent, entry)
                }
            else emptyList()
        val local =
            resources.projectAgents.map { (key, value) ->
                ResolvedSubagent(
                    "project",
                    key,
                    value.agent,
                    CodingSubagentEntry(
                        accessMode = value.accessMode,
                        bashEnabled = value.bashEnabled,
                    ),
                )
            }
        val entries = global + local
        if (entries.isEmpty()) return emptyList()
        return listOf(
            SubagentsListTool(entries),
            SubagentRunTool(
                entries = entries,
                resources = resources,
                sessionId = sessionId,
                turnId = turnId,
                cwd = cwd,
                toolCancelSlot = toolCancelSlot,
                broadcaster = broadcaster,
                project = project,
            ),
        )
    }
}

private class SubagentsListTool(private val entries: List<ResolvedSubagent>) : ToolDyn {
    override fun definition(prompt: String): ToolDefinition =
        ToolDefinition(
            name = "subagents_list",
            description = "列出当前编码环境允许调用的 SubAgent。",
            parameters =
                JsonParser.parseString(
                    """{"type":"object","properties":{"scope":{"type":"string","enum":["global","project"]}},"required":[]}"""
                ),
        )

    override fun callJsonBlocking(args: JsonElement): JsonElement {
        val agents = JsonArray()
        val scope = args.takeIf { it.isJsonObject }?.asJsonObject?.get("scope")?.asString
        require(scope == null || scope in setOf("global", "project")) { "scope 无效" }
        entries
            .filter { scope == null || it.scope == scope }
            .forEach { entry ->
                val agentId = entry.id
                val agent = entry.agent
                agents.add(
                    JsonObject().apply {
                        addProperty("id", agentId)
                        addProperty("name", agent.name)
                        addProperty("description", agent.description ?: "")
                        addProperty("scope", entry.scope)
                        addProperty("access_mode", entry.policy.accessMode)
                    }
                )
            }
        return JsonObject().apply { add("agents", agents) }
    }
}

private class SubagentRunTool(
    private val entries: List<ResolvedSubagent>,
    private val resources: com.lhstack.tools.agent.resources.RuntimeResourceSnapshot,
    private val sessionId: Long,
    private val turnId: String,
    private val cwd: String,
    private val toolCancelSlot: AtomicReference<ModelCancel>?,
    private val broadcaster: (JsonObject) -> Unit,
    private val project: com.intellij.openapi.project.Project?,
) : ToolDyn {
    override val executionTimeoutSeconds: Long
        get() = maxOf(1800L, entries.maxOfOrNull { it.agent.maxRuntimeSecs ?: 0L } ?: 0L) + 10L

    override fun definition(prompt: String): ToolDefinition =
        ToolDefinition(
            name = "subagent_run",
            description = "运行当前编码环境允许的 SubAgent 执行隔离子任务。SubAgent 继承当前工作区，不能再调用其他 SubAgent。设置 background 后立即返回 run_id，结果自动送达，不要轮询或重复运行。",
            parameters =
                JsonParser.parseString(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "agent_id": {"type": "string", "description": "清单中的数据库 ID 或项目 key"},
                        "scope": {"type":"string","enum":["global","project"]},
                        "title": {"type": "string", "description": "本次运行的短标题，显示在时间线中"},
                        "task": {"type": "string", "description": "交给 SubAgent 的完整任务"},
                        "context": {"type": "string", "description": "可选补充上下文"},
                        "background": {"type": "boolean", "description": "后台运行，默认 false"}
                      },
                      "required": ["scope", "agent_id", "title", "task"]
                    }
                    """
                        .trimIndent()
                ),
        )

    override fun executeBlocking(args: JsonElement): ToolExecutionResult = executionResult(callJsonBlocking(args).asJsonObject)

    private fun executionResult(result: JsonObject): ToolExecutionResult {
        if (result["status"].asString == "accepted") return ToolExecutionResult(result)
        val status = ToolExecutionStatus.fromValue(result["status"].asString)
        val output = result["output"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
        val error = result["error"]?.takeUnless { it.isJsonNull }?.asString
        val text = when (status) {
            ToolExecutionStatus.COMPLETED -> output.ifBlank { "SubAgent 执行完成，无输出。" }
            ToolExecutionStatus.FAILED -> listOfNotNull("工具调用失败: ${requireNotNull(error)}", output.takeIf { it.isNotBlank() }).joinToString("\n\n")
            ToolExecutionStatus.CANCELLED -> "用户手动取消"
        }
        return ToolExecutionResult(result, status = status, text = text)
    }

    override fun callJsonBlocking(args: JsonElement): JsonElement {
        val obj =
            args.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IllegalArgumentException("SubAgent 参数必须是 JSON object")
        val agentId =
            obj.get("agent_id")?.takeIf { it.isJsonPrimitive }?.asString ?: error("缺少 agent_id")
        val scope = obj.get("scope")?.asString ?: error("缺少 scope")
        val title = obj.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val task = obj.get("task")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val context =
            obj.get("context")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        require(title.length in 1..200) { "SubAgent title 必须为 1–200 字符" }
        require(task.isNotEmpty()) { "SubAgent task 不能为空" }
        val entry =
            entries.firstOrNull { it.id == agentId && it.scope == scope }
                ?: throw IllegalStateException("当前编码环境未授权该 SubAgent")
        val background = obj.get("background")?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "background 必须是布尔值" }
            it.asBoolean
        } ?: false
        if (background) {
            return CodingBackgroundTasks.start(sessionId, turnId, "subagent", title) { runId, eventId, parentCancel ->
                executionResult(runSubagent(entry, title, task, context, runId, parentCancel, eventId))
            }
        }
        return runSubagent(entry, title, task, context, "coding_subagent_${UUID.randomUUID().toString().replace("-", "")}", toolCancelSlot?.get())
    }

    private fun runSubagent(
        resolved: ResolvedSubagent,
        title: String,
        task: String,
        context: String?,
        runId: String,
        parentCancel: ModelCancel?,
        backgroundEventId: Long? = null,
    ): JsonObject {
        val agent = resolved.agent
        val agentId = "${resolved.scope}:agent:${resolved.id}"
        val entry = resolved.policy
        val providerId = agent.providerId ?: throw IllegalStateException("SubAgent 缺少供应商")
        val modelId = agent.modelId ?: throw IllegalStateException("SubAgent 缺少模型")
        val provider =
            CatalogService.providerById(providerId)
                ?: throw IllegalStateException("供应商 `$providerId` 不存在")
        val modelEntity =
            CatalogService.modelById(modelId) ?: throw IllegalStateException("模型 `$modelId` 不存在")
        val model = ModelResolver.resolveFromStore(provider, modelEntity)
        val skillsRoot = ResourceConfigService.global.skillsRootDir()
        val availableSkills = ResourceConfigService.global.listSkills()
        val enabledSkills = AgentRuntime.enabledSkills(agent.extConfig, availableSkills)
        val enabledTools = restrictedTools(AgentRuntime.enabledTools(agent.extConfig), entry)
        val subagentToolSlot = AtomicReference<ModelCancel>()
        val cancel = ModelCancel(subagentToolSlot)
        val session = ChatSessionService.sessionById(sessionId)
        val sessionName = session?.title?.takeIf { it.isNotBlank() } ?: "coding-$sessionId"
        val sessionKey = sessionId.toString()
        val tools =
            (RuntimeTools.create(
                    workspace = cwd,
                    enabledTools = enabledTools,
                    enabledSkills = enabledSkills,
                    skillsRootDir = skillsRoot,
                    cancel = cancel,
                    project = project,
                    codingSession = true,
                    subagentSession = true,
                    readOnly = entry.accessMode == "read_only",
                    skillSources =
                        resources.skills.map {
                            if (it.scope == "global")
                                it.copy(enabled = it.enabled.intersect(enabledSkills))
                            else it
                        },
                    resourceLookup = {
                        val current = resources.refresh?.invoke() ?: resources
                        current.copy(
                            skills =
                                current.skills.map { source ->
                                    if (source.scope == "global")
                                        source.copy(
                                            enabled =
                                                source.enabled.intersect(
                                                    AgentRuntime.enabledSkills(
                                                        agent.extConfig,
                                                        ResourceConfigService.global.listSkills(),
                                                    )
                                                )
                                        )
                                    else source
                                }
                        )
                    },
                ) +
                    PluginFunctionToolSupport.enabledEntries(
                            enabled = agent.extConfig.pluginFunctions.enabled,
                            includeNew = agent.extConfig.pluginFunctions.includeNew,
                            disabled = agent.extConfig.pluginFunctions.disabled,
                            project = project,
                            sessionName = sessionName,
                            sessionId = sessionKey,
                        )
                        .map { entry ->
                            PluginFunctionTool(
                                toolName = entry.toolName,
                                function = entry.function,
                                sessionName = sessionName,
                                sessionId = sessionKey,
                                provider = provider.name,
                                model =
                                    modelEntity.displayName?.takeIf { it.isNotBlank() }
                                        ?: modelEntity.modelId,
                            )
                        })
                .toMutableList()
        val resourceTools =
            AgentRuntime.resourceTools(
                agent.extConfig,
                AgentRuntime.Request(
                    agentId = agent.id ?: 0L,
                    sessionId = sessionId,
                    prompt = task,
                    triggerType = "coding_subagent",
                    workspace = cwd,
                    project = project,
                    skillsRootDir = skillsRoot,
                    cancel = cancel,
                    toolCancel = cancel,
                ),
                model,
            )
        tools.addAll(resourceTools)
        val preamble = buildString {
            append("## Coding SubAgent\n")
            append("- Agent：${agent.name}\n")
            append("- 工作空间 / 默认 CWD：$cwd\n")
            append("- 访问模式：${entry.accessMode}\n")
            append("- 你是当前项目的子任务执行者，历史仅来自当前会话相同子代理，不能调用其他 SubAgent。\n\n")
            append(AgentRuntime.personaPrompt(agent.extConfig))
            val extra = agent.extraPrompt?.trim().orEmpty()
            if (extra.isNotEmpty()) append(extra).append("\n")
        }
        val globalSkillPrompt =
            availableSkills
                .filter {
                    it.available &&
                        it.name in enabledSkills &&
                        it.name in
                            resources.skills.first { source -> source.scope == "global" }.enabled
                }
                .joinToString("\n") { "- Skill [global] ${it.name}: ${it.description.orEmpty()}" }
        val scopedPreamble = preamble + resources.prompt() + "\n" + globalSkillPrompt
        val prompt = if (context.isNullOrBlank()) "任务：$task" else "任务：$task\n\n补充上下文：$context"
        if (parentCancel?.isCancelled() == true) throw com.lhstack.tools.agent.model.http.ModelRequestCancelledException()
        val recorder =
            UnifiedMessageEventRecorder.startSubagentEvent(
                sessionId = sessionId,
                turnId = turnId,
                runId = runId,
                agentId = agentId,
                agentName = agent.name,
                title = title,
                task = task,
                broadcaster = broadcaster,
                backgroundEventId = backgroundEventId,
            )
        val subagentModelCancel = ModelCancel()
        val timedOut = AtomicBoolean(false)
        val interruptId =
            parentCancel?.registerInterrupt {
                subagentModelCancel.cancel()
                subagentToolSlot.get()?.cancel()
            }
        val timeoutSeconds = agent.maxRuntimeSecs ?: 1800L.takeIf { backgroundEventId != null }
        val timeoutExecutor =
            timeoutSeconds?.let {
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor { action ->
                    Thread(action, "jtools-subagent-timeout").apply { isDaemon = true }
                }
            }
        val timeoutTask =
            timeoutSeconds?.let { seconds ->
                timeoutExecutor!!.schedule(
                    {
                        timedOut.set(true)
                        subagentModelCancel.cancel()
                        subagentToolSlot.get()?.cancel()
                    },
                    seconds,
                    java.util.concurrent.TimeUnit.SECONDS,
                )
            }
        return try {
            val result =
                ModelRuntime.execute(
                    model = model,
                    agentMaxTurns = null,
                    preamble = scopedPreamble,
                    promptMessage = Message.user(prompt),
                    history =
                        SubagentHistorySupport.prepare(
                            agent.runtimeParams,
                            if (agent.runtimeParams.includeHistory)
                                MessageStoreService.subagentHistoryEvents(
                                    sessionId,
                                    agentId,
                                    agent.runtimeParams.maxHistoryMessages,
                                )
                            else emptyList(),
                            agentId,
                            turnId,
                            scopedPreamble,
                            prompt,
                            model,
                        ),
                    tools = tools,
                    logContext =
                        ModelLogContext(
                            sourceType = "coding_subagent",
                            sourceId = "$turnId:$agentId",
                            agentId = agent.id,
                            messageType = "coding_subagent",
                            requestSnapshot =
                                JsonObject().apply {
                                    addProperty("parent_turn_id", turnId)
                                    addProperty("cwd", cwd)
                                    addProperty("scope", resolved.scope)
                                    addProperty("access_mode", entry.accessMode)
                                },
                        ),
                    environmentId = null,
                    streamed = model.stream,
                    eventSink = recorder.streamSink(turnId),
                    cancel = subagentModelCancel,
                    toolCancel = ModelCancel(subagentToolSlot),
                    toolCancelSlot = subagentToolSlot,
                )
            if (subagentModelCancel.isCancelled()) throw com.lhstack.tools.agent.model.http.ModelRequestCancelledException()
            val payload =
                subagentResult(
                    runId,
                    agentId,
                    agent.name,
                    title,
                    task,
                    "completed",
                    result.modelLogId,
                    result.value,
                    null,
                )
            recorder.recordTurnUsage(turnId, result.value.get("usage") ?: JsonObject())
            recorder.completeTurn(turnId)
            recorder.finishSubagentEvent(MessageEventStatus.COMPLETED, payload)
            payload
        } catch (error: Exception) {
            val cancelled = parentCancel?.isCancelled() == true
            val status = if (cancelled) "cancelled" else "failed"
            val message = if (timedOut.get() && !cancelled) "SubAgent 执行超时（$timeoutSeconds 秒）" else (error.message ?: error.toString())
            val requestError = error as? ModelRequestException
            val eventStatus =
                if (cancelled) MessageEventStatus.CANCELLED else MessageEventStatus.FAILED
            if (cancelled) recorder.recordCancellation(turnId)
            else recorder.recordFailure(turnId, message)
            val payload =
                subagentResult(
                    runId,
                    agentId,
                    agent.name,
                    title,
                    task,
                    status,
                    requestError?.logId,
                    requestError?.partialResponse ?: JsonObject(),
                    message.takeUnless { cancelled },
                )
            recorder.finishSubagentEvent(eventStatus, payload, message.takeUnless { cancelled })
            payload
        } finally {
            timeoutTask?.cancel(false)
            timeoutExecutor?.shutdownNow()
            interruptId?.let { parentCancel?.clearInterrupt(it) }
        }
    }

    private fun restrictedTools(agentTools: Set<String>, entry: CodingSubagentEntry): Set<String> {
        val enabled = agentTools.toMutableSet()
        when (entry.accessMode) {
            "read_only" -> {
                enabled.removeAll(
                    setOf(
                        "write_project_files",
                        "replace_project_text",
                        "bash",
                        "format_project_files",
                    )
                )
            }
            "workspace_write" -> {
                if (!entry.bashEnabled) enabled.remove("bash")
            }
            else -> throw IllegalStateException("SubAgent access_mode 无效")
        }
        return enabled
    }

    private fun subagentResult(
        runId: String,
        agentId: String,
        agentName: String,
        title: String,
        task: String,
        status: String,
        modelLogId: Long?,
        response: JsonObject,
        error: String?,
    ): JsonObject {
        val timeline =
            response.get("event_timeline")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
        response
            .get("usage")
            ?.takeIf { it.isJsonObject && it.asJsonObject.size() > 0 }
            ?.let { usage ->
                timeline.add(
                    JsonObject().apply {
                        addProperty("type", "token_usage")
                        add("usage", Usage.withoutAttribution(usage))
                        addProperty("occurred_at", java.time.Instant.now().toString())
                    }
                )
            }
        return JsonObject().apply {
            add(
                "agent",
                JsonObject().apply {
                    addProperty("id", agentId)
                    addProperty("name", agentName)
                },
            )
            addProperty("run_id", runId)
            addProperty("title", title)
            addProperty("task", task)
            addProperty("status", status)
            if (modelLogId != null) addProperty("model_log_id", modelLogId)
            else add("model_log_id", com.google.gson.JsonNull.INSTANCE)
            add("output", response.get("response") ?: com.google.gson.JsonNull.INSTANCE)
            add("timeline", timeline)
            if (error != null) addProperty("error", error)
            else add("error", com.google.gson.JsonNull.INSTANCE)
        }
    }
}
