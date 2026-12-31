package me.rerere.rikkahub.data.acp

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.coroutines.*
import me.rerere.rikkahub.data.ai.account.*
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** v1083: the active marker is a commit point, never a scratch login directory. */
internal class AcpProfiles(private val base: File) {
    private val accounts = File(base, "profiles")
    private val marker = File(base, "active-profile")

    // v1090: one atomic manifest. Never enumerate directories: a cancelled login also has a HOME.
    @Synchronized fun roster(): GoogleRoster {
        checkAcpLocation(marker)
        check(!Files.isSymbolicLink(marker.toPath())) { "账号目录位置异常" }
        if (!marker.exists()) return GoogleRoster()
        val raw = marker.readText()
        if (raw == SIGNED_OUT) return GoogleRoster()
        if (isId(raw)) return GoogleRoster(listOf(GoogleSeat(raw,"账号 1",instance=raw)), raw)
        val list = try { Json.decodeFromString<GoogleRoster>(raw) }
            catch (_: Exception) { error("账号列表读取失败，原文件已保留") }
        check(list.rows.all { isId(it.id) && it.cookie.isEmpty() && it.agent.isEmpty() }) { "账号目录标记无效" }
        return list
    }

    fun active(): File? = roster().current?.let { checked(File(accounts,it)) }
    // v1091: administrative actions may still manage a paused profile. Model/old tool
    // requests always recheck their own profile; they may not fall back to another HOME.
    @Synchronized fun forRequest(selected: GoogleStamp?): File {
        val book = roster()
        val id = if (selected == null) book.current else selected.id
        if (id == null && book.rows.isNotEmpty()) error("请在反重力 ACP 中开启一个账号")
        val row = book.rows.firstOrNull { it.id == id } ?: error("请在供应商 → 反重力 ACP 登录 Google 账号")
        check(row.enabled) { "原反重力 ACP 账号已停用" }
        return checked(File(accounts, row.id))
    }
    fun folder(id:String):File {
        check(isId(id) && roster().rows.any { it.id==id }) { "账号已变化" }
        return checked(File(accounts,id))
    }
    @Synchronized fun change(fn:(GoogleRoster)->GoogleRoster): GoogleRoster {
        val before=roster()
        var after=fn(before)
        // An unavailable next profile must not prevent pausing the current one.
        val automatic = before.rows.map { it.id to it.enabled } != after.rows.map { it.id to it.enabled }
        val target = after.current
        if (automatic && target != null && !available(target)) {
            val enabled = after.rows.filter { it.enabled }
            val start = enabled.indexOfFirst { it.id == target }
            val usable = (1 until enabled.size).map { enabled[(start + it) % enabled.size] }
                .firstOrNull { available(it.id) }
            if (usable != null) after = after.select(usable.id)
        }
        if(after != before) {
            check(after.rows.all { isId(it.id) && it.cookie.isEmpty() && it.agent.isEmpty() })
            if (before.current != after.current && (!automatic || after.rows.size > before.rows.size)) {
                after.current?.let { checked(File(accounts,it)) }
            }
            commit(Json.encodeToString(GoogleRoster.serializer(),after))
        }
        return after
    }
    private fun available(id:String)=runCatching { checked(File(accounts,id)) }.isSuccess
    fun missing(id:String):Boolean {
        check(isId(id) && roster().rows.any{it.id==id})
        val home=File(accounts,"$id/home")
        checkAcpLocation(home)
        return Files.notExists(home.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }
    fun advance(stamp:GoogleStamp) = change { roster ->
        if(!roster.keep || roster.stamp()!=stamp) roster else {
            val ids=roster.rows.filter { it.enabled }.map{it.id}
            val index=ids.indexOf(stamp.id)
            val id=(1 until ids.size).map { ids[(index+it)%ids.size] }.firstOrNull {available(it)}
            if (id==null) roster else roster.select(id)
        }
    }
    fun forgetSeat(id:String) = change { it.remove(id) }
    fun register(folder:File, email:String? = null) = change {
        val id = checked(folder).name
        it.add(GoogleSeat(id, it.title())).identify(id, email)
    }

    fun prepare(): File {
        checkAcpLocation(accounts)
        val folder = File(accounts, UUID.randomUUID().toString())
        check(folder.mkdirs()) { "无法创建登录目录" }
        val settings = File(folder, "home/.gemini/antigravity-cli/settings.json")
        check(settings.parentFile!!.mkdirs()) { "无法创建登录配置" }
        settings.writeText(acpAgentSettings())
        return checked(folder)
    }

    private fun isId(name: String) = runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)

    private fun checked(folder: File): File {
        check(folder.parentFile == accounts && isId(folder.name)) { "账号目录无效" }
        val home = File(folder, "home")
        checkAcpLocation(home)
        check(home.isDirectory) { "找不到账号目录" }
        return folder
    }

    private fun commit(id: String) {
        checkAcpLocation(marker)
        val next = File(base, "switch-${UUID.randomUUID()}")
        check(next.createNewFile())
        next.outputStream().use { out -> out.write(id.toByteArray()); out.fd.sync() }
        check(next.renameTo(marker)) { "切换独立账号目录失败" }
    }

    fun activate(folder: File) {
        val id=checked(folder).name
        change { book -> if(book.rows.any {it.id==id}) book.select(id) else book.add(GoogleSeat(id,book.title())).select(id) }
    }
    fun detach() { roster().current?.let(::forgetSeat) }
    private companion object { const val SIGNED_OUT = "signed-out" }
}

/** Account actions are serialized by AcpRuntime; no model request may be active. */
internal class AcpAccounts(
    private val profiles: AcpProfiles,
    private val start: (File, List<String>) -> AcpChild,
    private val forget: () -> Unit,
) {
    private suspend fun signedIn(folder: File, onEmail: (String) -> Unit = {}) =
        acpRunAccountReporting(start(folder, listOf("login", "--status")), AcpAuthStep.STATUS, onEmail = onEmail)

    private suspend fun inspect(folder: File, requireEmail: Boolean): Boolean {
        var email: String? = null
        if (!signedIn(folder) { email = it }) return false
        currentCoroutineContext().ensureActive()
        if (email != null) profiles.change { it.identify(folder.name, email) }
        return !requireEmail || email != null
    }
    suspend fun status() = profiles.active()?.let { inspect(it, false) } ?: false
    suspend fun identify(id: String) = inspect(profiles.folder(id), true)

    // v1090: use only this profile's official command, never a chat prompt, never the active fallback.
    suspend fun usage(id: String): GoogleUsage {
        val folder = profiles.folder(id)
        val raw = withTimeoutOrNull(60_000L) {
            start(folder, listOf("usage", "--json")).use { child ->
                // Drain both pipes concurrently and close the child before waiting for reader cancellation.
                coroutineScope {
                    val stdout=async(Dispatchers.IO) { child.process.inputStream.bufferedReader().use { it.readText() } }
                    val stderr=launch(Dispatchers.IO) { child.process.errorStream.discardOutput() }
                    try {
                        check(child.process.awaitExit(55)==0) { "官方组件未返回额度，请检查该账号登录" }
                        stdout.await().also { stderr.join() }
                    } finally { child.close() }
                }
            }
        } ?: error("查询额度超时")
        return parseAcpQuota(raw,System.currentTimeMillis())
    }

    suspend fun signOut() { profiles.roster().current?.let { signOut(it) } }
    suspend fun signOut(id: String):Boolean {
        if (profiles.missing(id)) {
            profiles.forgetSeat(id)
            forget()
            return false
        }
        val current = profiles.folder(id)
        acpRunAccount(start(current, listOf("logout")), AcpAuthStep.LOGOUT)
        forget()
        check(!signedIn(current)) { "官方程序仍显示已登录" }
        currentCoroutineContext().ensureActive()
        if(profiles.roster().current==id) profiles.detach() else profiles.forgetSeat(id)
        return true
    }

    suspend fun signIn(onPrompt: (AcpPrompt?) -> Unit) {
        check(!status()) { "已经登录，请先退出再切换账号" }
        login(onPrompt, append=false)
    }

    suspend fun add(onPrompt: (AcpPrompt?) -> Unit) = login(onPrompt, append=true)

    private suspend fun login(onPrompt: (AcpPrompt?) -> Unit, append:Boolean) {
        currentCoroutineContext().ensureActive()
        val candidate = profiles.prepare()
        acpRunAccount(start(candidate, listOf("login", "--no-browser")), AcpAuthStep.LOGIN, onPrompt = onPrompt)
        currentCoroutineContext().ensureActive()
        var email: String? = null
        check(signedIn(candidate) { email = it }) { "授权完成，但官方组件未保存登录，请重新登录" }
        currentCoroutineContext().ensureActive()
        if (append) profiles.register(candidate, email) else {
            // Replace only the verified inactive slot, never an unrelated account.
            val old=profiles.roster().current
            if (old==null) profiles.register(candidate, email) else profiles.change { before ->
                val cleared=before.remove(old)
                cleared.add(GoogleSeat(candidate.name,cleared.title())).identify(candidate.name, email).select(candidate.name)
            }
            forget()
        }
    }
}
