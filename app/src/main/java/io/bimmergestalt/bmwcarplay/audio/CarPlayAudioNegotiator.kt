package io.bimmergestalt.bmwcarplay.audio

import io.bimmergestalt.bmwcarplay.airplay.BinaryPlist

/**
 * Pure-Kotlin AirPlay / Wireless CarPlay audio capability parser and RTSP `SETUP` negotiator.
 *
 * Inspects the receiver's encrypted `/info` `audioFormats` and `audioLatencies` arrays and selects
 * ONLY formats explicitly advertised by the head unit (never guessing an undeclared codec/rate).
 *
 * Verified against BMW X1 F48 `HU_ENTRYNAV2` (`AirTunes/280.33.8`), which advertises:
 * - `type=102`, `audioType="media"`, `audioOutputFormats=0x00C00000` (`1<<22 | 1<<23` = AAC-LC 44.1 kHz & 48 kHz stereo),
 *   `outputLatencyMicros=65000` (65 ms)
 * - `type=100`/`101`, `audioType="default"`/`"alert"`/`"telephony"`/`"speechRecognition"`, `audioOutputFormats=0x70000000`
 */
object CarPlayAudioNegotiator {

    const val STREAM_TYPE_MAIN_AUDIO = 100L
    const val STREAM_TYPE_ALT_AUDIO = 101L
    const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102L

    // Apple CarPlay / AirPlay AudioFormat bitmask values
    const val FORMAT_PCM_44K_STEREO = 1L shl 11      // 0x00000800
    const val FORMAT_PCM_48K_STEREO = 1L shl 15      // 0x00008000
    const val FORMAT_AAC_LC_44K_STEREO = 1L shl 22   // 0x00400000
    const val FORMAT_AAC_LC_48K_STEREO = 1L shl 23   // 0x00800000

    const val COMPRESSION_TYPE_PCM = 1L
    const val COMPRESSION_TYPE_AAC_LC = 4L

    const val SPF_PCM = 352
    const val SPF_AAC_LC = 1024

    const val DEFAULT_LATENCY_MS = 220
    const val MIN_WIRELESS_BUFFER_LATENCY_MS = 220
    const val MIN_LATENCY_MS = 20
    const val MAX_LATENCY_MS = 250

    enum class Codec(
        val label: String,
        val compressionType: Long,
        val samplesPerFrame: Int,
    ) {
        AAC_LC("AAC-LC", COMPRESSION_TYPE_AAC_LC, SPF_AAC_LC),
        PCM("PCM", COMPRESSION_TYPE_PCM, SPF_PCM),
    }

    data class DeclaredAudioFormat(
        val streamType: Long,
        val audioType: String,
        val outputFormatsMask: Long,
        val inputFormatsMask: Long,
    )

    data class DeclaredAudioLatency(
        val streamType: Long,
        val audioType: String,
        val outputLatencyMicros: Long?,
        val inputLatencyMicros: Long?,
    )

    data class AudioStreamCandidate(
        val streamType: Long,
        val audioType: String,
        val codec: Codec,
        val audioFormatBit: Long,
        val sampleRate: Int,
        val channels: Int,
        val samplesPerFrame: Int,
        val latencyMs: Int,
    ) {
        val summary: String
            get() = "type=$streamType/$audioType ${codec.label} ${sampleRate}Hz ${channels}ch " +
                "spf=$samplesPerFrame fmt=0x${audioFormatBit.toString(16)} latency=${latencyMs}ms"
    }

    data class AudioSetupResponse(
        val streamType: Long,
        val streamConnectionId: Long,
        val dataPort: Int,
        val controlPort: Int,
    )

    fun parseDeclaredFormats(infoRoot: Map<*, *>): List<DeclaredAudioFormat> {
        val rawList = infoRoot["audioFormats"] as? List<*> ?: return emptyList()
        return rawList.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val streamType = (map["type"] as? Number)?.toLong() ?: return@mapNotNull null
            val audioType = map["audioType"]?.toString()?.trim().orEmpty()
            val outMask = (map["audioOutputFormats"] as? Number)?.toLong() ?: 0L
            val inMask = (map["audioInputFormats"] as? Number)?.toLong() ?: 0L
            DeclaredAudioFormat(
                streamType = streamType,
                audioType = audioType,
                outputFormatsMask = outMask,
                inputFormatsMask = inMask,
            )
        }
    }

    fun parseDeclaredLatencies(infoRoot: Map<*, *>): List<DeclaredAudioLatency> {
        val rawList = infoRoot["audioLatencies"] as? List<*> ?: return emptyList()
        return rawList.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val streamType = (map["type"] as? Number)?.toLong() ?: return@mapNotNull null
            val audioType = map["audioType"]?.toString()?.trim().orEmpty()
            val outMicros = (map["outputLatencyMicros"] as? Number)?.toLong()
            val inMicros = (map["inputLatencyMicros"] as? Number)?.toLong()
            DeclaredAudioLatency(
                streamType = streamType,
                audioType = audioType,
                outputLatencyMicros = outMicros,
                inputLatencyMicros = inMicros,
            )
        }
    }

    /**
     * Selects ordered media output candidates supported by the head unit.
     *
     * Priority:
     * 1. `type=102` / `media` / AAC-LC 48 kHz stereo (native Android AudioFlinger rate, zero resampling; BMW HU_ENTRYNAV2 hit!)
     * 2. `type=102` / `media` / AAC-LC 44.1 kHz stereo
     * 3. `type=100` / `media` / PCM 48 kHz stereo
     * 4. `type=100` / `media` / PCM 44.1 kHz stereo
     * 5. `type=100` / `default` / PCM 48 kHz or 44.1 kHz stereo (last-resort fallback if a head unit lacks `media` PCM/AAC)
     */
    fun selectMediaCandidates(
        formats: List<DeclaredAudioFormat>,
        latencies: List<DeclaredAudioLatency>,
    ): List<AudioStreamCandidate> {
        if (formats.isEmpty()) return emptyList()

        data class Spec(
            val streamType: Long,
            val audioType: String,
            val codec: Codec,
            val formatBit: Long,
            val sampleRate: Int,
        )

        val prioritySpecs = listOf(
            Spec(STREAM_TYPE_MAIN_HIGH_AUDIO, "media", Codec.AAC_LC, FORMAT_AAC_LC_48K_STEREO, 48_000),
            Spec(STREAM_TYPE_MAIN_HIGH_AUDIO, "media", Codec.AAC_LC, FORMAT_AAC_LC_44K_STEREO, 44_100),
            Spec(STREAM_TYPE_MAIN_AUDIO, "media", Codec.PCM, FORMAT_PCM_48K_STEREO, 48_000),
            Spec(STREAM_TYPE_MAIN_AUDIO, "media", Codec.PCM, FORMAT_PCM_44K_STEREO, 44_100),
            Spec(STREAM_TYPE_MAIN_AUDIO, "default", Codec.PCM, FORMAT_PCM_48K_STEREO, 48_000),
            Spec(STREAM_TYPE_MAIN_AUDIO, "default", Codec.PCM, FORMAT_PCM_44K_STEREO, 44_100),
        )

        val candidates = ArrayList<AudioStreamCandidate>()
        for (spec in prioritySpecs) {
            val matched = formats.any { f ->
                f.streamType == spec.streamType &&
                    f.audioType.equals(spec.audioType, ignoreCase = true) &&
                    (f.outputFormatsMask and spec.formatBit) != 0L
            }
            if (matched) {
                val latencyMs = resolveLatencyMs(latencies, spec.streamType, spec.audioType)
                candidates.add(
                    AudioStreamCandidate(
                        streamType = spec.streamType,
                        audioType = spec.audioType,
                        codec = spec.codec,
                        audioFormatBit = spec.formatBit,
                        sampleRate = spec.sampleRate,
                        channels = 2,
                        samplesPerFrame = spec.codec.samplesPerFrame,
                        latencyMs = latencyMs,
                    ),
                )
            }
        }
        return candidates
    }

    fun resolveLatencyMs(
        latencies: List<DeclaredAudioLatency>,
        streamType: Long,
        audioType: String,
    ): Int {
        val exact = latencies.firstOrNull {
            it.streamType == streamType &&
                it.audioType.equals(audioType, ignoreCase = true) &&
                it.outputLatencyMicros != null &&
                it.outputLatencyMicros > 0L
        }?.outputLatencyMicros
        val byType = exact ?: latencies.firstOrNull {
            it.streamType == streamType &&
                it.outputLatencyMicros != null &&
                it.outputLatencyMicros > 0L
        }?.outputLatencyMicros
        if (byType == null) return DEFAULT_LATENCY_MS
        val ms = (byType / 1_000L).toInt()
        return maxOf(ms, MIN_WIRELESS_BUFFER_LATENCY_MS).coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS)
    }

    /**
     * Builds the RTSP `SETUP` binary plist body for the given CarPlay audio stream candidate.
     */
    fun buildSetupRequestBody(
        candidate: AudioStreamCandidate,
        streamConnectionId: Long,
        includeCodecFields: Boolean = false,
        localControlPort: Int = 0,
    ): ByteArray {
        val streamDict = linkedMapOf<String, Any?>(
            "type" to candidate.streamType,
            "streamConnectionID" to streamConnectionId,
            "audioFormat" to candidate.audioFormatBit,
            "audioType" to candidate.audioType,
            "audioLatencyMs" to candidate.latencyMs.toLong(),
            "input" to false,
            "supportsRTPPacketRedundancy" to false,
            "supportsHighAccuracyTimestamps" to false,
            "spf" to candidate.samplesPerFrame.toLong(),
        )
        if (localControlPort > 0) {
            streamDict["controlPort"] = localControlPort.toLong()
        }
        if (includeCodecFields) {
            streamDict["ct"] = candidate.codec.compressionType
            streamDict["sr"] = candidate.sampleRate.toLong()
        }
        return BinaryPlist.encode(linkedMapOf("streams" to listOf(streamDict)))
    }

    /**
     * Builds an RTSP `TEARDOWN` binary plist body that closes ONLY the specified audio stream
     * (e.g. `type=102` or `type=100`) while keeping the CarPlay screen stream (`type=110`) and
     * control session alive. Never emits an empty dictionary `{}` (which would terminate the
     * entire CarPlay session on AirTunes receivers).
     */
    fun buildTeardownRequestBody(
        streamType: Long,
        streamConnectionId: Long? = null,
    ): ByteArray {
        require(streamType > 0L) { "streamType must be positive: $streamType" }
        val streamDict = linkedMapOf<String, Any?>("type" to streamType)
        if (streamConnectionId != null && streamConnectionId > 0L) {
            streamDict["streamConnectionID"] = streamConnectionId
        }
        return BinaryPlist.encode(linkedMapOf("streams" to listOf(streamDict)))
    }

    /**
     * Parses the receiver's RTSP `SETUP` response bplist to extract UDP `dataPort` and `controlPort`.
     */
    fun parseSetupResponse(
        responseBody: ByteArray,
        expectedStreamType: Long,
        expectedConnectionId: Long,
    ): AudioSetupResponse? {
        val root = runCatching { BinaryPlist.parse(responseBody) as? Map<*, *> }.getOrNull() ?: return null
        val streams = root["streams"] as? List<*> ?: return null

        val matchedByConn = streams.firstOrNull { entry ->
            val m = entry as? Map<*, *> ?: return@firstOrNull false
            (m["streamConnectionID"] as? Number)?.toLong() == expectedConnectionId
        } as? Map<*, *>

        val stream = matchedByConn ?: streams.firstOrNull { entry ->
            val m = entry as? Map<*, *> ?: return@firstOrNull false
            (m["type"] as? Number)?.toLong() == expectedStreamType
        } as? Map<*, *> ?: return null

        val status = (stream["status"] as? Number)?.toLong()
        if (status != null && status != 0L) return null

        val dataPort = readUnsignedPort(stream["dataPort"])
        if (dataPort == 0) return null
        val controlPort = readUnsignedPort(stream["controlPort"])
        val actualType = (stream["type"] as? Number)?.toLong() ?: expectedStreamType
        val actualConnId = (stream["streamConnectionID"] as? Number)?.toLong() ?: expectedConnectionId

        return AudioSetupResponse(
            streamType = actualType,
            streamConnectionId = actualConnId,
            dataPort = dataPort,
            controlPort = controlPort,
        )
    }

    fun formatCapabilitiesSummary(formats: List<DeclaredAudioFormat>): String {
        if (formats.isEmpty()) return "nema audioFormats u /info"
        return formats.joinToString(" | ") { f ->
            val flags = ArrayList<String>()
            if ((f.outputFormatsMask and FORMAT_AAC_LC_48K_STEREO) != 0L) flags.add("AAC48")
            if ((f.outputFormatsMask and FORMAT_AAC_LC_44K_STEREO) != 0L) flags.add("AAC44")
            if ((f.outputFormatsMask and FORMAT_PCM_48K_STEREO) != 0L) flags.add("PCM48")
            if ((f.outputFormatsMask and FORMAT_PCM_44K_STEREO) != 0L) flags.add("PCM44")
            val flagText = if (flags.isEmpty()) "0x${f.outputFormatsMask.toString(16)}" else flags.joinToString(",")
            "t${f.streamType}/${f.audioType}=[$flagText]"
        }
    }

    /**
     * Decodes a non-empty RTSP `POST /feedback` `bplist00` response body from the head unit into
     * a compact one-line diagnostic summary (exposing live receiver audio `streams[]` telemetry
     * such as `sampleTime`, `sr`, `type`, or buffer/loss counters).
     */
    fun formatFeedbackSummary(body: ByteArray): String? {
        if (body.isEmpty()) return null
        val root = runCatching { BinaryPlist.parse(body) as? Map<*, *> }.getOrNull() ?: return null
        if (root.isEmpty()) return "{}"
        val parts = ArrayList<String>()
        val streams = root["streams"] as? List<*>
        if (streams != null) {
            val streamTexts = streams.mapNotNull { entry ->
                val m = entry as? Map<*, *> ?: return@mapNotNull null
                val kv = m.entries.joinToString(",") { (k, v) -> "$k=$v" }
                "{$kv}"
            }
            parts.add("streams=[${streamTexts.joinToString("; ")}]")
        }
        for ((k, v) in root) {
            if (k == "streams") continue
            parts.add("$k=$v")
        }
        return parts.joinToString(" | ")
    }

    private fun readUnsignedPort(raw: Any?): Int {
        val v = (raw as? Number)?.toLong() ?: return 0
        return if (v in 1L..65535L) v.toInt() else 0
    }
}
