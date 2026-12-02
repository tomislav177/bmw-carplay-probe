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

    @Test
    fun recentMediaBeforeFocusLoss_matchesChromiumSpotifyWebReverseOrder() {
        // Reproduces session_20261201_200336_1.log:
        // FM at 10_000, aktivanMedij=true at 16_024, AUDIOFOCUS_LOSS 133ms later at 16_157
        assertTrue(
            CarPlayAudioSender.hasRecentMediaBeforeFocusLoss(
                nowMs = 16_157L,
                lastMediaActiveSeenAtMs = 16_024L,
                carTookAudioAtMs = 10_000L,
            ),
        )

        // Stale media seen right as FM was pressed (<1.5s settle) must NOT match
        assertFalse(
            CarPlayAudioSender.hasRecentMediaBeforeFocusLoss(
                nowMs = 11_500L,
                lastMediaActiveSeenAtMs = 10_500L,
                carTookAudioAtMs = 10_000L,
            ),
        )

        // Old media seen >2.5s before AUDIOFOCUS_LOSS must NOT match
        assertFalse(
            CarPlayAudioSender.hasRecentMediaBeforeFocusLoss(
                nowMs = 20_000L,
                lastMediaActiveSeenAtMs = 16_000L,
                carTookAudioAtMs = 10_000L,
            ),
        )
    }

    @Test
    fun fallbackRetake_suppressedDuringActiveVoiceCall() {
        assertFalse(
            CarPlayAudioSender.shouldTriggerFallbackMediaRetake(
                carOwnsAudio = true,
                holdingPauseFocus = false,
                prevMediaActive = false,
                nowMediaActive = true,
                nowMs = 32_000L,
                carTookAudioAtMs = 10_000L,
                lastFallbackRetakeAtMs = 0L,
                inVoiceCall = true,
            ),
        )
    }
}
