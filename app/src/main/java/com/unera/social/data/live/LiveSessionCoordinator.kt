package com.unera.social.data.live

import android.content.Context
import android.content.Intent
import com.unera.social.data.UserApiService
import com.unera.social.data.calls.CallsApiService
import com.unera.social.data.calls.IceServerEntry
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
import org.json.JSONObject
import org.webrtc.EglBase
import org.webrtc.VideoTrack

/**
 * LiveSessionCoordinator
 *
 * Production coordinator connecting the Live Streaming UI & star-topology WebRTC engine
 * directly to all Feathered backend endpoints:
 * - GET    /api/live/streams (?status=ended, ?host_id=, ?limit=)
 * - POST   /api/live/streams
 * - GET / PATCH / POST / DELETE /api/live/:id
 * - GET    /api/live/:id/sync
 * - POST / DELETE /api/live/:id/comment
 * - POST   /api/live/:id/react (1..25 bursts, kicked/blocked enforced)
 * - POST   /api/live/:id/signal (star-topology WebRTC viewer <-> host)
 * - POST   /api/live/:id/moderate (kick, block, promote_mod, demote_mod)
 */
class LiveSessionCoordinator(
    private val appContext: Context,
    private val onFollowStateSynced: (targetUserId: Long, isFollowing: Boolean) -> Unit = { _, _ -> },
    private val onStreamEnded: (streamId: String, playbackUrl: String?) -> Unit = { _, _ -> }
) : LiveSignalEmitter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller = LiveStreamController()
    val broadcastManager = LiveBroadcastManager(appContext)

    private val _uiState = MutableStateFlow(LiveUiState())
    val uiState: StateFlow<LiveUiState> = _uiState.asStateFlow()

    val localVideoTrack: StateFlow<VideoTrack?> = broadcastManager.localVideoTrack
    val remoteVideoTrack: StateFlow<VideoTrack?> = broadcastManager.remoteVideoTrack
    val eglBaseContext: EglBase.Context?
        get() = broadcastManager.eglBaseContext

    private var activeUser: User? = null
    private var activeAuthToken: String? = null
    private var commentCursor: Long = 0L
    private var reactionCursor: Long = 0L
    private var signalCursor: Long = 0L

    private var syncJob: Job? = null
    private var heartbeatJob: Job? = null
    private var maintenanceJob: Job? = null
    private var durationJob: Job? = null
    private var shareBannerJob: Job? = null
    private var offerRetryJob: Job? = null
    private var turnFallbackJob: Job? = null

    private var viewerOfferReceived: Boolean = false
    private var viewerIceConnected: Boolean = false
    private var viewerTurnRetrySent: Boolean = false

    fun openBroadcastSetup(currentUser: User, authToken: String?) {
        activeUser = currentUser
        activeAuthToken = authToken
        controller.reset()
        commentCursor = 0L
        reactionCursor = 0L
        signalCursor = 0L
        _uiState.value = LiveUiState(
            isOpen = true,
            showSetupSheet = true,
            status = LiveStreamStatus.PREPARING,
            micEnabled = true,
            cameraEnabled = true,
            isFrontCamera = true
        )
        refreshDiscoveryStreams(currentUser, authToken)
    }

    fun refreshDiscoveryStreams(currentUser: User? = activeUser, authToken: String? = activeAuthToken) {
        val user = currentUser ?: return
        _uiState.update { it.copy(isDiscoveryLoading = true, discoveryError = null) }
        scope.launch {
            val activeRes = LiveStreamApiService.listStreams(
                status = null,
                limit = 20,
                userId = user.id,
                authToken = authToken
            )
            val replayRes = LiveStreamApiService.listStreams(
                status = "ended",
                limit = 20,
                userId = user.id,
                authToken = authToken
            )
            _uiState.update { current ->
                current.copy(
                    activeStreams = (activeRes as? LiveApiResult.Success)?.data ?: current.activeStreams,
                    savedReplays = (replayRes as? LiveApiResult.Success)?.data ?: current.savedReplays,
                    isDiscoveryLoading = false,
                    discoveryError = when {
                        activeRes is LiveApiResult.Error -> activeRes.message
                        activeRes is LiveApiResult.Unauthorized -> activeRes.message
                        else -> null
                    }
                )
            }
        }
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
                backendNotice = null,
                kickedOrBlockedMessage = null
            )
        }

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
                    commentCursor = 0L
                    reactionCursor = 0L
                    signalCursor = 0L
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
                    startHostHeartbeatLoop(session.id)
                    startSessionLoops(session.id, isReplay = false)
                }

                is LiveApiResult.BackendUnavailable -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.BACKEND_UNAVAILABLE,
                            backendNotice = result.message
                        )
                    }
                }

                is LiveApiResult.Unauthorized -> {
                    _uiState.update {
                        it.copy(status = LiveStreamStatus.ERROR, errorMessage = result.message)
                    }
                }

                is LiveApiResult.Forbidden -> {
                    _uiState.update {
                        it.copy(status = LiveStreamStatus.ERROR, errorMessage = result.message)
                    }
                }

                is LiveApiResult.Error -> {
                    _uiState.update {
                        it.copy(status = LiveStreamStatus.ERROR, errorMessage = result.message)
                    }
                }
            }
        }
    }

    fun joinStream(streamId: String, currentUser: User, authToken: String?) {
        activeUser = currentUser
        activeAuthToken = authToken
        stopLoops()
        controller.reset()
        commentCursor = 0L
        reactionCursor = 0L
        signalCursor = 0L
        viewerOfferReceived = false
        viewerIceConnected = false
        viewerTurnRetrySent = false
        broadcastManager.ensureViewerSurfaceReady()

        _uiState.value = LiveUiState(
            isOpen = true,
            showSetupSheet = false,
            status = LiveStreamStatus.CONNECTING
        )

        scope.launch {
            when (val res = LiveStreamApiService.fetchStream(streamId, currentUser.id, authToken)) {
                is LiveApiResult.Success -> {
                    val session = res.data
                    val isReplay = session.status == LiveStreamStatus.ENDED
                    _uiState.update {
                        it.copy(
                            session = session,
                            status = session.status,
                            reactionCounts = session.reactionCounts,
                            errorMessage = null,
                            kickedOrBlockedMessage = null
                        )
                    }
                    if (!isReplay) {
                        // Always start /sync polling BEFORE sending join_request so we never miss an early offer.
                        startSessionLoops(session.id, isReplay = false)
                        if (session.role == LiveRole.BROADCASTER) {
                            startCameraPreviewIfPermitted(_uiState.value.isFrontCamera)
                            startHostHeartbeatLoop(session.id)
                        } else if (session.broadcasterId > 0L) {
                            broadcastManager.sendJoinRequest(
                                hostId = session.broadcasterId,
                                reason = LiveSignalParser.REASON_INITIAL,
                                emitter = this@LiveSessionCoordinator
                            )
                            scheduleViewerOfferRetry(session.broadcasterId)
                        }
                    } else {
                        // Load historical comments/reactions for replay view without polling loops.
                        loadReplayMetadata(session.id)
                    }
                }

                is LiveApiResult.Forbidden -> {
                    _uiState.update {
                        it.copy(
                            status = LiveStreamStatus.ERROR,
                            kickedOrBlockedMessage = if (res.isKickedOrBlocked) res.message else null,
                            errorMessage = res.message
                        )
                    }
                }

                is LiveApiResult.BackendUnavailable -> {
                    _uiState.update {
                        it.copy(status = LiveStreamStatus.BACKEND_UNAVAILABLE, backendNotice = res.message)
                    }
                }

                is LiveApiResult.Unauthorized -> {
                    _uiState.update {
                        it.copy(status = LiveStreamStatus.ERROR, errorMessage = res.message)
                    }
                }

                is LiveApiResult.Error -> {
                    _uiState.update {
                        it.copy(status = LiveStreamStatus.ERROR, errorMessage = res.message)
                    }
                }
            }
        }
    }

    private fun loadReplayMetadata(streamId: String) {
        val user = activeUser ?: return
        scope.launch {
            when (
                val res = LiveStreamApiService.syncStream(
                    streamId = streamId,
                    afterCommentId = 0L,
                    afterSignalId = 0L,
                    userId = user.id,
                    authToken = activeAuthToken
                )
            ) {
                is LiveApiResult.Success -> {
                    val payload = res.data
                    _uiState.update { current ->
                        val (chat, _) = controller.mergeComments(
                            currentChat = current.comments,
                            currentOverlay = emptyList(),
                            incoming = payload.comments,
                            deletedCommentIds = payload.deletedCommentIds,
                            blockedUserIds = current.blockedUserIds
                        )
                        current.copy(
                            comments = chat,
                            reactionCounts = if (payload.reactionCounts.isNotEmpty()) payload.reactionCounts else current.reactionCounts,
                            session = current.session?.copy(
                                viewerCount = payload.viewerCount,
                                playbackUrl = payload.playbackUrl ?: current.session.playbackUrl
                            )
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    fun updateStreamTitle(newTitle: String) {
        val clean = newTitle.trim()
        val session = _uiState.value.session ?: return
        val user = activeUser ?: return
        if (session.role != LiveRole.BROADCASTER) return

        _uiState.update {
            it.copy(
                showTitleEditDialog = false,
                session = it.session?.copy(title = clean)
            )
        }
        scope.launch {
            val res = LiveStreamApiService.patchStream(
                streamId = session.id,
                title = clean,
                userId = user.id,
                authToken = activeAuthToken
            )
            if (res is LiveApiResult.Error) {
                _uiState.update { it.copy(errorMessage = res.message) }
            }
        }
    }

    fun deleteSavedStream(streamId: String) {
        val user = activeUser ?: return
        scope.launch {
            when (val res = LiveStreamApiService.deleteStream(streamId, user.id, activeAuthToken)) {
                is LiveApiResult.Success -> {
                    _uiState.update { current ->
                        current.copy(
                            savedReplays = current.savedReplays.filterNot { it.id == streamId },
                            activeStreams = current.activeStreams.filterNot { it.id == streamId }
                        )
                    }
                    if (_uiState.value.session?.id == streamId) {
                        dismissSetupAndClose()
                    }
                }
                is LiveApiResult.Error -> _uiState.update { it.copy(errorMessage = res.message) }
                is LiveApiResult.Forbidden -> _uiState.update { it.copy(errorMessage = res.message) }
                else -> Unit
            }
        }
    }

    fun sendComment(rawText: String, type: String = "comment") {
        val text = rawText.trim()
        if (text.isBlank()) return
        val session = _uiState.value.session ?: return
        val user = activeUser ?: return

        if (type == "comment") {
            _uiState.update { it.copy(isSendingComment = true, errorMessage = null) }
        }
        scope.launch {
            when (
                val res = LiveStreamApiService.sendComment(
                    streamId = session.id,
                    text = text,
                    type = type,
                    userId = user.id,
                    authToken = activeAuthToken
                )
            ) {
                is LiveApiResult.Success -> {
                    commentCursor = LiveSignalParser.advanceCommentCursor(commentCursor, res.data.id)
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

                is LiveApiResult.Forbidden -> {
                    if (res.isKickedOrBlocked) {
                        handleKickedOrBlocked(res.message)
                    } else {
                        _uiState.update { it.copy(isSendingComment = false, errorMessage = res.message) }
                    }
                }

                is LiveApiResult.Unauthorized -> {
                    _uiState.update { it.copy(isSendingComment = false, errorMessage = res.message) }
                }

                is LiveApiResult.BackendUnavailable -> {
                    _uiState.update { it.copy(isSendingComment = false, backendNotice = res.message) }
                }

                is LiveApiResult.Error -> {
                    _uiState.update { it.copy(isSendingComment = false, errorMessage = res.message) }
                }
            }
        }
    }

    fun triggerReaction(type: LiveReactionType) {
        val state = _uiState.value
        if (state.kickedOrBlockedMessage != null) return
        _uiState.update { current ->
            val (counts, hearts) = controller.recordLocalReaction(
                type = type,
                currentCounts = current.reactionCounts,
                currentHearts = current.floatingHearts
            )
            current.copy(reactionCounts = counts, floatingHearts = hearts)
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
                if (target && session.status == LiveStreamStatus.LIVE) {
                    sendComment("${user.name} started following", type = "follow")
                }
                _uiState.update { it.copy(isFollowRequestInFlight = false) }
            } else {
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
        val comment = _uiState.value.comments.firstOrNull { it.id == commentId }
        val isAllowed = session.role == LiveRole.BROADCASTER ||
            session.role == LiveRole.MODERATOR ||
            (comment != null && comment.userId == user.id)
        if (!isAllowed) return

        _uiState.update { current ->
            val (chat, overlay) = controller.removeCommentById(current.comments, current.overlayComments, commentId)
            current.copy(comments = chat, overlayComments = overlay)
        }

        scope.launch {
            val res = LiveStreamApiService.deleteComment(session.id, commentId, user.id, activeAuthToken)
            if (res is LiveApiResult.Error) {
                _uiState.update { it.copy(errorMessage = res.message) }
            }
        }
    }

    fun moderateViewer(targetUserId: Long, action: LiveModAction) {
        val session = _uiState.value.session ?: return
        val user = activeUser ?: return
        if (session.role != LiveRole.BROADCASTER && session.role != LiveRole.MODERATOR) return
        if (targetUserId <= 0L || targetUserId == user.id) return

        _uiState.update { current ->
            when (action) {
                LiveModAction.KICK, LiveModAction.BLOCK -> {
                    val updatedBlocked = if (action == LiveModAction.BLOCK) {
                        current.blockedUserIds + targetUserId
                    } else {
                        current.blockedUserIds
                    }
                    val (chat, overlay) = controller.removeCommentsByUser(
                        current.comments,
                        current.overlayComments,
                        targetUserId
                    )
                    if (session.role == LiveRole.BROADCASTER) {
                        broadcastManager.closeHostViewerPeer(targetUserId)
                    }
                    current.copy(
                        blockedUserIds = updatedBlocked,
                        comments = chat,
                        overlayComments = overlay,
                        viewers = current.viewers.filterNot { it.userId == targetUserId }
                    )
                }
                LiveModAction.PROMOTE_MOD -> {
                    val (viewers, comments) = controller.updateViewerRole(
                        current.viewers,
                        current.comments,
                        targetUserId,
                        LiveRole.MODERATOR
                    )
                    current.copy(viewers = viewers, comments = comments)
                }
                LiveModAction.DEMOTE_MOD -> {
                    val (viewers, comments) = controller.updateViewerRole(
                        current.viewers,
                        current.comments,
                        targetUserId,
                        LiveRole.VIEWER
                    )
                    current.copy(viewers = viewers, comments = comments)
                }
            }
        }

        scope.launch {
            val res = LiveStreamApiService.moderateViewer(
                streamId = session.id,
                targetUserId = targetUserId,
                action = action,
                userId = user.id,
                authToken = activeAuthToken
            )
            if (res is LiveApiResult.Error || res is LiveApiResult.Forbidden) {
                val msg = when (res) {
                    is LiveApiResult.Error -> res.message
                    is LiveApiResult.Forbidden -> res.message
                    else -> ""
                }
                if (msg.isNotBlank()) _uiState.update { it.copy(errorMessage = msg) }
            }
        }
    }

    override fun onSendSignal(toUserId: Long, type: String, payload: JSONObject) {
        val session = _uiState.value.session ?: return
        val user = activeUser ?: return
        scope.launch {
            val res = LiveStreamApiService.sendSignal(
                streamId = session.id,
                toUserId = toUserId,
                type = type,
                payload = payload,
                userId = user.id,
                authToken = activeAuthToken
            )
            if (res is LiveApiResult.Forbidden && res.isKickedOrBlocked) {
                handleKickedOrBlocked(res.message)
            }
        }
    }

    override fun onViewerWebRtcStateChanged(connected: Boolean) {
        if (connected) {
            viewerIceConnected = true
            turnFallbackJob?.cancel()
            turnFallbackJob = null
        }
        _uiState.update { it.copy(isStreamConnectedViaWebRtc = connected) }
    }

    override fun onViewerIceStateChanged(connected: Boolean, failed: Boolean) {
        if (connected) {
            viewerIceConnected = true
            turnFallbackJob?.cancel()
            turnFallbackJob = null
        } else if (failed) {
            triggerViewerTurnRetry()
        }
    }

    override fun onViewerOfferReceived(escalateTurn: Boolean) {
        viewerOfferReceived = true
        offerRetryJob?.cancel()
        offerRetryJob = null
        if (!escalateTurn && !viewerTurnRetrySent && !viewerIceConnected) {
            scheduleViewerTurnFallback()
        }
    }

    fun onFirstFrameRendered() {
        _uiState.update { current ->
            if (current.hasFirstVideoFrame) current else current.copy(hasFirstVideoFrame = true)
        }
    }

    fun shareCurrentStream(context: Context) {
        val session = _uiState.value.session
        val shareText = if (session != null) {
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

    fun setShowTitleEditDialog(show: Boolean) {
        _uiState.update { it.copy(showTitleEditDialog = show) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun endOrLeaveLive(saveRecording: Boolean = true) {
        val state = _uiState.value
        val session = state.session
        val user = activeUser
        val isBroadcaster = session?.role == LiveRole.BROADCASTER

        stopLoops()

        if (session != null && user != null && session.status != LiveStreamStatus.ENDED) {
            if (isBroadcaster) {
                broadcastManager.stop()
                scope.launch {
                    val res = LiveStreamApiService.endStream(
                        streamId = session.id,
                        saveRecording = saveRecording,
                        userId = user.id,
                        authToken = activeAuthToken
                    )
                    val recordingMsg = when (res) {
                        is LiveApiResult.Success -> if (res.data.saveRecordingRequested) {
                            "Broadcast ended & recording saved."
                        } else {
                            "Broadcast ended."
                        }
                        else -> null
                    }
                    val endedPlaybackUrl = (res as? LiveApiResult.Success)?.data?.playbackUrl
                    onStreamEnded(session.id, endedPlaybackUrl)
                    _uiState.value = LiveUiState(lastRecordingMessage = recordingMsg)
                    controller.reset()
                }
                return
            } else if (session.broadcasterId > 0L) {
                // Best-effort viewer leave signal before tearing down peer connection
                scope.launch {
                    LiveStreamApiService.sendSignal(
                        streamId = session.id,
                        toUserId = session.broadcasterId,
                        type = "leave",
                        userId = user.id,
                        authToken = activeAuthToken
                    )
                }
            }
        }

        broadcastManager.stop()
        _uiState.value = LiveUiState()
        controller.reset()
    }

    fun dismissSetupAndClose() {
        stopLoops()
        broadcastManager.stop()
        controller.reset()
        _uiState.value = LiveUiState()
    }

    private fun handleKickedOrBlocked(message: String) {
        stopLoops()
        broadcastManager.stop()
        _uiState.update {
            it.copy(
                status = LiveStreamStatus.ENDED,
                kickedOrBlockedMessage = message,
                errorMessage = message,
                showChatSheet = false,
                showGiftSheet = false,
                showModerationSheet = false
            )
        }
    }

    private fun startHostHeartbeatLoop(streamId: String) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(15_000L)
                val user = activeUser ?: break
                if (_uiState.value.status != LiveStreamStatus.LIVE) continue
                LiveStreamApiService.patchStream(
                    streamId = streamId,
                    title = null,
                    userId = user.id,
                    authToken = activeAuthToken
                )
            }
        }
    }

    private fun startSessionLoops(streamId: String, isReplay: Boolean) {
        if (isReplay) return
        startMaintenanceLoop()
        startDurationLoop()
        syncJob?.cancel()
        syncJob = scope.launch {
            while (isActive) {
                val user = activeUser ?: break
                val res = LiveStreamApiService.syncStream(
                    streamId = streamId,
                    afterCommentId = commentCursor,
                    afterReactionId = reactionCursor,
                    afterSignalId = signalCursor,
                    userId = user.id,
                    authToken = activeAuthToken
                )
                when (res) {
                    is LiveApiResult.Success -> {
                        val payload = res.data
                        if (payload.isKickedOrBlocked) {
                            handleKickedOrBlocked(
                                payload.moderationNotice ?: "You have been removed from this live stream."
                            )
                            break
                        }

                        val hadInitialReactionCursor = reactionCursor > 0L
                        commentCursor = maxOf(commentCursor, payload.lastCommentCursor)
                        reactionCursor = maxOf(reactionCursor, payload.lastReactionCursor)
                        signalCursor = maxOf(signalCursor, payload.lastSignalCursor)

                        val isHost = _uiState.value.session?.role == LiveRole.BROADCASTER
                        for (signal in payload.signals) {
                            if (!controller.markSignalSeen(signal.id)) continue
                            if (signal.fromUserId > 0L && signal.fromUserId == user.id) continue
                            if (signal.toUserId > 0L && signal.toUserId != user.id) continue
                            if (isHost) {
                                if (signal.type.equals(LiveSignalParser.SIGNAL_JOIN_REQUEST, ignoreCase = true)) {
                                    val reason = broadcastManager.parseJoinRequestReason(signal.payloadJson)
                                    val useTurn = LiveSignalParser.shouldUseTurnForJoinReason(reason)
                                    val targetViewerId = signal.fromUserId
                                    scope.launch {
                                        val (servers, poolSize) = resolveLiveIceServers(
                                            streamId = streamId,
                                            peerUserId = targetViewerId,
                                            useTurn = useTurn,
                                            userId = user.id,
                                            authToken = activeAuthToken
                                        )
                                        if (_uiState.value.isOpen && _uiState.value.session?.id == streamId) {
                                            broadcastManager.handleHostJoinRequest(
                                                viewerId = targetViewerId,
                                                useTurn = useTurn,
                                                iceServers = servers,
                                                iceCandidatePoolSize = poolSize,
                                                emitter = this@LiveSessionCoordinator
                                            )
                                        }
                                    }
                                } else {
                                    broadcastManager.handleHostSignal(signal, this@LiveSessionCoordinator)
                                }
                            } else {
                                if (signal.type.equals(LiveSignalParser.SIGNAL_OFFER, ignoreCase = true)) {
                                    val parsed = broadcastManager.parseSdpSignal(signal.payloadJson) ?: continue
                                    val hostId = if (signal.fromUserId > 0L) signal.fromUserId else (_uiState.value.session?.broadcasterId ?: 0L)
                                    if (hostId <= 0L) continue
                                    viewerOfferReceived = true
                                    offerRetryJob?.cancel()
                                    offerRetryJob = null
                                    scope.launch {
                                        val (servers, poolSize) = resolveLiveIceServers(
                                            streamId = streamId,
                                            peerUserId = user.id,
                                            useTurn = parsed.escalateTurn,
                                            userId = user.id,
                                            authToken = activeAuthToken
                                        )
                                        if (_uiState.value.isOpen && _uiState.value.session?.id == streamId) {
                                            broadcastManager.handleViewerOffer(
                                                hostId = hostId,
                                                parsedOffer = parsed,
                                                iceServers = servers,
                                                iceCandidatePoolSize = poolSize,
                                                emitter = this@LiveSessionCoordinator
                                            )
                                        }
                                    }
                                } else {
                                    broadcastManager.handleViewerSignal(signal, this@LiveSessionCoordinator)
                                }
                            }
                        }

                        _uiState.update { current ->
                            val (chat, overlay) = controller.mergeComments(
                                currentChat = current.comments,
                                currentOverlay = current.overlayComments,
                                incoming = payload.comments,
                                deletedCommentIds = payload.deletedCommentIds,
                                blockedUserIds = current.blockedUserIds
                            )
                            val (reactions, countHearts) = controller.applyRemoteReactionCounts(
                                serverCounts = payload.reactionCounts,
                                currentCounts = current.reactionCounts,
                                currentHearts = current.floatingHearts
                            )
                            var hearts = countHearts
                            if (hadInitialReactionCursor && payload.reactionEvents.isNotEmpty()) {
                                for (ev in payload.reactionEvents) {
                                    if (ev.userId > 0L && ev.userId == user.id) continue
                                    val type = LiveReactionType.entries.firstOrNull { it.emoji == ev.emoji }
                                        ?: LiveReactionType.LOVE
                                    repeat(ev.count.coerceIn(1, 4)) {
                                        hearts = controller.spawnFloatingHeart(type, hearts)
                                    }
                                }
                            }
                            val latestFollow = payload.comments.lastOrNull { it.isFollowNotice }
                            val banner = if (latestFollow != null) {
                                controller.createBanner(
                                    title = latestFollow.text,
                                    avatarUrl = latestFollow.avatarUrl
                                )
                            } else {
                                current.activeBanner
                            }
                            val resolvedRole = when {
                                current.session?.role == LiveRole.BROADCASTER -> LiveRole.BROADCASTER
                                payload.myRole != null -> payload.myRole
                                payload.isModerator -> LiveRole.MODERATOR
                                else -> current.session?.role ?: LiveRole.VIEWER
                            }
                            current.copy(
                                status = payload.status,
                                session = current.session?.copy(
                                    viewerCount = payload.viewerCount,
                                    peakViewers = maxOf(current.session.peakViewers, payload.peakViewers),
                                    likesCount = maxOf(current.session.likesCount, payload.likesCount),
                                    status = payload.status,
                                    title = payload.title ?: current.session.title,
                                    role = resolvedRole,
                                    r2RecordingStatus = payload.r2RecordingStatus ?: current.session.r2RecordingStatus,
                                    playbackUrl = payload.playbackUrl ?: current.session.playbackUrl
                                ),
                                comments = chat,
                                overlayComments = overlay,
                                reactionCounts = reactions,
                                floatingHearts = hearts,
                                viewers = if (payload.viewers.isNotEmpty() || resolvedRole != LiveRole.VIEWER) {
                                    payload.viewers
                                } else {
                                    current.viewers
                                },
                                activeBanner = banner
                            )
                        }

                        if (payload.status == LiveStreamStatus.ENDED) {
                            heartbeatJob?.cancel()
                            onStreamEnded(streamId, payload.playbackUrl ?: _uiState.value.session?.playbackUrl)
                            break
                        }
                    }

                    is LiveApiResult.Forbidden -> {
                        if (res.isKickedOrBlocked) {
                            handleKickedOrBlocked(res.message)
                            break
                        }
                    }

                    is LiveApiResult.BackendUnavailable -> {
                        _uiState.update {
                            it.copy(status = LiveStreamStatus.BACKEND_UNAVAILABLE, backendNotice = res.message)
                        }
                        break
                    }

                    is LiveApiResult.Error, is LiveApiResult.Unauthorized -> {
                        // Retry cleanly on next sync tick
                    }
                }
                delay(1_800L)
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
                val currentSession = _uiState.value.session
                val user = activeUser
                if (
                    currentSession != null &&
                    _uiState.value.status == LiveStreamStatus.LIVE &&
                    _uiState.value.kickedOrBlockedMessage == null &&
                    user != null &&
                    controller.shouldFlushReactionBatch(now)
                ) {
                    val batch = controller.drainPendingReactionBatch(now)
                    if (batch.isNotEmpty()) {
                        launch {
                            when (
                                val res = LiveStreamApiService.sendReactionBatch(
                                    streamId = currentSession.id,
                                    batch = batch,
                                    userId = user.id,
                                    authToken = activeAuthToken
                                )
                            ) {
                                is LiveApiResult.Forbidden -> {
                                    if (res.isKickedOrBlocked) {
                                        handleKickedOrBlocked(res.message)
                                    }
                                }
                                is LiveApiResult.Error -> controller.restoreFailedReactionBatch(batch)
                                else -> Unit
                            }
                        }
                    }
                }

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

    private suspend fun resolveLiveIceServers(
        streamId: String,
        peerUserId: Long,
        useTurn: Boolean,
        userId: Long,
        authToken: String?
    ): Pair<List<IceServerEntry>, Int> {
        return try {
            val resp = if (useTurn && peerUserId > 0L && userId > 0L) {
                CallsApiService.fetchTurnIceServers(
                    callId = LiveSignalParser.buildLiveTurnCallId(streamId, peerUserId),
                    callMode = "video",
                    userId = userId,
                    token = authToken
                )
            } else {
                CallsApiService.fetchStunIceServers(userId = userId, token = authToken)
            }
            resp.iceServers to resp.iceCandidatePoolSize
        } catch (_: Exception) {
            // Fall back cleanly to Stage 1 STUN if TURN fetch is temporarily unavailable
            val fallback = try {
                CallsApiService.fetchStunIceServers(userId = userId, token = authToken)
            } catch (_: Exception) {
                null
            }
            if (fallback != null) {
                fallback.iceServers to fallback.iceCandidatePoolSize
            } else {
                CallsApiService.defaultStunServers to 2
            }
        }
    }

    private fun scheduleViewerOfferRetry(hostId: Long) {
        offerRetryJob?.cancel()
        offerRetryJob = scope.launch {
            delay(4_000L)
            val state = _uiState.value
            if (!state.isOpen || state.status == LiveStreamStatus.ENDED || viewerOfferReceived || hostId <= 0L) return@launch
            broadcastManager.sendJoinRequest(
                hostId = hostId,
                reason = LiveSignalParser.REASON_RETRY,
                emitter = this@LiveSessionCoordinator
            )
        }
    }

    private fun scheduleViewerTurnFallback() {
        turnFallbackJob?.cancel()
        turnFallbackJob = scope.launch {
            delay(5_000L)
            if (!viewerIceConnected) {
                triggerViewerTurnRetry()
            }
        }
    }

    private fun triggerViewerTurnRetry() {
        if (viewerTurnRetrySent || viewerIceConnected) return
        val state = _uiState.value
        val session = state.session ?: return
        if (!state.isOpen || state.status == LiveStreamStatus.ENDED || session.broadcasterId <= 0L) return
        if (session.role == LiveRole.BROADCASTER) return
        viewerTurnRetrySent = true
        turnFallbackJob?.cancel()
        turnFallbackJob = null
        broadcastManager.sendJoinRequest(
            hostId = session.broadcasterId,
            reason = LiveSignalParser.REASON_TURN_RETRY,
            emitter = this@LiveSessionCoordinator
        )
    }

    private fun stopLoops() {
        syncJob?.cancel()
        syncJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        maintenanceJob?.cancel()
        maintenanceJob = null
        durationJob?.cancel()
        durationJob = null
        shareBannerJob?.cancel()
        shareBannerJob = null
        offerRetryJob?.cancel()
        offerRetryJob = null
        turnFallbackJob?.cancel()
        turnFallbackJob = null
    }

    fun formatDuration(seconds: Long): String = controller.formatDuration(seconds)

    fun formatViewerCount(count: Int): String = controller.formatViewerCount(count)
}
