package me.rerere.rikkahub.data.codex

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

class CodexAccountRepository internal constructor(
    private val store: CodexAccountPersistence,
    private val client: OkHttpClient,
    private val json: Json,
) {
    private val mutex = Mutex()
    // v1052: imports serialize with each other, never across the shared account pool network wait.
    private val jsonImportMutex = Mutex()
    // v1053: only competing redemptions of the SAME local identity are mutually exclusive.
    private val resetInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val resetClient by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build() }
    private val pendingJsonImports = mutableMapOf<String, PendingJsonImport>()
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
        val account = CodexAccount(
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
        )
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == account.id } + account
            )
        )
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
                jsonImportMutex.withLock {
                    val pending = mutex.withLock {
                        PendingJsonImport().also { pendingJsonImports[refreshToken] = it }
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
                                    val account = mergeCodexJsonImportedAccount(state.accounts, verified)
                                    try {
                                        updateState(state.copy(accounts = state.accounts.filterNot { it.id == account.id } + account))
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        throw CodexJsonImportException(CodexJsonImportError.STORAGE_FAILED)
                                    }
                                    outcome = JsonImportOutcome.Saved(account.id)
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

    suspend fun acquireAccount(): CodexAccount = withCodexAccountStateLock { _ ->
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
                ensureFreshLocked(candidate)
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
            return@withCodexAccountStateLock fresh
        }
        pending.firstOrNull()?.let { throw it }
        error("No available Codex account")
    }

    suspend fun updateUsage(accountId: String, usage: CodexUsageSnapshot) = mutex.withLock {
        replaceAccount(accountId) { it.copy(usage = usage) }
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        replaceAccount(accountId) { it.copy(enabled = enabled) }
    }

    suspend fun markInvalid(accountId: String, expectedAccessToken: String? = null) = mutex.withLock {
        // v1052: an old queued401 must not retire credentials already replaced by login/refresh.
        if (expectedAccessToken != null && state.accounts.firstOrNull { it.id == accountId }?.accessToken != expectedAccessToken) {
            return@withLock
        }
        replaceAccount(accountId) { it.copy(tokenStatus = CodexTokenStatus.INVALID) }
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
            )
        )
        // v1052: scoped to active imports only; an explicit delete wins even if a new login reuses the ID.
        if (deleted != null) {
            val identity = CodexIdentity(deleted.chatgptAccountId, deleted.userId, deleted.email, deleted.name)
            pendingJsonImports.values.forEach { it.deletedAccounts += identity }
        }
    }

    suspend fun refreshAccount(accountId: String): CodexAccount = withCodexAccountStateLock { _ ->
        val account = state.accounts.firstOrNull { it.id == accountId }
            ?: error("Codex account not found")
        val fresh = ensureFreshLocked(account)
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
        data class Saved(val accountId: String) : JsonImportOutcome
        data class Failed(val kind: CodexJsonImportError, val httpStatus: Int? = null, val uncertain: Boolean) : JsonImportOutcome
    }

    private class PendingJsonImport {
        val finished = CompletableDeferred<JsonImportOutcome>()
        val deletedAccounts = mutableListOf<CodexIdentity>()
    }

    private class CodexImportPending(val finished: CompletableDeferred<JsonImportOutcome>) :
        Exception("Codex JSON verification is in progress")

    // v1052: only an account needing the same in-flight RT waits; release the pool lock while it does.
    // The original refresh/usage protocol stays below; a completed same-account import is already a refresh.
    private suspend fun <T> withCodexAccountStateLock(action: suspend (String?) -> T): T {
        var importedAccountId: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return mutex.withLock { action(importedAccountId) }
            } catch (pending: CodexImportPending) {
                when (val result = pending.finished.await()) {
                    is JsonImportOutcome.Saved -> importedAccountId = result.accountId
                    JsonImportOutcome.NotStarted -> importedAccountId = null
                    is JsonImportOutcome.Failed -> throw CodexJsonImportException(result.kind, result.httpStatus)
                }
            }
        }
    }

    private suspend fun ensureFreshLocked(
        account: CodexAccount,
        force: Boolean = false,
    ): CodexAccount {
        if (!force && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS) {
            return account
        }
        pendingJsonImports[account.refreshToken]?.let { throw CodexImportPending(it.finished) }
        val response = withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", CodexOAuthManager.CLIENT_ID)
                .add("refresh_token", account.refreshToken)
                .add("scope", CodexOAuthManager.REFRESH_SCOPES)
                .build()
            client.newCall(
                Request.Builder()
                    .url(CodexOAuthManager.TOKEN_URL)
                    .post(body)
                    .build()
            ).await()
        }
        val responseBody = response.body.string()
        if (!response.isSuccessful) {
            if (isCodexRefreshAuthenticationFailure(response.code, responseBody, json)) {
                replaceAccount(account.id) { it.copy(tokenStatus = CodexTokenStatus.INVALID) }
            }
            error("Token refresh failed: ${response.code}")
        }
        val token = json.parseToJsonElement(responseBody).jsonObject
        val updated = account.copy(
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing refreshed access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: account.refreshToken,
            expiresAt = System.currentTimeMillis() + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            tokenStatus = CodexTokenStatus.AVAILABLE,
        )
        replaceAccount(account.id) { updated }
        return updated
    }

    private suspend fun fetchUsageLocked(account: CodexAccount): CodexAccount {
        val response = withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder()
                    .url("$CODEX_BASE_URL/wham/usage")
                    .codexHeaders(account)
                    .get()
                    .build()
            ).await()
        }
        if (!response.isSuccessful) {
            if (response.code == 401) {
                replaceAccount(account.id) { it.copy(tokenStatus = CodexTokenStatus.INVALID) }
            }
            error("Failed to fetch Codex usage: ${response.code}")
        }
        val usage = parseCodexUsage(json.parseToJsonElement(response.body.string()).jsonObject)
        val updated = account.copy(
            tokenStatus = CodexTokenStatus.AVAILABLE,
            usage = usage,
        )
        replaceAccount(account.id) { updated }
        return updated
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

    private fun updateState(newState: CodexAccountState) {
        // v1052: a disk failure must leave BOTH private state and the published list unchanged.
        store.write(newState)
        state = newState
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
