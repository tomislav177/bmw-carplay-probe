package io.bimmergestalt.bmwcarplay.spotifyweb

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Lazy, process-scoped host for the official Spotify Web Player (`https://open.spotify.com`) inside
 * Android System WebView with official Widevine EME DRM (`RESOURCE_PROTECTED_MEDIA_ID`).
 *
 * Design goals:
 * - Zero idle battery drain: allocates NO `WebView` until explicitly opened, and destroys the
 *   `WebView` completely on [shutdown] (called when the CarPlay session stops or the user taps Ugasi).
 * - Seamless background playback while Google Maps is displayed on the BMW screen: keeps the
 *   attached/detached `WebView` media pipeline alive while active without leaking Activity contexts.
 * - Blocks `spotify:` / `intent:` redirects so the user can keep the official Spotify Android app
 *   installed (and even remote-control `Web Player (Chrome)` from the native Spotify app!).
 * - Integrates cleanly with BMW FM radio handoff and BMW steering-wheel / CarPlay Dock media keys.
 */
class SpotifyWebPlayerHost(
    appContext: Context,
    private val logger: DiagnosticLogger,
) {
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

    // Strictly accessed on the main thread
    private var contextWrapper: MutableContextWrapper? = null
    private var webView: BackgroundAudioWebView? = null
    private var bgAnchorContainer: ViewGroup? = null
    private var bgAnchorContext: Context? = null

    val isActive: Boolean get() = _state.value.isActive
    val isPlaying: Boolean get() = _state.value.isPlaying
    val isUiVisible: Boolean get() = _state.value.isUiVisible

    /** Registers a callback fired whenever Spotify Web transitions from paused/stopped -> playing. */
    fun setOnPlaybackStartedListener(listener: (() -> Unit)?) {
        onPlaybackStartedRef.set(listener)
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
            val view = webView
            if (view != null && view.parent == null) {
                attachToBackgroundAnchorLocked(view, container, activityContext)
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
                bgAnchorContainer = null
                bgAnchorContext = null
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
                val wSpec = View.MeasureSpec.makeMeasureSpec(1024, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
                view.measure(wSpec, hSpec)
                view.layout(0, 0, 1024, 600)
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
        val prev = view.parent as? ViewGroup
        if (prev !== anchor) {
            prev?.removeView(view)
            anchor.removeAllViews()
            anchor.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    fun setUiVisible(visible: Boolean) {
        _state.update { it.copy(isUiVisible = visible) }
    }

    fun reload() {
        runOnMain {
            val view = webView ?: return@runOnMain
            _state.update { it.copy(errorMessageHr = null) }
            if (view.url.isNullOrBlank() || view.url == "about:blank") {
                view.loadUrl(SpotifyWebPolicy.SPOTIFY_WEB_URL)
            } else {
                view.reload()
            }
        }
    }

    fun openHome() {
        runOnMain {
            val view = webView ?: return@runOnMain
            _state.update { it.copy(errorMessageHr = null) }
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

    /** Pauses Spotify Web playback cleanly (e.g., on BMW FM radio handoff) from any thread. */
    fun pausePlayback(reason: String) {
        if (!_state.value.isActive) return
        runOnMain {
            val view = webView ?: return@runOnMain
            logger.log("SPOTIFY-WEB", "Pauziram Spotify Web Player ($reason)")
            view.evaluateJavascript(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PAUSE), null)
        }
    }

    /** Executes a BMW steering-wheel or CarPlay Dock media command inside the active WebView. */
    fun sendMediaCommand(command: SpotifyWebPolicy.MediaCommand, sourceLabelHr: String): Boolean {
        if (!_state.value.isActive) return false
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
            val view = webView
            webView = null
            contextWrapper = null
            widevineLogged.set(false)

            if (view != null) {
                view.allowBackgroundPlayback = false
                runCatching { CookieManager.getInstance().flush() }
                runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                runCatching { view.stopLoading() }
                runCatching { view.removeJavascriptInterface(SpotifyWebPolicy.JS_BRIDGE_NAME) }
                runCatching { view.loadUrl("about:blank") }
                runCatching { view.onPause() }
                runCatching { view.destroy() }
                logger.log("SPOTIFY-WEB", "Spotify Web Player ugašen ($reason) — WebView uništen (0% u mirovanju)")
            }
            _state.value = SpotifyWebState()
        }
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
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }

            addJavascriptInterface(JsStateBridge(), SpotifyWebPolicy.JS_BRIDGE_NAME)

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val grantable = SpotifyWebPolicy.filterGrantableWebPermissions(request.resources)
                    if (grantable.isNotEmpty()) {
                        request.grant(grantable)
                        if (widevineLogged.compareAndSet(false, true)) {
                            logger.log(
                                "SPOTIFY-WEB",
                                "✓ Odobren službeni Widevine EME DRM (${grantable.joinToString()}) za ${request.origin}",
                            )
                        }
                        _state.update { it.copy(widevineGranted = true) }
                    } else {
                        logger.log(
                            "SPOTIFY-WEB",
                            "Odbijen web zahtjev za dozvole: ${request.resources?.joinToString().orEmpty()}",
                        )
                        request.deny()
                    }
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
                            "Blokirano preusmjeravanje u vanjsku aplikaciju: ${url?.take(80)}",
                        )
                    }
                    return blocked
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    if (SpotifyWebPolicy.isSpotifyWebOrigin(url)) {
                        view?.evaluateJavascript(SpotifyWebPolicy.JS_FORCE_DESKTOP_VIEWPORT, null)
                        view?.evaluateJavascript(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER, null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    runCatching { CookieManager.getInstance().flush() }
                    _state.update {
                        it.copy(
                            isLoading = false,
                            progressPercent = 100,
                            currentUrl = url,
                        )
                    }
                    if (SpotifyWebPolicy.isSpotifyWebOrigin(url)) {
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
            }
        }

        webView = view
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
        @Volatile
        private var lastLoggedWebVolPct: Int = -1

        @JavascriptInterface
        fun onState(playing: Boolean, title: String?, artist: String?, docTitle: String?, rawVolPct: Int) {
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
            val volNote = if (rawVolPct in 1..98) " (webVol=$rawVolPct% → 100%)" else ""
            val volChanged = playing && rawVolPct in 1..98 && rawVolPct != lastLoggedWebVolPct
            if (prevPlaying != playing || (playing && cleanedTrack != null && cleanedTrack != prevTrack) || volChanged) {
                if (rawVolPct >= 0) lastLoggedWebVolPct = rawVolPct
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
