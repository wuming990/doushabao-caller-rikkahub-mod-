package me.rerere.rikkahub.data.codex

import com.github.luben.zstd.Zstd
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.openai.CodexTransport
import me.rerere.common.http.sse.newEventSource
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okio.Buffer

// v1093: compatibility decisions never enter the login pool, account failure count or prompt.
internal class TrafficBackoff(private val now: () -> Long = System::nanoTime) {
    private val until = LinkedHashMap<String,Long>()
    @Synchronized fun disable(key: String) {
        until[key] = now() + TimeUnit.MINUTES.toNanos(5)
        if (until.size > 128) until.remove(until.keys.first())
    }
    @Synchronized fun disabled(key: String): Boolean {
        val deadline = until[key] ?: return false
        if (deadline - now() > 0) return true
        until.remove(key)
        return false
    }
}

// Recheck at actual network handoff, not only when the request is enqueued. OkHttp may
// have had to wait for DNS, TCP or another stream. Authentication may replace the ticket,
// but the login and workspace must still be the original ones.
internal fun OkHttpClient.Builder.guardCodexSend(
    eligible: (Request) -> Boolean,
): OkHttpClient.Builder = addNetworkInterceptor { chain ->
    val actual = chain.request()
    if (chain.call().isCanceled() || !eligible(actual)) throw java.io.InterruptedIOException("Codex login retired before HTTP upload")
    chain.proceed(actual)
}

internal class CodexUpload(
    private val failures: TrafficBackoff, private val session: String,
    private val active: () -> Boolean,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        fun checkCaller() { if (!active() || chain.call().isCanceled()) throw IOException("Canceled") }
        checkCaller()
        val body = original.body
        if (original.method != "POST" || body == null || body.contentLength() < 4096L ||
            original.header("Content-Encoding") != null || failures.disabled(session) ||
            body.isOneShot() || body.isDuplex()) return chain.proceed(original)
        val raw = Buffer().also { body.writeTo(it) }.readByteArray()
        val encoded = try { Zstd.compress(raw, 3) } catch (_: LinkageError) {
            failures.disable(session); null
        } catch (e: CancellationException) { throw e } catch (_: RuntimeException) {
            failures.disable(session); null
        }
        checkCaller()
        if (encoded == null || encoded.size >= raw.size) return chain.proceed(original)
        val packed = original.newBuilder().removeHeader("Content-Length").header("Content-Encoding", "zstd")
            .post(encoded.toRequestBody(body.contentType())).build()
        val result = chain.proceed(packed)
        if (result.isSuccessful) return result
        // No replay on an upstream model/parameter/authorization error, a stream, I/O uncertainty,
        // or after a login refresh/redirect. A rejected representation is not a generation attempt.
        val eligible = result.code in listOf(400,415) && encodingRejected(result)
        if (result.code in listOf(400,413,415,422)) failures.disable(session)
        if (!eligible || result.priorResponse != null || result.request.url != original.url ||
            result.request.header("Authorization") != packed.header("Authorization")) return result
        result.close()
        checkCaller()
        return chain.proceed(original)
    }

    private fun encodingRejected(response: Response): Boolean {
        val sample = try { response.peekBody(4097L).bytes() } catch (_: IOException) { return false }
        if (sample.size > 4096) return false // unknown tail: do not infer that the body was rejected
        val raw = sample.decodeToString().trim()
        val payload = raw.removePrefix("data:").trim()
        val parsed = try { Json.parseToJsonElement(payload) as? JsonObject } catch (_: IllegalArgumentException) { null }
        val detail = (parsed?.get("error") as? JsonObject) ?: parsed
        if (parsed?.hasDeliveryEvidence() == true) return false
        if (parsed == null && (payload.startsWith("{") || payload.startsWith("[") || payload.contains("\n"))) return false
        if (response.code == 415 && (payload.isEmpty() || parsed?.trafficText("type") in listOf(null,"error")) &&
            (raw.isBlank() || detail?.get("message") != null || detail?.get("code") != null ||
                payload.equals("unsupported media type",true))) return true
        val message = (detail?.trafficText("message") ?: if (parsed == null) payload else "").lowercase()
        return detail?.trafficText("code") == "unsupported_content_encoding" ||
            Regex("""^(?:unsupported|unrecognized|unknown|invalid) (?:request )?content[- ]encoding(?:[: =]+['\"]?zstd['\"]?)?[.!]?$""").matches(message) ||
            Regex("""^(?:failed to (?:decode|decompress) (?:the )?(?:zstd|zstandard)(?:-compressed)? (?:request|body)|(?:zstd|zstandard) decompression failed)[.!]?$""").matches(message)
    }
}

/** No persistent credentials or transcript. One shared idle socket pool per Codex provider instance.
 * Passing settings into a per-generation delegate avoids races with the existing multi-login clients. */
internal class CodexTrafficHub(
    private val base: OkHttpClient, private val repository: CodexAccountRepository,
    private val app: CoroutineScope,
    private val sockets: CodexSockets = CodexSockets(app),
) {
    private val httpBackoff = TrafficBackoff()
    private val wsBackoff = TrafficBackoff()

    fun forRequest(setting: ProviderSetting.Codex, params: TextGenerationParams, bound: CodexAgentRequestCredentials?): CodexTransport {
        val session = params.sessionId
        val key = "${setting.id}:$session:${params.agentCodexCache?.threadId.orEmpty()}:${params.model.id}"
        val lane = "${setting.id}:${setting.transferLane ?: key}"
        // v1096: independent discussion seats can share a session routing key, never a cooldown.
        val socketKey = "$key:$lane"
        return CodexTransport { scope, client, post, body, listener, submitted, segment, active ->
            if (post.url.toString() != "https://chatgpt.com/backend-api/codex/responses" || post.method != "POST") {
                client.newEventSource(post, listener).also { submitted() }
            } else {
                val cooling = wsBackoff.disabled(socketKey)
                var routeReason = if (cooling) "B" else "I"
                val transfer = CodexDelivery(post, listener, active)
                val child = post.tag(CodexRequestCredentialSource::class.java) as? CodexAgentRequestCredentials
                val binding = child ?: bound
                val compression = setting.uploadCompression
                val meter = setting.transferMeter.takeIf { setting.incrementalTransfer }
                transfer.start(scope, submitted) {
                    val ticket = post.header("Authorization")?.removePrefix("Bearer ") ?: throw IOException("Missing Codex login")
                    val owner = post.header("ChatGPT-Account-ID")
                    val issued = repository.transportLogin(ticket, owner) ?: throw IOException("Codex login changed before upload")
                    val account = issued.account
                    val identity = account.agentAffinityFingerprint() + ":" + issued.lifetime.id
                    val stamp = buildString {
                        append(identity); append(':'); append(compression)
                        append(':');append(segment)
                        for ((k,v) in post.headers) if (child == null || !k.equals(CODEX_TURN_STATE_HEADER, true)) {
                            append('\n'); append(k); append(':'); append(v)
                        }
                    }
                    fun sameLogin(): Boolean = issued.lifetime.active && repository.accounts.value.any {
                        it.id == account.id && it.userId == account.userId && it.chatgptAccountId == owner
                    }
                    fun eligible(actual: String?): Boolean = issued.lifetime.active && repository.accounts.value.any {
                        it.id == account.id && it.userId == account.userId && it.enabled &&
                            it.tokenStatus != CodexTokenStatus.INVALID && it.accessToken == actual && it.chatgptAccountId == owner
                    }
                    fun current() = eligible(ticket)
                    fun http(): OkHttpClient {
                        if (!current()) throw IOException("Codex login changed before fallback")
                        return client.newBuilder().apply {
                            guardCodexSend { request ->
                                transfer.active() && request.url == post.url && request.method == "POST" &&
                                    request.header("ChatGPT-Account-ID") == owner &&
                                    eligible(request.header("Authorization")?.removePrefix("Bearer "))
                            }
                            // Each actual POST attempt after transport selection, not the upgrade handshake.
                            if (meter != null) interceptors().add(0, Interceptor { chain ->
                                meter.submitted(routeReason)
                                chain.proceed(chain.request())
                            })
                            if (compression) interceptors().add(0, CodexUpload(httpBackoff, socketKey) { transfer.active() && current() })
                            else interceptors().add(0,Interceptor { chain ->
                                if (!transfer.active() || !current()) throw IOException("Codex login changed before POST")
                                chain.proceed(chain.request())
                            })
                        }.build()
                    }
                    if (!setting.incrementalTransfer || session.isNullOrBlank() || cooling ||
                        body["input"] !is JsonArray || listOf("previous_response_id","type","conversation","background").any { it in body } ||
                        body["store"] != JsonPrimitive(false) || post.header("Content-Encoding") != null) return@start http()
                    fun observe(code: Int, usage: CodexUsageSnapshot?) {
                        if (!sameLogin() || usage == null && code != 429) return
                        val seq = repository.nextObservation()
                        if (binding != null) binding.observe(ticket,owner,code,usage,seq,finalResponse=true)
                        else if (usage != null) repository.queueAgentReceipt(app) {
                            repository.recordAgentAccountResult(CodexAgentAccountPin(),issued,200,usage,false,seq)
                        }
                    }
                    val transport = CodexSocketTurn(lane, trafficHash(stamp), compression, issued.lifetime,
                        isCurrent = ::current, submitted = { binding?.submittedGeneration() },
                        observe = ::observe, incompatible = { wsBackoff.disable(socketKey) },
                        sent = submitted, meter = params.agentCodexCache, traffic = meter,
                        fallback = { routeReason = it },
                        lateQuota = { usage ->
                            if (sameLogin()) {
                                val seq = repository.nextObservation()
                                repository.queueAgentReceipt(app) {
                                    repository.recordAgentAccountResult(CodexAgentAccountPin(),issued,200,usage,false,seq,
                                        cacheMode = bound != null)
                                }
                            }
                        })
                    if (sockets.exchange(base, transport, transfer, body)) null else http()
                }
                transfer
            }
        }
    }
}

/** Adapter used by ResponseAPI. Cancel tears down a pending handshake or the active POST,
 * never the idle connection that already belongs to a subsequent turn. */
internal class CodexDelivery(private val post: Request, val sink: EventSourceListener,
                            private val caller: () -> Boolean) : EventSource {
    private val stopped = AtomicBoolean()
    @Volatile private var worker: Job? = null
    @Volatile private var fallback: EventSource? = null
    fun active() = !stopped.get() && caller()
    override fun request() = post
    override fun cancel() {
        stopped.set(true)
        worker?.cancel()
        fallback?.cancel()
    }
    fun start(scope: CoroutineScope, submitted: () -> Unit, attempt: suspend () -> OkHttpClient?) {
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                if (!active()) throw IOException("Codex login or request changed before upload")
                val client = attempt() ?: return@launch
                ensureActive()
                if (!active()) throw IOException("Codex login or request changed before fallback")
                fallback = client.newEventSource(post,sink)
                submitted()
                if (stopped.get()) fallback?.cancel()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (!stopped.get()) sink.onFailure(this@CodexDelivery,e,null) }
        }
        worker = job
        if (stopped.get()) job.cancel() else job.start()
    }
}
