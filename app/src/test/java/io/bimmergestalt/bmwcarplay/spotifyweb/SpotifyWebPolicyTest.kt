package io.bimmergestalt.bmwcarplay.spotifyweb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyWebPolicyTest {

    @Test
    fun desktopUserAgent_hasNoWebViewOrMobileMarkers() {
        val ua = SpotifyWebPolicy.DESKTOP_CHROME_USER_AGENT
        assertTrue(ua.contains("Chrome/"))
        assertTrue(ua.contains("X11; Linux x86_64"))
        assertFalse(ua.contains("; wv"))
        assertFalse(ua.contains("Mobile"))
        assertFalse(ua.contains("Android"))
    }

    @Test
    fun shouldBlockExternalNavigation_allowsHttpsAllowlistAndBlocksCleartextAndAppSchemes() {
        assertFalse(SpotifyWebPolicy.shouldBlockExternalNavigation("https://open.spotify.com/"))
        assertFalse(SpotifyWebPolicy.shouldBlockExternalNavigation("https://accounts.spotify.com/en/login"))
        assertFalse(SpotifyWebPolicy.shouldBlockExternalNavigation("https://accounts.google.com/o/oauth2/v2/auth"))
        assertFalse(SpotifyWebPolicy.shouldBlockExternalNavigation("about:blank"))
        assertFalse(SpotifyWebPolicy.shouldBlockExternalNavigation("blob:https://open.spotify.com/abc"))

        // Cleartext HTTP, arbitrary external hosts, and dangerous schemes are blocked
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("http://open.spotify.com/playlist/123"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("https://evil.example.com/phish"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("data:text/html,<script>alert(1)</script>"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("javascript:alert(1)"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("file:///etc/hosts"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("spotify:track:123456"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("intent://open.spotify.com/#Intent;scheme=https;end"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("market://details?id=com.spotify.music"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation("samsungapps://ProductDetail/com.spotify.music"))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation(""))
        assertTrue(SpotifyWebPolicy.shouldBlockExternalNavigation(null))
    }

    @Test
    fun isSpotifyWebOrigin_matchesOnlyHttpsOpenSpotifyHost() {
        assertTrue(SpotifyWebPolicy.isSpotifyWebOrigin("https://open.spotify.com/"))
        assertTrue(SpotifyWebPolicy.isSpotifyWebOrigin("https://open.spotify.com/collection/tracks"))
        assertFalse(SpotifyWebPolicy.isSpotifyWebOrigin("http://open.spotify.com/"))
        assertFalse(SpotifyWebPolicy.isSpotifyWebOrigin("https://accounts.spotify.com/login"))
        assertFalse(SpotifyWebPolicy.isSpotifyWebOrigin("https://evil-open.spotify.com.example.com/"))
        assertFalse(SpotifyWebPolicy.isSpotifyWebOrigin(null))
    }

    @Test
    fun filterGrantableWebPermissions_grantsProtectedMediaIdOnlyOnOpenSpotifyOrigin() {
        val granted = SpotifyWebPolicy.filterGrantableWebPermissions(
            requestedResources = arrayOf(
                "android.webkit.resource.AUDIO_CAPTURE",
                SpotifyWebPolicy.RESOURCE_PROTECTED_MEDIA_ID,
                "android.webkit.resource.VIDEO_CAPTURE",
            ),
            originUrl = "https://open.spotify.com/",
        )
        assertArrayEquals(arrayOf(SpotifyWebPolicy.RESOURCE_PROTECTED_MEDIA_ID), granted)

        // Never grant Widevine DRM to non-open.spotify.com origins or HTTP
        assertEquals(
            0,
            SpotifyWebPolicy.filterGrantableWebPermissions(
                requestedResources = arrayOf(SpotifyWebPolicy.RESOURCE_PROTECTED_MEDIA_ID),
                originUrl = "https://accounts.spotify.com/",
            ).size,
        )
        assertEquals(
            0,
            SpotifyWebPolicy.filterGrantableWebPermissions(
                requestedResources = arrayOf(SpotifyWebPolicy.RESOURCE_PROTECTED_MEDIA_ID),
                originUrl = "http://open.spotify.com/",
            ).size,
        )
        assertEquals(
            0,
            SpotifyWebPolicy.filterGrantableWebPermissions(
                requestedResources = arrayOf(SpotifyWebPolicy.RESOURCE_PROTECTED_MEDIA_ID),
                originUrl = null,
            ).size,
        )

        val deniedAll = SpotifyWebPolicy.filterGrantableWebPermissions(
            requestedResources = arrayOf("android.webkit.resource.AUDIO_CAPTURE", "android.webkit.resource.VIDEO_CAPTURE"),
            originUrl = "https://open.spotify.com/",
        )
        assertEquals(0, deniedAll.size)
        assertEquals(0, SpotifyWebPolicy.filterGrantableWebPermissions(null, "https://open.spotify.com/").size)
    }

    @Test
    fun shouldRouteMediaCommandToWebPlayer_respectsSpotifyAndExternalApps() {
        // Inactive -> never route to web player
        assertFalse(
            SpotifyWebPolicy.shouldRouteMediaCommandToWebPlayer(
                webActive = false,
                webPlaying = false,
                webUiVisible = false,
                externalMusicActive = false,
            ),
        )
        // Playing in background while Google Maps is visible -> control Spotify Web
        assertTrue(
            SpotifyWebPolicy.shouldRouteMediaCommandToWebPlayer(
                webActive = true,
                webPlaying = true,
                webUiVisible = false,
                externalMusicActive = true,
            ),
        )
        // Paused in background, Spotify Web was last active player -> resume Spotify Web
        assertTrue(
            SpotifyWebPolicy.shouldRouteMediaCommandToWebPlayer(
                webActive = true,
                webPlaying = false,
                webUiVisible = false,
                externalMusicActive = false,
                webWasLastActivePlayer = true,
            ),
        )
        // Auto-started idle Spotify Web in background when TuneIn/NewPipe was last active -> do NOT hijack Play!
        assertFalse(
            SpotifyWebPolicy.shouldRouteMediaCommandToWebPlayer(
                webActive = true,
                webPlaying = false,
                webUiVisible = false,
                externalMusicActive = false,
                webWasLastActivePlayer = false,
            ),
        )
        // Paused in background while TuneIn is actively playing -> let TuneIn keep steering-wheel keys!
        assertFalse(
            SpotifyWebPolicy.shouldRouteMediaCommandToWebPlayer(
                webActive = true,
                webPlaying = false,
                webUiVisible = false,
                externalMusicActive = true,
            ),
        )
        // Spotify Web screen is open in front -> control Spotify Web
        assertTrue(
            SpotifyWebPolicy.shouldRouteMediaCommandToWebPlayer(
                webActive = true,
                webPlaying = false,
                webUiVisible = true,
                externalMusicActive = true,
                webWasLastActivePlayer = false,
            ),
        )
    }

    @Test
    fun cleanTrackLabel_formatsArtistAndTitleAndIgnoresGenericTitles() {
        assertEquals(
            "Daft Punk – Instant Crush",
            SpotifyWebPolicy.cleanTrackLabel("Instant Crush", "Daft Punk", "Spotify – Web Player"),
        )
        assertEquals(
            "Daft Punk - Instant Crush",
            SpotifyWebPolicy.cleanTrackLabel("Daft Punk - Instant Crush", "Daft Punk", null),
        )
        assertEquals(
            "Midnight City • M83",
            SpotifyWebPolicy.cleanTrackLabel("", "", "Midnight City • M83"),
        )
        assertNull(SpotifyWebPolicy.cleanTrackLabel("", "", "Spotify – Web Player: Music for everyone"))
        assertNull(SpotifyWebPolicy.cleanTrackLabel(null, null, "Spotify"))
    }

    @Test
    fun jsForMediaCommand_targetsSpotifyTestIdsForAllCommands() {
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PAUSE).contains("control-button-playpause"))
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PLAY).contains("control-button-playpause"))
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PLAY_PAUSE).contains("control-button-playpause"))
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.NEXT).contains("control-button-skip-forward"))
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PREV).contains("control-button-skip-back"))
        assertTrue(SpotifyWebPolicy.JS_FORCE_DESKTOP_VIEWPORT.contains("width=1024"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("HTMLMediaElement.prototype.play"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("playback-position"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("__bmwVolHooked"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("enforceFullVolume"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("__bmwPendingVolClampPct"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("isRemoteConnectActive"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("__bmwMarkPauseRequested"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("__bmwForceReportState"))
        assertTrue(SpotifyWebPolicy.JS_INSTALL_STATE_OBSERVER.contains("resetPositionProgress"))
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PAUSE).contains("__bmwLastPauseClickAtMs"))
        assertTrue(SpotifyWebPolicy.jsForMediaCommand(SpotifyWebPolicy.MediaCommand.PAUSE).contains("tracked[j].pause()"))
    }

    @Test
    fun pauseDebounce_blocksRapidDuplicateToggleAndAllowsLaterPause() {
        // Reproduces session_20261202_044907_1.log (04:49:57.159 double pausePlayback in same ms)
        assertTrue(SpotifyWebPolicy.shouldIssuePauseCommand(nowMs = 10_000L, lastPauseIssuedAtMs = 0L))
        assertFalse(SpotifyWebPolicy.shouldIssuePauseCommand(nowMs = 10_000L, lastPauseIssuedAtMs = 10_000L))
        assertFalse(SpotifyWebPolicy.shouldIssuePauseCommand(nowMs = 10_144L, lastPauseIssuedAtMs = 10_000L))
        assertFalse(SpotifyWebPolicy.shouldIssuePauseCommand(nowMs = 11_199L, lastPauseIssuedAtMs = 10_000L))
        assertTrue(SpotifyWebPolicy.shouldIssuePauseCommand(nowMs = 11_200L, lastPauseIssuedAtMs = 10_000L))
    }

    @Test
    fun playStateEchoSuppression_blocksStaleTrueEchoAfterPauseAndAllowsFalseOrExpired() {
        // Reproduces session_20261202_044907_1.log (04:49:46.871 stale playing=true 166ms after pausePlayback)
        val suppressUntil = 10_000L + SpotifyWebPolicy.PAUSE_ECHO_SUPPRESS_MS
        assertTrue(
            SpotifyWebPolicy.shouldSuppressPlayStateEcho(
                reportedPlaying = true,
                nowMs = 10_166L,
                pauseSuppressUntilMs = suppressUntil,
            ),
        )
        // Confirmed paused (false) is never suppressed
        assertFalse(
            SpotifyWebPolicy.shouldSuppressPlayStateEcho(
                reportedPlaying = false,
                nowMs = 10_166L,
                pauseSuppressUntilMs = suppressUntil,
            ),
        )
        // Genuine play after suppress window expires is allowed
        assertFalse(
            SpotifyWebPolicy.shouldSuppressPlayStateEcho(
                reportedPlaying = true,
                nowMs = suppressUntil,
                pauseSuppressUntilMs = suppressUntil,
            ),
        )
        // Cleared window (0L) never suppresses
        assertFalse(
            SpotifyWebPolicy.shouldSuppressPlayStateEcho(
                reportedPlaying = true,
                nowMs = 10_166L,
                pauseSuppressUntilMs = 0L,
            ),
        )
    }

    @Test
    fun fmTakeSettleGuard_blocksImmediateRetakeWarAndAllowsGenuineUserResume() {
        // Reproduces session_20261202_044907_1.log: BMW changeModes(audio=1) at t=46_703,
        // phantom Spotify Web start 168ms later at t=46_871 must be blocked!
        assertFalse(
            SpotifyWebPolicy.shouldAllowFmAudioRetakeAfterCarTake(
                carOwnsAudio = true,
                nowMs = 46_871L,
                carTookAudioAtMs = 46_703L,
            ),
        )
        assertFalse(
            SpotifyWebPolicy.shouldAllowFmAudioRetakeAfterCarTake(
                carOwnsAudio = true,
                nowMs = 48_202L,
                carTookAudioAtMs = 46_703L,
            ),
        )
        // After 1.5s settle window, user pressing Play reclaims BMW audio cleanly
        assertTrue(
            SpotifyWebPolicy.shouldAllowFmAudioRetakeAfterCarTake(
                carOwnsAudio = true,
                nowMs = 48_203L,
                carTookAudioAtMs = 46_703L,
            ),
        )
        // When car does not own audio, never blocked
        assertTrue(
            SpotifyWebPolicy.shouldAllowFmAudioRetakeAfterCarTake(
                carOwnsAudio = false,
                nowMs = 46_871L,
                carTookAudioAtMs = 46_703L,
            ),
        )
    }

    @Test
    fun shouldAutoStartOnBmwConnect_requiresToggleMirrorAndAudio() {
        assertTrue(
            SpotifyWebPolicy.shouldAutoStartOnBmwConnect(
                autoStartEnabled = true,
                isScreenMirrorMode = true,
                carPlayAudioEnabled = true,
            ),
        )
        assertFalse(
            SpotifyWebPolicy.shouldAutoStartOnBmwConnect(
                autoStartEnabled = false,
                isScreenMirrorMode = true,
                carPlayAudioEnabled = true,
            ),
        )
        assertFalse(
            SpotifyWebPolicy.shouldAutoStartOnBmwConnect(
                autoStartEnabled = true,
                isScreenMirrorMode = false,
                carPlayAudioEnabled = true,
            ),
        )
        assertFalse(
            SpotifyWebPolicy.shouldAutoStartOnBmwConnect(
                autoStartEnabled = true,
                isScreenMirrorMode = true,
                carPlayAudioEnabled = false,
            ),
        )
    }

    @Test
    fun buildDesktopChromeUserAgent_usesLiveWebViewChromeVersionWithSafeFallback() {
        val s25WebViewUa =
            "Mozilla/5.0 (Linux; Android 17; SM-S931B Build/TEST; wv) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Version/4.0 Chrome/142.0.7420.89 Mobile Safari/537.36"
        val built = SpotifyWebPolicy.buildDesktopChromeUserAgent(s25WebViewUa)
        assertTrue(built.contains("Chrome/142.0.7420.89"))
        assertTrue(built.contains("X11; Linux x86_64"))
        assertFalse(built.contains("; wv"))
        assertFalse(built.contains("Mobile"))
        assertFalse(built.contains("Android"))

        val majorOnly = SpotifyWebPolicy.buildDesktopChromeUserAgent("Chrome/139 Safari/537.36")
        assertTrue(majorOnly.contains("Chrome/139.0.0.0"))

        assertEquals(
            SpotifyWebPolicy.DESKTOP_CHROME_USER_AGENT,
            SpotifyWebPolicy.buildDesktopChromeUserAgent(null),
        )
        assertEquals(
            SpotifyWebPolicy.DESKTOP_CHROME_USER_AGENT,
            SpotifyWebPolicy.buildDesktopChromeUserAgent("Chrome/88.0.4324.181"),
        )
    }
}
