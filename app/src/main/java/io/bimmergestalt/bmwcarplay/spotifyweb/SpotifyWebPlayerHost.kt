package io.bimmergestalt.bmwcarplay.spotifyweb

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lazy, process-scoped host for the official Spotify Web Player (`https://open.spotify.com`) inside
 * Android System WebView with official Widevine EME DRM (`RESOURCE_PROTECTED_MEDIA_ID`).
 *
 * Design goals:
 * - Zero idle battery drain: allocates NO `WebView` until explicitly opened, hides the background
 *   anchor (`View.GONE`) when idle, and destroys the `WebView` completely on [shutdown].
 * - Process-crash immunity: handles `onRenderProcessGone` so Android LMK reclaiming the Chromium
 *   renderer on a 3+ hour drive NEVER kills the active BMW CarPlay video/audio session.
 * - Strict security boundary: HTTPS host allowlist, `MIXED_CONTENT_NEVER_ALLOW`, origin-checked
 *   Widevine DRM grant (`https://open.spotify.com` only), and origin-checked JS state bridge.
 * - Seamless background playback while Google Maps is displayed on the BMW screen using a compact
 *   `1024×600` desktop anchor (4× smaller GPU surface than full-screen `1080×2340`).
 */
class SpotifyWebPlayerHost(
    appContext: Context,
    private val logger: DiagnosticLogger,
) {
    companion object {
        // Exact desktop viewport for Spotify Web (4× fewer GPU pixels than full 1080×2340 screen)
        private const val BG_ANCHOR_WIDTH_PX = 1024
        private const val BG_ANCHOR_HEIGHT_PX = 600
    }

    data class SpotifyWebState(
        val isActive: Boolean = false,
        val isUiVisible: Boolean = false,
        val isLoading: Boolean = false,
        val progressPercent: Int = 0,
        val isPlaying: Boolean = false,
        val trackTitle: String? = null,
        val currentUrl: String? = null,
        val widevineGranted: Boolean = false,
        val errorMessageHr: String? = null,
    )

    private val appContext: Context = appContext.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(SpotifyWebState())
    val state: StateFlow<SpotifyWebState> = _state.asStateFlow()

    private val onPlaybackStartedRef = AtomicReference<(() -> Unit)?>(null)
    private val widevineLogged = AtomicBoolean(false)
    private val wasLastMediaPlayerFlag = AtomicBoolean(false)
    private val lastPauseCommandAtMs = AtomicLong(0L)
    private val pauseEchoSuppressUntilMs = AtomicLong(0L)
    private val resyncLock = Any()
    private var pendingResyncRunnable: Runnable? = null

    @Volatile
    private var currentMainFrameUrl: String? = null

    @Volatile
    private var hasBgAnchorFlag: Boolean = false

    // Strictly accessed on the main thread
    private var contextWrapper: MutableContextWrapper? = null
    private var webView: BackgroundAudioWebView? = null
    private var bgAnchorContainer: ViewGroup? = null
    private var bgAnchorContext: Context? = null

    val isActive: Boolean get() = _state.value.isActive
    val isPlaying: Boolean get() = _state.value.isPlaying
    val isUiVisible: Boolean get() = _state.value.isUiVisible
    val wasLastMediaPlayer: Boolean get() = wasLastMediaPlayerFlag.get()
    val hasBackgroundAnchor: Boolean get() = hasBgAnchorFlag

    /** Registers a callback fired whenever Spotify Web transitions from paused/stopped -> playing. */
    fun setOnPlaybackStartedListener(listener: (() -> Unit)?) {
        onPlaybackStartedRef.set(listener)
    }

    /** Marks that an external media app (e.g. TuneIn / NewPipe) took over playback. */
    fun markExternalMediaActive() {
        if (!_state.value.isPlaying) {
            wasLastMediaPlayerFlag.set(false)
        }
    }

    /**
     * Registers `MainActivity`'s invisible, non-interactive background container so [startInBackground]
     * and closed-Activity background playback keep the `WebView` attached to a real Android `Window`
     * for reliable Widevine EME DRM + Spotify Connect registration.
     */
    fun registerBackgroundAnchor(container: ViewGroup, activityContext: Context) {
        runOnMain {
            bgAnchorContainer = container
            bgAnchorContext = activityContext
            hasBgAnchorFlag = true
            val view = webView
            if (view != null && view.parent == null) {
                attachToBackgroundAnchorLocked(view, container, activityContext)
            } else if (view == null) {
                container.visibility = View.GONE
            }
        }
    }

    /** Unregisters the background anchor on `MainActivity.onDestroy` without leaking the Activity. */
    fun unregisterBackgroundAnchor(container: ViewGroup) {
        runOnMain {
            if (bgAnchorContainer === container) {
                val view = webView
                if (view != null && view.parent === container) {
                    container.removeView(view)
                    contextWrapper?.baseContext = appContext
                    runCatching { CookieManager.getInstance().flush() }
                }
                container.visibility = View.GONE
                bgAnchorContainer = null
                bgAnchorContext = null
                hasBgAnchorFlag = false
            }
        }
    }

    /**
     * Lazily starts the embedded Spotify Web Player silently in the background (idempotent: does
     * nothing if already running) so `Web Player (Chrome)` becomes visible automatically in the
     * official Spotify mobile app as soon as BMW CarPlay connects.
     */
    fun startInBackground(reason: String) {
        runOnMain {
            if (webView != null) return@runOnMain
            val anchor = bgAnchorContainer
            val anchorCtx = bgAnchorContext
            val view = ensureWebViewCreated(anchorCtx ?: appContext)
            view.allowBackgroundPlayback = true

            if (anchor != null && anchorCtx != null) {
                attachToBackgroundAnchorLocked(view, anchor, anchorCtx)
            } else {
                // Fallback if MainActivity is not currently alive: give Blink desktop layout size
                val wSpec = View.MeasureSpec.makeMeasureSpec(BG_ANCHOR_WIDTH_PX, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(BG_ANCHOR_HEIGHT_PX, View.MeasureSpec.EXACTLY)
                view.measure(wSpec, hSpec)
                view.layout(0, 0, BG_ANCHOR_WIDTH_PX, BG_ANCHOR_HEIGHT_PX)
            }
            view.onResume()
            view.resumeTimers()
            logger.log(
                "SPOTIFY-WEB",
                "✓ Auto-pokrenut Spotify Web u pozadini ($reason, prozor=${anchor != null}) — uskoro dostupan u Spotify appu kao Web Player",
            )
        }
    }

    /**
     * Attaches (or lazily creates) the Spotify Web Player `WebView` inside [container] on the main thread.
     * Re-attaching an already running player is instantaneous and causes zero audio interruption.
     */
    fun attach(container: ViewGroup, activityContext: Context) {
        runOnMain {
            val view = ensureWebViewCreated(activityContext)
            contextWrapper?.baseContext = activityContext
            view.allowBackgroundPlayback = true

            val existingParent = view.parent as? ViewGroup
            if (existingParent !== container) {
                existingParent?.removeView(view)
                if (existingParent === bgAnchorContainer) {
                    bgAnchorContainer?.visibility = View.GONE
                }
                container.removeAllViews()
                container.addView(
                    view,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            view.onResume()
            view.resumeTimers()
            _state.update { it.copy(isActive = true, isUiVisible = true) }
        }
    }

    /**
     * Detaches the `WebView` from a closing Activity container WITHOUT pausing or destroying audio,
     * re-attaching it to `MainActivity`'s invisible anchor if alive (or falling back to `appContext`)
     * so the destroyed Activity is never leaked.
     */
    fun detach(container: ViewGroup, activityDestroyed: Boolean) {
        runOnMain {
            val view = webView
            if (view != null && activityDestroyed) {
                if (view.parent === container) {
                    container.removeView(view)
                    val anchor = bgAnchorContainer
                    val anchorCtx = bgAnchorContext
                    if (anchor != null && anchorCtx != null && anchor !== container) {
                        attachToBackgroundAnchorLocked(view, anchor, anchorCtx)
                    } else {
                        contextWrapper?.baseContext = appContext
                    }
                }
                runCatching { CookieManager.getInstance().flush() }
            }
            _state.update { it.copy(isUiVisible = false) }
        }
    }

    private fun attachToBackgroundAnchorLocked(
        view: BackgroundAudioWebView,
        anchor: ViewGroup,
        anchorCtx: Context,
    ) {
        contextWrapper?.baseContext = anchorCtx
        anchor.visibility = View.VISIBLE
        val prev = view.parent as? ViewGroup
        if (prev !== anchor) {
            prev?.removeView(view)
            anchor.removeAllViews()
            anchor.addView(
                view,
                ViewGroup.LayoutParams(BG_ANCHOR_WIDTH_PX, BG_ANCHOR_HEIGHT_PX),
            )
        }
    }

    fun setUiVisible(visible: Boolean) {
        _state.update { it.copy(isUiVisible = visible) }
    }

    fun reload() {
        runOnMain {
            val view = webView ?: return@runOnMain
            _state.update { it.copy(isPlaying = false, errorMessageHr = null) }
            if (view.url.isNullOrBlank() || view.url == "about:blank") {
                currentMainFrameUrl = SpotifyWebPolicy.SPOTIFY_WEB_URL
                view.loadUrl(SpotifyWebPolicy.SPOTIFY_WEB_URL)
            } else {
                view.reload()
            }
        }
    }

    fun openHome() {
        runOnMain {
            val view = webView ?: return@runOnMain
            currentMainFrameUrl = SpotifyWebPolicy.SPOTIFY_WEB_URL
            _state.update { it.copy(isPlaying = false, errorMessageHr = null) }
            view.loadUrl(SpotifyWebPolicy.SPOTIFY_WEB_URL)
        }
    }

    fun canGoBack(): Boolean {
        val view = webView ?: return false
        return Looper.myLooper() == Looper.getMainLooper() && view.canGoBack()
    }

    fun goBack(): Boolean {
        val view = webView ?: return false
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        return if (view.canGoBack()) {
            view.goBack()
            true
        } else {
            false
        }
    }

    /** Pauses Spotify Web playback cleanly (e.g., on BMW FM radio handoff or car disconnect) from any thread. */
    fun pausePlayback(reason: String) {
        if (!_state.value.isActive) return
        val nowMs = SystemClock.uptimeMillis()
        val prevPauseAt = lastPauseCommandAtMs.get()
        if (!SpotifyWebPolicy.shouldIssuePauseCommand(nowMs, prevPauseAt)) {
            _state.update { it.copy(isPlaying = false) }
            return
        }
        if (!lastPauseCommandAtMs.compareAndSet(prevPauseAt, nowMs)) {
            _state.update { it.copy(isPlaying = false) }
            return
        }
        pauseEchoSuppressUntilMs.set(nowMs + SpotifyWebPolicy.PAUSE_ECHO_SUPPRESS_MS)
        runOnMain {
            val view = webView ?: return@runOnMain
            logger.log("SPOTIFY-WEB", "Pauziram Spotify Web Player ($reason)")
            view.evaluateJavascript(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PAUSE), null)
            _state.update { it.copy(isPlaying = false) }
        }
    }

    /** Executes a BMW steering-wheel or CarPlay Dock media command inside the active WebView. */
    fun sendMediaCommand(command: SpotifyWebPolicy.MediaCommand, sourceLabelHr: String): Boolean {
        if (!_state.value.isActive) return false
        if (command == SpotifyWebPolicy.MediaCommand.PLAY || command == SpotifyWebPolicy.MediaCommand.PLAY_PAUSE) {
            wasLastMediaPlayerFlag.set(true)
            lastPauseCommandAtMs.set(0L)
            pauseEchoSuppressUntilMs.set(0L)
            cancelPendingStateResync()
        } else if (command == SpotifyWebPolicy.MediaCommand.PAUSE) {
            val nowMs = SystemClock.uptimeMillis()
            lastPauseCommandAtMs.set(nowMs)
            pauseEchoSuppressUntilMs.set(nowMs + SpotifyWebPolicy.PAUSE_ECHO_SUPPRESS_MS)
        }
        runOnMain {
            val view = webView ?: return@runOnMain
            logger.log("SPOTIFY-WEB", "✓ $sourceLabelHr → Spotify Web (${command.labelHr})")
            view.evaluateJavascript(SpotifyWebPolicy.jsForMediaCommand(command), null)
        }
        return true
    }

    /**
     * Completely stops and destroys the `WebView` renderer process and releases all memory.
     * Guarantees 0.0% idle battery drain when the BMW CarPlay session ends or user stops the player.
     */
    fun shutdown(reason: String) {
        runOnMain {
            destroyWebViewOnMain(reason = reason, logShutdown = true)
        }
    }

    private fun destroyWebViewOnMain(reason: String, logShutdown: Boolean) {
        val view = webView
        webView = null
        contextWrapper = null
        currentMainFrameUrl = null
        widevineLogged.set(false)
        wasLastMediaPlayerFlag.set(false)
        lastPauseCommandAtMs.set(0L)
        pauseEchoSuppressUntilMs.set(0L)
        cancelPendingStateResync()

        if (view != null) {
            view.allowBackgroundPlayback = false
            runCatching { CookieManager.getInstance().flush() }
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.stopLoading() }
            runCatching { view.removeJavascriptInterface(SpotifyWebPolicy.JS_BRIDGE_NAME) }
            runCatching { view.loadUrl("about:blank") }
            runCatching { view.onPause() }
            runCatching { view.destroy() }
            if (logShutdown) {
                logger.log("SPOTIFY-WEB", "Spotify Web Player ugašen ($reason) — WebView uništen (0% u mirovanju)")
            }
        }
        bgAnchorContainer?.visibility = View.GONE
        _state.value = SpotifyWebState()
    }

    /** Signs out of Spotify Web by destroying the WebView and clearing saved cookies & web storage. */
    fun clearLoginSession(onDone: (() -> Unit)? = null) {
        runOnMain {
            shutdown("odjava korisnika")
            runCatching {
                val cm = CookieManager.getInstance()
                cm.removeAllCookies {
                    runCatching { cm.flush() }
                    runCatching { WebStorage.getInstance().deleteAllData() }
                    logger.log("SPOTIFY-WEB", "✓ Odjavljena Spotify Web sesija (kolačići i WebStorage očišćeni)")
                    onDone?.invoke()
                }
            }.onFailure { e ->
                logger.log("SPOTIFY-WEB", "Upozorenje pri brisanju kolačića: ${e.message}")
                onDone?.invoke()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewCreated(activityContext: Context): BackgroundAudioWebView {
        webView?.let { return it }

        val wrapper = MutableContextWrapper(activityContext)
        contextWrapper = wrapper

        val defaultUa = runCatching { WebSettings.getDefaultUserAgent(appContext) }.getOrNull()
        val desktopUa = SpotifyWebPolicy.buildDesktopChromeUserAgent(defaultUa)
        val chromeVerLabel = SpotifyWebPolicy.extractChromeVersion(desktopUa) ?: SpotifyWebPolicy.FALLBACK_CHROME_VERSION

        val view = BackgroundAudioWebView(wrapper).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            isFocusable = true
            isFocusableInTouchMode = true
            allowBackgroundPlayback = true

            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString = desktopUa
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }

            addJavascriptInterface(JsStateBridge(), SpotifyWebPolicy.JS_BRIDGE_NAME)

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val originStr = request.origin?.toString()
                    val grantable = SpotifyWebPolicy.filterGrantableWebPermissions(request.resources, originStr)
                    if (grantable.isNotEmpty()) {
                        request.grant(grantable)
                        if (widevineLogged.compareAndSet(false, true)) {
                            logger.log(
                                "SPOTIFY-WEB",
                                "✓ Odobren službeni Widevine EME DRM (${grantable.joinToString()}) za $originStr",
                            )
                        }
                        _state.update { it.copy(widevineGranted = true) }
                    } else {
                        logger.log(
                            "SPOTIFY-WEB",
                            "Odbijen web zahtjev za dozvole (${request.resources?.joinToString().orEmpty()}) za origin=$originStr",
                        )
                        request.deny()
                    }
                }

                override fun onCreateWindow(
                    mainView: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    // Safely capture allowlisted HTTPS OAuth popups (e.g. Apple/Facebook SSO)
                    // and redirect them into our main WebView instead of silently dropping them.
                    if (!isUserGesture || mainView == null || resultMsg == null) return false
                    val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                    val tempPopup = WebView(wrapper)
                    tempPopup.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                            val targetUrl = req?.url?.toString()
                            if (!SpotifyWebPolicy.shouldBlockExternalNavigation(targetUrl) && targetUrl != null) {
                                mainView.loadUrl(targetUrl)
                            }
                            runCatching { tempPopup.destroy() }
                            return true
                        }
                    }
                    transport.webView = tempPopup
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    _state.update {
                        it.copy(
                            isLoading = newProgress in 1..99,
                            progressPercent = newProgress,
                        )
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val url = request?.url?.toString()
                    val blocked = SpotifyWebPolicy.shouldBlockExternalNavigation(url)
                    if (blocked) {
                        logger.log(
                            "SPOTIFY-WEB",
                            "Blokirano preusmjeravanje izvan Spotify/auth domena: ${url?.take(80)}",
                        )
                    }
                    return blocked
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    currentMainFrameUrl = url
                    if (!SpotifyWebPolicy.isSpotifyWebOrigin(url)) {
                        _state.update { it.copy(isPlaying = false, currentUrl = url) }
                    }
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    currentMainFrameUrl = url
                    if (SpotifyWebPolicy.isSpotifyWebOrigin(url)) {
                        view?.evaluateJavascript(SpotifyWebPolicy.JS_FORCE_DESKTOP_VIEWPORT, null)
                        view?.evaluateJavascript(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER, null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    currentMainFrameUrl = url
                    runCatching { CookieManager.getInstance().flush() }
                    val isSpotify = SpotifyWebPolicy.isSpotifyWebOrigin(url)
                    _state.update {
                        it.copy(
                            isLoading = false,
                            progressPercent = 100,
                            currentUrl = url,
                            isPlaying = if (isSpotify) it.isPlaying else false,
                        )
                    }
                    if (isSpotify) {
                        view?.evaluateJavascript(SpotifyWebPolicy.JS_FORCE_DESKTOP_VIEWPORT, null)
                        view?.evaluateJavascript(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER, null)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val desc = error?.description?.toString()?.takeIf { it.isNotBlank() } ?: "Mrežna greška"
                        logger.log("SPOTIFY-WEB", "⚠ Greška učitavanja stranice: $desc (${request.url})")
                        _state.update {
                            it.copy(
                                isLoading = false,
                                errorMessageHr = "Greška učitavanja: $desc",
                            )
                        }
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    // CRITICAL: Returning true prevents Android from killing the entire CarPlay
                    // host process if LMK or Chromium terminates the background WebView renderer!
                    val didCrash = detail?.didCrash() == true
                    logger.log(
                        "SPOTIFY-WEB",
                        "⚠ Chromium WebView renderer zaustavljen (didCrash=$didCrash) — izoliram pad da BMW CarPlay sesija ostane aktivna!",
                    )
                    destroyWebViewOnMain(reason = "WebView renderer gone", logShutdown = false)
                    _state.update {
                        it.copy(
                            errorMessageHr = "Spotify Web renderer se zatvorio zbog memorije — otvori ga ponovno iz Docka",
                        )
                    }
                    return true
                }
            }
        }

        webView = view
        currentMainFrameUrl = SpotifyWebPolicy.SPOTIFY_WEB_URL
        _state.update {
            it.copy(
                isActive = true,
                isLoading = true,
                errorMessageHr = null,
                currentUrl = SpotifyWebPolicy.SPOTIFY_WEB_URL,
            )
        }
        logger.log(
            "SPOTIFY-WEB",
            "Pokrećem službeni Spotify Web Player (Desktop Chrome/$chromeVerLabel + Widevine EME DRM) → ${SpotifyWebPolicy.SPOTIFY_WEB_URL}",
        )
        view.loadUrl(SpotifyWebPolicy.SPOTIFY_WEB_URL)
        return view
    }

    private inner class JsStateBridge {
        @JavascriptInterface
        fun onState(playing: Boolean, title: String?, artist: String?, docTitle: String?, clampedVolPct: Int) {
            // Reject any bridge calls unless main frame is strictly on https://open.spotify.com
            if (!SpotifyWebPolicy.isSpotifyWebOrigin(currentMainFrameUrl)) return

            val nowMs = SystemClock.uptimeMillis()
            if (!playing) {
                // JS confirmed paused -> immediately lift echo suppression so any genuine subsequent
                // user Play tap works with zero latency.
                pauseEchoSuppressUntilMs.set(0L)
                cancelPendingStateResync()
            } else {
                val suppressUntil = pauseEchoSuppressUntilMs.get()
                if (SpotifyWebPolicy.shouldSuppressPlayStateEcho(
                        reportedPlaying = true,
                        nowMs = nowMs,
                        pauseSuppressUntilMs = suppressUntil,
                    )
                ) {
                    scheduleStateResyncAfter((suppressUntil - nowMs).coerceAtLeast(60L) + 60L)
                    return
                }
            }

            val cleanedTrack = SpotifyWebPolicy.cleanTrackLabel(title, artist, docTitle)
            var startedTransition = false
            var prevPlaying = false
            var prevTrack: String? = null
            _state.update { curr ->
                prevPlaying = curr.isPlaying
                prevTrack = curr.trackTitle
                if (!curr.isPlaying && playing) {
                    startedTransition = true
                }
                curr.copy(
                    isPlaying = playing,
                    trackTitle = cleanedTrack ?: curr.trackTitle,
                )
            }
            if (playing) {
                wasLastMediaPlayerFlag.set(true)
            }
            val volClampedNow = clampedVolPct in 1..98
            val volNote = if (volClampedNow) " (webVol=$clampedVolPct% → 100%)" else ""
            if (prevPlaying != playing || (playing && cleanedTrack != null && cleanedTrack != prevTrack) || volClampedNow) {
                val trackPart = cleanedTrack?.let { " — $it" }.orEmpty()
                logger.log(
                    "SPOTIFY-WEB",
                    if (playing) "▶ Spotify Web svira$volNote$trackPart" else "⏸ Spotify Web pauziran$trackPart",
                )
            }
            if (startedTransition) {
                onPlaybackStartedRef.get()?.invoke()
            }
        }
    }

    private fun scheduleStateResyncAfter(delayMs: Long) {
        synchronized(resyncLock) {
            pendingResyncRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                synchronized(resyncLock) {
                    pendingResyncRunnable = null
                }
                val view = webView ?: return@Runnable
                if (SpotifyWebPolicy.isSpotifyWebOrigin(currentMainFrameUrl)) {
                    view.evaluateJavascript(
                        "try { if (typeof window.__bmwForceReportState === 'function') window.__bmwForceReportState(); } catch (e) {}",
                        null,
                    )
                }
            }
            pendingResyncRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    private fun cancelPendingStateResync() {
        val existing = synchronized(resyncLock) {
            pendingResyncRunnable.also { pendingResyncRunnable = null }
        }
        if (existing != null) {
            mainHandler.removeCallbacks(existing)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    /**
     * WebView subclass that keeps HTML5 / Widevine EME audio and Spotify Connect WebSocket
     * active while the user switches to Google Maps on the BMW screen during an active session.
     * Reset cleanly to `allowBackgroundPlayback = false` on [shutdown].
     */
    private class BackgroundAudioWebView(context: Context) : WebView(context) {
        @Volatile
        var allowBackgroundPlayback: Boolean = true

        override fun onWindowVisibilityChanged(visibility: Int) {
            if (allowBackgroundPlayback && visibility != View.VISIBLE) {
                super.onWindowVisibilityChanged(View.VISIBLE)
            } else {
                super.onWindowVisibilityChanged(visibility)
            }
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            if (allowBackgroundPlayback && !isVisible) {
                super.onVisibilityAggregated(true)
            } else {
                super.onVisibilityAggregated(isVisible)
            }
        }
    }
}
