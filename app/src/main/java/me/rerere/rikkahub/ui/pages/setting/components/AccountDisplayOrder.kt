package me.rerere.rikkahub.ui.pages.setting.components

import java.security.MessageDigest

internal enum class DisplayPool { Codex, Gemini, Grok }

// v1054: account IDs can be an email or legacy credential fragment. Persist only opaque keys.
internal fun displayKey(localSalt: String, pool: DisplayPool, id: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    // Feed code units directly: charset encoders can replace unpaired surrogates.
    for (char in "$localSalt\u0000${pool.name}\u0000$id") {
        digest.update((char.code ushr 8).toByte())
        digest.update(char.code.toByte())
    }
    val bytes = digest.digest()
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (b in bytes) { val v = b.toInt() and 255; append(hex[v ushr 4]); append(hex[v and 15]) }
    }
}

// Never sort or mutate the repository list: its indices are the live routing order.
internal fun displayedIds(live: List<String>, saved: String): List<String> {
    val remaining = live.toCollection(LinkedHashSet())
    return buildList {
        saved.lineSequence().forEach { if (remaining.remove(it)) add(it) }
        addAll(remaining)
    }
}

internal fun droppedOrder(shown: List<String>, from: Int, to: Int): String? {
    if (from == to || from !in shown.indices || to !in shown.indices) return null
    return shown.toMutableList().apply { add(to, removeAt(from)) }.joinToString("\n")
}

// A positional suffix would give a surviving record the identity of its removed namesake.
// Null means render the entire original list, but do not persist a guessed identity.
internal fun accountRowKeys(localSalt: String, pool: DisplayPool, ids: List<String>): List<String>? {
    if (ids.toSet().size != ids.size) return null
    val keys = ids.map { displayKey(localSalt, pool, it) }
    return keys.takeIf { it.toSet().size == it.size }
}

internal data class CardDrag(
    val owner: String, val base: String, val raw: List<String>, val initial: List<String>,
    val shown: List<String> = initial,
) {
    fun over(from: String, to: String): CardDrag {
        if (from != owner) return this
        val moved = droppedOrder(shown, shown.indexOf(from), shown.indexOf(to)) ?: return this
        return copy(shown = moved.lines())
    }

    fun finish(currentPreference: String, currentIds: List<String>, sameCardData: Boolean = true): String? =
        if (!sameCardData || base != currentPreference || raw != currentIds || shown == initial) null else shown.joinToString("\n")
}

// Preserve the existing bulk path for healthy pools. Damaged duplicate identities must not be
// refreshed by ID; each unambiguous row is still refreshed (including ones after a failed row).
internal suspend fun refreshDisplayedAccounts(ids: () -> List<String>, all: suspend () -> Unit, one: suspend (String) -> Unit) {
    val initial = ids()
    if (initial.distinct().size == initial.size) { all(); return }
    for ((id, occurrences) in initial.groupingBy { it }.eachCount()) {
        if (occurrences != 1 || ids().count { it == id } != 1) continue
        try { one(id) } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) { }
    }
}
