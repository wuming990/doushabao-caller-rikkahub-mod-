package me.rerere.rikkahub.agent

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.InMemoryAgentThreadRepository
import me.rerere.rikkahub.agent.runtime.*
import me.rerere.rikkahub.agent.tools.createAgentControlTools
import me.rerere.rikkahub.ui.pages.chat.agentErrorDetails
import me.rerere.rikkahub.ui.pages.chat.continuationFailure
import org.junit.Assert.*
import org.junit.Test

class AgentManualResumeTest {
    private class Scenario(n:Int, prior:Int, status:AgentThreadStatus, failFirst:Boolean) {
        val row=AgentThread(id="old",conversationId="c",task="test",role=AgentRole.PROGRAMMER,status=status,
            truncated=status==AgentThreadStatus.SUCCEEDED,createdAt=Instant.EPOCH,resumeCount=prior,
            writablePaths=listOf("fixture/file"),modelId="original")
        val repo=InMemoryAgentThreadRepository()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val calls=AtomicInteger()
        val manager=AgentThreadManager(repo, object:AgentBackend {
            override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                val count=calls.incrementAndGet(); if (failFirst && count==1) error("Failed to get response: 524 error code: 524")
                return AgentRunOutcome(report=AgentReport(conclusion="resume=$resume"),finishReason="stop")
            }
        },scope,autoResumeMax={n})
        suspend fun tool(name:String, args:String):JsonObject {
            val t=createAgentControlTools("c", manager).single { it.name==name }
            return Json.parseToJsonElement((t.execute(Json.parseToJsonElement(args)).single() as UIMessagePart.Text).text).jsonObject
        }
        suspend fun finished()=manager.awaitTerminal(listOf("old"),12000).single()
    }
    private fun exercise(n:Int=3,count:Int=8,status:AgentThreadStatus=AgentThreadStatus.FAILED,failFirst:Boolean=false,block:suspend Scenario.()->Unit){
        val s=Scenario(n,count,status,failFirst)
        try { runBlocking { withTimeout(32000) {s.repo.insertThread(s.row);s.block()} } }finally{s.scope.cancel()}
    }
    @Test fun ninthManualResumesSameWork()=exercise {
        val next=manager.resume("old",expectedTurn=0);assertNotNull(next);assertEquals(9,next!!.resumeCount)
        assertEquals(row.writablePaths,next.writablePaths);assertEquals("old",next.id);assertEquals(AgentThreadStatus.SUCCEEDED,finished().status);assertEquals(1,calls.get())
    }
    @Test fun disabledAutomaticStillAllowsManualSwitch()=exercise(n=0,count=99,status=AgentThreadStatus.STOPPED) {
        val next=manager.switchModelAndResume("old","new",expectedTurn=0);assertNotNull(next);assertEquals("new",next!!.modelId);assertEquals(100,next.resumeCount)
    }
    @Test fun parentToolCanContinueAfterEight()=exercise {
        val r=tool("resume_agent","""{"thread_id":"old","expected_turn":0}""");assertEquals(r.toString(),"true",r["ok"]?.jsonPrimitive?.content);assertEquals(9,r.getValue("resume_count").jsonPrimitive.int)
    }
    @Test fun parentWaitNoLongerReportsFalseCeiling()=exercise {
        val item=tool("wait_agents","""{"thread_ids":["old"],"timeout_seconds":1}""").getValue("threads").jsonArray.single().jsonObject
        assertEquals(JsonNull,item["resume_limit"]);assertEquals(3,item.getValue("auto_resume_per_model").jsonPrimitive.int)
        assertTrue(item.getValue("can_resume").jsonPrimitive.boolean);assertEquals(8,item.getValue("resume_count").jsonPrimitive.int)
    }
    @Test fun truncatedCanContinueAbovePreviousMax()=exercise(n=5,count=200,status=AgentThreadStatus.SUCCEEDED){
        assertEquals(201,manager.resume("old",expectedTurn=0)?.resumeCount)
    }
    @Test fun staleTurnStillRejected()=exercise { assertNull(manager.resume("old",expectedTurn=1));assertEquals(0,calls.get()) }
    @Test fun zeroStillPreventsAutomaticRetryAfter524()=exercise(n=0,count=0,failFirst=true){
        assertNotNull(manager.resume("old",expectedTurn=0));assertEquals(AgentThreadStatus.FAILED,finished().status);assertEquals(1,calls.get())
    }
    @Test fun automaticAfter524PassesOldTotalAtEight()=exercise(n=1,count=7,failFirst=true){
        assertNotNull(manager.resume("old",expectedTurn=0));val result=finished();assertEquals(9,result.resumeCount);assertEquals(2,calls.get());assertEquals(AgentThreadStatus.SUCCEEDED,result.status)
    }
    @Test fun skippedRetryDoesNotStillPromiseCountdown()=exercise {
        val rows=listOf("AUTO_RETRY" to "8 seconds", "AUTO_RETRY_SKIPPED" to "ended").mapIndexed { i,(type,text)->AgentEvent(threadId="old",type=type,detail=text,createdAt=Instant.ofEpochMilli(i.toLong())) }
        assertEquals("ended",agentErrorDetails(row,rows).last())
    }
    @Test fun counterCannotOverflowToNegativeOrDenyManual()=exercise(n=0,count=Int.MAX_VALUE) {
        assertEquals(Int.MAX_VALUE,manager.resume("old",expectedTurn=0)?.resumeCount)
    }
    @Test fun rejectedClickReportsFailureWithoutLeakingExceptionText() = exercise {
        assertNotNull(continuationFailure(false) { null })
        assertNotNull(continuationFailure(true) { null })
        assertFalse(continuationFailure(false) { error("private request") }!!.contains("private request"))
        assertTrue(continuationFailure(false) { throw AgentLimitReachedException(1) }!!.contains("同时运行"))
        assertNull(continuationFailure(true) { row })
    }
    @Test fun cancellationStillCancels() = exercise {
        val stop = CancellationException("stop")
        val error = runCatching { continuationFailure(false) { throw stop } }.exceptionOrNull()
        assertSame(stop, error)
    }
    @Test fun toolSwitchDoesNotApplyAnExtraManualLimit() = exercise(n=0,count=201) {
        val r=tool("resume_agent", """{"thread_id":"old","model_id":"second","expected_turn":0}""")
        assertEquals(r.toString(),"true",r["ok"]?.jsonPrimitive?.content)
        assertEquals("second",finished().modelId);assertEquals(1,calls.get())
    }
    @Test fun threeCandidatesCanPassEightButStillStopWhenAllAreSpent() = exercise(n=1,count=6) {
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        var selected = "a"
        val mock=object:AgentBackend {
            override fun setPreferredStartModel(threadId:String,modelId:String?) { selected=modelId ?: "a" }
            override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                attempts += selected
                error("HTTP 524")
            }
        }
        val controller=AgentThreadManager(repo,mock,scope,autoResumeMax={1},resumeModelChain={listOf("a","b","c").map{ResumeModelCandidate(it,it)}})
        assertNotNull(controller.resume("old",expectedTurn=0))
        val failed=controller.awaitTerminal(listOf("old"),26000).single()
        assertEquals(AgentThreadStatus.FAILED,failed.status);assertEquals(10,failed.resumeCount)
        assertEquals(listOf("a","a","b","c"),attempts.toList())
    }
    @Test fun completedRetryNoLongerAdvertisesAWait() = exercise {
        val events=listOf("FAILED" to "HTTP 524", "AUTO_RETRY" to "8 秒后自动续跑", "RESUMED" to "继续输出").mapIndexed { i,(type,text)->
            AgentEvent(threadId="old",type=type,detail=text,createdAt=Instant.ofEpochMilli(i.toLong())) }
        val details=agentErrorDetails(row.copy(status=AgentThreadStatus.SUCCEEDED),events)
        assertEquals("HTTP 524",details.last());assertTrue(details.none { it.contains("8 秒后") })
    }
    private fun disableDuringWait(truncated:Boolean)=exercise(count=0){
        val config=AtomicInteger(1)
        val backend=object : AgentBackend {
            override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                if (calls.incrementAndGet()==1) {
                    if (!truncated) error("HTTP 524")
                    return AgentRunOutcome(report=AgentReport(conclusion="partial"),truncated=true,finishReason="length")
                }
                return AgentRunOutcome(report=AgentReport(conclusion="unexpected"))
            }
        }
        val controller=AgentThreadManager(repo,backend,scope,autoResumeMax={config.get()})
        assertNotNull(controller.resume("old",expectedTurn=0))
        val kind=if(truncated) "AUTO_CONTINUE" else "AUTO_RETRY"
        repo.eventsFlow("old").first { events -> events.any { it.type==kind } }
        config.set(0)
        val settled=controller.awaitTerminal(listOf("old"),12500).single()
        assertEquals(1,calls.get());assertTrue(settled.canResume);assertEquals(1,settled.resumeCount)
        assertTrue(repo.eventsFlow("old").first().any { it.type=="${kind}_SKIPPED" })
    }
    @Test fun disableDuringFailureWaitCancelsAutomaticRun()=disableDuringWait(false)
    @Test fun disableDuringTruncatedWaitCancelsAutomaticRun()=disableDuringWait(true)
}
