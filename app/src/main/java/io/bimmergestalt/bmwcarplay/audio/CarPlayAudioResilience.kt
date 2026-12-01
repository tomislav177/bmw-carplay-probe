package io.bimmergestalt.bmwcarplay.audio

/**
 * Pure-Kotlin wireless CarPlay audio resilience helpers:
 *
 * 1. **RTCP Retransmit Request parser** (`PT = 0xD5` / `0xD6`): parses the 8-byte mini-RTCP
 *    packet sent by the head unit to our advertised `controlPort` when a 2.4 GHz Wi-Fi UDP audio
 *    packet is lost or delayed (`[0x80][0xD5|0xD6][0x00][0x01][firstSeq BE16][count BE16]`).
 * 2. **[RtpResendRingBuffer]**: thread-safe 512-packet circular cache of exact encrypted RTP wire
 *    packets (~10.9 s at 48 kHz AAC-LC), aligned with AirTunes's 9-bit sequence wrap window.
 * 3. **[AudioPacerPolicy]**: monotonic wall-clock pacing math that smooths Android `AudioRecord`
 *    (`REMOTE_SUBMIX` 20 ms / 960-sample HAL ticks vs 21.33 ms / 1024-sample AAC frames) and
 *    `MediaCodec` bursts into steady UDP intervals without introducing latency drift or clicks.
 */
object CarPlayAudioResilience {

    const val PT_RETRANSMIT_REQUEST = 0xD5
    const val PT_RETRANSMIT_ALT = 0xD6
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
     * Parses an incoming RTCP retransmit request packet from the head unit.
     * Returns `null` if the datagram is too short, not RTP/RTCP v2, or not a retransmit request.
     */
    fun parseRetransmitRequest(data: ByteArray, length: Int = data.size): RetransmitRequest? {
        val len = minOf(length, data.size)
        if (len < MIN_RETRANSMIT_PACKET_BYTES) return null

        val version = (data[0].toInt() and 0xC0) ushr 6
        if (version != 2) return null

        val pt = data[1].toInt() and 0xFF
        if (pt != PT_RETRANSMIT_REQUEST && pt != PT_RETRANSMIT_ALT) return null

        val firstSeq = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val rawCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        val clampedCount = if (rawCount <= 0) 1 else rawCount.coerceAtMost(MAX_RETRANSMIT_BURST)
        return RetransmitRequest(
            payloadType = pt,
            firstSequence = firstSeq,
            count = clampedCount,
        )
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
     * Computes the next monotonic send deadline, re-anchoring cleanly to `nowNs + intervalNs` if
     * the thread was stalled longer than [RESYNC_LAG_THRESHOLD_NS] (prevents burst storms).
     */
    fun nextDeadlineNanos(prevDeadlineNs: Long, nowNs: Long, intervalNs: Long): Long {
        if (prevDeadlineNs <= 0L) return nowNs + intervalNs
        if ((nowNs - prevDeadlineNs) > RESYNC_LAG_THRESHOLD_NS) return nowNs + intervalNs
        return prevDeadlineNs + intervalNs
    }
}
