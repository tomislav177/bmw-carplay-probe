package io.bimmergestalt.bmwcarplay.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchGestureEngineTest {

    private data class RecordedGesture(
        val kind: String,
        val fromX: Float,
        val fromY: Float,
        val toX: Float,
        val toY: Float,
        val durationMs: Long,
        val willContinue: Boolean,
    )

    private class FakeTimerHost {
        private data class Scheduled(var cancelled: Boolean = false, val action: () -> Unit)
        private val pending = ArrayList<Scheduled>()

        fun schedule(@Suppress("UNUSED_PARAMETER") delayMs: Long, onFire: () -> Unit): TouchGestureEngine.Cancellable {
            val item = Scheduled(action = onFire)
            pending.add(item)
            return TouchGestureEngine.Cancellable { item.cancelled = true }
        }

        fun fireLatest() {
            val item = pending.lastOrNull { !it.cancelled } ?: return
            item.cancelled = true
            item.action()
        }

        fun activeCount(): Int = pending.count { !it.cancelled }
    }

    private fun newEngine(
        nowProvider: () -> Long,
        timers: FakeTimerHost,
        recorded: MutableList<RecordedGesture>,
    ): TouchGestureEngine = TouchGestureEngine(
        nowMs = nowProvider,
        scheduleTimer = timers::schedule,
        onTap = { x, y, dur ->
            recorded.add(RecordedGesture("TAP", x, y, x, y, dur, false))
            true
        },
        onSwipe = { fx, fy, tx, ty, dur ->
            recorded.add(RecordedGesture("SWIPE", fx, fy, tx, ty, dur, false))
            true
        },
        onStartStroke = { fx, fy, tx, ty, dur, cont ->
            recorded.add(RecordedGesture("START", fx, fy, tx, ty, dur, cont))
            true
        },
        onContinueStroke = { fx, fy, tx, ty, dur, cont ->
            recorded.add(RecordedGesture("CONT", fx, fy, tx, ty, dur, cont))
            true
        },
    )

    @Test
    fun `Real BMW touchscreen tap with small road wobble dispatches single atomic non-continuing TAP`() {
        var now = 1000L
        val timers = FakeTimerHost()
        val gestures = ArrayList<RecordedGesture>()
        val engine = newEngine({ now }, timers, gestures)

        // Matches real BMW X1 F48 165 ms tap with ~30 px phone-space wobble
        engine.onTouch(down = true, x = 2201f, y = 942f)
        now += 40L
        engine.onTouch(down = true, x = 2205f, y = 936f)
        now += 60L
        engine.onTouch(down = true, x = 2212f, y = 924f)
        now += 65L
        engine.onTouch(down = false, x = 2215f, y = 918f)

        assertEquals(0, timers.activeCount())
        assertEquals(1, gestures.size)
        assertEquals("TAP", gestures[0].kind)
        assertFalse(gestures[0].willContinue)
        assertEquals(2201f, gestures[0].fromX, 0.01f)
        assertEquals(942f, gestures[0].fromY, 0.01f)
        assertEquals(TouchGestureEngine.TAP_DURATION_MS, gestures[0].durationMs)

        // Tap finishes -> engine returns cleanly to IDLE
        now += TouchGestureEngine.TAP_DURATION_MS
        engine.onStrokeCompleted()
        assertEquals(1, gestures.size)
    }

    @Test
    fun `Live map drag promotes immediately past tap slop and streams smoothly until release`() {
        var now = 5000L
        val timers = FakeTimerHost()
        val gestures = ArrayList<RecordedGesture>()
        val engine = newEngine({ now }, timers, gestures)

        engine.onTouch(true, 100f, 200f)
        assertEquals(0, gestures.size)
        assertEquals(1, timers.activeCount())

        // Move > TAP_SLOP_PX (42 px) -> immediately cancels hold timer & starts live streaming drag
        now += 20L
        engine.onTouch(true, 180f, 220f)
        assertEquals(0, timers.activeCount())
        assertEquals(1, gestures.size)
        assertEquals("START", gestures[0].kind)
        assertTrue(gestures[0].willContinue)
        assertEquals(100f, gestures[0].fromX, 0.01f)
        assertEquals(180f, gestures[0].toX, 0.01f)

        // Drag further and complete first chunk
        now += 20L
        engine.onTouch(true, 300f, 260f)
        now += 20L
        engine.onStrokeCompleted()
        assertEquals(2, gestures.size)
        assertEquals("CONT", gestures[1].kind)
        assertTrue(gestures[1].willContinue)
        assertEquals(180f, gestures[1].fromX, 0.01f)
        assertEquals(300f, gestures[1].toX, 0.01f)

        // Lift finger -> next completion dispatches finishing willContinue=false segment
        now += 15L
        engine.onTouch(false, 320f, 270f)
        now += 25L
        engine.onStrokeCompleted()
        assertEquals(3, gestures.size)
        assertEquals("CONT", gestures[2].kind)
        assertFalse(gestures[2].willContinue)
        assertEquals(300f, gestures[2].fromX, 0.01f)
        assertEquals(320f, gestures[2].toX, 0.01f)
    }

    @Test
    fun `Stationary hold promotes to continuing long-press when hold timer fires`() {
        var now = 3000L
        val timers = FakeTimerHost()
        val gestures = ArrayList<RecordedGesture>()
        val engine = newEngine({ now }, timers, gestures)

        engine.onTouch(true, 600f, 400f)
        assertEquals(0, gestures.size)

        now += TouchGestureEngine.HOLD_PROMOTE_MS
        timers.fireLatest()

        assertEquals(1, gestures.size)
        assertEquals("START", gestures[0].kind)
        assertTrue(gestures[0].willContinue)
        assertEquals(600f, gestures[0].fromX, 0.01f)
        assertEquals(600f, gestures[0].toX, 0.01f)

        // Release long press
        now += 300L
        engine.onTouch(false, 600f, 400f)
        engine.onStrokeCompleted()
        assertEquals(2, gestures.size)
        assertEquals("CONT", gestures[1].kind)
        assertFalse(gestures[1].willContinue)
    }

    @Test
    fun `Fast flick lifting past tap slop dispatches single atomic SWIPE`() {
        var now = 4000L
        val timers = FakeTimerHost()
        val gestures = ArrayList<RecordedGesture>()
        val engine = newEngine({ now }, timers, gestures)

        engine.onTouch(true, 400f, 500f)
        now += 60L
        engine.onTouch(false, 650f, 500f)

        assertEquals(1, gestures.size)
        assertEquals("SWIPE", gestures[0].kind)
        assertFalse(gestures[0].willContinue)
        assertEquals(400f, gestures[0].fromX, 0.01f)
        assertEquals(650f, gestures[0].toX, 0.01f)
        assertEquals(60L, gestures[0].durationMs)
    }

    @Test
    fun `Rapid double-tap queues second atomic tap during first tap execution`() {
        var now = 2000L
        val timers = FakeTimerHost()
        val gestures = ArrayList<RecordedGesture>()
        val engine = newEngine({ now }, timers, gestures)

        // Tap 1 executes immediately as atomic TAP -> enters FINISHING
        engine.onTouch(true, 500f, 500f)
        now += 20L
        engine.onTouch(false, 500f, 500f)
        assertEquals(1, gestures.size)
        assertEquals("TAP", gestures[0].kind)

        // Tap 2 arrives and lifts while Tap 1's 45 ms atomic gesture is still in flight
        now += 15L
        engine.onTouch(true, 505f, 505f)
        now += 15L
        engine.onTouch(false, 505f, 505f)
        assertEquals(1, gestures.size)

        // Tap 1 finishes -> queued Tap 2 fires immediately as second atomic TAP!
        now += 15L
        engine.onStrokeCompleted()
        assertEquals(2, gestures.size)
        assertEquals("TAP", gestures[1].kind)
        assertFalse(gestures[1].willContinue)
        assertEquals(505f, gestures[1].fromX, 0.01f)
    }

    @Test
    fun `Watchdog recovers automatically if Android drops GestureResultCallback`() {
        var now = 10_000L
        val timers = FakeTimerHost()
        val gestures = ArrayList<RecordedGesture>()
        val engine = newEngine({ now }, timers, gestures)

        // Dispatch an atomic tap and never deliver onStrokeCompleted()
        engine.onTouch(true, 100f, 100f)
        now += 20L
        engine.onTouch(false, 100f, 100f)
        assertEquals(1, gestures.size)

        // Simulate missing callback for > STUCK_WATCHDOG_MS
        now += TouchGestureEngine.STUCK_WATCHDOG_MS + 100L
        engine.onTouch(true, 250f, 250f)
        now += 20L
        engine.onTouch(false, 250f, 250f)

        assertEquals(2, gestures.size)
        assertEquals("TAP", gestures[1].kind)
        assertEquals(250f, gestures[1].fromX, 0.01f)
    }
}
