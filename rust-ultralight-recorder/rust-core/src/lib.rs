mod ffi;
mod recorder;

use ffi::{ANativeWindow_toSurface, JObject, JniEnvPtr};
use recorder::{ActiveRecorder, RecorderConfig};
use std::ptr;
use std::sync::{Mutex, OnceLock};

static RECORDER: OnceLock<Mutex<Option<ActiveRecorder>>> = OnceLock::new();

fn state() -> &'static Mutex<Option<ActiveRecorder>> {
    RECORDER.get_or_init(|| Mutex::new(None))
}

#[no_mangle]
pub extern "system" fn Java_com_rustrec_NativeRecorder_nativeStart(
    env: JniEnvPtr,
    _class: JObject,
    fd: i32,
    width: i32,
    height: i32,
    bitrate: i32,
    fps: i32,
    use_hevc: u8,
    audio_fd: i32,
    audio_sample_rate: i32,
    audio_channels: i32,
    audio_bitrate: i32,
) -> JObject {
    let mut guard = match state().lock() {
        Ok(g) => g,
        Err(_) => return ptr::null_mut(),
    };
    if guard.is_some() {
        return ptr::null_mut();
    }

    let cfg = RecorderConfig {
        fd,
        width,
        height,
        bitrate,
        fps,
        use_hevc: use_hevc != 0,
        audio_fd,
        audio_sample_rate,
        audio_channels,
        audio_bitrate,
    };

    match ActiveRecorder::start(cfg) {
        Some((rec, window)) => {
            let surface = unsafe { ANativeWindow_toSurface(env, window) };
            *guard = Some(rec);
            surface
        }
        None => ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_rustrec_NativeRecorder_nativeStop(
    _env: JniEnvPtr,
    _class: JObject,
) -> i32 {
    let active = match state().lock() {
        Ok(mut g) => g.take(),
        Err(_) => None,
    };
    match active {
        Some(rec) => rec.stop(),
        None => 0,
    }
}
