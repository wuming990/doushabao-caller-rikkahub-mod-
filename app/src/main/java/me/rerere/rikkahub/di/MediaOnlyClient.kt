package me.rerere.rikkahub.di

import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor

/** v1061: media-only. Keep the parent's proxy, timeouts, dispatcher and connection pool.
 * A presigned CDN target can still be downloaded, without forwarding the original provider's headers.
 */
internal fun mediaOnlyClient(parent: OkHttpClient): OkHttpClient = parent.newBuilder().apply {
    interceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
    networkInterceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
    addNetworkInterceptor { chain ->
        val original = chain.call().request()
        val request = chain.request()
        val a = original.url
        val b = request.url
        if (a.scheme == b.scheme && a.host == b.host && a.port == b.port) {
            chain.proceed(request)
        } else {
            val clean = request.newBuilder()
            for (name in original.headers.names()) clean.removeHeader(name)
            clean.removeHeader("Authorization")
            val host = if (':' in b.host) "[${b.host}]" else b.host
            clean.header("Host", if (b.port == okhttp3.HttpUrl.defaultPort(b.scheme)) host else "$host:${b.port}")
            // After a method-preserving redirect regenerate only HTTP framing, never user-supplied values.
            request.body?.let { body ->
                body.contentType()?.let { clean.header("Content-Type", it.toString()) }
                val length = body.contentLength()
                if (length >= 0L) clean.removeHeader("Transfer-Encoding").header("Content-Length", length.toString())
                else clean.removeHeader("Content-Length").header("Transfer-Encoding", "chunked")
            }
            chain.proceed(clean.build())
        }
    }
}.build()
