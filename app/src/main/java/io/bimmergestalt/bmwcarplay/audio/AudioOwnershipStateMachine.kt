package io.bimmergestalt.bmwcarplay.audio

/**
 * Pure-Kotlin state machine governing CarPlay `mainAudio` (resourceID = 2) ownership between
 * the phone and the BMW head unit (`HU_ENTRYNAV2`).
 *
 * Separates Apple CarPlay resource transfer types:
 * - `transferType = 1` (**take**, e.g. user switched BMW source to FM/DAB radio):
 *   pauses RTP, pauses phone media, and restores phone speaker volume so navigation prompts remain
 *   audible on the phone while FM radio plays.
 * - `transferType = 2` (**untake**, BMW released audio back to CarPlay):
 *   resumes RTP and re-mutes the phone speaker (if user mute setting is enabled).
 * - `transferType = 3` (**borrow**, transient PDC chime or BMW system announcement):
 *   pauses RTP ONLY — NEVER unmutes the phone speaker so media never leaks out of the phone.
 * - `transferType = 4` (**unborrow**, transient borrow finished):
 *   resumes RTP (if BMW does not also hold `take`).
 *
 * Hard safety invariant:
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
        data object PausePhoneMediaAndRestoreSpeaker : Action()
        data object MutePhoneSpeakerIfEnabled : Action()
        data object OptionalReplyAudioTakenByAccessory : Action()
        data object SendRetakeAudioModesChanged : Action()
    }

    var takenByCar: Boolean = false
        private set

    var borrowedByCar: Boolean = false
        private set

    var reclaimPending: Boolean = false
        private set

    val shouldEmitRtp: Boolean
        get() = carPlayAudioConfigured && !takenByCar && !borrowedByCar

    /**
     * Hard rule: only mute the phone speaker when CarPlay audio is configured AND confirmed owned
     * by CarPlay (never while BMW holds `take` or while a re-take is unconfirmed).
     */
    val shouldMutePhoneSpeaker: Boolean
        get() = carPlayAudioConfigured && !takenByCar && !reclaimPending

    /**
     * When reclaiming the BMW display (`requestUI` / `eNOTIFICATION_DONE`), only include
     * `resourceID = 2` (`mainAudio`) if BMW has NOT explicitly taken audio for FM/DAB/media.
     */
    val shouldIncludeAudioInScreenReclaim: Boolean
        get() = carPlayAudioConfigured && !takenByCar

    @Synchronized
    fun onCarAudioTransfer(transferType: Long): List<Action> {
        if (!carPlayAudioConfigured) return emptyList()
        val actions = ArrayList<Action>()
        when (transferType) {
            TRANSFER_TAKE -> {
                val wasTaken = takenByCar
                val wasEmitting = shouldEmitRtp
                takenByCar = true
                reclaimPending = false
                if (wasEmitting) {
                    actions.add(Action.PauseRtp("BMW preuzeo zvuk (take=1, npr. FM radio)"))
                }
                if (!wasTaken) {
                    actions.add(Action.PausePhoneMediaAndRestoreSpeaker)
                }
                actions.add(Action.OptionalReplyAudioTakenByAccessory)
            }

            TRANSFER_UNTAKE -> {
                val wasTaken = takenByCar
                val wasEmitting = shouldEmitRtp
                takenByCar = false
                reclaimPending = false
                if (!wasEmitting && shouldEmitRtp) {
                    actions.add(Action.ResumeRtp("BMW oslobodio zvuk (untake=2)"))
                }
                if (wasTaken) {
                    actions.add(Action.MutePhoneSpeakerIfEnabled)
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
        return listOf(Action.SendRetakeAudioModesChanged)
    }

    /**
     * Called once BMW responds `200 OK` to our audio re-take AND does not counter-take during
     * the confirmation window.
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
        actions.add(Action.MutePhoneSpeakerIfEnabled)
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
