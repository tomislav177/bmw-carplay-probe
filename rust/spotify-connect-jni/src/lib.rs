mod engine;
mod jni_callbacks;
mod pcm_ring;
mod sink;

use std::net::IpAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use librespot_playback::config::Bitrate;
use sha1::{Digest, Sha1};

use crate::engine::{ControlCommand, EngineConfig, SpotifyEngine};
use crate::jni_callbacks::JniCallbacks;

static ENGINE_SLOT: OnceLock<Mutex<Option<SpotifyEngine>>> = OnceLock::new();

fn engine_slot() -> &'static Mutex<Option<SpotifyEngine>> {
    ENGINE_SLOT.get_or_init(|| Mutex::new(None))
}

fn read_jstring(env: &mut JNIEnv<'_>, s: JString<'_>) -> String {
    env.get_string(&s)
        .map(|js| js.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn normalize_device_id(raw: &str, fallback_name: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.len() == 40 && trimmed.bytes().all(|b| b.is_ascii_hexdigit()) {
        return trimmed.to_ascii_lowercase();
    }
    let seed = if trimmed.is_empty() { fallback_name } else { trimmed };
    let digest = Sha1::digest(seed.as_bytes());
    hex::encode(digest)
}

fn parse_bitrate(kbps: i32) -> Bitrate {
    match kbps {
        96 => Bitrate::Bitrate96,
        160 => Bitrate::Bitrate160,
        _ => Bitrate::Bitrate320,
    }
}

fn parse_ips(csv: &str) -> Vec<IpAddr> {
    csv.split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .filter_map(|s| s.parse::<IpAddr>().ok())
        .collect()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    j_device_name: JString<'_>,
    j_device_id: JString<'_>,
    j_cache_dir: JString<'_>,
    bitrate_kbps: jint,
    enable_zeroconf: jboolean,
    j_zeroconf_ips_csv: JString<'_>,
    callback_obj: JObject<'_>,
) -> jboolean {
    let device_name = read_jstring(&mut env, j_device_name);
    let effective_name = if device_name.trim().is_empty() {
        "CarPlay Audio".to_string()
    } else {
        device_name.trim().to_string()
    };
    let raw_id = read_jstring(&mut env, j_device_id);
    let device_id = normalize_device_id(&raw_id, &effective_name);
    let cache_dir = PathBuf::from(read_jstring(&mut env, j_cache_dir));
    let ips_csv = read_jstring(&mut env, j_zeroconf_ips_csv);
    let zeroconf_ips = parse_ips(&ips_csv);

    let Ok(vm) = env.get_java_vm() else {
        return JNI_FALSE;
    };
    let Ok(global_cb) = env.new_global_ref(callback_obj) else {
        return JNI_FALSE;
    };
    let callbacks = Arc::new(JniCallbacks::new(vm, global_cb));

    // Stop any previous engine cleanly before launching a new one
    {
        let mut guard = match engine_slot().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if let Some(prev) = guard.take() {
            prev.stop();
        }
    }

    let cfg = EngineConfig {
        device_name: effective_name,
        device_id,
        cache_dir,
        bitrate: parse_bitrate(bitrate_kbps),
        enable_zeroconf: enable_zeroconf != JNI_FALSE,
        zeroconf_ips,
    };

    match SpotifyEngine::start(cfg, callbacks) {
        Ok(engine) => {
            let mut guard = match engine_slot().lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            *guard = Some(engine);
            JNI_TRUE
        }
        Err(_) => JNI_FALSE,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeStop(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let engine = {
        let mut guard = match engine_slot().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        guard.take()
    };
    if let Some(e) = engine {
        e.stop();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeStartDevicePairLogin(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    let guard = match engine_slot().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    if let Some(ref engine) = *guard {
        if engine.send_command(ControlCommand::StartDevicePairLogin) {
            return JNI_TRUE;
        }
    }
    JNI_FALSE
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeCancelDevicePairLogin(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let guard = match engine_slot().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    if let Some(ref engine) = *guard {
        engine.send_command(ControlCommand::CancelDevicePairLogin);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeSendCommand(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    j_cmd: JString<'_>,
) -> jboolean {
    let cmd_str = read_jstring(&mut env, j_cmd);
    let cmd = match cmd_str.as_str() {
        "play" => ControlCommand::Play,
        "pause" => ControlCommand::Pause,
        "play_pause" => ControlCommand::PlayPause,
        "next" => ControlCommand::Next,
        "prev" => ControlCommand::Prev,
        "disconnect" => ControlCommand::Disconnect,
        _ => return JNI_FALSE,
    };
    let guard = match engine_slot().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    if let Some(ref engine) = *guard {
        if engine.send_command(cmd) {
            return JNI_TRUE;
        }
    }
    JNI_FALSE
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeSetConsumerActive(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    active: jboolean,
) {
    let guard = match engine_slot().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    if let Some(ref engine) = *guard {
        engine.ring().set_consumer_active(active != JNI_FALSE);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeClearPcmBuffer(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let guard = match engine_slot().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    if let Some(ref engine) = *guard {
        engine.ring().clear();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeBufferedBytes(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    let guard = match engine_slot().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard
        .as_ref()
        .map(|e| e.ring().buffered_bytes() as jint)
        .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeReadPcm(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    dest: JByteArray<'_>,
    offset: jint,
    length: jint,
) -> jint {
    if offset < 0 || length <= 0 {
        return 0;
    }
    let ring = {
        let guard = match engine_slot().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        match guard.as_ref() {
            Some(e) => Arc::clone(e.ring()),
            None => return 0,
        }
    };

    let req_len = (length as usize).min(32_768);
    if req_len <= 8_192 {
        let mut stack_buf = [0u8; 8_192];
        let n = ring.read_available(&mut stack_buf[..req_len]);
        if n == 0 {
            return 0;
        }
        // SAFETY: slice of initialized u8 reinterpreted as i8 for JNI set_byte_array_region
        let signed: &[i8] = unsafe { std::slice::from_raw_parts(stack_buf.as_ptr() as *const i8, n) };
        return match env.set_byte_array_region(&dest, offset, signed) {
            Ok(()) => n as jint,
            Err(_) => 0,
        };
    }

    let mut temp = vec![0u8; req_len];
    let n = ring.read_available(&mut temp);
    if n == 0 {
        return 0;
    }
    // SAFETY: slice of initialized u8 reinterpreted as i8 for JNI set_byte_array_region
    let signed: &[i8] = unsafe { std::slice::from_raw_parts(temp.as_ptr() as *const i8, n) };
    match env.set_byte_array_region(&dest, offset, signed) {
        Ok(()) => n as jint,
        Err(_) => 0,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeClearCredentials(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    j_cache_dir: JString<'_>,
) -> jboolean {
    let dir = PathBuf::from(read_jstring(&mut env, j_cache_dir));
    let cred_file = dir.join("credentials.json");
    if cred_file.exists() {
        if std::fs::remove_file(&cred_file).is_err() {
            return JNI_FALSE;
        }
    }
    JNI_TRUE
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_bimmergestalt_bmwcarplay_spotify_SpotifyNativeBridge_nativeHasStoredCredentials(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    j_cache_dir: JString<'_>,
) -> jboolean {
    let dir = PathBuf::from(read_jstring(&mut env, j_cache_dir));
    if dir.join("credentials.json").exists() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}
