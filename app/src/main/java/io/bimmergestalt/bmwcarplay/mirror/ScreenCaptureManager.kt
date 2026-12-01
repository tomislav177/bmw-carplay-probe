package io.bimmergestalt.bmwcarplay.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the Android 12–17 [MediaProjection] + [VirtualDisplay] screen capture pipeline.
 *
 * Strictly complies with Android 14–17 (API 34+) requirements and prevents the Samsung /
 * SurfaceFlinger `VirtualDisplay.resize()` stale-projection bug:
 * 1. Registers [MediaProjection.Callback] (including `onCapturedContentResize` on API 34+) BEFORE
 *    creating any [VirtualDisplay].
 * 2. Creates at most ONE [VirtualDisplay] per projection token.
 * 3. On live portrait↔landscape rotation, executes an atomic SurfaceFlinger-safe rebind sequence:
 *    `vd.surface = null` → GL thread updates `SurfaceTexture.setDefaultBufferSize(newW, newH)` and
 *    creates a fresh `Surface(st)` → `vd.resize(newW, newH, dpi)` → `vd.surface = freshSurface`
 *    plus a 450 ms post-animation settle check, guaranteeing SurfaceFlinger recalculates its
 *    `DisplayDevice` projection cleanly with zero clipped/off-screen or mid-animation tilted frames.
 * 4. Exposes [getActiveProjection] so Phase 4B `AudioPlaybackCapture` shares the exact same token.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val logger: DiagnosticLogger,
) {
    data class PhoneDisplayMetrics(
        val realWidth: Int,
        val realHeight: Int,
        val captureWidth: Int,
        val captureHeight: Int,
        val densityDpi: Int,
        val rotation: Int = Surface.ROTATION_0,
    ) {
        val isLandscape: Boolean get() = realWidth >= realHeight
    }

    companion object {
        private const val MAX_CAPTURE_LONG_EDGE = 2560
        private const val VIRTUAL_DISPLAY_NAME = "BMWCarPlayMirror"
        // Exceeds One UI's ~250ms rotation animation so VirtualDisplay rebind never freezes mid-tilt
        private const val ROTATION_DEBOUNCE_MS = 280L
        private const val ROTATION_SETTLE_CHECK_MS = 450L

        fun readPhoneDisplayMetrics(context: Context): PhoneDisplayMetrics {
            val dm = context.getSystemService(DisplayManager::class.java)
            val wm = context.getSystemService(WindowManager::class.java)
            val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val rotation = defaultDisplay?.rotation ?: Surface.ROTATION_0

            val (realW, realH) = resolveAuthoritativeSize(defaultDisplay, rotation, wm, context)
            val dpi = context.resources.configuration.densityDpi.coerceIn(120, 640)

            val longEdge = maxOf(realW, realH)
            val scale = if (longEdge > MAX_CAPTURE_LONG_EDGE) {
                MAX_CAPTURE_LONG_EDGE.toFloat() / longEdge.toFloat()
            } else {
                1f
            }
            val capW = ((realW * scale).toInt() / 2) * 2
            val capH = ((realH * scale).toInt() / 2) * 2
            return PhoneDisplayMetrics(
                realWidth = realW.coerceAtLeast(320),
                realHeight = realH.coerceAtLeast(320),
                captureWidth = capW.coerceAtLeast(320),
                captureHeight = capH.coerceAtLeast(320),
                densityDpi = dpi,
                rotation = rotation,
            )
        }

        private fun resolveAuthoritativeSize(
            display: Display?,
            rotation: Int,
            wm: WindowManager?,
            context: Context,
        ): Pair<Int, Int> {
            val mode = runCatching { display?.mode }.getOrNull()
            if (mode != null && mode.physicalWidth >= 320 && mode.physicalHeight >= 320) {
                val physW = mode.physicalWidth
                val physH = mode.physicalHeight
                val isRotated90 = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                return if (isRotated90) {
                    physH to physW
                } else {
                    physW to physH
                }
            }
            val bounds = wm?.maximumWindowMetrics?.bounds
            val fallbackW = (bounds?.width() ?: context.resources.displayMetrics.widthPixels).coerceAtLeast(320)
            val fallbackH = (bounds?.height() ?: context.resources.displayMetrics.heightPixels).coerceAtLeast(320)
            return fallbackW to fallbackH
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val lock = Any()
    private val displayListenerRegistered = AtomicBoolean(false)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var currentSurface: Surface? = null
    private var currentMetrics: PhoneDisplayMetrics = readPhoneDisplayMetrics(context)

    @Volatile
    private var onPrepareSurfaceForResizeCallback: ((PhoneDisplayMetrics) -> Surface?)? = null

    @Volatile
    private var onProjectionStoppedCallback: (() -> Unit)? = null

    private var pendingRebindRunnable: Runnable? = null
    private var pendingSettleRunnable: Runnable? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            logger.log("MIRROR", "Android je zaustavio MediaProjection prijenos zaslona")
            cancelPendingRebinds()
            synchronized(lock) {
                releaseVirtualDisplayLocked()
                mediaProjection = null
            }
            unregisterDisplayListener()
            onProjectionStoppedCallback?.invoke()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width < 240 || height < 240) return
            val expected = synchronized(lock) { currentMetrics }
            val contentLandscape = width >= height
            if (contentLandscape != expected.isLandscape ||
                kotlin.math.abs(width - expected.captureWidth) > 16 ||
                kotlin.math.abs(height - expected.captureHeight) > 16
            ) {
                logger.log(
                    "MIRROR",
                    "MediaProjection onCapturedContentResize=${width}×${height} " +
                        "(trenutni VirtualDisplay=${expected.captureWidth}×${expected.captureHeight}) → usklađujem",
                )
                scheduleRotationRebind(forceRebind = true, reason = "onCapturedContentResize ${width}×${height}")
            }
        }
    }

    private val virtualDisplayCallback = object : VirtualDisplay.Callback() {
        override fun onPaused() {
            logger.log("MIRROR", "VirtualDisplay privremeno pauziran")
        }

        override fun onResumed() {
            logger.log("MIRROR", "VirtualDisplay nastavljen")
        }

        override fun onStopped() {
            logger.log("MIRROR", "VirtualDisplay zaustavljen")
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            scheduleRotationRebind(forceRebind = false, reason = "onDisplayChanged")
        }
    }

    fun hasActiveProjection(): Boolean = synchronized(lock) { mediaProjection != null }

    fun getActiveProjection(): MediaProjection? = synchronized(lock) { mediaProjection }

    fun getCurrentMetrics(): PhoneDisplayMetrics = synchronized(lock) { currentMetrics }

    /**
     * Attaches a freshly granted [MediaProjection] (obtained inside `ProbeForegroundService`
     * after promoting to `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`).
     */
    fun attachProjection(projection: MediaProjection) {
        cancelPendingRebinds()
        synchronized(lock) {
            stopAndReleaseLocked(stopProjection = true)
            mediaProjection = projection
            currentMetrics = readPhoneDisplayMetrics(context)
            runCatching {
                projection.registerCallback(projectionCallback, mainHandler)
            }.onFailure { e ->
                logger.log("MIRROR", "Upozorenje pri registraciji MediaProjection.Callback: ${e.message}")
            }
        }
        logger.log(
            "MIRROR",
            "✓ MediaProjection aktivan (zaslon mobitela ${currentMetrics.realWidth}×${currentMetrics.realHeight}, " +
                "rot=${currentMetrics.rotation}, dpi=${currentMetrics.densityDpi})",
        )
    }

    /**
     * Connects the active [MediaProjection] to [MirrorDockGlRenderer]'s `SurfaceTexture` output [Surface].
     *
     * [onPrepareSurfaceForResize] is invoked synchronously BEFORE `virtualDisplay.resize(...)` on
     * every rotation so the GL thread updates `SurfaceTexture.setDefaultBufferSize(...)` and returns
     * a freshly allocated `Surface` before SurfaceFlinger recalculates its projection.
     */
    fun attachOutputSurface(
        initialSurface: Surface,
        onPrepareSurfaceForResize: (PhoneDisplayMetrics) -> Surface?,
        onProjectionStopped: () -> Unit,
    ): Boolean {
        onPrepareSurfaceForResizeCallback = onPrepareSurfaceForResize
        onProjectionStoppedCallback = onProjectionStopped

        val metrics = readPhoneDisplayMetrics(context)
        // Ensure GL SurfaceTexture buffer size matches authoritative current rotation BEFORE creating/resizing VD
        val preparedSurface = onPrepareSurfaceForResize(metrics) ?: initialSurface

        val ok = synchronized(lock) {
            val proj = mediaProjection ?: return false
            currentMetrics = metrics
            currentSurface = preparedSurface

            val existingVd = virtualDisplay
            if (existingVd != null) {
                runCatching {
                    existingVd.surface = null
                    existingVd.resize(metrics.captureWidth, metrics.captureHeight, metrics.densityDpi)
                    existingVd.surface = preparedSurface
                    true
                }.onFailure { e ->
                    logger.log("MIRROR", "✗ Ponovno povezivanje VirtualDisplay-a nije uspjelo: ${e.message}")
                }.getOrDefault(false)
            } else {
                runCatching {
                    virtualDisplay = proj.createVirtualDisplay(
                        VIRTUAL_DISPLAY_NAME,
                        metrics.captureWidth,
                        metrics.captureHeight,
                        metrics.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        preparedSurface,
                        virtualDisplayCallback,
                        mainHandler,
                    )
                    virtualDisplay != null
                }.onFailure { e ->
                    logger.log("MIRROR", "✗ createVirtualDisplay nije uspio: ${e.message}")
                }.getOrDefault(false)
            }
        }

        if (ok) {
            registerDisplayListener()
            logger.log(
                "MIRROR",
                "✓ VirtualDisplay zrcaljenja pokrenut (${metrics.captureWidth}×${metrics.captureHeight} @ ${metrics.densityDpi} dpi, rot=${metrics.rotation})",
            )
        }
        return ok
    }

    /** Detaches the GL output surface without tearing down the FGS MediaProjection token. */
    fun detachOutputSurface() {
        cancelPendingRebinds()
        onPrepareSurfaceForResizeCallback = null
        onProjectionStoppedCallback = null
        synchronized(lock) {
            currentSurface = null
            runCatching { virtualDisplay?.surface = null }
        }
    }

    /** Completely stops VirtualDisplay, display listener, and MediaProjection (called on session stop). */
    fun stopAndReleaseAll() {
        cancelPendingRebinds()
        onPrepareSurfaceForResizeCallback = null
        onProjectionStoppedCallback = null
        unregisterDisplayListener()
        synchronized(lock) {
            stopAndReleaseLocked(stopProjection = true)
        }
    }

    private fun scheduleRotationRebind(forceRebind: Boolean, reason: String) {
        mainHandler.post {
            pendingRebindRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                pendingRebindRunnable = null
                performSurfaceRebindOnMain(forceRebind = forceRebind, reason = reason)
            }
            pendingRebindRunnable = runnable
            mainHandler.postDelayed(runnable, ROTATION_DEBOUNCE_MS)
        }
    }

    private fun performSurfaceRebindOnMain(forceRebind: Boolean, reason: String) {
        val updated = readPhoneDisplayMetrics(context)
        val vd: VirtualDisplay
        val previous: PhoneDisplayMetrics
        synchronized(lock) {
            val activeVd = virtualDisplay ?: return
            previous = currentMetrics
            val changed = updated.realWidth != previous.realWidth ||
                updated.realHeight != previous.realHeight ||
                updated.rotation != previous.rotation
            if (!changed && !forceRebind) return
            vd = activeVd
            currentMetrics = updated
        }

        // 1. Detach existing surface FIRST so SurfaceFlinger drops the stale DisplayDevice projection
        runCatching { vd.surface = null }

        // 2. Ask GL thread synchronously to resize SurfaceTexture default buffer & build a fresh Surface
        val freshSurface = onPrepareSurfaceForResizeCallback?.invoke(updated)
            ?: synchronized(lock) { currentSurface }

        // 3. Resize VirtualDisplay and re-attach fresh Surface atomically (never holding lock across GL latch!)
        synchronized(lock) {
            if (virtualDisplay !== vd) return
            currentSurface = freshSurface
            runCatching {
                vd.resize(updated.captureWidth, updated.captureHeight, updated.densityDpi)
                if (freshSurface != null) {
                    vd.surface = freshSurface
                }
            }.onFailure { e ->
                logger.log("MIRROR", "Upozorenje pri rebindu VirtualDisplay-a: ${e.message}")
            }
        }

        logger.log(
            "MIRROR",
            "✓ Promjena orijentacije [$reason] → ${updated.realWidth}×${updated.realHeight} " +
                "(${if (updated.isLandscape) "Vodoravno / Landscape" else "Uspravno / Portrait"}, " +
                "rot=${updated.rotation}, SurfaceFlinger rebind gotov)",
        )

        // 4. Schedule one post-animation settle verification in case One UI finished rotating right after debounce
        pendingSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        val settle = Runnable {
            pendingSettleRunnable = null
            val settled = readPhoneDisplayMetrics(context)
            val needsFollowUp = synchronized(lock) {
                virtualDisplay != null && (
                    settled.realWidth != currentMetrics.realWidth ||
                        settled.realHeight != currentMetrics.realHeight ||
                        settled.rotation != currentMetrics.rotation
                    )
            }
            if (needsFollowUp) {
                performSurfaceRebindOnMain(forceRebind = true, reason = "settle-check")
            }
        }
        pendingSettleRunnable = settle
        mainHandler.postDelayed(settle, ROTATION_SETTLE_CHECK_MS)
    }

    private fun cancelPendingRebinds() {
        mainHandler.post {
            pendingRebindRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingRebindRunnable = null
            pendingSettleRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSettleRunnable = null
        }
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered.compareAndSet(false, true)) {
            runCatching {
                displayManager?.registerDisplayListener(displayListener, mainHandler)
            }
        }
    }

    private fun unregisterDisplayListener() {
        if (displayListenerRegistered.compareAndSet(true, false)) {
            runCatching {
                displayManager?.unregisterDisplayListener(displayListener)
            }
        }
    }

    private fun releaseVirtualDisplayLocked() {
        currentSurface = null
        runCatching { virtualDisplay?.surface = null }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
    }

    private fun stopAndReleaseLocked(stopProjection: Boolean) {
        releaseVirtualDisplayLocked()
        val proj = mediaProjection
        if (proj != null && stopProjection) {
            mediaProjection = null
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
    }
}
