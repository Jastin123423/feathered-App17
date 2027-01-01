package com.unera.social.data.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.unera.social.data.calls.CallSdpOptimizer
import com.unera.social.data.calls.CallsApiService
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
}

/**
 * LiveBroadcastManager
 *
 * Dedicated star-topology WebRTC broadcaster & viewer engine reusing the project's
 * existing `stream-webrtc-android` (EglBase, Camera2Enumerator, SurfaceTextureHelper,
 * VideoTrack, AudioTrack) and `CallsApiService.defaultStunServers` / `CallSdpOptimizer`
 * without modifying or interfering with `FeatheredWebRtcManager` 1-to-1 calling.
 *
 * Topology:
 * - Host keeps up to [MAX_VIEWER_PEERS] send-only PeerConnections (one per viewer).
 * - Viewer keeps 1 receive-only PeerConnection connected to the host.
 * - Camera flip, mic mute, and camera off apply instantaneously to the shared local tracks
 *   with zero renegotiation.
 */
class LiveBroadcastManager(private val appContext: Context) {

    companion object {
        private const val TAG = "LiveBroadcastManager"
        private const val CAPTURE_WIDTH = 720
        private const val CAPTURE_HEIGHT = 1280
        private const val CAPTURE_FPS = 30
        private const val MAX_VIEWER_PEERS = 8
        private const val STREAM_ID = "feathered_live_stream"
        private const val AUDIO_TRACK_ID = "live_local_audio_0"
        private const val VIDEO_TRACK_ID = "live_local_video_0"
    }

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
            val helper = SurfaceTextureHelper.create("LiveCaptureThread", egl.eglBaseContext)
            surfaceTextureHelper = helper

            val vSource = f.createVideoSource(capturer.isScreencast)
            videoSource = vSource
            capturer.initialize(helper, appContext, vSource.capturerObserver)
            capturer.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)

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
     * Handles an incoming star-topology WebRTC signal for the BROADCASTER (host) role.
     */
    @Synchronized
    fun handleHostSignal(signal: LiveSignalEvent, emitter: LiveSignalEmitter) {
        val viewerId = signal.fromUserId
        if (viewerId <= 0L) return

        when (signal.type.lowercase()) {
            "join" -> {
                if (hostViewerPeers.size >= MAX_VIEWER_PEERS && !hostViewerPeers.containsKey(viewerId)) {
                    Log.w(TAG, "Star-topology peer cap ($MAX_VIEWER_PEERS) reached; skipping viewer $viewerId")
                    return
                }
                createHostOfferForViewer(viewerId, emitter)
            }

            "answer" -> {
                val pc = hostViewerPeers[viewerId] ?: return
                val sdp = parseSdpFromPayload(signal.payloadJson) ?: return
                pc.setRemoteDescription(
                    simpleSdpObserver(
                        onSuccess = {
                            hostRemoteDescReady[viewerId] = true
                            flushPendingIceCandidates(viewerId, pc)
                        },
                        onFailure = { err -> Log.w(TAG, "Host setRemoteDescription(answer) failed for $viewerId: $err") }
                    ),
                    SessionDescription(SessionDescription.Type.ANSWER, sdp)
                )
            }

            "ice" -> {
                val candidate = parseIceCandidate(signal.payloadJson) ?: return
                val pc = hostViewerPeers[viewerId]
                if (pc != null && hostRemoteDescReady[viewerId] == true) {
                    pc.addIceCandidate(candidate)
                } else {
                    pendingIceByPeer.getOrPut(viewerId) { mutableListOf() }.add(candidate)
                }
            }

            "leave" -> {
                closeHostViewerPeer(viewerId)
            }
        }
    }

    /**
     * Starts a viewer receive-only PeerConnection handshake by sending `join` to the host.
     */
    @Synchronized
    fun startViewerConnection(hostId: Long, emitter: LiveSignalEmitter) {
        if (hostId <= 0L) return
        viewerHostId = hostId
        ensureFactoryAndEgl(captureAudio = false)
        emitter.onSendSignal(
            toUserId = hostId,
            type = "join",
            payload = JSONObject().apply { put("role", "viewer") }
        )
    }

    /**
     * Handles an incoming star-topology WebRTC signal for the VIEWER role.
     */
    @Synchronized
    fun handleViewerSignal(signal: LiveSignalEvent, emitter: LiveSignalEmitter) {
        val hostId = if (signal.fromUserId > 0L) signal.fromUserId else viewerHostId
        if (hostId <= 0L) return

        when (signal.type.lowercase()) {
            "offer" -> {
                val sdp = parseSdpFromPayload(signal.payloadJson) ?: return
                ensureFactoryAndEgl(captureAudio = false)
                val f = factory ?: return

                viewerPeerConnection?.close()
                viewerPeerConnection?.dispose()
                viewerRemoteDescReady = false

                val pc = f.createPeerConnection(buildRtcConfig(), object : PeerConnection.Observer {
                    override fun onIceCandidate(candidate: IceCandidate) {
                        emitter.onSendSignal(hostId, "ice", candidate.toPayloadJson())
                    }

                    override fun onTrack(transceiver: RtpTransceiver) {
                        val track = transceiver.receiver.track()
                        if (track is VideoTrack) {
                            _remoteVideoTrack.value = track
                        }
                    }

                    override fun onAddStream(stream: MediaStream) {
                        stream.videoTracks.firstOrNull()?.let { _remoteVideoTrack.value = it }
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                        when (newState) {
                            PeerConnection.PeerConnectionState.CONNECTED -> emitter.onViewerWebRtcStateChanged(true)
                            PeerConnection.PeerConnectionState.FAILED,
                            PeerConnection.PeerConnectionState.DISCONNECTED,
                            PeerConnection.PeerConnectionState.CLOSED -> emitter.onViewerWebRtcStateChanged(false)
                            else -> Unit
                        }
                    }

                    override fun onSignalingChange(s: PeerConnection.SignalingState) = Unit
                    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) = Unit
                    override fun onIceConnectionReceivingChange(r: Boolean) = Unit
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) = Unit
                    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) = Unit
                    override fun onRemoveStream(stream: MediaStream) = Unit
                    override fun onDataChannel(dc: DataChannel) = Unit
                    override fun onRenegotiationNeeded() = Unit
                }) ?: return

                viewerPeerConnection = pc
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
                                                    type = "answer",
                                                    payload = JSONObject().apply {
                                                        put("type", "answer")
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
                    SessionDescription(SessionDescription.Type.OFFER, sdp)
                )
            }

            "ice" -> {
                val candidate = parseIceCandidate(signal.payloadJson) ?: return
                val pc = viewerPeerConnection
                if (pc != null && viewerRemoteDescReady) {
                    pc.addIceCandidate(candidate)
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

    private fun createHostOfferForViewer(viewerId: Long, emitter: LiveSignalEmitter) {
        val f = factory ?: return
        closeHostViewerPeer(viewerId)

        val pc = f.createPeerConnection(buildRtcConfig(), object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                emitter.onSendSignal(viewerId, "ice", candidate.toPayloadJson())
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
                            emitter.onSendSignal(
                                toUserId = viewerId,
                                type = "offer",
                                payload = JSONObject().apply {
                                    put("type", "offer")
                                    put("sdp", offer.description)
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
            if (enabled && isCapturing.get()) {
                videoCapturer?.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
            } else if (!enabled && isCapturing.get()) {
                videoCapturer?.stopCapture()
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

        try {
            viewerPeerConnection?.close()
            viewerPeerConnection?.dispose()
        } catch (_: Exception) {
        }
        viewerPeerConnection = null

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

    private fun buildRtcConfig(): PeerConnection.RTCConfiguration {
        val iceServers = CallsApiService.defaultStunServers.map { entry ->
            PeerConnection.IceServer.builder(entry.urls).createIceServer()
        }
        return PeerConnection.RTCConfiguration(iceServers).apply {
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 2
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

    private fun parseSdpFromPayload(payloadJson: String): String? = try {
        val obj = JSONObject(payloadJson)
        obj.optString("sdp").ifBlank { null }
    } catch (_: Exception) {
        null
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
