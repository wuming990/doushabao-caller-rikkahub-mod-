package me.rerere.rikkahub.data.codex

import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import me.rerere.rikkahub.AppScope
import okhttp3.Request
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1052: exercise the actual repository; only encrypted-disk I/O and the remote HTTP boundary are fake. */
class CodexJsonRepositoryTest {
    private val json = Json { ignoreUnknownKeys = true }
    private class MemoryStore(initial: CodexAccountState) : CodexAccountPersistence {
        var state = initial
        var failWrites = false
        var writes = 0
        override fun read() = state
        override fun write(state: CodexAccountState) {
            if (failWrites) throw IOException("fake disk failure")
            this.state = state
            writes++
        }
    }
    private fun original(id: String = "old-local", user: String = "old-user", enabled: Boolean = true) = CodexAccount(
        id = id, userId = user, name = "Old", email = "$user@example.invalid", chatgptAccountId = "workspace",
        accessToken = "old-access", refreshToken = "old-rt", expiresAt = System.currentTimeMillis() + 3_600_000L,
        enabled = enabled, tokenStatus = CodexTokenStatus.AVAILABLE,
    )
    private fun response(user: String = "new-user", account: String = "workspace"): String {
        val payload = """{"sub":"$user","email":"$user@example.invalid","https://api.openai.com/auth":{"chatgpt_user_id":"$user","chatgpt_account_id":"$account"}}"""
        val id = "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + ".signature"
        return """{"id_token":"$id","access_token":"new-access-$user","refresh_token":"new-rt-$user","expires_in":3600}"""
    }
    private fun client(reply: (String) -> Pair<Int, String>): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val form = chain.request().body as FormBody
        val rt = (0 until form.size).first { form.name(it) == "refresh_token" }.let { form.value(it) }
        val (code, body) = reply(rt)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fake")
            .body(body.toResponseBody()).build()
    }.build()

    @Test fun `failed old login save cannot later leak phantom account through another edit`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        store.failWrites = true
        try { repo.saveLogin(response()); throw AssertionError("Must fail writing") } catch (_: IOException) { }
        assertEquals(listOf(old), repo.accounts.value)
        store.failWrites = false
        repo.setEnabled(old.id, false)
        assertEquals(listOf(old.id), repo.accounts.value.map { it.id })
        assertEquals(listOf(old.id), store.state.accounts.map { it.id })
    }

    @Test fun `JSON import is committed before success and joins normal round robin`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        val report = repo.importJsonAccounts("""{"tokens":{"refresh_token":"source-rt"}}""")
        assertEquals(1, report.successCount)
        assertEquals(2, store.state.accounts.size)
        assertEquals(store.state.accounts, repo.accounts.value)
        assertEquals(old.id, repo.acquireAccount().id)
        assertEquals("new-user", repo.acquireAccount().userId)
        assertEquals(old.id, repo.acquireAccount().id)
    }

    @Test fun `input account identity and endpoint are ignored in favor of official response`() = runBlocking {
        val store = MemoryStore(CodexAccountState())
        val repo = CodexAccountRepository(store, client { 200 to response("verified-user") }, json)
        val report = repo.importJsonAccounts("""{"refresh_token":"source-rt","email":"fake-owner@example.invalid","account_id":"fake-account","base_url":"https://example.invalid/collector"}""")
        assertEquals(1, report.successCount)
        assertEquals("verified-user", repo.accounts.value.single().userId)
        assertEquals("workspace", repo.accounts.value.single().chatgptAccountId)
        assertEquals("verified-user@example.invalid", repo.accounts.value.single().email)
    }

    @Test fun `failed imported save does not mutate old account or leave phantom in private state`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        store.failWrites = true
        val report = repo.importJsonAccounts("""{"refresh_token":"source-rt"}""")
        assertEquals(CodexJsonImportError.STORAGE_FAILED, report.items.single().error)
        assertEquals(listOf(old), repo.accounts.value)
        assertEquals(listOf(old), store.state.accounts)
        store.failWrites = false
        repo.setEnabled(old.id, false)
        assertEquals(listOf(old.id), repo.accounts.value.map { it.id })
    }

    @Test fun `failed verification does not retire old account and later good item is imported`() = runBlocking {
        val old = original()
        val seen = mutableListOf<String>()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val repo = CodexAccountRepository(store, client { rt -> seen += rt; if (rt == "bad") 401 to "untrusted-server-text" else 200 to response() }, json)
        val report = repo.importJsonAccounts("""[{"refresh_token":"bad"},{"refresh_token":"good"}]""")
        assertEquals(listOf("bad", "good"), seen)
        assertEquals(1, report.successCount)
        assertEquals(CodexJsonImportError.REFRESH_FAILED, report.items[0].error)
        assertEquals(old, repo.accounts.value.first { it.id == old.id })
        assertEquals(1, store.writes)
    }

    @Test fun `reimport keeps disabled account disabled and preserves local id`() = runBlocking {
        val old = original(enabled = false)
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val repo = CodexAccountRepository(store, client { 200 to response("old-user") }, json)
        val report = repo.importJsonAccounts("""{"refresh_token":"source-rt"}""")
        assertEquals(1, report.successCount)
        assertEquals(1, repo.accounts.value.size)
        assertEquals(old.id, repo.accounts.value.single().id)
        assertFalse(repo.accounts.value.single().enabled)
        assertEquals("new-rt-old-user", store.state.accounts.single().refreshToken)
    }

    @Test fun `no verified identity means no account saved`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val repo = CodexAccountRepository(store, client { 200 to """{"access_token":"not-a-readable-identity","refresh_token":"fake-rt"}""" }, json)
        val report = repo.importJsonAccounts("""{"refresh_token":"source-rt"}""")
        assertEquals(CodexJsonImportError.IDENTITY_FAILED, report.items.single().error)
        assertEquals(listOf(old), repo.accounts.value)
        assertEquals(0, store.writes)
    }

    @Test fun `stop after first saved account keeps it but starts no further exchange`() = runBlocking {
        val seen = mutableListOf<String>()
        val store = MemoryStore(CodexAccountState())
        val repo = CodexAccountRepository(store, client { rt -> seen += rt; 200 to response(rt) }, json)
        var stopped = false
        try {
            repo.importJsonAccounts("""[{"refresh_token":"one"},{"refresh_token":"two"}]""") { done, _ ->
                if (done == 1) throw CancellationException("user-stop")
            }
        } catch (_: CancellationException) { stopped = true }
        assertTrue(stopped)
        assertEquals(listOf("one"), seen)
        assertEquals("one", store.state.accounts.single().userId)
    }

    @Test fun `duplicate input performs only one verification exchange`() = runBlocking {
        var count = 0
        val store = MemoryStore(CodexAccountState())
        val repo = CodexAccountRepository(store, client { count++; 200 to response() }, json)
        val report = repo.importJsonAccounts("""[{"refresh_token":"same"},{"tokens":{"refresh_token":"same"}}]""")
        assertEquals(1, count)
        assertEquals(1, report.successCount)
        assertEquals(1, repo.accounts.value.size)
    }

    @Test fun `stop after server accepted refresh preserves rotated credentials before ending batch`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<String>()
        val repo = CodexAccountRepository(store, client { rt ->
            seen += rt
            accepted.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            200 to response("old-user")
        }, json)
        val job = launch { repo.importJsonAccounts("""[{"refresh_token":"old-rt"},{"refresh_token":"next-rt"}]""") }
        try {
            withTimeout(3000) { accepted.await() }
            job.cancel()
        } finally { release.countDown(); withTimeout(4000) { job.join() } }
        assertTrue(job.isCancelled)
        assertEquals(listOf("old-rt"), seen.toList())
        assertEquals(old.id, store.state.accounts.single().id)
        assertEquals("new-rt-old-user", store.state.accounts.single().refreshToken)
        assertEquals("new-access-old-user", repo.accounts.value.single().accessToken)
    }

    @Test fun `slow JSON verification does not hold the shared healthy account pool lock`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(store, client {
            accepted.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            200 to response()
        }, json)
        val job = launch { repo.importJsonAccounts("""{"refresh_token":"new-source-rt"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            withTimeout(1000) {
                assertEquals(old.id, repo.acquireAccount().id)
                repo.setEnabled(old.id, false)
            }
        } finally { release.countDown(); withTimeout(4000) { job.join() } }
        assertFalse(repo.accounts.value.first { it.id == old.id }.enabled)
    }

    @Test fun `cancelled queued import never sends another refresh even if first one is finishing`() = runBlocking {
        val store = MemoryStore(CodexAccountState())
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<String>()
        val repo = CodexAccountRepository(store, client { rt ->
            seen += rt
            accepted.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            200 to response(rt)
        }, json)
        val first = launch { repo.importJsonAccounts("""{"refresh_token":"first"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            val second = launch(start = CoroutineStart.UNDISPATCHED) {
                repo.importJsonAccounts("""{"refresh_token":"second"}""")
            }
            second.cancel()
            withTimeout(1000) { second.join() }
        } finally { release.countDown(); withTimeout(4000) { first.join() } }
        assertEquals(listOf("first"), seen.toList())
        assertEquals("first", store.state.accounts.single().userId)
    }

    @Test fun `401 refresh waiting on same imported credential reuses saved result without another rotation`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<String>()
        val repo = CodexAccountRepository(store, client { rt ->
            seen += rt
            if (rt == "old-rt") {
                accepted.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
            200 to response("old-user")
        }, json)
        val imported = launch { repo.importJsonAccounts("""{"refresh_token":"old-rt"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            var returned: CodexAccount? = null
            val refreshed = launch(start = CoroutineStart.UNDISPATCHED) { returned = repo.refreshToken(old.id) }
            release.countDown()
            withTimeout(4000) { imported.join(); refreshed.join() }
            assertEquals("new-rt-old-user", returned?.refreshToken)
        } finally { release.countDown(); withTimeout(4000) { imported.join() } }
        assertEquals(listOf("old-rt"), seen.toList())
    }

    @Test fun `expired account waits outside the pool lock for its import instead of failing no available account`() = runBlocking {
        val old = original().copy(expiresAt = 0)
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<String>()
        val repo = CodexAccountRepository(store, client { rt ->
            seen += rt
            accepted.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            200 to response("old-user")
        }, json)
        val imported = launch { repo.importJsonAccounts("""{"refresh_token":"old-rt"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            val acquired = async(start = CoroutineStart.UNDISPATCHED) { repo.acquireAccount() }
            withTimeout(1000) { repo.setEnabled(old.id, true) }
            release.countDown()
            withTimeout(4000) {
                imported.join()
                assertEquals("new-rt-old-user", acquired.await().refreshToken)
            }
        } finally { release.countDown(); withTimeout(4000) { imported.join() } }
        assertEquals(listOf("old-rt"), seen.toList())
    }

    @Test fun `stopped import cannot resurrect an account explicitly deleted before response`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(store, client {
            accepted.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); 200 to response("old-user")
        }, json)
        val job = launch { repo.importJsonAccounts("""{"refresh_token":"old-rt"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            job.cancel()
            repo.delete(old.id)
        } finally { release.countDown(); withTimeout(4000) { job.join() } }
        assertEquals(emptyList<CodexAccount>(), repo.accounts.value)
        assertEquals(emptyList<CodexAccount>(), store.state.accounts)
    }

    @Test fun `delete followed by new login wins over an old detached import even with same local id`() = runBlocking {
        val old = original(id = "old-user:workspace")
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(store, client {
            accepted.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); 200 to response("old-user")
        }, json)
        val job = launch { repo.importJsonAccounts("""{"refresh_token":"old-rt"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            job.cancel()
            repo.delete(old.id)
            repo.saveLogin(response("old-user").replace("new-access-old-user", "oauth-new-access").replace("new-rt-old-user", "oauth-new-rt"))
        } finally { release.countDown(); withTimeout(4000) { job.join() } }
        assertEquals(old.id, repo.accounts.value.single().id)
        assertEquals("oauth-new-rt", repo.accounts.value.single().refreshToken)
        assertEquals("oauth-new-access", store.state.accounts.single().accessToken)
    }

    @Test fun `uncertain import wakes its waiter without replaying old RT but later ordinary retry stays allowed`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<String>()
        val laterAllowed = AtomicBoolean(false)
        val repo = CodexAccountRepository(store, client { rt ->
            seen += rt
            when {
                laterAllowed.get() -> 200 to response("old-user")
                seen.size == 1 -> { accepted.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); throw IOException("fake accepted request with lost response") }
                else -> 400 to """{"error":"invalid_grant"}"""
            }
        }, json)
        val imported = launch { repo.importJsonAccounts("""{"refresh_token":"old-rt"}""") }
        var waiterFailure: Throwable? = null
        try {
            withTimeout(3000) { accepted.await() }
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                try { repo.refreshToken(old.id) } catch (e: Exception) { waiterFailure = e }
            }
            release.countDown()
            withTimeout(4000) { imported.join(); waiter.join() }
        } finally { release.countDown(); withTimeout(4000) { imported.join() } }
        assertEquals(listOf("old-rt"), seen.toList())
        assertTrue(waiterFailure is CodexJsonImportException)
        assertEquals(CodexTokenStatus.AVAILABLE, repo.accounts.value.single().tokenStatus)
        laterAllowed.set(true)
        assertEquals("new-rt-old-user", repo.refreshToken(old.id).refreshToken)
        assertEquals(listOf("old-rt", "old-rt"), seen.toList())
    }

    @Test fun `storage failure after rotation reaches waiter without another token request`() = runBlocking {
        val old = original()
        val store = MemoryStore(CodexAccountState(accounts = listOf(old)))
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<String>()
        val repo = CodexAccountRepository(store, client { rt ->
            seen += rt
            if (seen.size == 1) { accepted.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); 200 to response("old-user") }
            else 400 to """{"error":"invalid_grant"}"""
        }, json)
        val imported = launch { repo.importJsonAccounts("""{"refresh_token":"old-rt"}""") }
        var waiterFailure: Throwable? = null
        try {
            withTimeout(3000) { accepted.await() }
            store.failWrites = true
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                try { repo.refreshToken(old.id) } catch (e: Exception) { waiterFailure = e }
            }
            release.countDown()
            withTimeout(4000) { imported.join(); waiter.join() }
        } finally { release.countDown(); withTimeout(4000) { imported.join() } }
        assertEquals(listOf("old-rt"), seen.toList())
        assertTrue(waiterFailure is CodexJsonImportException)
        assertEquals(CodexJsonImportError.STORAGE_FAILED, (waiterFailure as CodexJsonImportException).kind)
        assertEquals(listOf(old), store.state.accounts)
        assertEquals(listOf(old), repo.accounts.value)
    }

    @Test fun `committed notification survives batch cancellation so model refresh can still be scheduled`() = runBlocking {
        val store = MemoryStore(CodexAccountState())
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val signals = AtomicBoolean(false)
        val repo = CodexAccountRepository(store, client {
            accepted.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); 200 to response()
        }, json)
        val imported = launch {
            repo.importJsonAccounts("""[{"refresh_token":"first"},{"refresh_token":"second"}]""", commitSignal = signals)
        }
        try { withTimeout(3000) { accepted.await() }; imported.cancel() }
        finally { release.countDown(); withTimeout(4000) { imported.join() } }
        assertTrue(signals.get())
        assertEquals(1, store.state.accounts.size)
    }

    // Test-owned scope only: do not change production AppScope or require an Android main looper.
    private fun usageClient(repo: CodexAccountRepository, base: OkHttpClient, dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined): Pair<OkHttpClient, AppScope> {
        val scope = AppScope()
        val fields = AppScope::class.java.declaredFields.filter { CoroutineScope::class.java.isAssignableFrom(it.type) }
        check(fields.size == 1) { "AppScope test-scope delegate not found" }
        val field = fields.single().apply { isAccessible = true }
        (field.get(scope) as CoroutineScope).cancel()
        field.set(scope, CoroutineScope(SupervisorJob() + dispatcher))
        try {
            val provider = CodexProvider(base, repo, json, scope)
            val method = CodexProvider::class.java.getDeclaredMethod("usageAwareClient").apply { isAccessible = true }
            return (method.invoke(provider) as OkHttpClient) to scope
        } catch (e: Exception) { scope.cancel(); throw e }
    }

    private fun withUsageResponses(codes: List<Int>, beforeReply: (Int) -> Unit = {}, action: (String) -> Unit) {
        val server = ServerSocket(0).apply { soTimeout = 5000 }
        val url = "http://127.0.0.1:${server.localPort}/usage-test"
        val failure = AtomicReference<Throwable?>(null)
        val worker = thread(isDaemon = true, name = "codex-usage-test-only") {
            try {
                codes.forEachIndexed { index, code ->
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader()
                        while (reader.readLine()?.isNotEmpty() == true) { }
                        beforeReply(index)
                        val redirect = if (code == 302) "Location: $url\r\n" else ""
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 $code Test\r\nContent-Length: 0\r\nConnection: close\r\n" +
                                "Content-Type: application/json\r\nx-codex-primary-used-percent: 66\r\n" + redirect + "\r\n").toByteArray())
                            flush()
                        }
                    }
                }
            } catch (e: Exception) { failure.set(e) }
        }
        var actionFailure: Throwable? = null
        try { action(url) } catch (e: Throwable) { actionFailure = e }
        finally { server.close(); worker.join(2000) }
        actionFailure?.let { throw it }
        failure.get()?.let { throw AssertionError("Loopback fixture failed", it) }
    }

    @Test fun `shared workspace response usage and final401 belong to the actual second user`() {
        val a = original(id = "user-a", user = "user-a").copy(accessToken = "access-a", refreshToken = "rt-a")
        val b = original(id = "user-b", user = "user-b").copy(accessToken = "access-b", refreshToken = "rt-b")
        val store = MemoryStore(CodexAccountState(accounts = listOf(a, b)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        val base = OkHttpClient.Builder().authenticator { _, reply ->
            if (reply.priorResponse == null) reply.request.newBuilder().build() else null
        }.build()
        val (http, scope) = usageClient(repo, base)
        try {
            withUsageResponses(listOf(401, 401)) { url ->
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer access-b").header("ChatGPT-Account-ID", "workspace").build()).execute().use { assertEquals(401, it.code) }
            }
            assertEquals(a, repo.accounts.value.first { it.id == a.id })
            val actualB = repo.accounts.value.first { it.id == b.id }
            assertEquals(66.0, actualB.usage?.primary?.usedPercent)
            assertEquals(CodexTokenStatus.INVALID, actualB.tokenStatus)
        } finally { scope.cancel() }
    }

    @Test fun `unknown token in shared workspace does not charge the first user`() {
        val a = original(id = "user-a", user = "user-a").copy(accessToken = "access-a")
        val b = original(id = "user-b", user = "user-b").copy(accessToken = "access-b")
        val store = MemoryStore(CodexAccountState(accounts = listOf(a, b)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        val (http, scope) = usageClient(repo, OkHttpClient())
        try {
            withUsageResponses(listOf(200)) { url ->
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer retired-token").header("ChatGPT-Account-ID", "workspace").build()).execute().use { assertEquals(200, it.code) }
            }
            assertEquals(listOf(a, b), repo.accounts.value)
        } finally { scope.cancel() }
    }

    @Test fun `stale final401 cannot invalidate credentials replaced while response was in flight`() {
        val b = original(id = "user-b:workspace", user = "user-b").copy(accessToken = "access-b", refreshToken = "rt-b")
        val store = MemoryStore(CodexAccountState(accounts = listOf(b)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        val base = OkHttpClient.Builder().authenticator { _, reply ->
            if (reply.priorResponse == null) reply.request.newBuilder().build() else null
        }.build()
        val queued = java.util.ArrayDeque<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queued.add(block) }
        }
        val (http, scope) = usageClient(repo, base, dispatcher)
        try {
            withUsageResponses(listOf(401, 401)) { url ->
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer access-b").header("ChatGPT-Account-ID", "workspace").build()).execute().use { assertEquals(401, it.code) }
            }
            runBlocking { repo.saveLogin(response("user-b").replace("new-access-user-b", "fresh-access-b")) }
            while (queued.isNotEmpty()) queued.removeFirst().run()
            assertEquals("fresh-access-b", repo.accounts.value.single().accessToken)
            assertEquals(CodexTokenStatus.AVAILABLE, repo.accounts.value.single().tokenStatus)
        } finally { scope.cancel() }
    }

    @Test fun `redirect before first401 is not treated as a failed authentication retry`() {
        val b = original().copy(accessToken = "access-b")
        val store = MemoryStore(CodexAccountState(accounts = listOf(b)))
        val repo = CodexAccountRepository(store, client { 200 to response() }, json)
        val (http, scope) = usageClient(repo, OkHttpClient())
        try {
            withUsageResponses(listOf(302, 401)) { url ->
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer access-b").header("ChatGPT-Account-ID", "workspace").build()).execute().use { assertEquals(401, it.code) }
            }
            assertEquals(CodexTokenStatus.AVAILABLE, repo.accounts.value.single().tokenStatus)
        } finally { scope.cancel() }
    }

    @Test fun `account created then deleted during pending import is not recreated by late reply`() = runBlocking {
        val store = MemoryStore(CodexAccountState())
        val accepted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(store, client {
            accepted.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); 200 to response("late-user")
        }, json)
        val job = launch { repo.importJsonAccounts("""{"refresh_token":"late-source"}""") }
        try {
            withTimeout(3000) { accepted.await() }
            val loggedIn = repo.saveLogin(response("late-user"))
            repo.delete(loggedIn.id)
            job.cancel()
        } finally { release.countDown(); withTimeout(4000) { job.join() } }
        assertEquals(emptyList<CodexAccount>(), repo.accounts.value)
        assertEquals(emptyList<CodexAccount>(), store.state.accounts)
    }
}
