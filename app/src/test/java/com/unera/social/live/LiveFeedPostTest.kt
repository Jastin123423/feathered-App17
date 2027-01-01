package com.unera.social.live

import com.unera.social.model.Post
import com.unera.social.model.User
import com.unera.social.model.prioritizeActiveLivePosts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFeedPostTest {

    private val broadcaster = User(
        id = 42L,
        name = "Amina Live",
        username = "@amina",
        profileImageUrl = "https://cdn.featheredsocial.site/avatars/42.jpg",
        isVerified = true
    )

    @Test
    fun activeLivePost_reportsActiveAndPrefersLiveThumbnail() {
        val post = Post(
            id = 101L,
            author = broadcaster,
            content = "Q&A session right now!",
            postType = "live",
            mediaType = "video",
            mediaUrl = "https://cdn.featheredsocial.site/videos/old-fallback.mp4",
            liveStreamId = "stream_101",
            liveStatus = "live",
            liveViewerCount = 128,
            liveThumbnailUrl = "https://cdn.featheredsocial.site/live/stream_101_thumb.jpg"
        )

        assertTrue(post.isLivePost)
        assertTrue(post.isActiveLive)
        assertFalse(post.isLiveReplay)
        assertEquals("https://cdn.featheredsocial.site/live/stream_101_thumb.jpg", post.getPosterUrl())
        assertEquals("https://cdn.featheredsocial.site/live/stream_101_thumb.jpg", post.getImageOnlyPosterUrl())
    }

    @Test
    fun endedLivePostWithRecording_reportsReplayAndNotActive() {
        val post = Post(
            id = 102L,
            author = broadcaster,
            content = "Earlier studio session",
            postType = "live",
            mediaType = "video",
            videoUrl = "https://cdn.featheredsocial.site/recordings/stream_102.mp4",
            liveStreamId = "stream_102",
            liveStatus = "ended",
            liveViewerCount = 0,
            liveThumbnailUrl = "https://cdn.featheredsocial.site/live/stream_102_thumb.jpg"
        )

        assertTrue(post.isLivePost)
        assertFalse(post.isActiveLive)
        assertTrue(post.isLiveReplay)
    }

    @Test
    fun endedLivePostWithoutRecording_isNeitherActiveNorReplay() {
        val post = Post(
            id = 103L,
            author = broadcaster,
            content = "Stream just ended",
            postType = "live",
            mediaType = "video",
            mediaUrl = "https://cdn.featheredsocial.site/live/stream_103_thumb.jpg",
            liveStreamId = "stream_103",
            liveStatus = "ended",
            liveViewerCount = 0,
            liveThumbnailUrl = "https://cdn.featheredsocial.site/live/stream_103_thumb.jpg"
        )

        assertTrue(post.isLivePost)
        assertFalse(post.isActiveLive)
        assertFalse(post.isLiveReplay)
    }

    @Test
    fun normalVideoPost_isNotTreatedAsLive() {
        val post = Post(
            id = 201L,
            author = broadcaster,
            content = "Normal uploaded video",
            postType = "video",
            mediaType = "video",
            videoUrl = "https://cdn.featheredsocial.site/videos/201.mp4",
            mediaUrl = "https://cdn.featheredsocial.site/thumbs/201.jpg"
        )

        assertFalse(post.isLivePost)
        assertFalse(post.isActiveLive)
        assertFalse(post.isLiveReplay)
    }

    @Test
    fun ambiguousLiveStatus_isNeverTreatedAsActiveLive() {
        val post = Post(
            id = 104L,
            author = broadcaster,
            postType = "live",
            liveStreamId = "stream_104",
            liveStatus = null,
            liveThumbnailUrl = "https://cdn.featheredsocial.site/live/104.jpg"
        )

        assertTrue(post.isLivePost)
        assertFalse(post.isActiveLive)
        assertFalse(post.isLiveReplay)
    }

    @Test
    fun prioritizeActiveLivePosts_placesActiveLiveOnTopPreservingRelativeOrder() {
        val regularNew = Post(id = 1L, author = broadcaster, postType = "post")
        val videoPost = Post(id = 2L, author = broadcaster, postType = "video")
        val endedLive = Post(id = 3L, author = broadcaster, postType = "live", liveStreamId = "s3", liveStatus = "ended")
        val liveFirst = Post(id = 4L, author = broadcaster, postType = "live", liveStreamId = "s4", liveStatus = "live")
        val regularOld = Post(id = 5L, author = broadcaster, postType = "post")
        val liveSecond = Post(id = 6L, author = broadcaster, postType = "live", liveStreamId = "s6", liveStatus = "active")

        val ordered = listOf(regularNew, videoPost, endedLive, liveFirst, regularOld, liveSecond)
            .prioritizeActiveLivePosts()

        assertEquals(listOf(4L, 6L, 1L, 2L, 3L, 5L), ordered.map { it.id })
    }

    @Test
    fun orphanLiveStringId_mapsDeterministicallyToNegativeNonCollidingId() {
        val idA1 = com.unera.social.data.PostsApiService.stablePostIdFromString("live_abc-123")
        val idA2 = com.unera.social.data.PostsApiService.stablePostIdFromString("live_abc-123")
        val idB = com.unera.social.data.PostsApiService.stablePostIdFromString("live_def-456")

        assertTrue(idA1 < 0L)
        assertTrue(idB < 0L)
        assertEquals(idA1, idA2)
        assertTrue(idA1 != idB)
    }
}
