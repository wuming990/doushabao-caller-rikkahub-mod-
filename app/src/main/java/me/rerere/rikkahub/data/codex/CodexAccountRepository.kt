package me.rerere.rikkahub.data.codex

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import me.rerere.rikkahub.data.ai.account.AccountCacheRoute
import me.rerere.rikkahub.data.ai.account.CacheAttempt
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

class CodexAccountRepository internal constructor(
    private val store: CodexAccountPersistence,
    private val client: OkHttpClient,
    private val json: Json,
    internal val cacheRoute: AccountCacheRoute = AccountCacheRoute(),
) {
    private val mutex = Mutex()
    internal val cacheRecovery = CodexCacheRecovery(cacheRoute)
    // v1052: imports serialize with each other, never across the shared account pool network wait.
    private val jsonImportMutex = Mutex()
    // v1053: only competing redemptions of the SAME local identity are mutually exclusive.
    private val resetInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val resetClient by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build() }
    private val pendingJsonImports = mutableMapOf<String, PendingJsonImport>()
    // The winner is chosen only AFTER the remote response is verified and immediately before
    // local settlement. A cancelled import never protects a network wait; if the local write
    // already won, its UI finally must see that write's real outcome (including disk failure).
    private class JoinedImport(private val caller: kotlinx.coroutines.Job?, private val signal: AtomicBoolean?) {
        private enum class Phase { WAITING, WRITING, CANCELLED, FINISHED }
        private var phase=Phase.WAITING
        private val settled=CompletableDeferred<Unit>()
        @Synchronized fun beginWrite():Boolean {
            if (phase!=Phase.WAITING || caller?.isActive!=true) return false
            phase=Phase.WRITING
            return true
        }
        @Synchronized fun finishWrite(saved:Boolean) {
            if (phase!=Phase.WRITING) return
            if (saved) signal?.set(true)
            phase=Phase.FINISHED
            settled.complete(Unit)
        }
        suspend fun cancelOrWaitForLocalWrite() {
            val writing=synchronized(this) {
                if (phase==Phase.WAITING) phase=Phase.CANCELLED
                phase==Phase.WRITING
            }
            if (writing) withContext(NonCancellable) { settled.await() }
        }
    }
    private class AgentExchange(val account: CodexAccount, @Volatile var accessWasRejected: Boolean) {
        val finished = CompletableDeferred<JsonImportOutcome>()
        var verifiedImportIdentity = false // only a server-issued response matching the bound row qualifies
        // Set and consumed under the repository mutex; a cancelled waiter cannot certify a login.
        var explicitImportWaiter: JoinedImport? = null
        @Volatile var retired = false
            private set
        @Volatile var cancelledBeforeSend = false
            private set
        lateinit var call: okhttp3.Call
        private var sending = false
        private val interest = java.util.IdentityHashMap<kotlinx.coroutines.Job,Int>()
        @Synchronized fun add(job:kotlinx.coroutines.Job?) { if(job!=null) interest[job]=(interest[job]?:0)+1 }
        @Synchronized fun drop(job:kotlinx.coroutines.Job?) {
            if(job!=null) (interest[job]?:0).let { if(it<=1) interest.remove(job) else interest[job]=it-1 }
            if(!sending && interest.keys.none { it.isActive }) cancelQueued()
        }
        @Synchronized fun retire() { retired=true; if(!sending) cancelQueued() }
        @Synchronized fun beforePhysicalSend(): Boolean {
            if(retired || cancelledBeforeSend || interest.keys.none { it.isActive }) { cancelQueued(); return false }
            sending=true;return true
        }
        private fun cancelQueued(){ cancelledBeforeSend=true;call.cancel() }
        suspend fun await(job:kotlinx.coroutines.Job?, alreadyAdded:Boolean=false): JsonImportOutcome {
            if(!alreadyAdded) add(job)
            try {return finished.await()} finally {drop(job)}
        }
    }
    private val agentExchanges = mutableMapOf<String, AgentExchange>()
    // Refresh has its own physical transport budget; long generations must not occupy its queue.
    private val agentExchangeClient by lazy { client.newBuilder().dispatcher(okhttp3.Dispatcher())
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request=chain.request();val lease=request.tag(AgentExchange::class.java)
            if (lease != null && !lease.beforePhysicalSend()) throw IOException("Codex refresh cancelled before sending")
            chain.proceed(request)
        }.callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build() }

    private var state = store.read().let { stored ->
        stored.copy(
            accounts = stored.accounts.map { account ->
                if (
                    account.tokenStatus != CodexTokenStatus.INVALID &&
                    account.expiresAt <= System.currentTimeMillis()
                ) {
                    account.copy(tokenStatus = CodexTokenStatus.EXPIRED)
                } else {
                    account
                }
            }
        )
    }
    private val _accounts = MutableStateFlow(state.accounts)
    val accounts: StateFlow<List<CodexAccount>> = _accounts.asStateFlow()

    suspend fun saveLogin(tokenJson: String): CodexAccount = mutex.withLock {
        val token = json.parseToJsonElement(tokenJson).jsonObject
        val identity = parseCodexIdentity(
            idToken = token["id_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing ID token"),
            json = json,
        )
        val now = System.currentTimeMillis()
        val existing = state.accounts.firstOrNull {
            it.chatgptAccountId == identity.accountId &&
                if (it.userId.isNotBlank() && identity.userId.isNotBlank()) {
                    it.userId == identity.userId
                } else {
                    it.email == identity.email
                }
        }
        val account = bindModelAccessEvidence(existing, CodexAccount(
            id = existing?.id ?: "${identity.userId.ifBlank { identity.email }}:${identity.accountId}",
            userId = identity.userId,
            name = identity.name,
            email = identity.email,
            chatgptAccountId = identity.accountId,
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: existing?.refreshToken
                ?: error("Missing refresh token"),
            expiresAt = now + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            enabled = existing?.enabled ?: true,
            tokenStatus = CodexTokenStatus.AVAILABLE,
            usage = existing?.usage,
        ), retire = false)
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == account.id } + account
            ),
            beforePublish = { cacheRoute.loginReplaced(account.id) },
        )
        // Record the successful login only after durable save, not an attempted login. A slow
        // import may settle a rotated refresh token but cannot replace this newer interactive login.
        pendingJsonImports.values.forEach { it.newerLogins += account.id }
        account
    }

    // v1052: JSON is an additional entry into the same account pool, not another provider or login system.
    // Only the refresh credential is imported; identity and replacement tokens come from OpenAI.
    internal suspend fun importJsonAccounts(
        input: String,
        commitSignal: AtomicBoolean? = null,
        onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
    ): CodexJsonImportReport = withContext(Dispatchers.IO) {
        runCodexJsonImport(
            input = input,
            json = json,
            importOne = { refreshToken ->
                jsonImportMutex.withLock importLock@{
                    var cancelledFlight:AgentExchange?=null
                    var pending:PendingJsonImport
                    val join=JoinedImport(currentCoroutineContext()[kotlinx.coroutines.Job], commitSignal)
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val (owned, rotating)=mutex.withLock {
                            val prior=cancelledFlight
                            if(prior!=null && (prior.retired || state.accounts.none { it.id==prior.account.id && it.refreshToken==refreshToken &&
                                    it.agentAffinityFingerprint()==prior.account.agentAffinityFingerprint() }))
                                throw CodexJsonImportException(CodexJsonImportError.ACCOUNT_CHANGED)
                            val flight=agentExchanges[refreshToken]
                            if (flight == null) {
                                val owner = prior?.account ?: state.accounts.singleOrNull { it.refreshToken == refreshToken }
                                PendingJsonImport(owner).also { pendingJsonImports[refreshToken] = it } to null
                            } else {
                                flight.explicitImportWaiter = join
                                null to flight
                            }
                        }
                        if(rotating==null){pending=checkNotNull(owned);break}
                        // The identical refresh token was already submitted. Consume its verified local
                        // result instead of spending a one-time refresh credential twice.
                        val result=try { rotating.await(currentCoroutineContext()[kotlinx.coroutines.Job]) }
                            catch (e: CancellationException) { join.cancelOrWaitForLocalWrite(); throw e }
                        when (result) {
                            is JsonImportOutcome.Saved -> return@importLock mutex.withLock {
                                if (!rotating.verifiedImportIdentity) throw CodexJsonImportException(CodexJsonImportError.IDENTITY_FAILED)
                                val saved = state.accounts.singleOrNull { it.id == result.accountId &&
                                    it.agentAffinityFingerprint() == rotating.account.agentAffinityFingerprint() }
                                    ?: throw CodexJsonImportException(CodexJsonImportError.ACCOUNT_CHANGED)
                                saved.email.ifBlank { saved.name }
                            }
                            is JsonImportOutcome.Failed -> throw CodexJsonImportException(result.kind,result.httpStatus)
                            // This is the only safe takeover case: the cancelled exchange never sent
                            // the credential. A separate still-authorized import can now reserve it.
                            JsonImportOutcome.NotStarted -> {cancelledFlight=rotating;continue}
                        }
                    }
                    var outcome: JsonImportOutcome = JsonImportOutcome.NotStarted
                    try {
                        currentCoroutineContext().ensureActive()
                        // v1052: a sent refresh can rotate RT. Finish THIS verification+commit, then honor stop.
                        // Do not protect waiting for jsonImportMutex or any later account in the batch.
                        withContext(NonCancellable) {
                            outcome = JsonImportOutcome.Failed(CodexJsonImportError.UNKNOWN, uncertain = true)
                            try {
                                val verified = exchangeCodexJsonRefreshToken(refreshToken, client, json)
                                mutex.withLock {
                                    val identity = verified.identity
                                    val wasDeleted = pending.deletedAccounts.any { old ->
                                        old.accountId == identity.accountId &&
                                            if (old.userId.isNotBlank() && identity.userId.isNotBlank()) {
                                                old.userId == identity.userId
                                            } else {
                                                old.email.isNotBlank() && identity.email.isNotBlank() &&
                                                    old.email.equals(identity.email, ignoreCase = true)
                                            }
                                    }
                                    if (wasDeleted) throw CodexJsonImportException(CodexJsonImportError.ACCOUNT_CHANGED)
                                    val bound = pending.boundAccount
                                    val live = findCodexJsonImportedAccount(state.accounts, identity)
                                    if (bound != null && (live == null || live.id != bound.id ||
                                                live.refreshToken != refreshToken || live.agentAffinityFingerprint() != bound.agentAffinityFingerprint()))
                                        throw CodexJsonImportException(CodexJsonImportError.ACCOUNT_CHANGED)
                                    val proposed = if (live != null && (live.id in pending.newerLogins ||
                                                bound != null && live.accessToken != bound.accessToken)) {
                                        if (live.refreshToken != refreshToken) throw CodexJsonImportException(CodexJsonImportError.ACCOUNT_CHANGED)
                                        live.copy(refreshToken = verified.refreshToken)
                                    } else mergeCodexJsonImportedAccount(state.accounts, verified)
                                    // Verified import keeps the ordinary pool's original success
                                    // semantics. Child eligibility is independent of that status.
                                    val account = bindModelAccessEvidence(live, proposed, retire=false,
                                        verifiedAccess = verified.accessToken)
                                    try {
                                        updateState(state.copy(accounts = state.accounts.filterNot { it.id == account.id } + account)) {
                                            if (live == null || live.accessToken != account.accessToken) cacheRoute.loginReplaced(account.id)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        throw CodexJsonImportException(CodexJsonImportError.STORAGE_FAILED)
                                    }
                                    outcome = JsonImportOutcome.Saved(account.id, installedAccess = live == null || live.accessToken != account.accessToken)
                                    commitSignal?.set(true)
                                    account.email.ifBlank { account.name }
                                }
                            } catch (e: CodexJsonImportException) {
                                outcome = JsonImportOutcome.Failed(e.kind, e.httpStatus,
                                    uncertain = e.kind != CodexJsonImportError.ACCOUNT_CHANGED &&
                                        (e.kind != CodexJsonImportError.REFRESH_FAILED || e.httpStatus == null || e.httpStatus >= 500))
                                throw e
                            } catch (e: IOException) {
                                outcome = JsonImportOutcome.Failed(CodexJsonImportError.NETWORK_FAILED, uncertain = true)
                                throw e
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            mutex.withLock {
                                pendingJsonImports.remove(refreshToken)
                                pending.finished.complete(outcome)
                            }
                        }
                    }
                }
            },
            onProgress = onProgress,
        )
    }

    suspend fun acquireAccount(): CodexAccount = acquireOrdinaryLogin().account

    internal suspend fun acquireOrdinaryLogin(): IssuedAgentLogin = withCodexAccountStateLock { _ ->
        checkAgentReceiptFenceLocked()
        if (state.accounts.isEmpty()) error("No Codex account is signed in")
        val pending = mutableListOf<CodexImportPending>()
        repeat(state.accounts.size) {
            val index = selectCodexAccountIndex(
                accounts = state.accounts,
                startIndex = state.nextAccountIndex,
            ) ?: error("No available Codex account")
            val candidate = state.accounts[index]
            if (!candidate.isAvailable()) return@repeat
            updateState(state.copy(nextAccountIndex = (index + 1) % state.accounts.size))
            val fresh = try {
                ensureFreshLocked(candidate, ordinaryRoundRobin=true)
            } catch (e: CancellationException) {
                // v1009 审查位要求：这里不能吞取消 —— 用户点停止时要立刻停，
                // 不许被当成「这个号刷新失败，换下一个」继续跑。
                throw e
            } catch (e: CodexImportPending) {
                pending += e
                return@repeat
            } catch (_: Exception) {
                return@repeat
            }
            return@withCodexAccountStateLock issueChildLogin(fresh)
        }
        pending.firstOrNull()?.let { throw it }
        error("No available Codex account")
    }

    // v1062: share only the selected login, never an agent's request history, pin or retry budget.
    // Refresh settlement and the credential lifetime remain scoped to the actual issued login.
    internal suspend fun acquireCachedLogin(attempt: CacheAttempt): IssuedAgentLogin {
        // A failed preflight belongs to the login that started it, not to a replacement with the
        // same local id. The completion callback runs outside the lock; reconcile on re-entry.
        // An account copy with new quota or a display name is still the same login. Track the
        // physical exchange, not the row of a later caller that only joined that exchange.
        val failed = mutableListOf<CodexAccount>()
        var refreshing: CodexAccount? = null
        fun CodexAccount.sameLogin(other: CodexAccount): Boolean =
            id == other.id && chatgptAccountId == other.chatgptAccountId &&
                accessToken == other.accessToken && refreshToken == other.refreshToken
        var refreshFailed = false
        return withCodexAccountStateLock(onFailedAgent = { refreshFailed = true }) { settled ->
            checkAgentReceiptFenceLocked()
            if (refreshFailed) {
                val old = checkNotNull(refreshing)
                failed += old
                if (state.accounts.any { it.sameLogin(old) }) attempt.failed()
                refreshFailed = false
            }
            if (state.accounts.isEmpty()) error("No Codex account is signed in")
            val ids = state.accounts.map { it.id }
            val now = System.currentTimeMillis()
            var failure: Exception? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                val index = attempt.prepareLive(ids) { i ->
                    val row = state.accounts[i]
                    failed.none { row.sameLogin(it) } && !row.modelAccessRejected && row.isAvailable(now)
                } ?: break
                val row = state.accounts[index]
                val fresh = try {
                    // Never spend one failed refresh twice in this acquisition. A newer valid
                    // access for the same account may still be used up to its real expiry.
                    val spent = failed.any { it.refreshToken == row.refreshToken }
                    if (spent && (row.expiresAt <= now || row.accessToken.isBlank())) {
                        failed += row
                        continue
                    }
                    if ((spent || settled == row.id) && row.expiresAt > now && row.accessToken.isNotBlank()) row
                    else ensureFreshLocked(row, protectIssuedExchange = true)
                } catch (stop: CancellationException) {
                    throw stop
                } catch (pending: CodexImportPending) {
                    // This includes the same-account refresh we just launched. Await it outside the lock.
                    refreshing = pending.exchange?.account ?: row
                    throw pending
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    failed += row
                    attempt.failed()
                    failure = e
                    continue
                }
                currentCoroutineContext().ensureActive()
                checkAgentReceiptFenceLocked()
                return@withCodexAccountStateLock issueChildLogin(fresh).also { attempt.acquired() }
            }
            throw failure ?: IllegalStateException("No available Codex account")
        }
    }

    /** v1058: only calls made by an actual Codex subagent enter here. A preferred hit does not
     * advance the normal round-robin cursor. Revalidate against the live pool on every request. */
    internal suspend fun acquireAgentAccount(pin: me.rerere.ai.provider.CodexAgentAccountPin): IssuedAgentLogin {
        // Wait on already OBSERVED receipts only at the next selection, never on reply delivery.
        val failed = mutableSetOf<String>()
        return withCodexAccountStateLock(onFailedAgent = { failed.add(it) }) { settled ->
            if (state.accounts.isEmpty()) error("No Codex account is signed in")
            val saved = pin.read()
            checkAgentReceiptFenceLocked()
            val parked = saved?.takeIf { it.startsWith("!") }?.drop(1)
            // An unqualified denial remains a reason to avoid that login until BOTH windows have
            // newer committed observations. After process restart, only new status reads count.
            val preferred = if (parked != null && bothWindowsNewer(parked, lastUnqualifiedDenial[parked] ?: 0L)) parked else saved
            val avoided = parked.takeUnless { it == preferred }
            val ring = state.accounts.indices.map { (state.nextAccountIndex + it).mod(state.accounts.size) }
            val eligible = ring.filter { state.accounts[it].let { row -> row.id !in failed && !row.modelAccessRejected && row.isAvailable() } }
            val order = eligible.sortedBy { index ->
                val owner = state.accounts[index].agentAffinityFingerprint()
                when { owner == preferred -> 0; owner == avoided -> 2; else -> 1 }
            }
            var waiting: CodexImportPending? = null
            for (index in order) {
                val account = state.accounts[index]
                // Consume the exact result of the one just-completed refresh at this selection.
                // A ticket with less than the 30-second speculative margin is still valid now.
                val fresh = try { if(settled==account.id) {
                    if(account.expiresAt<=System.currentTimeMillis() || account.accessToken.isBlank()) { failed.add(account.id);continue }
                    account
                } else ensureFreshLocked(account, protectIssuedExchange = true) }
                    catch (e: CancellationException) { throw e }
                    catch (e: CodexImportPending) { if(e.submittedHere) throw e; waiting = e; continue }
                    catch (_: Exception) { currentCoroutineContext().ensureActive(); continue }
                currentCoroutineContext().ensureActive()
                checkAgentReceiptFenceLocked()
                val owner = fresh.agentAffinityFingerprint()
                if (owner != preferred) updateState(state.copy(nextAccountIndex = (index + 1) % state.accounts.size))
                if (owner != saved) pin.write(owner)
                return@withCodexAccountStateLock issueChildLogin(fresh)
            }
            waiting?.let { throw it }
            error("No available Codex account")
        }
    }

    private class AgentReceiptFence(val job:kotlinx.coroutines.Job):Exception()
    private fun checkAgentReceiptFenceLocked() {
        synchronized(agentReceiptOrder) { lastAgentReceipt?.takeUnless { it.isCompleted } }?.let { throw AgentReceiptFence(it) }
    }
    private val observationOrder=java.util.concurrent.atomic.AtomicLong()
    private val authoritativeWindows=mutableMapOf<String,Pair<Long,Long>>()
    // The status screen keeps its existing INVALID display/routing. Only an already-issued
    // child may distinguish an access-only probe rejection from definitive credential failure.
    private val probeOnlyInvalid = mutableSetOf<String>()
    private val lastUnqualifiedDenial = mutableMapOf<String, Long>()
    private fun bothWindowsNewer(owner: String, stamp: Long): Boolean =
        authoritativeWindows[owner]?.let { minOf(it.first, it.second) > stamp } == true
    internal fun nextObservation():Long=observationOrder.incrementAndGet()
    private val agentReceiptOrder = Any()
    private var lastAgentReceipt: kotlinx.coroutines.Job? = null
    internal fun queueAgentReceipt(scope: kotlinx.coroutines.CoroutineScope, save: suspend () -> Unit) {
        val job = synchronized(agentReceiptOrder) {
            val before = lastAgentReceipt
            scope.launch(Dispatchers.IO, start=kotlinx.coroutines.CoroutineStart.LAZY) { before?.join(); save() }
                .also { lastAgentReceipt=it }
        }
        job.invokeOnCompletion { synchronized(agentReceiptOrder) { if(lastAgentReceipt===job) lastAgentReceipt=null } }
        job.start()
    }

    // No persistent identity or limits are added. Deleting the row severs any waiting handshake,
    // including when an interactive login recreates exactly the same id before the waiter wakes.
    internal class ObservedAccess { @Volatile var generation401: Boolean = false }
    internal class LoginLifetime(val id: Long) {
        @Volatile var active: Boolean = true
        private val retireHooks = mutableSetOf<() -> Unit>()
        fun registerOnRetire(hook: () -> Unit): () -> Unit {
            val fireNow = synchronized(this) {
                if (!active) true else {
                    retireHooks += hook
                    false
                }
            }
            if (fireNow) {
                runCatching { hook() }
                return {}
            }
            return { synchronized(this) { retireHooks -= hook } }
        }
        fun retire() {
            val hooks = synchronized(this) {
                if (!active) return
                active = false
                retireHooks.toList().also { retireHooks.clear() }
            }
            hooks.forEach { runCatching { it() } }
        }
    }
    internal class IssuedAgentLogin(val account: CodexAccount, val lifetime: LoginLifetime, val observed: ObservedAccess)
    private val nextLifetimeId = java.util.concurrent.atomic.AtomicLong()
    private val loginLifetimes = mutableMapOf<String, LoginLifetime>()
    // One bit for the currently installed access on that row. A late callback can set only
    // the old object captured when its request was issued. No ticket text is stored here.
    private val observedAccess = mutableMapOf<String, ObservedAccess>()
    private fun issueChildLogin(account: CodexAccount) = IssuedAgentLogin(account,
        loginLifetimes.getOrPut(account.id) { LoginLifetime(nextLifetimeId.incrementAndGet()) },
        observedAccess.getOrPut(account.id) { ObservedAccess() })

    // The ordinary provider must not inherit a child-only preference or refusal. Re-resolve
    // exactly this row under the lock even after waiting on another refresh. Never advance it.
    internal suspend fun refreshOrdinaryLogin(first: IssuedAgentLogin, rejected: String): IssuedAgentLogin =
        refreshSelectedLogin(first, rejected, catalog = false, ordinary = true)

    // v1093: look up the exact selected ticket, without advancing the pool or refreshing again.
    internal suspend fun transportLogin(ticket: String, workspace: String?): IssuedAgentLogin? = mutex.withLock {
        state.accounts.singleOrNull { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID &&
            it.accessToken == ticket && it.chatgptAccountId == workspace }?.let(::issueChildLogin)
    }

    /** Resolve this physical request's rejected ACCESS credential, not the outcome of some other
     * operation. A successful import may have changed only RT, and a superseded import may fail
     * while the actual account already has a perfectly valid new AT. Never replay a submitted RT. */
    internal suspend fun refreshAgentCredential(
        issued: IssuedAgentLogin, rejected: String, catalog: Boolean = false,
    ): IssuedAgentLogin = refreshSelectedLogin(issued, rejected, catalog, ordinary = false)

    // v1093: both paths must join a pending exchange, keep its spent-refresh fence and never
    // retry a successful short-lived duplicate ticket. Only child/cache-mode uses its hard marker.
    private suspend fun refreshSelectedLogin(
        issued: IssuedAgentLogin, rejected: String, catalog: Boolean, ordinary: Boolean,
    ): IssuedAgentLogin {
        // A directory denial is not proof that this login is barred from generating responses.
        val rejectedByModel = rejected.takeUnless { catalog }
        val owner = issued.account.agentAffinityFingerprint()
        val unusableAccess = mutableSetOf(rejected)
        val spentRefresh = mutableSetOf<String>()
        var generationRefreshSettled = false
        var observeOnly = false
        var lastFailure: JsonImportOutcome.Failed? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            var awaitingRefresh: String? = null
            try {
                return mutex.withLock {
                    // A finalized physical 401 may already be queued for local bookkeeping. Wait
                    // outside this lock so its durable account state participates in this choice.
                    checkAgentReceiptFenceLocked()
                    val current = state.accounts.singleOrNull { it.agentAffinityFingerprint() == owner && it.enabled }
                        ?: error("Codex account no longer available")
                    check(loginLifetimes[current.id] === issued.lifetime) { "Codex account changed during authentication" }
                    awaitingRefresh = current.refreshToken
                    check(!ordinary || current.userId == issued.account.userId) { "Codex login owner changed" }
                    val hard = if (ordinary) current.tokenStatus == CodexTokenStatus.INVALID else
                        current.modelAccessRejected || (current.tokenStatus == CodexTokenStatus.INVALID && current.id !in probeOnlyInvalid)
                    if (hard) {
                        observeOnly = true
                        unusableAccess += current.accessToken
                    }
                    if (observeOnly) {
                        // Once this request became a passive observer it cannot become a refresh
                        // owner, even after the observed operation returned a different RT.
                        val other = agentExchanges[current.refreshToken]?.takeIf { it.account.id == current.id }
                        if (other != null) throw CodexImportPending(other.finished, exchange=other)
                        pendingJsonImports[current.refreshToken]?.let { throw CodexImportPending(it.finished) }
                        if (hard) error("Codex account no longer available")
                    } else awaitChangingTicketLocked(current, rejectedByModel)
                    if (current.tokenStatus != CodexTokenStatus.INVALID && current.accessToken.isNotBlank() &&
                        current.accessToken !in unusableAccess && current.expiresAt > System.currentTimeMillis()) return@withLock issueChildLogin(current)
                    if (observeOnly || generationRefreshSettled || current.refreshToken in spentRefresh) {
                        lastFailure?.let { throw CodexJsonImportException(it.kind, it.httpStatus) }
                        error("No replacement for the rejected Codex access credential")
                    }
                    issueChildLogin(ensureFreshLocked(current, force=true, protectIssuedExchange=true, rejectedAccess=rejectedByModel))
                }
            } catch (fence: AgentReceiptFence) {
                fence.job.join()
            } catch (pending: CodexImportPending) {
                val flight=pending.exchange
                // If somebody was already replacing a rejected intermediate AT, do not reuse it
                // for a late 401 just because it is different from this request's original AT.
                val result = if (flight == null || observeOnly) pending.finished.await()
                    else flight.await(currentCoroutineContext()[kotlinx.coroutines.Job], pending.submittedHere)
                currentCoroutineContext().ensureActive()
                if (flight?.accessWasRejected == true) unusableAccess += flight.account.accessToken
                if (result != JsonImportOutcome.NotStarted) spentRefresh += checkNotNull(awaitingRefresh)
                lastFailure = result as? JsonImportOutcome.Failed
                // Limit only this exact physical refresh: an import/merge of RT alone is not an
                // authentication retry. An unrelated failed wait does not invalidate a newer login.
                if (flight != null && result is JsonImportOutcome.Saved && result.installedAccess) generationRefreshSettled = true
            }
        }
    }

    internal suspend fun recordAgentAccountResult(pin: me.rerere.ai.provider.CodexAgentAccountPin,
            issued: IssuedAgentLogin, status: Int, received: CodexUsageSnapshot?, renewed: Boolean, stamp:Long,
            cacheMode: Boolean = false) = mutex.withLock {
        val account = issued.account
        if (loginLifetimes[account.id] !== issued.lifetime) return@withLock
        val owner = account.agentAffinityFingerprint()
        val current = state.accounts.singleOrNull { it.id == account.id && it.agentAffinityFingerprint() == owner }
            ?: return@withLock
        // A late account-wide 429/limit remains valid after token refresh. A stale token-specific
        // 401 must never retire the replacement token or undo a later healthy binding.
        val sameTicket = current.accessToken == account.accessToken
        val fence=authoritativeWindows[owner] ?: (0L to 0L)
        val usage=received?.copy(primary=received.primary.takeIf{stamp>fence.first},secondary=received.secondary.takeIf{stamp>fence.second})
            ?.takeIf{it.primary!=null || it.secondary!=null}
        // A quantified full window already excludes the account through isAvailable() and can
        // recover on its own reset. Do not make that temporary quota into a permanent thread ban.
        // Classify at observed headers; saving may have been queued until AFTER this known reset.
        val identifiedFull = received != null && !current.copy(enabled=true, tokenStatus=CodexTokenStatus.AVAILABLE, usage=received).isAvailable(received.updatedAt)
        val definitive401 = status == 401 && renewed && sameTicket
        if (definitive401) {
            // The last HTTP retry has no further authenticator callback. Propagate its actual
            // rejection to an already-issued refresh for this same identity and access ticket.
            agentExchanges[current.refreshToken]?.takeIf { it.account.id == current.id && it.account.accessToken == account.accessToken }
                ?.accessWasRejected = true
        }
        val unqualified = status == 429 && !identifiedFull || status == 401 && sameTicket
        val avoid = unqualified && (definitive401 || !bothWindowsNewer(owner, stamp))
        if (avoid) lastUnqualifiedDenial[owner] = maxOf(stamp, lastUnqualifiedDenial[owner] ?: 0L)
        // The account's durable receipt and the child's soft preference live in different stores.
        // Failure of either must not withhold an otherwise writable update from the other one.
        var accountWriteFailure: Exception? = null
        try {
            if (usage != null || definitive401) replaceAccount(current.id) {
                it.copy(usage = if (cacheMode) mergeCodexCacheUsage(it.usage, usage) else mergeCodexAgentUsage(it.usage, usage),
                    tokenStatus = if (definitive401) CodexTokenStatus.INVALID else it.tokenStatus,
                    modelAccessRejected = definitive401 || it.modelAccessRejected)
            }
            if (definitive401) probeOnlyInvalid.remove(current.id)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { accountWriteFailure=e }
        if (avoid && pin.read() == owner) pin.write("!$owner")
        accountWriteFailure?.let { throw it }
    }

    suspend fun updateUsage(accountId: String, usage: CodexUsageSnapshot) = mutex.withLock {
        replaceAccount(accountId) { it.copy(usage = usage) }
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        replaceAccount(accountId) { it.copy(enabled = enabled) }
    }

    suspend fun markInvalid(accountId: String, expectedAccessToken: String? = null) =
        markInvalid(accountId, expectedAccessToken, fromModel = false)

    internal suspend fun markGenerationInvalid(accountId: String, expectedAccessToken: String) =
        markInvalid(accountId, expectedAccessToken, fromModel = true)

    private suspend fun markInvalid(accountId: String, expectedAccessToken: String?, fromModel: Boolean) = mutex.withLock {
        // v1052: an old queued401 must not retire credentials already replaced by login/refresh.
        if (expectedAccessToken != null && state.accounts.firstOrNull { it.id == accountId }?.accessToken != expectedAccessToken) {
            return@withLock
        }
        replaceAccount(accountId) { it.copy(tokenStatus = CodexTokenStatus.INVALID,
            modelAccessRejected = fromModel || it.modelAccessRejected) }
        probeOnlyInvalid.remove(accountId)
    }

    suspend fun delete(accountId: String) = mutex.withLock {
        val deleted = state.accounts.firstOrNull { it.id == accountId }
        val resetOwner = deleted?.let(::resetOwnerKey)
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == accountId },
                nextAccountIndex = 0,
                // Keep only an unresolved receipt when signing out: no credentials or plaintext identity.
                resetReceipts = if (resetOwner != null && state.resetReceipts[resetOwner]?.outcome != null)
                    state.resetReceipts - resetOwner else state.resetReceipts,
            ),
            beforePublish = {
                // v1059: retire LoginLifetime after durable write succeeds and BEFORE publishing updated accounts.
                if (deleted != null) {
                    cacheRoute.loginReplaced(accountId)
                    loginLifetimes.remove(deleted.id)?.retire()
                }
            },
        )
        // v1052: scoped to active imports only; an explicit delete wins even if a new login reuses the ID.
        if (deleted != null) {
            val owner = deleted.agentAffinityFingerprint()
            authoritativeWindows.remove(owner); lastUnqualifiedDenial.remove(owner)
            agentExchanges.values.filter { it.account.id == accountId }.forEach { it.retire() }
            val identity = CodexIdentity(deleted.chatgptAccountId, deleted.userId, deleted.email, deleted.name)
            pendingJsonImports.values.forEach { it.deletedAccounts += identity }
        }
    }

    suspend fun refreshAccount(accountId: String): CodexAccount = withCodexAccountStateLock { settled ->
        val account = state.accounts.firstOrNull { it.id == accountId }
            ?: error("Codex account not found")
        awaitChangingTicketLocked(account)
        val fresh = if(settled==account.id && account.expiresAt>System.currentTimeMillis()) account else ensureFreshLocked(account)
        fetchUsageLocked(fresh)
    }

    /**
     * v1009：**只换票，不抓用量** —— 给 401 重试用。
     *
     * 为什么不能直接用 [refreshAccount]：它 = 换票 + 抓用量，用量接口任何非 2xx 都会抛；
     * 调用方（官方通道的 authenticator）会把异常当成「刷新失败」，退回旧票重试，
     * 于是「票其实已经换好了」却被丢掉，用户看到的就是一次白重试。
     */
    suspend fun refreshToken(accountId: String): CodexAccount = withCodexAccountStateLock { importedAccountId ->
        val account = state.accounts.firstOrNull { it.id == accountId }
            ?: error("Codex account not found")
        ensureFreshLocked(account, force = importedAccountId != account.id)
    }

    // v1053: reset cards operate even on an exhausted account. Never call acquireAccount here.
    private fun resetOwnerKey(account: CodexAccount): String? {
        // Only stable server-issued identity. Email and local row ID never authorize an attempted redemption.
        val team = account.chatgptAccountId.takeIf(String::isNotBlank) ?: return null
        val tokenIdentity = try { parseCodexIdentity(account.accessToken, json) } catch (_: Exception) { null }
        if (tokenIdentity != null && tokenIdentity.accountId != team) return null
        val stored = account.userId.takeIf(String::isNotBlank)
        val fromToken = tokenIdentity?.userId?.takeIf(String::isNotBlank)
        if (stored != null && fromToken != null && fromToken != stored) return null
        val user = stored ?: fromToken ?: return null
        val bytes = "${team.length}:$team:user:$user".toByteArray(Charsets.UTF_8)
        return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    internal suspend fun pendingReset(accountId: String): CodexResetAttempt? = mutex.withLock {
        val account = state.accounts.firstOrNull { it.id == accountId } ?: return@withLock null
        state.resetReceipts[resetOwnerKey(account) ?: return@withLock null]?.takeIf { it.outcome == null }?.attempt
    }

    internal suspend fun readResetCards(accountId: String): CodexResetWallet {
        val account = withCodexAccountStateLock { _ ->
            ensureFreshLocked(state.accounts.firstOrNull { it.id == accountId } ?: throw CodexResetException())
        }
        return fetchCodexResetWallet(resetClient, json, codexHeadersForReset(account)).copy(ownerKey = resetOwnerKey(account))
    }

    private fun codexHeadersForReset(account: CodexAccount) = Request.Builder().codexHeaders(account)
        .url(CODEX_BASE_URL).build().headers

    internal suspend fun redeemReset(accountId: String, attempt: CodexResetAttempt): CodexResetOutcome {
        val owner = mutex.withLock {
            resetOwnerKey(state.accounts.firstOrNull { it.id == accountId } ?: throw CodexResetException()) ?: throw CodexResetException()
        }
        if (attempt.ownerKey != null && attempt.ownerKey != owner) throw CodexResetException()
        if (!resetInFlight.add(owner)) throw CodexResetException()
        try {
            var previous: CodexResetOutcome? = null
            var newlyReserved = false
            val account = withCodexAccountStateLock { _ ->
                val selected = state.accounts.firstOrNull { it.id == accountId } ?: throw CodexResetException()
                if (resetOwnerKey(selected) != owner) throw CodexResetException()
                if (state.resetReceipts.any { (other, receipt) -> other != owner && receipt.attempt.requestId == attempt.requestId })
                    throw CodexResetException()
                val old = state.resetReceipts[owner]
                if (old != null && (old.outcome == null || old.attempt.requestId == attempt.requestId)) {
                    if (old.attempt != attempt) throw CodexResetException()
                    previous = old.outcome
                    if (previous != null) return@withCodexAccountStateLock selected
                }
                val fresh = ensureFreshLocked(selected)
                if (resetOwnerKey(fresh) != owner) throw CodexResetException()
                if (old?.attempt != attempt) {
                    newlyReserved = true
                    // Durably reserve before the POST. A process death or lost response reuses this exact pair.
                    updateState(state.copy(resetReceipts = state.resetReceipts + (owner to CodexResetReceipt(attempt))))
                }
                fresh
            }
            previous?.let { return it }
            val outcome = try {
                consumeCodexReset(resetClient, json, codexHeadersForReset(account), attempt)
            } catch (e: CodexResetException) {
                // A first, definitively rejected call did not redeem. A later denial cannot settle an earlier lost response.
                if (newlyReserved && e.httpStatus in setOf(400, 401, 403, 404, 422)) mutex.withLock {
                    if (state.resetReceipts[owner]?.attempt == attempt) {
                        updateState(state.copy(resetReceipts = state.resetReceipts - owner))
                    }
                }
                throw e
            }
            mutex.withLock {
                if (state.resetReceipts[owner]?.attempt == attempt) {
                    updateState(state.copy(resetReceipts = state.resetReceipts + (owner to CodexResetReceipt(attempt, outcome))))
                }
            }
            return outcome
        } finally {
            resetInFlight.remove(owner)
        }
    }

    suspend fun refreshAll() {
        accounts.value.forEach { account ->
            // v1009：取消原样上抛（runCatching 会把 CancellationException 一起吞掉）
            try {
                refreshAccount(account.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 单个账号刷新失败不影响其它账号，也不该让整个刷新报错
            }
        }
    }

    private sealed interface JsonImportOutcome {
        data object NotStarted : JsonImportOutcome
        data class Saved(val accountId: String, val installedAccess: Boolean = true) : JsonImportOutcome
        data class Failed(val kind: CodexJsonImportError, val httpStatus: Int? = null, val uncertain: Boolean) : JsonImportOutcome
    }

    private class PendingJsonImport(val boundAccount: CodexAccount?) {
        val newerLogins = mutableSetOf<String>()
        val finished = CompletableDeferred<JsonImportOutcome>()
        val deletedAccounts = mutableListOf<CodexIdentity>()
    }

    private class CodexImportPending(val finished: CompletableDeferred<JsonImportOutcome>, val agentOwner: String? = null,
                                     val submittedHere: Boolean = false, val exchange: AgentExchange? = null) :
        Exception("Codex JSON verification is in progress")

    // v1052: only an account needing the same in-flight RT waits; release the pool lock while it does.
    // The original refresh/usage protocol stays below; a completed same-account import is already a refresh.
    private suspend fun <T> withCodexAccountStateLock(onFailedAgent: ((String) -> Unit)? = null,
                                                       action: suspend (String?) -> T): T {
        var importedAccountId: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return mutex.withLock { action(importedAccountId) }
            } catch (fence: AgentReceiptFence) {
                fence.job.join() // outside the account lock. Recheck inside, even if the reader was already queued.
            } catch (pending: CodexImportPending) {
                val result = pending.exchange?.await(currentCoroutineContext()[kotlinx.coroutines.Job], pending.submittedHere)
                    ?: pending.finished.await()
                currentCoroutineContext().ensureActive()
                when (result) {
                    is JsonImportOutcome.Saved -> importedAccountId = result.accountId
                    JsonImportOutcome.NotStarted -> importedAccountId = null
                    is JsonImportOutcome.Failed -> {
                        if (pending.agentOwner != null && onFailedAgent != null) onFailedAgent(pending.agentOwner)
                        else throw CodexJsonImportException(result.kind, result.httpStatus)
                    }
                }
            }
        }
    }

    private fun awaitChangingTicketLocked(account:CodexAccount, rejectedAccess: String? = null) {
        agentExchanges[account.refreshToken]?.let {
            if (rejectedAccess == it.account.accessToken) it.accessWasRejected = true
            throw CodexImportPending(it.finished,it.account.id,exchange=it)
        }
        pendingJsonImports[account.refreshToken]?.let {throw CodexImportPending(it.finished)}
    }

    private suspend fun ensureFreshLocked(
        account: CodexAccount,
        force: Boolean = false,
        protectIssuedExchange: Boolean = false,
        ordinaryRoundRobin:Boolean = false,
        rejectedAccess: String? = null,
    ): CodexAccount {
        val inFlight=agentExchanges[account.refreshToken]
        // Only join when this request would have to use the same refresh credential. In particular
        // an unmarked ordinary directory request keeps v1057's valid-access-ticket round robin.
        if (!force && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS &&
            (ordinaryRoundRobin || inFlight==null)) return account
        inFlight?.let { throw CodexImportPending(it.finished, it.account.id, exchange=it) }
        pendingJsonImports[account.refreshToken]?.let { throw CodexImportPending(it.finished) }
        fun refreshCall(lease:AgentExchange?=null): okhttp3.Call {
            val body = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", CodexOAuthManager.CLIENT_ID)
                .add("refresh_token", account.refreshToken)
                .add("scope", CodexOAuthManager.REFRESH_SCOPES)
                .build()
            return (if (protectIssuedExchange) agentExchangeClient else client).newCall(
                Request.Builder()
                    .url(CodexOAuthManager.TOKEN_URL)
                    .apply { if(lease!=null) tag(AgentExchange::class.java,lease) }
                    .post(body)
                    .build()
            )
        }
        if (!protectIssuedExchange) {
            val response = withContext(Dispatchers.IO) { refreshCall().await() }
            return response.use { saveRefreshLocked(account,it) }
        }
        // The OAuth server may rotate a one-time refresh credential as soon as this request is
        // accepted. Protect *only receipt+commit of that already-submitted exchange*, not generation.
        currentCoroutineContext().ensureActive()
        val flight=AgentExchange(account, accessWasRejected = rejectedAccess == account.accessToken)
        val call=refreshCall(flight);flight.call=call
        flight.add(currentCoroutineContext()[kotlinx.coroutines.Job])
        agentExchanges[account.refreshToken]=flight
        try {
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) { settleAgentRefresh(flight, null, null) }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val code=response.code
                    val body=try { response.use { it.body.string() } } catch (_: IOException) { null }
                    settleAgentRefresh(flight, code, body)
                }
            })
        } catch(e:Exception) { agentExchanges.remove(account.refreshToken,flight);throw e }
        // Reserved + submitted exactly once. All network and response-body reads are outside the
        // mutex. Cancellation stops waiting/selection; only settlement of the issued exchange lives on.
        throw CodexImportPending(flight.finished,account.id,submittedHere=true,exchange=flight)
    }

    private fun settleAgentRefresh(flight: AgentExchange, status: Int?, body: String?) {
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                var result: JsonImportOutcome = JsonImportOutcome.Failed(CodexJsonImportError.NETWORK_FAILED, status, true)
                var committingImport: JoinedImport? = null
                try {
                    val old=flight.account
                    val live=state.accounts.singleOrNull { it.id==old.id && it.agentAffinityFingerprint()==old.agentAffinityFingerprint() }
                    if(flight.cancelledBeforeSend && !flight.retired) {
                        result=JsonImportOutcome.NotStarted
                    } else if(flight.retired || live==null || live.refreshToken!=old.refreshToken) {
                        result=JsonImportOutcome.Failed(CodexJsonImportError.ACCOUNT_CHANGED, null, false)
                    } else if(status!=null && body!=null) {
                        result=JsonImportOutcome.Failed(CodexJsonImportError.REFRESH_FAILED,status,status>=500)
                        val verified = if(status in 200..299) try {
                            parseCodexJsonTokenResponse(body,old.refreshToken,json)
                        } catch (_: CodexJsonImportException) { null } else null
                        val identity=verified?.identity
                        val same = identity != null && findCodexJsonImportedAccount(listOf(live),identity)?.id==live.id
                        val contradictory = identity != null && (identity.accountId != live.chatgptAccountId ||
                            live.userId.isNotBlank() && identity.userId.isNotBlank() && identity.userId!=live.userId ||
                            live.userId.isBlank() && live.email.isNotBlank() && identity.email.isNotBlank() && !identity.email.equals(live.email,true))
                        if (contradictory || (status !in 200..299 && live.accessToken!=old.accessToken)) {
                            result=JsonImportOutcome.Failed(CodexJsonImportError.ACCOUNT_CHANGED,null,false)
                        } else {
                            if(status !in 200..299) saveRefreshDataLocked(live,status,body,
                                modelRejected = flight.accessWasRejected && live.accessToken == old.accessToken)
                            else {
                                val data=json.parseToJsonElement(body).jsonObject
                                val access=verified?.accessToken ?: (data["access_token"] as? kotlinx.serialization.json.JsonPrimitive)
                                    ?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf {it.isNotEmpty()} ?: error("Empty refreshed access token")
                                val rt=verified?.refreshToken ?: (data["refresh_token"] as? kotlinx.serialization.json.JsonPrimitive)
                                    ?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf {it.isNotEmpty()} ?: old.refreshToken
                                val now=System.currentTimeMillis()
                                val expiry=verified?.expiresAt ?: (data["expires_in"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()
                                    ?.takeIf{it>0 && it<=(Long.MAX_VALUE-now)/1000}?.let{now+it*1000} ?: (now+3_600_000L)
                                // The current login may have obtained a newer access token while still
                                // depending on this rotated RT. Never replace that newer access token.
                                val proposed=if(live.accessToken!=old.accessToken) live.copy(refreshToken=rt)
                                    else live.copy(accessToken=access, refreshToken=rt, expiresAt=expiry, tokenStatus=CodexTokenStatus.AVAILABLE)
                                // When import joins this already-issued exchange it must have the
                                // same verified outcome as starting its own. Settle here, NOT on
                                // late waiter wakeup: a later login/deletion/401 must never be undone.
                                committingImport=flight.explicitImportWaiter?.takeIf { same && it.beginWrite() }
                                val retained=bindModelAccessEvidence(live, proposed, retire=committingImport==null, verifiedAccess=access)
                                // This physical access already got a generation 401. A successful
                                // refresh that echoes the very same access is not a fresh model ticket.
                                // Keep the new refresh credential, without changing ordinary routing.
                                val saved=if (flight.accessWasRejected && live.accessToken == old.accessToken &&
                                    retained.accessToken == old.accessToken) retained.copy(modelAccessRejected=true) else retained
                                updateState(state.copy(accounts=state.accounts.map { if(it.id==live.id)saved else it })) {
                                    if (committingImport != null && saved.accessToken != live.accessToken) {
                                        cacheRoute.credentialsReplacedInPlace(saved.id)
                                    }
                                }
                            }
                            flight.verifiedImportIdentity=same
                            result=JsonImportOutcome.Saved(live.id, installedAccess = live.accessToken == old.accessToken)
                        }
                    }
                } catch (_: Exception) { /* No stale retry or secret error body. The caller gets typed failure. */ }
                finally {
                    agentExchanges.remove(flight.account.refreshToken,flight)
                    committingImport?.finishWrite(result is JsonImportOutcome.Saved)
                    flight.finished.complete(result)
                }
            }
        }
    }

    // Both verified import and child rotation settle RT independently from whether this AT works.
    private fun bindModelAccessEvidence(live: CodexAccount?, proposed: CodexAccount, retire: Boolean,
                                        verifiedAccess: String? = null): CodexAccount {
        val same = live != null && live.id == proposed.id && live.chatgptAccountId == proposed.chatgptAccountId &&
            live.accessToken == proposed.accessToken
        val denied = same && (live!!.modelAccessRejected ||
            (proposed.accessToken == verifiedAccess && observedAccess[proposed.id]?.generation401 == true))
        // Ordinary login/refresh keep their original status semantics. Child selection also
        // checks the marker itself, so a successful quota query is not a model authorization.
        // A previously restored shared row must stay restored for ordinary calls. This private
        // evidence is checked independently by child selection, even when shared status is healthy.
        val status = if (retire && denied && live?.tokenStatus == CodexTokenStatus.INVALID) CodexTokenStatus.INVALID else proposed.tokenStatus
        return if (proposed.modelAccessRejected == denied && proposed.tokenStatus == status) proposed
            else proposed.copy(modelAccessRejected = denied, tokenStatus = status)
    }

    private fun saveRefreshLocked(account: CodexAccount, response: okhttp3.Response): CodexAccount =
        saveRefreshDataLocked(account,response.code,response.body.string())

    private fun saveRefreshDataLocked(account: CodexAccount, status: Int, responseBody: String,
                                      modelRejected: Boolean = false): CodexAccount {
        if (status !in 200..299) {
            if (isCodexRefreshAuthenticationFailure(status, responseBody, json)) {
                replaceAccount(account.id) { it.copy(tokenStatus = CodexTokenStatus.INVALID,
                    modelAccessRejected = modelRejected || it.modelAccessRejected) }
                probeOnlyInvalid.remove(account.id)
            }
            error("Token refresh failed: $status")
        }
        val token = json.parseToJsonElement(responseBody).jsonObject
        val updated = bindModelAccessEvidence(account, account.copy(
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing refreshed access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: account.refreshToken,
            expiresAt = System.currentTimeMillis() + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            tokenStatus = CodexTokenStatus.AVAILABLE,
        ), retire = false)
        replaceAccount(account.id) { updated }
        return updated
    }

    // The final network interceptor sees headers before outer interceptors or callback
    // dispatch can stall. Only tagged local probes/child requests are measured; no HTTP header.
    internal class HeaderArrival { @Volatile var sequence: Long? = null }
    internal fun stampCodexHeaderArrival(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        return chain.proceed(request).also { request.tag(HeaderArrival::class.java)?.sequence = nextObservation() }
    }
    private val usageStatusClient by lazy { client.newBuilder().addNetworkInterceptor(::stampCodexHeaderArrival).build() }

    // v1080: same status endpoint, but NOT the interactive refresh path. Never rotate the
    // login, replay a prompt, join the ordered receipt queue or lock the pool over the GET.
    private val recoveryClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).dispatcher(okhttp3.Dispatcher()).build()
    }

    internal fun probeCachedUsage(probe: CodexCacheRecovery.Probe, issued: IssuedAgentLogin,
                                  scope: kotlinx.coroutines.CoroutineScope) {
        val original = issued.account
        fun current(): CodexAccount? = state.accounts.singleOrNull {
            it.id == original.id && it.chatgptAccountId == original.chatgptAccountId &&
                it.accessToken == original.accessToken && it.enabled && !it.modelAccessRejected &&
                it.tokenStatus != CodexTokenStatus.INVALID && issued.lifetime.active &&
                loginLifetimes[it.id] === issued.lifetime
        }
        scope.launch(Dispatchers.IO) {
            try {
                val stamp = mutex.withLock {
                    val live = current() ?: return@launch
                    if (!cacheRecovery.active(probe) || !live.isAvailable() ||
                        live.expiresAt <= System.currentTimeMillis()) return@launch
                    nextObservation()
                }
                val request = Request.Builder().url("$CODEX_BASE_URL/wham/usage").codexHeaders(original).get().build()
                val call = recoveryClient.newCall(request)
                if (!probe.attach(call, scope) || !cacheRecovery.active(probe)) return@launch
                val unregister = issued.lifetime.registerOnRetire { probe.retire() }
                val usage = try {
                    if (!issued.lifetime.active) return@launch
                    call.execute().use { response ->
                        if (!response.isSuccessful) return@launch
                        parseCodexUsage(json.parseToJsonElement(response.body.string()).jsonObject)
                    }
                } finally { unregister() }
                mutex.withLock {
                    val live = current() ?: return@launch
                    if (!cacheRecovery.active(probe)) return@launch
                    val owner = live.agentAffinityFingerprint()
                    val barrier = authoritativeWindows[owner] ?: (0L to 0L)
                    // A late GET is never allowed to clear a model denial, a full window,
                    // or a more recent manual refresh. Missing windows are not zeros.
                    fun valid(window: CodexUsageWindow?, barrierStamp: Long) = window?.takeIf {
                        stamp > barrierStamp && it.usedPercent.isFinite() && it.usedPercent >= 0 &&
                            (it.resetsAt == null || it.resetsAt > System.currentTimeMillis() / 1000)
                    }
                    val received = usage.copy(primary = valid(usage.primary, barrier.first),
                        secondary = valid(usage.secondary, barrier.second))
                    if (received.primary != null || received.secondary != null) {
                        replaceAccount(live.id) { it.copy(usage = mergeCodexCacheUsage(it.usage, received)) }
                    }
                }
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // Unavailable/invalid status = unknown. Keep the ORIGINAL failed generation count.
            } finally {
                cacheRecovery.release(probe)
            }
        }
    }

    private suspend fun fetchUsageLocked(account: CodexAccount): CodexAccount {
        val arrival = HeaderArrival()
        val request = Request.Builder().url("$CODEX_BASE_URL/wham/usage").codexHeaders(account)
            .tag(HeaderArrival::class.java, arrival).get().build()
        val (response,stamp) = kotlinx.coroutines.suspendCancellableCoroutine<Pair<okhttp3.Response,Long>> { cont ->
            val call=usageStatusClient.newCall(request);cont.invokeOnCancellation {call.cancel()}
            call.enqueue(object:okhttp3.Callback {
                override fun onFailure(call:okhttp3.Call,e:IOException){if(cont.isActive)cont.resumeWith(Result.failure(e))}
                override fun onResponse(call:okhttp3.Call,response:okhttp3.Response){
                    // Snapshot at accepted RESPONSE HEADERS, like generation, not after a potentially
                    // stalled body. Ignore it as an authority unless parsing and commit succeed.
                    cont.resume(response to (arrival.sequence ?: nextObservation())) { _,pair,_-> pair.first.close() }
                }
            })
        }
        return response.use {
            if(!it.isSuccessful){
                if (it.code == 401) {
                    replaceAccount(account.id) { row -> row.copy(tokenStatus=CodexTokenStatus.INVALID) }
                    if (account.tokenStatus != CodexTokenStatus.INVALID) probeOnlyInvalid.add(account.id)
                }
                error("Failed to fetch Codex usage: ${it.code}")
            }
            val usage=parseCodexUsage(json.parseToJsonElement(it.body.string()).jsonObject)
            // A partial status response is authoritative for just the windows it actually reports.
            val previous=account.usage
            val updated=account.copy(tokenStatus=CodexTokenStatus.AVAILABLE,usage=usage.copy(
                primary=usage.primary?:previous?.primary,secondary=usage.secondary?:previous?.secondary,
                primaryObservedAt=if(usage.primary!=null)usage.updatedAt else previous?.primaryObservedAt?:previous?.updatedAt,
                secondaryObservedAt=if(usage.secondary!=null)usage.updatedAt else previous?.secondaryObservedAt?:previous?.updatedAt))
            replaceAccount(account.id){updated}
            val owner=account.agentAffinityFingerprint();val old=authoritativeWindows[owner] ?: (0L to 0L)
            authoritativeWindows[owner]=(if(usage.primary!=null)stamp else old.first) to (if(usage.secondary!=null)stamp else old.second)
            updated
        }
    }

    private fun Request.Builder.codexHeaders(account: CodexAccount): Request.Builder {
        return addHeader("Authorization", "Bearer ${account.accessToken}")
            .addHeader("ChatGPT-Account-Id", account.chatgptAccountId)
            .addHeader("originator", "codex_cli_rs")
            .addHeader("Accept", "application/json")
    }

    private fun replaceAccount(
        accountId: String,
        transform: (CodexAccount) -> CodexAccount,
    ) {
        updateState(
            state.copy(
                accounts = state.accounts.map {
                    if (it.id == accountId) transform(it) else it
                }
            )
        )
    }

    private fun updateState(newState: CodexAccountState, beforePublish: () -> Unit = {}) {
        // v1052: a disk failure must leave BOTH private state and the published list unchanged.
        store.write(newState)
        if (observedAccess.isNotEmpty() && state.accounts !== newState.accounts) {
            val previous = state.accounts.associateBy { it.id }
            observedAccess.keys.retainAll(newState.accounts.filter { row -> previous[row.id]?.let { old ->
                old.chatgptAccountId == row.chatgptAccountId && old.accessToken == row.accessToken } == true }.map { it.id }.toSet())
        }
        // Only the status probe is transient; a confirmed model rejection was written with its row.
        // Do not publish a new access ticket or its evidence before the durable write succeeds.
        if (probeOnlyInvalid.isNotEmpty()) probeOnlyInvalid.retainAll(newState.accounts.filter {
            it.tokenStatus == CodexTokenStatus.INVALID && state.accounts.any { old -> old.id == it.id &&
                old.accessToken == it.accessToken && old.refreshToken == it.refreshToken }
        }.map { it.id }.toSet())
        state = newState
        beforePublish()
        cacheRoute.rowsChanged(_accounts.value.map { it.id }, newState.accounts.map { it.id })
        _accounts.value = newState.accounts
    }

    companion object {
        const val CODEX_BASE_URL = "https://chatgpt.com/backend-api"
        private const val REFRESH_MARGIN_MS = 30_000L
    }
}

internal fun isCodexRefreshAuthenticationFailure(
    statusCode: Int,
    responseBody: String,
    json: Json,
): Boolean {
    if (statusCode == 401) return true
    if (statusCode != 400) return false
    val errorCode = runCatching {
        json.parseToJsonElement(responseBody).jsonObject["error"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return errorCode == "invalid_grant" || errorCode == "invalid_token"
}

internal fun selectCodexAccountIndex(
    accounts: List<CodexAccount>,
    startIndex: Int,
    nowMillis: Long = System.currentTimeMillis(),
): Int? {
    if (accounts.isEmpty()) return null
    repeat(accounts.size) { offset ->
        val index = (startIndex + offset).mod(accounts.size)
        if (accounts[index].isAvailable(nowMillis)) return index
    }
    return null
}
