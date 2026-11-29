package me.rerere.rikkahub.data.codex

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1052: fake credentials only; missing wrappers, swallowed cancellation or secret-bearing errors must fail. */
class CodexJsonImportTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun `official auth tokens are found without trusting supplied identity`() {
        val entries = parseCodexJsonImports("""{"auth_mode":"chatgpt","OPENAI_API_KEY":null,"tokens":{"id_token":"untrusted-id","access_token":"old-access","refresh_token":"rt-one","account_id":"untrusted-account"},"last_refresh":"2026-11-28T00:00:00Z"}""", json)
        assertEquals(1, entries.size)
        assertEquals("rt-one", entries.single().refreshToken)
        assertEquals(null, entries.single().error)
    }

    @Test fun `flat exported account is accepted`() {
        assertEquals("rt-flat", parseCodexJsonImports("""{"type":"codex","email":"display@example.invalid","refresh_token":"rt-flat","expired":"2026-11-29"}""", json).single().refreshToken)
    }

    @Test fun `batch preserves source order across wrappers`() {
        val entries = parseCodexJsonImports("""[{"refresh_token":"rt-a"},{"tokens":{"refresh_token":"rt-b"}},{"token":{"refresh_token":"rt-c"}}]""", json)
        assertEquals(listOf("rt-a", "rt-b", "rt-c"), entries.map { it.refreshToken })
    }

    @Test fun `accounts wrapper supports multiple accounts`() {
        assertEquals(listOf("rt-a", "rt-b"), parseCodexJsonImports("""{"accounts":[{"refresh_token":"rt-a"},{"tokens":{"refresh_token":"rt-b"}}]}""", json).map { it.refreshToken })
    }

    @Test fun `byte order mark and outer whitespace are harmless`() {
        assertEquals("rt-a", parseCodexJsonImports(" \n\uFEFF {\"refresh_token\":\" rt-a \"} \n", json).single().refreshToken)
    }

    @Test fun `duplicate entries retain source positions for explicit per-item reporting`() {
        assertEquals(listOf("rt-a", "rt-a", "rt-b"), parseCodexJsonImports("""[{"refresh_token":"rt-a"},{"tokens":{"refresh_token":"rt-a"}},{"refresh_token":"rt-b"}]""", json).map { it.refreshToken })
    }

    @Test fun `camel case exported refresh token is accepted`() {
        assertEquals("rt-a", parseCodexJsonImports("""{"refreshToken":"rt-a"}""", json).single().refreshToken)
    }

    @Test fun `empty input is not a successful zero-account import`() {
        assertEquals(CodexJsonImportError.EMPTY_INPUT, parseCodexJsonImports(" \n", json).single().error)
    }

    @Test fun `empty collection reports that no account was found`() {
        assertEquals(CodexJsonImportError.EMPTY_INPUT, parseCodexJsonImports("[]", json).single().error)
    }

    @Test fun `incomplete JSON reports format error without the pasted secret`() {
        val entry = parseCodexJsonImports("{\"refresh_token\":\"secret-never-print", json).single()
        assertEquals(CodexJsonImportError.INVALID_JSON, entry.error)
        assertFalse(entry.toString().contains("secret-never-print"))
    }

    @Test fun `api key is not mistaken for a ChatGPT account credential`() {
        assertEquals(CodexJsonImportError.MISSING_REFRESH_TOKEN, parseCodexJsonImports("""{"auth_mode":"apikey","OPENAI_API_KEY":"fake-not-a-real-key"}""", json).single().error)
    }

    @Test fun `blank token is rejected`() {
        assertEquals(CodexJsonImportError.MISSING_REFRESH_TOKEN, parseCodexJsonImports("""{"refresh_token":"  "}""", json).single().error)
    }

    @Test fun `numeric token is not converted to credential text`() {
        assertEquals(CodexJsonImportError.MISSING_REFRESH_TOKEN, parseCodexJsonImports("""{"refresh_token":123}""", json).single().error)
    }

    @Test fun `unsupported items do not discard good batch entries`() {
        val entries = parseCodexJsonImports("""[{"refresh_token":"rt-a"},false,null,{"refresh_token":"rt-b"}]""", json)
        assertEquals(4, entries.size)
        assertEquals("rt-a", entries[0].refreshToken)
        assertEquals(CodexJsonImportError.UNSUPPORTED_FORMAT, entries[1].error)
        assertEquals(CodexJsonImportError.UNSUPPORTED_FORMAT, entries[2].error)
        assertEquals("rt-b", entries[3].refreshToken)
    }

    @Test fun `entries never stringify credentials`() {
        assertFalse(parseCodexJsonImports("""{"refresh_token":"fake-sensitive-rt"}""", json).single().toString().contains("fake-sensitive-rt"))
    }

    @Test fun `batch success reports progress and account labels`() = runBlocking {
        val seen = mutableListOf<String>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val report = runCodexJsonImport("""[{"refresh_token":"rt-a"},{"refresh_token":"rt-b"}]""", json, { rt -> seen += rt; "account-$rt" }, { done, total -> progress += done to total })
        assertEquals(listOf("rt-a", "rt-b"), seen)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progress)
        assertEquals(2, report.successCount)
        assertEquals(0, report.failureCount)
        assertEquals(listOf("account-rt-a", "account-rt-b"), report.items.map { it.accountLabel })
    }

    @Test fun `one bad entry does not prevent later valid account import`() = runBlocking {
        val seen = mutableListOf<String>()
        val report = runCodexJsonImport("""[{"refresh_token":"rt-a"},{},{"refresh_token":"rt-c"}]""", json, { rt -> seen += rt; "account" }, { _, _ -> })
        assertEquals(listOf("rt-a", "rt-c"), seen)
        assertEquals(2, report.successCount)
        assertEquals(1, report.failureCount)
        assertEquals(listOf(1, 2, 3), report.items.map { it.position })
        assertEquals(CodexJsonImportError.MISSING_REFRESH_TOKEN, report.items[1].error)
    }

    @Test fun `HTTP failure is reported without server content and import proceeds`() = runBlocking {
        val report = runCodexJsonImport("""[{"refresh_token":"rt-a"},{"refresh_token":"rt-b"}]""", json, { rt ->
            if (rt == "rt-a") throw CodexJsonImportException(CodexJsonImportError.REFRESH_FAILED, 401)
            "ok@example.invalid"
        }, { _, _ -> })
        assertEquals(1, report.successCount)
        assertEquals(CodexJsonImportError.REFRESH_FAILED, report.items[0].error)
        assertEquals(401, report.items[0].httpStatus)
        assertEquals(null, report.items[0].accountLabel)
    }

    @Test fun `network exception text never reaches import report`() = runBlocking {
        val report = runCodexJsonImport("""{"refresh_token":"rt-a"}""", json, { throw IOException("secret-in-server-text") }, { _, _ -> })
        assertEquals(CodexJsonImportError.NETWORK_FAILED, report.items.single().error)
        assertFalse(report.items.single().toString().contains("secret-in-server-text"))
    }

    @Test fun `unknown exception text never reaches import report`() = runBlocking {
        val report = runCodexJsonImport("""{"refresh_token":"rt-a"}""", json, { throw IllegalArgumentException("secret-in-parse-text") }, { _, _ -> })
        assertEquals(CodexJsonImportError.UNKNOWN, report.items.single().error)
        assertFalse(report.items.single().toString().contains("secret-in-parse-text"))
    }

    @Test fun `stopping must not import next account`() = runBlocking {
        val seen = mutableListOf<String>()
        var stopped = false
        try {
            runCodexJsonImport("""[{"refresh_token":"rt-a"},{"refresh_token":"rt-b"}]""", json, { rt ->
                seen += rt
                throw CancellationException("user-stop")
            }, { _, _ -> })
        } catch (e: CancellationException) {
            stopped = true
            assertEquals("user-stop", e.message)
        }
        assertTrue(stopped)
        assertEquals(listOf("rt-a"), seen)
    }

    @Test fun `cancellation after saved first account prevents second account`() {
        val seen = mutableListOf<String>()
        try {
            runBlocking {
                runCodexJsonImport("""[{"refresh_token":"rt-a"},{"refresh_token":"rt-b"}]""", json, { rt -> seen += rt; "saved" }, { done, _ ->
                    if (done == 1) currentCoroutineContext().cancel(CancellationException("user-stop"))
                })
            }
        } catch (_: CancellationException) {
        }
        assertEquals(listOf("rt-a"), seen)
    }

    @Test fun `duplicate successful entry has its own source result without exchanging again`() = runBlocking {
        val called = mutableListOf<String>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val report = runCodexJsonImport("""[{"refresh_token":"rt-a"},{"refresh_token":"rt-a"},{},{"refresh_token":"rt-b"}]""", json, { rt -> called += rt; "account-$rt" }, { done, count -> progress += done to count })
        assertEquals(listOf("rt-a", "rt-b"), called)
        assertEquals(listOf(1, 2, 3, 4), report.items.map { it.position })
        assertEquals(listOf(0 to 4, 1 to 4, 2 to 4, 3 to 4, 4 to 4), progress)
        assertEquals(2, report.successCount)
        assertEquals(1, report.failureCount)
        assertEquals(1, report.items.size - report.successCount - report.failureCount)
    }

    @Test fun `duplicate failed credential is reported without retrying uncertain rotation`() = runBlocking {
        var calls = 0
        val report = runCodexJsonImport("""[{"refresh_token":"rt-a"},{"refresh_token":"rt-a"}]""", json, { calls++; throw IOException("fake unknown response") }, { _, _ -> })
        assertEquals(1, calls)
        assertEquals(listOf(1, 2), report.items.map { it.position })
        assertEquals(0, report.successCount)
        assertEquals(1, report.failureCount)
        assertEquals(1, report.items.size - report.successCount - report.failureCount)
    }
}
