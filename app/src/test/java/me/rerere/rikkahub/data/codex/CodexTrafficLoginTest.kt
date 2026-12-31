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

// v1093: exercise the actual account authenticator. Server and login data never leave loopback.
class CodexTrafficLoginTest {
    @org.junit.Test fun concurrentRefreshKeepsFirstLogin() = attempt(false)
    @org.junit.Test fun deletedLoginCannotSendToNextUser() = attempt(true)
    @org.junit.Test fun restoredOrdinaryRowStillRefreshesAfterModelRejection() = attempt(false,true)
    @org.junit.Test fun ordinaryRowTrafficModeAcceptsRefreshedLogin() = attempt(false,true,true)
    private fun attempt(remove: Boolean, restored: Boolean=false, transfer:Boolean=false): Unit = runBlocking {
    val outcomes=listOf(!remove);val expectedOwners=if (remove) listOf("a") else listOf("a","a-new")
    val refreshes=if (remove) 0 else 1
    val ready=CompletableDeferred<CodexAccountRepository>()
    val addr = InetAddress.getByAddress(byteArrayOf(127,0,0,1))
    val server = ServerSocket(0, 5, addr).apply { soTimeout = 40000 }
    val seen = CopyOnWriteArrayList<String>(); val failure = AtomicReference<Throwable?>(); val count = AtomicInteger()
    val transport = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).dns { host ->
        if (host != "127.0.0.1") throw UnknownHostException("Only loopback permitted in test"); listOf(addr)
    }.followRedirects(false).build()
    val worker = thread(isDaemon=true,name="codex-fixture-loopback") {
        try { for(code in listOf(401,200)) server.accept().use { socket ->
            socket.soTimeout=25000; val input=socket.getInputStream().bufferedReader(Charsets.UTF_8); check(input.readLine().startsWith("POST /responses "))
            val headers=mutableMapOf<String,String>(); while(true) { val h=input.readLine(); if(h.isNullOrEmpty()) break; headers[h.substringBefore(':').lowercase()]=h.substringAfter(':').trim() }
            val length=checkNotNull(headers["content-length"]).toInt(); for(i in 0 until length) check(input.read()>=0)
            val owner=mapOf("Bearer fake-a" to "a", "Bearer fake-b" to "b", "Bearer fake-a-new" to "a-new")[headers["authorization"]] ?: "unknown"
            check(headers["chatgpt-account-id"] == "group-"+owner.substringBefore('-'));seen.add(owner)
            if(code==401 && !restored) runBlocking {if(remove) ready.await().delete("a") else ready.await().refreshToken("a")}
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
        val store=object:CodexAccountPersistence { var data=CodexAccountState(accounts=listOf("a","b").map { id->CodexAccount(id=id,name=id,tokenStatus=CodexTokenStatus.AVAILABLE,modelAccessRejected=restored,chatgptAccountId="group-$id",accessToken="fake-$id",refreshToken="rt-$id",expiresAt=Long.MAX_VALUE) });override fun read()=data;override fun write(state:CodexAccountState){data=state} }
        val repo=CodexAccountRepository(store,tickets,Json);ready.complete(repo);val provider=CodexProvider(transport,repo,Json,scope)
        val installed=CodexProvider::class.java.getDeclaredMethod("getChatGpt").apply{isAccessible=true}.invoke(provider) as ChatGPTProvider
        installed.requestUrlRewriter={ "http://127.0.0.1:${server.localPort}/responses" }
        val args=TextGenerationParams(model=Model(modelId="fake"))
        val actual=outcomes.map { runCatching { withTimeout(25000) { provider.streamText(ProviderSetting.Codex(uploadCompression=transfer,incrementalTransfer=transfer),listOf(UIMessage.user("synth")),args).collect() } }.isSuccess }
        failure.get()?.let {throw AssertionError("Local fixture failed before assertions",it)};assertEquals("Observed synthetic owners: $seen",outcomes,actual);if(remove) server.close();worker.join(2000);failure.get()?.takeUnless { remove && it is java.net.SocketException }?.let {throw AssertionError("Local fixture failed",it)};assertEquals(expectedOwners,seen.toList());assertEquals(refreshes,count.get())
    } finally { server.close();worker.join(2000);scope.cancel();transport.dispatcher.cancelAll();tickets.dispatcher.cancelAll();transport.dispatcher.executorService.shutdown();tickets.dispatcher.executorService.shutdown() }
}

    @org.junit.Test fun revokeAfterConnectingBeforeFallbackHeader() = runBlocking {
        val addr=InetAddress.getByAddress(byteArrayOf(127,0,0,1));val listener=ServerSocket(0,3,addr).apply{soTimeout=10000}
        val seen=CopyOnWriteArrayList<Int>()
        val attempts=AtomicInteger()
        val worker=thread(isDaemon=true) {
            try {repeat(2){listener.accept().use { s ->
                s.soTimeout=10000;val input=java.io.DataInputStream(s.getInputStream().buffered());val first=input.read()
                if(first<0)return@use
                seen.add(first);fun line():String=buildString{while(true){val byte=input.readUnsignedByte();if(byte==10)break;if(byte!=13)append(byte.toChar())}}
                line();val headers=generateSequence{line().takeIf{it.isNotEmpty()}}.associate{it.substringBefore(':').lowercase() to it.substringAfter(':').trim()}
                input.readFully(ByteArray(headers.getValue("content-length").toInt()))
                s.getOutputStream().apply {write("HTTP/1.1 415 Unsupported Media Type\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray());flush()}
            }}}catch(_:IOException){}
        }
        val enabled=java.util.concurrent.atomic.AtomicBoolean(true)
        val http=OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).dns{listOf(addr)}
            .addInterceptor(CodexUpload(TrafficBackoff(),"check"){enabled.get()})
            .addNetworkInterceptor { ch -> if(attempts.incrementAndGet()==2)enabled.set(false);ch.proceed(ch.request()) }
            .guardCodexSend { enabled.get() }.build()
        val request=Request.Builder().url("http://127.0.0.1:${listener.localPort}/responses")
            .post("body".repeat(2000).toByteArray().let { bytes -> object:RequestBody(){override fun contentType()=null;override fun contentLength()=bytes.size.toLong();override fun writeTo(sink:okio.BufferedSink){sink.write(bytes)}} }).build()
        try {
            try {http.newCall(request).execute().close()}catch(_:IOException){}
            worker.join(2500);assertEquals(2,attempts.get());assertEquals(1,seen.size)
        }finally{listener.close();http.connectionPool.evictAll();http.dispatcher.executorService.shutdown()}
    }

    private fun twoAccounts(client:OkHttpClient):CodexAccountRepository {
        val store=object:CodexAccountPersistence {
            var saved=CodexAccountState(accounts=listOf("a","b").map { id->CodexAccount(id=id,name=id,
                chatgptAccountId="group-$id",accessToken=id,refreshToken="seed-$id",expiresAt=Long.MAX_VALUE) })
            override fun read()=saved
            override fun write(state:CodexAccountState){saved=state}
        }
        return CodexAccountRepository(store,client,Json)
    }
    @org.junit.Test fun sameShortAccessIsNotRefreshedTwice():Unit=runBlocking {
        val n=AtomicInteger();val client=OkHttpClient.Builder().addInterceptor { ch ->
            val i=n.incrementAndGet()
            Response.Builder().request(ch.request()).protocol(Protocol.HTTP_1_1).code(200).message("offline")
                .body("""{"access_token":"${if(i==1)"a" else "unexpected"}","expires_in":15,"refresh_token":"rotated"}""".toResponseBody()).build()
        }.build()
        try {
            val repo=twoAccounts(client);val issued=repo.acquireOrdinaryLogin()
            val result=runCatching { withTimeout(5000){repo.refreshOrdinaryLogin(issued,"a")} }
            assertEquals(1,n.get());assertTrue(result.isFailure);assertEquals("rotated",repo.accounts.value.first().refreshToken)
        }finally{client.dispatcher.executorService.shutdown()}
    }
    @org.junit.Test fun pendingReplacementOfRejectedIntermediateTicketIsJoined():Unit=runBlocking {
        val started=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1);val n=AtomicInteger()
        val client=OkHttpClient.Builder().addInterceptor { ch->
            val i=n.incrementAndGet();if(i==2){started.complete(Unit);release.await(10,java.util.concurrent.TimeUnit.SECONDS)}
            Response.Builder().request(ch.request()).protocol(Protocol.HTTP_1_1).code(200).message("test")
                .body("""{"access_token":"value$i","expires_in":3600,"refresh_token":"v$i"}""".toResponseBody()).build()
        }.build()
        try {
            val repo=twoAccounts(client);val first=repo.acquireOrdinaryLogin();val next=repo.refreshOrdinaryLogin(first,"a")
            val inFlight=async(Dispatchers.IO){repo.refreshOrdinaryLogin(next,"value1")};withTimeout(10000){started.await()}
            val late=async(start=CoroutineStart.UNDISPATCHED){repo.refreshOrdinaryLogin(first,"a")};release.countDown()
            assertEquals("value2",inFlight.await().account.accessToken);assertEquals("value2",late.await().account.accessToken);assertEquals(2,n.get())
        }finally{release.countDown();client.dispatcher.executorService.shutdown()}
    }

    @org.junit.Test fun actualOptimizedRouteAllowsOnlySameOwnerAfterChallenge(): Unit = runBlocking {
        val ticketClient=OkHttpClient.Builder().dns { throw UnknownHostException("offline") }.addInterceptor { chain ->
            check(chain.request().url.encodedPath.endsWith("/token"))
            Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1).message("fake")
                .body("""{"access_token":"updated","expires_in":3600}""".toResponseBody()).build()
        }.build()
        val repo=twoAccounts(ticketClient);val scope=AppScope();val headers=CopyOnWriteArrayList<String>()
        // Inject only the terminal network boundary: the real URL, configured authenticator,
        // credential tag, account repository and last actual network guard are unchanged.
        val transport=OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).dns{throw UnknownHostException("offline")}.addInterceptor { chain ->
            val post=chain.request()
            check(post.url.host=="chatgpt.com" && post.method=="POST" && post.header("Content-Encoding")=="zstd")
            val client=chain.call().javaClass.getDeclaredMethod("getClient").invoke(chain.call()) as OkHttpClient
            val guard=client.networkInterceptors.last()
            fun send(req:Request,code:Int):Response {
                val stub=java.lang.reflect.Proxy.newProxyInstance(Interceptor.Chain::class.java.classLoader,arrayOf(Interceptor.Chain::class.java)) { _,method,_ ->
                    when(method.name){
                        "request"->req
                        "call"->chain.call()
                        "proceed"->{
                            headers+=req.header("Authorization").orEmpty()
                            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test").code(code)
                                .header("Content-Type","text/event-stream").body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody()).build()
                        }
                        else->error(method.name)
                    }
                } as Interceptor.Chain
                return guard.intercept(stub)
            }
            val follow=send(post,401).use{client.authenticator.authenticate(null,it)} ?: throw IOException("no same-login follow-up")
            send(follow,200)
        }.build()
        try {
            val provider=CodexProvider(transport,repo,Json,scope)
            val noSocket=CodexSockets(scope){_,_,_->throw IOException("fixture: no websocket")}
            CodexProvider::class.java.getDeclaredField("traffic\$delegate").apply{isAccessible=true}
                .set(provider,lazyOf(CodexTrafficHub(transport,repo,scope,noSocket)))
            val options=ProviderSetting.Codex(uploadCompression=true,incrementalTransfer=true)
            withTimeout(20000){provider.streamText(options,listOf(UIMessage.user("sample".repeat(6000))),TextGenerationParams(Model(modelId="fixture"))).collect()}
            assertEquals(listOf("Bearer a","Bearer updated"),headers.toList());assertEquals("b",repo.acquireAccount().id)
        }finally{scope.cancel();ticketClient.dispatcher.executorService.shutdown();transport.dispatcher.executorService.shutdown()}
    }

    @org.junit.Test fun joinedRenewalOnlyUpdatesRefreshButDoesNotSpendNewLoginRetry():Unit=runBlocking {
        val started=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1)
        val spent=CopyOnWriteArrayList<String>()
        val client=OkHttpClient.Builder().dns{throw UnknownHostException("offline")}.addInterceptor { ch->
            val req=ch.request();val body=req.body as FormBody
            val token=(0 until body.size).first { body.name(it)=="refresh_token" }.let(body::value)
            spent+=token
            if(token=="seed-a"){started.complete(Unit);release.await(15,java.util.concurrent.TimeUnit.SECONDS)}
            val result=if(token=="seed-a") """{"access_token":"not-installed","refresh_token":"rotated","expires_in":3600}"""
                else """{"access_token":"usable","refresh_token":"next","expires_in":3600}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fake").code(200).body(result.toResponseBody()).build()
        }.build()
        try {
            val repo=twoAccounts(client);repo.setEnabled("b",false)
            val original=repo.acquireOrdinaryLogin()
            val work=async(Dispatchers.IO){runCatching{repo.refreshAgentCredential(original,"a")}}
            withTimeout(10000){started.await()}
            val identity=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""".toByteArray())
            repo.saveLogin("""{"id_token":"demo.$identity.demo","access_token":"new-login","expires_in":3600}""")
            val live=repo.acquireOrdinaryLogin();assertEquals("new-login",live.account.accessToken)
            val follow=async(start=CoroutineStart.UNDISPATCHED){runCatching{repo.refreshOrdinaryLogin(live,"new-login")}}
            assertFalse(follow.isCompleted);release.countDown();work.await()
            val got=follow.await();assertEquals(listOf("seed-a","rotated"),spent.toList())
            assertEquals("usable",got.getOrThrow().account.accessToken)
        }finally{release.countDown();client.dispatcher.executorService.shutdown()}
    }
}
