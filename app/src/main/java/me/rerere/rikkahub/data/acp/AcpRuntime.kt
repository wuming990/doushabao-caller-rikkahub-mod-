package me.rerere.rikkahub.data.acp

import android.content.Context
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
    val loggedIn: Boolean? = null, val loginLink: String? = null,
)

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
    private val identities get() = File(base,"profiles")
    private val marker get() = File(base,"active-profile")
    private fun profile():String = synchronized(monitor) {
        if (!marker.exists()) createProfile()
        marker.readText().also { java.util.UUID.fromString(it) }
    }
    private fun createProfile() {
        val id=java.util.UUID.randomUUID().toString()
        val folder=File(identities,id);check(folder.mkdirs());check(File(folder,"home").mkdir())
        val settings=File(folder,"home/.gemini/antigravity-cli/settings.json")
        check(settings.parentFile!!.mkdirs());settings.writeText(acpAgentSettings())
        val markerNew=File(base,"switch-$id");markerNew.writeText(id)
        check(markerNew.renameTo(marker)) { "切换独立账号目录失败" }
    }
    private val monitor = Any()
    private var clients = 0
    private var updating = false
    private val mutable = MutableStateFlow(AcpLoginState(File(root,"agy").isFile))
    val state = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var operation: Job? = null
    @Volatile private var loginCode: CompletableDeferred<String>? = null

    private fun launch(project: String, vararg argv: String): Process {
        check(project.matches(Regex("[a-z0-9-]{1,90}")))
        check(base.exists()) { "请先在供应商 → 反重力 ACP 安装官方组件" }
        check(launcher.isFile && loader.isFile) { "当前设备缺少本机工作区运行支持" }
        verifyAgy(File(root,"agy"))
        val profile = File(identities,profile())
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
            "SSL_CERT_FILE=/system-ca.pem", "XDG_CONFIG_HOME=/root/.config", "XDG_CACHE_HOME=/root/.cache", "/agy")
        cmd += argv
        return ProcessBuilder(cmd).directory(base).apply {
            environment().clear()
            environment()["PROOT_LOADER"] = loader.path
            environment()["PROOT_TMP_DIR"] = temporary.path
            environment()["TMPDIR"] = temporary.path
            redirectErrorStream(argv.first() != "acp")
        }.start()
    }

    override fun open(project: String): AcpChild {
        synchronized(monitor) {
            check(!updating) { "反重力正在安装或登录，请稍后再试" }
            clients++
        }
        return try {
            AcpChild(launch(project,"acp","--stdio","--disable-telemetry")) { synchronized(monitor) { clients-- } }
        } catch (e: Throwable) {
            synchronized(monitor) { clients-- }; throw e
        }
    }

    fun cancel() { operation?.cancel() }
    fun submit(code: String) {
        if (code.isNotBlank() && code.none { it == '\n' || it == '\r' }) loginCode?.complete(code.trim())
    }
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
                mutable.value = mutable.value.copy(status = initial, busy = true, loginLink = null)
                try { action() }
                catch (e: CancellationException) {
                    mutable.value = mutable.value.copy(status = "已取消，可重新检查登录状态", loggedIn = null); throw e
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
                    loginCode = null; synchronized(monitor) { updating = false }
                    mutable.value = mutable.value.copy(installed = File(root,"agy").isFile,busy = false,loginLink = null)
                }
            }
        }
    }

    fun install() = runAction("准备下载…") {
        runInterruptible { installAcp(base) { info -> mutable.value = mutable.value.copy(status = info) } }
        verifyAgy(File(root,"agy"))
        mutable.value = AcpLoginState(true, "组件已就绪", busy = true, loggedIn = false)
    }
    private suspend fun isSignedIn(): Boolean = withContext(Dispatchers.IO) {
        AcpChild(launch("account","login","--status")).use { child ->
            val drain = launch { child.process.inputStream.discardOutput() }
            try {
                val result = child.process.awaitExit(45)
                check(result == 0 || result == 1) { "官方程序无法检查登录状态（$result）" }
                result == 0
            } finally { child.close();drain.cancel() }
        }
    }
    fun refresh() = runAction("正在检查…") {
        val ok = isSignedIn()
        mutable.value = mutable.value.copy(loggedIn = ok,status = if (ok) "已登录" else "尚未登录")
    }
    fun signOut() = runAction("正在退出…") {
        AcpChild(launch("account","logout")).use { child ->
            child.process.outputStream.close()
            val drain = scope.launch { child.process.inputStream.discardOutput() }
            try { check(child.process.awaitExit(45) == 0) { "退出未确认，请检查登录状态" } }
            finally { child.close();drain.cancel() }
        }
        check(!isSignedIn()) { "官方程序仍显示已登录" }
        AcpSessions.forget()
        createProfile()
        mutable.value = mutable.value.copy(loggedIn = false,status = "已退出")
    }
    fun signIn() = runAction("正在请求 Google 登录…") {
        check(!isSignedIn()) { "已经登录，请先退出再切换账号" }
        AcpSessions.forget()
        createProfile()
        val code = CompletableDeferred<String>(); loginCode = code
        AcpChild(launch("account","login","--no-browser")).use { child ->
            val process = child.process
            val read = scope.launch {
                val buf = CharArray(2048); val pending = StringBuilder()
                runCatching {
                    process.inputStream.reader().use { reader ->
                        while (isActive) {
                            val size = reader.read(buf); if (size < 0) break
                            if (code.isCompleted) continue
                            pending.append(buf,0,size)
                            if (pending.length > 65536) pending.delete(0,pending.length-32768)
                            val link = acpLoginLink(pending.toString()) ?: continue
                            if (pending.endsWith(link)) continue // wait for a delimiter; never open a partial OAuth URL
                            if (loginCode === code) mutable.value = mutable.value.copy(loginLink = link,status = "在浏览器完成登录，再回来填写一次性授权码")
                        }
                    }
                }
            }
            try {
                val deadline=System.nanoTime()+90_000_000_000L
                while (process.isAlive && !code.isCompleted) {
                    check(mutable.value.loginLink!=null || System.nanoTime()<deadline) { "未收到 Google 登录地址，请检查网络后重试" }
                    delay(120)
                }
                if (process.isAlive && code.isCompleted) {
                    val answer = code.await()
                    mutable.value = mutable.value.copy(loginLink = null,status = "正在确认登录…")
                    process.outputStream.bufferedWriter().use { it.write(answer); it.newLine(); it.flush() }
                }
                check(process.awaitExit(90) == 0) { "官方登录未完成，请重试或检查当前网络" }
            } finally { loginCode = null; child.close(); read.cancelAndJoin() }
        }
        check(isSignedIn()) { "未能保存官方登录，请重新登录" }
        AcpSessions.forget()
        mutable.value = mutable.value.copy(loggedIn = true,status = "已登录，请保存后刷新模型")
    }
}
internal suspend fun Process.awaitExit(seconds: Int): Int {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    while (isAlive) {
        check(System.nanoTime() < end) { "官方组件等待超时，请检查网络后重试" }
        delay(80)
    }
    return exitValue()
}
internal fun InputStream.discardOutput() {
    try { val buf = ByteArray(8192); while (read(buf) >= 0) { /* never log login codes or ACP payloads */ } }
    catch (_: IOException) { }
}
