package me.rerere.rikkahub.agent

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.agent.db.AgentDatabase
import me.rerere.rikkahub.agent.repo.RoomAgentThreadRepository
import me.rerere.rikkahub.agent.model.*
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant

class AgentFollowUpRoomTest {
    @Test fun rowAndTurnAreReadTogetherAndLocalCloseNeverChangesTheProviderReason() = runBlocking {
        val db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),AgentDatabase::class.java).build()
        try {
            val repo=RoomAgentThreadRepository(db)
            val old=AgentThread(id="local",conversationId="test",task="first",fileOrigin="synthetic-receipt",status=AgentThreadStatus.SUCCEEDED,reportJson=AgentReport.encode(AgentReport("one")),finishReason="stop",createdAt=Instant.ofEpochMilli(400))
            repo.insertThread(old);repo.collectThread(old)
            val saved=repo.threadsFlow("test").first().single();assertEquals(old.finishReason,saved.finishReason);assertEquals(AgentThreadStatus.SUCCEEDED,saved.collectedFrom);assertEquals(0,saved.observedTurn);assertEquals("synthetic-receipt",saved.fileOrigin)
            val next=saved.copy(status=AgentThreadStatus.QUEUED,observedTurn=1,collectedFrom=null,task="second",reportJson=null,finishReason=null)
            val turn=AgentFollowUpTurn(1,"first",old.reportJson!!,"second");assertTrue(repo.stageFollowUp(saved,next,turn));assertEquals(next,repo.threadsFlow("test").first().single())
            repo.rollbackFollowUp(saved,next,turn);assertEquals(saved,repo.thread(old.id));assertTrue(repo.eventsFlow(old.id).first().isEmpty())
        } finally { db.close() }
    }
    @Test fun stagedTurnAndRollbackAreAtomicAndKeepLegacyReport() = runBlocking {
        val db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),AgentDatabase::class.java).build()
        try {
            val repo=RoomAgentThreadRepository(db);val report=AgentReport.encode(AgentReport("A",listOf("source")))
            val old=AgentThread(id="local",conversationId="test",task="old task",status=AgentThreadStatus.CLOSED,reportJson=report,createdAt=Instant.ofEpochMilli(14))
            repo.insertThread(old);val next=old.copy(observedTurn=1, status=AgentThreadStatus.QUEUED,reportJson=null,task="B");val turn=AgentFollowUpTurn(1,old.task,report,"B")
            assertTrue(repo.stageFollowUp(old,next,turn));assertFalse(repo.stageFollowUp(old,next,turn));assertEquals(listOf(turn),repo.followUpTurnsFlow("local").first());assertTrue(repo.eventsFlow("local").first().isEmpty());assertEquals(next,repo.thread("local"))
            repo.rollbackFollowUp(old,next,turn.copy(instruction="wrong"));assertEquals(next,repo.thread("local"));repo.rollbackFollowUp(old,next,turn);assertEquals(old,repo.thread("local"));assertTrue(repo.followUpTurnsFlow("local").first().isEmpty())
        } finally {db.close()}
    }
}
