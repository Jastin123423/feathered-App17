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

sealed class LiveApiResult<out T> {
    data class Success<T>(val data: T) : LiveApiResult<T>()
    data class BackendUnavailable(val statusCode: Int, val message: String) : LiveApiResult<Nothing>()
    data class Unauthorized(val message: String) : LiveApiResult<Nothing>()
    data class Error(val statusCode: Int, val message: String) : LiveApiResult<Nothing>()
}

data class LiveEventsPayload(
    val cursor: Long,
    val viewerCount: Int,
    val status: LiveStreamStatus,
    val comments: List<LiveComment>,
    val reactionCounts: Map<LiveReactionType, Long>,
    val viewers: List<LiveViewerMember>,
    val newFollowerName: String? = null,
    val newFollowerAvatar: String? = null,
    val giftNoticeTitle: String? = null,
    val giftNoticeSubtitle: String? = null,
    val r2RecordingStatus: String? = null,
    val playbackUrl: String? = null
)

data class LiveEndPayload(
    val streamId: String,
    val r2RecordingTriggered: Boolean,
    val r2RecordingStatus: String?,
    val playbackUrl: String?
)

/**
 * LiveStreamApiService
 *
 * Real HTTP client targeting the Feathered backend convention (`https://featheredsocial.site/api/live/...`)
 * with `x-user-id` and optional `Authorization: Bearer <token>` headers matching `CallsApiService`.
 *
 * IMPORTANT: Never returns fabricated viewer counts, mock comments, or fake wallet balances.
 * If the server has not yet deployed the `/api/live/` endpoints (404/501), returns `LiveApiResult.BackendUnavailable`.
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
                404, 405, 501 -> "Live streaming API endpoint is not deployed on the server yet."
                401, 403 -> "Sign in to access live streaming."
                else -> "Request failed (HTTP $code)."
            }
        }
        return when (code) {
            404, 405, 501 -> LiveApiResult.BackendUnavailable(code, msg)
            401, 403 -> LiveApiResult.Unauthorized(msg)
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

    suspend fun createStream(
        title: String,
        userId: Long,
        userName: String,
        userHandle: String,
        userAvatar: String?,
        userVerified: Boolean,
        authToken: String?
    ): LiveApiResult<LiveStreamSession> = try {
        val payload = JSONObject().apply {
            put("title", title.trim())
            put("host_id", userId)
            put("record_to_r2", true)
        }
        val resp = execute(
            endpoint = "/api/live/create",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val streamObj = root.optJSONObject("stream") ?: root
            val session = parseSession(
                obj = streamObj,
                fallbackRole = LiveRole.BROADCASTER,
                fallbackBroadcasterId = userId,
                fallbackName = userName,
                fallbackHandle = userHandle,
                fallbackAvatar = userAvatar,
                fallbackVerified = userVerified
            )
            LiveApiResult.Success(session)
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Unable to connect to live streaming server.")
    }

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
            val streamObj = root.optJSONObject("stream") ?: root
            val session = parseSession(
                obj = streamObj,
                fallbackRole = if (streamObj.optLong("host_id") == userId && userId > 0L) {
                    LiveRole.BROADCASTER
                } else {
                    LiveRole.VIEWER
                },
                fallbackBroadcasterId = streamObj.optLong("host_id"),
                fallbackName = streamObj.optString("host_name").ifBlank { "Creator" },
                fallbackHandle = streamObj.optString("host_handle"),
                fallbackAvatar = streamObj.optString("host_avatar").ifBlank { null },
                fallbackVerified = streamObj.optBoolean("host_verified", false)
            )
            LiveApiResult.Success(session)
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Unable to load live stream.")
    }

    suspend fun pollEvents(
        streamId: String,
        afterCursor: Long,
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveEventsPayload> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val resp = execute(
            endpoint = "/api/live/$encoded/events?after=$afterCursor",
            method = "GET",
            userId = userId,
            authToken = authToken,
            timeoutMs = 7_000
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val cursor = root.optLong("cursor", afterCursor)
            val viewerCount = root.optInt("viewer_count", root.optInt("viewers_count", 0)).coerceAtLeast(0)
            val statusStr = root.optString("status", "live").lowercase()
            val status = when (statusStr) {
                "ended", "stopped", "offline" -> LiveStreamStatus.ENDED
                "connecting", "starting" -> LiveStreamStatus.CONNECTING
                else -> LiveStreamStatus.LIVE
            }
            val comments = parseComments(root.optJSONArray("comments"), streamId)
            val reactions = parseReactionCounts(root.optJSONObject("reactions"))
            val viewers = parseViewers(root.optJSONArray("viewers"))
            val latestFollower = root.optJSONObject("latest_follower")
            val latestGift = root.optJSONObject("latest_gift")

            LiveApiResult.Success(
                LiveEventsPayload(
                    cursor = cursor,
                    viewerCount = viewerCount,
                    status = status,
                    comments = comments,
                    reactionCounts = reactions,
                    viewers = viewers,
                    newFollowerName = latestFollower?.optString("name")?.ifBlank { null },
                    newFollowerAvatar = latestFollower?.optString("avatar")?.ifBlank { null },
                    giftNoticeTitle = latestGift?.optString("title")?.ifBlank { null },
                    giftNoticeSubtitle = latestGift?.optString("subtitle")?.ifBlank { null },
                    r2RecordingStatus = root.optString("recording_status").ifBlank { null },
                    playbackUrl = root.optString("playback_url").ifBlank { null }
                )
            )
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Live updates temporarily unavailable.")
    }

    suspend fun sendComment(
        streamId: String,
        text: String,
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveComment> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("text", text.trim())
            put("user_id", userId)
        }
        val resp = execute(
            endpoint = "/api/live/$encoded/comments",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            val commentObj = root.optJSONObject("comment") ?: root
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

    suspend fun deleteComment(
        streamId: String,
        commentId: String,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encodedStream = URLEncoder.encode(streamId, "UTF-8")
        val encodedComment = URLEncoder.encode(commentId, "UTF-8")
        val resp = execute(
            endpoint = "/api/live/$encodedStream/comments/$encodedComment",
            method = "DELETE",
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) mapFailure(resp.code, resp.body) else LiveApiResult.Success(true)
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to remove comment.")
    }

    suspend fun sendReactionBatch(
        streamId: String,
        batch: Map<LiveReactionType, Long>,
        userId: Long,
        authToken: String?
    ): LiveApiResult<Map<LiveReactionType, Long>> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val reactionsJson = JSONObject()
        batch.forEach { (type, count) ->
            if (count > 0L) reactionsJson.put(type.wireKey, count)
        }
        val payload = JSONObject().apply {
            put("reactions", reactionsJson)
        }
        val resp = execute(
            endpoint = "/api/live/$encoded/reactions",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            LiveApiResult.Success(parseReactionCounts(root.optJSONObject("reactions")))
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to sync reactions.")
    }

    suspend fun moderateViewer(
        streamId: String,
        targetUserId: Long,
        action: String, // "remove" or "block"
        userId: Long,
        authToken: String?
    ): LiveApiResult<Boolean> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("target_user_id", targetUserId)
            put("action", action)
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

    suspend fun endStream(
        streamId: String,
        userId: Long,
        authToken: String?
    ): LiveApiResult<LiveEndPayload> = try {
        val encoded = URLEncoder.encode(streamId, "UTF-8")
        val payload = JSONObject().apply {
            put("finalize_recording", true)
        }
        val resp = execute(
            endpoint = "/api/live/$encoded/end",
            method = "POST",
            body = payload.toString(),
            userId = userId,
            authToken = authToken
        )
        if (resp.code !in 200..299) {
            mapFailure(resp.code, resp.body)
        } else {
            val root = JSONObject(resp.body)
            LiveApiResult.Success(
                LiveEndPayload(
                    streamId = streamId,
                    r2RecordingTriggered = root.optBoolean("recording_triggered", root.optBoolean("r2_recording", false)),
                    r2RecordingStatus = root.optString("recording_status").ifBlank { null },
                    playbackUrl = root.optString("playback_url").ifBlank { null }
                )
            )
        }
    } catch (e: Exception) {
        LiveApiResult.Error(-1, e.message ?: "Failed to end live stream.")
    }

    private fun parseSession(
        obj: JSONObject,
        fallbackRole: LiveRole,
        fallbackBroadcasterId: Long,
        fallbackName: String,
        fallbackHandle: String,
        fallbackAvatar: String?,
        fallbackVerified: Boolean
    ): LiveStreamSession {
        val id = obj.optString("id").ifBlank { obj.optString("stream_id") }
        val statusStr = obj.optString("status", "live").lowercase()
        val status = when (statusStr) {
            "ended", "stopped", "offline" -> LiveStreamStatus.ENDED
            "connecting", "starting", "preparing" -> LiveStreamStatus.CONNECTING
            else -> LiveStreamStatus.LIVE
        }
        return LiveStreamSession(
            id = id,
            title = obj.optString("title"),
            broadcasterId = obj.optLong("host_id", obj.optLong("broadcaster_id", fallbackBroadcasterId)),
            broadcasterName = obj.optString("host_name", obj.optString("broadcaster_name", fallbackName)).ifBlank { fallbackName },
            broadcasterHandle = obj.optString("host_handle", fallbackHandle),
            broadcasterAvatar = obj.optString("host_avatar").ifBlank { fallbackAvatar },
            broadcasterVerified = obj.optBoolean("host_verified", fallbackVerified),
            isFollowingBroadcaster = obj.optBoolean("is_following", false),
            role = fallbackRole,
            status = status,
            viewerCount = obj.optInt("viewer_count", 0).coerceAtLeast(0),
            startedAtEpochMs = obj.optLong("started_at_ms", System.currentTimeMillis()),
            playbackUrl = obj.optString("playback_url").ifBlank { obj.optString("hls_url").ifBlank { null } },
            ingestUrl = obj.optString("ingest_url").ifBlank { obj.optString("whip_url").ifBlank { null } },
            r2RecordingEnabled = obj.optBoolean("r2_recording_enabled", obj.optBoolean("record_to_r2", false)),
            r2RecordingStatus = obj.optString("recording_status").ifBlank { null },
            reactionCounts = parseReactionCounts(obj.optJSONObject("reactions")),
            walletEnabled = obj.optBoolean("wallet_enabled", false),
            walletDisabledReason = obj.optString(
                "wallet_disabled_reason",
                "Virtual gifts and wallets are not enabled on this server yet."
            )
        )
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
        val text = obj.optString("text", obj.optString("content")).trim()
        if (text.isBlank()) return null
        val id = obj.optString("id").ifBlank {
            "${obj.optLong("user_id")}_${obj.optLong("created_at_ms", System.currentTimeMillis())}_${text.hashCode()}"
        }
        return LiveComment(
            id = id,
            streamId = obj.optString("stream_id", streamId),
            userId = obj.optLong("user_id", 0L),
            displayName = obj.optString("display_name", obj.optString("username", "Viewer")).ifBlank { "Viewer" },
            handle = obj.optString("handle", obj.optString("username", "")),
            avatarUrl = obj.optString("avatar_url", obj.optString("avatar", "")).ifBlank { null },
            text = text,
            isVerified = obj.optBoolean("is_verified", false),
            role = LiveRole.fromString(obj.optString("role")),
            createdAtMs = obj.optLong("created_at_ms", System.currentTimeMillis()),
            isPinned = obj.optBoolean("is_pinned", false)
        )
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

    private fun parseViewers(arr: JSONArray?): List<LiveViewerMember> {
        if (arr == null) return emptyList()
        val out = ArrayList<LiveViewerMember>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val uid = obj.optLong("user_id", obj.optLong("id", 0L))
            if (uid <= 0L) continue
            out.add(
                LiveViewerMember(
                    userId = uid,
                    displayName = obj.optString("display_name", obj.optString("name", "Viewer")).ifBlank { "Viewer" },
                    handle = obj.optString("handle", obj.optString("username", "")),
                    avatarUrl = obj.optString("avatar_url", obj.optString("avatar", "")).ifBlank { null },
                    isVerified = obj.optBoolean("is_verified", false),
                    role = LiveRole.fromString(obj.optString("role"))
                )
            )
        }
        return out
    }
}
