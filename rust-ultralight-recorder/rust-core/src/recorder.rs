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
    /// Pipe read FD carrying 48kHz stereo PCM16 internal audio, or -1 for video-only
    pub audio_fd: i32,
    pub audio_sample_rate: i32,
    pub audio_channels: i32,
    pub audio_bitrate: i32,
}

struct RawPtr<T>(*mut T);
unsafe impl<T> Send for RawPtr<T> {}

struct MuxerInner {
    muxer: *mut AMediaMuxer,
    video_track: Option<usize>,
    audio_track: Option<usize>,
    expect_audio: bool,
    started: bool,
    start_instant: Option<Instant>,
    created_instant: Instant,
    video_samples: usize,
    audio_samples: usize,
    finalized: bool,
}

unsafe impl Send for MuxerInner {}

struct SharedMuxer {
    inner: Mutex<MuxerInner>,
}

impl SharedMuxer {
    fn new(muxer: *mut AMediaMuxer, expect_audio: bool) -> Self {
        Self {
            inner: Mutex::new(MuxerInner {
                muxer,
                video_track: None,
                audio_track: None,
                expect_audio,
                started: false,
                start_instant: None,
                created_instant: Instant::now(),
                video_samples: 0,
                audio_samples: 0,
                finalized: false,
            }),
        }
    }

    unsafe fn add_video_track(&self, fmt: *mut AMediaFormat) -> bool {
        let mut g = match self.inner.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        if g.finalized || g.muxer.is_null() {
            return false;
        }
        if g.video_track.is_none() && !g.started {
            let track = AMediaMuxer_addTrack(g.muxer, fmt);
            if track >= 0 {
                g.video_track = Some(track as usize);
                try_start_locked(&mut g);
            }
        }
        g.video_track.is_some()
    }

    unsafe fn add_audio_track(&self, fmt: *mut AMediaFormat) -> bool {
        let mut g = match self.inner.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        if g.finalized || g.muxer.is_null() {
            return false;
        }
        if g.audio_track.is_none() && !g.started {
            let track = AMediaMuxer_addTrack(g.muxer, fmt);
            if track >= 0 {
                g.audio_track = Some(track as usize);
                try_start_locked(&mut g);
            }
        }
        g.audio_track.is_some()
    }

    /// If audio failed to initialize within 1.5s, fall back cleanly to video-only so recording is never lost
    unsafe fn check_audio_fallback(&self) {
        if let Ok(mut g) = self.inner.lock() {
            if !g.started
                && !g.finalized
                && g.expect_audio
                && g.video_track.is_some()
                && g.created_instant.elapsed() >= Duration::from_millis(1500)
            {
                g.expect_audio = false;
                try_start_locked(&mut g);
            }
        }
    }

    /// Force start if stopping with video ready while audio never arrived
    unsafe fn force_start_if_needed(&self) {
        if let Ok(mut g) = self.inner.lock() {
            if !g.started && !g.finalized && g.video_track.is_some() {
                g.expect_audio = false;
                try_start_locked(&mut g);
            }
        }
    }

    fn start_instant(&self) -> Option<Instant> {
        self.inner.lock().ok().and_then(|g| {
            if g.started && !g.finalized {
                g.start_instant
            } else {
                None
            }
        })
    }

    fn has_video_track(&self) -> bool {
        self.inner
            .lock()
            .ok()
            .map(|g| g.video_track.is_some())
            .unwrap_or(false)
    }

    fn has_audio_track(&self) -> bool {
        self.inner
            .lock()
            .ok()
            .map(|g| g.audio_track.is_some())
            .unwrap_or(false)
    }

    unsafe fn write_video(&self, data: *const u8, info: &AMediaCodecBufferInfo) -> bool {
        let mut g = match self.inner.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        if !g.started || g.finalized || g.muxer.is_null() {
            return false;
        }
        if let Some(track) = g.video_track {
            if AMediaMuxer_writeSampleData(g.muxer, track, data, info) == 0 {
                g.video_samples += 1;
                return true;
            }
        }
        false
    }

    unsafe fn write_audio(&self, data: *const u8, info: &AMediaCodecBufferInfo) -> bool {
        let mut g = match self.inner.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        if !g.started || g.finalized || g.muxer.is_null() {
            return false;
        }
        if let Some(track) = g.audio_track {
            if AMediaMuxer_writeSampleData(g.muxer, track, data, info) == 0 {
                g.audio_samples += 1;
                return true;
            }
        }
        false
    }

    /// Finalizes MP4 moov atom once both encoder loops have finished draining.
    /// Returns >0 (video frames saved), 0 (no frames), or -1 (muxer stop error).
    unsafe fn finalize(&self) -> i32 {
        let mut g = match self.inner.lock() {
            Ok(g) => g,
            Err(_) => return -1,
        };
        if g.finalized {
            return g.video_samples.min(i32::MAX as usize) as i32;
        }
        g.finalized = true;
        let muxer = g.muxer;
        g.muxer = ptr::null_mut();

        if muxer.is_null() {
            return 0;
        }

        let res = if g.started && g.video_samples > 0 {
            if AMediaMuxer_stop(muxer) == 0 {
                g.video_samples.min(i32::MAX as usize) as i32
            } else {
                -1
            }
        } else {
            0
        };
        let _ = AMediaMuxer_delete(muxer);
        res
    }
}

unsafe fn try_start_locked(g: &mut MuxerInner) {
    if g.started || g.finalized || g.muxer.is_null() {
        return;
    }
    let ready = g.video_track.is_some() && (!g.expect_audio || g.audio_track.is_some());
    if ready && AMediaMuxer_start(g.muxer) == 0 {
        g.started = true;
        g.start_instant = Some(Instant::now());
    }
}

struct CompletionState {
    video_drained: bool,
    audio_drained: bool,
    video_closed: bool,
    audio_closed: bool,
}

pub struct ActiveRecorder {
    stop_requested: Arc<AtomicBool>,
    muxer: Arc<SharedMuxer>,
    completion: Arc<(Mutex<CompletionState>, Condvar)>,
}

impl ActiveRecorder {
    pub fn start(cfg: RecorderConfig) -> Option<(Self, *mut ANativeWindow)> {
        let aligned_w = (cfg.width & !15).max(16);
        let aligned_h = (cfg.height & !15).max(16);

        unsafe {
            let muxer_raw = AMediaMuxer_new(cfg.fd, OUTPUT_FORMAT_MPEG_4);
            if muxer_raw.is_null() {
                return None;
            }

            // Initialize hardware video encoder (AVC/HEVC Zero-Copy InputSurface)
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

            let mut video_init: Option<(*mut AMediaCodec, *mut ANativeWindow)> = None;
            for (idx, &(mime, with_repeat)) in attempts.iter().enumerate() {
                if !cfg.use_hevc && idx == 2 {
                    break;
                }
                if let Some(pair) =
                    try_init_video_codec(mime, &cfg, aligned_w, aligned_h, with_repeat)
                {
                    video_init = Some(pair);
                    break;
                }
            }

            let (video_codec, window) = match video_init {
                Some(pair) => pair,
                None => {
                    AMediaMuxer_delete(muxer_raw);
                    return None;
                }
            };

            // Initialize AAC-LC internal audio encoder if audio pipe FD was provided
            let sample_rate = if cfg.audio_sample_rate > 0 {
                cfg.audio_sample_rate
            } else {
                48_000
            };
            let channels = if cfg.audio_channels > 0 {
                cfg.audio_channels
            } else {
                2
            };
            let audio_bitrate = if cfg.audio_bitrate > 0 {
                cfg.audio_bitrate
            } else {
                128_000
            };

            let audio_pair: Option<(*mut AMediaCodec, i32)> = if cfg.audio_fd >= 0 {
                let dup_fd = dup(cfg.audio_fd);
                if dup_fd >= 0 {
                    match try_init_audio_codec(sample_rate, channels, audio_bitrate) {
                        Some(ac) => Some((ac, dup_fd)),
                        None => {
                            close(dup_fd);
                            None
                        }
                    }
                } else {
                    None
                }
            } else {
                None
            };

            let has_audio = audio_pair.is_some();
            let shared_muxer = Arc::new(SharedMuxer::new(muxer_raw, has_audio));
            let stop_requested = Arc::new(AtomicBool::new(false));
            let completion = Arc::new((
                Mutex::new(CompletionState {
                    video_drained: false,
                    audio_drained: !has_audio,
                    video_closed: false,
                    audio_closed: !has_audio,
                }),
                Condvar::new(),
            ));

            // Spawn lightweight video encoder thread (128 KB stack, nice +10)
            let v_stop = Arc::clone(&stop_requested);
            let v_muxer = Arc::clone(&shared_muxer);
            let v_comp = Arc::clone(&completion);
            let v_codec_wrap = RawPtr(video_codec);
            let v_win_wrap = RawPtr(window);

            let v_spawned = thread::Builder::new()
                .name("rust-rec-vid".into())
                .stack_size(128 * 1024)
                .spawn(move || {
                    video_loop(v_codec_wrap, v_win_wrap, v_muxer, v_stop, v_comp);
                });

            if v_spawned.is_err() {
                AMediaCodec_stop(video_codec);
                AMediaCodec_delete(video_codec);
                ANativeWindow_release(window);
                if let Some((ac, fd)) = audio_pair {
                    AMediaCodec_stop(ac);
                    AMediaCodec_delete(ac);
                    close(fd);
                }
                shared_muxer.finalize();
                return None;
            }

            // Spawn lightweight audio encoder thread if internal audio is active
            if let Some((audio_codec, dup_audio_fd)) = audio_pair {
                let a_stop = Arc::clone(&stop_requested);
                let a_muxer = Arc::clone(&shared_muxer);
                let a_comp = Arc::clone(&completion);
                let a_codec_wrap = RawPtr(audio_codec);

                let a_spawned = thread::Builder::new()
                    .name("rust-rec-aud".into())
                    .stack_size(128 * 1024)
                    .spawn(move || {
                        audio_loop(
                            a_codec_wrap,
                            dup_audio_fd,
                            sample_rate,
                            channels,
                            a_muxer,
                            a_stop,
                            a_comp,
                        );
                    });

                if a_spawned.is_err() {
                    AMediaCodec_stop(audio_codec);
                    AMediaCodec_delete(audio_codec);
                    close(dup_audio_fd);
                    if let Ok(mut g) = shared_muxer.inner.lock() {
                        g.expect_audio = false;
                        try_start_locked(&mut g);
                    }
                    let (lock, cvar) = &*completion;
                    if let Ok(mut st) = lock.lock() {
                        st.audio_drained = true;
                        st.audio_closed = true;
                        cvar.notify_all();
                    }
                }
            }

            Some((
                Self {
                    stop_requested,
                    muxer: shared_muxer,
                    completion,
                },
                window,
            ))
        }
    }

    /// Bounded shutdown: waits for both video & audio drains, writes MP4 moov atom FIRST,
    /// then waits briefly for hardware codecs to release. Mathematically cannot hang.
    pub fn stop(self) -> i32 {
        self.stop_requested.store(true, Ordering::Release);

        let (lock, cvar) = &*self.completion;
        let drain_deadline = Instant::now() + Duration::from_millis(2200);
        if let Ok(mut guard) = lock.lock() {
            while !(guard.video_drained && guard.audio_drained) {
                let now = Instant::now();
                if now >= drain_deadline {
                    break;
                }
                let wait = drain_deadline.saturating_duration_since(now);
                guard = match cvar.wait_timeout(guard, wait) {
                    Ok((g, _)) => g,
                    Err(_) => break,
                };
            }
        }

        // Finalize MP4 file (write moov atom) cleanly before waiting for codec release
        let result = unsafe { self.muxer.finalize() };

        // Bounded wait for codecs to complete AMediaCodec_stop/delete
        let close_deadline = Instant::now() + Duration::from_millis(800);
        if let Ok(mut guard) = lock.lock() {
            while !(guard.video_closed && guard.audio_closed) {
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
        }

        result
    }
}

unsafe fn try_init_video_codec(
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

unsafe fn try_init_audio_codec(
    sample_rate: i32,
    channels: i32,
    bitrate: i32,
) -> Option<*mut AMediaCodec> {
    let mime = c"audio/mp4a-latm";
    let codec = AMediaCodec_createEncoderByType(mime.as_ptr());
    if codec.is_null() {
        return None;
    }

    let format = AMediaFormat_new();
    AMediaFormat_setString(format, c"mime".as_ptr(), mime.as_ptr());
    AMediaFormat_setInt32(format, c"sample-rate".as_ptr(), sample_rate);
    AMediaFormat_setInt32(format, c"channel-count".as_ptr(), channels);
    AMediaFormat_setInt32(format, c"bitrate".as_ptr(), bitrate);
    AMediaFormat_setInt32(format, c"aac-profile".as_ptr(), 2); // AACObjectLC
    AMediaFormat_setInt32(format, c"max-input-size".as_ptr(), 16_384);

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

    if AMediaCodec_start(codec) != 0 {
        AMediaCodec_delete(codec);
        return None;
    }

    Some(codec)
}

unsafe fn register_track_from_codec(
    codec: *mut AMediaCodec,
    muxer: &SharedMuxer,
    saved_csd: &Option<Vec<u8>>,
    is_video: bool,
) -> bool {
    let fmt = AMediaCodec_getOutputFormat(codec);
    if fmt.is_null() {
        return false;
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

    let ok = if is_video {
        muxer.add_video_track(fmt)
    } else {
        muxer.add_audio_track(fmt)
    };
    AMediaFormat_delete(fmt);
    ok
}

fn video_loop(
    codec_wrap: RawPtr<AMediaCodec>,
    window_wrap: RawPtr<ANativeWindow>,
    muxer: Arc<SharedMuxer>,
    stop_requested: Arc<AtomicBool>,
    completion: Arc<(Mutex<CompletionState>, Condvar)>,
) {
    let codec = codec_wrap.0;
    let window = window_wrap.0;

    unsafe {
        setpriority(PRIO_PROCESS, 0, 10);
    }

    let mut saved_csd: Option<Vec<u8>> = None;
    let mut samples_written: usize = 0;
    let mut dropped_pre_key: usize = 0;

    let mut first_raw_pts_us: Option<i64> = None;
    let mut last_written_pts_us: i64 = -1;

    let mut eos_sent = false;
    let mut eos_deadline: Option<Instant> = None;
    let mut info = AMediaCodecBufferInfo::default();

    loop {
        unsafe {
            muxer.check_audio_fallback();
        }

        if !eos_sent && stop_requested.load(Ordering::Acquire) {
            unsafe {
                muxer.force_start_if_needed();
                let _ = AMediaCodec_signalEndOfInputStream(codec);
            }
            eos_sent = true;
            eos_deadline = Some(Instant::now() + Duration::from_millis(600));
        }

        let timeout_us = if eos_sent { 30_000 } else { 60_000 };
        let status = unsafe { AMediaCodec_dequeueOutputBuffer(codec, &mut info, timeout_us) };

        if status == INFO_OUTPUT_FORMAT_CHANGED {
            if !muxer.has_video_track() {
                unsafe {
                    register_track_from_codec(codec, &muxer, &saved_csd, true);
                }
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
                            if !muxer.has_video_track() {
                                register_track_from_codec(codec, &muxer, &saved_csd, true);
                            }

                            if let Some(mux_start) = muxer.start_instant() {
                                let accept = if samples_written > 0 || is_key {
                                    true
                                } else {
                                    dropped_pre_key += 1;
                                    dropped_pre_key >= 15
                                };

                                if accept {
                                    let elapsed_us = mux_start.elapsed().as_micros() as i64;
                                    let mut pts_us = if info.presentation_time_us > 0 {
                                        match first_raw_pts_us {
                                            None => {
                                                // Anchor video PTS to shared muxer start clock for crisp A/V sync
                                                let anchor = elapsed_us.max(0);
                                                first_raw_pts_us = Some(
                                                    info.presentation_time_us
                                                        .saturating_sub(anchor),
                                                );
                                                anchor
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

                                    if muxer.write_video(sample_ptr, &write_info) {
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
            break;
        }
    }

    // Signal video draining is complete so MP4 moov atom can be finalized
    {
        let (lock, cvar) = &*completion;
        if let Ok(mut st) = lock.lock() {
            st.video_drained = true;
            cvar.notify_all();
        }
    }

    unsafe {
        let _ = AMediaCodec_stop(codec);
        let _ = AMediaCodec_delete(codec);
        ANativeWindow_release(window);
    }

    {
        let (lock, cvar) = &*completion;
        if let Ok(mut st) = lock.lock() {
            st.video_closed = true;
            cvar.notify_all();
        }
    }
}

fn audio_loop(
    codec_wrap: RawPtr<AMediaCodec>,
    audio_fd: i32,
    sample_rate: i32,
    channels: i32,
    muxer: Arc<SharedMuxer>,
    stop_requested: Arc<AtomicBool>,
    completion: Arc<(Mutex<CompletionState>, Condvar)>,
) {
    let codec = codec_wrap.0;

    unsafe {
        setpriority(PRIO_PROCESS, 0, 10);
    }

    let bytes_per_sec = (sample_rate as u64) * (channels as u64) * 2;
    let frame_dur_us: i64 = (1024 * 1_000_000) / (sample_rate.max(8000) as i64);

    let mut pcm_buf = [0u8; 4096];
    let mut total_pcm_bytes: u64 = 0;

    let mut saved_csd: Option<Vec<u8>> = None;
    let mut aac_frames_written: i64 = 0;
    let mut audio_anchor_us: Option<i64> = None;
    let mut last_audio_pts_us: i64 = -1;

    let mut pipe_eof = false;
    let mut eos_queued = false;
    let mut eos_deadline: Option<Instant> = None;
    let mut info = AMediaCodecBufferInfo::default();

    loop {
        // 1) Drain all ready AAC output packets first (non-blocking)
        let mut saw_output_eos = false;
        loop {
            let out_status = unsafe { AMediaCodec_dequeueOutputBuffer(codec, &mut info, 0) };
            if out_status == INFO_OUTPUT_FORMAT_CHANGED {
                if !muxer.has_audio_track() {
                    unsafe {
                        register_track_from_codec(codec, &muxer, &saved_csd, false);
                    }
                }
            } else if out_status == INFO_OUTPUT_BUFFERS_CHANGED {
                continue;
            } else if out_status >= 0 {
                let idx = out_status as usize;
                let is_config = (info.flags & BUFFER_FLAG_CODEC_CONFIG) != 0;
                let is_eos = (info.flags & BUFFER_FLAG_END_OF_STREAM) != 0;

                unsafe {
                    if info.size > 0 {
                        let mut out_size: usize = 0;
                        let buf_ptr = AMediaCodec_getOutputBuffer(codec, idx, &mut out_size);
                        let offset = info.offset.max(0) as usize;
                        let size = info.size as usize;

                        if !buf_ptr.is_null() && offset.saturating_add(size) <= out_size {
                            let sample_ptr = buf_ptr.add(offset);
                            if is_config {
                                saved_csd =
                                    Some(slice::from_raw_parts(sample_ptr, size).to_vec());
                            } else {
                                if !muxer.has_audio_track() {
                                    register_track_from_codec(codec, &muxer, &saved_csd, false);
                                }

                                if let Some(mux_start) = muxer.start_instant() {
                                    let elapsed_us = mux_start.elapsed().as_micros() as i64;
                                    let anchor = *audio_anchor_us.get_or_insert_with(|| {
                                        elapsed_us.max(0)
                                    });
                                    let mut pts_us =
                                        anchor.saturating_add(aac_frames_written * frame_dur_us);

                                    // Gentle forward drift guard if capture paused briefly
                                    if elapsed_us.saturating_sub(pts_us) > 150_000 {
                                        pts_us = elapsed_us;
                                        audio_anchor_us =
                                            Some(pts_us - aac_frames_written * frame_dur_us);
                                    }

                                    if pts_us <= last_audio_pts_us {
                                        pts_us = last_audio_pts_us + 1_000;
                                    }
                                    last_audio_pts_us = pts_us;

                                    let write_info = AMediaCodecBufferInfo {
                                        offset: 0,
                                        size: info.size,
                                        presentation_time_us: pts_us,
                                        flags: 0,
                                    };

                                    if muxer.write_audio(sample_ptr, &write_info) {
                                        aac_frames_written += 1;
                                    }
                                }
                            }
                        }
                    }

                    AMediaCodec_releaseOutputBuffer(codec, idx, false);
                }

                if is_eos {
                    saw_output_eos = true;
                    break;
                }
            } else {
                break;
            }
        }

        if saw_output_eos {
            break;
        }

        if let Some(deadline) = eos_deadline {
            if Instant::now() >= deadline {
                break;
            }
        }

        // 2) Feed PCM input from pipe or queue EOS when stopping / pipe closed
        let want_stop = pipe_eof || stop_requested.load(Ordering::Acquire);
        if want_stop {
            if eos_deadline.is_none() {
                eos_deadline = Some(Instant::now() + Duration::from_millis(500));
            }
            if !eos_queued {
                let in_idx = unsafe { AMediaCodec_dequeueInputBuffer(codec, 20_000) };
                if in_idx >= 0 {
                    let pts_us = (total_pcm_bytes * 1_000_000) / bytes_per_sec.max(1);
                    unsafe {
                        let _ = AMediaCodec_queueInputBuffer(
                            codec,
                            in_idx as usize,
                            0,
                            0,
                            pts_us,
                            BUFFER_FLAG_END_OF_STREAM,
                        );
                    }
                    eos_queued = true;
                }
            } else {
                // Wait briefly for remaining AAC output packets
                thread::sleep(Duration::from_millis(5));
            }
            continue;
        }

        let mut pfd = PollFd {
            fd: audio_fd,
            events: POLLIN,
            revents: 0,
        };
        let pr = unsafe { poll(&mut pfd, 1, 15) };
        if pr > 0 {
            if (pfd.revents & POLLIN) != 0 {
                let n = unsafe {
                    read(
                        audio_fd,
                        pcm_buf.as_mut_ptr() as *mut c_void,
                        pcm_buf.len(),
                    )
                };
                if n > 0 {
                    let mut remaining = n as usize;
                    let mut src_off = 0usize;
                    while remaining > 0 {
                        let in_idx = unsafe { AMediaCodec_dequeueInputBuffer(codec, 20_000) };
                        if in_idx < 0 {
                            break;
                        }
                        unsafe {
                            let mut cap: usize = 0;
                            let dst = AMediaCodec_getInputBuffer(codec, in_idx as usize, &mut cap);
                            if !dst.is_null() && cap > 0 {
                                let to_copy = remaining.min(cap);
                                ptr::copy_nonoverlapping(
                                    pcm_buf.as_ptr().add(src_off),
                                    dst,
                                    to_copy,
                                );
                                let pts_us =
                                    (total_pcm_bytes * 1_000_000) / bytes_per_sec.max(1);
                                let _ = AMediaCodec_queueInputBuffer(
                                    codec,
                                    in_idx as usize,
                                    0,
                                    to_copy,
                                    pts_us,
                                    0,
                                );
                                total_pcm_bytes += to_copy as u64;
                                src_off += to_copy;
                                remaining -= to_copy;
                            } else {
                                break;
                            }
                        }
                    }
                } else if n == 0 {
                    pipe_eof = true;
                }
            } else if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) != 0 {
                pipe_eof = true;
            }
        }
    }

    // Signal audio draining is complete
    {
        let (lock, cvar) = &*completion;
        if let Ok(mut st) = lock.lock() {
            st.audio_drained = true;
            cvar.notify_all();
        }
    }

    unsafe {
        let _ = AMediaCodec_stop(codec);
        let _ = AMediaCodec_delete(codec);
        close(audio_fd);
    }

    {
        let (lock, cvar) = &*completion;
        if let Ok(mut st) = lock.lock() {
            st.audio_closed = true;
            cvar.notify_all();
        }
    }
}
