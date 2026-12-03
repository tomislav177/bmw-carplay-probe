package io.bimmergestalt.bmwcarplay.session

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.projection.MediaProjection
import android.net.Network
import io.bimmergestalt.bmwcarplay.airplay.AirPlayInfoClient
import io.bimmergestalt.bmwcarplay.airplay.AirPlayMdnsBrowser
import io.bimmergestalt.bmwcarplay.airplay.CarPlayCtrlServer
import io.bimmergestalt.bmwcarplay.airplay.rtsp.CarPlayRtspSession
import io.bimmergestalt.bmwcarplay.bt.BluetoothEventMonitor
import io.bimmergestalt.bmwcarplay.bt.BluetoothProfileGuard
import io.bimmergestalt.bmwcarplay.bt.DeviceFilter
import io.bimmergestalt.bmwcarplay.bt.RfcommTransport
import io.bimmergestalt.bmwcarplay.config.ProbePrefs
import io.bimmergestalt.bmwcarplay.diag.DiagnosticLogger
import io.bimmergestalt.bmwcarplay.iap2.csm.Iap2Parsers
import io.bimmergestalt.bmwcarplay.iap2.csm.Iap2SessionCoordinator
import io.bimmergestalt.bmwcarplay.iap2.link.Iap2LinkChannel
import io.bimmergestalt.bmwcarplay.mirror.ScreenCaptureManager
import io.bimmergestalt.bmwcarplay.net.CarWifiConnector
import io.bimmergestalt.bmwcarplay.net.CarWifiHealthPolicy
import io.bimmergestalt.bmwcarplay.service.ProbeForegroundService
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_AIRPLAY_INFO
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_BT_RFCOMM
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_CARPLAY_VIDEO
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_IAP2_LINK
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_IDENT_MFI
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_WIFI_CONNECTED
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.Companion.STEP_WIFI_CREDS
import io.bimmergestalt.bmwcarplay.session.ProbeSessionState.StepStatus
import io.bimmergestalt.bmwcarplay.spotifyweb.SpotifyWebPlayerHost
import io.bimmergestalt.bmwcarplay.spotifyweb.SpotifyWebPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Master orchestrator for Phase 1/2A/4A Wireless CarPlay + Screen Mirror & OEM CarPlay Dock:
 * Step 1 (BT RFCOMM) -> Step 2 (iAP2 Link) -> Step 3 (MFi & Ident) ->
 * Step 4 (0x5703 Wi-Fi Creds) -> Step 5 (BMW Wi-Fi Join) ->
 * Step 6 (mDNS _carplay-ctrl / _airplay + AirPlay GET /info) ->
 * Step 7 (CarPlay Video Stream: live Screen Mirror + CarPlay Dock + BMW Touch/iDrive, or diagnostic test pattern).
 *
 * Strictly preserves the Bluetooth iAP2 RFCOMM session while joining Wi-Fi and
 * querying AirPlay (closing BT causes BMW HU_ENTRYNAV2 to drop CarPlay immediately).
 */
class ProbeOrchestrator(
    private val context: Context,
    private val prefs: ProbePrefs,
    private val logger: DiagnosticLogger,
    private val spotifyWebHost: SpotifyWebPlayerHost,
) {
    companion object {
        private const val BACKGROUND_RECONNECT_ALERT_DELAY_MS = 6_000L
    }

    private data class PendingWifiJoin(
        val gen: Long,
        val config: Iap2Parsers.WifiConfiguration,
    )

    private val _state = MutableStateFlow(ProbeSessionState())
    val state: StateFlow<ProbeSessionState> = _state.asStateFlow()

    private val sessionGen = AtomicLong(0)
    private val activityInForeground = AtomicBoolean(false)
    private val probeRunSeq = AtomicLong(0L)
    private val activeProbeId = AtomicLong(0L)
    private val wifiReconnectAttemptGen = AtomicLong(0L)
    private val airPlayInfoSucceeded = AtomicBoolean(false)
    private val activeVideoSessionGen = AtomicLong(0L)
    private val videoActiveNow = AtomicBoolean(false)
    private val earlyConnectAutoRetryUsed = AtomicBoolean(false)
    private val sessionFailedMfiLengths: MutableSet<Int> = Collections.synchronizedSet(HashSet())

    private val screenCaptureManager = ScreenCaptureManager(context, logger)
    private val btProfileGuard = BluetoothProfileGuard(context, logger)
    private val btEventMonitor = BluetoothEventMonitor(
        context = context,
        logger = logger,
        onBondStateChanged = { device, _, _, bondState ->
            if (device != null && bondState == BluetoothDevice.BOND_BONDED && isEligibleBmw(device)) {
                guardBmwProfilesAsync(device, "Nakon uparivanja", disconnect = false)
            }
        },
    )
    private val rfcommTransport = RfcommTransport(
        context = context,
        logger = logger,
        onConnected = ::handleBtPeerConnected,
        onError = ::handleBtError,
    )
    private val wifiConnector = CarWifiConnector(context, logger)
    private val ctrlServer = CarPlayCtrlServer(context, logger, onCarInvite = ::handleCarCtrlInvite)
    private val mdnsBrowser = AirPlayMdnsBrowser(
        context = context,
        logger = logger,
        onEndpointDiscovered = ::handleMdnsAirPlayDiscovered,
        onServiceLostCallback = ::handleMdnsAirPlayLost,
    )
    private val infoClient = AirPlayInfoClient(logger)
    private val carPlayRtspSession = CarPlayRtspSession(logger)

    private val activeLinkChannel = AtomicReference<Iap2LinkChannel?>(null)
    private val activeCarNetInfo = AtomicReference<CarWifiConnector.CarNetworkInfo?>(null)
    private val lastWifiConfig = AtomicReference<Iap2Parsers.WifiConfiguration?>(null)
    private val lastConnectedWifiConfig = AtomicReference<Iap2Parsers.WifiConfiguration?>(null)
    private val pendingForegroundWifi = AtomicReference<PendingWifiJoin?>(null)

    @Volatile
    private var lastCarPlayStartSession: Iap2Parsers.CarPlayStartSession? = null

    fun attachMediaProjection(projection: MediaProjection) {
        screenCaptureManager.attachProjection(projection)
        _state.update { it.copy(mediaProjectionActive = true) }
    }

    fun clearMediaProjection() {
        screenCaptureManager.stopAndReleaseAll()
        _state.update { it.copy(mediaProjectionActive = false) }
    }

    /** Pushes live crop, dock side, layout mode, or dock app icon edits directly to the active BMW screen. */
    fun notifyMirrorConfigChanged() {
        carPlayRtspSession.updateMirrorConfig(prefs.readMirrorDisplayConfig())
    }

    /** Live-toggles phone speaker muting during an active CarPlay audio session. */
    fun notifyMutePhoneSpeakerChanged(enabled: Boolean) {
        carPlayRtspSession.setMutePhoneSpeaker(enabled)
    }

    /** Immediately starts background Spotify Web Player if enabled during an active BMW CarPlay session. */
    fun notifyAutoStartSpotifyWebChanged(enabled: Boolean) {
        if (enabled &&
            videoActiveNow.get() &&
            SpotifyWebPolicy.shouldAutoStartOnBmwConnect(
                autoStartEnabled = true,
                isScreenMirrorMode = prefs.videoSourceMode == ProbePrefs.VideoSourceMode.SCREEN_MIRROR,
                carPlayAudioEnabled = prefs.carPlayAudioEnabled,
            )
        ) {
            spotifyWebHost.startInBackground("uključen prekidač auto-pokretanja")
        }
    }

    /**
     * Called by [io.bimmergestalt.bmwcarplay.ui.MainActivity] from `onResume` / `onPause`.
     * Immediately triggers deferred foreground `WifiNetworkSpecifier` if 0x5703 arrived
     * while the user was still on Samsung Bluetooth Settings or another mirrored app.
     */
    fun setActivityForeground(inForeground: Boolean) {
        val prev = activityInForeground.getAndSet(inForeground)
        if (!inForeground) return

        ProbeForegroundService.cancelWifiReadyAlert(context)
        val gen = sessionGen.get()
        val cachedNet = activeCarNetInfo.get()
        if (cachedNet != null && !wifiConnector.isNetworkStillAlive(cachedNet.network)) {
            invalidateDeadCarNetwork(gen, cachedNet.network, "BMW Wi-Fi mreža nestala u pozadini")
        }

        val pending = pendingForegroundWifi.getAndSet(null)
        if (pending != null &&
            sessionGen.get() == pending.gen &&
            _state.value.isRunning &&
            activeCarNetInfo.get() == null
        ) {
            logger.log(
                "WIFI",
                "✓ Aplikacija je ponovno u prvom planu — odmah pokrećem WifiNetworkSpecifier za \"${pending.config.ssid}\"!",
            )
            launchWifiSpecifierConnect(pending.gen, pending.config, backgroundAutoReconnect = false)
        } else if (!prev && _state.value.isRunning) {
            // If Step 5 previously timed out (onUnavailable) while backgrounded, let user retry cleanly
            val st = _state.value
            val cfg = lastWifiConfig.get()
            if (cfg != null &&
                activeCarNetInfo.get() == null &&
                st.steps[STEP_WIFI_CONNECTED].status == StepStatus.ERROR
            ) {
                logger.log(
                    "WIFI",
                    "Povratak u aplikaciju nakon neuspjelog Wi-Fi pokušaja — automatski ponavljam WifiNetworkSpecifier za \"${cfg.ssid}\"...",
                )
                launchWifiSpecifierConnect(gen, cfg, backgroundAutoReconnect = false)
            }
        }
    }

    /**
     * Starts a complete Phase 1–4A Wireless CarPlay session from Step 1 (Bluetooth RFCOMM).
     */
    @Synchronized
    fun startFullProbe(): Boolean {
        stopInternal(logStop = false, releaseProjection = false)
        val gen = sessionGen.incrementAndGet()
        activeProbeId.set(0L)
        wifiReconnectAttemptGen.incrementAndGet()
        activeVideoSessionGen.set(0L)
        videoActiveNow.set(false)
        airPlayInfoSucceeded.set(false)
        earlyConnectAutoRetryUsed.set(false)
        sessionFailedMfiLengths.clear()
        lastCarPlayStartSession = null
        activeCarNetInfo.set(null)
        lastWifiConfig.set(null)
        lastConnectedWifiConfig.set(null)
        pendingForegroundWifi.set(null)
        infoClient.clearCandidates()

        logger.fullHexEnabled = prefs.fullHexEnabled
        logger.startNewSession("BMW CarPlay Probe v${io.bimmergestalt.bmwcarplay.BuildConfig.VERSION_NAME} — Faza 4B (gen=$gen)")

        val phoneMac = prefs.phoneBluetoothMac
        val target = prefs.targetDevice
        val rfcommMode = prefs.rfcommMode
        val mfiMode = prefs.mfiChallengeMode
        val outbound = prefs.outboundClientEnabled
        val videoSource = prefs.videoSourceMode
        val mirrorCfg = prefs.readMirrorDisplayConfig()

        logger.log(
            "POSTAVKE",
            "BT MAC mobitela=$phoneMac | Ciljani auto=${target?.let { "${it.name} (${it.address})" } ?: "Automatski BMW*"} | " +
                "Izvor=${videoSource.labelHr} | Raspored=${mirrorCfg.layoutMode.name} | Dock=${mirrorCfg.dockSide.name} | " +
                "Rezanje=${mirrorCfg.cropTopPx}/${mirrorCfg.cropBottomPx}px | MediaProjection=${screenCaptureManager.hasActiveProjection()} | " +
                "Zvuk=${prefs.carPlayAudioEnabled} (utišajMob=${prefs.mutePhoneSpeakerDuringAudio}, fmTeardown=${prefs.replyToAudioChangeModes}, " +
                "autoSpotifyWeb=${prefs.autoStartSpotifyWebOnConnect}) | " +
                "EkranUključen=${prefs.keepScreenOn} | Auto-spajanje=${prefs.autoConnectOnOpen} | RFCOMM=${rfcommMode.labelHr} | MFi=${mfiMode.labelHr}",
        )

        _state.value = ProbeSessionState(
            isRunning = true,
            statusHeadlineHr = "Čekam Bluetooth RFCOMM vezu BMW-a...",
            mediaProjectionActive = screenCaptureManager.hasActiveProjection(),
        ).updateStep(
            STEP_BT_RFCOMM,
            StepStatus.IN_PROGRESS,
            "Slušam ${if (rfcommMode.secure) "Secure" else "Insecure"} RFCOMM (...cafe / ...291a / ...0a77)",
        )

        btEventMonitor.start()
        findBondedBmw()?.let { guardBmwProfilesAsync(it, "Prije pokretanja RFCOMM-a", disconnect = true) }
        val started = rfcommTransport.start(
            useSecureRfcomm = rfcommMode.secure,
            enableOutboundClient = outbound,
            selectedTargetMac = target?.address,
        )
        if (!started) {
            _state.update {
                it.copy(
                    isRunning = false,
                    statusHeadlineHr = "Pokretanje Bluetooth RFCOMM-a nije uspjelo",
                ).updateStep(STEP_BT_RFCOMM, StepStatus.ERROR, "Provjeri Bluetooth i dozvole")
            }
            btEventMonitor.stop()
            return false
        }
        return true
    }

    /**
     * Manual Wi-Fi + mDNS + AirPlay /info test bypassing Bluetooth/iAP2 Steps 1-3.
     * Useful when testing BMW Wi-Fi credentials already extracted earlier.
     */
    @Synchronized
    fun startManualWifiTest(
        ssid: String,
        passphrase: String,
        securityType: Iap2Parsers.WifiSecurityType,
    ) {
        stopInternal(logStop = false, releaseProjection = false)
        val gen = sessionGen.incrementAndGet()
        activeProbeId.set(0L)
        wifiReconnectAttemptGen.incrementAndGet()
        activeVideoSessionGen.set(0L)
        videoActiveNow.set(false)
        airPlayInfoSucceeded.set(false)
        earlyConnectAutoRetryUsed.set(false)
        lastCarPlayStartSession = null
        activeCarNetInfo.set(null)
        lastConnectedWifiConfig.set(null)
        pendingForegroundWifi.set(null)
        infoClient.clearCandidates()

        logger.fullHexEnabled = prefs.fullHexEnabled
        logger.startNewSession("BMW CarPlay Probe v${io.bimmergestalt.bmwcarplay.BuildConfig.VERSION_NAME} — Ručni Wi-Fi / AirPlay test (gen=$gen)")
        logger.log(
            "WIFI",
            "Ručni test spajanja: SSID=\"$ssid\", sigurnost=${securityType.labelHr}, BT MAC mobitela=${prefs.phoneBluetoothMac}",
        )

        val cfg = Iap2Parsers.WifiConfiguration(
            ssid = ssid,
            passphrase = passphrase,
            securityType = securityType,
            securityRawCode = securityType.code,
            channel = 0,
        )
        lastWifiConfig.set(cfg)

        _state.value = ProbeSessionState(
            isRunning = true,
            statusHeadlineHr = "Ručni test: spajam se na Wi-Fi \"$ssid\"...",
            detectedWifiSsid = ssid,
            detectedWifiPassphrase = passphrase,
            detectedWifiChannel = 0,
            detectedWifiSecurityHr = securityType.labelHr,
            mediaProjectionActive = screenCaptureManager.hasActiveProjection(),
        )
            .updateStep(STEP_BT_RFCOMM, StepStatus.WAITING, "Preskočeno (ručni Wi-Fi test)")
            .updateStep(STEP_IAP2_LINK, StepStatus.WAITING, "Preskočeno (ručni Wi-Fi test)")
            .updateStep(STEP_IDENT_MFI, StepStatus.WAITING, "Preskočeno (ručni Wi-Fi test)")
            .updateStep(STEP_WIFI_CREDS, StepStatus.SUCCESS, "Ručni unos: $ssid")

        beginWifiStage(gen, cfg, forceImmediate = true)
    }

    /**
     * Triggered by the user tapping "Ponovi Wi-Fi spajanje" in MainActivity (guaranteed foreground).
     */
    fun retryWifiConnect() {
        val cfg = lastWifiConfig.get()
        if (cfg == null) {
            logger.log("WIFI", "Nema zaprimljenih BMW Wi-Fi podataka (0x5703) za ponovno spajanje")
            return
        }
        val gen = sessionGen.get()
        pendingForegroundWifi.set(null)
        ProbeForegroundService.cancelWifiReadyAlert(context)
        logger.log("WIFI", "Korisnik zatražio ponovno foreground spajanje na \"${cfg.ssid}\"...")
        launchWifiSpecifierConnect(gen, cfg, backgroundAutoReconnect = false)
    }

    /**
     * Triggered by the user tapping "Već sam spojen → Korak 6" after manually joining
     * BMW's hotspot in Android Wi-Fi settings (works even if Android redacted the SSID).
     */
    fun adoptCurrentWifiForStep6() {
        val cfg = lastWifiConfig.get()
        val targetSsid = cfg?.ssid ?: _state.value.detectedWifiSsid.orEmpty()
        val gen = sessionGen.get()
        pendingForegroundWifi.set(null)
        ProbeForegroundService.cancelWifiReadyAlert(context)
        wifiConnector.adoptObservedWifi(
            targetSsid = targetSsid,
            onConnected = { carNetInfo -> handleWifiConnected(gen, carNetInfo) },
            onLinkUpdated = { updated -> handleWifiLinkUpdated(gen, updated) },
            onUnavailable = { reasonHr ->
                if (sessionGen.get() != gen) return@adoptObservedWifi
                _state.update {
                    it.copy(statusHeadlineHr = reasonHr)
                        .updateStep(STEP_WIFI_CONNECTED, StepStatus.ERROR, reasonHr)
                }
            },
        )
    }

    /**
     * Immediately stops all active sockets, mDNS registrations/browsers, Wi-Fi request,
     * MediaProjection capture, and AirPlay probe threads with zero leftover background work.
     */
    @Synchronized
    fun stop() {
        stopInternal(logStop = true, releaseProjection = true)
    }

    private fun stopInternal(logStop: Boolean, releaseProjection: Boolean) {
        sessionGen.incrementAndGet()
        wifiReconnectAttemptGen.incrementAndGet()
        ProbeForegroundService.cancelWifiReadyAlert(context)
        pendingForegroundWifi.set(null)
        carPlayRtspSession.stop()
        activeVideoSessionGen.set(0L)
        videoActiveNow.set(false)
        if (releaseProjection) {
            spotifyWebHost.shutdown("kraj CarPlay sesije")
            screenCaptureManager.stopAndReleaseAll()
        }
        infoClient.stop()
        mdnsBrowser.stop()
        ctrlServer.stop()
        wifiConnector.release()
        activeLinkChannel.getAndSet(null)?.close()
        rfcommTransport.stop()
        btEventMonitor.stop()
        btProfileGuard.close()
        activeCarNetInfo.set(null)
        lastConnectedWifiConfig.set(null)
        activeProbeId.set(0L)
        airPlayInfoSucceeded.set(false)

        if (logStop) {
            logger.log("SESIJA", "=== Sesija zaustavljena — svi resursi, MediaProjection i socketi oslobođeni ===")
        }
        _state.update { current ->
            val stoppedSteps = current.steps.map { step ->
                if (step.status == StepStatus.IN_PROGRESS) {
                    step.copy(status = StepStatus.WAITING, detailHr = "Zaustavljeno (${step.detailHr})")
                } else {
                    step
                }
            }
            current.copy(
                isRunning = false,
                statusHeadlineHr = "Zaustavljeno",
                waitingForForegroundWifi = false,
                mediaProjectionActive = screenCaptureManager.hasActiveProjection(),
                audioWarningHr = null,
                steps = stoppedSteps,
            )
        }
    }

    private fun handleBtError(messageHr: String) {
        if (!_state.value.isRunning) return
        _state.update {
            it.updateStep(STEP_BT_RFCOMM, StepStatus.ERROR, messageHr)
                .copy(statusHeadlineHr = "BT greška: $messageHr")
        }
    }

    private fun isEligibleBmw(device: BluetoothDevice): Boolean = runCatching {
        DeviceFilter.isEligibleOutboundTarget(toCandidate(device), prefs.targetDevice?.address)
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun toCandidate(device: BluetoothDevice): DeviceFilter.DeviceCandidate {
        val btClass = runCatching { device.bluetoothClass }.getOrNull()
        return DeviceFilter.DeviceCandidate(
            name = runCatching { device.name }.getOrNull(),
            address = device.address,
            majorDeviceClass = btClass?.majorDeviceClass ?: 0,
            deviceClass = btClass?.deviceClass ?: 0,
            uuids = runCatching { device.uuids?.map { it.uuid }?.toSet() }.getOrNull().orEmpty(),
        )
    }

    @SuppressLint("MissingPermission")
    private fun findBondedBmw(): BluetoothDevice? = runCatching {
        val adapter: BluetoothAdapter? = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        adapter?.bondedDevices?.firstOrNull { isEligibleBmw(it) }
    }.getOrNull()

    /**
     * Inspects SDP UUIDs and (optionally) disconnects ONLY HFP/A2DP/LE Audio profiles of the
     * target BMW so iDrive can switch from BT Phone/Audio mode to Wireless CarPlay.
     * Never touches watches/headsets and never disconnects ACL/RFCOMM.
     */
    private fun guardBmwProfilesAsync(device: BluetoothDevice, contextHr: String, disconnect: Boolean) {
        val gen = sessionGen.get()
        Thread({
            runCatching {
                if (sessionGen.get() != gen) return@runCatching
                btProfileGuard.logProfileState(device, contextHr)
                btProfileGuard.inspectSdpUuids(device, contextHr, fetchIfMissing = true)
                if (disconnect && sessionGen.get() == gen) {
                    btProfileGuard.disconnectAudioProfiles(device, contextHr)
                }
            }.onFailure { logger.log("BT-PROFILE", "Provjera profila nije uspjela: ${it.message}") }
        }, "bmw-profile-guard").apply { isDaemon = true }.start()
    }

    private fun handleBtPeerConnected(peer: RfcommTransport.ConnectedPeer) {
        if (!_state.value.isRunning) {
            runCatching { peer.stream.close() }
            return
        }
        val gen = sessionGen.get()
        // Never call HFP/A2DP disconnect mid-RFCOMM handshake (v0.1.4 log 12:55:18 showed it
        // tore down BMW's first RFCOMM/ACL socket 200ms later during CarPlay verification).
        peer.remoteDevice?.takeIf { isEligibleBmw(it) }?.let {
            guardBmwProfilesAsync(it, "Nakon RFCOMM veze", disconnect = false)
        }
        val mfiDone = AtomicBoolean(false)
        val identDone = AtomicBoolean(false)
        val mfiLabelRef = AtomicReference("0xAA05 OK")
        val serialRef = AtomicReference<String?>(null)

        _state.update {
            it.copy(statusHeadlineHr = "BT spojen s ${peer.deviceName} — pokrećem iAP2 Link...")
                .updateStep(STEP_BT_RFCOMM, StepStatus.SUCCESS, "${peer.deviceName} (${peer.deviceAddress})")
                .updateStep(STEP_IAP2_LINK, StepStatus.IN_PROGRESS, "Pregovaram FF55/FF5A...")
                .updateStep(STEP_IDENT_MFI, StepStatus.WAITING, "Čeka iAP2 Link")
        }

        val linkChannel = Iap2LinkChannel(
            stream = peer.stream,
            logger = logger,
            onLinkReady = { controlSid, lsp ->
                if (sessionGen.get() != gen) return@Iap2LinkChannel
                val ctrlVer = lsp?.sessions?.firstOrNull { it.id == controlSid }?.version ?: 1
                val detail = "NORMAL · Control SID=$controlSid (v$ctrlVer) · maxLen=${lsp?.maxPacketLength ?: "?"}"
                _state.update {
                    it.copy(statusHeadlineHr = "iAP2 Link aktivan — pokrećem MFi (0xAA00) i identifikaciju...")
                        .updateStep(STEP_IAP2_LINK, StepStatus.SUCCESS, detail)
                        .updateStep(STEP_IDENT_MFI, StepStatus.IN_PROGRESS, "0xAA00 MFi → 0x1D00 Ident...")
                }
            },
            onLinkClosed = { reasonHr ->
                if (sessionGen.get() != gen) return@Iap2LinkChannel
                logger.log("SESIJA", "BT/iAP2 link zatvoren: $reasonHr")
                // Mark step 2 error only if link never succeeded
                _state.update { curr ->
                    val linkStep = curr.steps[STEP_IAP2_LINK]
                    if (linkStep.status == StepStatus.IN_PROGRESS) {
                        curr.updateStep(STEP_IAP2_LINK, StepStatus.ERROR, reasonHr)
                    } else {
                        curr
                    }
                }
            },
        )
        activeLinkChannel.getAndSet(linkChannel)?.close()
        linkChannel.start()

        val coordinator = Iap2SessionCoordinator(
            channel = linkChannel,
            prefs = prefs,
            logger = logger,
            phoneBluetoothMac = prefs.phoneBluetoothMac,
            peerBluetoothAddress = peer.deviceAddress,
            mfiChallengeMode = prefs.mfiChallengeMode,
            sessionFailedMfiLengths = sessionFailedMfiLengths,
            onMfiSucceeded = { serial, challengeLen ->
                if (sessionGen.get() != gen) return@Iap2SessionCoordinator
                val lenLabel = if (challengeLen > 0) "${challengeLen}B OK" else "0xAA05 poslan"
                mfiLabelRef.set(lenLabel)
                if (!serial.isNullOrBlank() && serialRef.get().isNullOrBlank()) {
                    serialRef.set(serial)
                }
                mfiDone.set(true)
                if (identDone.get()) {
                    val sn = serialRef.get() ?: "?"
                    _state.update {
                        it.copy(statusHeadlineHr = "MFi & Ident OK ($sn) — tražim BMW Wi-Fi (0x5702)...")
                            .updateStep(STEP_IDENT_MFI, StepStatus.SUCCESS, "SN: $sn · MFi $lenLabel")
                            .updateStep(STEP_WIFI_CREDS, StepStatus.IN_PROGRESS, "Čekam 0x5703 Wi-Fi podatke...")
                    }
                } else {
                    _state.update {
                        it.copy(statusHeadlineHr = "MFi OK ($lenLabel) — čitam identifikaciju auta (0x1D01)...")
                            .updateStep(
                                STEP_IDENT_MFI,
                                StepStatus.IN_PROGRESS,
                                "MFi $lenLabel — čekam 0x1D01 identifikaciju...",
                            )
                    }
                }
            },
            onIdentification = { ident ->
                if (sessionGen.get() != gen) return@Iap2SessionCoordinator
                val serial = ident.serialNumber ?: ident.name ?: "nepoznato"
                serialRef.set(serial)
                identDone.set(true)
                if (mfiDone.get()) {
                    val lenLabel = mfiLabelRef.get()
                    _state.update {
                        it.copy(
                            detectedSerial = ident.serialNumber,
                            statusHeadlineHr = "Auto identificiran ($serial) — tražim BMW Wi-Fi (0x5702)...",
                        ).updateStep(
                            STEP_IDENT_MFI,
                            StepStatus.SUCCESS,
                            "SN: $serial · MFi $lenLabel",
                        ).updateStep(
                            STEP_WIFI_CREDS,
                            StepStatus.IN_PROGRESS,
                            "Poslan pozdrav + 0x5702 — čekam 0x5703...",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            detectedSerial = ident.serialNumber,
                            statusHeadlineHr = "Identificiran auto ($serial) — MFi autentifikacija...",
                        ).updateStep(
                            STEP_IDENT_MFI,
                            StepStatus.IN_PROGRESS,
                            "Auto: ${ident.name ?: "?"} | SN: $serial — MFi...",
                        )
                    }
                }
            },
            onWifiCredentials = { wifiCfg ->
                if (sessionGen.get() != gen) return@Iap2SessionCoordinator
                val prevCfg = lastWifiConfig.getAndSet(wifiCfg)
                val existingCarNet = activeCarNetInfo.get()
                val existingCarNetAlive = existingCarNet != null &&
                    wifiConnector.isNetworkStillAlive(existingCarNet.network)

                if (existingCarNet != null && !existingCarNetAlive) {
                    logger.log(
                        "WIFI",
                        "⚠ Primljen 0x5703 za \"${wifiCfg.ssid}\", ali spremljena mreža (${existingCarNet.network}) više nije aktivna u Androidu — čistim mrtvu mrežu i spajam se iznova!",
                    )
                    invalidateDeadCarNetwork(
                        gen = gen,
                        deadNetwork = existingCarNet.network,
                        reasonHr = "BMW Wi-Fi mreža nestala prije novog 0x5703",
                    )
                }

                val liveCarNet = activeCarNetInfo.get()
                val liveCarNetAlive = liveCarNet != null &&
                    ((liveCarNet == existingCarNet && existingCarNetAlive) || wifiConnector.isNetworkStillAlive(liveCarNet.network))
                val action = CarWifiHealthPolicy.decideActionOnWifiCredentials(
                    sameConfigAsPrevious = (prevCfg == wifiCfg),
                    hasActiveCarNetwork = (liveCarNet != null),
                    activeCarNetworkAlive = liveCarNetAlive,
                    specifierRequestActive = wifiConnector.isSpecifierActive(),
                    airPlayInfoSucceeded = airPlayInfoSucceeded.get(),
                )

                _state.update {
                    it.copy(
                        detectedWifiSsid = wifiCfg.ssid,
                        detectedWifiPassphrase = wifiCfg.passphrase,
                        detectedWifiChannel = wifiCfg.channel,
                        detectedWifiSecurityHr = wifiCfg.securityType.labelHr,
                        statusHeadlineHr = "Primljen BMW Wi-Fi \"${wifiCfg.ssid}\" — spajam se (BT ostaje otvoren)...",
                    ).updateStep(
                        STEP_WIFI_CREDS,
                        StepStatus.SUCCESS,
                        "SSID: ${wifiCfg.ssid} (ch ${wifiCfg.channel}, ${wifiCfg.securityType.labelHr})",
                    )
                }

                when (action) {
                    CarWifiHealthPolicy.WifiCredentialsAction.REUSE_LIVE_WIFI_FOR_AIRPLAY -> {
                        earlyConnectAutoRetryUsed.set(false)
                        logger.log(
                            "WIFI",
                            "Ponovljeni 0x5703 za \"${wifiCfg.ssid}\" nakon prekida sesije — BMW Wi-Fi (${liveCarNet?.network}) je provjereno živ, odmah pokrećem ponovno AirPlay /info spajanje!",
                        )
                        ensureAirPlayProbeRunning(gen)
                    }

                    CarWifiHealthPolicy.WifiCredentialsAction.WAIT_FOR_IN_FLIGHT_SPECIFIER -> {
                        logger.log(
                            "WIFI",
                            "Ponovljeni 0x5703 za \"${wifiCfg.ssid}\" dok je WifiNetworkSpecifier zahtjev već u tijeku — čekam spajanje...",
                        )
                    }

                    CarWifiHealthPolicy.WifiCredentialsAction.KEEP_ACTIVE_SESSION -> {
                        logger.log("WIFI", "Ponovljeni 0x5703 za \"${wifiCfg.ssid}\" — Wi-Fi i CarPlay sesija su već aktivni")
                    }

                    CarWifiHealthPolicy.WifiCredentialsAction.CONNECT_WIFI_FRESH -> {
                        earlyConnectAutoRetryUsed.set(false)
                        logger.log(
                            "WIFI",
                            "Pokrećem svježe spajanje na BMW Wi-Fi \"${wifiCfg.ssid}\" (mreža nije aktivna ili su podaci promijenjeni)...",
                        )
                        beginWifiStage(gen, wifiCfg, forceImmediate = false)
                    }
                }
            },
            onStartCarPlaySession = { startSess ->
                if (sessionGen.get() != gen) return@Iap2SessionCoordinator
                lastCarPlayStartSession = startSess
                val port = if (startSess.airPlayPort > 0) startSess.airPlayPort else AirPlayInfoClient.DEFAULT_AIRPLAY_PORT
                for (ip in startSess.ipAddresses) {
                    infoClient.addCandidate(ip, port, "iAP2 0x4301")
                }
                val carNet = activeCarNetInfo.get()
                if (carNet != null && !airPlayInfoSucceeded.get()) {
                    if (!wifiConnector.isNetworkStillAlive(carNet.network)) {
                        invalidateDeadCarNetwork(
                            gen = gen,
                            deadNetwork = carNet.network,
                            reasonHr = "BMW Wi-Fi mreža nije aktivna pri primitku 0x4301",
                        )
                        lastWifiConfig.get()?.let { cfg ->
                            beginWifiStage(gen, cfg, forceImmediate = false)
                        }
                    } else {
                        logger.log("AIRPLAY-INFO", "Primljen 0x4301 (${startSess.ipAddresses}:$port) — odmah pokrećem/ponavljam /info upit!")
                        ensureAirPlayProbeRunning(gen)
                    }
                }
            },
            onError = { stepIndex, msgHr ->
                if (sessionGen.get() != gen) return@Iap2SessionCoordinator
                _state.update {
                    it.updateStep(stepIndex, StepStatus.ERROR, msgHr)
                        .copy(statusHeadlineHr = "Greška: $msgHr")
                }
            },
        )

        Thread({ coordinator.run() }, "iap2-csm-gen$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun beginWifiStage(
        gen: Long,
        wifiCfg: Iap2Parsers.WifiConfiguration,
        forceImmediate: Boolean,
    ) {
        // Always start passive Wi-Fi observer right away so manual connection in One UI Wi-Fi panel
        // is detected & bound automatically regardless of foreground/background state.
        wifiConnector.startPassiveObserver(
            targetSsid = wifiCfg.ssid,
            onConnected = { carNetInfo -> handleWifiConnected(gen, carNetInfo) },
            onLinkUpdated = { updated -> handleWifiLinkUpdated(gen, updated) },
            onLost = { reasonHr -> handleWifiLost(gen, reasonHr) },
        )

        val launchMode = CarWifiHealthPolicy.decideWifiJoinLaunchMode(
            forceImmediate = forceImmediate,
            activityInForeground = activityInForeground.get(),
            previouslyConnectedSameConfig = (lastConnectedWifiConfig.get() == wifiCfg),
        )

        when (launchMode) {
            CarWifiHealthPolicy.WifiJoinLaunchMode.FOREGROUND_IMMEDIATE -> {
                pendingForegroundWifi.set(null)
                ProbeForegroundService.cancelWifiReadyAlert(context)
                logger.log(
                    "WIFI",
                    "Aplikacija je u prvom planu — odmah pokrećem WifiNetworkSpecifier za \"${wifiCfg.ssid}\"...",
                )
                launchWifiSpecifierConnect(gen, wifiCfg, backgroundAutoReconnect = false)
            }

            CarWifiHealthPolicy.WifiJoinLaunchMode.BACKGROUND_AUTO_RECONNECT_WITH_FALLBACK -> {
                pendingForegroundWifi.set(null)
                ProbeForegroundService.cancelWifiReadyAlert(context)
                logger.log(
                    "WIFI",
                    "Aplikacija je u pozadini, ali \"${wifiCfg.ssid}\" je već bio spojen u ovoj vožnji — pokušavam tiho automatsko ponovno spajanje (rezervna obavijest za ${BACKGROUND_RECONNECT_ALERT_DELAY_MS / 1000} s)...",
                )
                val attemptId = launchWifiSpecifierConnect(gen, wifiCfg, backgroundAutoReconnect = true)
                if (attemptId > 0L) {
                    scheduleBackgroundReconnectFallbackAlert(gen, attemptId, wifiCfg)
                }
            }

            CarWifiHealthPolicy.WifiJoinLaunchMode.DEFER_TO_FOREGROUND_ALERT -> {
                // Android 14–17 / Samsung One UI blocks WifiNetworkSpecifier's system confirmation popup
                // when requestNetwork() is called while the Activity is in the background!
                pendingForegroundWifi.set(PendingWifiJoin(gen, wifiCfg))
                logger.log(
                    "WIFI",
                    "Aplikacija je trenutno u POZADINI (npr. Samsung BT postavke) — Android/One UI blokira Wi-Fi prozor iz pozadine! " +
                        "Šaljem hitnu obavijest; čim se vratiš u BMW CarPlay Probe, odmah pokrećem spajanje na \"${wifiCfg.ssid}\"!",
                )
                _state.update {
                    it.copy(
                        statusHeadlineHr = "BMW Wi-Fi spreman! Vrati se u aplikaciju (BMW čeka ~60 s)",
                        waitingForForegroundWifi = true,
                    ).updateStep(
                        STEP_WIFI_CONNECTED,
                        StepStatus.IN_PROGRESS,
                        "Vrati se u aplikaciju (ili dodirni obavijest) za spajanje na \"${wifiCfg.ssid}\"...",
                    )
                }
                ProbeForegroundService.showWifiReadyAlert(context, wifiCfg.ssid)
            }
        }
    }

    private fun launchWifiSpecifierConnect(
        gen: Long,
        wifiCfg: Iap2Parsers.WifiConfiguration,
        backgroundAutoReconnect: Boolean,
    ): Long {
        if (sessionGen.get() != gen) return 0L
        val attemptId = wifiReconnectAttemptGen.incrementAndGet()
        _state.update {
            it.copy(
                statusHeadlineHr = if (backgroundAutoReconnect) {
                    "Automatski ponovno spajam BMW Wi-Fi \"${wifiCfg.ssid}\"..."
                } else {
                    "Spajam se na BMW Wi-Fi \"${wifiCfg.ssid}\" — klikni Poveži u Samsung prozoru..."
                },
                waitingForForegroundWifi = false,
            ).updateStep(
                STEP_WIFI_CONNECTED,
                StepStatus.IN_PROGRESS,
                if (backgroundAutoReconnect) {
                    "Automatsko ponovno spajanje na \"${wifiCfg.ssid}\"..."
                } else {
                    "Spajam WifiNetworkSpecifier na \"${wifiCfg.ssid}\"..."
                },
            )
        }

        wifiConnector.connect(
            config = wifiCfg,
            onConnected = { carNetInfo -> handleWifiConnected(gen, carNetInfo) },
            onLinkUpdated = { updated -> handleWifiLinkUpdated(gen, updated) },
            onUnavailable = { reasonHr ->
                if (sessionGen.get() != gen) return@connect
                if (activeCarNetInfo.get() != null) return@connect
                if (backgroundAutoReconnect && !activityInForeground.get()) {
                    pendingForegroundWifi.set(PendingWifiJoin(gen, wifiCfg))
                    ProbeForegroundService.showWifiReadyAlert(context, wifiCfg.ssid)
                    _state.update {
                        it.copy(
                            statusHeadlineHr = "BMW Wi-Fi treba potvrdu — dodirni obavijest ili otvori aplikaciju",
                            waitingForForegroundWifi = true,
                        ).updateStep(STEP_WIFI_CONNECTED, StepStatus.ERROR, reasonHr)
                    }
                } else {
                    _state.update {
                        it.copy(
                            statusHeadlineHr = "Wi-Fi spajanje nije uspjelo — klikni Ponovi ili kopiraj lozinku",
                            waitingForForegroundWifi = false,
                        ).updateStep(STEP_WIFI_CONNECTED, StepStatus.ERROR, reasonHr)
                    }
                }
            },
            onLost = { reasonHr -> handleWifiLost(gen, reasonHr) },
        )
        return attemptId
    }

    private fun scheduleBackgroundReconnectFallbackAlert(
        gen: Long,
        attemptId: Long,
        wifiCfg: Iap2Parsers.WifiConfiguration,
    ) {
        Thread(
            Runnable bgFallback@{
                try {
                    Thread.sleep(BACKGROUND_RECONNECT_ALERT_DELAY_MS)
                } catch (_: InterruptedException) {
                    return@bgFallback
                }
                if (sessionGen.get() != gen ||
                    wifiReconnectAttemptGen.get() != attemptId ||
                    !_state.value.isRunning ||
                    activeCarNetInfo.get() != null ||
                    activityInForeground.get()
                ) {
                    return@bgFallback
                }
                pendingForegroundWifi.set(PendingWifiJoin(gen, wifiCfg))
                logger.log(
                    "WIFI",
                    "Tiho pozadinsko Wi-Fi spajanje na \"${wifiCfg.ssid}\" nije dovršeno unutar ${BACKGROUND_RECONNECT_ALERT_DELAY_MS / 1000} s — šaljem obavijest za povratak u aplikaciju!",
                )
                _state.update {
                    it.copy(
                        statusHeadlineHr = "BMW Wi-Fi čeka potvrdu — dodirni obavijest za spajanje",
                        waitingForForegroundWifi = true,
                    ).updateStep(
                        STEP_WIFI_CONNECTED,
                        StepStatus.IN_PROGRESS,
                        "Dodirni obavijest ili otvori aplikaciju za spajanje na \"${wifiCfg.ssid}\"...",
                    )
                }
                ProbeForegroundService.showWifiReadyAlert(context, wifiCfg.ssid)
            },
            "wifi-bg-fallback-gen$gen",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun handleWifiConnected(gen: Long, carNetInfo: CarWifiConnector.CarNetworkInfo) {
        if (sessionGen.get() != gen || !_state.value.isRunning) return
        wifiReconnectAttemptGen.incrementAndGet()
        lastConnectedWifiConfig.set(lastWifiConfig.get())
        pendingForegroundWifi.set(null)
        ProbeForegroundService.cancelWifiReadyAlert(context)
        activeCarNetInfo.set(carNetInfo)

        _state.update {
            it.copy(
                statusHeadlineHr = "Spojen na BMW Wi-Fi — pokrećem mDNS i AirPlay /info...",
                waitingForForegroundWifi = false,
            ).updateStep(STEP_WIFI_CONNECTED, StepStatus.SUCCESS, formatIpLabel(carNetInfo))
                .updateStep(STEP_AIRPLAY_INFO, StepStatus.IN_PROGRESS, "mDNS _carplay-ctrl & _airplay + /info...")
        }

        // 1. Advertise _carplay-ctrl._tcp & _device-info._tcp on carNetwork
        ctrlServer.start(carNetInfo.network, prefs.phoneBluetoothMac)

        // 2. Browse _airplay._tcp strictly on carNetwork using live LinkProperties provider
        mdnsBrowser.start { activeCarNetInfo.get() ?: carNetInfo }

        // 3. Seed any IP/port already received via 0x4301
        lastCarPlayStartSession?.let { startSess ->
            val port = if (startSess.airPlayPort > 0) startSess.airPlayPort else AirPlayInfoClient.DEFAULT_AIRPLAY_PORT
            startSess.ipAddresses.forEach { ip ->
                infoClient.addCandidate(ip, port, "iAP2 0x4301")
            }
        }

        // 4. Launch RTSP GET /info retry loop bound strictly to carNetwork
        ensureAirPlayProbeRunning(gen)
    }

    private fun handleWifiLinkUpdated(gen: Long, updatedInfo: CarWifiConnector.CarNetworkInfo) {
        if (sessionGen.get() != gen || !_state.value.isRunning) return
        activeCarNetInfo.set(updatedInfo)
        _state.update { curr ->
            if (curr.steps[STEP_WIFI_CONNECTED].status == StepStatus.SUCCESS) {
                curr.updateStep(STEP_WIFI_CONNECTED, StepStatus.SUCCESS, formatIpLabel(updatedInfo))
            } else {
                curr
            }
        }
        infoClient.triggerImmediateRetry()
    }

    /**
     * Atomically invalidates a dead/stale [deadNetwork] (when Android omitted `onLost()`) and runs
     * [handleWifiLost] at most once. Returns `true` if this call actually tore down a stale network.
     */
    private fun invalidateDeadCarNetwork(
        gen: Long,
        deadNetwork: Network,
        reasonHr: String,
    ): Boolean {
        if (sessionGen.get() != gen) return false
        val invalidatedInConnector = wifiConnector.invalidateDeadNetwork(deadNetwork, reasonHr)
        val currentOrchestratorNet = activeCarNetInfo.get()
        val invalidatedInOrchestrator = currentOrchestratorNet != null &&
            currentOrchestratorNet.network == deadNetwork &&
            activeCarNetInfo.compareAndSet(currentOrchestratorNet, null)
        if (invalidatedInConnector || invalidatedInOrchestrator) {
            handleWifiLost(gen, reasonHr)
            return true
        }
        return false
    }

    private fun handleWifiLost(gen: Long, reasonHr: String) {
        if (sessionGen.get() != gen) return
        activeCarNetInfo.set(null)
        // Cleanly tear down active Wi-Fi-bound sockets & pause Spotify so UI/audio never freeze as zombies
        spotifyWebHost.pausePlayback("izgubljen BMW Wi-Fi")
        carPlayRtspSession.stop()
        activeVideoSessionGen.compareAndSet(gen, 0L)
        videoActiveNow.set(false)
        infoClient.stop()
        infoClient.clearCandidates()
        mdnsBrowser.stop()
        ctrlServer.stop()
        activeProbeId.set(0L)
        airPlayInfoSucceeded.set(false)

        _state.update { curr ->
            var updated = curr.copy(
                statusHeadlineHr = "$reasonHr — čeka ponovno spajanje",
                audioWarningHr = null,
            ).updateStep(STEP_WIFI_CONNECTED, StepStatus.ERROR, reasonHr)
            if (curr.steps[STEP_CARPLAY_VIDEO].status == StepStatus.SUCCESS ||
                curr.steps[STEP_CARPLAY_VIDEO].status == StepStatus.IN_PROGRESS
            ) {
                updated = updated.updateStep(STEP_CARPLAY_VIDEO, StepStatus.ERROR, reasonHr)
            }
            updated
        }
    }

    private fun formatIpLabel(info: CarWifiConnector.CarNetworkInfo): String = buildString {
        append(info.localIpv4 ?: info.localIpv6Addresses.firstOrNull() ?: "spojeno")
        info.gatewayIpv4?.let { append(" · GW $it") }
    }

    private fun ensureAirPlayProbeRunning(gen: Long) {
        if (sessionGen.get() != gen || !_state.value.isRunning) return
        if (airPlayInfoSucceeded.get()) return
        val myProbeId = probeRunSeq.incrementAndGet()
        if (!activeProbeId.compareAndSet(0L, myProbeId)) {
            infoClient.triggerImmediateRetry()
            return
        }
        _state.update {
            it.updateStep(STEP_AIRPLAY_INFO, StepStatus.IN_PROGRESS, "Tražim _airplay._tcp i šaljem GET /info...")
        }
        Thread({
            try {
                infoClient.probeWithRetries(
                    carNetInfoProvider = { activeCarNetInfo.get() },
                    onSuccess = { infoResult ->
                        if (sessionGen.get() != gen || !_state.value.isRunning) return@probeWithRetries
                        airPlayInfoSucceeded.set(true)
                        val verdict = extractVerdictFromInfoOrMdns(infoResult)
                        _state.update {
                            it.copy(
                                statusHeadlineHr = "AirPlay /info 200 OK — pokrećem CarPlay Video Stream...",
                                phase2VerdictHr = verdict,
                            ).updateStep(
                                STEP_AIRPLAY_INFO,
                                StepStatus.SUCCESS,
                                "200 OK (${infoResult.host}:${infoResult.port}, ${infoResult.rawBody.size} B)",
                            ).updateStep(
                                STEP_CARPLAY_VIDEO,
                                StepStatus.IN_PROGRESS,
                                "Pokrećem HomeKit Pairing i H.264 stream...",
                            )
                        }
                        startPhase2VideoSession(gen, infoResult)
                    },
                    onFailure = { reasonHr ->
                        if (sessionGen.get() != gen) return@probeWithRetries
                        _state.update {
                            it.copy(statusHeadlineHr = "AirPlay /info nije uspio — vidi log za detalje")
                                .updateStep(STEP_AIRPLAY_INFO, StepStatus.ERROR, reasonHr)
                        }
                    },
                    onDeadNetwork = { deadNetwork, reasonHr, isDefinite ->
                        if (sessionGen.get() != gen || !_state.value.isRunning) return@probeWithRetries
                        if (isDefinite || !wifiConnector.isNetworkStillAlive(deadNetwork)) {
                            val invalidated = invalidateDeadCarNetwork(gen, deadNetwork, reasonHr)
                            if (invalidated) {
                                val cfg = lastWifiConfig.get()
                                if (cfg != null && sessionGen.get() == gen && _state.value.isRunning) {
                                    logger.log(
                                        "WIFI",
                                        "AirPlay /info otkrio mrtvu mrežu ($deadNetwork) — odmah pokrećem automatski oporavak BMW Wi-Fi veze za \"${cfg.ssid}\"!",
                                    )
                                    beginWifiStage(gen, cfg, forceImmediate = false)
                                }
                            }
                        }
                    },
                )
            } finally {
                activeProbeId.compareAndSet(myProbeId, 0L)
            }
        }, "airplay-info-gen$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun startPhase2VideoSession(gen: Long, infoResult: AirPlayInfoClient.InfoResult) {
        if (sessionGen.get() != gen || !_state.value.isRunning) return
        if (!activeVideoSessionGen.compareAndSet(0L, gen)) return
        val carNet = activeCarNetInfo.get()
        if (carNet == null) {
            activeVideoSessionGen.compareAndSet(gen, 0L)
            return
        }

        val requiresPairing = resolveRequiresHomeKitPairing(infoResult)
        val initialKeepAliveStats = (infoResult.parsedRoot["keepAliveSendStatsAsBody"] as? Boolean) ?: true
        val identity = prefs.loadOrCreateControllerIdentity()
        val videoSourceMode = prefs.videoSourceMode
        val initialMirrorConfig = prefs.readMirrorDisplayConfig()
        val audioEnabled = prefs.carPlayAudioEnabled
        val mutePhoneSpeaker = prefs.mutePhoneSpeakerDuringAudio

        Thread({
            val videoStartedFlag = AtomicBoolean(false)
            try {
                val activeDisplayLabelRef = AtomicReference("")
                val activeAudioLabelRef = AtomicReference<String?>(null)
                val modePrefix = if (videoSourceMode == ProbePrefs.VideoSourceMode.SCREEN_MIRROR) {
                    "Zrcaljenje + Dock"
                } else {
                    "Testna slika"
                }
                carPlayRtspSession.runSession(
                    context = context,
                    prefs = prefs,
                    carNetInfo = carNet,
                    hostStr = infoResult.host,
                    port = infoResult.port,
                    phoneBluetoothMac = prefs.phoneBluetoothMac,
                    identity = identity,
                    requiresPairing = requiresPairing,
                    initialKeepAliveStatsAsBody = initialKeepAliveStats,
                    videoSourceMode = videoSourceMode,
                    screenCaptureManager = screenCaptureManager,
                    initialMirrorConfig = initialMirrorConfig,
                    audioEnabled = audioEnabled,
                    mutePhoneSpeaker = mutePhoneSpeaker,
                    spotifyWebHost = spotifyWebHost,
                    onStageUpdate = { stageHr ->
                        if (sessionGen.get() != gen) return@runSession
                        _state.update {
                            it.copy(statusHeadlineHr = "$modePrefix: $stageHr")
                                .updateStep(STEP_CARPLAY_VIDEO, StepStatus.IN_PROGRESS, stageHr)
                        }
                    },
                    onAudioStatusChanged = { audioHr ->
                        if (sessionGen.get() != gen) return@runSession
                        activeAudioLabelRef.set(audioHr)
                    },
                    onAudioWarningChanged = { warningHr ->
                        if (sessionGen.get() != gen) return@runSession
                        _state.update { it.copy(audioWarningHr = warningHr) }
                    },
                    onVideoStarted = { display ->
                        if (sessionGen.get() != gen) return@runSession
                        videoStartedFlag.set(true)
                        earlyConnectAutoRetryUsed.set(false)
                        videoActiveNow.set(true)
                        if (SpotifyWebPolicy.shouldAutoStartOnBmwConnect(
                                autoStartEnabled = prefs.autoStartSpotifyWebOnConnect,
                                isScreenMirrorMode = videoSourceMode == ProbePrefs.VideoSourceMode.SCREEN_MIRROR,
                                carPlayAudioEnabled = audioEnabled,
                            )
                        ) {
                            spotifyWebHost.startInBackground("BMW CarPlay spojen")
                        }
                        val displayLabel = "${display.width}×${display.height} @ ${display.maxFps}fps ($modePrefix)"
                        activeDisplayLabelRef.set(displayLabel)
                        val audioSuffix = activeAudioLabelRef.get()?.let { " · Zvuk: $it" } ?: ""
                        _state.update {
                            it.copy(
                                statusHeadlineHr = "✓ AKTIVNO U BMW-u! $displayLabel$audioSuffix",
                            ).updateStep(
                                STEP_CARPLAY_VIDEO,
                                StepStatus.SUCCESS,
                                "AKTIVAN · $displayLabel$audioSuffix",
                            )
                        }
                    },
                    onStatsUpdate = { framesSent, fps ->
                        if (sessionGen.get() != gen) return@runSession
                        val displayLabel = activeDisplayLabelRef.get()
                        if (displayLabel.isNotEmpty()) {
                            val audioSuffix = activeAudioLabelRef.get()?.let { " · Zvuk: $it" } ?: ""
                            _state.update {
                                it.updateStep(
                                    STEP_CARPLAY_VIDEO,
                                    StepStatus.SUCCESS,
                                    "$displayLabel$audioSuffix · ${fps} fps · $framesSent sličica",
                                )
                            }
                        }
                    },
                    onFailure = { reasonHr ->
                        if (sessionGen.get() != gen) return@runSession
                        videoActiveNow.set(false)
                        activeVideoSessionGen.compareAndSet(gen, 0L)
                        airPlayInfoSucceeded.set(false)

                        val currentNet = activeCarNetInfo.get()
                        val definiteDeadNet = CarWifiHealthPolicy.isDefiniteDeadNetworkErrorMessage(reasonHr)
                        if (currentNet != null &&
                            (definiteDeadNet || !wifiConnector.isNetworkStillAlive(currentNet.network))
                        ) {
                            logger.log(
                                "WIFI",
                                "CarPlay pokretanje palo ($reasonHr) na mrtvoj Wi-Fi mreži (${currentNet.network}) — čistim mrtvu mrežu!",
                            )
                            val invalidated = invalidateDeadCarNetwork(
                                gen = gen,
                                deadNetwork = currentNet.network,
                                reasonHr = "Izgubljen BMW Wi-Fi ($reasonHr)",
                            )
                            if (invalidated && definiteDeadNet) {
                                lastWifiConfig.get()?.let { cfg ->
                                    if (sessionGen.get() == gen && _state.value.isRunning) {
                                        beginWifiStage(gen, cfg, forceImmediate = false)
                                    }
                                }
                            }
                            return@runSession
                        }

                        val isEarlyEof = io.bimmergestalt.bmwcarplay.airplay.rtsp.RtspMessageMatching
                            .shouldAutoRetryEarlySessionError(reasonHr)
                        if (isEarlyEof &&
                            activeCarNetInfo.get() != null &&
                            earlyConnectAutoRetryUsed.compareAndSet(false, true)
                        ) {
                            logger.log(
                                "AIRPLAY-INFO",
                                "BMW je rano zatvorio RTSP ($reasonHr) dok je Wi-Fi aktivan — pokrećem 1 automatski oporavak za 2,2 s...",
                            )
                            _state.update {
                                it.copy(
                                    statusHeadlineHr = "Ponovno spajanje s BMW-om za 2 s...",
                                    audioWarningHr = null,
                                ).updateStep(STEP_CARPLAY_VIDEO, StepStatus.IN_PROGRESS, "Automatski oporavak nakon EOF...")
                            }
                            Thread(
                                Runnable eofRetry@{
                                    try {
                                        Thread.sleep(2_200L)
                                    } catch (_: InterruptedException) {
                                        return@eofRetry
                                    }
                                    val liveNet = activeCarNetInfo.get()
                                    if (liveNet != null && !wifiConnector.isNetworkStillAlive(liveNet.network)) {
                                        invalidateDeadCarNetwork(
                                            gen = gen,
                                            deadNetwork = liveNet.network,
                                            reasonHr = "BMW Wi-Fi mreža nestala tijekom 2,2s oporavka",
                                        )
                                    } else if (sessionGen.get() == gen &&
                                        _state.value.isRunning &&
                                        liveNet != null &&
                                        !airPlayInfoSucceeded.get() &&
                                        activeVideoSessionGen.get() == 0L
                                    ) {
                                        ensureAirPlayProbeRunning(gen)
                                    }
                                },
                                "carplay-eof-retry-gen$gen",
                            ).apply {
                                isDaemon = true
                                start()
                            }
                        } else {
                            logger.log("AIRPLAY-INFO", "Resetiram airPlayInfoSucceeded=false nakon greške sesije — spreman za automatsko ponovno spajanje BMW-a")
                            _state.update {
                                it.copy(
                                    statusHeadlineHr = "CarPlay video greška: $reasonHr",
                                    audioWarningHr = null,
                                ).updateStep(STEP_CARPLAY_VIDEO, StepStatus.ERROR, reasonHr)
                            }
                        }
                    },
                    onEnded = { reasonHr ->
                        if (sessionGen.get() != gen) return@runSession
                        videoActiveNow.set(false)
                        activeVideoSessionGen.compareAndSet(gen, 0L)
                        airPlayInfoSucceeded.set(false)

                        val currentNet = activeCarNetInfo.get()
                        if (currentNet != null && !wifiConnector.isNetworkStillAlive(currentNet.network)) {
                            logger.log(
                                "WIFI",
                                "Sesija prekinuta ($reasonHr) i BMW Wi-Fi mreža (${currentNet.network}) više nije živa — odmah čistim mrtvu mrežu (spremno za svježi reconnect)!",
                            )
                            invalidateDeadCarNetwork(
                                gen = gen,
                                deadNetwork = currentNet.network,
                                reasonHr = "Izgubljen BMW Wi-Fi ($reasonHr)",
                            )
                            return@runSession
                        }
                        if (CarWifiHealthPolicy.isLikelyWifiCollapseReason(reasonHr)) {
                            logger.log(
                                "WIFI",
                                "Sesija prekinuta uz mrežni prekid ($reasonHr); pratit ću živost BMW Wi-Fi mreže na sljedećem spajanju",
                            )
                        }

                        logger.log("AIRPLAY-INFO", "Resetiram airPlayInfoSucceeded=false nakon prekida sesije — spreman za automatsko ponovno spajanje BMW-a")
                        _state.update {
                            it.copy(
                                statusHeadlineHr = "CarPlay video završen: $reasonHr",
                                audioWarningHr = null,
                            ).updateStep(STEP_CARPLAY_VIDEO, StepStatus.ERROR, reasonHr)
                        }
                    },
                )
            } finally {
                // Only clear active flags if runSession returned early BEFORE video started;
                // once video is running, background threads own the lifecycle until onEnded / stop().
                if (!videoStartedFlag.get()) {
                    activeVideoSessionGen.compareAndSet(gen, 0L)
                    videoActiveNow.set(false)
                }
            }
        }, "carplay-video-session-gen$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun resolveRequiresHomeKitPairing(infoResult: AirPlayInfoClient.InfoResult): Boolean {
        val fromMdns = mdnsBrowser.currentServices().firstOrNull()?.featuresAnalysis
        if (fromMdns != null) return fromMdns.hasBit38HkPairing
        val featuresVal = infoResult.parsedRoot["features"] as? Number
        if (featuresVal != null) {
            val analysis = io.bimmergestalt.bmwcarplay.airplay.AirPlayFeatures
                .analyze("0x${featuresVal.toLong().toULong().toString(16)}")
            if (analysis != null) return analysis.hasBit38HkPairing
        }
        return true
    }

    private fun handleCarCtrlInvite(peerIp: String) {
        if (!_state.value.isRunning) return
        val gen = sessionGen.get()
        logger.log(
            "AIRPLAY-INFO",
            "BMW poslao /ctrl-int/1/connect s $peerIp — dodajem kao kandidata (:7000) i odmah okidam /info pokušaj!",
        )
        infoClient.addCandidate(peerIp, AirPlayInfoClient.DEFAULT_AIRPLAY_PORT, "BMW /ctrl-int/1/connect")
        if (activeCarNetInfo.get() != null && !airPlayInfoSucceeded.get()) {
            ensureAirPlayProbeRunning(gen)
        } else {
            infoClient.triggerImmediateRetry()
        }
    }

    private fun handleMdnsAirPlayDiscovered(service: AirPlayMdnsBrowser.DiscoveredAirPlayService) {
        if (!_state.value.isRunning) return
        val gen = sessionGen.get()
        service.featuresAnalysis?.let { analysis ->
            _state.update { it.copy(phase2VerdictHr = analysis.phase2VerdictHr()) }
        }
        for (addr in service.addresses) {
            infoClient.addCandidate(addr, service.port, "mDNS _airplay._tcp (${service.serviceName})")
        }
        if (activeCarNetInfo.get() != null && !airPlayInfoSucceeded.get()) {
            ensureAirPlayProbeRunning(gen)
        } else {
            infoClient.triggerImmediateRetry()
        }
    }

    private fun handleMdnsAirPlayLost(serviceName: String) {
        if (!_state.value.isRunning) return
        val gen = sessionGen.get()
        val carNet = activeCarNetInfo.get() ?: return
        if (!wifiConnector.isNetworkStillAlive(carNet.network)) {
            logger.log(
                "WIFI",
                "mDNS servis \"$serviceName\" nestao i BMW Wi-Fi mreža (${carNet.network}) više nije aktivna — čistim mrtvu mrežu!",
            )
            invalidateDeadCarNetwork(
                gen = gen,
                deadNetwork = carNet.network,
                reasonHr = "BMW CarPlay Wi-Fi mreža nestala (mDNS servis \"$serviceName\" izgubljen)",
            )
        }
    }

    private fun extractVerdictFromInfoOrMdns(result: AirPlayInfoClient.InfoResult): String? {
        val fromMdns = mdnsBrowser.currentServices().firstOrNull()?.featuresAnalysis?.phase2VerdictHr()
        if (fromMdns != null) return fromMdns
        val featuresVal = result.parsedRoot["features"] as? Number ?: return null
        return io.bimmergestalt.bmwcarplay.airplay.AirPlayFeatures
            .analyze("0x${featuresVal.toLong().toULong().toString(16)}")
            ?.phase2VerdictHr()
    }
}
