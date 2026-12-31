package com.unera.social.data.calls

import org.json.JSONObject

/**
 * Structured API exception preserving HTTP status codes so signaling retries
 * NEVER retry permanent errors (401, 403, 404, 409, 413).
 */
class CallApiException(
    val statusCode: Int,
    override val message: String
) : RuntimeException(message) {
    val isPermanent: Boolean
        get() = statusCode in setOf(400, 401, 403, 404, 409, 413)

    val isRetryable: Boolean
        get() = statusCode == 0 || statusCode == 408 || statusCode == 429 || statusCode in 500..599
}

data class IceServerEntry(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null
) {
    val isTurn: Boolean
        get() = urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
}

data class IceServersResponse(
    val ok: Boolean,
    val mode: String, // "stun" | "turn"
    val iceServers: List<IceServerEntry>,
    val hasTurn: Boolean,
    val cached: Boolean = false,
    val ttlSeconds: Long = 0L,
    val expiresAtMs: Long = 0L,
    val turnUnavailable: Boolean = false,
    val iceCandidatePoolSize: Int = 2,
    val hasUdp: Boolean = false,
    val hasTcp: Boolean = false,
    val hasTls: Boolean = false
)

data class CreateCallResult(
    val callId: String,
    val callType: String,
    val reused: Boolean = false
)

data class CallSignalEvent(
    val id: Long,
    val callId: String,
    val fromUserId: Long,
    val toUserId: Long,
    val type: String,
    val payload: JSONObject?,
    val createdAt: String = ""
)

data class CallPollResponse(
    val ok: Boolean,
    val events: List<CallSignalEvent>,
    val cursor: Long,
    val callStatus: String? = null
)

enum class CallConnectionType(val wireValue: String, val displayLabel: String) {
    CONNECTING("connecting", "Connecting…"),
    DIRECT("direct", "Direct"),
    RELAY("relay", "Relay"),
    RECONNECTING("reconnecting", "Reconnecting…");

    companion object {
        fun fromCandidateType(candidateType: String?): CallConnectionType = when (candidateType?.lowercase()) {
            "relay" -> RELAY
            "host", "srflx", "prflx" -> DIRECT
            else -> CONNECTING
        }
    }
}

data class CallMetricsReport(
    val callId: String,
    val event: String, // connected | path_changed | turn_requested | turn_reused | ended
    val callMode: String, // voice | video
    val connectionType: String = "unknown", // direct | relay | unknown
    val candidateType: String = "",
    val protocol: String = "",
    val turnFallbackUsed: Boolean = false,
    val durationSec: Long = 0L,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val relayBytesSent: Long = 0L,
    val relayBytesReceived: Long = 0L,
    val iceRestarts: Int = 0
)

data class CallMetricsSummary(
    val directCalls: Int = 0,
    val relayCalls: Int = 0,
    val directPct: Double = 0.0,
    val relayPct: Double = 0.0,
    val turnCredentialRequests: Int = 0,
    val turnCredentialReuses: Int = 0,
    val totalRelayBytes: Long = 0L,
    val estimatedRelayMb: Double = 0.0,
    val estimatedRelayGb: Double = 0.0
)

data class CallRtcTelemetry(
    val connectionType: CallConnectionType = CallConnectionType.CONNECTING,
    val candidateType: String = "",
    val protocol: String = "",
    val turnFallbackUsed: Boolean = false,
    val videoTier: CallVideoTier = CallVideoTier.MODERATE,
    val qualityMode: CallQualityMode = CallQualityMode.AUTO,
    val isVideoPausedForAudio: Boolean = false,
    val rttMs: Double = 0.0,
    val packetLossPct: Double = 0.0,
    val jitterMs: Double = 0.0,
    val availableBitrateKbps: Int = 0,
    val iceRestarts: Int = 0,
    val reconnectingMessage: String? = null
) {
    val qualityBadgeLabel: String
        get() = when {
            reconnectingMessage != null -> reconnectingMessage
            isVideoPausedForAudio -> "Weak signal • Audio priority"
            connectionType == CallConnectionType.DIRECT && videoTier == CallVideoTier.EXCELLENT -> "Direct HD"
            connectionType == CallConnectionType.DIRECT -> "Direct"
            connectionType == CallConnectionType.RELAY -> "Relay"
            else -> "Connecting…"
        }
}
