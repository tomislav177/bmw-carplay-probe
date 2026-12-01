package io.bimmergestalt.bmwcarplay.audio

import io.bimmergestalt.bmwcarplay.airplay.BinaryPlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CarPlayAudioNegotiatorTest {

    @Test
    fun selectsAacLc48kFirstOnExactBmwHuEntryNav2Info() {
        // Exact audioFormats & audioLatencies captured from BMW X1 F48 HU_ENTRYNAV2 (AirTunes/280.33.8)
        val bmwInfo = mapOf(
            "audioFormats" to listOf(
                mapOf("type" to 100L, "audioType" to "default", "audioOutputFormats" to 1879048192L, "audioInputFormats" to 1879048192L),
                mapOf("type" to 101L, "audioType" to "default", "audioOutputFormats" to 1879048192L),
                mapOf("type" to 102L, "audioType" to "media", "audioOutputFormats" to 12582912L),
                mapOf("type" to 100L, "audioType" to "telephony", "audioOutputFormats" to 1879048192L, "audioInputFormats" to 1879048192L),
                mapOf("type" to 100L, "audioType" to "speechRecognition", "audioOutputFormats" to 1879048192L, "audioInputFormats" to 1879048192L),
                mapOf("type" to 100L, "audioType" to "alert", "audioOutputFormats" to 1879048192L),
            ),
            "audioLatencies" to listOf(
                mapOf("type" to 100L, "audioType" to "default", "outputLatencyMicros" to 65000L),
                mapOf("type" to 101L, "audioType" to "default", "outputLatencyMicros" to 65000L),
                mapOf("type" to 102L, "audioType" to "media", "outputLatencyMicros" to 65000L),
            ),
        )

        val formats = CarPlayAudioNegotiator.parseDeclaredFormats(bmwInfo)
        val latencies = CarPlayAudioNegotiator.parseDeclaredLatencies(bmwInfo)
        val candidates = CarPlayAudioNegotiator.selectMediaCandidates(formats, latencies)

        assertEquals(2, candidates.size)

        val first = candidates[0]
        assertEquals(102L, first.streamType)
        assertEquals("media", first.audioType)
        assertEquals(CarPlayAudioNegotiator.Codec.AAC_LC, first.codec)
        assertEquals(CarPlayAudioNegotiator.FORMAT_AAC_LC_48K_STEREO, first.audioFormatBit)
        assertEquals(48_000, first.sampleRate)
        assertEquals(2, first.channels)
        assertEquals(1024, first.samplesPerFrame)
        assertEquals(CarPlayAudioNegotiator.MIN_WIRELESS_BUFFER_LATENCY_MS, first.latencyMs)

        val second = candidates[1]
        assertEquals(102L, second.streamType)
        assertEquals(CarPlayAudioNegotiator.FORMAT_AAC_LC_44K_STEREO, second.audioFormatBit)
        assertEquals(44_100, second.sampleRate)
        assertEquals(CarPlayAudioNegotiator.MIN_WIRELESS_BUFFER_LATENCY_MS, second.latencyMs)
    }

    @Test
    fun selectsPcm48kOnPcmOnlyHeadUnit() {
        val info = mapOf(
            "audioFormats" to listOf(
                mapOf("type" to 100L, "audioType" to "media", "audioOutputFormats" to CarPlayAudioNegotiator.FORMAT_PCM_48K_STEREO),
            ),
        )
        val candidates = CarPlayAudioNegotiator.selectMediaCandidates(
            CarPlayAudioNegotiator.parseDeclaredFormats(info),
            emptyList(),
        )
        assertEquals(1, candidates.size)
        assertEquals(100L, candidates[0].streamType)
        assertEquals(CarPlayAudioNegotiator.Codec.PCM, candidates[0].codec)
        assertEquals(48_000, candidates[0].sampleRate)
        assertEquals(352, candidates[0].samplesPerFrame)
        assertEquals(CarPlayAudioNegotiator.DEFAULT_LATENCY_MS, candidates[0].latencyMs)
    }

    @Test
    fun buildsSetupRequestBplistWithOptionalCodecFields() {
        val candidate = CarPlayAudioNegotiator.AudioStreamCandidate(
            streamType = 102L,
            audioType = "media",
            codec = CarPlayAudioNegotiator.Codec.AAC_LC,
            audioFormatBit = CarPlayAudioNegotiator.FORMAT_AAC_LC_48K_STEREO,
            sampleRate = 48_000,
            channels = 2,
            samplesPerFrame = 1024,
            latencyMs = 65,
        )

        val baseBytes = CarPlayAudioNegotiator.buildSetupRequestBody(candidate, 987654321L, includeCodecFields = false)
        val baseMap = BinaryPlist.parse(baseBytes) as Map<*, *>
        val baseStream = (baseMap["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(102L, baseStream["type"])
        assertEquals(987654321L, baseStream["streamConnectionID"])
        assertEquals(1L shl 23, baseStream["audioFormat"])
        assertEquals("media", baseStream["audioType"])
        assertEquals(65L, baseStream["audioLatencyMs"])
        assertEquals(1024L, baseStream["spf"])
        assertEquals(false, baseStream["input"])
        assertNull(baseStream["ct"])
        assertNull(baseStream["sr"])

        val retryBytes = CarPlayAudioNegotiator.buildSetupRequestBody(candidate, 987654321L, includeCodecFields = true)
        val retryMap = BinaryPlist.parse(retryBytes) as Map<*, *>
        val retryStream = (retryMap["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(4L, retryStream["ct"])
        assertEquals(48_000L, retryStream["sr"])
    }

    @Test
    fun parsesAudioSetupResponseAndRejectsErrorStatus() {
        val okBody = BinaryPlist.encode(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "type" to 102L,
                        "dataPort" to 6010L,
                        "controlPort" to 6011L,
                        "streamConnectionID" to 4242L,
                    ),
                ),
            ),
        )
        val parsed = CarPlayAudioNegotiator.parseSetupResponse(okBody, 102L, 4242L)
        assertNotNull(parsed)
        assertEquals(102L, parsed!!.streamType)
        assertEquals(6010, parsed.dataPort)
        assertEquals(6011, parsed.controlPort)

        val errBody = BinaryPlist.encode(
            mapOf(
                "streams" to listOf(
                    mapOf("type" to 102L, "dataPort" to 6010L, "status" to -6705L),
                ),
            ),
        )
        assertNull(CarPlayAudioNegotiator.parseSetupResponse(errBody, 102L, 4242L))
    }

    @Test
    fun buildsAudioOnlyTeardownBplistWithOptionalConnectionId() {
        val baseBytes = CarPlayAudioNegotiator.buildTeardownRequestBody(
            streamType = CarPlayAudioNegotiator.STREAM_TYPE_MAIN_HIGH_AUDIO,
            streamConnectionId = null,
        )
        val baseMap = BinaryPlist.parse(baseBytes) as Map<*, *>
        val baseStreams = baseMap["streams"] as List<*>
        assertEquals(1, baseStreams.size)
        val baseEntry = baseStreams[0] as Map<*, *>
        assertEquals(102L, baseEntry["type"])
        assertNull(baseEntry["streamConnectionID"])

        val withConnBytes = CarPlayAudioNegotiator.buildTeardownRequestBody(
            streamType = CarPlayAudioNegotiator.STREAM_TYPE_MAIN_HIGH_AUDIO,
            streamConnectionId = 123456789L,
        )
        val withConnMap = BinaryPlist.parse(withConnBytes) as Map<*, *>
        val withConnEntry = (withConnMap["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(102L, withConnEntry["type"])
        assertEquals(123456789L, withConnEntry["streamConnectionID"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveStreamTypeInTeardown() {
        CarPlayAudioNegotiator.buildTeardownRequestBody(streamType = 0L)
    }

    @Test
    fun includesLocalControlPortInSetupWhenProvidedAndFormatsFeedbackBplist() {
        assertEquals(220, CarPlayAudioNegotiator.MIN_WIRELESS_BUFFER_LATENCY_MS)
        val candidate = CarPlayAudioNegotiator.AudioStreamCandidate(
            streamType = 102L,
            audioType = "media",
            codec = CarPlayAudioNegotiator.Codec.AAC_LC,
            audioFormatBit = CarPlayAudioNegotiator.FORMAT_AAC_LC_48K_STEREO,
            sampleRate = 48_000,
            channels = 2,
            samplesPerFrame = 1024,
            latencyMs = 220,
        )
        val bytes = CarPlayAudioNegotiator.buildSetupRequestBody(
            candidate = candidate,
            streamConnectionId = 777L,
            includeCodecFields = false,
            localControlPort = 49152,
        )
        val map = BinaryPlist.parse(bytes) as Map<*, *>
        val stream = (map["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(49152L, stream["controlPort"])
        assertEquals(220L, stream["audioLatencyMs"])

        val feedbackBody = BinaryPlist.encode(
            mapOf(
                "streams" to listOf(
                    mapOf("type" to 102L, "sampleTime" to 48000L, "sr" to 48000L),
                ),
            ),
        )
        val summary = CarPlayAudioNegotiator.formatFeedbackSummary(feedbackBody)
        assertNotNull(summary)
        assertEquals("streams=[{type=102,sampleTime=48000,sr=48000}]", summary)
        assertNull(CarPlayAudioNegotiator.formatFeedbackSummary(ByteArray(0)))
    }
}
