package com.unera.social.data.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.unera.social.data.calls.CallSdpOptimizer
import com.unera.social.data.calls.CallsApiService
import com.unera.social.data.calls.IceServerEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Callback interface emitted by [LiveBroadcastManager] whenever star-topology WebRTC
 * needs to deliver a signaling packet via `POST /api/live/:id/signal`.
 */
interface LiveSignalEmitter {
    fun onSendSignal(toUserId: Long, type: String, payload: JSONObject)
    fun onViewerWebRtcStateChanged(connected: Boolean)
    fun onViewerIceStateChanged(connected: Boolean, failed: Boolean) = Unit
    fun onViewerOfferReceived(escalateTurn: Boolean) = Unit
}

/**
 * Dedicated star-topology WebRTC broadcaster & viewer engine reusing `stream-webrtc-android`
 * without touching `FeatheredWebRtcManager` 1-to-1 calling.
 *
 * Contract:
 * - Viewer sends `join_request` with `{ "reason": "initial" | "retry" | "turn_retry" }`.
 * - Host maintains up to [MAX_VIEWER_PEERS] send-only PeerConnections (one per viewer),
 *   caps video sender bitrate to ~420 kbps / 24 fps, and emits flat offers with `escalate_turn`.
 * - Viewer parses flat and wrapped SDP offers, attaches receive-only transceivers, handles both
 *   `onTrack` and `onAddStream`, enables incoming tracks, and replies with flat answers.
 */
class LiveBroadcastManager(private val appContext: Context) {

    companion object {
        private const val TAG = "LiveBroadcastManager"
        private const val CAPTURE_WIDTH = 720
        private const val CAPTURE_HEIGHT = 1280
        private const val FALLBACK_CAPTURE_WIDTH = 480
        private const val FALLBACK_CAPTURE_HEIGHT = 640
        private const val CAPTURE_FPS = 24
        private const val MAX_VIDEO_BITRATE_BPS = 420_000
        private const val MAX_VIEWER_PEERS = 8
        private const val STREAM_ID = "live"
        private const val AUDIO_TRACK_ID = "live_local_audio_0"
        private const val VIDEO_TRACK_ID = "live_local_video_0"
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrackInternal: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrackInternal: AudioTrack? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    private val isCapturing = AtomicBoolean(false)
    private var currentFrontCamera: Boolean = true
    private var isMicEnabled: Boolean = true
    private var isCameraEnabled: Boolean = true

    // Star-topology PeerConnections keyed by remote userId
    private val hostViewerPeers = ConcurrentHashMap<Long, PeerConnection>()
    private val hostRemoteDescReady = ConcurrentHashMap<Long, Boolean>()
    private val pendingIceByPeer = ConcurrentHashMap<Long, MutableList<IceCandidate>>()

    private var viewerPeerConnection: PeerConnection? = null
    private var viewerRemoteDescReady: Boolean = false
    private var viewerHostId: Long = 0L

    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private val _isFrontCamera = MutableStateFlow(true)
    val isFrontCamera: StateFlow<Boolean> = _isFrontCamera.asStateFlow()

    private val _cameraError = MutableStateFlow<String?>(null)
    val cameraError: StateFlow<String?> = _cameraError.asStateFlow()

    val eglBaseContext: EglBase.Context?
        get() = eglBase?.eglBaseContext

    @Synchronized
    fun ensureViewerSurfaceReady(): EglBase.Context? {
        return try {
            ensureFactoryAndEgl(captureAudio = false)
            _remoteVideoTrack.value = null
            viewerRemoteDescReady = false
            pendingIceByPeer.clear()
            eglBase?.eglBaseContext
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize viewer EGL: ${e.message}", e)
            null
        }
    }

    @Synchronized
    fun startPreview(frontCamera: Boolean = true): Boolean {
        val hasCameraPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCameraPerm) {
            _cameraError.value = "Camera permission is required to preview your live broadcast."
            return false
        }

        _cameraError.value = null
        currentFrontCamera = frontCamera
        _isFrontCamera.value = frontCamera

        return try {
            ensureFactoryAndEgl(captureAudio = true)
            if (isCapturing.get() && localVideoTrackInternal != null) {
                localVideoTrackInternal?.setEnabled(isCameraEnabled)
                return true
            }

            val capturer = createCameraCapturer(frontCamera)
                ?: run {
                    _cameraError.value = "No compatible camera found on this device."
                    return false
                }
            videoCapturer = capturer

            val egl = eglBase ?: return false
            val f = factory ?: return false

            // Exact capture order: VideoSource -> SurfaceTextureHelper -> initialize -> startCapture
            val vSource = f.createVideoSource(capturer.isScreencast)
            videoSource = vSource

            val helper = SurfaceTextureHelper.create("CaptureThread", egl.eglBaseContext)
            surfaceTextureHelper = helper

            capturer.initialize(helper, appContext, vSource.capturerObserver)
            if (!startCapturerWithFallback(capturer)) {
                _cameraError.value = "Could not start camera capture on this device."
                stop()
                return false
            }

            val track = f.createVideoTrack(VIDEO_TRACK_ID, vSource).apply {
                setEnabled(isCameraEnabled)
            }
            localVideoTrackInternal = track
            _localVideoTrack.value = track

            val hasMicPerm = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMicPerm && localAudioTrackInternal == null) {
                val aConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                }
                val aSource = f.createAudioSource(aConstraints)
                audioSource = aSource
                localAudioTrackInternal = f.createAudioTrack(AUDIO_TRACK_ID, aSource).apply {
                    setEnabled(isMicEnabled)
                }
            }

            isCapturing.set(true)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start live camera preview: ${e.message}", e)
            _cameraError.value = "Could not start camera preview: ${e.message ?: "unknown error"}"
            stop()
            false
        }
    }

    /**
     * Parses a `join_request` signal payload to decide whether TURN fallback is requested.
     */
    fun parseJoinRequestReason(payloadJson: String): String = try {
        val obj = JSONObject(payloadJson)
        LiveSignalParser.normalizeJoinReason(obj.optString("reason", LiveSignalParser.REASON_INITIAL))
    } catch (_: Exception) {
        LiveSignalParser.REASON_INITIAL
    }

    /**
     * Parses an incoming SDP offer/answer payload defensively (flat and wrapped forms).
     */
    fun parseSdpSignal(payloadJson: String, defaultType: String = LiveSignalParser.SIGNAL_OFFER): ParsedLiveSdpPayload? {
        return try {
            val obj = JSONObject(payloadJson)
            val nestedObj = obj.optJSONObject("sdp")
            val flatSdp = if (nestedObj == null) obj.optString("sdp") else null
            val escalateTurn = obj.optBoolean("escalate_turn", false) ||
                (nestedObj?.optBoolean("escalate_turn", false) == true)
            LiveSignalParser.resolveSdpPayload(
                rawType = obj.optString("type").takeIf { it.isNotBlank() },
                flatSdp = flatSdp,
                nestedType = nestedObj?.optString("type"),
                nestedSdp = nestedObj?.optString("sdp"),
                escalateTurn = escalateTurn,
                defaultType = defaultType
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Handles host-side `join_request` after the coordinator fetches Stage 1 STUN or Stage 2 TURN.
     */
    @Synchronized
    fun handleHostJoinRequest(
        viewerId: Long,
        useTurn: Boolean,
        iceServers: List<IceServerEntry>,
        iceCandidatePoolSize: Int = 2,
        emitter: LiveSignalEmitter
    ) {
        if (viewerId <= 0L) return
        if (hostViewerPeers.size >= MAX_VIEWER_PEERS && !hostViewerPeers.containsKey(viewerId)) {
            Log.w(TAG, "Star-topology peer cap ($MAX_VIEWER_PEERS) reached; skipping viewer $viewerId")
            return
        }
        createHostOfferForViewer(
            viewerId = viewerId,
            escalateTurn = useTurn,
            iceServers = iceServers,
            iceCandidatePoolSize = iceCandidatePoolSize,
            emitter = emitter
        )
    }

    /**
     * Handles synchronous host-side WebRTC signals (`answer`, `ice`, `leave`).
     * `join_request` is routed through [handleHostJoinRequest] after async ICE fetch.
     */
    @Synchronized
    fun handleHostSignal(signal: LiveSignalEvent, emitter: LiveSignalEmitter) {
        val viewerId = signal.fromUserId
        if (viewerId <= 0L) return

        when (signal.type.lowercase()) {
            LiveSignalParser.SIGNAL_JOIN_REQUEST -> {
                val reason = parseJoinRequestReason(signal.payloadJson)
                handleHostJoinRequest(
                    viewerId = viewerId,
                    useTurn = LiveSignalParser.shouldUseTurnForJoinReason(reason),
                    iceServers = CallsApiService.defaultStunServers,
                    iceCandidatePoolSize = 2,
                    emitter = emitter
                )
            }

            LiveSignalParser.SIGNAL_ANSWER -> {
                val pc = hostViewerPeers[viewerId] ?: return
                if (pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    Log.w(TAG, "Ignoring host answer for viewer $viewerId in state ${pc.signalingState()}")
                    return
                }
                val parsed = parseSdpSignal(signal.payloadJson, defaultType = LiveSignalParser.SIGNAL_ANSWER) ?: return
                pc.setRemoteDescription(
                    simpleSdpObserver(
                        onSuccess = {
                            hostRemoteDescReady[viewerId] = true
                            flushPendingIceCandidates(viewerId, pc)
                        },
                        onFailure = { err -> Log.w(TAG, "Host setRemoteDescription(answer) failed for $viewerId: $err") }
                    ),
                    SessionDescription(SessionDescription.Type.ANSWER, parsed.sdp)
                )
            }

            LiveSignalParser.SIGNAL_ICE -> {
                val candidate = parseIceCandidate(signal.payloadJson) ?: return
                val pc = hostViewerPeers[viewerId]
                if (pc != null && (hostRemoteDescReady[viewerId] == true || pc.remoteDescription != null)) {
                    try {
                        pc.addIceCandidate(candidate)
                    } catch (e: Exception) {
                        Log.w(TAG, "Host addIceCandidate failed for $viewerId: ${e.message}")
                    }
                } else {
                    pendingIceByPeer.getOrPut(viewerId) { mutableListOf() }.add(candidate)
                }
            }

            LiveSignalParser.SIGNAL_LEAVE -> {
                closeHostViewerPeer(viewerId)
            }
        }
    }

    /**
     * Sends a `join_request` signal to the host with the specified reason
     * (`initial`, `retry`, or `turn_retry`).
     */
    @Synchronized
    fun sendJoinRequest(
        hostId: Long,
        reason: String = LiveSignalParser.REASON_INITIAL,
        emitter: LiveSignalEmitter
    ) {
        if (hostId <= 0L) return
        viewerHostId = hostId
        ensureFactoryAndEgl(captureAudio = false)
        emitter.onSendSignal(
            toUserId = hostId,
            type = LiveSignalParser.SIGNAL_JOIN_REQUEST,
            payload = JSONObject().apply {
                put("reason", LiveSignalParser.normalizeJoinReason(reason))
            }
        )
    }

    /**
     * Handles viewer-side `offer` after the coordinator resolves Stage 1 STUN or Stage 2 TURN.
     */
    @Synchronized
    fun handleViewerOffer(
        hostId: Long,
        parsedOffer: ParsedLiveSdpPayload,
        iceServers: List<IceServerEntry>,
        iceCandidatePoolSize: Int = 2,
        emitter: LiveSignalEmitter
    ) {
        if (hostId <= 0L) return
        viewerHostId = hostId
        ensureFactoryAndEgl(captureAudio = false)
        val f = factory ?: return

        closeViewerPeer()
        viewerRemoteDescReady = false
        emitter.onViewerOfferReceived(parsedOffer.escalateTurn)

        val pc = f.createPeerConnection(buildRtcConfig(iceServers, iceCandidatePoolSize), object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                emitter.onSendSignal(hostId, LiveSignalParser.SIGNAL_ICE, candidate.toPayloadJson())
            }

            override fun onTrack(transceiver: RtpTransceiver) {
                val track = transceiver.receiver.track() ?: return
                if (track is VideoTrack) {
                    track.setEnabled(true)
                    mainHandler.post { _remoteVideoTrack.value = track }
                } else if (track is AudioTrack) {
                    track.setEnabled(true)
                }
            }

            override fun onAddStream(stream: MediaStream) {
                stream.audioTracks.forEach { it.setEnabled(true) }
                stream.videoTracks.firstOrNull()?.let { track ->
                    track.setEnabled(true)
                    mainHandler.post { _remoteVideoTrack.value = track }
                }
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        emitter.onViewerIceStateChanged(connected = true, failed = false)
                        emitter.onViewerWebRtcStateChanged(true)
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        emitter.onViewerIceStateChanged(connected = false, failed = true)
                        emitter.onViewerWebRtcStateChanged(false)
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.CLOSED -> {
                        emitter.onViewerWebRtcStateChanged(false)
                    }
                    else -> Unit
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        emitter.onViewerIceStateChanged(connected = true, failed = false)
                        emitter.onViewerWebRtcStateChanged(true)
                    }
                    PeerConnection.PeerConnectionState.FAILED -> {
                        emitter.onViewerIceStateChanged(connected = false, failed = true)
                        emitter.onViewerWebRtcStateChanged(false)
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.CLOSED -> {
                        emitter.onViewerWebRtcStateChanged(false)
                    }
                    else -> Unit
                }
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionReceivingChange(r: Boolean) = Unit
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(dc: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
        }) ?: return

        viewerPeerConnection = pc

        // Add receive-only transceivers before setRemoteDescription so Unified Plan always surfaces remote tracks.
        try {
            val recvOnlyInit = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, recvOnlyInit)
            pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, recvOnlyInit)
        } catch (e: Exception) {
            Log.w(TAG, "Viewer addTransceiver(RECV_ONLY) warning: ${e.message}")
        }

        pc.setRemoteDescription(
            simpleSdpObserver(
                onSuccess = {
                    viewerRemoteDescReady = true
                    flushPendingIceCandidates(hostId, pc)
                    val constraints = MediaConstraints().apply {
                        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
                    }
                    pc.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(answer: SessionDescription) {
                            pc.setLocalDescription(
                                simpleSdpObserver(
                                    onSuccess = {
                                        emitter.onSendSignal(
                                            toUserId = hostId,
                                            type = LiveSignalParser.SIGNAL_ANSWER,
                                            payload = JSONObject().apply {
                                                put("type", LiveSignalParser.SIGNAL_ANSWER)
                                                put("sdp", answer.description)
                                            }
                                        )
                                    },
                                    onFailure = { err -> Log.w(TAG, "Viewer setLocalDescription(answer) failed: $err") }
                                ),
                                answer
                            )
                        }

                        override fun onCreateFailure(err: String?) {
                            Log.w(TAG, "Viewer createAnswer failed: $err")
                        }

                        override fun onSetSuccess() = Unit
                        override fun onSetFailure(err: String?) = Unit
                    }, constraints)
                },
                onFailure = { err -> Log.w(TAG, "Viewer setRemoteDescription(offer) failed: $err") }
            ),
            SessionDescription(SessionDescription.Type.OFFER, parsedOffer.sdp)
        )
    }

    /**
     * Handles synchronous viewer-side signals (`ice`; `offer` is routed through [handleViewerOffer]
     * after async Stage 1/Stage 2 ICE resolution).
     */
    @Synchronized
    fun handleViewerSignal(signal: LiveSignalEvent, emitter: LiveSignalEmitter) {
        val hostId = if (signal.fromUserId > 0L) signal.fromUserId else viewerHostId
        if (hostId <= 0L) return

        when (signal.type.lowercase()) {
            LiveSignalParser.SIGNAL_OFFER -> {
                val parsed = parseSdpSignal(signal.payloadJson, defaultType = LiveSignalParser.SIGNAL_OFFER) ?: return
                handleViewerOffer(
                    hostId = hostId,
                    parsedOffer = parsed,
                    iceServers = CallsApiService.defaultStunServers,
                    iceCandidatePoolSize = 2,
                    emitter = emitter
                )
            }

            LiveSignalParser.SIGNAL_ICE -> {
                val candidate = parseIceCandidate(signal.payloadJson) ?: return
                val pc = viewerPeerConnection
                if (pc != null && (viewerRemoteDescReady || pc.remoteDescription != null)) {
                    try {
                        pc.addIceCandidate(candidate)
                    } catch (e: Exception) {
                        Log.w(TAG, "Viewer addIceCandidate failed: ${e.message}")
                    }
                } else {
                    pendingIceByPeer.getOrPut(hostId) { mutableListOf() }.add(candidate)
                }
            }
        }
    }

    @Synchronized
    fun closeHostViewerPeer(viewerId: Long) {
        hostRemoteDescReady.remove(viewerId)
        pendingIceByPeer.remove(viewerId)
        hostViewerPeers.remove(viewerId)?.let { pc ->
            try {
                pc.close()
                pc.dispose()
            } catch (_: Exception) {
            }
        }
    }

    private fun closeViewerPeer() {
        viewerPeerConnection?.let { pc ->
            try {
                pc.close()
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        viewerPeerConnection = null
    }

    private fun createHostOfferForViewer(
        viewerId: Long,
        escalateTurn: Boolean,
        iceServers: List<IceServerEntry>,
        iceCandidatePoolSize: Int,
        emitter: LiveSignalEmitter
    ) {
        val f = factory ?: return
        closeHostViewerPeer(viewerId)

        val pc = f.createPeerConnection(buildRtcConfig(iceServers, iceCandidatePoolSize), object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                emitter.onSendSignal(viewerId, LiveSignalParser.SIGNAL_ICE, candidate.toPayloadJson())
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (
                    newState == PeerConnection.PeerConnectionState.FAILED ||
                    newState == PeerConnection.PeerConnectionState.CLOSED
                ) {
                    closeHostViewerPeer(viewerId)
                }
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(r: Boolean) = Unit
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(dc: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) = Unit
        }) ?: return

        hostViewerPeers[viewerId] = pc
        hostRemoteDescReady[viewerId] = false

        localAudioTrackInternal?.let { pc.addTrack(it, listOf(STREAM_ID)) }
        localVideoTrackInternal?.let { pc.addTrack(it, listOf(STREAM_ID)) }
        capHostVideoSender(pc)

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(rawOffer: SessionDescription) {
                val tunedSdp = CallSdpOptimizer.optimizeOpusSdp(
                    CallSdpOptimizer.preferVideoCodecs(rawOffer.description),
                    maxAverageBitrateBps = 24_000
                )
                val offer = SessionDescription(SessionDescription.Type.OFFER, tunedSdp)
                pc.setLocalDescription(
                    simpleSdpObserver(
                        onSuccess = {
                            capHostVideoSender(pc)
                            emitter.onSendSignal(
                                toUserId = viewerId,
                                type = LiveSignalParser.SIGNAL_OFFER,
                                payload = JSONObject().apply {
                                    put("type", LiveSignalParser.SIGNAL_OFFER)
                                    put("sdp", offer.description)
                                    put("escalate_turn", escalateTurn)
                                }
                            )
                        },
                        onFailure = { err -> Log.w(TAG, "Host setLocalDescription(offer) failed for $viewerId: $err") }
                    ),
                    offer
                )
            }

            override fun onCreateFailure(err: String?) {
                Log.w(TAG, "Host createOffer failed for $viewerId: $err")
            }

            override fun onSetSuccess() = Unit
            override fun onSetFailure(err: String?) = Unit
        }, constraints)
    }

    private fun capHostVideoSender(pc: PeerConnection) {
        try {
            val videoSender = pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
            val params = videoSender.parameters ?: return
            val encodings = params.encodings ?: return
            if (encodings.isEmpty()) return
            encodings.forEach { enc ->
                enc.maxBitrateBps = MAX_VIDEO_BITRATE_BPS
                enc.maxFramerate = CAPTURE_FPS
            }
            videoSender.parameters = params
        } catch (e: Exception) {
            Log.w(TAG, "capHostVideoSender warning: ${e.message}")
        }
    }

    private fun flushPendingIceCandidates(peerId: Long, pc: PeerConnection) {
        val queued = pendingIceByPeer.remove(peerId) ?: return
        queued.forEach { candidate ->
            try {
                pc.addIceCandidate(candidate)
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun setCameraEnabled(enabled: Boolean) {
        isCameraEnabled = enabled
        localVideoTrackInternal?.setEnabled(enabled)
        try {
            val capturer = videoCapturer ?: return
            if (enabled && isCapturing.get()) {
                startCapturerWithFallback(capturer)
            } else if (!enabled && isCapturing.get()) {
                capturer.stopCapture()
            }
        } catch (e: Exception) {
            Log.w(TAG, "setCameraEnabled($enabled) warning: ${e.message}")
        }
    }

    @Synchronized
    fun setMicEnabled(enabled: Boolean) {
        isMicEnabled = enabled
        localAudioTrackInternal?.setEnabled(enabled)
        try {
            audioDeviceModule?.setMicrophoneMute(!enabled)
        } catch (e: Exception) {
            Log.w(TAG, "setMicEnabled($enabled) warning: ${e.message}")
        }
    }

    @Synchronized
    fun flipCamera(onResult: (Boolean) -> Unit = {}) {
        val capturer = videoCapturer ?: run {
            onResult(currentFrontCamera)
            return
        }
        try {
            capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFront: Boolean) {
                    currentFrontCamera = isFront
                    _isFrontCamera.value = isFront
                    onResult(isFront)
                }

                override fun onCameraSwitchError(errorDescription: String?) {
                    Log.w(TAG, "Camera switch failed: $errorDescription")
                    onResult(currentFrontCamera)
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "flipCamera exception: ${e.message}")
            onResult(currentFrontCamera)
        }
    }

    @Synchronized
    fun stop() {
        isCapturing.set(false)
        _localVideoTrack.value = null
        _remoteVideoTrack.value = null
        viewerRemoteDescReady = false
        viewerHostId = 0L

        hostViewerPeers.values.forEach { pc ->
            try {
                pc.close()
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        hostViewerPeers.clear()
        hostRemoteDescReady.clear()
        pendingIceByPeer.clear()

        closeViewerPeer()

        try {
            videoCapturer?.stopCapture()
        } catch (_: Exception) {
        }
        try {
            videoCapturer?.dispose()
        } catch (_: Exception) {
        }
        videoCapturer = null

        try {
            localVideoTrackInternal?.dispose()
        } catch (_: Exception) {
        }
        localVideoTrackInternal = null

        try {
            videoSource?.dispose()
        } catch (_: Exception) {
        }
        videoSource = null

        try {
            localAudioTrackInternal?.dispose()
        } catch (_: Exception) {
        }
        localAudioTrackInternal = null

        try {
            audioSource?.dispose()
        } catch (_: Exception) {
        }
        audioSource = null

        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        surfaceTextureHelper = null

        try {
            factory?.dispose()
        } catch (_: Exception) {
        }
        factory = null

        try {
            audioDeviceModule?.release()
        } catch (_: Exception) {
        }
        audioDeviceModule = null

        try {
            eglBase?.release()
        } catch (_: Exception) {
        }
        eglBase = null
        _cameraError.value = null
    }

    private fun startCapturerWithFallback(capturer: CameraVideoCapturer): Boolean {
        return try {
            capturer.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
            true
        } catch (primaryErr: Exception) {
            Log.w(TAG, "720x1280@${CAPTURE_FPS}fps failed (${primaryErr.message}); retrying 480x640")
            try {
                capturer.startCapture(FALLBACK_CAPTURE_WIDTH, FALLBACK_CAPTURE_HEIGHT, CAPTURE_FPS)
                true
            } catch (fallbackErr: Exception) {
                Log.e(TAG, "480x640@${CAPTURE_FPS}fps fallback failed: ${fallbackErr.message}", fallbackErr)
                false
            }
        }
    }

    private fun buildRtcConfig(
        entries: List<IceServerEntry> = CallsApiService.defaultStunServers,
        iceCandidatePoolSize: Int = 2
    ): PeerConnection.RTCConfiguration {
        val safeEntries = if (entries.isNotEmpty()) entries else CallsApiService.defaultStunServers
        val iceServers = safeEntries.map { entry ->
            val builder = PeerConnection.IceServer.builder(entry.urls)
            if (!entry.username.isNullOrBlank()) builder.setUsername(entry.username)
            if (!entry.credential.isNullOrBlank()) builder.setPassword(entry.credential)
            builder.createIceServer()
        }
        return PeerConnection.RTCConfiguration(iceServers).apply {
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            this.iceCandidatePoolSize = iceCandidatePoolSize.coerceIn(0, 10)
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
    }

    private fun ensureFactoryAndEgl(captureAudio: Boolean) {
        if (eglBase != null && factory != null) return
        val egl = EglBase.create()
        eglBase = egl
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val hasMicPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val adm = if (captureAudio && hasMicPerm) {
            JavaAudioDeviceModule.builder(appContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
                .also { it.setMicrophoneMute(!isMicEnabled) }
        } else {
            null
        }
        audioDeviceModule = adm

        val builder = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        if (adm != null) {
            builder.setAudioDeviceModule(adm)
        }
        factory = builder.createPeerConnectionFactory()
    }

    private fun createCameraCapturer(preferFront: Boolean): CameraVideoCapturer? {
        val enumerator = if (Camera2Enumerator.isSupported(appContext)) {
            Camera2Enumerator(appContext)
        } else {
            Camera1Enumerator(true)
        }
        val deviceNames = enumerator.deviceNames
        val primary = deviceNames.firstOrNull { name ->
            if (preferFront) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)
        }
        if (primary != null) {
            enumerator.createCapturer(primary, null)?.let { return it }
        }
        val fallback = deviceNames.firstOrNull() ?: return null
        return enumerator.createCapturer(fallback, null)
    }

    private fun parseIceCandidate(payloadJson: String): IceCandidate? {
        return try {
            val obj = JSONObject(payloadJson)
            val candObj = obj.optJSONObject("candidate") ?: obj
            val sdp = candObj.optString("candidate").ifBlank { candObj.optString("sdp") }
            if (sdp.isBlank()) return null
            val sdpMid = candObj.optString("sdpMid").ifBlank { "0" }
            val sdpMLineIndex = candObj.optInt("sdpMLineIndex", 0)
            IceCandidate(sdpMid, sdpMLineIndex, sdp)
        } catch (_: Exception) {
            null
        }
    }

    private fun IceCandidate.toPayloadJson(): JSONObject = JSONObject().apply {
        put("candidate", sdp)
        put("sdpMid", sdpMid)
        put("sdpMLineIndex", sdpMLineIndex)
    }

    private fun simpleSdpObserver(
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ): SdpObserver = object : SdpObserver {
        override fun onSetSuccess() = onSuccess()
        override fun onSetFailure(err: String?) = onFailure(err ?: "unknown")
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onCreateFailure(err: String?) = Unit
    }
}
