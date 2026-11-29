package me.rerere.rikkahub.data.codex

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1052: tests use fake credentials and an in-process response/loopback, never an OpenAI account. */
class CodexJsonLoginTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val now = 1_795_833_600_000L
    private fun jwt(user: String = "user-one", account: String = "account-one", email: String = "one@example.invalid", expiration: Long = 1_795_837_200L): String {
        val payload = """{"sub":"$user","email":"$email","name":"Test One","exp":$expiration,"https://api.openai.com/auth":{"chatgpt_user_id":"$user","chatgpt_account_id":"$account"}}"""
        return "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + ".signature"
    }
    private fun tokenResponse(id: String = jwt(), access: String = "fake-server-access", rt: String = "rotated-rt", expires: Long = 3600): String =
        """{"id_token":"$id","access_token":"$access","refresh_token":"$rt","expires_in":$expires}"""
    private fun verified(user: String = "user-one", account: String = "account-one", email: String = "one@example.invalid") =
        parseCodexJsonTokenResponse(tokenResponse(id = jwt(user, account, email)), "old-rt", json, now)
    private fun oldAccount(id: String = "keep-id", user: String = "user-one", account: String = "account-one", email: String = "one@example.invalid") = CodexAccount(
        id = id, userId = user, name = "Original name", email = email, chatgptAccountId = account,
        accessToken = "old-access", refreshToken = "old-rt", expiresAt = 0, enabled = false,
        tokenStatus = CodexTokenStatus.INVALID, usage = CodexUsageSnapshot(primary = CodexUsageWindow(25.0), updatedAt = 1234),
    )
    private fun assertImportError(kind: CodexJsonImportError, block: () -> Unit) {
        try { block(); throw AssertionError("Expected $kind") } catch (e: CodexJsonImportException) {
            assertEquals(kind, e.kind)
            assertFalse(e.toString().contains("fake-sensitive"))
        }
    }

    @Test fun `server response supplies actual identity tokens and expiry`() {
        val token = verified()
        assertEquals("account-one", token.identity.accountId)
        assertEquals("user-one", token.identity.userId)
        assertEquals("one@example.invalid", token.identity.email)
        assertEquals("fake-server-access", token.accessToken)
        assertEquals("rotated-rt", token.refreshToken)
        assertEquals(now + 3_600_000L, token.expiresAt)
    }

    @Test fun `refresh response may omit id token when access JWT contains identity`() {
        val response = """{"access_token":"${jwt()}","refresh_token":"rotated-rt","expires_in":3600}"""
        assertEquals("account-one", parseCodexJsonTokenResponse(response, "old-rt", json, now).identity.accountId)
    }

    @Test fun `server omitted rotated refresh token retains the credential actually exchanged`() {
        val response = """{"id_token":"${jwt()}","access_token":"fake-access","expires_in":3600}"""
        assertEquals("old-rt", parseCodexJsonTokenResponse(response, "old-rt", json, now).refreshToken)
    }

    @Test fun `blank replacement refresh token cannot erase valid refresh credential`() {
        val response = """{"id_token":"${jwt()}","access_token":"fake-access","refresh_token":"  ","expires_in":3600}"""
        assertEquals("old-rt", parseCodexJsonTokenResponse(response, "old-rt", json, now).refreshToken)
    }

    @Test fun `missing access token cannot create a usable account`() {
        assertImportError(CodexJsonImportError.INVALID_TOKEN_RESPONSE) {
            parseCodexJsonTokenResponse("""{"id_token":"${jwt()}","refresh_token":"fake-sensitive"}""", "old-rt", json, now)
        }
    }

    @Test fun `a response without readable server identity cannot create account`() {
        assertImportError(CodexJsonImportError.IDENTITY_FAILED) {
            parseCodexJsonTokenResponse("""{"access_token":"fake-sensitive","refresh_token":"rotated-rt"}""", "old-rt", json, now)
        }
    }

    @Test fun `identity without user or email is not merged into arbitrary workspace account`() {
        assertImportError(CodexJsonImportError.IDENTITY_FAILED) {
            parseCodexJsonTokenResponse(tokenResponse(id = jwt(user = "", email = "")), "old-rt", json, now)
        }
    }

    @Test fun `malformed server response does not expose content in exception`() {
        assertImportError(CodexJsonImportError.INVALID_TOKEN_RESPONSE) {
            parseCodexJsonTokenResponse("{fake-sensitive", "old-rt", json, now)
        }
    }

    @Test fun `invalid expires in uses server JWT expiry before conservative fallback`() {
        val access = jwt(expiration = now / 1000 + 120)
        val response = """{"id_token":"${jwt()}","access_token":"$access","expires_in":-1}"""
        assertEquals(now + 120_000L, parseCodexJsonTokenResponse(response, "old-rt", json, now).expiresAt)
    }

    @Test fun `huge expiry cannot overflow into negative millis`() {
        val token = parseCodexJsonTokenResponse(tokenResponse(expires = Long.MAX_VALUE), "old-rt", json, now)
        assertEquals(now + 3_600_000L, token.expiresAt)
    }

    @Test fun `credential result never stringifies login keys`() {
        assertFalse(verified().toString().contains("fake-server-access"))
        assertFalse(verified().toString().contains("rotated-rt"))
    }

    @Test fun `reimport same identity preserves local id disabled flag usage and replaces login keys`() {
        val old = oldAccount()
        val merged = mergeCodexJsonImportedAccount(listOf(old), verified())
        assertEquals("keep-id", merged.id)
        assertFalse(merged.enabled)
        assertEquals(old.usage, merged.usage)
        assertEquals(CodexTokenStatus.AVAILABLE, merged.tokenStatus)
        assertEquals("fake-server-access", merged.accessToken)
        assertEquals("rotated-rt", merged.refreshToken)
    }

    @Test fun `same workspace with different user remains a separate account`() {
        val merged = mergeCodexJsonImportedAccount(listOf(oldAccount()), verified(user = "user-two", email = "two@example.invalid"))
        assertNotEquals("keep-id", merged.id)
        assertTrue(merged.enabled)
        assertEquals(null, merged.usage)
    }

    @Test fun `same user with different workspace remains separate`() {
        val merged = mergeCodexJsonImportedAccount(listOf(oldAccount()), verified(account = "account-two"))
        assertNotEquals("keep-id", merged.id)
        assertEquals("account-two", merged.chatgptAccountId)
        assertEquals(null, merged.usage)
    }

    @Test fun `legacy account without user id matches same email ignoring case`() {
        val merged = mergeCodexJsonImportedAccount(listOf(oldAccount(user = "", email = "ONE@EXAMPLE.INVALID")), verified())
        assertEquals("keep-id", merged.id)
        assertFalse(merged.enabled)
    }

    @Test fun `exchange uses existing official URL client and refresh form not imported metadata`() = runBlocking {
        var captured: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            captured = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(tokenResponse().toResponseBody()).build()
        }.build()
        val token = exchangeCodexJsonRefreshToken("fake-sensitive-rt", client, json)
        val request = captured ?: throw AssertionError("No request emitted")
        assertEquals("https://auth.openai.com/oauth/token", request.url.toString())
        assertEquals("POST", request.method)
        val form = request.body as FormBody
        val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
        assertEquals("refresh_token", fields["grant_type"])
        assertEquals("app_EMoamEEZ73f0CkXaXp7hrann", fields["client_id"])
        assertEquals("fake-sensitive-rt", fields["refresh_token"])
        assertEquals("openid profile email", fields["scope"])
        assertEquals("rotated-rt", token.refreshToken)
    }

    @Test fun `non-success response exposes only status not raw server text`() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                .body("fake-sensitive-rt-and-server-text".toResponseBody()).build()
        }.build()
        try {
            exchangeCodexJsonRefreshToken("old-rt", client, json)
            throw AssertionError("Expected import error")
        } catch (e: CodexJsonImportException) {
            assertEquals(CodexJsonImportError.REFRESH_FAILED, e.kind)
            assertEquals(400, e.httpStatus)
            assertFalse(e.toString().contains("fake-sensitive"))
        }
    }

    @Test fun `import credentials are not passed to shared body logger and base client remains unchanged`() = runBlocking {
        val logs = mutableListOf<String>()
        val logger = HttpLoggingInterceptor { logs += it }.apply { level = HttpLoggingInterceptor.Level.BODY }
        val client = OkHttpClient.Builder().addInterceptor(logger).addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(tokenResponse().toResponseBody()).build()
        }.build()
        exchangeCodexJsonRefreshToken("fake-sensitive-rt", client, json)
        assertEquals(emptyList<String>(), logs)
        assertTrue(client.interceptors.contains(logger))
    }

    @Test fun `redirected token endpoint is returned as failure rather than another destination`() = runBlocking {
        var count = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            count++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(307).message("Temporary Redirect")
                .header("Location", "https://example.invalid/token-collector").body("".toResponseBody()).build()
        }.build()
        try {
            exchangeCodexJsonRefreshToken("old-rt", client, json)
            throw AssertionError("Expected status error")
        } catch (e: CodexJsonImportException) {
            assertEquals(307, e.httpStatus)
            assertEquals(1, count)
        }
    }

    @Test fun `atomic credential bytes replace one complete file without leftover temporary file`() {
        val dir = Files.createTempDirectory("codex-json-atomic-").toFile()
        try {
            val file = File(dir, "accounts.enc").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            writeCodexCredentialBytesAtomically(file, byteArrayOf(4, 5, 6, 7))
            assertTrue(byteArrayOf(4, 5, 6, 7).contentEquals(file.readBytes()))
            assertEquals(listOf("accounts.enc"), dir.list()!!.toList())
        } finally { dir.deleteRecursively() }
    }

    @Test fun `failed atomic replacement leaves previous destination and no temporary fragments`() {
        val dir = Files.createTempDirectory("codex-json-atomic-fail-").toFile()
        try {
            val target = File(dir, "accounts.enc").apply { mkdir() }
            val sentinel = File(target, "previous").apply { writeText("still-here") }
            var failed = false
            try { writeCodexCredentialBytesAtomically(target, byteArrayOf(4, 5, 6)) } catch (_: Exception) { failed = true }
            assertTrue(failed)
            assertEquals("still-here", sentinel.readText())
            assertEquals(listOf("accounts.enc"), dir.list()!!.toList())
        } finally { dir.deleteRecursively() }
    }

    @Test fun `stop during HTTP body read cancels actual call and finishes promptly`() = runBlocking {
        val server = ServerSocket(0)
        val bodyStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val worker = thread(isDaemon = true, name = "codex-json-test-only") {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) { }
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\npartial".toByteArray())
                    output.flush()
                    bodyStarted.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                }
            } catch (e: Exception) { bodyStarted.completeExceptionally(e) }
        }
        val call = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/test").build())
        try {
            val job = launch(Dispatchers.IO) { awaitCodexJsonImportResponse(call).close() }
            withTimeout(3000) { bodyStarted.await() }
            job.cancel()
            withTimeout(3000) { job.join() }
            assertTrue(call.isCanceled())
        } finally { release.countDown(); server.close(); worker.join(2000) }
    }

    @Test fun `identity without stable user id cannot replace an already known user just by email`() {
        val old = oldAccount()
        val imported = mergeCodexJsonImportedAccount(listOf(old), verified(user = ""))
        assertNotEquals(old.id, imported.id)
        assertEquals("", imported.userId)
        assertTrue(imported.enabled)
        assertEquals(null, imported.usage)
    }

    @Test fun `unmatched imported identity cannot collide with an old upgraded legacy local id`() {
        val old = oldAccount(id = "one@example.invalid:account-one")
        val imported = mergeCodexJsonImportedAccount(listOf(old), verified(user = ""))
        assertNotEquals(old.id, imported.id)
        assertTrue(imported.id.isNotBlank())
        assertTrue(imported.enabled)
        assertEquals(null, imported.usage)
    }
}
