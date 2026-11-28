package io.bimmergestalt.bmwcarplay.audio

/**
 * Pure-Kotlin detector for apps that opt out of Android's `AudioPlaybackCapture` API via DRM /
 * `ALLOW_CAPTURE_BY_NONE` (most notably official Spotify and Netflix).
 *
 * When Android reports an active `USAGE_MEDIA` / `USAGE_GAME` player while the captured PCM
 * stream delivers pure digital silence continuously for [silenceThresholdMs], emits
 * [Event.DrmSilenceDetected] once until real audio signal returns or playback stops.
 */
class DrmSilenceDetector(
    private val silenceThresholdMs: Long = DEFAULT_SILENCE_THRESHOLD_MS,
    private val signalPeakThreshold: Int = DEFAULT_SIGNAL_PEAK_THRESHOLD,
) {
    companion object {
        const val DEFAULT_SILENCE_THRESHOLD_MS = 4_500L
        const val DEFAULT_SIGNAL_PEAK_THRESHOLD = 8
    }

    enum class Event {
        NONE,
        DRM_SILENCE_DETECTED,
        SIGNAL_RECOVERED,
    }

    private var silentPlaybackStartMs: Long = -1L
    private var warningActive: Boolean = false

    val isWarningActive: Boolean
        get() = warningActive

    fun reset() {
        silentPlaybackStartMs = -1L
        warningActive = false
    }

    fun onCaptureSample(
        nowMs: Long,
        hasActiveMediaPlayer: Boolean,
        peak: Int,
    ): Event {
        if (peak > signalPeakThreshold) {
            silentPlaybackStartMs = -1L
            if (warningActive) {
                warningActive = false
                return Event.SIGNAL_RECOVERED
            }
            return Event.NONE
        }

        if (!hasActiveMediaPlayer) {
            silentPlaybackStartMs = -1L
            return Event.NONE
        }

        if (silentPlaybackStartMs < 0L) {
            silentPlaybackStartMs = nowMs
            return Event.NONE
        }

        if (!warningActive && nowMs - silentPlaybackStartMs >= silenceThresholdMs) {
            warningActive = true
            return Event.DRM_SILENCE_DETECTED
        }

        return Event.NONE
    }
}
