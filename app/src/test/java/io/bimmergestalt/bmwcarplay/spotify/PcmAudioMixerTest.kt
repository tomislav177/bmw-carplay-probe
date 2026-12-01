package io.bimmergestalt.bmwcarplay.spotify

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmAudioMixerTest {

    private fun shortsToLeBytes(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i]
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun leBytesToShorts(bytes: ByteArray): List<Int> {
        val out = ArrayList<Int>(bytes.size / 2)
        var i = 0
        while (i + 1 < bytes.size) {
            out.add((bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8))
            i += 2
        }
        return out
    }

    @Test
    fun fastPathCopiesSecondaryWhenPrimaryIsSilent() {
        val primary = shortsToLeBytes(0, 5, -3, 10)
        val secondary = shortsToLeBytes(1_000, -2_000, 15_000, -15_000)

        PcmAudioMixer.mixInPlace(primary, secondary, primary.size, primaryPeak = 10)
        assertEquals(listOf(1_000, -2_000, 15_000, -15_000), leBytesToShorts(primary))
    }

    @Test
    fun saturatingMixClampsOverflowWithoutWrapAround() {
        val primary = shortsToLeBytes(20_000, -25_000, 1_500, -4_000)
        val secondary = shortsToLeBytes(25_000, -20_000, 2_500, 1_000)

        PcmAudioMixer.mixInPlace(primary, secondary, primary.size, primaryPeak = 25_000)
        assertEquals(
            listOf(Short.MAX_VALUE.toInt(), Short.MIN_VALUE.toInt(), 4_000, -3_000),
            leBytesToShorts(primary),
        )
    }
}
