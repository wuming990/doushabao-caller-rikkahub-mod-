package me.rerere.rikkahub.data.acp

import java.io.*
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.account.*
import org.junit.Assert.*
import org.junit.Test

class AcpQuotaTest {
    private val d = Files.createTempDirectory("acp-roster").toFile().canonicalFile
    private val p = AcpProfiles(d)
    private val a = p.prepare()
    private val b = p.prepare()
    private val raw = """{"status":"SUCCESS","command":{"name":"usage","data":{"groups":[{"name":"Claude and GPT models","buckets":[{"window":"5h","remaining_fraction":0.31}]}]}}}"""
    private class ResultProcess(private val code:Int, text:String):Process() {
        private val data=text.byteInputStream()
        override fun isAlive()=false
        override fun waitFor()=code
        override fun waitFor(timeout:Long,unit:TimeUnit)=true
        override fun exitValue()=code
        override fun destroy() = Unit
        override fun getInputStream()=data
        override fun getOutputStream()=ByteArrayOutputStream()
        override fun getErrorStream()=ByteArrayInputStream(byteArrayOf())
    }
    @Test fun onlyCommittedProfilesAppear() {
        d.resolve("active-profile").writeText(a.name)
        p.prepare();assertEquals(listOf(a.name),p.roster().rows.map{it.id})
        p.register(b);assertEquals(a,p.active());assertEquals(2,AcpProfiles(d).roster().rows.size)
        p.change { it.select(b.name) }; assertEquals(b,AcpProfiles(d).active());p.detach();assertEquals(a,p.active());assertTrue(b.isDirectory)
    }
    @Test fun queryOnlySelectedCardWithoutLogoutOrSwitch() = runBlocking {
        p.activate(a);p.register(b)
        val calls=mutableListOf<Pair<File,List<String>>>()
        val ac=AcpAccounts(p,{home,args-> calls+=home to args;AcpChild(ResultProcess(0,raw)) },{fail()})
        val u=ac.usage(b.name)
        assertEquals(listOf(b to listOf("usage","--json")),calls);assertEquals(0.31,u.lines.single().remaining!!,0.0)
        assertEquals(a,p.active());assertNull(p.roster().rows.first().usage)
    }
    @Test fun doNotTrustFailedProcessOrUnknownProfile() = runBlocking {
        p.activate(a);var n=0
        val ac=AcpAccounts(p,{_,_->n++;AcpChild(ResultProcess(1,raw))},{fail()})
        assertTrue(runCatching{ac.usage(b.name)}.isFailure); assertEquals(0,n)
        assertTrue(runCatching{ac.usage(a.name)}.isFailure); assertEquals(1,n)
        assertTrue(runCatching{ac.usage("../profiles")} .isFailure); assertEquals(1,n)
    }
    @Test fun missingAccountDoesNotSelectSomeOtherFolder() {
        p.activate(a);p.register(b);p.change { it.select(b.name) }
        assertTrue(b.renameTo(d.resolve("gone")));assertTrue(runCatching{p.active()}.isFailure)
        p.change { it.select(a.name) };assertEquals(a,p.active())
    }
    @Test fun throttlingAndNonModelQuotaNeverSwitchAccounts() {
        for (error in listOf("429: requests/min quota exhausted; retry in 2s", "Request quota will reset in 10 seconds",
            "Concurrent usage limit reached", "Quota exhausted: requests/minute; retry in 10 seconds", "Upload quota exhausted",
            "storage limit reached","Token throughput per second quota exhausted")) assertFalse(error,AcpFailure(-32001,error).quotaExhausted)
    }
    @Test fun missingDirectoryCanBeDetachedWithoutLoggingOutAnotherAccount() = runBlocking {
        p.activate(a);p.register(b);assertTrue(b.renameTo(d.resolve("gone")))
        val ac=AcpAccounts(p,{_,_->error("must not launch")},{})
        ac.signOut(b.name);assertEquals(listOf(a.name),p.roster().rows.map{it.id});assertEquals(a,p.active())
    }
    @Test fun doNotConfuseModelThroughputOrContextWithUsage() {
        for (s in listOf("Model quota exceeded: 60 requests per 60 seconds; retry in 2s",
            "Model limit exceeded: input context exceeds 128000 tokens", "Model quota exceeded: 60 tokens/minute; retry in 2 seconds",
            "model quota exceeded: RPM", "model quota exhausted: rate limiting", "Model limit exceeded: input too long"))
            assertFalse(s,AcpFailure(429,s).quotaExhausted)
    }
    @Test fun missingMiddleDirectoryIsNotADestination() {
        val c=p.prepare();p.activate(a);p.register(b);p.register(c);p.change{it.cache(true)}
        assertTrue(b.renameTo(d.resolve("gone"))); val start=p.roster().stamp()
        assertEquals(c.name,p.advance(start).current);assertEquals(c.name,p.advance(start).current)
    }
    @Test fun minutesInRefillTimeAreNotRequestsPerMinute() {
        assertTrue(AcpFailure(-32001,"Weekly usage limit reached. Resets in 12 minutes.").quotaExhausted)
        assertTrue(AcpFailure(-32001,"You have exhausted your quota for this model. Your quota will reset after 2h32m.").quotaExhausted)
        assertFalse(AcpFailure(-32001,"requests per minute quota exceeded for this model").quotaExhausted)
        assertFalse(AcpFailure(-32001,"Model quota exceeded: 60 requests in 1 minute. Resets in 1 minute").quotaExhausted)
    }
    @Test fun quotaMustBeExplicitAndNotARateLimit() {
        for(s in listOf("RESOURCE_EXHAUSTED","429","disk quota exceeded","quota exceeded: requests per minute", "rate limited", "refresh failed"))
            assertFalse(s,AcpFailure(12,s).quotaExhausted)
        assertTrue(AcpFailure(-32001,"You have exhausted your quota for this model. Quota will reset in 2h.").quotaExhausted)
        assertTrue(AcpFailure(-32001,"Weekly usage limit reached").quotaExhausted)
    }

    @Test fun disabledAcpIsSkippedByOldToolLeaseAndRotation() {
        val c=p.prepare();p.activate(a);p.register(b);p.register(c);p.change{it.cache(true)}
        val saved=p.roster().stamp();p.change{it.setEnabled(b.name,false)}
        assertEquals(a.name,p.advance(saved).current);assertEquals(c.name,p.advance(p.roster().stamp()).current)
        p.change{it.setEnabled(a.name,false)};assertTrue(runCatching{p.forRequest(saved)}.isFailure)
        p.forgetSeat(c.name);assertNull(AcpProfiles(d).active());assertTrue(runCatching{p.forRequest(null)}.isFailure)
        assertTrue(b.resolve("home").exists());p.change{it.setEnabled(b.name,true)};assertEquals(b,p.forRequest(null))
    }
    @Test fun inactiveAcpIdentifyCanReadOnlyThatProfile()=runBlocking {
        p.activate(a);p.register(b);p.change{it.setEnabled(b.name,false)}
        val ac=AcpAccounts(p,{home,args->assertEquals(b,home);assertEquals(listOf("login","--status"),args);AcpChild(ResultProcess(0,"Signed in as alt@test.example (Google OAuth)."))},{fail()})
        assertTrue(ac.identify(b.name));assertEquals(a,p.active());assertEquals("alt@test.example",AcpProfiles(d).roster().rows.last().email)
        assertFalse(p.roster().rows.last().enabled)
    }

    @Test fun restoringValidProfileAfterPausingTheLastWorkingProfile() {
        p.activate(a);p.register(b);assertTrue(b.renameTo(d.resolve("missing")))
        p.change{it.setEnabled(a.name,false)}
        assertFalse(p.roster().rows.first().enabled)
        p.change{it.setEnabled(a.name,true)}
        assertEquals(a,p.active());assertEquals(a,p.forRequest(null))
    }
}
