package com.unera.social.data.calls

/**
 * Pure SDP optimization helpers for Feathered voice/video calls:
 * 1. Opus SDP tuning: minptime=10;useinbandfec=1;usedtx=1;stereo=0;sprop-stereo=0;cbr=0;maxaveragebitrate=<bps>
 * 2. Video codec ordering: H.264 Constrained Baseline (42e0*) -> other H.264 -> VP8 -> VP9 -> AV1 -> remaining
 *    (reorders ONLY; never removes any codec).
 * 3. Signal payload size validation (<= 64 KB).
 */
object CallSdpOptimizer {

    const val MAX_SIGNAL_PAYLOAD_BYTES = 64 * 1024 // 64 KB

    private val RTPMAP_REGEX = Regex("""^a=rtpmap:(\d+)\s+([^/\s]+)/.*$""", RegexOption.IGNORE_CASE)
    private val FMTP_REGEX = Regex("""^a=fmtp:(\d+)\s+(.*)$""", RegexOption.IGNORE_CASE)
    private val M_VIDEO_REGEX = Regex("""^(m=video\s+\S+\s+\S+\s+)(.+)$""", RegexOption.IGNORE_CASE)

    /**
     * Patches (or inserts) Opus `a=fmtp:<pt>` lines with low-data, speech-optimized parameters.
     */
    fun optimizeOpusSdp(
        sdp: String,
        maxAverageBitrateBps: Int = CallQualityMode.AUTO.maxOpusBitrateBps
    ): String {
        if (sdp.isBlank()) return sdp
        val lineEnding = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val hadTrailingEnding = sdp.endsWith("\n")
        val lines = sdp.split(Regex("\r?\n")).toMutableList()
        if (hadTrailingEnding && lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        val clampedBitrate = maxAverageBitrateBps.coerceIn(16_000, 64_000)

        // Find all Opus payload types
        val opusPts = linkedSetOf<String>()
        for (line in lines) {
            val match = RTPMAP_REGEX.matchEntire(line.trim()) ?: continue
            val pt = match.groupValues[1]
            val codec = match.groupValues[2]
            if (codec.equals("opus", ignoreCase = true)) {
                opusPts.add(pt)
            }
        }
        if (opusPts.isEmpty()) return sdp

        val requiredParams = linkedMapOf(
            "minptime" to "10",
            "useinbandfec" to "1",
            "usedtx" to "1",
            "stereo" to "0",
            "sprop-stereo" to "0",
            "cbr" to "0",
            "maxaveragebitrate" to clampedBitrate.toString()
        )

        val patchedPts = mutableSetOf<String>()
        for (i in lines.indices) {
            val match = FMTP_REGEX.matchEntire(lines[i].trim()) ?: continue
            val pt = match.groupValues[1]
            if (pt !in opusPts) continue

            val existingParams = linkedMapOf<String, String>()
            val rawParams = match.groupValues[2].split(";")
            for (entry in rawParams) {
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) continue
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val key = trimmed.substring(0, eq).trim().lowercase()
                    val value = trimmed.substring(eq + 1).trim()
                    existingParams[key] = value
                }
            }
            for ((k, v) in requiredParams) {
                existingParams[k] = v
            }
            val merged = existingParams.entries.joinToString(";") { "${it.key}=${it.value}" }
            lines[i] = "a=fmtp:$pt $merged"
            patchedPts.add(pt)
        }

        // Insert a=fmtp line right after a=rtpmap for any Opus PT lacking an fmtp line
        val missingPts = opusPts - patchedPts
        if (missingPts.isNotEmpty()) {
            val defaultFmtp = requiredParams.entries.joinToString(";") { "${it.key}=${it.value}" }
            var i = 0
            while (i < lines.size) {
                val match = RTPMAP_REGEX.matchEntire(lines[i].trim())
                if (match != null && match.groupValues[1] in missingPts) {
                    val pt = match.groupValues[1]
                    lines.add(i + 1, "a=fmtp:$pt $defaultFmtp")
                    i++
                }
                i++
            }
        }

        val joined = lines.joinToString(lineEnding)
        return if (hadTrailingEnding) joined + lineEnding else joined
    }

    /**
     * Reorders payload types on every `m=video` line to prefer:
     * 1. H.264 Constrained Baseline (`profile-level-id=42e0*`)
     * 2. Other H.264
     * 3. VP8
     * 4. VP9
     * 5. AV1
     * 6. All remaining codecs (including RTX/RED/ULPFEC) in their original relative order
     *
     * Never removes any codec.
     */
    fun preferVideoCodecs(sdp: String): String {
        if (sdp.isBlank()) return sdp
        val lineEnding = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val hadTrailingEnding = sdp.endsWith("\n")
        val lines = sdp.split(Regex("\r?\n")).toMutableList()
        if (hadTrailingEnding && lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        val codecByPt = mutableMapOf<String, String>()
        val fmtpByPt = mutableMapOf<String, String>()
        for (line in lines) {
            val trimmed = line.trim()
            RTPMAP_REGEX.matchEntire(trimmed)?.let { m ->
                codecByPt[m.groupValues[1]] = m.groupValues[2].lowercase()
            }
            FMTP_REGEX.matchEntire(trimmed)?.let { m ->
                fmtpByPt[m.groupValues[1]] = m.groupValues[2].lowercase()
            }
        }

        fun rankForPt(pt: String): Int {
            val codec = codecByPt[pt] ?: return 99
            return when (codec) {
                "h264" -> {
                    val fmtp = fmtpByPt[pt].orEmpty()
                    if (fmtp.contains("profile-level-id=42e0")) 0 else 1
                }
                "vp8" -> 2
                "vp9" -> 3
                "av1", "av1x" -> 4
                else -> 5
            }
        }

        var insideVideoSection = false
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("m=")) {
                insideVideoSection = trimmed.startsWith("m=video ", ignoreCase = true)
            }
            if (!insideVideoSection) continue

            val match = M_VIDEO_REGEX.matchEntire(trimmed) ?: continue
            val prefix = match.groupValues[1]
            val pts = match.groupValues[2].trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (pts.size <= 1) continue

            // Stable sort preserves original order within the same priority bucket
            val reordered = pts.withIndex()
                .sortedWith(compareBy({ rankForPt(it.value) }, { it.index }))
                .map { it.value }

            lines[i] = "$prefix${reordered.joinToString(" ")}"
            insideVideoSection = false
        }

        val joined = lines.joinToString(lineEnding)
        return if (hadTrailingEnding) joined + lineEnding else joined
    }

    /**
     * Checks whether a serialized signaling payload fits within the backend's 64 KB limit.
     */
    fun isPayloadWithinLimit(serializedJson: String): Boolean {
        return serializedJson.toByteArray(Charsets.UTF_8).size <= MAX_SIGNAL_PAYLOAD_BYTES
    }
}
