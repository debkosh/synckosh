package com.debkosh.synckosh

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** TooLargeException is the server refusing a whole push as over its limits, which it sends along. */
public class TooLargeException(public val limits: Limits, public val reason: String) :
    SynckoshException("push: too large for the server: $reason")

/** ServerException is a call the server answered with an error status. */
public class ServerException(message: String, public val status: Int) : SynckoshException(message)

/** What a page may carry past its byte limit: the rest of the answer, and the one item a page always holds. */
private fun pageSlack(itemBytes: Int): Long = itemBytes.toLong() + (64 shl 10)

/**
 * Client speaks the protocol, version 1. Signing in is the host's business: it gives a bearer
 * token, or a `prepare` that adds whatever the server expects to each request, such as a cookie.
 * Its calls block, so make them off the main thread; a call that hears nothing for `timeoutMs`
 * fails with an IOException.
 */
public class Client(
    /** The server, like https://sync.example.com/ */
    public val url: String,
    /** Sent as "Authorization: Bearer <token>" when set. */
    public val token: String? = null,
    private val timeoutMs: Int = 30_000,
    private val prepare: ((HttpURLConnection) -> Unit)? = null,
) {
    /**
     * push sends items, as many as the server's limits allow. Each is stored unless the server
     * holds a newer version. A push over the server's limits throws a TooLargeException.
     */
    public fun push(items: List<Item>): Pushed {
        val body = Json.obj("items" to Json.Arr(items.map(::toWire))).write()
        val p = readPushed(call("POST", "v1/push", body, 0))
        if (p.results.size != items.size) throw SynckoshException("push: ${p.results.size} results for ${items.size} items")
        return p
    }

    /**
     * pull returns the items the server stored after the sequence number after that pass the
     * filter; `Filter()` is every item. The server stops the page at pageBytes of items, or its
     * own limit if lower, but always gives at least one; zero means the default.
     */
    public fun pull(filter: Filter, after: Long, pageBytes: Int = 0): Page {
        val limits = Limits(pageBytes = pageBytes).orDefaults()
        val q = StringBuilder("v1/pull?after=$after&bytes=${limits.pageBytes}")
        for (c in filter.collections) q.append("&collection=").append(URLEncoder.encode(c, "UTF-8"))
        for (d in filter.datatypes) q.append("&datatype=").append(URLEncoder.encode(d, "UTF-8"))
        return readPage(call("GET", q.toString(), null, limits.pageBytes + pageSlack(limits.itemBytes)))
    }

    /** Makes a call, reading at most `most` bytes of the answer, or all of it if most is 0. */
    private fun call(method: String, path: String, body: String?, most: Long): Json {
        val c = URL(url.trimEnd('/') + "/" + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.useCaches = false
            if (token != null && token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
            prepare?.invoke(c)
            if (body != null) {
                val b = utf8(body)
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(b.size)
                c.outputStream.use { it.write(b) }
            }
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else c.inputStream
            val bytes = stream?.use { read(it, most) } ?: ByteArray(0)
            val text = unutf8(bytes)
            if (status !in 200..299) {
                val e = runCatching { Json.parse(text) as? Json.Obj }.getOrNull()
                val msg = (e?.get("error") as? Json.Str)?.value ?: ""
                if (status == 413 && e?.get("limits") is Json.Obj) throw TooLargeException(readLimits(e["limits"]), msg)
                val line = "$status ${c.responseMessage ?: ""}".trim()
                throw ServerException("$method $path: $line${if (msg.isNotEmpty()) ": $msg" else ""}", status)
            }
            return Json.parse(text)
        } finally {
            c.disconnect()
        }
    }

    private fun read(s: InputStream, most: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 shl 10)
        var n = 0L
        while (true) {
            val r = s.read(buf)
            if (r < 0) return out.toByteArray()
            n += r
            if (most > 0 && n > most) throw IOException("the answer is over $most bytes")
            out.write(buf, 0, r)
        }
    }
}
