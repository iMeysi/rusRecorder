use crate::ffi::*;
use std::ffi::{c_void, CStr};
use std::ptr;
use std::slice;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

pub struct RecorderConfig {
    pub fd: i32,
    pub width: i32,
    pub height: i32,
    pub bitrate: i32,
    pub fps: i32,
    pub use_hevc: bool,
}

struct RawPtr<T>(*mut T);
unsafe impl<T> Send for RawPtr<T> {}

struct CompletionState {
    mp4_result: Option<i32>,
    codec_closed: bool,
}

pub struct ActiveRecorder {
    stop_requested: Arc<AtomicBool>,
    completion: Arc<(Mutex<CompletionState>, Condvar)>,
}

impl ActiveRecorder {
    pub fn start(cfg: RecorderConfig) -> Option<(Self, *mut ANativeWindow)> {
        let aligned_w = (cfg.width & !15).max(16);
        let aligned_h = (cfg.height & !15).max(16);

        unsafe {
            let muxer = AMediaMuxer_new(cfg.fd, OUTPUT_FORMAT_MPEG_4);
            if muxer.is_null() {
                return None;
            }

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
                if let Some(pair) = try_init_codec(mime, &cfg, aligned_w, aligned_h, with_repeat) {
                    initialized = Some(pair);
                    break;
                }
            }

            let (codec, window) = match initialized {
                Some(pair) => pair,
                None => {
                    AMediaMuxer_delete(muxer);
                    return None;
                }
            };

            let stop_requested = Arc::new(AtomicBool::new(false));
            let completion = Arc::new((
                Mutex::new(CompletionState {
                    mp4_result: None,
                    codec_closed: false,
                }),
                Condvar::new(),
            ));

            let thread_stop = Arc::clone(&stop_requested);
            let thread_done = Arc::clone(&completion);
            let codec_wrap = RawPtr(codec);
            let muxer_wrap = RawPtr(muxer);
            let window_wrap = RawPtr(window);

            // Single ultra-light thread (128 KB stack) exclusively owns codec + muxer.
            // Zero cross-thread NDK calls = zero deadlocks.
            let spawned = thread::Builder::new()
                .name("rust-rec-enc".into())
                .stack_size(128 * 1024)
                .spawn(move || {
                    drain_and_finalize(codec_wrap, muxer_wrap, window_wrap, thread_stop, thread_done);
                });

            if spawned.is_err() {
                AMediaCodec_stop(codec);
                AMediaCodec_delete(codec);
                AMediaMuxer_delete(muxer);
                ANativeWindow_release(window);
                return None;
            }

            Some((
                Self {
                    stop_requested,
                    completion,
                },
                window,
            ))
        }
    }

    /// Signals the encoder thread to stop and waits (bounded) for MP4 finalization and codec cleanup.
    /// Returns:
    ///   > 0  : number of frames written into a valid finalized MP4
    ///     0  : no frames captured
    ///   < 0  : error code (-1 muxer stop failed, -3 stop wait timeout)
    pub fn stop(self) -> i32 {
        self.stop_requested.store(true, Ordering::Release);

        let (lock, cvar) = &*self.completion;
        let mp4_deadline = Instant::now() + Duration::from_millis(2200);
        let mut guard = match lock.lock() {
            Ok(g) => g,
            Err(_) => return -3,
        };

        while guard.mp4_result.is_none() {
            let now = Instant::now();
            if now >= mp4_deadline {
                return -3;
            }
            let wait = mp4_deadline.saturating_duration_since(now);
            guard = match cvar.wait_timeout(guard, wait) {
                Ok((g, _)) => g,
                Err(_) => return -3,
            };
        }

        let result = guard.mp4_result.unwrap_or(-3);

        // Give the hardware VPU a brief bounded window to finish AMediaCodec_stop/delete
        let close_deadline = Instant::now() + Duration::from_millis(800);
        while !guard.codec_closed {
            let now = Instant::now();
            if now >= close_deadline {
                break;
            }
            let wait = close_deadline.saturating_duration_since(now);
            guard = match cvar.wait_timeout(guard, wait) {
                Ok((g, _)) => g,
                Err(_) => break,
            };
        }

        result
    }
}

unsafe fn try_init_codec(
    mime: &CStr,
    cfg: &RecorderConfig,
    width: i32,
    height: i32,
    with_repeat: bool,
) -> Option<(*mut AMediaCodec, *mut ANativeWindow)> {
    let codec = AMediaCodec_createEncoderByType(mime.as_ptr());
    if codec.is_null() {
        return None;
    }

    let format = AMediaFormat_new();
    AMediaFormat_setString(format, c"mime".as_ptr(), mime.as_ptr());
    AMediaFormat_setInt32(format, c"width".as_ptr(), width);
    AMediaFormat_setInt32(format, c"height".as_ptr(), height);
    AMediaFormat_setInt32(format, c"bitrate".as_ptr(), cfg.bitrate);
    AMediaFormat_setInt32(format, c"frame-rate".as_ptr(), cfg.fps);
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

unsafe fn start_muxer(
    codec: *mut AMediaCodec,
    muxer: *mut AMediaMuxer,
    saved_csd: &Option<Vec<u8>>,
) -> Option<usize> {
    let fmt = AMediaCodec_getOutputFormat(codec);
    if fmt.is_null() {
        return None;
    }

    let mut csd_ptr: *mut c_void = ptr::null_mut();
    let mut csd_size: usize = 0;
    let has_csd = AMediaFormat_getBuffer(fmt, c"csd-0".as_ptr(), &mut csd_ptr, &mut csd_size)
        && !csd_ptr.is_null()
        && csd_size > 0;

    if !has_csd {
        if let Some(ref bytes) = saved_csd {
            if !bytes.is_empty() {
                AMediaFormat_setBuffer(
                    fmt,
                    c"csd-0".as_ptr(),
                    bytes.as_ptr() as *const c_void,
                    bytes.len(),
                );
            }
        }
    }

    let track = AMediaMuxer_addTrack(muxer, fmt);
    AMediaFormat_delete(fmt);

    if track >= 0 && AMediaMuxer_start(muxer) == 0 {
        Some(track as usize)
    } else {
        None
    }
}

fn drain_and_finalize(
    codec_wrap: RawPtr<AMediaCodec>,
    muxer_wrap: RawPtr<AMediaMuxer>,
    window_wrap: RawPtr<ANativeWindow>,
    stop_requested: Arc<AtomicBool>,
    completion: Arc<(Mutex<CompletionState>, Condvar)>,
) {
    let codec = codec_wrap.0;
    let muxer = muxer_wrap.0;
    let window = window_wrap.0;

    unsafe {
        // Schedule this thread on efficiency (LITTLE) CPU cores so games keep big cores
        setpriority(PRIO_PROCESS, 0, 10);
    }

    let mut track_idx: Option<usize> = None;
    let mut saved_csd: Option<Vec<u8>> = None;
    let mut samples_written: usize = 0;
    let mut dropped_pre_key: usize = 0;

    let start_instant = Instant::now();
    let mut first_raw_pts_us: Option<i64> = None;
    let mut last_written_pts_us: i64 = -1;

    let mut eos_sent = false;
    let mut eos_deadline: Option<Instant> = None;
    let mut info = AMediaCodecBufferInfo::default();

    loop {
        if !eos_sent && stop_requested.load(Ordering::Acquire) {
            unsafe {
                let _ = AMediaCodec_signalEndOfInputStream(codec);
            }
            eos_sent = true;
            eos_deadline = Some(Instant::now() + Duration::from_millis(600));
        }

        let timeout_us = if eos_sent { 30_000 } else { 80_000 };
        let status = unsafe { AMediaCodec_dequeueOutputBuffer(codec, &mut info, timeout_us) };

        if status == INFO_OUTPUT_FORMAT_CHANGED {
            if track_idx.is_none() {
                track_idx = unsafe { start_muxer(codec, muxer, &saved_csd) };
            }
        } else if status == INFO_OUTPUT_BUFFERS_CHANGED {
            continue;
        } else if status == INFO_TRY_AGAIN_LATER {
            if let Some(deadline) = eos_deadline {
                if Instant::now() >= deadline {
                    break;
                }
            }
        } else if status >= 0 {
            let idx = status as usize;
            let is_config = (info.flags & BUFFER_FLAG_CODEC_CONFIG) != 0;
            let is_eos = (info.flags & BUFFER_FLAG_END_OF_STREAM) != 0;
            let is_key = (info.flags & BUFFER_FLAG_KEY_FRAME) != 0;

            unsafe {
                if info.size > 0 {
                    let mut out_size: usize = 0;
                    let buf_ptr = AMediaCodec_getOutputBuffer(codec, idx, &mut out_size);
                    let offset = info.offset.max(0) as usize;
                    let size = info.size as usize;

                    if !buf_ptr.is_null() && offset.saturating_add(size) <= out_size {
                        let sample_ptr = buf_ptr.add(offset);

                        if is_config {
                            saved_csd = Some(slice::from_raw_parts(sample_ptr, size).to_vec());
                        } else {
                            if track_idx.is_none() {
                                track_idx = start_muxer(codec, muxer, &saved_csd);
                            }

                            if let Some(track) = track_idx {
                                let accept = if samples_written > 0 || is_key {
                                    true
                                } else {
                                    dropped_pre_key += 1;
                                    dropped_pre_key >= 15
                                };

                                if accept {
                                    let elapsed_us = start_instant.elapsed().as_micros() as i64;
                                    let mut pts_us = if info.presentation_time_us > 0 {
                                        match first_raw_pts_us {
                                            None => {
                                                let base_offset = if last_written_pts_us >= 0 {
                                                    last_written_pts_us + 16_666
                                                } else {
                                                    0
                                                };
                                                first_raw_pts_us = Some(
                                                    info.presentation_time_us
                                                        .saturating_sub(base_offset),
                                                );
                                                base_offset
                                            }
                                            Some(base) => {
                                                let rel =
                                                    info.presentation_time_us.saturating_sub(base);
                                                if rel < 0
                                                    || (last_written_pts_us >= 0
                                                        && rel.saturating_sub(last_written_pts_us)
                                                            > 10_000_000)
                                                {
                                                    elapsed_us
                                                } else {
                                                    rel
                                                }
                                            }
                                        }
                                    } else if last_written_pts_us < 0 {
                                        0
                                    } else {
                                        elapsed_us
                                    };

                                    if pts_us <= last_written_pts_us {
                                        pts_us = last_written_pts_us + 1_000;
                                    }
                                    last_written_pts_us = pts_us;

                                    let clean_flags = if samples_written == 0 || is_key {
                                        BUFFER_FLAG_KEY_FRAME
                                    } else {
                                        0
                                    };

                                    let write_info = AMediaCodecBufferInfo {
                                        offset: 0,
                                        size: info.size,
                                        presentation_time_us: pts_us,
                                        flags: clean_flags,
                                    };

                                    if AMediaMuxer_writeSampleData(
                                        muxer,
                                        track,
                                        sample_ptr,
                                        &write_info,
                                    ) == 0
                                    {
                                        samples_written += 1;
                                    }
                                }
                            }
                        }
                    }
                }

                AMediaCodec_releaseOutputBuffer(codec, idx, false);
            }

            if is_eos {
                break;
            }
            if let Some(deadline) = eos_deadline {
                if Instant::now() >= deadline {
                    break;
                }
            }
        } else {
            // Unexpected negative codec status: exit loop cleanly and save what we captured
            break;
        }
    }

    // 1) Finalize MP4 moov atom FIRST before touching AMediaCodec_stop/delete
    let mp4_result: i32 = unsafe {
        let res = if track_idx.is_some() && samples_written > 0 {
            if AMediaMuxer_stop(muxer) == 0 {
                samples_written.min(i32::MAX as usize) as i32
            } else {
                -1
            }
        } else {
            0
        };
        let _ = AMediaMuxer_delete(muxer);
        res
    };

    // Notify caller that the MP4 file on disk is 100% finalized
    {
        let (lock, cvar) = &*completion;
        if let Ok(mut state) = lock.lock() {
            state.mp4_result = Some(mp4_result);
            cvar.notify_all();
        }
    }

    // 2) Cleanly tear down MediaCodec & ANativeWindow on the same owning thread
    unsafe {
        let _ = AMediaCodec_stop(codec);
        let _ = AMediaCodec_delete(codec);
        ANativeWindow_release(window);
    }

    {
        let (lock, cvar) = &*completion;
        if let Ok(mut state) = lock.lock() {
            state.codec_closed = true;
            cvar.notify_all();
        }
    }
}
