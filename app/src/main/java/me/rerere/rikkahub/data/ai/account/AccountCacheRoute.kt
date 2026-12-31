package me.rerere.rikkahub.data.ai.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

// v1062: order is the existing card preference, not a second list in sign-in order.
// The Android store supplies installation-specific, pool-specific opaque keys.
internal data class CacheRouteState(
    val enabled: Boolean = false,
    val order: String = "",
    val current: String? = null,
    val advance: Boolean = false,
    // v1072: a requested start, not evidence that this login has sent anything.
    val pending: String? = null,
    val beforePending: String? = null,
    val beforeCurrent: String? = null,
)

// v1072: only a locally issued request belonging to this exact login can advance its position.
internal class CacheLoginLifetime { var retired = false }

internal data class PreparedAccount(val key: String, val preceding: String?, val generation: Any)

/** One cursor per account pool. Never hold its monitor across a refresh, a send or a suspension. */
internal class AccountCacheRoute(
    initial: CacheRouteState = CacheRouteState(),
    private val keyFor: (String) -> String = { it },
    private val save: (CacheRouteState) -> Unit = {},
) {
    private val mutablePosition = MutableStateFlow(initial)
    val position = mutablePosition.asStateFlow()
    private val state get() = mutablePosition.value
    private var generation = Any()
    private var revision = Any()
    private var joinedFrom: Any? = null
    private var advancedFrom: Any? = null
    private val owners = mutableMapOf<String, CacheLoginLifetime>()
    // Latest live membership during a refresh only. Never persisted or used to reorder cards.
    private var liveKeys: Set<String>? = null

    private fun change(next: CacheRouteState, reset: Boolean = false) {
        if (next == state && !reset) return
        save(next)
        // Changing the adjacent cards is not an account switch: in-flight errors still count.
        if (reset || next.current != state.current || next.advance != state.advance || next.pending != state.pending) {
            advancedFrom = if (!reset && next.advance && !state.advance) generation else null
            generation = Any()
            joinedFrom = null
            if (reset) revision = Any()
        }
        mutablePosition.value = next
    }

    @Synchronized fun setEnabled(value: Boolean) {
        if (value != state.enabled) {
            liveKeys = null
            owners.clear()
            change(CacheRouteState(enabled = value, order = state.order), reset = true)
        }
    }

    // v1072: an explicitly sorted card already has an exact slot. For appended cards only,
    // retain unordered membership of the prefix before the cut, never another order. Keys are
    // opaque and sorted by hash, not by login. A missing hint identifies an older saved cursor.
    private fun beforeCut(list: List<String>, slot: Int, saved: String): String? {
        if (slot < 0) return null
        val fixed = saved.lineSequence().toHashSet()
        if (list[slot] in fixed) return null
        return list.take(slot).filterNot { it in fixed }.sorted().joinToString("\n")
    }

    // Only internal, installation-specific card keys are saved. A tap never calls the provider.
    @Synchronized fun selectStart(id: String, ids: List<String>, selectable: (Int) -> Boolean): Boolean {
        if (!state.enabled) return false
        val index = ids.indexOf(id)
        if (index < 0 || !selectable(index)) return false
        val keys = ids.map(keyFor)
        if (keys.distinct().size != keys.size) return false
        val key = keys[index]
        val target = key.takeUnless { it == state.current && !state.advance }
        val shown = orderedKeys(keys.toSet(), state.order)
        val start = shown.indexOf(key)
        val preceding = beforeCut(shown, start, state.order)
        val selected = if (target == null) {
            state.copy(pending = null, beforePending = null, beforeCurrent = preceding)
        } else state.copy(pending = target, beforePending = preceding)
        change(selected, reset = true)
        return true
    }

    @Synchronized fun reordered(order: String) {
        if (order != state.order) change(CacheRouteState(enabled = state.enabled, order = order), reset = true)
    }

    // Explicit login/import/removal replaces the owner of outstanding requests, not the card order.
    // Refreshing an expiring ticket within a request is intentionally NOT a new login here.
    @Synchronized fun loginReplaced(id: String) {
        // Retire only this login. An unrelated, already preparing login must remain valid.
        // An old preflight must not regain write access when it picks again.
        if (!state.enabled) return
        val changed = keyFor(id)
        owners.remove(changed)?.retired = true
        rowAppendedOrRemoved(changed)
    }

    // Codex can finish an explicit import by replacing a ticket in place: retire the
    // previous request's owner, but do not pretend that this row went to the tail.
    @Synchronized fun credentialsReplacedInPlace(id: String) {
        if (state.enabled) owners.remove(keyFor(id))?.retired = true
    }

    private fun rowAppendedOrRemoved(changed: String) {
        // A real remove-and-append can still leave the visible list identical, for example
        // when its last card is inserted after a now-missing start. This is not a refresh.
        fun adjust(key: String?, passed: String?): String? {
            if (key == null || passed == null || liveKeys?.contains(key) == true) return passed
            return passed.lineSequence().filterNot { it == changed }.joinToString("\n")
        }
        change(state.copy(beforeCurrent = adjust(state.current, state.beforeCurrent),
            beforePending = adjust(state.pending, state.beforePending)))
    }

    private fun orderedKeys(keys: Set<String>, ordering: String): List<String> {
        val ring = LinkedHashSet<String>()
        ordering.lineSequence().filterTo(ring) { it in keys }
        ring.addAll(keys)
        return ring.toList()
    }

    // Re-login can move a row to the end even when no drag took place. Use only the
    // successfully published identities. Preserve manual intent and outstanding calls.
    @Synchronized fun rowsChanged(before: List<String>, after: List<String>) {
        if (!state.enabled || before == after) return
        val latest = after.map(keyFor).toSet()
        liveKeys = latest.takeIf { it.size == after.size } ?: run { liveKeys = null; return }
        if (state.current == null && state.pending == null) return
        val shown = orderedKeys(latest, state.order)
        val prior by lazy { orderedKeys(before.map(keyFor).toSet(), state.order) }
        // Only a real change in visible order can move the cut. In-place credential changes
        // do not change it. Deletes retain relative order; re-logins and additions append.
        val retained by lazy {
            val indices = prior.withIndex().associate { it.value to it.index }
            val fixed = state.order.lineSequence().toHashSet()
            var last = -1
            shown.asSequence().filterNot { it in fixed }.takeWhile { key ->
                val previous = indices[key] ?: return@takeWhile false
                (previous > last).also { last = previous }
            }.toSet()
        }
        fun cut(key: String?, passed: String?): String? {
            if (key == null) return null
            val cards = if (key in latest) shown else prior
            val slot = cards.indexOf(key)
            if (slot < 0) return passed?.lineSequence()?.filter { it in retained }?.joinToString("\n")
            return beforeCut(cards, slot, state.order)
        }
        change(state.copy(beforeCurrent = cut(state.current, state.beforeCurrent),
            beforePending = cut(state.pending, state.beforePending)))
    }

    @Synchronized fun begin(preview: Boolean = false): CacheAttempt? =
        if (state.enabled) CacheAttempt(this, revision, preview, state) else null

    // v1080: asynchronous Codex status checks must respect manual selection and login replacement.
    @Synchronized internal fun inRevision(attempt: CacheAttempt) = state.enabled && attempt.revision === revision
    @Synchronized internal fun owns(attempt: CacheAttempt) = inRevision(attempt) && !attempt.preview &&
        attempt.owner?.retired == false && attempt.generation === generation

    @Synchronized internal fun pick(attempt: CacheAttempt, ids: List<String>, defer: Boolean,
        available: (Int) -> Boolean, livePreflight: Boolean = false): Int? {
        // Only a fresh read under the Codex repository's lock may rebind an UNISSUED
        // acquisition after a joined import. A user switch still invalidates the entire attempt.
        if (livePreflight && attempt.prepared != null && attempt.generation == null &&
            attempt.revision === revision && attempt.owner?.retired == true) attempt.owner = null
        attempt.prepared = null
        attempt.generation = null
        if (ids.isEmpty()) return null
        val keys = ids.map(keyFor)
        val counts = keys.groupingBy { it }.eachCount()
        val indices = keys.withIndex().filter { counts[it.value] == 1 }.associate { it.value to it.index }
        // Use card order; ignore removed rows, append new ones. Never guess between duplicate identities.
        // Requests already preparing when the user switched must not consume the new choice.
        val cursor = if (attempt.revision === revision) state else attempt.original
        val first = cursor.pending ?: cursor.current
        val preceding = if (cursor.pending != null) cursor.beforePending else cursor.beforeCurrent
        val ordering = if (indices.size == ids.size) cursor.order else ""
        val order = orderedKeys(indices.keys, ordering)
        val current = order.indexOf(first)
        val skip = cursor.pending == null && cursor.advance
        val start = if (current >= 0) current + if (skip) 1 else 0
            else if (first == null) 0
            else {
                // Visible order is two sections: restored dragged rows, then new rows. A restored
                // login can reappear before an appended target, never in its unsorted tail.
                val dragged = ordering.lineSequence().filter { it.isNotEmpty() }.distinct().toList()
                val savedSlot = dragged.indexOf(first)
                when {
                    savedSlot >= 0 -> dragged.take(savedSlot).count { it in indices }
                    preceding == null -> 0 // v1071: no saved slot for a removed, unsorted row
                    else -> {
                        val passed = preceding.lineSequence().toHashSet()
                        passed.addAll(dragged)
                        order.indexOfFirst { it !in passed }.coerceAtLeast(0)
                    }
                }
            }
        repeat(order.size) { offset ->
            val key = order[(start + offset) % order.size]
            val index = indices[key] ?: return@repeat
            if (!available(index)) return@repeat
            if (!attempt.preview && attempt.revision === revision && state.enabled && attempt.owner?.retired != true) {
                attempt.owner = owners.getOrPut(key) { CacheLoginLifetime() }
                val slot = (start + offset) % order.size
                attempt.prepared = PreparedAccount(key, beforeCut(order, slot, ordering), generation)
                if (!defer) acquired(attempt)
            }
            return index
        }
        return null
    }

    // v1072: do not persist a choice or display it as current while credentials are refreshing.
    // A second successful acquisition of the same generation can share this selection, not a later lap.
    private fun canCommit(item: PreparedAccount) = item.generation === generation ||
        (item.generation === advancedFrom && state.advance && state.current != item.key)

    private fun record(item: PreparedAccount, failed: Boolean) {
        val latest = liveKeys?.takeIf { item.key in it }?.let { orderedKeys(it, state.order) }
        val index = latest?.indexOf(item.key) ?: -1
        val preceding = if (latest == null) item.preceding else beforeCut(latest,index,state.order)
        change(state.copy(current = item.key, beforeCurrent = preceding,
            advance = failed, pending = null, beforePending = null))
    }

    @Synchronized internal fun acquired(attempt: CacheAttempt) {
        val item = attempt.prepared ?: return
        attempt.prepared = null
        if (!state.enabled || attempt.revision !== revision || attempt.owner?.retired != false) return
        if (canCommit(item)) {
            val before = generation
            record(item, failed = false)
            if (generation !== before) joinedFrom = item.generation
        } else if (item.generation !== joinedFrom || state.current != item.key || state.advance) return
        attempt.generation = generation
    }

    @Synchronized internal fun failed(attempt: CacheAttempt) {
        if (attempt.owner?.retired != false || attempt.revision !== revision) return
        val item = attempt.prepared
        if (item != null) {
            attempt.prepared = null
            if (state.enabled && canCommit(item)) record(item, failed = true)
            return
        }
        // A and A may both fail. Once A has advanced, no late failure can skip B, even after wrap.
        if (state.enabled && attempt.generation === generation) change(state.copy(advance = true))
    }
}

/** One per collection/request, never shared across concurrent callers. No retry loop here. */
internal class CacheAttempt(
    private val route: AccountCacheRoute,
    internal val revision: Any,
    internal val preview: Boolean,
    internal val original: CacheRouteState,
) {
    internal var generation: Any? = null
    internal var owner: CacheLoginLifetime? = null
    internal var prepared: PreparedAccount? = null
    fun pick(ids: List<String>, available: (Int) -> Boolean) = route.pick(this, ids, false, available)
    fun prepare(ids: List<String>, available: (Int) -> Boolean) = route.pick(this, ids, true, available)
    fun prepareLive(ids: List<String>, available: (Int) -> Boolean) =
        route.pick(this, ids, true, available, livePreflight = true)
    fun acquired() = route.acquired(this)
    fun failed() = route.failed(this)

    private suspend fun propagate(error: Throwable): Nothing {
        if (error is CancellationException || error !is Exception) throw error
        currentCoroutineContext().ensureActive()
        failed()
        throw error
    }

    suspend fun <T> execute(block: suspend () -> T): T = try {
        block()
    } catch (error: Exception) {
        propagate(error)
    }

    // Flow.catch excludes exceptions from the consumer (e.g. a local UI or persistence failure).
    fun <T> stream(block: suspend () -> Flow<T>): Flow<T> = flow { emitAll(block()) }.catch { propagate(it) }
}

/** Credential refresh is not a model send. Try each eligible login at most once, never on stop. */
internal suspend fun <T> CacheAttempt.acquireAvailable(
    rows: List<T>, ids: List<String>, exhausted: String,
    fresh: suspend (T) -> T, available: (Int) -> Boolean,
): T {
    val tried = mutableSetOf<Int>()
    var failure: Exception? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val index = prepare(ids) { it !in tried && available(it) } ?: break
        tried += index
        try {
            return fresh(rows[index]).also {
                currentCoroutineContext().ensureActive()
                acquired()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failed()
            failure = error
        }
    }
    throw failure ?: IllegalStateException(exhausted)
}
