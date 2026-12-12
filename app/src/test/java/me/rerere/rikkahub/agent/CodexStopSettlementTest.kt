package me.rerere.rikkahub.agent

import kotlinx.coroutines.*
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.*
import me.rerere.rikkahub.agent.runtime.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CodexStopSettlementTest {
    @Test fun manualContinueWaitsForActualWorkerWhenStopReceiptIsSlow() = runBlocking {
        val store=InMemoryAgentThreadRepository();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val repo=object:AgentThreadRepository by store { override suspend fun insertEvent(event:AgentEvent){
            if(event.type=="STOPPED" && entered.complete(Unit)) release.await()
            store.insertEvent(event)
        } }
        val calls=AtomicInteger();val started=CompletableDeferred<Unit>();val scope=CoroutineScope(Dispatchers.Default+SupervisorJob())
        val worker=object:AgentBackend { override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
            if(calls.incrementAndGet()==1){started.complete(Unit);awaitCancellation()};return AgentRunOutcome(AgentReport("resumed"))
        } }
        val manager=AgentThreadManager(repo,worker,scope,autoResumeMax={0})
        try { val t=manager.spawn(AgentSpawnRequest(conversationId="test",task="work"));withTimeout(15000){started.await()};manager.stop(t.id);withTimeout(15000){entered.await()}
            assertEquals(AgentThreadStatus.STOPPED,store.thread(t.id)?.status);assertTrue(manager.close(t.id,0))
            val first=async(start=CoroutineStart.UNDISPATCHED){manager.resume(t.id,expectedTurn=0)}
            val second=async(start=CoroutineStart.UNDISPATCHED){manager.resume(t.id,expectedTurn=0)}
            // The published STOPPED event is held after the existing six-second cleanup guard expires.
            delay(AGENT_STOP_FINALIZE_TIMEOUT_MILLIS+250L);release.complete(Unit)
            assertEquals(1,listOf(first.await(),second.await()).count {it!=null});assertEquals(AgentThreadStatus.SUCCEEDED,manager.awaitTerminal(listOf(t.id),10000).single().status);assertEquals(2,calls.get())
        } finally {release.complete(Unit);scope.cancel()}
    }
}
