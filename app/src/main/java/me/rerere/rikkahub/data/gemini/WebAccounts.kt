package me.rerere.rikkahub.data.gemini

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderSetting.GeminiWeb
import me.rerere.rikkahub.data.ai.account.*
import me.rerere.rikkahub.data.datastore.SettingsStore

// v1090: active cookie and browser stay one pair in their original fields. The other sessions are
// sealed locally, never serialized as plaintext, and cannot be applied to a different provider.
internal fun GeminiWeb.webSeat(label:String):GoogleSeat {
    require(cookie.isNotBlank()) { "请先完成登录" }
    val route=checkNotNull(webVideoRoute(this))
    return GoogleSeat(route,label,cookie,userAgent)
}

private const val WEB_ALIAS = "doushabao_gemini_web_accounts_v1"
@Synchronized private fun deviceKey(): SecretKey {
    val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(WEB_ALIAS,null) as? SecretKey)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(WEB_ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        generateKey()
    }
}
internal class WebBookCodec(private val key:()->SecretKey = ::deviceKey) {
    private fun cipher()=Cipher.getInstance("AES/GCM/NoPadding")
    fun read(provider:GeminiWeb): GoogleRoster {
        val current=provider.takeIf { it.cookie.isNotBlank() }?.webSeat("账号 1")
        if(provider.localLogins.isEmpty()) return current?.let {GoogleRoster(listOf(it.copy(instance=it.id)),it.id)} ?: GoogleRoster()
        val encoded=Base64.getDecoder().decode(provider.localLogins)
        val crypt=cipher()
        crypt.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,encoded.copyOfRange(0,12)))
        crypt.updateAAD(provider.id.toString().toByteArray())
        val decoded=Json.decodeFromString<GoogleRoster>(crypt.doFinal(encoded,12,encoded.size-12).decodeToString())
        // Only a verified login or explicit removal can change membership, never a draft field.
        if (current == null && decoded.current == null) {
            // v1091: all paused is a valid encrypted list, not logout or corrupt data.
            check(decoded.rows.all { it.cookie.isNotBlank() && !it.enabled })
            return decoded
        }
        check(current!=null && decoded.current==current.id) { "账号列表和当前登录不同步" }
        return decoded.copy(rows=decoded.rows.map { row ->
            if (row.id==current.id) row.copy(cookie=current.cookie,agent=current.agent) else row
        })
    }
    fun apply(provider:GeminiWeb, roster:GoogleRoster):GeminiWeb {
        val active=roster.selected()
        check(roster.rows.all { it.cookie.isNotBlank() && webVideoRoute(provider.copy(cookie=it.cookie))==it.id })
        val archive=roster.copy(rows=roster.rows.map { if(it.id==active?.id) it.copy(cookie="",agent="") else it })
        val crypt=cipher();crypt.init(Cipher.ENCRYPT_MODE,key())
        crypt.updateAAD(provider.id.toString().toByteArray())
        val bytes=Json.encodeToString(GoogleRoster.serializer(),archive).encodeToByteArray()
        val sealed=Base64.getEncoder().encodeToString(crypt.iv + crypt.doFinal(bytes))
        return provider.copy(cookie=active?.cookie.orEmpty(),userAgent=active?.agent.orEmpty(),localLogins=sealed)
    }
}

internal fun webLoginSnapshot(p: GeminiWeb) = webFingerprint(
    listOf(p.id.toString(),p.cookie,p.userAgent,p.localLogins).joinToString("") { "${it.length}:$it" }.toByteArray())

internal fun GeminiWeb.sameBook(other:GeminiWeb) = id==other.id && localLogins==other.localLogins &&
    cookie==other.cookie && userAgent==other.userAgent

internal class WebAccounts(private val store:SettingsStore, private val codec:WebBookCodec = WebBookCodec()) {
    private val mutex=Mutex()
    suspend fun read(p:GeminiWeb) = withContext(Dispatchers.IO) { codec.read(p) }
    // v1090: serialize edits, not the network. Compare selection generations, not the randomly
    // encrypted bytes: a concurrent refresh or rename must not cancel an actual quota response.
    // v1091: old single-login requests have no archive to distinguish them from an
    // independent model override. Remember only provider IDs for this process's in-flight
    // requests. A deleted managed login must not become a standalone login on retry.
    private val managedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<kotlin.uuid.Uuid>()
    private fun stored(p: GeminiWeb): GeminiWeb? {
        val current = store.settingsFlow.value.providers.firstOrNull { it.id == p.id } as? GeminiWeb
        if (current != null) managedIds.add(current.id)
        return current
    }
    private fun requireStandalone(p: GeminiWeb) {
        check(p.localLogins.isEmpty() && !managedIds.contains(p.id)) { "原供应商不存在" }
    }
    private fun latest(p:GeminiWeb):GeminiWeb = checkNotNull(stored(p)) { "原供应商已改变" }

    private suspend fun mutate(p:GeminiWeb, fn:(GoogleRoster,GoogleRoster)->GoogleRoster):GeminiWeb = withContext(Dispatchers.IO) {
        mutex.withLock {
            val live=latest(p)
            val expected=codec.read(p)
            val before=if(live.sameBook(p)) expected else codec.read(live)
            val after=fn(expected,before)
            if (before==after) return@withLock live
            val candidate=codec.apply(live,after)
            persist(live,candidate)
            candidate
        }
    }
    private suspend fun persist(expected:GeminiWeb,candidate:GeminiWeb) {
        currentCoroutineContext().ensureActive()
        store.update { latest ->
            val live=latest.providers.firstOrNull {it.id==expected.id} as? GeminiWeb
            check(live!=null && live.sameBook(expected)) {"账号已改变，请重试"}
            latest.copy(providers=latest.providers.map {
                if (it.id!=expected.id) it else live.copy(cookie=candidate.cookie,userAgent=candidate.userAgent,localLogins=candidate.localLogins)
            })
        }
    }
    suspend fun edit(p:GeminiWeb, change:(GoogleRoster)->GoogleRoster):GeminiWeb = mutate(p) { expected,live ->
        check(expected.stamp()==live.stamp() && live.selected()?.instance==expected.selected()?.instance &&
            live.selected()?.cookie==p.cookie.takeIf {it.isNotBlank()} &&
            (live.selected()==null || live.selected()?.agent==p.userAgent)) { "账号已改变，请重试" }
        change(live)
    }

    suspend fun restartLocalList(p:GeminiWeb) = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(p.localLogins.isNotEmpty() && runCatching{codec.read(p)}.isFailure)
            val single=if(p.cookie.isBlank()) GoogleRoster() else GoogleRoster().add(p.webSeat("账号 1"))
            val recovery=codec.apply(p,single)
            check(codec.read(recovery)==single)
            persist(p,recovery)
        }
    }

    // Refresh at every physical attempt. A tool-bearing reply or an explicit video remains on
    // its original login; unrelated replies follow the latest choice, never a retired cookie.
    fun managed(p:GeminiWeb):Boolean = stored(p) != null
    private suspend fun checkActive(p: GeminiWeb) {
        if (p.cookie.isBlank() && p.localLogins.isNotEmpty() && read(p).rows.isNotEmpty()) {
            error("Gemini 网页版账号均已停用，请在供应商中开启一个账号")
        }
    }

    // v1091: a previously opened model list / connection test can hold a stale login draft.
    // Never silently redirect a probe to a different login. Manual account management is separate.
    suspend fun checkAccess(p: GeminiWeb) {
        val live = stored(p)
        if (live == null) {
            requireStandalone(p)
            return // independent model override
        }
        if (p.sameBook(live)) { checkActive(live); return }
        val id = webVideoRoute(p)
        val saved = read(live).rows.firstOrNull { it.id == id }
        // A newly typed test login carries the unmodified current archive. An older form
        // must prove membership and instance, even if its old cookie was later re-added.
        if (p.connectionProbe && p.localLogins == live.localLogins) {
            check(saved?.enabled != false) { "此 Gemini 网页版账号已停用" }
            return
        }
        val original = read(p).selected()
        check(saved != null && saved.enabled && original?.instance == saved.instance &&
            saved.cookie == p.cookie && saved.agent == p.userAgent) { "此账号已停用或登录已改变，请重新选择" }
    }

    suspend fun route(p:GeminiWeb,bound:Boolean):GeminiWeb {
        val actual=stored(p)
        if (actual==null) {
            requireStandalone(p)
            return p // standalone model override
        }
        checkActive(actual)
        if (actual.sameBook(p)) return p
        if (!bound) return p.copy(cookie=actual.cookie,userAgent=actual.userAgent,localLogins=actual.localLogins)
        val old=read(p).selected() ?: error("原登录不可用")
        val entry=read(actual).rows.firstOrNull { it.id==old.id && it.instance==old.instance }
            ?: error("原账号已移除，未将已执行的工具或附件转给其他账号")
        check(entry.enabled) { "原账号已停用，未将工具或附件转给其他账号" }
        return p.copy(cookie=entry.cookie,userAgent=entry.agent)
    }
    suspend fun verified(p:GeminiWeb, login:GeminiWeb, switching:Boolean=false, email:String?=null):GeminiWeb {
        check(p.id==login.id)
        return edit(p) { book ->
            val incoming=login.webSeat(book.title())
            if(!switching && book.current!=null && book.current!=incoming.id) error("浏览器登录的不是当前账号，请使用重新登录或添加账号")
            val old=book.rows.firstOrNull { it.id==incoming.id }
            check(old?.enabled != false) { "此账号已停用，请先打开该账号的开关" }
            val updated = if (old==null) book.add(incoming).select(incoming.id)
            else book.copy(rows=book.rows.map {
                if(it.id==old.id) old.copy(cookie=incoming.cookie,agent=incoming.agent) else it
            }).select(old.id)
            updated.identify(incoming.id, email)
        }
    }
    private suspend fun updateCard(p: GeminiWeb, row: GoogleSeat, change: (GoogleRoster) -> GoogleRoster) {
        mutate(p) { _,live ->
            check(live.rows.any { it.id==row.id && it.instance==row.instance && it.cookie==row.cookie && it.agent==row.agent })
            change(live)
        }
    }
    suspend fun identify(p: GeminiWeb, id: String, service: GeminiWebProvider): Boolean {
        val row = read(p).rows.first { it.id == id }
        val email = service.verifyLoginHome(p.copy(cookie=row.cookie,userAgent=row.agent,localLogins="")) ?: return false
        updateCard(p, row) { it.identify(id, email) }
        return true
    }
    suspend fun refresh(p:GeminiWeb,id:String,service:GeminiWebProvider) {
        val row=read(p).rows.first { it.id==id }
        var email: String? = null
        val snapshot=service.readWebUsage(p.copy(cookie=row.cookie,userAgent=row.agent,localLogins="")) { email = it }
        updateCard(p, row) { it.usage(id,snapshot).identify(id,email) }
    }
    suspend fun exhausted(p:GeminiWeb):GeminiWeb? {
        if(p.localLogins.isEmpty()) return null
        var moved=false
        val next=mutate(p) { expected,live ->
            if(expected.selected()?.instance!=live.selected()?.instance || expected.stamp()!=live.stamp() ||
                p.cookie!=live.selected()?.cookie || p.userAgent!=live.selected()?.agent) live
            else live.exhausted(expected.stamp()).also { moved=it.current!=live.current }
        }
        return if(moved) next else null
    }
}
