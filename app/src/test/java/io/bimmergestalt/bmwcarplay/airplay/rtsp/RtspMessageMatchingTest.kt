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
}
