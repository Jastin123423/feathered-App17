package com.unera.social.live

import com.unera.social.data.live.LiveComment
import com.unera.social.data.live.LiveReactionType
import com.unera.social.data.live.LiveRole
import com.unera.social.data.live.LiveStreamController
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
    fun reactionBatching_throttlesAndRestoresFailedBatch() {
        var now = 10_000L
        val controller = LiveStreamController(clockMs = { now })
        val first = controller.recordLocalReaction(LiveReactionType.FIRE, emptyMap(), emptyList(), now)
        controller.recordLocalReaction(LiveReactionType.CLAP, first.first, first.second, now)

        assertTrue(controller.shouldFlushReactionBatch(now))
        val drained = controller.drainPendingReactionBatch(now)
        assertEquals(1L, drained[LiveReactionType.FIRE])
        assertEquals(1L, drained[LiveReactionType.CLAP])

        // Immediately after flush, batch is empty
        assertFalse(controller.shouldFlushReactionBatch(now + 100L))

        // Restore failed batch and verify throttling window is respected
        controller.restoreFailedReactionBatch(drained)
        assertFalse(controller.shouldFlushReactionBatch(now + 200L))
        assertTrue(controller.shouldFlushReactionBatch(now + LiveStreamController.REACTION_BATCH_WINDOW_MS))
    }

    @Test
    fun comments_deduplicateFilterBlockedAndPruneExpiredOverlay() {
        var now = 5_000L
        val controller = LiveStreamController(clockMs = { now })

        val c1 = LiveComment("c1", "s1", 10L, "Ada", text = "Hello!", role = LiveRole.VIEWER, createdAtMs = now)
        val c1Dup = c1.copy(text = "Hello dup!")
        val cBlocked = LiveComment("c2", "s1", 99L, "Spammer", text = "Spam", role = LiveRole.VIEWER, createdAtMs = now)

        val (chat, overlay) = controller.mergeComments(
            currentChat = emptyList(),
            currentOverlay = emptyList(),
            incoming = listOf(c1, c1Dup, cBlocked),
            blockedUserIds = setOf(99L),
            nowMs = now
        )

        assertEquals(1, chat.size)
        assertEquals(1, overlay.size)
        assertEquals("c1", chat.first().id)

        // Advance past overlay TTL -> overlay clears while chat history stays
        val prunedOverlay = controller.pruneOverlayComments(overlay, nowMs = now + LiveStreamController.OVERLAY_COMMENT_TTL_MS + 1L)
        assertTrue(prunedOverlay.isEmpty())
        assertEquals(1, chat.size)
    }

    @Test
    fun comments_overlayKeepsNewestMaxItems() {
        var now = 1_000L
        val controller = LiveStreamController(clockMs = { now })
        val incoming = (1..10).map { i ->
            LiveComment("c$i", "s1", i.toLong(), "User$i", text = "Msg $i", createdAtMs = now + i)
        }
        val (chat, overlay) = controller.mergeComments(emptyList(), emptyList(), incoming, nowMs = now)
        assertEquals(10, chat.size)
        assertEquals(LiveStreamController.MAX_OVERLAY_COMMENTS, overlay.size)
        assertEquals("c10", overlay.last().id)
    }

    @Test
    fun eventDeduplication_blocksReplayedIds() {
        val controller = LiveStreamController()
        assertTrue(controller.markEventSeen("evt_1"))
        assertFalse(controller.markEventSeen("evt_1"))
        assertTrue(controller.markEventSeen("evt_2"))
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
