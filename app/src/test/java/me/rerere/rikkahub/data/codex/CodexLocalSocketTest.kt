package me.rerere.rikkahub.data.codex

import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.*
import org.junit.Assert.*
import org.junit.Test

/** Real OkHttp upgrade, client masking, two responses and one reused connection on loopback.
 * Private input is never read. The local peer cannot proxy, and the client has no external DNS. */
class CodexLocalSocketTest {
    private val addr = InetAddress.getByAddress(byteArrayOf(127,0,0,1))
    private fun peer(server: ServerSocket, requests: MutableList<JsonObject>, acceptDeflate:Boolean, compress:Boolean) {
        server.accept().use { socket ->
            socket.soTimeout = 15_000
            val reader = DataInputStream(socket.getInputStream().buffered());val out=DataOutputStream(socket.getOutputStream())
            fun line():String = buildString {
                while(true){ val b=reader.readUnsignedByte();if(b==10) break;if(b!=13)append(b.toChar()) }
            }
            check(line().startsWith("GET /backend-api/codex/responses HTTP/1.1"))
            val headers=generateSequence { line().takeIf { it.isNotEmpty() } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            check(headers["openai-beta"]=="responses_websockets=2026-02-06" && headers["authorization"]=="Bearer offline")
            val key=headers.getValue("sec-websocket-key")+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
            val accept=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(key.toByteArray()))
            val ext=if(acceptDeflate) "Sec-WebSocket-Extensions: permessage-deflate; client_no_context_takeover; server_no_context_takeover\r\n" else ""
            out.writeBytes("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: $accept\r\n$ext\r\n");out.flush()
            repeat(2){ n->
                val zipped = acceptDeflate && compress && n==0
                check(reader.readUnsignedByte()==if(zipped)193 else 129)
                val flags=reader.readUnsignedByte();check(flags and 128 != 0)
                val size=when(val len=flags and 127){126->reader.readUnsignedShort();127->error("unexpected");else->len}
                val mask=ByteArray(4).also(reader::readFully);val payload=ByteArray(size).also(reader::readFully)
                for(i in payload.indices)payload[i]=(payload[i].toInt() xor mask[i%4].toInt()).toByte()
                val plain=if(zipped) {
                    val inflater=java.util.zip.Inflater(true)
                    try {
                        inflater.setInput(payload+byteArrayOf(0,0,-1,-1))
                        val buf=ByteArray(32768);val decoded=inflater.inflate(buf);check(decoded>size)
                        buf.copyOf(decoded)
                    } finally { inflater.end() }
                } else payload
                requests+=Json.parseToJsonElement(plain.decodeToString()).jsonObject
                val data="""{"type":"response.completed","response":{"status":"completed","id":"r$n","output":[{"role":"assistant","type":"message","content":[{"type":"output_text","text":"reply"}]}]}}""".toByteArray()
                out.writeByte(129);out.writeByte(126);out.writeShort(data.size);out.write(data);out.flush()
            }
        }
    }
    @Test fun twoRealFramesOneHandshake()=checkConnection(false,false)
    @Test fun negotiatedButDisabledSendsPlain()=checkConnection(true,false)
    @Test fun negotiatedCompressionKeepsBytesAndSkipsSmallFrames()=checkConnection(true,true)
    @Test fun compressionNotProvidedByServerIsOptional()=checkConnection(false,true)
    private fun checkConnection(acceptDeflate:Boolean,compress:Boolean):Unit=runBlocking {
        val server=ServerSocket(0,1,addr).apply {soTimeout=20000};val requests=mutableListOf<JsonObject>();val error=AtomicReference<Throwable?>()
        val worker=thread(isDaemon=true) {try{peer(server,requests,acceptDeflate,compress)}catch(t:Throwable){error.set(t)}}
        val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns {if(it!="127.0.0.1") throw UnknownHostException("offline");listOf(addr)}.build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);val pool=CodexSockets(scope)
        val login=CodexAccountRepository.LoginLifetime(1);val turn=CodexSocketTurn("a","test",compress,login,{true},{},{_,_->},{error("unexpected fallback")})
        val listener=object:EventSourceListener() {}
        try {
            repeat(2){n->
                val tail=if(n==0)"" else """,{"role":"assistant","content":"reply"},{"role":"user","content":"next"}"""
                val body=Json.parseToJsonElement("""{"model":"demo","store":false,"input":[{"role":"user","content":"${"A".repeat(8192)}"}$tail]}""").jsonObject
                val post=Request.Builder().url("http://127.0.0.1:${server.localPort}/backend-api/codex/responses").post(body.toString().toRequestBody()).header("Authorization","Bearer offline").build()
                val pass=withTimeout(20_000){pool.exchange(client,turn,CodexDelivery(post,listener){true},body)}
                error.get()?.let {throw AssertionError("local websocket",it)};assertTrue(pass)
            }
            worker.join(2000);error.get()?.let {throw AssertionError("local websocket",it)}
            assertEquals(2,requests.size);assertFalse("previous_response_id" in requests.first());assertEquals("r0",requests[1].trafficText("previous_response_id"))
            assertEquals("A".repeat(8192),requests.first().getValue("input").jsonArray.single().jsonObject.trafficText("content"))
            assertEquals("next",requests[1].getValue("input").jsonArray.single().jsonObject.trafficText("content"))
        } finally {scope.cancel();login.retire();server.close();worker.join(2000);client.dispatcher.cancelAll();client.dispatcher.executorService.shutdown()}
    }
}
