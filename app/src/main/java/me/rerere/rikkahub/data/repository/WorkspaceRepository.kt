package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.QWEN_MIN_IDLE_MINUTES
import me.rerere.rikkahub.data.model.SandboxProvider
import me.rerere.rikkahub.data.model.SandboxService
import me.rerere.rikkahub.data.model.SandboxWorkspaceDraft
import me.rerere.rikkahub.data.model.SandboxWorkspaceSettings
import me.rerere.rikkahub.data.model.SshJumpHostDraft
import me.rerere.rikkahub.data.model.SshJumpHostSettings
import me.rerere.rikkahub.data.model.SshWorkspaceDraft
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.model.withoutWorkspace
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretCipher
import me.rerere.workspace.RemoteShell
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.rikkahub.service.WorkspaceBoostManager
import me.rerere.workspace.WorkspaceSearchMatch
import me.rerere.workspace.WorkspaceScanReport
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceBackgroundCommand
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.sandbox.SandboxConnectionConfig
import me.rerere.workspace.sandbox.SandboxDialect
import me.rerere.workspace.sandbox.SandboxSessions
import me.rerere.workspace.sandbox.SandboxStatus
import me.rerere.workspace.sandbox.SandboxWorkspaceBackend
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionConfig
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshJumpHostConfig
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshWorkspaceBackend
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.uuid.Uuid

// v1046：与官方3.3.1安装框一致；旧GitHub发布资产已不可用，UI与官方导入共用此地址。
internal const val DEFAULT_ROOTFS_URL =
    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"

// v1082: checked against the row actually used for I/O, not just the list assembled before approval.
internal class BoundWorkspace(private val expected: WorkspaceEntity) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<BoundWorkspace>
    fun checkRow(row: WorkspaceEntity) {
        check(row.id == expected.id && row.root == expected.root && row.type == expected.type &&
            row.sshConfig == expected.sshConfig && row.storageMounts == expected.storageMounts &&
            row.sandboxConfig == expected.sandboxConfig &&
            (expected.sandboxId == null || row.sandboxId == expected.sandboxId) &&
            row.shellStatus == expected.shellStatus && row.toolApprovals == expected.toolApprovals) {
            "工作区已变化，未将此操作转交给其他目标。"
        }
    }
}

class WorkspaceRepository(
    private val dao: WorkspaceDAO,
    private val manager: WorkspaceManager,
    private val rootfsInstaller: RootfsInstaller,
    private val settingsStore: SettingsStore,
    private val sshPool: SshConnectionPool,
    private val sandboxSessions: SandboxSessions,
) {
    fun listFlow(): Flow<List<WorkspaceEntity>> = dao.listFlow()

    suspend fun checkIntegrity() = withContext(Dispatchers.IO) {
        val workspaces = dao.getAll()
        for (workspace in workspaces) {
            // 文件不在本机的工作区 (如远程) 没有本地目录和 Rootfs
            if (!workspace.capabilities().localFiles) continue
            val dir = manager.workspaceDir(workspace.root)
            if (!dir.exists()) {
                // 目录缺失时不删除记录(例如恢复备份后工作区文件未随数据库一起恢复),
                // 仅标记为 BROKEN 以保留记录与助手绑定, 避免误删用户工作区
                Log.w(TAG, "Workspace directory missing, marking as broken: id=${workspace.id}, root=${workspace.root}")
                if (workspace.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    updateShellState(workspace.id, WorkspaceShellStatus.BROKEN.name)
                }
                continue
            }
            val statusName = workspace.shellStatus
            if ((statusName == WorkspaceShellStatus.READY.name || statusName == WorkspaceShellStatus.INSTALLING.name) &&
                !manager.hasRootfs(workspace.root)
            ) {
                Log.w(TAG, "Rootfs missing, resetting shell status: id=${workspace.id}")
                updateShellState(workspace.id, WorkspaceShellStatus.DISABLED.name)
            }
        }
    }

    suspend fun getById(id: String): WorkspaceEntity? = dao.getById(id)

    suspend fun create(name: String): WorkspaceEntity {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val finalName = name.trim().ifBlank { "Workspace" }
        if (isNameTaken(finalName, excludeId = null)) throw WorkspaceNameTakenException(finalName)
        val workspace = WorkspaceEntity(
            id = id,
            name = finalName,
            root = id,
            createdAt = now,
            updatedAt = now,
            lastAccessAt = null,
        )
        withContext(Dispatchers.IO) { manager.ensureWorkspace(workspace.root) }
        dao.insert(workspace)
        return workspace
    }

    /** 用一条临时连接测试 SSH 配置; [id] 不为空时, 表单里留空的凭据沿用该工作区已保存的值 */
    suspend fun probeSsh(id: String?, draft: SshWorkspaceDraft): SshProbeResult {
        val previous = id?.let { dao.getById(it)?.sshSettings() }
        return runInterruptible(Dispatchers.IO) {
            sshPool.probe(draft.toSettings(previous).toConnectionConfig())
        }
    }

    /** 新建 ([id] 为 null) 或更新 SSH 工作区 */
    suspend fun saveSsh(id: String?, draft: SshWorkspaceDraft): WorkspaceEntity {
        val existing = id?.let { dao.getById(it) ?: error("Workspace not found: $it") }
        require(existing == null || existing.isSsh()) { "Not an SSH workspace: $id" }
        val finalName = draft.name.trim().ifBlank { "Workspace" }
        if (isNameTaken(finalName, excludeId = id)) throw WorkspaceNameTakenException(finalName)
        val settings = withContext(Dispatchers.IO) { draft.toSettings(existing?.sshSettings()) }
        val config = JsonInstant.encodeToString(settings)
        val now = System.currentTimeMillis()
        val workspace = if (existing != null) {
            check(dao.updateSsh(existing.id, finalName, config, now) > 0) { "Workspace not found: $id" }
            existing.copy(name = finalName, sshConfig = config, updatedAt = now)
        } else {
            val newId = Uuid.random().toString()
            WorkspaceEntity(
                id = newId,
                name = finalName,
                root = newId,
                // 远程工作区不需要安装 Rootfs, 视为 shell 已就绪
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = now,
                updatedAt = now,
                type = WorkspaceType.SSH.name,
                sshConfig = config,
            ).also { dao.insert(it) }
        }
        withContext(Dispatchers.IO) { sshPool.close(workspace.id) }
        return workspace
    }

    /** 检查地址和 API Key, 不会创建 sandbox; [id] 不为空时, 留空的 API Key 沿用已保存的值 */
    suspend fun probeSandbox(id: String?, draft: SandboxWorkspaceDraft) {
        val previous = id?.let { dao.getById(it)?.sandboxSettings() }
        runInterruptible(Dispatchers.IO) {
            sandboxSessions.verify(draft.toSettings(previous).toConnectionConfig())
        }
    }

    suspend fun saveSandbox(id: String?, draft: SandboxWorkspaceDraft): WorkspaceEntity {
        val existing = id?.let { dao.getById(it) ?: error("Workspace not found: $it") }
        require(existing == null || existing.isSandbox()) { "Not a sandbox workspace: $id" }
        val finalName = draft.name.trim().ifBlank { "Workspace" }
        if (isNameTaken(finalName, excludeId = id)) throw WorkspaceNameTakenException(finalName)
        val now = System.currentTimeMillis()
        if (existing != null) return updateSandbox(existing, finalName, draft, now)

        val settings = withContext(Dispatchers.IO) { draft.toSettings(previous = null) }
        val newId = Uuid.random().toString()
        return WorkspaceEntity(
            id = newId,
            name = finalName,
            root = newId,
            // 首次使用时才创建 sandbox, 不需要安装, 视为 shell 已就绪
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = now,
            updatedAt = now,
            type = WorkspaceType.SANDBOX.name,
            sandboxConfig = JsonInstant.encodeToString(settings),
        ).also { dao.insert(it) }
    }

    private suspend fun updateSandbox(
        existing: WorkspaceEntity,
        name: String,
        draft: SandboxWorkspaceDraft,
        now: Long,
    ): WorkspaceEntity = runInterruptible(Dispatchers.IO) {
        val previous = existing.sandboxSettings()
        val settings = draft.toSettings(previous)
        val config = JsonInstant.encodeToString(settings)
        // 可能正在创建 sandbox, 等它结束后再判断能不能改
        sandboxSessions.exclusive(existing.id) {
            // 这些只在创建时生效, 换了服务商还会找不到原来的 sandbox, 留下没人管的
            if (dao.getSandboxId(existing.id) != null && previous != null && !settings.sameSandboxAs(previous)) {
                throw SandboxLockedException()
            }
            check(dao.updateSandbox(existing.id, name, config, now) > 0) { "Workspace not found: ${existing.id}" }
        }
        existing.copy(name = name, sandboxConfig = config, updatedAt = now)
    }

    suspend fun sandboxStatus(id: String): SandboxStatus = withSandbox(id) { sandboxSessions.status(id, it) }

    suspend fun pauseSandbox(id: String) = withSandbox(id) { sandboxSessions.pause(id, it) }

    suspend fun resetSandbox(id: String) = withSandbox(id) { sandboxSessions.kill(id, it) }

    private suspend fun <T> withSandbox(id: String, block: (SandboxConnectionConfig) -> T): T {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return runInterruptible(Dispatchers.IO) { block(workspace.sandboxConnection()) }
    }

    suspend fun rename(id: String, name: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        val finalName = name.trim().ifBlank { workspace.name }
        if (isNameTaken(finalName, excludeId = id)) throw WorkspaceNameTakenException(finalName)
        return dao.updateName(id, finalName, System.currentTimeMillis()) > 0
    }

    /** 名字是否已被其他 workspace 占用（trim 后精确匹配，排除 [excludeId] 自身） */
    suspend fun isNameTaken(name: String, excludeId: String?): Boolean {
        val target = name.trim()
        return dao.getAll().any { it.id != excludeId && it.name.trim() == target }
    }

    suspend fun setShellCompatibilityMode(id: String, enabled: Boolean) {
        dao.setShellCompatibilityMode(id, enabled, System.currentTimeMillis())
    }

    suspend fun setToolApproval(id: String, toolName: String, needsApproval: Boolean): Boolean {
        val workspace = dao.getById(id) ?: return false
        val overrides = workspace.toolApprovalOverrides() + (toolName to needsApproval)
        return dao.updateToolApprovals(id, JsonInstant.encodeToString(overrides), System.currentTimeMillis()) > 0
    }

    suspend fun installRootfs(
        id: String,
        url: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean {
        val workspace = dao.getById(id) ?: return false
        require(workspace.capabilities().rootfs) { "Rootfs is not available for ${workspace.type} workspaces" }
        updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
        try {
            // runInterruptible 让协程取消转成线程中断, 打断 install 内阻塞的下载/解压循环
            runInterruptible(Dispatchers.IO) {
                rootfsInstaller.install(workspace.root, url, onProgress)
            }
            updateShellState(workspace, WorkspaceShellStatus.READY.name)
            return true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw e
        } catch (e: InterruptedException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw CancellationException("Rootfs install cancelled").also { it.initCause(e) }
        } catch (e: Throwable) {
            Log.e(TAG, "installRootfs failed: workspace=${workspace.id}, root=${workspace.root}, url=$url", e)
            updateShellState(workspace, WorkspaceShellStatus.BROKEN.name)
            throw e
        }
    }

    /** 工作区在执行环境内的目录约定, 工作区不存在时返回 null */
    suspend fun layout(id: String): WorkspaceLayout? = dao.getById(id)?.let(::layoutOf)

    // v1094: derive paths from the very same row used for the offer, without another DAO read.
    internal fun layoutOf(workspace: WorkspaceEntity): WorkspaceLayout? {

        // 只需要目录约定, 不解密凭据也不建立连接
        return when {
            workspace.isSsh() -> workspace.sshSettings()?.let { SshWorkspaceBackend.layoutOf(it.remoteDir) }

            workspace.isSandbox() ->
                workspace.sandboxSettings()?.let { SandboxWorkspaceBackend.layoutOf(it.workspaceDir) }

            else -> manager.layout
        }
    }

    suspend fun listFiles(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): List<WorkspaceFileEntry> {
        val workspace = dao.getById(id).checkedAgentFileRow() ?: return emptyList()
        currentCoroutineContext()[BoundWorkspace]?.checkRow(workspace)
        val checkAttempt = workspace.sshAttemptGuard()
        return runInterruptible(Dispatchers.IO) { backendOf(workspace, checkAttempt).listFiles(area, path) }
    }

    suspend fun readText(
        id: String,
        path: String,
    ): String = readFromBackend(id) { it.readText(path) }

    suspend fun writeText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withBackend(id) { it.writeText(path, text, overwrite) }

    /**
     * 读取文本用于应用内预览/编辑, 支持两个存储区.
     * FILES 区走 [WorkspaceBackend.readText] (自带大小保护); LINUX 区通过 exportFile 读入内存,
     * 因此这里对 LINUX 区显式做大小限制, 避免大文件撑爆内存.
     */
    suspend fun readTextForPreview(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): String = readFromBackend(id) { backend ->
        when (area) {
            WorkspaceStorageArea.FILES -> backend.readText(path)
            WorkspaceStorageArea.LINUX -> {
                val size = backend.fileSize(area, path)
                require(size <= MAX_PREVIEW_BYTES) {
                    "文件过大, 无法预览 ($size bytes)"
                }
                ByteArrayOutputStream().use { out ->
                    backend.exportFile(area, path, out)
                    out.toString(Charsets.UTF_8.name())
                }
            }
        }
    }

    suspend fun importFile(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = withBackend(id) { it.importFile(area, destinationPath, fileName, inputStream) }

    suspend fun createDirectory(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): WorkspaceFileEntry = withBackend(id) { it.createDirectory(area, path) }

    /** 宿主机上可直接访问的文件; 没有本地落点的工作区返回 null */
    suspend fun resolveFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): File? = withBackend(id) { it.localFile(area, path) }

    suspend fun exportFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
    ) = readFromBackend(id) { it.exportFile(area, path, outputStream) }

    /** 按环境内绝对路径读取文件大小, 本地工作区支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun absoluteFileSize(
        id: String,
        path: String,
    ): Long = readFromBackend(id) { it.absoluteFileSize(path) }

    /** 按环境内绝对路径解析宿主机上的文件, 不存在、不是文件或没有本地落点时返回 null */
    suspend fun resolveAbsoluteFile(
        id: String,
        path: String,
    ): File? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        runCatching { backendOf(workspace).localAbsoluteFile(path) }
            .getOrNull()
            ?.takeIf { it.isFile }
    }

    private suspend fun toolWorkspace(id: String): WorkspaceEntity {
        val row = dao.getById(id) ?: error("Workspace not found: $id")
        currentCoroutineContext()[BoundWorkspace]?.checkRow(row)
        return row
    }

    // v1082: resolve, check and read on one local backend. Never fall back to another root on failure.
    internal suspend fun <T> localQuery(id: String, path: String, block: (File, Map<String, File>) -> T): T {
        val row = toolWorkspace(id)
        require(row.capabilities().localFiles && row.shellStatus == WorkspaceShellStatus.READY.name) { "Local workspace not ready" }
        return localSnapshot(row) {
            val file = checkNotNull(it.localAbsoluteFile(path))
            block(file, if (path == "/") manager.queryMounts(row.root) else emptyMap())
        }
    }

    // Size is only a scheduling hint. Every read resolves its current backend again at execution.
    internal fun largeLocalRead(row: WorkspaceEntity?, path: String): Boolean {
        if (row == null || !row.capabilities().localFiles) return true
        val rt = Runtime.getRuntime()
        val perLane = (rt.maxMemory() - rt.totalMemory() + rt.freeMemory()) / rt.availableProcessors().coerceAtLeast(1)
        if (perLane / 12 >= 8L * 1024 * 1024) return false // even the largest accepted whole read fits
        return try { manager.resolveRootfsFile(row.root, path).length() > perLane / 12 }
        catch (_: Exception) { true }
    }

    internal suspend fun <T> localSnapshot(row: WorkspaceEntity, read: (WorkspaceBackend) -> T): T {
        require(row.capabilities().localFiles)
        return runInterruptible(Dispatchers.IO) { read(manager.backend(row.root, row.shellCompatibilityMode)) }
    }

    /** 执行命令实际使用的 shell 路径 */
    suspend fun shell(id: String): String = readFromBackend(id) { it.shell() }

    /** 按环境内绝对路径写入文本; 本地工作区在 Rootfs 内执行 shell 写入, 因此和命令一样支持取消 */
    suspend fun writeAbsoluteText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry {
        val workspace = toolWorkspace(id)
        return runInterruptible(Dispatchers.IO) {
            backendOf(workspace).writeAbsoluteText(path, text, overwrite)
        }
    }

    /** 按环境内绝对路径导出文件内容, 本地工作区支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportAbsoluteFile(
        id: String,
        path: String,
        outputStream: OutputStream,
    ) = readFromBackend(id) { it.exportAbsoluteFile(path, outputStream) }

    suspend fun deleteFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        recursive: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext false
        backendOf(workspace).deleteFile(area, path, recursive)
    }

    suspend fun executeCommand(
        id: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
    ): WorkspaceCommandResult {
        val workspace = toolWorkspace(id)
        // runInterruptible 让协程取消转化为线程中断，从而打断阻塞的 Process.waitFor 并杀掉进程
        return runInterruptible(Dispatchers.IO) {
            // v1017: preserve workspace boost for local rootfs; SSH official backend remains unchanged.
            if (workspace.isRemote()) {
                backendOf(workspace).executeCommand(command, cwd, timeoutMillis, stdin)
            } else {
                WorkspaceBoostManager.begin()
                try {
                    backendOf(workspace).executeCommand(command, cwd, timeoutMillis, stdin)
                } finally {
                    WorkspaceBoostManager.end()
                }
            }
        }
    }

    suspend fun globFiles(
        id: String,
        pattern: String,
        path: String = "",
        report: WorkspaceScanReport? = null,
        budgeted: Boolean = false,
        agentRemoteSearch: Boolean = false,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id).checkedAgentFileRow() ?: run {
            if (agentRemoteSearch) error("工作区不存在，未执行搜索。")
            return@withContext emptyList()
        }
        if (agentRemoteSearch && workspace.isSsh()) {
            val before = workspace.sshAttemptGuard()
            return@withContext runInterruptible(Dispatchers.IO) {
                (backendOf(workspace, before) as SshWorkspaceBackend).agentFind(pattern, path, report ?: WorkspaceScanReport())
            }
        }
        require(workspace.capabilities().localFiles) { "Local workspace required" }
        manager.ensureWorkspace(workspace.root)
        manager.glob(workspace.root, pattern, path, report, budgeted)
    }

    /** 只读 AI 检索：在工作区 files 区搜索文本内容。 */
    suspend fun grepFiles(
        id: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
        report: WorkspaceScanReport? = null,
        budgeted: Boolean = false,
        agentRemoteSearch: Boolean = false,
    ): List<WorkspaceSearchMatch> = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id).checkedAgentFileRow() ?: run {
            if (agentRemoteSearch) error("工作区不存在，未执行搜索。")
            return@withContext emptyList()
        }
        if (agentRemoteSearch && workspace.isSsh()) {
            val before = workspace.sshAttemptGuard()
            val parent = currentCoroutineContext()[kotlinx.coroutines.Job]
            return@withContext runInterruptible(Dispatchers.IO) {
                (backendOf(workspace, before) as SshWorkspaceBackend).agentGrep(query, path, regex, ignoreCase, includeGlob,
                    report ?: WorkspaceScanReport(), regexEvaluator = { pattern, foldCase, text, max, millis, hit ->
                        kotlinx.coroutines.runBlocking(parent ?: kotlin.coroutines.EmptyCoroutineContext) {
                            matchRemoteRegex(pattern, foldCase, text, max, millis, hit)
                        }
                    })
            }
        }
        require(workspace.capabilities().localFiles) { "Local workspace required" }
        manager.ensureWorkspace(workspace.root)
        manager.grep(workspace.root, query, path, regex, ignoreCase, includeGlob, report, budgeted)
    }

    suspend fun ensureDirectory(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().localFiles) { "Local workspace required" }
        manager.ensureWorkspace(workspace.root)
        manager.ensureDirectory(workspace.root, path, area)
    }

    suspend fun fileSize(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): Long = readFromBackend(id) { it.fileSize(area, path) }

    suspend fun rootfsFileSize(
        id: String,
        path: String,
    ): Long = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().localFiles) { "Local workspace required" }
        manager.ensureWorkspace(workspace.root)
        manager.rootfsFileSize(workspace.root, path)
    }

    /** 按 Rootfs 内绝对路径解析宿主机上的文件, 不存在或不是文件时返回 null */
    suspend fun resolveRootfsFile(
        id: String,
        path: String,
    ): File? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        if (!workspace.capabilities().rootfs) return@withContext null
        runCatching { manager.resolveRootfsFile(workspace.root, path) }
            .getOrNull()
            ?.takeIf { it.isFile }
    }

    /** Rootfs 内执行命令实际使用的 shell 路径 (/bin/bash 或 /bin/sh) */
    suspend fun rootfsShell(id: String): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().rootfs) { "Local workspace required" }
        manager.rootfsShell(workspace.root)
    }

    /** 按 Rootfs 内绝对路径导出文件内容, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportRootfsFile(
        id: String,
        path: String,
        outputStream: OutputStream,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().localFiles) { "Local workspace required" }
        manager.ensureWorkspace(workspace.root)
        manager.exportRootfsFile(workspace.root, path, outputStream)
    }

    suspend fun moveFile(
        id: String,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().localFiles) { "Local workspace required" }
        manager.ensureWorkspace(workspace.root)
        manager.moveFile(workspace.root, source, target, overwrite)
    }

    /** 在后台启动命令并立即返回, 进程的生命周期由调用方管理 */
    suspend fun startBackgroundCommand(
        id: String,
        command: String,
        cwd: String,
        taskId: String,
    ): WorkspaceBackgroundCommand = withBackend(id) { it.startBackgroundCommand(command, cwd, taskId) }

    /**
     * 云沙箱工作区先终止 sandbox 再删除, 失败时抛出异常并保留工作区, 否则 sandbox 会留在用户账号里没人管;
     * [force] 为 true 时跳过终止。
     */
    suspend fun delete(id: String, force: Boolean = false): Boolean {
        val workspace = dao.getById(id) ?: return false
        if (workspace.isSandbox()) {
            runInterruptible(Dispatchers.IO) {
                sandboxSessions.delete(
                    workspaceId = id,
                    config = { if (force) null else workspace.sandboxConnection() },
                    remove = { dao.deleteByIdBlocking(id) },
                )
            }
        } else {
            dao.deleteById(id)
        }
        withContext(Dispatchers.IO) {
            sshPool.close(id)
            manager.deleteWorkspace(workspace.root)
        }
        cleanupAssistantReferences(id)
        return true
    }

    private suspend fun cleanupAssistantReferences(workspaceId: String) {
        val id = Uuid.parse(workspaceId)
        settingsStore.update { settings ->
            settings.copy(assistants = settings.assistants.map { it.withoutWorkspace(id) })
        }
    }

    /** 打开远程工作区的交互式 shell, 阻塞到连接和 shell 都建立好, 不能在主线程调用 */
    fun openRemoteShell(workspace: WorkspaceEntity, columns: Int, rows: Int): RemoteShell =
        when (val backend = backendOf(workspace)) {
            is SshWorkspaceBackend -> backend.openShell(columns, rows)
            is SandboxWorkspaceBackend -> backend.openShell(columns, rows)
            else -> error("Not a remote workspace: ${workspace.id}")
        }

    private fun backendOf(workspace: WorkspaceEntity, beforeFileAttempt: (() -> Unit)? = null): WorkspaceBackend =
        when {
            workspace.isSsh() -> {
                val settings = workspace.sshSettings() ?: error("SSH workspace config is missing: ${workspace.id}")
                SshWorkspaceBackend(sshPool, workspace.id, settings.toConnectionConfig(), beforeFileAttempt = beforeFileAttempt)
            }

            workspace.isSandbox() ->
                SandboxWorkspaceBackend(sandboxSessions, workspace.id, workspace.sandboxConnection())

            else -> manager.backend(workspace.root, workspace.shellCompatibilityMode)
        }

    private fun WorkspaceEntity.sandboxConnection(): SandboxConnectionConfig =
        (sandboxSettings() ?: error("Sandbox workspace config is missing: $id")).toConnectionConfig()
            .copy(revision = sandboxConfig.orEmpty())

    private fun SandboxWorkspaceSettings.toConnectionConfig(): SandboxConnectionConfig = when (provider) {
        SandboxProvider.E2B -> SandboxConnectionConfig(
            apiUrl = apiUrl,
            domain = domain,
            apiKey = encryptedApiKey?.let(::decryptSecret) ?: throw SandboxApiKeyMissingException(),
            template = template,
            workspaceDir = workspaceDir,
            idleTimeoutSeconds = idleMinutes * 60,
            autoPause = autoPause,
            publicAccess = publicAccess,
            usageAuthorized = usageAuthorized,
            dialect = if (service == SandboxService.QWEN) SandboxDialect.QWEN else SandboxDialect.E2B,
        )
    }

    private fun SandboxWorkspaceSettings.sameSandboxAs(other: SandboxWorkspaceSettings): Boolean =
        provider == other.provider && service == other.service && apiUrl == other.apiUrl && domain == other.domain &&
            template == other.template && autoPause == other.autoPause &&
            publicAccess == other.publicAccess

    private fun SandboxWorkspaceDraft.toSettings(previous: SandboxWorkspaceSettings?): SandboxWorkspaceSettings {
        val workspaceDir = workspaceDir.trim().trimEnd('/').ifEmpty { "/" }
        require(workspaceDir.startsWith("/")) { "Working directory must be an absolute path" }
        val isQwen = service == SandboxService.QWEN
        require(apiUrl.isNotBlank() && (isQwen || domain.isNotBlank())) { "API URL and domain are required" }
        require(template.isNotBlank()) { "Template is required" }
        require(idleMinutes >= if (isQwen) QWEN_MIN_IDLE_MINUTES else 1) { "Invalid idle time: $idleMinutes" }
        val apiUrl = apiUrl.trim().trimEnd('/')
        return SandboxWorkspaceSettings(
            usageAuthorized = usageAuthorized,
            service = service,
            apiUrl = apiUrl,
            domain = domain.trim(),
            template = template.trim(),
            workspaceDir = workspaceDir,
            idleMinutes = idleMinutes,
            autoPause = autoPause,
            publicAccess = publicAccess,
            encryptedApiKey = apiKey.trim().takeIf { it.isNotEmpty() }?.let(SecretCipher::encrypt)
                // 换了地址就不沿用, 避免把原来的 API Key 发给别的服务
                ?: previous?.takeIf { it.apiUrl == apiUrl }?.encryptedApiKey,
        )
    }

    private fun SshWorkspaceSettings.toConnectionConfig() = SshConnectionConfig(
        host = host,
        port = port,
        username = username,
        authType = authType,
        password = encryptedPassword?.let(::decryptSecret),
        privateKey = encryptedPrivateKey?.let(::decryptSecret),
        passphrase = encryptedPassphrase?.let(::decryptSecret),
        remoteDir = remoteDir,
        hostKey = hostKey,
        jumpHost = jumpHost?.let { jump ->
            SshJumpHostConfig(
                host = jump.host,
                port = jump.port,
                username = jump.username,
                authType = jump.authType,
                password = jump.encryptedPassword?.let(::decryptSecret),
                privateKey = jump.encryptedPrivateKey?.let(::decryptSecret),
                passphrase = jump.encryptedPassphrase?.let(::decryptSecret),
                hostKey = jump.hostKey,
            )
        },
    )

    /** 表单转成持久化配置并加密凭据。编辑时留空的凭据沿用 [previous] 的密文, 规则见 [encryptCredentials] */
    private fun SshWorkspaceDraft.toSettings(previous: SshWorkspaceSettings?): SshWorkspaceSettings {
        val remoteDir = remoteDir.trim().trimEnd('/').ifEmpty { "/" }
        require(remoteDir.startsWith("/")) { "Remote directory must be an absolute path" }
        require(host.isNotBlank()) { "Host is required" }
        require(username.isNotBlank()) { "Username is required" }
        require(port in 1..65535) { "Invalid port: $port" }
        val credentials = encryptCredentials(
            authType = authType,
            password = password,
            privateKey = privateKey,
            passphrase = passphrase,
            previous = previous?.let {
                EncryptedCredentials(it.encryptedPassword, it.encryptedPrivateKey, it.encryptedPassphrase)
            },
        )
        return SshWorkspaceSettings(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authType = authType,
            remoteDir = remoteDir,
            hostKey = hostKey,
            encryptedPassword = credentials.password,
            encryptedPrivateKey = credentials.privateKey,
            encryptedPassphrase = credentials.passphrase,
            jumpHost = jumpHost?.toSettings(previous?.jumpHost),
        )
    }

    private fun SshJumpHostDraft.toSettings(previous: SshJumpHostSettings?): SshJumpHostSettings {
        require(host.isNotBlank()) { "Jump host is required" }
        require(username.isNotBlank()) { "Jump host username is required" }
        require(port in 1..65535) { "Invalid jump host port: $port" }
        val credentials = encryptCredentials(
            authType = authType,
            password = password,
            privateKey = privateKey,
            passphrase = passphrase,
            previous = previous?.let {
                EncryptedCredentials(it.encryptedPassword, it.encryptedPrivateKey, it.encryptedPassphrase)
            },
        )
        return SshJumpHostSettings(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authType = authType,
            hostKey = hostKey,
            encryptedPassword = credentials.password,
            encryptedPrivateKey = credentials.privateKey,
            encryptedPassphrase = credentials.passphrase,
        )
    }

    private class EncryptedCredentials(val password: String?, val privateKey: String?, val passphrase: String?)

    /**
     * 只保留当前认证方式需要的凭据并加密, 留空的沿用 [previous] 的密文;
     * 私钥口令跟随私钥: 换了新私钥就以表单为准, 沿用旧私钥时口令留空也沿用。
     */
    private fun encryptCredentials(
        authType: SshAuthType,
        password: String,
        privateKey: String,
        passphrase: String,
        previous: EncryptedCredentials?,
    ): EncryptedCredentials {
        val keepPrivateKey = privateKey.isBlank()
        return EncryptedCredentials(
            password = if (authType == SshAuthType.PASSWORD) {
                password.takeIf { it.isNotEmpty() }?.let(SecretCipher::encrypt) ?: previous?.password
            } else {
                null
            },
            privateKey = if (authType == SshAuthType.PRIVATE_KEY) {
                privateKey.takeIf { it.isNotBlank() }?.let { SecretCipher.encrypt(it.trim()) } ?: previous?.privateKey
            } else {
                null
            },
            passphrase = when {
                authType != SshAuthType.PRIVATE_KEY -> null
                passphrase.isNotEmpty() -> SecretCipher.encrypt(passphrase)
                keepPrivateKey -> previous?.passphrase
                else -> null
            },
        )
    }

    private fun decryptSecret(value: String): String = try {
        SecretCipher.decrypt(value)
    } catch (e: Exception) {
        throw WorkspaceCredentialsException(e)
    }

    /**
     * 读操作: 取消时中断线程, 远程读取卡在网络上时也能及时返回。
     * 中途放弃没有副作用; 写操作被打断会留下写了一半的文件, 走 [withBackend] 照常执行完。
     */
    private suspend fun <T> readFromBackend(id: String, block: (WorkspaceBackend) -> T): T {
        val workspace = dao.getById(id).checkedAgentFileRow() ?: error("Workspace not found: $id")
        currentCoroutineContext()[BoundWorkspace]?.checkRow(workspace)
        val checkAttempt = workspace.sshAttemptGuard()
        return try {
            runInterruptible(Dispatchers.IO) { block(backendOf(workspace, checkAttempt)) }
        } catch (e: Exception) {
            // 被中断的读取会抛出 JSch 包装过的 IO 异常, 已取消时统一按取消处理, 免得被当成连接失败
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

    private suspend fun <T> withBackend(id: String, block: (WorkspaceBackend) -> T): T =
        withContext(Dispatchers.IO) {
            val workspace = dao.getById(id).checkedAgentFileRow() ?: error("Workspace not found: $id")
            currentCoroutineContext()[BoundWorkspace]?.checkRow(workspace)
            block(backendOf(workspace, workspace.sshAttemptGuard()))
        }

    private suspend fun restoreShellState(workspace: WorkspaceEntity) {
        updateShellState(workspace.id, workspace.shellStatus)
    }

    private suspend fun updateShellState(
        workspace: WorkspaceEntity,
        shellStatus: String,
    ) = updateShellState(workspace.id, shellStatus)

    private suspend fun updateShellState(
        workspaceId: String,
        shellStatus: String,
    ) {
        dao.updateShellStatus(
            id = workspaceId,
            shellStatus = shellStatus,
            updatedAt = System.currentTimeMillis(),
        )
    }

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val MAX_PREVIEW_BYTES = 512L * 1024
    }
}
