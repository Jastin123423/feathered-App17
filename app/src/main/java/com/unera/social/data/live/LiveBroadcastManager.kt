package com.unera.social.data.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LiveBroadcastManager
 *
 * Dedicated broadcaster camera & microphone capture manager reusing the project's
 * existing `stream-webrtc-android` (EglBase, Camera2Enumerator, SurfaceTextureHelper,
 * VideoTrack) stack without interfering with `FeatheredWebRtcManager` 1-to-1 calling.
 */
class LiveBroadcastManager(private val appContext: Context) {

    companion object {
        private const val TAG = "LiveBroadcastManager"
        private const val CAPTURE_WIDTH = 720
        private const val CAPTURE_HEIGHT = 1280
        private const val CAPTURE_FPS = 30
    }

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrackInternal: VideoTrack? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    private val isCapturing = AtomicBoolean(false)
    private var currentFrontCamera: Boolean = true
    private var isMicEnabled: Boolean = true
    private var isCameraEnabled: Boolean = true

    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _isFrontCamera = MutableStateFlow(true)
    val isFrontCamera: StateFlow<Boolean> = _isFrontCamera.asStateFlow()

    private val _cameraError = MutableStateFlow<String?>(null)
    val cameraError: StateFlow<String?> = _cameraError.asStateFlow()

    val eglBaseContext: EglBase.Context?
        get() = eglBase?.eglBaseContext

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
            ensureFactoryAndEgl()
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

            val track = f.createVideoTrack("live_local_video_0", vSource).apply {
                setEnabled(isCameraEnabled)
            }
            localVideoTrackInternal = track
            _localVideoTrack.value = track
            isCapturing.set(true)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start live camera preview: ${e.message}", e)
            _cameraError.value = "Could not start camera preview: ${e.message ?: "unknown error"}"
            stop()
            false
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

    private fun ensureFactoryAndEgl() {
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
        val adm = if (hasMicPerm) {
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
}
