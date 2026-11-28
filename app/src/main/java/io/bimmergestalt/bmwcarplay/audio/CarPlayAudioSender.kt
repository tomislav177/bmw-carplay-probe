package io.bimmergestalt.bmwcarplay.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.net.Network
import android.os.Process
import android.os.SystemClock
import io.bimmergestalt.bmwcarplay.airplay.rtsp.TimingServer
import io.bimmergestalt.bmwcarplay.config.ProbePrefs
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * CarPlay Realtime Audio sender (`Phone → BMW`) over `carNetwork` UDP RTP + ChaCha20-Poly1305.
 *
 * Captures internal app audio (Google Maps, Waze, Spotify, TuneIn, YouTube Music, etc.) using
 * Android's `AudioPlaybackCapture` API on the active [MediaProjection] token, encodes to raw
 * AAC-LC (`type=102`, 1024 samples/frame — verified for BMW `HU_ENTRYNAV2`) or streams raw PCM16-LE
 * (`type=100`, 352 samples/frame), and sends periodic 20-byte `PT=0xD4` [CarPlayAudioFraming] sync
 * packets to BMW's `controlPort` anchored to the same `System.nanoTime()` clock as [TimingServer].
 *
 * Strictly binds all UDP sockets to `carNetwork` so 5G cellular data stays alive on Galaxy S25.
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
        private const val DSCP_EF_TRAFFIC_CLASS = 0xB8 // WMM voice priority over video bursts
        private const val SYNC_INTERVAL_MS = 1_000L
        private const val HEALTH_LOG_INTERVAL_MS = 15_000L
    }

    private val running = AtomicBoolean(false)
    private val audioOwned = AtomicBoolean(true)
    private val markerPending = AtomicBoolean(true)

    private val packetsSent = AtomicLong(0L)
    private val nonSilentPackets = AtomicLong(0L)
    private val udpDrops = AtomicLong(0L)
    private val syncPacketsSent = AtomicLong(0L)
    private val recentPeak = AtomicInteger(0)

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
    private var dataChannel: DatagramChannel? = null

    @Volatile
    private var syncSocket: DatagramSocket? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var aacEncoder: AacLcAudioEncoder? = null

    @Volatile
    private var didMuteSpeaker = false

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
            val channel = openDataChannel()
            dataChannel = channel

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
            val bufferBytes = maxOf(minBuf, framePcmBytes * 8)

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

            if (mutePhoneSpeaker) {
                mutePhoneMediaSpeaker()
            } else {
                logger.log("AUDIO", "Zvučnik mobitela nije utišan (korisnička postavka)")
            }

            logger.log(
                "AUDIO",
                "✓ CarPlay audio pokrenut: ${candidate.summary} → ${host.hostAddress}:$dataPort" +
                    if (controlPort > 0) " (sync controlPort=$controlPort)" else " (bez controlPort)",
            )

            Thread({ captureLoop(recorder, framePcmBytes) }, "carplay-audio-capture").apply {
                isDaemon = true
                start()
            }
            if (controlPort > 0 && syncSocket != null) {
                Thread({ syncLoop() }, "carplay-audio-sync").apply {
                    isDaemon = true
                    start()
                }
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
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { aacEncoder?.stop() }
        aacEncoder = null

        runCatching { dataChannel?.close() }
        dataChannel = null

        runCatching { syncSocket?.close() }
        syncSocket = null

        if (didMuteSpeaker) {
            restorePhoneMediaSpeaker()
        }

        if (wasRunning) {
            logger.log(
                "AUDIO",
                "CarPlay audio zaustavljen (poslano=${packetsSent.get()} paketa, sa zvukom=${nonSilentPackets.get()}, " +
                    "sync=${syncPacketsSent.get()}, UDP odbac=${udpDrops.get()})",
            )
        }
    }

    private fun openDataChannel(): DatagramChannel {
        val channel = DatagramChannel.open()
        val rawSocket = channel.socket()
        carNetwork.bindSocket(rawSocket)
        runCatching { rawSocket.sendBufferSize = UDP_SEND_BUFFER_BYTES }
        runCatching { rawSocket.trafficClass = DSCP_EF_TRAFFIC_CLASS }
        channel.configureBlocking(false)
        channel.connect(InetSocketAddress(host, dataPort))
        return channel
    }

    private fun openSyncSocket(): DatagramSocket {
        val s = DatagramSocket()
        carNetwork.bindSocket(s)
        runCatching { s.trafficClass = DSCP_EF_TRAFFIC_CLASS }
        s.connect(InetSocketAddress(host, controlPort))
        return s
    }

    private fun buildCaptureConfig(mediaProjection: MediaProjection): AudioPlaybackCaptureConfiguration {
        val builder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
        val usages = listOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN,
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
        )
        for (usage in usages) {
            runCatching { builder.addMatchingUsage(usage) }
        }
        return builder.build()
    }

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
                    logger.log(
                        "AUDIO",
                        "Statistika zvuka (15s): +$windowPackets paketa (sa zvukom=$windowSignal, maxPeak=$windowMaxPeak) | " +
                            "ukupno=$total, sync=${syncPacketsSent.get()}, UDP odbac=${udpDrops.get()}",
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
        val ch = dataChannel ?: return
        if (!running.get()) return

        val isFirst: Boolean
        val seq: Int
        val ts: Long
        val nonce: Long
        synchronized(sendLock) {
            isFirst = markerPending.getAndSet(false)
            seq = rtpSequence
            ts = rtpTimestamp
            nonce = nonceCounter
            rtpSequence = (rtpSequence + 1) and 0xFFFF
            rtpTimestamp = (rtpTimestamp + candidate.samplesPerFrame.toLong()) and 0xFFFF_FFFFL
            nonceCounter = nonce + 1L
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
            val written = ch.write(ByteBuffer.wrap(wire))
            if (written <= 0) {
                udpDrops.incrementAndGet()
                return
            }
            val count = packetsSent.incrementAndGet()
            if (count == 1L) {
                logger.log(
                    "AUDIO",
                    "✓ Poslan prvi audio RTP paket #1 (${wire.size} B, payload=${payload.size} B, pt=${candidate.streamType}, M=$isFirst)",
                )
                // Anchor BMW's audio playback clock immediately upon the very first packet
                sendSyncNow()
                onStatsUpdate?.invoke(1L, nonSilentPackets.get(), recentPeak.get())
            }
        } catch (e: Exception) {
            udpDrops.incrementAndGet()
            if (packetsSent.get() == 0L && udpDrops.get() <= 3L) {
                logger.log("AUDIO", "Upozorenje pri slanju UDP audio paketa: ${e.message}")
            }
        }
    }

    private fun syncLoop() {
        while (running.get()) {
            try {
                Thread.sleep(SYNC_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break
            if (audioOwned.get() && packetsSent.get() > 0L) {
                sendSyncNow()
            }
        }
    }

    private fun sendSyncNow() {
        val sock = syncSocket ?: return
        if (!running.get() || sock.isClosed) return

        val seq: Int
        val currentTs: Long
        val nextTs: Long
        val isFirst: Boolean
        synchronized(sendLock) {
            isFirst = !firstSyncSent
            firstSyncSent = true
            seq = syncSequence
            syncSequence = (syncSequence + 1) and 0xFFFF
            nextTs = rtpTimestamp
            currentTs = (nextTs - candidate.samplesPerFrame.toLong()) and 0xFFFF_FFFFL
        }

        val ntp8 = TimingServer.ntp64BigEndianFromNanos(System.nanoTime())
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
                logger.log("AUDIO", "✓ Poslan AudioSync #$total (PT=0xD4, first=$isFirst, rtpTs=$currentTs -> $nextTs)")
            }
        } catch (e: Exception) {
            if (syncPacketsSent.get() == 0L) {
                logger.log("AUDIO", "AudioSync (controlPort=$controlPort) napomena: ${e.message}")
            }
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
                    "trenutno=$readback — automatski se vraća po završetku)",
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
