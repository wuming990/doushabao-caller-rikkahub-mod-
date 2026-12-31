package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.account.*
import me.rerere.rikkahub.ui.components.ui.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import okio.Buffer

class WebAccountsTest {
    private val old = ProviderSetting.GeminiWeb(cookie="__Secure-1PSID=fake-A; __Secure-1PSIDTS=A", userAgent="test-UA-A",enableWebTools=true)
    private val other = old.copy(cookie="__Secure-1PSID=fake-B; __Secure-1PSIDTS=B",userAgent="test-UA-B")
    private val key = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
    private val codec = WebBookCodec { key }
    @Test fun encryptedCardsRestartAndSelect() {
        val a=codec.read(old);val b=a.add(other.webSeat("备用"))
        val packed=codec.apply(old,b);assertEquals(old.cookie,packed.cookie)
        assertFalse(packed.localLogins.contains("fake-B"));assertTrue(packed.enableWebTools)
        val stored=codec.read(packed);assertEquals(2,stored.rows.size)
        val selected=codec.apply(packed,stored.select(stored.rows[1].id))
        assertEquals(other.cookie,selected.cookie);assertEquals(other.userAgent,selected.userAgent)
        assertEquals(old.cookie,codec.apply(selected,codec.read(selected).select(stored.rows.first().id)).cookie)
        assertNotEquals(webVideoRoute(old),webVideoRoute(selected))
    }
    @Test fun wrongProviderOrWrongKeyNeverReadsArchive() {
        val packed=codec.apply(old,codec.read(old).add(other.webSeat("B")))
        assertTrue(runCatching{codec.read(packed.copy(id=kotlin.uuid.Uuid.random()))}.isFailure)
        assertTrue(runCatching{WebBookCodec{javax.crypto.KeyGenerator.getInstance("AES").generateKey()}.read(packed)}.isFailure)
        assertTrue((packed.copyProvider(id=kotlin.uuid.Uuid.random()) as ProviderSetting.GeminiWeb).localLogins.isEmpty())
    }
    @Test fun providerShareDoesNotContainLoginEvenForLegacy() {
        val s=codec.apply(old,codec.read(old).add(other.webSeat("B")))
        val imported=decodeProviderSetting(s.encodeForShare()) as ProviderSetting.GeminiWeb
        assertTrue(imported.cookie.isBlank() && imported.userAgent.isBlank() && imported.localLogins.isEmpty())
        assertTrue(imported.enableWebTools)
    }
    @Test fun duplicateSessionIsNotSecondAccount() {
        val a=codec.read(old)
        assertTrue(runCatching {a.add(old.copy(cookie=old.cookie+"; extra=q").webSeat("another"))}.isFailure)
    }
    @Test fun usageReadOnlyUsesTheRequestedSessionAndNeverSendsPrompt() = runBlocking {
        val seen=mutableListOf<Request>()
        val rpc=buildJsonArray{add("wrb.fr");add("jSf9Qc");add("[2,[[23,0.25,1,[[1800000000]]]]]")}
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request();seen+=req
            val answer=if(req.url.encodedPath=="/app") """<script>{"SNlM0e":"sample","cfb2h":"unit","FdrFJe":"456"}</script>""" else "[$rpc]"
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(answer.toResponseBody()).build()
        }.build()
        val service=GeminiWebProvider(client,Json.Default)
        service.verifyLoginHome(old);assertEquals(listOf("/app"),seen.map{it.url.encodedPath});seen.clear()
        val snapshot=service.readWebUsage(other)
        assertEquals(0.75,snapshot.lines.single().remaining!!,0.0)
        assertEquals(2,seen.size);assertTrue(seen.all {it.header("cookie")!!.contains("fake-B")&&it.header("user-agent")==other.userAgent})
        val q=seen.last();assertEquals("jSf9Qc",q.url.queryParameter("rpcids"));assertEquals("/usage",q.url.queryParameter("source-path"))
        val buf=Buffer();q.body!!.writeTo(buf)
        assertTrue(URLDecoder.decode(buf.readUtf8(),"UTF-8").contains("""[[["jSf9Qc","[]",null,"generic"]]]"""))
        assertTrue(seen.none {it.url.encodedPath.contains("StreamGenerate")})
    }
    @Test fun justRefreshedAStaleDraftCannotUndoTheSwitchToB() {
        val initial=codec.apply(old,codec.read(old).add(other.webSeat("B")))
        val b=codec.apply(initial,codec.read(initial).select(other.webSeat("B").id))
        val editing=initial.copy(name="renamed",cookie="old unsaved login")
        val form=rebaseGeminiWebLoginDraft(editing,initial,b)
        assertEquals("renamed",form.name);assertEquals(b.cookie,form.cookie);assertEquals(b.userAgent,form.userAgent)
        val late=mergeGeminiForm(initial,initial,b);assertEquals(b.cookie,late.cookie)
    }
    @Test fun rawAccountEditIsNotACommit() {
        val both=codec.apply(old,codec.read(old).add(other.webSeat("B")))
        for (v in listOf("", "unverified")) {
            val after=mergeGeminiForm(both.copy(cookie=v,name="OK"),both,both)
            assertEquals(both.cookie,after.cookie);assertEquals("OK",after.name);assertEquals(2,codec.read(after).rows.size)
        }
    }
    private suspend fun withBook(run:suspend(WebAccounts, ProviderSetting.GeminiWeb, ()->ProviderSetting.GeminiWeb)->Unit) {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.Default)
        val file=java.nio.file.Files.createTempDirectory("book-unit").resolve("unit.preferences_pb").toFile()
        val disk=androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope=scope){file}
        try {
            val store=me.rerere.rikkahub.data.datastore.SettingsStore(disk,scope)
            val config=codec.apply(old,codec.read(old).add(other.webSeat("B")).cache(true))
            store.update{it.copy(providers=it.providers+config)}
            run(WebAccounts(store,codec),config) { store.settingsFlow.value.providers.single{it.id==config.id} as ProviderSetting.GeminiWeb }
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }
    @Test fun refreshOfAnotherCardDoesNotSwallowRealExhaustion()=runBlocking { withBook { book,a,latest ->
        val id=other.webSeat("B").id
        book.edit(a){it.usage(id,GoogleUsage(700,listOf(QuotaLine("G","5h",0.3))))}
        val next=book.exhausted(a);assertEquals(other.cookie,next?.cookie)
        assertEquals(700L,codec.read(latest()).selected()?.usage?.checkedAt)
    } }
    @Test fun manualReselectionBeatsLateExhaustion()=runBlocking { withBook { book,a,latest ->
        val b=book.edit(a){it.select(other.webSeat("B").id)}
        book.edit(b){it.select(a.webSeat("A").id)}
        runCatching{book.exhausted(a)};assertEquals(a.cookie,latest().cookie)
    } }
    @Test fun renewalFromTheWrongBrowserDoesNotStealSelection()=runBlocking {withBook {book,a,latest ->
        runCatching {book.verified(a,other)}
        assertEquals(a.cookie,latest().cookie)
    } }
    @Test fun sameCookieAfterRemovingAllIsNotThePreviousInstance()=runBlocking { withBook {book,initial,latest ->
        val only=book.edit(initial){it.remove(other.webSeat("B").id)}
        val empty=book.edit(only){it.remove(only.webSeat("A").id)}
        val back=book.verified(empty,old,switching=true)
        val rebuilt=book.edit(back){it.add(old.copy(cookie="__Secure-1PSID=third").webSeat("C")).cache(true)}
        assertNotEquals(codec.read(initial).selected()?.instance,codec.read(rebuilt).selected()?.instance)
        runCatching{book.exhausted(initial)};assertEquals(old.cookie,latest().cookie)
    } }
    @Test fun badKeyMustNotPretendTheListWasRebuilt()=runBlocking {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.Default)
        val temp=java.nio.file.Files.createTempDirectory("restart-unit").resolve("unit.preferences_pb").toFile()
        val disk=androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope=scope){temp}
        try {
            val store=me.rerere.rikkahub.data.datastore.SettingsStore(disk,scope)
            val broken=old.copy(localLogins="not-readable")
            store.update{it.copy(providers=it.providers+broken)}
            val fault=WebAccounts(store,WebBookCodec{error("unavailable")})
            assertTrue(runCatching{fault.restartLocalList(broken)}.isFailure)
            assertEquals(broken.localLogins,(store.settingsFlow.value.providers.first {it.id==broken.id} as ProviderSetting.GeminiWeb).localLogins)
            WebAccounts(store,codec).restartLocalList(broken)
            val rec=store.settingsFlow.value.providers.first{it.id==broken.id} as ProviderSetting.GeminiWeb
            assertEquals(old.cookie,rec.cookie);assertTrue(rec.localLogins.isNotBlank());assertEquals(1,codec.read(rec).rows.size)
        } finally {scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()}
    }
    @Test fun removedLoginCannotBeUsedOnAnUpcomingRetry()=runBlocking { withBook {book,initial,_ ->
        val selected=book.exhausted(initial)!!
        book.edit(selected){it.remove(other.webSeat("B").id)}
        assertEquals(old.cookie,book.route(selected,false).cookie)
        assertTrue(runCatching {book.route(selected,true)}.isFailure)
    } }
    @Test fun responseFromOtherRpcOrDeniedAccountCannotSucceed() {
        val a=Json.parseToJsonElement("""["wrb.fr","jSf9Qc","[2,[[2,0,1]]]",null,null,[7]]""").jsonArray
        assertTrue(runCatching {parseWebQuota(listOf(a),30)}.isFailure)
    }

    @Test fun disabledCredentialsCanBeRecoveredButNotUsed()=runBlocking { withBook {book,first,latest->
        val a=first.webSeat("A").id;val b=other.webSeat("B").id
        val next=book.edit(first){ it.rename(a,"主号").setEnabled(a,false) }
        assertEquals(other.cookie,next.cookie);assertEquals(other.cookie,book.route(first,false).cookie)
        assertTrue(runCatching {book.route(first,true)}.isFailure)
        assertTrue(runCatching {book.checkAccess(first.copy(localLogins="",connectionProbe=true))}.isFailure)
        val off=book.edit(next){it.setEnabled(b,false)}
        assertTrue(off.cookie.isBlank() && off.userAgent.isBlank());assertNull(codec.read(latest()).current)
        assertEquals(2,codec.read(off).rows.size);assertFalse(off.localLogins.contains("fake-A"))
        assertTrue(runCatching {book.route(off,false)}.isFailure);assertTrue(runCatching {book.route(first,false)}.isFailure)
        assertTrue(runCatching {book.verified(off,old,true)}.isFailure)
        val restored=book.edit(latest()){it.setEnabled(a,true)}
        assertEquals(old.cookie,restored.cookie);assertEquals(old.userAgent,restored.userAgent)
        assertEquals("主号",codec.read(restored).selected()?.title); assertEquals(restored,latest())
    } }
    @Test fun identifyAndQuotaUseOnlyRequestedSeatAndDoNotSwitch()=runBlocking { withBook {book,first,latest->
        val calls=mutableListOf<Request>();val b=other.webSeat("B").id
        val service=GeminiWebProvider(OkHttpClient.Builder().addInterceptor { chain->
            val req=chain.request();calls+=req
            val reply=if(req.url.encodedPath=="/app") """<script>window.WIZ_global_data={"SNlM0e":"sample","oPEP7c":"other@test.example"};</script>""" else """[["wrb.fr","jSf9Qc","[2,[[1,0.45,1]]]"]]"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(reply.toResponseBody()).build()
        }.build(),Json.Default)
        val paused=book.edit(first){it.setEnabled(b,false)}
        assertTrue(book.identify(paused,b,service));assertEquals(listOf("/app"),calls.map{it.url.encodedPath})
        var row=codec.read(latest()).rows.last();assertEquals("other@test.example",row.email);assertFalse(row.enabled)
        assertEquals("B",row.title);assertEquals(first.cookie,latest().cookie)
        book.refresh(latest(),b,service);assertEquals(3,calls.size);assertTrue(calls.all {it.header("cookie")!!.contains("fake-B")})
        row=codec.read(latest()).rows.last();assertEquals(0.55,row.usage!!.lines.single().remaining!!,0.00001)
        assertTrue(codec.read(latest()).selected()!!.email.isBlank());assertFalse(row.enabled)
        assertFalse(latest().localLogins.contains("other@test.example"));assertFalse((latest().encodeForShare()).contains("other@test.example"))
    } }
    @Test fun verifiedEmailKeptOnRenewalAndDoesNotClobberCustomTitle()=runBlocking { withBook {book,a,latest->
        val saved=book.verified(a,old,email="owner@example.org")
        val renamed=book.edit(saved){it.rename(it.current!!,"我的备注")}
        book.verified(renamed,old,email=null)
        val row=codec.read(latest()).selected()!!;assertEquals("我的备注",row.displayLabel());assertEquals("owner@example.org",row.email)
    } }

    @Test fun removedPausedSeatCannotUseOldCatalogOrOldConnectionForm()=runBlocking {withBook {book,a,_->
        val first=old.webSeat("first").id;val second=other.webSeat("second").id
        val paused=book.edit(a){it.setEnabled(first,false)}
        val removed=book.edit(paused){it.remove(first)}
        val stripped=a.copy(localLogins="",connectionProbe=true)
        for (request in listOf(a,stripped,a.copy(connectionProbe=true))) {
            assertTrue(runCatching {book.checkAccess(request)}.isFailure)
        }
        val off=book.edit(removed){it.setEnabled(second,false)}
        assertTrue(runCatching {book.checkAccess(a)}.isFailure)
        assertTrue(runCatching {book.checkAccess(stripped)}.isFailure)
        val fresh=book.verified(off,old,true)
        assertTrue(runCatching {book.checkAccess(a)}.isFailure)
        book.checkAccess(fresh)
    } }
    @Test fun oldListCannotContactHomepageAfterLoginRemoved()=runBlocking { withBook {book,a,_->
        book.edit(a){it.remove(old.webSeat("A").id)}
        var calls=0
        val service=GeminiWebProvider(OkHttpClient.Builder().addInterceptor {calls++;throw java.io.IOException("unexpected")}.build(),Json.Default)
        service.accountBook=book
        assertTrue(runCatching {service.listModels(a)}.isFailure)
        assertEquals(0,calls)
    } }
    @Test fun explicitlyEditedProbeAndSeparateProviderStillAllowed()=runBlocking { withBook {book,a,_->
        val fresh=a.copy(cookie="__Secure-1PSID=fresh",connectionProbe=true)
        book.checkAccess(fresh);book.checkAccess(fresh.copy(id=kotlin.uuid.Uuid.random(),localLogins=""))
        assertTrue(runCatching { book.checkAccess(fresh.copy(id=kotlin.uuid.Uuid.random())) }.isFailure)
    } }

    @Test fun removedLegacyProviderCannotReviveAsAStandaloneModel()=runBlocking {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.Default)
        val tmp=java.nio.file.Files.createTempDirectory("legacy-access").resolve("unit.preferences_pb").toFile()
        try {
            val disk=androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope=scope){tmp}
            val store=me.rerere.rikkahub.data.datastore.SettingsStore(disk,scope)
            store.update{it.copy(providers=it.providers+old)}
            val book=WebAccounts(store,codec)
            val disabled=book.edit(old){it.setEnabled(it.current!!,false)}
            assertTrue(codec.read(disabled).allPaused)
            store.update { now-> now.copy(providers=now.providers.filterNot{ it.id==old.id }) }
            val standalone=old.copy(id=kotlin.uuid.Uuid.random())
            assertEquals(standalone,book.route(standalone,false));book.checkAccess(standalone.copy(connectionProbe=true))
            assertTrue(runCatching {book.route(old,true)}.isFailure)
            assertTrue(runCatching {book.route(old,false)}.isFailure)
            assertTrue(runCatching {book.checkAccess(old.copy(connectionProbe=true))}.isFailure)
            var calls=0
            val service=GeminiWebProvider(OkHttpClient.Builder().addInterceptor { calls++;throw java.io.IOException("unexpected") }.build(),Json.Default)
            service.accountBook=book
            assertTrue(runCatching {service.listModels(old)}.isFailure);assertEquals(0,calls)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }
}
