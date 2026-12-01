use std::net::{IpAddr, TcpListener};
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use futures_util::StreamExt;
use librespot_connect::{ConnectConfig, Spirc};
use librespot_core::authentication::Credentials;
use librespot_core::cache::Cache;
use librespot_core::config::{DeviceType, SessionConfig};
use librespot_core::session::Session;
use librespot_discovery::Discovery;
use librespot_metadata::audio::UniqueFields;
use librespot_oauth::DeviceAuthClientBuilder;
use librespot_playback::config::{Bitrate, PlayerConfig, VolumeCtrl};
use librespot_playback::mixer::{self, MixerConfig};
use librespot_playback::player::{Player, PlayerEvent};
use log::{error, info, warn};
use tokio::sync::{mpsc, oneshot};

use crate::jni_callbacks::{self, JniCallbacks};
use crate::pcm_ring::{DEFAULT_CAPACITY_BYTES, PcmRingBuffer};
use crate::sink::CarPlayPcmSink;

/// Spotify's official Desktop/Keymaster client ID — required on Android so both
/// `DeviceAuthClient` (`spotify.com/pair`) and `login5` (`StoredCredential`) succeed.
const KEYMASTER_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";

/// Official scopes requested by librespot for Spotify Connect + streaming.
const OAUTH_SCOPES: &[&str] = &[
    "app-remote-control",
    "playlist-modify",
    "playlist-modify-private",
    "playlist-modify-public",
    "playlist-read",
    "playlist-read-collaborative",
    "playlist-read-private",
    "streaming",
    "ugc-image-upload",
    "user-follow-modify",
    "user-follow-read",
    "user-library-modify",
    "user-library-read",
    "user-modify",
    "user-modify-playback-state",
    "user-modify-private",
    "user-personalized",
    "user-read-birthdate",
    "user-read-currently-playing",
    "user-read-email",
    "user-read-play-history",
    "user-read-playback-position",
    "user-read-playback-state",
    "user-read-private",
    "user-read-recently-played",
    "user-top-read",
];

const RECONNECT_RATE_LIMIT: usize = 5;
const RECONNECT_WINDOW: Duration = Duration::from_secs(60);

#[derive(Debug, Clone)]
pub struct EngineConfig {
    pub device_name: String,
    pub device_id: String,
    pub cache_dir: PathBuf,
    pub bitrate: Bitrate,
    pub enable_zeroconf: bool,
    pub zeroconf_ips: Vec<IpAddr>,
}

#[derive(Debug)]
pub enum ControlCommand {
    Play,
    Pause,
    PlayPause,
    Next,
    Prev,
    Disconnect,
    StartDevicePairLogin,
    CancelDevicePairLogin,
    Shutdown,
}

pub struct SpotifyEngine {
    ring: Arc<PcmRingBuffer>,
    cmd_tx: mpsc::UnboundedSender<ControlCommand>,
    stopped: Arc<AtomicBool>,
    shutdown_notify: Arc<tokio::sync::Notify>,
    worker_thread: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl SpotifyEngine {
    pub fn start(config: EngineConfig, callbacks: Arc<JniCallbacks>) -> Result<Self, String> {
        let ring = Arc::new(PcmRingBuffer::new(DEFAULT_CAPACITY_BYTES));
        let stopped = Arc::new(AtomicBool::new(false));
        let shutdown_notify = Arc::new(tokio::sync::Notify::new());
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();

        jni_callbacks::install_logger(Some(Arc::clone(&callbacks)));

        let ring_clone = Arc::clone(&ring);
        let stopped_clone = Arc::clone(&stopped);
        let notify_clone = Arc::clone(&shutdown_notify);
        let cb_clone = Arc::clone(&callbacks);

        let handle = std::thread::Builder::new()
            .name("librespot-engine".to_string())
            .spawn(move || {
                let rt = match tokio::runtime::Builder::new_multi_thread()
                    .worker_threads(2)
                    .enable_all()
                    .thread_name("librespot-tokio")
                    .build()
                {
                    Ok(rt) => rt,
                    Err(e) => {
                        cb_clone.on_connection_state(
                            "ERROR",
                            "",
                            &format!("Tokio runtime error: {e}"),
                        );
                        return;
                    }
                };

                rt.block_on(run_engine_loop(
                    config,
                    ring_clone,
                    cb_clone,
                    cmd_rx,
                    stopped_clone,
                    notify_clone,
                ));

                rt.shutdown_timeout(Duration::from_millis(400));
            })
            .map_err(|e| format!("Cannot spawn librespot thread: {e}"))?;

        Ok(Self {
            ring,
            cmd_tx,
            stopped,
            shutdown_notify,
            worker_thread: Mutex::new(Some(handle)),
        })
    }

    pub fn ring(&self) -> &Arc<PcmRingBuffer> {
        &self.ring
    }

    pub fn send_command(&self, cmd: ControlCommand) -> bool {
        if self.stopped.load(Ordering::Acquire) {
            return false;
        }
        self.cmd_tx.send(cmd).is_ok()
    }

    pub fn stop(&self) {
        if self.stopped.swap(true, Ordering::AcqRel) {
            return;
        }
        self.ring.close();
        self.shutdown_notify.notify_waiters();
        let _ = self.cmd_tx.send(ControlCommand::Shutdown);
        if let Ok(mut guard) = self.worker_thread.lock() {
            if let Some(handle) = guard.take() {
                let _ = handle.join();
            }
        }
        jni_callbacks::install_logger(None);
    }
}

fn pick_ephemeral_port() -> u16 {
    TcpListener::bind("0.0.0.0:0")
        .and_then(|s| s.local_addr())
        .map(|a| a.port())
        .unwrap_or(0)
}

async fn run_engine_loop(
    config: EngineConfig,
    ring: Arc<PcmRingBuffer>,
    callbacks: Arc<JniCallbacks>,
    mut cmd_rx: mpsc::UnboundedReceiver<ControlCommand>,
    stopped: Arc<AtomicBool>,
    shutdown_notify: Arc<tokio::sync::Notify>,
) {
    info!(
        "Starting embedded librespot Spotify Connect receiver '{}' (id={}..., bitrate={:?}, zeroconf={})",
        config.device_name,
        &config.device_id[..config.device_id.len().min(8)],
        config.bitrate,
        config.enable_zeroconf
    );

    // Persist reusable Spotify credentials only (omit volume_location so BMW CarPlay always starts
    // at 100% digital full-scale regardless of any quiet home speaker test).
    let cache = match Cache::new(
        Some(&config.cache_dir),
        None,
        None,
        None,
    ) {
        Ok(c) => Some(c),
        Err(e) => {
            warn!("Could not initialize Spotify credentials cache: {e}");
            None
        }
    };

    let mut session_config = SessionConfig::default();
    session_config.client_id = KEYMASTER_CLIENT_ID.to_string();
    session_config.device_id = config.device_id.clone();
    session_config.tmp_dir = config.cache_dir.clone();

    info!(
        "librespot identity: platform_os={}, client_id={}...",
        librespot_core::config::OS,
        &session_config.client_id[..session_config.client_id.len().min(8)]
    );

    let connect_config = ConnectConfig {
        name: config.device_name.clone(),
        device_type: DeviceType::Automobile,
        is_group: false,
        initial_volume: u16::MAX,
        disable_volume: false,
        volume_steps: 64,
        emit_set_queue_events: false,
    };

    let player_config = PlayerConfig {
        bitrate: config.bitrate,
        gapless: true,
        normalisation: true,
        ..PlayerConfig::default()
    };

    let mixer_config = MixerConfig {
        volume_ctrl: VolumeCtrl::Log(VolumeCtrl::DEFAULT_DB_RANGE),
        ..MixerConfig::default()
    };

    let mixer_fn = match mixer::find(None) {
        Some(f) => f,
        None => {
            callbacks.on_connection_state("ERROR", "", "SoftMixer unavailable");
            return;
        }
    };
    let mixer = match mixer_fn(mixer_config) {
        Ok(m) => m,
        Err(e) => {
            callbacks.on_connection_state("ERROR", "", &format!("SoftMixer init failed: {e}"));
            return;
        }
    };

    // Start local Zeroconf HTTP + mDNS discovery only when requested (home LAN / initial setup).
    // In BMW with stored credentials we skip local mDNS to keep BMW's 2.4 GHz CarPlay Wi-Fi clean.
    let mut discovery: Option<Discovery> = None;
    if config.enable_zeroconf {
        let zc_port = pick_ephemeral_port();
        let mut disc_builder =
            Discovery::builder(config.device_id.clone(), KEYMASTER_CLIENT_ID.to_string())
                .name(config.device_name.clone())
                .device_type(DeviceType::Automobile);
        if zc_port > 0 {
            disc_builder = disc_builder.port(zc_port);
        }
        if !config.zeroconf_ips.is_empty() {
            disc_builder = disc_builder.zeroconf_ip(config.zeroconf_ips.clone());
        }
        match disc_builder.launch() {
            Ok(d) => {
                info!(
                    "Zeroconf Discovery active on port {} (ips={:?})",
                    zc_port, config.zeroconf_ips
                );
                callbacks.on_zeroconf_state(true, i32::from(zc_port), &config.device_name);
                discovery = Some(d);
            }
            Err(e) => {
                warn!("Zeroconf Discovery unavailable ({e}) — continuing with Cloud Spotify Connect");
                callbacks.on_zeroconf_state(false, 0, &config.device_name);
            }
        }
    } else {
        info!("Zeroconf Discovery skipped (stored credentials + Cloud Spotify Connect mode)");
        callbacks.on_zeroconf_state(false, 0, &config.device_name);
    }

    let mut session = Session::new(session_config.clone(), cache.clone());
    let soft_volume = mixer.get_soft_volume();
    let ring_for_sink = Arc::clone(&ring);
    let player = Player::new(player_config, session.clone(), soft_volume, move || {
        Box::new(CarPlayPcmSink::new(Arc::clone(&ring_for_sink)))
    });

    // Spawn dedicated PlayerEvent forwarder task
    let mut player_events = player.get_player_event_channel();
    let cb_events = Arc::clone(&callbacks);
    let ring_events = Arc::clone(&ring);
    let events_task = tokio::spawn(async move {
        let mut last_title = String::new();
        let mut last_artist = String::new();
        let mut last_album = String::new();
        let mut is_playing = false;

        while let Some(ev) = player_events.recv().await {
            match ev {
                PlayerEvent::SessionConnected { user_name, .. } => {
                    info!("Spotify Connect session connected as '{user_name}'");
                    cb_events.on_connection_state("CONNECTED", &user_name, "Spojen na Spotify Connect");
                }
                PlayerEvent::SessionDisconnected { user_name, .. } => {
                    info!("Spotify Connect playback deactivated ('{user_name}') — receiver stays online");
                    is_playing = false;
                    ring_events.clear();
                    cb_events.on_playback_state(false, &last_title, &last_artist, &last_album);
                    cb_events.on_connection_state("CONNECTED", &user_name, "Spreman u Spotifyju (čeka odabir uređaja)");
                }
                PlayerEvent::TrackChanged { audio_item } => {
                    last_title = audio_item.name.clone();
                    last_artist = audio_item.unique_fields.artists_display();
                    last_album = match &audio_item.unique_fields {
                        UniqueFields::Track { album, .. } => album.clone(),
                        UniqueFields::Local { album, .. } => album.clone().unwrap_or_default(),
                        UniqueFields::Episode { show_name, .. } => show_name.clone(),
                    };
                    info!("TrackChanged: {last_artist} — {last_title}");
                    cb_events.on_playback_state(is_playing, &last_title, &last_artist, &last_album);
                }
                PlayerEvent::Playing { .. } => {
                    is_playing = true;
                    cb_events.on_playback_state(true, &last_title, &last_artist, &last_album);
                }
                PlayerEvent::Paused { .. } => {
                    is_playing = false;
                    ring_events.clear();
                    cb_events.on_playback_state(false, &last_title, &last_artist, &last_album);
                }
                PlayerEvent::Stopped { .. } => {
                    is_playing = false;
                    ring_events.clear();
                    cb_events.on_playback_state(false, &last_title, &last_artist, &last_album);
                }
                PlayerEvent::Seeked { .. } => {
                    ring_events.clear();
                }
                PlayerEvent::Unavailable { track_id, .. } => {
                    warn!("Track unavailable: {track_id:?}");
                }
                _ => {}
            }
        }
    });

    let mut last_credentials: Option<Credentials> = cache.as_ref().and_then(|c| c.credentials());
    let mut connecting = last_credentials.is_some();
    if connecting {
        callbacks.on_connection_state("CONNECTING", "", "Spajam se sa spremljenim Spotify podacima...");
    } else if discovery.is_some() {
        callbacks.on_connection_state(
            "DISCOVERABLE",
            "",
            "Čekam povezivanje (Poveži Spotify račun ili odaberi u Spotify aplikaciji)",
        );
    } else {
        callbacks.on_connection_state(
            "WAITING_PAIR",
            "",
            "Klikni 'Poveži Spotify račun' za jednokratnu prijavu",
        );
    }

    let mut spirc: Option<Spirc> = None;
    let mut spirc_task: Option<Pin<Box<dyn std::future::Future<Output = ()> + Send>>> = None;
    let mut auto_connect_times: Vec<Instant> = Vec::new();
    let mut reconnect_at: Option<tokio::time::Instant> = None;

    let (pair_creds_tx, mut pair_creds_rx) = mpsc::unbounded_channel::<Credentials>();
    let mut pair_cancel_tx: Option<oneshot::Sender<()>> = None;

    loop {
        if stopped.load(Ordering::Acquire) {
            break;
        }

        tokio::select! {
            cmd = cmd_rx.recv() => {
                match cmd {
                    Some(ControlCommand::Play) => {
                        if let Some(ref s) = spirc { let _ = s.play(); }
                    }
                    Some(ControlCommand::Pause) => {
                        if let Some(ref s) = spirc { let _ = s.pause(); }
                        ring.clear();
                    }
                    Some(ControlCommand::PlayPause) => {
                        if let Some(ref s) = spirc { let _ = s.play_pause(); }
                    }
                    Some(ControlCommand::Next) => {
                        if let Some(ref s) = spirc { let _ = s.next(); }
                    }
                    Some(ControlCommand::Prev) => {
                        if let Some(ref s) = spirc { let _ = s.prev(); }
                    }
                    Some(ControlCommand::Disconnect) => {
                        if let Some(ref s) = spirc { let _ = s.disconnect(true); }
                        ring.clear();
                    }
                    Some(ControlCommand::StartDevicePairLogin) => {
                        if let Some(cancel) = pair_cancel_tx.take() {
                            let _ = cancel.send(());
                        }
                        let (cancel_tx, cancel_rx) = oneshot::channel();
                        pair_cancel_tx = Some(cancel_tx);
                        let cb_pair = Arc::clone(&callbacks);
                        let tx_pair = pair_creds_tx.clone();
                        tokio::spawn(async move {
                            run_device_pair_flow(cb_pair, tx_pair, cancel_rx).await;
                        });
                    }
                    Some(ControlCommand::CancelDevicePairLogin) => {
                        if let Some(cancel) = pair_cancel_tx.take() {
                            let _ = cancel.send(());
                        }
                    }
                    Some(ControlCommand::Shutdown) | None => {
                        break;
                    }
                }
            }

            paired_creds = pair_creds_rx.recv() => {
                if let Some(creds) = paired_creds {
                    info!("Received credentials from Device Authorization flow — connecting Spirc");
                    pair_cancel_tx = None;
                    last_credentials = Some(creds);
                    auto_connect_times.clear();
                    reconnect_at = None;
                    shutdown_spirc(&mut spirc, &mut spirc_task, &mut session).await;
                    connecting = true;
                }
            }

            disc_creds = async {
                match discovery.as_mut() {
                    Some(d) => d.next().await,
                    None => std::future::pending().await,
                }
            } => {
                match disc_creds {
                    Some(creds) => {
                        info!("Received Zeroconf Spotify Connect credentials for '{}'", creds.username.as_deref().unwrap_or("?"));
                        last_credentials = Some(creds);
                        auto_connect_times.clear();
                        reconnect_at = None;
                        shutdown_spirc(&mut spirc, &mut spirc_task, &mut session).await;
                        connecting = true;
                    }
                    None => {
                        warn!("Zeroconf discovery stream ended — continuing without local mDNS");
                        discovery = None;
                        callbacks.on_zeroconf_state(false, 0, &config.device_name);
                    }
                }
            }

            _ = async {
                if let Some(deadline) = reconnect_at {
                    tokio::time::sleep_until(deadline).await;
                } else {
                    std::future::pending::<()>().await;
                }
            } => {
                reconnect_at = None;
                if last_credentials.is_some() {
                    connecting = true;
                }
            }

            _ = shutdown_notify.notified() => {
                break;
            }

            _ = async {}, if connecting && last_credentials.is_some() && reconnect_at.is_none() => {
                connecting = false;
                if session.is_invalid() {
                    session = Session::new(session_config.clone(), cache.clone());
                    player.set_session(session.clone());
                }

                let creds = last_credentials.clone().unwrap_or_default();
                callbacks.on_connection_state("CONNECTING", "", "Autentifikacija na Spotify Connect...");

                let connect_result = tokio::select! {
                    _ = shutdown_notify.notified() => {
                        info!("Shutdown requested while connecting to Spotify — aborting immediately");
                        if !session.is_invalid() {
                            session.shutdown();
                        }
                        break;
                    }
                    res = tokio::time::timeout(
                        Duration::from_secs(20),
                        Spirc::new(
                            connect_config.clone(),
                            session.clone(),
                            creds,
                            player.clone(),
                            mixer.clone(),
                        ),
                    ) => res,
                };

                match connect_result {
                    Ok(Ok((spirc_, spirc_task_))) => {
                        let user = session.username();
                        // Refresh in-memory credentials from persistent cache so future reconnects
                        // (e.g. after 60+ min driving through a 5G tunnel) use reusable stored
                        // credentials instead of a short-lived one-time OAuth access token.
                        if let Some(reusable) = cache.as_ref().and_then(|c| c.credentials()) {
                            last_credentials = Some(reusable);
                        }
                        info!("Spirc initialized! Device '{}' visible in Spotify as user '{}'", config.device_name, user);
                        spirc = Some(spirc_);
                        spirc_task = Some(Box::pin(spirc_task_));
                        callbacks.on_connection_state(
                            "CONNECTED",
                            &user,
                            &format!("Vidljiv u Spotifyju kao \"{}\"", config.device_name),
                        );
                    }
                    Ok(Err(e)) => {
                        let msg = format!("{e}");
                        error!("Spirc initialization failed: {msg}");
                        session.shutdown();
                        callbacks.on_connection_state(
                            "ERROR",
                            "",
                            &format!("Spajanje na Spotify nije uspjelo: {msg}"),
                        );
                        // Avoid tight loop if credentials were rejected/revoked
                        let is_auth_err = msg.contains("INVALID_CREDENTIALS")
                            || msg.contains("BadCredentials")
                            || msg.contains("401");
                        if !is_auth_err {
                            auto_connect_times.retain(|&t| t.elapsed() < RECONNECT_WINDOW);
                            if auto_connect_times.len() < RECONNECT_RATE_LIMIT {
                                auto_connect_times.push(Instant::now());
                                reconnect_at = Some(tokio::time::Instant::now() + Duration::from_secs(5));
                            }
                        }
                    }
                    Err(_) => {
                        error!("Spirc initialization timed out after 20s");
                        session.shutdown();
                        callbacks.on_connection_state(
                            "ERROR",
                            "",
                            "Spajanje na Spotify isteklo (nema interneta / slab 5G) — pokušavam ponovno...",
                        );
                        auto_connect_times.retain(|&t| t.elapsed() < RECONNECT_WINDOW);
                        if auto_connect_times.len() < RECONNECT_RATE_LIMIT {
                            auto_connect_times.push(Instant::now());
                            reconnect_at = Some(tokio::time::Instant::now() + Duration::from_secs(5));
                        }
                    }
                }
            }

            _ = async {
                if let Some(task) = spirc_task.as_mut() {
                    task.await;
                } else {
                    std::future::pending::<()>().await;
                }
            } => {
                spirc_task = None;
                spirc = None;
                ring.clear();
                warn!("Spirc task ended — checking auto-reconnect");
                auto_connect_times.retain(|&t| t.elapsed() < RECONNECT_WINDOW);
                if let Some(reusable) = cache.as_ref().and_then(|c| c.credentials()) {
                    last_credentials = Some(reusable);
                }
                if last_credentials.is_some() && auto_connect_times.len() < RECONNECT_RATE_LIMIT {
                    auto_connect_times.push(Instant::now());
                    if !session.is_invalid() {
                        session.shutdown();
                    }
                    reconnect_at = Some(tokio::time::Instant::now() + Duration::from_secs(3));
                    callbacks.on_connection_state("CONNECTING", "", "Ponovno spajanje na Spotify Connect...");
                } else {
                    callbacks.on_connection_state("DISCONNECTED", "", "Spotify Connect odspojen");
                }
            }
        }
    }

    info!("Shutting down embedded librespot Spotify Connect receiver...");
    if let Some(cancel) = pair_cancel_tx.take() {
        let _ = cancel.send(());
    }
    ring.close();
    if let Some(s) = spirc.take() {
        let _ = s.shutdown();
    }
    if let Some(task) = spirc_task.take() {
        let _ = tokio::time::timeout(Duration::from_millis(350), task).await;
    }
    if !session.is_invalid() {
        session.shutdown();
    }
    if let Some(d) = discovery.take() {
        let _ = tokio::time::timeout(Duration::from_millis(300), d.shutdown()).await;
    }
    callbacks.on_zeroconf_state(false, 0, &config.device_name);
    events_task.abort();
    callbacks.on_connection_state("STOPPED", "", "Spotify Connect zaustavljen");
}

async fn shutdown_spirc(
    spirc: &mut Option<Spirc>,
    spirc_task: &mut Option<Pin<Box<dyn std::future::Future<Output = ()> + Send>>>,
    session: &mut Session,
) {
    if let Some(s) = spirc.take() {
        let _ = s.shutdown();
    }
    if let Some(task) = spirc_task.take() {
        tokio::spawn(async move {
            let _ = tokio::time::timeout(Duration::from_secs(2), task).await;
        });
    }
    if !session.is_invalid() {
        session.shutdown();
    }
}

async fn run_device_pair_flow(
    callbacks: Arc<JniCallbacks>,
    creds_tx: mpsc::UnboundedSender<Credentials>,
    cancel_rx: oneshot::Receiver<()>,
) {
    let client = match DeviceAuthClientBuilder::new(KEYMASTER_CLIENT_ID, OAUTH_SCOPES.to_vec()).build() {
        Ok(c) => c,
        Err(e) => {
            callbacks.on_device_auth_result(false, &format!("Greška inicijalizacije prijave: {e}"));
            return;
        }
    };

    callbacks.on_connection_state("WAITING_PAIR", "", "Tražim kod za spotify.com/pair...");
    let auth = match client.request_device_code_async().await {
        Ok(a) => a,
        Err(e) => {
            callbacks.on_device_auth_result(false, &format!("Ne mogu dohvatiti kod za uparivanje: {e}"));
            return;
        }
    };

    let url = auth.url().to_string();
    let code = auth.user_code().to_string();
    info!("Device authorization code ready: {code} ({url})");
    callbacks.on_device_auth_prompt(&url, &code);

    tokio::select! {
        _ = cancel_rx => {
            info!("Device authorization flow cancelled");
            callbacks.on_device_auth_result(false, "Prijava otkazana");
        }
        res = client.poll_for_token_async(&auth) => {
            match res {
                Ok(token) => {
                    info!("Device authorization succeeded! Handing token to Spotify Connect engine.");
                    let creds = Credentials::with_access_token(token.access_token);
                    let _ = creds_tx.send(creds);
                    callbacks.on_device_auth_result(true, "Spotify račun uspješno povezan!");
                }
                Err(e) => {
                    warn!("Device authorization failed: {e}");
                    callbacks.on_device_auth_result(false, &format!("Prijava nije dovršena: {e}"));
                }
            }
        }
    }
}
