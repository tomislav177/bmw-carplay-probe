package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.PortUnreachableException
import java.net.SocketException

class CarPlayAudioResilienceTest {

    @Test
    fun parseRetransmitRequest_parsesStrict0xD5WithWrapAndClampAndRejects0xD6OrZeroCount() {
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

        // Excessive count on 0xD5 is clamped to MAX_RETRANSMIT_BURST (16)
        val reqBurst = byteArrayOf(
            0x80.toByte(),
            0xD5.toByte(),
            0x00,
            0x01,
            0x01,
            0x23,
            0x00,
            0x64,
        )
        val parsedBurst = CarPlayAudioResilience.parseRetransmitRequest(reqBurst)
        assertNotNull(parsedBurst)
        assertEquals(0x0123, parsedBurst!!.firstSequence)
        assertEquals(CarPlayAudioResilience.MAX_RETRANSMIT_BURST, parsedBurst.count)

        // 0xD6 is AirTunes Retransmit Response, NOT Request -> must return null
        val respD6 = byteArrayOf(
            0x80.toByte(),
            0xD6.toByte(),
            0x00,
            0x01,
            0x01,
            0x23,
            0x00,
            0x01,
        )
        assertNull(CarPlayAudioResilience.parseRetransmitRequest(respD6))

        // Zero count is malformed -> must return null
        val reqZeroCount = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0x00, 0x01, 0x00, 0x2A, 0x00, 0x00)
        assertNull(CarPlayAudioResilience.parseRetransmitRequest(reqZeroCount))
    }

    @Test
    fun buildRetransmitResponse_prependsAirTunes0xD6Header() {
        val origWire = byteArrayOf(0x80.toByte(), 0x66, 0x00, 0x07, 0xAA.toByte(), 0xBB.toByte())
        val wrapped = CarPlayAudioResilience.buildRetransmitResponse(origWire)
        assertArrayEquals(
            byteArrayOf(0x80.toByte(), 0xD6.toByte(), 0x00, 0x00, 0x80.toByte(), 0x66, 0x00, 0x07, 0xAA.toByte(), 0xBB.toByte()),
            wrapped,
        )
    }

    @Test
    fun isPortUnreachableError_matchesPortUnreachableAndAndroid17Econnrefused() {
        assertTrue(CarPlayAudioResilience.isPortUnreachableError(PortUnreachableException("ICMP Port Unreachable")))
        assertTrue(CarPlayAudioResilience.isPortUnreachableError(SocketException("sendto failed: ECONNREFUSED (Connection refused)")))
        assertTrue(CarPlayAudioResilience.isPortUnreachableError(IOException("wrap", SocketException("ECONNREFUSED"))))
        assertFalse(CarPlayAudioResilience.isPortUnreachableError(IOException("Network is unreachable")))
        assertFalse(CarPlayAudioResilience.isPortUnreachableError(null))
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
    fun audioPacerPolicy_keepsExactNominalCadenceAndPreventsModerateStallBurstDumps() {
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

        // Moderate stall (70 ms behind prevDeadline, < 120 ms resync) enforces 0.75*interval spacing floor (no 0ms burst!)
        val modStallNow = t0 + 70_000_000L
        val modNext = AudioPacerPolicy.nextDeadlineNanos(t0, modStallNow, nominal)
        assertEquals(modStallNow + (nominal * 3L) / 4L, modNext)

        // Severe OS stall (>120 ms behind) re-anchors to now + interval to prevent burst storms
        val stalledNow = t0 + 500_000_000L
        assertEquals(stalledNow + nominal, AudioPacerPolicy.nextDeadlineNanos(t0, stalledNow, nominal))
    }
}
