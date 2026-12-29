package com.raad.mangatranslator.engine

import android.util.Log
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Per-generation monotonic timings. Never log URLs, request/response bodies, keys or page fingerprints. */
class PageTrace(val generation: Long, val eventNanos: Long = System.nanoTime()) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PageTrace> {
        private val nextId = AtomicInteger()
    }
    val id = nextId.incrementAndGet()
    private var drawn = false
    private val calls = AtomicInteger()
    internal val requestCount get() = calls.get()
    private val prefix = "gen=$generation"
    fun record(stage: String, start: Long, fields: String = "") {
        val now = System.nanoTime()
        val us = ((now - start) / 1_000).coerceAtLeast(0)
        Log.i("MangaPopPerf", "$prefix stage=$stage elapsed_ms=${us / 1000} us=$us page=$id at_ns=$now $fields")
    }

    fun draw(complete: Boolean, count: Int) {
        if (!drawn) {
            record("draw_first", eventNanos, "count=$count")
            drawn = true
        }
        if (complete) record("draw_complete", eventNanos, "count=$count calls=${calls.get()}")
    }

    fun request(builder: Request.Builder, provider: String): Request =
        builder.tag(HttpTrace::class.java, HttpTrace(this, calls.incrementAndGet(), provider)).build()
}

internal class HttpTrace(
    val trace: PageTrace, index: Int, provider: String
) : EventListener() {
    private val fields = "call=$index provider=$provider"
    private val start = System.nanoTime()
    private var dns = 0L
    private var connect = 0L
    private var sent = start
    val uploaded = kotlinx.coroutines.CompletableDeferred<Long>()
    private var upload = 0L
    var requestBytes = 0L
        private set
    var headerWaitMs = 0L
        private set
    private var responseBytes = 0L
    private var status = 0
    override fun dnsStart(call: Call, domainName: String) { dns = System.nanoTime() }
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        trace.record("dns", dns, fields)
    }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connect = System.nanoTime()
    }
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        trace.record("connect", connect, fields)
    }
    override fun requestHeadersEnd(call: Call, request: Request) {
        sent = System.nanoTime()
        if (request.body == null) requestBytes = request.url.toString().length.toLong()
    }
    override fun requestBodyStart(call: Call) { upload = System.nanoTime() }
    override fun requestBodyEnd(call: Call, byteCount: Long) {
        requestBytes = byteCount
        sent = System.nanoTime()
        uploaded.complete(byteCount)
        if (upload != 0L) trace.record("upload", upload, "$fields bytes=$byteCount")
    }
    override fun responseHeadersEnd(call: Call, response: Response) {
        status = response.code
        headerWaitMs = ((System.nanoTime() - sent) / 1_000_000L).coerceAtLeast(1L)
        trace.record("wait_headers", sent, "$fields code=$status")
    }
    override fun responseBodyEnd(call: Call, byteCount: Long) { responseBytes = byteCount }
    private fun finish(failed: Int) = trace.record(
        "network", start, "$fields code=$status sent=$requestBytes received=$responseBytes failed=$failed"
    )
    override fun callFailed(call: Call, ioe: java.io.IOException) = finish(1)
    override fun callEnd(call: Call) = finish(0)
}

internal fun Request.measured(trace: PageTrace?, provider: String): Request =
    trace?.request(newBuilder(), provider) ?: this

internal fun okhttp3.OkHttpClient.instrumented(): okhttp3.OkHttpClient =
    newBuilder().eventListenerFactory { it.request().tag(HttpTrace::class.java) ?: EventListener.NONE }.build()
