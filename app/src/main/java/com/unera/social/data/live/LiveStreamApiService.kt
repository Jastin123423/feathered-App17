package com.unera.social.data.live

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

sealed class LiveApiResult<out T> {
    data class Success<T>(val data: T) : LiveApiResult<T>()
    data class Forbidden(val message: String, val isKickedOrBlocked: Boolean = false) : LiveApiResult<Nothing>()
    data class Unauthorized(val message: String) : LiveApiResult<Nothing>()
    data class BackendUnavailable(val statusCode: Int, val message: String) : LiveApiResult<Nothing>()
    data class Error(val statusCode: Int, val message: String) : LiveApiResult<Nothing>()
}

data class LiveSyncPayload(
    val viewerCount: Int,
    val peakViewers: Int = 0,
    val likesCount: Long = 0L,
    val status: LiveStreamStatus,
    val title: String?,
    val comments: List<LiveComment>,
    val deletedCommentIds: Set<String>,
    val reactionCounts: Map<LiveReactionType, Long>,
    val reactionEvents: List<LiveReactionEvent> = emptyList(),
    val viewers: List<LiveViewerMember>,
    val signals: List<LiveSignalEvent>,
    val myRole: LiveRole?,
    val isModerator: Boolean = false,
    val isKickedOrBlocked: Boolean,
    val moderationNotice: String?,
    val playbackUrl: String?,
    val r2RecordingStatus: String?,
    val lastCommentCursor: Long,
    val lastReactionCursor: Long = 0L,
    val lastSignalCursor: Long
)

data class LiveEndPayload(
    val streamId: String,
    val saveRecordingRequested: Boolean,
    val r2RecordingStatus: String?,
    val playbackUrl: String?
)

/**
 * LiveStreamApiService
 *
 * Production client mapped 1:1 to the deployed Feathered Live Streaming API:
 * - GET    /api/live/streams              (?status=ended, ?host_id=X, ?limit=N)
 * - POST   /api/live/streams              (starts new broadcast, closes orphaned prior stream)
 * - GET    /api/live/:id                  (fetch stream details)
 * - PATCH  /api/live/:id                  (heartbeat / title update)
 * - POST   /api/live/:id                  (end + save_recording, prunes transient live_signals)
 * - DELETE /api/live/:id                  (host-only delete cleanup)
 * - GET    /api/live/:id/sync             (unified viewer count, comments, deletions, reactions, viewers, WebRTC signals)
 * - POST   /api/live/:id/comment          (rate-limited comments & follow notices)
 * - DELETE /api/live/:id/comment          (delete by host/mod/author; sends both comment_id & commentId)
 * - POST   /api/live/:id/react            (batched reaction bursts 1..25; enforces kicked/blocked)
 * - POST   /api/live/:id/signal           (star-topology WebRTC signaling viewer <-> host; enforces kicked/blocked)
 * - POST   /api/live/:id/moderate         (kick, block, promote_mod, demote_mod)
 */
object LiveStreamApiService {

    private const val BASE_URL = "https://featheredsocial.site"
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) Feathered/1.0"

    private data class RawHttpResponse(val code: Int, val body: String)

    private suspend fun execute(
        endpoint: String,
        method: String = "GET",
        body: String? = null,
        userId: Long,
        authToken: String?,
        timeoutMs: Int = 8_000
    ): RawHttpResponse = withContext(Dispatchers.IO) {
        val fullUrl = if (endpoint.startsWith("http")) endpoint else "$BASE_URL$endpoint"
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            if (userId > 0L) {
                setRequestProperty("x-user-id", userId.toString())
            }
            if (!authToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $authToken")
            }
            if (body != null) {
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                doOutput = true
            }
        }
        try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body)
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
            val text = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            RawHttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }

    private fun mapFailure(code: Int, body: String): LiveApiResult<Nothing> {
        val msg = extractErrorMessage(body).ifBlank {
            when (code) {
                401 -> "Please sign in to participate in live streams."
                403 -> "You are not allowed to perform this action in this live stream."
                404 -> "Live stream was not found or has been removed."
                405, 501 -> "Live streaming endpoint is unavailable."
                429 -> "Sending too fast — wait a moment and try again."
                else -> "Request failed (HTTP $code)."
            }
        }
        val lower = msg.lowercase(Locale.US)
        val kickedOrBlocked = code == 403 && (
            lower.contains("kick") ||
                lower.contains("block") ||
                lower.contains("banned") ||
                lower.contains("removed")
            )
        return when (code) {
            401 -> LiveApiResult.Unauthorized(msg)
            403 -> LiveApiResult.Forbidden(msg, isKickedOrBlocked = kickedOrBlocked)
            405, 501 -> LiveApiResult.BackendUnavailable(code, msg)
            else -> LiveApiResult.Error(code, msg)
        }
    }

    private fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val json = JSONObject(body)
            json.optString("error").ifBlank { json.optString("message") }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * GET /api/live/streams
     * Supports optional ?status=ended (replays), ?host_id=X, and ?limit=N
     */
    suspend fun listStreams(
        status: String? = null,
        hostId: Long? = null,
        limit: Int? = null,
        userId: Long,
        authToken: String?
    ): LiveApiResult<List<LiveStreamSession>> = try {
        val params = buildList {
            if (!status.isNullOrBlank()) add("status=${URLEncoder.encode(status, "UTF-8")}")
            if (hostId != null && hostId > 0L) add("host_id=$hostId")
            if (limit != null && limit > 0) add("limit=$limit")
        }
        val query = if (params.isEmpty()) "" else "?${params.joinToString("&")}"
        val resp = execute(
            endpoint = "/api/live/streams$query",
            method = "GET",
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val trimmed = resp.body.trim()
            val arr = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    root.optJSONArray("streams")
                        ?: root.optJSONArray("data")
                        ?: root.optJSONArray("items")
                        ?: JSONArray()
                }
                else -> JSONArray()
            }
            val list = ArrayList<LiveStreamSession>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val hostUid = obj.optLong("host_id", obj.optLong("broadcaster_id", obj.optLong("user_id", 0L)))
                val parsed = parseSession(
                    obj = obj,
                    viewerUserId = userId,
                    fallbackBroadcasterId = hostUid,
                    fallbackName = obj.optString("host_name").ifBlank { obj.optString("username").ifBlank { "Creator" } },
                    fallbackHandle = obj.optString("host_handle").ifBlank { obj.optString("username") },
                    fallbackAvatar = firstNonBlank(obj, "host_avatar", "avatar_url", "profile_image_url"),
                    fallbackVerified = obj.optBoolean("host_verified", obj.optBoolean("is_verified", false))
                )
                if (parsed.id.isNotBlank()) list.add(parsed)
            }
            LiveApiResult.Success(list)
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Unable to load live streams.")
    }

    /**
     * POST /api/live/streams — starts a new broadcast (closes prior orphaned stream by same host)
     */
    suspend fun createStream(
        title: String,
        userId: Long,
        userName: String,
        userHandle: String,
        userAvatar: String?,
        userVerified: Boolean,
        authToken: String?,
        thumbnailUrl: String? = null
    ): LiveApiResult<LiveStreamSession> = try {
        val payload = JSONObject().apply {
            put("title", title.trim())
            put("host_id", userId)
            if (!thumbnailUrl.isNullOrBlank()) {
                put("thumbnail_url", thumbnailUrl.trim())
            }
        }
        val resp = execute(
            endpoint = "/api/live/streams",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val streamObj = root.optJSONObject("stream") ?: root.optJSONObject("data") ?: root
            val session = parseSession(
                obj = streamObj,
                viewerUserId = userId,
                fallbackBroadcasterId = userId,
                fallbackName = userName,
                fallbackHandle = userHandle,
                fallbackAvatar = userAvatar,
                fallbackVerified = userVerified
            ).copy(role = LiveRole.BROADCASTER)
            LiveApiResult.Success(session)
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Unable to start live stream.")
    }

    /**
     * GET /api/live/:id — fetch stream details
     */
    suspend fun fetchStream(
        streamId: String,
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveStreamSession> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val resp = execute(
            endpoint = "/api/live/$encoded",
            method = "GET",
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val streamObj = root.optJSONObject("stream") ?: root.optJSONObject("data") ?: root
            val hostUid = streamObj.optLong("host_id", streamObj.optLong("broadcaster_id", 0L))
            val session = parseSession(
                obj = streamObj,
                viewerUserId = userId,
                fallbackBroadcasterId = hostUid,
                fallbackName = streamObj.optString("host_name").ifBlank { "Creator" },
                fallbackHandle = streamObj.optString("host_handle"),
                fallbackAvatar = firstNonBlank(streamObj, "host_avatar", "avatar_url"),
                fallbackVerified = streamObj.optBoolean("host_verified", streamObj.optBoolean("is_verified", false))
            )
            LiveApiResult.Success(session)
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Unable to load live stream.")
    }

    /**
     * PATCH /api/live/:id — host heartbeat and/or title update
     */
    suspend fun patchStream(
        streamId: String,
        title: String? = null,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("heartbeat", true)
            if (title != null) put("title", title.trim())
        }
        val resp = execute(
            endpoint = "/api/live/$encoded",
            method = "PATCH",
            body = payload.toString(),
            userId = userId,
            authToken = authToken,
            timeoutMs = 6_000
        )
        if (resp.code !in 200..299) mapFailure(resp.code, resp.body) else LiveApiResult.Success(true)
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Heartbeat failed.")
    }

    /**
     * POST /api/live/:id — end stream + save_recording (prunes transient live_signals)
     */
    suspend fun endStream(
        streamId: String,
        saveRecording: Boolean = true,
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveEndPayload> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("action", "end")
            put("save_recording", saveRecording)
        }
        val resp = execute(
            endpoint = "/api/live/$encoded",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = if (resp.body.isNotBlank()) JSONObject(resp.body) else JSONObject()
            LiveApiResult.Success(
                LiveEndPayload(
                    streamId = streamId,
                    saveRecordingRequested = root.optBoolean("save_recording", saveRecording),
                    r2RecordingStatus = firstNonBlank(root, "recording_status", "r2_recording_status"),
                    playbackUrl = firstNonBlank(root, "playback_url", "recording_url", "video_url")
                )
            )
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to end live stream.")
    }

    /**
     * DELETE /api/live/:id — host-only delete cleanup
     */
    suspend fun deleteStream(
        streamId: String,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val resp = execute(
            endpoint = "/api/live/$encoded",
            method = "DELETE",
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) mapFailure(resp.code, resp.body) else LiveApiResult.Success(true)
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to delete live stream.")
    }

    /**
     * GET /api/live/:id/sync — single unified sync endpoint returning:
     * viewer count, comments, deletions, reactions, active viewers (host/mods), and WebRTC signals.
     */
    suspend fun syncStream(
        streamId: String,
        afterCommentId: Long = 0L,
        afterReactionId: Long = 0L,
        afterSignalId: Long = 0L,
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveSyncPayload> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val safeCommentCursor = afterCommentId.coerceAtLeast(0L)
        val safeReactionCursor = afterReactionId.coerceAtLeast(0L)
        val safeSignalCursor = afterSignalId.coerceAtLeast(0L)
        val query = "?afterCommentId=$safeCommentCursor&afterReactionId=$safeReactionCursor&afterSignalId=$safeSignalCursor"
        val resp = execute(
            endpoint = "/api/live/$encoded/sync$query",
            method = "GET",
            userId = userId,
            authToken = authToken,
            timeoutMs = 7_000
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val streamObj = root.optJSONObject("stream")
            val viewerCount = root.optInt(
                "viewer_count",
                root.optInt("viewers_count", streamObj?.optInt("viewer_count", 0) ?: 0)
            ).coerceAtLeast(0)
            val peakViewers = root.optInt(
                "peak_viewers",
                streamObj?.optInt("peak_viewers", viewerCount) ?: viewerCount
            ).coerceAtLeast(0)
            val likesCount = maxOf(
                parseLongField(root, "likes_count"),
                streamObj?.let { parseLongField(it, "likes_count") } ?: 0L
            )

            val rawStatus = (root.optString("status").ifBlank { streamObj?.optString("status") ?: "live" }).lowercase(Locale.US)
            val status = parseStatus(rawStatus)

            val comments = parseComments(root.optJSONArray("comments"), streamId)
            val deletedIds = parseDeletedCommentIds(root)
            val rawReactionsObj = root.optJSONObject("reactions")
                ?: root.optJSONObject("reaction_counts")
                ?: root.optJSONObject("reaction_totals")
            val reactions = parseReactionCounts(rawReactionsObj)
            val reactionEvents = parseReactionEvents(root.optJSONArray("reactions"))
            val viewers = parseViewers(
                root.optJSONArray("active_viewers")
                    ?: root.optJSONArray("viewers")
            )
            val signals = parseSignals(
                root.optJSONArray("signals")
                    ?: root.optJSONArray("webrtc_signals"),
                streamId
            )

            val myRoleStr = firstNonBlank(root, "my_role", "role")
            val isModerator = root.optBoolean("is_moderator", false)
            val myRole = when {
                myRoleStr != null -> LiveRole.fromString(myRoleStr)
                isModerator -> LiveRole.MODERATOR
                else -> null
            }
            val isKickedOrBlocked = root.optBoolean("kicked", false) ||
                root.optBoolean("is_kicked", false) ||
                root.optBoolean("blocked", false) ||
                root.optBoolean("is_blocked", false)
            val modNotice = firstNonBlank(root, "moderation_message", "reason")

            val maxCommentCursor = maxOf(
                afterCommentId,
                parseLongField(root, "comment_cursor"),
                parseLongField(root, "last_comment_id"),
                comments.mapNotNull { it.id.toLongOrNull() }.maxOrNull() ?: 0L
            )
            val maxReactionCursor = maxOf(
                afterReactionId,
                parseLongField(root, "reaction_cursor")
            )
            val maxSignalCursor = maxOf(
                afterSignalId,
                parseLongField(root, "signal_cursor"),
                parseLongField(root, "last_signal_id"),
                signals.maxOfOrNull { it.id } ?: 0L
            )

            LiveApiResult.Success(
                LiveSyncPayload(
                    viewerCount = viewerCount,
                    peakViewers = peakViewers,
                    likesCount = likesCount,
                    status = status,
                    title = firstNonBlank(root, "title") ?: streamObj?.let { firstNonBlank(it, "title") },
                    comments = comments,
                    deletedCommentIds = deletedIds,
                    reactionCounts = reactions,
                    reactionEvents = reactionEvents,
                    viewers = viewers,
                    signals = signals,
                    myRole = myRole,
                    isModerator = isModerator,
                    isKickedOrBlocked = isKickedOrBlocked,
                    moderationNotice = modNotice,
                    playbackUrl = firstNonBlank(root, "playback_url", "recording_url")
                        ?: streamObj?.let { firstNonBlank(it, "playback_url", "recording_url") },
                    r2RecordingStatus = firstNonBlank(root, "recording_status", "r2_recording_status"),
                    lastCommentCursor = maxCommentCursor,
                    lastReactionCursor = maxReactionCursor,
                    lastSignalCursor = maxSignalCursor
                )
            )
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Live sync temporarily unavailable.")
    }

    /**
     * POST /api/live/:id/comment — send rate-limited comment or follow notice
     */
    suspend fun sendComment(
        streamId: String,
        text: String,
        type: String = "comment",
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveComment> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("text", text.trim())
            if (type.isNotBlank() && !type.equals("comment", ignoreCase = true)) {
                put("kind", type)
                put("type", type)
            }
        }
        val resp = execute(
            endpoint = "/api/live/$encoded/comment",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val commentObj = root.optJSONObject("comment") ?: root.optJSONObject("data") ?: root
            val parsed = parseSingleComment(commentObj, streamId)
            if (parsed != null) {
                LiveApiResult.Success(parsed)
            } else {
                LiveApiResult.Error(resp.code, "Comment response was invalid.")
            }
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to send comment.")
    }

    /**
     * DELETE /api/live/:id/comment — delete by host/mod/author (sends both comment_id & commentId)
     */
    suspend fun deleteComment(
        streamId: String,
        commentId: String,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encodedStream = URLEncoder.encode(streamId, "UTF-8")
        val encodedComment = URLEncoder.encode(commentId, "UTF-8")
        val numericId = commentId.toLongOrNull()
        val payload = JSONObject().apply {
            if (numericId != null) {
                put("comment_id", numericId)
                put("commentId", numericId)
            } else {
                put("comment_id", commentId)
                put("commentId", commentId)
            }
        }
        val resp = execute(
            endpoint = "/api/live/$encodedStream/comment?comment_id=$encodedComment",
            method = "DELETE",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) mapFailure(resp.code, resp.body) else LiveApiResult.Success(true)
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to remove comment.")
    }

    /**
     * POST /api/live/:id/react — batched reaction bursts (1–25), enforces kicked/blocked checks.
     */
    suspend fun sendReactionBatch(
        streamId: String,
        batch: Map<LiveReactionType, Long>,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Map<LiveReactionType, Long>> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val entries = batch.entries.filter { it.value > 0L }
        if (entries.isEmpty()) {
            LiveApiResult.Success(emptyMap())
        } else {
            var lastFailure: LiveApiResult<Nothing>? = null
            var lastCounts: Map<LiveReactionType, Long> = emptyMap()
            for ((type, rawCount) in entries) {
                val count = rawCount.coerceIn(1L, LiveStreamController.MAX_REACTION_BURST)
                // Match web backend contract: { "emoji": "❤️", "count": 1..25 }
                val payload = JSONObject().apply {
                    put("emoji", type.emoji)
                    put("count", count)
                }
                val resp = execute(
                    endpoint = "/api/live/$encoded/react",
                    method = "POST",
                    body = payload.toString(),
                    userId = userId,
                    authToken = authToken
                )
                if (resp.code !in 200..299) {
                    lastFailure = mapFailure(resp.code, resp.body)
                    if (lastFailure is LiveApiResult.Forbidden && lastFailure.isKickedOrBlocked) {
                        break
                    }
                } else if (resp.body.isNotBlank()) {
                    val root = JSONObject(resp.body)
                    val counts = parseReactionCounts(
                        root.optJSONObject("reactions")
                            ?: root.optJSONObject("reaction_counts")
                            ?: root.optJSONObject("totals")
                    )
                    if (counts.isNotEmpty()) lastCounts = counts
                }
            }
            if (lastFailure != null && lastCounts.isEmpty()) {
                lastFailure
            } else {
                LiveApiResult.Success(lastCounts)
            }
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to sync reactions.")
    }

    /**
     * POST /api/live/:id/signal — star-topology WebRTC signaling (viewer <-> host)
     * with kicked/blocked enforcement.
     */
    suspend fun sendSignal(
        streamId: String,
        toUserId: Long,
        type: String,
        payload: JSONObject = JSONObject(),
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val body = JSONObject().apply {
            put("to_user_id", toUserId)
            put("type", type)
            put("payload", payload)
        }
        val resp = execute(
            endpoint = "/api/live/$encoded/signal",
            method = "POST",
            body = body.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) mapFailure(resp.code, resp.body) else LiveApiResult.Success(true)
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to send WebRTC signal.")
    }

    /**
     * POST /api/live/:id/moderate — kick, block (reuses user_blocks), promote_mod, demote_mod
     */
    suspend fun moderateViewer(
        streamId: String,
        targetUserId: Long,
        action: LiveModAction,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("target_user_id", targetUserId)
            put("action", action.wireValue)
        }
        val resp = execute(
            endpoint = "/api/live/$encoded/moderate",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) mapFailure(resp.code, resp.body) else LiveApiResult.Success(true)
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to moderate viewer.")
    }

    private fun parseSession(
        obj: JSONObject,
        viewerUserId: Long,
        fallbackBroadcasterId: Long,
        fallbackName: String,
        fallbackHandle: String,
        fallbackAvatar: String?,
        fallbackVerified: Boolean
    ): LiveStreamSession {
        val id = obj.optString("id").ifBlank { obj.optString("stream_id") }
        val statusStr = obj.optString("status", "live").lowercase(Locale.US)
        val status = parseStatus(statusStr)
        val broadcasterId = obj.optLong("host_id", obj.optLong("broadcaster_id", fallbackBroadcasterId))
        val explicitRole = firstNonBlank(obj, "my_role", "role")
        val role = when {
            viewerUserId > 0L && broadcasterId == viewerUserId -> LiveRole.BROADCASTER
            explicitRole != null -> LiveRole.fromString(explicitRole)
            else -> LiveRole.VIEWER
        }

        return LiveStreamSession(
            id = id,
            title = obj.optString("title"),
            broadcasterId = broadcasterId,
            broadcasterName = firstNonBlank(obj, "host_name", "broadcaster_name", "name") ?: fallbackName,
            broadcasterHandle = firstNonBlank(obj, "host_handle", "host_username", "username") ?: fallbackHandle,
            broadcasterAvatar = firstNonBlank(obj, "host_avatar", "avatar_url", "profile_image_url") ?: fallbackAvatar,
            broadcasterVerified = obj.optBoolean("host_verified", obj.optBoolean("is_verified", fallbackVerified)),
            isFollowingBroadcaster = obj.optBoolean("is_following", false),
            role = when {
                role == LiveRole.BROADCASTER -> LiveRole.BROADCASTER
                obj.optBoolean("is_moderator", false) -> LiveRole.MODERATOR
                else -> role
            },
            status = status,
            viewerCount = obj.optInt("viewer_count", obj.optInt("viewers_count", 0)).coerceAtLeast(0),
            peakViewers = obj.optInt("peak_viewers", obj.optInt("viewer_count", 0)).coerceAtLeast(0),
            likesCount = parseLongField(obj, "likes_count"),
            startedAtEpochMs = parseEpochMs(obj, "started_at_ms", "started_at", "created_at") ?: System.currentTimeMillis(),
            endedAtEpochMs = parseEpochMs(obj, "ended_at_ms", "ended_at"),
            playbackUrl = firstNonBlank(obj, "recording_url", "playback_url", "hls_url", "video_url"),
            thumbnailUrl = firstNonBlank(obj, "thumbnail_url", "cover_url", "poster_url"),
            r2RecordingEnabled = obj.optBoolean("save_recording", obj.optBoolean("r2_recording_enabled", true)),
            r2RecordingStatus = firstNonBlank(obj, "recording_status", "r2_recording_status"),
            reactionCounts = parseReactionCounts(
                obj.optJSONObject("reactions") ?: obj.optJSONObject("reaction_counts")
            ),
            walletEnabled = obj.optBoolean("wallet_enabled", false),
            walletDisabledReason = obj.optString(
                "wallet_disabled_reason",
                "Virtual gifts and wallets are not enabled on this server yet."
            )
        )
    }

    private fun parseStatus(raw: String): LiveStreamStatus = when (raw.lowercase(Locale.US)) {
        "ended", "stopped", "offline", "completed" -> LiveStreamStatus.ENDED
        "connecting", "starting", "preparing" -> LiveStreamStatus.CONNECTING
        "reconnecting" -> LiveStreamStatus.RECONNECTING
        else -> LiveStreamStatus.LIVE
    }

    private fun parseComments(arr: JSONArray?, streamId: String): List<LiveComment> {
        if (arr == null) return emptyList()
        val result = ArrayList<LiveComment>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parseSingleComment(obj, streamId)?.let(result::add)
        }
        return result
    }

    private fun parseSingleComment(obj: JSONObject, streamId: String): LiveComment? {
        val text = obj.optString("text", obj.optString("content", obj.optString("message"))).trim()
        if (text.isBlank()) return null
        val rawId = when {
            obj.has("id") && !obj.isNull("id") -> obj.opt("id")?.toString()?.trim().orEmpty()
            obj.has("comment_id") && !obj.isNull("comment_id") -> obj.opt("comment_id")?.toString()?.trim().orEmpty()
            else -> ""
        }.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        val id = rawId ?: "${obj.optLong("user_id")}_${parseEpochMs(obj, "created_at_ms", "created_at") ?: System.currentTimeMillis()}_${text.hashCode()}"
        val kind = firstNonBlank(obj, "kind", "type")?.lowercase(Locale.US) ?: "comment"
        val role = when {
            obj.optBoolean("is_host", false) -> LiveRole.BROADCASTER
            obj.optBoolean("is_moderator", false) -> LiveRole.MODERATOR
            else -> LiveRole.fromString(firstNonBlank(obj, "role"))
        }
        return LiveComment(
            id = id,
            streamId = obj.optString("stream_id", streamId),
            userId = obj.optLong("user_id", 0L),
            displayName = firstNonBlank(obj, "user_name", "display_name", "name", "user_username", "username") ?: "Viewer",
            handle = firstNonBlank(obj, "user_username", "handle", "username") ?: "",
            avatarUrl = firstNonBlank(obj, "user_avatar", "avatar_url", "avatar", "profile_image_url"),
            text = text,
            isVerified = obj.optBoolean("user_verified", obj.optBoolean("is_verified", false)),
            role = role,
            createdAtMs = parseEpochMs(obj, "created_at_ms", "created_at") ?: System.currentTimeMillis(),
            isPinned = obj.optBoolean("is_pinned", false),
            isFollowNotice = kind == "follow"
        )
    }

    private fun parseLongField(obj: JSONObject, key: String): Long {
        if (!obj.has(key) || obj.isNull(key)) return 0L
        return when (val raw = obj.opt(key)) {
            is Number -> raw.toLong().coerceAtLeast(0L)
            is String -> raw.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            else -> 0L
        }
    }

    private fun parseDeletedCommentIds(root: JSONObject): Set<String> {
        val arr = root.optJSONArray("deleted_comment_ids")
            ?: root.optJSONArray("deleted_comments")
            ?: root.optJSONArray("deletions")
            ?: return emptySet()
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) ?: continue
            when (item) {
                is JSONObject -> {
                    val id = item.optString("id").ifBlank { item.optString("comment_id") }
                    if (id.isNotBlank()) out.add(id)
                }
                else -> {
                    val id = item.toString().trim()
                    if (id.isNotBlank() && id != "null") out.add(id)
                }
            }
        }
        return out
    }

    private fun parseReactionCounts(obj: JSONObject?): Map<LiveReactionType, Long> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<LiveReactionType, Long>()
        LiveReactionType.entries.forEach { type ->
            val value = obj.optLong(type.wireKey, 0L)
            if (value > 0L) map[type] = value
        }
        return map
    }

    private fun parseReactionEvents(arr: JSONArray?): List<LiveReactionEvent> {
        if (arr == null) return emptyList()
        val out = ArrayList<LiveReactionEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val emoji = obj.optString("emoji").trim()
            if (emoji.isBlank()) continue
            out.add(
                LiveReactionEvent(
                    userId = obj.optLong("user_id", 0L),
                    emoji = emoji,
                    count = obj.optInt("count", 1).coerceIn(1, 25)
                )
            )
        }
        return out
    }

    private fun parseViewers(arr: JSONArray?): List<LiveViewerMember> {
        if (arr == null) return emptyList()
        val out = ArrayList<LiveViewerMember>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val uid = obj.optLong("user_id", obj.optLong("id", 0L))
            if (uid <= 0L) continue
            val role = when {
                obj.optBoolean("is_host", false) -> LiveRole.BROADCASTER
                obj.optBoolean("is_moderator", false) -> LiveRole.MODERATOR
                else -> LiveRole.fromString(firstNonBlank(obj, "role"))
            }
            out.add(
                LiveViewerMember(
                    userId = uid,
                    displayName = firstNonBlank(obj, "name", "display_name", "username") ?: "Viewer",
                    handle = firstNonBlank(obj, "username", "handle") ?: "",
                    avatarUrl = firstNonBlank(obj, "avatar", "avatar_url", "profile_image_url"),
                    isVerified = obj.optBoolean("is_verified", false),
                    role = role
                )
            )
        }
        return out
    }

    private fun parseSignals(arr: JSONArray?, streamId: String): List<LiveSignalEvent> {
        if (arr == null) return emptyList()
        val out = ArrayList<LiveSignalEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("type", "").trim().lowercase(Locale.US)
            if (type.isBlank()) continue
            val rawPayload = obj.opt("payload")
            val payloadStr = when (rawPayload) {
                is JSONObject -> rawPayload.toString()
                is String -> rawPayload
                else -> "{}"
            }
            out.add(
                LiveSignalEvent(
                    id = obj.optLong("id", 0L),
                    streamId = obj.optString("stream_id", streamId),
                    fromUserId = obj.optLong("from_user_id", obj.optLong("sender_id", 0L)),
                    toUserId = obj.optLong("to_user_id", obj.optLong("target_user_id", 0L)),
                    type = type,
                    payloadJson = payloadStr,
                    createdAtMs = parseEpochMs(obj, "created_at_ms", "created_at") ?: 0L
                )
            )
        }
        return out
    }

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.optString(k).trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
        }
        return null
    }

    private fun parseEpochMs(obj: JSONObject, vararg keys: String): Long? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val asLong = obj.optLong(k, Long.MIN_VALUE)
            if (asLong != Long.MIN_VALUE && asLong > 0L) {
                // Convert seconds to millis if backend sends 10-digit unix timestamp
                return if (asLong < 10_000_000_000L) asLong * 1000L else asLong
            }
            val asStr = obj.optString(k).trim()
            if (asStr.isNotEmpty() && !asStr.equals("null", ignoreCase = true)) {
                parseIsoToMillis(asStr)?.let { return it }
            }
        }
        return null
    }

    private fun parseIsoToMillis(raw: String): Long? {
        val formats = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in formats) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                fmt.parse(raw)?.time?.let { return it }
            } catch (_: Exception) {
            }
        }
        return null
    }
}
