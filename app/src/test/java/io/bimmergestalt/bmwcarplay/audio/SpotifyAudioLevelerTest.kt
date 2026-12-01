package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SpotifyAudioLevelerTest {

    private fun makeConstantPcm16(sampleValue: Short, sampleCount: Int = 256): ByteArray {
        val out = ByteArray(sampleCount * 2)
        val v = sampleValue.toInt()
        for (i in 0 until sampleCount) {
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun bitExactBypassWhenSpotifyWebIsInactive() {
        val leveler = SpotifyAudioLeveler()
        val original = makeConstantPcm16(18_500)
        val buf = original.copyOf()

        val outPeak = leveler.processFrameInPlace(buf, buf.size, rawPeak = 18_500, spotifyWebActive = false)
        assertEquals(18_500, outPeak)
        assertEquals(1.0f, leveler.currentGain, 0.0001f)
        assertArrayEquals(original, buf)
    }

    @Test
    fun boostsQuietSpotifyLufsTracksTowardTuneInLevelWithoutClipping() {
        val leveler = SpotifyAudioLeveler()
        val rawSample: Short = 10_000 // typical -14 LUFS Spotify Web peak observed in live log

        // Frame 1 ramps smoothly from 1.0x -> 1.75x; Frame 2 runs steady at 1.75x
        val frame1 = makeConstantPcm16(rawSample)
        val peak1 = leveler.processFrameInPlace(frame1, frame1.size, rawPeak = 10_000, spotifyWebActive = true)
        assertTrue("Expected ramped output peak near 17500, got $peak1", peak1 in 17_000..17_600)

        val frame2 = makeConstantPcm16(rawSample)
        val peak2 = leveler.processFrameInPlace(frame2, frame2.size, rawPeak = 10_000, spotifyWebActive = true)
        assertEquals(17_500, peak2)
        assertEquals(SpotifyAudioLeveler.DEFAULT_TARGET_GAIN, leveler.currentGain, 0.001f)
    }

    @Test
    fun backsOffAutomaticallyOnHotMastersAndNeverHardClips() {
        val leveler = SpotifyAudioLeveler()

        // First settle at 1.75x on a quiet intro
        val quiet = makeConstantPcm16(8_000)
        leveler.processFrameInPlace(quiet, quiet.size, rawPeak = 8_000, spotifyWebActive = true)
        assertEquals(1.75f, leveler.currentGain, 0.001f)

        // Sudden loud hit (rawPeak = 28,000) must immediately back off gain AND stay strictly <= HARD_CEILING
        val loud = makeConstantPcm16(28_000)
        val peakLoud = leveler.processFrameInPlace(loud, loud.size, rawPeak = 28_000, spotifyWebActive = true)
        assertTrue("Gain must back off near 1.04x on 28000 peak, got ${leveler.currentGain}", leveler.currentGain < 1.06f)
        assertTrue("Soft limiter must prevent hard clipping (<= 32760), got $peakLoud", peakLoud <= 32_760)
        assertTrue("Output peak should remain strong (>= 28000), got $peakLoud", peakLoud >= 28_000)
    }

    @Test
    fun smoothlyRampsBackToUnityWhenSwitchingFromSpotifyToTuneIn() {
        val leveler = SpotifyAudioLeveler()
        val spotFrame = makeConstantPcm16(10_000)
        leveler.processFrameInPlace(spotFrame, spotFrame.size, rawPeak = 10_000, spotifyWebActive = true)
        assertEquals(1.75f, leveler.currentGain, 0.001f)

        // Switching to TuneIn (spotifyWebActive = false) ramps cleanly to 1.0x over 1 frame, then bit-exact bypass
        val transition = makeConstantPcm16(18_000)
        val transitionPeak = leveler.processFrameInPlace(transition, transition.size, rawPeak = 18_000, spotifyWebActive = false)
        assertEquals(1.0f, leveler.currentGain, 0.0001f)
        assertTrue("Transition must never clip, got $transitionPeak", transitionPeak <= 32_760)

        // Next TuneIn frame is bit-exact untouched
        val tuneIn = makeConstantPcm16(19_500)
        val copy = tuneIn.copyOf()
        assertEquals(19_500, leveler.processFrameInPlace(copy, copy.size, rawPeak = 19_500, spotifyWebActive = false))
        assertArrayEquals(tuneIn, copy)
    }

    @Test
    fun softLimiterIsLinearBelowThresholdAndAsymptoticAbove() {
        val leveler = SpotifyAudioLeveler()
        assertEquals(20_000f, leveler.softLimit(20_000f), 0.001f)
        assertEquals(-28_000f, leveler.softLimit(-28_000f), 0.001f)

        val extremePos = leveler.softLimit(90_000f)
        val extremeNeg = leveler.softLimit(-90_000f)
        assertTrue(extremePos > 28_000f && extremePos < SpotifyAudioLeveler.HARD_CEILING)
        assertEquals(extremePos, abs(extremeNeg), 0.01f)
    }
}
