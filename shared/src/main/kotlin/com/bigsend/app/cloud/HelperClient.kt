package com.bigsend.app.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The helper server refused or failed. [message] is already plain language (it is shown to the person as is). */
class HelperException(val status: Int, message: String) : IOException(message) {
    /** Worth trying again later without losing progress (busy, rate-limited, or a network problem). */
    val retryable get() = status == 0 || status == 429 || status == 503 || status >= 500
}

data class CreatedFile(val id: String, val expiresAtMs: Long, val expiresInHours: Int)
data class FileMeta(val id: String, val size: Long, val parts: Int, val complete: Boolean, val have: Set<Int>, val expiresAtMs: Long)
data class Usage(val storedBytes: Long, val limitBytes: Long, val files: Int, val expiresHours: Int, val relayBytesToday: Long, val relayLimitBytes: Long, val resetsInHours: Int)
data class TurnCredentials(val urls: List<String>, val username: String, val credential: String, val ttlSeconds: Long)
data class SignalMessage(val n: Int, val from: String, val body: String)

/**
 * Talks to the small helper service (introductions, temporary encrypted storage, relay credentials). The service never
 * gets keys or plain data. [deviceToken] is a random per-install string, not an account: it only lets the server count
 * that install's quota. Blocking HTTP, run on the IO dispatcher.
 */
class HelperClient(
    baseUrl: String, private val deviceToken: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
) {
    private val base = baseUrl.trimEnd('/')
    init { require(deviceToken.length in 16..128) { "device token must be 16..128 characters" } }

    private class Reply(val status: Int, val bytes: ByteArray) { val text get() = String(bytes, Charsets.UTF_8) }

    private suspend fun call(
        method: String, path: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap(), timeout: Duration = Duration.ofSeconds(30),
    ): Reply = withContext(Dispatchers.IO) {
        val b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout).header("x-device", deviceToken)
        headers.forEach { (k, v) -> b.header(k, v) }
        if (body != null) b.header("content-type", "application/octet-stream")
        b.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body))
        val r = try { http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray()) }
        catch (e: IOException) { throw HelperException(0, "Couldn't reach the BigSend helper. Check your internet connection and try again; your progress is kept.") }
        catch (e: InterruptedException) { throw e }
        Reply(r.statusCode(), r.body())
    }

    private fun check(r: Reply): Reply {
        if (r.status in 200..299) return r
        val msg = runCatching { MiniJson.obj(r.text)["error"] as? String }.getOrNull()
        throw HelperException(r.status, msg ?: if (r.status >= 500) "The BigSend helper had a problem. Try again in a minute." else "The helper refused this request.")
    }

    private suspend fun json(method: String, path: String, body: Map<String, Any?>? = null, timeout: Duration = Duration.ofSeconds(30)): Map<String, Any?> {
        val r = check(call(method, path, body?.let { MiniJson.str(it).toByteArray() }, timeout = timeout))
        return if (r.bytes.isEmpty()) emptyMap() else runCatching { MiniJson.obj(r.text) }.getOrElse { throw HelperException(502, "The helper sent something unexpected.") }
    }

    private fun long(m: Map<String, Any?>, k: String) = (m[k] as? Number)?.toLong() ?: throw HelperException(502, "The helper sent something unexpected.")
    private fun str(m: Map<String, Any?>, k: String) = m[k] as? String ?: throw HelperException(502, "The helper sent something unexpected.")

    // ---------- store and forward ----------
    suspend fun createFile(size: Long, parts: Int): CreatedFile {
        val m = json("POST", "/v1/files", mapOf("size" to size, "parts" to parts))
        return CreatedFile(str(m, "id"), long(m, "expiresAt"), long(m, "expiresInHours").toInt())
    }

    suspend fun meta(id: String): FileMeta {
        val m = json("GET", "/v1/files/$id")
        val have = (m["have"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }?.toSet() ?: throw HelperException(502, "The helper sent something unexpected.")
        return FileMeta(str(m, "id"), long(m, "size"), long(m, "parts").toInt(), m["complete"] == true, have, long(m, "expiresAt"))
    }

    suspend fun putPart(id: String, n: Int, bytes: ByteArray, sha256Hex: String) {
        check(call("PUT", "/v1/files/$id/parts/$n", bytes, mapOf("x-part-sha256" to sha256Hex), Duration.ofMinutes(5)))
    }

    suspend fun getPart(id: String, n: Int): ByteArray = check(call("GET", "/v1/files/$id/parts/$n", timeout = Duration.ofMinutes(5))).bytes

    suspend fun complete(id: String) { json("POST", "/v1/files/$id/complete") }
    suspend fun remove(id: String) { json("DELETE", "/v1/files/$id") }
    suspend fun report(id: String) { json("POST", "/v1/files/$id/report") }

    suspend fun usage(): Usage {
        val m = json("GET", "/v1/usage")
        fun l(k: String) = (m[k] as? Number)?.toLong() ?: 0L
        return Usage(l("storedBytes"), l("limitBytes"), l("files").toInt(), l("expiresHours").toInt(), l("relayBytesToday"), l("relayLimitBytes"), l("resetsInHours").toInt())
    }

    // ---------- relay ----------
    suspend fun turnCredentials(): TurnCredentials {
        val m = json("POST", "/v1/turn")
        val urls = (m["urls"] as? List<*>)?.filterIsInstance<String>() ?: throw HelperException(502, "The helper sent something unexpected.")
        return TurnCredentials(urls, str(m, "username"), str(m, "credential"), long(m, "ttl"))
    }

    /** Tells the helper how many bytes went through the relay, for the visible daily counter. Returns the new usage. */
    suspend fun reportRelayBytes(n: Long): Usage {
        json("POST", "/v1/relay-usage", mapOf("bytes" to n)); return usage()
    }

    // ---------- introductions (signalling) ----------
    suspend fun createSession(rid: String): String = str(json("POST", "/v1/sessions", mapOf("rid" to rid)), "sid")

    suspend fun findSessions(rid: String): List<String> {
        val m = json("GET", "/v1/sessions?rid=" + URLEncoder.encode(rid, "UTF-8"))
        return (m["sids"] as? List<*>)?.filterIsInstance<String>() ?: emptyList()
    }

    suspend fun post(sid: String, from: String, body: String) { json("POST", "/v1/sessions/$sid/msgs", mapOf("from" to from, "body" to body)) }

    /** Messages for [forWho] after index [after]; waits up to [waitSeconds] (the server caps this at 25). */
    suspend fun poll(sid: String, forWho: String, after: Int, waitSeconds: Int = 20): List<SignalMessage> {
        val m = json("GET", "/v1/sessions/$sid/msgs?for=$forWho&after=$after&wait=$waitSeconds", timeout = Duration.ofSeconds(waitSeconds + 15L))
        return (m["msgs"] as? List<*>)?.mapNotNull { x ->
            (x as? Map<*, *>)?.let { SignalMessage((it["n"] as? Number)?.toInt() ?: return@mapNotNull null, it["from"] as? String ?: return@mapNotNull null, it["body"] as? String ?: return@mapNotNull null) }
        } ?: emptyList()
    }

    suspend fun closeSession(sid: String) { json("DELETE", "/v1/sessions/$sid") }
}
