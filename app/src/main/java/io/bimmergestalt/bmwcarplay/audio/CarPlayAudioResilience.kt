package io.bimmergestalt.bmwcarplay.audio

import java.net.PortUnreachableException
import java.net.SocketException

/**
 * Pure-Kotlin wireless CarPlay audio resilience helpers:
 *
 * 1. **RTCP Retransmit Request parser (`PT = 0xD5`) & Response framer (`PT = 0xD6`)**: parses the
 *    8-byte mini-RTCP request sent by the head unit to our advertised `controlPort` when a 2.4 GHz
 *    Wi-Fi UDP audio packet is lost (`[0x80][0xD5][0x00][0x01][firstSeq BE16][count BE16]`) and
 *    wraps cached encrypted RTP wire packets with the 4-byte AirTunes `0xD6` retransmit header.
 * 2. **[RtpResendRingBuffer]**: thread-safe 512-packet circular cache of exact encrypted RTP wire
 *    packets (~10.9 s at 48 kHz AAC-LC), aligned with AirTunes's 9-bit sequence wrap window.
 * 3. **[AudioPacerPolicy]**: monotonic wall-clock pacing math that smooths Android `AudioRecord`
 *    (`REMOTE_SUBMIX` 20 ms / 960-sample HAL ticks vs 21.33 ms / 1024-sample AAC frames) and
 *    `MediaCodec` bursts into steady UDP intervals without introducing latency drift or clicks.
 */
object CarPlayAudioResilience {

    const val PT_RETRANSMIT_REQUEST = 0xD5
    const val PT_RETRANSMIT_RESPONSE = 0xD6
    const val MIN_RETRANSMIT_PACKET_BYTES = 8
    const val MAX_RETRANSMIT_BURST = 16
    const val DEFAULT_RESEND_CACHE_CAPACITY = 512

    data class RetransmitRequest(
        val payloadType: Int,
        val firstSequence: Int,
        val count: Int,
    ) {
        /** Returns all requested 16-bit RTP sequence numbers in order (wrapping at 65536). */
        fun sequences(): IntArray = IntArray(count) { i -> (firstSequence + i) and 0xFFFF }
    }

    /**
     * Parses an incoming RTCP retransmit request packet (`PT = 0xD5`) from the head unit.
     * Returns `null` if the datagram is too short, not RTP/RTCP v2, not `0xD5`, or has `count == 0`.
     */
    fun parseRetransmitRequest(data: ByteArray, length: Int = data.size): RetransmitRequest? {
        val len = minOf(length, data.size)
        if (len < MIN_RETRANSMIT_PACKET_BYTES) return null

        val version = (data[0].toInt() and 0xC0) ushr 6
        if (version != 2) return null

        val pt = data[1].toInt() and 0xFF
        if (pt != PT_RETRANSMIT_REQUEST) return null

        val firstSeq = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val rawCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        if (rawCount <= 0) return null
        val clampedCount = rawCount.coerceAtMost(MAX_RETRANSMIT_BURST)
        return RetransmitRequest(
            payloadType = pt,
            firstSequence = firstSeq,
            count = clampedCount,
        )
    }

    /**
     * Wraps a cached encrypted RTP audio wire packet with the 4-byte AirTunes/CarPlay RTCP
     * Retransmit Response header (`[0x80, 0xD6, 0x00, 0x00] + originalRtpWire`) for sending back
     * over the audio control socket.
     */
    fun buildRetransmitResponse(originalRtpWire: ByteArray): ByteArray {
        val out = ByteArray(4 + originalRtpWire.size)
        out[0] = 0x80.toByte()
        out[1] = PT_RETRANSMIT_RESPONSE.toByte()
        out[2] = 0x00
        out[3] = 0x00
        System.arraycopy(originalRtpWire, 0, out, 4, originalRtpWire.size)
        return out
    }

    /**
     * Detects ICMP Port Unreachable errors on connected UDP sockets across Android versions.
     * Android 17 frequently surfaces ICMP Port Unreachable as `SocketException("sendto failed: ECONNREFUSED")`
     * (wrapping `ErrnoException`) instead of `PortUnreachableException`.
     */
    fun isPortUnreachableError(t: Throwable?): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is PortUnreachableException) return true
            val msg = cur.message.orEmpty()
            if (cur is SocketException || cur.javaClass.simpleName == "ErrnoException") {
                if (
                    msg.contains("ECONNREFUSED", ignoreCase = true) ||
                    msg.contains("Port unreachable", ignoreCase = true) ||
                    msg.contains("Connection refused", ignoreCase = true)
                ) {
                    return true
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }
}

/**
 * Thread-safe circular cache of recently transmitted encrypted RTP audio packets, keyed by exact
 * 16-bit RTP sequence number so retransmits always resend the original wire bytes verbatim
 * (identical seq, timestamp, AAD, ciphertext, Poly1305 tag, and trailing LE nonce).
 */
class RtpResendRingBuffer(
    capacity: Int = CarPlayAudioResilience.DEFAULT_RESEND_CACHE_CAPACITY,
) {
    init {
        require(capacity > 0 && (capacity and (capacity - 1)) == 0) {
            "Ring buffer capacity must be a positive power of two: $capacity"
        }
    }

    private val mask = capacity - 1
    private val storedSeqs = IntArray(capacity) { -1 }
    private val storedPackets = arrayOfNulls<ByteArray>(capacity)
    private val lock = Any()

    fun store(sequence: Int, wirePacket: ByteArray) {
        val seq16 = sequence and 0xFFFF
        val idx = seq16 and mask
        synchronized(lock) {
            storedSeqs[idx] = seq16
            storedPackets[idx] = wirePacket
        }
    }

    fun lookup(sequence: Int): ByteArray? {
        val seq16 = sequence and 0xFFFF
        val idx = seq16 and mask
        synchronized(lock) {
            return if (storedSeqs[idx] == seq16) storedPackets[idx] else null
        }
    }

    fun clear() {
        synchronized(lock) {
            storedSeqs.fill(-1)
            storedPackets.fill(null)
        }
    }
}

/**
 * Pure-Kotlin pacing policy for steady UDP RTP audio emission.
 *
 * Keeps a small 2-frame absorption cushion (~42.6 ms for 48 kHz AAC-LC) so Android AudioFlinger's
 * 20 ms mix cycles (960 samples) never collide with 1024-sample AAC frames to create 40 ms gaps
 * followed by back-to-back double bursts, while gently trimming excess queue depth (-1.5% / -3.5%)
 * so latency never accumulates during long drives.
 */
object AudioPacerPolicy {

    const val PREFILL_FRAMES = 2
    const val MAX_QUEUE_FRAMES = 10
    const val RESYNC_LAG_THRESHOLD_NS = 120_000_000L // 120 ms

    fun nominalIntervalNs(sampleRate: Int, samplesPerFrame: Int): Long {
        require(sampleRate > 0 && samplesPerFrame > 0) {
            "Invalid audio rate/spf: sampleRate=$sampleRate, samplesPerFrame=$samplesPerFrame"
        }
        return (samplesPerFrame.toLong() * 1_000_000_000L) / sampleRate.toLong()
    }

    /**
     * Adjusts the next inter-packet interval subtly based on buffered frame depth:
     * - Depth `0..2`: exact `1.000x` nominal cadence.
     * - Depth `3..4`: `-1.5%` gentle drain back toward the 2-frame sweet spot.
     * - Depth `>= 5`: `-3.5%` smooth drain so bursts never dump back-to-back on 2.4 GHz Wi-Fi.
     */
    fun adjustedIntervalNs(nominalNs: Long, queueDepth: Int): Long = when {
        queueDepth >= 5 -> (nominalNs * 965L) / 1000L
        queueDepth >= 3 -> (nominalNs * 985L) / 1000L
        else -> nominalNs
    }

    /**
     * Computes the next monotonic send deadline:
     * - Preserves zero-drift phase lock under normal scheduler jitter.
     * - Enforces a minimum `0.75 * intervalNs` spacing floor after moderate stalls (`22..120 ms`)
     *   so queued frames catch up smoothly instead of dumping back-to-back 0 ms UDP bursts.
     * - Re-anchors cleanly to `nowNs + intervalNs` if stalled longer than [RESYNC_LAG_THRESHOLD_NS].
     */
    fun nextDeadlineNanos(prevDeadlineNs: Long, nowNs: Long, intervalNs: Long): Long {
        if (prevDeadlineNs <= 0L) return nowNs + intervalNs
        if ((nowNs - prevDeadlineNs) > RESYNC_LAG_THRESHOLD_NS) return nowNs + intervalNs
        val ideal = prevDeadlineNs + intervalNs
        val minSpaced = nowNs + (intervalNs * 3L) / 4L
        return if (ideal < minSpaced) minSpaced else ideal
    }
}
