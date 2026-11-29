package me.rerere.rikkahub.data.gemini

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyStore
import java.util.Collections
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.*
import org.junit.Test

class V1051SessionBoundaryTest {
    @Test fun `Gemini chat credential headers never enter either shared logger`() = runBlocking {
        val lines = mutableListOf<String>()
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor(HttpLoggingInterceptor { lines += it }.apply { level = HttpLoggingInterceptor.Level.HEADERS })
            .addInterceptor { chain ->
                val request = chain.request()
                paths += request.url.encodedPath
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (request.url.encodedPath == "/app") 200 else 400).message("fixture")
                    .body((if (request.url.encodedPath == "/app") """{"SNlM0e":"FAKE_AT"}""" else "fixture rejected catalog")
                        .toResponseBody("text/plain".toMediaType())).build()
            }.build()
        val wasEnabled = Logging.isRequestLoggingEnabled()
        val before = Logging.getRequestLogs().map { it.id }.toSet()
        Logging.setRequestLoggingEnabled(true)
        try {
            val failure = runCatching {
                GeminiWebProvider(client, Json.Default).generateText(
                    ProviderSetting.GeminiWeb(cookie = FULL_COOKIE),
                    listOf(UIMessage.user("fixture chat")),
                    TextGenerationParams(model = Model(modelId = "fixture-model")),
                )
            }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(listOf("/app", "/_/BardChatUi/data/batchexecute"), paths)
            assertTrue("Gemini chat must not log full credentials", lines.isEmpty())
            assertFalse(Logging.getRequestLogs().any { it.id !in before })
            // Other providers retain the original client and its logging behavior.
            client.newCall(Request.Builder().url("https://example.invalid/control").build()).execute().close()
            assertTrue(lines.any { "/control" in it })
        } finally {
            Logging.setRequestLoggingEnabled(wasEnabled)
        }
    }

    @Test fun `real HTTPS redirect follows normally but never forwards Gemini credentials across origins`() = runBlocking {
        val password = "fixture-only-public".toCharArray()
        val store = KeyStore.getInstance("PKCS12")
        javaClass.getResourceAsStream("/v1051/fake-loopback.p12").use { stream ->
            checkNotNull(stream) { "Missing public test fixture" }
            store.load(stream, password)
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        val trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val manager = trusts.trustManagers.filterIsInstance<X509TrustManager>().single()
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(manager), null) }
        val server = tls.serverSocketFactory.createServerSocket(0, 2, InetAddress.getLoopbackAddress()) as SSLServerSocket
        server.soTimeout = 10000
        val received = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        var serverFailure: Throwable? = null
        val worker = thread(name = "v1051-fake-https", isDaemon = true) {
            try {
                repeat(2) { index ->
                    (server.accept() as SSLSocket).use { connection ->
                        connection.soTimeout = 10000
                        val reader = connection.inputStream.bufferedReader(Charsets.US_ASCII)
                        checkNotNull(reader.readLine())
                        val headers = linkedMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        received += headers
                        val body = "fixture landing"
                        val response = if (index == 0) {
                            "HTTP/1.1 302 Found\r\nLocation: https://outside.fixture.invalid/landing\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        } else {
                            "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        }
                        connection.outputStream.write(response.toByteArray(Charsets.US_ASCII))
                        connection.outputStream.flush()
                    }
                }
            } catch (failure: Throwable) { serverFailure = failure }
        }
        try {
            val port = server.localPort
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .dns { listOf(InetAddress.getLoopbackAddress()) }
                .socketFactory(LoopbackSocketFactory(port))
                .sslSocketFactory(tls.socketFactory, manager)
                .protocols(listOf(Protocol.HTTP_1_1)).build()
            val failure = runCatching {
                GeminiWebProvider(client, Json.Default).verifyLoginHome(ProviderSetting.GeminiWeb(cookie = FULL_COOKIE))
            }.exceptionOrNull()
            assertNotNull("The unfamiliar landing page is not an authenticated Gemini home", failure)
            worker.join(15000)
            assertNull(serverFailure)
            assertEquals("Normal redirect following must remain enabled", 2, received.size)
            assertEquals("gemini.google.com", received[0]["host"])
            assertEquals(FULL_COOKIE, received[0]["cookie"])
            assertNotNull(received[0]["authorization"])
            assertEquals("outside.fixture.invalid", received[1]["host"])
            assertFalse("Host-only Gemini cookies must stay on their own origin", received[1].containsKey("cookie"))
            assertFalse(received[1].containsKey("authorization"))
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    /** Maps all sockets to this test server; the client never connects to Google or another internet host. */
    private class LoopbackSocketFactory(private val port: Int) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), this@LoopbackSocketFactory.port), timeout)
            }
        }
        override fun createSocket(host: String, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = createSocket(address, port)
    }

    private companion object {
        const val FULL_COOKIE = "__Secure-1PSID=FAKE_SESSION_000000000; OSID=FAKE_HOST_SESSION; SID=FAKE_SID; SAPISID=FAKE_SAPISID"
    }
}
