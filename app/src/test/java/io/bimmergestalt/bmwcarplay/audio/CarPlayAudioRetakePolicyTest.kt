package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayAudioRetakePolicyTest {

    @Test
    fun fallbackRetake_recoversTuneInAndNewPipeAfterExpiredFocusLossWindow() {
        // Reproduces session_20261201_182340.log:
        // FM1 at t=10_000, phantom AUDIOFOCUS_LOSS lost guard focus (holdingPauseFocus=false),
        // 10s window expired, then TuneIn starts at t=32_000 (aktivanMedij: false -> true).
        assertTrue(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = false,
                nowMediaActive = true,
                nowMs = 32_000L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 0L,
            ),
        )
    }

    @Test
    fun fallbackRetake_doesNotTriggerDuringInitialFmSettleOrWhenGuardFocusHeld() {
        // Within 1.5s of FM1 press (media still pausing)
        assertFalse(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = false,
                nowMediaActive = true,
                nowMs = 10_800L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 0L,
            ),
        )

        // Normal case where guard focus is still held -> wait for genuine AUDIOFOCUS_LOSS
        assertFalse(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = true,
                prevMediaActive = false,
                nowMediaActive = true,
                nowMs = 32_000L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 0L,
            ),
        )
    }

    @Test
    fun fallbackRetake_ignoresNonMediaOrAlreadyActiveOrCooldown() {
        // Google Maps / Radarbot voice prompt (not USAGE_MEDIA -> nowMediaActive=false)
        assertFalse(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = false,
                nowMediaActive = false,
                nowMs = 32_000L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 0L,
            ),
        )

        // Already active (not a fresh false -> true transition)
        assertFalse(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = true,
                nowMediaActive = true,
                nowMs = 32_000L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 0L,
            ),
        )

        // Within 3s cooldown after previous fallback retake attempt
        assertFalse(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = false,
                nowMediaActive = true,
                nowMs = 34_000L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 32_000L,
            ),
        )

        // After 3s cooldown passes, a subsequent app (e.g. NewPipe) can trigger cleanly
        assertTrue(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = false,
                nowMediaActive = true,
                nowMs = 35_500L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 32_000L,
            ),
        )
    }
}
