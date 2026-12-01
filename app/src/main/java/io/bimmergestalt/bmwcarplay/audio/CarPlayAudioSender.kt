package io.bimmergestalt.bmwcarplay.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.bimmergestalt.bmwcarplay.airplay.rtsp.TimingServer
import io.bimmergestalt.bmwcarplay.config.ProbePrefs
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * CarPlay Realtime Audio sender (`Phone → BMW`) over `carNetwork` UDP RTP + ChaCha20-Poly1305.
 *
 * Captures internal media audio (TuneIn, NewPipe, YouTube, podcasts, etc.) using Android's
 * `AudioPlaybackCapture` API (`USAGE_MEDIA`, `USAGE_GAME`, `USAGE_UNKNOWN`) on the active
 * [MediaProjection] token, encodes to raw AAC-LC (`type=102`, 1024 samples/frame — verified for
 * BMW `HU_ENTRYNAV2`) or streams raw PCM16-LE (`type=100`, 352 samples/frame), and sends
 * phase-locked 20-byte `PT=0xD4` [CarPlayAudioFraming] sync packets anchored to the exact packet
 * emission `System.nanoTime()` matching [TimingServer].
 *
 * v0.6.0 Audio Safety & Ownership Controls:
 * - Clean phone speaker muting using `ADJUST_MUTE` (with index-0 fallback) and synchronous
 *   disk persistence so the phone never gets stuck muted after a crash, disconnect, or update.
 * - Live toggling of phone speaker muting mid-session.
 * - Ownership-aware FM/DAB handoff: when BMW takes `mainAudio` (`transferType=1`), pauses phone
 *   media (`AUDIOFOCUS_GAIN` + `KEYCODE_MEDIA_PAUSE`) before restoring phone speaker volume,
 *   and detects user-initiated resume via permanent `AUDIOFOCUS_LOSS` + active media confirmation.
 * - Temporary phone speaker unmute for `USAGE_ASSISTANT` (Google Assistant / Bixby) since
 *   assistant audio cannot be captured and shares the media volume group.
 * - Volume-key guard: 1st press re-mutes with a reminder toast; 2nd press within 3 s unlocks
 *   the phone speaker for the rest of the session.
 * - DRM silence detection via [DrmSilenceDetector] (warns when Spotify/Netflix blocks capture).
 */
class CarPlayAudioSender(
    private val context: Context,
    private val prefs: ProbePrefs,
    private val carNetwork: Network,
    private val host: InetAddress,
    initialDataPort: Int,
    initialControlPort: Int,
    initialCandidate: CarPlayAudioNegotiator.AudioStreamCandidate,
    initialStreamKey: ByteArray,
    mutePhoneSpeaker: Boolean,
    private val logger: DiagnosticLogger,
    private val onStatsUpdate: ((packetsSent: Long, nonSilentPackets: Long, peak: Int) -> Unit)? = null,
    private val onDrmSilenceWarning: ((warningHr: String?) -> Unit)? = null,
    private val onUserMediaPlaybackRequested: (() -> Unit)? = null,
) {
    companion object {
        private const val UDP_SEND_BUFFER_BYTES = 256 * 1024
        private const val DSCP_EF_TRAFFIC_CLASS = 0xB8 // WMM Voice priority over video bursts
        private const val HEALTH_LOG_INTERVAL_MS = 15_000L
        private const val ASSISTANT_REMUTE_DELAY_MS = 650L
        private const val VOLUME_EVENT_IGNORE_WINDOW_MS = 600L
        private const val VOLUME_DOUBLE_PRESS_WINDOW_MS = 3_000L
        // Internet radio players (e.g. TuneIn on 5G) often buffer 2–6s between AUDIOFOCUS_GAIN and AudioTrack start
        private const val FOCUS_LOSS_RETAKE_CONFIRM_WINDOW_MS = 10_000L
        internal const val RECENT_MEDIA_BEFORE_FOCUS_LOSS_MS = 2_500L
        private const val FOCUS_REARM_GRACE_MS = 150L
        internal const val FM_TAKE_SETTLE_MS = 1_500L
        internal const val FALLBACK_RETAKE_COOLDOWN_MS = 3_000L
        private const val MEDIA_PAUSE_SETTLE_MS = 180L
        private const val TRANSPORT_JOIN_TIMEOUT_MS = 400L
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"

        /**
         * Matches players (such as Chromium WebView / Spotify Web) that create/start their
         * `USAGE_MEDIA` AudioTrack slightly BEFORE `AUDIOFOCUS_LOSS` arrives on the main looper
         * (observed in `session_20261201_200336_1.log`: `aktivanMedij=true` at 20:05:35.262,
         * `AUDIOFOCUS_LOSS` 133 ms later at 20:05:35.395).
         */
        internal fun hasRecentMediaBeforeFocusLoss(
            nowMs: Long,
            lastMediaActiveSeenAtMs: Long,
            carTookAudioAtMs: Long,
            recentWindowMs: Long = RECENT_MEDIA_BEFORE_FOCUS_LOSS_MS,
            settleMs: Long = FM_TAKE_SETTLE_MS,
        ): Boolean {
            if (lastMediaActiveSeenAtMs <= 0L) return false
            if (carTookAudioAtMs > 0L && (lastMediaActiveSeenAtMs - carTookAudioAtMs) < settleMs) return false
            val ageMs = nowMs - lastMediaActiveSeenAtMs
            return ageMs in 0L..recentWindowMs
        }

        /**
         * Safety net against permanent FM-retake deadlock: if our guard `AUDIOFOCUS_GAIN` was
         * already lost earlier (e.g. a stalled/DRM app took focus and the 10s window expired with
         * no active track), a later fresh `USAGE_MEDIA`/`USAGE_GAME` transition (`false -> true`)
         * after FM settle still triggers CarPlay audio retake — while Google Maps / Radarbot
         * (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`) never trigger because `nowMediaActive == false`.
         */
        internal fun shouldTriggerFallbackMediaRetake(
            carOwnsAudio: Boolean,
            holdingPauseFocus: Boolean,
            prevMediaActive: Boolean,
            nowMediaActive: Boolean,
            nowMs: Long,
            carTookAudioAtMs: Long,
            lastFallbackRetakeAtMs: Long,
            settleMs: Long = FM_TAKE_SETTLE_MS,
            cooldownMs: Long = FALLBACK_RETAKE_COOLDOWN_MS,
        ): Boolean {
            if (!carOwnsAudio) return false
            if (holdingPauseFocus) return false
            if (prevMediaActive || !nowMediaActive) return false
            if (carTookAudioAtMs > 0L && (nowMs - carTookAudioAtMs) < settleMs) return false
            if (lastFallbackRetakeAtMs > 0L && (nowMs - lastFallbackRetakeAtMs) < cooldownMs) return false
            return true
        }
    }

    @Volatile
    private var dataPort: Int = initialDataPort

    @Volatile
    private var controlPort: Int = initialControlPort

    @Volatile
    private var candidate: CarPlayAudioNegotiator.AudioStreamCandidate = initialCandidate

    @Volatile
    private var streamKey: ByteArray = initialStreamKey.copyOf()

    @Volatile
    private var syncIntervalPackets: Long = computeSyncIntervalPackets(initialCandidate)

    private val running = AtomicBoolean(false)
    private val transportRunning = AtomicBoolean(false)
    private val transportGeneration = AtomicInteger(0)
    private val rtpPaused = AtomicBoolean(false)
    private val markerPending = AtomicBoolean(true)

    private val userMuteEnabled = AtomicBoolean(mutePhoneSpeaker)
    private val carOwnsAudio = AtomicBoolean(false)
    private val speakerMutedNow = AtomicBoolean(false)
    private val volumeGuardDisabledForSession = AtomicBoolean(false)
    private val assistantActive = AtomicBoolean(false)
    private val activeMediaPlayerPresent = AtomicBoolean(false)
    private val holdingPauseFocus = AtomicBoolean(false)

    private val packetsSent = AtomicLong(0L)
    private val nonSilentPackets = AtomicLong(0L)
    private val udpDrops = AtomicLong(0L)
    private val syncPacketsSent = AtomicLong(0L)
    private val recentPeak = AtomicInteger(0)
    private val ignoreVolumeEventUntilMs = AtomicLong(0L)
    private val lastVolumeKeyPressMs = AtomicLong(0L)
    private val focusLossRetakeDeadlineMs = AtomicLong(0L)
    private val carTookAudioAtMs = AtomicLong(0L)
    private val lastMediaActiveSeenAtMs = AtomicLong(0L)
    private val lastFallbackRetakeAtMs = AtomicLong(0L)
    private val assistantLogCount = AtomicInteger(0)

    private val drmSilenceDetector = DrmSilenceDetector()

    @Volatile
    private var rtpSequence = 0

    @Volatile
    private var rtpTimestamp = 0L

    @Volatile
    private var nonceCounter = 0L

    @Volatile
    private var syncSequence = 0

    @Volatile
    private var firstSyncSent = false

    @Volatile
    private var dataSocket: DatagramSocket? = null

    @Volatile
    private var syncSocket: DatagramSocket? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var aacEncoder: AacLcAudioEncoder? = null

    @Volatile
    private var captureThread: Thread? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingAssistantRemute: Runnable? = null
    private var pendingFocusRearm: Runnable? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var volumeReceiver: BroadcastReceiver? = null
    private var pauseFocusRequest: AudioFocusRequest? = null

    private val sendLock = Any()
    private val muteLock = Any()
    private val transportLock = Any()
    private val focusLock = Any()

    val isRunning: Boolean get() = running.get()
    val isTransportRunning: Boolean get() = transportRunning.get()
    val totalPacketsSent: Long get() = packetsSent.get()

    private fun computeSyncIntervalPackets(c: CarPlayAudioNegotiator.AudioStreamCandidate): Long =
        (c.sampleRate / c.samplesPerFrame.coerceAtLeast(1)).toLong().coerceAtLeast(10L)

    private fun handleGuardFocusChange(sourceReq: AudioFocusRequest, focusChange: Int) {
        if (!running.get()) return
        synchronized(focusLock) {
            if (pauseFocusRequest !== sourceReq) return
        }
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS && carOwnsAudio.get()) {
            holdingPauseFocus.set(false)
            val nowMs = SystemClock.uptimeMillis()
            val deadline = nowMs + FOCUS_LOSS_RETAKE_CONFIRM_WINDOW_MS
            focusLossRetakeDeadlineMs.set(deadline)
            val recentMedia = hasRecentMediaBeforeFocusLoss(
                nowMs = nowMs,
                lastMediaActiveSeenAtMs = lastMediaActiveSeenAtMs.get(),
                carTookAudioAtMs = carTookAudioAtMs.get(),
            )
            logger.log(
                "AUDIO",
                "Detektiran trajni AUDIOFOCUS_LOSS dok BMW drži zvuk (FM) — " +
                    if (activeMediaPlayerPresent.get() || recentMedia) {
                        "aktivni medij već potvrđen (prethodno=${nowMs - lastMediaActiveSeenAtMs.get()}ms) — odmah vraćam CarPlay zvuk!"
                    } else {
                        "čekam potvrdu aktivnog medija (${FOCUS_LOSS_RETAKE_CONFIRM_WINDOW_MS / 1000}s prozor) za povrat CarPlay zvuka"
                    },
            )
            // Match both active media right now AND Chromium/WebView media that started just before AUDIOFOCUS_LOSS
            if (activeMediaPlayerPresent.get() || recentMedia) {
                lastMediaActiveSeenAtMs.set(0L)
                maybeTriggerConfirmedRetake()
            } else {
                // If no media starts within 10s, silently re-arm guard AudioFocus so future Play never deadlocks
                scheduleFocusRearm()
            }
        }
    }

    /**
     * Releases any held guard `AudioFocusRequest` immediately when an in-process player (embedded
     * Spotify WebView) begins playback, preventing same-process focus friction while BMW audio
     * retake negotiates.
     */
    fun releasePauseFocusForLocalPlayback(reason: String) {
        cancelPendingFocusRearm()
        if (holdingPauseFocus.get() || pauseFocusRequest != null) {
            abandonPauseFocus()
            logger.log("AUDIO", "Oslobođen čuvarski AudioFocus za lokalni player ($reason)")
        }
    }

    /**
     * Pauses or resumes RTP emission (e.g., on BMW `borrow`/`take` vs `unborrow`/`untake`).
     * When resuming, marks the next RTP packet with the Marker bit to re-anchor BMW's buffer.
     */
    fun setRtpPaused(paused: Boolean, reason: String) {
        val prev = rtpPaused.getAndSet(paused)
        if (prev != paused) {
            if (!paused) {
                markerPending.set(true)
                drmSilenceDetector.reset()
                logger.log("AUDIO", "Nastavljam slanje RTP zvuka ($reason)")
            } else {
                drmSilenceDetector.reset()
                onDrmSilenceWarning?.invoke(null)
                logger.log("AUDIO", "Pauziram slanje RTP paketa ($reason)")
            }
        }
    }

    /**
     * Called when BMW explicitly takes `mainAudio` (`transferType=1`, e.g. user chose FM/DAB radio).
     * Pauses active phone media first (so TuneIn doesn't blast out of the phone speaker), holds
     * audio focus to detect user resume later, and restores phone speaker volume so navigation
     * voice prompts remain audible on the phone while FM radio plays.
     */
    fun onCarTookMainAudio() {
        carOwnsAudio.set(true)
        carTookAudioAtMs.set(SystemClock.uptimeMillis())
        focusLossRetakeDeadlineMs.set(0L)
        lastMediaActiveSeenAtMs.set(0L)
        cancelPendingFocusRearm()
        cancelPendingAssistantRemute()
        assistantActive.set(false)
        drmSilenceDetector.reset()
        onDrmSilenceWarning?.invoke(null)

        Thread({
            if (!running.get()) return@Thread
            pausePhoneMedia(holdFocus = true, reason = "BMW preuzeo zvuk (FM radio)")
            try {
                Thread.sleep(MEDIA_PAUSE_SETTLE_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!running.get() || !carOwnsAudio.get()) return@Thread
            synchronized(muteLock) {
                if (speakerMutedNow.get() || prefs.volumeMutedByApp || prefs.savedMediaVolumeBeforeMute > 0) {
                    restorePhoneMediaSpeakerLocked(reason = "BMW preuzeo zvuk (FM radio — navigacija čujna na mobitelu)")
                }
            }
        }, "carplay-audio-car-take").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Called when BMW releases `mainAudio` (`transferType=2`) or confirms our CarPlay audio re-take.
     * Releases any held pause focus and re-mutes the phone speaker if the user mute switch is ON.
     */
    fun onCarPlayRegainedMainAudio() {
        carOwnsAudio.set(false)
        focusLossRetakeDeadlineMs.set(0L)
        lastMediaActiveSeenAtMs.set(0L)
        cancelPendingFocusRearm()
        abandonPauseFocus()
        synchronized(muteLock) {
            if (running.get() && userMuteEnabled.get() && !volumeGuardDisabledForSession.get()) {
                mutePhoneMediaSpeakerLocked(initial = false)
            }
        }
    }

    /**
     * Live-toggles phone speaker muting during an active CarPlay session.
     * Respects the safety invariant: never mutes the phone while BMW owns audio (FM radio).
     */
    fun setMutePhoneSpeakerEnabled(enabled: Boolean) {
        userMuteEnabled.set(enabled)
        if (!running.get()) return
        synchronized(muteLock) {
            if (enabled) {
                volumeGuardDisabledForSession.set(false)
                if (carOwnsAudio.get()) {
                    logger.log(
                        "AUDIO",
                        "Utišavanje mobitela uključeno — primijenit će se čim se zvuk vrati s BMW FM radija na CarPlay",
                    )
                } else if (!speakerMutedNow.get()) {
                    mutePhoneMediaSpeakerLocked(initial = false)
                }
            } else {
                cancelPendingAssistantRemute()
                if (speakerMutedNow.get() || prefs.volumeMutedByApp || prefs.savedMediaVolumeBeforeMute > 0) {
                    restorePhoneMediaSpeakerLocked(reason = "korisnik isključio utišavanje mobitela")
                }
            }
        }
    }

    private data class TransportSnapshot(
        val generation: Int,
        val recorder: AudioRecord,
        val encoder: AacLcAudioEncoder?,
        val dataSock: DatagramSocket,
        val syncSock: DatagramSocket?,
        val candidate: CarPlayAudioNegotiator.AudioStreamCandidate,
        val streamKey: ByteArray,
        val dataPort: Int,
        val controlPort: Int,
        val syncIntervalPackets: Long,
        val framePcmBytes: Int,
    )

    /**
     * Starts capturing internal Android playback audio and streaming to BMW.
     * Must ONLY be called AFTER RTSP `RECORD 200 OK`.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(mediaProjection: MediaProjection): Boolean {
        if (running.get()) return true

        running.set(true)
        rtpPaused.set(false)
        markerPending.set(true)
        firstSyncSent = false
        carOwnsAudio.set(false)
        assistantActive.set(false)
        volumeGuardDisabledForSession.set(false)
        focusLossRetakeDeadlineMs.set(0L)
        carTookAudioAtMs.set(0L)
        lastMediaActiveSeenAtMs.set(0L)
        lastFallbackRetakeAtMs.set(0L)
        lastVolumeKeyPressMs.set(0L)
        assistantLogCount.set(0)
        cancelPendingFocusRearm()
        drmSilenceDetector.reset()

        val started = synchronized(transportLock) {
            startTransportLocked(mediaProjection, startPaused = false)
        }
        if (!started) {
            stop()
            return false
        }

        registerPlaybackWatcher()
        registerVolumeKeyGuard()

        synchronized(muteLock) {
            if (userMuteEnabled.get()) {
                mutePhoneMediaSpeakerLocked(initial = true)
            } else {
                logger.log("AUDIO", "Zvučnik mobitela nije utišan (korisnička postavka)")
            }
        }
        return true
    }

    /**
     * Cleanly suspends ONLY the local audio capture + UDP transport (`AudioRecord`,
     * `AacLcAudioEncoder`, UDP data/sync sockets) right before sending RTSP `TEARDOWN` for the
     * audio stream when BMW takes `mainAudio` (e.g. FM radio preset 1–8).
     *
     * Keeps session-level watchers (`AudioPlaybackCallback`, `pauseFocusListener`, volume guard)
     * alive so starting TuneIn/SmartTube later can automatically re-open a fresh audio stream.
     */
    fun suspendTransportForCarTake(reason: String) {
        rtpPaused.set(true)
        drmSilenceDetector.reset()
        onDrmSilenceWarning?.invoke(null)
        synchronized(transportLock) {
            if (!transportRunning.get() && audioRecord == null && dataSocket == null && syncSocket == null) {
                return
            }
            val encDrops = stopTransportLocked()
            logger.log(
                "AUDIO",
                "Obustavljen audio transport ($reason, encOdbac=$encDrops) — AudioRecord i UDP utičnice zatvorene, nadzor medija ostaje aktivan",
            )
        }
    }

    /**
     * Re-attaches a freshly negotiated mid-session CarPlay audio stream (new UDP `dataPort`,
     * `controlPort`, `connId`-derived ChaCha20 key, and `AudioRecord` / encoder) while the video
     * session remains uninterrupted. Resets RTP sequence, timestamp, sync state, and ChaCha20 nonce.
     */
    @SuppressLint("MissingPermission")
    fun reattachTransportAndStart(
        mediaProjection: MediaProjection,
        newCandidate: CarPlayAudioNegotiator.AudioStreamCandidate,
        newDataPort: Int,
        newControlPort: Int,
        newStreamKey: ByteArray,
        startPaused: Boolean = false,
    ): Boolean {
        if (!running.get()) return false
        return synchronized(transportLock) {
            stopTransportLocked()
            candidate = newCandidate
            dataPort = newDataPort
            controlPort = newControlPort
            streamKey = newStreamKey.copyOf()
            syncIntervalPackets = computeSyncIntervalPackets(newCandidate)
            synchronized(sendLock) {
                rtpSequence = 0
                rtpTimestamp = 0L
                nonceCounter = 0L
                syncSequence = 0
                firstSyncSent = false
                markerPending.set(true)
            }
            drmSilenceDetector.reset()
            onDrmSilenceWarning?.invoke(null)
            startTransportLocked(mediaProjection, startPaused = startPaused)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startTransportLocked(
        mediaProjection: MediaProjection,
        startPaused: Boolean,
    ): Boolean {
        val localCandidate = candidate
        val localDataPort = dataPort
        val localControlPort = controlPort
        val localKey = streamKey.copyOf()
        val localSyncInterval = syncIntervalPackets
        val framePcmBytes = localCandidate.samplesPerFrame * localCandidate.channels * 2

        try {
            val localDataSock = openDataSocket(localDataPort)
            dataSocket = localDataSock

            val localSyncSock = if (localControlPort > 0) {
                openSyncSocket(localControlPort).also { syncSocket = it }
            } else {
                null
            }

            val localEncoder = if (localCandidate.codec == CarPlayAudioNegotiator.Codec.AAC_LC) {
                val enc = AacLcAudioEncoder(
                    sampleRate = localCandidate.sampleRate,
                    channels = localCandidate.channels,
                    logger = logger,
                )
                if (!enc.start()) {
                    stopTransportLocked()
                    return false
                }
                aacEncoder = enc
                enc
            } else {
                null
            }

            val captureConfig = buildCaptureConfig(mediaProjection)
            val channelMask =
                if (localCandidate.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(localCandidate.sampleRate)
                .setChannelMask(channelMask)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                localCandidate.sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(framePcmBytes * 4)
            // ~256 ms ring buffer absorbs GC / UI transitions without AudioRecord overruns
            val bufferBytes = maxOf(minBuf, framePcmBytes * 12)

            val recorder = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferBytes)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                logger.log("AUDIO", "✗ AudioRecord (AudioPlaybackCapture) inicijalizacija nije uspjela (state=${recorder.state})")
                runCatching { recorder.release() }
                stopTransportLocked()
                return false
            }

            audioRecord = recorder
            val gen = transportGeneration.incrementAndGet()
            rtpPaused.set(startPaused)
            markerPending.set(true)
            firstSyncSent = false
            transportRunning.set(true)

            val snapshot = TransportSnapshot(
                generation = gen,
                recorder = recorder,
                encoder = localEncoder,
                dataSock = localDataSock,
                syncSock = localSyncSock,
                candidate = localCandidate,
                streamKey = localKey,
                dataPort = localDataPort,
                controlPort = localControlPort,
                syncIntervalPackets = localSyncInterval,
                framePcmBytes = framePcmBytes,
            )

            logger.log(
                "AUDIO",
                "✓ CarPlay audio ${if (gen == 1) "pokrenut" else "ponovno pokrenut (tok #$gen)"}: ${localCandidate.summary} → ${host.hostAddress}:$localDataPort" +
                    (if (localControlPort > 0) " (phase-locked sync svaka $localSyncInterval pak., controlPort=$localControlPort)" else " (bez controlPort)") +
                    (if (startPaused) " [pauziran zbog BMW borrow]" else "") +
                    " | AudioPlaybackCapture=[MEDIA, GAME, UNKNOWN]",
            )

            val thread = Thread({ captureLoop(snapshot) }, "carplay-audio-capture-$gen").apply {
                isDaemon = true
                start()
            }
            captureThread = thread
            return true
        } catch (e: SecurityException) {
            logger.log("AUDIO", "✗ Nedostaje dozvola RECORD_AUDIO za hvatanje zvuka aplikacija: ${e.message}")
            stopTransportLocked()
            return false
        } catch (e: Exception) {
            logger.log("AUDIO", "✗ Pokretanje CarPlay zvuka nije uspjelo: ${e.message}")
            stopTransportLocked()
            return false
        }
    }

    private fun stopTransportLocked(): Long {
        val prevRecorder = audioRecord
        audioRecord = null
        val prevEncoder = aacEncoder
        aacEncoder = null
        val prevDataSock = dataSocket
        dataSocket = null
        val prevSyncSock = syncSocket
        syncSocket = null
        val prevThread = captureThread
        captureThread = null

        transportRunning.set(false)
        // Stop AudioRecord first so any blocked READ_BLOCKING call unblocks cleanly before release
        runCatching { prevRecorder?.stop() }
        runCatching { prevDataSock?.close() }
        runCatching { prevSyncSock?.close() }

        if (prevThread != null && prevThread !== Thread.currentThread()) {
            prevThread.interrupt()
            runCatching { prevThread.join(TRANSPORT_JOIN_TIMEOUT_MS) }
        }

        val encDrops = prevEncoder?.totalDroppedInputFrames ?: 0L
        runCatching { prevEncoder?.stop() }
        runCatching { prevRecorder?.release() }
        return encDrops
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        unregisterPlaybackWatcher()
        unregisterVolumeKeyGuard()
        cancelPendingAssistantRemute()
        cancelPendingFocusRearm()
        assistantActive.set(false)
        focusLossRetakeDeadlineMs.set(0L)
        onDrmSilenceWarning?.invoke(null)

        val encDrops = synchronized(transportLock) {
            stopTransportLocked()
        }

        val shouldPauseBeforeRestore =
            (speakerMutedNow.get() || prefs.volumeMutedByApp) &&
                (activeMediaPlayerPresent.get() || nonSilentPackets.get() > 0L)
        if (shouldPauseBeforeRestore) {
            pausePhoneMedia(holdFocus = false, reason = "kraj CarPlay sesije")
            runCatching { Thread.sleep(150L) }
        }

        synchronized(muteLock) {
            if (speakerMutedNow.get() || prefs.volumeMutedByApp || prefs.savedMediaVolumeBeforeMute > 0) {
                restorePhoneMediaSpeakerLocked(reason = "završetak CarPlay sesije")
            }
        }
        abandonPauseFocus()

        if (wasRunning) {
            logger.log(
                "AUDIO",
                "CarPlay audio zaustavljen (poslano=${packetsSent.get()} paketa, sa zvukom=${nonSilentPackets.get()}, " +
                    "sync=${syncPacketsSent.get()}, UDP odbac=${udpDrops.get()}, encOdbac=$encDrops)",
            )
        }
    }

    private fun openDataSocket(port: Int): DatagramSocket {
        val s = DatagramSocket()
        carNetwork.bindSocket(s)
        runCatching { s.sendBufferSize = UDP_SEND_BUFFER_BYTES }
        runCatching { s.trafficClass = DSCP_EF_TRAFFIC_CLASS }
        s.connect(InetSocketAddress(host, port))
        return s
    }

    private fun openSyncSocket(port: Int): DatagramSocket {
        val s = DatagramSocket()
        carNetwork.bindSocket(s)
        runCatching { s.trafficClass = DSCP_EF_TRAFFIC_CLASS }
        s.connect(InetSocketAddress(host, port))
        return s
    }

    /**
     * Android's public `AudioPlaybackCapture` API strictly accepts only `USAGE_MEDIA`, `USAGE_GAME`,
     * and `USAGE_UNKNOWN` (all other usages such as `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` throw
     * `IllegalArgumentException` at the OS level on unrooted devices).
     */
    private fun buildCaptureConfig(mediaProjection: MediaProjection): AudioPlaybackCaptureConfiguration =
        AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

    private fun isSnapshotActive(ctx: TransportSnapshot): Boolean =
        running.get() && transportRunning.get() && transportGeneration.get() == ctx.generation

    private fun captureLoop(ctx: TransportSnapshot) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val pcmBuf = ByteArray(ctx.framePcmBytes)
        var firstSignalLogged = false
        var lastHealthAtMs = SystemClock.uptimeMillis()
        var windowPackets = 0L
        var windowSignal = 0L
        var windowMaxPeak = 0
        val streamPackets = AtomicLong(0L)
        val streamSyncs = AtomicLong(0L)

        try {
            ctx.recorder.startRecording()
            while (isSnapshotActive(ctx)) {
                var filled = 0
                while (filled < ctx.framePcmBytes && isSnapshotActive(ctx)) {
                    val read = ctx.recorder.read(pcmBuf, filled, ctx.framePcmBytes - filled, AudioRecord.READ_BLOCKING)
                    if (read < 0) {
                        if (isSnapshotActive(ctx)) {
                            logger.log("AUDIO", "✗ AudioRecord.read greška (tok #${ctx.generation}): code=$read")
                        }
                        return
                    }
                    if (read == 0) continue
                    filled += read
                }
                if (!isSnapshotActive(ctx) || filled < ctx.framePcmBytes) break

                val peak = CarPlayAudioFraming.computePeakPcm16(pcmBuf, ctx.framePcmBytes)
                if (peak > windowMaxPeak) windowMaxPeak = peak
                recentPeak.set(peak)

                val hasSignal = peak > DrmSilenceDetector.DEFAULT_SIGNAL_PEAK_THRESHOLD
                if (hasSignal) {
                    nonSilentPackets.incrementAndGet()
                    windowSignal++
                    if (!firstSignalLogged) {
                        firstSignalLogged = true
                        logger.log(
                            "AUDIO",
                            "✓ Detektiran stvarni zvuk aplikacije (tok #${ctx.generation}, peak=$peak/32768) — šaljem na BMW zvučnike!",
                        )
                    }
                }

                val nowMs = SystemClock.uptimeMillis()

                if (rtpPaused.get()) {
                    continue
                }

                when (drmSilenceDetector.onCaptureSample(nowMs, activeMediaPlayerPresent.get(), peak)) {
                    DrmSilenceDetector.Event.DRM_SILENCE_DETECTED -> {
                        val warnMsg =
                            "Službena Spotify aplikacija blokira snimanje zvuka (DRM) — za zvuk u BMW-u otvori ugrađeni Spotify Web Player (ili ikonu Spotify Web u Docku)."
                        logger.log("AUDIO", "⚠ $warnMsg")
                        onDrmSilenceWarning?.invoke(warnMsg)
                    }

                    DrmSilenceDetector.Event.SIGNAL_RECOVERED -> {
                        logger.log("AUDIO", "✓ Zvuk aplikacije ponovno čujan — uklanjam DRM upozorenje")
                        onDrmSilenceWarning?.invoke(null)
                    }

                    DrmSilenceDetector.Event.NONE -> Unit
                }

                when (ctx.candidate.codec) {
                    CarPlayAudioNegotiator.Codec.AAC_LC -> {
                        ctx.encoder?.encodeFrame(pcmBuf, ctx.framePcmBytes) { aacFrame ->
                            if (isSnapshotActive(ctx)) {
                                emitRtpPayload(ctx, aacFrame, streamPackets, streamSyncs)
                                windowPackets++
                            }
                        }
                    }

                    CarPlayAudioNegotiator.Codec.PCM -> {
                        emitRtpPayload(ctx, pcmBuf, streamPackets, streamSyncs)
                        windowPackets++
                    }
                }

                if ((nowMs - lastHealthAtMs) >= HEALTH_LOG_INTERVAL_MS) {
                    val total = packetsSent.get()
                    val sigTotal = nonSilentPackets.get()
                    val encDrops = ctx.encoder?.totalDroppedInputFrames ?: 0L
                    logger.log(
                        "AUDIO",
                        "Statistika zvuka (15s, tok #${ctx.generation}): +$windowPackets paketa (sa zvukom=$windowSignal, maxPeak=$windowMaxPeak) | " +
                            "ukupno=$total, sync=${syncPacketsSent.get()}, UDP odbac=${udpDrops.get()}, encOdbac=$encDrops",
                    )
                    onStatsUpdate?.invoke(total, sigTotal, windowMaxPeak)
                    windowPackets = 0L
                    windowSignal = 0L
                    windowMaxPeak = 0
                    lastHealthAtMs = nowMs
                }
            }
        } catch (e: Exception) {
            if (isSnapshotActive(ctx)) {
                logger.log("AUDIO", "✗ Greška u audio petlji (tok #${ctx.generation}): ${e.message}")
            }
        } finally {
            runCatching { ctx.recorder.stop() }
        }
    }

    private fun emitRtpPayload(
        ctx: TransportSnapshot,
        payload: ByteArray,
        streamPackets: AtomicLong,
        streamSyncs: AtomicLong,
    ) {
        val sock = ctx.dataSock
        if (!isSnapshotActive(ctx) || sock.isClosed) return

        val isFirst: Boolean
        val seq: Int
        val ts: Long
        val nextTs: Long
        val nonce: Long
        val emitNanos: Long
        synchronized(sendLock) {
            if (!isSnapshotActive(ctx)) return
            isFirst = markerPending.getAndSet(false)
            seq = rtpSequence
            ts = rtpTimestamp
            nextTs = (ts + ctx.candidate.samplesPerFrame.toLong()) and 0xFFFF_FFFFL
            nonce = nonceCounter
            rtpSequence = (rtpSequence + 1) and 0xFFFF
            rtpTimestamp = nextTs
            nonceCounter = nonce + 1L
            emitNanos = System.nanoTime()
        }

        val wire = CarPlayAudioFraming.buildRtpAudioPacket(
            payloadType = ctx.candidate.streamType.toInt(),
            marker = isFirst,
            sequence = seq,
            rtpTimestamp = ts,
            payload = payload,
            streamKey = ctx.streamKey,
            nonceCounter = nonce,
        )

        try {
            sock.send(DatagramPacket(wire, wire.size))
            val totalCount = packetsSent.incrementAndGet()
            val streamCount = streamPackets.incrementAndGet()
            if (streamCount == 1L) {
                logger.log(
                    "AUDIO",
                    "✓ Poslan prvi audio RTP paket #1 (tok #${ctx.generation}, ${wire.size} B, payload=${payload.size} B, pt=${ctx.candidate.streamType}, M=$isFirst, port=${ctx.dataPort})",
                )
                sendPhaseLockedSync(ctx, currentTs = ts, nextTs = nextTs, anchorNanos = emitNanos, streamSyncs = streamSyncs)
                onStatsUpdate?.invoke(totalCount, nonSilentPackets.get(), recentPeak.get())
            } else if (isFirst || (streamCount % ctx.syncIntervalPackets) == 0L) {
                // Phase-locked to the exact packet emission instant -> <0.5 ms clock jitter on BMW PLL
                sendPhaseLockedSync(ctx, currentTs = ts, nextTs = nextTs, anchorNanos = emitNanos, streamSyncs = streamSyncs)
            }
        } catch (e: Exception) {
            if (!isSnapshotActive(ctx)) return
            udpDrops.incrementAndGet()
            if (streamPackets.get() == 0L && udpDrops.get() <= 3L) {
                logger.log("AUDIO", "Upozorenje pri slanju UDP audio paketa (tok #${ctx.generation}): ${e.message}")
            }
        }
    }

    private fun sendPhaseLockedSync(
        ctx: TransportSnapshot,
        currentTs: Long,
        nextTs: Long,
        anchorNanos: Long,
        streamSyncs: AtomicLong,
    ) {
        val sock = ctx.syncSock ?: return
        if (!isSnapshotActive(ctx) || sock.isClosed) return

        val seq: Int
        val isFirst: Boolean
        synchronized(sendLock) {
            if (!isSnapshotActive(ctx)) return
            isFirst = !firstSyncSent
            firstSyncSent = true
            seq = syncSequence
            syncSequence = (syncSequence + 1) and 0xFFFF
        }

        val ntp8 = TimingServer.ntp64BigEndianFromNanos(anchorNanos)
        val packet = CarPlayAudioFraming.buildAudioSyncPacket(
            sequence = seq,
            currentRtpTimestamp = currentTs,
            nextRtpTimestamp = nextTs,
            ntpBigEndian8 = ntp8,
            isFirst = isFirst,
        )
        try {
            sock.send(DatagramPacket(packet, packet.size))
            syncPacketsSent.incrementAndGet()
            val streamTotal = streamSyncs.incrementAndGet()
            if (streamTotal <= 2L) {
                logger.log(
                    "AUDIO",
                    "✓ Poslan phase-locked AudioSync #$streamTotal (tok #${ctx.generation}, PT=0xD4, first=$isFirst, rtpTs=$currentTs -> $nextTs)",
                )
            }
        } catch (e: Exception) {
            if (isSnapshotActive(ctx) && streamSyncs.get() == 0L) {
                logger.log("AUDIO", "AudioSync (tok #${ctx.generation}, controlPort=${ctx.controlPort}) napomena: ${e.message}")
            }
        }
    }

    // ---- AudioPlaybackCallback: Media Presence, Assistant Temporary Unmute & FM Resume Confirmation ----

    private fun registerPlaybackWatcher() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                if (!running.get()) return
                val list = configs.orEmpty()
                val hasMedia = list.any { cfg ->
                    val usage = cfg.audioAttributes.usage
                    usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
                }
                val prevMedia = activeMediaPlayerPresent.getAndSet(hasMedia)
                if (carOwnsAudio.get() && prevMedia != hasMedia) {
                    logger.log(
                        "AUDIO",
                        "Nadzor medija (BMW FM aktivan): aktivanMedij=$hasMedia, holdFocus=${holdingPauseFocus.get()}, " +
                            "retakeProzor=${if (focusLossRetakeDeadlineMs.get() > SystemClock.uptimeMillis()) "OTVOREN" else "zatvoren"}",
                    )
                }

                if (hasMedia && carOwnsAudio.get()) {
                    val nowMs = SystemClock.uptimeMillis()
                    lastMediaActiveSeenAtMs.set(nowMs)
                    val triggeredByFocusLoss = maybeTriggerConfirmedRetake()
                    if (!triggeredByFocusLoss) {
                        if (shouldTriggerFallbackMediaRetake(
                                carOwnsAudio = true,
                                holdingPauseFocus = holdingPauseFocus.get(),
                                prevMediaActive = prevMedia,
                                nowMediaActive = hasMedia,
                                nowMs = nowMs,
                                carTookAudioAtMs = carTookAudioAtMs.get(),
                                lastFallbackRetakeAtMs = lastFallbackRetakeAtMs.get(),
                            )
                        ) {
                            lastFallbackRetakeAtMs.set(nowMs)
                            cancelPendingFocusRearm()
                            logger.log(
                                "AUDIO",
                                "✓ Detektiran novi aktivni medij bez čuvarskog fokusa (sigurnosni povrat) — tražim povrat CarPlay zvuka od BMW-a",
                            )
                            onUserMediaPlaybackRequested?.invoke()
                        }
                    }
                }

                val hasAssistant = list.any { cfg ->
                    cfg.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANT
                }
                handleAssistantStateChanged(am, hasAssistant)
            }
        }
        playbackCallback = cb
        runCatching {
            am.registerAudioPlaybackCallback(cb, mainHandler)
        }.onFailure { e ->
            playbackCallback = null
            logger.log("AUDIO", "Napomena: AudioPlaybackCallback nije dostupan (${e.message})")
        }
    }

    private fun unregisterPlaybackWatcher() {
        val cb = playbackCallback
        playbackCallback = null
        activeMediaPlayerPresent.set(false)
        if (cb != null) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            runCatching { am?.unregisterAudioPlaybackCallback(cb) }
        }
    }

    private fun maybeTriggerConfirmedRetake(): Boolean {
        val deadline = focusLossRetakeDeadlineMs.get()
        if (deadline <= 0L) return false
        if (SystemClock.uptimeMillis() > deadline) {
            focusLossRetakeDeadlineMs.set(0L)
            return false
        }
        if (focusLossRetakeDeadlineMs.compareAndSet(deadline, 0L)) {
            cancelPendingFocusRearm()
            logger.log(
                "AUDIO",
                "✓ Potvrđen aktivni medij nakon AUDIOFOCUS_LOSS — tražim povrat CarPlay zvuka od BMW-a",
            )
            onUserMediaPlaybackRequested?.invoke()
            return true
        }
        return false
    }

    private fun scheduleFocusRearm() {
        cancelPendingFocusRearm()
        val runnable = Runnable {
            synchronized(focusLock) {
                pendingFocusRearm = null
            }
            if (!running.get() || !carOwnsAudio.get()) return@Runnable
            if (holdingPauseFocus.get() || activeMediaPlayerPresent.get()) return@Runnable
            val deadline = focusLossRetakeDeadlineMs.get()
            if (deadline > 0L && SystemClock.uptimeMillis() < deadline) return@Runnable
            focusLossRetakeDeadlineMs.set(0L)
            rearmSilentPauseFocus()
        }
        synchronized(focusLock) {
            pendingFocusRearm = runnable
        }
        mainHandler.postDelayed(runnable, FOCUS_LOSS_RETAKE_CONFIRM_WINDOW_MS + FOCUS_REARM_GRACE_MS)
    }

    private fun cancelPendingFocusRearm() {
        val r = synchronized(focusLock) {
            pendingFocusRearm.also { pendingFocusRearm = null }
        }
        if (r != null) {
            mainHandler.removeCallbacks(r)
        }
    }

    private fun handleAssistantStateChanged(am: AudioManager, active: Boolean) {
        if (active) {
            cancelPendingAssistantRemute()
            if (assistantActive.compareAndSet(false, true)) {
                synchronized(muteLock) {
                    if (speakerMutedNow.get() && !carOwnsAudio.get()) {
                        ignoreVolumeEventUntilMs.set(SystemClock.uptimeMillis() + VOLUME_EVENT_IGNORE_WINDOW_MS)
                        applyRawUnmute(am, prefs.savedMediaVolumeBeforeMute)
                        val n = assistantLogCount.incrementAndGet()
                        if (n <= 5 || n % 10 == 0) {
                            logger.log("AUDIO", "🔊 Detektiran Google Asistent/Bixby #$n → privremeno odutišan zvučnik mobitela")
                        }
                    }
                }
            }
        } else if (assistantActive.get()) {
            cancelPendingAssistantRemute()
            val remute = Runnable {
                pendingAssistantRemute = null
                if (!running.get()) return@Runnable
                if (assistantActive.compareAndSet(true, false)) {
                    synchronized(muteLock) {
                        if (speakerMutedNow.get() && !carOwnsAudio.get() && userMuteEnabled.get() && !volumeGuardDisabledForSession.get()) {
                            ignoreVolumeEventUntilMs.set(SystemClock.uptimeMillis() + VOLUME_EVENT_IGNORE_WINDOW_MS)
                            applyRawMute(am)
                        }
                    }
                }
            }
            pendingAssistantRemute = remute
            mainHandler.postDelayed(remute, ASSISTANT_REMUTE_DELAY_MS)
        }
    }

    private fun cancelPendingAssistantRemute() {
        pendingAssistantRemute?.let { mainHandler.removeCallbacks(it) }
        pendingAssistantRemute = null
    }

    // ---- Volume-Key Guard (1st press re-mutes + toast; 2nd press within 3s respects user intent) ----

    private fun registerVolumeKeyGuard() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!running.get()) return
                if (intent?.action != ACTION_VOLUME_CHANGED) return
                val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
                if (streamType != AudioManager.STREAM_MUSIC) return
                if (SystemClock.uptimeMillis() < ignoreVolumeEventUntilMs.get()) return
                if (!speakerMutedNow.get() || carOwnsAudio.get() || assistantActive.get() || volumeGuardDisabledForSession.get()) {
                    return
                }

                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
                val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (muted || vol == 0) return

                val now = SystemClock.uptimeMillis()
                val prev = lastVolumeKeyPressMs.getAndSet(now)
                if (prev > 0L && (now - prev) <= VOLUME_DOUBLE_PRESS_WINDOW_MS) {
                    volumeGuardDisabledForSession.set(true)
                    synchronized(muteLock) {
                        speakerMutedNow.set(false)
                        prefs.volumeMutedByApp = false
                        prefs.savedMediaVolumeBeforeMute = -1
                    }
                    logger.log(
                        "AUDIO",
                        "Korisnik dvaput pojačao glasnoću na mobitelu (vol=$vol) — poštujem odabir i isključujem čuvanje utišavanja za ovu sesiju",
                    )
                    showToastOnMain("Zvučnik mobitela otključan za ovu sesiju")
                } else {
                    synchronized(muteLock) {
                        if (speakerMutedNow.get() && !carOwnsAudio.get() && !volumeGuardDisabledForSession.get()) {
                            ignoreVolumeEventUntilMs.set(SystemClock.uptimeMillis() + VOLUME_EVENT_IGNORE_WINDOW_MS)
                            applyRawMute(am)
                        }
                    }
                    logger.log(
                        "AUDIO",
                        "Tipka glasnoće na mobitelu pritisnuta (1×) → ponovno utišano (koristi kotačić u BMW-u)",
                    )
                    showToastOnMain("Za glasnoću koristi kotačić u BMW-u (pritisni opet za zvuk na mobitelu)")
                }
            }
        }
        volumeReceiver = receiver
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(ACTION_VOLUME_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure { e ->
            volumeReceiver = null
            logger.log("AUDIO", "Napomena: nadzor tipki glasnoće nije dostupan (${e.message})")
        }
    }

    private fun unregisterVolumeKeyGuard() {
        val receiver = volumeReceiver
        volumeReceiver = null
        if (receiver != null) {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private fun showToastOnMain(message: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---- Media Pause & Audio Focus Helpers ----

    private fun buildGuardFocusRequest(): AudioFocusRequest {
        val selfRef = AtomicReference<AudioFocusRequest?>()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(
                { focusChange ->
                    selfRef.get()?.let { handleGuardFocusChange(it, focusChange) }
                },
                mainHandler,
            )
            .build()
        selfRef.set(req)
        return req
    }

    private fun pausePhoneMedia(holdFocus: Boolean, reason: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val res: Int
            synchronized(focusLock) {
                // Always abandon previous request BEFORE acquiring a new one so stale AUDIOFOCUS_LOSS never fires
                pauseFocusRequest?.let { old -> runCatching { am.abandonAudioFocusRequest(old) } }
                val req = buildGuardFocusRequest()
                pauseFocusRequest = req
                res = am.requestAudioFocus(req)
                holdingPauseFocus.set(holdFocus && res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            }
            dispatchPauseMediaKey(am)
            logger.log("AUDIO", "Pauziram medije na mobitelu ($reason, focus=$res, hold=$holdFocus)")
        }.onFailure { e ->
            logger.log("AUDIO", "Napomena pri pauziranju medija ($reason): ${e.message}")
        }
    }

    /**
     * Silently re-arms the guard `AUDIOFOCUS_GAIN` after a 10s confirmation window expired without
     * active media playback (e.g. stalled/DRM focus grab), WITHOUT sending `KEYCODE_MEDIA_PAUSE`.
     */
    private fun rearmSilentPauseFocus() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val res: Int
            synchronized(focusLock) {
                if (!running.get() || !carOwnsAudio.get()) return
                pauseFocusRequest?.let { old -> runCatching { am.abandonAudioFocusRequest(old) } }
                val req = buildGuardFocusRequest()
                pauseFocusRequest = req
                res = am.requestAudioFocus(req)
                holdingPauseFocus.set(res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            }
            logger.log(
                "AUDIO",
                "10s prozor nakon AUDIOFOCUS_LOSS istekao bez medija — ponovno naoružan tihi čuvarski AudioFocus (focus=$res, hold=${holdingPauseFocus.get()})",
            )
        }.onFailure { e ->
            logger.log("AUDIO", "Napomena pri ponovnom naoružavanju čuvarskog fokusa: ${e.message}")
        }
    }

    private fun abandonPauseFocus() {
        val req = synchronized(focusLock) {
            holdingPauseFocus.set(false)
            pauseFocusRequest.also { pauseFocusRequest = null }
        } ?: return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    // ---- Speaker Mute & Restore (ADJUST_MUTE with index-0 fallback + synchronous commit) ----

    private fun mutePhoneMediaSpeakerLocked(initial: Boolean) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val saved = prefs.savedMediaVolumeBeforeMute
            // Always prefer a fresh positive user volume over any stale persisted value
            val restoreTarget = when {
                current > 0 -> current
                saved > 0 -> saved
                else -> -1
            }
            if (restoreTarget > 0) {
                prefs.savedMediaVolumeBeforeMute = restoreTarget
            }
            prefs.volumeMutedByApp = true
            ignoreVolumeEventUntilMs.set(SystemClock.uptimeMillis() + VOLUME_EVENT_IGNORE_WINDOW_MS)
            val modeLabel = applyRawMute(am)
            speakerMutedNow.set(true)
            val readbackVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val readbackMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            logger.log(
                "AUDIO",
                "Zvučnik mobitela utišan (${if (initial) "start" else "aktivirano"}, način=$modeLabel, " +
                    "prethodna=${if (restoreTarget > 0) restoreTarget else "nepoznato"}, " +
                    "readback vol=$readbackVol/muted=$readbackMuted)",
            )
        } catch (e: Exception) {
            logger.log("AUDIO", "Upozorenje pri utišavanju zvučnika mobitela: ${e.message}")
        }
    }

    private fun restorePhoneMediaSpeakerLocked(reason: String) {
        speakerMutedNow.set(false)
        ignoreVolumeEventUntilMs.set(SystemClock.uptimeMillis() + VOLUME_EVENT_IGNORE_WINDOW_MS)
        restoreSavedMediaVolumeIfNeeded(
            context = context,
            prefs = prefs,
            logger = logger,
            pauseMediaFirst = false,
            reason = reason,
        )
    }

    object VolumeRestorer {
        fun restoreIfNeeded(
            context: Context,
            prefs: ProbePrefs,
            logger: DiagnosticLogger? = null,
            pauseMediaFirst: Boolean = false,
            reason: String = "sigurnosni povrat",
        ) {
            restoreSavedMediaVolumeIfNeeded(
                context = context,
                prefs = prefs,
                logger = logger,
                pauseMediaFirst = pauseMediaFirst,
                reason = reason,
            )
        }
    }
}

private fun applyRawMute(am: AudioManager): String {
    runCatching {
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
    }
    if (am.isStreamMute(AudioManager.STREAM_MUSIC) || am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
        return "ADJUST_MUTE"
    }
    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
    return "INDEX_0"
}

private fun applyRawUnmute(am: AudioManager, savedVol: Int) {
    if (am.isStreamMute(AudioManager.STREAM_MUSIC)) {
        runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
    }
    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    if (savedVol > 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
        am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVol.coerceIn(1, maxVol), 0)
    }
}

private fun dispatchPauseMediaKey(am: AudioManager) {
    val now = SystemClock.uptimeMillis()
    runCatching {
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
    }
}

private fun restoreSavedMediaVolumeIfNeeded(
    context: Context,
    prefs: ProbePrefs,
    logger: DiagnosticLogger?,
    pauseMediaFirst: Boolean,
    reason: String,
) {
    val wasMutedByApp = prefs.volumeMutedByApp
    val saved = prefs.savedMediaVolumeBeforeMute
    if (!wasMutedByApp && saved <= 0) return

    try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (pauseMediaFirst) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .build()
            runCatching { am.requestAudioFocus(req) }
            dispatchPauseMediaKey(am)
            runCatching { Thread.sleep(120L) }
            runCatching { am.abandonAudioFocusRequest(req) }
        }

        prefs.volumeMutedByApp = false
        prefs.savedMediaVolumeBeforeMute = -1

        applyRawUnmute(am, saved)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val finalVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val stillMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
        logger?.log(
            "AUDIO",
            "✓ Vraćena glasnoća zvučnika mobitela ($reason) → $finalVol/$maxVol (muted=$stillMuted)",
        )
    } catch (e: Exception) {
        logger?.log("AUDIO", "Upozorenje pri vraćanju glasnoće mobitela ($reason): ${e.message}")
    }
}
