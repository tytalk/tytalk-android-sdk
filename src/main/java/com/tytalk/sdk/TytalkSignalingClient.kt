package com.tytalk.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Callable
import java.util.concurrent.Executors

data class HttpResponseData(val statusCode: Int, val body: String)

/** Minimal HTTP transport abstraction (defaults to JDK HttpURLConnection with zero third-party deps). */
interface TytalkHttpTransport {
    fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int
    ): HttpResponseData
}

class DefaultHttpTransport : TytalkHttpTransport {
    override fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int
    ): HttpResponseData {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        try {
            if (body != null) {
                conn.doOutput = true
                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            return HttpResponseData(code, text)
        } finally {
            conn.disconnect()
        }
    }
}

/** Zero-external-dependency HTTPS signaling client for tytalk-control APIs. */
class TytalkSignalingClient @JvmOverloads constructor(
    private val transport: TytalkHttpTransport = DefaultHttpTransport()
) {
    companion object {
        @JvmStatic
        fun extractOfferFingerprint(sdp: String): String {
            for (raw in sdp.split("\r\n", "\n")) {
                val line = raw.trim()
                if (!line.lowercase().startsWith("a=fingerprint:")) continue
                val parts = line.substring("a=fingerprint:".length).trim().split(Regex("\\s+"))
                if (parts.size == 2 && parts[0].equals("sha-256", ignoreCase = true)) {
                    return parts[1].replace(":", "").lowercase()
                }
            }
            return ""
        }
    }

    /** Measure parallel HTTPS RTT to global `/api/v1/region/ping` endpoints and return the lowest-RTT region. */
    @JvmOverloads
    fun probeBestRegion(endpoints: Map<String, String>, timeoutMs: Int = 1500): RegionProbeResult {
        if (endpoints.isEmpty()) return RegionProbeResult("", null, emptyList())
        val pool = Executors.newFixedThreadPool(endpoints.size.coerceAtMost(8))
        try {
            val futures = endpoints.entries.map { (code, rawUrl) ->
                val base = rawUrl.trimEnd('/')
                pool.submit(Callable {
                    val t0 = System.nanoTime()
                    try {
                        val resp = transport.request(
                            method = "GET",
                            url = "$base/api/v1/region/ping",
                            headers = mapOf("Cache-Control" to "no-store"),
                            body = null,
                            timeoutMs = timeoutMs.coerceAtLeast(200)
                        )
                        val rttMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(0)
                        if (resp.statusCode !in 200..299) {
                            RegionProbeItem(code, base, false, null, "HTTP ${resp.statusCode}")
                        } else {
                            val obj = runCatching { JSONObject(resp.body) }.getOrNull()
                            val detected = obj?.optString("region", "").orEmpty().ifEmpty { code }
                            RegionProbeItem(detected, base, true, rttMs, null)
                        }
                    } catch (e: Exception) {
                        RegionProbeItem(code, base, false, null, e.message ?: "failed")
                    }
                })
            }
            val items = futures.map { it.get() }
            val okSorted = items.filter { it.ok && it.rttMs != null }.sortedBy { it.rttMs }
            val failed = items.filter { !it.ok }
            val best = okSorted.firstOrNull()
            return RegionProbeResult(best?.region ?: "", best?.rttMs, okSorted + failed)
        } finally {
            pool.shutdownNow()
        }
    }

    fun negotiateListen(
        baseUrl: String,
        roomToken: String,
        offerSdp: String,
        preferredRegion: String?
    ): ListenResponse {
        val body = JSONObject().put("offer_sdp", offerSdp)
        if (!preferredRegion.isNullOrBlank()) body.put("preferred_region", preferredRegion)
        val obj = postJson(baseUrl, "/api/v1/media/listen", roomToken, body)
        return ListenResponse(
            sessionId = obj.optString("session_id"),
            nodeId = obj.optString("node_id"),
            nodeRegion = obj.optString("node_region"),
            homeRegion = obj.optString("home_region"),
            answerSdp = obj.optString("answer_sdp"),
            slotCount = obj.optInt("slot_count", 8),
            roomEpoch = obj.optLong("room_epoch", 1L),
            expiresAt = obj.optLong("expires_at", 0L),
            grants = parseGrants(obj.optJSONArray("grants")),
            iceServers = parseIceServers(obj.optJSONArray("ice_servers"))
        )
    }

    fun negotiatePublish(
        baseUrl: String,
        roomToken: String,
        offerSdp: String,
        sourceKind: String = "mic",
        force: Boolean = false,
        preferredRegion: String?
    ): PublishResponse {
        val body = JSONObject()
            .put("offer_sdp", offerSdp)
            .put("source_kind", sourceKind)
        if (force) body.put("force", true)
        if (!preferredRegion.isNullOrBlank()) body.put("preferred_region", preferredRegion)
        val obj = postJson(baseUrl, "/api/v1/media/publish", roomToken, body)
        val defaultBps = if (sourceKind == "music") 96_000 else 32_000
        return PublishResponse(
            sessionId = obj.optString("session_id"),
            nodeId = obj.optString("node_id"),
            nodeRegion = obj.optString("node_region"),
            homeRegion = obj.optString("home_region"),
            slot = obj.optInt("slot", -1),
            slotEpoch = obj.optLong("slot_epoch", 0L),
            bitrateBps = obj.optInt("bitrate_bps", defaultBps).let { if (it > 0) it else defaultBps },
            answerSdp = obj.optString("answer_sdp"),
            roomEpoch = obj.optLong("room_epoch", 1L),
            expiresAt = obj.optLong("expires_at", 0L),
            grants = parseGrants(obj.optJSONArray("grants")),
            iceServers = parseIceServers(obj.optJSONArray("ice_servers"))
        )
    }

    fun unpublish(baseUrl: String, roomToken: String, sourceKind: String = "mic") {
        postJson(baseUrl, "/api/v1/media/unpublish", roomToken, JSONObject().put("source_kind", sourceKind))
    }

    fun sendChat(baseUrl: String, roomToken: String, text: String): ChatMessage {
        val obj = postJson(baseUrl, "/api/v1/media/chat", roomToken, JSONObject().put("text", text))
        val m = obj.getJSONObject("message")
        return ChatMessage(
            id = m.optString("id"),
            roomId = m.optString("room_id", ""),
            uid = m.optString("uid"),
            role = m.optString("role", ""),
            text = m.optString("text"),
            sentAt = m.optLong("sent_at", 0L)
        )
    }

    fun setHandRaised(baseUrl: String, roomToken: String, raised: Boolean): List<HandRaise> {
        val obj = postJson(baseUrl, "/api/v1/media/hand", roomToken, JSONObject().put("raised", raised))
        return parseHands(obj.optJSONArray("hands"))
    }

    private fun postJson(baseUrl: String, path: String, token: String, body: JSONObject): JSONObject {
        val url = baseUrl.trimEnd('/') + path
        val resp = transport.request(
            method = "POST",
            url = url,
            headers = mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token"
            ),
            body = body.toString(),
            timeoutMs = 10_000
        )
        val obj = runCatching { JSONObject(resp.body) }.getOrElse { JSONObject() }
        if (resp.statusCode !in 200..299) {
            throw TytalkException(resp.statusCode, obj.optString("error", "HTTP ${resp.statusCode}"))
        }
        return obj
    }

    internal fun parseGrants(arr: JSONArray?): List<SlotGrant> {
        if (arr == null) return emptyList()
        val out = ArrayList<SlotGrant>(arr.length())
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            out.add(
                SlotGrant(
                    slot = g.optInt("slot", 0),
                    uid = g.optString("uid"),
                    sourceKind = g.optString("source_kind", "mic"),
                    epoch = g.optLong("epoch", 1L),
                    expiresAt = g.optLong("expires_at", 0L)
                )
            )
        }
        return out
    }

    internal fun parseHands(arr: JSONArray?): List<HandRaise> {
        if (arr == null) return emptyList()
        val out = ArrayList<HandRaise>(arr.length())
        for (i in 0 until arr.length()) {
            val h = arr.optJSONObject(i) ?: continue
            out.add(HandRaise(uid = h.optString("uid"), raisedAt = h.optLong("raised_at", 0L)))
        }
        return out
    }

    private fun parseIceServers(arr: JSONArray?): List<IceServer> {
        if (arr == null) return emptyList()
        val out = ArrayList<IceServer>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val urlsArr = s.optJSONArray("urls") ?: continue
            val urls = ArrayList<String>(urlsArr.length())
            for (j in 0 until urlsArr.length()) {
                val u = urlsArr.optString(j)
                if (u.isNotEmpty()) urls.add(u)
            }
            if (urls.isNotEmpty()) {
                out.add(
                    IceServer(
                        urls = urls,
                        username = s.optString("username", "").ifEmpty { null },
                        credential = s.optString("credential", "").ifEmpty { null }
                    )
                )
            }
        }
        return out
    }
}
