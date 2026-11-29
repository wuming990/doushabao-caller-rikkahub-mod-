package me.rerere.rikkahub.data.codex

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor

// v1052: only tokens returned by the existing OpenAI token endpoint enter this type.
// Decoding their claims extracts identity; decoding an imported JWT would NOT verify it.
internal class CodexJsonVerifiedTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val identity: CodexIdentity,
)

internal fun parseCodexJsonTokenResponse(
    body: String,
    originalRefreshToken: String,
    json: Json,
    nowMillis: Long = System.currentTimeMillis(),
): CodexJsonVerifiedTokens {
    val token = try {
        json.parseToJsonElement(body) as? JsonObject
            ?: throw CodexJsonImportException(CodexJsonImportError.INVALID_TOKEN_RESPONSE)
    } catch (e: CodexJsonImportException) {
        throw e
    } catch (_: Exception) {
        throw CodexJsonImportException(CodexJsonImportError.INVALID_TOKEN_RESPONSE)
    }
    fun string(key: String): String? = (token[key] as? JsonPrimitive)
        ?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val accessToken = string("access_token")
        ?: throw CodexJsonImportException(CodexJsonImportError.INVALID_TOKEN_RESPONSE)
    val identity = try {
        // OpenAI may omit an id_token on refresh. A server-issued access JWT also carries identity.
        parseCodexIdentity(string("id_token") ?: accessToken, json).also {
            if (it.accountId.isBlank() || (it.userId.isBlank() && it.email.isBlank())) {
                throw CodexJsonImportException(CodexJsonImportError.IDENTITY_FAILED)
            }
        }
    } catch (_: Exception) {
        throw CodexJsonImportException(CodexJsonImportError.IDENTITY_FAILED)
    }
    val expiresIn = (token["expires_in"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        ?.takeIf { it > 0 && it <= (Long.MAX_VALUE - nowMillis) / 1000 }
    val jwtExpiry = if (expiresIn == null) runCatching {
        val parts = accessToken.split('.')
        if (parts.size != 3) return@runCatching null
        val claims = json.parseToJsonElement(Base64.getUrlDecoder().decode(parts[1]).decodeToString()) as? JsonObject
        (claims?.get("exp") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?.takeIf { it > 0 && it <= Long.MAX_VALUE / 1000 }?.times(1000)
    }.getOrNull() else null
    return CodexJsonVerifiedTokens(
        accessToken = accessToken,
        refreshToken = string("refresh_token") ?: originalRefreshToken,
        expiresAt = expiresIn?.let { nowMillis + it * 1000 } ?: jwtExpiry ?: (nowMillis + 3_600_000L),
        identity = identity,
    )
}

internal fun findCodexJsonImportedAccount(
    current: List<CodexAccount>,
    identity: CodexIdentity,
): CodexAccount? = current.firstOrNull {
    it.chatgptAccountId == identity.accountId &&
        if (it.userId.isNotBlank()) {
            // v1052: email fallback is only for an OLD record lacking a stable ID, never to erase a known ID.
            identity.userId.isNotBlank() && it.userId == identity.userId
        } else {
            it.email.isNotBlank() && identity.email.isNotBlank() && it.email.equals(identity.email, ignoreCase = true)
        }
}

internal fun mergeCodexJsonImportedAccount(
    current: List<CodexAccount>,
    verified: CodexJsonVerifiedTokens,
): CodexAccount {
    val identity = verified.identity
    val existing = findCodexJsonImportedAccount(current, identity)
    val baseId = "${identity.userId.ifBlank { identity.email.lowercase(Locale.ROOT) }}:${identity.accountId}"
    val localId = existing?.id ?: generateSequence(baseId) { "$baseId:import-${UUID.randomUUID()}" }
        .first { candidate -> current.none { it.id == candidate } }
    return CodexAccount(
        id = localId,
        userId = identity.userId,
        name = identity.name.ifBlank { identity.email.ifBlank { "OpenAI" } },
        email = identity.email,
        chatgptAccountId = identity.accountId,
        accessToken = verified.accessToken,
        refreshToken = verified.refreshToken,
        expiresAt = verified.expiresAt,
        enabled = existing?.enabled ?: true,
        tokenStatus = CodexTokenStatus.AVAILABLE,
        usage = existing?.usage,
    )
}

internal suspend fun exchangeCodexJsonRefreshToken(
    refreshToken: String,
    client: OkHttpClient,
    json: Json,
): CodexJsonVerifiedTokens = withContext(Dispatchers.IO) {
    currentCoroutineContext().ensureActive()
    // v1052: clone ONLY this import's client; ordinary Codex/OAuth/chat logging and retries stay unchanged.
    // A refresh may rotate RT, so do not resend it automatically or forward it through a redirect.
    val importClient = client.newBuilder().apply {
        interceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
        networkInterceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
    }.cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    val call = importClient.newCall(
        Request.Builder()
            .url(CodexOAuthManager.TOKEN_URL)
            .post(FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", CodexOAuthManager.CLIENT_ID)
                .add("refresh_token", refreshToken)
                .add("scope", CodexOAuthManager.REFRESH_SCOPES)
                .build())
            .build()
    )
    awaitCodexJsonImportResponse(call).use { response ->
        if (!response.isSuccessful) {
            throw CodexJsonImportException(CodexJsonImportError.REFRESH_FAILED, response.code)
        }
        parseCodexJsonTokenResponse(response.body.string(), refreshToken, json)
    }
}

// v1052: cancellation covers both waiting for headers AND reading the response body; no shared await changes.
internal suspend fun awaitCodexJsonImportResponse(call: Call): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (!continuation.isActive) {
                response.close()
                return
            }
            try {
                val detached = response.use { original ->
                    val contentType = original.body.contentType()
                    val body = original.body.string()
                    original.newBuilder().body(body.toResponseBody(contentType)).build()
                }
                continuation.resume(detached) { _, value, _ -> value.close() }
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        }
    })
}

// v1052: the existing encrypted bytes/key/path are unchanged; old bytes are replaced only after full write+sync.
internal fun writeCodexCredentialBytesAtomically(file: File, bytes: ByteArray) {
    val directory = file.absoluteFile.parentFile ?: throw IOException("Credential directory unavailable")
    val temporary = File.createTempFile("codex-credentials-", ".tmp", directory)
    try {
        FileOutputStream(temporary).use { output -> output.write(bytes); output.fd.sync() }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
