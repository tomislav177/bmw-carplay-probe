package io.bimmergestalt.bmwcarplay.spotify

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import java.util.concurrent.Executors

/**
 * Registers `_spotify-connect._tcp` via Android's native [NsdManager] (`VERSION=1.0`, `CPath=/`)
 * and holds a [WifiManager.MulticastLock] ONLY while the Spotify Connect receiver is running.
 *
 * Complements `librespot-discovery`'s HTTP server so official Spotify apps on the same Wi-Fi
 * network discover the receiver reliably on Android 12–17 (Samsung One UI).
 */
class SpotifyNsdAdvertiser(
    private val context: Context,
    private val logger: DiagnosticLogger,
) {
    companion object {
        const val SERVICE_TYPE = "_spotify-connect._tcp"
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "spotify-nsd-advertiser").apply { isDaemon = true }
    }

    private var regListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Synchronized
    fun start(deviceName: String, port: Int) {
        stop()
        if (port <= 0) return

        acquireMulticastLock()

        val mgr = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = deviceName
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("VERSION", "1.0")
            setAttribute("CPath", "/")
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                logger.log(
                    "SPOTIFY",
                    "✓ Android NSD oglasio ${serviceInfo.serviceName}.$SERVICE_TYPE (port=$port)",
                )
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                logger.log("SPOTIFY", "Napomena: Android NSD registracija nije uspjela (code=$errorCode) — Cloud Spotify Connect i dalje radi")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                logger.log("SPOTIFY", "Android NSD odjavljen ($SERVICE_TYPE)")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        regListener = listener

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, executor, listener)
            } else {
                @Suppress("DEPRECATION")
                mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }.onFailure { e ->
            regListener = null
            logger.log("SPOTIFY", "Napomena pri Android NSD oglašavanju: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        regListener?.let { listener ->
            runCatching { nsdManager?.unregisterService(listener) }
        }
        regListener = null
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) return
            val lock = wifiManager?.createMulticastLock("BMWCarPlayProbe::SpotifyConnectMdns")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }
}
