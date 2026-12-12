package me.rerere.rikkahub.data.repository

import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

/** Regex is evaluated by the already shipped interruptible runtime, not Android's uninterruptible native matcher.
 * Only text and pattern literals enter JS, without file/network bindings. Earlier matches survive timeout. */
internal suspend fun matchRemoteRegex(
    query: String, ignoreCase: Boolean, text: String, maxResults: Int,
    timeoutMillis: Long, hit: (Int) -> Unit,
): Boolean {
    if (timeoutMillis <= 0) return false
    return try {
        withTimeoutOrNull(timeoutMillis) {
            quickJs(Dispatchers.Default) {
                evaluationTimeoutMillis = timeoutMillis
                function("__lineMatched") { args -> hit((args[0] as Number).toInt()) }
                evaluate<Boolean>("""
                    (() => {
                        const regex = new RegExp(${JsonPrimitive(query)}, ${JsonPrimitive(if (ignoreCase) "i" else "")});
                        const lines = ${JsonPrimitive(text)}.split(/\r\n|\n|\r/);
                        let count = 0;
                        for (let i = 0; i < lines.length && count < $maxResults; i++) {
                            if (regex.test(lines[i])) { __lineMatched(i + 1); count++; }
                        }
                        return true;
                    })()
                """.trimIndent())
            }
        } ?: false
    } catch (_: QuickJsInterruptedException) {
        false
    }
}
