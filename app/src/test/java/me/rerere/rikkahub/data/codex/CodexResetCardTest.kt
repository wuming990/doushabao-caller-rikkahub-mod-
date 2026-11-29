package me.rerere.rikkahub.data.codex

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real account repository against a simulated OpenAI HTTP boundary. No network. */
class CodexResetCardTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun account(id: String) = CodexAccount(id=id, name=id, userId=id, chatgptAccountId="team", accessToken="fake-$id", refreshToken="unused", expiresAt=Long.MAX_VALUE)
    private class Store(var value: CodexAccountState): CodexAccountPersistence {
        var fail = false
        override fun read() = value
        override fun write(state: CodexAccountState) { if (fail) throw IOException("fake disk"); value=state }
    }
    private val store = Store(CodexAccountState(accounts=listOf(account("a"),account("b"))))
    private val posts = mutableListOf<Pair<Request,String>>()
    private val gets = mutableListOf<Request>()
    private fun repo(answer: (Request)->Pair<Int,String>) = CodexAccountRepository(store,OkHttpClient.Builder().addInterceptor { chain ->
        val q=chain.request(); if(q.method=="POST") { val b=Buffer(); q.body!!.writeTo(b); posts+=q to b.readUtf8() } else gets+=q
        val (code,text)=answer(q); Response.Builder().protocol(Protocol.HTTP_1_1).request(q).code(code).message("Fake").body(text.toResponseBody()).build()
    }.build(),json)
    private fun ticket(card:String?="chosen")=CodexResetAttempt(UUID.randomUUID().toString(),card)
    private suspend fun failed(f:suspend ()->Unit) { try { f(); fail("Expected failure") } catch (_: Exception) {} }

    @Test fun `unknown POST response preserves attempt after process restart for same account only`() = runBlocking {
        val t=ticket(); val r=repo { throw IOException("lost response") }; failed { r.redeemReset("b",t) }
        assertEquals(1,posts.size); val restarted=repo { throw IOException("offline") }; assertEquals(t,restarted.pendingReset("b")); assertNull(restarted.pendingReset("a")); assertEquals(1,posts.size)
    }
    @Test fun `retry of uncertain result sends same UUID same selected credit and same account even for shared team`() = runBlocking {
        val t=ticket(); val r=repo { throw IOException("lost response") }; failed { r.redeemReset("b",t) }; failed { r.redeemReset("b",t) }; assertEquals(2,posts.size)
        posts.forEach { (request,body) -> assertEquals("Bearer fake-b",request.header("Authorization"));assertEquals("team",request.header("ChatGPT-Account-Id"));assertEquals("chatgpt.com",request.url.host);val j=json.parseToJsonElement(body).jsonObject;assertEquals(t.requestId,j["redeem_request_id"]!!.jsonPrimitive.content);assertEquals("chosen",j["credit_id"]!!.jsonPrimitive.content) }; assertEquals(posts[0].second,posts[1].second)
    }
    @Test fun `pending redemption cannot spend a different ticket or switch cards with same UUID`() = runBlocking {
        val r=repo { throw IOException("offline") }; val t=ticket();failed { r.redeemReset("a",t) };failed { r.redeemReset("a",ticket("other")) };failed { r.redeemReset("a",t.copy(creditId="other")) };assertEquals(1,posts.size);assertEquals(t,r.pendingReset("a"))
    }
    @Test fun `only confirmed POST with server-choice uses no credit id`() = runBlocking {
        val t=ticket(null);val r=repo { throw IOException("offline") };failed { r.redeemReset("a",t) };assertEquals(1,posts.size);assertFalse("credit_id" in json.parseToJsonElement(posts.single().second).jsonObject)
    }
    @Test fun `failure to save receipt before exchange sends nothing`() = runBlocking {
        val r=repo { error("unexpected HTTP") };store.fail=true; failed { r.redeemReset("a",ticket()) };assertTrue(posts.isEmpty());assertNull(r.pendingReset("a"))
    }
    @Test fun `missing account cannot fall back to the account pool`() = runBlocking {
        val r=repo { error("unexpected") };failed { r.redeemReset("gone",ticket()) };assertTrue(posts.isEmpty());assertEquals(0,store.value.nextAccountIndex)
    }
    @Test fun `unknown response cannot become success or clear pending action`() = runBlocking {
        val r=repo { 200 to """{"outcome":"some_future_value"}""" }; val t=ticket();failed { r.redeemReset("a",t) };assertEquals(t,r.pendingReset("a"));assertEquals(1,posts.size)
    }
    @Test fun `opening wallet never consumes and does not rotate into first account`()=runBlocking {
        val r=repo { 503 to "secret raw error" };failed {r.readResetCards("b")};assertTrue(posts.isEmpty());assertTrue(gets.isNotEmpty());assertTrue(gets.all { it.header("Authorization")=="Bearer fake-b" });assertEquals(0,store.value.nextAccountIndex)
    }
    private val usagePath="/backend-api/wham/usage"
    private val listPath="/backend-api/wham/rate-limit-reset-credits"
    private fun summary(n:Int)="""{"rate_limit_reset_credits":{"available_count":$n}}"""
    @Test fun `real snake case backend outcomes do not all map to successful reset`()=runBlocking {
        for((wire,want) in listOf("reset" to CodexResetOutcome.RESET,"nothing_to_reset" to CodexResetOutcome.NOTHING_TO_RESET,"no_credit" to CodexResetOutcome.NO_CREDIT,"already_redeemed" to CodexResetOutcome.ALREADY_REDEEMED)) {
            val r=repo { q->assertEquals("$listPath/consume",q.url.encodedPath);200 to """{"code":"$wire","windows_reset":0}""" };val t=ticket();assertEquals(want,r.redeemReset("a",t));assertNull(r.pendingReset("a"));val n=posts.size;assertEquals(want,r.redeemReset("a",t));assertEquals(n,posts.size)
        }
    }
    @Test fun `real list uses official total not detail row count and decodes expiry in seconds`()=runBlocking {
        val r=repo { q-> when(q.url.encodedPath){usagePath->200 to summary(3);listPath->200 to """{"available_count":3,"credits":[{"id":"the-card","status":"available","reset_type":"weekly","title":"Weekly","description":"Week only","granted_at":"2026-06-01T00:00:00Z","expires_at":"2099-01-01T00:00:00Z"}]}""";else->error("unexpected path") } };val wallet=r.readResetCards("b");assertEquals(3,wallet.availableCount);val c=wallet.cards.single();assertEquals("the-card",c.id);assertEquals("Week only",c.description);assertEquals(4070908800L,c.expiresAt);assertTrue(posts.isEmpty());assertEquals(listOf(usagePath,listPath),gets.map{it.url.encodedPath})
    }
    @Test fun `zero cards never offers a generic redemption or makes a post`()=runBlocking {
        val w=repo {200 to summary(0)}.readResetCards("a");assertEquals(0,w.availableCount);assertFalse(w.allowUnspecified);assertTrue(w.cards.isEmpty());assertTrue(posts.isEmpty())
    }
    @Test fun `missing summary is unknown not zero and cannot spend blindly`()=runBlocking {
        val w=repo {200 to "{}"}.readResetCards("a");assertNull(w.availableCount);assertFalse(w.allowUnspecified);assertTrue(posts.isEmpty())
    }
    @Test fun `detail outage preserves known count and only offers official choice`()=runBlocking {
        val w=repo {if(it.url.encodedPath==usagePath) 200 to summary(2) else 503 to "unavailable"}.readResetCards("a");assertEquals(2,w.availableCount);assertTrue(w.allowUnspecified);assertTrue(w.cards.isEmpty());assertTrue(posts.isEmpty())
    }
    @Test fun `non available or past cards cannot be selected and do not enable implicit use`()=runBlocking {
        val w=repo {if(it.url.encodedPath==usagePath) 200 to summary(1) else 200 to """{"available_count":1,"credits":[{"id":"used","status":"redeemed"},{"id":"old","status":"available","expires_at":"2020-01-01T00:00:00Z"}]}"""}.readResetCards("a");assertTrue(w.cards.isEmpty());assertFalse(w.allowUnspecified)
    }
    @Test fun `first definite authentication rejection is not a phantom pending purchase`()=runBlocking {
        val r=repo {403 to "secret raw body"};val t=ticket();try{r.redeemReset("a",t);fail("must not succeed")}catch(e:CodexResetException){assertEquals(403,e.httpStatus);assertFalse(e.message.orEmpty().contains("secret"))};assertNull(r.pendingReset("a"))
    }
    @Test fun `later denial cannot erase an earlier uncertain redemption`()=runBlocking {
        val t=ticket();val r=repo {throw IOException("lost")};failed{r.redeemReset("a",t)};val again=repo {403 to "denied"};failed{again.redeemReset("a",t)};assertEquals(t,again.pendingReset("a"))
    }
    private fun login(user:String):String {
        val claims="""{"sub":"$user","email":"$user@example.invalid","https://api.openai.com/auth":{"chatgpt_user_id":"$user","chatgpt_account_id":"team"}}"""
        val idToken="x."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".y"
        return """{"id_token":"$idToken","access_token":"new-$user","refresh_token":"unused","expires_in":3600}"""
    }
    @Test fun `lost response survives delete and login with a different local id without retaining credentials`()=runBlocking {
        val r=repo { throw IOException("response lost") };val t=ticket(null);failed { r.redeemReset("b",t) };r.delete("b");assertNull(r.pendingReset("b"));assertFalse(store.value.accounts.any { it.id=="b" });assertNull(r.pendingReset("a"))
        val newRepo=repo {200 to """{"code":"already_redeemed"}"""};val same=newRepo.saveLogin(login("b"));assertNotEquals("b",same.id);assertEquals(t,newRepo.pendingReset(same.id));failed {newRepo.redeemReset(same.id,ticket(null))};assertEquals(1,posts.size);assertEquals(CodexResetOutcome.ALREADY_REDEEMED,newRepo.redeemReset(same.id,t));assertEquals(2,posts.size);assertEquals(posts.first().second,posts.last().second)
    }
    @Test fun `deletion during an in flight POST does not strand unknown request or resurrect account`()=runBlocking {
        val sent=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1);val r=repo {sent.countDown();if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw IOException("wait timeout");throw IOException("response lost")};val t=ticket();val call=async(kotlinx.coroutines.Dispatchers.Default){failed{r.redeemReset("b",t)}}
        try { assertTrue(sent.await(5,java.util.concurrent.TimeUnit.SECONDS)); r.delete("b");assertFalse(store.value.accounts.any{it.id=="b"}) } finally {release.countDown()};call.await();val same=r.saveLogin(login("b"));assertEquals(t,r.pendingReset(same.id));assertNull(r.pendingReset("a"))
    }
    @Test fun `legacy account without email or user id can still be removed`()=runBlocking {
        store.value=CodexAccountState(accounts=listOf(account("old").copy(userId="",email="")))
        val r=repo {error("no network")};r.delete("old");assertTrue(store.value.accounts.isEmpty())
    }
    @Test fun `actual serialized restart restores unknown ticket and old files default to no receipts`()=runBlocking {
        val before=json.decodeFromString<CodexAccountState>("""{"accounts":[],"nextAccountIndex":0}""");assertTrue(before.resetReceipts.isEmpty());val r=repo {throw IOException("uncertain")};val t=ticket();failed{r.redeemReset("a",t)};val bytes=json.encodeToString(store.value);store.value=json.decodeFromString<CodexAccountState>(bytes); val resumed=repo {200 to """{"code":"already_redeemed"}"""};assertEquals(t,resumed.pendingReset("a"));assertEquals(CodexResetOutcome.ALREADY_REDEEMED,resumed.redeemReset("a",t));assertEquals(posts[0].second,posts[1].second)
    }
    @Test fun `email alone can view but cannot create an ambiguous pending reset`()=runBlocking {
        store.value=CodexAccountState(accounts=listOf(account("old").copy(userId="",email="shared@example.invalid")));val r=repo { q->if(q.method=="POST") throw IOException("lost") else 200 to summary(0) };assertEquals(0,r.readResetCards("old").availableCount);failed{r.redeemReset("old",ticket(null))};assertTrue(posts.isEmpty());assertTrue(store.value.resetReceipts.isEmpty());r.delete("old");val next=r.saveLogin(login("other"));assertNull(r.pendingReset(next.id))
    }
    @Test fun `old bearer with verified stable identity can recover same user but never hand off by email`()=runBlocking {
        val token=json.parseToJsonElement(login("first")).jsonObject["id_token"]!!.jsonPrimitive.content
        store.value=CodexAccountState(accounts=listOf(account("old").copy(userId="",email="other@example.invalid",accessToken=token)));val r=repo {throw IOException("lost")};val t=ticket(null);failed{r.redeemReset("old",t)};assertEquals(1,posts.size);r.delete("old");val other=r.saveLogin(login("other"));assertNull(r.pendingReset(other.id));failed{r.redeemReset(other.id,t)};assertEquals(1,posts.size);val same=r.saveLogin(login("first"));assertEquals(t,r.pendingReset(same.id))
    }
}
