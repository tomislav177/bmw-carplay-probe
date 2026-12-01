package io.bimmergestalt.bmwcarplay.spotify

import kotlin.math.roundToInt

/**
 * Pure-Kotlin streaming PCM16-LE stereo audio resampler converting Spotify's native 44.1 kHz
 * stream (`librespot`) to the BMW CarPlay `type=102` target rate (typically 48.0 kHz, or 1:1
 * passthrough when 44.1 kHz is negotiated).
 *
 * Uses 4-point Catmull-Rom cubic interpolation with a double-precision fractional phase
 * accumulator (`step = inputRate / outputRate`) so long playback sessions suffer zero pitch drift
 * and minimal aliasing artifacts.
 */
class SpotifyPcmResampler(
    private val inputRate: Int = SPOTIFY_NATIVE_RATE,
    private val outputRate: Int = 48_000,
    private val channels: Int = 2,
    private val prebufferInputFrames: Int = 1_764, // ~40 ms @ 44.1 kHz
) {
    companion object {
        const val SPOTIFY_NATIVE_RATE = 44_100
        private const val BYTES_PER_SAMPLE = 2
        private const val INPUT_QUEUE_CAPACITY_FRAMES = 16_384
    }

    private val bytesPerFrame = channels * BYTES_PER_SAMPLE
    private val step: Double = inputRate.toDouble() / outputRate.toDouble()
    private val isPassthrough: Boolean = inputRate == outputRate

    // Circular buffer of interleaved signed 16-bit samples (`channels` samples per frame)
    private val queue = ShortArray(INPUT_QUEUE_CAPACITY_FRAMES * channels)
    private var headFrame = 0
    private var queuedFrames = 0

    // Fractional phase in input frames relative to `headFrame` (kept in [1.0, 2.0) for 4-tap cubic)
    private var phase = 1.0
    private var prevSample = ShortArray(channels)
    private var primed = false
    private val scratchBytes = ByteArray(8_192)

    val bufferedInputFrames: Int get() = queuedFrames

    fun reset() {
        headFrame = 0
        queuedFrames = 0
        phase = 1.0
        prevSample.fill(0)
        primed = false
    }

    /**
     * Pushes raw stereo/mono S16LE PCM bytes from `librespot` into the internal resampler queue.
     */
    fun pushInputBytes(pcmBytes: ByteArray, length: Int) {
        val frames = length / bytesPerFrame
        if (frames <= 0) return

        // If queue would overflow, drop oldest frames so latency stays bounded
        val overflow = (queuedFrames + frames) - INPUT_QUEUE_CAPACITY_FRAMES
        if (overflow > 0) {
            advanceHead(overflow.coerceAtMost(queuedFrames))
        }

        var src = 0
        for (f in 0 until frames) {
            val writeFrame = (headFrame + queuedFrames) % INPUT_QUEUE_CAPACITY_FRAMES
            val base = writeFrame * channels
            for (c in 0 until channels) {
                val lo = pcmBytes[src].toInt() and 0xFF
                val hi = pcmBytes[src + 1].toInt()
                queue[base + c] = ((hi shl 8) or lo).toShort()
                src += 2
            }
            queuedFrames++
        }
    }

    /**
     * Pulls input bytes from [pullInput] as needed and writes exactly `outFrameCount` stereo/mono
     * S16LE frames into [outBytes].
     *
     * @return `true` if real Spotify audio was produced for this frame, `false` if the stream was
     *         empty / still pre-buffering (in which case [outBytes] is zero-filled).
     */
    fun readOutputFrame(
        outBytes: ByteArray,
        outFrameCount: Int,
        pullInput: (ByteArray, Int) -> Int,
    ): Boolean {
        val neededBytes = outFrameCount * bytesPerFrame
        if (neededBytes <= 0 || outBytes.size < neededBytes) return false

        // Estimate required input frames (+ margin for 4-point cubic lookahead)
        val requiredInputFrames = if (isPassthrough) {
            outFrameCount
        } else {
            ((outFrameCount * step) + 4.0).toInt()
        }
        val targetQueue = if (primed) requiredInputFrames else maxOf(requiredInputFrames, prebufferInputFrames)

        while (queuedFrames < targetQueue) {
            val wantFrames = (INPUT_QUEUE_CAPACITY_FRAMES - queuedFrames).coerceAtMost(scratchBytes.size / bytesPerFrame)
            if (wantFrames <= 0) break
            val gotBytes = pullInput(scratchBytes, wantFrames * bytesPerFrame)
            if (gotBytes <= 0) break
            pushInputBytes(scratchBytes, gotBytes)
        }

        if (!primed) {
            if (queuedFrames < prebufferInputFrames) {
                outBytes.fill(0, 0, neededBytes)
                return false
            }
            primed = true
            phase = 1.0
        }

        val minFramesToRender = if (isPassthrough) outFrameCount else requiredInputFrames
        if (queuedFrames < minFramesToRender) {
            if (queuedFrames == 0) {
                primed = false
                outBytes.fill(0, 0, neededBytes)
                return false
            }
            // Partial drain on stream end/pause: emit whatever we have and pad remainder with silence
            val rendered = renderAvailable(outBytes, outFrameCount)
            if (rendered < outFrameCount) {
                outBytes.fill(0, rendered * bytesPerFrame, neededBytes)
                primed = false
            }
            return rendered > 0
        }

        val rendered = renderAvailable(outBytes, outFrameCount)
        if (rendered < outFrameCount) {
            outBytes.fill(0, rendered * bytesPerFrame, neededBytes)
        }
        return rendered > 0
    }

    private fun renderAvailable(outBytes: ByteArray, outFrameCount: Int): Int {
        if (isPassthrough) {
            val count = minOf(outFrameCount, queuedFrames)
            var dst = 0
            for (i in 0 until count) {
                val base = ((headFrame + i) % INPUT_QUEUE_CAPACITY_FRAMES) * channels
                for (c in 0 until channels) {
                    val s = queue[base + c].toInt()
                    outBytes[dst++] = (s and 0xFF).toByte()
                    outBytes[dst++] = ((s ushr 8) and 0xFF).toByte()
                }
            }
            advanceHead(count)
            return count
        }

        var dst = 0
        var produced = 0
        while (produced < outFrameCount) {
            // We need floor(phase) = idx1 >= 1, with samples at idx1-1, idx1, idx1+1, idx1+2
            // Relative to `prevSample` at index 0, queued frames occupy indices 1..queuedFrames.
            val i1 = phase.toInt()
            if (i1 + 2 > queuedFrames) {
                break
            }
            val frac = phase - i1.toDouble()
            for (c in 0 until channels) {
                val y0 = sampleAtVirtual(i1 - 1, c).toDouble()
                val y1 = sampleAtVirtual(i1, c).toDouble()
                val y2 = sampleAtVirtual(i1 + 1, c).toDouble()
                val y3 = sampleAtVirtual(i1 + 2, c).toDouble()
                val interp = catmullRom(y0, y1, y2, y3, frac)
                val clamped = interp.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                outBytes[dst++] = (clamped and 0xFF).toByte()
                outBytes[dst++] = ((clamped ushr 8) and 0xFF).toByte()
            }
            produced++
            phase += step
            val consume = (phase.toInt() - 1).coerceAtLeast(0)
            if (consume > 0) {
                advanceHead(consume.coerceAtMost(queuedFrames))
                phase -= consume.toDouble()
            }
        }
        return produced
    }

    /**
     * Virtual index 0 = `prevSample` (last popped frame); indices 1..queuedFrames = queued frames.
     */
    private fun sampleAtVirtual(vIdx: Int, channel: Int): Short {
        if (vIdx <= 0) return prevSample[channel]
        val qIdx = (vIdx - 1).coerceIn(0, (queuedFrames - 1).coerceAtLeast(0))
        val frame = (headFrame + qIdx) % INPUT_QUEUE_CAPACITY_FRAMES
        return queue[frame * channels + channel]
    }

    private fun advanceHead(count: Int) {
        if (count <= 0 || queuedFrames <= 0) return
        val actual = count.coerceAtMost(queuedFrames)
        val lastFrame = (headFrame + actual - 1) % INPUT_QUEUE_CAPACITY_FRAMES
        val base = lastFrame * channels
        for (c in 0 until channels) {
            prevSample[c] = queue[base + c]
        }
        headFrame = (headFrame + actual) % INPUT_QUEUE_CAPACITY_FRAMES
        queuedFrames -= actual
    }

    private fun catmullRom(y0: Double, y1: Double, y2: Double, y3: Double, t: Double): Double {
        val a0 = -0.5 * y0 + 1.5 * y1 - 1.5 * y2 + 0.5 * y3
        val a1 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3
        val a2 = -0.5 * y0 + 0.5 * y2
        val a3 = y1
        return ((a0 * t + a1) * t + a2) * t + a3
    }
}
