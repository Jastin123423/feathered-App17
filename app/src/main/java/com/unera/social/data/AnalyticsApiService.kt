package com.unera.social.data

import com.unera.social.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.roundToInt

object AnalyticsApiService {

    private const val BASE_URL = "https://featheredsocial.site"
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) Feathered/1.0"

    /**
     * Parsed representation of GET /api/analytics?summary=1
     */
    internal data class CreatorEngagementSummary(
        val totalViews: Long = 0L,
        val uniqueViewers: Long = 0L,
        val totalEngagements: Long = 0L,
        val previousPeriodEngagements: Long = 0L,
        val engagementGrowthPercentage: Float = 0f,
        val hasPreviousPeriodEngagementComparison: Boolean = false,
        val engagementRate: Float = 0f,
        val totalPlays: Long = 0L,
        val totalCompletions: Long = 0L,
        val completionRate: Float = 0f,
        val avgWatchSeconds: Double = 0.0,
        val totalWatchSeconds: Double = 0.0,
        val totalImageOpens: Long = 0L,
        val totalClicks: Long = 0L,
        val totalReactions: Long = 0L,
        val totalComments: Long = 0L,
        val totalShares: Long = 0L,
        val totalSaves: Long = 0L,
        val videoViews: Long = 0L,
        val photoViews: Long = 0L,
        val storyViews: Long = 0L,
        val musicViews: Long = 0L,
        val otherPostViews: Long = 0L,
        val dailyEngagements: List<DailyViewsPoint> = emptyList(),
        val dailyViews: List<DailyViewsPoint> = emptyList(),
        val mediaTypeBreakdown: List<EngagementItem> = emptyList(),
        val interactionTypeBreakdown: List<EngagementItem> = emptyList(),
        val followingTypeBreakdown: List<EngagementItem> = emptyList(),
        val hasEngagementFollowerSplit: Boolean = false,
        val engagementFollowersPercentage: Float? = null,
        val engagementNonFollowersPercentage: Float? = null,
        val topCountries: List<CountryAnalytics> = emptyList(),
        val genderBreakdown: List<GenderAnalytics> = emptyList(),
        val ageBreakdown: List<AgeDemographicAnalytics> = emptyList(),
        val totalItemsTracked: Int = 0
    )

    /**
     * Fetch live global analytics for the authenticated user for the given period.
     * Views, Earnings, Engagement, and Audience are 100% live from backend APIs
     * (/api/analytics?summary=1, /api/analytics?content_type=...&content_id=..., /api/analytics/overview)
     * with zero fabricated metrics.
     */
    suspend fun fetchGlobalAnalytics(
        userId: Long,
        period: AnalyticsTimePeriod,
        token: String? = null,
        userPosts: List<Post> = emptyList(),
        fallbackFollowersCount: Int = 0
    ): GlobalAnalytics = withContext(Dispatchers.IO) {
        if (userId <= 0L) return@withContext GlobalAnalytics(periodLabel = buildPeriodLabel(period))

        coroutineScope {
            val liveFollowersDeferred = async {
                fetchLiveFollowersCount(userId, token, fallbackFollowersCount)
            }

            // Live unified creator engagement summary across image posts, videos, music, and stories
            val engagementSummaryDeferred = async {
                fetchCreatorEngagementSummary(userId = userId, period = period, token = token)
            }

            // Dedicated live aggregate overview endpoint (when available)
            val overviewDeferred = async {
                fetchOverviewJson(userId = userId, period = period, token = token)
            }

            val liveFollowers = liveFollowersDeferred.await()
            val engagementSummary = engagementSummaryDeferred.await()
            val overviewJson = overviewDeferred.await()

            if (overviewJson != null) {
                val parsedOverview = parseOverviewJson(
                    root = overviewJson,
                    period = period,
                    liveFollowersCount = liveFollowers,
                    engagementSummary = engagementSummary
                )
                return@coroutineScope parsedOverview
            }

            // Live aggregation across user's actual posts & stories via GET /api/analytics?content_type=...&content_id=...
            // merged with live GET /api/analytics?summary=1
            aggregateFromLiveUserContent(
                userId = userId,
                period = period,
                token = token,
                cachedPosts = userPosts,
                liveFollowersCount = liveFollowers,
                engagementSummary = engagementSummary
            )
        }
    }

    /**
     * Fetch creator-wide live engagement summary:
     * GET /api/analytics?summary=1&user_id=<id>&period=<7d|28d|90d|all>&days=<N>
     */
    internal suspend fun fetchCreatorEngagementSummary(
        userId: Long,
        period: AnalyticsTimePeriod,
        token: String? = null
    ): CreatorEngagementSummary? = withContext(Dispatchers.IO) {
        if (userId <= 0L) return@withContext null
        try {
            val url = URL(
                "$BASE_URL/api/analytics?summary=1&user_id=$userId&period=${period.id}&days=${period.days}&range=${period.id}&_t=${System.currentTimeMillis()}"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("x-user-id", userId.toString())
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            if (conn.responseCode in 200..299) {
                val responseText = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                conn.disconnect()
                if (responseText.startsWith("{")) {
                    val root = JSONObject(responseText)
                    if (root.optBoolean("success", false) || root.has("summary") || root.has("total_engagements")) {
                        val summaryObj = root.optJSONObject("summary") ?: root
                        return@withContext parseEngagementSummaryJson(summaryObj, period)
                    }
                }
            } else {
                conn.disconnect()
            }
        } catch (_: Exception) {
        }
        null
    }

    private suspend fun fetchOverviewJson(
        userId: Long,
        period: AnalyticsTimePeriod,
        token: String?
    ): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val url = URL("$BASE_URL/api/analytics/overview?period=${period.id}&days=${period.days}&range=${period.id}&_t=${System.currentTimeMillis()}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("x-user-id", userId.toString())
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            if (conn.responseCode in 200..299) {
                val responseText = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                conn.disconnect()
                if (responseText.startsWith("{")) {
                    val root = JSONObject(responseText)
                    if (root.optBoolean("success", false) || root.has("total_views") || root.has("daily_views")) {
                        return@withContext root
                    }
                }
            } else {
                conn.disconnect()
            }
        } catch (_: Exception) {
        }
        null
    }

    /**
     * Fetch owner-only unified analytics for a single item:
     * GET /api/analytics?content_type=<post|reel|song|story>&content_id=<id>
     */
    suspend fun fetchContentAnalytics(
        contentType: String,
        contentId: Long,
        ownerId: Long,
        token: String? = null
    ): JSONObject? = withContext(Dispatchers.IO) {
        if (contentId <= 0L || ownerId <= 0L) return@withContext null
        val normalizedType = contentType.trim().lowercase(Locale.ROOT)
        if (normalizedType !in listOf("post", "reel", "song", "story")) return@withContext null
        try {
            val url = URL(
                "$BASE_URL/api/analytics?content_type=$normalizedType&content_id=$contentId&user_id=$ownerId&_t=${System.currentTimeMillis()}"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("x-user-id", ownerId.toString())
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            if (conn.responseCode in 200..299) {
                val responseText = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                conn.disconnect()
                if (responseText.startsWith("{")) {
                    val root = JSONObject(responseText)
                    if (root.optBoolean("success", false) || root.has("analytics") || root.has("total_views") || root.has("total_engagements")) {
                        return@withContext root.optJSONObject("analytics") ?: root
                    }
                }
            } else {
                conn.disconnect()
            }
        } catch (_: Exception) {
        }
        null
    }

    /**
     * Fetch live analytics for a single post:
     * Prefers unified GET /api/analytics?content_type=post&content_id=<id>, falling back to GET /api/posts/<id>?analytics=1.
     */
    suspend fun fetchPostAnalytics(postId: Long, ownerId: Long, token: String? = null): JSONObject? = withContext(Dispatchers.IO) {
        if (postId <= 0L || ownerId <= 0L) return@withContext null
        val unified = fetchContentAnalytics("post", postId, ownerId, token)
        if (unified != null) return@withContext unified

        try {
            val url = URL("$BASE_URL/api/posts/$postId?analytics=1&_t=${System.currentTimeMillis()}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("x-user-id", ownerId.toString())
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            if (conn.responseCode in 200..299) {
                val responseText = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                conn.disconnect()
                if (responseText.startsWith("{")) {
                    val root = JSONObject(responseText)
                    if (root.optBoolean("success", false) || root.has("analytics") || root.has("total_views")) {
                        return@withContext root.optJSONObject("analytics") ?: root
                    }
                }
            } else {
                conn.disconnect()
            }
        } catch (_: Exception) {
        }
        null
    }

    /**
     * Record a live engagement event via POST /api/analytics:
     * content_type: 'post' | 'reel' | 'song' | 'story'
     * event_type:   'view' | 'play' | 'complete' | 'watch_time' | 'image_open' | 'click'
     */
    suspend fun trackEngagementEvent(
        contentType: String,
        contentId: Long,
        eventType: String,
        viewerId: Long = 0L,
        token: String? = null,
        watchSeconds: Double? = null,
        durationSeconds: Double? = null,
        completed: Boolean? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (contentId <= 0L) return@withContext false
        val cleanType = contentType.trim().lowercase(Locale.ROOT)
        val cleanEvent = eventType.trim().lowercase(Locale.ROOT)
        if (cleanType !in listOf("post", "reel", "song", "story")) return@withContext false
        if (cleanEvent !in listOf("view", "play", "complete", "watch_time", "image_open", "click")) return@withContext false

        try {
            val payload = JSONObject().apply {
                put("content_type", cleanType)
                put("content_id", contentId)
                put("event_type", cleanEvent)
                if (viewerId > 0L) put("user_id", viewerId)
                if (watchSeconds != null && watchSeconds >= 0.0) put("watch_seconds", watchSeconds)
                if (durationSeconds != null && durationSeconds > 0.0) put("duration_seconds", durationSeconds)
                if (completed != null) put("completed", completed)
            }

            val url = URL("$BASE_URL/api/analytics")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
                if (viewerId > 0L) {
                    setRequestProperty("x-user-id", viewerId.toString())
                }
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val ok = if (code in 200..299) {
                val body = try {
                    BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                } catch (_: Exception) {
                    ""
                }
                body.isBlank() || runCatching { JSONObject(body).optBoolean("success", true) }.getOrDefault(true)
            } else {
                false
            }
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun fetchLiveFollowersCount(
        userId: Long,
        token: String?,
        fallbackFollowersCount: Int
    ): Int {
        try {
            val followData = UserApiService.fetchUserFollowData(userId)
            if (followData != null) {
                return followData.followers.size.coerceAtLeast(0)
            }
        } catch (_: Exception) {
        }
        try {
            val freshUser = UserApiService.fetchUserById(userId, token)
            if (freshUser != null) {
                return freshUser.followersCount.coerceAtLeast(0)
            }
        } catch (_: Exception) {
        }
        return fallbackFollowersCount.coerceAtLeast(0)
    }

    /**
     * Parses the `summary` object returned by GET /api/analytics?summary=1.
     * Supports both flat totals and nested `totals`/`overall` + object/array `by_content_type` structures.
     */
    internal fun parseEngagementSummaryJson(
        summary: JSONObject,
        period: AnalyticsTimePeriod
    ): CreatorEngagementSummary {
        val totals = summary.optJSONObject("totals")
            ?: summary.optJSONObject("overall")
            ?: summary

        fun readLong(vararg keys: String): Long {
            for (k in keys) {
                if (totals.has(k) && !totals.isNull(k)) return totals.optLong(k, 0L).coerceAtLeast(0L)
                if (summary.has(k) && !summary.isNull(k)) return summary.optLong(k, 0L).coerceAtLeast(0L)
            }
            return 0L
        }

        fun readDouble(vararg keys: String): Double {
            for (k in keys) {
                if (totals.has(k) && !totals.isNull(k)) {
                    val v = totals.optDouble(k, Double.NaN)
                    if (!v.isNaN()) return v
                }
                if (summary.has(k) && !summary.isNull(k)) {
                    val v = summary.optDouble(k, Double.NaN)
                    if (!v.isNaN()) return v
                }
            }
            return Double.NaN
        }

        var totalViews = readLong("total_views", "views")
        var uniqueViewers = readLong("unique_viewers")
        var totalEngagements = readLong("total_engagements", "engagements")
        var totalPlays = readLong("total_plays", "plays")
        var totalCompletions = readLong("total_completions", "completions")
        var totalImageOpens = readLong("total_image_opens", "image_opens")
        var totalClicks = readLong("total_clicks", "clicks")
        var totalReactions = readLong("total_reactions", "reactions", "total_likes", "likes")
        var totalComments = readLong("total_comments", "comments")
        var totalShares = readLong("total_shares", "shares")
        var totalSaves = readLong("total_saves", "saves")
        var totalWatchSeconds = readDouble("total_watch_seconds").let { if (it.isNaN()) 0.0 else it.coerceAtLeast(0.0) }
        var avgWatchSeconds = readDouble("avg_watch_seconds").let { if (it.isNaN()) 0.0 else it.coerceAtLeast(0.0) }
        var completionRate = readDouble("completion_rate").let { if (it.isNaN()) 0.0 else it.coerceIn(0.0, 100.0) }
        var engagementRate = readDouble("engagement_rate").let { if (it.isNaN()) -1.0 else it.coerceIn(0.0, 100.0) }

        val hasPrevEng = totals.has("previous_period_engagements") ||
            summary.has("previous_period_engagements") ||
            totals.has("engagement_growth_pct") ||
            summary.has("engagement_growth_pct")
        val prevEng = readLong("previous_period_engagements")
        val rawEngGrowth = readDouble("engagement_growth_pct")

        // Parse per-content-type / per-media-type engagement buckets
        val mediaCounts = LinkedHashMap<String, Long>()
        var videoViews = 0L
        var photoViews = 0L
        var storyViews = 0L
        var musicViews = 0L
        var otherViews = 0L
        var itemsFromBuckets = 0

        var bucketViewsSum = 0L
        var bucketEngagementsSum = 0L
        var bucketPlaysSum = 0L
        var bucketCompletionsSum = 0L
        var bucketImageOpensSum = 0L
        var bucketClicksSum = 0L
        var bucketReactionsSum = 0L
        var bucketCommentsSum = 0L
        var bucketSharesSum = 0L
        var bucketSavesSum = 0L
        var bucketWatchSum = 0.0

        fun absorbContentBucket(rawKey: String, obj: JSONObject) {
            val label = normalizeMediaCategoryLabel(rawKey)
            val bViews = obj.optLong("total_views", obj.optLong("views", 0L)).coerceAtLeast(0L)
            val bPlays = obj.optLong("total_plays", obj.optLong("plays", 0L)).coerceAtLeast(0L)
            val bCompletions = obj.optLong("total_completions", obj.optLong("completions", 0L)).coerceAtLeast(0L)
            val bImageOpens = obj.optLong("total_image_opens", obj.optLong("image_opens", 0L)).coerceAtLeast(0L)
            val bClicks = obj.optLong("total_clicks", obj.optLong("clicks", 0L)).coerceAtLeast(0L)
            val bReactions = obj.optLong("total_reactions", obj.optLong("reactions", obj.optLong("likes", 0L))).coerceAtLeast(0L)
            val bComments = obj.optLong("total_comments", obj.optLong("comments", 0L)).coerceAtLeast(0L)
            val bShares = obj.optLong("total_shares", obj.optLong("shares", 0L)).coerceAtLeast(0L)
            val bSaves = obj.optLong("total_saves", obj.optLong("saves", 0L)).coerceAtLeast(0L)
            val bWatch = obj.optDouble("total_watch_seconds", 0.0).let { if (it.isNaN()) 0.0 else it.coerceAtLeast(0.0) }
            val explicitEng = if (obj.has("total_engagements")) {
                obj.optLong("total_engagements", 0L).coerceAtLeast(0L)
            } else if (obj.has("engagements")) {
                obj.optLong("engagements", 0L).coerceAtLeast(0L)
            } else {
                bReactions + bComments + bShares + bSaves + bImageOpens + bClicks + bPlays
            }

            if (explicitEng > 0L) {
                mediaCounts[label] = (mediaCounts[label] ?: 0L) + explicitEng
            }

            itemsFromBuckets += obj.optInt("count", obj.optInt("items", obj.optInt("total_items", 0))).coerceAtLeast(0)
            bucketViewsSum += bViews
            bucketEngagementsSum += explicitEng
            bucketPlaysSum += bPlays
            bucketCompletionsSum += bCompletions
            bucketImageOpensSum += bImageOpens
            bucketClicksSum += bClicks
            bucketReactionsSum += bReactions
            bucketCommentsSum += bComments
            bucketSharesSum += bShares
            bucketSavesSum += bSaves
            bucketWatchSum += bWatch

            when (label) {
                "Video" -> videoViews += bViews
                "Photo", "Multi photo" -> photoViews += bViews
                "Story" -> storyViews += bViews
                "Music" -> musicViews += bViews
                else -> otherViews += bViews
            }
        }

        val byTypeObj = summary.optJSONObject("by_content_type")
            ?: summary.optJSONObject("by_type")
            ?: summary.optJSONObject("content_types")
            ?: summary.optJSONObject("breakdown")
            ?: summary.optJSONObject("categories")
            ?: summary.optJSONObject("media_types")
        if (byTypeObj != null) {
            val keys = byTypeObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val child = byTypeObj.optJSONObject(key)
                if (child != null) {
                    absorbContentBucket(key, child)
                } else {
                    val count = byTypeObj.optLong(key, 0L).coerceAtLeast(0L)
                    if (count > 0L) {
                        val label = normalizeMediaCategoryLabel(key)
                        mediaCounts[label] = (mediaCounts[label] ?: 0L) + count
                        bucketEngagementsSum += count
                    }
                }
            }
        } else {
            val byTypeArr = summary.optJSONArray("by_content_type")
                ?: summary.optJSONArray("by_type")
                ?: summary.optJSONArray("content_types")
                ?: summary.optJSONArray("media_types")
                ?: summary.optJSONArray("breakdown")
            if (byTypeArr != null) {
                for (i in 0 until byTypeArr.length()) {
                    val item = byTypeArr.optJSONObject(i) ?: continue
                    val rawKey = item.optString(
                        "content_kind",
                        item.optString("content_type", item.optString("type", item.optString("label", item.optString("name", ""))))
                    )
                    if (rawKey.isNotBlank()) {
                        absorbContentBucket(rawKey, item)
                    }
                }
            }
        }

        // Also support top-level category objects like summary.posts / summary.videos / summary.reels / summary.songs / summary.stories
        val topLevelKeys = listOf("image_posts", "photo_posts", "photos", "videos", "video_posts", "reels", "songs", "music", "stories", "posts")
        if (mediaCounts.isEmpty()) {
            for (k in topLevelKeys) {
                val child = summary.optJSONObject(k)
                if (child != null) {
                    absorbContentBucket(k, child)
                }
            }
        }

        // Reconcile totals with bucket sums if top-level fields were omitted
        if (totalViews == 0L && bucketViewsSum > 0L) totalViews = bucketViewsSum
        if (totalPlays == 0L && bucketPlaysSum > 0L) totalPlays = bucketPlaysSum
        if (totalCompletions == 0L && bucketCompletionsSum > 0L) totalCompletions = bucketCompletionsSum
        if (totalImageOpens == 0L && bucketImageOpensSum > 0L) totalImageOpens = bucketImageOpensSum
        if (totalClicks == 0L && bucketClicksSum > 0L) totalClicks = bucketClicksSum
        if (totalReactions == 0L && bucketReactionsSum > 0L) totalReactions = bucketReactionsSum
        if (totalComments == 0L && bucketCommentsSum > 0L) totalComments = bucketCommentsSum
        if (totalShares == 0L && bucketSharesSum > 0L) totalShares = bucketSharesSum
        if (totalSaves == 0L && bucketSavesSum > 0L) totalSaves = bucketSavesSum
        if (totalWatchSeconds == 0.0 && bucketWatchSum > 0.0) totalWatchSeconds = bucketWatchSum

        val sumOfInteractionSignals = totalReactions + totalComments + totalShares + totalSaves + totalImageOpens + totalClicks + totalPlays
        if (totalEngagements == 0L) {
            totalEngagements = maxOf(bucketEngagementsSum, sumOfInteractionSignals)
        }

        if (avgWatchSeconds <= 0.0 && totalWatchSeconds > 0.0 && totalPlays > 0L) {
            avgWatchSeconds = totalWatchSeconds / totalPlays.toDouble()
        }
        if (completionRate <= 0.0 && totalCompletions > 0L && totalPlays > 0L) {
            completionRate = ((totalCompletions.toDouble() / totalPlays.toDouble()) * 100.0).coerceIn(0.0, 100.0)
        }
        val computedEngagementRate = when {
            engagementRate >= 0.0 -> engagementRate.toFloat()
            totalViews > 0L && totalEngagements > 0L -> ((totalEngagements.toDouble() / totalViews.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
            else -> 0f
        }

        val engGrowth = when {
            !rawEngGrowth.isNaN() -> rawEngGrowth.toFloat()
            hasPrevEng && prevEng > 0L -> ((totalEngagements - prevEng).toFloat() / prevEng.toFloat()) * 100f
            hasPrevEng && totalEngagements > 0L -> 100f
            else -> 0f
        }

        // Live follower split (ONLY when backend explicitly supplies it)
        val (engFollowersPct, engNonFollowersPct) = parseLiveEngagementFollowerSplit(summary)
        val hasFollowerSplit = engFollowersPct != null && engNonFollowersPct != null

        // Build Media Type breakdown strictly from live counts
        val mediaBreakdown = buildPercentageBreakdown(
            counts = mediaCounts,
            followersPct = engFollowersPct,
            nonFollowersPct = engNonFollowersPct
        )

        // Build Interaction Type breakdown strictly from live counts
        val interactionCounts = LinkedHashMap<String, Long>()
        val explicitInteractions = summary.optJSONObject("interactions")
            ?: summary.optJSONObject("interaction_breakdown")
            ?: summary.optJSONObject("interaction_types")
        if (explicitInteractions != null) {
            val keys = explicitInteractions.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val v = explicitInteractions.optLong(key, 0L).coerceAtLeast(0L)
                if (v > 0L) {
                    val label = normalizeInteractionLabel(key)
                    interactionCounts[label] = (interactionCounts[label] ?: 0L) + v
                }
            }
        }
        if (interactionCounts.isEmpty()) {
            if (totalReactions > 0L) interactionCounts["Reactions & Likes"] = totalReactions
            if (totalComments > 0L) interactionCounts["Comments"] = totalComments
            if (totalShares > 0L) interactionCounts["Shares"] = totalShares
            if (totalPlays > 0L) interactionCounts["Plays"] = totalPlays
            if (totalImageOpens > 0L) interactionCounts["Image Opens"] = totalImageOpens
            if (totalClicks > 0L) interactionCounts["Clicks"] = totalClicks
            if (totalSaves > 0L) interactionCounts["Saves"] = totalSaves
        }
        val interactionBreakdown = buildPercentageBreakdown(
            counts = interactionCounts,
            followersPct = engFollowersPct,
            nonFollowersPct = engNonFollowersPct
        )

        // Build Following Type breakdown strictly when backend supplies live follower split
        val followingBreakdown = buildFollowingBreakdown(engFollowersPct, engNonFollowersPct)

        // Daily engagements timeline (strictly from live backend array if present)
        val dailyEngArr = summary.optJSONArray("daily_engagements")
            ?: summary.optJSONArray("engagement_timeline")
            ?: summary.optJSONArray("daily")
        val dailyEngPoints = parseDailyTimelineArray(
            arr = dailyEngArr,
            period = period,
            valueKeys = listOf("engagements", "total_engagements", "count", "value")
        )

        val dailyViewsArr = summary.optJSONArray("daily_views")
        val dailyViewPoints = parseDailyTimelineArray(
            arr = dailyViewsArr,
            period = period,
            valueKeys = listOf("views", "total_views", "count")
        )

        // Optional audience demographics if present in summary
        val countries = parseCountriesList(summary)
        val genders = parseGendersList(summary)
        val ages = parseAgesList(summary)

        val totalItems = maxOf(
            readLong("total_items", "total_posts", "items_count", "content_count").toInt(),
            itemsFromBuckets
        )

        return CreatorEngagementSummary(
            totalViews = totalViews,
            uniqueViewers = uniqueViewers,
            totalEngagements = totalEngagements,
            previousPeriodEngagements = prevEng,
            engagementGrowthPercentage = engGrowth,
            hasPreviousPeriodEngagementComparison = hasPrevEng,
            engagementRate = computedEngagementRate,
            totalPlays = totalPlays,
            totalCompletions = totalCompletions,
            completionRate = completionRate.toFloat(),
            avgWatchSeconds = avgWatchSeconds,
            totalWatchSeconds = totalWatchSeconds,
            totalImageOpens = totalImageOpens,
            totalClicks = totalClicks,
            totalReactions = totalReactions,
            totalComments = totalComments,
            totalShares = totalShares,
            totalSaves = totalSaves,
            videoViews = videoViews,
            photoViews = photoViews,
            storyViews = storyViews,
            musicViews = musicViews,
            otherPostViews = otherViews,
            dailyEngagements = dailyEngPoints,
            dailyViews = dailyViewPoints,
            mediaTypeBreakdown = mediaBreakdown,
            interactionTypeBreakdown = interactionBreakdown,
            followingTypeBreakdown = followingBreakdown,
            hasEngagementFollowerSplit = hasFollowerSplit,
            engagementFollowersPercentage = engFollowersPct,
            engagementNonFollowersPercentage = engNonFollowersPct,
            topCountries = countries,
            genderBreakdown = genders,
            ageBreakdown = ages,
            totalItemsTracked = totalItems
        )
    }

    /**
     * Aggregates strictly live analytics across all posts & stories owned by userId
     * via GET /api/analytics?content_type=...&content_id=... and merges live GET /api/analytics?summary=1.
     * Never fabricates views, engagements, growth comparisons, countries, genders, ages, or follower splits.
     */
    private suspend fun aggregateFromLiveUserContent(
        userId: Long,
        period: AnalyticsTimePeriod,
        token: String?,
        cachedPosts: List<Post>,
        liveFollowersCount: Int,
        engagementSummary: CreatorEngagementSummary?
    ): GlobalAnalytics {
        // Fetch live user posts directly and merge with any already-loaded owned posts
        val remoteUserPosts = try {
            PostsApiService.fetchUserPosts(userId = userId, viewerId = userId)
        } catch (_: Exception) {
            emptyList()
        }
        val mergedById = LinkedHashMap<Long, Post>()
        for (p in remoteUserPosts) {
            if (p.author.id == userId || p.userId == userId) mergedById[p.id] = p
        }
        for (p in cachedPosts) {
            if ((p.author.id == userId || p.userId == userId) && !mergedById.containsKey(p.id)) {
                mergedById[p.id] = p
            }
        }
        val targetPosts = mergedById.values.toList()

        // Build exact daily date skeleton for the selected period (all initialized to 0L)
        val (periodLabel, dateOrder, dailyViewBuckets, windowStartIso, prevWindowStartIso) = buildPeriodBuckets(period)
        val dailyEngBuckets = LinkedHashMap<String, Long>().apply {
            dateOrder.forEach { put(it, 0L) }
        }
        val todayIso = dateOrder.lastOrNull().orEmpty()

        var totalViewsSum = 0L
        var uniqueViewersSum = 0L
        var previousPeriodViewsSum = 0L
        var hasPrevPeriodViewsData = false
        var videoViewsSum = 0L
        var photoViewsSum = 0L
        var storyViewsSum = 0L
        var otherPostViewsSum = 0L

        // Live Engagement accumulators from post_analytics + unified /api/analytics
        var totalEngagementsSum = 0L
        var previousPeriodEngagementsSum = 0L
        var hasPrevPeriodEngData = false
        var totalPlaysSum = 0L
        var totalCompletionsSum = 0L
        var totalWatchSecondsSum = 0.0
        var totalImageOpensSum = 0L
        var totalClicksSum = 0L
        var totalReactionsSum = 0L
        var totalCommentsSum = 0L
        var totalSharesSum = 0L
        var totalSavesSum = 0L
        val mediaEngCounts = LinkedHashMap<String, Long>()

        val countryViewsMap = mutableMapOf<String, Long>()
        val genderViewsMap = mutableMapOf<String, Long>()
        val ageWeightedMap = mutableMapOf<String, Double>()
        var ageWeightTotal = 0.0
        var followerViewsSum = 0L
        var nonFollowerViewsSum = 0L
        var hasFollowerSplit = false

        for (p in targetPosts) {
            val aObj = fetchPostAnalytics(p.id, userId, token) ?: continue
            val postTotalViews = aObj.optLong("total_views", 0L).coerceAtLeast(0L)
            val postUniqueViewers = aObj.optLong("unique_viewers", 0L).coerceAtLeast(0L)
            val postDateIso = parseIsoDate(p.createdAt)

            // 1. Live daily_views breakdown if returned by endpoint
            val postDailyArr = aObj.optJSONArray("daily_views")
            var postViewsInPeriod = 0L
            if (postDailyArr != null && postDailyArr.length() > 0) {
                for (i in 0 until postDailyArr.length()) {
                    val item = postDailyArr.optJSONObject(i) ?: continue
                    val dIso = item.optString("date", "").take(10)
                    val v = item.optLong("views", 0L).coerceAtLeast(0L)
                    if (dIso.length == 10 && v > 0L) {
                        when {
                            period == AnalyticsTimePeriod.ALL_TIME || dIso >= windowStartIso -> {
                                postViewsInPeriod += v
                                val bk = if (dailyViewBuckets.containsKey(dIso)) dIso else todayIso
                                if (bk.isNotBlank()) dailyViewBuckets[bk] = (dailyViewBuckets[bk] ?: 0L) + v
                            }
                            dIso >= prevWindowStartIso && dIso < windowStartIso -> {
                                previousPeriodViewsSum += v
                                hasPrevPeriodViewsData = true
                            }
                        }
                    }
                }
            } else if (postTotalViews > 0L) {
                when {
                    period == AnalyticsTimePeriod.ALL_TIME || postDateIso == null || postDateIso >= windowStartIso -> {
                        postViewsInPeriod = postTotalViews
                        val bk = if (postDateIso != null && dailyViewBuckets.containsKey(postDateIso)) postDateIso else todayIso
                        if (bk.isNotBlank()) dailyViewBuckets[bk] = (dailyViewBuckets[bk] ?: 0L) + postTotalViews
                    }
                    postDateIso >= prevWindowStartIso && postDateIso < windowStartIso -> {
                        previousPeriodViewsSum += postTotalViews
                        hasPrevPeriodViewsData = true
                    }
                }
            }

            totalViewsSum += postViewsInPeriod
            if (postViewsInPeriod > 0L) {
                uniqueViewersSum += postUniqueViewers
                when (classifyPostFormat(p)) {
                    PostViewFormat.VIDEO -> videoViewsSum += postViewsInPeriod
                    PostViewFormat.PHOTO -> photoViewsSum += postViewsInPeriod
                    PostViewFormat.OTHER -> otherPostViewsSum += postViewsInPeriod
                }
            }

            // 2. Live post_analytics engagement columns
            val pPlays = aObj.optLong("total_plays", 0L).coerceAtLeast(0L)
            val pCompletions = aObj.optLong("total_completions", 0L).coerceAtLeast(0L)
            val pWatchSec = aObj.optDouble("total_watch_seconds", 0.0).let { if (it.isNaN()) 0.0 else it.coerceAtLeast(0.0) }
            val pImageOpens = aObj.optLong("total_image_opens", 0L).coerceAtLeast(0L)
            val pClicks = aObj.optLong("total_clicks", 0L).coerceAtLeast(0L)
            val pReactions = aObj.optLong("total_reactions", 0L).coerceAtLeast(0L)
            val pComments = aObj.optLong("total_comments", 0L).coerceAtLeast(0L)
            val pShares = aObj.optLong("total_shares", 0L).coerceAtLeast(0L)
            val pSaves = aObj.optLong("total_saves", 0L).coerceAtLeast(0L)
            val pTotalEng = if (aObj.has("total_engagements")) {
                aObj.optLong("total_engagements", 0L).coerceAtLeast(0L)
            } else {
                pReactions + pComments + pShares + pSaves + pImageOpens + pClicks + pPlays
            }

            val postEngDailyArr = aObj.optJSONArray("daily_engagements")
            var postEngInPeriod = 0L
            if (postEngDailyArr != null && postEngDailyArr.length() > 0) {
                for (i in 0 until postEngDailyArr.length()) {
                    val item = postEngDailyArr.optJSONObject(i) ?: continue
                    val dIso = item.optString("date", "").take(10)
                    val ev = item.optLong("engagements", item.optLong("total_engagements", item.optLong("count", 0L))).coerceAtLeast(0L)
                    if (dIso.length == 10 && ev > 0L) {
                        when {
                            period == AnalyticsTimePeriod.ALL_TIME || dIso >= windowStartIso -> {
                                postEngInPeriod += ev
                                val bk = if (dailyEngBuckets.containsKey(dIso)) dIso else todayIso
                                if (bk.isNotBlank()) dailyEngBuckets[bk] = (dailyEngBuckets[bk] ?: 0L) + ev
                            }
                            dIso >= prevWindowStartIso && dIso < windowStartIso -> {
                                previousPeriodEngagementsSum += ev
                                hasPrevPeriodEngData = true
                            }
                        }
                    }
                }
            } else if (pTotalEng > 0L) {
                when {
                    period == AnalyticsTimePeriod.ALL_TIME || postDateIso == null || postDateIso >= windowStartIso -> {
                        postEngInPeriod = pTotalEng
                        val bk = if (postDateIso != null && dailyEngBuckets.containsKey(postDateIso)) postDateIso else todayIso
                        if (bk.isNotBlank()) dailyEngBuckets[bk] = (dailyEngBuckets[bk] ?: 0L) + pTotalEng
                    }
                    postDateIso >= prevWindowStartIso && postDateIso < windowStartIso -> {
                        previousPeriodEngagementsSum += pTotalEng
                        hasPrevPeriodEngData = true
                    }
                }
            }

            val isInActivePeriod = period == AnalyticsTimePeriod.ALL_TIME || postDateIso == null || postDateIso >= windowStartIso
            if (isInActivePeriod) {
                totalEngagementsSum += postEngInPeriod
                totalPlaysSum += pPlays
                totalCompletionsSum += pCompletions
                totalWatchSecondsSum += pWatchSec
                totalImageOpensSum += pImageOpens
                totalClicksSum += pClicks
                totalReactionsSum += pReactions
                totalCommentsSum += pComments
                totalSharesSum += pShares
                totalSavesSum += pSaves
                if (postEngInPeriod > 0L) {
                    val kindLabel = resolvePostMediaCategoryLabel(p, aObj.optString("content_kind", ""))
                    mediaEngCounts[kindLabel] = (mediaEngCounts[kindLabel] ?: 0L) + postEngInPeriod
                }
            }

            // 3. Live countries (supports both `countries` array and `country_json` string from post_analytics)
            val cArr = aObj.optJSONArray("countries") ?: parseJsonArrayString(aObj.optString("country_json", ""))
            if (cArr != null && cArr.length() > 0) {
                for (i in 0 until cArr.length()) {
                    val item = cArr.optJSONObject(i) ?: continue
                    val code = item.optString("code", "").trim().uppercase(Locale.ROOT)
                    val v = item.optLong("views", 0L)
                    if (code.isNotBlank() && v > 0L) {
                        countryViewsMap[code] = (countryViewsMap[code] ?: 0L) + v
                    }
                }
            } else {
                val topC = aObj.optString("top_country", "").trim().uppercase(Locale.ROOT)
                if (topC.isNotBlank() && topC != "NULL" && postViewsInPeriod > 0L) {
                    countryViewsMap[topC] = (countryViewsMap[topC] ?: 0L) + postViewsInPeriod
                }
            }

            // 4. Live genders (supports both `genders` array and `gender_json` string from post_analytics)
            val gArr = aObj.optJSONArray("genders") ?: parseJsonArrayString(aObj.optString("gender_json", ""))
            if (gArr != null && gArr.length() > 0) {
                for (i in 0 until gArr.length()) {
                    val item = gArr.optJSONObject(i) ?: continue
                    val g = item.optString("gender", "").trim().replaceFirstChar { it.uppercase() }
                    val v = item.optLong("views", 0L)
                    if (g.isNotBlank() && v > 0L) {
                        genderViewsMap[g] = (genderViewsMap[g] ?: 0L) + v
                    }
                }
            } else if (postViewsInPeriod > 0L) {
                val malePct = aObj.optDouble("male_pct", 0.0)
                val femalePct = aObj.optDouble("female_pct", 0.0)
                val otherPct = aObj.optDouble("other_pct", 0.0)
                val unknownPct = aObj.optDouble("unknown_pct", 0.0)
                if (malePct > 0.0) genderViewsMap["Male"] = (genderViewsMap["Male"] ?: 0L) + (postViewsInPeriod * malePct / 100.0).toLong().coerceAtLeast(1L)
                if (femalePct > 0.0) genderViewsMap["Female"] = (genderViewsMap["Female"] ?: 0L) + (postViewsInPeriod * femalePct / 100.0).toLong().coerceAtLeast(1L)
                if (otherPct > 0.0) genderViewsMap["Other"] = (genderViewsMap["Other"] ?: 0L) + (postViewsInPeriod * otherPct / 100.0).toLong().coerceAtLeast(1L)
                if (unknownPct > 0.0) genderViewsMap["Unknown"] = (genderViewsMap["Unknown"] ?: 0L) + (postViewsInPeriod * unknownPct / 100.0).toLong().coerceAtLeast(1L)
            }

            // 5. Live ages (ONLY if endpoint provides real age breakdown)
            val ageArr = aObj.optJSONArray("ages") ?: aObj.optJSONArray("age_groups") ?: aObj.optJSONArray("age_breakdown")
            if (ageArr != null && ageArr.length() > 0 && postViewsInPeriod > 0L) {
                for (i in 0 until ageArr.length()) {
                    val item = ageArr.optJSONObject(i) ?: continue
                    val group = item.optString("age_group", item.optString("group", item.optString("range", ""))).trim()
                    val pct = item.optDouble("pct", item.optDouble("percentage", -1.0))
                    if (group.isNotBlank() && pct >= 0.0) {
                        ageWeightedMap[group] = (ageWeightedMap[group] ?: 0.0) + pct * postViewsInPeriod.toDouble()
                    }
                }
                ageWeightTotal += postViewsInPeriod.toDouble()
            }

            // 6. Live followers vs non-followers split (ONLY if endpoint explicitly returns it)
            if (aObj.has("followers_views") || aObj.has("non_followers_views")) {
                val fv = aObj.optLong("followers_views", 0L).coerceAtLeast(0L)
                val nfv = aObj.optLong("non_followers_views", 0L).coerceAtLeast(0L)
                if (fv + nfv > 0L) {
                    followerViewsSum += fv
                    nonFollowerViewsSum += nfv
                    hasFollowerSplit = true
                }
            } else if ((aObj.has("followers_pct") || aObj.has("non_followers_pct")) && postViewsInPeriod > 0L) {
                val fPct = aObj.optDouble("followers_pct", -1.0)
                val nfPct = aObj.optDouble("non_followers_pct", -1.0)
                if (fPct >= 0.0 || nfPct >= 0.0) {
                    val safeF = if (fPct >= 0.0) fPct else (100.0 - nfPct).coerceIn(0.0, 100.0)
                    val safeNf = if (nfPct >= 0.0) nfPct else (100.0 - safeF).coerceIn(0.0, 100.0)
                    followerViewsSum += Math.round(postViewsInPeriod * safeF / 100.0)
                    nonFollowerViewsSum += Math.round(postViewsInPeriod * safeNf / 100.0)
                    hasFollowerSplit = true
                }
            }
        }

        // Also aggregate live views & engagements from the user's active stories
        var trackedStoriesCount = 0
        try {
            val myStories = StoriesApiService.fetchStories(viewerId = userId, forceRefresh = false)
                .filter { it.author.id == userId }
            trackedStoriesCount = myStories.size
            for (story in myStories) {
                val storyJson = fetchContentAnalytics("story", story.id, userId, token)
                val sAnalytics = if (storyJson == null) StoriesApiService.fetchAnalytics(story.id) else null
                val sViews = storyJson?.optLong("total_views", 0L)?.coerceAtLeast(0L)
                    ?: (sAnalytics?.totalViews ?: 0).toLong().coerceAtLeast(0L)
                val sReactions = storyJson?.optLong("total_reactions", 0L)?.coerceAtLeast(0L) ?: 0L
                val sComments = storyJson?.optLong("total_comments", 0L)?.coerceAtLeast(0L) ?: 0L
                val sShares = storyJson?.optLong("total_shares", 0L)?.coerceAtLeast(0L) ?: 0L
                val sPlays = storyJson?.optLong("total_plays", 0L)?.coerceAtLeast(0L) ?: 0L
                val sClicks = storyJson?.optLong("total_clicks", 0L)?.coerceAtLeast(0L) ?: 0L
                val sEng = storyJson?.optLong("total_engagements", sReactions + sComments + sShares + sPlays + sClicks)?.coerceAtLeast(0L) ?: 0L

                val sDate = parseIsoDate(story.timestamp)
                val inWindow = period == AnalyticsTimePeriod.ALL_TIME || sDate == null || sDate >= windowStartIso
                val inPrevWindow = sDate != null && sDate >= prevWindowStartIso && sDate < windowStartIso

                if (sViews > 0L) {
                    if (inWindow) {
                        storyViewsSum += sViews
                        totalViewsSum += sViews
                        val bk = if (sDate != null && dailyViewBuckets.containsKey(sDate)) sDate else todayIso
                        if (bk.isNotBlank()) dailyViewBuckets[bk] = (dailyViewBuckets[bk] ?: 0L) + sViews
                    } else if (inPrevWindow) {
                        previousPeriodViewsSum += sViews
                        hasPrevPeriodViewsData = true
                    }
                }
                if (sEng > 0L) {
                    if (inWindow) {
                        totalEngagementsSum += sEng
                        totalReactionsSum += sReactions
                        totalCommentsSum += sComments
                        totalSharesSum += sShares
                        totalPlaysSum += sPlays
                        totalClicksSum += sClicks
                        mediaEngCounts["Story"] = (mediaEngCounts["Story"] ?: 0L) + sEng
                        val bk = if (sDate != null && dailyEngBuckets.containsKey(sDate)) sDate else todayIso
                        if (bk.isNotBlank()) dailyEngBuckets[bk] = (dailyEngBuckets[bk] ?: 0L) + sEng
                    } else if (inPrevWindow) {
                        previousPeriodEngagementsSum += sEng
                        hasPrevPeriodEngData = true
                    }
                }
            }
        } catch (_: Exception) {
        }

        val inSdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val outSdf = SimpleDateFormat("MMM d", Locale.US)
        val formatAxisLabel: (String) -> String = { iso ->
            try {
                val d = inSdf.parse(iso)
                if (d != null) outSdf.format(d) else iso
            } catch (_: Exception) {
                iso
            }
        }

        val dailyViewPoints = dateOrder.map { iso ->
            DailyViewsPoint(date = iso, label = formatAxisLabel(iso), views = dailyViewBuckets[iso] ?: 0L)
        }
        val aggregatedDailyEngPoints = dateOrder.map { iso ->
            DailyViewsPoint(date = iso, label = formatAxisLabel(iso), views = dailyEngBuckets[iso] ?: 0L)
        }

        val growthPct = if (hasPrevPeriodViewsData && previousPeriodViewsSum > 0L) {
            ((totalViewsSum - previousPeriodViewsSum).toFloat() / previousPeriodViewsSum.toFloat()) * 100f
        } else if (hasPrevPeriodViewsData && totalViewsSum > 0L) {
            100f
        } else {
            0f
        }

        // Countries
        val totalCountryViews = countryViewsMap.values.sum()
        val countryList = if (totalCountryViews > 0L) {
            countryViewsMap.entries.map { (code, views) ->
                CountryAnalytics(
                    code = code,
                    name = getCountryDisplayName(code),
                    flag = getCountryFlagEmoji(code),
                    views = views,
                    percentage = String.format(Locale.US, "%.1f", (views.toFloat() / totalCountryViews) * 100f).toFloatOrNull() ?: 0f
                )
            }.sortedByDescending { it.views }
        } else {
            engagementSummary?.topCountries.orEmpty()
        }

        // Genders
        val totalGenderViews = genderViewsMap.values.sum()
        val genderList = if (totalGenderViews > 0L) {
            listOf("Male", "Female", "Other", "Unknown").mapNotNull { gName ->
                val v = genderViewsMap[gName] ?: 0L
                val pct = String.format(Locale.US, "%.1f", (v.toFloat() / totalGenderViews) * 100f).toFloatOrNull() ?: 0f
                if (v > 0L) GenderAnalytics(gender = gName, views = v, percentage = pct) else null
            }
        } else {
            engagementSummary?.genderBreakdown.orEmpty()
        }

        // Ages
        val ageList = if (ageWeightTotal > 0.0 && ageWeightedMap.isNotEmpty()) {
            ageWeightedMap.entries.map { (group, weightedSum) ->
                val pct = (weightedSum / ageWeightTotal).toFloat().coerceIn(0f, 100f)
                AgeDemographicAnalytics(ageGroup = group, percentage = pct)
            }
        } else {
            engagementSummary?.ageBreakdown.orEmpty()
        }

        // Audience follower split
        val (audFollowersPct, audNonFollowersPct) = if (hasFollowerSplit && (followerViewsSum + nonFollowerViewsSum) > 0L) {
            val totalSplit = (followerViewsSum + nonFollowerViewsSum).toFloat()
            Pair((followerViewsSum.toFloat() / totalSplit) * 100f, (nonFollowerViewsSum.toFloat() / totalSplit) * 100f)
        } else {
            Pair(engagementSummary?.engagementFollowersPercentage, engagementSummary?.engagementNonFollowersPercentage)
        }

        // Build per-item aggregated Engagement breakdowns
        val aggregatedInteractionCounts = LinkedHashMap<String, Long>().apply {
            if (totalReactionsSum > 0L) put("Reactions & Likes", totalReactionsSum)
            if (totalCommentsSum > 0L) put("Comments", totalCommentsSum)
            if (totalSharesSum > 0L) put("Shares", totalSharesSum)
            if (totalPlaysSum > 0L) put("Plays", totalPlaysSum)
            if (totalImageOpensSum > 0L) put("Image Opens", totalImageOpensSum)
            if (totalClicksSum > 0L) put("Clicks", totalClicksSum)
            if (totalSavesSum > 0L) put("Saves", totalSavesSum)
        }

        val aggregatedAvgWatch = if (totalPlaysSum > 0L && totalWatchSecondsSum > 0.0) {
            totalWatchSecondsSum / totalPlaysSum.toDouble()
        } else 0.0
        val aggregatedCompletionRate = if (totalPlaysSum > 0L && totalCompletionsSum > 0L) {
            ((totalCompletionsSum.toDouble() / totalPlaysSum.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
        } else 0f
        val aggregatedEngRate = if (totalViewsSum > 0L && totalEngagementsSum > 0L) {
            ((totalEngagementsSum.toDouble() / totalViewsSum.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
        } else 0f
        val aggregatedEngGrowth = if (hasPrevPeriodEngData && previousPeriodEngagementsSum > 0L) {
            ((totalEngagementsSum - previousPeriodEngagementsSum).toFloat() / previousPeriodEngagementsSum.toFloat()) * 100f
        } else if (hasPrevPeriodEngData && totalEngagementsSum > 0L) {
            100f
        } else 0f

        val baseAnalytics = GlobalAnalytics(
            totalViews = totalViewsSum,
            previousPeriodViews = previousPeriodViewsSum,
            growthPercentage = growthPct,
            hasPreviousPeriodViewsComparison = hasPrevPeriodViewsData,
            periodLabel = periodLabel,
            dailyViews = dailyViewPoints,
            videoViews = videoViewsSum,
            photoViews = photoViewsSum,
            storyViews = storyViewsSum,
            musicViews = 0L,
            otherPostViews = otherPostViewsSum,
            hasFormatBreakdown = (videoViewsSum + photoViewsSum + storyViewsSum + otherPostViewsSum) > 0L,
            liveFollowersCount = liveFollowersCount,
            estimatedEarningsUsd = 0.0,
            totalEngagements = totalEngagementsSum,
            previousPeriodEngagements = previousPeriodEngagementsSum,
            engagementGrowthPercentage = aggregatedEngGrowth,
            hasPreviousPeriodEngagementComparison = hasPrevPeriodEngData,
            engagementRate = aggregatedEngRate,
            uniqueViewers = uniqueViewersSum,
            totalPlays = totalPlaysSum,
            totalCompletions = totalCompletionsSum,
            completionRate = aggregatedCompletionRate,
            avgWatchSeconds = aggregatedAvgWatch,
            totalWatchSeconds = totalWatchSecondsSum,
            totalImageOpens = totalImageOpensSum,
            totalClicks = totalClicksSum,
            totalReactions = totalReactionsSum,
            totalComments = totalCommentsSum,
            totalShares = totalSharesSum,
            totalSaves = totalSavesSum,
            dailyEngagements = aggregatedDailyEngPoints,
            mediaTypeBreakdown = buildPercentageBreakdown(mediaEngCounts, audFollowersPct, audNonFollowersPct),
            interactionTypeBreakdown = buildPercentageBreakdown(aggregatedInteractionCounts, audFollowersPct, audNonFollowersPct),
            followingTypeBreakdown = buildFollowingBreakdown(audFollowersPct, audNonFollowersPct),
            hasEngagementFollowerSplit = audFollowersPct != null && audNonFollowersPct != null,
            engagementFollowersPercentage = audFollowersPct,
            engagementNonFollowersPercentage = audNonFollowersPct,
            topCountries = countryList,
            genderBreakdown = genderList,
            ageBreakdown = ageList,
            hasAudienceFollowerSplit = audFollowersPct != null && audNonFollowersPct != null,
            audienceFollowersPercentage = audFollowersPct,
            audienceNonFollowersPercentage = audNonFollowersPct,
            totalPostsTracked = targetPosts.size + trackedStoriesCount
        )

        return if (engagementSummary != null) {
            mergeEngagementSummary(baseAnalytics, engagementSummary, period)
        } else {
            baseAnalytics
        }
    }

    internal fun parseOverviewJson(
        root: JSONObject,
        period: AnalyticsTimePeriod,
        liveFollowersCount: Int = 0,
        engagementSummary: CreatorEngagementSummary? = null
    ): GlobalAnalytics {
        val rawTotalViews = root.optLong("total_views", 0L).coerceAtLeast(0L)
        val rawHasPrev = root.has("previous_period_views") || root.has("growth_pct")
        val rawPrevViews = root.optLong("previous_period_views", 0L).coerceAtLeast(0L)
        val rawGrowth = if (root.has("growth_pct")) {
            root.optDouble("growth_pct", 0.0).toFloat()
        } else if (rawHasPrev && rawPrevViews > 0L) {
            ((rawTotalViews - rawPrevViews).toFloat() / rawPrevViews.toFloat()) * 100f
        } else {
            0f
        }

        val (periodLabel, dateOrder, dailyBuckets, windowStartIso, prevWindowStartIso) = buildPeriodBuckets(period)
        val inSdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val outSdf = SimpleDateFormat("MMM d", Locale.US)
        val formatAxisLabel: (String) -> String = { iso ->
            try {
                val date = inSdf.parse(iso.take(10))
                if (date != null) outSdf.format(date) else iso
            } catch (_: Exception) {
                iso
            }
        }

        // Parse live daily_views directly and aggregate by normalized yyyy-MM-dd key
        val rawDailyList = mutableListOf<DailyViewsPoint>()
        val rawDailyByDate = LinkedHashMap<String, Long>()
        val dArr = root.optJSONArray("daily_views")
        if (dArr != null && dArr.length() > 0) {
            for (i in 0 until dArr.length()) {
                val item = dArr.optJSONObject(i) ?: continue
                val dRaw = item.optString("date", "").trim()
                val dIso = parseIsoDate(dRaw) ?: dRaw.take(10)
                val v = item.optLong("views", 0L).coerceAtLeast(0L)
                rawDailyList.add(DailyViewsPoint(date = dIso, label = formatAxisLabel(dIso), views = v))
                if (dIso.length == 10) {
                    rawDailyByDate[dIso] = (rawDailyByDate[dIso] ?: 0L) + v
                }
            }
        }

        val hasDatesBeforeWindow = period != AnalyticsTimePeriod.ALL_TIME &&
            rawDailyByDate.keys.any { it < windowStartIso }

        val finalDaily = when {
            period == AnalyticsTimePeriod.ALL_TIME && rawDailyList.isNotEmpty() -> {
                rawDailyList.sortedBy { it.date }
            }
            rawDailyByDate.isNotEmpty() -> {
                dateOrder.map { iso ->
                    DailyViewsPoint(
                        date = iso,
                        label = formatAxisLabel(iso),
                        views = rawDailyByDate[iso] ?: 0L
                    )
                }
            }
            rawDailyList.isNotEmpty() -> rawDailyList
            else -> {
                val lastIso = dateOrder.lastOrNull()
                dateOrder.map { iso ->
                    val v = if (iso == lastIso) rawTotalViews else (dailyBuckets[iso] ?: 0L)
                    DailyViewsPoint(date = iso, label = formatAxisLabel(iso), views = v)
                }
            }
        }

        val totalViews: Long
        val prevViews: Long
        val hasPrev: Boolean
        val growth: Float
        if (hasDatesBeforeWindow) {
            totalViews = finalDaily.sumOf { it.views }
            val prevEntries = rawDailyByDate.entries.filter { (dIso, _) ->
                dIso >= prevWindowStartIso && dIso < windowStartIso
            }
            if (prevEntries.isNotEmpty()) {
                prevViews = prevEntries.sumOf { it.value }
                hasPrev = true
                growth = when {
                    prevViews > 0L -> ((totalViews - prevViews).toFloat() / prevViews.toFloat()) * 100f
                    totalViews > 0L -> 100f
                    else -> 0f
                }
            } else {
                prevViews = 0L
                hasPrev = false
                growth = 0f
            }
        } else {
            totalViews = rawTotalViews
            prevViews = rawPrevViews
            hasPrev = rawHasPrev
            growth = rawGrowth
        }

        // Format breakdown (ONLY if provided by API)
        val fmtObj = root.optJSONObject("format_breakdown")
        val rawHasFormat = fmtObj != null || root.has("video_views") || root.has("photo_views") || root.has("story_views") || root.has("music_views")
        val rawVideoViews = fmtObj?.optLong("videos", fmtObj.optLong("video_views", 0L)) ?: root.optLong("video_views", 0L)
        val rawPhotoViews = fmtObj?.optLong("photos", fmtObj.optLong("photo_views", 0L)) ?: root.optLong("photo_views", 0L)
        val rawStoryViews = fmtObj?.optLong("stories", fmtObj.optLong("story_views", 0L)) ?: root.optLong("story_views", 0L)
        val rawMusicViews = fmtObj?.optLong("music", fmtObj.optLong("songs", fmtObj.optLong("music_views", 0L))) ?: root.optLong("music_views", 0L)
        val rawOtherViews = fmtObj?.optLong("other", fmtObj.optLong("other_views", 0L)) ?: root.optLong("other_views", 0L)
        val formatScaleClear = hasDatesBeforeWindow && totalViews == 0L
        val videoViews = if (formatScaleClear) 0L else rawVideoViews
        val photoViews = if (formatScaleClear) 0L else rawPhotoViews
        val storyViews = if (formatScaleClear) 0L else rawStoryViews
        val musicViews = if (formatScaleClear) 0L else rawMusicViews
        val otherViews = if (formatScaleClear) 0L else rawOtherViews
        val hasFormat = rawHasFormat && !formatScaleClear

        // Live followers & earnings (strictly real)
        val apiFollowers = if (root.has("followers_count")) root.optInt("followers_count", 0) else -1
        val finalFollowers = if (apiFollowers >= 0) maxOf(apiFollowers, liveFollowersCount) else liveFollowersCount
        val estimatedEarnings = when {
            root.has("estimated_earnings") -> root.optDouble("estimated_earnings", 0.0).coerceAtLeast(0.0)
            root.has("earnings") -> root.optDouble("earnings", 0.0).coerceAtLeast(0.0)
            else -> 0.0
        }

        val cList = parseCountriesList(root)
        val gList = parseGendersList(root)
        val ageList = parseAgesList(root)
        val (audFollowersPct, audNonFollowersPct) = parseLiveFollowerSplit(root)

        // Parse any live engagement fields returned directly by /api/analytics/overview (strictly live — zero defaults)
        val overviewEngagement = parseEngagementSummaryJson(root, period)
        val engFollowers = overviewEngagement.engagementFollowersPercentage ?: audFollowersPct
        val engNonFollowers = overviewEngagement.engagementNonFollowersPercentage ?: audNonFollowersPct
        val hasEngFollowerSplit = engFollowers != null && engNonFollowers != null

        val base = GlobalAnalytics(
            totalViews = totalViews,
            previousPeriodViews = prevViews,
            growthPercentage = growth,
            hasPreviousPeriodViewsComparison = hasPrev,
            periodLabel = periodLabel,
            dailyViews = finalDaily,
            videoViews = videoViews.coerceAtLeast(0L),
            photoViews = photoViews.coerceAtLeast(0L),
            storyViews = storyViews.coerceAtLeast(0L),
            musicViews = musicViews.coerceAtLeast(0L),
            otherPostViews = otherViews.coerceAtLeast(0L),
            hasFormatBreakdown = hasFormat,
            liveFollowersCount = finalFollowers,
            estimatedEarningsUsd = estimatedEarnings,
            totalEngagements = overviewEngagement.totalEngagements,
            previousPeriodEngagements = overviewEngagement.previousPeriodEngagements,
            engagementGrowthPercentage = overviewEngagement.engagementGrowthPercentage,
            hasPreviousPeriodEngagementComparison = overviewEngagement.hasPreviousPeriodEngagementComparison,
            engagementRate = overviewEngagement.engagementRate,
            uniqueViewers = overviewEngagement.uniqueViewers,
            totalPlays = overviewEngagement.totalPlays,
            totalCompletions = overviewEngagement.totalCompletions,
            completionRate = overviewEngagement.completionRate,
            avgWatchSeconds = overviewEngagement.avgWatchSeconds,
            totalWatchSeconds = overviewEngagement.totalWatchSeconds,
            totalImageOpens = overviewEngagement.totalImageOpens,
            totalClicks = overviewEngagement.totalClicks,
            totalReactions = overviewEngagement.totalReactions,
            totalComments = overviewEngagement.totalComments,
            totalShares = overviewEngagement.totalShares,
            totalSaves = overviewEngagement.totalSaves,
            dailyEngagements = overviewEngagement.dailyEngagements.ifEmpty {
                buildZeroDailyTimeline(dateOrder, formatAxisLabel, overviewEngagement.totalEngagements)
            },
            mediaTypeBreakdown = overviewEngagement.mediaTypeBreakdown,
            interactionTypeBreakdown = overviewEngagement.interactionTypeBreakdown,
            followingTypeBreakdown = overviewEngagement.followingTypeBreakdown.ifEmpty {
                buildFollowingBreakdown(engFollowers, engNonFollowers)
            },
            hasEngagementFollowerSplit = hasEngFollowerSplit,
            engagementFollowersPercentage = engFollowers,
            engagementNonFollowersPercentage = engNonFollowers,
            topCountries = cList,
            genderBreakdown = gList,
            ageBreakdown = ageList,
            hasAudienceFollowerSplit = audFollowersPct != null && audNonFollowersPct != null,
            audienceFollowersPercentage = audFollowersPct,
            audienceNonFollowersPercentage = audNonFollowersPct,
            totalPostsTracked = root.optInt("total_posts", root.optInt("posts_count", 0))
        )

        return if (engagementSummary != null) {
            mergeEngagementSummary(base, engagementSummary, period)
        } else {
            base
        }
    }

    /**
     * Merges live GET /api/analytics?summary=1 metrics into the base GlobalAnalytics result.
     * Preferring live backend summary totals whenever available ensures the Engagement tab always
     * reflects real backend data across image posts, videos, music, and stories.
     */
    internal fun mergeEngagementSummary(
        base: GlobalAnalytics,
        summary: CreatorEngagementSummary,
        period: AnalyticsTimePeriod
    ): GlobalAnalytics {
        val mergedViews = maxOf(base.totalViews, summary.totalViews)
        val mergedEngagements = if (summary.totalEngagements > 0L || base.totalEngagements == 0L) {
            maxOf(summary.totalEngagements, base.totalEngagements)
        } else {
            base.totalEngagements
        }

        val mergedPlays = maxOf(base.totalPlays, summary.totalPlays)
        val mergedCompletions = maxOf(base.totalCompletions, summary.totalCompletions)
        val mergedWatchSeconds = maxOf(base.totalWatchSeconds, summary.totalWatchSeconds)
        val mergedImageOpens = maxOf(base.totalImageOpens, summary.totalImageOpens)
        val mergedClicks = maxOf(base.totalClicks, summary.totalClicks)
        val mergedReactions = maxOf(base.totalReactions, summary.totalReactions)
        val mergedComments = maxOf(base.totalComments, summary.totalComments)
        val mergedShares = maxOf(base.totalShares, summary.totalShares)
        val mergedSaves = maxOf(base.totalSaves, summary.totalSaves)
        val mergedUniqueViewers = maxOf(base.uniqueViewers, summary.uniqueViewers)

        val mergedAvgWatch = when {
            summary.avgWatchSeconds > 0.0 -> summary.avgWatchSeconds
            base.avgWatchSeconds > 0.0 -> base.avgWatchSeconds
            mergedPlays > 0L && mergedWatchSeconds > 0.0 -> mergedWatchSeconds / mergedPlays.toDouble()
            else -> 0.0
        }
        val mergedCompletionRate = when {
            summary.completionRate > 0f -> summary.completionRate
            base.completionRate > 0f -> base.completionRate
            mergedPlays > 0L && mergedCompletions > 0L -> ((mergedCompletions.toDouble() / mergedPlays.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
            else -> 0f
        }
        val mergedEngRate = when {
            summary.engagementRate > 0f -> summary.engagementRate
            mergedViews > 0L && mergedEngagements > 0L -> ((mergedEngagements.toDouble() / mergedViews.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
            else -> base.engagementRate
        }

        val hasPrevEng = summary.hasPreviousPeriodEngagementComparison || base.hasPreviousPeriodEngagementComparison
        val prevEng = if (summary.hasPreviousPeriodEngagementComparison) summary.previousPeriodEngagements else base.previousPeriodEngagements
        val engGrowth = if (summary.hasPreviousPeriodEngagementComparison) summary.engagementGrowthPercentage else base.engagementGrowthPercentage

        val engFollowers = summary.engagementFollowersPercentage ?: base.engagementFollowersPercentage
        val engNonFollowers = summary.engagementNonFollowersPercentage ?: base.engagementNonFollowersPercentage
        val hasEngSplit = engFollowers != null && engNonFollowers != null

        val mergedDailyEng = when {
            summary.dailyEngagements.isNotEmpty() -> summary.dailyEngagements
            base.dailyEngagements.any { it.views > 0L } -> base.dailyEngagements
            else -> {
                val skeleton = buildPeriodBuckets(period)
                val inSdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                val outSdf = SimpleDateFormat("MMM d", Locale.US)
                buildZeroDailyTimeline(
                    orderedDates = skeleton.orderedDates,
                    formatLabel = { iso ->
                        try {
                            inSdf.parse(iso)?.let { outSdf.format(it) } ?: iso
                        } catch (_: Exception) {
                            iso
                        }
                    },
                    latestTotal = mergedEngagements
                )
            }
        }

        val mergedMediaBreakdown = when {
            summary.mediaTypeBreakdown.isNotEmpty() -> summary.mediaTypeBreakdown
            else -> base.mediaTypeBreakdown
        }

        val mergedInteractionBreakdown = when {
            summary.interactionTypeBreakdown.isNotEmpty() -> summary.interactionTypeBreakdown
            base.interactionTypeBreakdown.isNotEmpty() -> base.interactionTypeBreakdown
            else -> {
                val counts = LinkedHashMap<String, Long>().apply {
                    if (mergedReactions > 0L) put("Reactions & Likes", mergedReactions)
                    if (mergedComments > 0L) put("Comments", mergedComments)
                    if (mergedShares > 0L) put("Shares", mergedShares)
                    if (mergedPlays > 0L) put("Plays", mergedPlays)
                    if (mergedImageOpens > 0L) put("Image Opens", mergedImageOpens)
                    if (mergedClicks > 0L) put("Clicks", mergedClicks)
                    if (mergedSaves > 0L) put("Saves", mergedSaves)
                }
                buildPercentageBreakdown(counts, engFollowers, engNonFollowers)
            }
        }

        val mergedFollowingBreakdown = when {
            summary.followingTypeBreakdown.isNotEmpty() -> summary.followingTypeBreakdown
            base.followingTypeBreakdown.isNotEmpty() -> base.followingTypeBreakdown
            else -> buildFollowingBreakdown(engFollowers, engNonFollowers)
        }

        val mergedVideoViews = maxOf(base.videoViews, summary.videoViews)
        val mergedPhotoViews = maxOf(base.photoViews, summary.photoViews)
        val mergedStoryViews = maxOf(base.storyViews, summary.storyViews)
        val mergedMusicViews = maxOf(base.musicViews, summary.musicViews)
        val mergedOtherViews = maxOf(base.otherPostViews, summary.otherPostViews)
        val mergedHasFormat = base.hasFormatBreakdown ||
            (mergedVideoViews + mergedPhotoViews + mergedStoryViews + mergedMusicViews + mergedOtherViews) > 0L

        return base.copy(
            totalViews = mergedViews,
            dailyViews = if (base.dailyViews.any { it.views > 0L } || summary.dailyViews.isEmpty()) base.dailyViews else summary.dailyViews,
            videoViews = mergedVideoViews,
            photoViews = mergedPhotoViews,
            storyViews = mergedStoryViews,
            musicViews = mergedMusicViews,
            otherPostViews = mergedOtherViews,
            hasFormatBreakdown = mergedHasFormat,
            totalEngagements = mergedEngagements,
            previousPeriodEngagements = prevEng,
            engagementGrowthPercentage = engGrowth,
            hasPreviousPeriodEngagementComparison = hasPrevEng,
            engagementRate = mergedEngRate,
            uniqueViewers = mergedUniqueViewers,
            totalPlays = mergedPlays,
            totalCompletions = mergedCompletions,
            completionRate = mergedCompletionRate,
            avgWatchSeconds = mergedAvgWatch,
            totalWatchSeconds = mergedWatchSeconds,
            totalImageOpens = mergedImageOpens,
            totalClicks = mergedClicks,
            totalReactions = mergedReactions,
            totalComments = mergedComments,
            totalShares = mergedShares,
            totalSaves = mergedSaves,
            dailyEngagements = mergedDailyEng,
            mediaTypeBreakdown = mergedMediaBreakdown,
            interactionTypeBreakdown = mergedInteractionBreakdown,
            followingTypeBreakdown = mergedFollowingBreakdown,
            hasEngagementFollowerSplit = hasEngSplit,
            engagementFollowersPercentage = engFollowers,
            engagementNonFollowersPercentage = engNonFollowers,
            topCountries = if (base.topCountries.isNotEmpty()) base.topCountries else summary.topCountries,
            genderBreakdown = if (base.genderBreakdown.isNotEmpty()) base.genderBreakdown else summary.genderBreakdown,
            ageBreakdown = if (base.ageBreakdown.isNotEmpty()) base.ageBreakdown else summary.ageBreakdown,
            totalPostsTracked = maxOf(base.totalPostsTracked, summary.totalItemsTracked)
        )
    }

    private fun parseDailyTimelineArray(
        arr: JSONArray?,
        period: AnalyticsTimePeriod,
        valueKeys: List<String>
    ): List<DailyViewsPoint> {
        if (arr == null || arr.length() == 0) return emptyList()
        val skeleton = buildPeriodBuckets(period)
        val inSdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val outSdf = SimpleDateFormat("MMM d", Locale.US)
        val formatAxisLabel: (String) -> String = { iso ->
            try {
                inSdf.parse(iso.take(10))?.let { outSdf.format(it) } ?: iso
            } catch (_: Exception) {
                iso
            }
        }

        val rawList = mutableListOf<DailyViewsPoint>()
        val byDate = LinkedHashMap<String, Long>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val dRaw = item.optString("date", item.optString("day", "")).trim()
            val dIso = parseIsoDate(dRaw) ?: dRaw.take(10)
            var v = 0L
            for (k in valueKeys) {
                if (item.has(k) && !item.isNull(k)) {
                    v = item.optLong(k, 0L).coerceAtLeast(0L)
                    break
                }
            }
            rawList.add(DailyViewsPoint(date = dIso, label = formatAxisLabel(dIso), views = v))
            if (dIso.length == 10) {
                byDate[dIso] = (byDate[dIso] ?: 0L) + v
            }
        }

        return when {
            period == AnalyticsTimePeriod.ALL_TIME && rawList.isNotEmpty() -> rawList.sortedBy { it.date }
            byDate.isNotEmpty() -> skeleton.orderedDates.map { iso ->
                DailyViewsPoint(date = iso, label = formatAxisLabel(iso), views = byDate[iso] ?: 0L)
            }
            else -> rawList
        }
    }

    private fun buildZeroDailyTimeline(
        orderedDates: List<String>,
        formatLabel: (String) -> String,
        latestTotal: Long
    ): List<DailyViewsPoint> {
        val lastIso = orderedDates.lastOrNull()
        return orderedDates.map { iso ->
            val v = if (iso == lastIso) latestTotal.coerceAtLeast(0L) else 0L
            DailyViewsPoint(date = iso, label = formatLabel(iso), views = v)
        }
    }

    private fun buildPercentageBreakdown(
        counts: Map<String, Long>,
        followersPct: Float?,
        nonFollowersPct: Float?
    ): List<EngagementItem> {
        val positive = counts.filterValues { it > 0L }
        val total = positive.values.sum()
        if (total <= 0L) return emptyList()
        return positive.entries
            .sortedByDescending { it.value }
            .map { (title, count) ->
                val rawPct = (count.toDouble() / total.toDouble()) * 100.0
                val roundedPct = ((rawPct * 10.0).roundToInt() / 10.0).toFloat().coerceIn(0f, 100f)
                EngagementItem(
                    title = title,
                    percentage = roundedPct,
                    count = count,
                    followersPercentage = followersPct,
                    nonFollowersPercentage = nonFollowersPct
                )
            }
    }

    private fun buildFollowingBreakdown(
        followersPct: Float?,
        nonFollowersPct: Float?
    ): List<EngagementItem> {
        if (followersPct == null || nonFollowersPct == null) return emptyList()
        val items = mutableListOf<EngagementItem>()
        if (followersPct > 0f) {
            items.add(
                EngagementItem(
                    title = "Followers",
                    percentage = followersPct,
                    followersPercentage = 100f,
                    nonFollowersPercentage = 0f
                )
            )
        }
        if (nonFollowersPct > 0f) {
            items.add(
                EngagementItem(
                    title = "Non-followers",
                    percentage = nonFollowersPct,
                    followersPercentage = 0f,
                    nonFollowersPercentage = 100f
                )
            )
        }
        return items.sortedByDescending { it.percentage }
    }

    private fun parseCountriesList(root: JSONObject): List<CountryAnalytics> {
        val cList = mutableListOf<CountryAnalytics>()
        val cArr = root.optJSONArray("countries") ?: parseJsonArrayString(root.optString("country_json", ""))
        if (cArr != null) {
            for (i in 0 until cArr.length()) {
                val item = cArr.optJSONObject(i) ?: continue
                val code = item.optString("code", "").trim().uppercase(Locale.ROOT)
                if (code.isBlank()) continue
                val name = item.optString("name", "").takeIf { it.isNotBlank() && it != "null" } ?: getCountryDisplayName(code)
                val v = item.optLong("views", 0L).coerceAtLeast(0L)
                val pct = item.optDouble("pct", item.optDouble("percentage", 0.0)).toFloat().coerceIn(0f, 100f)
                if (v > 0L || pct > 0f) {
                    cList.add(
                        CountryAnalytics(
                            code = code,
                            name = name,
                            flag = getCountryFlagEmoji(code),
                            views = v,
                            percentage = pct
                        )
                    )
                }
            }
        }
        return cList
    }

    private fun parseGendersList(root: JSONObject): List<GenderAnalytics> {
        val gList = mutableListOf<GenderAnalytics>()
        val gArr = root.optJSONArray("genders") ?: parseJsonArrayString(root.optString("gender_json", ""))
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                val item = gArr.optJSONObject(i) ?: continue
                val g = item.optString("gender", "").trim().replaceFirstChar { it.uppercase() }
                val v = item.optLong("views", 0L).coerceAtLeast(0L)
                val pct = item.optDouble("pct", item.optDouble("percentage", 0.0)).toFloat().coerceIn(0f, 100f)
                if (g.isNotBlank() && (v > 0L || pct > 0f)) {
                    gList.add(GenderAnalytics(gender = g, views = v, percentage = pct))
                }
            }
        }
        return gList
    }

    private fun parseAgesList(root: JSONObject): List<AgeDemographicAnalytics> {
        val ageList = mutableListOf<AgeDemographicAnalytics>()
        val aArr = root.optJSONArray("ages") ?: root.optJSONArray("age_groups") ?: root.optJSONArray("age_breakdown")
        if (aArr != null) {
            for (i in 0 until aArr.length()) {
                val item = aArr.optJSONObject(i) ?: continue
                val group = item.optString("age_group", item.optString("group", item.optString("range", ""))).trim()
                val pct = item.optDouble("pct", item.optDouble("percentage", -1.0)).toFloat()
                if (group.isNotBlank() && pct >= 0f) {
                    ageList.add(AgeDemographicAnalytics(ageGroup = group, percentage = pct.coerceIn(0f, 100f)))
                }
            }
        }
        return ageList
    }

    private fun parseJsonArrayString(raw: String?): JSONArray? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (!trimmed.startsWith("[")) return null
        return try {
            JSONArray(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeMediaCategoryLabel(raw: String): String {
        return when (raw.trim().lowercase(Locale.ROOT).replace("-", "_")) {
            "multi_photo", "multi_image", "carousel", "gallery", "multiphoto" -> "Multi photo"
            "photo", "image", "image_post", "image_posts", "photo_post", "photo_posts", "photos", "images" -> "Photo"
            "video", "video_post", "video_posts", "videos", "reel", "reels" -> "Video"
            "story", "stories" -> "Story"
            "song", "songs", "music", "audio", "track", "tracks" -> "Music"
            "text", "text_post", "status" -> "Text"
            "post", "posts" -> "Posts"
            else -> raw.trim().replace("_", " ").replaceFirstChar { it.uppercase() }.ifBlank { "Other" }
        }
    }

    private fun resolvePostMediaCategoryLabel(post: Post, contentKind: String): String {
        val cleanKind = contentKind.trim().lowercase(Locale.ROOT)
        if (cleanKind.isNotBlank() && cleanKind != "null" && cleanKind != "post") {
            return normalizeMediaCategoryLabel(cleanKind)
        }
        val type = post.postType.lowercase(Locale.ROOT)
        val mediaType = post.mediaType.orEmpty().lowercase(Locale.ROOT)
        val hasVideo = type == "video" || type == "reel" ||
            mediaType.contains("video") ||
            !post.videoUrl.isNullOrBlank() ||
            post.mediaTypes.any { it.equals("video", ignoreCase = true) }
        if (hasVideo) return "Video"
        if (post.mediaUrls.size > 1) return "Multi photo"
        if (!post.mediaUrl.isNullOrBlank() || post.mediaUrls.isNotEmpty()) return "Photo"
        return "Text"
    }

    private fun normalizeInteractionLabel(raw: String): String {
        return when (raw.trim().lowercase(Locale.ROOT).replace("-", "_")) {
            "reaction", "reactions", "total_reactions", "like", "likes", "total_likes" -> "Reactions & Likes"
            "comment", "comments", "total_comments" -> "Comments"
            "share", "shares", "total_shares" -> "Shares"
            "play", "plays", "total_plays" -> "Plays"
            "complete", "completions", "total_completions" -> "Completions"
            "image_open", "image_opens", "total_image_opens" -> "Image Opens"
            "click", "clicks", "total_clicks" -> "Clicks"
            "save", "saves", "total_saves" -> "Saves"
            else -> raw.trim().replace("_", " ").replaceFirstChar { it.uppercase() }
        }
    }

    private fun parseLiveEngagementFollowerSplit(root: JSONObject): Pair<Float?, Float?> {
        if (root.has("followers_engagements") || root.has("non_followers_engagements")) {
            val fe = root.optLong("followers_engagements", 0L).coerceAtLeast(0L)
            val nfe = root.optLong("non_followers_engagements", 0L).coerceAtLeast(0L)
            val total = fe + nfe
            if (total > 0L) {
                return Pair((fe.toFloat() / total) * 100f, (nfe.toFloat() / total) * 100f)
            }
        }
        return parseLiveFollowerSplit(root)
    }

    private fun parseLiveFollowerSplit(root: JSONObject): Pair<Float?, Float?> {
        if (root.has("followers_views") || root.has("non_followers_views")) {
            val fv = root.optLong("followers_views", 0L).coerceAtLeast(0L)
            val nfv = root.optLong("non_followers_views", 0L).coerceAtLeast(0L)
            val total = fv + nfv
            if (total > 0L) {
                return Pair((fv.toFloat() / total) * 100f, (nfv.toFloat() / total) * 100f)
            }
        }
        val hasF = root.has("followers_pct") && !root.isNull("followers_pct")
        val hasNf = root.has("non_followers_pct") && !root.isNull("non_followers_pct")
        if (hasF || hasNf) {
            val f = if (hasF) root.optDouble("followers_pct", -1.0) else -1.0
            val nf = if (hasNf) root.optDouble("non_followers_pct", -1.0) else -1.0
            if (f >= 0.0 || nf >= 0.0) {
                val safeF = (if (f >= 0.0) f else 100.0 - nf).toFloat().coerceIn(0f, 100f)
                val safeNf = (if (nf >= 0.0) nf else 100.0 - safeF).toFloat().coerceIn(0f, 100f)
                if (safeF + safeNf > 0f) {
                    return Pair(safeF, safeNf)
                }
            }
        }
        return Pair(null, null)
    }

    private enum class PostViewFormat { VIDEO, PHOTO, OTHER }

    private fun classifyPostFormat(post: Post): PostViewFormat {
        val type = post.postType.lowercase(Locale.ROOT)
        val mediaType = post.mediaType.orEmpty().lowercase(Locale.ROOT)
        val hasVideo = type == "video" || type == "reel" ||
            mediaType.contains("video") ||
            !post.videoUrl.isNullOrBlank() ||
            post.mediaTypes.any { it.equals("video", ignoreCase = true) }
        if (hasVideo) return PostViewFormat.VIDEO

        val hasPhoto = !post.mediaUrl.isNullOrBlank() || post.mediaUrls.isNotEmpty()
        if (hasPhoto) return PostViewFormat.PHOTO

        return PostViewFormat.OTHER
    }

    private fun parseIsoDate(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val isoMatch = Regex("""(\d{4}-\d{2}-\d{2})""").find(trimmed)?.groupValues?.getOrNull(1)
        if (isoMatch != null) return isoMatch

        val isoFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        // Epoch seconds or milliseconds
        val numeric = trimmed.toLongOrNull()
        if (numeric != null && numeric > 1_000_000_000L) {
            val millis = if (numeric < 100_000_000_000L) numeric * 1000L else numeric
            return isoFormat.format(Date(millis))
        }

        // Relative timestamps like "just now", "2h ago", "3 days ago", "2w", "yesterday"
        val lower = trimmed.lowercase(Locale.ROOT)
        val cal = Calendar.getInstance()
        return when {
            lower == "just now" || lower == "now" || lower == "today" ||
                Regex("""^\d+\s*(s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours)(\s+ago)?$""").matches(lower) -> {
                isoFormat.format(cal.time)
            }
            lower == "yesterday" -> {
                cal.add(Calendar.DAY_OF_YEAR, -1)
                isoFormat.format(cal.time)
            }
            else -> {
                val relMatch = Regex("""^(\d+)\s*(d|day|days|w|wk|wks|week|weeks|mo|mon|month|months|y|yr|year|years)(\s+ago)?$""").find(lower)
                if (relMatch != null) {
                    val amount = relMatch.groupValues[1].toIntOrNull() ?: return null
                    when (relMatch.groupValues[2]) {
                        "d", "day", "days" -> cal.add(Calendar.DAY_OF_YEAR, -amount)
                        "w", "wk", "wks", "week", "weeks" -> cal.add(Calendar.DAY_OF_YEAR, -amount * 7)
                        "mo", "mon", "month", "months" -> cal.add(Calendar.MONTH, -amount)
                        "y", "yr", "year", "years" -> cal.add(Calendar.YEAR, -amount)
                    }
                    isoFormat.format(cal.time)
                } else {
                    val formats = listOf("MMM d, yyyy", "MMMM d, yyyy", "dd MMM yyyy", "MMM d")
                    formats.firstNotNullOfOrNull { pattern ->
                        try {
                            val sdf = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                            val parsed = sdf.parse(trimmed) ?: return@firstNotNullOfOrNull null
                            val parsedCal = Calendar.getInstance().apply { time = parsed }
                            if (!pattern.contains("y")) {
                                val currentYear = Calendar.getInstance().get(Calendar.YEAR)
                                parsedCal.set(Calendar.YEAR, currentYear)
                                if (parsedCal.timeInMillis > System.currentTimeMillis() + 86_400_000L) {
                                    parsedCal.set(Calendar.YEAR, currentYear - 1)
                                }
                            }
                            isoFormat.format(parsedCal.time)
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
        }
    }

    private data class PeriodBucketSkeleton(
        val periodLabel: String,
        val orderedDates: List<String>,
        val buckets: MutableMap<String, Long>,
        val windowStartIso: String,
        val prevWindowStartIso: String
    )

    private fun buildPeriodBuckets(period: AnalyticsTimePeriod): PeriodBucketSkeleton {
        val cal = Calendar.getInstance()
        val endCal = Calendar.getInstance()
        val numDays = period.days.coerceAtMost(90)
        cal.add(Calendar.DAY_OF_YEAR, -numDays + 1)

        val monthDayFormat = SimpleDateFormat("MMM d", Locale.US)
        val isoFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        val startStr = monthDayFormat.format(cal.time)
        val endStr = monthDayFormat.format(endCal.time)
        val periodLabel = if (period == AnalyticsTimePeriod.ALL_TIME) "All time" else "$startStr - $endStr"

        val windowStartIso = isoFormat.format(cal.time)
        val prevCal = (cal.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, -numDays)
        }
        val prevWindowStartIso = isoFormat.format(prevCal.time)

        val orderedDates = mutableListOf<String>()
        val buckets = LinkedHashMap<String, Long>()
        for (i in 0 until numDays) {
            val iso = isoFormat.format(cal.time)
            orderedDates.add(iso)
            buckets[iso] = 0L
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return PeriodBucketSkeleton(
            periodLabel = periodLabel,
            orderedDates = orderedDates,
            buckets = buckets,
            windowStartIso = windowStartIso,
            prevWindowStartIso = prevWindowStartIso
        )
    }

    private fun buildPeriodLabel(period: AnalyticsTimePeriod): String {
        return buildPeriodBuckets(period).periodLabel
    }

    fun getCountryFlagEmoji(countryCode: String): String {
        val clean = countryCode.trim().uppercase(Locale.ROOT)
        if (clean.length != 2) return "🌍"
        return try {
            val first = Character.codePointAt(clean, 0) - 0x41 + 0x1F1E6
            val second = Character.codePointAt(clean, 1) - 0x41 + 0x1F1E6
            String(Character.toChars(first)) + String(Character.toChars(second))
        } catch (_: Exception) {
            "🌍"
        }
    }

    fun getCountryDisplayName(countryCode: String): String {
        val clean = countryCode.trim().uppercase(Locale.ROOT)
        return when (clean) {
            "TZ" -> "Tanzania"
            "KE" -> "Kenya"
            "US" -> "United States"
            "UG" -> "Uganda"
            "RW" -> "Rwanda"
            "BI" -> "Burundi"
            "CD" -> "DR Congo"
            "ZA" -> "South Africa"
            "NG" -> "Nigeria"
            "GH" -> "Ghana"
            "GB", "UK" -> "United Kingdom"
            "CA" -> "Canada"
            "IN" -> "India"
            "DE" -> "Germany"
            "FR" -> "France"
            "AE" -> "United Arab Emirates"
            else -> try {
                val loc = Locale.Builder().setRegion(clean).build()
                val display = loc.displayCountry
                if (display.isNotBlank() && display != clean) display else "Country ($clean)"
            } catch (_: Exception) {
                "Country ($clean)"
            }
        }
    }
}
