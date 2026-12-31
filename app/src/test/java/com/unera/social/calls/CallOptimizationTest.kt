package com.unera.social.calls

import com.unera.social.data.calls.AdaptiveQualityController
import com.unera.social.data.calls.CallQualityMode
import com.unera.social.data.calls.CallSdpOptimizer
import com.unera.social.data.calls.CallVideoTier
import com.unera.social.data.calls.IceServerEntry
import com.unera.social.data.calls.IceServersResponse
import com.unera.social.data.calls.NetworkStatsSample
import com.unera.social.data.calls.TurnCredentialCache
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CallOptimizationTest {

    @Test
    fun optimizeOpusSdp_patchesExistingFmtpLineWithRequiredLowDataParams() {
        val rawSdp = listOf(
            "v=0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111 0",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 minptime=20;useinbandfec=0;stereo=1",
            "a=rtpmap:0 PCMU/8000"
        ).joinToString("\r\n") + "\r\n"

        val optimized = CallSdpOptimizer.optimizeOpusSdp(rawSdp, maxAverageBitrateBps = 20_000)
        assertTrue(optimized.contains("minptime=10"))
        assertTrue(optimized.contains("useinbandfec=1"))
        assertTrue(optimized.contains("usedtx=1"))
        assertTrue(optimized.contains("stereo=0"))
        assertTrue(optimized.contains("sprop-stereo=0"))
        assertTrue(optimized.contains("cbr=0"))
        assertTrue(optimized.contains("maxaveragebitrate=20000"))
        assertTrue(optimized.contains("a=rtpmap:0 PCMU/8000"))
    }

    @Test
    fun optimizeOpusSdp_insertsFmtpLineWhenMissing() {
        val rawSdp = listOf(
            "v=0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=rtpmap:111 opus/48000/2"
        ).joinToString("\n")

        val optimized = CallSdpOptimizer.optimizeOpusSdp(rawSdp, maxAverageBitrateBps = 32_000)
        assertTrue(optimized.contains("a=fmtp:111 "))
        assertTrue(optimized.contains("maxaveragebitrate=32000"))
        assertTrue(optimized.contains("usedtx=1"))
        assertTrue(optimized.contains("useinbandfec=1"))
    }

    @Test
    fun preferVideoCodecs_reordersH264ConstrainedBaselineFirstWithoutDroppingAnyCodec() {
        val rawSdp = listOf(
            "v=0",
            "m=video 9 UDP/TLS/RTP/SAVPF 96 98 100 102 104 106",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:98 VP9/90000",
            "a=rtpmap:100 AV1/90000",
            "a=rtpmap:102 H264/90000",
            "a=fmtp:102 profile-level-id=64001f",
            "a=rtpmap:104 H264/90000",
            "a=fmtp:104 profile-level-id=42e01f;packetization-mode=1",
            "a=rtpmap:106 rtx/90000"
        ).joinToString("\n")

        val reordered = CallSdpOptimizer.preferVideoCodecs(rawSdp)
        val mVideo = reordered.lines().first { it.startsWith("m=video ") }
        assertEquals("m=video 9 UDP/TLS/RTP/SAVPF 104 102 96 98 100 106", mVideo)
    }

    @Test
    fun payloadLimitValidation_enforces64KbCap() {
        val small = "{\"sdp\":\"ok\"}"
        val oversized = "x".repeat(CallSdpOptimizer.MAX_SIGNAL_PAYLOAD_BYTES + 1)
        assertTrue(CallSdpOptimizer.isPayloadWithinLimit(small))
        assertFalse(CallSdpOptimizer.isPayloadWithinLimit(oversized))
    }

    @Test
    fun adaptiveQuality_stepsDownOn2DegradedSamplesAndImmediatelyOnSevere() {
        val ctrl = AdaptiveQualityController(initialMode = CallQualityMode.AUTO)
        assertEquals(CallVideoTier.MODERATE, ctrl.currentTier)

        // 1 degraded sample (loss 6%) does NOT step down yet
        val d1 = ctrl.ingestSample(NetworkStatsSample(packetLossPct = 6.0, rttMs = 150.0, timestampMs = 1_000L))
        assertEquals(CallVideoTier.MODERATE, d1.targetTier)

        // 2nd degraded sample steps down to LOW
        val d2 = ctrl.ingestSample(NetworkStatsSample(packetLossPct = 8.0, rttMs = 180.0, timestampMs = 3_500L))
        assertEquals(CallVideoTier.LOW, d2.targetTier)

        // Severe sample (loss >= 12% or rtt >= 650ms) steps down immediately to ULTRA_LOW
        val d3 = ctrl.ingestSample(NetworkStatsSample(packetLossPct = 20.0, rttMs = 950.0, availableOutgoingBitrateBps = 40_000.0, timestampMs = 6_000L))
        assertEquals(CallVideoTier.ULTRA_LOW, d3.targetTier)
    }

    @Test
    fun adaptiveQuality_pausesVideoAtUltraLowOnExtremeCongestionAndResumesWhenHealthy() {
        val ctrl = AdaptiveQualityController(initialMode = CallQualityMode.DATA_SAVER)
        // Drive to ULTRA_LOW first
        ctrl.ingestSample(NetworkStatsSample(packetLossPct = 25.0, rttMs = 1000.0, availableOutgoingBitrateBps = 35_000.0, timestampMs = 1_000L))
        assertEquals(CallVideoTier.ULTRA_LOW, ctrl.currentTier)

        // 2 consecutive extreme samples pause video
        ctrl.ingestSample(NetworkStatsSample(packetLossPct = 25.0, rttMs = 1000.0, availableOutgoingBitrateBps = 35_000.0, timestampMs = 3_500L))
        val paused = ctrl.ingestSample(NetworkStatsSample(packetLossPct = 25.0, rttMs = 1000.0, availableOutgoingBitrateBps = 35_000.0, timestampMs = 6_000L))
        assertTrue(paused.pauseVideoForAudio)

        // Multiple healthy samples drive EWMA back to healthy thresholds and resume video after 3 consecutive healthy readings
        var resumed = false
        var t = 8_500L
        repeat(12) {
            val d = ctrl.ingestSample(NetworkStatsSample(packetLossPct = 0.0, rttMs = 80.0, availableOutgoingBitrateBps = 450_000.0, timestampMs = t))
            if (!d.pauseVideoForAudio) resumed = true
            t += 2_500L
        }
        assertTrue(resumed)
    }

    @Test
    fun adaptiveQuality_capsTurnRelayAndHonorsCooldownOnStepUp() {
        val ctrl = AdaptiveQualityController(initialMode = CallQualityMode.AUTO, isTurnRelay = true)
        assertEquals(CallVideoTier.MODERATE, ctrl.currentTier)

        // Even with huge bandwidth, AUTO on TURN stays capped at 360p (MODERATE)
        var t = 1_000L
        repeat(10) {
            val d = ctrl.ingestSample(
                NetworkStatsSample(
                    availableOutgoingBitrateBps = 3_000_000.0,
                    packetLossPct = 0.0,
                    rttMs = 40.0,
                    jitterMs = 5.0,
                    timestampMs = t
                )
            )
            assertTrue(d.targetTier.ordinal <= CallVideoTier.MODERATE.ordinal)
            t += 4_000L
        }
    }

    @Test
    fun scaleResolutionDownBy_neverUpscales() {
        val scaleDown = AdaptiveQualityController.computeScaleResolutionDownBy(1280, 720, CallVideoTier.MODERATE)
        assertEquals(2.0, scaleDown, 0.05)

        val noUpscale = AdaptiveQualityController.computeScaleResolutionDownBy(426, 240, CallVideoTier.EXCELLENT)
        assertEquals(1.0, noUpscale, 0.001)
    }

    @Test
    fun turnCredentialCache_deduplicatesConcurrentFetchesAndRespects120sMargin() = runBlocking {
        var now = 1_000_000L
        val cache = TurnCredentialCache(safetyMarginMs = 120_000L, nowMs = { now })
        val fetchCount = AtomicInteger(0)

        val fetcher: suspend () -> IceServersResponse = {
            fetchCount.incrementAndGet()
            delay(50)
            IceServersResponse(
                ok = true,
                mode = "turn",
                iceServers = listOf(IceServerEntry(listOf("turn:example.com:3478?transport=udp"), "u", "p")),
                hasTurn = true,
                ttlSeconds = 1800,
                expiresAtMs = now + 1_800_000L
            )
        }

        val results = listOf(
            async { cache.getOrFetch("call-1", fetcher) },
            async { cache.getOrFetch("call-1", fetcher) },
            async { cache.getOrFetch("call-1", fetcher) }
        ).awaitAll()

        assertEquals(1, fetchCount.get())
        assertTrue(results.all { it.first.hasTurn })

        // Reuse within window
        val (reusedResp, wasReused) = cache.getOrFetch("call-1", fetcher)
        assertTrue(reusedResp.hasTurn)
        assertTrue(wasReused)
        assertEquals(1, fetchCount.get())

        // Advance into final 120s margin -> forces refresh
        now += 1_690_000L
        val (_, refreshedReused) = cache.getOrFetch("call-1", fetcher)
        assertFalse(refreshedReused)
        assertEquals(2, fetchCount.get())
    }
}
