package me.rerere.rikkahub.data.codex

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.common.http.await
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// v1053: openai/codex 3d86e43, ChatGptApi backend format (not the app-server JSON-RPC format).
private const val RESET_PATH = "${CodexAccountRepository.CODEX_BASE_URL}/wham/rate-limit-reset-credits"
@Serializable internal data class CodexResetAttempt(val requestId: String, val creditId: String?, val ownerKey: String? = null)
@Serializable internal enum class CodexResetOutcome { RESET, NOTHING_TO_RESET, NO_CREDIT, ALREADY_REDEEMED }
@Serializable internal data class CodexResetReceipt(val attempt: CodexResetAttempt, val outcome: CodexResetOutcome? = null)
internal data class CodexResetCard(val id: String, val title: String?, val description: String?, val type: String?, val expiresAt: Long?)
internal data class CodexResetWallet(val availableCount: Int?, val cards: List<CodexResetCard> = emptyList(), val allowUnspecified: Boolean = false, val ownerKey: String? = null)
internal class CodexResetException(val httpStatus: Int? = null) : IOException(httpStatus?.let { "Codex HTTP $it" } ?: "Codex reset status unavailable")

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
private fun JsonObject.count() = (this["available_count"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
private suspend fun resetJson(client: OkHttpClient, json: Json, request: Request): JsonObject = withContext(Dispatchers.IO) {
    client.newCall(request).await().use { response ->
        if (!response.isSuccessful) throw CodexResetException(response.code)
        json.parseToJsonElement(response.body.string()) as? JsonObject ?: throw CodexResetException()
    }
}
internal suspend fun fetchCodexResetWallet(client: OkHttpClient, json: Json, headers: Headers): CodexResetWallet {
    fun get(url: String) = Request.Builder().url(url).headers(headers).get().build()
    val usage = resetJson(client, json, get("${CodexAccountRepository.CODEX_BASE_URL}/wham/usage"))
    val summary = (usage["rate_limit_reset_credits"] as? JsonObject)?.count()
    if (summary == null || summary == 0) return CodexResetWallet(summary)
    val details = try { resetJson(client, json, get(RESET_PATH)) } catch (e: CancellationException) {
        throw e
    } catch (e: CodexResetException) {
        if (e.httpStatus == 401 || e.httpStatus == 403) throw e
        return CodexResetWallet(summary, allowUnspecified = true)
    } catch (_: IOException) { return CodexResetWallet(summary, allowUnspecified = true) }
      catch (_: kotlinx.serialization.SerializationException) { return CodexResetWallet(summary, allowUnspecified = true) }
    val total = details.count() ?: summary
    if (total == 0) return CodexResetWallet(0)
    val rows = details["credits"] as? JsonArray ?: return CodexResetWallet(total, allowUnspecified = true)
    val now = Instant.now().epochSecond
    val cards = rows.mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        val id = row.text("id") ?: return@mapNotNull null
        if (row.text("status") != "available") return@mapNotNull null
        val expiry = when (val raw = row["expires_at"]) {
            null, JsonNull -> null
            else -> try { Instant.parse((raw as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null).epochSecond }
                catch (_: java.time.DateTimeException) { return@mapNotNull null }
        }
        if (expiry != null && expiry <= now) return@mapNotNull null
        CodexResetCard(id, row.text("title"), row.text("description"), row.text("reset_type"), expiry)
    }.distinctBy { it.id }.sortedWith(compareBy({ it.expiresAt ?: Long.MAX_VALUE }, { it.id }))
    return CodexResetWallet(total, cards, allowUnspecified = rows.isEmpty())
}
internal suspend fun consumeCodexReset(client: OkHttpClient, json: Json, headers: Headers, attempt: CodexResetAttempt): CodexResetOutcome {
    val data = buildJsonObject {
        put("redeem_request_id", attempt.requestId)
        attempt.creditId?.let { put("credit_id", it) }
    }
    val result = resetJson(client, json, Request.Builder().url("$RESET_PATH/consume").headers(headers)
        .post(data.toString().toRequestBody("application/json".toMediaType())).build())
    return when (result.text("code")) {
        "reset" -> CodexResetOutcome.RESET
        "nothing_to_reset" -> CodexResetOutcome.NOTHING_TO_RESET
        "no_credit" -> CodexResetOutcome.NO_CREDIT
        "already_redeemed" -> CodexResetOutcome.ALREADY_REDEEMED
        else -> throw CodexResetException()
    }
}
