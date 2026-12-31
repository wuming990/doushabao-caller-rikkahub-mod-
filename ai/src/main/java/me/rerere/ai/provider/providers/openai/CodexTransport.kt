package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener

/** Per request only: triggered after login selection, before any bytes go to the server. */
fun interface CodexTransport {
    fun open(
        scope: CoroutineScope, client: OkHttpClient, post: Request, body: JsonObject,
        listener: EventSourceListener, submitted: () -> Unit, segment: Any?, active: () -> Boolean,
    ): EventSource
}
