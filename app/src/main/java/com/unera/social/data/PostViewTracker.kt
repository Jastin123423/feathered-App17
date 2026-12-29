package com.unera.social.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe session tracker for live content views and engagement events
 * backed by POST /api/analytics (with legacy /api/posts/:id/view fallback).
 */
object PostViewTracker {

    private val viewedPostIds: MutableSet<Long> = Collections.newSetFromMap(ConcurrentHashMap())
    private val trackedSessionEvents: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val scope = CoroutineScope(Dispatchers.IO)

    /**
     * Records a view for a given post if not already recorded in this session.
     * Excludes self-views (author viewing their own post).
     * Routes through unified POST /api/analytics (which syncs legacy post_views & posts.views)
     * and falls back to POST /api/posts/:id/view if unavailable.
     */
    fun trackPostView(postId: Long, authorId: Long, viewerId: Long, token: String? = null) {
        if (postId <= 0L || viewerId <= 0L) return
        // Do not record author's own views
        if (authorId > 0L && authorId == viewerId) return

        // Deduplicate per app session
        if (viewedPostIds.add(postId)) {
            scope.launch {
                try {
                    val tracked = AnalyticsApiService.trackEngagementEvent(
                        contentType = "post",
                        contentId = postId,
                        eventType = "view",
                        viewerId = viewerId,
                        token = token
                    )
                    if (!tracked) {
                        PostsApiService.recordPostView(postId, viewerId, token)
                    }
                } catch (_: Exception) {
                    // Best-effort network tracking
                }
            }
        }
    }

    /**
     * Records a play start event once per item per session via POST /api/analytics.
     * Supported contentType values: "post", "reel", "song", "story".
     */
    fun trackPlay(
        contentType: String,
        contentId: Long,
        authorId: Long,
        viewerId: Long,
        token: String? = null
    ) {
        val normalizedType = normalizeType(contentType) ?: return
        if (contentId <= 0L || viewerId <= 0L) return
        if (authorId > 0L && authorId == viewerId) return

        val key = "$normalizedType:$contentId:play"
        if (trackedSessionEvents.add(key)) {
            scope.launch {
                try {
                    AnalyticsApiService.trackEngagementEvent(
                        contentType = normalizedType,
                        contentId = contentId,
                        eventType = "play",
                        viewerId = viewerId,
                        token = token
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Records active watch time (and optional completion) via POST /api/analytics.
     * Completion is deduplicated once per content item per session.
     */
    fun trackWatchTime(
        contentType: String,
        contentId: Long,
        authorId: Long,
        viewerId: Long,
        watchSeconds: Double,
        durationSeconds: Double? = null,
        completed: Boolean = false,
        token: String? = null
    ) {
        val normalizedType = normalizeType(contentType) ?: return
        if (contentId <= 0L || viewerId <= 0L) return
        if (authorId > 0L && authorId == viewerId) return
        if (!watchSeconds.isFinite() || watchSeconds < 1.0) return

        val safeWatch = watchSeconds.coerceAtLeast(1.0)
        val safeDuration = durationSeconds?.takeIf { it.isFinite() && it > 0.0 }
        val shouldMarkComplete = completed && trackedSessionEvents.add("$normalizedType:$contentId:complete")

        scope.launch {
            try {
                AnalyticsApiService.trackEngagementEvent(
                    contentType = normalizedType,
                    contentId = contentId,
                    eventType = if (shouldMarkComplete) "complete" else "watch_time",
                    viewerId = viewerId,
                    token = token,
                    watchSeconds = safeWatch,
                    durationSeconds = safeDuration,
                    completed = if (shouldMarkComplete) true else null
                )
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Records an image open / lightbox view once per post per session via POST /api/analytics.
     */
    fun trackImageOpen(
        postId: Long,
        authorId: Long,
        viewerId: Long,
        token: String? = null
    ) {
        if (postId <= 0L || viewerId <= 0L) return
        if (authorId > 0L && authorId == viewerId) return

        val key = "post:$postId:image_open"
        if (trackedSessionEvents.add(key)) {
            scope.launch {
                try {
                    AnalyticsApiService.trackEngagementEvent(
                        contentType = "post",
                        contentId = postId,
                        eventType = "image_open",
                        viewerId = viewerId,
                        token = token
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Records a content click event once per item per session via POST /api/analytics.
     */
    fun trackClick(
        contentType: String,
        contentId: Long,
        authorId: Long,
        viewerId: Long,
        token: String? = null
    ) {
        val normalizedType = normalizeType(contentType) ?: return
        if (contentId <= 0L || viewerId <= 0L) return
        if (authorId > 0L && authorId == viewerId) return

        val key = "$normalizedType:$contentId:click"
        if (trackedSessionEvents.add(key)) {
            scope.launch {
                try {
                    AnalyticsApiService.trackEngagementEvent(
                        contentType = normalizedType,
                        contentId = contentId,
                        eventType = "click",
                        viewerId = viewerId,
                        token = token
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun normalizeType(raw: String): String? {
        return when (raw.trim().lowercase(Locale.ROOT)) {
            "post", "reel", "song", "story" -> raw.trim().lowercase(Locale.ROOT)
            else -> null
        }
    }

    /**
     * Check if a post was already viewed in this session
     */
    fun isViewed(postId: Long): Boolean = viewedPostIds.contains(postId)

    /**
     * Clear session tracking (e.g. on logout)
     */
    fun clear() {
        viewedPostIds.clear()
        trackedSessionEvents.clear()
    }
}
