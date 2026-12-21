package me.rerere.rikkahub.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.agent.db.AgentDatabase
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.RoomAgentThreadRepository
import me.rerere.rikkahub.agent.runtime.readAgentAttachment
import org.junit.Assert.*
import org.junit.Test

class AgentPictureDeviceTest {
    @Test fun roomRefetchSelectionAndRollbackNoImageBlobs() = runBlocking {
        val db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),AgentDatabase::class.java).build()
        try {
            val repo=RoomAgentThreadRepository(db)
            val original=AgentThread(id="scope",conversationId="demo",task="first",status=AgentThreadStatus.SUCCEEDED,
                imageIds=listOf("img_a"), imageScope=listOf("img_a:1:1:user","img_b:2:1:tool"),
                createdAt=Instant.ofEpochMilli(500), reportJson=AgentReport.encode(AgentReport("a")))
            repo.insertThread(original)
            val next=original.copy(task="second",status=AgentThreadStatus.QUEUED,observedTurn=1,reportJson=null,imageIds=emptyList(),imageScope=emptyList())
            val turn=AgentFollowUpTurn(1,"first",original.reportJson!!,"second")
            assertTrue(repo.stageFollowUp(original,next,turn))
            assertEquals(next,RoomAgentThreadRepository(db).thread("scope"))
            repo.rollbackFollowUp(original,next,turn)
            assertEquals(original,RoomAgentThreadRepository(db).thread("scope"))
            assertTrue(repo.eventsFlow("scope").first().isEmpty())
        } finally { db.close() }
    }
    @Test fun cameraExifRotatesPixelsButNoEmbeddedPrivateBytesLeave() = runBlocking {
        val bitmap=Bitmap.createBitmap(80,40,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        for(y in 0 until 40) for(x in 0 until 40) bitmap.setPixel(x,y,Color.RED)
        val out=ByteArrayOutputStream()
        try { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG,98,out)) } finally {bitmap.recycle()}
        val bytes=out.toByteArray()
        val exif="Exif\u0000\u0000II".toByteArray()+byteArrayOf(42,0,8,0,0,0,1,0,18,1,3,0,1,0,0,0,6,0,0,0,0,0,0,0)+"SYNTHETIC-LOCATION".toByteArray()
        val marked=bytes.copyOf(2)+byteArrayOf(-1,-31,0,(exif.size+2).toByte())+exif+bytes.copyOfRange(2,bytes.size)
        val got=readAgentAttachment("data:image/jpeg;base64,"+Base64.getEncoder().encodeToString(marked),emptyList())
        val clean=Base64.getDecoder().decode(got.url.substringAfter(','))
        assertFalse(String(clean,Charsets.ISO_8859_1).contains("SYNTHETIC-LOCATION"))
        val result=requireNotNull(BitmapFactory.decodeByteArray(clean,0,clean.size))
        try {
            assertEquals(40,result.width);assertEquals(80,result.height)
            assertTrue(Color.red(result.getPixel(20,10))>220);assertTrue(Color.blue(result.getPixel(20,70))>220)
        } finally { result.recycle() }
    }
}
