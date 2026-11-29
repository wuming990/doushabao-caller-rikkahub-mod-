package me.rerere.rikkahub.data.codex

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal enum class CodexJsonImportError {
    EMPTY_INPUT,
    INVALID_JSON,
    MISSING_REFRESH_TOKEN,
    UNSUPPORTED_FORMAT,
    REFRESH_FAILED,
    INVALID_TOKEN_RESPONSE,
    IDENTITY_FAILED,
    STORAGE_FAILED,
    NETWORK_FAILED,
    ACCOUNT_CHANGED,
    UNKNOWN,
}

internal class CodexJsonImportException(
    val kind: CodexJsonImportError,
    val httpStatus: Int? = null,
) : Exception("Codex import failed: ${kind.name}" + (httpStatus?.let { " (HTTP $it)" } ?: ""))

// Keep credentials out of an accidental toString().
internal class CodexJsonImportEntry(
    val refreshToken: String? = null,
    val error: CodexJsonImportError? = null,
)

internal data class CodexJsonImportItem(
    val position: Int,
    val accountLabel: String? = null,
    val error: CodexJsonImportError? = null,
    val httpStatus: Int? = null,
    val duplicateOf: Int? = null,
)

internal class CodexJsonImportReport(val items: List<CodexJsonImportItem>) {
    val successCount: Int get() = items.count { it.duplicateOf == null && it.error == null }
    val failureCount: Int get() = items.count { it.duplicateOf == null && it.error != null }
    val duplicateCount: Int get() = items.count { it.duplicateOf != null }
}

internal fun parseCodexJsonImports(input: String, json: Json): List<CodexJsonImportEntry> {
    val text = input.trim().removePrefix("\uFEFF").trim()
    fun error(kind: CodexJsonImportError) = CodexJsonImportEntry(error = kind)
    if (text.isEmpty()) return listOf(error(CodexJsonImportError.EMPTY_INPUT))

    val root = try {
        json.parseToJsonElement(text)
    } catch (_: Exception) {
        return listOf(error(CodexJsonImportError.INVALID_JSON))
    }

    val entries = mutableListOf<CodexJsonImportEntry>()
    fun addToken(value: String?) {
        val token = value?.trim()
        entries += if (token.isNullOrEmpty()) {
            error(CodexJsonImportError.MISSING_REFRESH_TOKEN)
        } else {
            CodexJsonImportEntry(refreshToken = token)
        }
    }

    fun visit(element: JsonElement) {
        when (element) {
            is JsonArray -> element.forEach(::visit)
            is JsonObject -> {
                val refreshFields = listOfNotNull(element["refresh_token"], element["refreshToken"])
                val refreshToken = refreshFields.asSequence()
                    .mapNotNull { value ->
                        (value as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                            ?.trim()
                    }
                    .firstOrNull { it.isNotEmpty() }

                when {
                    refreshToken != null -> addToken(refreshToken)
                    refreshFields.isNotEmpty() -> entries += error(CodexJsonImportError.MISSING_REFRESH_TOKEN)
                    element["tokens"] is JsonObject || element["tokens"] is JsonArray -> visit(element.getValue("tokens"))
                    element["token"] is JsonObject || element["token"] is JsonArray -> visit(element.getValue("token"))
                    element["accounts"] is JsonArray -> visit(element.getValue("accounts"))
                    else -> entries += error(CodexJsonImportError.MISSING_REFRESH_TOKEN)
                }
            }
            is JsonPrimitive -> {
                if (element.isString) addToken(element.contentOrNull)
                else entries += error(CodexJsonImportError.UNSUPPORTED_FORMAT)
            }
        }
    }

    visit(root)
    if (entries.isEmpty()) return listOf(error(CodexJsonImportError.EMPTY_INPUT))

    // v1052: extract only explicit refresh credentials; ignore supplied identity, access tokens, and endpoints.
    // v1052: preserve source positions; the runner reuses one exchange result for repeated RTs.
    return entries
}

internal suspend fun runCodexJsonImport(
    input: String,
    json: Json,
    importOne: suspend (String) -> String,
    onProgress: suspend (Int, Int) -> Unit,
): CodexJsonImportReport {
    val entries = parseCodexJsonImports(input, json)
    val results = ArrayList<CodexJsonImportItem>(entries.size)
    val processed = HashMap<String, CodexJsonImportItem>()
    currentCoroutineContext().ensureActive()
    onProgress(0, entries.size)
    currentCoroutineContext().ensureActive()

    entries.forEachIndexed { index, entry ->
        currentCoroutineContext().ensureActive()
        val position = index + 1
        val item = if (entry.error != null) {
            currentCoroutineContext().ensureActive()
            CodexJsonImportItem(position, error = entry.error)
        } else if (processed.containsKey(entry.refreshToken!!)) {
            processed.getValue(entry.refreshToken!!).let { first ->
                first.copy(position = position, duplicateOf = first.position)
            }
        } else {
            try {
                CodexJsonImportItem(position, accountLabel = importOne(entry.refreshToken!!))
            } catch (e: CancellationException) {
                // v1052: cancellation is control flow; never report a user stop as an account failure.
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                when (e) {
                    is CodexJsonImportException -> CodexJsonImportItem(position, error = e.kind, httpStatus = e.httpStatus)
                    is IOException -> CodexJsonImportItem(position, error = CodexJsonImportError.NETWORK_FAILED)
                    else -> CodexJsonImportItem(position, error = CodexJsonImportError.UNKNOWN)
                }
            }
        }
        if (entry.refreshToken != null && item.duplicateOf == null) processed[entry.refreshToken] = item
        results += item
        onProgress(position, entries.size)
        currentCoroutineContext().ensureActive()
    }

    return CodexJsonImportReport(results)
}
