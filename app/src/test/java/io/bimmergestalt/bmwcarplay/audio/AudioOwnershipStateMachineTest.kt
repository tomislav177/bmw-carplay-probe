package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOwnershipStateMachineTest {

    @Test
    fun borrowPausesRtpOnlyAndNeverUnmutesPhoneSpeaker() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(sm.shouldIncludeAudioInScreenReclaim)

        val borrowActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_BORROW)
        assertFalse(sm.shouldEmitRtp)
        assertTrue("Borrow (PDC/chime) must keep phone muted", sm.shouldMutePhoneSpeaker)
        assertTrue(sm.shouldIncludeAudioInScreenReclaim)
        assertEquals(1, borrowActions.size)
        assertTrue(borrowActions[0] is AudioOwnershipStateMachine.Action.PauseRtp)
        assertFalse(borrowActions.any { it is AudioOwnershipStateMachine.Action.PausePhoneMediaAndRestoreSpeaker })

        val unborrowActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNBORROW)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertEquals(1, unborrowActions.size)
        assertTrue(unborrowActions[0] is AudioOwnershipStateMachine.Action.ResumeRtp)
    }

    @Test
    fun takeForFmRadioPausesMediaRestoresSpeakerAndPreventsScreenReclaimAudioSteal() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)

        val takeActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        assertTrue(sm.takenByCar)
        assertFalse(sm.shouldEmitRtp)
        assertFalse("Phone speaker must be unmuted while FM owns audio", sm.shouldMutePhoneSpeaker)
        assertFalse(
            "Viewing CarPlay map while on FM must NOT reclaim mainAudio",
            sm.shouldIncludeAudioInScreenReclaim,
        )
        assertTrue(takeActions.any { it is AudioOwnershipStateMachine.Action.PauseRtp })
        assertTrue(takeActions.any { it is AudioOwnershipStateMachine.Action.PausePhoneMediaAndRestoreSpeaker })
        assertTrue(takeActions.any { it is AudioOwnershipStateMachine.Action.OptionalReplyAudioTakenByAccessory })

        val untakeActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNTAKE)
        assertFalse(sm.takenByCar)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(sm.shouldIncludeAudioInScreenReclaim)
        assertTrue(untakeActions.any { it is AudioOwnershipStateMachine.Action.ResumeRtp })
        assertTrue(untakeActions.any { it is AudioOwnershipStateMachine.Action.MutePhoneSpeakerIfEnabled })
    }

    @Test
    fun unborrowDoesNotResumeRtpWhileCarStillHoldsTake() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_BORROW)

        val unborrowActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNBORROW)
        assertTrue(unborrowActions.isEmpty())
        assertFalse(sm.shouldEmitRtp)
        assertFalse(sm.shouldMutePhoneSpeaker)
    }

    @Test
    fun userInitiatedRetakeKeepsPhoneUnmutedUntilBmwConfirms() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)

        val startActions = sm.onUserInitiatedRetakeStarted()
        assertEquals(listOf(AudioOwnershipStateMachine.Action.SendRetakeAudioModesChanged), startActions)
        assertTrue(sm.reclaimPending)
        assertFalse("Hard rule: never mute while retake is still unconfirmed", sm.shouldMutePhoneSpeaker)

        val confirmedActions = sm.onRetakeConfirmed()
        assertFalse(sm.reclaimPending)
        assertFalse(sm.takenByCar)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(confirmedActions.any { it is AudioOwnershipStateMachine.Action.ResumeRtp })
        assertTrue(confirmedActions.any { it is AudioOwnershipStateMachine.Action.MutePhoneSpeakerIfEnabled })
    }

    @Test
    fun counterTakeDuringPendingRetakeCancelsConfirmationAndKeepsPhoneUnmuted() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onUserInitiatedRetakeStarted()
        assertTrue(sm.reclaimPending)

        // BMW rejects by sending take=1 again before confirm window finishes
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        assertFalse(sm.reclaimPending)
        assertTrue(sm.takenByCar)
        assertFalse(sm.shouldMutePhoneSpeaker)

        // Late confirm callback becomes a no-op
        assertTrue(sm.onRetakeConfirmed().isEmpty())
        assertFalse(sm.shouldMutePhoneSpeaker)
    }

    @Test
    fun retakeRejectionLeavesCarInControlAndPhoneUnmuted() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onUserInitiatedRetakeStarted()

        sm.onRetakeRejected()
        assertFalse(sm.reclaimPending)
        assertTrue(sm.takenByCar)
        assertFalse(sm.shouldMutePhoneSpeaker)
        assertFalse(sm.shouldEmitRtp)
    }

    @Test
    fun unconfiguredAudioIsCompleteNoOp() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = false)
        assertFalse(sm.shouldEmitRtp)
        assertFalse(sm.shouldMutePhoneSpeaker)
        assertFalse(sm.shouldIncludeAudioInScreenReclaim)
        assertTrue(sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE).isEmpty())
        assertTrue(sm.onUserInitiatedRetakeStarted().isEmpty())
    }
}
