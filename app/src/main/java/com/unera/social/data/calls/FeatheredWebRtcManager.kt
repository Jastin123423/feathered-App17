package com.unera.social.data.calls

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.unera.social.data.audio.CallAudioEngine
import com.unera.social.service.ActiveCallForegroundService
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Callbacks emitted by FeatheredWebRtcManager back to FeatheredViewModel.
 */
interface FeatheredWebRtcListener {
    fun onCallPhaseChanged(callId: String, phase: String)
    fun onCallConnected(callId: String)
    fun onRemoteCallTerminated(callId: String, declinedByPeer: Boolean)
    fun onCallIdCreated(tempCallId: String, realCallId: String)
    fun onCallError(callId: String, message: String)
}

/**
 * FeatheredWebRtcManager
 *
 * Production-grade direct-first WebRTC calling engine implementing the full Feathered specification:
 * - Stage 1 STUN-only ($0) initial setup -> Stage 2 Cloudflare TURN on-demand fallback
 * - Exact race-free Caller/Callee sequencing (poll before accept, rollback on glare, early ICE queue)
 * - Opus SDP tuning (20/32/48 kbps, FEC, DTX, mono, CBR off) + audio sender HIGH priority
 * - Hardware-first video codec ordering (H.264 42e0 -> other H.264 -> VP8 -> VP9 -> AV1)
 * - Real captured-size-aware adaptive quality controller (2.5s getStats EWMA loop, audio-priority video pause)
 * - Zero-waste camera off (`track.enabled=false` + `encoding.active=false`) and video-only camera flip
 * - 5s direct-connect fallback timer, 3.5s mid-call disconnect recovery, max 3 ICE restarts per call
 * - 1.2s debounced ConnectivityManager.NetworkCallback for seamless Wi-Fi <-> Cellular handoff
 * - ActiveCallForegroundService lifecycle & clean teardown with final `/api/calls/metrics` report
 */
class FeatheredWebRtcManager(
    private val appContext: Context,
    private val listener: FeatheredWebRtcListener
) {
    companion object {
        private const val TAG = "FeatheredWebRtc"
        private const val POLL_INTERVAL_MS = 750L
        private const val STATS_INTERVAL_MS = 2_500L
        private const val DIRECT_CONNECT_TIMEOUT_MS = 5_000L
        private const val DISCONNECT_RECOVERY_TIMEOUT_MS = 3_500L
        private const val UNANSWERED_TIMEOUT_MS = 45_000L
        private const val NETWORK_SWITCH_DEBOUNCE_MS = 1_200L
        private const val MAX_ICE_RESTARTS_PER_CALL = 3
        private const val AUDIO_TRACK_ID = "feathered_audio_0"
        private const val VIDEO_TRACK_ID = "feathered_video_0"
        private const val STREAM_ID = "feathered_media_stream"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turnCache = TurnCredentialCache()
    private val sessionMutex = Mutex()

    @Volatile
    private var eglBaseInstance: EglBase? = null
    @Volatile
    private var peerConnectionFactory: PeerConnectionFactory? = null

    val eglBaseContext: EglBase.Context?
        get() = ensureFactoryAndEgl().second.eglBaseContext

    // UI-observed media & telemetry state
    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private val _telemetry = MutableStateFlow(CallRtcTelemetry())
    val telemetry: StateFlow<CallRtcTelemetry> = _telemetry.asStateFlow()

    // Active session fields (cleared cleanly on every teardown)
    @Volatile private var activeCallId: String? = null
    @Volatile private var activePeerId: Long = 0L
    @Volatile private var activePeerName: String = "User"
    @Volatile private var activeUserId: Long = 0L
    @Volatile private var activeAuthToken: String? = null
    @Volatile private var activeIsVideo: Boolean = false
    @Volatile private var activeIsInitiator: Boolean = false
    @Volatile private var sessionGeneration: Long = 0L

    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var audioSender: RtpSender? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrackInternal: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    private var isMicEnabled: Boolean = true
    private var isCamEnabled: Boolean = true
    private var isFrontCamera: Boolean = true
    private var captureWidth: Int = 640
    private var captureHeight: Int = 360
    private var captureFps: Int = 20

    private var currentIceServers: List<PeerConnection.IceServer> = emptyList()
    private var turnEscalated: Boolean = false
    private var turnFallbackUsed: Boolean = false
    private var iceRestartCount: Int = 0
    private var remoteDescriptionSet: Boolean = false
    private var hasConnectedOnce: Boolean = false
    private var connectedAtMs: Long = 0L
    private var lastReportedConnectionType: CallConnectionType = CallConnectionType.CONNECTING
    private var lastCandidateType: String = ""
    private var lastProtocol: String = ""
    private var totalBytesSent: Long = 0L
    private var totalBytesReceived: Long = 0L
    private var relayBytesSent: Long = 0L
    private var relayBytesReceived: Long = 0L
    private var prevBytesSent: Long = 0L
    private var prevBytesReceived: Long = 0L
    private var prevPacketsLost: Long = 0L
    private var prevPacketsReceived: Long = 0L
    private var prevFramesDropped: Long = 0L
    private var lastNetworkKey: String? = null

    private val pendingRemoteIceCandidates = mutableListOf<IceCandidate>()
    private val seenEventIds = ConcurrentHashMap.newKeySet<Long>()
    private val isPollInFlight = AtomicBoolean(false)
    private val isCleaningUp = AtomicBoolean(false)

    private var qualityController = AdaptiveQualityController(CallQualityMode.AUTO)
    private var currentQualityMode: CallQualityMode = CallQualityPreferences.getQualityMode(appContext)

    // Coroutine jobs
    private var pollJob: Job? = null
    private var statsJob: Job? = null
    private var directConnectTimerJob: Job? = null
    private var disconnectRecoveryJob: Job? = null
    private var unansweredTimeoutJob: Job? = null
    private var networkSwitchDebounceJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    private fun ensureFactoryAndEgl(): Pair<PeerConnectionFactory, EglBase> {
        val existingFactory = peerConnectionFactory
        val existingEgl = eglBaseInstance
        if (existingFactory != null && existingEgl != null) {
            return existingFactory to existingEgl
        }

        val egl = existingEgl ?: EglBase.create().also { eglBaseInstance = it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        val audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()

        val encoderFactory = DefaultVideoEncoderFactory(
            egl.eglBaseContext,
            /* enableIntelVp8Encoder = */ true,
            /* enableH264HighProfile = */ false
        )
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        audioDeviceModule.release()
        peerConnectionFactory = factory
        return factory to egl
    }

    /**
     * Exact Caller Sequence:
     * 1. Fetch Stage 1 STUN ICE servers ($0)
     * 2. Create call via POST /api/calls/create -> real call_id
     * 3. Create PeerConnection (MAX_BUNDLE, REQUIRE, iceCandidatePoolSize=2, ALL)
     * 4. Add audio (+ video if video call) tracks
     * 5. Create offer -> preferVideoCodecs + optimizeOpusSdp -> setLocalDescription -> send offer
     * 6. Start ringback tone, 750ms poll loop, and 45s unanswered timeout
     */
    fun startOutgoingCall(
        tempCallId: String,
        peerId: Long,
        peerName: String,
        isVideo: Boolean,
        userId: Long,
        authToken: String?
    ) {
        scope.launch {
            val gen = prepareNewSession(
                callId = tempCallId,
                peerId = peerId,
                peerName = peerName,
                isVideo = isVideo,
                isInitiator = true,
                userId = userId,
                authToken = authToken
            )

            try {
                // Lazy housekeeping for stale calls
                launch { CallsApiService.expireStaleCalls(userId, authToken) }

                // Stage 1: Fetch STUN-only servers in parallel with creating the call
                val stunServers = CallsApiService.fetchStunIceServers(userId, authToken)
                val created = CallsApiService.createCall(
                    calleeId = peerId,
                    callType = if (isVideo) "video" else "voice",
                    userId = userId,
                    token = authToken
                ) ?: run {
                    delay(250)
                    CallsApiService.createCall(
                        calleeId = peerId,
                        callType = if (isVideo) "video" else "voice",
                        userId = userId,
                        token = authToken
                    )
                }

                if (gen != sessionGeneration) {
                    if (created != null) {
                        CallsApiService.sendSignal(created.callId, peerId, "hangup", null, userId, authToken, maxRetries = 1)
                    }
                    return@launch
                }

                if (created == null) {
                    listener.onCallError(tempCallId, "Could not start call. Please try again.")
                    endCall(sendHangup = false)
                    return@launch
                }

                val realCallId = created.callId
                activeCallId = realCallId
                listener.onCallIdCreated(tempCallId, realCallId)

                startForegroundAndAudio(realCallId, peerName, isVideo, startRingback = true)
                setupPeerConnectionAndTracks(gen, stunServers.iceServers, isVideo)

                if (gen != sessionGeneration) return@launch

                // Create initial offer (direct-first, escalate_turn = false)
                createAndSendOffer(gen, iceRestart = false, escalateTurn = false)
                startSignalPolling(gen, realCallId)
                startUnansweredTimeout(gen, realCallId)
                registerNetworkCallback(gen)
            } catch (t: Throwable) {
                Log.e(TAG, "Outgoing call setup failed: ${t.message}", t)
                if (gen == sessionGeneration) {
                    listener.onCallError(activeCallId ?: tempCallId, "Unable to place call right now.")
                    endCall(sendHangup = true)
                }
            }
        }
    }

    /**
     * Exact Callee Sequence:
     * 1. Fetch Stage 1 STUN ICE servers ($0)
     * 2. Create PeerConnection & add local tracks BEFORE polling
     * 3. Start 750ms polling FIRST (prevents missing an early offer!)
     * 4. Send `accept` signal
     * 5. Wait for offer -> escalate TURN if flagged -> rollback if HAVE_LOCAL_OFFER -> answer
     */
    fun acceptIncomingCall(
        callId: String,
        peerId: Long,
        peerName: String,
        isVideo: Boolean,
        userId: Long,
        authToken: String?
    ) {
        scope.launch {
            val gen = prepareNewSession(
                callId = callId,
                peerId = peerId,
                peerName = peerName,
                isVideo = isVideo,
                isInitiator = false,
                userId = userId,
                authToken = authToken
            )

            try {
                listener.onCallPhaseChanged(callId, "connecting")
                startForegroundAndAudio(callId, peerName, isVideo, startRingback = false)

                val stunServers = CallsApiService.fetchStunIceServers(userId, authToken)
                if (gen != sessionGeneration) return@launch

                setupPeerConnectionAndTracks(gen, stunServers.iceServers, isVideo)
                if (gen != sessionGeneration) return@launch

                // Start polling BEFORE sending accept so an early offer is never missed
                startSignalPolling(gen, callId)
                registerNetworkCallback(gen)

                CallsApiService.sendSignal(
                    callId = callId,
                    toUserId = peerId,
                    type = "accept",
                    payload = JSONObject(),
                    userId = userId,
                    token = authToken,
                    maxRetries = 2
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Incoming call accept failed: ${t.message}", t)
                if (gen == sessionGeneration) {
                    listener.onCallError(callId, "Could not connect call.")
                    endCall(sendHangup = true)
                }
            }
        }
    }

    private suspend fun prepareNewSession(
        callId: String,
        peerId: Long,
        peerName: String,
        isVideo: Boolean,
        isInitiator: Boolean,
        userId: Long,
        authToken: String?
    ): Long = sessionMutex.withLock {
        cleanupInternal(sendHangup = false, emitEndedMetrics = false)
        isCleaningUp.set(false)

        val gen = ++sessionGeneration
        activeCallId = callId
        activePeerId = peerId
        activePeerName = peerName
        activeIsVideo = isVideo
        activeIsInitiator = isInitiator
        activeUserId = userId
        activeAuthToken = authToken

        isMicEnabled = true
        isCamEnabled = isVideo
        isFrontCamera = true
        turnEscalated = false
        turnFallbackUsed = false
        iceRestartCount = 0
        remoteDescriptionSet = false
        hasConnectedOnce = false
        connectedAtMs = 0L
        lastReportedConnectionType = CallConnectionType.CONNECTING
        lastCandidateType = ""
        lastProtocol = ""
        totalBytesSent = 0L
        totalBytesReceived = 0L
        relayBytesSent = 0L
        relayBytesReceived = 0L
        prevBytesSent = 0L
        prevBytesReceived = 0L
        prevPacketsLost = 0L
        prevPacketsReceived = 0L
        prevFramesDropped = 0L
        lastNetworkKey = currentNetworkKey()

        seenEventIds.clear()
        synchronized(pendingRemoteIceCandidates) { pendingRemoteIceCandidates.clear() }

        currentQualityMode = CallQualityPreferences.getQualityMode(appContext)
        qualityController = AdaptiveQualityController(
            initialMode = currentQualityMode,
            isSlowCellularOrDataSaver = isSlowCellularNetwork(),
            isTurnRelay = false
        )

        _telemetry.value = CallRtcTelemetry(
            connectionType = CallConnectionType.CONNECTING,
            qualityMode = currentQualityMode,
            videoTier = qualityController.currentTier
        )
        gen
    }

    private fun startForegroundAndAudio(
        callId: String,
        peerName: String,
        isVideo: Boolean,
        startRingback: Boolean
    ) {
        CallAudioEngine.startCallSession(
            context = appContext,
            isVideo = isVideo,
            initialSpeakerOn = isVideo
        )
        if (startRingback) {
            CallAudioEngine.startRingback()
        } else {
            CallAudioEngine.stopRingback()
        }
        ActiveCallForegroundService.startOrUpdate(
            context = appContext,
            callId = callId,
            peerName = peerName,
            isVideo = isVideo,
            status = if (isVideo) "Video call" else "Voice call"
        )
    }

    private fun setupPeerConnectionAndTracks(
        gen: Long,
        iceEntries: List<IceServerEntry>,
        isVideo: Boolean
    ) {
        val (factory, egl) = ensureFactoryAndEgl()
        val rtcIceServers = iceEntries.toRtcIceServers()
        currentIceServers = rtcIceServers

        val rtcConfig = PeerConnection.RTCConfiguration(rtcIceServers).apply {
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 2
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                Log.d(TAG, "SignalingState -> $state")
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.i(TAG, "IceConnectionState -> $state")
                if (gen != sessionGeneration) return
                handleIceConnectionState(gen, state)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null || gen != sessionGeneration) return
                val cid = activeCallId ?: return
                val pid = activePeerId
                val uid = activeUserId
                val token = activeAuthToken
                scope.launch {
                    val payload = JSONObject().apply {
                        put("candidate", candidate.sdp)
                        put("sdpMid", candidate.sdpMid ?: "0")
                        put("sdpMLineIndex", candidate.sdpMLineIndex)
                    }
                    CallsApiService.sendSignal(
                        callId = cid,
                        toUserId = pid,
                        type = "ice",
                        payload = payload,
                        userId = uid,
                        token = token,
                        maxRetries = 1
                    )
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}

            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                val track = receiver?.track() ?: return
                if (track is VideoTrack && gen == sessionGeneration) {
                    track.setEnabled(true)
                    _remoteVideoTrack.value = track
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() ?: return
                if (track is VideoTrack && gen == sessionGeneration) {
                    track.setEnabled(true)
                    _remoteVideoTrack.value = track
                }
            }
        }

        val pc = factory.createPeerConnection(rtcConfig, observer)
            ?: throw IllegalStateException("Failed to create PeerConnection")
        peerConnection = pc

        // Audio track (mono, AEC + NS + AGC, HIGH network priority)
        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAudioMirroring", "false"))
        }
        val aSource = factory.createAudioSource(audioConstraints)
        val aTrack = factory.createAudioTrack(AUDIO_TRACK_ID, aSource).apply { setEnabled(isMicEnabled) }
        audioSource = aSource
        localAudioTrack = aTrack
        audioSender = pc.addTrack(aTrack, listOf(STREAM_ID))
        applyAudioSenderPriority()

        // Video track (matched to selected quality mode; never captures 1080p!)
        if (isVideo) {
            val capturer = createCameraCapturer()
            if (capturer != null) {
                val texHelper = SurfaceTextureHelper.create("FeatheredCaptureThread", egl.eglBaseContext)
                val vSource = factory.createVideoSource(capturer.isScreencast)
                capturer.initialize(texHelper, appContext, vSource.capturerObserver)

                captureWidth = currentQualityMode.captureWidth
                captureHeight = currentQualityMode.captureHeight
                captureFps = currentQualityMode.captureFps
                try {
                    capturer.startCapture(captureWidth, captureHeight, captureFps)
                } catch (e: Exception) {
                    Log.w(TAG, "Primary capture start failed (${captureWidth}x$captureHeight), falling back to 640x360: ${e.message}")
                    captureWidth = 640
                    captureHeight = 360
                    captureFps = 20
                    try { capturer.startCapture(captureWidth, captureHeight, captureFps) } catch (_: Exception) {}
                }

                val vTrack = factory.createVideoTrack(VIDEO_TRACK_ID, vSource).apply { setEnabled(isCamEnabled) }
                videoCapturer = capturer
                surfaceTextureHelper = texHelper
                videoSource = vSource
                localVideoTrackInternal = vTrack
                _localVideoTrack.value = vTrack
                videoSender = pc.addTrack(vTrack, listOf(STREAM_ID))
                applyVideoSenderParameters(qualityController.currentTier, pauseVideo = !isCamEnabled)
            } else {
                Log.w(TAG, "No camera capturer available; continuing as audio-only")
            }
        }
    }

    private fun createCameraCapturer(): CameraVideoCapturer? {
        val enumerator = if (Camera2Enumerator.isSupported(appContext)) {
            Camera2Enumerator(appContext)
        } else {
            Camera1Enumerator(false)
        }
        val names = enumerator.deviceNames
        // Prefer front camera first
        val preferred = names.firstOrNull { enumerator.isFrontFacing(it) }
            ?: names.firstOrNull { !enumerator.isFrontFacing(it) }
            ?: return null
        return enumerator.createCapturer(preferred, null)
    }

    private fun applyAudioSenderPriority() {
        val sender = audioSender ?: return
        try {
            val params = sender.parameters
            params.encodings.forEach { enc ->
                enc.maxBitrateBps = currentQualityMode.maxOpusBitrateBps
                enc.networkPriority = 3 // NetworkPriority.HIGH
                enc.bitratePriority = 4.0
                enc.active = isMicEnabled
            }
            sender.parameters = params
        } catch (e: Exception) {
            Log.w(TAG, "Unable to set audio sender priority: ${e.message}")
        }
    }

    private fun applyVideoSenderParameters(tier: CallVideoTier, pauseVideo: Boolean) {
        val sender = videoSender ?: return
        try {
            val params = sender.parameters
            if (params.encodings.isEmpty()) return
            val scale = AdaptiveQualityController.computeScaleResolutionDownBy(
                capturedWidth = captureWidth,
                capturedHeight = captureHeight,
                targetTier = tier
            )
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            params.encodings.forEach { enc ->
                enc.active = !pauseVideo && isCamEnabled
                enc.maxBitrateBps = tier.maxVideoBitrateBps
                enc.maxFramerate = tier.maxFps
                enc.scaleResolutionDownBy = scale
                enc.networkPriority = if (tier.ordinal <= CallVideoTier.LOW.ordinal) 1 else 2
                enc.bitratePriority = 1.0
            }
            sender.parameters = params
        } catch (e: Exception) {
            Log.w(TAG, "Unable to apply video sender parameters: ${e.message}")
        }
    }

    private suspend fun createAndSendOffer(
        gen: Long,
        iceRestart: Boolean,
        escalateTurn: Boolean
    ) {
        val pc = peerConnection ?: return
        val cid = activeCallId ?: return
        if (gen != sessionGeneration) return

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (activeIsVideo) "true" else "false"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }

        val offer = pc.awaitCreateOffer(constraints)
        val tunedSdp = CallSdpOptimizer.optimizeOpusSdp(
            CallSdpOptimizer.preferVideoCodecs(offer.description),
            currentQualityMode.maxOpusBitrateBps
        )
        val tunedOffer = SessionDescription(SessionDescription.Type.OFFER, tunedSdp)
        pc.awaitSetLocalDescription(tunedOffer)

        val payload = JSONObject().apply {
            put("type", "offer")
            put("sdp", tunedSdp)
            put("escalate_turn", escalateTurn)
        }
        CallsApiService.sendSignal(
            callId = cid,
            toUserId = activePeerId,
            type = "offer",
            payload = payload,
            userId = activeUserId,
            token = activeAuthToken,
            maxRetries = 2
        )
    }

    private suspend fun handleIncomingOffer(gen: Long, payload: JSONObject?) {
        val pc = peerConnection ?: return
        val cid = activeCallId ?: return
        val sdp = payload?.optString("sdp", "").orEmpty()
        if (sdp.isBlank()) return

        val shouldEscalate = payload?.optBoolean("escalate_turn", false) ?: false
        if (shouldEscalate && !turnEscalated) {
            ensureTurnCredentialsLoaded(gen, updatePcConfig = true)
        }

        if (gen != sessionGeneration) return

        // Glare protection: rollback local offer before accepting remote offer
        if (pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
            try {
                pc.awaitSetLocalDescription(SessionDescription(SessionDescription.Type.ROLLBACK, ""))
            } catch (e: Exception) {
                Log.w(TAG, "Rollback warning: ${e.message}")
            }
        }

        pc.awaitSetRemoteDescription(SessionDescription(SessionDescription.Type.OFFER, sdp))
        remoteDescriptionSet = true
        flushQueuedIceCandidates()

        val answerConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (activeIsVideo) "true" else "false"))
        }
        val answer = pc.awaitCreateAnswer(answerConstraints)
        val tunedSdp = CallSdpOptimizer.optimizeOpusSdp(
            CallSdpOptimizer.preferVideoCodecs(answer.description),
            currentQualityMode.maxOpusBitrateBps
        )
        pc.awaitSetLocalDescription(SessionDescription(SessionDescription.Type.ANSWER, tunedSdp))

        val ansPayload = JSONObject().apply {
            put("type", "answer")
            put("sdp", tunedSdp)
        }
        CallsApiService.sendSignal(
            callId = cid,
            toUserId = activePeerId,
            type = "answer",
            payload = ansPayload,
            userId = activeUserId,
            token = activeAuthToken,
            maxRetries = 2
        )

        if (!turnEscalated) {
            startDirectConnectFallbackTimer(gen)
        }
    }

    private suspend fun handleIncomingAnswer(gen: Long, payload: JSONObject?) {
        val pc = peerConnection ?: return
        val sdp = payload?.optString("sdp", "").orEmpty()
        if (sdp.isBlank() || gen != sessionGeneration) return

        pc.awaitSetRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, sdp))
        remoteDescriptionSet = true
        flushQueuedIceCandidates()

        if (!turnEscalated) {
            startDirectConnectFallbackTimer(gen)
        }
    }

    private fun handleIncomingIceCandidate(payload: JSONObject?) {
        if (payload == null) return
        val sdp = payload.optString("candidate", "").takeIf { it.isNotBlank() } ?: return
        val sdpMid = payload.optString("sdpMid", "0").ifBlank { "0" }
        val sdpMLineIndex = payload.optInt("sdpMLineIndex", 0)
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, sdp)

        if (remoteDescriptionSet) {
            try {
                peerConnection?.addIceCandidate(candidate)
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding ICE candidate: ${e.message}")
            }
        } else {
            synchronized(pendingRemoteIceCandidates) {
                pendingRemoteIceCandidates.add(candidate)
            }
        }
    }

    private fun flushQueuedIceCandidates() {
        val pc = peerConnection ?: return
        val toAdd = synchronized(pendingRemoteIceCandidates) {
            val copy = pendingRemoteIceCandidates.toList()
            pendingRemoteIceCandidates.clear()
            copy
        }
        for (cand in toAdd) {
            try {
                pc.addIceCandidate(cand)
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding queued ICE candidate: ${e.message}")
            }
        }
    }

    private fun handleIceConnectionState(gen: Long, state: PeerConnection.IceConnectionState?) {
        when (state) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> {
                directConnectTimerJob?.cancel()
                disconnectRecoveryJob?.cancel()
                unansweredTimeoutJob?.cancel()
                CallAudioEngine.stopRingback()

                val cid = activeCallId ?: return
                val firstConnect = !hasConnectedOnce
                hasConnectedOnce = true
                if (firstConnect) {
                    connectedAtMs = System.currentTimeMillis()
                    listener.onCallConnected(cid)
                    listener.onCallPhaseChanged(cid, "active")
                    ActiveCallForegroundService.startOrUpdate(
                        context = appContext,
                        callId = cid,
                        peerName = activePeerName,
                        isVideo = activeIsVideo,
                        status = if (activeIsVideo) "Connected • Video call" else "Connected • Voice call"
                    )
                }

                _telemetry.update { it.copy(reconnectingMessage = null) }
                startStatsLoop(gen)
                if (firstConnect) {
                    scope.launch { emitMetricsEvent("connected") }
                }
            }
            PeerConnection.IceConnectionState.FAILED -> {
                directConnectTimerJob?.cancel()
                disconnectRecoveryJob?.cancel()
                _telemetry.update { it.copy(reconnectingMessage = "Reconnecting…") }
                scope.launch { escalateToTurnAndRestart(gen, reason = "ice_failed") }
            }
            PeerConnection.IceConnectionState.DISCONNECTED -> {
                _telemetry.update { it.copy(reconnectingMessage = "Reconnecting…") }
                disconnectRecoveryJob?.cancel()
                disconnectRecoveryJob = scope.launch {
                    delay(DISCONNECT_RECOVERY_TIMEOUT_MS)
                    if (gen != sessionGeneration) return@launch
                    val curState = peerConnection?.iceConnectionState()
                    if (curState == PeerConnection.IceConnectionState.DISCONNECTED ||
                        curState == PeerConnection.IceConnectionState.FAILED
                    ) {
                        escalateToTurnAndRestart(gen, reason = "mid_call_disconnect")
                    }
                }
            }
            PeerConnection.IceConnectionState.CHECKING -> {
                if (hasConnectedOnce) {
                    _telemetry.update { it.copy(reconnectingMessage = "Reconnecting…") }
                }
            }
            else -> {}
        }
    }

    private fun startDirectConnectFallbackTimer(gen: Long) {
        directConnectTimerJob?.cancel()
        directConnectTimerJob = scope.launch {
            delay(DIRECT_CONNECT_TIMEOUT_MS)
            if (gen != sessionGeneration || turnEscalated) return@launch
            val state = peerConnection?.iceConnectionState()
            if (state == PeerConnection.IceConnectionState.NEW ||
                state == PeerConnection.IceConnectionState.CHECKING ||
                state == PeerConnection.IceConnectionState.DISCONNECTED
            ) {
                Log.i(TAG, "Direct connect exceeded 5s ($state); escalating to Cloudflare TURN")
                escalateToTurnAndRestart(gen, reason = "direct_timeout_5s")
            }
        }
    }

    private suspend fun ensureTurnCredentialsLoaded(gen: Long, updatePcConfig: Boolean): Boolean {
        val cid = activeCallId ?: return false
        if (cid.startsWith("pending_")) return false
        val uid = activeUserId
        val token = activeAuthToken
        val modeStr = if (activeIsVideo) "video" else "voice"

        return try {
            val (resp, reused) = turnCache.getOrFetch(cid) {
                CallsApiService.fetchTurnIceServers(
                    callId = cid,
                    callMode = modeStr,
                    userId = uid,
                    token = token
                )
            }
            if (gen != sessionGeneration) return false
            if (!resp.hasTurn) {
                Log.w(TAG, "TURN unavailable from backend; continuing with STUN only")
                return false
            }

            turnEscalated = true
            turnFallbackUsed = true
            emitMetricsEvent(if (reused) "turn_reused" else "turn_requested")

            val rtcServers = resp.iceServers.toRtcIceServers()
            currentIceServers = rtcServers
            if (updatePcConfig) {
                val cfg = PeerConnection.RTCConfiguration(rtcServers).apply {
                    // Always keep ALL so ICE still prefers direct P2P whenever reachable
                    iceTransportsType = PeerConnection.IceTransportsType.ALL
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                    iceCandidatePoolSize = resp.iceCandidatePoolSize.coerceIn(2, 6)
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                }
                peerConnection?.setConfiguration(cfg)
            }

            val decision = qualityController.updateRelayState(turnRelay = true)
            if (activeIsVideo && decision.changed) {
                applyVideoSenderParameters(decision.targetTier, decision.pauseVideoForAudio || !isCamEnabled)
            }
            true
        } catch (e: CallApiException) {
            Log.w(TAG, "TURN fetch failed (${e.statusCode}): ${e.message}")
            false
        } catch (e: Exception) {
            Log.w(TAG, "TURN fetch error: ${e.message}")
            false
        }
    }

    private suspend fun escalateToTurnAndRestart(gen: Long, reason: String) {
        if (gen != sessionGeneration) return
        if (iceRestartCount >= MAX_ICE_RESTARTS_PER_CALL) {
            Log.w(TAG, "ICE restart cap ($MAX_ICE_RESTARTS_PER_CALL) reached; skipping restart ($reason)")
            return
        }

        val turnReady = if (!turnEscalated) {
            ensureTurnCredentialsLoaded(gen, updatePcConfig = true)
        } else {
            true
        }
        if (gen != sessionGeneration) return

        iceRestartCount++
        val attempt = iceRestartCount
        val cid = activeCallId ?: return
        Log.i(TAG, "Triggering ICE restart #$attempt (reason=$reason, turnReady=$turnReady, initiator=$activeIsInitiator)")

        if (activeIsInitiator) {
            try {
                createAndSendOffer(gen, iceRestart = true, escalateTurn = turnReady || turnEscalated)
            } catch (e: Exception) {
                Log.w(TAG, "ICE restart offer failed: ${e.message}")
            }
        } else {
            // Callee asks caller to issue a fresh ICE restart offer (zero glare!)
            val payload = JSONObject().apply {
                put("attempt", attempt)
                put("escalate_turn", turnReady || turnEscalated)
            }
            CallsApiService.sendSignal(
                callId = cid,
                toUserId = activePeerId,
                type = "ice_restart",
                payload = payload,
                userId = activeUserId,
                token = activeAuthToken,
                maxRetries = 2
            )
        }
    }

    private fun startSignalPolling(gen: Long, callId: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var cursor = 0L
            val uid = activeUserId
            val token = activeAuthToken

            while (isActive && gen == sessionGeneration) {
                if (isPollInFlight.compareAndSet(false, true)) {
                    try {
                        val res = CallsApiService.pollCallSignals(
                            callId = callId,
                            after = cursor,
                            userId = uid,
                            token = token
                        )
                        cursor = maxOf(cursor, res.cursor)

                        when (res.callStatus?.lowercase()) {
                            "declined", "rejected" -> {
                                listener.onRemoteCallTerminated(callId, declinedByPeer = true)
                                endCall(sendHangup = false)
                                return@launch
                            }
                            "ended", "missed", "cancelled", "canceled", "timeout" -> {
                                listener.onRemoteCallTerminated(callId, declinedByPeer = false)
                                endCall(sendHangup = false)
                                return@launch
                            }
                            "accepted" -> {
                                unansweredTimeoutJob?.cancel()
                                CallAudioEngine.stopRingback()
                                if (!hasConnectedOnce) {
                                    listener.onCallPhaseChanged(callId, "connecting")
                                }
                            }
                        }

                        for (ev in res.events) {
                            if (gen != sessionGeneration) return@launch
                            if (ev.id > 0L && !seenEventIds.add(ev.id)) continue
                            if (ev.fromUserId > 0L && ev.fromUserId == uid) continue

                            when (ev.type.lowercase()) {
                                "accept", "accepted" -> {
                                    unansweredTimeoutJob?.cancel()
                                    CallAudioEngine.stopRingback()
                                    if (!hasConnectedOnce) {
                                        listener.onCallPhaseChanged(callId, "connecting")
                                    }
                                }
                                "offer" -> handleIncomingOffer(gen, ev.payload)
                                "answer" -> handleIncomingAnswer(gen, ev.payload)
                                "ice" -> handleIncomingIceCandidate(ev.payload)
                                "ice_restart" -> {
                                    val escalate = ev.payload?.optBoolean("escalate_turn", true) ?: true
                                    if (escalate && !turnEscalated) {
                                        ensureTurnCredentialsLoaded(gen, updatePcConfig = true)
                                    }
                                    if (activeIsInitiator && iceRestartCount < MAX_ICE_RESTARTS_PER_CALL) {
                                        iceRestartCount++
                                        createAndSendOffer(
                                            gen = gen,
                                            iceRestart = true,
                                            escalateTurn = escalate || turnEscalated
                                        )
                                    }
                                }
                                "decline", "declined", "reject", "rejected" -> {
                                    listener.onRemoteCallTerminated(callId, declinedByPeer = true)
                                    endCall(sendHangup = false)
                                    return@launch
                                }
                                "hangup", "ended", "missed", "cancel", "cancelled", "timeout" -> {
                                    listener.onRemoteCallTerminated(callId, declinedByPeer = false)
                                    endCall(sendHangup = false)
                                    return@launch
                                }
                            }
                        }
                    } catch (e: CallApiException) {
                        if (e.statusCode == 404 || e.statusCode == 409) {
                            listener.onRemoteCallTerminated(callId, declinedByPeer = false)
                            endCall(sendHangup = false)
                            return@launch
                        }
                    } catch (_: Exception) {
                        // Retry on next 750ms tick
                    } finally {
                        isPollInFlight.set(false)
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun startUnansweredTimeout(gen: Long, callId: String) {
        unansweredTimeoutJob?.cancel()
        unansweredTimeoutJob = scope.launch {
            delay(UNANSWERED_TIMEOUT_MS)
            if (gen == sessionGeneration && !hasConnectedOnce) {
                Log.i(TAG, "Call $callId unanswered after 45s; hanging up")
                listener.onRemoteCallTerminated(callId, declinedByPeer = false)
                endCall(sendHangup = true)
            }
        }
    }

    private fun startStatsLoop(gen: Long) {
        if (statsJob?.isActive == true) return
        statsJob = scope.launch {
            while (isActive && gen == sessionGeneration) {
                delay(STATS_INTERVAL_MS)
                val pc = peerConnection ?: break
                try {
                    pc.getStats { report ->
                        if (gen == sessionGeneration) {
                            processStatsReport(report)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun processStatsReport(report: RTCStatsReport) {
        val statsMap = report.statsMap
        var activePairBytesSent = 0L
        var activePairBytesRecv = 0L
        var availableOutgoingBps: Double? = null
        var rttMs = 0.0
        var localCandId: String? = null
        var remoteCandId: String? = null
        var foundActivePair = false

        var packetsLost = 0L
        var packetsReceived = 0L
        var jitterMs = 0.0
        var framesDropped = 0L
        var qualityLimitReason = "none"

        for (stat in statsMap.values) {
            val m = stat.members
            when (stat.type) {
                "candidate-pair" -> {
                    val nominated = (m["nominated"] as? Boolean) == true
                    val state = (m["state"] as? String).orEmpty()
                    if (nominated && state == "succeeded") {
                        foundActivePair = true
                        localCandId = m["localCandidateId"] as? String
                        remoteCandId = m["remoteCandidateId"] as? String
                        activePairBytesSent = (m["bytesSent"] as? Number)?.toLong() ?: 0L
                        activePairBytesRecv = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                        availableOutgoingBps = (m["availableOutgoingBitrate"] as? Number)?.toDouble()
                        val rttSec = (m["currentRoundTripTime"] as? Number)?.toDouble()
                        if (rttSec != null) rttMs = rttSec * 1000.0
                    }
                }
                "inbound-rtp" -> {
                    packetsLost += (m["packetsLost"] as? Number)?.toLong() ?: 0L
                    packetsReceived += (m["packetsReceived"] as? Number)?.toLong() ?: 0L
                    val j = (m["jitter"] as? Number)?.toDouble()
                    if (j != null) jitterMs = maxOf(jitterMs, j * 1000.0)
                    framesDropped += (m["framesDropped"] as? Number)?.toLong() ?: 0L
                }
                "outbound-rtp" -> {
                    val kind = (m["kind"] as? String) ?: (m["mediaType"] as? String)
                    if (kind == "video") {
                        val reason = (m["qualityLimitationReason"] as? String)?.lowercase().orEmpty()
                        if (reason == "bandwidth" || reason == "cpu") {
                            qualityLimitReason = reason
                        }
                    }
                }
            }
        }

        val localCand = localCandId?.let { statsMap[it]?.members }
        val remoteCand = remoteCandId?.let { statsMap[it]?.members }
        val localType = (localCand?.get("candidateType") as? String).orEmpty()
        val remoteType = (remoteCand?.get("candidateType") as? String).orEmpty()
        val protocol = (localCand?.get("protocol") as? String)
            ?: (remoteCand?.get("protocol") as? String)
            ?: ""

        val effectiveCandType = when {
            localType.equals("relay", true) || remoteType.equals("relay", true) -> "relay"
            localType.isNotBlank() -> localType.lowercase()
            else -> lastCandidateType
        }

        val connType = if (foundActivePair) {
            CallConnectionType.fromCandidateType(effectiveCandType)
        } else {
            lastReportedConnectionType
        }

        // Accumulate total and relay bytes accurately by delta
        val deltaSent = (activePairBytesSent - prevBytesSent).coerceAtLeast(0L)
        val deltaRecv = (activePairBytesRecv - prevBytesReceived).coerceAtLeast(0L)
        if (foundActivePair) {
            prevBytesSent = activePairBytesSent
            prevBytesReceived = activePairBytesRecv
            totalBytesSent += deltaSent
            totalBytesReceived += deltaRecv
            if (connType == CallConnectionType.RELAY) {
                relayBytesSent += deltaSent
                relayBytesReceived += deltaRecv
            }
        }

        // Compute packet loss % & dropped frame delta
        val deltaLost = (packetsLost - prevPacketsLost).coerceAtLeast(0L)
        val deltaRecvPkts = (packetsReceived - prevPacketsReceived).coerceAtLeast(0L)
        val deltaDrops = (framesDropped - prevFramesDropped).coerceAtLeast(0L)
        prevPacketsLost = packetsLost
        prevPacketsReceived = packetsReceived
        prevFramesDropped = framesDropped

        val totalDeltaPkts = deltaLost + deltaRecvPkts
        val lossPct = if (totalDeltaPkts > 0L) (deltaLost.toDouble() / totalDeltaPkts.toDouble()) * 100.0 else 0.0

        // Emit path_changed metrics if connection path changed mid-call
        val pathChanged = foundActivePair &&
            lastReportedConnectionType != CallConnectionType.CONNECTING &&
            connType != lastReportedConnectionType
        lastCandidateType = effectiveCandType
        lastProtocol = protocol
        if (foundActivePair) {
            lastReportedConnectionType = connType
        }
        if (pathChanged) {
            scope.launch { emitMetricsEvent("path_changed") }
        }

        val isRelay = connType == CallConnectionType.RELAY
        qualityController.updateRelayState(isRelay)
        val decision = qualityController.ingestSample(
            NetworkStatsSample(
                availableOutgoingBitrateBps = availableOutgoingBps,
                packetLossPct = lossPct,
                rttMs = rttMs,
                jitterMs = jitterMs,
                droppedFramesDelta = deltaDrops,
                qualityLimitationReason = qualityLimitReason
            )
        )

        if (activeIsVideo && decision.changed) {
            applyVideoSenderParameters(decision.targetTier, decision.pauseVideoForAudio || !isCamEnabled)
        }

        CallAudioEngine.adaptToNetworkConditions(decision.smoothedLossPct.toFloat(), decision.smoothedRttMs.toInt())

        _telemetry.update {
            it.copy(
                connectionType = connType,
                candidateType = effectiveCandType,
                protocol = protocol,
                turnFallbackUsed = turnFallbackUsed,
                videoTier = decision.targetTier,
                qualityMode = currentQualityMode,
                isVideoPausedForAudio = decision.pauseVideoForAudio,
                rttMs = decision.smoothedRttMs,
                packetLossPct = decision.smoothedLossPct,
                jitterMs = decision.smoothedJitterMs,
                availableBitrateKbps = (decision.smoothedBitrateBps / 1000.0).toInt(),
                iceRestarts = iceRestartCount
            )
        }
    }

    private fun registerNetworkCallback(gen: Long) {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        unregisterNetworkCallback()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (gen != sessionGeneration) return
                val newKey = currentNetworkKey()
                if (lastNetworkKey != null && newKey == lastNetworkKey) return
                lastNetworkKey = newKey
                scheduleNetworkSwitchRestart(gen)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (gen != sessionGeneration) return
                val newKey = currentNetworkKey()
                if (lastNetworkKey != null && newKey != lastNetworkKey) {
                    lastNetworkKey = newKey
                    scheduleNetworkSwitchRestart(gen)
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register NetworkCallback: ${e.message}")
        }
    }

    private fun scheduleNetworkSwitchRestart(gen: Long) {
        networkSwitchDebounceJob?.cancel()
        networkSwitchDebounceJob = scope.launch {
            delay(NETWORK_SWITCH_DEBOUNCE_MS)
            if (gen != sessionGeneration || !hasConnectedOnce) return@launch
            Log.i(TAG, "Network switch detected; initiating single debounced ICE restart")
            _telemetry.update { it.copy(reconnectingMessage = "Reconnecting…") }
            if (turnEscalated) {
                escalateToTurnAndRestart(gen, reason = "network_switch_turn")
            } else if (iceRestartCount < MAX_ICE_RESTARTS_PER_CALL) {
                iceRestartCount++
                if (activeIsInitiator) {
                    try { createAndSendOffer(gen, iceRestart = true, escalateTurn = false) } catch (_: Exception) {}
                } else {
                    activeCallId?.let { cid ->
                        CallsApiService.sendSignal(
                            callId = cid,
                            toUserId = activePeerId,
                            type = "ice_restart",
                            payload = JSONObject().apply {
                                put("attempt", iceRestartCount)
                                put("escalate_turn", false)
                            },
                            userId = activeUserId,
                            token = activeAuthToken,
                            maxRetries = 1
                        )
                    }
                }
                startDirectConnectFallbackTimer(gen)
            }
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {}
    }

    private fun currentNetworkKey(): String {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
        val net = cm.activeNetwork ?: return "none"
        val caps = cm.getNetworkCapabilities(net) ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private fun isSlowCellularNetwork(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return false
        return caps.linkDownstreamBandwidthKbps in 1..1_500 || cm.isActiveNetworkMetered &&
            cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
    }

    // ==========================================
    // ZERO-WASTE HARDWARE MEDIA CONTROLS
    // ==========================================

    fun setMicEnabled(enabled: Boolean) {
        isMicEnabled = enabled
        localAudioTrack?.setEnabled(enabled)
        CallAudioEngine.setMicrophoneMuted(!enabled)
        applyAudioSenderPriority()
    }

    /**
     * Camera off sets BOTH videoTrack.enabled = false AND videoSender.encodings[0].active = false
     * so zero video bytes are encoded or transmitted.
     */
    fun setCamEnabled(enabled: Boolean) {
        isCamEnabled = enabled
        localVideoTrackInternal?.setEnabled(enabled)
        applyVideoSenderParameters(
            tier = qualityController.currentTier,
            pauseVideo = !enabled || qualityController.isVideoPausedForAudio
        )
    }

    fun setSpeakerEnabled(enabled: Boolean) {
        CallAudioEngine.setSpeakerphoneOn(enabled)
    }

    /**
     * Flips only the video capturer camera; never reopens the microphone or PeerConnection.
     */
    fun flipCamera(onDone: ((Boolean) -> Unit)? = null) {
        val capturer = videoCapturer ?: return
        capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) {
                isFrontCamera = isFront
                onDone?.invoke(isFront)
            }
            override fun onCameraSwitchError(errorDescription: String?) {
                Log.w(TAG, "Camera switch error: $errorDescription")
            }
        })
    }

    /**
     * Updates the user's preferred call quality mode live and persists it locally.
     */
    fun setQualityMode(mode: CallQualityMode) {
        currentQualityMode = mode
        CallQualityPreferences.setQualityMode(appContext, mode)
        val decision = qualityController.updateMode(mode)
        if (activeIsVideo) {
            captureWidth = mode.captureWidth
            captureHeight = mode.captureHeight
            captureFps = mode.captureFps
            try {
                videoCapturer?.changeCaptureFormat(captureWidth, captureHeight, captureFps)
            } catch (_: Exception) {}
            applyVideoSenderParameters(decision.targetTier, decision.pauseVideoForAudio || !isCamEnabled)
        }
        applyAudioSenderPriority()
        _telemetry.update { it.copy(qualityMode = mode, videoTier = decision.targetTier) }
    }

    private suspend fun emitMetricsEvent(event: String) {
        val cid = activeCallId ?: return
        if (cid.startsWith("pending_")) return
        val durationSec = if (connectedAtMs > 0L) {
            ((System.currentTimeMillis() - connectedAtMs) / 1000L).coerceAtLeast(0L)
        } else 0L

        CallsApiService.reportCallMetrics(
            report = CallMetricsReport(
                callId = cid,
                event = event,
                callMode = if (activeIsVideo) "video" else "voice",
                connectionType = lastReportedConnectionType.wireValue,
                candidateType = lastCandidateType,
                protocol = lastProtocol,
                turnFallbackUsed = turnFallbackUsed,
                durationSec = durationSec,
                bytesSent = totalBytesSent,
                bytesReceived = totalBytesReceived,
                relayBytesSent = relayBytesSent,
                relayBytesReceived = relayBytesReceived,
                iceRestarts = iceRestartCount
            ),
            userId = activeUserId,
            token = activeAuthToken
        )
    }

    /**
     * Clean teardown:
     * 1. Best-effort hangup signal
     * 2. Final `ended` metrics report with accumulated bytes & relay totals
     * 3. Stop timers, polling, NetworkCallback, tracks, capturer
     * 4. Immediately close & dispose PeerConnection so TURN relay billing stops at once
     * 5. Stop foreground service & restore audio session
     */
    fun endCall(sendHangup: Boolean = true) {
        scope.launch {
            sessionMutex.withLock {
                cleanupInternal(sendHangup = sendHangup, emitEndedMetrics = true)
            }
        }
    }

    private suspend fun cleanupInternal(sendHangup: Boolean, emitEndedMetrics: Boolean) {
        if (isCleaningUp.getAndSet(true)) return
        val cid = activeCallId
        val pid = activePeerId
        val uid = activeUserId
        val token = activeAuthToken

        // Stop timers and polling first
        sessionGeneration++
        pollJob?.cancel(); pollJob = null
        statsJob?.cancel(); statsJob = null
        directConnectTimerJob?.cancel(); directConnectTimerJob = null
        disconnectRecoveryJob?.cancel(); disconnectRecoveryJob = null
        unansweredTimeoutJob?.cancel(); unansweredTimeoutJob = null
        networkSwitchDebounceJob?.cancel(); networkSwitchDebounceJob = null
        unregisterNetworkCallback()

        CallAudioEngine.stopRingback()

        // Best-effort hangup + final metrics BEFORE clearing IDs
        if (cid != null && !cid.startsWith("pending_") && uid > 0L) {
            if (sendHangup) {
                try {
                    CallsApiService.sendSignal(
                        callId = cid,
                        toUserId = pid,
                        type = "hangup",
                        payload = JSONObject(),
                        userId = uid,
                        token = token,
                        maxRetries = 1
                    )
                } catch (_: Exception) {}
            }
            if (emitEndedMetrics) {
                try { emitMetricsEvent("ended") } catch (_: Exception) {}
            }
            turnCache.clearCall(cid)
        }

        // Release UI track references before disposing native objects
        _remoteVideoTrack.value = null
        _localVideoTrack.value = null

        // Stop & dispose WebRTC media tracks, capturer, and PeerConnection immediately
        try {
            videoCapturer?.stopCapture()
        } catch (_: Exception) {}
        try {
            videoCapturer?.dispose()
        } catch (_: Exception) {}
        videoCapturer = null

        try {
            localVideoTrackInternal?.setEnabled(false)
            localVideoTrackInternal?.dispose()
        } catch (_: Exception) {}
        localVideoTrackInternal = null

        try {
            videoSource?.dispose()
        } catch (_: Exception) {}
        videoSource = null

        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {}
        surfaceTextureHelper = null

        try {
            localAudioTrack?.setEnabled(false)
            localAudioTrack?.dispose()
        } catch (_: Exception) {}
        localAudioTrack = null

        try {
            audioSource?.dispose()
        } catch (_: Exception) {}
        audioSource = null

        audioSender = null
        videoSender = null

        try {
            peerConnection?.close()
            peerConnection?.dispose()
        } catch (_: Exception) {}
        peerConnection = null

        ActiveCallForegroundService.stop(appContext)
        CallAudioEngine.endCallSession()

        activeCallId = null
        activePeerId = 0L
        seenEventIds.clear()
        synchronized(pendingRemoteIceCandidates) { pendingRemoteIceCandidates.clear() }
        isCleaningUp.set(false)
    }

    private fun List<IceServerEntry>.toRtcIceServers(): List<PeerConnection.IceServer> {
        return mapNotNull { entry ->
            if (entry.urls.isEmpty()) return@mapNotNull null
            val builder = PeerConnection.IceServer.builder(entry.urls)
            if (!entry.username.isNullOrBlank()) builder.setUsername(entry.username)
            if (!entry.credential.isNullOrBlank()) builder.setPassword(entry.credential)
            builder.createIceServer()
        }
    }

    private suspend fun PeerConnection.awaitCreateOffer(constraints: MediaConstraints): SessionDescription =
        suspendCancellableCoroutine { cont ->
            createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp != null) cont.resume(sdp)
                    else cont.resumeWithException(IllegalStateException("Null offer SDP"))
                }
                override fun onCreateFailure(error: String?) {
                    cont.resumeWithException(IllegalStateException(error ?: "Create offer failed"))
                }
                override fun onSetSuccess() {}
                override fun onSetFailure(error: String?) {}
            }, constraints)
        }

    private suspend fun PeerConnection.awaitCreateAnswer(constraints: MediaConstraints): SessionDescription =
        suspendCancellableCoroutine { cont ->
            createAnswer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp != null) cont.resume(sdp)
                    else cont.resumeWithException(IllegalStateException("Null answer SDP"))
                }
                override fun onCreateFailure(error: String?) {
                    cont.resumeWithException(IllegalStateException(error ?: "Create answer failed"))
                }
                override fun onSetSuccess() {}
                override fun onSetFailure(error: String?) {}
            }, constraints)
        }

    private suspend fun PeerConnection.awaitSetLocalDescription(sdp: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            setLocalDescription(object : SdpObserver {
                override fun onSetSuccess() { cont.resume(Unit) }
                override fun onSetFailure(error: String?) {
                    cont.resumeWithException(IllegalStateException(error ?: "Set local SDP failed"))
                }
                override fun onCreateSuccess(sdp: SessionDescription?) {}
                override fun onCreateFailure(error: String?) {}
            }, sdp)
        }

    private suspend fun PeerConnection.awaitSetRemoteDescription(sdp: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() { cont.resume(Unit) }
                override fun onSetFailure(error: String?) {
                    cont.resumeWithException(IllegalStateException(error ?: "Set remote SDP failed"))
                }
                override fun onCreateSuccess(sdp: SessionDescription?) {}
                override fun onCreateFailure(error: String?) {}
            }, sdp)
        }
}
