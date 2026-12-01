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

    /**
     * Decides whether WebView navigation must be blocked to prevent Android App Links or custom
     * URI schemes from launching the external native Spotify app, Play Store, or Chrome.
     *
     * Returns `false` to allow loading inside our WebView (`http`, `https`, `about:blank`, `blob`, `data`),
     * and `true` to block external app handoffs (`spotify:`, `intent:`, `market:`, `samsungapps:`, etc.).
     */
    fun shouldBlockExternalNavigation(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "about:blank") return false
        val colonIdx = lower.indexOf(':')
        if (colonIdx <= 0) return true
        val scheme = lower.substring(0, colonIdx)
        return when (scheme) {
            "http", "https", "blob", "data" -> false
            else -> true
        }
    }

    /** Returns true if the URL belongs to Spotify's official web player origin (`open.spotify.com`). */
    fun isSpotifyWebOrigin(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val host = URI(trimmed).host?.lowercase(Locale.ROOT).orEmpty()
            host == "open.spotify.com" || host.endsWith(".open.spotify.com")
        }.getOrDefault(false)
    }

    /**
     * Strictly grants ONLY `RESOURCE_PROTECTED_MEDIA_ID` (official Widevine EME DRM for licensed
     * Spotify playback). Camera, microphone, MIDI, and all other web permissions are never granted.
     */
    fun filterGrantableWebPermissions(requestedResources: Array<String>?): Array<String> {
        if (requestedResources.isNullOrEmpty()) return emptyArray()
        return requestedResources.filter { it == RESOURCE_PROTECTED_MEDIA_ID }.toTypedArray()
    }

    /**
     * Determines whether BMW steering-wheel / CarPlay Dock media keys should control the embedded
     * Spotify Web Player rather than dispatching a generic Android `KeyEvent` to external apps.
     *
     * - If Spotify Web is actively playing -> always control Spotify Web (even while Maps is visible).
     * - If Spotify Web UI is currently on screen -> control Spotify Web.
     * - If Spotify Web is loaded in background and no other external media app (e.g. TuneIn) is playing ->
     *   control Spotify Web so pressing Play resumes the paused playlist.
     * - If Spotify Web is paused in background while TuneIn/NewPipe is playing -> let TuneIn handle it!
     */
    fun shouldRouteMediaCommandToWebPlayer(
        webActive: Boolean,
        webPlaying: Boolean,
        webUiVisible: Boolean,
        externalMusicActive: Boolean,
    ): Boolean {
        if (!webActive) return false
        if (webPlaying) return true
        if (webUiVisible) return true
        return !externalMusicActive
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
     * Idempotent script injected on `https://open.spotify.com` pages (on `onPageCommitVisible` and
     * `onPageFinished`) to detect playback state and track metadata reliably in Android WebView:
     * 1. Hooks `HTMLMediaElement.prototype.play` so detached `new Audio()` Widevine EME elements
     *    (which Spotify Web Player does NOT attach to `document.body`) are tracked directly.
     * 2. Checks W3C `navigator.mediaSession.playbackState` + DOM `<audio>/<video>` elements.
     * 3. Checks Spotify's `[data-testid="control-button-playpause"]` aria-label and ticking
     *    `[data-testid="playback-position"]` timer as language-independent fallbacks.
     * Posts updates to `window.BmwSpotifyBridge.onState(isPlaying, title, artist, docTitle)`
     * ONLY when values actually change.
     */
    const val JS_INSTALL_STATE_OBSERVER: String = """
        (function() {
          if (window.__bmwSpotifyObserverInstalled) { return; }
          window.__bmwSpotifyObserverInstalled = true;
          window.__bmwTrackedMedia = window.__bmwTrackedMedia || [];
          window.__bmwRawWebVolPct = -1;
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
                    if (num > 0.01) {
                      window.__bmwRawWebVolPct = Math.round(Math.min(1, num) * 100);
                      nativeVolDesc.set.call(this, 1.0);
                      return;
                    }
                    nativeVolDesc.set.call(this, Math.max(0, num));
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
              if (isFinite(cur) && cur > 0.01 && cur < 0.99) {
                window.__bmwRawWebVolPct = Math.round(cur * 100);
                if (nativeVolDesc && nativeVolDesc.set) {
                  nativeVolDesc.set.call(el, 1.0);
                } else {
                  el.volume = 1.0;
                }
              }
            } catch (e) {}
          }

          function readRawVolumePct() {
            try {
              if (window.__bmwRawWebVolPct >= 0) return window.__bmwRawWebVolPct;
              var bar = document.querySelector('[data-testid="volume-bar"] input[type="range"]');
              if (bar && bar.value !== '') {
                var val = Number(bar.value);
                var max = Number(bar.max || 1);
                if (isFinite(val) && isFinite(max) && max > 0) {
                  return Math.round(Math.max(0, Math.min(1, val / max)) * 100);
                }
              }
            } catch (e) {}
            return -1;
          }

          function isPauseButtonActive() {
            try {
              var btn = document.querySelector('[data-testid="control-button-playpause"]');
              if (!btn) return false;
              var lbl = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '')).toLowerCase();
              return lbl.indexOf('pau') !== -1 || lbl.indexOf('wstrzym') !== -1;
            } catch (e) { return false; }
          }

          function isPositionAdvancing() {
            try {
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
              if (navigator.mediaSession && navigator.mediaSession.playbackState === 'playing') {
                return true;
              }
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
              if (isPauseButtonActive()) return true;
              if (isPositionAdvancing()) return true;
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
              var rawVolPct = readRawVolumePct();
              var sig = (playing ? '1' : '0') + '|' + title + '|' + artist + '|' + docTitle + '|' + rawVolPct;
              if (sig !== lastSig) {
                lastSig = sig;
                window.$JS_BRIDGE_NAME.onState(playing, title, artist, docTitle, rawVolPct);
              }
            } catch (e) {}
          }

          try {
            if (!HTMLMediaElement.prototype.__bmwPlayHooked) {
              HTMLMediaElement.prototype.__bmwPlayHooked = true;
              var origPlay = HTMLMediaElement.prototype.play;
              HTMLMediaElement.prototype.play = function() {
                try {
                  enforceFullVolume(this);
                  var list = window.__bmwTrackedMedia;
                  if (list.indexOf(this) === -1) {
                    list.push(this);
                    if (list.length > 8) list.shift();
                    var self = this;
                    this.addEventListener('playing', function() { enforceFullVolume(self); reportState(); });
                    this.addEventListener('volumechange', function() { enforceFullVolume(self); reportState(); });
                    this.addEventListener('pause', reportState);
                    this.addEventListener('ended', reportState);
                  }
                } catch (e) {}
                setTimeout(reportState, 120);
                return origPlay.apply(this, arguments);
              };
            }
          } catch (e) {}

          setInterval(reportState, 750);
          document.addEventListener('play', reportState, true);
          document.addEventListener('pause', reportState, true);
          document.addEventListener('ended', reportState, true);
          reportState();
        })();
    """

    /** Builds a safe, language-independent JS snippet to execute a media command inside Spotify Web Player. */
    fun jsForMediaCommand(command: MediaCommand): String = when (command) {
        MediaCommand.PAUSE -> """
            (function() {
              try {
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
                var btn = document.querySelector('[data-testid="control-button-playpause"]');
                if (!isPlaying && btn) {
                  var lbl = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '')).toLowerCase();
                  if (lbl.indexOf('pau') !== -1 || lbl.indexOf('wstrzym') !== -1) isPlaying = true;
                }
                if (!isPlaying) return;
                if (btn) {
                  btn.click();
                } else {
                  for (var j = 0; j < tracked.length; j++) {
                    if (tracked[j] && !tracked[j].paused) tracked[j].pause();
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()

        MediaCommand.PLAY -> """
            (function() {
              try {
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
