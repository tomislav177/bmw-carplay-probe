package io.bimmergestalt.bmwcarplay.airplay.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspMessageMatchingTest {

    @Test
    fun selectsExactCseqAndPreservesPipelinedTrailingMessages() {
        val msgs = listOf(
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 26),
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 27),
        )
        val sel = RtspMessageMatching.selectResponse(msgs, expectedCseq = 26)
        assertEquals(0, sel.matchedIndex)
        assertTrue(sel.skippedStaleIndices.isEmpty())
        assertEquals(1, sel.remainingStartIndex)
    }

    @Test
    fun skipsStaleTimedOutResponseAndMatchesExpectedCseq() {
        val msgs = listOf(
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 24),
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 25),
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 26),
        )
        val sel = RtspMessageMatching.selectResponse(msgs, expectedCseq = 26)
        assertEquals(2, sel.matchedIndex)
        assertEquals(listOf(0, 1), sel.skippedStaleIndices)
        assertEquals(3, sel.remainingStartIndex)
    }

    @Test
    fun dropsAllStaleMessagesWhenExpectedHasNotArrivedYet() {
        val msgs = listOf(
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 24),
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 25),
        )
        val sel = RtspMessageMatching.selectResponse(msgs, expectedCseq = 26)
        assertNull(sel.matchedIndex)
        assertEquals(listOf(0, 1), sel.skippedStaleIndices)
        assertEquals(2, sel.remainingStartIndex)
    }

    @Test
    fun preservesFutureCseqInBuffer() {
        val msgs = listOf(
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 25),
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", 28),
        )
        val sel = RtspMessageMatching.selectResponse(msgs, expectedCseq = 26)
        assertNull(sel.matchedIndex)
        assertEquals(listOf(0), sel.skippedStaleIndices)
        assertEquals(1, sel.remainingStartIndex)
    }

    @Test
    fun acceptsResponseWithoutCseqHeaderAsFallback() {
        val msgs = listOf(
            RtspMessageMatching.MessageSummary("RTSP/1.0 200 OK", null),
        )
        val sel = RtspMessageMatching.selectResponse(msgs, expectedCseq = 12)
        assertEquals(0, sel.matchedIndex)
        assertTrue(sel.skippedStaleIndices.isEmpty())
        assertEquals(1, sel.remainingStartIndex)
    }

    @Test
    fun feedbackTimeoutToleranceAllowsTransientSpikesBeforeBreaking() {
        assertTrue(RtspMessageMatching.shouldContinueAfterFeedbackTimeout(1))
        assertTrue(RtspMessageMatching.shouldContinueAfterFeedbackTimeout(2))
        assertFalse(RtspMessageMatching.shouldContinueAfterFeedbackTimeout(3))
        assertFalse(RtspMessageMatching.shouldContinueAfterFeedbackTimeout(4))
    }

    @Test
    fun detectsClosedControlSocketErrorsAndAllowsFallbackOnlyForNonFatalErrors() {
        assertTrue(
            RtspMessageMatching.isControlSocketClosedError(
                java.io.IOException("BMW zatvorio RTSP kontrolni socket (EOF) čekajući odgovor na GET /info"),
            ),
        )
        assertTrue(RtspMessageMatching.isControlSocketClosedError(java.io.IOException("Broken pipe")))
        assertTrue(RtspMessageMatching.isControlSocketClosedError(java.io.EOFException("eof")))
        assertTrue(
            RtspMessageMatching.isControlSocketClosedError(
                RuntimeException("wrapper", java.net.SocketException("Connection reset")),
            ),
        )
        assertFalse(RtspMessageMatching.isControlSocketClosedError(java.net.SocketTimeoutException("Read timed out")))
        assertFalse(RtspMessageMatching.isControlSocketClosedError(IllegalStateException("bplist parse error")))
    }

    @Test
    fun earlySessionRetryMatchesEofResetAndBrokenPipeFromLiveLog() {
        assertTrue(RtspMessageMatching.shouldAutoRetryEarlySessionError("BMW zatvorio RTSP kontrolni socket (EOF)"))
        assertTrue(RtspMessageMatching.shouldAutoRetryEarlySessionError("Broken pipe"))
        assertTrue(RtspMessageMatching.shouldAutoRetryEarlySessionError("Connection reset by peer"))
        assertTrue(RtspMessageMatching.shouldAutoRetryEarlySessionError("write failed: EPIPE"))
        assertFalse(RtspMessageMatching.shouldAutoRetryEarlySessionError("Sve 3 HomeKit pairing strategije odbijene"))
    }
}
