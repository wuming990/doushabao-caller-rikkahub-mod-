package me.rerere.rikkahub.data.acp

import android.content.Context
import me.rerere.rikkahub.data.ai.account.GoogleRoster
import me.rerere.rikkahub.data.ai.account.GoogleStamp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// The CLI runs in the dedicated project. Real files and commands are available only through
// the exact per-turn app tools. Do not let an agent bypass its role via the CLI shell.
internal fun acpAgentSettings() = """{"agentMode":"","toolPermission":"request-review","permissions":{"allow":["mcp(doushabao/*)"],"deny":["command(*)","write_file(*)","read_file(/root)","read_file(/tmp)","read_file(/var/tmp)"]}}"""

internal interface AcpHost {
    val attachmentRoots: List<File>
    suspend fun resolveDirectory(workspaceId:String, relative:String):String = error("未绑定工作区")
    fun open(project: String): AcpChild
    fun stamp(): GoogleStamp? = null
    fun openFor(project: String, selected: GoogleStamp?): AcpChild = open(project)
    suspend fun exhausted(selected: GoogleStamp) {}
}

internal class AcpChild(val process: Process, private val onExit: () -> Unit = {}) : Closeable {
    private val closed = AtomicBoolean()
    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        try {
            if (process.isAlive) process.destroy()
            if (!process.waitFor(1500,TimeUnit.MILLISECONDS)) process.destroyForcibly().waitFor(1500,TimeUnit.MILLISECONDS)
        } finally {
            runCatching { process.outputStream.close() }; runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }; onExit()
        }
    }
}

internal data class AcpLoginState(
    val installed: Boolean, val status: String = "", val busy: Boolean = false,
    val loggedIn: Boolean? = null, val prompt: AcpPrompt? = null,
    val verification: String? = null, val updateAvailable: Boolean = false,
) {
    override fun toString() = "AcpLoginState(installed=$installed,busy=$busy,loggedIn=$loggedIn)"
}

internal class AcpRuntime(
    context: Context,
    private val repository: () -> me.rerere.rikkahub.data.repository.WorkspaceRepository,
) : AcpHost {
    override suspend fun resolveDirectory(workspaceId:String,relative:String):String {
        val repo=repository()
        val workspace=repo.getById(workspaceId) ?: error("原工作区已不存在")
        val location=if(workspace.isSsh()) {
            // layout() reads remoteDir without decrypting credentials or opening SSH.
            val layout=repo.layout(workspaceId) ?: error("远程工作区目录不可用")
            acpRemoteDirectory(layout,relative)
        } else {
            val file=repo.resolveFile(workspaceId,me.rerere.workspace.WorkspaceStorageArea.FILES,relative)
                ?: error("本机工作区目录不可用")
            file.canonicalPath
        }
        return "$workspaceId:$location"
    }

    private val ctx = context.applicationContext
    private val base = acpRuntimeBase(ctx.noBackupFilesDir)
    private val root = File(base,"linux")
    private val launcher = File(ctx.applicationInfo.nativeLibraryDir,"libproot_exec.so")
    private val loader = File(ctx.applicationInfo.nativeLibraryDir,"libproot_loader.so")
    override val attachmentRoots = listOf(File(ctx.filesDir,"upload"),File(ctx.filesDir,"images"))
    private val setting = Mutex()
    // Login material remains in this detached CLI profile, never in workspace files or backups.
    private val profiles = AcpProfiles(base)
    private val accounts = AcpAccounts(profiles, { folder, args ->
        AcpChild(launch("account", folder, *args.toTypedArray()))
    }, AcpSessions::forget)

    private fun AcpLoginState.withInstallation(): AcpLoginState {
        val file = acpProgram(root)
        val ready = file.isFile
        return copy(installed = ready, updateAvailable = ready && file.name == "agy")
    }
    // v1090: the list is local metadata; opening settings never spawns agy or asks for usage.
    private val cards = MutableStateFlow(GoogleRoster())
    val roster = cards.asStateFlow()
    private val refreshing = MutableStateFlow<String?>(null)
    val quotaInFlight = refreshing.asStateFlow()
    private val identifying = MutableStateFlow<String?>(null)
    val identityInFlight = identifying.asStateFlow()
    private val failed = MutableStateFlow<String?>(null)
    val quotaFailed = failed.asStateFlow()
    private val monitor = Any()
    private var clients = 0
    private var updating = false
    private val mutable = MutableStateFlow(AcpLoginState(false).withInstallation())
    val state = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var operation: Job? = null

    private fun launch(project: String, profile: File, vararg argv: String): Process {
        check(project.matches(Regex("[a-z0-9-]{1,90}")))
        check(base.exists()) { "请先在供应商 → 反重力 ACP 安装官方组件" }
        check(launcher.isFile && loader.isFile) { "当前设备缺少本机工作区运行支持" }
        val executable = acpProgram(root)
        verifyAgy(executable)
        val home=File(profile,"home")
        val cwd=File(profile,project)
        check(home.isDirectory && home.canonicalFile==home.absoluteFile && cwd.canonicalFile==cwd.absoluteFile && (cwd.isDirectory || cwd.mkdir()))
        val mount=File(root,"projects/$project")
        check(mount.canonicalFile == mount.absoluteFile && (mount.isDirectory || mount.mkdir()))
        val temporary = File(profile,"proot-tmp"); temporary.mkdirs()
        val cliTemp = File(profile,"temp-$project")
        check(cliTemp.canonicalFile==cliTemp.absoluteFile && (cliTemp.isDirectory || cliTemp.mkdir()))
        // No regular workspace, uploads, shared skills, shell history, /proc or other profiles mounted.
        val cmd = mutableListOf(launcher.path,"--root-id","--link2symlink","--kill-on-exit","-r",root.path,"-w","/projects/$project")
        cmd += listOf("-b", "${home.path}:/root", "-b", "${cwd.path}:/projects/$project", "-b", "${cliTemp.path}:/tmp", "-b", "${cliTemp.path}:/var/tmp")
        for (d in listOf("/dev/null", "/dev/urandom", "/dev/random")) {
            if (File(d).exists()) cmd.addAll(listOf("-b",d))
        }
        cmd += listOf("/usr/bin/env", "-i", "PATH=/usr/local/bin:/usr/bin:/bin", "HOME=/root", "USER=root",
            "LANG=C.UTF-8", "TERM=dumb", "NO_COLOR=1", "TMPDIR=/tmp", "SHELL=/bin/bash",
            "SSL_CERT_FILE=/system-ca.pem", "XDG_CONFIG_HOME=/root/.config", "XDG_CACHE_HOME=/root/.cache", "/${executable.name}")
        cmd += argv
        return ProcessBuilder(cmd).directory(base).apply {
            environment().clear()
            environment()["PROOT_LOADER"] = loader.path
            environment()["PROOT_TMP_DIR"] = temporary.path
            environment()["TMPDIR"] = temporary.path
            redirectErrorStream(argv.first() != "acp" && argv.first() != "usage")
        }.start()
    }

    init {
        scope.launch { setting.withLock { loadCards() } }
    }
    private fun loadCards() {
        try { synchronized(profiles) { cards.value=profiles.roster() } } catch (_:Exception) {
            mutable.value=mutable.value.copy(status="读取账号列表失败，保留原登录")
        }
    }
    override fun stamp() = profiles.roster().stamp()
    override fun open(project: String): AcpChild = openFor(project, null)
    override fun openFor(project: String, selected: GoogleStamp?): AcpChild {
        synchronized(monitor) {
            check(!updating) { "反重力正在安装或登录，请稍后再试" }
            clients++
        }
        return try {
            check(base.exists()) { "请先在供应商 → 反重力 ACP 安装官方组件" }
            val profile = profiles.forRequest(selected)
            AcpChild(launch(project,profile,"acp","--stdio","--disable-telemetry")) { synchronized(monitor) { clients-- } }
        } catch (e: Throwable) {
            synchronized(monitor) { clients-- }; throw e
        }
    }

    fun cancel() { operation?.cancel() }
    @Synchronized private fun runAction(initial: String, action: suspend () -> Unit) {
        if (operation?.isCompleted == false) return
        operation = scope.launch {
            setting.withLock {
                synchronized(monitor) {
                    if (clients != 0) {
                        mutable.value = mutable.value.copy(status = "请先停止正在进行的反重力 ACP 对话再切换登录")
                        return@withLock
                    }
                    updating = true
                }
                mutable.value = mutable.value.copy(status = initial, busy = true, prompt = null, verification = null)
                try { action() }
                catch (e: CancellationException) {
                    mutable.value = mutable.value.copy(status = "已取消，可重新检查登录状态", loggedIn = null); throw e
                } catch (e: AcpAuthFailure) {
                    mutable.value = mutable.value.copy(status = e.message.orEmpty(), loggedIn = null,
                        verification = e.verification, prompt = null)
                } catch (e: Exception) {
                    val detail = when (e) {
                        is javax.net.ssl.SSLException -> "官方服务器证书校验失败"
                        is java.net.UnknownHostException -> "无法连接官方下载站，请检查网络"
                        is java.net.SocketTimeoutException -> "下载超时，请检查网络后重试"
                        is IllegalStateException -> e.message?.takeIf { it.none { ch -> ch == '/' } } ?: "官方组件暂时无法启动"
                        else -> "操作失败（${e.javaClass.simpleName}），请检查网络和可用空间"
                    }
                    mutable.value = mutable.value.copy(status = detail, loggedIn = null)
                } finally {
                    loadCards()
                    synchronized(monitor) { updating = false }
                    mutable.value = mutable.value.copy(busy = false, prompt = null).withInstallation()
                }
            }
        }
    }

    fun install() = runAction("准备下载…") {
        runInterruptible { installAcp(base) { info -> mutable.value = mutable.value.copy(status = info) } }
        verifyAgy(acpProgram(root))
        mutable.value = AcpLoginState(true, "组件已就绪", busy = true, loggedIn = false)
    }

    fun update() = runAction("准备更新…") {
        runInterruptible { updateAcp(base) { info -> mutable.value = mutable.value.copy(status = info) } }
        AcpSessions.forget()
        mutable.value = mutable.value.copy(status = "官方组件已更新至 $ACP_CLI_VERSION，请检查登录状态", loggedIn = null)
    }

    fun refresh() = runAction("正在检查…") {
        val book = profiles.roster()
        if (book.current == null && book.rows.isNotEmpty()) {
            mutable.value = mutable.value.copy(loggedIn = null, status = "所有账号已停用")
            return@runAction
        }
        val ok = accounts.status()
        mutable.value = mutable.value.copy(loggedIn = ok, status = if (ok) "已登录" else "尚未登录")
    }

    fun signOut() = runAction("正在退出…") {
        accounts.signOut()
        mutable.value = mutable.value.copy(loggedIn = false, status = "已退出")
    }

    fun signIn() = login(false)
    fun addLogin() = login(true)
    private fun login(append:Boolean) = runAction("正在请求 Google 登录…") {
        val prompt: (AcpPrompt?) -> Unit = { form ->
            check(form == null || acpLoginLink(form.link) == form.link) { "未收到有效的 Google 登录地址" }
            mutable.value = mutable.value.copy(prompt = form, status = if (form == null) "正在确认登录…"
                else "在浏览器完成登录，再回来填写一次性授权码")
        }
        val hadAccount = profiles.roster().current != null
        val before = mutable.value.loggedIn
        if (append) accounts.add(prompt) else accounts.signIn(prompt)
        mutable.value = mutable.value.copy(loggedIn = if (hadAccount && append) before else true,
            status = if (hadAccount && append) "账号已添加" else "已登录，请保存后刷新模型")
    }

    fun editCards(fn:(GoogleRoster)->GoogleRoster) = runAction("正在更新账号…") {
        val prior=profiles.roster()
        val next=profiles.change(fn)
        if (next.current!=prior.current) {
            AcpSessions.forget()
            mutable.value = mutable.value.copy(loggedIn=null,status="已切换账号")
        } else mutable.value=mutable.value.copy(status="")
    }
    fun signOut(id:String) = runAction("正在退出…") {
        val loggedOut=accounts.signOut(id)
        mutable.value=mutable.value.copy(loggedIn=if(profiles.roster().current==null) false else null,
            status=if(loggedOut) "已退出此账号" else "账号目录不存在，已移除本机记录")
    }
    // v1091: changing local eligibility need not interrupt or log out an active CLI.
    // New clients recheck the selected row in forRequest, old tools never change owners.
    fun setEnabled(id: String, on: Boolean) {
        scope.launch {
            setting.withLock {
                try {
                    synchronized(profiles) {
                        val before = profiles.roster()
                        val after = profiles.change { it.setEnabled(id, on) }
                        cards.value = after
                        mutable.value = mutable.value.copy(status = "",
                            loggedIn = mutable.value.loggedIn.takeIf { before.current == after.current })
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { mutable.value = mutable.value.copy(status = "账号开关保存失败") }
            }
        }
    }

    fun identify(id: String) {
        if (!identifying.compareAndSet(null, id)) return
        scope.launch {
            try {
                setting.withLock {
                    val found = accounts.identify(id)
                    loadCards()
                    mutable.value = mutable.value.copy(status = if (found) "" else "未获取到邮箱，可使用改名添加备注")
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { mutable.value = mutable.value.copy(status = "未能识别邮箱，请检查该账号登录") }
            finally { identifying.value = null }
        }
    }
    fun refreshQuota(id:String) {
        if(!refreshing.compareAndSet(null,id)) return
        failed.value=null
        scope.launch {
            try {
                setting.withLock {
                    val result = accounts.usage(id)
                    currentCoroutineContext().ensureActive()
                    synchronized(profiles) { cards.value=profiles.change { it.usage(id,result) } }
                }
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) { failed.value=id }
            finally { refreshing.value=null }
        }
    }
    override suspend fun exhausted(selected: GoogleStamp) {
        // Do not invalidate in-flight clients. Old leases remain pinned to their original HOME.
        currentCoroutineContext().ensureActive()
        synchronized(profiles) {
            if (profiles.roster().stamp()!=selected) return
            val next=profiles.advance(selected)
            cards.value=next
            if(next.current != selected.id) mutable.value=mutable.value.copy(loggedIn=null,status="当前账号额度已用完，已切换")
        }
    }
}
internal suspend fun Process.awaitExit(seconds: Int): Int? {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    while (isAlive) {
        if (System.nanoTime() >= end) return null
        delay(80)
    }
    return exitValue()
}
internal fun InputStream.discardOutput() {
    try { val buf = ByteArray(8192); while (read(buf) >= 0) { /* never log login codes or ACP payloads */ } }
    catch (_: IOException) { }
}
