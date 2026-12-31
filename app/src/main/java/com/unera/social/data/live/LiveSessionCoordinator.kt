package com.unera.social.data.live

import android.content.Context
import android.content.Intent
import com.unera.social.data.UserApiService
import com.unera.social.model.User
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.VideoTrack

/**
 * LiveSessionCoordinator
 *
 * Modular state & side-effect coordinator for the Live Streaming experience so we keep
 * `FeatheredViewModel` minimal and cleanly isolated from high-frequency live updates.
 *
 * Guarantees:
 * - Zero fake viewer counts or locally generated comments.
 * - Real follow/unfollow calls via `UserApiService.followUser` / `unfollowUser`.
 * - Real HTTP calls to `https://featheredsocial.site/api/live/...` via `LiveStreamApiService`.
 * - Explicit `BackendUnavailable` notice if the `/api/live/` endpoints are not deployed yet on the server.
 * - Gift sending strictly disabled unless the backend explicitly returns `wallet_enabled = true`.
 * - Proper camera, coroutine, and overlay cleanup on exit.
 */
class LiveSessionCoordinator(
    private val appContext: Context,
    private val onFollowStateSynced: (targetUserId: Long, isFollowing: Boolean) -> Unit = { _, _ -> }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller = LiveStreamController()
    val broadcastManager = LiveBroadcastManager(appContext)

    private val _uiState = MutableStateFlow(LiveUiState())
    val uiState: StateFlow<LiveUiState> = _uiState.asStateFlow()

    val localVideoTrack: StateFlow<VideoTrack?> = broadcastManager.localVideoTrack
    val eglBaseContext: EglBase.Context?
        get() = broadcastManager.eglBaseContext

    private var activeUser: User? = null
    private var activeAuthToken: String? = null
    private var eventsCursor: Long = 0L

    private var pollJob: Job? = null
    private var maintenanceJob: Job? = null
    private var durationJob: Job? = null
    private var shareBannerJob: Job? = null

    fun openBroadcastSetup(currentUser: User, authToken: String?) {
        activeUser = currentUser
        activeAuthToken = authToken
        controller.reset()
        eventsCursor = 0L
        _uiState.value = LiveUiState(
            isOpen = true,
            showSetupSheet = true,
            status = LiveStreamStatus.PREPARING,
            micEnabled = true,
            cameraEnabled = true,
            isFrontCamera = true
        )
    }

    fun startCameraPreviewIfPermitted(frontCamera: Boolean = true) {
        val started = broadcastManager.startPreview(frontCamera)
        if (!started) {
            val err = broadcastManager.cameraError.value
            if (!err.isNullOrBlank()) {
                _uiState.update { it.copy(errorMessage = err) }
            }
        } else {
            _uiState.update { it.copy(errorMessage = null, isFrontCamera = broadcastManager.isFrontCamera.value) }
        }
    }

    fun goLive(title: String, currentUser: User, authToken: String?) {
        activeUser = currentUser
        activeAuthToken = authToken
        val cleanTitle = title.trim()

        _uiState.update {
            it.copy(
                showSetupSheet = false,
                status = LiveStreamStatus.CONNECTING,
                errorMessage = null,
                backendNotice = null
            )
        }

        // Ensure local camera preview is active right away for broadcaster feedback.
        startCameraPreviewIfPermitted(_uiState.value.isFrontCamera)

        scope.launch {
            when (
                val result = LiveStreamApiService.createStream(
                    title = cleanTitle,
                    userId = currentUser.id,
                    userName = currentUser.name,
                    userHandle = currentUser.username,
                    userAvatar = currentUser.profileImageUrl.ifBlank { null },
                    userVerified = currentUser.isVerified,
                    authToken = authToken
                )
            ) {
                is LiveApiResult.Success -> {
                    val session = result.data.copy(
                        role = LiveRole.BROADCASTER,
                        title = result.data.title.ifBlank { cleanTitle },
                        status = LiveStreamStatus.LIVE
                    )
                    _uiState.update {
                        it.copy(
                            session = session,
                            status = LiveStreamStatus.LIVE,
                            elapsedSeconds = 0L,
                            reactionCounts = session.reactionCounts,
                            backendNotice = null,
                            errorMessage = null
                        )
                    }
                    startSessionLoops(session.id)
                }

                is LiveApiResult.BackendUnavailable -> {
                    // Do NOT fake viewer counts or comments. Keep the real camera preview usable
                    // and clearly inform the broadcaster that the server live API isn't deployed yet.
                    val localPreviewSession = LiveStreamSession(
                        id = "preview_local",
                        title = cleanTitle,
                        broadcasterId = currentUser.id,
                        broadcasterName = currentUser.name,
                        broadcasterHandle = currentUser.username,
                        broadcasterAvatar = currentUser.profileImageUrl.ifBlank { null },
                        broadcasterVerified = currentUser.isVerified,
                        isFollowingBroadcaster = false,
                        role = LiveRole.BROADCASTER,
                        status = LiveStreamStatus.BACKEND_UNAVAILABLE,
                        viewerCount = 0,
                        startedAtEpochMs = System.currentTimeMillis(),
                        r2RecordingEnabled = false,
                        walletEnabled = false
                    )
                    _uiState.update {
                        it.copy(
                            session = localPreviewSession,
                            status = LiveStreamStatus.BACKEND_UNAVAILABLE,
                            backendNotice = "Live backend (/api/live/create) is not deployed yet. Camera preview is active locally; no viewers or comments are connected."
                        )
                    }
                    startMaintenanceLoop()
                }

                is LiveApiResult.Unauthorized -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.ERROR,
                            errorMessage = result.message
                        )
                    }
                }

                is LiveApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.ERROR,
                            errorMessage = result.message
                        )
                    }
                }
            }
        }
    }

    fun joinStream(streamId: String, currentUser: User, authToken: String?) {
        activeUser = currentUser
        activeAuthToken = authToken
        controller.reset()
        eventsCursor = 0L
        _uiState.value = LiveUiState(
            isOpen = true,
            showSetupSheet = false,
            status = LiveStreamStatus.CONNECTING
        )

        scope.launch {
            when (val res = LiveStreamApiService.fetchStream(streamId, currentUser.id, authToken)) {
                is LiveApiResult.Success -> {
                    val session = res.data
                    _uiState.update {
                        it.copy(
                            session = session,
                            status = session.status,
                            reactionCounts = session.reactionCounts,
                            errorMessage = null
                        )
                    }
                    if (session.status != LiveStreamStatus.ENDED) {
                        startSessionLoops(session.id)
                    }
                }

                is LiveApiResult.BackendUnavailable -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.BACKEND_UNAVAILABLE,
                            backendNotice = res.message
                        )
                    }
                }

                is LiveApiResult.Unauthorized -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.ERROR,
                            errorMessage = res.message
                        )
                    }
                }

                is LiveApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.ERROR,
                            errorMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun sendComment(rawText: String) {
        val text = rawText.trim()
        if (text.isBlank()) return
        val state = _uiState.value
        val session = state.session ?: return
        val user = activeUser ?: return

        if (state.status == LiveStreamStatus.BACKEND_UNAVAILABLE) {
            _uiState.update {
                it.copy(errorMessage = "Comments require the live backend (/api/live/${session.id}/comments).")
            }
            return
        }

        _uiState.update { it.copy(isSendingComment = true, errorMessage = null) }
        scope.launch {
            when (
                val res = LiveStreamApiService.sendComment(
                    streamId = session.id,
                    text = text,
                    userId = user.id,
                    authToken = activeAuthToken
                )
            ) {
                is LiveApiResult.Success -> {
                    _uiState.update { current ->
                        val (chat, overlay) = controller.mergeComments(
                            currentChat = current.comments,
                            currentOverlay = current.overlayComments,
                            incoming = listOf(res.data),
                            blockedUserIds = current.blockedUserIds
                        )
                        current.copy(
                            comments = chat,
                            overlayComments = overlay,
                            isSendingComment = false
                        )
                    }
                }

                is LiveApiResult.BackendUnavailable -> {
                    _uiState.update {
                        it.copy(
                            isSendingComment = false,
                            backendNotice = res.message
                        )
                    }
                }

                is LiveApiResult.Unauthorized -> {
                    _uiState.update {
                        it.copy(
                            isSendingComment = false,
                            errorMessage = res.message
                        )
                    }
                }

                is LiveApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isSendingComment = false,
                            errorMessage = res.message
                        )
                    }
                }
            }
        }
    }

    fun triggerReaction(type: LiveReactionType) {
        val state = _uiState.value
        val session = state.session
        // Local animation particle feedback is immediate and capped; server counts sync in batches.
        _uiState.update { current ->
            val (counts, hearts) = controller.recordLocalReaction(
                type = type,
                currentCounts = current.reactionCounts,
                currentHearts = current.floatingHearts
            )
            current.copy(
                reactionCounts = if (session != null && current.status != LiveStreamStatus.BACKEND_UNAVAILABLE) {
                    counts
                } else {
                    current.reactionCounts
                },
                floatingHearts = hearts
            )
        }
    }

    fun toggleFollowBroadcaster() {
        val state = _uiState.value
        val session = state.session ?: return
        val user = activeUser ?: return
        if (session.broadcasterId <= 0L || session.broadcasterId == user.id) return
        if (state.isFollowRequestInFlight) return

        val previous = session.isFollowingBroadcaster
        val target = !previous

        _uiState.update {
            it.copy(
                session = it.session?.copy(isFollowingBroadcaster = target),
                isFollowRequestInFlight = true,
                activeBanner = if (target) {
                    controller.createBanner(
                        title = "You followed ${session.broadcasterName}",
                        avatarUrl = session.broadcasterAvatar
                    )
                } else {
                    it.activeBanner
                }
            )
        }

        scope.launch {
            val ok = if (target) {
                UserApiService.followUser(user.id, session.broadcasterId)
            } else {
                UserApiService.unfollowUser(user.id, session.broadcasterId)
            }
            if (ok) {
                onFollowStateSynced(session.broadcasterId, target)
                _uiState.update { it.copy(isFollowRequestInFlight = false) }
            } else {
                // Roll back optimistic toggle if backend failed.
                _uiState.update {
                    it.copy(
                        session = it.session?.copy(isFollowingBroadcaster = previous),
                        isFollowRequestInFlight = false,
                        errorMessage = "Could not update follow status. Please try again."
                    )
                }
            }
        }
    }

    fun deleteComment(commentId: String) {
        val session = _uiState.value.session ?: return
        val user = activeUser ?: return
        if (session.role != LiveRole.BROADCASTER && session.role != LiveRole.MODERATOR) return

        _uiState.update { current ->
            val (chat, overlay) = controller.removeCommentById(current.comments, current.overlayComments, commentId)
            current.copy(comments = chat, overlayComments = overlay)
        }

        if (_uiState.value.status == LiveStreamStatus.BACKEND_UNAVAILABLE) return
        scope.launch {
            LiveStreamApiService.deleteComment(session.id, commentId, user.id, activeAuthToken)
        }
    }

    fun moderateViewer(targetUserId: Long, action: String) {
        val session = _uiState.value.session ?: return
        val user = activeUser ?: return
        if (session.role != LiveRole.BROADCASTER && session.role != LiveRole.MODERATOR) return
        if (targetUserId <= 0L || targetUserId == user.id) return

        _uiState.update { current ->
            val updatedBlocked = if (action == "block") current.blockedUserIds + targetUserId else current.blockedUserIds
            val (chat, overlay) = controller.removeCommentsByUser(current.comments, current.overlayComments, targetUserId)
            current.copy(
                blockedUserIds = updatedBlocked,
                comments = chat,
                overlayComments = overlay,
                viewers = current.viewers.filterNot { it.userId == targetUserId }
            )
        }

        if (_uiState.value.status == LiveStreamStatus.BACKEND_UNAVAILABLE) return
        scope.launch {
            LiveStreamApiService.moderateViewer(session.id, targetUserId, action, user.id, activeAuthToken)
        }
    }

    fun shareCurrentStream(context: Context) {
        val session = _uiState.value.session
        val shareText = if (session != null && session.id != "preview_local") {
            "Watch ${session.broadcasterName} LIVE on Feathered: https://featheredsocial.site/live/${session.id}"
        } else {
            "Join live moments on Feathered: https://featheredsocial.site"
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        context.startActivity(Intent.createChooser(intent, "Share live stream"))
        showShareConfirmation()
    }

    private fun showShareConfirmation() {
        shareBannerJob?.cancel()
        _uiState.update { it.copy(shareConfirmationVisible = true) }
        shareBannerJob = scope.launch {
            delay(2_200L)
            _uiState.update { it.copy(shareConfirmationVisible = false) }
        }
    }

    fun toggleMic() {
        val next = !_uiState.value.micEnabled
        broadcastManager.setMicEnabled(next)
        _uiState.update { it.copy(micEnabled = next) }
    }

    fun toggleCamera() {
        val next = !_uiState.value.cameraEnabled
        broadcastManager.setCameraEnabled(next)
        _uiState.update { it.copy(cameraEnabled = next) }
    }

    fun flipCamera() {
        broadcastManager.flipCamera { isFront ->
            _uiState.update { it.copy(isFrontCamera = isFront) }
        }
    }

    fun setShowChatSheet(show: Boolean) {
        _uiState.update { it.copy(showChatSheet = show) }
    }

    fun setShowGiftSheet(show: Boolean) {
        _uiState.update { it.copy(showGiftSheet = show) }
    }

    fun setShowModerationSheet(show: Boolean) {
        _uiState.update { it.copy(showModerationSheet = show) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun endOrLeaveLive() {
        val state = _uiState.value
        val session = state.session
        val user = activeUser
        val isBroadcaster = session?.role == LiveRole.BROADCASTER

        stopLoops()
        broadcastManager.stop()

        if (isBroadcaster && session != null && session.id != "preview_local" && user != null) {
            scope.launch {
                val res = LiveStreamApiService.endStream(session.id, user.id, activeAuthToken)
                val recordingMsg = when (res) {
                    is LiveApiResult.Success -> {
                        if (res.data.r2RecordingTriggered) {
                            "Recording saved to processing queue."
                        } else {
                            null
                        }
                    }
                    else -> null
                }
                _uiState.value = LiveUiState(lastRecordingMessage = recordingMsg)
                controller.reset()
            }
        } else {
            _uiState.value = LiveUiState()
            controller.reset()
        }
    }

    fun dismissSetupAndClose() {
        stopLoops()
        broadcastManager.stop()
        controller.reset()
        _uiState.value = LiveUiState()
    }

    private fun startSessionLoops(streamId: String) {
        startMaintenanceLoop()
        startDurationLoop()
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                val user = activeUser ?: break
                val res = LiveStreamApiService.pollEvents(
                    streamId = streamId,
                    afterCursor = eventsCursor,
                    userId = user.id,
                    authToken = activeAuthToken
                )
                when (res) {
                    is LiveApiResult.Success -> {
                        val payload = res.data
                        eventsCursor = maxOf(eventsCursor, payload.cursor)
                        _uiState.update { current ->
                            val (chat, overlay) = controller.mergeComments(
                                currentChat = current.comments,
                                currentOverlay = current.overlayComments,
                                incoming = payload.comments,
                                blockedUserIds = current.blockedUserIds
                            )
                            val (reactions, hearts) = controller.applyRemoteReactionCounts(
                                serverCounts = payload.reactionCounts,
                                currentCounts = current.reactionCounts,
                                currentHearts = current.floatingHearts
                            )
                            val banner = when {
                                !payload.giftNoticeTitle.isNullOrBlank() ->
                                    controller.createBanner(
                                        title = payload.giftNoticeTitle,
                                        subtitle = payload.giftNoticeSubtitle.orEmpty(),
                                        isGift = true
                                    )
                                !payload.newFollowerName.isNullOrBlank() ->
                                    controller.createBanner(
                                        title = "${payload.newFollowerName} followed",
                                        avatarUrl = payload.newFollowerAvatar
                                    )
                                else -> current.activeBanner
                            }
                            current.copy(
                                status = payload.status,
                                session = current.session?.copy(
                                    viewerCount = payload.viewerCount,
                                    status = payload.status,
                                    r2RecordingStatus = payload.r2RecordingStatus ?: current.session.r2RecordingStatus,
                                    playbackUrl = payload.playbackUrl ?: current.session.playbackUrl
                                ),
                                comments = chat,
                                overlayComments = overlay,
                                reactionCounts = reactions,
                                floatingHearts = hearts,
                                viewers = if (payload.viewers.isNotEmpty()) payload.viewers else current.viewers,
                                activeBanner = banner
                            )
                        }
                        if (payload.status == LiveStreamStatus.ENDED) {
                            break
                        }
                    }

                    is LiveApiResult.BackendUnavailable -> {
                        _uiState.update {
                            it.copy(
                                status = LiveStreamStatus.BACKEND_UNAVAILABLE,
                                backendNotice = res.message
                            )
                        }
                        break
                    }

                    is LiveApiResult.Error, is LiveApiResult.Unauthorized -> {
                        // Keep live UI responsive on transient blips; next poll retries cleanly.
                    }
                }
                delay(1_500L)
            }
        }
    }

    private fun startDurationLoop() {
        durationJob?.cancel()
        durationJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                _uiState.update { current ->
                    if (current.status == LiveStreamStatus.LIVE) {
                        current.copy(elapsedSeconds = current.elapsedSeconds + 1L)
                    } else current
                }
            }
        }
    }

    private fun startMaintenanceLoop() {
        maintenanceJob?.cancel()
        maintenanceJob = scope.launch {
            while (isActive) {
                delay(400L)
                val now = System.currentTimeMillis()

                // Flush batched reactions to backend on throttled window
                val currentSession = _uiState.value.session
                val user = activeUser
                if (
                    currentSession != null &&
                    currentSession.id != "preview_local" &&
                    _uiState.value.status == LiveStreamStatus.LIVE &&
                    user != null &&
                    controller.shouldFlushReactionBatch(now)
                ) {
                    val batch = controller.drainPendingReactionBatch(now)
                    if (batch.isNotEmpty()) {
                        launch {
                            val res = LiveStreamApiService.sendReactionBatch(
                                streamId = currentSession.id,
                                batch = batch,
                                userId = user.id,
                                authToken = activeAuthToken
                            )
                            if (res is LiveApiResult.Error) {
                                controller.restoreFailedReactionBatch(batch)
                            }
                        }
                    }
                }

                // Prune expired overlay comments, floating hearts, and transient banners
                _uiState.update { current ->
                    val prunedOverlay = controller.pruneOverlayComments(
                        current.overlayComments,
                        nowMs = now,
                        blockedUserIds = current.blockedUserIds
                    )
                    val prunedHearts = controller.pruneExpiredHearts(current.floatingHearts, nowMs = now)
                    val prunedBanner = controller.pruneExpiredBanner(current.activeBanner, nowMs = now)
                    if (
                        prunedOverlay.size == current.overlayComments.size &&
                        prunedHearts.size == current.floatingHearts.size &&
                        prunedBanner?.id == current.activeBanner?.id
                    ) {
                        current
                    } else {
                        current.copy(
                            overlayComments = prunedOverlay,
                            floatingHearts = prunedHearts,
                            activeBanner = prunedBanner
                        )
                    }
                }
            }
        }
    }

    private fun stopLoops() {
        pollJob?.cancel()
        pollJob = null
        maintenanceJob?.cancel()
        maintenanceJob = null
        durationJob?.cancel()
        durationJob = null
        shareBannerJob?.cancel()
        shareBannerJob = null
    }

    fun formatDuration(seconds: Long): String = controller.formatDuration(seconds)

    fun formatViewerCount(count: Int): String = controller.formatViewerCount(count)
}
