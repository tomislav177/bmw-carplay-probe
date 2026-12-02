package io.bimmergestalt.bmwcarplay.spotifyweb

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.bimmergestalt.bmwcarplay.ProbeApp
import io.bimmergestalt.bmwcarplay.R
import io.bimmergestalt.bmwcarplay.databinding.ActivitySpotifyWebBinding
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen dark host Activity for the embedded official Spotify Web Player (`https://open.spotify.com`).
 *
 * Closing or leaving this Activity keeps Spotify Web playing smoothly in the background via
 * [SpotifyWebPlayerHost] so the user can immediately switch to Google Maps on the BMW screen.
 * Tapping "Ugasi" stops playback and destroys the `WebView` completely (0% idle battery drain).
 */
class SpotifyWebPlayerActivity : AppCompatActivity() {

    companion object {
        val isForeground = AtomicBoolean(false)
    }

    private lateinit var binding: ActivitySpotifyWebBinding
    private lateinit var app: ProbeApp
    private var observedActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySpotifyWebBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = application as ProbeApp

        if (app.prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        binding.btnSpotifyBack.setOnClickListener {
            if (!app.spotifyWebHost.goBack()) {
                finish()
            }
        }
        binding.btnSpotifyReload.setOnClickListener {
            app.spotifyWebHost.reload()
        }
        binding.btnSpotifyBackground.setOnClickListener {
            if (app.orchestrator.state.value.isRunning) {
                // Return immediately to Google Maps / previous app; if MainActivity's
                // background anchor is alive, also finish this Activity so it doesn't
                // stay stacked above MainActivity while WebView keeps playing seamlessly.
                moveTaskToBack(true)
                if (app.spotifyWebHost.hasBackgroundAnchor) {
                    finish()
                }
            } else {
                finish()
            }
        }
        binding.btnSpotifyShutdown.setOnClickListener {
            app.spotifyWebHost.shutdown("korisnik kliknuo Ugasi")
            finish()
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!app.spotifyWebHost.goBack()) {
                        finish()
                    }
                }
            },
        )

        app.spotifyWebHost.attach(binding.spotifyWebContainer, this)
        observeHostState()
    }

    override fun onResume() {
        super.onResume()
        isForeground.set(true)
        app.spotifyWebHost.setUiVisible(true)
    }

    override fun onPause() {
        isForeground.set(false)
        app.spotifyWebHost.setUiVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        isForeground.set(false)
        // Detach WebView from destroyed Activity container while keeping audio alive in background!
        app.spotifyWebHost.detach(binding.spotifyWebContainer, activityDestroyed = true)
        super.onDestroy()
    }

    private fun observeHostState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.spotifyWebHost.state.collect { st ->
                    if (st.isActive) {
                        observedActive = true
                    } else if (observedActive && !isFinishing) {
                        finish()
                        return@collect
                    }

                    val prefix = if (st.isPlaying) "▶ " else ""
                    binding.txtSpotifyBarTitle.text = if (!st.trackTitle.isNullOrBlank()) {
                        "$prefix${st.trackTitle}"
                    } else {
                        getString(R.string.spotify_web_activity_title)
                    }

                    if (st.isLoading && st.progressPercent in 1..99) {
                        binding.progressSpotifyWeb.visibility = View.VISIBLE
                        binding.progressSpotifyWeb.progress = st.progressPercent
                    } else {
                        binding.progressSpotifyWeb.visibility = View.GONE
                    }

                    if (!st.errorMessageHr.isNullOrBlank()) {
                        binding.txtSpotifyErrorBanner.visibility = View.VISIBLE
                        binding.txtSpotifyErrorBanner.text = st.errorMessageHr
                    } else {
                        binding.txtSpotifyErrorBanner.visibility = View.GONE
                    }

                    val isLoginPage = st.currentUrl?.contains("accounts.spotify.com", ignoreCase = true) == true
                    binding.txtSpotifyLoginHint.visibility =
                        if (isLoginPage && st.errorMessageHr.isNullOrBlank()) View.VISIBLE else View.GONE
                }
            }
        }
    }
}
