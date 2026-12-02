package io.bimmergestalt.bmwcarplay.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight Android AccessibilityService enabling live BMW touchscreen & iDrive back-channel
 * control over mirrored Android apps (Google Maps, Waze, Spotify, TuneIn, etc.) without root.
 *
 * Capabilities:
 * - Hybrid atomic-tap + live-streaming-drag touch injection via [TouchGestureEngine] targeting
 *   [Display.DEFAULT_DISPLAY] explicitly (never ambiguous with our VirtualDisplay).
 * - Global system navigation (`GLOBAL_ACTION_BACK`, `GLOBAL_ACTION_HOME`).
 * - Background Activity Launch (BAL)-exempt app launching when tapping icons in the BMW CarPlay Dock.
 * - Passive foreground package tracking (`TYPE_WINDOW_STATE_CHANGED`) so the CarPlay Dock highlights
 *   the currently active app. Does NOT inspect window text/content (`canRetrieveWindowContent=false`).
 * - Zero-interference `1×1` transparent `TYPE_ACCESSIBILITY_OVERLAY` with `FLAG_KEEP_SCREEN_ON`
 *   during active BMW road-trip sessions so Samsung One UI never dims or locks the phone while
 *   TuneIn, Spotify, NewPipe, Radarbot, or Home screen is in the foreground.
 */
class BmwTouchAccessibilityService : AccessibilityService() {

    companion object {
        private val instanceRef = AtomicReference<WeakReference<BmwTouchAccessibilityService>?>(null)

        val instance: BmwTouchAccessibilityService?
            get() = instanceRef.get()?.get()

        private val _isActive = MutableStateFlow(false)
        val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

        private val _canPerformGestures = MutableStateFlow(false)
        val canPerformGestures: StateFlow<Boolean> = _canPerformGestures.asStateFlow()

        private val _foregroundPackage = MutableStateFlow<String?>(null)
        val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

        private val desiredKeepScreenOn = AtomicBoolean(false)

        @Volatile
        private var diagnosticLogger: DiagnosticLogger? = null

        fun attachLogger(logger: DiagnosticLogger?) {
            diagnosticLogger = logger
        }

        /**
         * Enables or disables the transparent `FLAG_KEEP_SCREEN_ON` accessibility overlay across
         * all apps during an active BMW CarPlay session. Safe to call from any thread.
         */
        fun setKeepScreenOnOverlay(enabled: Boolean) {
            desiredKeepScreenOn.set(enabled)
            instance?.applyKeepScreenOnOverlayAsync(enabled)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var keepScreenOnOverlayView: View? = null
    private var currentStroke: GestureDescription.StrokeDescription? = null
    private var lastStrokeEndX: Float = 0f
    private var lastStrokeEndY: Float = 0f
    private val gestureDispatchCount = AtomicInteger(0)
    private val gestureCancelCount = AtomicInteger(0)
    private val gestureFailCount = AtomicInteger(0)

    private val gestureEngine = TouchGestureEngine(
        nowMs = SystemClock::uptimeMillis,
        scheduleTimer = { delayMs, onFire ->
            val runnable = Runnable { onFire() }
            mainHandler.postDelayed(runnable, delayMs)
            TouchGestureEngine.Cancellable { mainHandler.removeCallbacks(runnable) }
        },
        onTap = { x, y, durationMs ->
            dispatchAtomicTapOnMain(x, y, durationMs)
        },
        onSwipe = { fromX, fromY, toX, toY, durationMs ->
            dispatchAtomicSwipeOnMain(fromX, fromY, toX, toY, durationMs)
        },
        onStartStroke = { fromX, fromY, toX, toY, durationMs, willContinue ->
            dispatchInitialStrokeOnMain(fromX, fromY, toX, toY, durationMs, willContinue)
        },
        onContinueStroke = { fromX, fromY, toX, toY, durationMs, willContinue ->
            dispatchContinuedStrokeOnMain(fromX, fromY, toX, toY, durationMs, willContinue)
        },
    )

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            gestureEngine.onStrokeCompleted()
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            currentStroke = null
            val cancels = gestureCancelCount.incrementAndGet()
            if (cancels <= 10 || cancels % 10 == 0) {
                diagnosticLogger?.log(
                    "DODIR",
                    "⚠ Android prekinuo gestu (onCancelled #$cancels) — resetiram stanje dodira",
                )
            }
            gestureEngine.onStrokeCancelled()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef.set(WeakReference(this))
        val caps = runCatching { serviceInfo?.capabilities ?: 0 }.getOrDefault(0)
        val hasGestures = (caps and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        _canPerformGestures.value = hasGestures
        _isActive.value = true
        gestureDispatchCount.set(0)
        gestureCancelCount.set(0)
        gestureFailCount.set(0)
        diagnosticLogger?.log(
            "DODIR",
            "✓ Usluga Pristupačnosti spojena (canPerformGestures=$hasGestures, caps=0x${caps.toString(16)})",
        )
        if (desiredKeepScreenOn.get()) {
            applyKeepScreenOnOverlayOnMain(true)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
            // Ignore transient SystemUI / IME windows so the dock keeps highlighting the active user app
            if (pkg == "com.android.systemui" || pkg.contains("inputmethod") || pkg.contains("honeyboard")) {
                return
            }
            _foregroundPackage.value = pkg
        }
    }

    override fun onInterrupt() {
        resetTouch()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupState()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupState()
        super.onDestroy()
    }

    fun injectTouch(down: Boolean, phoneX: Float, phoneY: Float) {
        mainHandler.post {
            gestureEngine.onTouch(down, phoneX, phoneY)
        }
    }

    fun resetTouch() {
        mainHandler.post {
            currentStroke = null
            gestureEngine.reset()
        }
    }

    fun performBack(): Boolean = runCatching {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }.getOrDefault(false)

    fun performHome(): Boolean = runCatching {
        performGlobalAction(GLOBAL_ACTION_HOME)
    }.getOrDefault(false)

    fun launchAppFromService(intent: Intent): Boolean = runCatching {
        startActivity(intent)
        true
    }.getOrDefault(false)

    private fun dispatchAtomicTapOnMain(x: Float, y: Float, durationMs: Long): Boolean {
        val safeX = x.coerceAtLeast(0f)
        val safeY = y.coerceAtLeast(0f)
        val path = Path().apply {
            moveTo(safeX, safeY)
        }
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceAtLeast(1L),
            false,
        )
        currentStroke = null
        return submitGesture(stroke, label = "TAP (${safeX.toInt()},${safeY.toInt()}) ${durationMs}ms")
    }

    private fun dispatchAtomicSwipeOnMain(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
    ): Boolean {
        val sx = fromX.coerceAtLeast(0f)
        val sy = fromY.coerceAtLeast(0f)
        val ex = toX.coerceAtLeast(0f)
        val ey = toY.coerceAtLeast(0f)
        val path = buildStrokePath(sx, sy, ex, ey)
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceAtLeast(1L),
            false,
        )
        currentStroke = null
        return submitGesture(
            stroke,
            label = "SWIPE (${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()}) ${durationMs}ms",
        )
    }

    private fun dispatchInitialStrokeOnMain(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
        willContinue: Boolean,
    ): Boolean {
        val sx = fromX.coerceAtLeast(0f)
        val sy = fromY.coerceAtLeast(0f)
        val ex = toX.coerceAtLeast(0f)
        val ey = toY.coerceAtLeast(0f)
        val path = buildStrokePath(sx, sy, ex, ey)
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceAtLeast(1L),
            willContinue,
        )
        currentStroke = if (willContinue) stroke else null
        lastStrokeEndX = ex
        lastStrokeEndY = ey
        val ok = submitGesture(
            stroke,
            label = "DRAG-START (${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()}) cont=$willContinue",
        )
        if (!ok) {
            currentStroke = null
        }
        return ok
    }

    private fun dispatchContinuedStrokeOnMain(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
        willContinue: Boolean,
    ): Boolean {
        val prev = currentStroke ?: return false
        // Guarantee bitwise match with previous stroke's exact end point as required by StrokeDescription.continueStroke
        val sx = lastStrokeEndX
        val sy = lastStrokeEndY
        val ex = toX.coerceAtLeast(0f)
        val ey = toY.coerceAtLeast(0f)
        val path = buildStrokePath(sx, sy, ex, ey)
        val nextStroke = runCatching {
            prev.continueStroke(path, 0L, durationMs.coerceAtLeast(1L), willContinue)
        }.onFailure { e ->
            diagnosticLogger?.log("DODIR", "⚠ continueStroke iznimka (${fromX.toInt()},${fromY.toInt()}): ${e.message}")
        }.getOrNull() ?: run {
            currentStroke = null
            return false
        }
        currentStroke = if (willContinue) nextStroke else null
        lastStrokeEndX = ex
        lastStrokeEndY = ey
        val ok = submitGesture(
            nextStroke,
            label = if (!willContinue) "DRAG-END (${ex.toInt()},${ey.toInt()})" else null,
        )
        if (!ok) {
            currentStroke = null
        }
        return ok
    }

    private fun submitGesture(
        stroke: GestureDescription.StrokeDescription,
        label: String?,
    ): Boolean {
        val gesture = GestureDescription.Builder()
            .setDisplayId(Display.DEFAULT_DISPLAY)
            .addStroke(stroke)
            .build()
        val ok = runCatching {
            dispatchGesture(gesture, gestureCallback, mainHandler)
        }.onFailure { e ->
            val fails = gestureFailCount.incrementAndGet()
            if (fails <= 10 || fails % 10 == 0) {
                diagnosticLogger?.log("DODIR", "✗ dispatchGesture iznimka (#$fails): ${e.message}")
            }
        }.getOrDefault(false)

        if (ok) {
            val n = gestureDispatchCount.incrementAndGet()
            if (label != null && (n <= 12 || n % 40 == 0)) {
                diagnosticLogger?.log("DODIR", "✓ Gesta #$n: $label")
            }
        } else {
            val fails = gestureFailCount.incrementAndGet()
            if (fails <= 10 || fails % 10 == 0) {
                diagnosticLogger?.log(
                    "DODIR",
                    "✗ dispatchGesture vratio FALSE (#$fails, ${label ?: "CONT"}, canPerformGestures=${_canPerformGestures.value}) — provjeri Pristupačnost u Postavkama!",
                )
            }
        }
        return ok
    }

    private fun buildStrokePath(fromX: Float, fromY: Float, toX: Float, toY: Float): Path =
        Path().apply {
            moveTo(fromX, fromY)
            if (fromX != toX || fromY != toY) {
                lineTo(toX, toY)
            }
        }

    private fun applyKeepScreenOnOverlayAsync(enabled: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyKeepScreenOnOverlayOnMain(enabled)
        } else {
            mainHandler.post { applyKeepScreenOnOverlayOnMain(enabled) }
        }
    }

    private fun applyKeepScreenOnOverlayOnMain(enabled: Boolean) {
        val wm = getSystemService(WindowManager::class.java) ?: return
        if (enabled) {
            if (keepScreenOnOverlayView != null) return
            runCatching {
                val view = View(this).apply {
                    alpha = 0f
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val lp = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    title = "BMWCarPlayKeepScreenOn"
                }
                wm.addView(view, lp)
                keepScreenOnOverlayView = view
            }.onFailure { e ->
                diagnosticLogger?.log("DODIR", "Napomena: keep-screen-on overlay nije dodan (${e.message})")
            }
        } else {
            val view = keepScreenOnOverlayView ?: return
            keepScreenOnOverlayView = null
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun cleanupState() {
        mainHandler.removeCallbacksAndMessages(null)
        applyKeepScreenOnOverlayOnMain(false)
        currentStroke = null
        gestureEngine.reset()
        val current = instanceRef.get()
        if (current?.get() === this) {
            instanceRef.compareAndSet(current, null)
        }
        _isActive.value = false
        _canPerformGestures.value = false
    }
}
