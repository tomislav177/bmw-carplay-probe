package io.bimmergestalt.bmwcarplay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOwnershipStateMachineTest {

    @Test
    fun borrowPausesRtpOnlyAndNeverTearsDownOrUnmutesPhoneSpeaker() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        assertTrue(sm.audioStreamOpen)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(sm.shouldIncludeAudioInScreenReclaim)

        val borrowActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_BORROW)
        assertTrue(sm.audioStreamOpen)
        assertFalse(sm.shouldEmitRtp)
        assertTrue("Borrow (PDC/chime) must keep phone muted", sm.shouldMutePhoneSpeaker)
        assertTrue(sm.shouldIncludeAudioInScreenReclaim)
        assertEquals(1, borrowActions.size)
        assertTrue(borrowActions[0] is AudioOwnershipStateMachine.Action.PauseRtp)
        assertFalse(borrowActions.any { it is AudioOwnershipStateMachine.Action.TeardownAudioStreamAndAckCarTake })
        assertFalse(borrowActions.any { it is AudioOwnershipStateMachine.Action.PausePhoneMediaAndRestoreSpeaker })

        val unborrowActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNBORROW)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertEquals(1, unborrowActions.size)
        assertTrue(unborrowActions[0] is AudioOwnershipStateMachine.Action.ResumeRtp)
    }

    @Test
    fun takeForFmRadioTearsDownAudioStreamAndUntakeReopensWithoutPrematureMute() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)

        val takeActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        assertTrue(sm.takenByCar)
        assertFalse(sm.shouldEmitRtp)
        assertFalse("Phone speaker must be unmuted while FM owns audio", sm.shouldMutePhoneSpeaker)
        assertFalse(
            "Viewing CarPlay map while on FM must NOT reclaim mainAudio",
            sm.shouldIncludeAudioInScreenReclaim,
        )
        assertTrue(takeActions.any { it is AudioOwnershipStateMachine.Action.TeardownAudioStreamAndAckCarTake })
        assertTrue(takeActions.any { it is AudioOwnershipStateMachine.Action.PausePhoneMediaAndRestoreSpeaker })

        // Simulate async RTSP TEARDOWN completing
        sm.onAudioStreamTornDown()
        assertFalse(sm.audioStreamOpen)

        // Pressing a second FM preset (duplicate take=1 while stream is already torn down) is a clean no-op
        assertTrue(sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE).isEmpty())

        // BMW sends untake=2 -> must request stream reopen and NOT mute before stream reopens
        val untakeActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNTAKE)
        assertFalse(sm.takenByCar)
        assertTrue(untakeActions.any { it is AudioOwnershipStateMachine.Action.ReopenAudioStreamAndResume })
        assertFalse(
            "Must never mute phone speaker before mid-session SETUP succeeds",
            untakeActions.any { it is AudioOwnershipStateMachine.Action.MutePhoneSpeakerIfEnabled },
        )
        assertFalse(sm.shouldMutePhoneSpeaker)
        assertFalse(sm.shouldEmitRtp)

        // Once mid-session SETUP succeeds
        sm.onAudioStreamReopened()
        assertTrue(sm.audioStreamOpen)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(sm.shouldIncludeAudioInScreenReclaim)
    }

    @Test
    fun untakeResumesImmediatelyWhenStreamStayedOpen() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        // Legacy mode (teardown disabled): audioStreamOpen remains true
        assertTrue(sm.audioStreamOpen)

        val untakeActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNTAKE)
        assertFalse(sm.takenByCar)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(untakeActions.any { it is AudioOwnershipStateMachine.Action.ResumeRtp })
        assertTrue(untakeActions.any { it is AudioOwnershipStateMachine.Action.MutePhoneSpeakerIfEnabled })
    }

    @Test
    fun unborrowDoesNotResumeRtpWhileCarStillHoldsTake() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onAudioStreamTornDown()
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_BORROW)

        val unborrowActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_UNBORROW)
        assertTrue(unborrowActions.isEmpty())
        assertFalse(sm.shouldEmitRtp)
        assertFalse(sm.shouldMutePhoneSpeaker)
    }

    @Test
    fun userInitiatedRetakeReopensStreamAndKeepsPhoneUnmutedUntilBmwConfirms() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onAudioStreamTornDown()

        val startActions = sm.onUserInitiatedRetakeStarted()
        assertEquals(listOf(AudioOwnershipStateMachine.Action.RetakeAudioAndReopenStream), startActions)
        assertTrue(sm.reclaimPending)
        assertFalse("Hard rule: never mute while retake is still unconfirmed", sm.shouldMutePhoneSpeaker)

        // Mid-session SETUP succeeds during confirmation window -> phone MUST STILL stay unmuted
        sm.onAudioStreamReopened()
        assertTrue(sm.audioStreamOpen)
        assertFalse("Hard rule: phone stays unmuted during 1.2s confirmation window", sm.shouldMutePhoneSpeaker)

        val confirmedActions = sm.onRetakeConfirmed()
        assertFalse(sm.reclaimPending)
        assertFalse(sm.takenByCar)
        assertTrue(sm.shouldEmitRtp)
        assertTrue(sm.shouldMutePhoneSpeaker)
        assertTrue(confirmedActions.any { it is AudioOwnershipStateMachine.Action.ResumeRtp })
        assertTrue(confirmedActions.any { it is AudioOwnershipStateMachine.Action.MutePhoneSpeakerIfEnabled })
    }

    @Test
    fun counterTakeDuringPendingRetakeAfterReopenTearsDownStreamAndKeepsPhoneUnmuted() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onAudioStreamTornDown()
        sm.onUserInitiatedRetakeStarted()
        sm.onAudioStreamReopened()
        assertTrue(sm.reclaimPending)
        assertTrue(sm.audioStreamOpen)

        // BMW rejects by sending take=1 again before confirm window finishes -> must tear down newly opened stream!
        val counterActions = sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        assertFalse(sm.reclaimPending)
        assertTrue(sm.takenByCar)
        assertFalse(sm.shouldMutePhoneSpeaker)
        assertTrue(counterActions.any { it is AudioOwnershipStateMachine.Action.TeardownAudioStreamAndAckCarTake })
        assertTrue(counterActions.any { it is AudioOwnershipStateMachine.Action.PausePhoneMediaAndRestoreSpeaker })

        // Late confirm callback becomes a no-op
        assertTrue(sm.onRetakeConfirmed().isEmpty())
        assertFalse(sm.shouldMutePhoneSpeaker)
    }

    @Test
    fun retakeRejectionLeavesCarInControlAndPhoneUnmuted() {
        val sm = AudioOwnershipStateMachine(carPlayAudioConfigured = true)
        sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE)
        sm.onAudioStreamTornDown()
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
        assertFalse(sm.audioStreamOpen)
        assertFalse(sm.shouldEmitRtp)
        assertFalse(sm.shouldMutePhoneSpeaker)
        assertFalse(sm.shouldIncludeAudioInScreenReclaim)
        assertTrue(sm.onCarAudioTransfer(AudioOwnershipStateMachine.TRANSFER_TAKE).isEmpty())
        assertTrue(sm.onUserInitiatedRetakeStarted().isEmpty())
    }
}
