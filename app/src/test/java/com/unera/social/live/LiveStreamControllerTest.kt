package com.unera.social.live

import com.unera.social.data.live.LiveComment
import com.unera.social.data.live.LiveReactionType
import com.unera.social.data.live.LiveRole
import com.unera.social.data.live.LiveStreamController
import com.unera.social.data.live.LiveViewerMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStreamControllerTest {

    @Test
    fun floatingHearts_areCappedAtMaxPoolSize() {
        var now = 1_000L
        val controller = LiveStreamController(clockMs = { now })
        var counts = emptyMap<LiveReactionType, Long>()
        var hearts = emptyList<com.unera.social.data.live.LiveFloatingHeart>()

        repeat(60) {
            val result = controller.recordLocalReaction(LiveReactionType.LOVE, counts, hearts, nowMs = now)
            counts = result.first
            hearts = result.second
            now += 10L
        }

        assertEquals(60L, counts[LiveReactionType.LOVE])
        assertEquals(LiveStreamController.MAX_FLOATING_HEARTS, hearts.size)
    }

    @Test
    fun reactionBatching_clampsTo25AndKeepsOverflowQueued() {
        var now = 10_000L
        val controller = LiveStreamController(clockMs = { now })
        var counts = emptyMap<LiveReactionType, Long>()
        var hearts = emptyList<com.unera.social.data.live.LiveFloatingHeart>()

        repeat(32) {
            val res = controller.recordLocalReaction(LiveReactionType.FIRE, counts, hearts, now)
            counts = res.first
            hearts = res.second
        }

        assertTrue(controller.shouldFlushReactionBatch(now))
        val firstBurst = controller.drainPendingReactionBatch(now)
        assertEquals(25L, firstBurst.values.sum())

        // Remaining 7 reactions stay queued until the next throttle window
        assertFalse(controller.shouldFlushReactionBatch(now + 100L))
        assertTrue(controller.shouldFlushReactionBatch(now + LiveStreamController.REACTION_BATCH_WINDOW_MS))
        val secondBurst = controller.drainPendingReactionBatch(now + LiveStreamController.REACTION_BATCH_WINDOW_MS)
        assertEquals(7L, secondBurst.values.sum())

        // Restoring a failed burst keeps throttle window respected
        controller.restoreFailedReactionBatch(secondBurst)
        assertFalse(controller.shouldFlushReactionBatch(now + LiveStreamController.REACTION_BATCH_WINDOW_MS + 100L))
    }

    @Test
    fun comments_deduplicateFilterBlockedApplyDeletionsAndPruneOverlay() {
        val now = 5_000L
        val controller = LiveStreamController(clockMs = { now })

        val c1 = LiveComment("c1", "s1", 10L, "Ada", text = "Hello!", role = LiveRole.VIEWER, createdAtMs = now)
        val c1Dup = c1.copy(text = "Hello dup!")
        val cDeleted = LiveComment("c3", "s1", 12L, "Bob", text = "Oops", role = LiveRole.VIEWER, createdAtMs = now)
        val cBlocked = LiveComment("c2", "s1", 99L, "Spammer", text = "Spam", role = LiveRole.VIEWER, createdAtMs = now)

        val (chat, overlay) = controller.mergeComments(
            currentChat = listOf(cDeleted),
            currentOverlay = listOf(cDeleted),
            incoming = listOf(c1, c1Dup, cBlocked),
            deletedCommentIds = setOf("c3"),
            blockedUserIds = setOf(99L),
            nowMs = now
        )

        assertEquals(1, chat.size)
        assertEquals(1, overlay.size)
        assertEquals("c1", chat.first().id)

        val prunedOverlay = controller.pruneOverlayComments(overlay, nowMs = now + LiveStreamController.OVERLAY_COMMENT_TTL_MS + 1L)
        assertTrue(prunedOverlay.isEmpty())
        assertEquals(1, chat.size)
    }

    @Test
    fun signalDeduplication_blocksReplayedIds() {
        val controller = LiveStreamController()
        assertTrue(controller.markSignalSeen(101L))
        assertFalse(controller.markSignalSeen(101L))
        assertTrue(controller.markSignalSeen(102L))
    }

    @Test
    fun updateViewerRole_promotesAndDemotesAcrossViewersAndComments() {
        val controller = LiveStreamController()
        val viewers = listOf(
            LiveViewerMember(userId = 7L, displayName = "Sam", role = LiveRole.VIEWER),
            LiveViewerMember(userId = 8L, displayName = "Mia", role = LiveRole.MODERATOR)
        )
        val comments = listOf(
            LiveComment("c1", "s1", 7L, "Sam", text = "Hi!", role = LiveRole.VIEWER, createdAtMs = 1L),
            LiveComment("c2", "s1", 8L, "Mia", text = "Welcome!", role = LiveRole.MODERATOR, createdAtMs = 2L)
        )

        val (promotedViewers, promotedComments) = controller.updateViewerRole(viewers, comments, 7L, LiveRole.MODERATOR)
        assertEquals(LiveRole.MODERATOR, promotedViewers.first { it.userId == 7L }.role)
        assertEquals(LiveRole.MODERATOR, promotedComments.first { it.userId == 7L }.role)

        val (demotedViewers, demotedComments) = controller.updateViewerRole(promotedViewers, promotedComments, 8L, LiveRole.VIEWER)
        assertEquals(LiveRole.VIEWER, demotedViewers.first { it.userId == 8L }.role)
        assertEquals(LiveRole.VIEWER, demotedComments.first { it.userId == 8L }.role)
    }

    @Test
    fun bannerExpiryAndFormatters_behaveAccurately() {
        val controller = LiveStreamController()
        val banner = controller.createBanner("Alex followed", nowMs = 1_000L)
        assertEquals("Alex followed", controller.pruneExpiredBanner(banner, nowMs = 2_000L)?.title)
        assertNull(controller.pruneExpiredBanner(banner, nowMs = 1_000L + LiveStreamController.BANNER_TTL_MS))

        assertEquals("00:05", controller.formatDuration(5))
        assertEquals("02:15", controller.formatDuration(135))
        assertEquals("1:05:03", controller.formatDuration(3903))

        assertEquals("0", controller.formatViewerCount(0))
        assertEquals("942", controller.formatViewerCount(942))
        assertEquals("1.2K", controller.formatViewerCount(1_240))
        assertEquals("2M", controller.formatViewerCount(2_000_000))
    }
}
