package com.unera.social.data.calls

import android.content.Context
import kotlin.math.max

/**
 * User-selectable call quality modes matching the Feathered web & native specification.
 */
enum class CallQualityMode(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
    val maxDirectTier: CallVideoTier,
    val maxTurnTier: CallVideoTier,
    val maxOpusBitrateBps: Int,
    val captureWidth: Int,
    val captureHeight: Int,
    val captureFps: Int
) {
    AUTO(
        id = "auto",
        label = "Auto",
        shortLabel = "Auto",
        description = "Adapts up to 720p (360p on relay)",
        maxDirectTier = CallVideoTier.EXCELLENT,
        maxTurnTier = CallVideoTier.MODERATE,
        maxOpusBitrateBps = 32_000,
        captureWidth = 1280,
        captureHeight = 720,
        captureFps = 30
    ),
    DATA_SAVER(
        id = "data_saver",
        label = "Data Saver",
        shortLabel = "Saver",
        description = "Lowest mobile data (240p / 15fps)",
        maxDirectTier = CallVideoTier.LOW,
        maxTurnTier = CallVideoTier.LOW,
        maxOpusBitrateBps = 20_000,
        captureWidth = 426,
        captureHeight = 240,
        captureFps = 15
    ),
    BALANCED(
        id = "balanced",
        label = "Balanced",
        shortLabel = "Balanced",
        description = "Smooth 480p (360p on relay)",
        maxDirectTier = CallVideoTier.GOOD,
        maxTurnTier = CallVideoTier.MODERATE,
        maxOpusBitrateBps = 32_000,
        captureWidth = 854,
        captureHeight = 480,
        captureFps = 24
    ),
    HIGH(
        id = "high",
        label = "High",
        shortLabel = "HD",
        description = "Best Wi-Fi 720p (480p on relay)",
        maxDirectTier = CallVideoTier.EXCELLENT,
        maxTurnTier = CallVideoTier.GOOD,
        maxOpusBitrateBps = 48_000,
        captureWidth = 1280,
        captureHeight = 720,
        captureFps = 30
    );

    fun maxTier(isTurnRelay: Boolean): CallVideoTier =
        if (isTurnRelay) maxTurnTier else maxDirectTier

    companion object {
        fun fromId(id: String?): CallQualityMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

/**
 * Adaptive video encoding tiers ordered from lowest to highest bandwidth.
 */
enum class CallVideoTier(
    val id: String,
    val targetWidth: Int,
    val targetHeight: Int,
    val maxFps: Int,
    val maxVideoBitrateBps: Int,
    val videoPriorityLabel: String
) {
    ULTRA_LOW("ultra_low", 256, 144, 12, 90_000, "low"),
    LOW("low", 426, 240, 15, 180_000, "low"),
    MODERATE("moderate", 640, 360, 20, 380_000, "medium"),
    GOOD("good", 854, 480, 24, 650_000, "medium"),
    EXCELLENT("excellent", 1280, 720, 30, 1_400_000, "medium");

    fun stepDown(): CallVideoTier {
        val idx = ordinal
        return if (idx > 0) entries[idx - 1] else this
    }

    fun stepUp(maxAllowed: CallVideoTier): CallVideoTier {
        val idx = ordinal
        val maxIdx = maxAllowed.ordinal
        return if (idx < maxIdx) entries[idx + 1] else maxAllowed
    }
}

data class NetworkStatsSample(
    val availableOutgoingBitrateBps: Double? = null,
    val packetLossPct: Double = 0.0,
    val rttMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val droppedFramesDelta: Long = 0L,
    val qualityLimitationReason: String = "none", // "none" | "bandwidth" | "cpu"
    val timestampMs: Long = System.currentTimeMillis()
)

data class QualityDecision(
    val targetTier: CallVideoTier,
    val pauseVideoForAudio: Boolean,
    val changed: Boolean,
    val smoothedBitrateBps: Double,
    val smoothedLossPct: Double,
    val smoothedRttMs: Double,
    val smoothedJitterMs: Double
)

/**
 * Pure EWMA + hysteresis adaptive video controller matching the exact Feathered native spec:
 * - EWMA smoothing with alpha = 0.4
 * - Step down after 2 degraded samples (or immediately on severe: loss >= 12%, rtt >= 650ms, jitter >= 80ms, < 110 kbps)
 * - Step up only after 4 healthy samples and >= 12s cooldown since last change
 * - Audio-priority video pause at ultra_low after 2 extreme samples (loss >= 18%, rtt >= 900ms, < 55 kbps)
 * - Auto-resume after 3 healthy samples (loss < 5%, rtt < 380ms, >= 140 kbps)
 */
class AdaptiveQualityController(
    initialMode: CallQualityMode = CallQualityMode.AUTO,
    isSlowCellularOrDataSaver: Boolean = false,
    private var isTurnRelay: Boolean = false
) {
    companion object {
        const val EWMA_ALPHA = 0.4
        const val STEP_DOWN_CONSECUTIVE = 2
        const val STEP_UP_CONSECUTIVE = 4
        const val STEP_UP_COOLDOWN_MS = 12_000L
        const val PAUSE_EXTREME_CONSECUTIVE = 2
        const val RESUME_HEALTHY_CONSECUTIVE = 3

        /**
         * Computes WebRTC `scaleResolutionDownBy` from the real captured dimensions so
         * the encoder never upscales (always >= 1.0).
         */
        fun computeScaleResolutionDownBy(
            capturedWidth: Int,
            capturedHeight: Int,
            targetTier: CallVideoTier
        ): Double {
            if (capturedWidth <= 0 || capturedHeight <= 0) return 1.0
            val capturedShort = minOf(capturedWidth, capturedHeight).toDouble()
            val capturedLong = maxOf(capturedWidth, capturedHeight).toDouble()
            val targetShort = minOf(targetTier.targetWidth, targetTier.targetHeight).toDouble()
            val targetLong = maxOf(targetTier.targetWidth, targetTier.targetHeight).toDouble()
            val scale = max(capturedShort / targetShort, capturedLong / targetLong)
            return scale.coerceAtLeast(1.0)
        }
    }

    var mode: CallQualityMode = initialMode
        private set

    var currentTier: CallVideoTier = initialTierFor(initialMode, isSlowCellularOrDataSaver, isTurnRelay)
        private set

    var isVideoPausedForAudio: Boolean = false
        private set

    private var hasInitializedEwma = false
    private var ewmaBitrateBps: Double = 0.0
    private var ewmaLossPct: Double = 0.0
    private var ewmaRttMs: Double = 0.0
    private var ewmaJitterMs: Double = 0.0

    private var degradedCount = 0
    private var healthyCount = 0
    private var extremeCount = 0
    private var resumeHealthyCount = 0
    private var lastTierChangeMs = 0L

    private fun initialTierFor(
        mode: CallQualityMode,
        isSlowCellularOrDataSaver: Boolean,
        turnRelay: Boolean
    ): CallVideoTier {
        val base = if (mode == CallQualityMode.DATA_SAVER || isSlowCellularOrDataSaver) {
            CallVideoTier.LOW
        } else {
            CallVideoTier.MODERATE
        }
        val cap = mode.maxTier(turnRelay)
        return if (base.ordinal <= cap.ordinal) base else cap
    }

    fun updateMode(newMode: CallQualityMode, nowMs: Long = System.currentTimeMillis()): QualityDecision {
        mode = newMode
        val cap = mode.maxTier(isTurnRelay)
        val prevTier = currentTier
        if (currentTier.ordinal > cap.ordinal) {
            currentTier = cap
            lastTierChangeMs = nowMs
        } else if (newMode == CallQualityMode.HIGH && !isTurnRelay && currentTier.ordinal < CallVideoTier.GOOD.ordinal) {
            // Let stats naturally step up without risking congestion spikes, just cap cleanly
        }
        return QualityDecision(
            targetTier = currentTier,
            pauseVideoForAudio = isVideoPausedForAudio,
            changed = currentTier != prevTier,
            smoothedBitrateBps = ewmaBitrateBps,
            smoothedLossPct = ewmaLossPct,
            smoothedRttMs = ewmaRttMs,
            smoothedJitterMs = ewmaJitterMs
        )
    }

    fun updateRelayState(turnRelay: Boolean, nowMs: Long = System.currentTimeMillis()): QualityDecision {
        isTurnRelay = turnRelay
        val cap = mode.maxTier(turnRelay)
        val prevTier = currentTier
        if (currentTier.ordinal > cap.ordinal) {
            currentTier = cap
            lastTierChangeMs = nowMs
        }
        return QualityDecision(
            targetTier = currentTier,
            pauseVideoForAudio = isVideoPausedForAudio,
            changed = currentTier != prevTier,
            smoothedBitrateBps = ewmaBitrateBps,
            smoothedLossPct = ewmaLossPct,
            smoothedRttMs = ewmaRttMs,
            smoothedJitterMs = ewmaJitterMs
        )
    }

    fun ingestSample(sample: NetworkStatsSample): QualityDecision {
        val rawBitrate = sample.availableOutgoingBitrateBps
        if (!hasInitializedEwma) {
            hasInitializedEwma = true
            ewmaBitrateBps = rawBitrate ?: currentTier.maxVideoBitrateBps.toDouble()
            ewmaLossPct = sample.packetLossPct
            ewmaRttMs = sample.rttMs
            ewmaJitterMs = sample.jitterMs
        } else {
            if (rawBitrate != null && rawBitrate > 0.0) {
                ewmaBitrateBps = EWMA_ALPHA * rawBitrate + (1.0 - EWMA_ALPHA) * ewmaBitrateBps
            }
            ewmaLossPct = EWMA_ALPHA * sample.packetLossPct + (1.0 - EWMA_ALPHA) * ewmaLossPct
            ewmaRttMs = EWMA_ALPHA * sample.rttMs + (1.0 - EWMA_ALPHA) * ewmaRttMs
            ewmaJitterMs = EWMA_ALPHA * sample.jitterMs + (1.0 - EWMA_ALPHA) * ewmaJitterMs
        }

        val hasBitrateReading = rawBitrate != null && rawBitrate > 0.0
        val prevTier = currentTier
        val prevPaused = isVideoPausedForAudio
        val maxAllowed = mode.maxTier(isTurnRelay)

        // Clamp immediately if cap lowered
        if (currentTier.ordinal > maxAllowed.ordinal) {
            currentTier = maxAllowed
            lastTierChangeMs = sample.timestampMs
        }

        val severe = ewmaLossPct >= 12.0 ||
            ewmaRttMs >= 650.0 ||
            ewmaJitterMs >= 80.0 ||
            (hasBitrateReading && ewmaBitrateBps < 110_000.0)

        val degraded = severe ||
            ewmaLossPct >= 5.0 ||
            ewmaRttMs >= 380.0 ||
            ewmaJitterMs >= 45.0 ||
            sample.droppedFramesDelta >= 12L ||
            sample.qualityLimitationReason.equals("bandwidth", ignoreCase = true) ||
            sample.qualityLimitationReason.equals("cpu", ignoreCase = true) ||
            (hasBitrateReading && ewmaBitrateBps < currentTier.maxVideoBitrateBps * 0.72)

        val extreme = ewmaLossPct >= 18.0 ||
            ewmaRttMs >= 900.0 ||
            (hasBitrateReading && ewmaBitrateBps < 55_000.0)

        val healthyForResume = ewmaLossPct < 5.0 &&
            ewmaRttMs < 380.0 &&
            (!hasBitrateReading || ewmaBitrateBps >= 140_000.0)

        val nextTier = currentTier.stepUp(maxAllowed)
        val healthyForStepUp = !degraded &&
            ewmaLossPct < 2.5 &&
            ewmaRttMs < 240.0 &&
            ewmaJitterMs < 30.0 &&
            sample.droppedFramesDelta < 5L &&
            (!hasBitrateReading || ewmaBitrateBps >= nextTier.maxVideoBitrateBps * 1.15)

        if (isVideoPausedForAudio) {
            if (healthyForResume) {
                resumeHealthyCount++
                if (resumeHealthyCount >= RESUME_HEALTHY_CONSECUTIVE) {
                    isVideoPausedForAudio = false
                    resumeHealthyCount = 0
                    extremeCount = 0
                    lastTierChangeMs = sample.timestampMs
                }
            } else {
                resumeHealthyCount = 0
            }
        } else {
            if (currentTier == CallVideoTier.ULTRA_LOW && extreme) {
                extremeCount++
                if (extremeCount >= PAUSE_EXTREME_CONSECUTIVE) {
                    isVideoPausedForAudio = true
                    extremeCount = 0
                    resumeHealthyCount = 0
                    lastTierChangeMs = sample.timestampMs
                }
            } else {
                extremeCount = 0
            }

            if (severe) {
                degradedCount = 0
                healthyCount = 0
                val stepped = currentTier.stepDown()
                if (stepped != currentTier) {
                    currentTier = stepped
                    lastTierChangeMs = sample.timestampMs
                }
            } else if (degraded) {
                degradedCount++
                healthyCount = 0
                if (degradedCount >= STEP_DOWN_CONSECUTIVE) {
                    degradedCount = 0
                    val stepped = currentTier.stepDown()
                    if (stepped != currentTier) {
                        currentTier = stepped
                        lastTierChangeMs = sample.timestampMs
                    }
                }
            } else if (healthyForStepUp && currentTier.ordinal < maxAllowed.ordinal) {
                degradedCount = 0
                healthyCount++
                val cooldownElapsed = (sample.timestampMs - lastTierChangeMs) >= STEP_UP_COOLDOWN_MS
                if (healthyCount >= STEP_UP_CONSECUTIVE && cooldownElapsed) {
                    healthyCount = 0
                    currentTier = currentTier.stepUp(maxAllowed)
                    lastTierChangeMs = sample.timestampMs
                }
            } else {
                degradedCount = 0
                healthyCount = 0
            }
        }

        return QualityDecision(
            targetTier = currentTier,
            pauseVideoForAudio = isVideoPausedForAudio,
            changed = currentTier != prevTier || isVideoPausedForAudio != prevPaused,
            smoothedBitrateBps = ewmaBitrateBps,
            smoothedLossPct = ewmaLossPct,
            smoothedRttMs = ewmaRttMs,
            smoothedJitterMs = ewmaJitterMs
        )
    }
}

/**
 * Local SharedPreferences persistence for the user's preferred call quality mode.
 */
object CallQualityPreferences {
    private const val PREFS_NAME = "feathered_call_prefs"
    private const val KEY_QUALITY_MODE = "call_quality_mode"

    fun getQualityMode(context: Context): CallQualityMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return CallQualityMode.fromId(prefs.getString(KEY_QUALITY_MODE, CallQualityMode.AUTO.id))
    }

    fun setQualityMode(context: Context, mode: CallQualityMode) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_QUALITY_MODE, mode.id).apply()
    }
}
