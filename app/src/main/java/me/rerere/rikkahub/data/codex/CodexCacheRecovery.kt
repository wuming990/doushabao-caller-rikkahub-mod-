package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.account.AccountCacheRoute
import me.rerere.rikkahub.data.ai.account.CacheAttempt
import okhttp3.Call

/** v1080: only the Codex cache-mode pool uses a streak. Guard it with the same monitor as
 * the visible selection, never across a network operation or a suspended call. */
internal class CodexCacheRecovery(private val route: AccountCacheRoute) {
    private var series: Any? = null
    private var owner: Any? = null
    private var failures = 0
    private var outstanding: Probe? = null

    // No account text or credentials are stored in the streak. A superseded read cannot
    // contribute a quota receipt even when its response body was already in transit.
    internal class Probe(val attempt: CacheAttempt) {
        private var closed = false
        private var call: Call? = null
        private var scope: CoroutineScope? = null
        @Synchronized fun attach(request: Call, appScope: CoroutineScope): Boolean {
            if (closed) return false
            call = request
            scope = appScope
            return true
        }
        @Synchronized fun retire() {
            closed = true
            val request = call ?: return
            call = null
            scope?.launch(Dispatchers.IO) { request.cancel() }
        }
    }

    // One settlement per model collection, NOT per header, auth challenge or usage lookup.
    fun finish(attempt: CacheAttempt, failed: Boolean, needsCheck: Boolean): Probe? = synchronized(route) {
        if (!route.owns(attempt)) return null
        if (series !== attempt.generation || owner !== attempt.owner) {
            series = attempt.generation
            owner = attempt.owner
            failures = 0
        }
        outstanding?.retire()
        outstanding = null
        if (!failed) {
            failures = 0
            return null
        }
        failures++
        if (failures >= 3) {
            attempt.failed()
            return null
        }
        // Known exhaustion and definitive model rejection already travel through the
        // ordered account receipts. Only incomplete evidence needs a separate status GET.
        if (!needsCheck) return null
        Probe(attempt).also { outstanding = it }
    }

    // The original retry delay is over as soon as the provider starts the next generation.
    // Do not extend the deadline to its later credential acquisition or HTTP send.
    fun beginGeneration(): CacheAttempt? = synchronized(route) {
        outstanding?.retire()
        outstanding = null
        route.begin()
    }

    fun active(probe: Probe): Boolean = synchronized(route) {
        outstanding === probe && route.owns(probe.attempt)
    }

    fun release(probe: Probe) = synchronized(route) {
        if (outstanding === probe) outstanding = null
    }
}

internal fun CodexUsageSnapshot?.sufficientForFailure(): Boolean {
    val now = System.currentTimeMillis() / 1000
    fun CodexUsageWindow.current() = usedPercent.isFinite() && usedPercent >= 0 && (resetsAt == null || resetsAt > now)
    val reported = listOfNotNull(this?.primary, this?.secondary).filter { it.current() }
    return reported.any { it.usedPercent >= 100 } || reported.size == 2
}

// Model headers may give a relative reset time, while the usage page supplies an absolute
// second. A one-second skew must not undo confirmed exhaustion in either direction. A manual
// refresh remains authoritative and expired windows keep their existing reset behavior.
internal fun mergeCodexCacheUsage(old: CodexUsageSnapshot?, fresh: CodexUsageSnapshot?): CodexUsageSnapshot? {
    val merged = mergeCodexAgentUsage(old, fresh) ?: return null
    if (old == null || fresh == null) return merged
    val now = System.currentTimeMillis() / 1000
    fun full(window: CodexUsageWindow?) = window != null && window.usedPercent.isFinite() &&
        window.usedPercent >= 100 && (window.resetsAt == null || window.resetsAt > now)
    fun pick(a: CodexUsageWindow?, b: CodexUsageWindow?, fallback: CodexUsageWindow?): CodexUsageWindow? {
        // Keep the completed metadata (a partial header often omits reset_at). Override
        // only when a different reset second would otherwise hide active exhaustion.
        // Missing timestamps belong to the old merger: it knows when the receipt was
        // observed, even if persistence was delayed until after the known reset.
        if (a?.resetsAt == null || b?.resetsAt == null || a.resetsAt == b.resetsAt || full(fallback)) return fallback
        val exhausted = when {
            full(a) -> a
            full(b) -> b
            else -> return fallback
        }
        return exhausted.copy(windowMinutes = exhausted.windowMinutes ?: fallback?.windowMinutes)
    }
    val primary = pick(old.primary, fresh.primary, merged.primary)
    val secondary = pick(old.secondary, fresh.secondary, merged.secondary)
    return merged.copy(primary = primary, secondary = secondary,
        primaryObservedAt = when {
            primary == merged.primary -> merged.primaryObservedAt
            full(fresh.primary) -> fresh.primaryObservedAt ?: fresh.updatedAt
            else -> old.primaryObservedAt ?: old.updatedAt
        },
        secondaryObservedAt = when {
            secondary == merged.secondary -> merged.secondaryObservedAt
            full(fresh.secondary) -> fresh.secondaryObservedAt ?: fresh.updatedAt
            else -> old.secondaryObservedAt ?: old.updatedAt
        })
}

// Only enrich the windows actually present on THIS response. A prior percentage is not
// evidence for an omitted window. Never attach a reset that had already occurred at arrival.
internal fun CodexUsageSnapshot.withObservedDeadlines(known: CodexUsageSnapshot?): CodexUsageSnapshot {
    if (known == null) return this
    fun timed(window: CodexUsageWindow?, prior: CodexUsageWindow?, observed: Long): CodexUsageWindow? {
        if (window == null || window.resetsAt != null) return window
        val reset = prior?.resetsAt ?: return window
        if (window.windowMinutes != null && prior.windowMinutes != null && window.windowMinutes != prior.windowMinutes) return window
        return if (observed / 1000 < reset) window.copy(resetsAt = reset) else window
    }
    return copy(primary = timed(primary,known.primary,primaryObservedAt ?: updatedAt),
        secondary = timed(secondary,known.secondary,secondaryObservedAt ?: updatedAt))
}
