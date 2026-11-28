package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrmSilenceDetectorTest {

    @Test
    fun emitsWarningOnlyAfterContinuousSilentActivePlaybackAndClearsOnSignal() {
        val detector = DrmSilenceDetector(silenceThresholdMs = 4_500L, signalPeakThreshold = 8)

        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(1_000L, hasActiveMediaPlayer = true, peak = 0))
        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(5_499L, hasActiveMediaPlayer = true, peak = 0))
        assertFalse(detector.isWarningActive)

        assertEquals(
            DrmSilenceDetector.Event.DRM_SILENCE_DETECTED,
            detector.onCaptureSample(5_500L, hasActiveMediaPlayer = true, peak = 0),
        )
        assertTrue(detector.isWarningActive)

        // Subsequent silent frames must not re-emit warning
        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(9_000L, hasActiveMediaPlayer = true, peak = 0))

        // Real signal clears warning cleanly
        assertEquals(
            DrmSilenceDetector.Event.SIGNAL_RECOVERED,
            detector.onCaptureSample(9_500L, hasActiveMediaPlayer = true, peak = 12_000),
        )
        assertFalse(detector.isWarningActive)
    }

    @Test
    fun idleSilenceWithoutActiveMediaPlayerNeverTriggersWarning() {
        val detector = DrmSilenceDetector(silenceThresholdMs = 4_500L)
        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(0L, hasActiveMediaPlayer = false, peak = 0))
        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(10_000L, hasActiveMediaPlayer = false, peak = 0))
        assertFalse(detector.isWarningActive)
    }

    @Test
    fun pausingPlaybackBeforeThresholdResetsTimer() {
        val detector = DrmSilenceDetector(silenceThresholdMs = 4_500L)
        detector.onCaptureSample(1_000L, hasActiveMediaPlayer = true, peak = 0)
        detector.onCaptureSample(4_000L, hasActiveMediaPlayer = true, peak = 0)
        // Playback pauses
        detector.onCaptureSample(4_500L, hasActiveMediaPlayer = false, peak = 0)
        // Playback resumes at 5_000L -> timer restarts from 5_000L
        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(5_000L, hasActiveMediaPlayer = true, peak = 0))
        assertEquals(DrmSilenceDetector.Event.NONE, detector.onCaptureSample(9_400L, hasActiveMediaPlayer = true, peak = 0))
        assertEquals(
            DrmSilenceDetector.Event.DRM_SILENCE_DETECTED,
            detector.onCaptureSample(9_500L, hasActiveMediaPlayer = true, peak = 0),
        )
    }
}
