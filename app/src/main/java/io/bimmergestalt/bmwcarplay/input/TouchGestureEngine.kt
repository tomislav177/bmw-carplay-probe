package io.bimmergestalt.bmwcarplay.input

import kotlin.math.hypot

/**
 * Pure-Kotlin hybrid atomic-tap + live-streaming-drag gesture state machine for Android
 * `AccessibilityService.dispatchGesture`.
 *
 * Why hybrid instead of always chaining `willContinue = true`:
 * - On Android 14–17 (including Galaxy S25 One UI), splitting a normal tap (80–250 ms with small
 *   in-car finger wobble) into multiple `continueStroke` Binder IPCs is fragile: any tiny IPC
 *   delay or cancellation turns `ACTION_UP` into `ACTION_CANCEL`, causing Google Maps buttons and
 *   map clicks to silently ignore taps.
 * - With a brief classification window ([HOLD_PROMOTE_MS] = 280 ms, [TAP_SLOP_PX] = 42 px):
 *   1. **Crisp Tap** (`UP` within 280 ms and movement < 42 px): dispatches ONE single atomic
 *      non-continuing `StrokeDescription(..., willContinue = false)` — 100% reliable on every
 *      Android view, button, keyboard key, and Google Maps widget!
 *   2. **Quick Flick / Swipe** (`UP` within 280 ms and movement >= 42 px): dispatches ONE single
 *      atomic non-continuing swipe stroke.
 *   3. **Live Drag / Map Pan** (movement >= 42 px while held): immediately promotes into chained
 *      `continueStroke` streaming so Google Maps / Waze panning tracks the finger in real time.
 *   4. **Long-Press** (held stationary >= 280 ms): promotes into chained `continueStroke` hold
 *      before Android's 400 ms long-press threshold so dropping pins on Maps still works.
 *   5. **Rapid Double-Tap**: queues a second touch arriving during an in-flight atomic tap/finish
 *      and executes it seamlessly upon `onStrokeCompleted()`.
 */
class TouchGestureEngine(
    private val nowMs: () -> Long,
    private val scheduleTimer: (delayMs: Long, onFire: () -> Unit) -> Cancellable,
    private val onTap: (x: Float, y: Float, durationMs: Long) -> Boolean,
    private val onSwipe: (fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long) -> Boolean,
    private val onStartStroke: (
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
        willContinue: Boolean,
    ) -> Boolean,
    private val onContinueStroke: (
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
        willContinue: Boolean,
    ) -> Boolean,
) {
    fun interface Cancellable {
        fun cancel()
    }

    companion object {
        const val TAP_SLOP_PX = 42f
        const val HOLD_PROMOTE_MS = 280L
        const val TAP_DURATION_MS = 45L
        const val SWIPE_MIN_DURATION_MS = 45L
        const val SWIPE_MAX_DURATION_MS = 140L
        const val CHUNK_DURATION_MS = 40L
        const val FINISH_DURATION_MS = 16L
        const val STUCK_WATCHDOG_MS = 700L
    }

    private enum class State {
        IDLE,
        PENDING_CLASSIFY,
        ACTIVE_CONTINUING,
        FINISHING,
    }

    private data class QueuedTouch(
        val downX: Float,
        val downY: Float,
        var latestX: Float,
        var latestY: Float,
        var stillDown: Boolean,
        val downAtMs: Long,
    )

    private val lock = Any()
    private var state: State = State.IDLE
    private var lastDispatchAtMs: Long = 0L
    private var fingerDown: Boolean = false
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downAtMs: Long = 0L
    private var strokeEndX: Float = 0f
    private var strokeEndY: Float = 0f
    private var targetX: Float = 0f
    private var targetY: Float = 0f
    private var queued: QueuedTouch? = null
    private var holdTimer: Cancellable? = null
    private var holdTimerGen: Long = 0L

    fun onTouch(down: Boolean, x: Float, y: Float) {
        val action: (() -> Unit)? = synchronized(lock) {
            val now = nowMs()
            if ((state == State.ACTIVE_CONTINUING || state == State.FINISHING) &&
                (now - lastDispatchAtMs) > STUCK_WATCHDOG_MS
            ) {
                resetLocked()
            }

            if (down) {
                when (state) {
                    State.IDLE -> {
                        beginPendingClassifyLocked(x, y, now, HOLD_PROMOTE_MS)
                        null
                    }

                    State.PENDING_CLASSIFY -> {
                        fingerDown = true
                        targetX = x
                        targetY = y
                        if (distance(downX, downY, x, y) >= TAP_SLOP_PX) {
                            cancelHoldTimerLocked()
                            val startX = downX
                            val startY = downY
                            strokeEndX = x
                            strokeEndY = y
                            state = State.ACTIVE_CONTINUING
                            lastDispatchAtMs = now
                            {
                                val ok = onStartStroke(startX, startY, x, y, CHUNK_DURATION_MS, true)
                                if (!ok) reset()
                            }
                        } else {
                            null
                        }
                    }

                    State.ACTIVE_CONTINUING -> {
                        fingerDown = true
                        targetX = x
                        targetY = y
                        null
                    }

                    State.FINISHING -> {
                        val q = queued
                        if (q == null) {
                            queued = QueuedTouch(x, y, x, y, stillDown = true, downAtMs = now)
                        } else {
                            q.latestX = x
                            q.latestY = y
                            q.stillDown = true
                        }
                        null
                    }
                }
            } else {
                when (state) {
                    State.IDLE -> null

                    State.PENDING_CLASSIFY -> {
                        cancelHoldTimerLocked()
                        fingerDown = false
                        val startX = downX
                        val startY = downY
                        val elapsed = (now - downAtMs).coerceIn(SWIPE_MIN_DURATION_MS, SWIPE_MAX_DURATION_MS)
                        val moved = distance(startX, startY, x, y)
                        state = State.FINISHING
                        lastDispatchAtMs = now
                        if (moved < TAP_SLOP_PX) {
                            {
                                val ok = onTap(startX, startY, TAP_DURATION_MS)
                                if (!ok) reset()
                            }
                        } else {
                            {
                                val ok = onSwipe(startX, startY, x, y, elapsed)
                                if (!ok) reset()
                            }
                        }
                    }

                    State.ACTIVE_CONTINUING -> {
                        fingerDown = false
                        targetX = x
                        targetY = y
                        null
                    }

                    State.FINISHING -> {
                        queued?.let { q ->
                            q.latestX = x
                            q.latestY = y
                            q.stillDown = false
                        }
                        null
                    }
                }
            }
        }
        action?.invoke()
    }

    /** Called by `GestureResultCallback.onCompleted` when the currently executing gesture ends. */
    fun onStrokeCompleted() {
        val action: (() -> Unit)? = synchronized(lock) {
            val now = nowMs()
            when (state) {
                State.IDLE, State.PENDING_CLASSIFY -> null

                State.ACTIVE_CONTINUING -> {
                    val fromX = strokeEndX
                    val fromY = strokeEndY
                    val toX = targetX
                    val toY = targetY
                    strokeEndX = toX
                    strokeEndY = toY
                    lastDispatchAtMs = now
                    if (fingerDown) {
                        {
                            val ok = onContinueStroke(fromX, fromY, toX, toY, CHUNK_DURATION_MS, true)
                            if (!ok) reset()
                        }
                    } else {
                        state = State.FINISHING
                        {
                            val ok = onContinueStroke(fromX, fromY, toX, toY, FINISH_DURATION_MS, false)
                            if (!ok) reset()
                        }
                    }
                }

                State.FINISHING -> {
                    val q = queued
                    queued = null
                    if (q == null) {
                        state = State.IDLE
                        fingerDown = false
                        null
                    } else if (!q.stillDown) {
                        // A complete rapid second tap/swipe already lifted while the previous gesture finished
                        val moved = distance(q.downX, q.downY, q.latestX, q.latestY)
                        val elapsed = (now - q.downAtMs).coerceIn(SWIPE_MIN_DURATION_MS, SWIPE_MAX_DURATION_MS)
                        state = State.FINISHING
                        lastDispatchAtMs = now
                        if (moved < TAP_SLOP_PX) {
                            {
                                val ok = onTap(q.downX, q.downY, TAP_DURATION_MS)
                                if (!ok) reset()
                            }
                        } else {
                            {
                                val ok = onSwipe(q.downX, q.downY, q.latestX, q.latestY, elapsed)
                                if (!ok) reset()
                            }
                        }
                    } else if (distance(q.downX, q.downY, q.latestX, q.latestY) >= TAP_SLOP_PX) {
                        // Queued second touch already started dragging
                        fingerDown = true
                        downX = q.downX
                        downY = q.downY
                        downAtMs = q.downAtMs
                        strokeEndX = q.latestX
                        strokeEndY = q.latestY
                        targetX = q.latestX
                        targetY = q.latestY
                        state = State.ACTIVE_CONTINUING
                        lastDispatchAtMs = now
                        {
                            val ok = onStartStroke(q.downX, q.downY, q.latestX, q.latestY, CHUNK_DURATION_MS, true)
                            if (!ok) reset()
                        }
                    } else {
                        val remainingHold = (HOLD_PROMOTE_MS - (now - q.downAtMs)).coerceAtLeast(1L)
                        beginPendingClassifyLocked(q.downX, q.downY, q.downAtMs, remainingHold)
                        targetX = q.latestX
                        targetY = q.latestY
                        null
                    }
                }
            }
        }
        action?.invoke()
    }

    /** Called by `GestureResultCallback.onCancelled` when Android interrupts a gesture. */
    fun onStrokeCancelled() {
        reset()
    }

    fun reset() {
        synchronized(lock) {
            resetLocked()
        }
    }

    private fun beginPendingClassifyLocked(x: Float, y: Float, downTimestampMs: Long, holdDelayMs: Long) {
        cancelHoldTimerLocked()
        fingerDown = true
        downX = x
        downY = y
        downAtMs = downTimestampMs
        strokeEndX = x
        strokeEndY = y
        targetX = x
        targetY = y
        state = State.PENDING_CLASSIFY
        val gen = ++holdTimerGen
        holdTimer = scheduleTimer(holdDelayMs) {
            onHoldPromoteTimerFired(gen)
        }
    }

    private fun onHoldPromoteTimerFired(expectedGen: Long) {
        val action: (() -> Unit)? = synchronized(lock) {
            if (expectedGen != holdTimerGen || state != State.PENDING_CLASSIFY || !fingerDown) {
                return@synchronized null
            }
            holdTimer = null
            val now = nowMs()
            val startX = downX
            val startY = downY
            val curX = targetX
            val curY = targetY
            strokeEndX = curX
            strokeEndY = curY
            state = State.ACTIVE_CONTINUING
            lastDispatchAtMs = now
            {
                val ok = onStartStroke(startX, startY, curX, curY, CHUNK_DURATION_MS, true)
                if (!ok) reset()
            }
        }
        action?.invoke()
    }

    private fun cancelHoldTimerLocked() {
        holdTimerGen++
        holdTimer?.cancel()
        holdTimer = null
    }

    private fun resetLocked() {
        cancelHoldTimerLocked()
        state = State.IDLE
        fingerDown = false
        queued = null
        lastDispatchAtMs = 0L
    }

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float =
        hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
}
