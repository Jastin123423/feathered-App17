package com.unera.social.data.calls

import com.unera.social.data.IncomingCall
import com.unera.social.service.IncomingCallCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * CallsApiService
 *
 * Full native implementation of the Feathered voice & video calling API:
 * - GET  /api/calls/ice-servers?mode=stun (Stage 1: $0 direct-first STUN)
 * - GET  /api/calls/ice-servers?mode=turn&call_id=&call_mode= (Stage 2: Cloudflare TURN fallback)
 * - POST /api/calls/create
 * - GET  /api/calls/incoming
 * - POST /api/calls/signal (enforces 64KB cap, retries transient/5xx only, never 403/404/409/413)
 * - GET  /api/calls/poll?call_id=&after=
 * - POST /api/calls/expire
 * - POST /api/calls/metrics (strictly non-PII path & byte totals)
 * - GET  /api/calls/metrics?days=7
 */
object CallsApiService {

    private const val BASE_URL = "https://featheredsocial.site"
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) Feathered/1.0"

    val defaultStunServers: List<IceServerEntry> = listOf(
        IceServerEntry(listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")),
        IceServerEntry(listOf("stun:stun2.l.google.com:19302", "stun:stun3.l.google.com:19302")),
        IceServerEntry(listOf("stun:stun.cloudflare.com:3478", "stun:stun.cloudflare.com:443")),
        IceServerEntry(listOf("stun:global.stun.twilio.com:3478"))
    )

    private val ALLOWED_SIGNAL_TYPES = setOf(
        "offer", "answer", "ice", "accept", "decline", "hangup", "ice_restart"
    )

    private suspend fun executeRequest(
        endpoint: String,
        method: String = "GET",
        body: String? = null,
        userId: Long? = null,
        token: String? = null,
        timeoutMs: Int = 8_000
    ): String = withContext(Dispatchers.IO) {
        val fullUrl = if (endpoint.startsWith("http")) endpoint else "$BASE_URL$endpoint"
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            if (!token.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (userId != null && userId > 0L) {
                setRequestProperty("x-user-id", userId.toString())
            }
            if (body != null) {
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                doOutput = true
            }
        }
        try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body)
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
            val responseText = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()

            if (code !in 200..299) {
                val msg = try {
                    val j = JSONObject(responseText)
                    j.optString("error", j.optString("message", "Call API Error ($code)"))
                } catch (_: Exception) {
                    "Call API Error ($code)"
                }
                throw CallApiException(code, msg)
            }
            responseText
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Stage 1: STUN-only ($0 cost, never triggers Cloudflare TURN).
     */
    suspend fun fetchStunIceServers(userId: Long? = null, token: String? = null): IceServersResponse {
        return try {
            val raw = executeRequest(
                endpoint = "/api/calls/ice-servers?mode=stun",
                method = "GET",
                userId = userId,
                token = token,
                timeoutMs = 5_000
            )
            parseIceServersResponse(raw)
        } catch (_: Exception) {
            IceServersResponse(
                ok = true,
                mode = "stun",
                iceServers = defaultStunServers,
                hasTurn = false,
                iceCandidatePoolSize = 2
            )
        }
    }

    /**
     * Stage 2: On-demand Cloudflare TURN credentials for an active call participant.
     */
    suspend fun fetchTurnIceServers(
        callId: String,
        callMode: String,
        userId: Long,
        token: String?
    ): IceServersResponse {
        val encCallId = URLEncoder.encode(callId, "UTF-8")
        val encMode = URLEncoder.encode(if (callMode.equals("video", ignoreCase = true)) "video" else "voice", "UTF-8")
        val raw = executeRequest(
            endpoint = "/api/calls/ice-servers?mode=turn&call_id=$encCallId&call_mode=$encMode",
            method = "GET",
            userId = userId,
            token = token,
            timeoutMs = 8_000
        )
        return parseIceServersResponse(raw)
    }

    private fun parseIceServersResponse(raw: String): IceServersResponse {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("iceServers") ?: JSONArray()
        val servers = mutableListOf<IceServerEntry>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val urlsList = mutableListOf<String>()
            val urlsAny = obj.opt("urls")
            when (urlsAny) {
                is JSONArray -> {
                    for (j in 0 until urlsAny.length()) {
                        val u = urlsAny.optString(j, "").trim()
                        if (u.isNotBlank() && !u.equals("null", ignoreCase = true)) {
                            urlsList.add(u)
                        }
                    }
                }
                is String -> {
                    if (urlsAny.isNotBlank() && !urlsAny.equals("null", ignoreCase = true)) {
                        urlsList.add(urlsAny.trim())
                    }
                }
            }
            if (urlsList.isEmpty()) continue
            val username = obj.optString("username", "").takeIf { it.isNotBlank() && !it.equals("null", true) }
            val credential = obj.optString("credential", "").takeIf { it.isNotBlank() && !it.equals("null", true) }
            servers.add(IceServerEntry(urlsList, username, credential))
        }

        val transports = root.optJSONObject("transports")
        val ttl = root.optLong("ttl", 0L)
        val expiresAtStr = root.optString("expires_at", "").takeIf { it.isNotBlank() && !it.equals("null", true) }
        val expiresAtMs = parseIsoTimestampMs(expiresAtStr)
            ?: if (ttl > 0L) System.currentTimeMillis() + ttl * 1000L else 0L

        val finalServers = if (servers.isNotEmpty()) servers else defaultStunServers
        return IceServersResponse(
            ok = root.optBoolean("ok", true),
            mode = root.optString("mode", "stun"),
            iceServers = finalServers,
            hasTurn = root.optBoolean("has_turn", finalServers.any { it.isTurn }),
            cached = root.optBoolean("cached", false),
            ttlSeconds = ttl,
            expiresAtMs = expiresAtMs,
            turnUnavailable = root.optBoolean("turn_unavailable", false),
            iceCandidatePoolSize = root.optInt("iceCandidatePoolSize", 2).coerceIn(0, 10),
            hasUdp = transports?.optBoolean("udp", false) ?: false,
            hasTcp = transports?.optBoolean("tcp", false) ?: false,
            hasTls = transports?.optBoolean("tls", false) ?: false
        )
    }

    private fun parseIsoTimestampMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in patterns) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val parsed = sdf.parse(raw)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {}
        }
        return null
    }

    /**
     * POST /api/calls/create
     */
    suspend fun createCall(
        calleeId: Long,
        callType: String,
        userId: Long,
        token: String?
    ): CreateCallResult? {
        if (calleeId <= 0L || userId <= 0L) return null
        return try {
            val normalizedType = if (callType.equals("video", ignoreCase = true)) "video" else "voice"
            val body = JSONObject().apply {
                put("callee_id", calleeId)
                put("call_type", normalizedType)
            }
            val raw = executeRequest(
                endpoint = "/api/calls/create",
                method = "POST",
                body = body.toString(),
                userId = userId,
                token = token,
                timeoutMs = 8_000
            )
            val root = JSONObject(raw)
            val nestedData = root.optJSONObject("data")
            val nestedCall = root.optJSONObject("call")
            val id = listOf(
                root.optString("call_id", ""),
                root.optString("id", ""),
                root.optString("callId", ""),
                nestedData?.optString("call_id", "").orEmpty(),
                nestedData?.optString("id", "").orEmpty(),
                nestedCall?.optString("call_id", "").orEmpty(),
                nestedCall?.optString("id", "").orEmpty()
            ).firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) } ?: return null

            CreateCallResult(
                callId = id,
                callType = root.optString("call_type", normalizedType).ifBlank { normalizedType },
                reused = root.optBoolean("reused", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * GET /api/calls/incoming
     */
    suspend fun pollIncomingCall(userId: Long, token: String?): IncomingCall? {
        if (userId <= 0L) return null
        return try {
            val raw = executeRequest(
                endpoint = "/api/calls/incoming",
                method = "GET",
                userId = userId,
                token = token,
                timeoutMs = 4_000
            )
            IncomingCallCoordinator.parseIncomingCallFromApi(raw)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * POST /api/calls/signal
     * Enforces 64KB cap, retries transient network/5xx errors up to `maxRetries` times,
     * and NEVER retries permanent 403/404/409/413 errors.
     */
    suspend fun sendSignal(
        callId: String,
        toUserId: Long,
        type: String,
        payload: JSONObject? = null,
        userId: Long,
        token: String?,
        maxRetries: Int = 2
    ): Result<Unit> {
        if (callId.isBlank() || userId <= 0L) {
            return Result.failure(CallApiException(400, "Invalid callId or userId"))
        }
        val normalizedType = type.trim().lowercase()
        if (normalizedType !in ALLOWED_SIGNAL_TYPES) {
            return Result.failure(CallApiException(400, "Unsupported signal type: $type"))
        }

        val payloadSerialized = payload?.toString()
        if (payloadSerialized != null && !CallSdpOptimizer.isPayloadWithinLimit(payloadSerialized)) {
            return Result.failure(CallApiException(413, "Signal payload exceeds 64 KB limit"))
        }

        val body = JSONObject().apply {
            put("call_id", callId)
            if (toUserId > 0L) put("to_user_id", toUserId)
            put("type", normalizedType)
            if (payload != null) put("payload", payload) else put("payload", JSONObject())
        }.toString()

        val totalAttempts = (1 + maxRetries.coerceIn(0, 2))
        var lastError: Throwable? = null

        for (attempt in 1..totalAttempts) {
            try {
                executeRequest(
                    endpoint = "/api/calls/signal",
                    method = "POST",
                    body = body,
                    userId = userId,
                    token = token,
                    timeoutMs = 6_000
                )
                return Result.success(Unit)
            } catch (e: CallApiException) {
                lastError = e
                if (e.isPermanent) {
                    return Result.failure(e)
                }
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < totalAttempts) {
                delay(220L * attempt)
            }
        }
        return Result.failure(lastError ?: CallApiException(0, "Signal delivery failed"))
    }

    /**
     * GET /api/calls/poll?call_id=<ID>&after=<CURSOR>
     */
    suspend fun pollCallSignals(
        callId: String,
        after: Long,
        userId: Long,
        token: String?
    ): CallPollResponse {
        if (callId.isBlank() || userId <= 0L) {
            return CallPollResponse(ok = false, events = emptyList(), cursor = after, callStatus = null)
        }
        val encCallId = URLEncoder.encode(callId, "UTF-8")
        val raw = executeRequest(
            endpoint = "/api/calls/poll?call_id=$encCallId&after=$after",
            method = "GET",
            userId = userId,
            token = token,
            timeoutMs = 5_000
        )
        val root = JSONObject(raw)
        val eventsArr = root.optJSONArray("events")
        val rootCursor = root.optLong("cursor", after)
        val events = mutableListOf<CallSignalEvent>()
        var maxId = after

        if (eventsArr != null) {
            for (i in 0 until eventsArr.length()) {
                val ev = eventsArr.optJSONObject(i) ?: continue
                val id = ev.optLong("id", ev.optLong("seq", 0L))
                if (id > maxId) maxId = id
                val evType = ev.optString("type", "")
                    .ifBlank { ev.optString("event", "") }
                    .ifBlank { ev.optString("action", "") }
                if (evType.isBlank() || evType.equals("null", ignoreCase = true)) continue

                val payloadObj = when (val rawPayload = ev.opt("payload")) {
                    is JSONObject -> rawPayload
                    is String -> try {
                        if (rawPayload.isNotBlank() && rawPayload != "null") JSONObject(rawPayload) else null
                    } catch (_: Exception) {
                        null
                    }
                    else -> null
                }

                events.add(
                    CallSignalEvent(
                        id = id,
                        callId = ev.optString("call_id", callId),
                        fromUserId = ev.optLong("from_user_id", 0L),
                        toUserId = ev.optLong("to_user_id", 0L),
                        type = evType,
                        payload = payloadObj,
                        createdAt = ev.optString("created_at", "")
                    )
                )
            }
        }

        val callObj = root.optJSONObject("call") ?: root.optJSONObject("data")
        val status = listOf(
            root.optString("call_status", ""),
            root.optString("status", ""),
            callObj?.optString("call_status", "").orEmpty(),
            callObj?.optString("status", "").orEmpty()
        ).firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }

        return CallPollResponse(
            ok = root.optBoolean("ok", true),
            events = events,
            cursor = maxOf(after, rootCursor, maxId),
            callStatus = status
        )
    }

    /**
     * POST /api/calls/expire (housekeeping for ringing calls >= 30s).
     */
    suspend fun expireStaleCalls(userId: Long, token: String?) {
        if (userId <= 0L) return
        try {
            executeRequest(
                endpoint = "/api/calls/expire",
                method = "POST",
                body = "{}",
                userId = userId,
                token = token,
                timeoutMs = 5_000
            )
        } catch (_: Exception) {
            // Best-effort housekeeping
        }
    }

    /**
     * POST /api/calls/metrics
     * Strictly sends path & byte totals only — never audio, video, SDP, IPs, or TURN credentials.
     */
    suspend fun reportCallMetrics(
        report: CallMetricsReport,
        userId: Long,
        token: String?
    ): Boolean {
        if (report.callId.isBlank() || userId <= 0L) return false
        return try {
            val body = JSONObject().apply {
                put("call_id", report.callId)
                put("event", report.event)
                put("call_mode", if (report.callMode.equals("video", true)) "video" else "voice")
                put("connection_type", report.connectionType)
                put("candidate_type", report.candidateType)
                put("protocol", report.protocol)
                put("turn_fallback_used", report.turnFallbackUsed)
                put("duration_sec", report.durationSec.coerceAtLeast(0L))
                put("bytes_sent", report.bytesSent.coerceAtLeast(0L))
                put("bytes_received", report.bytesReceived.coerceAtLeast(0L))
                put("relay_bytes_sent", report.relayBytesSent.coerceAtLeast(0L))
                put("relay_bytes_received", report.relayBytesReceived.coerceAtLeast(0L))
                put("ice_restarts", report.iceRestarts.coerceAtLeast(0))
            }
            executeRequest(
                endpoint = "/api/calls/metrics",
                method = "POST",
                body = body.toString(),
                userId = userId,
                token = token,
                timeoutMs = 6_000
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * GET /api/calls/metrics?days=7
     */
    suspend fun fetchCallMetricsSummary(
        days: Int = 7,
        userId: Long,
        token: String?
    ): CallMetricsSummary? {
        if (userId <= 0L) return null
        return try {
            val safeDays = days.coerceIn(1, 90)
            val raw = executeRequest(
                endpoint = "/api/calls/metrics?days=$safeDays",
                method = "GET",
                userId = userId,
                token = token,
                timeoutMs = 8_000
            )
            val root = JSONObject(raw)
            val target = root.optJSONObject("summary") ?: root
            CallMetricsSummary(
                directCalls = target.optInt("direct_calls", 0),
                relayCalls = target.optInt("relay_calls", 0),
                directPct = target.optDouble("direct_pct", 0.0),
                relayPct = target.optDouble("relay_pct", 0.0),
                turnCredentialRequests = target.optInt("turn_credential_requests", 0),
                turnCredentialReuses = target.optInt("turn_credential_reuses", 0),
                totalRelayBytes = target.optLong("total_relay_bytes", 0L),
                estimatedRelayMb = target.optDouble("estimated_relay_mb", 0.0),
                estimatedRelayGb = target.optDouble("estimated_relay_gb", 0.0)
            )
        } catch (_: Exception) {
            null
        }
    }
}
