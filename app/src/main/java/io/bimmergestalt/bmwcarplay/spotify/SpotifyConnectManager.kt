package io.bimmergestalt.bmwcarplay.spotify

import android.content.Context
import io.bimmergestalt.bmwcarplay.config.ProbePrefs
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable UI & diagnostic snapshot of the embedded `librespot` Spotify Connect receiver.
 */
data class SpotifyConnectState(
    val isLibraryLoaded: Boolean = SpotifyNativeBridge.isLoaded,
    val libraryLoadError: String? = SpotifyNativeBridge.loadError,
    val isRunning: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.STOPPED,
    val statusDetailHr: String = "Zaustavljeno",
    val username: String? = null,
    val deviceName: String = ProbePrefs.DEFAULT_SPOTIFY_DEVICE_NAME,
    val hasStoredCredentials: Boolean = false,
    val zeroconfActive: Boolean = false,
    val zeroconfPort: Int = 0,
    val isPlaying: Boolean = false,
    val trackTitle: String? = null,
    val trackArtist: String? = null,
    val trackAlbum: String? = null,
    val pairUrl: String? = null,
    val pairCode: String? = null,
    val pairMessageHr: String? = null,
    val localPreviewActive: Boolean = false,
    val pcmPacketsRead: Long = 0L,
    val lastPcmPeak: Int = 0,
) {
    enum class ConnectionState {
        STOPPED,
        WAITING_PAIR,
        DISCOVERABLE,
        CONNECTING,
        CONNECTED,
        DISCONNECTED,
        ERROR,
    }

    val nowPlayingLabel: String?
        get() {
            val title = trackTitle?.takeIf { it.isNotBlank() } ?: return null
            val artist = trackArtist?.takeIf { it.isNotBlank() }
            return if (artist != null) "$artist — $title" else title
        }
}

/**
 * Manages the embedded Rust `librespot` Spotify Connect receiver (`CarPlay Audio`) with strict
 * zero-idle-drain guarantees: runs ONLY while either an active BMW CarPlay session, one-time
 * account pairing (`spotify.com/pair`), or explicit home preview is running.
 */
class SpotifyConnectManager(
    private val context: Context,
    private val prefs: ProbePrefs,
    private val logger: DiagnosticLogger,
) {
    companion object {
        private const val CACHE_SUBDIR = "spotify_cache"
        private const val BITRATE_KBPS = 320
    }

    private enum class SessionMode {
        IDLE,
        PAIRING_ONLY,
        LOCAL_PREVIEW,
        CARPLAY_SESSION,
    }

    private val cacheDir: File = File(context.filesDir, CACHE_SUBDIR).apply { mkdirs() }
    private val nsdAdvertiser = SpotifyNsdAdvertiser(context, logger)

    private val running = AtomicBoolean(false)
    private val carPlayConsumerActive = AtomicBoolean(false)
    private val totalPcmReads = AtomicLong(0L)
    private val autoStopScheduled = AtomicBoolean(false)

    @Volatile
    private var sessionMode: SessionMode = SessionMode.IDLE

    @Volatile
    private var localPreviewPlayer: SpotifyLocalPreviewPlayer? = null

    @Volatile
    private var onPlaybackStartedListener: (() -> Unit)? = null

    @Volatile
    private var wasPlayingBeforeLastEvent = false

    @Volatile
    private var lastTitleForRetake: String? = null

    private val _state = MutableStateFlow(
        SpotifyConnectState(
            isLibraryLoaded = SpotifyNativeBridge.isLoaded,
            libraryLoadError = SpotifyNativeBridge.loadError,
            deviceName = prefs.spotifyDeviceName,
            hasStoredCredentials = checkHasStoredCredentials(),
        ),
    )
    val state: StateFlow<SpotifyConnectState> = _state.asStateFlow()

    val isRunning: Boolean get() = running.get()
    val isConnected: Boolean get() = _state.value.connectionState == SpotifyConnectState.ConnectionState.CONNECTED
    val isPlaying: Boolean get() = _state.value.isPlaying

    private val nativeCallback = object : SpotifyNativeBridge.Callback {
        override fun onConnectionStateChanged(state: String, username: String, detail: String) {
            val parsed = parseConnectionState(state)
            val cleanUser = username.takeIf { it.isNotBlank() }
            val hasCreds = checkHasStoredCredentials()
            logger.log(
                "SPOTIFY",
                "Stanje: $parsed${cleanUser?.let { " (korisnik=$it)" } ?: ""} — $detail",
            )
            _state.update { curr ->
                curr.copy(
                    connectionState = parsed,
                    username = cleanUser ?: curr.username.takeIf { parsed != SpotifyConnectState.ConnectionState.STOPPED },
                    statusDetailHr = detail,
                    hasStoredCredentials = hasCreds,
                    pairUrl = if (parsed == SpotifyConnectState.ConnectionState.CONNECTED) null else curr.pairUrl,
                    pairCode = if (parsed == SpotifyConnectState.ConnectionState.CONNECTED) null else curr.pairCode,
                )
            }

            // Zero-idle-battery guarantee: when launched solely for one-time account pairing
            // (neither CarPlay nor home test active), auto-stop the engine once credentials are
            // verified and saved on disk.
            if (parsed == SpotifyConnectState.ConnectionState.CONNECTED &&
                hasCreds &&
                sessionMode == SessionMode.PAIRING_ONLY &&
                autoStopScheduled.compareAndSet(false, true)
            ) {
                val verifiedUser = cleanUser ?: _state.value.username
                Thread({
                    try {
                        Thread.sleep(1_200L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (sessionMode == SessionMode.PAIRING_ONLY && running.get()) {
                        logger.log(
                            "SPOTIFY",
                            "✓ Jednokratno povezivanje završeno (${verifiedUser ?: "Spotify"}) — gasim pozadinski motor radi 0% potrošnje baterije u mirovanju",
                        )
                        stop()
                        _state.update { curr ->
                            curr.copy(
                                username = verifiedUser ?: curr.username,
                                pairMessageHr = "✓ Spotify račun povezan (${verifiedUser ?: "OK"}) — spreman za BMW CarPlay ili kućni test!",
                                hasStoredCredentials = checkHasStoredCredentials(),
                            )
                        }
                    }
                }, "spotify-pair-autostop").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        override fun onPlaybackStateChanged(playing: Boolean, title: String, artist: String, album: String) {
            val prevPlaying = wasPlayingBeforeLastEvent
            wasPlayingBeforeLastEvent = playing
            val cleanTitle = title.takeIf { it.isNotBlank() }
            val cleanArtist = artist.takeIf { it.isNotBlank() }
            val cleanAlbum = album.takeIf { it.isNotBlank() }
            val trackChanged = cleanTitle != null && cleanTitle != lastTitleForRetake
            if (cleanTitle != null) {
                lastTitleForRetake = cleanTitle
            }

            if (playing != prevPlaying) {
                val trackDesc = listOfNotNull(cleanArtist, cleanTitle).joinToString(" — ").ifBlank { "Spotify" }
                logger.log("SPOTIFY", if (playing) "▶ Spotify svira: $trackDesc" else "⏸ Spotify pauziran: $trackDesc")
            }

            _state.update { curr ->
                curr.copy(
                    isPlaying = playing,
                    trackTitle = cleanTitle ?: curr.trackTitle,
                    trackArtist = cleanArtist ?: curr.trackArtist,
                    trackAlbum = cleanAlbum ?: curr.trackAlbum,
                )
            }

            if (playing && (!prevPlaying || trackChanged)) {
                onPlaybackStartedListener?.invoke()
            }
        }

        override fun onZeroconfStateChanged(active: Boolean, port: Int, deviceName: String) {
            if (active && port > 0) {
                nsdAdvertiser.start(deviceName, port)
            } else {
                nsdAdvertiser.stop()
            }
            _state.update { curr ->
                curr.copy(
                    zeroconfActive = active,
                    zeroconfPort = if (active) port else 0,
                )
            }
        }

        override fun onDeviceAuthPrompt(verificationUrl: String, userCode: String) {
            logger.log("SPOTIFY", "Kod za povezivanje Spotify računa spreman: $userCode ($verificationUrl)")
            _state.update { curr ->
                curr.copy(
                    connectionState = SpotifyConnectState.ConnectionState.WAITING_PAIR,
                    statusDetailHr = "Otvori spotify.com/pair i potvrdi kod $userCode",
                    pairUrl = verificationUrl,
                    pairCode = userCode,
                    pairMessageHr = null,
                )
            }
        }

        override fun onDeviceAuthResult(success: Boolean, message: String) {
            logger.log("SPOTIFY", if (success) "✓ $message" else "⚠ $message")
            _state.update { curr ->
                curr.copy(
                    pairUrl = if (success) null else curr.pairUrl,
                    pairCode = if (success) null else curr.pairCode,
                    pairMessageHr = message,
                    hasStoredCredentials = checkHasStoredCredentials(),
                )
            }
        }

        override fun onNativeLog(level: String, message: String) {
            // Keep logs informative without drowning the session log in noisy HTTP/mDNS chatter
            if (level == "ERR" || level == "WARN" || message.contains("bmw_spotify_connect") ||
                message.contains("Connecting to AP") || message.contains("Authenticated as") ||
                message.contains("Loading <") || message.contains("dealer") || message.contains("Spirc")
            ) {
                logger.log("SPOTIFY", "[$level] $message")
            }
        }
    }

    fun setOnPlaybackStartedListener(listener: (() -> Unit)?) {
        onPlaybackStartedListener = listener
    }

    fun refreshStoredCredentialsFlag() {
        _state.update {
            it.copy(
                deviceName = prefs.spotifyDeviceName,
                hasStoredCredentials = checkHasStoredCredentials(),
            )
        }
    }

    /**
     * Starts the embedded Spotify Connect receiver for a live BMW CarPlay session.
     * Automatically stops any home speaker preview first so audio routes solely to BMW CarPlay.
     * When reusable credentials are already cached, skips local mDNS to keep BMW's 2.4 GHz
     * CarPlay Wi-Fi channel clean (Spotify Connect runs straight over 5G).
     */
    @Synchronized
    fun startForCarPlaySession(): Boolean {
        stopLocalPreviewOnly()
        sessionMode = SessionMode.CARPLAY_SESSION
        autoStopScheduled.set(false)
        val enableZeroconf = !checkHasStoredCredentials()
        return ensureEngineStarted(reason = "BMW CarPlay sesija", enableZeroconf = enableZeroconf)
    }

    /**
     * Starts the receiver + local phone-speaker preview (`AudioTrack`) for quick home testing
     * without needing to sit in the BMW.
     */
    @Synchronized
    fun startLocalPreviewTest(): Boolean {
        sessionMode = SessionMode.LOCAL_PREVIEW
        autoStopScheduled.set(false)
        if (!ensureEngineStarted(reason = "Kućni Spotify Connect test", enableZeroconf = true)) {
            sessionMode = SessionMode.IDLE
            return false
        }
        val prev = localPreviewPlayer
        if (prev != null && prev.isRunning) return true

        val player = SpotifyLocalPreviewPlayer(
            logger = logger,
            pullPcm44k = { buf, len -> readPcm44kStereo(buf, len) },
            onStatsUpdate = { packets, peak ->
                _state.update { it.copy(pcmPacketsRead = packets, lastPcmPeak = peak) }
            },
        )
        if (!player.start()) return false
        localPreviewPlayer = player
        updateNativeConsumerFlag()
        _state.update { it.copy(localPreviewActive = true) }
        return true
    }

    @Synchronized
    fun stopLocalPreviewOnly() {
        val prev = localPreviewPlayer
        localPreviewPlayer = null
        prev?.stop()
        updateNativeConsumerFlag()
        _state.update { it.copy(localPreviewActive = false) }
    }

    /**
     * Starts the receiver (if not already running) and initiates Spotify's official Device
     * Authorization Flow (`https://spotify.com/pair?code=XXXXXX`).
     */
    @Synchronized
    fun startAccountPairing(): Boolean {
        if (!running.get()) {
            sessionMode = SessionMode.PAIRING_ONLY
            autoStopScheduled.set(false)
        }
        if (!ensureEngineStarted(reason = "Povezivanje Spotify računa", enableZeroconf = true)) {
            if (sessionMode == SessionMode.PAIRING_ONLY) sessionMode = SessionMode.IDLE
            return false
        }
        _state.update {
            it.copy(
                pairUrl = null,
                pairCode = null,
                pairMessageHr = "Dohvaćam kod sa Spotify poslužitelja...",
            )
        }
        val ok = SpotifyNativeBridge.nativeStartDevicePairLogin()
        if (!ok) {
            _state.update { it.copy(pairMessageHr = "Pokretanje prijave nije uspjelo") }
        }
        return ok
    }

    fun cancelAccountPairing() {
        if (SpotifyNativeBridge.isLoaded && running.get()) {
            SpotifyNativeBridge.nativeCancelDevicePairLogin()
        }
        _state.update { it.copy(pairUrl = null, pairCode = null, pairMessageHr = null) }
    }

    /**
     * Clears saved Spotify credentials (`credentials.json`) and stops the engine.
     */
    @Synchronized
    fun logoutAndClearCredentials() {
        stop()
        if (SpotifyNativeBridge.isLoaded) {
            SpotifyNativeBridge.nativeClearCredentials(cacheDir.absolutePath)
        } else {
            runCatching { File(cacheDir, "credentials.json").delete() }
        }
        logger.log("SPOTIFY", "Spremljeni Spotify račun je odjavljen i obrisan")
        _state.update {
            it.copy(
                username = null,
                hasStoredCredentials = false,
                statusDetailHr = "Odjavljeno — klikni Poveži Spotify račun",
                pairUrl = null,
                pairCode = null,
                pairMessageHr = null,
                trackTitle = null,
                trackArtist = null,
                trackAlbum = null,
            )
        }
    }

    /**
     * Non-blocking shutdown helper safe to call from the Android Main Thread (e.g. Activity.onDestroy).
     */
    fun stopAsync() {
        if (!running.get() && localPreviewPlayer == null) return
        Thread({ stop() }, "spotify-async-stop").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Completely shuts down the Rust engine, Tokio runtime, Zeroconf/NSD, and local preview
     * (guarantees 0.0% idle battery drain when no session/test is active).
     */
    @Synchronized
    fun stop() {
        sessionMode = SessionMode.IDLE
        autoStopScheduled.set(false)
        stopLocalPreviewOnly()
        carPlayConsumerActive.set(false)
        nsdAdvertiser.stop()
        wasPlayingBeforeLastEvent = false
        lastTitleForRetake = null
        val wasRunning = running.getAndSet(false)
        if (wasRunning && SpotifyNativeBridge.isLoaded) {
            SpotifyNativeBridge.nativeStop()
        }
        _state.update { curr ->
            curr.copy(
                isRunning = false,
                connectionState = SpotifyConnectState.ConnectionState.STOPPED,
                statusDetailHr = if (checkHasStoredCredentials()) {
                    "Spreman (račun spremljen — pokreće se uz CarPlay)"
                } else {
                    "Zaustavljeno (nije povezan Spotify račun)"
                },
                zeroconfActive = false,
                zeroconfPort = 0,
                isPlaying = false,
                pairUrl = null,
                pairCode = null,
                localPreviewActive = false,
                hasStoredCredentials = checkHasStoredCredentials(),
            )
        }
    }

    fun setCarPlayConsumerActive(active: Boolean) {
        carPlayConsumerActive.set(active)
        updateNativeConsumerFlag()
    }

    fun clearPcmBuffer() {
        if (SpotifyNativeBridge.isLoaded && running.get()) {
            SpotifyNativeBridge.nativeClearPcmBuffer()
        }
    }

    /**
     * Non-blocking read of decoded 44.1 kHz stereo S16LE PCM from `librespot`'s ring buffer.
     * Called directly from [io.bimmergestalt.bmwcarplay.audio.CarPlayAudioSender]'s real-time loop.
     */
    fun readPcm44kStereo(dest: ByteArray, maxBytes: Int): Int {
        if (!running.get() || !SpotifyNativeBridge.isLoaded) return 0
        val n = SpotifyNativeBridge.nativeReadPcm(dest, 0, maxBytes.coerceAtMost(dest.size))
        if (n > 0) {
            totalPcmReads.incrementAndGet()
        }
        return n
    }

    fun pausePlayback(reason: String) {
        if (!running.get() || !SpotifyNativeBridge.isLoaded) return
        if (isConnected) {
            logger.log("SPOTIFY", "Pauziram Spotify Connect ($reason)")
            SpotifyNativeBridge.nativeSendCommand("pause")
            SpotifyNativeBridge.nativeClearPcmBuffer()
        }
    }

    fun sendCommand(command: String): Boolean {
        if (!running.get() || !SpotifyNativeBridge.isLoaded || !isConnected) return false
        logger.log("SPOTIFY", "Šaljem Spotify Connect naredbu: $command")
        return SpotifyNativeBridge.nativeSendCommand(command)
    }

    @Synchronized
    private fun ensureEngineStarted(reason: String, enableZeroconf: Boolean): Boolean {
        if (!SpotifyNativeBridge.isLoaded) {
            val err = SpotifyNativeBridge.loadError ?: "libbmw_spotify_connect.so nije učitan"
            logger.log("SPOTIFY", "✗ Ugrađeni Spotify Connect nije dostupan: $err")
            _state.update {
                it.copy(
                    isLibraryLoaded = false,
                    libraryLoadError = err,
                    connectionState = SpotifyConnectState.ConnectionState.ERROR,
                    statusDetailHr = "Nativna Spotify knjižnica nije učitana ($err)",
                )
            }
            return false
        }
        if (running.get()) return true

        val deviceName = prefs.spotifyDeviceName
        val deviceId = prefs.getOrCreateSpotifyDeviceId()
        val ipsCsv = if (enableZeroconf) collectLocalLanIpv4AddressesCsv() else ""

        logger.log(
            "SPOTIFY",
            "Pokrećem ugrađeni Spotify Connect receiver \"$deviceName\" ($reason, bitrate=${BITRATE_KBPS}kbps, zeroconf=$enableZeroconf, lanIP=[$ipsCsv])...",
        )

        cacheDir.mkdirs()
        totalPcmReads.set(0L)
        wasPlayingBeforeLastEvent = false
        lastTitleForRetake = null

        val ok = SpotifyNativeBridge.nativeStart(
            deviceName = deviceName,
            deviceId = deviceId,
            cacheDir = cacheDir.absolutePath,
            bitrateKbps = BITRATE_KBPS,
            enableZeroconf = enableZeroconf,
            zeroconfIpsCsv = ipsCsv,
            callback = nativeCallback,
        )
        if (!ok) {
            logger.log("SPOTIFY", "✗ Pokretanje ugrađenog Spotify Connect motora nije uspjelo")
            _state.update {
                it.copy(
                    isRunning = false,
                    connectionState = SpotifyConnectState.ConnectionState.ERROR,
                    statusDetailHr = "Pokretanje Spotify Connecta nije uspjelo",
                )
            }
            return false
        }

        running.set(true)
        updateNativeConsumerFlag()
        _state.update {
            it.copy(
                isRunning = true,
                deviceName = deviceName,
                hasStoredCredentials = checkHasStoredCredentials(),
                pcmPacketsRead = 0L,
                lastPcmPeak = 0,
            )
        }
        return true
    }

    private fun updateNativeConsumerFlag() {
        if (!SpotifyNativeBridge.isLoaded || !running.get()) return
        val active = carPlayConsumerActive.get() || (localPreviewPlayer?.isRunning == true)
        SpotifyNativeBridge.nativeSetConsumerActive(active)
    }

    private fun checkHasStoredCredentials(): Boolean =
        if (SpotifyNativeBridge.isLoaded) {
            runCatching { SpotifyNativeBridge.nativeHasStoredCredentials(cacheDir.absolutePath) }
                .getOrDefault(false)
        } else {
            File(cacheDir, "credentials.json").exists()
        }

    /**
     * Collects only local Wi-Fi / LAN IPv4 addresses suitable for Zeroconf discovery,
     * explicitly excluding cellular (`rmnet*`, `ccmni*`), VPN (`tun*`, `wg*`), and BMW CarPlay
     * isolated subnet (`172.16.222.*`) interfaces.
     */
    private fun collectLocalLanIpv4AddressesCsv(): String {
        val result = ArrayList<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val isLan = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap") || name.startsWith("swlan")
                if (!isLan) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("172.16.222.")) {
                            result.add(ip)
                        }
                    }
                }
            }
        }
        return result.distinct().joinToString(",")
    }

    private fun parseConnectionState(raw: String): SpotifyConnectState.ConnectionState =
        when (raw.uppercase()) {
            "WAITING_PAIR" -> SpotifyConnectState.ConnectionState.WAITING_PAIR
            "DISCOVERABLE" -> SpotifyConnectState.ConnectionState.DISCOVERABLE
            "CONNECTING" -> SpotifyConnectState.ConnectionState.CONNECTING
            "CONNECTED" -> SpotifyConnectState.ConnectionState.CONNECTED
            "DISCONNECTED" -> SpotifyConnectState.ConnectionState.DISCONNECTED
            "ERROR" -> SpotifyConnectState.ConnectionState.ERROR
            else -> SpotifyConnectState.ConnectionState.STOPPED
        }
}
