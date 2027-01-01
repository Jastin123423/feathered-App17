package com.unera.social.data.live

import java.util.Locale

data class ParsedLiveSdpPayload(
    val type: String,
    val sdp: String,
    val escalateTurn: Boolean
)

/**
 * Pure Kotlin helpers for Feathered live-streaming star-topology WebRTC signaling
 * and comment cursor state transitions.
 */
object LiveSignalParser {
    const val SIGNAL_JOIN_REQUEST = "join_request"
    const val SIGNAL_OFFER = "offer"
    const val SIGNAL_ANSWER = "answer"
    const val SIGNAL_ICE = "ice"
    const val SIGNAL_LEAVE = "leave"

    const val REASON_INITIAL = "initial"
    const val REASON_RETRY = "retry"
    const val REASON_TURN_RETRY = "turn_retry"

    fun normalizeJoinReason(raw: String?): String {
        val cleaned = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return cleaned.ifBlank { REASON_INITIAL }
    }

    fun shouldUseTurnForJoinReason(rawReason: String?): Boolean {
        return normalizeJoinReason(rawReason) == REASON_TURN_RETRY
    }

    fun buildLiveTurnCallId(streamId: String, viewerUserId: Long): String {
        return "live-${streamId.trim()}-$viewerUserId"
    }

    /**
     * Resolves both flat and wrapped WebRTC SDP payloads:
     * - Flat: `{ "type": "offer", "sdp": "v=0...", "escalate_turn": false }`
     * - Wrapped: `{ "sdp": { "type": "offer", "sdp": "v=0..." }, "escalate_turn": true }`
     */
    fun resolveSdpPayload(
        rawType: String?,
        flatSdp: String?,
        nestedType: String?,
        nestedSdp: String?,
        escalateTurn: Boolean,
        defaultType: String = SIGNAL_OFFER
    ): ParsedLiveSdpPayload? {
        val sdp = nestedSdp?.takeIf { it.isNotBlank() }
            ?: flatSdp?.takeIf { it.isNotBlank() }
            ?: return null
        val type = nestedType?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: rawType?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: defaultType.lowercase(Locale.US)
        return ParsedLiveSdpPayload(
            type = type,
            sdp = sdp,
            escalateTurn = escalateTurn
        )
    }

    fun advanceCommentCursor(currentCursor: Long, commentId: String?): Long {
        val parsed = commentId?.trim()?.toLongOrNull() ?: 0L
        return maxOf(currentCursor.coerceAtLeast(0L), parsed)
    }
}
