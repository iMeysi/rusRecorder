use crate::ffi::*;
use std::ffi::{c_char, c_int, c_void, CStr};
use std::ptr;
use std::slice;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicIsize, AtomicUsize, Ordering};
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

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
    format_pending: AtomicBool,
    samples_written: AtomicUsize,
    dropped_pre_keyframe: AtomicUsize,
    start_instant: Instant,
    first_raw_pts_us: AtomicI64,
    last_written_pts_us: AtomicI64,
    saved_csd: Mutex<Option<Vec<u8>>>,
    codec_errored: AtomicBool,
    last_error_code: AtomicI32,
    stopping: AtomicBool,
    thread_niced: AtomicBool,
    done_lock: Mutex<bool>,
    done_cvar: Condvar,
}

impl AsyncContext {
    #[inline]
    fn ensure_low_priority(&self) {
        if !self.thread_niced.swap(true, Ordering::Relaxed) {
            // Schedule NDK callback thread on efficiency (LITTLE) cores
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

    unsafe fn start_muxer_with_format(&self, format: *mut AMediaFormat) -> bool {
        if self.muxer_started.load(Ordering::Acquire) || format.is_null() {
            return self.muxer_started.load(Ordering::Acquire);
        }

        // Verify csd-0 (SPS/PPS) exists; if missing and we captured a config buffer, inject it
        let mut csd_ptr: *mut c_void = ptr::null_mut();
        let mut csd_size: usize = 0;
        let has_csd = AMediaFormat_getBuffer(
            format,
            c"csd-0".as_ptr(),
            &mut csd_ptr,
            &mut csd_size,
        ) && !csd_ptr.is_null()
            && csd_size > 0;

        if !has_csd {
            if let Ok(guard) = self.saved_csd.lock() {
                if let Some(ref bytes) = *guard {
                    if !bytes.is_empty() {
                        AMediaFormat_setBuffer(
                            format,
                            c"csd-0".as_ptr(),
                            bytes.as_ptr() as *const c_void,
                            bytes.len(),
                        );
                    }
                }
            }
        }

        let track = AMediaMuxer_addTrack(self.muxer, format);
        if track >= 0 && AMediaMuxer_start(self.muxer) == 0 {
            self.track_idx.store(track, Ordering::Release);
            self.muxer_started.store(true, Ordering::Release);
            self.format_pending.store(false, Ordering::Release);
            true
        } else {
            false
        }
    }

    /// Normalizes PTS to start cleanly at 0 us and stay strictly increasing.
    /// Prevents 32-bit MP4 stts/mvhd corruption from raw SurfaceFlinger uptime timestamps.
    fn normalize_pts(&self, raw_pts_us: i64) -> i64 {
        let prev = self.last_written_pts_us.load(Ordering::Relaxed);
        let elapsed_us = self.start_instant.elapsed().as_micros() as i64;

        let mut pts_us = if raw_pts_us > 0 {
            let base = self.first_raw_pts_us.load(Ordering::Relaxed);
            if base == i64::MIN {
                let offset = if prev >= 0 { prev + 16_666 } else { 0 };
                let computed_base = raw_pts_us.saturating_sub(offset);
                self.first_raw_pts_us.store(computed_base, Ordering::Relaxed);
                offset
            } else {
                let rel = raw_pts_us.saturating_sub(base);
                // Guard against backward jumps or abnormal (>10s) timestamp spikes
                if rel < 0 || (prev >= 0 && rel.saturating_sub(prev) > 10_000_000) {
                    elapsed_us
                } else {
                    rel
                }
            }
        } else if prev < 0 {
            0
        } else {
            elapsed_us
        };

        if pts_us <= prev {
            pts_us = prev + 1_000;
        }
        self.last_written_pts_us.store(pts_us, Ordering::Relaxed);
        pts_us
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
                format_pending: AtomicBool::new(false),
                samples_written: AtomicUsize::new(0),
                dropped_pre_keyframe: AtomicUsize::new(0),
                start_instant: Instant::now(),
                first_raw_pts_us: AtomicI64::new(i64::MIN),
                last_written_pts_us: AtomicI64::new(-1),
                saved_csd: Mutex::new(None),
                codec_errored: AtomicBool::new(false),
                last_error_code: AtomicI32::new(0),
                stopping: AtomicBool::new(false),
                thread_niced: AtomicBool::new(false),
                done_lock: Mutex::new(false),
                done_cvar: Condvar::new(),
            }));

            let attempts: [(&CStr, bool); 3] = if cfg.use_hevc {
                [
                    (c"video/hevc", true),
                    (c"video/avc", true),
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
            for (idx, &(mime, with_repeat)) in attempts.iter().enumerate() {
                if !cfg.use_hevc && idx == 2 {
                    break;
                }
                if let Some(pair) =
                    try_init_codec(mime, &cfg, aligned_w, aligned_h, ctx_ptr, with_repeat)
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

    /// Step 1 of shutdown: signal EOS while VirtualDisplay is still connected so VPU flushes cleanly.
    pub fn signal_eos_and_wait(&self) {
        unsafe {
            let ctx = &*self.ctx_ptr;
            if ctx.codec_errored.load(Ordering::Acquire) {
                return;
            }
            let _ = AMediaCodec_signalEndOfInputStream(self.codec);
            if let Ok(guard) = ctx.done_lock.lock() {
                if !*guard {
                    let _ = ctx
                        .done_cvar
                        .wait_timeout(guard, Duration::from_millis(1200));
                }
            }
        }
    }

    /// Step 2 of shutdown (after VirtualDisplay & Java Surface release): stop codec & finalize MP4.
    /// Returns:
    ///   > 0  : number of video frames saved cleanly with moov atom written
    ///     0  : no frames captured
    ///   < 0  : negative error code (-1 muxer stop failed, or -1000 - codec_error)
    pub fn finish_stop(self) -> i32 {
        unsafe {
            let ctx = &*self.ctx_ptr;
            ctx.stopping.store(true, Ordering::Release);

            if !ctx.codec_errored.load(Ordering::Acquire) {
                let _ = AMediaCodec_stop(self.codec);
            }
            let _ = AMediaCodec_delete(self.codec);

            // AMediaCodec_delete joins the async callback looper; safe to reclaim AsyncContext now
            let owned_ctx = Box::from_raw(self.ctx_ptr);
            let started = owned_ctx.muxer_started.load(Ordering::Acquire);
            let samples = owned_ctx.samples_written.load(Ordering::Acquire);
            let errored = owned_ctx.codec_errored.load(Ordering::Acquire);
            let err_code = owned_ctx.last_error_code.load(Ordering::Acquire);

            let result: i32 = if started && samples > 0 {
                if AMediaMuxer_stop(owned_ctx.muxer) == 0 {
                    samples.min(i32::MAX as usize) as i32
                } else {
                    -1
                }
            } else if errored {
                -1000 - err_code.abs().min(999)
            } else {
                0
            };

            let _ = AMediaMuxer_delete(owned_ctx.muxer);
            ANativeWindow_release(self.window);
            result
        }
    }
}

unsafe fn try_init_codec(
    mime: &CStr,
    cfg: &RecorderConfig,
    width: i32,
    height: i32,
    ctx_ptr: *mut AsyncContext,
    with_repeat: bool,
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
    // 1-second keyframe interval ensures fast start, clean seeking, and reliable short clips
    AMediaFormat_setInt32(format, c"i-frame-interval".as_ptr(), 1);
    AMediaFormat_setInt32(format, c"color-format".as_ptr(), COLOR_FORMAT_SURFACE);
    if with_repeat {
        AMediaFormat_setInt64(format, c"repeat-previous-frame-after".as_ptr(), 100_000);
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

    if ctx.stopping.load(Ordering::Acquire) || format.is_null() {
        return;
    }

    if !ctx.muxer_started.load(Ordering::Acquire) {
        let mut csd_ptr: *mut c_void = ptr::null_mut();
        let mut csd_size: usize = 0;
        let has_csd = AMediaFormat_getBuffer(
            format,
            c"csd-0".as_ptr(),
            &mut csd_ptr,
            &mut csd_size,
        ) && !csd_ptr.is_null()
            && csd_size > 0;

        let has_saved_csd = ctx
            .saved_csd
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|v| !v.is_empty()))
            .unwrap_or(false);

        if has_csd || has_saved_csd {
            ctx.start_muxer_with_format(format);
        } else {
            // Wait for BUFFER_FLAG_CODEC_CONFIG (or first keyframe) so csd-0 is present in MP4
            ctx.format_pending.store(true, Ordering::Release);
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
    let is_eos = (buf_info.flags & BUFFER_FLAG_END_OF_STREAM) != 0;
    let is_key = (buf_info.flags & BUFFER_FLAG_KEY_FRAME) != 0;

    if !ctx.stopping.load(Ordering::Acquire) && buf_info.size > 0 {
        let mut out_size: usize = 0;
        let buf_ptr = AMediaCodec_getOutputBuffer(codec, idx, &mut out_size);
        let offset = buf_info.offset.max(0) as usize;
        let size = buf_info.size as usize;

        if !buf_ptr.is_null() && offset.saturating_add(size) <= out_size {
            let sample_ptr = buf_ptr.add(offset);

            if is_config {
                // Capture SPS/PPS config bytes in case on_format_changed lacked csd-0
                let bytes = slice::from_raw_parts(sample_ptr, size).to_vec();
                if let Ok(mut guard) = ctx.saved_csd.lock() {
                    *guard = Some(bytes);
                }
                if ctx.format_pending.load(Ordering::Acquire)
                    && !ctx.muxer_started.load(Ordering::Acquire)
                {
                    let fmt = AMediaCodec_getOutputFormat(codec);
                    if !fmt.is_null() {
                        ctx.start_muxer_with_format(fmt);
                        AMediaFormat_delete(fmt);
                    }
                }
            } else {
                // If encoder didn't emit a separate config buffer, start muxer on first video frame
                if !ctx.muxer_started.load(Ordering::Acquire) {
                    let fmt = AMediaCodec_getOutputFormat(codec);
                    if !fmt.is_null() {
                        ctx.start_muxer_with_format(fmt);
                        AMediaFormat_delete(fmt);
                    }
                }

                if ctx.muxer_started.load(Ordering::Acquire) {
                    let written = ctx.samples_written.load(Ordering::Relaxed);
                    // Ensure sample #0 is a clean IDR keyframe (fallback after 15 frames if flag omitted)
                    let accept = if written > 0 || is_key {
                        true
                    } else {
                        ctx.dropped_pre_keyframe.fetch_add(1, Ordering::Relaxed) >= 15
                    };

                    if accept {
                        let pts_us = ctx.normalize_pts(buf_info.presentation_time_us);
                        let clean_flags = if written == 0 || is_key {
                            BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        };
                        let write_info = AMediaCodecBufferInfo {
                            offset: 0,
                            size: buf_info.size,
                            presentation_time_us: pts_us,
                            flags: clean_flags,
                        };
                        let track = ctx.track_idx.load(Ordering::Acquire) as usize;
                        if AMediaMuxer_writeSampleData(ctx.muxer, track, sample_ptr, &write_info)
                            == 0
                        {
                            ctx.samples_written.fetch_add(1, Ordering::Relaxed);
                        }
                    }
                }
            }
        }
    }

    AMediaCodec_releaseOutputBuffer(codec, idx, false);

    if is_eos {
        ctx.signal_done();
    }
}

unsafe extern "C" fn on_codec_error(
    _codec: *mut AMediaCodec,
    userdata: *mut c_void,
    error: c_int,
    _action_code: i32,
    _detail: *const c_char,
) {
    let ctx = &*(userdata as *const AsyncContext);
    ctx.last_error_code.store(error, Ordering::Release);
    ctx.codec_errored.store(true, Ordering::Release);
    ctx.signal_done();
}
