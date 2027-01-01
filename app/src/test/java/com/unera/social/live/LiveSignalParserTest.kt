package com.unera.social.live

import com.unera.social.data.live.LiveSignalParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSignalParserTest {

    @Test
    fun `resolveSdpPayload parses flat offer and lowercases type`() {
        val parsed = LiveSignalParser.resolveSdpPayload(
            rawType = "OFFER",
            flatSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\n",
            nestedType = null,
            nestedSdp = null,
            escalateTurn = false
        )
        assertNotNull(parsed)
        assertEquals("offer", parsed!!.type)
        assertEquals("v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\n", parsed.sdp)
        assertFalse(parsed.escalateTurn)
    }

    @Test
    fun `resolveSdpPayload parses wrapped nested sdp object with escalateTurn`() {
        val parsed = LiveSignalParser.resolveSdpPayload(
            rawType = null,
            flatSdp = null,
            nestedType = "Offer",
            nestedSdp = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n",
            escalateTurn = true
        )
        assertNotNull(parsed)
        assertEquals("offer", parsed!!.type)
        assertTrue(parsed.sdp.contains("m=video"))
        assertTrue(parsed.escalateTurn)
    }

    @Test
    fun `resolveSdpPayload returns null when sdp is blank`() {
        val parsed = LiveSignalParser.resolveSdpPayload(
            rawType = "offer",
            flatSdp = "   ",
            nestedType = null,
            nestedSdp = null,
            escalateTurn = false
        )
        assertNull(parsed)
    }

    @Test
    fun `shouldUseTurnForJoinReason matches turn_retry case-insensitively`() {
        assertFalse(LiveSignalParser.shouldUseTurnForJoinReason("initial"))
        assertFalse(LiveSignalParser.shouldUseTurnForJoinReason("retry"))
        assertFalse(LiveSignalParser.shouldUseTurnForJoinReason(null))
        assertTrue(LiveSignalParser.shouldUseTurnForJoinReason("turn_retry"))
        assertTrue(LiveSignalParser.shouldUseTurnForJoinReason("  TURN_RETRY "))
    }

    @Test
    fun `buildLiveTurnCallId matches backend live format`() {
        assertEquals(
            "live-live_abc123-42",
            LiveSignalParser.buildLiveTurnCallId("live_abc123", 42L)
        )
    }

    @Test
    fun `advanceCommentCursor advances monotonically and ignores non-numeric ids`() {
        assertEquals(12L, LiveSignalParser.advanceCommentCursor(0L, "12"))
        assertEquals(12L, LiveSignalParser.advanceCommentCursor(12L, "5"))
        assertEquals(20L, LiveSignalParser.advanceCommentCursor(12L, "20"))
        assertEquals(20L, LiveSignalParser.advanceCommentCursor(20L, "local_temp"))
        assertEquals(20L, LiveSignalParser.advanceCommentCursor(20L, null))
    }
}
