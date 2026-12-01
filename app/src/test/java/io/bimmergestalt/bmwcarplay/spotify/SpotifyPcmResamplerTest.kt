package io.bimmergestalt.bmwcarplay.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class SpotifyPcmResamplerTest {

    private fun generateStereoSinePcm(
        sampleRate: Int,
        freqHz: Double,
        frames: Int,
        amplitude: Double = 20_000.0,
    ): ByteArray {
        val out = ByteArray(frames * 4)
        var dst = 0
        for (i in 0 until frames) {
            val v = (sin(2.0 * PI * freqHz * i.toDouble() / sampleRate.toDouble()) * amplitude)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            // Left channel
            out[dst++] = (v and 0xFF).toByte()
            out[dst++] = ((v ushr 8) and 0xFF).toByte()
            // Right channel (inverted phase to verify channel separation)
            val vr = (-v).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[dst++] = (vr and 0xFF).toByte()
            out[dst++] = ((vr ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun readSample(buf: ByteArray, frame: Int, channel: Int): Int {
        val idx = frame * 4 + channel * 2
        return (buf[idx].toInt() and 0xFF) or (buf[idx + 1].toInt() shl 8)
    }

    @Test
    fun passthrough44100CopiesExactSamples() {
        val resampler = SpotifyPcmResampler(
            inputRate = 44_100,
            outputRate = 44_100,
            channels = 2,
            prebufferInputFrames = 256,
        )
        val input = generateStereoSinePcm(44_100, 1_000.0, 2_048)
        val stream = ByteArrayInputStream(input)
        val out = ByteArray(1_024 * 4)

        val produced = resampler.readOutputFrame(out, 1_024) { dst, maxLen ->
            stream.read(dst, 0, maxLen).coerceAtLeast(0)
        }
        assertTrue(produced)
        for (i in out.indices) {
            assertEquals("Byte mismatch at $i", input[i], out[i])
        }
    }

    @Test
    fun resample44100To48000PreservesSineFrequencyAndStereoChannels() {
        val resampler = SpotifyPcmResampler(
            inputRate = 44_100,
            outputRate = 48_000,
            channels = 2,
            prebufferInputFrames = 512,
        )
        // Generate 0.5 s of 1000 Hz stereo sine @ 44.1 kHz
        val input = generateStereoSinePcm(44_100, 1_000.0, 22_050)
        val stream = ByteArrayInputStream(input)

        val outFrame = ByteArray(1_024 * 4)
        var totalFrames = 0
        var leftZeroCrossings = 0
        var prevLeft = 0
        var maxLeft = 0
        var channelSeparationMatches = 0

        // Pull 15 consecutive 1024-sample frames (~320 ms @ 48 kHz)
        for (block in 0 until 15) {
            val ok = resampler.readOutputFrame(outFrame, 1_024) { dst, maxLen ->
                stream.read(dst, 0, maxLen).coerceAtLeast(0)
            }
            assertTrue("Block $block should produce audio", ok)
            for (f in 0 until 1_024) {
                val left = readSample(outFrame, f, 0)
                val right = readSample(outFrame, f, 1)
                if (abs(left) > maxLeft) maxLeft = abs(left)
                if (abs(left + right) <= 8) channelSeparationMatches++
                if (totalFrames > 0 && prevLeft <= 0 && left > 0) {
                    leftZeroCrossings++
                }
                prevLeft = left
                totalFrames++
            }
        }

        // Peak amplitude should remain close to 20_000 (no clipping or attenuation)
        assertTrue("Expected peak near 20000, got $maxLeft", maxLeft in 19_500..20_500)
        // Stereo channels should stay inverted (L == -R)
        assertEquals(totalFrames, channelSeparationMatches)
        // Expected rising zero-crossings for 1000 Hz over (15 * 1024) / 48000 = 0.32 s -> 320 cycles
        val measuredHz = leftZeroCrossings.toDouble() * 48_000.0 / totalFrames.toDouble()
        assertTrue(
            "Expected ~1000 Hz after 44.1->48 kHz resampling, measured $measuredHz Hz",
            abs(measuredHz - 1_000.0) < 15.0,
        )
    }

    @Test
    fun returnsFalseAndZeroFillsWhenSourceEmptyOrBelowPrebuffer() {
        val resampler = SpotifyPcmResampler(
            inputRate = 44_100,
            outputRate = 48_000,
            channels = 2,
            prebufferInputFrames = 1_024,
        )
        val out = ByteArray(1_024 * 4) { 0x7F }
        val ok = resampler.readOutputFrame(out, 1_024) { _, _ -> 0 }
        assertFalse(ok)
        assertTrue(out.all { it == 0.toByte() })
    }
}
