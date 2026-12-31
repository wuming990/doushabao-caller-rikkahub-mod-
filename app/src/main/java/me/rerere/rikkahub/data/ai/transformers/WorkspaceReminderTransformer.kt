package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.BoundWorkspace
import me.rerere.rikkahub.data.ai.tools.readWorkspaceText
import me.rerere.rikkahub.data.ai.tools.readyWorkspacesOf
import me.rerere.rikkahub.data.model.SandboxWorkspaceSettings
import me.rerere.rikkahub.data.repository.BoundWorkspace as WorkspaceBinding
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import java.io.ByteArrayOutputStream
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * Workspace 系统提示注入转换器
 *
 * 当助手绑定了一个 shell 已就绪的 workspace 时, 在系统提示词中追加一段引导,
 * 让模型了解 workspace 环境与 workspace_* 工具的使用方式。
 * 提示中包含实际使用的 shell 与发行版, 避免模型默认按 bash / apt 来写命令。
 * 本地工作区同时读取 ~/.agents、/workspace 和会话当前目录中的 AGENTS.md 作为工作区指令。
 * 远程工作区不读取 AGENTS.md, shell 与发行版读到一次后缓存 (见 [RemoteEnvironmentCache]),
 * 连不上时只注入一段说明, 不阻塞对话。
 *
 * v233：DeepSeek 专武 / 风神模式已整体移除，随之删掉 v227 的「锚定工具口径」分支
 * 与 v231 的「改成用户消息注入」分支，回到「只有一种口径、只追加到系统提示词」
 * 的原始形态。（这两个分支的参数名不再出现在本文件里 —— 移除门禁按字面扫描。）
 */
// v1094: additional remote targets append their own labeled instructions. Merely
// describing a cloud sandbox never starts it. The original local rules above still apply.
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
) : InputMessageTransformer {
    private val remoteEnvironments = RemoteEnvironmentCache()

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaces = workspaceRepository.readyWorkspacesOf(ctx.assistant, ctx.workspaceCwd)
        if (workspaces.isEmpty()) return messages
        // 远程工作区首次探测要等连接，并行进行，按绑定顺序拼接。
        val prompts = coroutineScope {
            workspaces.map { workspace ->
                val name = if (workspaces.size > 1) workspace.label else workspace.entity.name
                // 界面只在主工作区里找链接指向的文件，不能将首个就绪目标当成主工作区。
                val primary = workspace.id == ctx.assistant.workspaceId?.toString()
                async(WorkspaceBinding(workspace.entity)) { buildPrompt(workspace, name, primary) }
            }.awaitAll()
        }
        val overview = if (workspaces.size > 1) listOf(buildOverviewPrompt(workspaces)) else emptyList()
        return messages.withPrompt((overview + prompts).joinToString("\n\n"))
    }

    private suspend fun buildPrompt(workspace: BoundWorkspace, name: String, primary: Boolean): String {
        val id = workspace.id
        if (workspace.entity.isSandbox()) return buildSandboxWorkspacePrompt(workspace, name, primary)
        if (!workspace.entity.isRemote()) {
            // v1082: one live row and backend per pass, including AGENTS and distro probes. Never
            // cache mutable file contents by length/mtime: an editor may preserve both.
            return workspaceRepository.localSnapshot(workspace.entity) { local ->
                val distro = OS_RELEASE_PATHS.firstNotNullOfOrNull { path ->
                    local.smallText(path, MAX_OS_RELEASE_BYTES)?.let(::parseOsReleaseName)
                }
                buildWorkspacePrompt(workspace, name, primary, local.shell(), distro) +
                    buildAgentsPrompt(local, workspace.cwd)
            }
        }
        return remoteEnvironments.get(id, workspace.entity.sshConfig) {
            // shell 探测需要连接, 失败时不再读发行版, 以免再等一次超时
            RemoteEnvironment(shell = workspaceRepository.shell(id), distro = readDistroName(id))
        }.fold(
            onSuccess = { buildSshWorkspacePrompt(workspace, name, primary, it.shell, it.distro) },
            onFailure = { e ->
                Log.w("WorkspaceReminder", "Workspace unreachable: $id", e)
                buildUnreachablePrompt(workspace, name, e)
            },
        )
    }

    // 追加到第一条 system 消息; 若不存在则插入一条
    private fun List<UIMessage>.withPrompt(prompt: String): List<UIMessage> {
        val systemIndex = indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            toMutableList().apply {
                this[systemIndex] = this[systemIndex]
                    .appendText("\n\n$prompt")
                    .copy(isSynthetic = true)
            }
        } else {
            listOf(UIMessage.system(prompt).copy(isSynthetic = true)) + this
        }
    }

    private fun WorkspaceBackend.smallText(path: String, max: Long): String? = try {
        localAbsoluteFile(path)?.takeIf { it.isFile }?.readWorkspaceText(max)?.takeIf { it.isNotBlank() }
    } catch (e: InterruptedException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null // Missing, oversized or changing instructions are probed anew on the next request.
    }

    private fun buildAgentsPrompt(local: WorkspaceBackend, cwd: String?): String {
        // ProotShellRunner 将 HOME 固定为 /root；相对 PWD 按 /workspace 解析。
        val workingDirectory = Paths.get(WorkspaceManager.ROOTFS_WORKSPACE_DIR)
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        val paths = linkedSetOf(
            "${WorkspaceManager.ROOTFS_HOME_DIR}/.agents/AGENTS.md",
            "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/AGENTS.md",
            workingDirectory.resolve("AGENTS.md").toString(),
        )
        val instructions = paths.mapNotNull { path ->
            local.smallText(path, MAX_AGENTS_BYTES)?.let { path to it }
        }
        if (instructions.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine()
            appendLine("<workspace_instructions>")
            appendLine("Follow the AGENTS.md instructions below.")
            instructions.forEach { (path, content) ->
                appendLine()
                appendLine("AGENTS.md source: $path")
                appendLine(content)
            }
            append("</workspace_instructions>")
        }
    }

    private suspend fun readDistroName(workspaceId: String): String? =
        OS_RELEASE_PATHS.firstNotNullOfOrNull { path ->
            readRootfsText(workspaceId, path, MAX_OS_RELEASE_BYTES)?.let(::parseOsReleaseName)
        }

    // 文件不存在、过大或不可读时返回 null, 不影响提示词的其余部分
    private suspend fun readRootfsText(workspaceId: String, path: String, maxBytes: Long): String? =
        try {
            val size = workspaceRepository.absoluteFileSize(workspaceId, path)
            require(size <= maxBytes) { "$path exceeds $maxBytes bytes" }
            val content = ByteArrayOutputStream().use { output ->
                workspaceRepository.exportAbsoluteFile(workspaceId, path, output)
                output.toString(Charsets.UTF_8.name())
            }
            content.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("WorkspaceReminder", "Skipping workspace file: $path", e)
            null
        }

    private companion object {
        const val MAX_AGENTS_BYTES = 64L * 1024
        const val MAX_OS_RELEASE_BYTES = 16L * 1024
        val OS_RELEASE_PATHS = listOf("/etc/os-release", "/usr/lib/os-release")
    }
}

/** 远程工作区提示词里描述的执行环境 */
internal data class RemoteEnvironment(val shell: String, val distro: String?)

/**
 * 按工作区缓存远程执行环境。
 *
 * 读一次要好几次网络往返, 而每一步请求都要构建提示词; 远程环境很少变化, 读到后就一直沿用, 直到连接配置改变。
 * 连不上的结果只保留 [failureTtlMillis]: 期间的后续步骤不必每步都等连接超时, 过期后再重新尝试。
 */
internal class RemoteEnvironmentCache(
    private val failureTtlMillis: Long = DEFAULT_FAILURE_TTL_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Entry(val config: String?, val result: Result<RemoteEnvironment>, val loadedAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    suspend fun get(
        workspaceId: String,
        config: String?,
        load: suspend () -> RemoteEnvironment,
    ): Result<RemoteEnvironment> {
        entries[workspaceId]
            ?.takeIf { it.config == config && (it.result.isSuccess || now() - it.loadedAt < failureTtlMillis) }
            ?.let { return it.result }
        val result = try {
            Result.success(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        entries[workspaceId] = Entry(config, result, now())
        return result
    }

    private companion object {
        const val DEFAULT_FAILURE_TTL_MS = 60_000L
    }
}

internal fun buildOverviewPrompt(workspaces: List<BoundWorkspace>): String = buildString {
    val names = workspaces.joinToString { "\"${it.label}\"" }
    appendLine("<workspaces>")
    appendLine(
        "You have access to ${workspaces.size} workspaces: $names. Each one is described in its own <workspace> section below."
    )
    appendLine(
        "- Set the `workspace` parameter of the workspace tools to the identifier of the workspace to operate in, exactly as written above including the `#` suffix. The part before the suffix is the name the user knows it by. Choose the one that fits the task, and use several in the same task when it helps."
    )
    appendLine(
        "- Workspaces are separate environments: files, paths, installed software and running processes in one do not exist in the others."
    )
    appendLine(
        "- If it is unclear which workspace the user means and the choice matters, ask before changing anything."
    )
    append("</workspaces>")
}

private fun buildWorkspacePrompt(
    workspace: BoundWorkspace,
    name: String,
    primary: Boolean,
    shell: String,
    distro: String?,
): String = buildString {
    appendLine("<workspace>")
    appendLine(
        "You have access to a persistent Linux workspace named \"$name\", running in a sandboxed proot rootfs environment."
    )
    appendLine(
        "- The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation."
    )
    appendLine(
        "- All paths passed to workspace tools must be absolute and inside the Rootfs (for example `/workspace/notes.md`)."
    )
    if (distro != null) {
        appendLine(
            "- The Rootfs distribution is $distro. Use its native package manager when you need to install missing tools."
        )
    }
    appendShellLine(shell)
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine(
        "  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files."
    )
    appendLine("  - `workspace_shell`: run shell commands (the files area is mounted at /workspace).")
    appendLine("  - `workspace_publish_file`: attach a deliverable to the conversation for the user to open, export or share.")
    appendLine(
        "- Prefer `workspace_shell` for tasks that standard Unix tools handle well, and prefer `workspace_edit_file` for targeted edits over rewriting whole files."
    )
    appendLine(
        "- Processes left running with `&` are killed when the shell call returns. Only use `run_in_background` if the shell tool explicitly offers it."
    )
    appendLine(fileLinksLine("/workspace", canOpen = primary, showsImages = true))
    appendLine(
        "- The skills directory is mounted at `/skills`. Each skill is a subdirectory `/skills/<skill-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions."
    )
    appendLine(
        "- Built-in skills shipped with the app are mounted at `/builtin_skills/<skill-name>/` with the same layout. Treat `/builtin_skills` as READ-ONLY: you may read files and run scripts there, but never modify, overwrite, or delete anything. A skill in `/skills` with the same name overrides the built-in one."
    )
    appendLine(
        "- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy."
    )
    val cwd = workspace.cwd
    if (!cwd.isNullOrBlank()) {
        appendLine(
            "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands."
        )
    }
    append("</workspace>")
}

private fun buildSshWorkspacePrompt(
    workspace: BoundWorkspace,
    name: String,
    primary: Boolean,
    shell: String,
    distro: String?,
): String = buildString {
    val layout = workspace.layout
    val address = workspace.entity.sshSettings()?.let { "${it.username}@${it.host}" } ?: "the remote host"
    appendLine("<workspace>")
    appendLine(
        "You have access to a persistent remote workspace named \"$name\" on a real machine, reached over SSH as `$address`."
    )
    appendLine(
        "- The workspace directory is `${layout.workspaceDir}`. Use it as your working directory; files written there persist across turns of this conversation."
    )
    appendLine(
        "- All paths passed to workspace tools must be absolute paths on the remote machine (for example `${layout.workspaceDir}/notes.md`)."
    )
    appendLine(
        "- This is not a sandbox: commands run with the SSH user's real permissions and can affect other data and services on the machine. Avoid destructive or system-wide changes unless the user asks for them."
    )
    if (distro != null) {
        appendLine("- The remote operating system is $distro.")
    }
    appendShellLine(shell)
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine("  - `workspace_shell`: run shell commands on the remote machine (defaults to the workspace directory).")
    appendLine("  - `workspace_publish_file`: attach a remote deliverable to the conversation for the user to open, export or share.")
    appendLine(
        "- There are no file write or edit tools in this workspace. Create and modify files with `workspace_shell`, for example a quoted heredoc (`cat > file <<'EOF'`) for new content, or `sed`, `patch` or a short script for targeted edits. Prefer targeted edits over rewriting whole files."
    )
    appendLine(fileLinksLine(layout.workspaceDir, canOpen = primary, showsImages = false))
    val cwd = workspace.cwd
    if (!cwd.isNullOrBlank()) {
        appendLine(
            "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands."
        )
    }
    append("</workspace>")
}

private fun buildSandboxWorkspacePrompt(workspace: BoundWorkspace, name: String, primary: Boolean): String = buildString {
    val dir = workspace.layout.workspaceDir
    val settings = workspace.entity.sandboxSettings()
    val keepsFiles = settings?.autoPause ?: true
    appendLine("<workspace>")
    appendLine(
        "You have access to a Linux workspace named \"$name\", running in an isolated cloud sandbox. It is separate from the user's phone and computers, so you can install packages and experiment freely."
    )
    appendLine("- The workspace directory is `$dir`. Use it as your working directory.")
    appendLine(
        "- All paths passed to workspace tools must be absolute paths inside the sandbox (for example `$dir/notes.md`)."
    )
    appendLine(
        "- The sandbox starts when you first use a workspace tool, so do not call tools just to check on it: the user pays for the time it runs."
    )
    appendLine(
        if (keepsFiles) {
            "- It is paused after a few idle minutes and resumes on the next call with its files and running processes. While it is paused nothing runs, and servers in it are unreachable."
        } else {
            "- It is deleted after a few idle minutes together with all its files. Finish and deliver results in the same turn, and do not rely on files from earlier turns."
        }
    )
    appendLine(
        "- If a tool reports that the previous sandbox no longer exists, its files are lost. Tell the user, and recreate what is needed."
    )
    appendShellLine("/bin/bash")
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine(
        "  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files."
    )
    appendLine("  - `workspace_shell`: run shell commands (defaults to the workspace directory).")
    appendLine(
        "- To keep a long-running process alive, redirect its output and detach it (`nohup cmd > out.log 2>&1 &`); without the redirection the call waits until it times out."
    )
    appendLine(fileLinksLine(dir, canOpen = primary, showsImages = false))
    settings?.let { appendLine(sandboxPortsLine(it)) }
    val cwd = workspace.cwd
    if (!cwd.isNullOrBlank()) {
        appendLine(
            "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands."
        )
    }
    append("</workspace>")
}

/** 只有主工作区可以直接打开路径链接；远程图片没有宿主机文件，不能用路径内联显示。 */
internal fun fileLinksLine(dir: String, canOpen: Boolean, showsImages: Boolean): String {
    if (!canOpen) {
        return "- The user cannot open links to files in this workspace, so do not write any. Mention the file path as plain text instead."
    }
    val images = if (showsImages) {
        "Show images inline with `![description]($dir/chart.png)`."
    } else {
        "Images in this workspace cannot be shown inline by path, so link to them as well."
    }
    return "- To reference a workspace file, link to it in your reply with its absolute path, for example `[report.html]($dir/report.html)`. " +
        "The user can tap the link to open the file. " +
        "Put paths that contain spaces in angle brackets: `[my report](<$dir/my report.html>)`. $images"
}

internal fun sandboxPortsLine(settings: SandboxWorkspaceSettings): String = if (settings.publicAccess) {
    "- A server listening on a port in the sandbox can be opened at `https://<port>-<sandbox host>`. " +
        "Get the host with `echo \$SANDBOX_HOST`, make the server listen on 0.0.0.0, and give the user the complete link. " +
        "Anyone who has the link can open it, so never serve secrets or an unprotected admin interface. " +
        "The link stops working about ${settings.idleMinutes} minutes after your last tool call, because visits do not keep the sandbox running. Tell the user this."
} else {
    "- Servers in the sandbox cannot be reached from outside it, so do not give the user links to them. " +
        "If the user wants to open one, tell them to turn on public port access in the settings of this workspace. " +
        "An existing sandbox has to be reset first, which deletes its files."
}

private fun buildUnreachablePrompt(workspace: BoundWorkspace, name: String, error: Throwable): String =
    buildString {
        val address = workspace.entity.sshSettings()?.let { "${it.username}@${it.host}" }
        appendLine("<workspace>")
        appendLine(
            "You are bound to a workspace named \"$name\"" +
                (address?.let { " on `$it`" } ?: "") +
                " with directory `${workspace.layout.workspaceDir}`, but it is currently unreachable: ${error.message}"
        )
        appendLine(
            "- Workspace tools will fail in it until the connection is restored. If the user asks you to work in this workspace, tell them it is unreachable."
        )
        append("</workspace>")
    }

private fun StringBuilder.appendShellLine(shell: String) {
    if (shell.substringAfterLast('/') == "bash") {
        appendLine("- `workspace_shell` runs commands with `$shell`.")
    } else {
        appendLine(
            "- `workspace_shell` runs commands with `$shell`, a POSIX shell. Bash is not installed, so avoid bash-only syntax such as arrays, here-strings (`<<<`) and brace expansion."
        )
    }
}

private fun UIMessage.appendText(extra: String): UIMessage {
    val updatedParts = parts.toMutableList()
    val firstTextIndex = updatedParts.indexOfFirst { it is UIMessagePart.Text }
    if (firstTextIndex >= 0) {
        val text = updatedParts[firstTextIndex] as UIMessagePart.Text
        updatedParts[firstTextIndex] = text.copy(text = text.text + extra)
    } else {
        updatedParts.add(UIMessagePart.Text(extra))
    }
    return copy(parts = updatedParts)
}

/** v323：从 os-release 里取发行版名字（合并时这个纯函数被上游删掉了，补回来）。 */
private const val MAX_DISTRO_NAME_LENGTH = 80

/**
 * 从 os-release 内容中取发行版名称, 优先 PRETTY_NAME, 其次 NAME + VERSION_ID。
 *
 * v323：合并 3.1.0 时官方把整个函数删掉了，先补回的版本只认 PRETTY_NAME，
 * 导致 Ubuntu（只有 NAME + VERSION_ID）识别成 null、控制字符也没过滤。这里恢复成
 * v322 的完整行为（WorkspaceReminderTransformerTest 的四个用例钉着）。
 */
internal fun parseOsReleaseName(content: String): String? {
    val values = content.lineSequence()
        .map { it.trim() }
        .filter { !it.startsWith("#") && it.indexOf('=') > 0 }
        .associate { line ->
            line.substringBefore('=') to line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
        }
    val name = values["PRETTY_NAME"]?.takeIf { it.isNotBlank() }
        ?: listOfNotNull(values["NAME"], values["VERSION_ID"]).joinToString(" ")
    // 内容来自 Rootfs 内的文件, 拼进系统提示前去掉控制字符并限制长度
    return name.filterNot { it.isISOControl() }.trim().take(MAX_DISTRO_NAME_LENGTH).ifBlank { null }
}
