package io.bimmergestalt.bmwcarplay.audio

import io.bimmergestalt.bmwcarplay.airplay.crypto.AirPlayCrypto
import io.bimmergestalt.bmwcarplay.airplay.rtsp.TimingServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayAudioFramingTest {

    @Test
    fun rtpAudioPacketEncryptsWithModernAadAndTrailingNonce() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val payload = ByteArray(128) { (it * 13 + 1).toByte() }
        val nonceCounter = 0x0102030405060708L

        val packet = CarPlayAudioFraming.buildRtpAudioPacket(
            payloadType = 102,
            marker = true,
            sequence = 0x1234,
            rtpTimestamp = 0x0001_2000L,
            payload = payload,
            streamKey = key,
            nonceCounter = nonceCounter,
        )

        assertEquals(
            CarPlayAudioFraming.RTP_HEADER_BYTES + payload.size + CarPlayAudioFraming.CHACHA_TAG_BYTES + CarPlayAudioFraming.NONCE_TAIL_BYTES,
            packet.size,
        )

        // RTP header verification
        assertEquals(0x80.toByte(), packet[0])
        assertEquals((0x80 or 102).toByte(), packet[1]) // M=1, PT=102
        assertEquals(0x12.toByte(), packet[2])
        assertEquals(0x34.toByte(), packet[3])
        // Timestamp BE32 = 0x00012000
        assertArrayEquals(byteArrayOf(0x00, 0x01, 0x20, 0x00), packet.copyOfRange(4, 8))
        // SSRC = 0
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), packet.copyOfRange(8, 12))

        // Receiver-side reconstruction: 12B nonce = 4 zero bytes + trailing 8B LE counter; AAD = header[4..11]
        val nonce = ByteArray(12)
        System.arraycopy(packet, packet.size - 8, nonce, 4, 8)
        assertArrayEquals(AirPlayCrypto.nonce64(nonceCounter), nonce)

        val aad = packet.copyOfRange(4, 12)
        val ciphertextAndTag = packet.copyOfRange(12, packet.size - 8)
        val decrypted = AirPlayCrypto.chachaOpen(key, nonce, ciphertextAndTag, aad)
        assertArrayEquals(payload, decrypted)
    }

    @Test
    fun audioSyncPacketMatchesExact20ByteCarPlayLayout() {
        val ntp8 = TimingServer.ntp64BigEndianFromNanos(12_345_678_901L)
        val firstPkt = CarPlayAudioFraming.buildAudioSyncPacket(
            sequence = 0,
            currentRtpTimestamp = 1024L,
            nextRtpTimestamp = 2048L,
            ntpBigEndian8 = ntp8,
            isFirst = true,
        )
        assertEquals(CarPlayAudioFraming.SYNC_PACKET_BYTES, firstPkt.size)
        assertEquals(0x90.toByte(), firstPkt[0]) // V=2, X=1 on first sync
        assertEquals(0xD4.toByte(), firstPkt[1]) // PT=0xD4
        assertArrayEquals(byteArrayOf(0x00, 0x00), firstPkt.copyOfRange(2, 4))
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x04, 0x00), firstPkt.copyOfRange(4, 8))
        assertArrayEquals(ntp8, firstPkt.copyOfRange(8, 16))
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x08, 0x00), firstPkt.copyOfRange(16, 20))

        val nextPkt = CarPlayAudioFraming.buildAudioSyncPacket(
            sequence = 5,
            currentRtpTimestamp = 48_000L,
            nextRtpTimestamp = 49_024L,
            ntpBigEndian8 = ntp8,
            isFirst = false,
        )
        assertEquals(0x80.toByte(), nextPkt[0]) // V=2, X=0 after first sync
        assertEquals(0xD4.toByte(), nextPkt[1])
        assertEquals(5.toByte(), nextPkt[3])
    }

    @Test
    fun computePeakPcm16MeasuresSilenceAndExtremes() {
        assertEquals(0, CarPlayAudioFraming.computePeakPcm16(ByteArray(16)))
        // +12345 (0x3039) LE and -32768 (0x8000) LE
        val pcm = byteArrayOf(0x39, 0x30, 0x00, 0x80.toByte())
        assertEquals(32768, CarPlayAudioFraming.computePeakPcm16(pcm))
        val pcmPos = byteArrayOf(0x39, 0x30, 0x10, 0x00)
        assertEquals(12345, CarPlayAudioFraming.computePeakPcm16(pcmPos))
    }
}
