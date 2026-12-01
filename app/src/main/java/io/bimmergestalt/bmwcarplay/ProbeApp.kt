package io.bimmergestalt.bmwcarplay

import android.app.Application
import android.util.Log
import io.bimmergestalt.bmwcarplay.audio.CarPlayAudioSender
import io.bimmergestalt.bmwcarplay.config.ProbePrefs
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import io.bimmergestalt.bmwcarplay.session.ProbeOrchestrator
import io.bimmergestalt.bmwcarplay.spotify.SpotifyConnectManager

/**
 * Lightweight Application class holding process-scoped diagnostic and CarPlay Mirror components.
 * Starts zero background services or workers when idle.
 */
class ProbeApp : Application() {
    lateinit var prefs: ProbePrefs
        private set

    lateinit var logger: DiagnosticLogger
        private set

    lateinit var spotifyManager: SpotifyConnectManager
        private set

    lateinit var orchestrator: ProbeOrchestrator
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = ProbePrefs(this)
        prefs.ensureDefaultDockAppsInitialized(this)
        logger = DiagnosticLogger(this).apply {
            fullHexEnabled = prefs.fullHexEnabled
        }
        spotifyManager = SpotifyConnectManager(this, prefs, logger)
        orchestrator = ProbeOrchestrator(this, prefs, logger, spotifyManager)

        // Capture any unexpected fatal crash directly into the active session log on disk
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                CarPlayAudioSender.VolumeRestorer.restoreIfNeeded(
                    context = this,
                    prefs = prefs,
                    logger = logger,
                    pauseMediaFirst = true,
                    reason = "rušenje aplikacije (${throwable::class.java.simpleName})",
                )
            }
            runCatching {
                logger.log(
                    "CRASH",
                    "FATALNA IZNIMKA u dretvi '${thread.name}': ${throwable::class.java.simpleName}: ${throwable.message}\n" +
                        Log.getStackTraceString(throwable),
                )
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }
}
