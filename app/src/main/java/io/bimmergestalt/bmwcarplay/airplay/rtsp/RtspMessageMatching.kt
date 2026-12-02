package io.bimmergestalt.bmwcarplay.airplay.rtsp

/**
 * Pure-Kotlin RTSP/1.0 response matching & keep-alive resilience helpers.
 *
 * Prevents TCP stream desynchronization when a timed-out `POST /command` leaves a late RTSP
 * response in the socket buffer: subsequent requests match by `CSeq` and skip stale responses
 * whose `CSeq < expectedCseq` instead of consuming the wrong response body.
 */
object RtspMessageMatching {

    const val DEFAULT_MAX_CONSECUTIVE_FEEDBACK_TIMEOUTS = 3

    data class MessageSummary(
        val firstLine: String,
        val cseq: Int?,
    )

    data class SelectionResult(
        val matchedIndex: Int?,
        val skippedStaleIndices: List<Int>,
        val remainingStartIndex: Int,
    )

    /**
     * Scans parsed RTSP messages from the control socket buffer to find the response matching
     * [expectedCseq].
     *
     * Rules:
     * - If a message has no numeric `CSeq` header (rare non-standard response), accept it as the
     *   next in-order response.
     * - If a message has `cseq == expectedCseq`, select it immediately and keep any subsequent
     *   messages in the buffer.
     * - If a message has `cseq < expectedCseq`, record it in [SelectionResult.skippedStaleIndices]
     *   and continue scanning.
     * - If a message has `cseq > expectedCseq`, stop scanning (unexpected future response) and
     *   accept it only if no exact match exists? No — keep waiting would stall forever if BMW
     *   never sends `expectedCseq`, so accept it as an out-of-order match only? Better: keep
     *   scanning all buffered messages; if none matches, consume only the stale ones so the
     *   caller reads more bytes from the socket.
     */
    fun selectResponse(
        messages: List<MessageSummary>,
        expectedCseq: Int,
    ): SelectionResult {
        if (messages.isEmpty()) {
            return SelectionResult(
                matchedIndex = null,
                skippedStaleIndices = emptyList(),
                remainingStartIndex = 0,
            )
        }

        val skipped = ArrayList<Int>()
        for (i in messages.indices) {
            val msg = messages[i]
            val cseq = msg.cseq
            when {
                cseq == null || cseq == expectedCseq -> {
                    return SelectionResult(
                        matchedIndex = i,
                        skippedStaleIndices = skipped,
                        remainingStartIndex = i + 1,
                    )
                }

                cseq < expectedCseq -> {
                    skipped.add(i)
                }

                else -> {
                    // Preserve any message with cseq > expectedCseq in the leftover buffer
                    return SelectionResult(
                        matchedIndex = null,
                        skippedStaleIndices = skipped,
                        remainingStartIndex = i,
                    )
                }
            }
        }

        // All buffered messages were stale (cseq < expectedCseq): drop them and read more bytes
        return SelectionResult(
            matchedIndex = null,
            skippedStaleIndices = skipped,
            remainingStartIndex = messages.size,
        )
    }

    /**
     * Returns `true` if the `/feedback` keep-alive loop should tolerate this transient timeout
     * and continue instead of terminating the keep-alive loop.
     */
    fun shouldContinueAfterFeedbackTimeout(
        consecutiveTimeouts: Int,
        maxConsecutiveTimeouts: Int = DEFAULT_MAX_CONSECUTIVE_FEEDBACK_TIMEOUTS,
    ): Boolean = consecutiveTimeouts < maxConsecutiveTimeouts

    /**
     * Returns `true` when [t] (or its immediate cause chain) proves that the RTSP control TCP
     * socket was already closed by the head unit (`EOF`, `Broken pipe`, `Connection reset`, etc.)
     * and must NOT be swallowed into a fallback display mode.
     */
    fun isControlSocketClosedError(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur is java.io.EOFException) return true
            val msg = cur.message.orEmpty()
            if (msg.contains("EOF", ignoreCase = true) ||
                msg.contains("Broken pipe", ignoreCase = true) ||
                msg.contains("Connection reset", ignoreCase = true) ||
                msg.contains("Socket closed", ignoreCase = true) ||
                msg.contains("EPIPE", ignoreCase = true) ||
                msg.contains("ECONNRESET", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Returns `true` when an early CarPlay RTSP setup failure message indicates BMW closed the
     * TCP control channel during bring-up/reconnect so a single 2.2 s automatic recovery retry
     * should run while BMW Wi-Fi is still up.
     */
    fun shouldAutoRetryEarlySessionError(reasonHr: String): Boolean =
        reasonHr.contains("EOF", ignoreCase = true) ||
            reasonHr.contains("reset", ignoreCase = true) ||
            reasonHr.contains("Broken pipe", ignoreCase = true) ||
            reasonHr.contains("EPIPE", ignoreCase = true) ||
            reasonHr.contains("ECONNRESET", ignoreCase = true) ||
            reasonHr.contains("Socket closed", ignoreCase = true)
}
