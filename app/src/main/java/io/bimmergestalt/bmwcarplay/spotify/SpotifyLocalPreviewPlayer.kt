package io.bimmergestalt.bmwcarplay.spotify

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import io.bimmergestalt.bmwcarplay.audio.CarPlayAudioFraming
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional local phone-speaker preview sink (`44.1 kHz stereo AudioTrack`) used ONLY when the user
 * tests Spotify Connect at home without BMW connected. Automatically stopped before any CarPlay
 * session starts so audio goes exclusively to the BMW CarPlay RTP pipeline in the car.
 */
class SpotifyLocalPreviewPlayer(
    private val logger: DiagnosticLogger,
    private val pullPcm44k: (ByteArray, Int) -> Int,
    private val onStatsUpdate: (packets: Long, peak: Int) -> Unit,
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var worker: Thread? = null
    @Volatile
    private var track: AudioTrack? = null

    val isRunning: Boolean get() = running.get()

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        val sampleRate = SpotifyPcmResampler.SPOTIFY_NATIVE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(8_192)

        val audioTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            logger.log("SPOTIFY", "✗ Kućni test zvuka (AudioTrack) nije se mogao pokrenuti: ${e.message}")
            return false
        }

        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { audioTrack.release() }
            logger.log("SPOTIFY", "✗ AudioTrack inicijalizacija nije uspjela")
            return false
        }

        track = audioTrack
        running.set(true)
        val t = Thread({ playbackLoop(audioTrack) }, "spotify-local-preview").apply {
            isDaemon = true
            start()
        }
        worker = t
        logger.log("SPOTIFY", "✓ Kućni testni zvuk pokrenut (44.1 kHz stereo na zvučnik mobitela) — u Spotifyju odaberi svoj uređaj!")
        return true
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        val prevTrack = track
        track = null
        val prevWorker = worker
        worker = null
        runCatching { prevTrack?.pause() }
        runCatching { prevTrack?.flush() }
        runCatching { prevTrack?.stop() }
        if (prevWorker != null && prevWorker !== Thread.currentThread()) {
            prevWorker.interrupt()
            runCatching { prevWorker.join(400L) }
        }
        runCatching { prevTrack?.release() }
        logger.log("SPOTIFY", "Kućni testni zvuk zaustavljen")
    }

    private fun playbackLoop(audioTrack: AudioTrack) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        // ~23.2 ms @ 44.1 kHz stereo = 1024 frames = 4096 B
        val buf = ByteArray(4_096)
        var packets = 0L
        var lastStatsMs = 0L

        try {
            audioTrack.play()
            while (running.get()) {
                val n = pullPcm44k(buf, buf.size)
                if (n > 0) {
                    val peak = CarPlayAudioFraming.computePeakPcm16(buf, n)
                    audioTrack.write(buf, 0, n, AudioTrack.WRITE_BLOCKING)
                    packets++
                    val now = android.os.SystemClock.uptimeMillis()
                    if (packets == 1L || (now - lastStatsMs) >= 1_000L) {
                        lastStatsMs = now
                        onStatsUpdate(packets, peak)
                    }
                } else {
                    try {
                        Thread.sleep(15L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                logger.log("SPOTIFY", "Kućni test zvuka prekinut: ${e.message}")
            }
        } finally {
            runCatching { audioTrack.stop() }
        }
    }
}
