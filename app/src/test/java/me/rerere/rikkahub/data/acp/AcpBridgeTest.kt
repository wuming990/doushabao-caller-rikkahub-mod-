package me.rerere.rikkahub.data.acp

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class AcpBridgeTest {
    private val call="""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"sample","arguments":{}}}"""
    private fun post(url:String,auth:String?,frame:String):Pair<Int,String> {
        val h=URL(url).openConnection() as HttpURLConnection
        h.connectTimeout=3000;h.readTimeout=5000;h.doOutput=true
        if(auth!=null) h.setRequestProperty("Authorization",auth)
        h.setRequestProperty("Content-Type","application/json")
        try { h.outputStream.use { it.write(frame.toByteArray()) };val code=h.responseCode
            return code to (if(code==200)h.inputStream.bufferedReader().use { it.readText() } else "")
        } finally {h.disconnect()}
    }
    @Test fun rejectsStrangersAndDuplicateRequestExecutesOnlyOnce() = runBlocking {
        val times=AtomicInteger()
        val tool=Tool("sample","test") { times.incrementAndGet(); listOf(UIMessagePart.Text("ok")) }
        val host=AcpTools("chat",listOf(tool),emptyList(),AcpWork())
        val info=host.start();val url=info.str("url")!!;val auth=info.rows("headers").single().str("value")!!
        try {
            assertTrue(url.startsWith("http://127.0.0.1:"));assertTrue(post(url,null,call).first>=400)
            assertTrue(post(url,"Bearer not-the-token",call).first>=400);assertEquals(0,times.get())
            val list=post(url,auth,"""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
            assertTrue(list.second.contains("sample"));assertEquals(0,times.get())
            val first=post(url,auth,call);assertEquals(200,first.first);assertTrue(first.second.contains("ok"))
            assertEquals(first.second,post(url,auth,call).second);assertEquals(1,times.get())
            post(url,auth,call.replace("sample","another"));assertEquals(1,times.get())
        } finally { host.stop() }
        assertTrue(runCatching { post(url,auth,call) }.isFailure)
    }
    @Test fun deniedPermissionCannotExecute() = runBlocking {
        val count=AtomicInteger()
        val tool=Tool("sample","approval",needsApproval={true}) {count.incrementAndGet();listOf(UIMessagePart.Text("oops"))}
        val host=AcpTools("chat",listOf(tool),emptyList(),AcpWork())
        AcpSessions.attach("chat")
        try {
            val pending=async { host.handle(Json.parseToJsonElement(call).jsonObject) }
            withTimeout(3000) { while(AcpQuestions.forChat("chat")==null) delay(10) }
            AcpQuestions.forChat("chat")!!.answer.complete(null)
            assertTrue(pending.await()!!.toString().contains("isError"));assertEquals(0,count.get());assertNull(AcpQuestions.forChat("chat"))
        } finally { AcpSessions.detach("chat");host.stop() }
    }
    @Test fun questionnaireNeverCallsPlaceholder() = runBlocking {
        val tool=Tool("ask_user","pick",needsApproval={true}) {error("must not execute")}
        val host=AcpTools("pick",listOf(tool),emptyList(),AcpWork())
        AcpSessions.attach("pick")
        try {
            val pending=async { host.handle(Json.parseToJsonElement(call.replace("sample","ask_user").replace("{}","""{"questions":[{"question":"Pick?","id":"x","options":["A","B"]}]}""")).jsonObject) }
            withTimeout(3000) { while(AcpQuestions.forChat("pick")==null) delay(10) }
            val q=AcpQuestions.forChat("pick")!!;assertEquals(listOf("A","B"),q.fields.single().options)
            q.answer.complete(buildJsonObject { put("x","B") });val response=pending.await()!!.toString()
            assertTrue(response.contains("answers"));assertFalse(response.contains("isError"))
        } finally { AcpSessions.detach("pick");host.stop() }
    }
}
