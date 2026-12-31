package com.unera.social.data.live

import java.util.Locale
import kotlin.math.abs

/**
 * Pure Kotlin controller encapsulating high-frequency live-stream state transitions:
 * - Bounded comment history & auto-expiring floating overlay comments
 * - Deduplication of polled/replayed comments and event IDs
 * - Capped floating heart particle pool (prevents frame drops during tap storms)
 * - Throttled reaction batching for weak-network friendliness
 * - Viewer count & duration formatters
 *
 * Strictly zero fake viewer counts and zero locally fabricated comments.
 */
class LiveStreamController(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val MAX_CHAT_COMMENTS = 250
        const val MAX_OVERLAY_COMMENTS = 5
        const val OVERLAY_COMMENT_TTL_MS = 10_000L
        const val MAX_FLOATING_HEARTS = 24
        const val HEART_MIN_DURATION_MS = 2_400L
        const val HEART_MAX_DURATION_MS = 3_600L
        const val BANNER_TTL_MS = 3_800L
        const val REACTION_BATCH_WINDOW_MS = 750L
    }

    private val seenCommentIds = LinkedHashSet<String>()
    private val seenEventIds = LinkedHashSet<String>()
    private val pendingReactions = mutableMapOf<LiveReactionType, Long>()
    private var nextHeartId: Long = 1L
    private var nextBannerId: Long = 1L
    private var lastReactionFlushMs: Long = 0L

    fun reset() {
        seenCommentIds.clear()
        seenEventIds.clear()
        pendingReactions.clear()
        nextHeartId = 1L
        nextBannerId = 1L
        lastReactionFlushMs = 0L
    }

    /**
     * Marks a server event ID as processed. Returns true if it is new.
     */
    fun markEventSeen(eventId: String): Boolean {
        if (eventId.isBlank()) return true
        if (!seenEventIds.add(eventId)) return false
        while (seenEventIds.size > 1_000) {
            val first = seenEventIds.firstOrNull() ?: break
            seenEventIds.remove(first)
        }
        return true
    }

    /**
     * Merges incoming real comments, deduplicating by ID and keeping bounded chat & overlay lists.
     */
    fun mergeComments(
        currentChat: List<LiveComment>,
        currentOverlay: List<LiveComment>,
        incoming: List<LiveComment>,
        blockedUserIds: Set<Long> = emptySet(),
        nowMs: Long = clockMs()
    ): Pair<List<LiveComment>, List<LiveComment>> {
        if (incoming.isEmpty()) {
            return currentChat to pruneOverlayComments(currentOverlay, nowMs, blockedUserIds)
        }

        val accepted = incoming.filter { comment ->
            comment.userId !in blockedUserIds &&
                comment.text.isNotBlank() &&
                seenCommentIds.add(comment.id)
        }
        while (seenCommentIds.size > MAX_CHAT_COMMENTS * 2) {
            val first = seenCommentIds.firstOrNull() ?: break
            seenCommentIds.remove(first)
        }

        if (accepted.isEmpty()) {
            return currentChat to pruneOverlayComments(currentOverlay, nowMs, blockedUserIds)
        }

        val updatedChat = (currentChat + accepted)
            .sortedBy { it.createdAtMs }
            .takeLast(MAX_CHAT_COMMENTS)

        val overlayBase = pruneOverlayComments(currentOverlay, nowMs, blockedUserIds)
        val stampedIncoming = accepted.map { it.copy(createdAtMs = maxOf(it.createdAtMs, nowMs)) }
        val updatedOverlay = (overlayBase + stampedIncoming)
            .takeLast(MAX_OVERLAY_COMMENTS)

        return updatedChat to updatedOverlay
    }

    fun pruneOverlayComments(
        currentOverlay: List<LiveComment>,
        nowMs: Long = clockMs(),
        blockedUserIds: Set<Long> = emptySet()
    ): List<LiveComment> {
        return currentOverlay
            .filter { comment ->
                comment.userId !in blockedUserIds &&
                    (nowMs - comment.createdAtMs) < OVERLAY_COMMENT_TTL_MS
            }
            .takeLast(MAX_OVERLAY_COMMENTS)
    }

    fun removeCommentById(
        currentChat: List<LiveComment>,
        currentOverlay: List<LiveComment>,
        commentId: String
    ): Pair<List<LiveComment>, List<LiveComment>> {
        return currentChat.filterNot { it.id == commentId } to
            currentOverlay.filterNot { it.id == commentId }
    }

    fun removeCommentsByUser(
        currentChat: List<LiveComment>,
        currentOverlay: List<LiveComment>,
        userId: Long
    ): Pair<List<LiveComment>, List<LiveComment>> {
        return currentChat.filterNot { it.userId == userId } to
            currentOverlay.filterNot { it.userId == userId }
    }

    /**
     * Enqueues a local tap reaction for throttled backend flushing and spawns a capped visual heart.
     */
    fun recordLocalReaction(
        type: LiveReactionType,
        currentCounts: Map<LiveReactionType, Long>,
        currentHearts: List<LiveFloatingHeart>,
        nowMs: Long = clockMs()
    ): Pair<Map<LiveReactionType, Long>, List<LiveFloatingHeart>> {
        pendingReactions[type] = (pendingReactions[type] ?: 0L) + 1L
        val updatedCounts = currentCounts.toMutableMap().apply {
            this[type] = (this[type] ?: 0L) + 1L
        }
        val updatedHearts = spawnFloatingHeart(type, currentHearts, nowMs)
        return updatedCounts to updatedHearts
    }

    /**
     * Applies remote reaction deltas received from the backend.
     * Spawns at most a few visual hearts per batch to stay lightweight on weak devices.
     */
    fun applyRemoteReactionCounts(
        serverCounts: Map<LiveReactionType, Long>,
        currentCounts: Map<LiveReactionType, Long>,
        currentHearts: List<LiveFloatingHeart>,
        nowMs: Long = clockMs()
    ): Pair<Map<LiveReactionType, Long>, List<LiveFloatingHeart>> {
        var hearts = pruneExpiredHearts(currentHearts, nowMs)
        val merged = currentCounts.toMutableMap()
        serverCounts.forEach { (type, serverTotal) ->
            val prev = merged[type] ?: 0L
            if (serverTotal > prev) {
                val delta = (serverTotal - prev).coerceAtMost(3L).toInt()
                merged[type] = serverTotal
                repeat(delta) {
                    hearts = spawnFloatingHeart(type, hearts, nowMs)
                }
            }
        }
        return merged to hearts
    }

    fun shouldFlushReactionBatch(nowMs: Long = clockMs()): Boolean {
        return pendingReactions.isNotEmpty() && (nowMs - lastReactionFlushMs) >= REACTION_BATCH_WINDOW_MS
    }

    fun drainPendingReactionBatch(nowMs: Long = clockMs()): Map<LiveReactionType, Long> {
        if (pendingReactions.isEmpty()) return emptyMap()
        val copy = pendingReactions.toMap()
        pendingReactions.clear()
        lastReactionFlushMs = nowMs
        return copy
    }

    fun restoreFailedReactionBatch(batch: Map<LiveReactionType, Long>) {
        batch.forEach { (type, count) ->
            pendingReactions[type] = (pendingReactions[type] ?: 0L) + count
        }
    }

    fun spawnFloatingHeart(
        type: LiveReactionType,
        currentHearts: List<LiveFloatingHeart>,
        nowMs: Long = clockMs()
    ): List<LiveFloatingHeart> {
        val id = nextHeartId++
        val active = pruneExpiredHearts(currentHearts, nowMs)
        // Deterministic pseudo-variation based on monotonically increasing id (no extra RNG alloc)
        val seed = abs((id * 2654435761L) xor (nowMs and 0xFFFFL))
        val sizeScale = 0.78f + ((seed % 45L).toFloat() / 100f) // 0.78..1.22
        val driftFraction = (((seed / 7L) % 100L).toFloat() / 100f) * 2f - 1f // -1.0..1.0
        val startOffset = (((seed / 19L) % 60L).toFloat() / 100f) - 0.30f // -0.30..0.30
        val duration = HEART_MIN_DURATION_MS + ((seed / 31L) % (HEART_MAX_DURATION_MS - HEART_MIN_DURATION_MS))

        val heart = LiveFloatingHeart(
            id = id,
            type = type,
            sizeScale = sizeScale,
            horizontalDriftFraction = driftFraction,
            startOffsetFraction = startOffset,
            durationMs = duration,
            createdAtMs = nowMs
        )
        return (active + heart).takeLast(MAX_FLOATING_HEARTS)
    }

    fun pruneExpiredHearts(
        hearts: List<LiveFloatingHeart>,
        nowMs: Long = clockMs()
    ): List<LiveFloatingHeart> {
        return hearts.filter { heart ->
            (nowMs - heart.createdAtMs) < heart.durationMs
        }
    }

    fun createBanner(
        title: String,
        subtitle: String = "",
        avatarUrl: String? = null,
        isGift: Boolean = false,
        nowMs: Long = clockMs()
    ): LiveBannerNotice {
        return LiveBannerNotice(
            id = nextBannerId++,
            title = title,
            subtitle = subtitle,
            avatarUrl = avatarUrl,
            isGift = isGift,
            createdAtMs = nowMs
        )
    }

    fun pruneExpiredBanner(
        banner: LiveBannerNotice?,
        nowMs: Long = clockMs()
    ): LiveBannerNotice? {
        if (banner == null) return null
        return if ((nowMs - banner.createdAtMs) < BANNER_TTL_MS) banner else null
    }

    fun formatDuration(elapsedSeconds: Long): String {
        val safe = elapsedSeconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val seconds = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatViewerCount(count: Int): String {
        val safe = count.coerceAtLeast(0)
        return when {
            safe >= 1_000_000 -> String.format(Locale.US, "%.1fM", safe / 1_000_000f).replace(".0M", "M")
            safe >= 1_000 -> String.format(Locale.US, "%.1fK", safe / 1_000f).replace(".0K", "K")
            else -> safe.toString()
        }
    }
}
