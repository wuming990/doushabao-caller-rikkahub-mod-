package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import androidx.core.net.toUri
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.BoundWorkspace as WorkspaceBinding
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid

private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
private const val SHELL_TIMEOUT_MAX_SECONDS = 600L

/**
 * 发布到聊天的文件上限; 只做流式拷贝, 内容不进入对话, 因此可以远大于读取上限。
 * v270：用户要求从 256MB 提到 10GB（流式拷贝无内存压力，实际只受手机剩余存储限制）。
 */
private const val MAX_PUBLISH_FILE_BYTES = 10L * 1024 * 1024 * 1024

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to true,
)

/** v1017: official 3.1.1 tool-name set for file-writing capabilities. */
val WorkspaceFileWriteToolNames: Set<String> = setOf("workspace_write_file", "workspace_edit_file")

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    defaultTimeoutSeconds: Int = 0,
    conversationId: Uuid? = null,
    backgroundShellManager: BackgroundShellManager? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
    val layout = workspaceRepository.layoutOf(workspace)
        // Keep legacy SSH declarations for an incomplete profile, never a local execution fallback.
        ?: if (workspace.isSsh()) WorkspaceLayout("/", emptyList()) else return emptyList()
    return createWorkspaceTools(listOf(BoundWorkspace(workspace, layout, cwd)), workspaceRepository,
        conversationId, backgroundShellManager, defaultTimeoutSeconds)
}

// v1082: only ChatService's regular chat uses this route. Keep the shared factory unchanged.
internal suspend fun createPrimaryWorkspaceTools(
    workspaceId: String,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    defaultTimeoutSeconds: Int = 0,
    knownWorkspace: WorkspaceEntity? = null,
): List<Tool> {
    val workspace = knownWorkspace ?: workspaceRepository.getById(workspaceId)
    if (workspace == null || workspace.id != workspaceId || workspace.shellStatus != me.rerere.workspace.WorkspaceShellStatus.READY.name) return emptyList()
    val layout = workspaceRepository.layoutOf(workspace)
        // Keep legacy SSH declarations for an incomplete profile, never a local execution fallback.
        ?: if (workspace.isSsh()) WorkspaceLayout("/", emptyList()) else return emptyList()
    return createWorkspaceTools(listOf(BoundWorkspace(workspace, layout, cwd)), workspaceRepository,
        defaultTimeoutSeconds = defaultTimeoutSeconds, primaryChat = true)
}

/** 有多个工作区时，工具多一个必填的 workspace 参数，由模型指明在哪个里执行。 */
fun createWorkspaceTools(
    workspaces: List<BoundWorkspace>,
    workspaceRepository: WorkspaceRepository,
    conversationId: Uuid? = null,
    backgroundShellManager: BackgroundShellManager? = null,
    defaultTimeoutSeconds: Int = 0,
    primaryChat: Boolean = false,
): List<Tool> {
    if (workspaces.isEmpty()) return emptyList()
    val selectable = workspaces.size > 1
    val all = WorkspaceTargets(workspaces.toList(), selectable)
    // 在按能力过滤前排除标识冲突，避免同名目标只剩一个时误选。
    require(all.workspaces.distinctBy { it.label }.size == all.workspaces.size) { "Ambiguous workspace labels" }
    fun targets(predicate: (BoundWorkspace) -> Boolean) = WorkspaceTargets(all.workspaces.filter(predicate), selectable)

    // v1017 合并官方 3.1.1：按工作区能力装配。远程 SSH 的 fileWriteTools=false ——
    // SFTP 覆盖写入时服务器打开文件就清空原内容，写到一半断线会留下残缺文件；
    // 那种工作区里改文件应当走 shell，不该拿到「直接写 / 直接改」两颗工具。
    val writable = targets { it.entity.capabilities().fileWriteTools }
    val publishable = targets { !it.entity.isSandbox() }
    // 官方 3.1.2：后台命令按会话归属，没有会话或环境不支持时不提供
    val background = backgroundShellManager
        ?.takeIf { !primaryChat && all.workspaces.any { it.entity.capabilities().backgroundShell } }
        ?.let { manager -> conversationId?.let { BackgroundShell(manager, it) } }
    return buildList {
        add(createReadFileTool(all, workspaceRepository, primaryChat))
        if (writable.workspaces.isNotEmpty()) {
            add(createWriteFileTool(writable, workspaceRepository))
            add(createEditFileTool(writable, workspaceRepository))
        }
        add(createShellTool(all, workspaceRepository, defaultTimeoutSeconds, background))
        if (publishable.workspaces.isNotEmpty()) add(createPublishFileTool(publishable, workspaceRepository))
        if (background != null) {
            add(createShellOutputTool(background))
            add(createShellKillTool(background))
        }
        if (primaryChat) addAll(createLocalQueryTools(targets { it.entity.capabilities().localFiles }, workspaceRepository))
    }
}

/** [workspaces] 只含当前工具支持的目标；即使只剩一个，也要按原绑定列表决定是否必填。 */
internal class WorkspaceTargets(val workspaces: List<BoundWorkspace>, val selectable: Boolean) {
    private val labels: String get() = workspaces.joinToString { "\"${it.label}\"" }

    fun resolve(input: JsonElement): BoundWorkspace {
        val params = input.jsonObject
        if (!selectable && "workspace" !in params) return workspaces.single()
        val label = params.string("workspace")?.takeIf { it.isNotBlank() }
            ?: error("workspace is required. Available workspaces for this tool: $labels")
        return workspaces.singleOrNull { it.label == label }
            ?: error("Workspace \"$label\" is not available for this tool. Available workspaces: $labels")
    }

    fun needsApproval(
        toolName: String,
        input: JsonElement,
        extraCheck: (BoundWorkspace) -> Boolean = { false },
    ): Boolean {
        val workspace = runCatching { resolve(input) }.getOrNull() ?: return false
        return resolveWorkspaceToolApproval(toolName, workspace.entity.toolApprovalOverrides()) || extraCheck(workspace)
    }

    // v1082：把审批时选中的行绑定到实际 I/O；不要把首个工作区的绑定套到其他目标上。
    fun execute(block: suspend (BoundWorkspace, JsonObject) -> List<UIMessagePart>): suspend (JsonElement) -> List<UIMessagePart> = { input ->
        val workspace = resolve(input)
        withContext(WorkspaceBinding(workspace.entity)) { block(workspace, input.jsonObject) }
    }

    fun required(vararg names: String): List<String> =
        if (selectable) listOf("workspace") + names else names.toList()

    fun putWorkspaceProperty(builder: JsonObjectBuilder) {
        if (!selectable) return
        builder.put("workspace", buildJsonObject {
            put("type", "string")
            put("enum", buildJsonArray { workspaces.forEach { add(it.label) } })
            put(
                "description",
                "Identifier of the workspace to operate in. Workspace directories: " +
                    workspaces.joinToString { "${it.label} = ${it.layout.workspaceDir}" }
            )
        })
    }

    fun putPathProperty(builder: JsonObjectBuilder) {
        builder.put("path", buildJsonObject {
            put("type", "string")
            put(
                "description",
                if (selectable) "Absolute path inside the selected workspace."
                else "Absolute path inside the workspace. Use ${workspaces.single().layout.workspaceDir} for the workspace files area."
            )
        })
    }

    fun describeFileTool(action: String): String =
        if (selectable) {
            "$action in the workspace selected with the workspace parameter. Paths must be absolute inside that workspace."
        } else {
            "$action using the assistant's bound workspace. Paths must be absolute. " +
                "Use ${workspaces.single().layout.workspaceDir} for the workspace files area."
        }
}

/** 沿用六项本地查询的参数、审批和实现，只在外层选择并绑定工作区。 */
private fun createLocalQueryTools(targets: WorkspaceTargets, repository: WorkspaceRepository): List<Tool> {
    if (targets.workspaces.isEmpty()) return emptyList()
    val byWorkspace = targets.workspaces.associateWith { workspace ->
        val approval = resolveWorkspaceToolApproval("workspace_read_file", workspace.entity.toolApprovalOverrides())
        localQueryTools(workspace.id, repository, approval).associateBy { it.name }
    }
    fun JsonObject.localArgs() = if ("workspace" in this) JsonObject(this - "workspace") else this
    return byWorkspace.values.first().values.map { tool ->
        fun selected(workspace: BoundWorkspace) = byWorkspace.getValue(workspace).getValue(tool.name)
        tool.copy(
            parameters = {
                val schema = tool.parameters() as? InputSchema.Obj
                if (!targets.selectable) schema else InputSchema.Obj(
                    properties = buildJsonObject {
                        targets.putWorkspaceProperty(this)
                        schema?.properties?.forEach { (key, value) -> put(key, value) }
                    },
                    required = listOf("workspace") + schema?.required.orEmpty(),
                )
            },
            needsApproval = { input ->
                val workspace = runCatching { targets.resolve(input) }.getOrNull()
                workspace != null && selected(workspace).needsApproval(input.jsonObject.localArgs())
            },
            execute = targets.execute { workspace, params ->
                selected(workspace).execute(params.localArgs())
            },
        )
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

internal fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    targets: WorkspaceTargets,
    workspaceRepository: WorkspaceRepository,
    primaryChat: Boolean,
) = Tool(
    name = "workspace_read_file",
    description = targets.describeFileTool("Read a file") +
        " Supports UTF-8 text files and image files (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                targets.putWorkspaceProperty(this)
                targets.putPathProperty(this)
            },
            required = targets.required("path"),
        )
    },
    needsApproval = { targets.needsApproval("workspace_read_file", it) },
    execute = targets.execute { workspace, params ->
        val workspaceId = workspace.id
        val localChat = primaryChat && workspace.entity.capabilities().localFiles
        val path = params.absolutePath("path")
        if (path.isImagePath()) {
            workspaceRepository.readImageInRootfs(workspaceId, path)
        } else {
            fun result(text: String) = listOf(UIMessagePart.Text(buildJsonObject {
                put("path",path);put("text",text)
            }.toString()))
            if (localChat) workspaceRepository.localQuery(workspaceId, path) { file, _ ->
                file.withStablePath { result(it.readWorkspaceText(MAX_READ_FILE_BYTES)) }
            } else result(workspaceRepository.readTextInRootfs(workspaceId, path))
        }
    },
)

private fun createWriteFileTool(
    targets: WorkspaceTargets,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = targets.describeFileTool("Write a UTF-8 text file"),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                targets.putWorkspaceProperty(this)
                targets.putPathProperty(this)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
            },
            required = targets.required("path", "text"),
        )
    },
    needsApproval = { input ->
        targets.needsApproval("workspace_write_file", input) { input.pathOutsideWritableRoots(it.layout, "path") }
    },
    execute = targets.execute { workspace, params ->
        val path = params.absolutePath("path")
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        val entry = workspaceRepository.writeTextInRootfs(workspace, path, text, overwrite)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createEditFileTool(
    targets: WorkspaceTargets,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = targets.describeFileTool("Edit a UTF-8 text file") +
        " Provide old_text and new_text. By default old_text must occur exactly once; set replace_all=true to replace every occurrence." +
        " If no exact match is found, whitespace-tolerant line matching is attempted automatically.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                targets.putWorkspaceProperty(this)
                targets.putPathProperty(this)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
            },
            required = targets.required("path", "old_text", "new_text"),
        )
    },
    needsApproval = { input ->
        targets.needsApproval("workspace_edit_file", input) { input.pathOutsideWritableRoots(it.layout, "path") }
    },
    execute = targets.execute { workspace, params ->
        val path = params.absolutePath("path")
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "old_text must not be empty" }

        val original = workspaceRepository.readTextInRootfs(workspace.id, path)
        // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
        val result = try {
            replaceText(original, oldText, newText, replaceAll)
        } catch (e: IllegalArgumentException) {
            error("${e.message} (path: $path)")
        }
        val entry = workspaceRepository.writeTextInRootfs(workspace, path, result.updated, overwrite = true)
        val diff = generateUnifiedDiff(original, result.updated, entry.path)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", result.replacements)
                    if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

private fun createPublishFileTool(
    targets: WorkspaceTargets,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_publish_file",
    description = buildString {
        append("Publish a file from the workspace into the conversation so the user can see it directly under the message, and open, export or share it. ")
        append("Use this AFTER writing or generating a deliverable file (report, script, document, archive, APK, etc.) so the user can access it without opening the workspace file manager. ")
        append("Large binaries such as APK installers are streamed, so files far beyond the read-file limit can be published. ")
        append("Use an absolute path in the source workspace. ")
        // v288：图片直显。真机实测（用户截图确认）：Markdown 的 ![](file://...) 一定空白 ——
        // markdown 库的 XssSafeLinks 把 file:/data: 协议列入黑名单（放行例外只有
        // data:image/(gif|png|jpeg|webp)，但那条路真机也没渲染出来）。
        // 唯一走得通的是原始 HTML <img>，它不经过那个过滤。
        append("For image files the picture is also attached as an image part, so a tappable thumbnail appears under the tool step. ")
        append("The result also carries a local `uri`. ")
        append("To place the picture inline in your reply at full size, write raw HTML: <img src=\"THE_URI\" />. ")
        append("Do NOT use markdown image syntax with a file: address — the markdown renderer blocks the file: scheme and you will get a blank gap.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                targets.putWorkspaceProperty(this)
                targets.putPathProperty(this)
            },
            required = targets.required("path"),
        )
    },
    needsApproval = { targets.needsApproval("workspace_publish_file", it) },
    execute = targets.execute { workspace, params ->
        val path = params.absolutePath("path")
        val published = workspaceRepository.publishFileInRootfs(workspace.id, path)
        // v288：图片直显。以前一律只产出 Document（文件卡片），图片文件也只能看到一张卡片。
        // 现在图片额外产出一个 Image 部件（工具卡片里的缩略图，点开放大），
        // 并把本地地址回给模型 —— 不回地址的话模型只能靠手工推算宿主机路径，极易算错成空白。
        // Document 保留不动：那张卡片还负责「打开 / 导出 / 分享」。
        val isImage = published.mime.startsWith("image/")
        buildList {
            add(
                UIMessagePart.Document(
                    url = published.uri,
                    fileName = published.fileName,
                    mime = published.mime,
                )
            )
            if (isImage) {
                add(UIMessagePart.Image(url = published.uri))
            }
            add(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("path", path)
                        put("published", true)
                        put("fileName", published.fileName)
                        put("uri", published.uri)
                        if (isImage) {
                            put("inlineHtml", "<img src=\"${published.uri}\" />")
                        }
                    }.toString()
                )
            )
        }
    },
)

private suspend fun WorkspaceRepository.publishFileInRootfs(
    workspaceId: String,
    path: String,
): PublishedWorkspaceFile {
    // 发布走流式拷贝, 上限独立于 MAX_READ_FILE_BYTES:
    // 读文件给模型看必须限制在 8MB (否则会把大文件塞进对话), 但发给用户的附件不需要进对话内容,
    // 因此可以放宽到几百兆, 让 APK 这类安装包能直接出现在消息下面.
    // v1017：改用按环境分发的 absoluteFileSize —— SSH 工作区的文件在远端，
    // 用 rootfsFileSize 会去本机 rootfs 里找同一个路径（读不到或读到别人）。我方 10GB 发布上限不变。
    val size = absoluteFileSize(workspaceId, path)
    require(size <= MAX_PUBLISH_FILE_BYTES) {
        "File is too large to publish: $path (${size / 1024 / 1024}MB, max ${MAX_PUBLISH_FILE_BYTES / 1024 / 1024}MB)."
    }
    val fileName = path.substringAfterLast('/').ifBlank { "file" }
    val mime = guessWorkspaceMime(fileName)
    val filesManager = getKoin().get<FilesManager>()
    val entity = filesManager.saveManagedFromStream(
        folder = FileFolders.UPLOAD,
        displayName = fileName,
        mimeType = mime,
    ) { output ->
        exportAbsoluteFile(workspaceId, path, output)   // v1017：远端感知（同上）
    }
    val file = filesManager.getFile(entity)
    // 校验落地大小, 避免中途被截断后发出一个装不上的残缺文件
    require(file.length() == size) {
        "Published file size mismatch: expected $size bytes, got ${file.length()} bytes"
    }
    return PublishedWorkspaceFile(
        uri = file.toUri().toString(),
        fileName = fileName,
        mime = mime,
    )
}

private data class PublishedWorkspaceFile(
    val uri: String,
    val fileName: String,
    val mime: String,
)

private fun guessWorkspaceMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "txt", "md", "markdown", "log", "csv", "json", "xml", "yml", "yaml", "toml",
    "py", "kt", "java", "js", "ts", "sh", "bash", "rs", "go", "c", "cpp", "h", "html", "css",
    -> "text/plain"
    "pdf" -> "application/pdf"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "svg" -> "image/svg+xml"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    "zip" -> "application/zip"
    "tar", "gz" -> "application/gzip"
    "apk" -> "application/vnd.android.package-archive"
    else -> "application/octet-stream"
}

private val BoundWorkspace.shellCwd: String?
    get() = cwd?.let(layout::relativeToWorkspace)

private fun createShellTool(
    targets: WorkspaceTargets,
    workspaceRepository: WorkspaceRepository,
    defaultTimeoutSeconds: Int = 0,
    background: BackgroundShell? = null,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        if (targets.selectable) {
            append("Run a shell command in the workspace selected with the workspace parameter. ")
            append("Use cwd for a path relative to that workspace's directory. ")
        } else {
            val workspace = targets.workspaces.single()
            val defaultCwd = workspace.shellCwd
            append("Run a shell command in the assistant's bound workspace. The workspace directory is ${workspace.layout.workspaceDir}. ")
            append("Use cwd for a path relative to the workspace files root. ")
            if (!defaultCwd.isNullOrBlank()) append("Defaults to '$defaultCwd'. ")
        }
        if (background != null) {
            append(
                "Set run_in_background for long-running commands such as dev servers, watchers or long builds; " +
                    "processes left running with `&` are killed when the command returns. "
            )
        }
        if (targets.workspaces.singleOrNull()?.entity?.isRemote() == false) append("Requires Rootfs to be installed and ready.")
    }.trim(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                targets.putWorkspaceProperty(this)
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to run")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Clear, concise description of what this command does in active voice, usually 5-10 words, " +
                            "written in the user's language. It is shown to the user in place of the raw command."
                    )
                })
                put("cwd", buildJsonObject {
                    val defaultCwd = targets.workspaces.singleOrNull()?.shellCwd
                    put("type", "string")
                    put(
                        "description",
                        when {
                            targets.selectable -> "Working directory relative to the selected workspace's directory. " +
                                "Defaults to that workspace's current working directory."
                            !defaultCwd.isNullOrBlank() -> "Working directory relative to the workspace files root. Defaults to '$defaultCwd'."
                            else -> "Working directory relative to the workspace files root. Defaults to root."
                        }
                    )
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        buildString {
                            if (defaultTimeoutSeconds <= 0) {
                                append("Command timeout in seconds. Defaults to no timeout (unlimited). Set a positive number to cap it.")
                            } else {
                                append("Command timeout in seconds. Defaults to $defaultTimeoutSeconds. Set to 0 for no timeout.")
                            }
                            if (background != null) append(" Ignored when running in the background.")
                        }
                    )
                })
                if (background != null) {
                    put("run_in_background", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Start the command in the background and return a task id immediately instead of waiting for it. " +
                                "You will be notified with its exit code and the last lines of its output when it finishes, so do not poll it. " +
                                "Use workspace_shell_output to check on it earlier and workspace_shell_kill to stop it. Defaults to false." +
                                if (targets.selectable) {
                                    " Only supported in: ${targets.workspaces.filter { it.entity.capabilities().backgroundShell }.joinToString { it.label }}."
                                } else ""
                        )
                    })
                }
            },
            required = targets.required("command"),
        )
    },
    needsApproval = { targets.needsApproval("workspace_shell", it) },
    execute = targets.execute { workspace, params ->
        val workspaceId = workspace.id
        val command = params.string("command") ?: error("command is required")
        val cwd = params.string("cwd")?.let(workspace.layout::relativeToWorkspace) ?: workspace.shellCwd.orEmpty()
        val runInBackground = params.string("run_in_background")?.toBooleanStrictOrNull() ?: false
        val output = if (runInBackground) {
            require(background != null && workspace.entity.capabilities().backgroundShell) {
                "run_in_background is not supported in workspace \"${workspace.label}\""
            }
            background.manager.start(background.conversationId, workspaceId, command, cwd).toJson()
        } else {
            val timeoutSeconds = params.string("timeout")?.toLongOrNull()?.also {
                require(it >= 0L) { "timeout must be non-negative" }
            }
            val timeoutMillis = when (timeoutSeconds) {
                // AI 未指定: 用用户在设置里选的值; <=0 表示不限时
                null -> if (defaultTimeoutSeconds <= 0) 0L
                else defaultTimeoutSeconds.toLong().coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
                0L -> 0L
                else -> timeoutSeconds.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
            }
            val result = workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis)
            buildJsonObject {
                put("exitCode", result.exitCode)
                put("stdout", result.stdout)
                put("stderr", result.stderr)
                put("timedOut", result.timedOut)
                if (result.truncated) put("truncated", true)
            }
        }
        listOf(UIMessagePart.Text(output.toString()))
    },
)

private class BackgroundShell(val manager: BackgroundShellManager, val conversationId: Uuid)

private fun createShellOutputTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_output",
    description = """
        Read the output of a background command started by workspace_shell with run_in_background.
        Returns the combined stdout and stderr produced since the previous read, the command status,
        and the exit code once it has finished. You are notified automatically when a background command
        finishes, so only use this when you need its output before then, such as checking that a server started.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
                put("wait", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Seconds to wait for the command to finish before returning. Defaults to 0 (return immediately), max $SHELL_TIMEOUT_MAX_SECONDS."
                    )
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val params = it.jsonObject
        val taskId = params.string("task_id") ?: error("task_id is required")
        val waitMillis = (params.string("wait")?.toLongOrNull() ?: 0L)
            .coerceIn(0L, SHELL_TIMEOUT_MAX_SECONDS) * 1_000L
        val result = background.manager.readOutput(background.conversationId, taskId, waitMillis)
        listOf(
            UIMessagePart.Text(
                result.task.toJson {
                    put("output", result.output)
                    if (result.skippedBytes > 0) {
                        put("skippedBytes", result.skippedBytes)
                        put("note", "Earlier output was omitted. The full log is at ${result.task.logPath}.")
                    }
                }.toString()
            )
        )
    },
)

private fun createShellKillTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_kill",
    description = "Stop a background command started by workspace_shell with run_in_background, together with every process it started.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val taskId = it.jsonObject.string("task_id") ?: error("task_id is required")
        val task = background.manager.kill(background.conversationId, taskId)
        listOf(UIMessagePart.Text(task.toJson().toString()))
    },
)

private fun BackgroundShellTask.toJson(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("taskId", id)
    put("status", status.name.lowercase())
    exitCode?.let { put("exitCode", it) }
    put("logPath", logPath)
    extra()
}

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
): String = readRootfsBuffer(workspaceId, path).toString(Charsets.UTF_8.name())

/**
 * 按 Rootfs 内绝对路径读入内存。路径映射交给 WorkspaceManager, 由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。
 */
private suspend fun WorkspaceRepository.readRootfsBuffer(
    workspaceId: String,
    path: String,
): ByteArrayOutputStream {
    // v1017 对齐官方 3.1.1：读文件必须走按环境分发的 absoluteFileSize，SSH 工作区才读得到远端文件
    val size = absoluteFileSize(workspaceId, path)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return ByteArrayOutputStream(size.toInt()).also { exportAbsoluteFile(workspaceId, path, it) }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(workspaceId, path).toByteArray()

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image file read successfully")
            }.toString()
        ),
    )
}

private suspend fun WorkspaceRepository.writeTextInRootfs(
    workspace: BoundWorkspace,
    path: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry {
    // 沙箱由后端上传临时文件后覆盖；本地仍通过 executeCommand 保留原有加速与取消路径。
    if (workspace.entity.isSandbox()) return writeAbsoluteText(workspace.id, path, text, overwrite)
    require(!workspace.entity.isRemote()) { "Direct file writes are not supported in ${workspace.label}" }
    val pathArg = path.shellQuote()
    val result = runRootfsCommand(
        workspaceId = workspace.id,
        action = "Write file",
        command = """
            if [ -e $pathArg ] && [ ${(!overwrite).shellFlag()} = 1 ]; then
              printf '%s\n' ${"File already exists: $path".shellQuote()} >&2
              exit 1
            fi
            if [ -e $pathArg ] && [ ! -f $pathArg ]; then
              printf '%s\n' ${"Path is not a file: $path".shellQuote()} >&2
              exit 1
            fi
            parent=${path.substringBeforeLast('/').ifEmpty { "/" }.shellQuote()}
            [ -d "${'$'}parent" ] || mkdir -p -- "${'$'}parent" || exit 1
            cat > $pathArg || exit 1
            ${statEntryCommand(path)}
        """.trimIndent(),
        stdin = text.toByteArray(Charsets.UTF_8),
    )
    return result.stdout.parseRootfsEntry()
}

private suspend fun WorkspaceRepository.runRootfsCommand(
    workspaceId: String,
    action: String,
    command: String,
    stdin: ByteArray? = null,
): WorkspaceCommandResult {
    val result = executeCommand(
        id = workspaceId,
        command = command,
        timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin = stdin,
    )
    if (result.timedOut) {
        error("$action timed out")
    }
    if (result.exitCode != 0) {
        val message = result.stderr.ifBlank { result.stdout }.trim()
        error(if (message.isBlank()) "$action failed with exit code ${result.exitCode}" else message)
    }
    if (result.truncated) {
        error("$action output is too large")
    }
    return result
}

private fun statEntryCommand(path: String): String {
    val pathArg = path.shellQuote()
    return """
        if [ -d $pathArg ]; then entry_type=d; else entry_type=f; fi
        entry_meta=${'$'}(stat -c '%s %Y' -- $pathArg) || exit 1
        entry_size=${'$'}{entry_meta%% *}
        entry_mtime=${'$'}{entry_meta#* }
        printf '%s\0%s\0%s\0%s\0' "${'$'}entry_type" "${'$'}entry_size" "${'$'}entry_mtime" $pathArg
    """.trimIndent()
}

private fun String.parseRootfsEntry(): WorkspaceFileEntry =
    parseRootfsEntries().singleOrNull() ?: error("Invalid file metadata output")

private fun String.parseRootfsEntries(): List<WorkspaceFileEntry> {
    val fields = split('\u0000').dropLastWhile { it.isEmpty() }
    require(fields.size % 4 == 0) { "Invalid file metadata output" }
    return fields.chunked(4).map { chunk ->
        val type = chunk[0]
        val size = chunk[1].toLongOrNull() ?: error("Invalid file size: ${chunk[1]}")
        val updatedAt = (chunk[2].toLongOrNull() ?: error("Invalid file mtime: ${chunk[2]}")) * 1_000L
        val path = chunk[3]
        WorkspaceFileEntry(
            path = path,
            name = path.rootfsName(),
            isDirectory = type == "d",
            sizeBytes = size,
            updatedAt = updatedAt,
        )
    }
}

internal fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val path = string(name)?.replace('\\', '/')?.trim() ?: error("$name is required")
    require(path.isNotBlank()) { "$name is required" }
    require(path.startsWith("/")) { "$name must be an absolute path inside Rootfs" }
    require(!path.contains('\u0000')) { "$name contains invalid character" }
    return path
}

// 免强制审批的可写安全区由目标后端给出。含上级目录的路径不能仅凭前缀放行。
private fun JsonElement.pathOutsideWritableRoots(layout: WorkspaceLayout, name: String): Boolean =
    runCatching {
        val path = jsonObject.absolutePath(name)
        !layout.isWritable(path) || ".." in path.split('/')
    }.getOrDefault(true)

private fun String.rootfsName(): String =
    trimEnd('/').substringAfterLast('/').ifBlank { "/" }

private fun String.shellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"

private fun Boolean.shellFlag(): Int = if (this) 1 else 0

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
