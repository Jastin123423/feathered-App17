package com.unera.social.data.live

import java.util.Locale
import kotlin.math.abs

/**
 * Pure Kotlin controller encapsulating high-frequency live-stream state transitions:
 * - Bounded comment history & auto-expiring floating overlay comments
 * - Deduplication of synced comments, deletions, and WebRTC signal IDs
 * - Capped floating heart particle pool (prevents frame drops during tap storms)
 * - Throttled reaction batching clamped to backend burst limit (1..25 per request)
 * - Viewer count, role updates, & duration formatters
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
        const val MAX_REACTION_BURST = 25L
    }

    private val seenCommentIds = LinkedHashSet<String>()
    private val seenSignalIds = LinkedHashSet<Long>()
    private val pendingReactions = mutableMapOf<LiveReactionType, Long>()
    private var nextHeartId: Long = 1L
    private var nextBannerId: Long = 1L
    private var lastReactionFlushMs: Long = 0L

    fun reset() {
        seenCommentIds.clear()
        seenSignalIds.clear()
        pendingReactions.clear()
        nextHeartId = 1L
        nextBannerId = 1L
        lastReactionFlushMs = 0L
    }

    /**
     * Marks a WebRTC signal ID as processed. Returns true if it is new.
     */
    fun markSignalSeen(signalId: Long): Boolean {
        if (signalId <= 0L) return true
        if (!seenSignalIds.add(signalId)) return false
        while (seenSignalIds.size > 1_500) {
            val first = seenSignalIds.firstOrNull() ?: break
            seenSignalIds.remove(first)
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
        deletedCommentIds: Set<String> = emptySet(),
        blockedUserIds: Set<Long> = emptySet(),
        nowMs: Long = clockMs()
    ): Pair<List<LiveComment>, List<LiveComment>> {
        val baseChat = if (deletedCommentIds.isEmpty()) currentChat else currentChat.filterNot { it.id in deletedCommentIds }
        val baseOverlay = if (deletedCommentIds.isEmpty()) currentOverlay else currentOverlay.filterNot { it.id in deletedCommentIds }

        if (incoming.isEmpty()) {
            return baseChat to pruneOverlayComments(baseOverlay, nowMs, blockedUserIds)
        }

        val accepted = incoming.filter { comment ->
            comment.id !in deletedCommentIds &&
                comment.userId !in blockedUserIds &&
                comment.text.isNotBlank() &&
                seenCommentIds.add(comment.id)
        }
        while (seenCommentIds.size > MAX_CHAT_COMMENTS * 2) {
            val first = seenCommentIds.firstOrNull() ?: break
            seenCommentIds.remove(first)
        }

        if (accepted.isEmpty()) {
            return baseChat to pruneOverlayComments(baseOverlay, nowMs, blockedUserIds)
        }

        val updatedChat = (baseChat + accepted)
            .sortedBy { it.createdAtMs }
            .takeLast(MAX_CHAT_COMMENTS)

        val overlayBase = pruneOverlayComments(baseOverlay, nowMs, blockedUserIds)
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

    fun removeCommentsByIds(
        currentChat: List<LiveComment>,
        currentOverlay: List<LiveComment>,
        commentIds: Set<String>
    ): Pair<List<LiveComment>, List<LiveComment>> {
        if (commentIds.isEmpty()) return currentChat to currentOverlay
        return currentChat.filterNot { it.id in commentIds } to
            currentOverlay.filterNot { it.id in commentIds }
    }

    fun removeCommentsByUser(
        currentChat: List<LiveComment>,
        currentOverlay: List<LiveComment>,
        userId: Long
    ): Pair<List<LiveComment>, List<LiveComment>> {
        return currentChat.filterNot { it.userId == userId } to
            currentOverlay.filterNot { it.userId == userId }
    }

    fun updateViewerRole(
        viewers: List<LiveViewerMember>,
        comments: List<LiveComment>,
        targetUserId: Long,
        newRole: LiveRole
    ): Pair<List<LiveViewerMember>, List<LiveComment>> {
        val updatedViewers = viewers.map { v ->
            if (v.userId == targetUserId) v.copy(role = newRole) else v
        }
        val updatedComments = comments.map { c ->
            if (c.userId == targetUserId && c.role != LiveRole.BROADCASTER) c.copy(role = newRole) else c
        }
        return updatedViewers to updatedComments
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

    /**
     * Drains up to [MAX_REACTION_BURST] (25) total reactions to match `POST /api/live/:id/react`
     * burst limits (1–25). Any overflow stays queued for the next flush tick.
     */
    fun drainPendingReactionBatch(nowMs: Long = clockMs()): Map<LiveReactionType, Long> {
        if (pendingReactions.isEmpty()) return emptyMap()
        val batch = mutableMapOf<LiveReactionType, Long>()
        var remainingBudget = MAX_REACTION_BURST

        val iterator = pendingReactions.entries.iterator()
        while (iterator.hasNext() && remainingBudget > 0L) {
            val entry = iterator.next()
            val take = minOf(entry.value, remainingBudget)
            if (take > 0L) {
                batch[entry.key] = take
                remainingBudget -= take
                val left = entry.value - take
                if (left <= 0L) {
                    iterator.remove()
                } else {
                    entry.setValue(left)
                }
            }
        }

        lastReactionFlushMs = nowMs
        return batch
    }

    fun restoreFailedReactionBatch(batch: Map<LiveReactionType, Long>) {
        batch.forEach { (type, count) ->
            if (count > 0L) {
                pendingReactions[type] = (pendingReactions[type] ?: 0L) + count
            }
        }
    }

    fun spawnFloatingHeart(
        type: LiveReactionType,
        currentHearts: List<LiveFloatingHeart>,
        nowMs: Long = clockMs()
    ): List<LiveFloatingHeart> {
        val id = nextHeartId++
        val active = pruneExpiredHearts(currentHearts, nowMs)
        val seed = abs((id * 2654435761L) xor (nowMs and 0xFFFFL))
        val sizeScale = 0.78f + ((seed % 45L).toFloat() / 100f)
        val driftFraction = (((seed / 7L) % 100L).toFloat() / 100f) * 2f - 1f
        val startOffset = (((seed / 19L) % 60L).toFloat() / 100f) - 0.30f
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
