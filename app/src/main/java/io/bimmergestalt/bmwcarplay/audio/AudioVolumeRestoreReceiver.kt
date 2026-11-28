package io.bimmergestalt.bmwcarplay.audio

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import io.bimmergestalt.bmwcarplay.ProbeApp
import io.bimmergestalt.bmwcarplay.config.ProbePrefs

/**
 * Zero-overhead volume safety-net receiver.
 *
 * Returns immediately in <1 ms whenever the app did NOT mute `STREAM_MUSIC`.
 * If the app process was killed, updated (sideloaded), or the car disconnected Bluetooth ACL
 * while the phone media speaker was still muted by CarPlay audio, pauses active media and
 * safely restores the user's original media volume.
 */
class AudioVolumeRestoreReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val prefs = (context.applicationContext as? ProbeApp)?.prefs ?: ProbePrefs(context)
        if (!prefs.volumeMutedByApp && prefs.savedMediaVolumeBeforeMute <= 0) {
            return
        }

        val app = context.applicationContext as? ProbeApp
        if (app?.orchestrator?.state?.value?.isRunning == true) {
            // Active session manages its own audio lifecycle unless this is an ACL disconnect of our BMW
            if (action != BluetoothDevice.ACTION_ACL_DISCONNECTED) return
        }

        when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                CarPlayAudioSender.VolumeRestorer.restoreIfNeeded(
                    context = context,
                    prefs = prefs,
                    logger = app?.logger,
                    pauseMediaFirst = true,
                    reason = "nadogradnja aplikacije (MY_PACKAGE_REPLACED)",
                )
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val device = IntentCompat.getParcelableExtra(
                    intent,
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java,
                )
                val targetMac = prefs.targetDevice?.address
                val devMac = runCatching { device?.address }.getOrNull()
                if (targetMac != null && devMac != null && !targetMac.equals(devMac, ignoreCase = true)) {
                    return
                }
                // Only intervene if orchestrator is NOT running (e.g. process died previously while muted)
                if (app?.orchestrator?.state?.value?.isRunning == true) {
                    return
                }
                CarPlayAudioSender.VolumeRestorer.restoreIfNeeded(
                    context = context,
                    prefs = prefs,
                    logger = app?.logger,
                    pauseMediaFirst = true,
                    reason = "BT ACL prekid (${devMac ?: "BMW"})",
                )
            }
        }
    }
}
