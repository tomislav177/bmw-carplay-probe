package io.bimmergestalt.bmwcarplay.audio

/**
 * Pure-Kotlin state machine governing CarPlay `mainAudio` (resourceID = 2) ownership and
 * dynamic RTSP audio stream lifecycle (`SETUP` / `TEARDOWN` for `type=102` / `type=100`) between
 * the phone and the BMW head unit (`HU_ENTRYNAV2`, `AirTunes/280.33.8`).
 *
 * Separates Apple CarPlay resource transfer types:
 * - `transferType = 1` (**take**, e.g. user pressed BMW radio preset 1–8 / FM):
 *   tears down ONLY the audio stream (`RTSP TEARDOWN { streams: [{ type: 102 }] }`) and acknowledges
 *   `modesChanged (mainAudio = entity 2)` so BMW releases its DSP for FM radio without dropping
 *   the CarPlay video session (`type=110`), pauses phone media, and restores phone speaker volume
 *   so Google Maps prompts remain audible on the phone.
 * - `transferType = 2` (**untake**, e.g. user selected CarPlay audio in BMW Media):
 *   re-opens the audio stream (`SETUP type=102`) if torn down, resumes RTP, and re-mutes the phone
 *   speaker (if user mute setting is enabled).
 * - `transferType = 3` (**borrow**, transient PDC chime or BMW system announcement):
 *   pauses RTP ONLY — NEVER tears down the audio stream and NEVER unmutes the phone speaker.
 * - `transferType = 4` (**unborrow**, transient borrow finished):
 *   resumes RTP (if BMW does not also hold `take`).
 *
 * Hard safety invariants:
 * - [shouldMutePhoneSpeaker] is strictly `false` while [takenByCar] or [reclaimPending] is `true`,
 *   preventing total silence if BMW refuses an audio re-take.
 * - [shouldIncludeAudioInScreenReclaim] is strictly `false` while [takenByCar] is `true`, so
 *   tapping the CarPlay tile to view Google Maps while listening to FM radio NEVER steals audio
 *   back from the radio.
 */
class AudioOwnershipStateMachine(
    val carPlayAudioConfigured: Boolean,
) {
    companion object {
        const val TRANSFER_TAKE = 1L
        const val TRANSFER_UNTAKE = 2L
        const val TRANSFER_BORROW = 3L
        const val TRANSFER_UNBORROW = 4L
    }

    sealed class Action {
        data class PauseRtp(val reason: String) : Action()
        data class ResumeRtp(val reason: String) : Action()
        data class TeardownAudioStreamAndAckCarTake(val reason: String) : Action()
        data class ReopenAudioStreamAndResume(val reason: String) : Action()
        data object PausePhoneMediaAndRestoreSpeaker : Action()
        data object MutePhoneSpeakerIfEnabled : Action()
        data object RetakeAudioAndReopenStream : Action()
    }

    @Volatile
    var takenByCar: Boolean = false
        private set

    @Volatile
    var borrowedByCar: Boolean = false
        private set

    @Volatile
    var reclaimPending: Boolean = false
        private set

    @Volatile
    var audioStreamOpen: Boolean = carPlayAudioConfigured
        private set

    val shouldEmitRtp: Boolean
        get() = carPlayAudioConfigured && audioStreamOpen && !takenByCar && !borrowedByCar

    /**
     * Hard rule: only mute the phone speaker when CarPlay audio is configured, the BMW audio
     * stream is open, AND confirmed owned by CarPlay (never while BMW holds `take`, while the
     * stream is torn down, or while a re-take is unconfirmed).
     */
    val shouldMutePhoneSpeaker: Boolean
        get() = carPlayAudioConfigured && audioStreamOpen && !takenByCar && !reclaimPending

    /**
     * When reclaiming the BMW display (`requestUI` / `eNOTIFICATION_DONE`), only include
     * `resourceID = 2` (`mainAudio`) if BMW has NOT explicitly taken audio for FM/DAB/media.
     */
    val shouldIncludeAudioInScreenReclaim: Boolean
        get() = carPlayAudioConfigured && !takenByCar

    @Synchronized
    fun onAudioStreamTornDown() {
        audioStreamOpen = false
    }

    @Synchronized
    fun onAudioStreamReopened() {
        if (carPlayAudioConfigured) {
            audioStreamOpen = true
        }
    }

    @Synchronized
    fun onCarAudioTransfer(transferType: Long): List<Action> {
        if (!carPlayAudioConfigured) return emptyList()
        val actions = ArrayList<Action>()
        when (transferType) {
            TRANSFER_TAKE -> {
                val wasTaken = takenByCar
                val wasPending = reclaimPending
                val wasStreamOpen = audioStreamOpen
                takenByCar = true
                reclaimPending = false
                if (!wasTaken || wasPending || wasStreamOpen) {
                    actions.add(
                        Action.TeardownAudioStreamAndAckCarTake("BMW preuzeo zvuk (take=1, npr. FM radio)"),
                    )
                }
                if (!wasTaken || wasPending) {
                    actions.add(Action.PausePhoneMediaAndRestoreSpeaker)
                }
            }

            TRANSFER_UNTAKE -> {
                val wasTaken = takenByCar
                val wasEmitting = shouldEmitRtp
                val needsReopen = !audioStreamOpen
                takenByCar = false
                reclaimPending = false
                if (needsReopen) {
                    // Caller re-opens SETUP stream first, calls onAudioStreamReopened(), and ONLY
                    // then mutes the phone speaker (never mute before stream reopen succeeds).
                    actions.add(Action.ReopenAudioStreamAndResume("BMW oslobodio zvuk (untake=2)"))
                } else {
                    if (!wasEmitting && shouldEmitRtp) {
                        actions.add(Action.ResumeRtp("BMW oslobodio zvuk (untake=2)"))
                    }
                    if (wasTaken) {
                        actions.add(Action.MutePhoneSpeakerIfEnabled)
                    }
                }
            }

            TRANSFER_BORROW -> {
                val wasEmitting = shouldEmitRtp
                borrowedByCar = true
                if (wasEmitting) {
                    actions.add(Action.PauseRtp("BMW privremeno posudio zvuk (borrow=3)"))
                }
            }

            TRANSFER_UNBORROW -> {
                val wasEmitting = shouldEmitRtp
                borrowedByCar = false
                if (!wasEmitting && shouldEmitRtp) {
                    actions.add(Action.ResumeRtp("BMW vratio posuđeni zvuk (unborrow=4)"))
                }
            }
        }
        return actions
    }

    /**
     * Initiates an explicit or playback-triggered re-take while BMW holds `take`.
     * Keeps the phone speaker UNMUTED until [onRetakeConfirmed] is called.
     */
    @Synchronized
    fun onUserInitiatedRetakeStarted(): List<Action> {
        if (!carPlayAudioConfigured || !takenByCar || reclaimPending) return emptyList()
        reclaimPending = true
        return listOf(Action.RetakeAudioAndReopenStream)
    }

    /**
     * Called once BMW responds `200 OK` to our audio re-take (+ mid-session `SETUP` if torn down)
     * AND does not counter-take during the confirmation window.
     */
    @Synchronized
    fun onRetakeConfirmed(): List<Action> {
        if (!carPlayAudioConfigured || !reclaimPending) return emptyList()
        val wasEmitting = shouldEmitRtp
        reclaimPending = false
        takenByCar = false
        val actions = ArrayList<Action>()
        if (!wasEmitting && shouldEmitRtp) {
            actions.add(Action.ResumeRtp("BMW potvrdio povrat CarPlay zvuka"))
        }
        if (audioStreamOpen) {
            actions.add(Action.MutePhoneSpeakerIfEnabled)
        }
        return actions
    }

    /**
     * Called if BMW rejects the re-take or counter-takes immediately; leaves phone speaker unmuted.
     */
    @Synchronized
    fun onRetakeRejected() {
        reclaimPending = false
    }
}
