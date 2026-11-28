package io.bimmergestalt.bmwcarplay.audio

import io.bimmergestalt.bmwcarplay.airplay.crypto.AirPlayCrypto
import kotlin.math.abs

/**
 * Pure-Kotlin wire framing and AEAD encryption for CarPlay Realtime Audio over UDP:
 *
 * 1. **Encrypted RTP Audio Packet** (`dataPort`):
 *    ```
 *    [12 B RTP header][ChaCha20-Poly1305 ciphertext + 16 B tag][8 B LE nonce counter]
 *    ```
 *    - RTP header: `V=2`, `PT = streamType` (`102` for AAC-LC, `100` for PCM), `M = 1` on first
 *      packet after RECORD/resume, `seq` (uint16 BE), `rtpTimestamp` (uint32 BE, increments by `spf`),
 *      `SSRC = 0` (4 zero bytes — required by strict OEM head units).
 *    - AAD = RTP header bytes `4..11` (8 bytes: `rtpTimestamp + SSRC`).
 *    - Nonce = `AirPlayCrypto.nonce64(nonceCounter)` (`[0,0,0,0, <8-byte LE counter>]`), with the
 *      exact same 8-byte LE counter appended at the tail so the head unit reconstructs the 12-byte nonce.
 *
 * 2. **RTCP Audio Sync Packet** (`controlPort`, 20 bytes, `PT = 0xD4`, sent every 1 s + on stream start):
 *    ```
 *    [0x90/0x80][0xD4][syncSeq BE16][currentRtpTs BE32][ntp64 BE8][nextRtpTs BE32]
 *    ```
 *    Establishes the RTP-sample ↔ monotonic-NTP clock anchor matching [io.bimmergestalt.bmwcarplay.airplay.rtsp.TimingServer].
 */
object CarPlayAudioFraming {

    const val RTP_HEADER_BYTES = 12
    const val CHACHA_TAG_BYTES = AirPlayCrypto.TAG_SIZE
    const val NONCE_TAIL_BYTES = 8
    const val SYNC_PACKET_BYTES = 20

    private const val RTP_VERSION_2 = 0x80
    private const val RTP_MARKER_BIT = 0x80
    private const val SYNC_FIRST_EXTENSION_BIT = 0x10
    private const val SYNC_PAYLOAD_TYPE = 0xD4

    fun buildRtpAudioPacket(
        payloadType: Int,
        marker: Boolean,
        sequence: Int,
        rtpTimestamp: Long,
        payload: ByteArray,
        streamKey: ByteArray,
        nonceCounter: Long,
    ): ByteArray {
        val header = ByteArray(RTP_HEADER_BYTES)
        header[0] = RTP_VERSION_2.toByte()
        header[1] = ((if (marker) RTP_MARKER_BIT else 0) or (payloadType and 0x7F)).toByte()
        header[2] = ((sequence ushr 8) and 0xFF).toByte()
        header[3] = (sequence and 0xFF).toByte()
        writeBe32(header, 4, rtpTimestamp)
        // Bytes 8..11 remain 0 (SSRC = 0)

        val aad = header.copyOfRange(4, RTP_HEADER_BYTES)
        val nonce = AirPlayCrypto.nonce64(nonceCounter)
        val sealed = AirPlayCrypto.chachaSeal(
            key = streamKey,
            nonce = nonce,
            plaintext = payload,
            aad = aad,
        )

        val wire = ByteArray(RTP_HEADER_BYTES + sealed.size + NONCE_TAIL_BYTES)
        System.arraycopy(header, 0, wire, 0, RTP_HEADER_BYTES)
        System.arraycopy(sealed, 0, wire, RTP_HEADER_BYTES, sealed.size)
        // Trailing 8 bytes = LE nonce counter (bytes 4..11 of nonce64)
        System.arraycopy(nonce, 4, wire, RTP_HEADER_BYTES + sealed.size, NONCE_TAIL_BYTES)
        return wire
    }

    fun buildAudioSyncPacket(
        sequence: Int,
        currentRtpTimestamp: Long,
        nextRtpTimestamp: Long,
        ntpBigEndian8: ByteArray,
        isFirst: Boolean,
    ): ByteArray {
        require(ntpBigEndian8.size == 8) { "NTP mora imati točno 8 bajtova" }
        val packet = ByteArray(SYNC_PACKET_BYTES)
        packet[0] = (RTP_VERSION_2 or if (isFirst) SYNC_FIRST_EXTENSION_BIT else 0).toByte()
        packet[1] = SYNC_PAYLOAD_TYPE.toByte()
        packet[2] = ((sequence ushr 8) and 0xFF).toByte()
        packet[3] = (sequence and 0xFF).toByte()
        writeBe32(packet, 4, currentRtpTimestamp)
        System.arraycopy(ntpBigEndian8, 0, packet, 8, 8)
        writeBe32(packet, 16, nextRtpTimestamp)
        return packet
    }

    /**
     * Computes peak absolute amplitude (`0..32768`) of 16-bit signed little-endian PCM bytes
     * for live signal vs digital-silence diagnostics.
     */
    fun computePeakPcm16(pcmBytes: ByteArray, length: Int = pcmBytes.size): Int {
        val limit = (length.coerceAtMost(pcmBytes.size) / 2) * 2
        var peak = 0
        var i = 0
        while (i < limit) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val magnitude = abs(sample)
            if (magnitude > peak) peak = magnitude
            i += 2
        }
        return peak
    }

    private fun writeBe32(target: ByteArray, offset: Int, value: Long) {
        val v = value.toInt()
        target[offset] = ((v ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((v ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((v ushr 8) and 0xFF).toByte()
        target[offset + 3] = (v and 0xFF).toByte()
    }
}
