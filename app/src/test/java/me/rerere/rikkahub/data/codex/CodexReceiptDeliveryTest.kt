package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.AppScope
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class CodexReceiptDeliveryTest {
    // All hostnames are rewritten to one loopback listener even for the pool's refresh/status requests.
    private class Fixture(nearExpiryA:Boolean=false, follow:Boolean=false, private val handle:(String, Map<String,String>)->Reply):AutoCloseable {
        val seen=CopyOnWriteArrayList<Pair<String,String?>>()
        val refreshForms=CopyOnWriteArrayList<String>()
        @Volatile var statusReturnGate:(()->Unit)?=null
        @Volatile var generationReturnGate:(()->Unit)?=null
        val statusHeaders=CompletableDeferred<Unit>(); val started=CompletableDeferred<Unit>(); val badWrite=AtomicBoolean();val serverFailure=AtomicReference<Throwable?>()
        val address=InetAddress.getByAddress(byteArrayOf(127,0,0,1));val server=ServerSocket(0,8,address)
        val workers=CopyOnWriteArrayList<Thread>()
        val accept=thread(isDaemon=true){ try {while(!server.isClosed){val socket=server.accept(); workers+=thread(isDaemon=true){try{socket.use { s-> s.soTimeout=18000;val input=s.getInputStream().bufferedReader();val target=input.readLine().split(' ')[1];val h=mutableMapOf<String,String>();while(true){val line=input.readLine();if(line.isNullOrEmpty())break;h[line.substringBefore(':').lowercase()]=line.substringAfter(':').trim()};val size=h["content-length"]?.toInt()?:0;repeat(size){check(input.read()>=0)};seen+=target to h["authorization"]; val reply=handle(target,h);val bytes=reply.body.toByteArray();s.getOutputStream().apply{write("HTTP/1.1 ${reply.code} Fake\r\nConnection: close\r\nContent-Type: ${reply.type}\r\nContent-Length: ${bytes.size}\r\n${reply.headers}\r\n".toByteArray());flush();reply.afterHead?.invoke();write(bytes);flush()} }}catch(e:Throwable){if(!server.isClosed)serverFailure.compareAndSet(null,e)} }}}catch(e:IOException){if(!server.isClosed)serverFailure.compareAndSet(null,e)} }
        val dispatcher=Dispatcher().apply{maxRequestsPerHost=1;maxRequests=1}; val scope=AppScope()
        init {val field=AppScope::class.java.declaredFields.single{CoroutineScope::class.java.isAssignableFrom(it.type)}.apply{isAccessible=true};(field.get(scope) as CoroutineScope).cancel();field.set(scope,CoroutineScope(SupervisorJob()+Dispatchers.Unconfined))}
        val client=OkHttpClient.Builder().dispatcher(dispatcher).proxy(java.net.Proxy.NO_PROXY).dns{check(it=="127.0.0.1");listOf(address)}.followRedirects(follow).addNetworkInterceptor { nc->nc.proceed(nc.request()).also{res->if(nc.request().url.encodedPath.endsWith("/usage")){statusHeaders.complete(Unit); statusReturnGate?.invoke()} else if(nc.request().url.encodedPath.endsWith("/responses")) generationReturnGate?.invoke()} }.addInterceptor{chain->val req=chain.request()
            if(req.url.encodedPath.endsWith("/token")){(req.body as? FormBody)?.let { form -> (0 until form.size).firstOrNull {form.name(it)=="refresh_token"}?.let {refreshForms.add(form.value(it))} }}
            chain.proceed(req.newBuilder().url(req.url.newBuilder().scheme("http").host("127.0.0.1").port(server.localPort).build()).build())}.build()
        @Volatile var beforeStoreWrite:((CodexAccountState)->Unit)?=null
        private val store=object:CodexAccountPersistence{var state=CodexAccountState(accounts=(if(nearExpiryA)listOf("a","b","c") else listOf("a","b")).map { CodexAccount(id=it,userId="user-$it",name=it,chatgptAccountId="group-$it",accessToken="fake-$it",refreshToken="rt-$it",expiresAt=if(nearExpiryA && it=="a") 0L else Long.MAX_VALUE) });override fun read()=state;override fun write(state:CodexAccountState){beforeStoreWrite?.invoke(state);if(badWrite.get()) throw IOException("synthetic disk fault");this.state=state}}
        var repo=CodexAccountRepository(store,client,Json);var provider=CodexProvider(client,repo,Json,scope)
        fun reopenSyntheticStore(legacyJson: String? = null) {
            // Round-trip only this test's in-memory accounts through the actual product serializer;
            // throw away BOTH original repository and provider. No phone storage or real login.
            val codec=CodexAccountState.serializer();val encoded=legacyJson ?: Json.encodeToString(codec,store.read())
            store.write(Json.decodeFromString(codec,encoded));repo=CodexAccountRepository(store,client,Json);provider=CodexProvider(client,repo,Json,scope)
        }
        suspend fun awaitReceipts() = withTimeout(10000) {
            val parent = scope.coroutineContext[Job]!!
            while (true) {
                val children = parent.children.toList()
                if (children.isEmpty()) break
                children.joinAll()
            }
        }
        suspend fun send(m:CodexAgentCache?)=provider.streamText(ProviderSetting.Codex(),listOf(UIMessage.user("test")),TextGenerationParams(model=Model(modelId="test")).withCodexAgentCache(m)).toList()
        override fun close(){server.close();client.dispatcher.cancelAll();accept.join(1000);workers.forEach{it.join(1500)};client.dispatcher.executorService.shutdown();scope.cancel()}
    }
    private data class Reply(val code:Int=200,val type:String="text/event-stream",val headers:String="",val body:String="data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"answer\"}\n\ndata: {\"type\":\"response.completed\",\"response\":{}}\n\n", val afterHead:(()->Unit)?=null)
    private val used="x-codex-primary-used-percent: 100\r\n"

    @Test fun cacheModeNeverSendsALoginToARedirectedPath(): Unit = runBlocking {
        for (meter in listOf(null, CodexAgentCache("probe"))) {
            Fixture(follow=true) { path, _ ->
                if (path.endsWith("/responses")) Reply(307, "application/json", "Location: /unrelated\r\n", "{}") else Reply()
            }.use { f ->
                f.repo.cacheRoute.setEnabled(true)
                val err = runCatching { withTimeout(8_000) { f.send(meter) } }.exceptionOrNull()
                val calls = f.seen.toList()
                assertEquals(1, calls.count { it.first.endsWith("/responses") })
                assertTrue(calls.all { it.first.endsWith("/responses") || it.first == "/backend-api/wham/usage" })
                assertNotNull(err);assertFalse(err is CancellationException)
            }
        }
    }

    @Test fun completeQuotaOnGenerationFailureIsEnoughAndDoesNotProbe(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        val enough = "x-codex-primary-used-percent: 12\r\nx-codex-secondary-used-percent: 37\r\n"
        Fixture { _, _ -> if (first.getAndSet(false)) Reply(429,"application/json",enough,"{}") else Reply() }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            assertTrue(runCatching { f.send(null) }.isFailure)
            f.awaitReceipts();assertEquals(1,f.seen.size)
            withTimeout(10000) { f.send(null) }
            assertEquals(2, f.seen.size)
            assertTrue(f.seen.all { it.first.endsWith("/responses") && it.second == "Bearer fake-a" })
            assertEquals(37.0, f.repo.accounts.value.first().usage!!.secondary!!.usedPercent,0.0)
        }
    }

    @Test fun oneExhaustedWindowIsEnoughWithoutAProbe(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        Fixture { _, _ -> if (first.getAndSet(false)) Reply(429,"application/json",used,"{}") else Reply() }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            val reset=System.currentTimeMillis()/1000+3600
            f.repo.updateUsage("a",CodexUsageSnapshot(primary=CodexUsageWindow(12.0,300,reset)))
            assertTrue(runCatching { f.send(CodexAgentCache("only")) }.isFailure)
            f.awaitReceipts();assertEquals(1,f.seen.size)
            assertEquals(CodexUsageWindow(100.0,300,reset),f.repo.accounts.value.first().usage!!.primary)
            assertTrue(f.repo.accounts.value.first().isAvailable(reset*1000+1))
            withTimeout(10000) { f.send(null) }
            assertEquals(listOf("Bearer fake-a","Bearer fake-b"), f.seen.map { it.second })
        }
    }

    @Test fun partialHeadersAreKeptWhenTheProbeFindsAnExhaustedWeek(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        Fixture { path, _ -> when {
            path.endsWith("/usage") -> Reply(type="application/json",body="""{"rate_limit":{"secondary_window":{"used_percent":100,"limit_window_seconds":604800}}}""")
            first.getAndSet(false) -> Reply(503,"application/json","x-codex-primary-used-percent: 7\r\n","{}")
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            assertTrue(runCatching { f.send(null) }.isFailure)
            withTimeout(10000) { f.repo.accounts.first { it.first().usage?.secondary?.usedPercent == 100.0 }; f.send(null) }
            assertEquals(7.0,f.repo.accounts.value.first().usage!!.primary!!.usedPercent,0.0)
            assertEquals(listOf("Bearer fake-a","Bearer fake-a","Bearer fake-b"), f.seen.map { it.second })
        }
    }

    @Test fun cacheModeModelCatalogDenialIsNotAChatDenial(): Unit = runBlocking {
        Fixture { path, _ -> when {
            path.contains("/models") -> Reply(401, "application/json", body="{}")
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"fake-a","expires_in":3600}""")
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            val result = runCatching { withTimeout(8_000) { f.provider.listModels(ProviderSetting.Codex()) } }
            assertTrue(result.isFailure); assertFalse(result.exceptionOrNull() is CancellationException)
            assertFalse(f.repo.accounts.value.first().modelAccessRejected)
            withTimeout(10_000) { f.send(null); f.repo.cacheRoute.setEnabled(false); f.send(CodexAgentCache("old")) }
            assertEquals(listOf("Bearer fake-a", "Bearer fake-a"), f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
        }
    }

    @Test fun cacheModeFirst401QuotaIsKeptAcrossARefreshAndSuccess(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        Fixture { path, _ -> when {
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"new-a","expires_in":3600}""")
            first.getAndSet(false) -> Reply(401, "application/json", used, "{}")
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            withTimeout(15_000) { f.send(null); f.send(null); f.send(CodexAgentCache("next")) }
            assertEquals(listOf("Bearer fake-a", "Bearer new-a", "Bearer fake-b", "Bearer fake-b"),
                f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
        }
    }

    @Test fun cacheModeChatChallengeCannotBlockManualUsageCheck(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        Fixture { path, _ -> when {
            path.endsWith("/usage") -> Reply(type="application/json",body="""{"rate_limit":{}}""")
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"new-a","expires_in":3600}""")
            first.getAndSet(false) -> { entered.complete(Unit);check(release.await(15,TimeUnit.SECONDS)); Reply(401, "application/json",body="{}") }
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            val send=async(Dispatchers.IO){f.send(null)}
            val status=async(Dispatchers.IO){entered.await(); f.repo.refreshAccount("a")}
            try {
                withTimeout(8_000) { while(f.dispatcher.queuedCallsCount()==0 && !status.isCompleted){delay(10)} }
                release.countDown()
                withTimeout(5_000){send.await();status.await()}
                assertEquals(1, f.refreshForms.size)
                assertEquals(2, f.seen.count { it.first.endsWith("/responses") })
            } finally { release.countDown();status.cancel();send.cancel();f.client.dispatcher.cancelAll() }
        }
    }

    @Test fun cacheModeSuccessfulLastQuotaReceiptIsVisibleToTheVeryNextRequest(): Unit = runBlocking {
        val hold = CountDownLatch(1)
        val writing = CompletableDeferred<Unit>()
        val first = AtomicBoolean(true)
        Fixture { _, _ -> if (first.getAndSet(false)) Reply(headers = used) else Reply() }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            f.beforeStoreWrite = { state ->
                if (state.accounts.first().usage != null && writing.complete(Unit)) check(hold.await(15, TimeUnit.SECONDS))
            }
            try {
                withTimeout(10_000) { f.send(null) }
                withTimeout(10_000) { writing.await() }
                val next = async(Dispatchers.IO) { f.send(CodexAgentCache("child")) }
                hold.countDown()
                withTimeout(10_000) { next.await() }
                assertEquals(listOf("Bearer fake-a", "Bearer fake-b"), f.seen.map { it.second })
            } finally { hold.countDown() }
        }
    }

    @Test fun cacheModeRefreshStaysWithTheSameLoginAndOnlyRealFailureAdvances(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        Fixture { path, _ -> when {
            path.endsWith("/token") -> Reply(type="application/json", body="""{"access_token":"fresh-a","expires_in":3600}""")
            first.getAndSet(false) -> Reply(401, "application/json", body="{}")
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            withTimeout(12_000) { f.send(null); f.send(CodexAgentCache("follow")) }
            assertEquals(listOf("rt-a"), f.refreshForms.toList())
            assertEquals(listOf("Bearer fake-a", "Bearer fresh-a", "Bearer fresh-a"),
                f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
        }
    }

    @Test fun cacheModeAnOldFailureCannotAdvanceNewlyDraggedOrder(): Unit = runBlocking {
        val first = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val hold = CountDownLatch(1)
        Fixture { _, _ -> if (first.getAndSet(false)) {
            entered.complete(Unit);check(hold.await(25, TimeUnit.SECONDS));Reply(503, "application/json", body="{}")
        } else Reply() }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            val old = async(Dispatchers.IO) { runCatching { f.send(null) }.isFailure }
            try {
                withTimeout(10_000) { entered.await() }
                f.repo.cacheRoute.reordered("b\na")
                hold.countDown()
                assertTrue(withTimeout(10_000) { old.await() })
                withTimeout(10_000) { f.send(CodexAgentCache("new")); f.send(null) }
                assertEquals(listOf("Bearer fake-a", "Bearer fake-b", "Bearer fake-b"), f.seen.map { it.second })
            } finally { hold.countDown() }
        }
    }

    @Test fun finalUnauthorizedOnlyWritesOneQuotaUpdateAndNeverResendsAfterDenial(): Unit = runBlocking {
        val writes = AtomicInteger();val count = AtomicInteger()
        Fixture { path, _ -> when {
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"new-a","expires_in":3600}""")
            count.incrementAndGet()==1 -> Reply(401, "application/json",body="{}")
            count.get()==2 -> Reply(401,"application/json",used,"{}")
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            f.beforeStoreWrite = { state -> if (state.accounts.first().usage != null) writes.incrementAndGet() }
            assertTrue(runCatching { withTimeout(10_000) { f.send(null) } }.isFailure)
            withTimeout(10_000) { f.send(null) }
            assertEquals(listOf("Bearer fake-a", "Bearer new-a", "Bearer fake-b"),f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
            assertEquals("One final 401 must not enqueue its usage receipt twice",1,writes.get())
        }
    }

    @Test fun replacedLoginIsNotAdvancedByItsPredecessorsError(): Unit = runBlocking {
        val entered=CompletableDeferred<Unit>();val oldRelease=CountDownLatch(1);val first=AtomicBoolean(true)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture { _,_-> if (first.getAndSet(false)) {entered.complete(Unit);check(oldRelease.await(25,TimeUnit.SECONDS));Reply(503,"application/json",body="{}") } else Reply() }.use { f ->
            f.repo.cacheRoute.reordered("a\nb");f.repo.cacheRoute.setEnabled(true)
            val old=async(Dispatchers.IO) { runCatching { f.send(null) } }
            try {
                withTimeout(10_000) {entered.await()}
                f.repo.saveLogin("""{"id_token":"$id","access_token":"new-a","refresh_token":"new-rt","expires_in":3600}""")
                oldRelease.countDown();assertTrue(withTimeout(10_000){old.await()}.isFailure)
                withTimeout(10_000){f.send(null)}
                assertEquals(listOf("Bearer fake-a","Bearer new-a"), f.seen.map { it.second })
            } finally { oldRelease.countDown() }
        }
    }

    @Test fun newLoginDuringOldPreflightDoesNotGetExcludedOrMoveTheCursor(): Unit = runBlocking {
        val token=CompletableDeferred<Unit>();val release=CountDownLatch(1)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture(nearExpiryA=true) { path, _ -> if(path.endsWith("/token")) {
            token.complete(Unit);check(release.await(25,TimeUnit.SECONDS))
            Reply(type="application/json",body="""{"access_token":"obsolete","expires_in":3600}""")
        } else Reply() }.use { f ->
            f.repo.cacheRoute.reordered("a\nb\nc");f.repo.cacheRoute.setEnabled(true)
            val old=async(Dispatchers.IO) { f.send(null) }
            try {
                withTimeout(10_000){token.await()}
                f.repo.saveLogin("""{"id_token":"$id","access_token":"new-a","refresh_token":"new-rt","expires_in":3600}""")
                release.countDown();withTimeout(10_000){old.await();f.send(null)}
                assertEquals(listOf("Bearer new-a","Bearer new-a"),f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
                assertEquals(1,f.refreshForms.size)
            } finally { release.countDown();old.cancel() }
        }
    }

    @Test fun manualChoiceConfirmedAfterJoiningARefreshBeforeTheFirstSend(): Unit = runBlocking {
        val exchange = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val claims = """{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a","chatgpt_user_id":"user-a"}}"""
        val id = "x." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray()) + ".x"
        Fixture(nearExpiryA = true) { path, headers -> when {
            path.endsWith("/token") -> {
                exchange.complete(Unit); check(finish.await(30,TimeUnit.SECONDS))
                Reply(type="application/json",body="""{"id_token":"$id","access_token":"joined-a","refresh_token":"new-rt","expires_in":3600}""")
            }
            headers["authorization"] == "Bearer joined-a" -> Reply(503,"application/json",body="{}")
            else -> Reply()
        } }.use { f ->
            val route = f.repo.cacheRoute
            route.reordered("b\na\nc"); route.setEnabled(true)
            withTimeout(12000) { f.send(null) }
            assertEquals("b",route.position.value.current)
            assertTrue(route.selectStart("a",listOf("a","b","c")){true})
            val sending = async(Dispatchers.IO) { runCatching { f.send(null) }.exceptionOrNull() }
            try {
                withTimeout(12000) { exchange.await() }
                val imported = async(Dispatchers.IO) { f.repo.importJsonAccounts("""{"refresh_token":"rt-a"}""") }
                twoWaiting(f); finish.countDown()
                withTimeout(12000) {
                    assertEquals(1,imported.await().successCount)
                    val failure = sending.await(); assertNotNull(failure); assertFalse(failure is CancellationException)
                }
                val after = route.position.value
                // v1080: the freshly joined login is retained until its third actual failure.
                repeat(2) {
                    val failure = runCatching { withTimeout(12000) { f.send(null) } }.exceptionOrNull()
                    assertNotNull(failure);assertFalse(failure is CancellationException)
                }
                assertTrue(route.position.value.advance)
                val nextFailure = runCatching { withTimeout(12000) { f.send(null) } }.exceptionOrNull()
                assertEquals(1,f.refreshForms.size)
                val issued = f.seen.filter { it.first.endsWith("/responses") }.map { it.second }
                assertEquals(listOf("Bearer fake-b","Bearer joined-a","Bearer joined-a","Bearer joined-a","Bearer fake-c"), issued)
                assertNull(nextFailure)
                assertEquals("a", after.current);assertFalse(after.advance);assertNull(after.pending)
                assertEquals("c", route.position.value.current)
            } finally { finish.countDown(); sending.cancel() }
        }
    }

    @Test fun joinedVerifiedImportSupersedesTheOldRequestButDoesNotResendIt(): Unit = runBlocking {
        val entered=CompletableDeferred<Unit>();val oldGo=CountDownLatch(1)
        val exchange=CompletableDeferred<Unit>();val tokenGo=CountDownLatch(1);val posts=AtomicInteger()
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a","chatgpt_user_id":"user-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture { path, _ -> when {
            path.endsWith("/token") -> {
                exchange.complete(Unit);check(tokenGo.await(35,TimeUnit.SECONDS))
                Reply(type="application/json",body="""{"id_token":"$id","access_token":"joined-a","refresh_token":"new-rt","expires_in":3600}""")
            }
            posts.incrementAndGet() == 1 -> { entered.complete(Unit);check(oldGo.await(40,TimeUnit.SECONDS));Reply(503,"application/json",body="{}") }
            posts.get() == 2 -> Reply(401,"application/json",body="{}")
            else -> Reply()
        } }.use { f ->
            f.repo.cacheRoute.reordered("a\nb");f.repo.cacheRoute.setEnabled(true)
            val old=async(Dispatchers.IO){runCatching{f.send(null)}.isFailure}
            try {
                withTimeout(10_000){entered.await()}
                val second=async(Dispatchers.IO){ f.send(null) }
                withTimeout(10_000){exchange.await()}
                val imported=async(Dispatchers.IO){f.repo.importJsonAccounts("""{"refresh_token":"rt-a"}""")}
                twoWaiting(f);tokenGo.countDown()
                withTimeout(12_000) { assertEquals(1,imported.await().successCount);second.await() }
                oldGo.countDown();withTimeout(10_000){assertTrue(old.await());f.send(null)}
                assertEquals(1,f.refreshForms.size)
                assertEquals(listOf("Bearer fake-a","Bearer fake-a","Bearer joined-a","Bearer joined-a"),
                    f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
            } finally {oldGo.countDown();tokenGo.countDown();old.cancel()}
        }
    }

    @Test fun quotaOnlyUpdateDoesNotResubmitFailedPreflight(): Unit = runBlocking {
        val started=CompletableDeferred<Unit>();val release=CountDownLatch(1)
        Fixture(nearExpiryA=true) { path, _ -> if(path.endsWith("/token")) {
            started.complete(Unit);check(release.await(25,TimeUnit.SECONDS));Reply(503,"application/json",body="{}")
        } else Reply() }.use { f ->
            f.repo.cacheRoute.setEnabled(true)
            val send=async(Dispatchers.IO){f.send(null)}
            try {
                withTimeout(10_000){started.await()}
                f.repo.updateUsage("a", CodexUsageSnapshot(primary=CodexUsageWindow(12.0)))
                release.countDown();withTimeout(10_000){send.await();f.send(null)}
                assertEquals(1,f.refreshForms.size)
                assertEquals(listOf("Bearer fake-b","Bearer fake-b"),f.seen.filter { it.first.endsWith("/responses") }.map { it.second })
            } finally {release.countDown();send.cancel()}
        }
    }

    @Test fun waiterOnSupersededRefreshMayUseItsOwnFreshLoginWithoutRotatingAgain(): Unit = runBlocking {
        val started=CompletableDeferred<Unit>();val release=CountDownLatch(1)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture(nearExpiryA=true) { path, _ -> if (path.endsWith("/token")) {
            started.complete(Unit);check(release.await(35,TimeUnit.SECONDS));Reply(503,"application/json",body="{}")
        } else Reply() }.use { f ->
            f.repo.cacheRoute.reordered("a\nb\nc");f.repo.cacheRoute.setEnabled(true)
            val old=async(Dispatchers.IO){f.send(null)}
            try {
                withTimeout(10_000){started.await()}
                f.repo.saveLogin("""{"id_token":"$id","access_token":"new-a","expires_in":3600}""")
                val current=async(Dispatchers.IO){f.send(null)}
                twoWaiting(f);release.countDown()
                withTimeout(12_000){old.await();current.await();f.send(null)}
                assertEquals(1, f.refreshForms.size)
                assertEquals(List(3){"Bearer new-a"}, f.seen.filter {it.first.endsWith("/responses")}.map { it.second })
            } finally { release.countDown();old.cancel() }
        }
    }

    @Test fun cancellingAnImportAfterJoinedCommitBeginsStillNotifiesExactlyTheSavedResult()=cancelJoinedCommit(1)
    @Test fun cancellingBeforeJoinedCommitBeginsDoesNotTreatAnAutomaticRotationAsAUserImport()=cancelJoinedCommit(0)
    @Test fun aFailedJoinedCommitCannotNotifyTheCancelledImporterOfASuccess()=cancelJoinedCommit(2)
    private fun cancelJoinedCommit(mode:Int):Unit=runBlocking {
        val posted=CompletableDeferred<Unit>();val exchange=CompletableDeferred<Unit>();val writing=CompletableDeferred<Unit>();val pGo=CountDownLatch(1);val tGo=CountDownLatch(1);val wGo=CountDownLatch(1);val first=AtomicBoolean(true)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        val signal=AtomicBoolean(false);val dialogFinally=CompletableDeferred<Boolean>()
        Fixture{path,_->when {
            path.endsWith("/usage")->Reply(401,"application/json",body="{}")
            path.endsWith("/token")->{exchange.complete(Unit);check(tGo.await(40,TimeUnit.SECONDS));Reply(type="application/json",body="""{"id_token":"$id","access_token":"fake-a","refresh_token":"new-r","expires_in":3600}""")}
            first.compareAndSet(true,false)->{posted.complete(Unit);check(pGo.await(40,TimeUnit.SECONDS));Reply(401,"application/json",body="{}")}
            else->Reply()
        }}.use {f->
            f.dispatcher.maxRequests=6;f.dispatcher.maxRequestsPerHost=6;f.repo.setEnabled("b",false)
            val child=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("one"))}};try{
                withTimeout(55000){posted.await()};assertTrue(runCatching{f.repo.refreshAccount("a")}.isFailure);pGo.countDown();withTimeout(20000){exchange.await()}
                f.beforeStoreWrite={state->if(state.accounts.any{it.id=="a" && it.refreshToken=="new-r"} && writing.complete(Unit)){
                    check(wGo.await(35,TimeUnit.SECONDS));if(mode==2)throw IOException("synthetic commit failure")}}
                val importer=launch(Dispatchers.IO){try{f.repo.importJsonAccounts("""{"refresh_token":"rt-a"}""",signal)}finally{dialogFinally.complete(signal.get())}}
                twoWaiting(f)
                if(mode==0){importer.cancelAndJoin();assertFalse(dialogFinally.await());tGo.countDown();withTimeout(20000){writing.await()}}
                else{tGo.countDown();withTimeout(20000){writing.await()};importer.cancel();withTimeoutOrNull(450){importer.join()}}
                wGo.countDown();withTimeout(20000){importer.join();child.await()};assertEquals("The dialog finally must observe exactly what the durable joined commit did",mode==1,dialogFinally.await());assertEquals(mode==1,signal.get())
                val row=f.repo.accounts.value.first{it.id=="a"};assertEquals(if(mode==2)"rt-a" else "new-r",row.refreshToken);assertEquals(if(mode==1)CodexTokenStatus.AVAILABLE else CodexTokenStatus.INVALID,row.tokenStatus);assertEquals(listOf("rt-a"),f.refreshForms.toList())
            }finally{pGo.countDown();tGo.countDown();wGo.countDown()}
        }
    }

    @Test fun joiningAnAlreadySentVerifiedExchangeRestoresOrdinarySelectionWithoutSpendingR0Again()=joinedExplicitImport(false)
    @Test fun aGenuinelyNewAccessFromAJoinedVerifiedExchangeIsAvailableToBothConsumers()=joinedExplicitImport(true)
    private fun joinedExplicitImport(different:Boolean):Unit=runBlocking {
        val posted=CompletableDeferred<Unit>();val refreshing=CompletableDeferred<Unit>();val releasePost=CountDownLatch(1);val releaseToken=CountDownLatch(1);val first=AtomicBoolean(true)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x";val at=if(different)"joined-new" else "fake-a"
        Fixture{path,h->when {
            path.endsWith("/usage")->Reply(401,"application/json",body="{}")
            path.endsWith("/token")->{refreshing.complete(Unit);check(releaseToken.await(40,TimeUnit.SECONDS));Reply(type="application/json",body="""{"id_token":"$id","access_token":"$at","refresh_token":"joined-R1","expires_in":3600}""")}
            first.compareAndSet(true,false)->{posted.complete(Unit);check(releasePost.await(40,TimeUnit.SECONDS));Reply(401,"application/json",body="{}")}
            h["authorization"]=="Bearer"->Reply(401,"application/json",body="{}")
            else->Reply()
        }}.use{f->
            f.dispatcher.maxRequests=6;f.dispatcher.maxRequestsPerHost=6;f.repo.setEnabled("b",false)
            val x=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("held"))}};try{withTimeout(55000){posted.await()};assertTrue(runCatching{f.repo.refreshAccount("a")}.isFailure);releasePost.countDown()
                withTimeout(20000){refreshing.await()};val joiningImport=async(Dispatchers.IO){f.repo.importJsonAccounts("""{"refresh_token":"rt-a"}""")};twoWaiting(f);releaseToken.countDown()
                assertEquals(1,joiningImport.await().successCount);assertEquals(different,x.await().isSuccess);f.reopenSyntheticStore();assertEquals("joined-R1",f.repo.accounts.value.first{it.id=="a"}.refreshToken)
                val child=runCatching{f.send(CodexAgentCache("new-child"))};assertEquals(different,child.isSuccess);val ordinary=runCatching{f.send(null)}
                assertTrue("A verified join must have the same ordinary-routing result as an independent import",ordinary.isSuccess)
                assertEquals(listOf("rt-a"),f.refreshForms.toList());assertEquals(if(different)listOf("Bearer fake-a","Bearer joined-new","Bearer joined-new","Bearer joined-new") else listOf("Bearer fake-a","Bearer fake-a"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second})
            }finally{releasePost.countDown();releaseToken.countDown()}
        }
    }

    @Test fun independentImportRestoresOrdinaryStateAfterRejectedChildAndThenRejectedStatus()=runBlocking {
        val exchange=AtomicInteger();val calls=AtomicInteger();val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture {path,h->when {
            path.endsWith("/usage") -> Reply(401,"application/json",body="{}")
            path.endsWith("/token") -> {val rt=if(exchange.incrementAndGet()==1)"r1" else "r2";Reply(type="application/json",body="""{"id_token":"$id","access_token":"fake-a","refresh_token":"$rt","expires_in":3600}""")}
            calls.incrementAndGet()==1 || h["authorization"]=="Bearer" -> Reply(401,"application/json",body="{}")
            else->Reply()
        }}.use{f->
            f.repo.setEnabled("b",false);assertTrue(runCatching{f.send(CodexAgentCache("first"))}.isFailure);assertTrue(runCatching{f.repo.refreshAccount("a")}.isFailure)
            assertEquals(1,f.repo.importJsonAccounts("""{"refresh_token":"new-independent"}""").successCount);f.reopenSyntheticStore()
            assertTrue(runCatching{f.send(CodexAgentCache("child-still-rejected"))}.isFailure);assertEquals(1,calls.get())
            assertTrue("A verified import should restore ordinary routing even after a failed status check",runCatching{f.send(null)}.isSuccess)
            assertEquals(listOf("Bearer fake-a","Bearer fake-a"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second});assertEquals(listOf("rt-a","new-independent"),f.refreshForms.toList())
        }
    }

    @Test fun cancelledChildsObserved401RemainsWithAnAlreadySubmittedImportThatEchoesAccess()=cancelBeforeImportCommits(false)
    @Test fun cancelledChildsObserved401DoesNotTaintAnImportsGenuinelyNewAccess()=cancelBeforeImportCommits(true)
    private fun cancelBeforeImportCommits(different:Boolean):Unit=runBlocking {
        val first=AtomicBoolean(true); val posted=CompletableDeferred<Unit>();val importing=CompletableDeferred<Unit>();val go401=CountDownLatch(1);val finish=CountDownLatch(1)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x";val reply=if(different)"fresh-access" else "fake-a"
        Fixture {path,_->when {
            path.endsWith("/token") -> {importing.complete(Unit);check(finish.await(35,TimeUnit.SECONDS));Reply(type="application/json",body="""{"id_token":"$id","access_token":"$reply","refresh_token":"rotated-r","expires_in":3600}""")}
            first.compareAndSet(true,false) -> {posted.complete(Unit);check(go401.await(35,TimeUnit.SECONDS));Reply(401,"application/json","x-codex-primary-used-percent: 31\r\n","{}")}
            else -> Reply()
        }}.use {f->
            f.dispatcher.maxRequests=6;f.dispatcher.maxRequestsPerHost=6;f.repo.setEnabled("b",false)
            val work=launch(Dispatchers.IO){runCatching{f.send(CodexAgentCache("cancel"))}};try {withTimeout(65000){posted.await()}
                val imp=async(Dispatchers.IO){f.repo.importJsonAccounts("""{"refresh_token":"rt-a"}""")};withTimeout(20000){importing.await()};go401.countDown()
                // A header usable ONLY on this 401 proves the receipt reached the real provider.
                withTimeout(20000){f.repo.accounts.first{it.first{row->row.id=="a"}.usage?.primary?.usedPercent==31.0}};work.cancelAndJoin();finish.countDown();assertEquals(1,imp.await().successCount)
                f.reopenSyntheticStore();assertEquals("rotated-r",f.repo.accounts.value.first{it.id=="a"}.refreshToken);val after=runCatching{f.send(CodexAgentCache("after-cancel"))}
                assertEquals(if(different)listOf("Bearer fake-a","Bearer fresh-access") else listOf("Bearer fake-a"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second});assertEquals(different,after.isSuccess);assertEquals(listOf("rt-a"),f.refreshForms.toList())
            }finally{go401.countDown();finish.countDown()}
        }
    }

    @Test fun authenticationSuccessEchoingThePhysicallyRejectedTicketCannotResendItOnTheNextChild() = runBlocking {
        Fixture {path,_->when {
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"fake-a","refresh_token":"rotated-r1","expires_in":3600}""")
            else -> Reply(401,"application/json",body="{}")
        }}.use { f ->
            f.repo.setEnabled("b",false);assertTrue(runCatching{f.send(CodexAgentCache("first"))}.isFailure)
            assertEquals("rotated-r1",f.repo.accounts.value.single{it.id=="a"}.refreshToken)
            f.reopenSyntheticStore();assertTrue(runCatching{f.send(CodexAgentCache("after-reopen"))}.isFailure)
            assertEquals(listOf("Bearer fake-a"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second});assertEquals(listOf("rt-a"),f.refreshForms.toList())
        }
    }

    @Test fun aDirectory401IsNotProofThatTheNewAccessFailsGeneration() = runBlocking {
        Fixture {path,_->when {
            path.substringBefore('?').endsWith("/models") -> Reply(401,"application/json",body="{}")
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"works-for-generation","refresh_token":"r-directory","expires_in":3600}""")
            path.endsWith("/usage") -> Reply(type="application/json",body=healthyBoth)
            else -> Reply()
        }}.use { f ->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4 // the ordinary directory's authenticator does its own HTTP refresh
            f.repo.setEnabled("b",false);assertTrue(runCatching{withTimeout(25000){f.provider.listModels(ProviderSetting.Codex())}}.isFailure)
            withTimeout(20000){f.repo.accounts.first{rows->rows.first{it.id=="a"}.tokenStatus==CodexTokenStatus.INVALID}}
            assertEquals(2,f.seen.count{it.first.substringBefore('?').endsWith("/models")});assertTrue(f.seen.none{it.first.endsWith("/responses")})
            f.repo.refreshAccount("a");f.reopenSyntheticStore();assertTrue("Directory rejection must not retire the same working generation access",runCatching{f.send(CodexAgentCache("first-real-generation"))}.isSuccess)
            assertEquals(listOf("Bearer works-for-generation"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second})
        }
    }

    @Test fun aFailedChildBindingWriteDoesNotDiscardTheActualFinalModel401() = runBlocking {
        val saved=AtomicReference<String?>(null);val attempted=CompletableDeferred<Unit>()
        val pin=CodexAgentAccountPin(load={saved.get()},persist={v->if(v.startsWith("!")){attempted.complete(Unit);throw IOException("synthetic private binding store failure")};saved.set(v)})
        Fixture {path,_-> if(path.endsWith("/token")) Reply(type="application/json",body="""{"access_token":"rejected-final","refresh_token":"r-next","expires_in":3600}""") else Reply(401,"application/json",body="{}") }.use { f ->
            f.repo.setEnabled("b",false);val child=CodexAgentCache("parent","failed-bind",pin)
            assertTrue(runCatching{f.send(child)}.isFailure);withTimeout(20000){attempted.await()}
            // A subsequent repository operation serializes behind the running receipt commit.
            f.repo.setEnabled("b",false);f.reopenSyntheticStore();val n=f.seen.count{it.first.endsWith("/responses")};assertEquals(2,n)
            assertTrue(runCatching{f.send(CodexAgentCache("new"))}.isFailure)
            assertEquals("Thread-local storage failure must not erase the account rejection",n,f.seen.count{it.first.endsWith("/responses")});assertEquals(listOf("rt-a"),f.refreshForms.toList())
        }
    }

    @Test fun sameAccessImportAfterHealthyStatusCannotReRetireOrdinaryCallsForAChild() = runBlocking {
        val n=AtomicInteger();val calls=AtomicInteger();val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture {path,h-> when {
            path.endsWith("/usage") -> Reply(type="application/json",body=healthyBoth)
            path.endsWith("/token") -> {val rt=if(n.incrementAndGet()==1) "r1" else "r2";Reply(type="application/json",body="""{"id_token":"$id","access_token":"child-rejected","refresh_token":"$rt","expires_in":3600}""")}
            calls.incrementAndGet()<=2 || h["authorization"]=="Bearer" -> Reply(401,"application/json",body="{}")
            else -> Reply()
        }}.use {f->
            f.repo.setEnabled("b",false);assertTrue(runCatching{f.send(CodexAgentCache("child"))}.isFailure)
            withTimeout(20000){f.repo.accounts.first{rows->rows.first{it.id=="a"}.tokenStatus==CodexTokenStatus.INVALID}}
            f.repo.refreshAccount("a");assertEquals(1,f.repo.importJsonAccounts("""{"refresh_token":"independently-verified"}""").successCount);f.reopenSyntheticStore()
            assertTrue(runCatching{f.send(CodexAgentCache("still-blocked"))}.isFailure);assertEquals(2,calls.get())
            assertTrue("Unmarked ordinary calls retain their existing usable account",runCatching{f.send(null)}.isSuccess)
            assertEquals(listOf("Bearer fake-a","Bearer child-rejected","Bearer child-rejected"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second});assertEquals(2,n.get())
        }
    }

    @Test fun aShippedAccountRecordWithoutAnyRejectionFlagStillSelectsItsPreviousLogin() = runBlocking {
        Fixture {_,_->Reply()}.use { f ->
            // Literal old schema; do not construct it by serializing the new Kotlin model.
            f.reopenSyntheticStore("""{"accounts":[{"id":"a","name":"A","chatgptAccountId":"group-a","accessToken":"unused-disabled","refreshToken":"old-ra","expiresAt":4000000000000,"enabled":false},{"id":"b","name":"B","chatgptAccountId":"group-b","accessToken":"legacy-good","refreshToken":"old-rb","expiresAt":4000000000000,"tokenStatus":"AVAILABLE"}],"nextAccountIndex":1}""")
            assertEquals(listOf("a","b"),f.repo.accounts.value.map{it.id});assertFalse(f.repo.accounts.value.first().enabled)
            f.send(CodexAgentCache("legacy"));f.reopenSyntheticStore();f.send(CodexAgentCache("legacy-again"))
            assertEquals(listOf("Bearer legacy-good","Bearer legacy-good"),f.seen.map{it.second});assertTrue(f.refreshForms.isEmpty())
        }
    }

    @Test fun quotaSuccessAndUnchangedInteractiveLoginDoNotReviveARejectedGenerationTicketButNewAccessDoes() = runBlocking {
        Fixture {p,_->if(p.endsWith("/usage")) Reply(type="application/json",body=healthyBoth) else Reply()}.use { f->
            val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
            val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
            fun login(at:String)="""{"id_token":"$id","access_token":"$at","refresh_token":"interactive-rt","expires_in":3600}"""
            f.repo.setEnabled("b",false);f.repo.markGenerationInvalid("a","fake-a");f.reopenSyntheticStore()
            f.repo.refreshAccount("a");assertTrue("Quota service is not the model endpoint",runCatching{f.send(CodexAgentCache("after-status"))}.isFailure)
            f.repo.saveLogin(login("fake-a"));assertTrue("Same access is still rejected",runCatching{f.send(CodexAgentCache("after-same"))}.isFailure)
            f.repo.saveLogin(login("genuinely-new"));f.reopenSyntheticStore();f.send(CodexAgentCache("after-new"))
            assertEquals(listOf("Bearer genuinely-new"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second});assertTrue(f.refreshForms.isEmpty())
        }
    }

    @Test fun aFailedSaveCannotLeaveAPhantomRejectionAfterReopen() = runBlocking {
        Fixture {_,_->Reply()}.use { f->
            f.repo.setEnabled("b",false);f.badWrite.set(true);assertTrue(runCatching{f.repo.markGenerationInvalid("a","fake-a")}.isFailure)
            f.badWrite.set(false);f.reopenSyntheticStore();f.send(CodexAgentCache("after-failed-write"))
            assertEquals(listOf("Bearer fake-a"),f.seen.map{it.second});assertTrue(f.refreshForms.isEmpty())
        }
    }

    @Test fun aRealFirst401AndRejectedRefreshArePositiveEvidenceAgainstTheSameAccess()=reimportAfterDenial(1)
    @Test fun reopeningSerializedFinal401CannotResurrectTheSameModelAccess()=reimportAfterDenial(2)
    @Test fun reopeningSerializedRefreshOnlyFailureStillAcceptsVerifiedSameWorkingAccess()=reimportAfterDenial(3)
    private fun reimportAfterDenial(mode:Int):Unit=runBlocking {
        val exchanges=AtomicInteger();val verified=AtomicBoolean(false)
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        val reissued=if(mode==2) "T-final" else "T-initial"
        Fixture {path,_-> when {
            path.endsWith("/token") && exchanges.incrementAndGet()==1 -> if(mode==2) Reply(type="application/json",body="""{"access_token":"T-final","refresh_token":"R1","expires_in":3600}""") else Reply(400,"application/json",body="""{"error":"invalid_grant"}""")
            path.endsWith("/token") -> {verified.set(true);Reply(type="application/json",body="""{"id_token":"$id","access_token":"$reissued","refresh_token":"verified-R2","expires_in":3600}""")}
            !verified.get() -> Reply(401,"application/json",body="{}")
            mode!=3 -> Reply(401,"application/json",body="{}")
            else->Reply()
        }}.use { f->
            f.repo.setEnabled("b",false);f.repo.saveLogin("""{"id_token":"$id","access_token":"T-initial","refresh_token":"R0","expires_in":${if(mode==3)20 else 3600}}""")
            assertTrue(runCatching{f.send(CodexAgentCache("before"))}.isFailure);withTimeout(15000){f.repo.accounts.first {rows->rows.first{it.id=="a"}.tokenStatus==CodexTokenStatus.INVALID}}
            val before=f.seen.count {it.first.endsWith("/responses")};assertEquals(when(mode){1->1;2->2;else->0},before)
            if(mode!=1) f.reopenSyntheticStore()
            assertEquals(1,f.repo.importJsonAccounts("""{"refresh_token":"verified-independent-rt"}""").successCount)
            assertEquals("verified-R2",f.repo.accounts.value.first{it.id=="a"}.refreshToken)
            val after=runCatching{f.send(CodexAgentCache("after"))};val sent=f.seen.filter{it.first.endsWith("/responses")}
            assertEquals("Only never-rejected access may be sent after verified re-import",if(mode==3)1 else 0,sent.size-before)
            assertEquals(mode==3,after.isSuccess);assertEquals(listOf("R0","verified-independent-rt"),f.refreshForms.toList())
        }
    }

    @Test fun lateGenerationCallbackCannotOverrideStatusWhoseHeadersActuallyCameLater()=runBlocking {
        val recv=CompletableDeferred<Unit>();val go=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture {p,_->if(p.endsWith("/usage")) Reply(type="application/json",body=healthyBoth) else if(first.compareAndSet(true,false)) Reply(headers=used) else Reply()}.use {f->
            f.dispatcher.maxRequests=5;f.dispatcher.maxRequestsPerHost=5;f.generationReturnGate={recv.complete(Unit);check(go.await(35,TimeUnit.SECONDS))}
            val child=CodexAgentCache("old");val g=async(Dispatchers.IO){f.send(child)}
            try {withTimeout(55000){recv.await()};f.repo.refreshAccount("a");go.countDown();g.await();f.generationReturnGate=null;f.send(child)
                assertEquals("An older on-wire 100% header cannot supersede a newer two-window status", "Bearer fake-a", f.seen.last().second)
                assertEquals(11.0,f.repo.accounts.value.first{it.id=="a"}.usage?.primary?.usedPercent)
            } finally {go.countDown()}
        }
    }

    @Test fun aNewlyVerifiedRefreshCredentialCanRestoreTheSameNeverRejectedAccess()=runBlocking {
        val n=AtomicInteger();val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture{path,_->when {
            path.endsWith("/token") && n.incrementAndGet()==1 -> Reply(400,"application/json",body="""{"error":"invalid_grant"}""")
            path.endsWith("/token") -> Reply(type="application/json",body="""{"id_token":"$id","access_token":"still-works","refresh_token":"replacement-rt","expires_in":3600}""")
            else -> Reply()
        }}.use {f->
            f.repo.setEnabled("b",false);f.repo.saveLogin("""{"id_token":"$id","access_token":"still-works","refresh_token":"expired-rt","expires_in":20}""")
            val child=CodexAgentCache("one");assertTrue(runCatching{f.send(child)}.isFailure);assertEquals(CodexTokenStatus.INVALID,f.repo.accounts.value.single{it.id=="a"}.tokenStatus)
            assertFalse(f.seen.any {it.first.endsWith("/responses")});val imported=f.repo.importJsonAccounts("""{"refresh_token":"valid-new-rt"}""");assertEquals(1,imported.successCount)
            val actual=runCatching{f.send(child)};assertTrue("A failed old refresh credential must not be treated as a rejected model access ticket",actual.isSuccess)
            assertEquals("Bearer still-works",f.seen.single{it.first.endsWith("/responses")}.second);assertEquals(listOf("expired-rt","valid-new-rt"),f.refreshForms.toList());assertEquals("replacement-rt",f.repo.accounts.value.single{it.id=="a"}.refreshToken)
        }
    }

    @Test fun afterHardDenialObserverCannotSpendNewRefreshWhenExchangeReturnsItsOriginallyRejectedTicket()=observeAfterHard(false,"fake-a")
    @Test fun verifiedImportCannotResurrectHardRejectedAccessOrMakeObserverSpendR2()=observeAfterHard(true,"T1")
    @Test fun verifiedImportMayGiveThePassiveWaiterAGenuinelyNewTicket()=observeAfterHard(true,"T2")
    private fun observeAfterHard(importing:Boolean, resultAccess:String):Unit=runBlocking {
        val accepted=CompletableDeferred<Unit>();val go=CountDownLatch(1);val n=AtomicInteger()
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture {p,_->when {
            p.endsWith("/token") && n.incrementAndGet()==1 -> {accepted.complete(Unit);check(go.await(35,TimeUnit.SECONDS));Reply(type="application/json",body="""{"id_token":"$id","access_token":"$resultAccess","refresh_token":"R2","expires_in":3600}""")}
            p.endsWith("/token") -> Reply(400,"application/json",body="{}")
            else -> Reply()
        }}.use {f->
            f.repo.setEnabled("b",false);val pin=CodexAgentAccountPin();val old=f.repo.acquireAgentAccount(pin)
            f.repo.saveLogin("""{"id_token":"$id","access_token":"T1","refresh_token":"R1","expires_in":3600}""");val current=f.repo.acquireAgentAccount(pin)
            f.repo.saveLogin("""{"id_token":"$id","access_token":"T1","refresh_token":"R1","expires_in":20}""")
            val work=async(Dispatchers.IO){if(importing) f.repo.importJsonAccounts("""{"refresh_token":"R1"}""") else runCatching {f.send(CodexAgentCache("independent"))}}
            try {withTimeout(55000){accepted.await()};f.repo.recordAgentAccountResult(pin,current,401,null,true,f.repo.nextObservation());assertEquals(CodexTokenStatus.INVALID,f.repo.accounts.value.first {it.id=="a"}.tokenStatus)
                val observer=async(start=CoroutineStart.UNDISPATCHED) {runCatching{f.repo.refreshAgentCredential(old,old.account.accessToken)}};assertFalse(observer.isCompleted)
                if(!importing) work.cancelAndJoin();go.countDown();val answer=observer.await();if(importing)work.await()
                val account=f.repo.accounts.value.first {it.id=="a"};assertEquals("The already-sent exchange still commits its rotation", "R2",account.refreshToken)
                assertEquals("Passive observer never spends R2",listOf("R1"),f.refreshForms.toList());assertEquals(resultAccess=="T2",answer.isSuccess)
                if(importing) {
                    // A verified import restores the ordinary account irrespective of the
                    // separate child rejection flag. Check both consumers, not just a status label.
                    assertEquals(CodexTokenStatus.AVAILABLE,account.tokenStatus);assertEquals("a",f.repo.acquireAccount().id)
                    assertEquals(resultAccess=="T2",runCatching{f.repo.acquireAgentAccount(CodexAgentAccountPin())}.isSuccess)
                }
            } finally {go.countDown()}
        }
    }

    @Test fun aFinalPhysical401CannotBeUndoneByARefreshEchoingTheSameAccess()=competingFinal401(false)
    @Test fun aFinalPhysical401DoesNotBanADifferentAccessFromAnAlreadySentRefresh()=competingFinal401(true)
    @Test fun hardDenialBeforeTheLate401StillAcceptsAnAlreadySentGenuineReplacement()=competingFinal401(true, finalFirst=true)
    @Test fun hardDenialBeforeTheLate401StillRejectsAnAlreadySentEcho()=competingFinal401(false, finalFirst=true)
    private fun competingFinal401(different:Boolean, finalFirst:Boolean=false):Unit=runBlocking {
        val t0=AtomicInteger();val t1=AtomicInteger();val exchanges=AtomicInteger()
        val xStarted=CompletableDeferred<Unit>();val yRetried=CompletableDeferred<Unit>();val preStarted=CompletableDeferred<Unit>()
        val xGo=CountDownLatch(1);val yGo=CountDownLatch(1);val preGo=CountDownLatch(1)
        Fixture {path,h->when {
            path.endsWith("/token") -> if(exchanges.incrementAndGet()==1) Reply(type="application/json",body="""{"access_token":"T1","refresh_token":"R1","expires_in":20}""")
                else {preStarted.complete(Unit);check(preGo.await(40,TimeUnit.SECONDS));val at=if(different)"T2" else "T1";Reply(type="application/json",body="""{"access_token":"$at","refresh_token":"R2","expires_in":3600}""")}
            h["authorization"]=="Bearer fake-a" -> {if(t0.incrementAndGet()==1){xStarted.complete(Unit);check(xGo.await(40,TimeUnit.SECONDS))};Reply(401,"application/json",body="{}")}
            h["authorization"]=="Bearer T1" && t1.incrementAndGet()==1 -> {yRetried.complete(Unit);check(yGo.await(40,TimeUnit.SECONDS));Reply(401,"application/json",body="{}")}
            else -> Reply()
        }}.use{ f->
            f.dispatcher.maxRequests=8;f.dispatcher.maxRequestsPerHost=8;f.repo.setEnabled("b",false)
            // A second, synchronously started observer of this SAME original physical identity
            // proves the late handshake reached the repository after invalidation, before release.
            val probeLogin=if (finalFirst) f.repo.acquireAgentAccount(CodexAgentAccountPin()) else null
            val x=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("x"))}}
            try{withTimeout(65000){xStarted.await()};val y=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("y"))}};withTimeout(20000){yRetried.await()}
                val z=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("z"))}};withTimeout(20000){preStarted.await()}
                if (!finalFirst) {xGo.countDown();twoWaiting(f)}
                yGo.countDown();assertTrue(y.await().isFailure);withTimeout(15000){f.repo.accounts.first{rows->rows.first{it.id=="a"}.tokenStatus==CodexTokenStatus.INVALID}}
                val probe=probeLogin?.let { login ->
                    xGo.countDown();async(start=CoroutineStart.UNDISPATCHED) {runCatching { f.repo.refreshAgentCredential(login,login.account.accessToken) }}
                }
                if (different && finalFirst) assertFalse("Late handshake dropped a still-running exchange",checkNotNull(probe).isCompleted)
                preGo.countDown();probe?.let { assertEquals(different,it.await().isSuccess) };val xOK=x.await().isSuccess;val zOK=z.await().isSuccess;val live=f.repo.accounts.value.first {it.id=="a"}
                assertEquals("A genuine final 401 retires T1, not the still-issued refresh or a replacement T2",different,xOK)
                assertEquals(different,zOK);assertEquals("R2",live.refreshToken);assertEquals(if(different)CodexTokenStatus.AVAILABLE else CodexTokenStatus.INVALID,live.tokenStatus)
                val sent=f.seen.filter{it.first.endsWith("/responses")}.map{it.second};assertEquals(1,sent.count{it=="Bearer T1"});assertEquals(if(different)2 else 0,sent.count{it=="Bearer T2"});assertEquals(listOf("rt-a","R1"),f.refreshForms.toList())
            }finally{xGo.countDown();yGo.countDown();preGo.countDown()}
        }
    }

    @Test fun physical401AfterSameIdDeletionAndReloginDoesNotRetryWithRecreatedAccount()=retiredInFlight(true)
    @Test fun aLateQuotaReceiptDoesNotExhaustARecreatedSameIdLogin()=retiredInFlight(false)
    private fun retiredInFlight(reject:Boolean):Unit=runBlocking {
        val start=CompletableDeferred<Unit>();val resume=CountDownLatch(1);val n=AtomicInteger()
        Fixture {path,_->if(path.endsWith("/responses") && n.incrementAndGet()==1){start.complete(Unit);check(resume.await(35,TimeUnit.SECONDS));if(reject) Reply(401,"application/json",body="{}") else Reply(headers=used)} else Reply()}.use {f->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4;f.repo.setEnabled("a",false);f.repo.setEnabled("b",false)
            val claims="""{"sub":"user-stable","https://api.openai.com/auth":{"chatgpt_account_id":"group-stable"}}"""
            val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
            fun login(at:String,rt:String)="""{"id_token":"$id","access_token":"$at","refresh_token":"$rt","expires_in":3600}"""
            val original=f.repo.saveLogin(login("before-delete","old-rt"));val child=CodexAgentCache("old-task")
            val work=async(Dispatchers.IO){runCatching{f.send(child)}}
            try {withTimeout(65000){start.await()};f.repo.delete(original.id);val recreated=f.repo.saveLogin(login("after-relogin","new-rt"));assertEquals(original.id,recreated.id)
                resume.countDown();val old=work.await()
                if(reject){assertTrue("The old generation may not use a new login after delete",old.isFailure);assertEquals(1,n.get())} else assertTrue(old.isSuccess)
                val fresh=runCatching {f.send(CodexAgentCache("new-task"))};assertTrue("The re-created account must keep its own quota",fresh.isSuccess)
                assertEquals(listOf("Bearer before-delete","Bearer after-relogin"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second});assertTrue(f.refreshForms.isEmpty())
            } finally {resume.countDown()}
        }
    }

    private suspend fun twoWaiting(f:Fixture) {
        val repoType=CodexAccountRepository::class.java
        val lock=repoType.getDeclaredField("mutex").apply{isAccessible=true}.get(f.repo) as kotlinx.coroutines.sync.Mutex
        val flights=repoType.getDeclaredField("agentExchanges").apply{isAccessible=true}
        withTimeout(20000){while(true){val waiting=lock.withLock {
        val f0=(flights.get(f.repo) as Map<*,*>).values.firstOrNull()?:return@withLock 0
        synchronized(f0){(f0.javaClass.getDeclaredField("interest").apply{isAccessible=true}.get(f0) as Map<*,*>).size}
        };if(waiting>=2)break;delay(8)}}
    }

    @Test fun late401CanReplayWithAnUnrejectedTicketReturnedByProactiveRotation():Unit=runBlocking {
        val old=CompletableDeferred<Unit>();val rotate=CompletableDeferred<Unit>();val oldGo=CountDownLatch(1);val tokenGo=CountDownLatch(1)
        Fixture {path,h->when {
            path.endsWith("/token")->{rotate.complete(Unit);check(tokenGo.await(35,TimeUnit.SECONDS));Reply(type="application/json",body="""{"access_token":"near-a","refresh_token":"rotated-a","expires_in":3600}""")}
            h["authorization"]=="Bearer fake-a"->{old.complete(Unit);check(oldGo.await(35,TimeUnit.SECONDS));Reply(401,"application/json",body="{}")}
            else->Reply()
        } }.use {f->
            f.dispatcher.maxRequests=6;f.dispatcher.maxRequestsPerHost=6;f.repo.setEnabled("b",false)
            val first=async(Dispatchers.IO){runCatching {f.send(CodexAgentCache("first"))}}
            try {withTimeout(65000){old.await()};val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
                val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
                f.repo.saveLogin("""{"id_token":"$id","access_token":"near-a","refresh_token":"near-rt","expires_in":20}""")
                val second=async(Dispatchers.IO){runCatching {f.send(CodexAgentCache("second"))}};withTimeout(20000){rotate.await()};oldGo.countDown()
                // Synchronize on two real waiters before releasing the HTTP response. No sleeps
                // used to infer ordering; assertions below inspect physical requests, not this map.
                twoWaiting(f);tokenGo.countDown();assertTrue(second.await().isSuccess)
                assertTrue("Pre-expiry refresh is not an authentication rejection of near-a",first.await().isSuccess)
                assertEquals(listOf("near-rt"),f.refreshForms.toList());assertEquals(listOf("Bearer fake-a","Bearer near-a","Bearer near-a"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second})
            } finally {oldGo.countDown();tokenGo.countDown()}
        }
    }

    @Test fun pendingHandshakeUsesNewIndependentLoginRatherThanTheObsoleteImportsError() = checkWaitingHandshake(1)
    @Test fun pendingHandshakeExchangesOnlyTheInheritedAndNowRotatedRefreshCredential() = checkWaitingHandshake(2)
    @Test fun waitingHandshakeCannotBorrowADeletedThenRecreatedAccount() = checkWaitingHandshake(3)
    private fun checkWaitingHandshake(scenario: Int): Unit = runBlocking {
        val accepted=CompletableDeferred<Unit>();val finish=CountDownLatch(1);val exchange=AtomicInteger()
        val claims="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture {path,_-> when {
            path.endsWith("/token") && exchange.incrementAndGet()==1 -> {accepted.complete(Unit);check(finish.await(35,TimeUnit.SECONDS));Reply(type="application/json",body="""{"id_token":"$id","access_token":"from-import","refresh_token":"rotated-a","expires_in":3600}""")}
            path.endsWith("/token") -> Reply(type="application/json",body="""{"access_token":"final-a","refresh_token":"next-a","expires_in":3600}""")
            else -> Reply()
        } }.use { f ->
            val issued=f.repo.acquireAgentAccount(CodexAgentAccountPin())
            val imp=async(Dispatchers.IO){f.repo.importJsonAccounts("""{"refresh_token":"rt-a"}""")}
            try {withTimeout(55000){accepted.await()};val extra=if(scenario==2) "" else ",\"refresh_token\":\"independent-rt\""
                val login="""{"id_token":"$id","access_token":"relogin-a","expires_in":3600$extra}"""
                if(scenario==2) f.repo.saveLogin(login)
                val rejected=if(scenario==2) "relogin-a" else issued.account.accessToken
                // Start synchronously up to the first real suspension on the pending import.
                val waiting=async(start=CoroutineStart.UNDISPATCHED){runCatching { f.repo.refreshAgentCredential(issued,rejected) }}
                assertFalse(waiting.isCompleted)
                if(scenario==3) f.repo.delete(issued.account.id)
                if(scenario!=2) f.repo.saveLogin(login)
                finish.countDown();val result=waiting.await();val report=imp.await()
                assertEquals(if(scenario==2)1 else 0,report.successCount)
                if(scenario==3) assertTrue("Deleting a login severs a pending request",result.isFailure)
                else assertEquals("Resolve against THIS request's rejected access ticket",if(scenario==2)"final-a" else "relogin-a",result.getOrNull()?.account?.accessToken)
                assertEquals(if(scenario==2) listOf("rt-a","rotated-a") else listOf("rt-a"),f.refreshForms.toList())
            } finally {finish.countDown()}
        }
    }

    @Test fun identified429StillExpiresWhenItsLocalReceiptIsAppliedAfterTheKnownReset()=runBlocking {
        Fixture {_,_->Reply()}.use { f ->
            val child=CodexAgentCache("one");f.send(child);val account=f.repo.acquireAgentAccount(child.accountPin)
            val reset=System.currentTimeMillis()/1000-3
            // Headers were received before the window reset, but this save ran after reset.
            val usage=CodexUsageSnapshot(primary=CodexUsageWindow(100.0,resetsAt=reset),updatedAt=(reset-1)*1000)
            f.repo.recordAgentAccountResult(child.accountPin,account,429,usage,false,f.repo.nextObservation());f.send(child)
            assertEquals(listOf("Bearer fake-a","Bearer fake-a"),f.seen.map{it.second})
        }
    }

    @Test fun aRefreshThatReturnsExactlyTheRejectedCredentialsNeverLoops()=runBlocking {
        Fixture {path,_-> if(path.endsWith("/token")) Reply(type="application/json",body="""{"access_token":"fake-a","refresh_token":"rt-a","expires_in":3600}""") else Reply(401,"application/json",body="{}") }.use { f ->
            assertTrue(withTimeout(15000){runCatching {f.send(CodexAgentCache("one"))}.isFailure});assertEquals(listOf("rt-a"),f.refreshForms.toList());assertEquals(1,f.seen.count{it.first.endsWith("/responses")})
        }
    }

    private val healthyBoth = """{"rate_limit":{"primary_window":{"used_percent":11},"secondary_window":{"used_percent":12}}}"""

    @Test fun aStatus401CannotCancelAnAlreadySentGenerationsOwnRefresh() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val go = CountDownLatch(1); val exchanges = AtomicInteger()
        Fixture { path, headers -> when {
            path.endsWith("/usage") -> Reply(401, "application/json", body="{}")
            path.endsWith("/token") -> { exchanges.incrementAndGet(); Reply(type="application/json",body="""{"access_token":"renewed-a","refresh_token":"rotated-a","expires_in":3600}""") }
            headers["authorization"] == "Bearer fake-a" -> { entered.complete(Unit); check(go.await(30,TimeUnit.SECONDS)); Reply(401,"application/json",body="{}") }
            else -> Reply()
        } }.use { f ->
            f.dispatcher.maxRequests=4; f.dispatcher.maxRequestsPerHost=4
            val child=async(Dispatchers.IO) { runCatching { f.send(CodexAgentCache("child")) } }
            try {
                withTimeout(65000) { entered.await() }; assertTrue(runCatching { f.repo.refreshAccount("a") }.isFailure)
                go.countDown(); val answer=child.await()
                assertEquals("The in-flight child must attempt exactly one same-login refresh",1,exchanges.get())
                assertTrue(answer.getOrThrow().filterIsInstance<StreamChunk.TextDelta>().any { it.text=="answer" })
                assertEquals(listOf("Bearer fake-a","Bearer renewed-a"),f.seen.filter { it.first.endsWith("/responses") }.map {it.second})
            } finally { go.countDown() }
        }
    }

    @Test fun completedLimitReceiptYieldsToNewerBothHealthyWindows() = runBlocking {
        val post=AtomicInteger()
        Fixture { path, _ -> when {
            path.endsWith("/usage") -> Reply(type="application/json",body=healthyBoth)
            post.incrementAndGet()==1 -> Reply(headers=used)
            else -> Reply()
        } }.use { f ->
            val child=CodexAgentCache("child"); f.send(child)
            withTimeout(15000) { f.repo.accounts.first { rows->rows.first {it.id=="a"}.usage?.primary?.usedPercent==100.0 } }
            f.repo.refreshAccount("a"); f.send(child)
            assertEquals("Keep the preferred login after an authoritative recovery", "Bearer fake-a",f.seen.last().second)
        }
    }

    @Test fun queuedUnknown429YieldsToBothNewerWindowsButNotToOnlyOne() = runBlocking {
        val first=AtomicBoolean(true); val post=CompletableDeferred<Unit>(); val get=CompletableDeferred<Unit>()
        val goPost=CountDownLatch(1); val goStatus=CountDownLatch(1)
        Fixture { path, _ -> when {
            path.endsWith("/usage") -> { get.complete(Unit); check(goStatus.await(30,TimeUnit.SECONDS)); Reply(type="application/json",body=healthyBoth) }
            first.compareAndSet(true,false) -> { post.complete(Unit); check(goPost.await(30,TimeUnit.SECONDS)); Reply(429,"application/json",body="{}") }
            else -> Reply()
        } }.use { f ->
            f.dispatcher.maxRequests=5; f.dispatcher.maxRequestsPerHost=5; val child=CodexAgentCache("child")
            val x=async(Dispatchers.IO) {runCatching {f.send(child)}};val query=async(Dispatchers.IO) { post.await();f.repo.refreshAccount("a") }
            try { withTimeout(65000){get.await()};goPost.countDown();assertTrue(x.await().isFailure);goStatus.countDown();query.await();f.send(child)
                assertEquals("A stale undifferentiated rejection cannot beat two newer windows", "Bearer fake-a",f.seen.last().second)
            } finally {goPost.countDown();goStatus.countDown()}
        }
    }

    @Test fun importAfterUnsentRotationCannotReplaceANewerFullLogin() = verifyImportDuringRelogin(newRefresh=true)
    @Test fun importAfterUnsentRotationKeepsNewLoginAccessWhenItsRefreshIsInherited() = verifyImportDuringRelogin(newRefresh=false)
    private fun verifyImportDuringRelogin(newRefresh:Boolean): Unit = runBlocking {
        val entered=CompletableDeferred<Unit>();val accepted=CompletableDeferred<Unit>();val go=CountDownLatch(1);val finish=CountDownLatch(1)
        val issued=AtomicInteger();val rejected=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val claims="""{"sub":"user-b","https://api.openai.com/auth":{"chatgpt_account_id":"group-b"}}"""
        val identity="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture {path,h-> val bearer=h["authorization"].orEmpty();when {
            path.endsWith("/token") && issued.incrementAndGet()==1 -> {entered.complete(Unit);check(go.await(35,TimeUnit.SECONDS));Reply(type="application/json",body="""{"access_token":"renewed-a","expires_in":3600}""")}
            path.endsWith("/token") -> {accepted.complete(Unit);check(finish.await(35,TimeUnit.SECONDS));Reply(type="application/json",body="""{"id_token":"$identity","access_token":"from-import","refresh_token":"rotated-b","expires_in":3600}""")}
            bearer in setOf("Bearer fake-a","Bearer fake-b") && rejected.add(bearer) -> Reply(401,"application/json",body="{}")
            else -> Reply()
        } }.use { f ->
            f.dispatcher.maxRequests=8;f.dispatcher.maxRequestsPerHost=8
            val refresh=(CodexAccountRepository::class.java.getDeclaredMethod("getAgentExchangeClient").apply {isAccessible=true}.invoke(f.repo) as OkHttpClient).dispatcher
            refresh.maxRequests=1;refresh.maxRequestsPerHost=1
            val first=async(Dispatchers.IO){f.send(CodexAgentCache("one"))}
            try { withTimeout(65000){entered.await()};val waiting=launch(Dispatchers.IO){f.send(CodexAgentCache("two"))}
                withTimeout(25000){while(refresh.queuedCallsCount()==0)delay(5)};waiting.cancelAndJoin()
                val result=withContext(Dispatchers.IO){val imp=async(start=CoroutineStart.UNDISPATCHED){f.repo.importJsonAccounts("""{"refresh_token":"rt-b"}""")}
                    go.countDown();withTimeout(25000){accepted.await()}
                    val extra=if(newRefresh) ""","refresh_token":"login-rt"""" else ""
                    f.repo.saveLogin("""{"id_token":"$identity","access_token":"latest-login","expires_in":3600$extra}""");finish.countDown();imp.await()}
                first.await();val live=f.repo.accounts.value.single {it.id=="b"}
                assertEquals("latest-login",live.accessToken);assertEquals(if(newRefresh) "login-rt" else "rotated-b",live.refreshToken)
                assertEquals(if(newRefresh) 0 else 1,result.successCount);assertEquals(2,issued.get())
            } finally {go.countDown();finish.countDown()}
        }
    }

    @Test fun ordinaryUnmarkedCodexKeepsShippedPhysicalFirstRequestAnd401Fallback()=runBlocking {
        Fixture { _,h-> if(h["authorization"]=="Bearer")Reply(401,"application/json",body="{}") else Reply() }.use { f->
            // v1093: the old empty first upload and accidental 401 cursor advance are no longer allowed.
            withTimeout(15000){ f.send(null) };assertEquals(listOf("Bearer fake-a"),f.seen.map{it.second});assertNull(f.serverFailure.get())
            withTimeout(15000){ f.send(null) };assertEquals(listOf("Bearer fake-a","Bearer fake-b"),f.seen.map{it.second})
        }
        Fixture { path,h -> when {
            path.endsWith("/token") -> Reply(200,"application/json",body="""{"access_token":"new-a","expires_in":3600}""")
            h["authorization"]=="Bearer fake-a" -> Reply(401,"application/json",body="{}")
            else -> Reply()
        } }.use { f ->
            withTimeout(15000){ f.send(null) }
            assertEquals(listOf("Bearer fake-a","Bearer new-a"),f.seen.filter{it.first.endsWith("/responses")}.map{it.second})
            assertEquals(listOf("rt-a"),f.refreshForms.toList());assertNull(f.serverFailure.get())
        }
    }
    @Test fun quotaBookkeepingDiskFaultCannotThrowAwayAnAlreadyPaidAnswer()=runBlocking {
        lateinit var f:Fixture;f=Fixture { _,_-> f.badWrite.set(true);Reply(headers=used) };f.use {
            assertTrue(withTimeout(18000){f.send(CodexAgentCache("child"))}.filterIsInstance<StreamChunk.TextDelta>().any{it.text=="answer"});assertEquals(1,f.seen.size)
        }
    }
    @Test fun shareOneDispatcherSlotWithQuotaRefreshWithoutLockingUp()=runBlocking {
        val arrived=CompletableDeferred<Unit>();val finish=CountDownLatch(1)
        Fixture {p,_-> if(p.endsWith("/responses")){arrived.complete(Unit);check(finish.await(15,TimeUnit.SECONDS));Reply(headers=used)}else Reply(type="application/json",body="{\"rate_limit\":{}}") }.use { f->
            val post=async(Dispatchers.IO){f.send(CodexAgentCache("child"))};val get=async(Dispatchers.IO){arrived.await();f.repo.refreshAccount("a")}
            try { withTimeout(12000){while(f.dispatcher.queuedCallsCount()==0){delay(10)}};finish.countDown();withTimeout(3500){post.await();get.await()};assertEquals(2,f.seen.size) }
            finally {finish.countDown();get.cancel();post.cancel();f.client.dispatcher.cancelAll()}
        }
    }
    @Test fun quotaFromAnOldTicketAfterSameAccountRefreshIsAttributedWithoutCrossingIdentity()=runBlocking {
        val arrived=CompletableDeferred<Unit>();val finish=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture {p,_-> when {p.endsWith("/token")->Reply(type="application/json",body="{\"access_token\":\"new-a\",\"expires_in\":3600}");first.compareAndSet(true,false)->{arrived.complete(Unit);check(finish.await(15,TimeUnit.SECONDS));Reply(headers=used)};else->Reply()} }.use{ f->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4;val m=CodexAgentCache("child");val a=async(Dispatchers.IO){f.send(m)}
            try {withTimeout(14000){arrived.await();f.repo.refreshToken("a");finish.countDown();a.await();f.send(m)};assertEquals("Bearer fake-b",f.seen.last().second)} finally {finish.countDown()}
        }
    }
    @Test fun lateHeaderWithMissingResetCannotRollBackAKnownActiveFullWindow() {
        val active=System.currentTimeMillis()/1000+3600;val full=CodexUsageSnapshot(primary=CodexUsageWindow(100.0,resetsAt=active),updatedAt=2000)
        val earlier=CodexUsageSnapshot(primary=CodexUsageWindow(60.0,resetsAt=null),updatedAt=1000)
        assertEquals(full.primary,mergeCodexAgentUsage(full,earlier)?.primary)
    }
    @Test fun first401QuotaSurvivesSameAccountRefreshEvenIfSecondResponseHasNoQuotaHeaders()=runBlocking {
        val first=AtomicBoolean(true)
        Fixture { path,_->when { path.endsWith("/token")->Reply(type="application/json",body="{\"access_token\":\"new-a\",\"refresh_token\":\"new-rt-a\",\"expires_in\":3600}");first.compareAndSet(true,false)->Reply(401,"application/json",used,"{}");else->Reply()} }.use { f->
            val m=CodexAgentCache("child");withTimeout(20000){f.send(m);f.send(m)};assertEquals("Bearer fake-b",f.seen.last().second)
        }
    }
    @Test fun stopAfterTicketExchangeStartsKeepsRotatedTicketAndNeverReplaysGeneration()=runBlocking {
        val arrived=CompletableDeferred<Unit>();val release=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture { path,_->when { path.endsWith("/token")->{arrived.complete(Unit);check(release.await(15,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"new-a\",\"refresh_token\":\"new-rt-a\",\"expires_in\":3600}")};first.compareAndSet(true,false)->Reply(401,"application/json",body="{}");else->Reply()} }.use { f->
            val work=launch(Dispatchers.IO){f.send(CodexAgentCache("child"))}
            try {
                // No action is cancelled until the fake OAuth server confirms receipt. Allow cold JVM startup.
                check(withTimeoutOrNull(90000){arrived.await();true}==true) { "Exchange not reached; request paths="+f.seen.map{it.first} }
                work.cancel();release.countDown();withTimeout(20000){work.join();f.repo.accounts.first{rows->rows.first{it.id=="a"}.refreshToken=="new-rt-a"}}
                assertTrue(work.isCancelled);assertEquals(1,f.seen.count{it.first.endsWith("/responses")})
                assertEquals("new-rt-a",f.repo.accounts.value.first{it.id=="a"}.refreshToken)
            } finally {release.countDown(); work.cancel()}
        }
    }
    @Test fun completeWholeAnswerDoesNotWaitForUnrelatedInFlightStatusRequest()=runBlocking {
        val select=CompletableDeferred<Unit>();val statusHolding=CompletableDeferred<Unit>();val allowPost=CountDownLatch(1);val allowStatus=CountDownLatch(1)
        Fixture {path,_-> if(path.endsWith("/responses")){select.complete(Unit);check(allowPost.await(20,TimeUnit.SECONDS));Reply(headers=used)} else {statusHolding.complete(Unit);check(allowStatus.await(20,TimeUnit.SECONDS));Reply(type="application/json",body="{\"rate_limit\":{}}")}}.use{ f->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4;val p=async(Dispatchers.IO){f.provider.generateText(ProviderSetting.Codex(),listOf(UIMessage.user("test")),TextGenerationParams(model=Model(modelId="test")).withCodexAgentCache(CodexAgentCache("child")))};val status=async(Dispatchers.IO){select.await();f.repo.refreshAccount("a")};try {withTimeout(14000){statusHolding.await()};allowPost.countDown();assertTrue(withTimeout(3500){p.await()}.message.toText().contains("answer"))}finally{allowPost.countDown();allowStatus.countDown();status.await()}
        }
    }

    @Test fun aDelayed60PercentStreamCannotUndoANewerFullWindowFromASibling()=runBlocking {
        val firstHeader=CompletableDeferred<Unit>();val letFirstFinish=CountDownLatch(1);val order=AtomicInteger()
        val reset=System.currentTimeMillis()/1000+3600
        Fixture { _,_->when(order.incrementAndGet()) {
            1->Reply(headers="x-codex-primary-used-percent: 60\r\n",afterHead={firstHeader.complete(Unit);check(letFirstFinish.await(30,TimeUnit.SECONDS))})
            2->Reply(headers="x-codex-primary-used-percent: 100\r\nx-codex-primary-reset-at: $reset\r\n")
            else->Reply()
        } }.use { f->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4;f.repo.setEnabled("b",false)
            val one=CodexAgentCache("one");val a=async(Dispatchers.IO){f.send(one)}
            try{withTimeout(25000){firstHeader.await();f.send(CodexAgentCache("two"));f.repo.setEnabled("b",true);letFirstFinish.countDown();a.await();f.send(one)}
                assertEquals(listOf("Bearer fake-a","Bearer fake-a","Bearer fake-b"),f.seen.map{it.second});assertEquals(100.0,f.repo.accounts.value.first{it.id=="a"}.usage?.primary?.usedPercent)
            } finally {letFirstFinish.countDown()}
        }
    }

    @Test fun aHeldRotatingExchangeDoesNotBlockAHealthySiblingOrTheOrdinaryCursor():Unit=runBlocking {
        val arrived=CompletableDeferred<Unit>();val finish=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture {p,_-> when {p.endsWith("/token")->{arrived.complete(Unit);check(finish.await(28,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"new-a\",\"refresh_token\":\"new-rt-a\",\"expires_in\":3600}")};first.compareAndSet(true,false)->Reply(401,"application/json",body="{}");else->Reply()} }.use { f->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4
            val job=launch(Dispatchers.IO){ f.send(CodexAgentCache("A")) };try {withTimeout(65000){arrived.await()};job.cancel()
                val other=async(Dispatchers.IO){f.send(CodexAgentCache("B"))}
                try {withTimeout(4000){other.await()};assertEquals("Bearer fake-b",f.seen.last().second);assertEquals("a",withTimeout(4000){f.repo.acquireAccount()}.id)}finally{finish.countDown()}
                job.join();withTimeout(10000){f.repo.accounts.first{rows->rows.first{it.id=="a"}.refreshToken=="new-rt-a"}}
            } finally {finish.countDown();job.cancel()}
        }
    }
    @Test fun stopDuringRejectedFirstRefreshDoesNotAssignAnotherLoginOrAdvanceItsCursor()=runBlocking {
        val arrived=CompletableDeferred<Unit>();val finish=CountDownLatch(1)
        Fixture(true){ p,_->if(p.endsWith("/token")){arrived.complete(Unit);check(finish.await(20,TimeUnit.SECONDS));Reply(400,"application/json",body="{\"error\":\"invalid_grant\"}")}else Reply() }.use{f->
            val work=launch(Dispatchers.IO){f.send(CodexAgentCache("stopped"))};try{withTimeout(65000){arrived.await()};work.cancel();finish.countDown();work.join();withTimeout(12000){f.repo.accounts.first{it.first{x->x.id=="a"}.tokenStatus==CodexTokenStatus.INVALID}};assertFalse(f.seen.any{it.first.endsWith("/responses")});assertEquals("b",f.repo.acquireAccount().id)}finally{finish.countDown();work.cancel()}
        }
    }
    @Test fun aSiblingSees401FullBeforeTheChallengedThreadsSlowTicketExchangeFinishes():Unit=runBlocking {
        val arrived=CompletableDeferred<Unit>();val finish=CountDownLatch(1);val challenge=AtomicBoolean(false)
        Fixture {p,_->when{p.endsWith("/token")->{arrived.complete(Unit);check(finish.await(25,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"new-a\",\"expires_in\":3600}")};challenge.compareAndSet(true,false)->Reply(401,"application/json",headers=used,body="{}");else->Reply()} }.use{f->
            f.dispatcher.maxRequests=5;f.dispatcher.maxRequestsPerHost=5
            val x=CodexAgentCache("x");val y=CodexAgentCache("y");f.repo.setEnabled("b",false);f.send(x);f.send(y);f.repo.setEnabled("b",true);challenge.set(true)
            val work=async(Dispatchers.IO){f.send(x)};try{withTimeout(65000){arrived.await()};try{withTimeout(5000){f.send(y)};assertEquals("Bearer fake-b",f.seen.last().second)}finally{finish.countDown()};work.await()}finally{finish.countDown()}
        }
    }
    @Test fun aSecondaryOnlyUpdateDoesNotMakeAnOldPrimaryReadingLookNew() {
        val first=CodexUsageSnapshot(primary=CodexUsageWindow(60.0),updatedAt=1000)
        val combined=mergeCodexAgentUsage(first,CodexUsageSnapshot(secondary=CodexUsageWindow(5.0),updatedAt=5000))
        val out=mergeCodexAgentUsage(combined,CodexUsageSnapshot(primary=CodexUsageWindow(100.0),updatedAt=3000))
        assertEquals(100.0,out?.primary?.usedPercent);assertEquals(5.0,out?.secondary?.usedPercent)
    }
    @Test fun aLaterArrivingPartialHeaderCannotReopenAnUnanchoredFullWindow() {
        val out=mergeCodexAgentUsage(CodexUsageSnapshot(primary=CodexUsageWindow(100.0),updatedAt=2000),CodexUsageSnapshot(primary=CodexUsageWindow(60.0),updatedAt=5000));assertEquals(100.0,out?.primary?.usedPercent)
    }

    @Test fun concurrentImportWaitsForSameIssuedRotationWithoutRespendingOldTicket() = assertJoinedImport(true)
    @Test fun opaqueRotationIsNotReportedAsAnIdentityVerifiedImport() = assertJoinedImport(false)
    private fun assertJoinedImport(identify:Boolean):Unit=runBlocking {
        val arrived=CompletableDeferred<Unit>();val go=CountDownLatch(1);val first=AtomicBoolean(true)
        val payload="""{"sub":"user-a","https://api.openai.com/auth":{"chatgpt_account_id":"group-a","chatgpt_user_id":"user-a"}}"""
        val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())+".x"
        val identity=if(identify) ",\"id_token\":\"$id\"" else ""
        Fixture{p,_->when{p.endsWith("/token")->{arrived.complete(Unit);check(go.await(30,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"a-new\",\"refresh_token\":\"   \",\"expires_in\":3600$identity}")};first.compareAndSet(true,false)->Reply(401,"application/json",body="{}");else->Reply()} }.use{ f->
            val generating=async(Dispatchers.IO){f.send(CodexAgentCache("child"))};try{withTimeout(65000){arrived.await()}
                // Already on the importer's dispatcher: UNDISTPATCHED runs until its first real wait.
                val report=withContext(Dispatchers.IO){val imported=async(start=CoroutineStart.UNDISPATCHED){f.repo.importJsonAccounts("{\"refresh_token\":\"rt-a\"}")};go.countDown();imported.await()}
                assertEquals("Import result categories: ${report.items.map{it.error}}",if(identify) 1 else 0,report.successCount)
                if(!identify) assertEquals(CodexJsonImportError.IDENTITY_FAILED,report.items.single().error)
                if(identify) assertEquals("rt-a",f.repo.accounts.value.first{it.id=="a"}.refreshToken)
                generating.await();assertEquals(1,f.seen.count {it.first.endsWith("/token")})
            }finally{go.countDown()}
        }
    }
    @Test fun deletingAccountWhileItsExchangeIsInFlightNeverRecreatesItsCredential()=runBlocking {
        val arrived=CompletableDeferred<Unit>();val go=CountDownLatch(1)
        Fixture{p,_->if(p.endsWith("/token")){arrived.complete(Unit);check(go.await(30,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"a-new\",\"expires_in\":3600}")}else Reply(401,"application/json",body="{}")}.use{f->
            val job=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("child"))}.isSuccess};try {withTimeout(65000){arrived.await()};withTimeout(4500){f.repo.delete("a")};go.countDown();assertFalse(job.await());assertEquals(listOf("b"),f.repo.accounts.value.map{it.id});assertEquals(1,f.seen.count{it.first.endsWith("/responses")})}finally{go.countDown()}
        }
    }

    @Test fun shortButStillValidTicketIsUsedOnceAfter401WithoutAnotherRefresh()=runBlocking {
        val token=AtomicInteger();val post=AtomicInteger()
        Fixture{p,_->if(p.endsWith("/token")){val n=token.incrementAndGet();if(n>1) Reply(400,"application/json",body="{}") else Reply(type="application/json",body="{\"access_token\":\"short-a\",\"expires_in\":20}")}else if(post.incrementAndGet()==1)Reply(401,"application/json",body="{}") else Reply()}.use{f->
            val ok=runCatching{withTimeout(20000){f.send(CodexAgentCache("a"))}}.isSuccess;assertEquals(1,token.get());assertTrue(ok);assertEquals(2,post.get());assertEquals("Bearer short-a",f.seen.last().second)
        }
    }
    @Test fun ordinaryUsableAccessTicketIsNotSkippedBehindChilds401Refresh()=runBlocking {
        val token=CompletableDeferred<Unit>();val go=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture{p,_->if(p.endsWith("/token")){token.complete(Unit);check(go.await(25,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"new-a\",\"expires_in\":3600}")}else if(first.compareAndSet(true,false))Reply(401,"application/json",body="{}") else Reply()}.use{f->
            f.dispatcher.maxRequests=4;f.dispatcher.maxRequestsPerHost=4;val x=async(Dispatchers.IO){f.send(CodexAgentCache("x"))};try{withTimeout(65000){token.await()};assertEquals("b",f.repo.acquireAccount().id);assertEquals("a",f.repo.acquireAccount().id)}finally{go.countDown();x.await()}
        }
    }
    @Test fun oldFullReceiptCannotUndoAUserRequestedQuotaRefresh()=runBlocking {
        val postEntered=CompletableDeferred<Unit>();val statusEntered=CompletableDeferred<Unit>();val goPost=CountDownLatch(1);val goGet=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture{p,_->if(p.endsWith("/usage")){statusEntered.complete(Unit);check(goGet.await(25,TimeUnit.SECONDS));Reply(type="application/json",body="{\"rate_limit\":{\"primary_window\":{\"used_percent\":10}}}")}else if(first.compareAndSet(true,false)){postEntered.complete(Unit);check(goPost.await(25,TimeUnit.SECONDS));Reply(headers=used)}else Reply()}.use{f->
            f.dispatcher.maxRequests=5;f.dispatcher.maxRequestsPerHost=5;val read=async(Dispatchers.IO){f.send(CodexAgentCache("a"))};val status=async(Dispatchers.IO){postEntered.await();f.repo.refreshAccount("a")};try{withTimeout(65000){statusEntered.await()};goPost.countDown();read.await();goGet.countDown();status.await();f.repo.setEnabled("b",false)
                val success=runCatching{f.send(CodexAgentCache("new"))}.isSuccess;assertTrue("Newer explicit status must win",success);assertEquals(10.0,f.repo.accounts.value.first{it.id=="a"}.usage?.primary?.usedPercent)
            }finally{goPost.countDown();goGet.countDown()}
        }
    }
    @Test fun reloginWithoutReplacementRTInheritsCommittedRotationButKeepsNewAccessToken()=runBlocking {
        val token=CompletableDeferred<Unit>();val go=CountDownLatch(1);val first=AtomicBoolean(true)
        val claims="""{"sub":"user-a","name":"Fresh","https://api.openai.com/auth":{"chatgpt_account_id":"group-a","chatgpt_user_id":"user-a"}}""";val id="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".x"
        Fixture{p,_->if(p.endsWith("/token")){token.complete(Unit);check(go.await(25,TimeUnit.SECONDS));Reply(type="application/json",body="{\"id_token\":\"$id\",\"access_token\":\"exchange-a\",\"refresh_token\":\"rotated-a\",\"expires_in\":3600}")}else if(first.compareAndSet(true,false))Reply(401,"application/json",body="{}") else Reply()}.use {f->
            val x=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("x"))}};try{withTimeout(65000){token.await()};f.repo.saveLogin("{\"id_token\":\"$id\",\"access_token\":\"login-a\",\"expires_in\":3600}");go.countDown();x.await();val current=f.repo.accounts.value.first{it.id=="a"};assertEquals("login-a",current.accessToken);assertEquals("rotated-a",current.refreshToken)}finally{go.countDown()}
        }
    }
    @Test fun cancelledQueuedRotationDoesNotReachTheServerAfterTheSlotIsReleased()=runBlocking {
        val firstToken=CompletableDeferred<Unit>(); val release=CountDownLatch(1);val rotations=AtomicInteger();val challenged=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        Fixture{p,h->val owner=h["authorization"].orEmpty();if(p.endsWith("/token")){val n=rotations.incrementAndGet();if(n==1){firstToken.complete(Unit);check(release.await(25,TimeUnit.SECONDS))};Reply(type="application/json",body="{\"access_token\":\"refreshed-$n\",\"expires_in\":3600}")}else if(owner in setOf("Bearer fake-a","Bearer fake-b") && challenged.add(owner))Reply(401,"application/json",body="{}") else Reply()}.use{f->
            f.dispatcher.maxRequests=8;f.dispatcher.maxRequestsPerHost=8;val d=(CodexAccountRepository::class.java.getDeclaredMethod("getAgentExchangeClient").apply{isAccessible=true}.invoke(f.repo) as OkHttpClient).dispatcher;d.maxRequests=1;d.maxRequestsPerHost=1
            val x=async(Dispatchers.IO){f.send(CodexAgentCache("x"))};try{withTimeout(65000){firstToken.await()};val y=launch(Dispatchers.IO){f.send(CodexAgentCache("y"))};withTimeout(14000){while(d.queuedCallsCount()==0)delay(5)};y.cancelAndJoin();f.repo.delete("b");release.countDown();x.await();withTimeout(15000){while(d.runningCallsCount()+d.queuedCallsCount()!=0)delay(5)};assertEquals("Only the already-sent refresh is allowed",1,rotations.get())}finally{release.countDown()}
        }
    }

    @Test fun anOlderStatusBodyFinishingLateCannotEraseNewerGenerationHeaders()=runBlocking {
        val first=AtomicBoolean(true);val entered=CompletableDeferred<Unit>();val goPost=CountDownLatch(1);val goGet=CountDownLatch(1)
        Fixture{p,_->if(p.endsWith("/usage"))Reply(type="application/json",body="{\"rate_limit\":{\"primary_window\":{\"used_percent\":10}}}",afterHead={check(goGet.await(25,TimeUnit.SECONDS))})else if(first.compareAndSet(true,false)){entered.complete(Unit);check(goPost.await(25,TimeUnit.SECONDS));Reply(headers=used)}else Reply()}.use{f->
            f.statusReturnGate={check(goGet.await(35,TimeUnit.SECONDS))};f.dispatcher.maxRequests=5;f.dispatcher.maxRequestsPerHost=5;val m=CodexAgentCache("x");val x=async(Dispatchers.IO){f.send(m)};val get=async(Dispatchers.IO){entered.await();f.repo.refreshAccount("a")};try{withTimeout(45000){f.statusHeaders.await()};goPost.countDown();x.await();goGet.countDown();get.await();f.send(m);assertEquals("Bearer fake-b",f.seen.last().second);assertEquals(100.0,f.repo.accounts.value.first{it.id=="a"}.usage?.primary?.usedPercent)}finally{goGet.countDown();goPost.countDown()}
        }
    }
    @Test fun oneKnownHealthyWindowDoesNotClearANonSpecific429()=runBlocking {
        val first=AtomicBoolean(true);val post=CompletableDeferred<Unit>();val get=CompletableDeferred<Unit>();val pgo=CountDownLatch(1);val ggo=CountDownLatch(1)
        Fixture{p,_->if(p.endsWith("/usage")){get.complete(Unit);check(ggo.await(25,TimeUnit.SECONDS));Reply(type="application/json",body="{\"rate_limit\":{\"primary_window\":{\"used_percent\":10}}}")}else if(first.compareAndSet(true,false)){post.complete(Unit);check(pgo.await(25,TimeUnit.SECONDS));Reply(429,"application/json",body="{}")}else Reply()}.use{f->
            f.dispatcher.maxRequests=5;f.dispatcher.maxRequestsPerHost=5;val m=CodexAgentCache("x");val x=async(Dispatchers.IO){runCatching{f.send(m)}};val status=async(Dispatchers.IO){post.await();f.repo.refreshAccount("a")};try{withTimeout(45000){get.await()};pgo.countDown();assertTrue(x.await().isFailure);ggo.countDown();status.await();f.send(m);assertEquals("Bearer fake-b",f.seen.last().second)}finally {pgo.countDown();ggo.countDown()}
        }
    }
    @Test fun activeAccountStatusJoinsRotationWhileOrdinarySelectionMayUseCurrentAccessTicket()=runBlocking {
        val token=CompletableDeferred<Unit>();val go=CountDownLatch(1);val first=AtomicBoolean(true)
        Fixture{p,h->when{p.endsWith("/token")->{token.complete(Unit);check(go.await(25,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"new-a\",\"expires_in\":3600}")};p.endsWith("/usage")->Reply(type="application/json",body="{\"rate_limit\":{}}" );first.compareAndSet(true,false)->Reply(401,"application/json",body="{}");else->Reply()} }.use{f->
            f.dispatcher.maxRequests=6;f.dispatcher.maxRequestsPerHost=6;val x=async(Dispatchers.IO){f.send(CodexAgentCache("x"))};try{withTimeout(65000){token.await()};val query=async(start=CoroutineStart.UNDISPATCHED){f.repo.refreshAccount("a")};go.countDown();query.await();x.await();assertEquals("Bearer new-a",f.seen.single{it.first.endsWith("/usage")}.second)}finally{go.countDown()}
        }
    }
    @Test fun late401JoinsTheCurrentTicketsAlreadyStartedExchange()=runBlocking {
        val oldPost=CompletableDeferred<Unit>();val latestExchange=CompletableDeferred<Unit>();val goOld=CountDownLatch(1);val goToken=CountDownLatch(1);val n=AtomicInteger()
        Fixture{p,h->if(p.endsWith("/token")){val i=n.incrementAndGet();if(i==2){latestExchange.complete(Unit);check(goToken.await(25,TimeUnit.SECONDS))};Reply(type="application/json",body="{\"access_token\":\"t$i\",\"expires_in\":3600}")}else when(h["authorization"]){"Bearer fake-a"->{oldPost.complete(Unit);check(goOld.await(25,TimeUnit.SECONDS));Reply(401,"application/json",body="{}")};"Bearer t1"->Reply(401,"application/json",body="{}");else->Reply()} }.use{f->
            f.dispatcher.maxRequests=8;f.dispatcher.maxRequestsPerHost=8;f.repo.setEnabled("b",false)
            val old=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("old"))}};try{withTimeout(65000){oldPost.await()};f.repo.refreshToken("a");val fresh=async(Dispatchers.IO){runCatching{f.send(CodexAgentCache("new"))}};withTimeout(15000){latestExchange.await()};goOld.countDown();val unexpected=withTimeoutOrNull(1100){while(f.seen.count{it.second=="Bearer t1"}<2)delay(5);true};goToken.countDown();assertTrue(fresh.await().isSuccess);assertTrue(old.await().isSuccess);assertNull(unexpected);assertEquals(2,f.seen.count{it.second=="Bearer t2"})}finally{goOld.countDown();goToken.countDown()}
        }
    }

    @Test fun aStillActiveImportTakesOverOnlyAConfirmedUnsentCancelledExchange()=runBlocking {
        val firstToken=CompletableDeferred<Unit>();val go=CountDownLatch(1);val rotations=AtomicInteger();val challenged=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val bId="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"user-b","https://api.openai.com/auth":{"chatgpt_account_id":"group-b"}}""".toByteArray())+".x"
        Fixture{p,h->val owner=h["authorization"].orEmpty();if(p.endsWith("/token")){val n=rotations.incrementAndGet();if(n==1){firstToken.complete(Unit);check(go.await(30,TimeUnit.SECONDS));Reply(type="application/json",body="{\"access_token\":\"new-a\",\"expires_in\":3600}")}else Reply(type="application/json",body="{\"id_token\":\"$bId\",\"access_token\":\"new-b\",\"refresh_token\":\"rt-b2\",\"expires_in\":3600}")}else if(owner in setOf("Bearer fake-a","Bearer fake-b") && challenged.add(owner))Reply(401,"application/json",body="{}")else Reply()}.use { f->
            f.dispatcher.maxRequests=8;f.dispatcher.maxRequestsPerHost=8;val d=(CodexAccountRepository::class.java.getDeclaredMethod("getAgentExchangeClient").apply{isAccessible=true}.invoke(f.repo) as OkHttpClient).dispatcher;d.maxRequests=1;d.maxRequestsPerHost=1
            val x=async(Dispatchers.IO){f.send(CodexAgentCache("x"))};try {withTimeout(65000){firstToken.await()};val y=launch(Dispatchers.IO){f.send(CodexAgentCache("y"))};withTimeout(20000){while(d.queuedCallsCount()==0)delay(5)};y.cancelAndJoin()
                val result=withContext(Dispatchers.IO){val imported=async(start=CoroutineStart.UNDISPATCHED){f.repo.importJsonAccounts("{\"refresh_token\":\"rt-b\"}")};go.countDown();imported.await()};assertEquals("active import categories=${result.items.map{it.error}}",1,result.successCount);x.await();assertEquals(2,rotations.get());assertEquals("rt-b2",f.repo.accounts.value.first{it.id=="b"}.refreshToken)
            }finally{go.countDown()}
        }
    }

}
