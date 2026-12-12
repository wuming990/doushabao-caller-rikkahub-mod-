package me.rerere.rikkahub.data.repository
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
class AgentRemoteRegexTest {
    @Test(timeout=15000) fun complexMatchingStopsAndDoesNotPoisonTheNextSearch() = runBlocking {
        val hits=mutableListOf<Int>();val start=System.nanoTime()
        val finished=matchRemoteRegex("^(a+)+$",false,"aa\n"+"a".repeat(10000)+"!",10,50){hits+=it}
        assertFalse(finished);assertTrue((System.nanoTime()-start)/1_000_000<3000)
        assertEquals(listOf(1),hits)
        val next=mutableListOf<Int>();assertTrue(matchRemoteRegex("^Needle.*(Remote)$",true,"first\r\nneedle From Remote\nlast",10,2000){next+=it});assertEquals(listOf(2),next)
    }
    @Test(timeout=10000) fun noNetworkNoCodeInterpolationAndOnlyMatchingLines() = runBlocking {
        val hits=mutableListOf<Int>();assertTrue(matchRemoteRegex("['\"]",false,"normal\n'quote\n\"quote",1,2000){hits+=it});assertEquals(listOf(2),hits)
        assertTrue(runCatching {matchRemoteRegex("[",false,"text",10,2000){}}.isFailure)
    }
    @Test(timeout=10000) fun cancellingStopsNativeRegexInsteadOfLeavingABackgroundLoop() = runBlocking {
        val task=launch(Dispatchers.Default){matchRemoteRegex("^(a+)+$",false,"a".repeat(10000)+"!",10,30000){}}
        delay(150);task.cancel();withTimeout(2000){task.join()};assertTrue(task.isCancelled)
    }
}
