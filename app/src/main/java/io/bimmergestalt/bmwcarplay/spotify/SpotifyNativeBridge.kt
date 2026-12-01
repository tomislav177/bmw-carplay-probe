package io.bimmergestalt.bmwcarplay.spotify

/**
 * JNI bridge to the embedded Rust `librespot` Spotify Connect receiver (`libbmw_spotify_connect.so`).
 *
 * Safely handles environments where the native library is absent (e.g. JVM unit tests) via [isLoaded].
 */
object SpotifyNativeBridge {

    interface Callback {
        fun onConnectionStateChanged(state: String, username: String, detail: String)
        fun onPlaybackStateChanged(playing: Boolean, title: String, artist: String, album: String)
        fun onZeroconfStateChanged(active: Boolean, port: Int, deviceName: String)
        fun onDeviceAuthPrompt(verificationUrl: String, userCode: String)
        fun onDeviceAuthResult(success: Boolean, message: String)
        fun onNativeLog(level: String, message: String)
    }

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("bmw_spotify_connect")
            isLoaded = true
        } catch (t: Throwable) {
            isLoaded = false
            loadError = t.message ?: t::class.java.simpleName
        }
    }

    @JvmStatic
    external fun nativeStart(
        deviceName: String,
        deviceId: String,
        cacheDir: String,
        bitrateKbps: Int,
        enableZeroconf: Boolean,
        zeroconfIpsCsv: String,
        callback: Callback,
    ): Boolean

    @JvmStatic
    external fun nativeStop()

    @JvmStatic
    external fun nativeStartDevicePairLogin(): Boolean

    @JvmStatic
    external fun nativeCancelDevicePairLogin()

    @JvmStatic
    external fun nativeSendCommand(command: String): Boolean

    @JvmStatic
    external fun nativeSetConsumerActive(active: Boolean)

    @JvmStatic
    external fun nativeClearPcmBuffer()

    @JvmStatic
    external fun nativeBufferedBytes(): Int

    @JvmStatic
    external fun nativeReadPcm(dest: ByteArray, offset: Int, length: Int): Int

    @JvmStatic
    external fun nativeClearCredentials(cacheDir: String): Boolean

    @JvmStatic
    external fun nativeHasStoredCredentials(cacheDir: String): Boolean
}
