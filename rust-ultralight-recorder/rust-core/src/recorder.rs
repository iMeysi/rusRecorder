use crate::ffi::*;
use std::ffi::{c_char, c_int, c_void, CStr};
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicIsize, AtomicUsize, Ordering};
use std::sync::{Condvar, Mutex};
use std::time::Duration;

pub struct RecorderConfig {
    pub fd: i32,
    pub width: i32,
    pub height: i32,
    pub bitrate: i32,
    pub fps: i32,
    pub use_hevc: bool,
}

struct AsyncContext {
    muxer: *mut AMediaMuxer,
    track_idx: AtomicIsize,
    muxer_started: AtomicBool,
    samples_written: AtomicUsize,
    thread_niced: AtomicBool,
    done_lock: Mutex<bool>,
    done_cvar: Condvar,
}

impl AsyncContext {
    #[inline]
    fn ensure_low_priority(&self) {
        if !self.thread_niced.swap(true, Ordering::Relaxed) {
            // Shift callback thread to nice +10 so Android schedules it on efficiency (LITTLE) cores
            unsafe {
                setpriority(PRIO_PROCESS, 0, 10);
            }
        }
    }

    fn signal_done(&self) {
        if let Ok(mut done) = self.done_lock.lock() {
            *done = true;
            self.done_cvar.notify_all();
        }
    }
}

pub struct ActiveRecorder {
    codec: *mut AMediaCodec,
    window: *mut ANativeWindow,
    ctx_ptr: *mut AsyncContext,
}

unsafe impl Send for ActiveRecorder {}

impl ActiveRecorder {
    pub fn start(cfg: RecorderConfig) -> Option<(Self, *mut ANativeWindow)> {
        // Align dimensions to multiples of 16 for strict MediaTek / Qualcomm VPU compatibility
        let aligned_w = (cfg.width & !15).max(16);
        let aligned_h = (cfg.height & !15).max(16);

        unsafe {
            let muxer = AMediaMuxer_new(cfg.fd, OUTPUT_FORMAT_MPEG_4);
            if muxer.is_null() {
                return None;
            }

            let ctx_ptr = Box::into_raw(Box::new(AsyncContext {
                muxer,
                track_idx: AtomicIsize::new(-1),
                muxer_started: AtomicBool::new(false),
                samples_written: AtomicUsize::new(0),
                thread_niced: AtomicBool::new(false),
                done_lock: Mutex::new(false),
                done_cvar: Condvar::new(),
            }));

            let attempts: [(&CStr, bool); 3] = if cfg.use_hevc {
                [
                    (c"video/hevc", true),
                    (c"video/hevc", false),
                    (c"video/avc", false),
                ]
            } else {
                [
                    (c"video/avc", true),
                    (c"video/avc", false),
                    (c"video/avc", false),
                ]
            };

            let mut initialized: Option<(*mut AMediaCodec, *mut ANativeWindow)> = None;
            for (idx, &(mime, tuned)) in attempts.iter().enumerate() {
                if !cfg.use_hevc && idx == 2 {
                    break;
                }
                if let Some(pair) =
                    try_init_codec(mime, &cfg, aligned_w, aligned_h, ctx_ptr, tuned)
                {
                    initialized = Some(pair);
                    break;
                }
            }

            match initialized {
                Some((codec, window)) => Some((
                    Self {
                        codec,
                        window,
                        ctx_ptr,
                    },
                    window,
                )),
                None => {
                    drop(Box::from_raw(ctx_ptr));
                    AMediaMuxer_delete(muxer);
                    None
                }
            }
        }
    }

    /// Stops recording cleanly and returns true if a valid video with >= 1 frame was written.
    pub fn stop(self) -> bool {
        unsafe {
            AMediaCodec_signalEndOfInputStream(self.codec);

            // Wait passively (0% CPU) for EOS or up to 1.5s if screen was completely static
            let ctx = &*self.ctx_ptr;
            if let Ok(guard) = ctx.done_lock.lock() {
                if !*guard {
                    let _ = ctx
                        .done_cvar
                        .wait_timeout(guard, Duration::from_millis(1500));
                }
            }

            // Stop & delete codec BEFORE freeing ctx_ptr to guarantee zero in-flight callbacks
            AMediaCodec_stop(self.codec);
            AMediaCodec_delete(self.codec);

            let owned_ctx = Box::from_raw(self.ctx_ptr);
            let started = owned_ctx.muxer_started.load(Ordering::Acquire);
            let samples = owned_ctx.samples_written.load(Ordering::Acquire);
            let mut saved_ok = false;

            if started && samples > 0 {
                saved_ok = AMediaMuxer_stop(owned_ctx.muxer) == 0;
            }
            AMediaMuxer_delete(owned_ctx.muxer);
            ANativeWindow_release(self.window);
            saved_ok
        }
    }
}

unsafe fn try_init_codec(
    mime: &CStr,
    cfg: &RecorderConfig,
    width: i32,
    height: i32,
    ctx_ptr: *mut AsyncContext,
    tuned: bool,
) -> Option<(*mut AMediaCodec, *mut ANativeWindow)> {
    let codec = AMediaCodec_createEncoderByType(mime.as_ptr());
    if codec.is_null() {
        return None;
    }

    let cb = AMediaCodecOnAsyncNotifyCallback {
        on_async_input_available: None,
        on_async_output_available: Some(on_output_available),
        on_async_format_changed: Some(on_format_changed),
        on_async_error: Some(on_codec_error),
    };

    if AMediaCodec_setAsyncNotifyCallback(codec, cb, ctx_ptr as *mut c_void) != 0 {
        AMediaCodec_delete(codec);
        return None;
    }

    let format = AMediaFormat_new();
    AMediaFormat_setString(format, c"mime".as_ptr(), mime.as_ptr());
    AMediaFormat_setInt32(format, c"width".as_ptr(), width);
    AMediaFormat_setInt32(format, c"height".as_ptr(), height);
    AMediaFormat_setInt32(format, c"bitrate".as_ptr(), cfg.bitrate);
    AMediaFormat_setInt32(format, c"frame-rate".as_ptr(), cfg.fps);
    AMediaFormat_setInt32(format, c"i-frame-interval".as_ptr(), if tuned { 5 } else { 2 });
    AMediaFormat_setInt32(format, c"color-format".as_ptr(), COLOR_FORMAT_SURFACE);

    if tuned {
        AMediaFormat_setInt32(format, c"bitrate-mode".as_ptr(), BITRATE_MODE_VBR);
        AMediaFormat_setFloat(format, c"max-fps-to-encoder".as_ptr(), cfg.fps as f32);
        AMediaFormat_setInt32(format, c"max-bframes".as_ptr(), 0);
        AMediaFormat_setInt32(format, c"priority".as_ptr(), 1);
    }

    let cfg_status = AMediaCodec_configure(
        codec,
        format,
        ptr::null_mut(),
        ptr::null_mut(),
        CONFIGURE_FLAG_ENCODE,
    );
    AMediaFormat_delete(format);

    if cfg_status != 0 {
        AMediaCodec_delete(codec);
        return None;
    }

    let mut window: *mut ANativeWindow = ptr::null_mut();
    if AMediaCodec_createInputSurface(codec, &mut window) != 0 || window.is_null() {
        AMediaCodec_delete(codec);
        return None;
    }

    if AMediaCodec_start(codec) != 0 {
        AMediaCodec_delete(codec);
        ANativeWindow_release(window);
        return None;
    }

    Some((codec, window))
}

unsafe extern "C" fn on_format_changed(
    _codec: *mut AMediaCodec,
    userdata: *mut c_void,
    format: *mut AMediaFormat,
) {
    let ctx = &*(userdata as *const AsyncContext);
    ctx.ensure_low_priority();

    if !ctx.muxer_started.load(Ordering::Acquire) && !format.is_null() {
        let track = AMediaMuxer_addTrack(ctx.muxer, format);
        if track >= 0 && AMediaMuxer_start(ctx.muxer) == 0 {
            ctx.track_idx.store(track, Ordering::Release);
            ctx.muxer_started.store(true, Ordering::Release);
        }
    }
}

unsafe extern "C" fn on_output_available(
    codec: *mut AMediaCodec,
    userdata: *mut c_void,
    index: i32,
    info: *mut AMediaCodecBufferInfo,
) {
    let ctx = &*(userdata as *const AsyncContext);
    ctx.ensure_low_priority();

    if index < 0 || info.is_null() {
        return;
    }

    let buf_info = *info;
    let idx = index as usize;
    let is_config = (buf_info.flags & BUFFER_FLAG_CODEC_CONFIG) != 0;

    if !is_config && buf_info.size > 0 && ctx.muxer_started.load(Ordering::Acquire) {
        let mut out_size: usize = 0;
        let buf_ptr = AMediaCodec_getOutputBuffer(codec, idx, &mut out_size);
        if !buf_ptr.is_null() {
            let track = ctx.track_idx.load(Ordering::Acquire) as usize;
            if AMediaMuxer_writeSampleData(ctx.muxer, track, buf_ptr, &buf_info) == 0 {
                ctx.samples_written.fetch_add(1, Ordering::Relaxed);
            }
        }
    }

    AMediaCodec_releaseOutputBuffer(codec, idx, false);

    if (buf_info.flags & BUFFER_FLAG_END_OF_STREAM) != 0 {
        ctx.signal_done();
    }
}

unsafe extern "C" fn on_codec_error(
    _codec: *mut AMediaCodec,
    userdata: *mut c_void,
    _error: c_int,
    _action_code: i32,
    _detail: *const c_char,
) {
    let ctx = &*(userdata as *const AsyncContext);
    ctx.signal_done();
}
