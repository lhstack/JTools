package com.lhstack.tools.agent.coding

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal data class PromptFileEntry(
    @SerializedName("id") val id: String,
    @SerializedName("enabled") val enabled: Boolean = true,
    @SerializedName("path") val path: String? = null,
)

/** Local IDE workspace state, deliberately independent of environments and sessions. */
internal object CodingPromptFileSupport {
    private const val USER = "user-agents"
    private const val PROJECT = "project-agents"
    private const val MAX_FILE_BYTES = 256 * 1024
    private val gson = Gson()
    private val listType = object : TypeToken<List<PromptFileEntry>>() {}.type
    private val defaults = listOf(PromptFileEntry(USER), PromptFileEntry(PROJECT))

    fun entries(project: Project): List<PromptFileEntry> = readEntries(stateFile(project))

    @Synchronized
    fun mutate(project: Project, update: (MutableList<PromptFileEntry>) -> Unit) {
        val file = stateFile(project)
        val entries = readEntries(file).toMutableList()
        update(entries)
        writeEntries(file, entries)
    }

    private fun stateFile(project: Project): Path = stateFile(
        Path.of(PathManager.getConfigPath()).resolve("jtools/coding-prompt-files"),
        Path.of(requireNotNull(project.basePath) { "项目没有本地目录" }),
    )

    internal fun stateFile(directory: Path, root: Path): Path {
        val projectKey = root.toRealPath().toString().toByteArray(StandardCharsets.UTF_8)
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(projectKey))
        return directory.resolve("$hash.json")
    }

    internal fun readEntries(file: Path): List<PromptFileEntry> {
        val json = try {
            Files.readString(file)
        } catch (_: NoSuchFileException) {
            return defaults
        }
        return requireNotNull(gson.fromJson<List<PromptFileEntry>>(json, listType)) { "提示词附件配置无效：$file" }
    }

    // 在返回变更结果前写入，不依赖 IDE 的自动保存；读者只会看到完整的旧版或新版。
    internal fun writeEntries(file: Path, entries: List<PromptFileEntry>) {
        val directory = Files.createDirectories(file.parent)
        val temporary = Files.createTempFile(directory, ".prompt-files-", ".tmp")
        try {
            Files.writeString(temporary, gson.toJson(entries))
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun views(project: Project): List<Map<String, Any>> {
        val root = Path.of(requireNotNull(project.basePath) { "项目没有本地目录" })
        return entries(project).map { entry ->
            val file = path(root, entry)
            mapOf("id" to entry.id, "path" to file.toString(), "enabled" to entry.enabled,
                "builtIn" to (entry.path == null), "exists" to Files.exists(file), "label" to when (entry.id) {
                    USER -> "用户 AGENTS.md"
                    PROJECT -> "项目 AGENTS.md"
                    else -> file.fileName.toString()
                })
        }
    }

    fun custom(file: Path) = PromptFileEntry(UUID.randomUUID().toString(), path = file.toString())

    private fun path(root: Path, entry: PromptFileEntry, home: Path = Path.of(System.getProperty("user.home"))): Path =
        when (entry.id) {
            USER -> home.resolve(".jtools/AGENTS.md")
            PROJECT -> root.resolve("AGENTS.md")
            else -> Path.of(requireNotNull(entry.path)).also { require(it.isAbsolute) { "提示词附件需要绝对路径" } }
        }

    fun readForProject(project: Project?, workspace: Path): List<Pair<Path, String>> =
        read(project?.basePath?.let(Path::of) ?: workspace, project?.let(::entries) ?: defaults)

    fun read(root: Path, entries: List<PromptFileEntry>, home: Path = Path.of(System.getProperty("user.home"))): List<Pair<Path, String>> {
        val seen = mutableSetOf<Path>()
        return entries.filter { it.enabled }.mapNotNull { entry ->
            val file = path(root, entry, home)
            try {
                val canonical = file.toRealPath()
                if (!seen.add(canonical)) return@mapNotNull null
                require(Files.isRegularFile(canonical)) { "提示词附件必须是普通文件" }
                val bytes = Files.newInputStream(canonical).use { it.readNBytes(MAX_FILE_BYTES + 1) }
                require(bytes.size <= MAX_FILE_BYTES) { "提示词附件超过 256 KiB" }
                val text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
                canonical to text
            } catch (_: NoSuchFileException) {
                null
            } catch (error: Exception) {
                throw IllegalArgumentException("无法读取提示词附件 $file：${error.message ?: "不是有效的 UTF-8 文件"}", error)
            }
        }
    }
}
