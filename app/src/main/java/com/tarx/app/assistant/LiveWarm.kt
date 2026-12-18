package com.tarx.app.assistant

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Keeps one TCP+TLS connection to the Gemini Live host ready, so opening the voice socket skips the handshake
 * (usually 100-300 ms, more on mobile data). [LiveSession] builds its client on [pool], so the warm connection is reused.
 * OkHttp upgrades WebSockets over HTTP/1.1 only, so the warm-up call must be HTTP/1.1 too, or the pool could not hand it over.
 */
object LiveWarm {
    val pool = ConnectionPool(2, 5, TimeUnit.MINUTES)

    private val client = OkHttpClient.Builder()
        .connectionPool(pool)
        .protocols(listOf(Protocol.HTTP_1_1))
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    /** Blocking: call from a background thread. Never throws; a failed warm-up only means the next connect pays the handshake. */
    fun warm() {
        runCatching { client.newCall(Request.Builder().url("https://generativelanguage.googleapis.com/").head().build()).execute().close() }
    }
}
