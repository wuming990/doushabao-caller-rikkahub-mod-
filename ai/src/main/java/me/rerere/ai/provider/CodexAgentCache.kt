package me.rerere.ai.provider

import kotlinx.serialization.Serializable

/** v1059: server-issued per-turn sticky routing header for Codex Responses continuations. */
const val CODEX_TURN_STATE_HEADER: String = "x-codex-turn-state"
private const val CODEX_TURN_STATE_MAX_LENGTH: Int = 4096

/** Only the numeric counters cross the boundary into an agent's private usage event. */
@Serializable
data class AgentCacheCoverage(
    val knownInput: Long = 0, val hits: Long = 0, val reported: Long = 0, val sent: Long = 0,
) {
    operator fun plus(other: AgentCacheCoverage) = AgentCacheCoverage(
        knownInput + other.knownInput, hits + other.hits, reported + other.reported, sent + other.sent,
    )
}

/** One meter per model attempt; its opaque session key survives steps and attempts of one thread. */
class CodexAgentCache(
    val sessionId: String, val threadId: String, val accountPin: CodexAgentAccountPin,
    val promptFrame: CodexAgentPrompt? = null,
    private val changed: (AgentCacheCoverage) -> Unit = {},
) {
    /** v1059: optional Codex follow-up message refiner evaluated once the concrete physical account owner is selected. */
    @Volatile var refineFollowUpMessages: ((List<me.rerere.ai.ui.UIMessage>, String) -> List<me.rerere.ai.ui.UIMessage>)? = null

    // v1058: one identity for routing; different child identities for work, history and accounting.
    constructor(sessionId: String, changed: (AgentCacheCoverage) -> Unit = {}) :
        this(sessionId, sessionId, CodexAgentAccountPin(), changed = changed)

    // A single model attempt can reveal a batch only after those tools have executed. Record only
    // opaque call IDs (not arguments, results, reasoning or credentials); discard with the attempt.
    private val batches = HashMap<String, Long>()
    private var nextBatch = 0L
    @Synchronized internal fun <T> splitObservedBatches(items: List<T>, id: (T) -> String): List<List<T>> {
        if (items.isEmpty()) return emptyList()
        val newBatch = nextBatch++
        val groups = mutableListOf<MutableList<T>>()
        var previous: Long? = null
        for (item in items) {
            val batch = batches.getOrPut(id(item)) { newBatch }
            if (batch != previous) groups.add(mutableListOf())
            groups.last().add(item); previous = batch
        }
        return groups
    }

    private var coverage = AgentCacheCoverage()
    @Synchronized fun snapshot(): AgentCacheCoverage = coverage

    // v1059: cancellable single-flight gate per child attempt; sibling subagents use distinct instances and never block each other.
    internal val requestGate: kotlinx.coroutines.sync.Mutex = kotlinx.coroutines.sync.Mutex()

    // v1059: per-turn sticky routing token bound to the current continuous account segment and active physical request.
    // Uses its own monitor so coverage callbacks never block turn-state checks or cancellation guards.
    // Switching accounts invalidates the prior segment so A->B->A starts fresh; revoking a finished/cancelled request
    // or caller cancellation prevents late OkHttp callbacks from stealing the next same-account request while preserving
    // an already-locked token.
    class TurnStateLease internal constructor(
        val owner: String,
        internal val segment: Long,
        internal val requestId: Long,
        val token: String?,
        private val isCallerActive: () -> Boolean = { true },
    ) {
        internal fun callerStillActive(): Boolean = isCallerActive()
    }
    private val turnStateLock = Any()
    private var activeTurnStateOwner: String? = null
    private var activeTurnStateEndpoint: String? = null
    private var activeTurnStateSegment: Long = 0L
    private var nextTurnStateRequestId: Long = 0L
    private var activeTurnStateRequestId: Long = 0L
    private var activeTurnState: String? = null

    fun <T> withTurnStateLock(block: () -> T): T = synchronized(turnStateLock) { block() }

    fun beginTurnStateRequest(
        owner: String,
        endpoint: String? = null,
        isCallerActive: () -> Boolean = { true },
    ): TurnStateLease = synchronized(turnStateLock) {
        if (owner.isBlank()) return TurnStateLease("", -1L, -1L, null)
        if (activeTurnStateOwner != owner || activeTurnStateEndpoint != endpoint) {
            activeTurnStateOwner = owner
            activeTurnStateEndpoint = endpoint
            activeTurnStateSegment++
            activeTurnState = null
        }
        val requestId = ++nextTurnStateRequestId
        activeTurnStateRequestId = requestId
        TurnStateLease(owner, activeTurnStateSegment, requestId, activeTurnState, isCallerActive)
    }

    fun revokeTurnStateLease(lease: TurnStateLease) {
        synchronized(turnStateLock) {
            if (lease.requestId > 0L && lease.requestId == activeTurnStateRequestId) {
                activeTurnStateRequestId = 0L
            }
        }
    }

    fun resetTurnState() = synchronized(turnStateLock) { resetTurnStateLocked() }

    /** v1059: owner removal may clear only the current outstanding request, never a successor or
     * a marker left by ordinary caller cancellation. The network guard checks that the login retired. */
    internal fun resetRetiredTurnState(lease: TurnStateLease) = synchronized(turnStateLock) {
        if (lease.requestId > 0L && lease.requestId == activeTurnStateRequestId &&
            lease.segment == activeTurnStateSegment && lease.owner == activeTurnStateOwner
        ) {
            resetTurnStateLocked()
        }
    }

    private fun resetTurnStateLocked() {
        activeTurnStateOwner = null
        activeTurnStateEndpoint = null
        activeTurnStateSegment++
        activeTurnStateRequestId = 0L
        activeTurnState = null
    }

    private fun isTurnStateLeaseActiveLocked(lease: TurnStateLease): Boolean =
        lease.segment > 0L &&
            lease.requestId > 0L &&
            lease.segment == activeTurnStateSegment &&
            lease.requestId == activeTurnStateRequestId &&
            lease.owner == activeTurnStateOwner &&
            lease.callerStillActive()

    fun isTurnStateLeaseActive(lease: TurnStateLease): Boolean = synchronized(turnStateLock) {
        isTurnStateLeaseActiveLocked(lease)
    }

    fun recordTurnState(lease: TurnStateLease, rawValue: String?) {
        val clean = sanitizeTurnState(rawValue) ?: return
        synchronized(turnStateLock) {
            if (!isTurnStateLeaseActiveLocked(lease)) return
            if (activeTurnState != null) return
            // v1059: linearize first-write publication against caller cancellation inside turnStateLock;
            // if cancellation landed before publish finished, roll back before releasing the lock.
            activeTurnState = clean
            if (!lease.callerStillActive()) {
                activeTurnState = null
            }
        }
    }

    fun currentTurnStateFor(owner: String): String? = synchronized(turnStateLock) {
        if (owner.isNotBlank() && owner == activeTurnStateOwner) activeTurnState else null
    }

    private fun sanitizeTurnState(rawValue: String?): String? {
        if (rawValue == null) return null
        // Trim only RFC 9110 HTTP OWS (SP / HTAB), never Unicode whitespace such as U+00A0.
        val clean = rawValue.trim { it == ' ' || it == '\t' }
        if (clean.isEmpty() || clean.length > CODEX_TURN_STATE_MAX_LENGTH) return null
        if (clean.any { ch -> ch.code < 0x20 || ch.code > 0x7E }) return null
        return clean
    }

    fun prepareRequest() = Receipt()
    inner class Receipt internal constructor() {
        private var dispatched = false
        private var finished = false
        fun submitted() = synchronized(this@CodexAgentCache) {
            if (!dispatched) {
                dispatched = true
                coverage = coverage.copy(sent = coverage.sent + 1)
                changed(coverage)
            }
        }
        fun usage(input: Int?, cached: Int?) = synchronized(this@CodexAgentCache) {
            submitted() // A response can reach the listener before enqueue returns.
            if (!finished) {
                finished = true
                if (input != null && input >= 0 && cached != null && cached in 0..input) {
                    coverage += AgentCacheCoverage(input.toLong(), cached.toLong(), 1, 0)
                    changed(coverage)
                }
            }
        }
    }
}

/** The account repository serializes access. Persist only a local fingerprint, never the credential.
 * Tests/one-shot callers use the in-memory fallback; actual child threads bind to their private row. */
class CodexAgentAccountPin(
    private val load: (suspend () -> String?)? = null,
    private val persist: (suspend (String) -> Unit)? = null,
) {
    private var local: String? = null
    suspend fun read(): String? = if (load == null) local else load.invoke()
    suspend fun write(value: String) { persist?.invoke(value); local = value }
}

fun TextGenerationParams.withCodexAgentCache(trace: CodexAgentCache?): TextGenerationParams =
    if (trace == null) this else copy(sessionId = trace.sessionId, agentCodexCache = trace)
