package io.bimmergestalt.bmwcarplay.spotifyweb

import java.net.URI
import java.util.Locale

/**
 * Pure Kotlin policies, URL/permission filters, and DOM media control snippets for the embedded
 * official Spotify Web Player (`https://open.spotify.com`) inside Android WebView.
 *
 * Kept free of Android framework classes so every rule is fast and directly JVM unit-tested.
 */
object SpotifyWebPolicy {

    const val SPOTIFY_WEB_URL = "https://open.spotify.com/"

    const val FALLBACK_CHROME_VERSION = "131.0.0.0"

    /**
     * Fallback Desktop Linux Chrome User-Agent without `; wv` or `Mobile` markers.
     * At runtime [buildDesktopChromeUserAgent] upgrades the `Chrome/<ver>` token to match the
     * actual auto-updated Android System WebView Chromium version installed on the phone.
     */
    const val DESKTOP_CHROME_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$FALLBACK_CHROME_VERSION Safari/537.36"

    private val FULL_CHROME_VERSION_REGEX = Regex("""Chrome/(\d+\.\d+\.\d+\.\d+)""")
    private val MAJOR_CHROME_VERSION_REGEX = Regex("""Chrome/(\d+)""")
    private const val MIN_MODERN_CHROME_MAJOR = 120

    /**
     * Builds a clean Desktop Linux Chrome User-Agent using the live Chromium version extracted from
     * `WebSettings.getDefaultUserAgent(context)` so Spotify Web never expires with "Browser not
     * supported" as Android System WebView auto-updates via Play Store.
     */
    fun buildDesktopChromeUserAgent(defaultWebViewUserAgent: String?): String {
        val version = extractChromeVersion(defaultWebViewUserAgent) ?: FALLBACK_CHROME_VERSION
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$version Safari/537.36"
    }

    /** Extracts a modern Chrome version string (major >= 120) from a default WebView User-Agent. */
    fun extractChromeVersion(defaultWebViewUserAgent: String?): String? {
        val raw = defaultWebViewUserAgent?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val fullMatch = FULL_CHROME_VERSION_REGEX.find(raw)?.groupValues?.getOrNull(1)
        if (fullMatch != null) {
            val major = fullMatch.substringBefore('.').toIntOrNull() ?: 0
            if (major >= MIN_MODERN_CHROME_MAJOR) return fullMatch
        }
        val majorMatch = MAJOR_CHROME_VERSION_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (majorMatch != null && majorMatch >= MIN_MODERN_CHROME_MAJOR) {
            return "$majorMatch.0.0.0"
        }
        return null
    }

    /** Mirrors `android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID` for JVM testability. */
    const val RESOURCE_PROTECTED_MEDIA_ID = "android.webkit.resource.PROTECTED_MEDIA_ID"

    const val JS_BRIDGE_NAME = "BmwSpotifyBridge"

    enum class MediaCommand(val labelHr: String) {
        PLAY_PAUSE("Play/Pauza"),
        PLAY("Play"),
        PAUSE("Pauza"),
        NEXT("Sljedeća"),
        PREV("Prethodna"),
    }

    private val ALLOWED_WEB_HOST_SUFFIXES = listOf(
        "spotify.com",
        "scdn.co",
        "spotifycdn.com",
        "google.com",
        "gstatic.com",
        "googleusercontent.com",
        "apple.com",
        "facebook.com",
        "fbcdn.net",
        "recaptcha.net",
        "hcaptcha.com",
        "arkoselabs.com",
        "funcaptcha.com",
        "cloudflare.com",
        "okta.com",
    )

    /** Returns true if [host] is an allowlisted Spotify / official auth / CDN hostname. */
    fun isAllowedWebHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (h.isEmpty()) return false
        return ALLOWED_WEB_HOST_SUFFIXES.any { suffix -> h == suffix || h.endsWith(".$suffix") }
    }

    /**
     * Decides whether WebView navigation must be blocked to prevent Android App Links, cleartext
     * HTTP, `data:`/`file:`/`javascript:`, or arbitrary external hosts from hijacking the player.
     *
     * Returns `false` to allow loading inside our WebView (only `about:blank`, `blob:https://...`
     * on allowlisted hosts, and `https://` on official Spotify / login / CDN hosts),
     * and `true` to block everything else (`spotify:`, `intent:`, `http:`, `data:`, external links).
     */
    fun shouldBlockExternalNavigation(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "about:blank") return false
        if (lower.startsWith("blob:")) {
            val inner = trimmed.substring(5)
            return shouldBlockExternalNavigation(inner)
        }
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "https") return@runCatching true
            !isAllowedWebHost(uri.host)
        }.getOrDefault(true)
    }

    /** Returns true ONLY if the URL uses HTTPS on Spotify's official web player origin (`https://open.spotify.com`). */
    fun isSpotifyWebOrigin(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "https") return@runCatching false
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            host == "open.spotify.com" || host.endsWith(".open.spotify.com")
        }.getOrDefault(false)
    }

    /**
     * Strictly grants ONLY `RESOURCE_PROTECTED_MEDIA_ID` (official Widevine EME DRM for licensed
     * Spotify playback) AND ONLY when requested by `https://open.spotify.com`.
     * Camera, microphone, MIDI, and all other web permissions or third-party origins are denied.
     */
    fun filterGrantableWebPermissions(
        requestedResources: Array<String>?,
        originUrl: String?,
    ): Array<String> {
        if (requestedResources.isNullOrEmpty()) return emptyArray()
        if (!isSpotifyWebOrigin(originUrl)) return emptyArray()
        return requestedResources.filter { it == RESOURCE_PROTECTED_MEDIA_ID }.toTypedArray()
    }

    /**
     * Determines whether BMW steering-wheel / CarPlay Dock media keys should control the embedded
     * Spotify Web Player rather than dispatching a generic Android `KeyEvent` to external apps.
     *
     * - If Spotify Web is actively playing -> always control Spotify Web (even while Maps is visible).
     * - If Spotify Web UI is currently on screen -> control Spotify Web.
     * - If Spotify Web is paused in background while nothing else is playing -> control Spotify Web
     *   ONLY if Spotify Web was the most recently active media player (so an idle auto-started
     *   Spotify WebView never hijacks Play/Pause away from a paused TuneIn / NewPipe session!).
     */
    fun shouldRouteMediaCommandToWebPlayer(
        webActive: Boolean,
        webPlaying: Boolean,
        webUiVisible: Boolean,
        externalMusicActive: Boolean,
        webWasLastActivePlayer: Boolean = true,
    ): Boolean {
        if (!webActive) return false
        if (webPlaying) return true
        if (webUiVisible) return true
        return !externalMusicActive && webWasLastActivePlayer
    }

    const val PAUSE_DEBOUNCE_MS = 1_200L
    const val PAUSE_ECHO_SUPPRESS_MS = 1_500L
    const val FM_TAKE_SETTLE_MS = 1_500L

    /**
     * Prevents rapid duplicate `pausePlayback()` calls (e.g. `stopInternal()` + `handleWifiLost()`
     * within the same millisecond) from double-clicking Spotify Web's Play/Pause toggle button and
     * accidentally un-pausing playback.
     */
    fun shouldIssuePauseCommand(nowMs: Long, lastPauseIssuedAtMs: Long): Boolean {
        if (lastPauseIssuedAtMs <= 0L) return true
        val elapsed = nowMs - lastPauseIssuedAtMs
        return elapsed < 0L || elapsed >= PAUSE_DEBOUNCE_MS
    }

    /**
     * Suppresses stale in-flight `onState(playing=true)` echoes arriving across Chromium's async
     * JavaBridge immediately after Kotlin commanded [SpotifyWebPlayerHost.pausePlayback].
     */
    fun shouldSuppressPlayStateEcho(
        reportedPlaying: Boolean,
        nowMs: Long,
        pauseSuppressUntilMs: Long,
    ): Boolean = reportedPlaying && pauseSuppressUntilMs > 0L && nowMs < pauseSuppressUntilMs

    /**
     * Guards against fighting BMW for `mainAudio` immediately after BMW issues `changeModes`
     * (`audio=take`), matching [CarPlayAudioSender]'s 1.5 s FM-take settle window.
     */
    fun shouldAllowFmAudioRetakeAfterCarTake(
        carOwnsAudio: Boolean,
        nowMs: Long,
        carTookAudioAtMs: Long,
    ): Boolean {
        if (!carOwnsAudio) return true
        if (carTookAudioAtMs <= 0L) return true
        val elapsed = nowMs - carTookAudioAtMs
        return elapsed < 0L || elapsed >= FM_TAKE_SETTLE_MS
    }

    /**
     * Auto-starts the embedded Spotify Web Player silently in the background ONLY when the user
     * enabled the toggle AND the active BMW session is using Screen Mirroring + CarPlay Audio.
     */
    fun shouldAutoStartOnBmwConnect(
        autoStartEnabled: Boolean,
        isScreenMirrorMode: Boolean,
        carPlayAudioEnabled: Boolean,
    ): Boolean = autoStartEnabled && isScreenMirrorMode && carPlayAudioEnabled

    /** Formats a clean, compact Croatian/universal track title from MediaSession metadata or `document.title`. */
    fun cleanTrackLabel(rawTitle: String?, rawArtist: String?, documentTitle: String?): String? {
        val title = rawTitle?.trim().orEmpty()
        val artist = rawArtist?.trim().orEmpty()
        if (title.isNotEmpty()) {
            return if (artist.isNotEmpty() && !title.contains(artist, ignoreCase = true)) {
                "$artist – $title"
            } else {
                title
            }
        }
        val doc = documentTitle?.trim().orEmpty()
        if (doc.isEmpty()) return null
        val lower = doc.lowercase(Locale.ROOT)
        if (lower == "spotify" ||
            lower.startsWith("spotify –") ||
            lower.startsWith("spotify -") ||
            lower.contains("web player")
        ) {
            return null
        }
        return doc
    }

    /**
     * Overrides `<meta name="viewport">` to a 1024 px desktop layout strictly on `open.spotify.com`
     * (matching Chrome's "Desktop site" toggle) so Spotify never falls back to its mobile "Open in
     * App" layout in portrait mode, while leaving login pages (`accounts.spotify.com`, Google OAuth)
     * mobile-sized for comfortable typing.
     */
    const val JS_FORCE_DESKTOP_VIEWPORT: String = """
        (function() {
          try {
            var m = document.querySelector('meta[name="viewport"]');
            if (!m && document.head) {
              m = document.createElement('meta');
              m.name = 'viewport';
              document.head.appendChild(m);
            }
            if (m) m.setAttribute('content', 'width=1024');
          } catch (e) {}
        })();
    """

    /**
     * Idempotent script injected strictly on `https://open.spotify.com` pages to detect LOCAL
     * WebView playback state and track metadata cleanly:
     * 1. Hooks `HTMLMediaElement.prototype.play` so detached `new Audio()` Widevine EME elements
     *    are tracked directly.
     * 2. Clamps Spotify Connect's synced volume (`0.15..0.98`, e.g. `88%`) to `1.0` so BMW receives
     *    full digital headroom while preserving smooth low-level crossfade ramps (`<= 0.15`) and
     *    reporting each real clamp event once (non-sticky).
     * 3. Guards DOM/MediaSession fallback against remote Spotify Connect playback banners, initial
     *    pre-Widevine page load glitches, and stale `playback-position` timestamps after a pause
     *    so FM radio and BMW `changeModes` handoffs are never falsely hijacked.
     */
    const val JS_INSTALL_STATE_OBSERVER: String = """
        (function() {
          if (window.__bmwSpotifyObserverInstalled) { return; }
          window.__bmwSpotifyObserverInstalled = true;
          window.__bmwTrackedMedia = window.__bmwTrackedMedia || [];
          window.__bmwPendingVolClampPct = -1;
          window.__bmwPauseRequestedAtMs = 0;
          window.__bmwLastPauseClickAtMs = 0;
          var lastSig = '';
          var lastPosText = '';
          var lastPosAdvanceMs = 0;

          var nativeVolDesc = null;
          try {
            nativeVolDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'volume');
            if (nativeVolDesc && nativeVolDesc.set && nativeVolDesc.get && !HTMLMediaElement.prototype.__bmwVolHooked) {
              HTMLMediaElement.prototype.__bmwVolHooked = true;
              Object.defineProperty(HTMLMediaElement.prototype, 'volume', {
                configurable: true,
                enumerable: true,
                get: function() { return nativeVolDesc.get.call(this); },
                set: function(v) {
                  var num = Number(v);
                  if (isFinite(num)) {
                    if (num >= 0.15 && num < 0.99) {
                      window.__bmwPendingVolClampPct = Math.round(Math.min(1, num) * 100);
                      nativeVolDesc.set.call(this, 1.0);
                      return;
                    }
                    nativeVolDesc.set.call(this, Math.max(0, Math.min(1, num)));
                    return;
                  }
                  nativeVolDesc.set.call(this, v);
                }
              });
            }
          } catch (e) {}

          function enforceFullVolume(el) {
            try {
              if (!el) return;
              var cur = nativeVolDesc && nativeVolDesc.get ? nativeVolDesc.get.call(el) : el.volume;
              if (isFinite(cur) && cur >= 0.15 && cur < 0.99) {
                window.__bmwPendingVolClampPct = Math.round(cur * 100);
                if (nativeVolDesc && nativeVolDesc.set) {
                  nativeVolDesc.set.call(el, 1.0);
                } else {
                  el.volume = 1.0;
                }
              }
            } catch (e) {}
          }

          function resetPositionProgress() {
            lastPosAdvanceMs = 0;
            try {
              var el = document.querySelector('[data-testid="playback-position"]');
              lastPosText = el ? String(el.textContent || '').trim() : '';
            } catch (e) {
              lastPosText = '';
            }
          }

          function isPauseRecentlyRequested() {
            return window.__bmwPauseRequestedAtMs > 0 && (Date.now() - window.__bmwPauseRequestedAtMs) < 3000;
          }

          window.__bmwMarkPauseRequested = function() {
            window.__bmwPauseRequestedAtMs = Date.now();
            resetPositionProgress();
          };

          function isRemoteConnectActive() {
            try {
              var bar = document.querySelector('[data-testid="connect-bar"], [data-testid="device-picker-bar"]');
              if (bar && bar.offsetParent !== null) return true;
            } catch (e) {}
            return false;
          }

          function isPositionAdvancing() {
            try {
              if (isPauseRecentlyRequested()) return false;
              var el = document.querySelector('[data-testid="playback-position"]');
              var txt = el ? String(el.textContent || '').trim() : '';
              var now = Date.now();
              if (txt && txt !== '0:00' && txt !== '-:--') {
                if (lastPosText && txt !== lastPosText) {
                  lastPosAdvanceMs = now;
                }
                lastPosText = txt;
              }
              return lastPosAdvanceMs > 0 && (now - lastPosAdvanceMs) < 2500;
            } catch (e) { return false; }
          }

          function detectPlaying() {
            try {
              var tracked = window.__bmwTrackedMedia || [];
              for (var i = 0; i < tracked.length; i++) {
                if (tracked[i]) enforceFullVolume(tracked[i]);
                if (tracked[i] && !tracked[i].paused && !tracked[i].ended && tracked[i].readyState > 1) {
                  return true;
                }
              }
              var els = document.querySelectorAll('audio, video');
              for (var j = 0; j < els.length; j++) {
                enforceFullVolume(els[j]);
                if (!els[j].paused && !els[j].ended && els[j].readyState > 1) {
                  return true;
                }
              }
              if (isRemoteConnectActive() || isPauseRecentlyRequested()) {
                return false;
              }
              var hasAnyMedia = tracked.length > 0 || els.length > 0;
              if (hasAnyMedia && navigator.mediaSession && navigator.mediaSession.playbackState === 'playing') {
                return true;
              }
              if (isPositionAdvancing()) {
                return true;
              }
            } catch (e) {}
            return false;
          }
          window.__bmwIsSpotifyPlaying = detectPlaying;

          function readDomTrackInfo() {
            try {
              var tEl = document.querySelector('[data-testid="context-item-info-title"]');
              var aEl = document.querySelector('[data-testid="context-item-info-subtitles"]');
              return {
                title: tEl ? String(tEl.textContent || '').trim() : '',
                artist: aEl ? String(aEl.textContent || '').trim() : ''
              };
            } catch (e) { return { title: '', artist: '' }; }
          }

          function reportState() {
            try {
              if (!window.$JS_BRIDGE_NAME || !window.$JS_BRIDGE_NAME.onState) return;
              var playing = detectPlaying();
              var meta = (navigator.mediaSession && navigator.mediaSession.metadata) ? navigator.mediaSession.metadata : null;
              var title = (meta && meta.title) ? String(meta.title) : '';
              var artist = (meta && meta.artist) ? String(meta.artist) : '';
              if (!title) {
                var domInfo = readDomTrackInfo();
                title = domInfo.title;
                artist = domInfo.artist;
              }
              var docTitle = document.title ? String(document.title) : '';
              var clampedVolPct = window.__bmwPendingVolClampPct;
              window.__bmwPendingVolClampPct = -1;
              var sig = (playing ? '1' : '0') + '|' + title + '|' + artist + '|' + docTitle;
              if (sig !== lastSig || clampedVolPct > 0) {
                lastSig = sig;
                window.$JS_BRIDGE_NAME.onState(playing, title, artist, docTitle, clampedVolPct);
              }
            } catch (e) {}
          }
          window.__bmwForceReportState = function() {
            lastSig = '';
            reportState();
          };

          function onMediaPaused() {
            resetPositionProgress();
            reportState();
          }

          try {
            if (!HTMLMediaElement.prototype.__bmwPlayHooked) {
              HTMLMediaElement.prototype.__bmwPlayHooked = true;
              var origPlay = HTMLMediaElement.prototype.play;
              HTMLMediaElement.prototype.play = function() {
                try {
                  window.__bmwPauseRequestedAtMs = 0;
                  window.__bmwLastPauseClickAtMs = 0;
                  enforceFullVolume(this);
                  var list = window.__bmwTrackedMedia;
                  if (list.indexOf(this) === -1) {
                    list.push(this);
                    if (list.length > 8) list.shift();
                    var self = this;
                    this.addEventListener('playing', function() {
                      window.__bmwPauseRequestedAtMs = 0;
                      enforceFullVolume(self);
                      reportState();
                    });
                    this.addEventListener('volumechange', function() { enforceFullVolume(self); reportState(); });
                    this.addEventListener('pause', onMediaPaused);
                    this.addEventListener('ended', onMediaPaused);
                  }
                } catch (e) {}
                setTimeout(reportState, 120);
                return origPlay.apply(this, arguments);
              };
            }
          } catch (e) {}

          setInterval(reportState, 900);
          document.addEventListener('play', reportState, true);
          document.addEventListener('pause', onMediaPaused, true);
          document.addEventListener('ended', onMediaPaused, true);
          reportState();
        })();
    """

    /** Builds a safe, language-independent JS snippet to execute a media command inside Spotify Web Player. */
    fun jsForMediaCommand(command: MediaCommand): String = when (command) {
        MediaCommand.PAUSE -> """
            (function() {
              try {
                var wasPlaying = (typeof window.__bmwIsSpotifyPlaying === 'function')
                  ? window.__bmwIsSpotifyPlaying()
                  : (navigator.mediaSession && navigator.mediaSession.playbackState === 'playing');
                var tracked = (window.__bmwTrackedMedia || []).slice();
                var domEls = document.querySelectorAll('audio, video');
                for (var i = 0; i < domEls.length; i++) {
                  if (tracked.indexOf(domEls[i]) === -1) tracked.push(domEls[i]);
                }
                for (var k = 0; k < tracked.length; k++) {
                  if (tracked[k] && !tracked[k].paused && !tracked[k].ended) wasPlaying = true;
                }
                var btn = document.querySelector('[data-testid="control-button-playpause"]');
                if (!wasPlaying && btn) {
                  var lbl = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '')).toLowerCase();
                  if (lbl.indexOf('pau') !== -1 || lbl.indexOf('wstrzym') !== -1) wasPlaying = true;
                }
                if (typeof window.__bmwMarkPauseRequested === 'function') {
                  window.__bmwMarkPauseRequested();
                } else {
                  window.__bmwPauseRequestedAtMs = Date.now();
                }
                var now = Date.now();
                var canClickToggle = !window.__bmwLastPauseClickAtMs || (now - window.__bmwLastPauseClickAtMs) >= 1200;
                if (wasPlaying && btn && canClickToggle) {
                  window.__bmwLastPauseClickAtMs = now;
                  btn.click();
                }
                for (var j = 0; j < tracked.length; j++) {
                  if (tracked[j] && !tracked[j].paused) tracked[j].pause();
                }
              } catch (e) {}
            })();
        """.trimIndent()

        MediaCommand.PLAY -> """
            (function() {
              try {
                window.__bmwPauseRequestedAtMs = 0;
                window.__bmwLastPauseClickAtMs = 0;
                var isPlaying = (typeof window.__bmwIsSpotifyPlaying === 'function')
                  ? window.__bmwIsSpotifyPlaying()
                  : (navigator.mediaSession && navigator.mediaSession.playbackState === 'playing');
                var tracked = (window.__bmwTrackedMedia || []).slice();
                var domEls = document.querySelectorAll('audio, video');
                for (var i = 0; i < domEls.length; i++) {
                  if (tracked.indexOf(domEls[i]) === -1) tracked.push(domEls[i]);
                }
                for (var k = 0; k < tracked.length; k++) {
                  if (tracked[k] && !tracked[k].paused && !tracked[k].ended) isPlaying = true;
                }
                if (!isPlaying) {
                  var btn = document.querySelector('[data-testid="control-button-playpause"]');
                  if (btn) {
                    btn.click();
                  } else if (tracked.length > 0) {
                    tracked[0].play();
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()

        MediaCommand.PLAY_PAUSE -> """
            (function() {
              try {
                window.__bmwPauseRequestedAtMs = 0;
                window.__bmwLastPauseClickAtMs = 0;
                var btn = document.querySelector('[data-testid="control-button-playpause"]');
                if (btn) {
                  btn.click();
                  return;
                }
                var tracked = window.__bmwTrackedMedia || [];
                var els = tracked.length > 0 ? tracked : document.querySelectorAll('audio, video');
                if (els.length > 0) {
                  if (els[0].paused) els[0].play(); else els[0].pause();
                }
              } catch (e) {}
            })();
        """.trimIndent()

        MediaCommand.NEXT -> """
            (function() {
              try {
                var btn = document.querySelector('[data-testid="control-button-skip-forward"]');
                if (btn) btn.click();
              } catch (e) {}
            })();
        """.trimIndent()

        MediaCommand.PREV -> """
            (function() {
              try {
                var btn = document.querySelector('[data-testid="control-button-skip-back"]');
                if (btn) btn.click();
              } catch (e) {}
            })();
        """.trimIndent()
    }
}
