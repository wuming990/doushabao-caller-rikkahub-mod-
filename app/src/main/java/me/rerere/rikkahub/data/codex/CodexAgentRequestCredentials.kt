package me.rerere.rikkahub.data.codex

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.CodexRequestCredentialSource
import me.rerere.ai.provider.CodexAgentAccountPin
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting

/** Local row + provider account distinguish two signed-in people in the same workspace. No raw
 * identity, token, email, message or parent/child content goes into the agent event or HTTP body. */
internal fun CodexAccount.agentAffinityFingerprint(): String {
    val raw = "codex-agent-v1:${id.length}:$id:${chatgptAccountId.length}:$chatgptAccountId"
    return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

internal class CodexAgentRequestCredentials(private val repository: CodexAccountRepository,
        private val pin: CodexAgentAccountPin, private val appScope: CoroutineScope,
        private val cacheAttempt: me.rerere.rikkahub.data.ai.account.CacheAttempt? = null,
) : CodexRequestCredentialSource {
    private data class Receipt(val issued: CodexAccountRepository.IssuedAgentLogin, val code: Int, val usage: CodexUsageSnapshot?, val retried: Boolean, val stamp: Long)
    @Volatile private var issued: CodexAccountRepository.IssuedAgentLogin? = null
    override val ownerKey get() = checkNotNull(issued).account.agentAffinityFingerprint()
    override val turnStateOwnerKey get() = checkNotNull(issued).let { "${it.account.agentAffinityFingerprint()}#${it.lifetime.id}" }
    override fun isTurnStateOwnerActive(): Boolean = issued?.lifetime?.active == true
    override fun onTurnStateOwnerRetired(onRetired: () -> Unit): () -> Unit =
        issued?.lifetime?.registerOnRetire(onRetired) ?: run {
            onRetired()
            val noop: () -> Unit = {}
            noop
        }
    private var challenge: Receipt? = null
    @Volatile private var responseUsage: CodexUsageSnapshot? = null
    @Volatile private var rejectedAfterRefresh = false
    @Volatile private var submitted = false
    internal fun submittedGeneration() { submitted = true }

    // v1080: settle only the account actually acquired for this model attempt. This is
    // separate from recording the first response headers, which can precede a broken stream.
    internal fun settleGeneration(failed: Boolean) {
        if (!submitted) return
        val attempt = cacheAttempt ?: return
        val login = issued ?: return
        // A response can outlive its quota window. Decide when the stream actually fails.
        val check = failed && !rejectedAfterRefresh && !responseUsage.sufficientForFailure()
        val probe = repository.cacheRecovery.finish(attempt, failed, check) ?: return
        repository.probeCachedUsage(probe, login, appScope)
    }
    @Volatile private var retried = false
    internal val refreshedForChallenge: Boolean get() = retried
    private var closed = false

    override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?): OAuthCredential = withContext(Dispatchers.IO) {
        val login = when {
            rejectedAccessToken != null -> repository.refreshAgentCredential(
                checkNotNull(issued), rejectedAccessToken, catalog = cacheAttempt?.preview == true,
            )
            cacheAttempt != null -> repository.acquireCachedLogin(cacheAttempt)
            else -> repository.acquireAgentAccount(pin)
        }
        val account = login.account
        synchronized(this@CodexAgentRequestCredentials) {
            issued = login
            if (rejectedAccessToken != null && account.accessToken != rejectedAccessToken) {
                retried=true; challenge=null; responseUsage=null; rejectedAfterRefresh=false
            }
        }
        OAuthCredential(accessToken = account.accessToken, refreshToken = account.refreshToken,
            expiresAt = account.expiresAt, accountId = account.chatgptAccountId, email = account.email)
    }

    fun observe(actualTicket: String?, actualAccount: String?, code: Int, usage: CodexUsageSnapshot?, headerOrder: Long?, finalResponse: Boolean = false) {
        if (usage == null && code != 401 && code != 429) return
        val ready = synchronized(this) {
            val login = issued ?: return
            val account = login.account
            if (actualTicket != account.accessToken || actualAccount != account.chatgptAccountId) return
            // v1080: persist the same observation we use for failure classification. A queued
            // receipt must not borrow a newer quota window's deadline when it finally writes.
            val observed = if (cacheAttempt != null && usage != null) {
                val live = repository.accounts.value.singleOrNull {
                    it.id == account.id && it.chatgptAccountId == account.chatgptAccountId &&
                        it.accessToken == account.accessToken
                }
                usage.withObservedDeadlines(live?.usage ?: account.usage).also { responseUsage = it }
            } else usage
            if (cacheAttempt != null && code == 401 && retried) rejectedAfterRefresh = true
            // Observe only this real scoped model call. This bit is not a durable hard failure:
            // it matters if an already-authorized exchange subsequently verifies the same access.
            // Set it before any delayed quota writes or cancellation of the waiting child.
            if (code == 401) login.observed.generation401 = true
            val value = Receipt(login, code, observed, retried, headerOrder ?: repository.nextObservation())
            if (code==401 && !retried && !closed && !finalResponse) {
                // Account-wide quota is already known. Do not defer it behind this ticket's challenge.
                challenge=value.copy(usage=null)
                value.takeIf { it.usage!=null }?.copy(code=200)
            } else value
        }
        ready?.let(::enqueue)
    }

    override suspend fun finish() {
        synchronized(this) { closed=true; challenge.also { challenge=null } }?.let(::enqueue)
    }

    private fun enqueue(receipt: Receipt) = repository.queueAgentReceipt(appScope) { saveBestEffort(receipt) }

    private suspend fun saveBestEffort(value: Receipt) {
        try { repository.recordAgentAccountResult(pin, value.issued, value.code, value.usage, value.retried, value.stamp, cacheMode = cacheAttempt != null) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { android.util.Log.w("CodexAgent", "Local quota receipt could not be saved") }
    }
}

/** Headers can report only one window. An older observation in the same window cannot give
 * spent quota back, and a response for a window that ended cannot replace a newer window. */
internal fun mergeCodexAgentUsage(old: CodexUsageSnapshot?, fresh: CodexUsageSnapshot?): CodexUsageSnapshot? {
    if (fresh == null || old == null) return fresh ?: old
    val now=System.currentTimeMillis()/1000
    fun merge(a: CodexUsageWindow?, b: CodexUsageWindow?, timeA:Long, timeB:Long):Pair<CodexUsageWindow?,Long?> {
        if(a==null || b==null) return if(b!=null) b to timeB else a to timeA.takeIf {a!=null}
        val ae=a.resetsAt;val be=b.resetsAt
        if(ae!=null && be!=null && ae!=be) return if(ae>be) a to timeA else b to timeB
        if(ae!=null && be==null && ae<=now && timeB/1000>=ae) return b to timeB
        if(be!=null && ae==null && be<=now && timeA/1000>=be) return a to timeA
        // Unanchored overlapping responses carry no proof that a window reset. Never reopen a
        // known full window from an unanchored lower estimate; a real reset/status refresh can.
        val useNew=b.usedPercent>a.usedPercent || (b.usedPercent==a.usedPercent && timeB>=timeA)
        val chosen=if(useNew) b else a
        return chosen.copy(resetsAt=be?:ae,windowMinutes=chosen.windowMinutes?:b.windowMinutes?:a.windowMinutes) to (if(useNew) timeB else timeA)
    }
    val (primary,ptime)=merge(old.primary,fresh.primary,old.primaryObservedAt?:old.updatedAt,fresh.primaryObservedAt?:fresh.updatedAt)
    val (secondary,stime)=merge(old.secondary,fresh.secondary,old.secondaryObservedAt?:old.updatedAt,fresh.secondaryObservedAt?:fresh.updatedAt)
    return fresh.copy(primary=primary,secondary=secondary,primaryObservedAt=ptime,secondaryObservedAt=stime,updatedAt=maxOf(old.updatedAt,fresh.updatedAt))
}
