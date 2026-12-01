package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CarPlayAudioResilienceTest {

    @Test
    fun parseRetransmitRequest_parsesStandard0xD5And0xD6WithWrapAndClamp() {
        // 8-byte RTCP retransmit request: V=2 (0x80), PT=0xD5, len=0x0001, seq=0xFFFE, count=4
        val reqD5 = byteArrayOf(
            0x80.toByte(),
            0xD5.toByte(),
            0x00,
            0x01,
            0xFF.toByte(),
            0xFE.toByte(),
            0x00,
            0x04,
        )
        val parsed = CarPlayAudioResilience.parseRetransmitRequest(reqD5)
        assertNotNull(parsed)
        assertEquals(0xD5, parsed!!.payloadType)
        assertEquals(0xFFFE, parsed.firstSequence)
        assertEquals(4, parsed.count)
        assertArrayEquals(intArrayOf(0xFFFE, 0xFFFF, 0x0000, 0x0001), parsed.sequences())

        // 0xD6 variant with excessive count is clamped to MAX_RETRANSMIT_BURST (16)
        val reqD6 = byteArrayOf(
            0x80.toByte(),
            0xD6.toByte(),
            0x00,
            0x01,
            0x01,
            0x23,
            0x00,
            0x64,
        )
        val parsedD6 = CarPlayAudioResilience.parseRetransmitRequest(reqD6)
        assertNotNull(parsedD6)
        assertEquals(0xD6, parsedD6!!.payloadType)
        assertEquals(0x0123, parsedD6.firstSequence)
        assertEquals(CarPlayAudioResilience.MAX_RETRANSMIT_BURST, parsedD6.count)

        // Zero count defaults safely to 1 packet
        val reqZeroCount = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0x00, 0x01, 0x00, 0x2A, 0x00, 0x00)
        assertEquals(1, CarPlayAudioResilience.parseRetransmitRequest(reqZeroCount)?.count)
    }

    @Test
    fun parseRetransmitRequest_rejectsShortOrNonRetransmitPackets() {
        assertNull(CarPlayAudioResilience.parseRetransmitRequest(ByteArray(7)))
        // Wrong RTP version (V=1)
        assertNull(
            CarPlayAudioResilience.parseRetransmitRequest(
                byteArrayOf(0x40, 0xD5.toByte(), 0x00, 0x01, 0x00, 0x01, 0x00, 0x01),
            ),
        )
        // Sync packet PT=0xD4 is not a retransmit request
        assertNull(
            CarPlayAudioResilience.parseRetransmitRequest(
                byteArrayOf(0x80.toByte(), 0xD4.toByte(), 0x00, 0x01, 0x00, 0x01, 0x00, 0x01),
            ),
        )
    }

    @Test
    fun rtpResendRingBuffer_handlesWrapAroundAndPreventsStaleHits() {
        val ring = RtpResendRingBuffer(capacity = 512)
        val pkt0 = byteArrayOf(1, 2, 3)
        val pkt512 = byteArrayOf(4, 5, 6)
        val pktWrap = byteArrayOf(7, 8, 9)

        ring.store(0, pkt0)
        assertArrayEquals(pkt0, ring.lookup(0))
        assertNull(ring.lookup(512)) // same slot index, different seq -> must NOT match!

        // Overwrite slot 0 with seq 512
        ring.store(512, pkt512)
        assertNull(ring.lookup(0)) // old seq evicted
        assertArrayEquals(pkt512, ring.lookup(512))

        // 16-bit wraparound at 65535 -> 0
        ring.store(0xFFFF, pktWrap)
        assertArrayEquals(pktWrap, ring.lookup(0xFFFF))

        ring.clear()
        assertNull(ring.lookup(512))
        assertNull(ring.lookup(0xFFFF))
    }

    @Test
    fun audioPacerPolicy_keepsExactNominalCadenceAndGentlyTrimsBursts() {
        val nominal = AudioPacerPolicy.nominalIntervalNs(sampleRate = 48_000, samplesPerFrame = 1024)
        assertEquals(21_333_333L, nominal)

        // Sweet spot (0..2 frames): exact 1.000x
        assertEquals(nominal, AudioPacerPolicy.adjustedIntervalNs(nominal, queueDepth = 1))
        assertEquals(nominal, AudioPacerPolicy.adjustedIntervalNs(nominal, queueDepth = 2))

        // Mild burst (3..4 frames): -1.5%
        assertEquals((nominal * 985L) / 1000L, AudioPacerPolicy.adjustedIntervalNs(nominal, queueDepth = 3))

        // Larger burst (>=5 frames): -3.5%
        assertEquals((nominal * 965L) / 1000L, AudioPacerPolicy.adjustedIntervalNs(nominal, queueDepth = 6))

        // Normal monotonic tick advances without drift
        val t0 = 1_000_000_000L
        assertEquals(t0 + nominal, AudioPacerPolicy.nextDeadlineNanos(0L, t0, nominal))
        assertEquals(t0 + 2 * nominal, AudioPacerPolicy.nextDeadlineNanos(t0 + nominal, t0 + nominal + 500_000L, nominal))

        // Severe OS stall (>120 ms behind) re-anchors to now + interval to prevent burst storms
        val stalledNow = t0 + 500_000_000L
        assertEquals(stalledNow + nominal, AudioPacerPolicy.nextDeadlineNanos(t0, stalledNow, nominal))
    }
}
