package me.rerere.rikkahub.data.codex

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import me.rerere.ai.util.HttpException
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString
import okio.utf8Size

internal class CodexSocketTurn(
    val lane: String, val identity: String, val compression: Boolean,
    val lifetime: CodexAccountRepository.LoginLifetime,
    val isCurrent: () -> Boolean, val submitted: () -> Unit,
    val observe: (Int, CodexUsageSnapshot?) -> Unit, val incompatible: () -> Unit,
    val sent: () -> Unit = {}, val meter: Any? = null,
    val lateQuota: (CodexUsageSnapshot) -> Unit = {},
    val traffic: me.rerere.ai.core.IncrementalMeter? = null,
    val fallback: (String) -> Unit = {},
)

// No background traffic. Only a confirmed, currently idle connection may be checked out.
// A second concurrent generation never borrows the same channel or waits behind the first.
internal class CodexSockets(
    private val app: CoroutineScope,
    private val timerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val factory: (OkHttpClient,Request,WebSocketListener) -> WebSocket = { client,req,l -> client.newWebSocket(req,l) },
) {
    private val idle = LinkedHashMap<String,Link>()
    private val monitor = Any()
    private inner class Link(val lane: String, val identity: String, meter: Any?, private val late: (CodexUsageSnapshot) -> Unit) : WebSocketListener() {
        private val child = meter?.let { java.lang.ref.WeakReference(it) }
        fun sameChild(meter: Any?) = if (child == null) meter == null else meter != null && child.get() === meter
        private var listener: ((CodexUsageSnapshot) -> Unit)? = null
        @Synchronized fun quotaTo(target: ((CodexUsageSnapshot) -> Unit)?) { listener = target }
        @Synchronized private fun quota(value: CodexUsageSnapshot) { (listener ?: late)(value) }
        val opening = CompletableDeferred<Response>()
        val events = Channel<String>(Channel.UNLIMITED)
        var anchor: CodexAnchor? = null
        var timeout: Job? = null
        var websocket: WebSocket? = null
        private val closed = AtomicBoolean()
        @Volatile var release: (() -> Unit)? = null
        val alive get() = !closed.get()
        fun dispose(cause: Throwable = IOException("Codex socket closed")) {
            if (!closed.compareAndSet(false,true)) return
            // v1096: retire an idle lease immediately on disconnect/logout. A newer lease
            // in the same lane must never be evicted by this callback.
            val clock = synchronized(monitor) {
                if (idle[lane] === this) idle.remove(lane)
                timeout.also { timeout = null }
            }
            clock?.cancel()
            opening.completeExceptionally(cause)
            events.close(cause)
            release?.invoke()
            websocket?.cancel()
        }
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!alive) webSocket.cancel() else opening.complete(response)
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!alive) return
            // Account-wide notifications can follow the final frame. Record them on receipt,
            // even while idle, without putting them into a later response's decoder queue.
            if (text.contains("codex.rate_limits")) {
                val item = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
                if (item?.trafficText("type") == "codex.rate_limits") {
                    codexTrafficQuota(item)?.let { quota(it) }
                    return
                }
            }
            // A delayed protocol error cannot become the next user's first frame.
            val stale = synchronized(monitor) {
                if (idle[lane] === this) true else { events.trySend(text); false }
            }
            if (stale) dispose()
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { onMessage(webSocket, bytes.utf8()) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = dispose()
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dispose()
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response != null) opening.complete(response)
            dispose(t)
        }
    }

    private fun take(turn: CodexSocketTurn, mismatch: () -> Unit): Link? {
        val old = synchronized(monitor) {
            idle.remove(turn.lane)?.also { link ->
                val timer = link.timeout
                link.timeout = null
                timer?.cancel()
            }
        } ?: return null
        if (old.alive && old.identity == turn.identity && old.sameChild(turn.meter) && old.events.tryReceive().isFailure) return old
        mismatch()
        old.dispose()
        return null
    }
    private fun park(lane: String, link: Link) {
        val stale = ArrayList<Link>()
        synchronized(monitor) {
            if (!link.alive) return
            if (link.events.tryReceive().isSuccess) {
                // An event was queued after the terminal frame but before park acquired the lock.
                link.dispose()
                return
            }
            idle.put(lane,link)?.let(stale::add)
            if (idle.size > 12) idle.remove(idle.keys.first())?.let(stale::add)
            // A canceled timer may finish AFTER the same socket has already been reused
            // and parked again. Check the lease (timer identity), not just the channel.
            // Outstanding local calls include commands, builds, approvals and ask_user.
            // No ping, no keep-alive request and no change to active generation timeouts.
            val minutes = if (link.anchor?.calls.isNullOrEmpty()) 15L else 30L
            val timer = app.launch(timerDispatcher, start = CoroutineStart.LAZY) {
                delay(TimeUnit.MINUTES.toMillis(minutes))
            }
            link.timeout = timer
            timer.invokeOnCompletion {
                val retired = synchronized(monitor) {
                    if (idle[lane] === link && link.timeout === timer) idle.remove(lane) else null
                }
                retired?.dispose()
            }
            timer.start()
        }
        stale.forEach { it.dispose() }
    }

    private fun open(base: OkHttpClient, post: Request, turn: CodexSocketTurn): Link {
        val upgrade = post.newBuilder().get().apply {
            for (name in listOf("Content-Type","Content-Length","Content-Encoding","Transfer-Encoding","Accept","Sec-WebSocket-Extensions"))
                removeHeader(name)
            header("OpenAI-Beta", "responses_websockets=2026-02-06")
        }.build()
        val client = base.newBuilder().authenticator(Authenticator.NONE).followRedirects(false)
            .followSslRedirects(false).retryOnConnectionFailure(false)
            .minWebSocketMessageToCompress(if (turn.compression) 4096L else Long.MAX_VALUE).build()
        val link = Link(turn.lane, turn.identity, turn.meter, turn.lateQuota)
        try {
            link.websocket = factory(client, upgrade, link)
            link.release = turn.lifetime.registerOnRetire { link.dispose() }
            if (!link.alive) { link.release?.invoke(); link.websocket?.cancel() }
            return link
        } catch (e: Exception) { link.dispose(); throw e }
    }

    /** false means the original SSE request is still safe: no model packet was submitted,
     * or the server explicitly rejected its missing predecessor before beginning generation.
     * Once send succeeds, an ambiguous close is left to the existing recovery policy. */
    suspend fun exchange(base: OkHttpClient, turn: CodexSocketTurn, delivery: CodexDelivery, body: JsonObject): Boolean {
        val post = delivery.request()
        val plan = CodexDelta(body)
        var reason = "F"
        val prior = take(turn) { reason = "S" }
        val packet = plan.packet(prior?.anchor)
        val delta = packet.containsKey("previous_response_id")
        if (prior != null && !delta) {
            reason = plan.missReason(prior.anchor)
            prior.dispose()
        }
        var keep = false
        var accepted = false
        var spoke = false
        var link: Link? = null
        val done = ArrayList<JsonObject>()
        try {
            currentCoroutineContext().ensureActive()
            val conn = if (delta) checkNotNull(prior) else open(base,post,turn)
            link = conn
            turn.fallback("O")
            val response = withTimeoutOrNull(20_000) { conn.opening.await() }
            if (response == null) { turn.incompatible(); return false }
            if (response.code != 101) {
                turn.fallback("U")
                // A failed upgrade did not post a model request. Use normal HTTP for
                // auth negotiation, without exchanging credentials on an unconfirmed socket.
                if (response.code == 429) {
                    // No model generation was sent, but the login itself is throttled. Use
                    // the same failure/usage accounting as an explicit HTTP login rejection.
                    turn.submitted()
                    turn.observe(429,parseCodexUsage(response.headers))
                    throw HttpException("Codex WebSocket HTTP 429",429)
                }
                turn.incompatible(); return false
            }
            val quota = java.util.concurrent.atomic.AtomicReference<CodexUsageSnapshot?>(null)
            fun record(sample: CodexUsageSnapshot) {
                quota.set(mergeCodexCacheUsage(quota.get(),sample))
                turn.observe(200,sample)
            }
            if (!delta) parseCodexUsage(response.headers)?.let(::record)
            conn.quotaTo(::record)
            val payload = packet.toString()
            currentCoroutineContext().ensureActive()
            if (!delivery.active() || !turn.isCurrent()) throw IOException("Codex account or reply changed")
            if (!conn.alive || conn.websocket?.send(payload) != true) { turn.fallback("W"); turn.incompatible(); return false }
            accepted = true
            val counted = turn.traffic?.submitted(if (delta) "P" else reason)
            turn.submitted()
            turn.sent()
            // Only the current POST is visible to the shared child lease checker. Don't replay
            // the previous upgrade's turn header on a different child segment.
            if (!delta) delivery.sink.onOpen(delivery, response.newBuilder().request(post).build())
            while (true) {
                val frame = withTimeoutOrNull(base.readTimeoutMillis.takeIf { it > 0 }?.toLong() ?: Long.MAX_VALUE) {
                    conn.events.receive()
                } ?: throw SocketTimeoutException("Codex WebSocket response timed out")
                currentCoroutineContext().ensureActive()
                val event = Json.parseToJsonElement(frame) as? JsonObject ?: throw IOException("Invalid Codex response")
                val type = event.trafficText("type") ?: throw IOException("Missing Codex event type")
                if (type == "codex.rate_limits") {
                    codexTrafficQuota(event)?.let { turn.observe(200,it) }
                    continue
                }
                if (type == "error" || type == "response.failed") {
                    val reply = event["response"] as? JsonObject
                    val err = (event["error"] as? JsonObject) ?: (reply?.get("error") as? JsonObject) ?: event
                    val code = err.trafficText("code")
                    val status = listOf(event["status"],event["status_code"],err["status"],err["status_code"])
                        .firstNotNullOfOrNull { (it as? JsonPrimitive)?.intOrNull?.takeIf { n -> n in 400..599 } }
                    val rejectedBeforeStart = !spoke && type == "error" && reply == null && !event.hasDeliveryEvidence()
                    if (rejectedBeforeStart && (status == 401 ||
                            (status == null || status == 400 || status == 404) &&
                            (delta && code == "previous_response_not_found" || code == "websocket_connection_limit_reached"))) {
                        turn.fallback(when {
                            status == 401 -> "A"
                            code == "previous_response_not_found" -> "R"
                            else -> "L"
                        })
                        // Keep the normal 401 authenticator. No second send if the error also
                        // reports usage, a tool, any response or a partial reply.
                        turn.incompatible(); return false
                    }
                    // Account events have already been recorded with their own order. A bare
                    // 429 is not a new observation of an earlier window. In particular it must
                    // neither resurrect a superseded full quota nor park a time-bound login.
                    if (status == 429 && quota.get()?.let { sample ->
                            listOfNotNull(sample.primary,sample.secondary).any {
                                it.usedPercent >= 100.0 && (it.resetsAt == null || it.resetsAt > sample.updatedAt / 1000)
                            }
                        } != true) turn.observe(429,null)
                    // The shared decoder records usage on a failed response too.
                    if (type == "response.failed") {
                        delivery.sink.onEvent(delivery,null,type,frame)
                        return true
                    }
                    if (status != null) throw HttpException(err.trafficText("message") ?: code ?: "Codex WebSocket HTTP $status",status)
                }
                if (type == "response.output_item.done") (event["item"] as? JsonObject)?.let(done::add)
                if (type.startsWith("response.") || event.hasDeliveryEvidence()) spoke = true
                if (type == "response.completed") {
                    conn.anchor = plan.complete(event,done)
                    // Compare the two uncompressed request bodies. The HTTP JSON has the
                    // entire input; a full response.create adds just the envelope field.
                    if (delta && counted != null && event.confirmedCodexCompletion(done) != null) {
                        val full = post.body?.contentLength() ?: -1L
                        val estimate = if (full < 0) 0L else full + "\"type\":\"response.create\",".length - payload.utf8Size()
                        counted.acceptedDelta(estimate)
                    }
                    keep = conn.anchor != null && conn.alive && turn.isCurrent() && delivery.active()
                    conn.quotaTo(null)
                    if (keep) park(turn.lane,conn)
                }
                delivery.sink.onEvent(delivery,null,type,frame)
                if (type in listOf("response.completed","response.incomplete","response.failed","error")) return true
            }
        } catch (e: CancellationException) { throw e }
        catch (e: IOException) {
            if (delivery.active() && turn.isCurrent()) {
                turn.incompatible()
                if (!accepted) { turn.fallback("O"); return false }
            }
            throw e
        } catch (e: kotlinx.serialization.SerializationException) {
            if (delivery.active() && turn.isCurrent()) turn.incompatible()
            throw IOException("Invalid Codex response", e)
        } finally {
            if (!keep) (link ?: prior)?.dispose()
        }
    }
}
