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
    private val dataPort: Int,
    private val controlPort: Int,
    private val candidate: CarPlayAudioNegotiator.AudioStreamCandidate,
    private val streamKey: ByteArray,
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
        private const val FOCUS_LOSS_RETAKE_CONFIRM_WINDOW_MS = 2_500L
        private const val MEDIA_PAUSE_SETTLE_MS = 180L
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    }

    private val running = AtomicBoolean(false)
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
    private val assistantLogCount = AtomicInteger(0)

    private val drmSilenceDetector = DrmSilenceDetector()

    private val syncIntervalPackets: Long =
        (candidate.sampleRate / candidate.samplesPerFrame.coerceAtLeast(1)).toLong().coerceAtLeast(10L)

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

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingAssistantRemute: Runnable? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var volumeReceiver: BroadcastReceiver? = null
    private var pauseFocusRequest: AudioFocusRequest? = null

    private val sendLock = Any()
    private val muteLock = Any()

    val isRunning: Boolean get() = running.get()
    val totalPacketsSent: Long get() = packetsSent.get()

    private val pauseFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (!running.get()) return@OnAudioFocusChangeListener
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS && carOwnsAudio.get()) {
            holdingPauseFocus.set(false)
            val deadline = SystemClock.uptimeMillis() + FOCUS_LOSS_RETAKE_CONFIRM_WINDOW_MS
            focusLossRetakeDeadlineMs.set(deadline)
            logger.log(
                "AUDIO",
                "Detektiran trajni AUDIOFOCUS_LOSS dok BMW drži zvuk (FM) — čekam potvrdu aktivnog medija za povrat CarPlay zvuka",
            )
            // If playback callback already saw an active media player, trigger immediately
            if (activeMediaPlayerPresent.get()) {
                maybeTriggerConfirmedRetake()
            }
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

    /**
     * Starts capturing internal Android playback audio and streaming to BMW.
     * Must ONLY be called AFTER RTSP `RECORD 200 OK`.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(mediaProjection: MediaProjection): Boolean {
        if (running.get()) return true

        val framePcmBytes = candidate.samplesPerFrame * candidate.channels * 2
        try {
            dataSocket = openDataSocket()

            if (controlPort > 0) {
                syncSocket = openSyncSocket()
            }

            if (candidate.codec == CarPlayAudioNegotiator.Codec.AAC_LC) {
                val enc = AacLcAudioEncoder(
                    sampleRate = candidate.sampleRate,
                    channels = candidate.channels,
                    logger = logger,
                )
                if (!enc.start()) {
                    stop()
                    return false
                }
                aacEncoder = enc
            }

            val captureConfig = buildCaptureConfig(mediaProjection)
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(candidate.sampleRate)
                .setChannelMask(
                    if (candidate.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO,
                )
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                candidate.sampleRate,
                if (candidate.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO,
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
                stop()
                return false
            }

            audioRecord = recorder
            running.set(true)
            rtpPaused.set(false)
            markerPending.set(true)
            firstSyncSent = false
            carOwnsAudio.set(false)
            assistantActive.set(false)
            volumeGuardDisabledForSession.set(false)
            focusLossRetakeDeadlineMs.set(0L)
            lastVolumeKeyPressMs.set(0L)
            assistantLogCount.set(0)
            drmSilenceDetector.reset()

            registerPlaybackWatcher()
            registerVolumeKeyGuard()

            synchronized(muteLock) {
                if (userMuteEnabled.get()) {
                    mutePhoneMediaSpeakerLocked(initial = true)
                } else {
                    logger.log("AUDIO", "Zvučnik mobitela nije utišan (korisnička postavka)")
                }
            }

            logger.log(
                "AUDIO",
                "✓ CarPlay audio pokrenut: ${candidate.summary} → ${host.hostAddress}:$dataPort" +
                    (if (controlPort > 0) " (phase-locked sync svaka $syncIntervalPackets pak., controlPort=$controlPort)" else " (bez controlPort)") +
                    " | AudioPlaybackCapture=[MEDIA, GAME, UNKNOWN]",
            )

            Thread({ captureLoop(recorder, framePcmBytes) }, "carplay-audio-capture").apply {
                isDaemon = true
                start()
            }
            return true
        } catch (e: SecurityException) {
            logger.log("AUDIO", "✗ Nedostaje dozvola RECORD_AUDIO za hvatanje zvuka aplikacija: ${e.message}")
            stop()
            return false
        } catch (e: Exception) {
            logger.log("AUDIO", "✗ Pokretanje CarPlay zvuka nije uspjelo: ${e.message}")
            stop()
            return false
        }
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        unregisterPlaybackWatcher()
        unregisterVolumeKeyGuard()
        cancelPendingAssistantRemute()
        assistantActive.set(false)
        focusLossRetakeDeadlineMs.set(0L)
        onDrmSilenceWarning?.invoke(null)

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        val encDrops = aacEncoder?.totalDroppedInputFrames ?: 0L
        runCatching { aacEncoder?.stop() }
        aacEncoder = null

        runCatching { dataSocket?.close() }
        dataSocket = null

        runCatching { syncSocket?.close() }
        syncSocket = null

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

    private fun openDataSocket(): DatagramSocket {
        val s = DatagramSocket()
        carNetwork.bindSocket(s)
        runCatching { s.sendBufferSize = UDP_SEND_BUFFER_BYTES }
        runCatching { s.trafficClass = DSCP_EF_TRAFFIC_CLASS }
        s.connect(InetSocketAddress(host, dataPort))
        return s
    }

    private fun openSyncSocket(): DatagramSocket {
        val s = DatagramSocket()
        carNetwork.bindSocket(s)
        runCatching { s.trafficClass = DSCP_EF_TRAFFIC_CLASS }
        s.connect(InetSocketAddress(host, controlPort))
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

    private fun captureLoop(recorder: AudioRecord, framePcmBytes: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val pcmBuf = ByteArray(framePcmBytes)
        var firstSignalLogged = false
        var lastHealthAtMs = SystemClock.uptimeMillis()
        var windowPackets = 0L
        var windowSignal = 0L
        var windowMaxPeak = 0

        try {
            recorder.startRecording()
            while (running.get()) {
                var filled = 0
                while (filled < framePcmBytes && running.get()) {
                    val read = recorder.read(pcmBuf, filled, framePcmBytes - filled, AudioRecord.READ_BLOCKING)
                    if (read < 0) {
                        if (running.get()) {
                            logger.log("AUDIO", "✗ AudioRecord.read greška: code=$read")
                        }
                        return
                    }
                    if (read == 0) continue
                    filled += read
                }
                if (!running.get() || filled < framePcmBytes) break

                val peak = CarPlayAudioFraming.computePeakPcm16(pcmBuf, framePcmBytes)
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
                            "✓ Detektiran stvarni zvuk aplikacije (peak=$peak/32768) — šaljem na BMW zvučnike!",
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
                            "Aktivna aplikacija blokira snimanje zvuka (DRM, npr. Spotify) — Android bez root-a ne dopušta slanje tog zvuka u BMW."
                        logger.log("AUDIO", "⚠ $warnMsg")
                        onDrmSilenceWarning?.invoke(warnMsg)
                    }

                    DrmSilenceDetector.Event.SIGNAL_RECOVERED -> {
                        logger.log("AUDIO", "✓ Zvuk aplikacije ponovno čujan — uklanjam DRM upozorenje")
                        onDrmSilenceWarning?.invoke(null)
                    }

                    DrmSilenceDetector.Event.NONE -> Unit
                }

                when (candidate.codec) {
                    CarPlayAudioNegotiator.Codec.AAC_LC -> {
                        aacEncoder?.encodeFrame(pcmBuf, framePcmBytes) { aacFrame ->
                            emitRtpPayload(aacFrame)
                            windowPackets++
                        }
                    }

                    CarPlayAudioNegotiator.Codec.PCM -> {
                        emitRtpPayload(pcmBuf)
                        windowPackets++
                    }
                }

                if ((nowMs - lastHealthAtMs) >= HEALTH_LOG_INTERVAL_MS) {
                    val total = packetsSent.get()
                    val sigTotal = nonSilentPackets.get()
                    val encDrops = aacEncoder?.totalDroppedInputFrames ?: 0L
                    logger.log(
                        "AUDIO",
                        "Statistika zvuka (15s): +$windowPackets paketa (sa zvukom=$windowSignal, maxPeak=$windowMaxPeak) | " +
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
            if (running.get()) {
                logger.log("AUDIO", "✗ Greška u audio petlji: ${e.message}")
            }
        } finally {
            runCatching { recorder.stop() }
        }
    }

    private fun emitRtpPayload(payload: ByteArray) {
        val sock = dataSocket ?: return
        if (!running.get() || sock.isClosed) return

        val isFirst: Boolean
        val seq: Int
        val ts: Long
        val nextTs: Long
        val nonce: Long
        val emitNanos: Long
        synchronized(sendLock) {
            isFirst = markerPending.getAndSet(false)
            seq = rtpSequence
            ts = rtpTimestamp
            nextTs = (ts + candidate.samplesPerFrame.toLong()) and 0xFFFF_FFFFL
            nonce = nonceCounter
            rtpSequence = (rtpSequence + 1) and 0xFFFF
            rtpTimestamp = nextTs
            nonceCounter = nonce + 1L
            emitNanos = System.nanoTime()
        }

        val wire = CarPlayAudioFraming.buildRtpAudioPacket(
            payloadType = candidate.streamType.toInt(),
            marker = isFirst,
            sequence = seq,
            rtpTimestamp = ts,
            payload = payload,
            streamKey = streamKey,
            nonceCounter = nonce,
        )

        try {
            sock.send(DatagramPacket(wire, wire.size))
            val count = packetsSent.incrementAndGet()
            if (count == 1L) {
                logger.log(
                    "AUDIO",
                    "✓ Poslan prvi audio RTP paket #1 (${wire.size} B, payload=${payload.size} B, pt=${candidate.streamType}, M=$isFirst)",
                )
                sendPhaseLockedSync(currentTs = ts, nextTs = nextTs, anchorNanos = emitNanos)
                onStatsUpdate?.invoke(1L, nonSilentPackets.get(), recentPeak.get())
            } else if (isFirst || (count % syncIntervalPackets) == 0L) {
                // Phase-locked to the exact packet emission instant -> <0.5 ms clock jitter on BMW PLL
                sendPhaseLockedSync(currentTs = ts, nextTs = nextTs, anchorNanos = emitNanos)
            }
        } catch (e: Exception) {
            udpDrops.incrementAndGet()
            if (packetsSent.get() == 0L && udpDrops.get() <= 3L) {
                logger.log("AUDIO", "Upozorenje pri slanju UDP audio paketa: ${e.message}")
            }
        }
    }

    private fun sendPhaseLockedSync(currentTs: Long, nextTs: Long, anchorNanos: Long) {
        val sock = syncSocket ?: return
        if (!running.get() || sock.isClosed) return

        val seq: Int
        val isFirst: Boolean
        synchronized(sendLock) {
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
            val total = syncPacketsSent.incrementAndGet()
            if (total <= 2L) {
                logger.log("AUDIO", "✓ Poslan phase-locked AudioSync #$total (PT=0xD4, first=$isFirst, rtpTs=$currentTs -> $nextTs)")
            }
        } catch (e: Exception) {
            if (syncPacketsSent.get() == 0L) {
                logger.log("AUDIO", "AudioSync (controlPort=$controlPort) napomena: ${e.message}")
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
                activeMediaPlayerPresent.set(hasMedia)

                if (hasMedia && carOwnsAudio.get()) {
                    maybeTriggerConfirmedRetake()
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

    private fun maybeTriggerConfirmedRetake() {
        val deadline = focusLossRetakeDeadlineMs.get()
        if (deadline <= 0L) return
        if (SystemClock.uptimeMillis() > deadline) {
            focusLossRetakeDeadlineMs.set(0L)
            return
        }
        if (focusLossRetakeDeadlineMs.compareAndSet(deadline, 0L)) {
            logger.log(
                "AUDIO",
                "✓ Potvrđen aktivni medij nakon AUDIOFOCUS_LOSS — tražim povrat CarPlay zvuka od BMW-a",
            )
            onUserMediaPlaybackRequested?.invoke()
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

    private fun pausePhoneMedia(holdFocus: Boolean, reason: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(pauseFocusListener, mainHandler)
                .build()
            val res = am.requestAudioFocus(req)
            if (holdFocus) {
                pauseFocusRequest?.let { old -> runCatching { am.abandonAudioFocusRequest(old) } }
                pauseFocusRequest = req
                holdingPauseFocus.set(res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            } else {
                // Brief gain + dispatch pause, then immediately abandon after caller settles
                pauseFocusRequest?.let { old -> runCatching { am.abandonAudioFocusRequest(old) } }
                pauseFocusRequest = req
                holdingPauseFocus.set(false)
            }
            dispatchPauseMediaKey(am)
            logger.log("AUDIO", "Pauziram medije na mobitelu ($reason, focus=$res, hold=$holdFocus)")
        }.onFailure { e ->
            logger.log("AUDIO", "Napomena pri pauziranju medija ($reason): ${e.message}")
        }
    }

    private fun abandonPauseFocus() {
        val req = pauseFocusRequest ?: return
        pauseFocusRequest = null
        holdingPauseFocus.set(false)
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
