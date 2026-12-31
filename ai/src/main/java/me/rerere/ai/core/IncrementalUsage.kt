package me.rerere.ai.core

import kotlinx.serialization.Serializable

/** Only per-reply counters are saved. No model text, connection identifiers or login data. */
@Serializable
data class IncrementalUsage(val requests: Int = 0, val hits: Int = 0, val savedBytes: Long = 0L)

/** Scoped to one step, including its retries. Never retained by a shared provider. */
class IncrementalMeter(base: IncrementalUsage? = null) {
    @Volatile private var totals = base ?: IncrementalUsage()
    fun snapshot() = totals.takeIf { it.requests > 0 }

    // v1096: per-attempt local labels. Never hold a transcript, account, cache key or URL.
    private val submissions = arrayListOf<String>()
    @Synchronized fun position(): Int = submissions.size
    @Synchronized fun since(start: Int): List<String> = submissions.drop(start)
    @Synchronized fun submitted(): Attempt = submitted("P")
    @Synchronized fun submitted(kind: String): Attempt {
        submissions.add(kind)
        totals = totals.copy(requests = totals.requests + 1)
        return Attempt(submissions.lastIndex)
    }

    inner class Attempt internal constructor(private val index: Int) {
        private var confirmed = false
        fun acceptedDelta(bytes: Long) = synchronized(this@IncrementalMeter) {
            if (!confirmed) {
                confirmed = true
                submissions[index] = "D"
                totals = totals.copy(hits = totals.hits + 1, savedBytes = totals.savedBytes + bytes.coerceAtLeast(0L))
            }
        }
    }
}
