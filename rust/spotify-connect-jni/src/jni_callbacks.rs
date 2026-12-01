use std::sync::{Arc, OnceLock, RwLock};

use jni::objects::{GlobalRef, JValue};
use jni::JavaVM;
use log::{Level, LevelFilter, Log, Metadata, Record};

/// Thread-safe JNI callback dispatcher bridging Rust `librespot` events & logs into
/// Kotlin's `io.bimmergestalt.bmwcarplay.spotify.SpotifyNativeBridge.Callback`.
pub struct JniCallbacks {
    vm: JavaVM,
    callback: GlobalRef,
}

impl JniCallbacks {
    pub fn new(vm: JavaVM, callback: GlobalRef) -> Self {
        Self { vm, callback }
    }

    pub fn on_log(&self, level: &str, message: &str) {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let j_lvl = env.new_string(level)?;
            let j_msg = env.new_string(message)?;
            let _ = env.call_method(
                self.callback.as_obj(),
                "onNativeLog",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&j_lvl), JValue::Object(&j_msg)],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok(())
        });
    }

    pub fn on_connection_state(&self, state: &str, username: &str, detail: &str) {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let j_state = env.new_string(state)?;
            let j_user = env.new_string(username)?;
            let j_detail = env.new_string(detail)?;
            let _ = env.call_method(
                self.callback.as_obj(),
                "onConnectionStateChanged",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                &[
                    JValue::Object(&j_state),
                    JValue::Object(&j_user),
                    JValue::Object(&j_detail),
                ],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok(())
        });
    }

    pub fn on_playback_state(&self, playing: bool, title: &str, artist: &str, album: &str) {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let j_title = env.new_string(title)?;
            let j_artist = env.new_string(artist)?;
            let j_album = env.new_string(album)?;
            let _ = env.call_method(
                self.callback.as_obj(),
                "onPlaybackStateChanged",
                "(ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                &[
                    JValue::Bool(u8::from(playing)),
                    JValue::Object(&j_title),
                    JValue::Object(&j_artist),
                    JValue::Object(&j_album),
                ],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok(())
        });
    }

    pub fn on_zeroconf_state(&self, active: bool, port: i32, device_name: &str) {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let j_name = env.new_string(device_name)?;
            let _ = env.call_method(
                self.callback.as_obj(),
                "onZeroconfStateChanged",
                "(ZILjava/lang/String;)V",
                &[
                    JValue::Bool(u8::from(active)),
                    JValue::Int(port),
                    JValue::Object(&j_name),
                ],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok(())
        });
    }

    pub fn on_device_auth_prompt(&self, verification_url: &str, user_code: &str) {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let j_url = env.new_string(verification_url)?;
            let j_code = env.new_string(user_code)?;
            let _ = env.call_method(
                self.callback.as_obj(),
                "onDeviceAuthPrompt",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&j_url), JValue::Object(&j_code)],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok(())
        });
    }

    pub fn on_device_auth_result(&self, success: bool, message: &str) {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let j_msg = env.new_string(message)?;
            let _ = env.call_method(
                self.callback.as_obj(),
                "onDeviceAuthResult",
                "(ZLjava/lang/String;)V",
                &[JValue::Bool(u8::from(success)), JValue::Object(&j_msg)],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok(())
        });
    }
}

static ACTIVE_LOGGER_TARGET: OnceLock<RwLock<Option<Arc<JniCallbacks>>>> = OnceLock::new();
static LOGGER_INSTALLED: OnceLock<()> = OnceLock::new();

struct AndroidBridgeLogger;

impl Log for AndroidBridgeLogger {
    fn enabled(&self, metadata: &Metadata) -> bool {
        let target = metadata.target();
        if target.starts_with("bmw_spotify_connect") {
            metadata.level() <= Level::Info
        } else if target.starts_with("librespot") {
            metadata.level() <= Level::Info
        } else {
            metadata.level() <= Level::Warn
        }
    }

    fn log(&self, record: &Record) {
        if !self.enabled(record.metadata()) {
            return;
        }
        let Some(lock) = ACTIVE_LOGGER_TARGET.get() else {
            return;
        };
        let cb = lock.read().ok().and_then(|g| g.clone());
        if let Some(cb) = cb {
            let level = match record.level() {
                Level::Error => "ERR",
                Level::Warn => "WARN",
                Level::Info => "INFO",
                Level::Debug => "DBG",
                Level::Trace => "TRC",
            };
            let msg = format!("[{}] {}", record.target(), record.args());
            cb.on_log(level, &msg);
        }
    }

    fn flush(&self) {}
}

static LOGGER_INSTANCE: AndroidBridgeLogger = AndroidBridgeLogger;

pub fn install_logger(callbacks: Option<Arc<JniCallbacks>>) {
    let lock = ACTIVE_LOGGER_TARGET.get_or_init(|| RwLock::new(None));
    if let Ok(mut guard) = lock.write() {
        *guard = callbacks;
    }
    LOGGER_INSTALLED.get_or_init(|| {
        let _ = log::set_logger(&LOGGER_INSTANCE);
        log::set_max_level(LevelFilter::Info);
    });
}
