package com.unera.social.data.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import com.unera.social.data.calls.CallQualityMode
import com.unera.social.data.calls.CallSdpOptimizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Network quality tier used for adaptive real-time audio bandwidth scaling.
 */
enum class NetworkQualityTier(val label: String, val audioBitrateBps: Int, val description: String) {
    CONSTRAINED("Weak / Constrained", 20_000, "20 kbps Opus, In-band FEC, DTX enabled for ultra-low bandwidth continuity"),
    MODERATE("Moderate / Mobile", 32_000, "32 kbps Opus, optimal speech clarity with low mobile data usage"),
    EXCELLENT("Broadband / Strong Wi-Fi", 48_000, "48 kbps Opus wideband, crystal clear voice")
}

/**
 * Diagnostic metrics for active voice calls.
 */
data class CallDiagnostics(
    val callDurationSeconds: Int = 0,
    val currentAudioBitrateBps: Int = 32_000,
    val networkQualityTier: String = NetworkQualityTier.MODERATE.label,
    val sampleRateHz: Int = 48_000,
    val channels: Int = 1,
    val frameDurationMs: Int = 20,
    val isEchoCancellationActive: Boolean = false,
    val isNoiseSuppressionActive: Boolean = false,
    val isGainControlActive: Boolean = false,
    val isSpeakerphoneActive: Boolean = false,
    val isBluetoothScoActive: Boolean = false,
    val isMicrophoneMuted: Boolean = false,
    val estimatedJitterMs: Int = 12,
    val estimatedPacketLossPct: Float = 0.0f,
    val totalDataSentBytes: Long = 0L,
    val totalDataReceivedBytes: Long = 0L
)

/**
 * CallAudioEngine
 *
 * Single-route VoIP audio controller for Feathered voice & video calls:
 * - AudioManager.MODE_IN_COMMUNICATION + exclusive transient voice focus
 * - Android 12+ (API 31+) setCommunicationDevice routing for Speaker / Earpiece / Bluetooth
 * - Safe legacy fallback (isSpeakerphoneOn / Bluetooth SCO) on API 24–30
 * - Subtle outgoing ringback tone while ringing
 * - Hardware AEC/NS/AGC hooks when an audioSessionId is available
 * - Clean restoration of previous system audio mode on hangup
 */
object CallAudioEngine {

    private const val TAG = "FeatheredCallAudio"

    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerphone: Boolean = false
    private var focusRequest: AudioFocusRequest? = null

    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null

    private var isCallSessionActive: Boolean = false
    private var isSpeakerOn: Boolean = false
    private var isMicMuted: Boolean = false
    private var isBluetoothActive: Boolean = false
    private var currentTier: NetworkQualityTier = NetworkQualityTier.MODERATE
    private var callStartTimestamp: Long = 0L

    private val ringbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ringbackJob: Job? = null
    private var ringbackGenerator: ToneGenerator? = null

    /**
     * Initializes the single-route real-time VoIP audio session.
     */
    fun startCallSession(
        context: Context,
        isVideo: Boolean = false,
        initialSpeakerOn: Boolean = isVideo,
        audioSessionId: Int = 0
    ) {
        val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = am

        if (isCallSessionActive) {
            setSpeakerphoneOn(initialSpeakerOn)
            return
        }

        try {
            previousAudioMode = am.mode
            @Suppress("DEPRECATION")
            previousSpeakerphone = am.isSpeakerphoneOn

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
            }

            am.mode = AudioManager.MODE_IN_COMMUNICATION
            isCallSessionActive = true
            isMicMuted = false
            callStartTimestamp = System.currentTimeMillis()
            currentTier = NetworkQualityTier.MODERATE

            // Prefer Bluetooth/wired headset if already connected; otherwise respect speaker preference
            val hasExternalHeadset = hasConnectedBluetoothOrWired(am)
            if (hasExternalHeadset && !initialSpeakerOn) {
                routeToPreferredHeadset(am)
            } else {
                setSpeakerphoneOn(initialSpeakerOn)
            }

            attachHardwareAudioEffects(audioSessionId)
            Log.i(TAG, "CallAudioEngine started (mode=IN_COMMUNICATION, speaker=$isSpeakerOn, bt=$isBluetoothActive)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting call audio session: ${e.message}", e)
        }
    }

    private fun hasConnectedBluetoothOrWired(am: AudioManager): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.availableCommunicationDevices.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothScoAvailableOffCall || am.isWiredHeadsetOn
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun routeToPreferredHeadset(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val target = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (target != null && am.setCommunicationDevice(target)) {
                    isSpeakerOn = false
                    isBluetoothActive = target.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        target.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    return
                }
            }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoAvailableOffCall) {
                am.isSpeakerphoneOn = false
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
                isSpeakerOn = false
                isBluetoothActive = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Headset routing fallback: ${e.message}")
        }
    }

    /**
     * Switches cleanly between Speakerphone and Earpiece/Bluetooth without dual routing or echo.
     */
    fun setSpeakerphoneOn(on: Boolean) {
        val am = audioManager ?: return
        try {
            isSpeakerOn = on
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = am.availableCommunicationDevices
                val target = if (on) {
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else {
                    devices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    }
                }
                if (target != null) {
                    am.setCommunicationDevice(target)
                    isBluetoothActive = target.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        target.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    return
                }
            }
            if (on && isBluetoothActive) {
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                isBluetoothActive = false
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        } catch (e: Exception) {
            Log.e(TAG, "Failed setting speakerphone: ${e.message}")
        }
    }

    fun setMicrophoneMuted(muted: Boolean) {
        val am = audioManager ?: return
        try {
            isMicMuted = muted
            am.isMicrophoneMute = muted
        } catch (e: Exception) {
            Log.e(TAG, "Failed setting mic mute: ${e.message}")
        }
    }

    fun setBluetoothSco(on: Boolean) {
        val am = audioManager ?: return
        try {
            if (on) {
                routeToPreferredHeadset(am)
            } else {
                setSpeakerphoneOn(isSpeakerOn)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed toggling Bluetooth SCO: ${e.message}")
        }
    }

    /**
     * Subtle outgoing ringback tone (plays 1.4s on / 2.8s off on STREAM_VOICE_CALL).
     */
    fun startRingback() {
        stopRingback()
        ringbackJob = ringbackScope.launch {
            try {
                val gen = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 48)
                ringbackGenerator = gen
                while (isActive) {
                    gen.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1_400)
                    delay(4_000L)
                }
            } catch (_: Throwable) {
                // Ignore on headless/emulated audio environments
            }
        }
    }

    fun stopRingback() {
        ringbackJob?.cancel()
        ringbackJob = null
        try {
            ringbackGenerator?.stopTone()
            ringbackGenerator?.release()
        } catch (_: Exception) {}
        ringbackGenerator = null
    }

    fun adaptToNetworkConditions(packetLossPct: Float, rttMs: Int) {
        currentTier = when {
            packetLossPct > 5.0f || rttMs > 350 -> NetworkQualityTier.CONSTRAINED
            packetLossPct > 1.5f || rttMs > 180 -> NetworkQualityTier.MODERATE
            else -> NetworkQualityTier.EXCELLENT
        }
    }

    fun generateOpusSdpFmtp(
        bitrateBps: Int = currentTier.audioBitrateBps,
        enableFec: Boolean = true,
        enableDtx: Boolean = true
    ): String {
        val fecVal = if (enableFec) 1 else 0
        val dtxVal = if (enableDtx) 1 else 0
        return "minptime=10;useinbandfec=$fecVal;usedtx=$dtxVal;stereo=0;sprop-stereo=0;cbr=0;maxaveragebitrate=$bitrateBps"
    }

    fun optimizeSdp(sdp: String, qualityMode: CallQualityMode = CallQualityMode.AUTO): String {
        return CallSdpOptimizer.optimizeOpusSdp(
            CallSdpOptimizer.preferVideoCodecs(sdp),
            qualityMode.maxOpusBitrateBps
        )
    }

    private fun attachHardwareAudioEffects(audioSessionId: Int) {
        if (audioSessionId <= 0) return
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                gainControl = AutomaticGainControl.create(audioSessionId)?.apply { enabled = true }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error attaching hardware audio effects: ${e.message}")
        }
    }

    fun getDiagnostics(): CallDiagnostics {
        val elapsedSeconds = if (callStartTimestamp > 0L) {
            ((System.currentTimeMillis() - callStartTimestamp) / 1000).toInt()
        } else 0
        val currentBitrate = currentTier.audioBitrateBps
        val totalBytes = (currentBitrate / 8L) * elapsedSeconds
        return CallDiagnostics(
            callDurationSeconds = elapsedSeconds,
            currentAudioBitrateBps = currentBitrate,
            networkQualityTier = currentTier.label,
            sampleRateHz = 48_000,
            channels = 1,
            frameDurationMs = 20,
            isEchoCancellationActive = echoCanceler?.enabled ?: false,
            isNoiseSuppressionActive = noiseSuppressor?.enabled ?: false,
            isGainControlActive = gainControl?.enabled ?: false,
            isSpeakerphoneActive = isSpeakerOn,
            isBluetoothScoActive = isBluetoothActive,
            isMicrophoneMuted = isMicMuted,
            estimatedJitterMs = if (currentTier == NetworkQualityTier.CONSTRAINED) 28 else 10,
            estimatedPacketLossPct = if (currentTier == NetworkQualityTier.CONSTRAINED) 4.2f else 0.1f,
            totalDataSentBytes = totalBytes,
            totalDataReceivedBytes = totalBytes
        )
    }

    fun endCallSession() {
        stopRingback()
        if (!isCallSessionActive) return

        try {
            echoCanceler?.release()
            echoCanceler = null
            noiseSuppressor?.release()
            noiseSuppressor = null
            gainControl?.release()
            gainControl = null

            audioManager?.let { am ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try { am.clearCommunicationDevice() } catch (_: Exception) {}
                } else {
                    @Suppress("DEPRECATION")
                    if (isBluetoothActive) {
                        am.stopBluetoothSco()
                        am.isBluetoothScoOn = false
                    }
                }
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = previousSpeakerphone
                am.mode = previousAudioMode
                am.isMicrophoneMute = false

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    focusRequest?.let { am.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(null)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error closing call session: ${e.message}")
        } finally {
            isCallSessionActive = false
            isBluetoothActive = false
            isMicMuted = false
            callStartTimestamp = 0L
            audioManager = null
            focusRequest = null
        }
    }
}
