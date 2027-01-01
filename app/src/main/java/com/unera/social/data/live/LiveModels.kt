package com.unera.social.data.live

import androidx.compose.runtime.Immutable

enum class LiveRole(val wireValue: String) {
    BROADCASTER("broadcaster"),
    MODERATOR("moderator"),
    VIEWER("viewer");

    companion object {
        fun fromString(value: String?): LiveRole = when (value?.trim()?.lowercase()) {
            "broadcaster", "host", "owner" -> BROADCASTER
            "moderator", "mod", "admin" -> MODERATOR
            else -> VIEWER
        }
    }
}

enum class LiveModAction(val wireValue: String) {
    KICK("kick"),
    BLOCK("block"),
    PROMOTE_MOD("promote_mod"),
    DEMOTE_MOD("demote_mod")
}

enum class LiveReactionType(
    val wireKey: String,
    val emoji: String,
    val label: String,
    val colorArgb: Long
) {
    LOVE("love", "❤️", "Love", 0xFFFF3040),
    LIKE("like", "👍", "Like", 0xFF1877F2),
    LAUGH("laugh", "😂", "Laugh", 0xFFF7B928),
    FIRE("fire", "🔥", "Fire", 0xFFFF6D00),
    CLAP("clap", "👏", "Clap", 0xFF2EC4B6);

    companion object {
        fun fromKey(key: String?): LiveReactionType =
            entries.firstOrNull { it.wireKey.equals(key?.trim(), ignoreCase = true) } ?: LOVE
    }
}

enum class LiveStreamStatus {
    IDLE,
    PREPARING,
    CONNECTING,
    LIVE,
    RECONNECTING,
    ENDED,
    BACKEND_UNAVAILABLE,
    ERROR
}

@Immutable
data class LiveStreamSession(
    val id: String,
    val title: String = "",
    val broadcasterId: Long,
    val broadcasterName: String,
    val broadcasterHandle: String = "",
    val broadcasterAvatar: String? = null,
    val broadcasterVerified: Boolean = false,
    val isFollowingBroadcaster: Boolean = false,
    val role: LiveRole = LiveRole.VIEWER,
    val status: LiveStreamStatus = LiveStreamStatus.PREPARING,
    val viewerCount: Int = 0,
    val startedAtEpochMs: Long = 0L,
    val endedAtEpochMs: Long? = null,
    val playbackUrl: String? = null,
    val thumbnailUrl: String? = null,
    val r2RecordingEnabled: Boolean = true,
    val r2RecordingStatus: String? = null,
    val reactionCounts: Map<LiveReactionType, Long> = emptyMap(),
    val peakViewers: Int = 0,
    val likesCount: Long = 0L,
    val walletEnabled: Boolean = false,
    val walletDisabledReason: String = "Virtual gifts and wallets are not enabled on this server yet."
) {
    val totalReactions: Long
        get() = maxOf(likesCount, reactionCounts.values.sum())

    val isReplay: Boolean
        get() = status == LiveStreamStatus.ENDED
}

@Immutable
data class LiveComment(
    val id: String,
    val streamId: String,
    val userId: Long,
    val displayName: String,
    val handle: String = "",
    val avatarUrl: String? = null,
    val text: String,
    val isVerified: Boolean = false,
    val role: LiveRole = LiveRole.VIEWER,
    val createdAtMs: Long,
    val isPinned: Boolean = false,
    val isFollowNotice: Boolean = false
)

@Immutable
data class LiveSignalEvent(
    val id: Long,
    val streamId: String,
    val fromUserId: Long,
    val toUserId: Long,
    val type: String, // "join_request", "offer", "answer", "ice", "leave"
    val payloadJson: String,
    val createdAtMs: Long = 0L
)

@Immutable
data class LiveReactionEvent(
    val userId: Long,
    val emoji: String,
    val count: Int = 1
)

@Immutable
data class LiveFloatingHeart(
    val id: Long,
    val type: LiveReactionType,
    val sizeScale: Float,
    val horizontalDriftFraction: Float,
    val startOffsetFraction: Float,
    val durationMs: Long,
    val createdAtMs: Long
)

@Immutable
data class LiveBannerNotice(
    val id: Long,
    val title: String,
    val subtitle: String = "",
    val avatarUrl: String? = null,
    val isGift: Boolean = false,
    val createdAtMs: Long
)

@Immutable
data class LiveGiftItem(
    val id: String,
    val name: String,
    val emoji: String,
    val coinPrice: Int
)

@Immutable
data class LiveViewerMember(
    val userId: Long,
    val displayName: String,
    val handle: String = "",
    val avatarUrl: String? = null,
    val isVerified: Boolean = false,
    val role: LiveRole = LiveRole.VIEWER
)

@Immutable
data class LiveUiState(
    val isOpen: Boolean = false,
    val showSetupSheet: Boolean = false,
    val session: LiveStreamSession? = null,
    val status: LiveStreamStatus = LiveStreamStatus.IDLE,
    val elapsedSeconds: Long = 0L,
    val comments: List<LiveComment> = emptyList(),
    val overlayComments: List<LiveComment> = emptyList(),
    val floatingHearts: List<LiveFloatingHeart> = emptyList(),
    val reactionCounts: Map<LiveReactionType, Long> = emptyMap(),
    val viewers: List<LiveViewerMember> = emptyList(),
    val activeBanner: LiveBannerNotice? = null,
    val micEnabled: Boolean = true,
    val cameraEnabled: Boolean = true,
    val isFrontCamera: Boolean = true,
    val isSendingComment: Boolean = false,
    val isFollowRequestInFlight: Boolean = false,
    val isStreamConnectedViaWebRtc: Boolean = false,
    val hasFirstVideoFrame: Boolean = false,
    val backendNotice: String? = null,
    val errorMessage: String? = null,
    val kickedOrBlockedMessage: String? = null,
    val shareConfirmationVisible: Boolean = false,
    val showChatSheet: Boolean = false,
    val showGiftSheet: Boolean = false,
    val showModerationSheet: Boolean = false,
    val showTitleEditDialog: Boolean = false,
    val blockedUserIds: Set<Long> = emptySet(),
    val lastRecordingMessage: String? = null,
    // Discovery lists from GET /api/live/streams
    val activeStreams: List<LiveStreamSession> = emptyList(),
    val savedReplays: List<LiveStreamSession> = emptyList(),
    val isDiscoveryLoading: Boolean = false,
    val discoveryError: String? = null
)

/**
 * Disabled preview catalog for the gifting sheet UI.
 * Sending is strictly disabled whenever `session.walletEnabled == false`.
 */
object LiveGiftCatalog {
    val previewItems: List<LiveGiftItem> = listOf(
        LiveGiftItem("rose", "Rose", "🌹", 10),
        LiveGiftItem("sparkle", "Sparkle", "✨", 25),
        LiveGiftItem("applause", "Applause", "👏", 50),
        LiveGiftItem("fire", "Spotlight", "🔥", 100),
        LiveGiftItem("trophy", "Trophy", "🏆", 250),
        LiveGiftItem("crown", "Crown", "👑", 500)
    )
}
