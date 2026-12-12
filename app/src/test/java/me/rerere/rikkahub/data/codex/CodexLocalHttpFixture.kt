package me.rerere.rikkahub.data.codex

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*

/** Real localhost HTTP, OkHttp authenticator, Codex receipt interceptor and pool. The unrelated token
 * endpoint is an in-process fake; DNS/redirects to anything outside loopback are never allowed. */
internal fun verifyLocalCodexHttp(codes: List<Int>, outcomes: List<Boolean>, expectedOwners: List<String>, refreshes: Int): Unit = runBlocking {
    val addr = InetAddress.getByAddress(byteArrayOf(127,0,0,1))
    val server = ServerSocket(0, 5, addr).apply { soTimeout = 40000 }
    val seen = CopyOnWriteArrayList<String>(); val failure = AtomicReference<Throwable?>(); val count = AtomicInteger()
    val transport = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).dns { host ->
        if (host != "127.0.0.1") throw UnknownHostException("Only loopback permitted in test"); listOf(addr)
    }.followRedirects(false).build()
    val worker = thread(isDaemon=true,name="codex-fixture-loopback") {
        try { for(code in codes) server.accept().use { socket ->
            socket.soTimeout=25000; val input=socket.getInputStream().bufferedReader(Charsets.UTF_8); check(input.readLine().startsWith("POST /responses "))
            val headers=mutableMapOf<String,String>(); while(true) { val h=input.readLine(); if(h.isNullOrEmpty()) break; headers[h.substringBefore(':').lowercase()]=h.substringAfter(':').trim() }
            val length=checkNotNull(headers["content-length"]).toInt(); for(i in 0 until length) check(input.read()>=0)
            val owner=mapOf("Bearer fake-a" to "a", "Bearer fake-b" to "b", "Bearer fake-a-new" to "a-new")[headers["authorization"]] ?: "unknown"
            check(headers["chatgpt-account-id"] == "group-"+owner.substringBefore('-'));seen.add(owner)
            val payload = if(code==200) "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":20,\"input_tokens_details\":{\"cached_tokens\":5}}}}\n\n" else "{}"
            val type=if(code==200) "text/event-stream" else "application/json"
            socket.getOutputStream().apply { write("HTTP/1.1 $code Test\r\nConnection: close\r\nContent-Type: $type\r\nContent-Length: ${payload.length}\r\n\r\n$payload".toByteArray()); flush() }
        } } catch (e: Throwable) { failure.set(e) }
    }
    val scope=AppScope();val delegate=AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }.apply { isAccessible=true };(delegate.get(scope) as CoroutineScope).cancel();delegate.set(scope,CoroutineScope(SupervisorJob()+Dispatchers.Unconfined))
    val tickets=OkHttpClient.Builder().addInterceptor { chain ->
        val req=chain.request();val form=req.body as FormBody;check((0 until form.size).any { form.name(it)=="refresh_token" && form.value(it)=="rt-a" });count.incrementAndGet()
        Response.Builder().request(req).code(200).protocol(Protocol.HTTP_1_1).message("fixture").body("""{"access_token":"fake-a-new","expires_in":3600}""".toResponseBody()).build()
    }.build()
    try {
        val store=object:CodexAccountPersistence { var data=CodexAccountState(accounts=listOf("a","b").map { id->CodexAccount(id=id,name=id,chatgptAccountId="group-$id",accessToken="fake-$id",refreshToken="rt-$id",expiresAt=Long.MAX_VALUE) });override fun read()=data;override fun write(state:CodexAccountState){data=state} }
        val repo=CodexAccountRepository(store,tickets,Json);val provider=CodexProvider(transport,repo,Json,scope)
        val installed=CodexProvider::class.java.getDeclaredMethod("getChatGpt").apply{isAccessible=true}.invoke(provider) as ChatGPTProvider
        installed.requestUrlRewriter={ "http://127.0.0.1:${server.localPort}/responses" }
        val m=CodexAgentCache("synthetic-child");val args=TextGenerationParams(model=Model(modelId="fake")).withCodexAgentCache(m)
        val actual=outcomes.map { runCatching { withTimeout(25000) { provider.streamText(ProviderSetting.Codex(),listOf(UIMessage.user("synth")),args).collect() } }.isSuccess }
        failure.get()?.let {throw AssertionError("Local fixture failed before assertions",it)};assertEquals("Observed synthetic owners: $seen",outcomes,actual);worker.join(2000);failure.get()?.let {throw AssertionError("Local fixture failed",it)};assertEquals(expectedOwners,seen.toList());assertEquals(refreshes,count.get())
    } finally { server.close();worker.join(2000);scope.cancel();transport.dispatcher.cancelAll();tickets.dispatcher.cancelAll();transport.dispatcher.executorService.shutdown();tickets.dispatcher.executorService.shutdown() }
}
