package io.bimmergestalt.bmwcarplay.spotify

/**
 * Pure-Kotlin PCM16-LE audio mixer combining Android `AudioPlaybackCapture` frames with
 * embedded Spotify Connect PCM frames using saturation clamping (zero wrap-around distortion).
 */
object PcmAudioMixer {

    /**
     * Mixes [secondary] into [primary] in place over [lengthBytes] (rounded down to 2-byte samples).
     *
     * Fast path: if [primaryPeak] is effectively silent (`<= 16`), copies [secondary] directly
     * into [primary] without sample-by-sample math (typical case when Spotify Connect plays).
     */
    fun mixInPlace(
        primary: ByteArray,
        secondary: ByteArray,
        lengthBytes: Int,
        primaryPeak: Int,
    ) {
        val aligned = (minOf(lengthBytes, primary.size, secondary.size) / 2) * 2
        if (aligned <= 0) return

        if (primaryPeak <= 16) {
            System.arraycopy(secondary, 0, primary, 0, aligned)
            return
        }

        var i = 0
        while (i < aligned) {
            val s1 = (primary[i].toInt() and 0xFF) or (primary[i + 1].toInt() shl 8)
            val s2 = (secondary[i].toInt() and 0xFF) or (secondary[i + 1].toInt() shl 8)
            val sum = (s1 + s2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            primary[i] = (sum and 0xFF).toByte()
            primary[i + 1] = ((sum ushr 8) and 0xFF).toByte()
            i += 2
        }
    }
}
