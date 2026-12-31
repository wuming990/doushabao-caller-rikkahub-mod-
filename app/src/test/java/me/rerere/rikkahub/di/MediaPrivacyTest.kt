package me.rerere.rikkahub.di

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.*
import org.junit.Test

class MediaPrivacyTest {
    @Test fun planRefreshAndGenerationExcludeAllRawLoggers() {
        val recorded=CopyOnWriteArrayList<String>()
        val parent=OkHttpClient.Builder().addNetworkInterceptor(RequestLoggingInterceptor())
            .addInterceptor(HttpLoggingInterceptor { recorded.add(it) }.apply {level=HttpLoggingInterceptor.Level.BODY})
            .addInterceptor { chain -> okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("fixture").code(200).body("ok".toResponseBody()).build() }.build()
        val isolated=planHttpClient(parent)
        assertSame(parent.proxySelector,isolated.proxySelector)
        assertTrue(parent.networkInterceptors.any { it is RequestLoggingInterceptor })
        assertFalse((isolated.networkInterceptors+isolated.interceptors).any { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor })
        for (path in listOf("oauth/token","oauth/revoke","v1/models","v1/responses")) {
            val fake=Request.Builder().url("https://example.invalid/$path").header("Authorization","synthetic-only")
                .post(okhttp3.FormBody.Builder().add("fixture", "not-real").build()).build()
            isolated.newCall(fake).execute().use { assertEquals(200,it.code) }
        }
        assertTrue(recorded.isEmpty());assertFalse(isolated.followRedirects)
    }
    @Test fun `same origin receives headers across redirects but another port only gets the image request`() {
        val a = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val b = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val observed = CopyOnWriteArrayList<String>()
        val log = CopyOnWriteArrayList<String>()
        val parent = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).addInterceptor(HttpLoggingInterceptor { log.add(it) }.apply {
            level = HttpLoggingInterceptor.Level.HEADERS
        }).build()
        try {
            a.createContext("/") { ex ->
                observed.add(ex.requestHeaders.getFirst("X-Demo-Relay") ?: "absent")
                ex.responseHeaders.add("Location", if (ex.requestURI.path == "/start") "/same" else "http://127.0.0.1:${b.address.port}/image")
                ex.sendResponseHeaders(302, -1); ex.close()
            }
            b.createContext("/") { ex ->
                observed.add(ex.requestHeaders.getFirst("X-Demo-Relay") ?: "absent")
                observed.add(ex.requestHeaders.getFirst("Authorization") ?: "absent")
                ex.sendResponseHeaders(200, 2); ex.responseBody.use { it.write("ok".toByteArray()) }
            }
            a.start(); b.start()
            val media = mediaOnlyClient(parent)
            val original = Request.Builder().url("http://127.0.0.1:${a.address.port}/start")
                .header("X-Demo-Relay", "example-marker").header("Authorization", "example-test").build()
            media.newCall(original).execute().use { response -> assertEquals("ok", response.body.string()) }
            assertEquals(listOf("example-marker", "example-marker", "absent", "absent"), observed)
            assertFalse(log.any { "example-marker" in it || "example-test" in it })
            assertTrue(parent.interceptors.any { it is HttpLoggingInterceptor })
        } finally { a.stop(0); b.stop(0); parent.connectionPool.evictAll() }
    }
    @Test fun `parent remains intact and media client excludes both application loggers`() {
        val parent = OkHttpClient.Builder().addInterceptor(HttpLoggingInterceptor()).addNetworkInterceptor(RequestLoggingInterceptor()).build()
        val media = mediaOnlyClient(parent)
        assertTrue(parent.networkInterceptors.any { it is RequestLoggingInterceptor })
        assertTrue(parent.interceptors.any { it is HttpLoggingInterceptor })
        assertFalse((media.interceptors + media.networkInterceptors).any { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor })
        assertSame(parent.proxySelector, media.proxySelector)
    }
}
