package io.bimmergestalt.bmwcarplay.audio

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Transparent, clipping-free PCM16-LE headroom-aware makeup gain for embedded Spotify Web Player.
 *
 * Background (verified in `session_20261201_202046.log`):
 * - Broadcast internet radio apps (TuneIn) typically peak around `18,500..29,000 / 32768`.
 * - Embedded Spotify Web Player applies `-14 LUFS` loudness normalization, often peaking around
 *   `8,800..13,100 / 32768` (~2× quieter than TuneIn on the same BMW volume setting).
 *
 * Behavior:
 * - **Bit-exact bypass (`1.0×`)** whenever Spotify Web is NOT playing (TuneIn, NewPipe, YouTube
 *   pass through completely untouched).
 * - When Spotify Web IS playing, applies up to **`1.75×` (`+4.86 dB`)** makeup gain:
 *   - Quiet `-14 LUFS` tracks (`rawPeak ~10,500`) lift cleanly to `~18,400` (matching TuneIn).
 *   - Already-hot masters (`rawPeak > 16,500`) smoothly ease gain down toward `29,000 / rawPeak`
 *     so loud tracks keep full dynamic range without over-compression.
 *   - Uses per-sample linear gain ramping within each 21.33 ms frame (zero step clicks) and a
 *     smooth rational soft-knee limiter above `28,000` (`-1.36 dBFS`) guaranteeing strictly zero
 *     hard digital clipping (`|sample| <= 32760`).
 */
class SpotifyAudioLeveler(
    private val targetGain: Float = DEFAULT_TARGET_GAIN,
    private val peakCeiling: Float = DEFAULT_PEAK_CEILING,
    private val softKneeThreshold: Float = DEFAULT_SOFT_KNEE_THRESHOLD,
) {
    companion object {
        const val DEFAULT_TARGET_GAIN = 1.75f           // +4.86 dB
        const val DEFAULT_PEAK_CEILING = 29_000f        // -1.06 dBFS headroom target
        const val DEFAULT_SOFT_KNEE_THRESHOLD = 28_000f // -1.36 dBFS linear region ceiling
        const val HARD_CEILING = 32_760f
        internal const val SILENCE_PEAK_THRESHOLD = 48
        private const val SILENCE_RESET_FRAMES = 70     // ~1.5 s silence resets track gain ceiling
        private const val GAIN_RELEASE_STEP = 0.0012f   // ~13 s ultra-slow release avoids pumping on hot masters
        private const val FAST_ATTACK_STEREO_FRAMES = 64 // ~1.33 ms downward transient protection at 48 kHz
        private const val BYPASS_EPSILON = 0.002f
    }

    @Volatile
    var currentGain: Float = 1.0f
        private set

    private var trackGainCap: Float = targetGain
    private var consecutiveSilentFrames: Int = 0
    private var wasActive: Boolean = false

    fun reset() {
        currentGain = 1.0f
        trackGainCap = targetGain
        consecutiveSilentFrames = 0
        wasActive = false
    }

    /**
     * Processes one 16-bit signed little-endian stereo PCM frame in-place and returns the resulting
     * peak amplitude (`0..32768`). When [spotifyWebActive] is `false` and gain has returned to
     * `1.0×` — or when the frame is digital silence / noise floor (`rawPeak <= 48`) — returns
     * [rawPeak] immediately without modifying a single byte.
     */
    fun processFrameInPlace(
        pcmBytes: ByteArray,
        length: Int,
        rawPeak: Int,
        spotifyWebActive: Boolean,
    ): Int {
        if (!spotifyWebActive) {
            wasActive = false
            consecutiveSilentFrames = 0
            trackGainCap = targetGain
            if (currentGain <= 1.0f + BYPASS_EPSILON) {
                currentGain = 1.0f
                return rawPeak
            }
            // Smooth 1-frame ramp back down to 1.0x so switching Spotify -> TuneIn never clicks
            return applyRampAndLimit(pcmBytes, length, startGain = currentGain, endGain = 1.0f).also {
                currentGain = 1.0f
            }
        }

        if (!wasActive) {
            wasActive = true
            trackGainCap = targetGain
            consecutiveSilentFrames = 0
        }

        if (rawPeak <= SILENCE_PEAK_THRESHOLD) {
            consecutiveSilentFrames++
            if (consecutiveSilentFrames >= SILENCE_RESET_FRAMES) {
                trackGainCap = targetGain
            }
            // Noise gate: never lift near-zero silence/hiss by +4.86 dB during track pauses/fade-outs
            currentGain = trackGainCap.coerceIn(1.0f, targetGain)
            return rawPeak
        } else {
            consecutiveSilentFrames = 0
            val safeGain = (peakCeiling / rawPeak.toFloat()).coerceIn(1.0f, targetGain)
            if (safeGain < trackGainCap) {
                // Immediate cap downward protects hot masters without pumping
                trackGainCap = safeGain
            } else if (trackGainCap < targetGain) {
                // Ultra-slow release avoids verse/chorus pumping on dynamic masters
                trackGainCap = minOf(targetGain, trackGainCap + GAIN_RELEASE_STEP)
            }
        }

        val startGain = currentGain
        val endGain = trackGainCap.coerceIn(1.0f, targetGain)
        currentGain = endGain

        if (startGain <= 1.0f + BYPASS_EPSILON && endGain <= 1.0f + BYPASS_EPSILON) {
            currentGain = 1.0f
            return rawPeak
        }

        return applyRampAndLimit(pcmBytes, length, startGain = startGain, endGain = endGain)
    }

    private fun applyRampAndLimit(
        pcmBytes: ByteArray,
        length: Int,
        startGain: Float,
        endGain: Float,
    ): Int {
        val byteLimit = (length.coerceAtMost(pcmBytes.size) / 2) * 2
        if (byteLimit <= 0) return 0

        val stereoFrames = byteLimit / 4
        // Fast downward attack (~1.33 ms) protects sudden loud hits from overdriving the soft limiter;
        // upward release spans the entire frame for seamless transparency.
        val rampFrames = if (endGain < startGain) {
            minOf(stereoFrames, FAST_ATTACK_STEREO_FRAMES).coerceAtLeast(1)
        } else {
            stereoFrames.coerceAtLeast(1)
        }
        val gainStep = (endGain - startGain) / rampFrames.toFloat()

        var gain = startGain
        var outPeak = 0
        var frameIdx = 0
        var i = 0
        while (i + 3 < byteLimit) {
            // Apply identical gain to both Left and Right channels of each stereo sample instant
            val lOut = scaleAndLimitSample(pcmBytes, i, gain)
            val rOut = scaleAndLimitSample(pcmBytes, i + 2, gain)
            val lMag = abs(lOut)
            val rMag = abs(rOut)
            if (lMag > outPeak) outPeak = lMag
            if (rMag > outPeak) outPeak = rMag

            frameIdx++
            gain = if (frameIdx < rampFrames) gain + gainStep else endGain
            i += 4
        }
        // Handle trailing single mono sample if a caller passes an odd-sample buffer
        if (i + 1 < byteLimit) {
            val mOut = scaleAndLimitSample(pcmBytes, i, endGain)
            val mMag = abs(mOut)
            if (mMag > outPeak) outPeak = mMag
        }
        return outPeak
    }

    private fun scaleAndLimitSample(pcmBytes: ByteArray, offset: Int, gain: Float): Int {
        val lo = pcmBytes[offset].toInt() and 0xFF
        val hi = pcmBytes[offset + 1].toInt()
        val sample = (hi shl 8) or lo

        val scaled = sample.toFloat() * gain
        val limited = softLimit(scaled)
        val outSample = limited.roundToInt().coerceIn(-32768, 32767)

        pcmBytes[offset] = (outSample and 0xFF).toByte()
        pcmBytes[offset + 1] = ((outSample ushr 8) and 0xFF).toByte()
        return outSample
    }

    internal fun softLimit(value: Float): Float {
        val absVal = abs(value)
        if (absVal <= softKneeThreshold) return value
        val headroom = HARD_CEILING - softKneeThreshold
        val excess = absVal - softKneeThreshold
        val compressed = softKneeThreshold + headroom * (excess / (excess + headroom))
        return if (value < 0f) -compressed else compressed
    }
}
