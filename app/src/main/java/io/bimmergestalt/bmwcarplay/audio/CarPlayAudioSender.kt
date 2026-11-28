package io.bimmergestalt.bmwcarplay.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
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
 * Captures internal media audio (TuneIn, Spotify, YouTube Music, podcasts, games, etc.) using
 * Android's `AudioPlaybackCapture` API (`USAGE_MEDIA`, `USAGE_GAME`, `USAGE_UNKNOWN`) on the active
 * [MediaProjection] token, encodes to raw AAC-LC (`type=102`, 1024 samples/frame — verified for
 * BMW `HU_ENTRYNAV2`) or streams raw PCM16-LE (`type=100`, 352 samples/frame), and sends
 * phase-locked 20-byte `PT=0xD4` [CarPlayAudioFraming] sync packets anchored to the exact packet
 * emission `System.nanoTime()` matching [TimingServer] (eliminating ±21 ms async sync jitter).
 *
 * Smart Navigation Voice Auto-Unmute:
 * Android's public `AudioPlaybackCapture` API blocks `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`
 * (used by Google Maps turn-by-turn voice) at the OS level on unrooted phones. When the user
 * enables `mutePhoneSpeaker`, this sender monitors active playback via
 * [AudioManager.AudioPlaybackCallback]: the instant Google Maps starts speaking navigation
 * guidance, it temporarily restores the phone speaker so the driver hears directions clearly
 * (while music auto-ducks), and re-mutes the phone speaker 700 ms after the prompt ends.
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
    private val mutePhoneSpeaker: Boolean,
    private val logger: DiagnosticLogger,
    private val onStatsUpdate: ((packetsSent: Long, nonSilentPackets: Long, peak: Int) -> Unit)? = null,
) {
    companion object {
        private const val UDP_SEND_BUFFER_BYTES = 256 * 1024
        private const val DSCP_EF_TRAFFIC_CLASS = 0xB8 // WMM Voice priority over video bursts
        private const val HEALTH_LOG_INTERVAL_MS = 15_000L
        private const val NAV_REMUTE_DELAY_MS = 700L
    }

    private val running = AtomicBoolean(false)
    private val audioOwned = AtomicBoolean(true)
    private val markerPending = AtomicBoolean(true)

    private val packetsSent = AtomicLong(0L)
    private val nonSilentPackets = AtomicLong(0L)
    private val udpDrops = AtomicLong(0L)
    private val syncPacketsSent = AtomicLong(0L)
    private val recentPeak = AtomicInteger(0)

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

    @Volatile
    private var didMuteSpeaker = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val navGuidanceActive = AtomicBoolean(false)
    private val navPromptLogCount = AtomicInteger(0)
    private var pendingNavRemute: Runnable? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null

    private val sendLock = Any()

    val isRunning: Boolean get() = running.get()
    val totalPacketsSent: Long get() = packetsSent.get()

    /**
     * Updates BMW `mainAudio` ownership state from `changeModes` events.
     * When BMW borrows/takes audio (e.g. radio/parking sensors), RTP emission pauses cleanly;
     * when ownership returns, the next RTP packet sets the Marker bit to re-anchor BMW's buffer.
     */
    fun setAudioOwned(owned: Boolean) {
        val prev = audioOwned.getAndSet(owned)
        if (prev != owned) {
            if (owned) {
                markerPending.set(true)
                logger.log("AUDIO", "Vlasništvo zvuka vraćeno na CarPlay → nastavljam slanje RTP zvuka")
            } else {
                logger.log("AUDIO", "BMW privremeno preuzeo zvuk → pauziram slanje RTP paketa")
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
            markerPending.set(true)
            firstSyncSent = false
            navGuidanceActive.set(false)
            navPromptLogCount.set(0)

            if (mutePhoneSpeaker) {
                mutePhoneMediaSpeaker()
                registerNavigationVoiceWatcher()
            } else {
                logger.log("AUDIO", "Zvučnik mobitela nije utišan (korisnička postavka)")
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
        unregisterNavigationVoiceWatcher()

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

        if (didMuteSpeaker) {
            restorePhoneMediaSpeaker()
        }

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

                val hasSignal = peak > 8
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

                if (!audioOwned.get()) {
                    continue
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

                val nowMs = SystemClock.uptimeMillis()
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

    /**
     * Watches Android's active playback streams for `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` (Google
     * Maps turn-by-turn voice) while the phone speaker is muted for CarPlay media playback.
     * Temporarily unmutes the phone speaker only while a navigation voice prompt is speaking, then
     * smoothly re-mutes 700 ms after the prompt finishes.
     */
    private fun registerNavigationVoiceWatcher() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                if (!running.get() || !didMuteSpeaker) return
                val hasNavGuidance = configs?.any { cfg ->
                    cfg.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                } == true
                handleNavGuidanceStateChanged(am, hasNavGuidance)
            }
        }
        playbackCallback = cb
        runCatching {
            am.registerAudioPlaybackCallback(cb, mainHandler)
            logger.log(
                "AUDIO",
                "✓ Pametni nadzor glasovne navigacije aktivan (Google Karte privremeno uključuju zvučnik mobitela dok traje uputa)",
            )
        }.onFailure { e ->
            playbackCallback = null
            logger.log("AUDIO", "Napomena: AudioPlaybackCallback nije dostupan (${e.message})")
        }
    }

    private fun unregisterNavigationVoiceWatcher() {
        pendingNavRemute?.let { mainHandler.removeCallbacks(it) }
        pendingNavRemute = null
        navGuidanceActive.set(false)
        val cb = playbackCallback
        playbackCallback = null
        if (cb != null) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            runCatching { am?.unregisterAudioPlaybackCallback(cb) }
        }
    }

    private fun handleNavGuidanceStateChanged(am: AudioManager, active: Boolean) {
        if (active) {
            pendingNavRemute?.let { mainHandler.removeCallbacks(it) }
            pendingNavRemute = null
            if (navGuidanceActive.compareAndSet(false, true)) {
                runCatching {
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val saved = prefs.savedMediaVolumeBeforeMute
                    val floorVol = ((maxVol * 7) / 10).coerceAtLeast(1)
                    val targetVol = maxOf(saved, floorVol).coerceIn(1, maxVol)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                    val n = navPromptLogCount.incrementAndGet()
                    if (n <= 5 || n % 10 == 0) {
                        logger.log(
                            "AUDIO",
                            "🔊 Glasovna navigacija #$n (Google Karte) → privremeno uključen zvučnik mobitela ($targetVol/$maxVol)",
                        )
                    }
                }
            }
        } else if (navGuidanceActive.get()) {
            pendingNavRemute?.let { mainHandler.removeCallbacks(it) }
            val remute = Runnable {
                pendingNavRemute = null
                if (!running.get() || !didMuteSpeaker) return@Runnable
                if (navGuidanceActive.compareAndSet(true, false)) {
                    runCatching {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                    }
                }
            }
            pendingNavRemute = remute
            mainHandler.postDelayed(remute, NAV_REMUTE_DELAY_MS)
        }
    }

    private fun mutePhoneMediaSpeaker() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val saved = prefs.savedMediaVolumeBeforeMute
            val restoreTarget = when {
                saved > 0 -> saved
                current > 0 -> current
                else -> -1
            }
            if (restoreTarget > 0) {
                prefs.savedMediaVolumeBeforeMute = restoreTarget
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            didMuteSpeaker = true
            val readback = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            logger.log(
                "AUDIO",
                "Zvučnik mobitela utišan (prethodna glasnoća=${if (restoreTarget > 0) restoreTarget else "nepoznato"}, " +
                    "trenutno=$readback — automatski se vraća po završetku i tijekom glasovnih uputa navigacije)",
            )
        } catch (e: Exception) {
            logger.log("AUDIO", "Upozorenje pri utišavanju zvučnika mobitela: ${e.message}")
        }
    }

    private fun restorePhoneMediaSpeaker() {
        didMuteSpeaker = false
        restoreSavedMediaVolumeIfNeeded(context, prefs, logger)
    }

    object VolumeRestorer {
        fun restoreIfNeeded(context: Context, prefs: ProbePrefs, logger: DiagnosticLogger? = null) {
            restoreSavedMediaVolumeIfNeeded(context, prefs, logger)
        }
    }
}

private fun restoreSavedMediaVolumeIfNeeded(
    context: Context,
    prefs: ProbePrefs,
    logger: DiagnosticLogger?,
) {
    val saved = prefs.savedMediaVolumeBeforeMute
    if (saved <= 0) return
    prefs.savedMediaVolumeBeforeMute = -1
    try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = saved.coerceIn(1, maxVol)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        logger?.log("AUDIO", "✓ Vraćena glasnoća zvučnika mobitela na $target/$maxVol")
    } catch (e: Exception) {
        logger?.log("AUDIO", "Upozorenje pri vraćanju glasnoće mobitela: ${e.message}")
    }
}
