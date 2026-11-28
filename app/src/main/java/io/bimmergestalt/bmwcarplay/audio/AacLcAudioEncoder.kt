package io.bimmergestalt.bmwcarplay.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import io.bimmergestalt.bmwcarplay.diag.HexDump

/**
 * Hardware/platform `MediaCodec` PCM16-LE → raw AAC-LC encoder for CarPlay `type = 102` (`MainHighAudio`).
 *
 * Apple CarPlay `type = 102` carries **raw AAC-LC frames** directly as RTP payloads (1 frame = 1024
 * samples per packet, zero ADTS header, zero RFC 3640 AU header). Android's `audio/mp4a-latm`
 * encoder emits raw AAC-LC access units directly after the initial 2-byte `BUFFER_FLAG_CODEC_CONFIG`
 * AudioSpecificConfig (which is skipped and logged once).
 */
class AacLcAudioEncoder(
    private val sampleRate: Int,
    private val channels: Int,
    private val logger: DiagnosticLogger,
) {
    companion object {
        const val FRAME_SAMPLES = CarPlayAudioNegotiator.SPF_AAC_LC // 1024
        private const val PRIMARY_BITRATE_BPS = 256_000
        private const val FALLBACK_BITRATE_BPS = 192_000
        private const val IO_TIMEOUT_US = 10_000L
    }

    val pcmFrameBytes: Int = FRAME_SAMPLES * channels * 2

    private var codec: MediaCodec? = null
    private var totalSamplesFed = 0L
    private var codecConfigLogged = false

    @Synchronized
    fun start(): Boolean {
        stop()
        val bitRates = listOf(PRIMARY_BITRATE_BPS, FALLBACK_BITRATE_BPS)
        var lastErr: Exception? = null
        for (bitrate in bitRates) {
            var candidate: MediaCodec? = null
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, pcmFrameBytes * 4)
                }
                candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate.start()
                codec = candidate
                totalSamplesFed = 0L
                codecConfigLogged = false
                logger.log(
                    "AUDIO",
                    "✓ AAC-LC enkoder spreman: ${sampleRate} Hz ${channels}ch @ ${bitrate / 1000} kbps (sirovi okviri, spf=$FRAME_SAMPLES)",
                )
                return true
            } catch (e: Exception) {
                lastErr = e
                runCatching { candidate?.release() }
            }
        }
        logger.log("AUDIO", "✗ Pokretanje AAC-LC enkodera nije uspjelo: ${lastErr?.message}")
        return false
    }

    /**
     * Feeds one exact 1024-sample stereo PCM16-LE frame (`4096 B`) and emits 0..N raw AAC-LC frames
     * to [onEncodedFrame].
     */
    @Synchronized
    fun encodeFrame(pcmBytes: ByteArray, length: Int, onEncodedFrame: (ByteArray) -> Unit) {
        val enc = codec ?: return
        val inIdx = enc.dequeueInputBuffer(IO_TIMEOUT_US)
        if (inIdx >= 0) {
            val inBuf = enc.getInputBuffer(inIdx)
            if (inBuf != null) {
                inBuf.clear()
                val toWrite = minOf(length, inBuf.remaining())
                inBuf.put(pcmBytes, 0, toWrite)
                val ptsUs = (totalSamplesFed * 1_000_000L) / sampleRate.toLong()
                val samplesInChunk = toWrite / (channels * 2)
                totalSamplesFed += samplesInChunk.toLong()
                enc.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
            } else {
                enc.queueInputBuffer(inIdx, 0, 0, 0L, 0)
            }
        }

        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = enc.dequeueOutputBuffer(info, 0L)
            if (outIdx < 0) break
            try {
                if (info.size > 0) {
                    val outBuf = enc.getOutputBuffer(outIdx)
                    if (outBuf != null) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        outBuf.get(chunk)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (isConfig) {
                            if (!codecConfigLogged) {
                                codecConfigLogged = true
                                logger.log(
                                    "AUDIO",
                                    "AAC-LC AudioSpecificConfig (${chunk.size} B, preskačem iz RTP-a): ${HexDump.toCompactHex(chunk)}",
                                )
                            }
                        } else {
                            onEncodedFrame(chunk)
                        }
                    }
                }
            } finally {
                enc.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    @Synchronized
    fun stop() {
        val enc = codec
        codec = null
        if (enc != null) {
            runCatching { enc.stop() }
            runCatching { enc.release() }
        }
    }
}
